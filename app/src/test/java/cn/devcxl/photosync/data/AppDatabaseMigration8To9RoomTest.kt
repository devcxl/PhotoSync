package cn.devcxl.photosync.data

import android.app.Application
import android.database.sqlite.SQLiteDatabase

import androidx.room.Room

import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

/** Schema 8 -> 9 adds the photo-row association used by safe camera deletion. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AppDatabaseMigration8To9RoomTest {

    @Test
    fun shouldPreserveOldRowsAsUnassociatedAndRoundTripPhotoId_whenMigratingFromV8() {
        val context = RuntimeEnvironment.getApplication()
        val name = "migration_8_9_room_test.db"
        context.deleteDatabase(name)
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()
        val device = "canon-eos-r5"
        val oldKey = SyncRecordKey(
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
        val oldRowKey = SyncRecordKeys.rowKey(device, oldKey)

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
            db.execSQL(
                "INSERT INTO sync_record_state (device_uuid, format_version, reconciled_at) " +
                    "VALUES ('$device', 1, 80)"
            )
            db.execSQL(
                "INSERT INTO sync_record_entries " +
                    "(row_key, device_uuid, format_version, storage_key, strong_id, folder, file_name, " +
                    "size_bytes, modified_at, object_format, occurrence_index, kind, recorded_at, " +
                    "source, stale) " +
                    "VALUES ('$oldRowKey', '$device', 1, '/store_00010001', 'ptp-handle:7', '/DCIM', " +
                    "'IMG_0007.JPG', 100, 50, 14337, 0, 'IMPORTED', 80, 'incremental_import', 0)"
            )
            db.version = 8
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
                val store = RoomSyncRecordStore(database.syncRecordDao(), clock = { 100 })
                val old = (store.load(device) as SyncRecordsLoad.Loaded).ledger.entries.single()
                assertNull(old.photoId)
                assertEquals("IMG_0007.JPG", old.key.descriptor.fileName)
                assertTrue(old.kind == SyncRecordEntryKind.IMPORTED)

                val linkedKey = SyncObjectDescriptor(
                    storageKey = "/store_00010001",
                    strongId = "ptp-handle:8",
                    folder = "/DCIM",
                    fileName = "IMG_0008.JPG",
                    sizeBytes = 200,
                    modifiedAtEpochSeconds = 60,
                    objectFormat = 0x3801,
                )
                store.save(
                    SyncLedger(
                        deviceKey = device,
                        entries = listOf(
                            SyncLedgerEntry(
                                SyncRecordKey(linkedKey),
                                SyncRecordEntryKind.IMPORTED,
                                90,
                                "test",
                                photoId = 42L,
                            ),
                        ),
                    ),
                )
                val reloaded = (store.load(device) as SyncRecordsLoad.Loaded).ledger
                assertEquals(
                    42L,
                    reloaded.entries.single { it.key.descriptor.fileName == "IMG_0008.JPG" }.photoId,
                )
            }
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }
}
