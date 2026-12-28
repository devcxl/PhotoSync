package cn.devcxl.photosync.editor.render

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import android.app.Application
import android.graphics.Bitmap

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Seam under test: [loadPreviewInputs] — the overlap between the main preview decode and the
 * independent 512px portrait analysis input decode, its failure degradation and its cleanup.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PreviewSourcePrefetchTest {

    @Test
    fun shouldStartAnalysisDecode_beforeTheMainDecodeFinishes() = runBlocking {
        val mainStarted = CountDownLatch(1)
        val releaseMain = CountDownLatch(1)
        val analysisStarted = CountDownLatch(1)

        val pending = async(Dispatchers.Default) {
            loadPreviewInputs(
                needsAnalysis = true,
                decodeMain = {
                    mainStarted.countDown()
                    assertTrue(releaseMain.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    "main-source"
                },
                decodeAnalysisInput = {
                    analysisStarted.countDown()
                    null
                }
            )
        }

        assertTrue("the main decode did not start", mainStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        assertTrue(
            "the analysis decode must start while the main decode is still blocked",
            analysisStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        )
        releaseMain.countDown()
        val inputs = pending.await()
        assertEquals("main-source", inputs.main)
        assertNotNull(inputs.awaitAnalysisInput())
        inputs.close()
    }

    @Test
    fun shouldSkipTheAnalysisDecode_whenNoPortraitAnalysisIsNeeded() = runBlocking {
        val analysisCalls = AtomicInteger(0)

        val inputs = loadPreviewInputs(
            needsAnalysis = false,
            decodeMain = { "main-source" },
            decodeAnalysisInput = {
                analysisCalls.incrementAndGet()
                Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
            }
        )

        assertEquals("main-source", inputs.main)
        assertNull(inputs.awaitAnalysisInput())
        assertEquals(0, analysisCalls.get())
        inputs.close()
    }

    @Test
    fun shouldKeepTheMainSource_whenTheAnalysisDecodeThrows() = runBlocking {
        val inputs = loadPreviewInputs(
            needsAnalysis = true,
            decodeMain = { "main-source" },
            decodeAnalysisInput = { error("analysis decode failed") }
        )

        assertEquals("main-source", inputs.main)
        val handle = inputs.awaitAnalysisInput()
        assertNotNull("the failed decode still yields a handle so the render proceeds", handle)
        assertNull(handle?.bitmap)
        inputs.close()
    }

    @Test
    fun shouldKeepTheMainSource_whenTheAnalysisDecodeReturnsNull() = runBlocking {
        val inputs = loadPreviewInputs(
            needsAnalysis = true,
            decodeMain = { "main-source" },
            decodeAnalysisInput = { null }
        )

        assertEquals("main-source", inputs.main)
        val handle = inputs.awaitAnalysisInput()
        assertNotNull(handle)
        assertNull(handle?.bitmap)
        inputs.close()
    }

    @Test
    fun shouldRecycleTheAnalysisBitmap_whenClosedWithoutBeingConsumed() = runBlocking {
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val inputs = loadPreviewInputs(
            needsAnalysis = true,
            decodeMain = { "main-source" },
            decodeAnalysisInput = { bitmap }
        )

        val handle = inputs.awaitAnalysisInput()
        assertNotNull(handle)
        inputs.close()

        assertTrue("the unconsumed analysis bitmap must not stay resident", bitmap.isRecycled)
    }

    @Test
    fun shouldRecycleTheLateAnalysisBitmap_whenThePrefetchIsCancelledDuringDecode() = runBlocking {
        val created = CountDownLatch(1)
        val releaseDecode = CountDownLatch(1)
        val slot = AtomicReference<Bitmap?>(null)
        val inputs = loadPreviewInputs(
            needsAnalysis = true,
            decodeMain = { "main-source" },
            decodeAnalysisInput = {
                val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
                slot.set(bitmap)
                created.countDown()
                assertTrue(releaseDecode.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                bitmap
            }
        )

        assertTrue(created.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        inputs.close()
        releaseDecode.countDown()

        withTimeout(TIMEOUT_MILLIS) {
            while (slot.get()?.isRecycled != true) delay(10)
        }
    }

    @Test
    fun shouldAbandonTheAnalysisPrefetch_whenTheMainDecodeFails() = runBlocking {
        val created = CountDownLatch(1)
        val releaseDecode = CountDownLatch(1)
        val slot = AtomicReference<Bitmap?>(null)
        val failure = runCatching {
            loadPreviewInputs(
                needsAnalysis = true,
                decodeMain = {
                    assertTrue(created.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    error("main decode failed")
                },
                decodeAnalysisInput = {
                    val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
                    slot.set(bitmap)
                    created.countDown()
                    assertTrue(releaseDecode.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    bitmap
                }
            )
        }

        assertTrue(failure.isFailure)
        releaseDecode.countDown()
        withTimeout(TIMEOUT_MILLIS) {
            while (slot.get()?.isRecycled != true) delay(10)
        }
    }

    private companion object {
        const val TIMEOUT_SECONDS = 5L
        const val TIMEOUT_MILLIS = 5_000L
    }
}
