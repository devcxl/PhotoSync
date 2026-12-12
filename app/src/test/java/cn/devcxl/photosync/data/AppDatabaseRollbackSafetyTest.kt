package cn.devcxl.photosync.data

import android.app.Application
import android.database.sqlite.SQLiteDatabase

import androidx.room.Room

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Pins the rollback contract of the app database.
 *
 * Rolling back to the old stack ships a **higher versionCode build with the same schema**.
 * There is deliberately no 5→4 downgrade and no destructive fallback: a database this build
 * cannot migrate must make Room fail loudly, never drop tables. These tests prove the file
 * survives an impossible open, which is what "no wipe" means in practice.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AppDatabaseRollbackSafetyTest {

    private fun createDatabase(name: String, version: Int, probeValue: String) {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(name)
        val path = context.getDatabasePath(name)
        path.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS room_rollback_probe (value TEXT NOT NULL)")
            db.execSQL("INSERT INTO room_rollback_probe (value) VALUES ('$probeValue')")
            db.version = version
        }
    }

    private fun openWithThisBuild(name: String) {
        val context = RuntimeEnvironment.getApplication()
        val database = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5)
            .allowMainThreadQueries()
            .build()
        try {
            database.openHelper.writableDatabase
        } finally {
            database.close()
        }
    }

    private fun probeStillThere(name: String): Boolean {
        val context = RuntimeEnvironment.getApplication()
        val path = context.getDatabasePath(name)
        SQLiteDatabase.openDatabase(path.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT value FROM room_rollback_probe", null).use { cursor ->
                return cursor.moveToFirst() && cursor.getString(0) == "keep-me"
            }
        }
    }

    @Test
    fun shouldRefuseANewerSchemaWithoutWipingIt_whenOpenedByThisBuild() {
        val name = "rollback_future_schema.db"
        createDatabase(name, version = 6, probeValue = "keep-me")

        val failure = runCatching { openWithThisBuild(name) }.exceptionOrNull()

        assertNotNull(failure)
        assertTrue(failure is RuntimeException)
        assertTrue(probeStillThere(name))
    }

    @Test
    fun shouldRefuseAnOlderSchemaWithoutWipingIt_whenAMigrationIsMissing() {
        val name = "rollback_missing_migration.db"
        createDatabase(name, version = 1, probeValue = "keep-me")

        val failure = runCatching { openWithThisBuild(name) }.exceptionOrNull()

        assertNotNull(failure)
        assertTrue(probeStillThere(name))
        assertEquals(1L, SQLiteDatabase.openDatabase(
            RuntimeEnvironment.getApplication().getDatabasePath(name).path,
            null,
            SQLiteDatabase.OPEN_READONLY,
        ).use { it.version }.toLong())
    }
}
