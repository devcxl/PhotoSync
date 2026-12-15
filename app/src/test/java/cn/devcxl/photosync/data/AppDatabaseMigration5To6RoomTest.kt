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

import cn.devcxl.photosync.data.entity.CameraImportJobEntity

/**
 * Seam under test: [AppDatabase.MIGRATION_5_6] opened through Room.
 *
 * The import journal is additive: an upgrading user keeps the legacy sync row and every photo,
 * and the new table is usable immediately so the polling loop can start journaling.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AppDatabaseMigration5To6RoomTest {

    @Test
    fun shouldKeepLegacyRowsAndAddTheImportJournal_whenMigratingFromV5() {
        val context = RuntimeEnvironment.getApplication()
        val name = "migration_5_6_room_test.db"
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
            db.execSQL(
                "INSERT INTO sync_device (device_uuid, device_name, sync_idlist_json, is_syncing, sync_at) " +
                    "VALUES ('canon-eos-r5', 'EOS R5', '1,2,3', 0, 100)"
            )
            db.execSQL(
                "INSERT INTO photos (id, path, name, created_at) " +
                    "VALUES (42, '/cache/IMG_0001.JPG', 'IMG_0001.JPG', 1000)"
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

                val legacy = database.syncDeviceDao().getByUuid("canon-eos-r5")
                assertNotNull(legacy)
                assertEquals("1,2,3", legacy?.syncIdList)
                assertNotNull(database.photoDao().getById(42))
                assertNull(database.cameraImportJobDao().byKey("job-1"))

                database.cameraImportJobDao().insert(
                    CameraImportJobEntity(
                        jobKey = "job-1",
                        deviceKey = "canon-eos-r5",
                        state = CameraImportJobEntity.STATE_PENDING,
                        mediaKind = "JPEG",
                        partialPath = "/cache/.incremental/a.part",
                        photoPath = null,
                        photoId = null,
                        publishBytes = null,
                        publishDigest = null,
                        storageKey = "store_00010001",
                        strongId = null,
                        folder = "/DCIM",
                        fileName = "IMG_0002.JPG",
                        sizeBytes = 2_000,
                        modifiedAt = 700,
                        occurrenceIndex = 0,
                        attempts = 0,
                        createdAt = 1_100,
                        updatedAt = 1_100,
                    )
                )

                val job = database.cameraImportJobDao().byKey("job-1")
                assertEquals("canon-eos-r5", job?.deviceKey)
                assertEquals("IMG_0002.JPG", job?.fileName)
            }
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }
}
