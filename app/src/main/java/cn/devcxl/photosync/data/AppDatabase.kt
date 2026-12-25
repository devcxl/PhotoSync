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
import cn.devcxl.photosync.data.entity.UserPresetEntity

/**
 * The app database.
 *
 * Schema versions 5 through 10 existed only on development builds for the retired experimental
 * libgphoto2 sync ledger and import journal. Version 11 drops those unused tables while leaving
 * `sync_device`, `photos`, `photo_edits` and `user_presets` intact so both v0.4.0 (v4) users and
 * development installs (v5..v10) upgrade cleanly without losing data.
 *
 * @author devcxl
 */
@Database(
    entities = [
        SyncDevice::class,
        PhotoEntity::class,
        PhotoEditEntity::class,
        UserPresetEntity::class,
    ],
    version = 12,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun syncDeviceDao(): SyncDeviceDao

    abstract fun photoDao(): PhotoDao

    abstract fun photoEditDao(): PhotoEditDao

    abstract fun userPresetDao(): UserPresetDao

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

        internal val RETIRE_GPHOTO2_TABLES_STATEMENTS = listOf(
            "DROP TABLE IF EXISTS `sync_record_state`",
            "DROP TABLE IF EXISTS `sync_record_entries`",
            "DROP TABLE IF EXISTS `sync_pending_entries`",
            "DROP TABLE IF EXISTS `camera_import_jobs`",
        )

        private fun retireGphoto2Migration(startVersion: Int): Migration =
            object : Migration(startVersion, 11) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    RETIRE_GPHOTO2_TABLES_STATEMENTS.forEach { sql -> db.execSQL(sql) }
                }
            }

        /** Direct upgrades from v0.4.0 (v4) and any v5..v10 dev schema to v11. */
        internal val MIGRATION_4_11 = retireGphoto2Migration(4)
        internal val MIGRATION_5_11 = retireGphoto2Migration(5)
        internal val MIGRATION_6_11 = retireGphoto2Migration(6)
        internal val MIGRATION_7_11 = retireGphoto2Migration(7)
        internal val MIGRATION_8_11 = retireGphoto2Migration(8)
        internal val MIGRATION_9_11 = retireGphoto2Migration(9)
        internal val MIGRATION_10_11 = retireGphoto2Migration(10)

        /** Adds the nullable cloud prompt-template reference to user presets (idempotent). */
        internal val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                if (!hasColumn(db, "user_presets", "cloud_template_id")) {
                    db.execSQL(
                        "ALTER TABLE `user_presets` ADD COLUMN `cloud_template_id` TEXT"
                    )
                }
            }
        }

        private fun hasColumn(db: SupportSQLiteDatabase, table: String, column: String): Boolean {
            db.query("PRAGMA table_info(`$table`)").use { cursor ->
                val nameIndex = cursor.getColumnIndex("name")
                if (nameIndex < 0) return false
                while (cursor.moveToNext()) {
                    if (cursor.getString(nameIndex) == column) return true
                }
            }
            return false
        }

        internal val ALL_MIGRATIONS: Array<Migration> = arrayOf(
            MIGRATION_2_3,
            MIGRATION_3_4,
            MIGRATION_4_11,
            MIGRATION_5_11,
            MIGRATION_6_11,
            MIGRATION_7_11,
            MIGRATION_8_11,
            MIGRATION_9_11,
            MIGRATION_10_11,
            MIGRATION_11_12,
        )

        @JvmStatic
        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "photosync.db"
                )
                    .addMigrations(*ALL_MIGRATIONS)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
