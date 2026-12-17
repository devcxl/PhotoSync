package cn.devcxl.photosync.export

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

import android.app.Application
import android.net.Uri

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

import cn.devcxl.photosync.editor.contract.ExifTagWriter

/**
 * Deterministic publish-vs-cleanup interleavings for [MediaStoreGallerySink] on both the API 29+
 * scoped path and the legacy temporary-file path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GallerySinkConcurrencyTest {

    @Test
    fun shouldKeepPublishedScopedEntry_whenCleanupRacesPublish() {
        val scoped = BlockingPublishScopedBackend()
        val sink = MediaStoreGallerySink(scoped, FakeLegacyBackend(), useScoped = true)
        var saved: Uri? = null
        val saver = Thread {
            saved = sink.save(
                displayName = "published.jpg",
                mime = "image/jpeg",
                write = { it.write(byteArrayOf(1, 2, 3)) },
                writeExif = null
            )
        }
        saver.start()
        assertTrue(scoped.publishEntered.await(5, TimeUnit.SECONDS))

        val cleanupStarted = CountDownLatch(1)
        val cleanupDone = CountDownLatch(1)
        val cleaner = Thread {
            cleanupStarted.countDown()
            sink.cleanupPendingWrites()
            cleanupDone.countDown()
        }
        cleaner.start()
        assertTrue(cleanupStarted.await(5, TimeUnit.SECONDS))
        awaitBlocked(cleaner)

        assertTrue("cleanup must wait while publish owns the entry", scoped.deleted.isEmpty())
        assertFalse(cleanupDone.await(50, TimeUnit.MILLISECONDS))

        scoped.allowPublish.countDown()
        saver.join(5_000)
        cleaner.join(5_000)
        assertFalse(saver.isAlive)
        assertFalse(cleaner.isAlive)
        assertEquals(Uri.parse("content://media/external/images/media/1"), saved)
        assertTrue(scoped.published)
        assertTrue("published photo must never be deleted", scoped.deleted.isEmpty())

        sink.cleanupPendingWrites()
        assertTrue("stale cleanup must skip the published photo", scoped.deleted.isEmpty())
    }

    @Test
    fun shouldCleanupScopedPendingAndSkipPublish_whenCleanupWinsBeforePublish() {
        val scoped = BlockingWriteScopedBackend()
        val sink = MediaStoreGallerySink(scoped, FakeLegacyBackend(), useScoped = true)
        var saved: Uri? = null
        val saver = Thread {
            saved = sink.save(
                displayName = "pending.jpg",
                mime = "image/jpeg",
                write = { it.write(byteArrayOf(9, 8, 7)) },
                writeExif = null
            )
        }
        saver.start()
        assertTrue(scoped.writeEntered.await(5, TimeUnit.SECONDS))

        sink.cleanupPendingWrites()

        assertEquals(1, scoped.deleted.size)
        assertEquals(Uri.parse("content://media/external/images/media/2"), scoped.deleted.single())
        scoped.allowWrite.countDown()
        saver.join(5_000)
        assertFalse(saver.isAlive)
        assertNull(saved)
        assertEquals("deleted pending entry must not publish", 0, scoped.publishCalls)
        assertFalse(scoped.published)

        sink.cleanupPendingWrites()
        assertEquals("state must be cleaned with no duplicate delete", 1, scoped.deleted.size)
    }

    @Test
    fun shouldKeepPublishedLegacyEntry_whenCleanupRacesCommit() {
        val legacy = BlockingCommitLegacyBackend()
        val sink = MediaStoreGallerySink(FakeScopedBackend(), legacy, useScoped = false)
        var saved: Uri? = null
        val saver = Thread {
            saved = sink.save(
                displayName = "published.jpg",
                mime = "image/jpeg",
                write = { it.write(byteArrayOf(1, 2, 3, 4)) },
                writeExif = null
            )
        }
        saver.start()
        assertTrue(legacy.commitEntered.await(5, TimeUnit.SECONDS))

        val cleanupStarted = CountDownLatch(1)
        val cleanupDone = CountDownLatch(1)
        val cleaner = Thread {
            cleanupStarted.countDown()
            sink.cleanupPendingWrites()
            cleanupDone.countDown()
        }
        cleaner.start()
        assertTrue(cleanupStarted.await(5, TimeUnit.SECONDS))
        awaitBlocked(cleaner)

        assertTrue("legacy cleanup must wait for commit", legacy.deletedTemps.isEmpty())
        assertFalse(cleanupDone.await(50, TimeUnit.MILLISECONDS))

        legacy.allowCommit.countDown()
        saver.join(5_000)
        cleaner.join(5_000)
        assertFalse(saver.isAlive)
        assertFalse(cleaner.isAlive)
        assertEquals(Uri.parse("content://media/external/images/media/3"), saved)
        assertTrue(legacy.committed)
        assertTrue("published legacy file must never be deleted", legacy.deletedTemps.isEmpty())

        sink.cleanupPendingWrites()
        assertTrue(legacy.deletedTemps.isEmpty())
    }

    @Test
    fun shouldCleanupLegacyPendingAndSkipCommit_whenCleanupWinsBeforeCommit() {
        val legacy = BlockingWriteLegacyBackend()
        val sink = MediaStoreGallerySink(FakeScopedBackend(), legacy, useScoped = false)
        var saved: Uri? = null
        val saver = Thread {
            saved = sink.save(
                displayName = "pending.jpg",
                mime = "image/jpeg",
                write = { it.write(byteArrayOf(5, 6)) },
                writeExif = null
            )
        }
        saver.start()
        assertTrue(legacy.writeEntered.await(5, TimeUnit.SECONDS))

        sink.cleanupPendingWrites()

        assertEquals(listOf("pending.jpg"), legacy.deletedTemps)
        legacy.allowWrite.countDown()
        saver.join(5_000)
        assertFalse(saver.isAlive)
        assertNull(saved)
        assertEquals("deleted legacy temp must not commit", 0, legacy.commitCalls)
        assertFalse(legacy.committed)

        sink.cleanupPendingWrites()
        assertEquals("state must be cleaned with no duplicate temp delete", listOf("pending.jpg"), legacy.deletedTemps)
    }

    private fun awaitBlocked(thread: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (thread.state == Thread.State.BLOCKED) return
            if (!thread.isAlive) break
            Thread.sleep(1)
        }
        assertTrue("thread did not block on the transaction lock: ${thread.state}", thread.state == Thread.State.BLOCKED)
    }

    private class BlockingPublishScopedBackend : ScopedMediaStoreBackend<Uri> {
        val publishEntered = CountDownLatch(1)
        val allowPublish = CountDownLatch(1)
        val deleted = mutableListOf<Uri>()
        @Volatile
        var published = false

        override fun insertPending(displayName: String, mime: String, relativePath: String): Uri =
            Uri.parse("content://media/external/images/media/1")

        override fun openWriteStream(handle: Uri): OutputStream = ByteArrayOutputStream()

        override fun openRwAndSaveExif(handle: Uri, block: (ExifTagWriter) -> Unit) = Unit

        override fun publishPending(handle: Uri) {
            publishEntered.countDown()
            check(allowPublish.await(5, TimeUnit.SECONDS)) { "publish latch timed out" }
            published = true
        }

        override fun deleteEntry(handle: Uri) {
            deleted += handle
        }
    }

    private class BlockingWriteScopedBackend : ScopedMediaStoreBackend<Uri> {
        val writeEntered = CountDownLatch(1)
        val allowWrite = CountDownLatch(1)
        val deleted = mutableListOf<Uri>()
        @Volatile
        var publishCalls = 0
        @Volatile
        var published = false

        override fun insertPending(displayName: String, mime: String, relativePath: String): Uri =
            Uri.parse("content://media/external/images/media/2")

        override fun openWriteStream(handle: Uri): OutputStream = object : OutputStream() {
            override fun write(value: Int) {
                writeEntered.countDown()
                check(allowWrite.await(5, TimeUnit.SECONDS)) { "write latch timed out" }
            }

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                writeEntered.countDown()
                check(allowWrite.await(5, TimeUnit.SECONDS)) { "write latch timed out" }
            }
        }

        override fun openRwAndSaveExif(handle: Uri, block: (ExifTagWriter) -> Unit) = Unit

        override fun publishPending(handle: Uri) {
            publishCalls++
            published = true
        }

        override fun deleteEntry(handle: Uri) {
            deleted += handle
        }
    }

    private class FakeScopedBackend : ScopedMediaStoreBackend<Uri> {
        override fun insertPending(displayName: String, mime: String, relativePath: String): Uri =
            Uri.parse("content://media/external/images/media/0")

        override fun openWriteStream(handle: Uri): OutputStream = ByteArrayOutputStream()

        override fun openRwAndSaveExif(handle: Uri, block: (ExifTagWriter) -> Unit) = Unit

        override fun publishPending(handle: Uri) = Unit

        override fun deleteEntry(handle: Uri) = Unit
    }

    private class BlockingCommitLegacyBackend : LegacyDirectoryBackend<Uri> {
        val commitEntered = CountDownLatch(1)
        val allowCommit = CountDownLatch(1)
        val deletedTemps = mutableListOf<String>()
        @Volatile
        var committed = false

        override fun openTempWriteStream(displayName: String): OutputStream = ByteArrayOutputStream()

        override fun applyExifToTemp(displayName: String, block: (ExifTagWriter) -> Unit) = Unit

        override fun commitTempAndAnnounce(displayName: String, mime: String): Uri {
            commitEntered.countDown()
            check(allowCommit.await(5, TimeUnit.SECONDS)) { "commit latch timed out" }
            committed = true
            return Uri.parse("content://media/external/images/media/3")
        }

        override fun deleteTemp(displayName: String) {
            deletedTemps += displayName
        }
    }

    private class BlockingWriteLegacyBackend : LegacyDirectoryBackend<Uri> {
        val writeEntered = CountDownLatch(1)
        val allowWrite = CountDownLatch(1)
        val deletedTemps = mutableListOf<String>()
        @Volatile
        var commitCalls = 0
        @Volatile
        var committed = false

        override fun openTempWriteStream(displayName: String): OutputStream = object : OutputStream() {
            override fun write(value: Int) {
                writeEntered.countDown()
                check(allowWrite.await(5, TimeUnit.SECONDS)) { "write latch timed out" }
            }

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                writeEntered.countDown()
                check(allowWrite.await(5, TimeUnit.SECONDS)) { "write latch timed out" }
            }
        }

        override fun applyExifToTemp(displayName: String, block: (ExifTagWriter) -> Unit) = Unit

        override fun commitTempAndAnnounce(displayName: String, mime: String): Uri {
            commitCalls++
            committed = true
            return Uri.parse("content://media/external/images/media/4")
        }

        override fun deleteTemp(displayName: String) {
            deletedTemps += displayName
        }
    }

    private class FakeLegacyBackend : LegacyDirectoryBackend<Uri> {
        override fun openTempWriteStream(displayName: String): OutputStream = ByteArrayOutputStream()

        override fun applyExifToTemp(displayName: String, block: (ExifTagWriter) -> Unit) = Unit

        override fun commitTempAndAnnounce(displayName: String, mime: String): Uri =
            Uri.parse("content://media/external/images/media/99")

        override fun deleteTemp(displayName: String) = Unit
    }
}
