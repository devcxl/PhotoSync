package cn.devcxl.photosync.data

import java.io.File

import android.app.Application

import androidx.room.Room

import kotlinx.coroutines.runBlocking

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.data.entity.PhotoEntity
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditGraphJsonCodec
import cn.devcxl.photosync.editor.domain.ToneOps

/**
 * Seam under test: [RoomTetheredPhotoCommitter] — the ADR 0009 atomic commit of the photo row, the
 * edit row and the published preview file, plus rollback when a mask asset cannot be stored.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RoomTetheredPhotoCommitterTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var database: AppDatabase
    private lateinit var cacheDir: File
    private lateinit var filesDir: File

    @Before
    fun setUp() {
        val context: Application = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        cacheDir = temporaryFolder.newFolder("cache")
        filesDir = temporaryFolder.newFolder("files")
    }

    @After
    fun tearDown() {
        database.close()
    }

    private fun committer(targetFilesDir: File = filesDir): RoomTetheredPhotoCommitter =
        RoomTetheredPhotoCommitter(
            database = database,
            cacheDir = cacheDir,
            filesDir = targetFilesDir
        )

    private fun stagedPreview(name: String = "preview_9.jpg"): File {
        val dir = File(cacheDir, "${TetheredPhotoIngestor.STAGING_DIR_NAME}/job").apply { mkdirs() }
        return File(dir, name).apply { writeText("graded") }
    }

    private fun sourceFile(name: String = "DSC01001.ARW"): File =
        File(temporaryFolder.root, name).apply { writeText("original") }

    @Test
    fun shouldInsertPhotoEditAndPreviewTogether_whenCommitSucceeds() = runBlocking {
        val graph = EditGraph(tone = ToneOps(exposure = 0.6f, contrast = 12))
        val staged = stagedPreview()
        val source = sourceFile()
        val photo = PhotoEntity(
            path = source.absolutePath,
            name = source.name,
            uriString = null,
            objectHandle = 0x10042
        )

        val photoId = committer().commit(photo, staged, EditGraphJsonCodec.encode(graph))

        assertTrue(photoId > 0L)
        val storedPhoto = database.photoDao().getById(photoId)
        assertNotNull(storedPhoto)
        assertEquals(source.absolutePath, storedPhoto?.path)
        val edit = checkNotNull(database.photoEditDao().getByPhotoId(photoId)) {
            "the edit row must land in the same transaction"
        }
        assertEquals(graph, EditGraphJsonCodec.decode(edit.graphJson))
        val published = File(checkNotNull(edit.previewCachePath))
        assertTrue("the preview must be published under the new photo id", published.isFile)
        assertEquals("graded", published.readText())
        assertTrue("the staged file must be moved, not copied", !staged.exists())
        assertEquals(
            File(cacheDir, "edits/$photoId").canonicalPath,
            published.parentFile?.canonicalPath
        )
    }

    @Test
    fun shouldReturnNonPositiveAndKeepNoEdit_whenPhotoAlreadyExists() = runBlocking {
        val source = sourceFile("duplicate.ARW")
        val existingId = database.photoDao().insert(
            PhotoEntity(path = source.absolutePath, name = source.name, createdAt = 1L)
        )
        val staged = stagedPreview("preview_dup.jpg")
        val graphJson = EditGraphJsonCodec.encode(EditGraph(tone = ToneOps(contrast = 5)))

        val result = committer().commit(
            PhotoEntity(path = source.absolutePath, name = source.name),
            staged,
            graphJson
        )

        assertTrue("a duplicate path must report a non-positive id", result <= 0L)
        assertNull("no edit row may be written for the duplicate", database.photoEditDao().getByPhotoId(existingId))
        assertTrue("the committer must not consume the staged preview on a duplicate", staged.isFile)
    }

    @Test
    fun shouldRollBackThePhotoRow_whenTheSubjectMaskCannotBeStored() = runBlocking {
        val blockedFilesDir = File(temporaryFolder.root, "not-a-directory").apply {
            writeText("blocked")
        }
        val source = sourceFile("mask_failure.ARW")
        val graph = EditGraph(tone = ToneOps(contrast = 8))
        val staged = stagedPreview("preview_mask.jpg")

        var failure: Throwable? = null
        try {
            committer(blockedFilesDir).commitWithSubject(
                PhotoEntity(path = source.absolutePath, name = source.name),
                staged,
                EditGraphJsonCodec.encode(graph),
                byteArrayOf(1, 2, 3)
            )
        } catch (expected: SubjectMaskUnavailableException) {
            failure = expected
        }

        assertNotNull("a failing mask store must abort the commit", failure)
        assertNull(
            "the photo row must roll back with its mask failure",
            database.photoDao().getByPath(source.absolutePath)
        )
        assertTrue(
            "no edit row may remain after the rollback",
            database.photoEditDao().getAllEdits().isEmpty()
        )
        assertTrue("the staged preview must survive a failed transaction", staged.isFile)
    }
}
