package cn.devcxl.photosync.data

import android.app.Application
import android.database.sqlite.SQLiteDatabase

import androidx.room.Room

import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.ptp.camera.CameraImportJobState
import cn.devcxl.photosync.ptp.camera.CameraMediaKind
import cn.devcxl.photosync.ptp.camera.RoomCameraImportJournal

/** Schema 9 -> 10 adds object_format to the durable import journal descriptor. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AppDatabaseMigration9To10RoomTest {

    @Test
    fun shouldKeepOldJobsWithNullFormat_andPersistFormatOnUpdate_whenMigratingFromV9() {
        val context = RuntimeEnvironment.getApplication()
        val name = "migration_9_10_room_test.db"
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
            AppDatabase.MIGRATION_6_7_STATEMENTS.forEach { db.execSQL(it) }
            AppDatabase.MIGRATION_7_8_STATEMENTS.forEach { db.execSQL(it) }
            AppDatabase.MIGRATION_8_9_STATEMENTS.forEach { db.execSQL(it) }
            db.execSQL(
                "INSERT INTO camera_import_jobs " +
                    "(job_key, device_key, state, media_kind, partial_path, photo_path, photo_id, " +
                    "storage_key, strong_id, folder, file_name, size_bytes, modified_at, " +
                    "occurrence_index, attempts, created_at, updated_at) " +
                    "VALUES ('old-job', 'canon-eos-r5', 'PENDING', 'JPEG', NULL, NULL, NULL, " +
                    "'/store_00010001', 'ptp-handle:7', '/DCIM', 'IMG_0007.JPG', 100, 50, 0, 0, 90, 90)"
            )
            db.version = 9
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
                val journal = RoomCameraImportJournal(database.cameraImportJobDao(), clock = { 100 })
                val old = journal.job("old-job")!!
                assertEquals(CameraImportJobState.PENDING, old.state)
                assertNull(old.key.descriptor.objectFormat)

                journal.updateDescriptor(
                    "old-job",
                    SyncObjectDescriptor(
                        storageKey = "/store_00010001",
                        strongId = "ptp-handle:7",
                        folder = "/DCIM",
                        fileName = "IMG_0007.JPG",
                        sizeBytes = 100,
                        modifiedAtEpochSeconds = 50,
                        objectFormat = 0x3801,
                    ),
                )
                val updated = journal.job("old-job")!!
                assertEquals(CameraMediaKind.JPEG, updated.mediaKind)
                assertEquals(0x3801, updated.key.descriptor.objectFormat)
                assertEquals("IMG_0007.JPG", updated.key.descriptor.fileName)
            }
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }
}
