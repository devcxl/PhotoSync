package cn.devcxl.photosync.data

import android.app.Application
import android.database.sqlite.SQLiteDatabase

import androidx.room.Room

import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Seam under test: [AppDatabase.MIGRATION_6_7] opened through Room.
 *
 * The publish-intent columns are additive: an existing journal (including a PENDING job from a
 * previous version) survives, and new jobs can record the target/size/digest immediately.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AppDatabaseMigration6To7RoomTest {

    @Test
    fun shouldKeepTheJournalAndAddPublishColumns_whenMigratingFromV6() {
        val context = RuntimeEnvironment.getApplication()
        val name = "migration_6_7_room_test.db"
        context.deleteDatabase(name)
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()

        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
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
            AppDatabase.MIGRATION_3_4_STATEMENTS.forEach { db.execSQL(it) }
            AppDatabase.MIGRATION_4_5_STATEMENTS.forEach { db.execSQL(it) }
            AppDatabase.MIGRATION_5_6_STATEMENTS.forEach { db.execSQL(it) }
            db.execSQL(
                "INSERT INTO sync_device (device_uuid, device_name, sync_idlist_json, is_syncing, sync_at) " +
                    "VALUES ('canon-eos-r5', 'EOS R5', '1,2,3', 0, 100)"
            )
            db.execSQL(
                "INSERT INTO camera_import_jobs " +
                    "(job_key, device_key, state, media_kind, partial_path, photo_path, photo_id, " +
                    "storage_key, strong_id, folder, file_name, size_bytes, modified_at, " +
                    "occurrence_index, attempts, created_at, updated_at) " +
                    "VALUES ('old-job', 'canon-eos-r5', 'PENDING', 'JPEG', '/cache/a.part', NULL, NULL, " +
                    "'store_00010001', NULL, '/DCIM', 'IMG_0002.JPG', 2000, 700, 0, 1, 1100, 1100)"
            )
            db.execSQL(
                "INSERT INTO photos (id, path, name, created_at) " +
                    "VALUES (42, '/cache/IMG_0001.JPG', 'IMG_0001.JPG', 1000)"
            )
            db.version = 6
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

                assertNotNull(database.syncDeviceDao().getByUuid("canon-eos-r5"))
                assertNotNull(database.photoDao().getById(42))

                val old = database.cameraImportJobDao().byKey("old-job")
                assertEquals("PENDING", old?.state)
                assertEquals("IMG_0002.JPG", old?.fileName)
                assertNull(old?.publishBytes)
                assertNull(old?.publishDigest)

                database.cameraImportJobDao().markPublishing(
                    jobKey = "old-job",
                    photoPath = "/cache/IMG_0002.JPG",
                    partialPath = "/cache/.incremental/a.part",
                    bytes = 2_000,
                    digest = "abc123",
                    now = 1_200,
                )
                val publishing = database.cameraImportJobDao().byKey("old-job")
                assertEquals("PUBLISHING", publishing?.state)
                assertEquals("/cache/IMG_0002.JPG", publishing?.photoPath)
                assertEquals(2_000L, publishing?.publishBytes)
                assertEquals("abc123", publishing?.publishDigest)
            }
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }
}
