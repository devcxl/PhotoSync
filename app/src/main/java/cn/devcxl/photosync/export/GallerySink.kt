package cn.devcxl.photosync.export

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CancellationException

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore

import androidx.exifinterface.media.ExifInterface
import timber.log.Timber

import cn.devcxl.photosync.editor.contract.ExifTagWriter
import cn.devcxl.photosync.editor.contract.GallerySink
import cn.devcxl.photosync.editor.export.AndroidExifTagAdapter

/**
 * Seam for API 29+ scoped MediaStore operations (`IS_PENDING = 1` → `"w"` stream → `"rw"`
 * seekable descriptor for [ExifInterface.saveAttributes] → `IS_PENDING = 0`).
 */
internal interface ScopedMediaStoreBackend<H : Any> {
    fun insertPending(displayName: String, mime: String, relativePath: String): H?
    fun openWriteStream(handle: H): OutputStream?
    fun openRwAndSaveExif(handle: H, block: (ExifTagWriter) -> Unit)
    fun publishPending(handle: H)
    fun deleteEntry(handle: H)
}

/**
 * Seam for API 24–28 legacy external directory operations (`.tmp` write → EXIF writeback →
 * atomic rename → MediaStore announcement).
 */
internal interface LegacyDirectoryBackend<H : Any> {
    fun openTempWriteStream(displayName: String): OutputStream
    fun applyExifToTemp(displayName: String, block: (ExifTagWriter) -> Unit)
    fun commitTempAndAnnounce(displayName: String, mime: String): H?
    fun deleteTemp(displayName: String)
}

internal fun <H : Any> saveViaScopedMediaStore(
    backend: ScopedMediaStoreBackend<H>,
    displayName: String,
    mime: String,
    relativePath: String,
    write: (OutputStream) -> Unit,
    writeExif: ((ExifTagWriter) -> Unit)?
): H? {
    val handle = try {
        backend.insertPending(displayName, mime, relativePath)
    } catch (e: RuntimeException) {
        Timber.e(e, "insertPending failed for %s", displayName)
        null
    } ?: return null

    return try {
        val stream = backend.openWriteStream(handle)
            ?: throw IOException("openWriteStream returned null")
        stream.use { out ->
            write(out)
            out.flush()
        }
        if (writeExif != null) {
            backend.openRwAndSaveExif(handle, writeExif)
        }
        backend.publishPending(handle)
        handle
    } catch (e: CancellationException) {
        cleanupPending(backend, handle, displayName)
        Timber.i(e, "saveViaScopedMediaStore cancelled for %s", displayName)
        null
    } catch (e: IOException) {
        cleanupPending(backend, handle, displayName)
        Timber.e(e, "saveViaScopedMediaStore I/O failed for %s", displayName)
        null
    } catch (e: RuntimeException) {
        cleanupPending(backend, handle, displayName)
        Timber.e(e, "saveViaScopedMediaStore runtime failure for %s", displayName)
        null
    }
}

private fun <H : Any> cleanupPending(
    backend: ScopedMediaStoreBackend<H>,
    handle: H,
    displayName: String
) {
    try {
        backend.deleteEntry(handle)
    } catch (cleanupError: RuntimeException) {
        Timber.w(cleanupError, "Failed to clean up pending gallery entry for %s", displayName)
    }
}

internal fun <H : Any> saveViaLegacyBackend(
    backend: LegacyDirectoryBackend<H>,
    displayName: String,
    mime: String,
    write: (OutputStream) -> Unit,
    writeExif: ((ExifTagWriter) -> Unit)?
): H? {
    return try {
        backend.openTempWriteStream(displayName).use { out ->
            write(out)
            out.flush()
        }
        if (writeExif != null) {
            backend.applyExifToTemp(displayName, writeExif)
        }
        backend.commitTempAndAnnounce(displayName, mime)
    } catch (e: CancellationException) {
        backend.deleteTemp(displayName)
        Timber.i(e, "saveViaLegacyBackend cancelled for %s", displayName)
        null
    } catch (e: IOException) {
        backend.deleteTemp(displayName)
        Timber.e(e, "saveViaLegacyBackend I/O failed for %s", displayName)
        null
    } catch (e: RuntimeException) {
        backend.deleteTemp(displayName)
        Timber.e(e, "saveViaLegacyBackend runtime failure for %s", displayName)
        null
    }
}

/**
 * Production [GallerySink] backed by Android [ContentResolver] and [MediaStore].
 *
 * Each save is a transaction whose pending entry (MediaStore `IS_PENDING` row or legacy `.tmp`
 * file) is tracked until it publishes. Publishing and cleanup share one lock and one state map:
 * cleanup only removes entries that are still unpublished, and an entry that published
 * successfully is detached before the lock is released, so a stale cleanup snapshot can never
 * delete a published photo.
 */
class MediaStoreGallerySink internal constructor(
    private val scopedOperations: ScopedMediaStoreBackend<Uri>,
    private val legacyOperations: LegacyDirectoryBackend<Uri>,
    private val useScoped: Boolean
) : GallerySink {

    /** Production constructor backed by the real Android ContentResolver/MediaStore. */
    constructor(contentResolver: ContentResolver) : this(
        scopedOperations = contentResolverScopedBackend(contentResolver),
        legacyOperations = contentResolverLegacyBackend(contentResolver),
        useScoped = Build.VERSION.SDK_INT >= 29
    )

    private val lock = Any()
    private val pendingScoped = mutableMapOf<Uri, PendingEntry>()
    private val pendingLegacy = mutableMapOf<String, PendingEntry>()

    private class PendingEntry {
        var published: Boolean = false
        var deleted: Boolean = false
    }

    private val scopedBackend = object : ScopedMediaStoreBackend<Uri> {
        override fun insertPending(displayName: String, mime: String, relativePath: String): Uri? =
            synchronized(lock) {
                val uri = scopedOperations.insertPending(displayName, mime, relativePath)
                if (uri != null) pendingScoped[uri] = PendingEntry()
                uri
            }

        override fun openWriteStream(handle: Uri): OutputStream? = synchronized(lock) {
            requirePublishable(handle)
            scopedOperations.openWriteStream(handle)
        }

        override fun openRwAndSaveExif(handle: Uri, block: (ExifTagWriter) -> Unit) {
            val allowed = synchronized(lock) {
                val entry = pendingScoped[handle]
                entry != null && !entry.deleted && !entry.published
            }
            if (!allowed) throw CancellationException("Scoped gallery save is no longer pending")
            scopedOperations.openRwAndSaveExif(handle, block)
        }

        override fun publishPending(handle: Uri) {
            synchronized(lock) {
                requirePublishable(handle)
                scopedOperations.publishPending(handle)
                pendingScoped[handle]?.published = true
                pendingScoped.remove(handle)
            }
        }

        override fun deleteEntry(handle: Uri) {
            val shouldDelete = synchronized(lock) {
                val entry = pendingScoped[handle] ?: return
                if (entry.deleted || entry.published) {
                    false
                } else {
                    entry.deleted = true
                    pendingScoped.remove(handle)
                    true
                }
            }
            if (shouldDelete) scopedOperations.deleteEntry(handle)
        }

        private fun requirePublishable(handle: Uri) {
            val entry = pendingScoped[handle]
            if (entry == null || entry.deleted || entry.published) {
                throw CancellationException("Scoped gallery save is no longer pending")
            }
        }
    }

    private val legacyBackend = object : LegacyDirectoryBackend<Uri> {
        override fun openTempWriteStream(displayName: String): OutputStream =
            synchronized(lock) {
                val entry = PendingEntry()
                pendingLegacy[displayName] = entry
                try {
                    legacyOperations.openTempWriteStream(displayName)
                } catch (error: Throwable) {
                    pendingLegacy.remove(displayName)
                    throw error
                }
            }

        override fun applyExifToTemp(displayName: String, block: (ExifTagWriter) -> Unit) {
            synchronized(lock) {
                requirePublishable(displayName)
                legacyOperations.applyExifToTemp(displayName, block)
            }
        }

        override fun commitTempAndAnnounce(displayName: String, mime: String): Uri? =
            synchronized(lock) {
                requirePublishable(displayName)
                val uri = legacyOperations.commitTempAndAnnounce(displayName, mime)
                pendingLegacy[displayName]?.published = true
                pendingLegacy.remove(displayName)
                uri
            }

        override fun deleteTemp(displayName: String) {
            synchronized(lock) {
                val entry = pendingLegacy[displayName] ?: return
                if (entry.deleted || entry.published) return
                entry.deleted = true
                pendingLegacy.remove(displayName)
                legacyOperations.deleteTemp(displayName)
            }
        }

        private fun requirePublishable(displayName: String) {
            val entry = pendingLegacy[displayName]
            if (entry == null || entry.deleted || entry.published) {
                throw CancellationException("Legacy gallery save is no longer pending")
            }
        }
    }

    override fun save(
        displayName: String,
        mime: String,
        write: (OutputStream) -> Unit,
        writeExif: ((ExifTagWriter) -> Unit)?
    ): Uri? {
        return if (useScoped) {
            val relativePath =
                Environment.DIRECTORY_PICTURES + "/" + GallerySink.GALLERY_DIR_NAME
            saveViaScopedMediaStore(
                backend = scopedBackend,
                displayName = displayName,
                mime = mime,
                relativePath = relativePath,
                write = write,
                writeExif = writeExif
            )
        } else {
            saveViaLegacyBackend(
                backend = legacyBackend,
                displayName = displayName,
                mime = mime,
                write = write,
                writeExif = writeExif
            )
        }
    }

    override fun cleanupPendingWrites() {
        val scopedToDelete = mutableListOf<Uri>()
        synchronized(lock) {
            val iterator = pendingScoped.entries.iterator()
            while (iterator.hasNext()) {
                val (uri, entry) = iterator.next()
                if (!entry.deleted && !entry.published) {
                    entry.deleted = true
                    scopedToDelete += uri
                    iterator.remove()
                }
            }
            val legacyIterator = pendingLegacy.entries.iterator()
            while (legacyIterator.hasNext()) {
                val (displayName, entry) = legacyIterator.next()
                if (!entry.deleted && !entry.published) {
                    entry.deleted = true
                    legacyIterator.remove()
                    try {
                        legacyOperations.deleteTemp(displayName)
                    } catch (error: RuntimeException) {
                        Timber.w(error, "Could not clean up a pending legacy export temp file")
                    }
                }
            }
        }
        scopedToDelete.forEach { uri ->
            try {
                scopedOperations.deleteEntry(uri)
            } catch (error: RuntimeException) {
                Timber.w(error, "Could not clean up a pending gallery entry")
            }
        }
    }

    private companion object {
        fun contentResolverScopedBackend(contentResolver: ContentResolver): ScopedMediaStoreBackend<Uri> =
            object : ScopedMediaStoreBackend<Uri> {
                override fun insertPending(displayName: String, mime: String, relativePath: String): Uri? {
                    if (Build.VERSION.SDK_INT < 29) return null
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                        put(MediaStore.MediaColumns.MIME_TYPE, mime)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    return contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                }

                override fun openWriteStream(handle: Uri): OutputStream? =
                    contentResolver.openOutputStream(handle, "w")

                override fun openRwAndSaveExif(handle: Uri, block: (ExifTagWriter) -> Unit) {
                    val pfd = contentResolver.openFileDescriptor(handle, "rw")
                        ?: throw IOException("openFileDescriptor(rw) returned null")
                    pfd.use { descriptor ->
                        val exif = ExifInterface(descriptor.fileDescriptor)
                        block(AndroidExifTagAdapter(exif))
                        exif.saveAttributes()
                    }
                }

                override fun publishPending(handle: Uri) {
                    if (Build.VERSION.SDK_INT < 29) return
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.IS_PENDING, 0)
                    }
                    val updated = contentResolver.update(handle, values, null, null)
                    if (updated <= 0) {
                        throw IOException("Published gallery entry disappeared before IS_PENDING=0")
                    }
                }

                override fun deleteEntry(handle: Uri) {
                    contentResolver.delete(handle, null, null)
                }
            }

        @Suppress("DEPRECATION")
        fun contentResolverLegacyBackend(contentResolver: ContentResolver): LegacyDirectoryBackend<Uri> =
            object : LegacyDirectoryBackend<Uri> {
                private fun galleryDir(): File {
                    val pictures = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_PICTURES
                    )
                    val dir = File(pictures, GallerySink.GALLERY_DIR_NAME)
                    if (!dir.exists() && !dir.mkdirs()) {
                        throw IOException("Failed to create gallery directory")
                    }
                    return dir
                }

                private fun tempFileFor(displayName: String): File =
                    File(galleryDir(), "$displayName.tmp")

                override fun openTempWriteStream(displayName: String): OutputStream =
                    FileOutputStream(tempFileFor(displayName))

                override fun applyExifToTemp(displayName: String, block: (ExifTagWriter) -> Unit) {
                    val exif = ExifInterface(tempFileFor(displayName))
                    block(AndroidExifTagAdapter(exif))
                    exif.saveAttributes()
                }

                override fun commitTempAndAnnounce(displayName: String, mime: String): Uri? {
                    val dir = galleryDir()
                    val tmpFile = File(dir, "$displayName.tmp")
                    val finalFile = File(dir, displayName)
                    if (finalFile.exists() && !finalFile.delete()) {
                        throw IOException("Could not replace existing file for $displayName")
                    }
                    if (!tmpFile.renameTo(finalFile)) {
                        throw IOException("Atomic rename from temp file failed for $displayName")
                    }
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DATA, finalFile.absolutePath)
                        put(MediaStore.MediaColumns.MIME_TYPE, mime)
                        put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    }
                    return contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                }

                override fun deleteTemp(displayName: String) {
                    val pictures = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_PICTURES
                    )
                    val tmpFile = File(File(pictures, GallerySink.GALLERY_DIR_NAME), "$displayName.tmp")
                    if (tmpFile.exists()) {
                        tmpFile.delete()
                    }
                }
            }
    }
}
