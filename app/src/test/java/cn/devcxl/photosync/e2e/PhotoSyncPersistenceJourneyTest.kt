package cn.devcxl.photosync.e2e

import java.io.File

import android.app.Application
import android.content.Context

import androidx.room.Room

import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.data.AppDatabase
import cn.devcxl.photosync.data.RoomEditStore
import cn.devcxl.photosync.data.entity.PhotoEntity
import cn.devcxl.photosync.editor.contract.UserPresetRecord
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditGraphJsonCodec
import cn.devcxl.photosync.editor.domain.ToneOps
import cn.devcxl.photosync.gallery.PreviewDisplaySource
import cn.devcxl.photosync.gallery.clearPhotoEditCacheDir
import cn.devcxl.photosync.gallery.isPhotoMarkedEdited
import cn.devcxl.photosync.gallery.resolvePreviewDisplayDecision
import cn.devcxl.photosync.gallery.resolveGalleryViewerMode
import cn.devcxl.photosync.adapter.PhotoViewerMode

/**
 * PR-level Robolectric journey across the gallery persistence seam.
 *
 * Covers the production path without an emulator: real Room in-memory database + [RoomEditStore]
 * save/reopen, gallery preview resolution, preset + LiveTetherPreset persistence, and the
 * foreign-key cascade cleanup when a photo is deleted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PhotoSyncPersistenceJourneyTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var store: RoomEditStore
    private val cleanedPhotoIds = mutableListOf<Long>()

    private fun openJourney() {
        context = RuntimeEnvironment.getApplication()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        // A fresh prefs file per test represents the process restart boundary.
        val prefs = context.getSharedPreferences("e2e_editor_prefs_${System.nanoTime()}", Context.MODE_PRIVATE)
        store = RoomEditStore(
            photoEditDao = database.photoEditDao(),
            userPresetDao = database.userPresetDao(),
            liveTetherPrefs = prefs,
            onClearPhotoEditCache = { photoId ->
                cleanedPhotoIds += photoId
                clearPhotoEditCacheDir(File(temporaryFolder.root, "cache"), photoId)
            }
        )
    }

    @Test
    fun shouldPersistEditPresetAndShowEditedPreview_whenJourneyReopens() = runBlocking {
        openJourney()
        try {
            val original = File(temporaryFolder.root, "DSC0001.jpg").apply { writeText("original") }
            val photoId = database.photoDao().insert(
                PhotoEntity(path = original.absolutePath, name = original.name, createdAt = 1L)
            )
            val previewDir = File(temporaryFolder.root, "cache/edits/$photoId").apply { mkdirs() }
            val preview = File(previewDir, "preview_1.jpg").apply { writeText("edited") }

            // 1. Edit + save preview.
            val graph = EditGraph(tone = ToneOps(exposure = 0.8f, contrast = 14))
            store.saveEditForPhoto(photoId, graph, preview.absolutePath)

            // 2. Reopen through a new store over the same database/prefs (simulates reopening the app).
            val reopened = RoomEditStore(
                photoEditDao = database.photoEditDao(),
                userPresetDao = database.userPresetDao(),
                liveTetherPrefs = context.getSharedPreferences(
                    "e2e_editor_prefs_reopen_${System.nanoTime()}",
                    Context.MODE_PRIVATE
                ),
                onClearPhotoEditCache = { cleanedPhotoIds += it }
            )
            val record = reopened.getEditForPhoto(photoId)
            assertNotNull("saved edit must survive the reopen", record)
            val decoded = EditGraphJsonCodec.decode(record!!.graphJson)
            assertNotNull("stored graph JSON must decode", decoded)
            assertEquals(0.8f, decoded!!.tone.exposure, 1e-4f)
            assertEquals(14, decoded.tone.contrast)
            assertEquals(preview.absolutePath, record.previewCachePath)

            val entity = database.photoDao().getById(photoId)!!
            val editedMap = mapOf(photoId to record)
            val decision = resolvePreviewDisplayDecision(entity, editedMap)
            assertEquals(PreviewDisplaySource.EDITED, decision.source)
            assertEquals(preview.absolutePath, decision.previewPath)
            assertTrue(isPhotoMarkedEdited(entity, editedMap))
            assertEquals(PhotoViewerMode.PHOTO_VIEW, resolveGalleryViewerMode(entity, editedMap, isJpeg = true))

            // 3. User preset + LiveTetherPreset persist independently of the edited photo.
            val preset = UserPresetRecord(
                id = "user_journey",
                name = "Journey Look",
                graphSubsetJson = EditGraphJsonCodec.encode(graph),
                isBuiltin = false
            )
            reopened.savePreset(preset)
            reopened.setLiveTetherPresetId(preset.id)
            assertEquals("Journey Look", reopened.getPreset(preset.id)?.name)
            assertEquals(preset.id, reopened.getLiveTetherPresetId())

            // Resetting the edit clears the row through the store's identity path.
            reopened.saveEditForPhoto(photoId, EditGraph(), previewCachePath = null)
            assertNull(reopened.getEditForPhoto(photoId))
            assertTrue("identity save must clean the edit cache", cleanedPhotoIds.contains(photoId))
            assertFalse(cleanedPhotoIds.isEmpty())
        } finally {
            database.close()
        }
    }

    @Test
    fun shouldCascadeDeleteEditRowAndCleanPreview_whenPhotoIsDeleted() = runBlocking {
        openJourney()
        try {
            val original = File(temporaryFolder.root, "DSC0002.jpg").apply { writeText("original") }
            val photoId = database.photoDao().insert(
                PhotoEntity(path = original.absolutePath, name = original.name, createdAt = 2L)
            )
            val previewDir = File(temporaryFolder.root, "cache/edits/$photoId").apply { mkdirs() }
            val preview = File(previewDir, "preview_1.jpg").apply { writeText("edited") }
            store.saveEditForPhoto(
                photoId,
                EditGraph(tone = ToneOps(exposure = 0.5f)),
                preview.absolutePath
            )
            assertNotNull(store.getEditForPhoto(photoId))

            val entity = database.photoDao().getById(photoId)!!
            database.photoDao().delete(entity)

            assertNull("photo_edits row must cascade-delete with its parent photo", store.getEditForPhoto(photoId))
            clearPhotoEditCacheDir(File(temporaryFolder.root, "cache"), photoId)
            assertFalse("preview cache directory must be removable after deletion", preview.parentFile!!.exists())
        } finally {
            database.close()
        }
    }
}
