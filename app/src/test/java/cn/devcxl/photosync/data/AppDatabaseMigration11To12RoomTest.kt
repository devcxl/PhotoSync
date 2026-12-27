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

/**
 * Verifies Room v11 -> v12 adds the nullable `user_presets.cloud_template_id` column without
 * touching existing preset rows, and tolerates a repeated migration on a database that already has
 * the column.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AppDatabaseMigration11To12RoomTest {

    @Test
    fun shouldAddNullableColumnAndPreservePresets_whenMigratingFromV11ToV12() {
        val context = RuntimeEnvironment.getApplication()
        val name = "migration_11_12_room_test.db"
        context.deleteDatabase(name)
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()

        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            createV11Schema(db)
            db.execSQL(
                "INSERT INTO `user_presets` (`id`, `name`, `graph_subset_json`, `lut_file_path`, " +
                    "`is_builtin`, `created_at`) VALUES ('user_1', 'My Look', '{\"schema\":2}', NULL, 0, 123)"
            )
            db.execSQL(
                "INSERT INTO `user_presets` (`id`, `name`, `graph_subset_json`, `lut_file_path`, " +
                    "`is_builtin`, `created_at`) VALUES ('builtin_clean_portrait', 'Clean', '{\"schema\":2}', NULL, 1, 1)"
            )
            db.version = 11
        }

        val database = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            runBlocking {
                val migrated = database.userPresetDao().getById("user_1")
                assertEquals("My Look", migrated?.name)
                assertEquals("{\"schema\":2}", migrated?.graphSubsetJson)
                assertNull(migrated?.cloudTemplateId)
                val builtin = database.userPresetDao().getById("builtin_clean_portrait")
                assertNull(builtin?.cloudTemplateId)
            }
            val columns = columnsOf(database, "user_presets")
            assertTrue(columns.contains("cloud_template_id"))
            val cloudColumn = columnInfo(database, "user_presets", "cloud_template_id")
            assertEquals("0", cloudColumn["notnull"])
            assertEquals("TEXT", cloudColumn["type"])
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun shouldSucceed_whenMigratingAV11DatabaseThatAlreadyHasTheColumn() {
        val context = RuntimeEnvironment.getApplication()
        val name = "migration_11_12_idempotent_test.db"
        context.deleteDatabase(name)
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()

        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            createV11Schema(db)
            db.execSQL("ALTER TABLE `user_presets` ADD COLUMN `cloud_template_id` TEXT")
            db.execSQL(
                "INSERT INTO `user_presets` (`id`, `name`, `graph_subset_json`, `lut_file_path`, " +
                    "`is_builtin`, `cloud_template_id`, `created_at`) " +
                    "VALUES ('user_1', 'Existing', '{\"schema\":2}', NULL, 0, 'tpl_a', 123)"
            )
            db.version = 11
        }

        val database = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            runBlocking {
                assertEquals("tpl_a", database.userPresetDao().getById("user_1")?.cloudTemplateId)
            }
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    private fun columnsOf(db: androidx.room.RoomDatabase, table: String): Set<String> {
        val result = mutableSetOf<String>()
        db.openHelper.readableDatabase.query("PRAGMA table_info(`$table`)").use { cursor ->
            val nameIndex = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) result += cursor.getString(nameIndex)
        }
        return result
    }

    private fun columnInfo(
        db: androidx.room.RoomDatabase,
        table: String,
        column: String
    ): Map<String, String> {
        val result = mutableMapOf<String, String>()
        db.openHelper.readableDatabase.query("PRAGMA table_info(`$table`)").use { cursor ->
            val nameIndex = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                if (cursor.getString(nameIndex) == column) {
                    for (index in 0 until cursor.columnCount) {
                        result[cursor.getColumnName(index)] = cursor.getString(index)
                    }
                    break
                }
            }
        }
        return result
    }

    private fun createV11Schema(db: SQLiteDatabase) {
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
