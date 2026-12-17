package cn.devcxl.photosync.data

import android.app.Application
import android.database.sqlite.SQLiteDatabase

import androidx.room.Room

import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Verifies Room schema upgrades to v11 from both the v0.4.0 production schema (v4) and the
 * development schema (v10) that held the retired experimental gphoto2 tables.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AppDatabaseMigrationTo11RoomTest {

    @Test
    fun shouldPreserveExistingData_whenMigratingFromV4ToV11() {
        val context = RuntimeEnvironment.getApplication()
        val name = "migration_4_11_room_test.db"
        context.deleteDatabase(name)
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()

        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            createV4Schema(db)
            db.execSQL(
                "INSERT INTO `sync_device` (`device_uuid`, `device_name`, `sync_idlist_json`, `is_syncing`, `sync_at`) " +
                    "VALUES ('cam-1', 'EOS R5', '101,102', 0, 1700000000000)"
            )
            db.execSQL(
                "INSERT INTO `photos` (`id`, `path`, `name`, `object_handle`, `created_at`) " +
                    "VALUES (1, '/cache/IMG_0001.JPG', 'IMG_0001.JPG', 101, 1700000000000)"
            )
            db.version = 4
        }

        val database = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            runBlocking {
                val device = database.syncDeviceDao().getByUuid("cam-1")
                val photo = database.photoDao().getById(1L)
                assertNotNull(device)
                assertEquals("101,102", device?.syncIdList)
                assertNotNull(photo)
                assertEquals("IMG_0001.JPG", photo?.name)
            }
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun shouldDropRetiredGphoto2TablesAndPreservePhotos_whenMigratingFromV10ToV11() {
        val context = RuntimeEnvironment.getApplication()
        val name = "migration_10_11_room_test.db"
        context.deleteDatabase(name)
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()

        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            createV4Schema(db)
            db.execSQL("CREATE TABLE `sync_record_state` (`device_uuid` TEXT NOT NULL PRIMARY KEY)")
            db.execSQL("CREATE TABLE `sync_record_entries` (`row_key` TEXT NOT NULL PRIMARY KEY)")
            db.execSQL("CREATE TABLE `sync_pending_entries` (`row_key` TEXT NOT NULL PRIMARY KEY)")
            db.execSQL("CREATE TABLE `camera_import_jobs` (`job_key` TEXT NOT NULL PRIMARY KEY)")
            db.execSQL(
                "INSERT INTO `photos` (`id`, `path`, `name`, `object_handle`, `created_at`) " +
                    "VALUES (7, '/cache/IMG_0007.ARW', 'IMG_0007.ARW', 77, 1700000000000)"
            )
            db.version = 10
        }

        val database = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            runBlocking {
                val photo = database.photoDao().getById(7L)
                assertNotNull(photo)
                assertEquals(77, photo?.objectHandle)

                val sqlite = database.openHelper.readableDatabase
                val retiredTables = listOf(
                    "sync_record_state",
                    "sync_record_entries",
                    "sync_pending_entries",
                    "camera_import_jobs",
                )
                for (table in retiredTables) {
                    sqlite.query(
                        "SELECT name FROM sqlite_master WHERE type='table' AND name=?",
                        arrayOf(table),
                    ).use { cursor ->
                        assertFalse("expected $table to be dropped", cursor.moveToFirst())
                    }
                }
            }
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    private fun createV4Schema(db: SQLiteDatabase) {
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
        AppDatabase.MIGRATION_3_4_STATEMENTS.forEach { sql -> db.execSQL(sql) }
    }
}
