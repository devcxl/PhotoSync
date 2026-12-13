package cn.devcxl.photosync.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

import cn.devcxl.photosync.data.entity.PhotoEditEntity
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.ToneOps

class RoomEditStoreTest {

    private fun store(
        editDao: FakePhotoEditDao = FakePhotoEditDao(),
        cleaned: MutableList<Long> = mutableListOf(),
        livePrefs: RecordingPrefs = RecordingPrefs(),
        livePresetEnabled: () -> Boolean = { true }
    ): RoomEditStore = RoomEditStore(
        photoEditDao = editDao,
        userPresetDao = FakeUserPresetDao(),
        liveTetherPrefs = livePrefs,
        onClearPhotoEditCache = { id -> cleaned += id },
        livePresetEnabled = livePresetEnabled
    )

    @Test
    fun shouldPersistEditRecord_whenGraphIsNonIdentity() = runBlocking {
        val cleanedPhotoIds = mutableListOf<Long>()
        val store = store(cleaned = cleanedPhotoIds)

        val graph = EditGraph(tone = ToneOps(exposure = 1.25f))
        store.saveEditForPhoto(
            photoId = 42L,
            graph = graph,
            previewCachePath = "/cache/edits/42/preview.jpg"
        )

        val record = store.getEditForPhoto(42L)
            ?: throw AssertionError("Expected persisted PhotoEditRecord for photoId=42")
        assertEquals(42L, record.photoId)
        assertEquals("/cache/edits/42/preview.jpg", record.previewCachePath)
        assertTrue(record.graphJson.contains("\"exposure\":1.25"))
        assertTrue(cleanedPhotoIds.isEmpty())
    }

    @Test
    fun shouldDeleteRecordAndClearCache_whenGraphIsIdentity() = runBlocking {
        val cleanedPhotoIds = mutableListOf<Long>()
        val store = store(cleaned = cleanedPhotoIds)

        store.saveEditForPhoto(
            photoId = 42L,
            graph = EditGraph(tone = ToneOps(exposure = 0.75f)),
            previewCachePath = "/cache/edits/42/preview.jpg"
        )
        assertNotNull(store.getEditForPhoto(42L))

        store.saveEditForPhoto(
            photoId = 42L,
            graph = EditGraph(),
            previewCachePath = null
        )

        assertNull(store.getEditForPhoto(42L))
        assertEquals(listOf(42L), cleanedPhotoIds)
    }

    @Test
    fun shouldKeepANewerSchemaRowUntouched_whenSavingACurrentVersionGraph() = runBlocking {
        val dao = FakePhotoEditDao()
        val futureJson = """{"schema":99,"futureAxis":42}"""
        dao.editsByPhotoId[42L] = futureRow(futureJson)
        val cleanedPhotoIds = mutableListOf<Long>()
        val store = store(editDao = dao, cleaned = cleanedPhotoIds)

        store.saveEditForPhoto(
            photoId = 42L,
            graph = EditGraph(tone = ToneOps(exposure = 1.25f)),
            previewCachePath = "/cache/edits/42/preview.jpg"
        )

        val row = dao.editsByPhotoId.getValue(42L)
        assertEquals("the newer document must survive verbatim", futureJson, row.graphJson)
        assertEquals(99, row.schemaVersion)
        assertEquals("/cache/edits/42/future.jpg", row.previewCachePath)
        assertEquals(FUTURE_UPDATED_AT, row.updatedAt)
        assertTrue("the newer preview cache must not be invalidated", cleanedPhotoIds.isEmpty())
    }

    @Test
    fun shouldKeepANewerSchemaRow_whenTheIncomingGraphIsIdentity() = runBlocking {
        val dao = FakePhotoEditDao()
        val futureJson = """{"schema":99,"futureAxis":42}"""
        dao.editsByPhotoId[42L] = futureRow(futureJson)
        val cleanedPhotoIds = mutableListOf<Long>()
        val store = store(editDao = dao, cleaned = cleanedPhotoIds)

        store.saveEditForPhoto(photoId = 42L, graph = EditGraph(), previewCachePath = null)

        val row = dao.editsByPhotoId[42L]
        assertNotNull("an identity save must not delete a newer row", row)
        assertEquals(futureJson, row?.graphJson)
        assertEquals(99, row?.schemaVersion)
        assertTrue("nothing may be cleared for a newer row", cleanedPhotoIds.isEmpty())
    }

    @Test
    fun shouldOverwriteACurrentSchemaRow_whenSavingANewerGraph() = runBlocking {
        val dao = FakePhotoEditDao()
        val store = store(editDao = dao)

        store.saveEditForPhoto(
            photoId = 42L,
            graph = EditGraph(tone = ToneOps(exposure = 0.5f)),
            previewCachePath = "/cache/edits/42/first.jpg"
        )
        store.saveEditForPhoto(
            photoId = 42L,
            graph = EditGraph(tone = ToneOps(exposure = 1.75f)),
            previewCachePath = "/cache/edits/42/second.jpg"
        )

        val row = dao.editsByPhotoId.getValue(42L)
        assertEquals(EditGraph.CURRENT_SCHEMA_VERSION, row.schemaVersion)
        assertTrue(row.graphJson.contains("\"exposure\":1.75"))
        assertEquals("/cache/edits/42/second.jpg", row.previewCachePath)
    }

    /** A row exactly as a newer app build would have left it: schema 99 plus a field this build cannot read. */
    private fun futureRow(graphJson: String): PhotoEditEntity = PhotoEditEntity(
        id = 1L,
        photoId = 42L,
        schemaVersion = 99,
        graphJson = graphJson,
        previewCachePath = "/cache/edits/42/future.jpg",
        updatedAt = FUTURE_UPDATED_AT
    )

    @Test
    fun shouldHideThePreset_whenTheMasterSwitchIsOffAndRestoreIt_whenEnabledAgain() {
        var enabled = true
        val prefs = RecordingPrefs()
        val store = store(livePrefs = prefs, livePresetEnabled = { enabled })

        store.setLiveTetherPresetId("preset-7")
        assertEquals("preset-7", store.getLiveTetherPresetId())

        enabled = false
        assertNull("a disabled switch must not hand a preset to the ingestor", store.getLiveTetherPresetId())
        assertEquals(
            "the remembered id must survive the switch",
            "preset-7",
            prefs.getString(RoomEditStore.PREF_LIVE_TETHER_PRESET_ID, null)
        )

        val reopenedWhileDisabled = store(livePrefs = prefs, livePresetEnabled = { enabled })
        assertNull(reopenedWhileDisabled.getLiveTetherPresetId())

        enabled = true
        assertEquals("preset-7", reopenedWhileDisabled.getLiveTetherPresetId())
    }

    @Test
    fun shouldDefineForeignKeyCascadeAndUniqueIndex_whenInspectingMigration3To4Sql() {
        val statements = AppDatabase.MIGRATION_3_4_STATEMENTS
        assertEquals(3, statements.size)
        assertTrue(
            statements[0].contains(
                "FOREIGN KEY(`photo_id`) REFERENCES `photos`(`id`) ON DELETE CASCADE"
            )
        )
        assertTrue(
            statements[1].contains(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_photo_edits_photo_id` ON `photo_edits` (`photo_id`)"
            )
        )
        assertTrue(statements[2].contains("CREATE TABLE IF NOT EXISTS `user_presets`"))
    }

    private companion object {
        /** Deliberately old, so a guard that rewrites the row is visible in `updated_at` too. */
        const val FUTURE_UPDATED_AT = 1_000L
    }
}
