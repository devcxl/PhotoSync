package cn.devcxl.photosync.data

import android.app.Application
import android.database.sqlite.SQLiteDatabase

import androidx.room.Room

import cn.devcxl.photosync.ptp.camera.RoomCameraImportJournal

import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The 5→7 upgrade is additive: photos, their edits and the user presets survive while the
 * import journal and its publish-intent columns are added. A rollback ships a higher
 * versionCode old-stack build with the same schema 7; no downgrade path or destructive
 * migration exists.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AppDatabaseMigration5To7RoomTest {

    @Test
    fun shouldKeepPhotosEditsAndPresets_whenMigratingFromV5() {
        val context = RuntimeEnvironment.getApplication()
        val name = "migration_5_7_room_test.db"
        context.deleteDatabase(name)
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()

        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `photos` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `path` TEXT NOT NULL,
                    `name` TEXT,
                    `uri_string` TEXT,
                    `object_handle` INTEGER,
                    `created_at` INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_photos_path` ON `photos` (`path`)")
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `sync_device` (
                    `device_uuid` TEXT NOT NULL,
                    `device_name` TEXT,
                    `product_name` TEXT,
                    `manufacturer_name` TEXT,
                    `vendor_id` INTEGER,
                    `device_id` INTEGER,
                    `product_id` INTEGER,
                    `serial_number` TEXT,
                    `version` TEXT,
                    `sync_idlist_json` TEXT,
                    `is_syncing` INTEGER NOT NULL,
                    `sync_at` INTEGER,
                    `updated_at` INTEGER,
                    `created_at` INTEGER,
                    PRIMARY KEY(`device_uuid`)
                )
                """.trimIndent()
            )
            AppDatabase.MIGRATION_3_4_STATEMENTS.forEach { db.execSQL(it) }
            AppDatabase.MIGRATION_4_5_STATEMENTS.forEach { db.execSQL(it) }
            db.execSQL(
                "INSERT INTO photos (id, path, name, object_handle, created_at) " +
                    "VALUES (42, '/cache/IMG_0001.JPG', 'IMG_0001.JPG', 7, 1000)"
            )
            db.execSQL(
                "INSERT INTO photo_edits " +
                    "(id, photo_id, schema_version, graph_json, preview_cache_path, updated_at) " +
                    "VALUES (1, 42, 1, '{\"schema\":1}', '/cache/edits/42/p.jpg', 2000)"
            )
            db.execSQL(
                "INSERT INTO user_presets " +
                    "(id, name, graph_subset_json, lut_file_path, is_builtin, created_at) " +
                    "VALUES ('p1', 'Warm', '{}', NULL, 0, 3000)"
            )
            db.version = 5
        }

        val database = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(
                AppDatabase.MIGRATION_2_3,
                AppDatabase.MIGRATION_3_4,
                AppDatabase.MIGRATION_4_5,
                AppDatabase.MIGRATION_5_6,
                AppDatabase.MIGRATION_6_7,
                AppDatabase.MIGRATION_7_8,
                AppDatabase.MIGRATION_8_9,
                AppDatabase.MIGRATION_9_10,
            )
            .allowMainThreadQueries()
            .build()
        try {
            runBlocking {
                database.openHelper.writableDatabase

                assertNotNull(database.photoDao().getById(42))
                val edit = database.photoEditDao().getByPhotoId(42)
                assertEquals("{\"schema\":1}", edit?.graphJson)
                assertEquals("/cache/edits/42/p.jpg", edit?.previewCachePath)
                val preset = database.userPresetDao().getById("p1")
                assertEquals("Warm", preset?.name)
                assertEquals(false, preset?.isBuiltin)

                // The journal table exists and validates updates against exactly one row.
                val failure = runCatching {
                    RoomCameraImportJournal(database.cameraImportJobDao()).markPublishing(
                        jobKey = "missing",
                        photoPath = "/cache/IMG_0002.JPG",
                        partialPath = "/cache/.incremental/a.part",
                        bytes = 2_000,
                        digest = "abc",
                    )
                }.exceptionOrNull()
                assertEquals("camera import journal row was not updated exactly once", failure?.message)
            }
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }
}
