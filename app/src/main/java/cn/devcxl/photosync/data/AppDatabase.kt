package cn.devcxl.photosync.data

import android.content.Context

import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

import cn.devcxl.photosync.data.entity.PhotoEditEntity
import cn.devcxl.photosync.data.entity.PhotoEntity
import cn.devcxl.photosync.data.entity.SyncDevice
import cn.devcxl.photosync.data.entity.SyncPendingEntryEntity
import cn.devcxl.photosync.data.entity.SyncRecordEntryEntity
import cn.devcxl.photosync.data.entity.SyncRecordStateEntity
import cn.devcxl.photosync.data.entity.UserPresetEntity

/**
 * The app database.
 *
 * Rollback contract: going back to the old PTP stack ships a **higher versionCode build with
 * the same schema**; there is deliberately no 5→4 downgrade and no destructive fallback. A
 * database that cannot be migrated makes Room fail loudly instead of dropping tables, so a
 * version mistake can never wipe a user's photos or sync records. Every upgrade path is an
 * additive migration.
 *
 * @author devcxl
 */
@Database(
    entities = [
        SyncDevice::class,
        PhotoEntity::class,
        PhotoEditEntity::class,
        UserPresetEntity::class,
        SyncRecordStateEntity::class,
        SyncRecordEntryEntity::class,
        SyncPendingEntryEntity::class
    ],
    version = 5,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun syncDeviceDao(): SyncDeviceDao

    abstract fun photoDao(): PhotoDao

    abstract fun photoEditDao(): PhotoEditDao

    abstract fun userPresetDao(): UserPresetDao

    /** The new stack's own bookkeeping; see `data/sync/SyncLedger.kt` for the boundary. */
    abstract fun syncRecordDao(): SyncRecordDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        /**
         * Adds the PTP object handle recorded with each imported photo.
         */
        internal val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE photos ADD COLUMN object_handle INTEGER")
            }
        }

        internal val MIGRATION_3_4_STATEMENTS = listOf(
            """
            CREATE TABLE IF NOT EXISTS `photo_edits` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `photo_id` INTEGER NOT NULL,
                `schema_version` INTEGER NOT NULL,
                `graph_json` TEXT NOT NULL,
                `preview_cache_path` TEXT,
                `updated_at` INTEGER NOT NULL,
                FOREIGN KEY(`photo_id`) REFERENCES `photos`(`id`) ON DELETE CASCADE
            )
            """.trimIndent(),
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_photo_edits_photo_id` ON `photo_edits` (`photo_id`)",
            """
            CREATE TABLE IF NOT EXISTS `user_presets` (
                `id` TEXT PRIMARY KEY NOT NULL,
                `name` TEXT NOT NULL,
                `graph_subset_json` TEXT NOT NULL,
                `lut_file_path` TEXT,
                `is_builtin` INTEGER NOT NULL,
                `created_at` INTEGER NOT NULL
            )
            """.trimIndent()
        )

        /**
         * Adds non-destructive `photo_edits` (with cascade delete on `photos.id`) and
         * `user_presets` tables.
         */
        internal val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_3_4_STATEMENTS.forEach { sql -> db.execSQL(sql) }
            }
        }

        /**
         * Adds the new stack's per-device bookkeeping.
         *
         * Plain `CREATE TABLE IF NOT EXISTS` statements only: the legacy `sync_device` row and
         * every photo stay exactly as they are, so an upgrade is additive and a rollback still
         * finds the old record intact.
         */
        internal val MIGRATION_4_5_STATEMENTS = listOf(
            """
            CREATE TABLE IF NOT EXISTS `sync_record_state` (
                `device_uuid` TEXT NOT NULL,
                `format_version` INTEGER NOT NULL,
                `reconciled_at` INTEGER NOT NULL,
                PRIMARY KEY(`device_uuid`)
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS `sync_record_entries` (
                `row_key` TEXT NOT NULL,
                `device_uuid` TEXT NOT NULL,
                `format_version` INTEGER NOT NULL,
                `storage_key` TEXT,
                `strong_id` TEXT,
                `folder` TEXT,
                `file_name` TEXT,
                `size_bytes` INTEGER,
                `modified_at` INTEGER,
                `occurrence_index` INTEGER NOT NULL,
                `kind` TEXT NOT NULL,
                `recorded_at` INTEGER NOT NULL,
                `source` TEXT NOT NULL,
                `stale` INTEGER NOT NULL,
                PRIMARY KEY(`row_key`)
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS `index_sync_record_entries_device_uuid` " +
                "ON `sync_record_entries` (`device_uuid`)",
            """
            CREATE TABLE IF NOT EXISTS `sync_pending_entries` (
                `row_key` TEXT NOT NULL,
                `device_uuid` TEXT NOT NULL,
                `format_version` INTEGER NOT NULL,
                `storage_key` TEXT,
                `strong_id` TEXT,
                `folder` TEXT,
                `file_name` TEXT,
                `size_bytes` INTEGER,
                `modified_at` INTEGER,
                `occurrence_index` INTEGER NOT NULL,
                `reason` TEXT NOT NULL,
                `queued_at` INTEGER NOT NULL,
                PRIMARY KEY(`row_key`)
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS `index_sync_pending_entries_device_uuid` " +
                "ON `sync_pending_entries` (`device_uuid`)"
        )

        internal val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_4_5_STATEMENTS.forEach { sql -> db.execSQL(sql) }
            }
        }

        @JvmStatic
        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "photosync.db"
                )
                    .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
