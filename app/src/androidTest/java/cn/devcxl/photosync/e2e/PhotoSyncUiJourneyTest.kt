package cn.devcxl.photosync.e2e

import java.io.File
import java.io.FileOutputStream

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.SystemClock

import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.swipeRight
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

import cn.devcxl.photosync.R as AppR
import cn.devcxl.photosync.activity.MainActivity
import cn.devcxl.photosync.data.AppDatabase
import cn.devcxl.photosync.data.entity.PhotoEntity
import cn.devcxl.photosync.editor.R as EditorR
import cn.devcxl.photosync.editor.contract.EditStore
import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.editor.domain.EditGraphJsonCodec
import cn.devcxl.photosync.editor.domain.ToneOps
import cn.devcxl.photosync.gallery.clearPhotoEditCacheDir

/**
 * Non-native UI journey for emulator PR/manual runs.
 *
 * It deliberately covers only paths available without ARM native libraries: real MainActivity →
 * EditorActivity → tone edit → Done saves the preview cache (Bitmap.compress) → gallery shows the
 * edited badge. RAW/Bake/AI native paths stay on the self-hosted device nightly suite.
 */
@RunWith(AndroidJUnit4::class)
class PhotoSyncUiJourneyTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private lateinit var database: AppDatabase
    private var seededPhotoId: Long = 0L
    private var sourceFile: File? = null
    private var sourceBytes: ByteArray? = null

    private val editStore: EditStore?
        get() = EditorHostRegistry.editStore

    @Before
    fun setUp() {
        database = AppDatabase.getInstance(context)
        finishOpenActivities()
        runBlocking {
            database.photoEditDao().getAllEdits().forEach {
                database.photoEditDao().deleteByPhotoId(it.photoId)
            }
            database.photoDao().getAllFlow().first().forEach { database.photoDao().delete(it) }
        }
        context.getSharedPreferences("photosync_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        finishOpenActivities()
        runBlocking {
            if (seededPhotoId > 0L) {
                editStore?.deleteEditForPhoto(seededPhotoId)
                database.photoDao().getById(seededPhotoId)?.let { database.photoDao().delete(it) }
            }
        }
        if (seededPhotoId > 0L) {
            clearPhotoEditCacheDir(context.cacheDir, seededPhotoId)
        }
        sourceFile?.delete()
        context.getSharedPreferences("photosync_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun shouldEditSaveAndMarkPhotoEdited_whenOpeningEditorFromGallery() {
        val source = createSourceJpeg()
        sourceFile = source
        sourceBytes = source.readBytes()
        seededPhotoId = runBlocking {
            database.photoDao().insert(
                PhotoEntity(
                    path = source.absolutePath,
                    name = source.name,
                    createdAt = System.currentTimeMillis()
                )
            )
        }
        assertTrue("seeded photo id must be positive", seededPhotoId > 0L)

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            waitForView(AppR.id.editButton, timeoutMs = 15_000L, enabled = true)
            onView(withId(AppR.id.editButton)).perform(click())

            // The editor starts on Tone/Exposure with the drawer collapsed; tapping the selected
            // rail expands the tier-1 controls.
            waitForView(EditorR.id.railTone, timeoutMs = 20_000L, enabled = true)
            onView(withId(EditorR.id.railTone)).perform(click())
            waitForView(EditorR.id.dialSeekBar, timeoutMs = 20_000L, enabled = true)
            onView(withId(EditorR.id.dialSeekBar)).perform(swipeRight())
            onView(withId(EditorR.id.btnDone)).perform(click())

            val record = waitForSavedEdit()
            val graph = EditGraphJsonCodec.decode(record.graphJson)
            assertNotNull("saved EditGraph must decode", graph)
            assertTrue(
                "exposure edit must be committed",
                graph!!.tone != ToneOps() && graph.tone.exposure != 0.0f
            )
            val previewPath = record.previewCachePath
            assertNotNull("preview cache path must be stored", previewPath)
            val preview = File(previewPath!!)
            assertTrue("preview cache file must exist", preview.isFile && preview.length() > 0L)
            assertNotNull("preview cache must decode as an image", BitmapFactory.decodeFile(preview.absolutePath))

            waitForView(AppR.id.photoEditedBadge, timeoutMs = 15_000L)
            assertArrayEquals("original source must stay untouched", sourceBytes, source.readBytes())
        } finally {
            runCatching { scenario.close() }
        }
    }

    private fun createSourceJpeg(): File {
        val dir = File(context.cacheDir, "e2e-src").apply { mkdirs() }
        val file = File(dir, "journey_${System.nanoTime()}.jpg")
        val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        try {
            val canvas = android.graphics.Canvas(bitmap)
            canvas.drawColor(Color.rgb(40, 90, 140))
            val paint = android.graphics.Paint().apply { color = Color.rgb(220, 170, 90) }
            canvas.drawRect(160f, 120f, 480f, 360f, paint)
            FileOutputStream(file).use { out ->
                assertTrue("source JPEG must encode", bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out))
            }
        } finally {
            bitmap.recycle()
        }
        return file
    }

    private fun waitForSavedEdit(): cn.devcxl.photosync.editor.contract.PhotoEditRecord {
        val deadline = SystemClock.uptimeMillis() + 20_000L
        var last: cn.devcxl.photosync.editor.contract.PhotoEditRecord? = null
        while (SystemClock.uptimeMillis() < deadline) {
            last = runBlocking { editStore?.getEditForPhoto(seededPhotoId) }
            if (last != null) return last!!
            Thread.sleep(100L)
            instrumentation.waitForIdleSync()
        }
        throw AssertionError("EditStore did not persist the edit for photoId=$seededPhotoId")
    }

    private fun waitForView(viewId: Int, timeoutMs: Long, enabled: Boolean = false) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var lastError: Throwable? = null
        while (SystemClock.uptimeMillis() < deadline) {
            try {
                onView(withId(viewId)).check(matches(if (enabled) isEnabled() else isDisplayed()))
                return
            } catch (error: Throwable) {
                lastError = error
                Thread.sleep(100L)
                runCatching { instrumentation.waitForIdleSync() }
            }
        }
        throw AssertionError("Waiting for view id=$viewId timed out after ${timeoutMs}ms", lastError)
    }

    private fun finishOpenActivities() {
        runCatching {
            instrumentation.runOnMainSync {
                val monitor = ActivityLifecycleMonitorRegistry.getInstance()
                val resumed = monitor.getActivitiesInStage(Stage.RESUMED)
                for (activity in resumed) {
                    runCatching { activity.finish() }
                }
            }
        }
        runCatching { instrumentation.waitForIdleSync() }
    }
}
