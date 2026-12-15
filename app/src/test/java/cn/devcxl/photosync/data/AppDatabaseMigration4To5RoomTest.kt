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

import cn.devcxl.photosync.data.sync.RoomSyncRecordStore
import cn.devcxl.photosync.data.sync.SyncLedger
import cn.devcxl.photosync.data.sync.SyncLedgerEntry
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordEntryKind
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.SyncRecordKeys
import cn.devcxl.photosync.data.sync.SyncRecordsLoad

/**
 * Seam under test: [AppDatabase.MIGRATION_4_5] opened through Room.
 *
 * The upgrade must be additive: the legacy `sync_device` row and every photo survive, and
 * the new record tables are usable immediately. Room also validates the new tables against
 * their entities, so a handwritten column that drifts from the entity fails here instead of
 * on a user's device.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AppDatabaseMigration4To5RoomTest {

    @Test
    fun shouldKeepLegacyRowsAndAddRecordTables_whenMigratingFromV4() {
        val context = RuntimeEnvironment.getApplication()
        val name = "migration_4_5_room_test.db"
        context.deleteDatabase(name)
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()

        // Pre-create the exact v4 schema (v3 tables plus the 3→4 additions) and stamp version 4.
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
            AppDatabase.MIGRATION_3_4_STATEMENTS.forEach { sql -> db.execSQL(sql) }
            db.execSQL(
                "INSERT INTO sync_device (device_uuid, device_name, sync_idlist_json, is_syncing, sync_at) " +
                    "VALUES ('canon-eos-r5', 'EOS R5', '1,2,3', 0, 100)"
            )
            db.execSQL(
                "INSERT INTO photos (id, path, name, object_handle, created_at) " +
                    "VALUES (42, '/cache/IMG_0001.JPG', 'IMG_0001.JPG', 7, 1000)"
            )
            db.version = 4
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
                assertEquals(100L, legacy?.syncAt)

                val photo = database.photoDao().getById(42)
                assertNotNull(photo)
                assertEquals("IMG_0001.JPG", photo?.name)
                assertEquals(7, photo?.objectHandle)

                assertNull(database.syncRecordDao().state("canon-eos-r5"))

                val store = RoomSyncRecordStore(database.syncRecordDao())
                val key = SyncRecordKey(
                    descriptor = SyncObjectDescriptor(
                        storageKey = "store_00010001",
                        strongId = "id-1",
                        folder = "/DCIM/100CANON",
                        fileName = "IMG_0002.JPG",
                        sizeBytes = 2_000,
                        modifiedAtEpochSeconds = 700,
                    )
                )
                store.save(
                    SyncLedger(
                        deviceKey = "canon-eos-r5",
                        entries = listOf(SyncLedgerEntry(key, SyncRecordEntryKind.IMPORTED, 1_100, "test")),
                    )
                )
                assertEquals(
                    key,
                    (store.load("canon-eos-r5") as SyncRecordsLoad.Loaded).ledger.entries.single().key,
                )
                assertEquals(64, SyncRecordKeys.rowKey("canon-eos-r5", key).length)
            }
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }
}
