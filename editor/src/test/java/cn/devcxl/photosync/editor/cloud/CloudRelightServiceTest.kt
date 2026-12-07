package cn.devcxl.photosync.editor.cloud

import java.io.File
import java.util.UUID

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

import cn.devcxl.photosync.editor.domain.AiAssetKind
import cn.devcxl.photosync.editor.domain.AiAssetStore
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.domain.LayerRole
import cn.devcxl.photosync.editor.vision.SubjectMask
import cn.devcxl.photosync.editor.vision.SubjectMaskCodec

/**
 * Seam under test: [CloudEditService.executeRelight] — the extra relight request and the local,
 * light-only persistence behind it.
 *
 * The provider is a recording fake: request shape is asserted on what it saw, and the persisted
 * layer is decoded and compared with the **original** subject pixels, not with the provider answer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CloudRelightServiceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var uploadDir: File
    private lateinit var maskDir: File
    private lateinit var assets: AiAssetStore
    private lateinit var consent: CloudConsentStore
    private lateinit var sanitizer: CloudUploadSanitizer
    private lateinit var fixedMask: SubjectMask
    private lateinit var fixedMaskRef: String

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        filesDir = tempFolder.newFolder("files")
        uploadDir = tempFolder.newFolder("uploads")
        maskDir = tempFolder.newFolder("masks")
        assets = AiAssetStore(filesDir)
        consent = CloudConsentStore(
            context.getSharedPreferences("consent-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        )
        sanitizer = CloudUploadSanitizer(uploadDir)
        fixedMask = SubjectMask(
            width = 8,
            height = 6,
            // Left half subject, right half background; 4:3 like the 32 x 24 frame.
            alpha = FloatArray(48) { index -> if (index % 8 < 4) 1.0f else 0.0f }
        )
        val maskBytes = SubjectMaskCodec.encode(fixedMask)
            ?: throw AssertionError("the fixed mask could not be encoded")
        fixedMaskRef = assets.write(PHOTO_ID, AiAssetKind.SUBJECT_MASK, maskBytes)
            ?.relativePath
            ?: throw AssertionError("the fixed mask could not be stored")
    }

    @Test
    fun shouldSendASubjectEditableMaskAndALightOnlyPrompt_whenRequestingRelight() = runBlocking {
        consent.accept()
        val provider = RecordingProvider(
            result = CloudEditResult.Success(png(32, 24) { color(140, 140, 140) }, "image/png")
        )

        val outcome = service(provider).executeRelight(command(frame(32, 24)), onStage = {})

        assertTrue("expected a preview, got $outcome", outcome is CloudRelightOutcome.Preview)
        val capture = provider.capture ?: throw AssertionError("the provider never saw the request")
        assertEquals("the relight must carry the subject-editable mask", 32, capture.maskWidth ?: -1)
        assertEquals(24, capture.maskHeight ?: -1)
        // Subject painted white, so the provider-side editable (transparent) pixels are the subject.
        assertMaskPixel(capture.maskBytes, 4, 12, 0)
        assertMaskPixel(capture.maskBytes, 28, 12, 255)
        assertEquals(CloudRelightCommand.INSTRUCTION_PROMPT, capture.prompt)
        assertTrue("the relight instruction must be light-only", capture.prompt.contains("光照"))
        assertEquals(1, provider.editCalls)
        assertStagingDirectoriesAreEmpty()
    }

    @Test
    fun shouldPersistOnlyALocalLightTransform_whenTheProviderRepaintsTheFace() = runBlocking {
        consent.accept()
        val source = gradientBitmap(32, 24)
        // A "repainted face": one saturated red that shares no pixel with the original frame.
        val provider = RecordingProvider(
            result = CloudEditResult.Success(png(32, 24) { color(255, 0, 0) }, "image/png")
        )

        val outcome = service(provider).executeRelight(command(source), onStage = {})

        val layer = (outcome as? CloudRelightOutcome.Preview)?.layer
            ?: throw AssertionError("expected a persisted relight layer, got $outcome")
        val persisted = decodeLayer(layer)
        try {
            val dark = persisted.getPixel(1, 12)
            val bright = persisted.getPixel(14, 12)
            assertTrue(
                "the persisted pixels must keep the original gradient, not the provider colour",
                Color.green(bright) > Color.green(dark) + 40
            )
            assertTrue(
                "the provider's saturated red must never become the subject",
                Color.green(dark) > 0 && Color.blue(dark) > 0
            )
            assertNotEquals(
                "the persisted pixel must not equal the provider pixel",
                color(255, 0, 0),
                bright
            )
        } finally {
            persisted.recycle()
        }
        assertEquals("the provider answer must never be stored as a layer", 1, provider.editCalls)
        assertStagingDirectoriesAreEmpty()
    }

    @Test
    fun shouldBindTheRelightLayerToTheFixedMaskGeometryAndSubjectRole() = runBlocking {
        consent.accept()
        val provider = RecordingProvider(
            result = CloudEditResult.Success(png(32, 24) { color(150, 150, 150) }, "image/png")
        )

        val outcome = service(provider).executeRelight(command(frame(32, 24)), onStage = {})

        val layer = (outcome as? CloudRelightOutcome.Preview)?.layer
            ?: throw AssertionError("expected a persisted relight layer, got $outcome")
        assertEquals(LayerRole.SUBJECT, layer.role)
        assertEquals(
            "the fixed mask belongs in its own field, not in maskRelPath",
            fixedMaskRef,
            layer.fixedMaskRef
        )
        assertNull("a relight layer has no provider blend mask", layer.maskRelPath)
        assertEquals(CloudGeometryDigest.digest(command(frame(32, 24)).geometry), layer.geometryDigest)
        assertEquals("openai", layer.providerTag)
        assertTrue(assets.read(layer.imageRelPath, layer.sha256) != null)
    }

    @Test
    fun shouldRequireConsent_beforeAnyRelightUpload() = runBlocking {
        val provider = RecordingProvider()

        val outcome = service(provider).executeRelight(command(frame(32, 24)), onStage = {})

        assertTrue(outcome is CloudRelightOutcome.ConsentRequired)
        assertEquals(0, provider.editCalls)
        assertStagingDirectoriesAreEmpty()
    }

    @Test
    fun shouldRefuseACommandWithoutAFixedMask_beforeTheProviderSeesIt() = runBlocking {
        consent.accept()
        val provider = RecordingProvider()

        val base = command(frame(32, 24))
        val refuse = CloudRelightCommand(
            geometry = base.geometry,
            source = base.source,
            subjectMask = base.subjectMask,
            fixedMaskRef = "",
            backgroundLayer = base.backgroundLayer,
            sourceAspect = base.sourceAspect
        )
        val before = layerFileCount()

        val outcome = service(provider).executeRelight(refuse, onStage = {})

        assertEquals(
            CloudEditInputIssue.MISSING_SUBJECT_MASK,
            (outcome as? CloudRelightOutcome.InvalidInput)?.issue
        )
        assertEquals(0, provider.editCalls)
        assertEquals("no relight layer may be persisted", before, layerFileCount())
    }

    @Test
    fun shouldDeleteStagedUploads_whenTheRelightFails() = runBlocking {
        consent.accept()
        val provider = RecordingProvider(
            result = CloudEditResult.Failure(CloudEditError.Server(500))
        )

        val relight = command(frame(32, 24))
        val before = layerFileCount()

        val outcome = service(provider).executeRelight(relight, onStage = {})

        assertTrue(outcome is CloudRelightOutcome.Failed)
        assertEquals("a failed relight must not persist a layer", before, layerFileCount())
        assertStagingDirectoriesAreEmpty()
    }

    @Test
    fun shouldRejectAndNotPersist_whenTheRelightFrameAspectDiffers() = runBlocking {
        consent.accept()
        // 32 x 32 is 1:1 while the request frame is 4:3.
        val provider = RecordingProvider(
            result = CloudEditResult.Success(png(32, 32) { color(140, 140, 140) }, "image/png")
        )

        val relight = command(frame(32, 24))
        val before = layerFileCount()

        val outcome = service(provider).executeRelight(relight, onStage = {})

        assertTrue("expected a failure, got $outcome", outcome is CloudRelightOutcome.Failed)
        assertEquals("an incompatible frame must never be persisted", before, layerFileCount())
        assertStagingDirectoriesAreEmpty()
    }

    private fun service(provider: CloudEditProvider, enabled: Boolean = true): CloudRelightService =
        CloudRelightService(
            photoId = PHOTO_ID,
            providers = FakeProviderSource(enabled, provider),
            consent = consent,
            uploads = sanitizer,
            assets = assets,
            maskDirectory = maskDir
        )

    private fun command(source: Bitmap): CloudRelightCommand = CloudRelightCommand(
        geometry = GeometryOps(),
        source = source,
        subjectMask = fixedMask,
        fixedMaskRef = fixedMaskRef,
        backgroundLayer = backgroundCandidate(),
        sourceAspect = source.width.toFloat() / source.height.toFloat()
    )

    /** Writes a real candidate background asset so the service can compose the accepted frame. */
    private fun backgroundCandidate(): CloudEditLayerRef {
        val asset = assets.write(
            PHOTO_ID,
            AiAssetKind.CLOUD_LAYER,
            png(32, 24) { color(0, 0, 220) }
        ) ?: throw AssertionError("the candidate background asset was not stored")
        return CloudEditLayerRef(
            imageRelPath = asset.relativePath,
            sha256 = asset.sha256,
            opacity = 100,
            geometryDigest = CloudGeometryDigest.digest(GeometryOps()),
            role = LayerRole.BACKGROUND,
            fixedMaskRef = fixedMaskRef
        )
    }

    private fun frame(width: Int, height: Int): Bitmap = solidBitmap(width, height, color(120, 120, 120))

    private fun solidBitmap(width: Int, height: Int, fill: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(fill) }

    private fun gradientBitmap(width: Int, height: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint()
        for (column in 0 until width) {
            val level = 30 + column * 6
            paint.color = color(level, level, level)
            canvas.drawRect(
                column.toFloat(),
                0f,
                (column + 1).toFloat(),
                height.toFloat(),
                paint
            )
        }
        return bitmap
    }

    private fun png(width: Int, height: Int, fill: (Int) -> Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height) { fill(it) }
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        return try {
            val output = java.io.ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            output.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun decodeLayer(layer: CloudEditLayerRef): Bitmap {
        val bytes = assets.read(layer.imageRelPath, layer.sha256)
            ?: throw AssertionError("the relight layer was not stored")
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw AssertionError("the relight layer was not a decodable PNG")
    }

    private fun assertMaskPixel(png: ByteArray?, x: Int, y: Int, expectedAlpha: Int) {
        val bytes = png ?: throw AssertionError("the relight must send a mask")
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw AssertionError("the relight mask was not a decodable PNG")
        try {
            assertEquals(expectedAlpha, Color.alpha(bitmap.getPixel(x, y)))
        } finally {
            bitmap.recycle()
        }
    }

    private fun color(red: Int, green: Int, blue: Int): Int = Color.argb(255, red, green, blue)

    private fun photoDirectory(): File? =
        File(filesDir, "${AiAssetStore.EDITS_DIR}/$PHOTO_ID").takeIf { it.exists() }

    private fun layerFileCount(): Int =
        photoDirectory()?.listFiles()?.count { it.name.startsWith("cloud_layer_") } ?: 0

    private fun assertStagingDirectoriesAreEmpty() {
        assertTrue("The upload folder must be empty", uploadDir.listFiles().isNullOrEmpty())
        assertTrue("The mask folder must be empty", maskDir.listFiles().isNullOrEmpty())
    }

    private class RecordingProvider(
        private val result: CloudEditResult = CloudEditResult.Success(
            ByteArray(0),
            "image/png"
        )
    ) : CloudEditProvider {

        override val kind: CloudProviderKind = CloudProviderKind.OPENAI_COMPATIBLE

        override val capabilities: CloudProviderCapabilities = CloudProviderCapabilities(
            maskMode = CloudMaskMode.HARD,
            maxImages = 1,
            maxUploadBytes = 32L * 1024L * 1024L,
            supportsNegativePrompt = false,
            supportsSeed = false,
            blocking = true
        )

        var editCalls: Int = 0
            private set

        var capture: Capture? = null
            private set

        override suspend fun edit(
            request: CloudEditRequest,
            onStage: (CloudJobStage) -> Unit
        ): CloudEditResult {
            editCalls++
            capture = Capture(
                prompt = request.prompt,
                maskBytes = request.mask?.file?.readBytes(),
                maskWidth = request.mask?.width,
                maskHeight = request.mask?.height
            )
            onStage(CloudJobStage.RUNNING)
            return result
        }

        override suspend fun testConnection(): CloudConnectionResult =
            CloudConnectionResult.Reachable(1L)
    }

    private class Capture(
        val prompt: String,
        val maskBytes: ByteArray?,
        val maskWidth: Int?,
        val maskHeight: Int?
    )

    private class FakeProviderSource(
        private val enabled: Boolean,
        private val provider: CloudEditProvider?
    ) : CloudProviderSource {

        private val capability = CloudModelCapability(
            tasks = setOf(
                CloudModelTask.WHOLE_IMAGE_EDIT,
                CloudModelTask.PAINTED_MASK_EDIT,
                CloudModelTask.BACKGROUND_REPLACE
            ),
            maskMode = CloudMaskMode.HARD
        )

        private val profile = CloudProviderProfile(
            profileId = "profile-relight",
            displayName = "Loopback",
            kind = CloudProviderKind.OPENAI_COMPATIBLE,
            baseUrl = "https://example.test",
            models = listOf(
                CloudModel(
                    modelId = "m-relight",
                    displayName = "Relight",
                    modelName = "model-relight",
                    capability = capability
                )
            ),
            activeModelId = "m-relight"
        )

        override fun isCloudEnabled(): Boolean = enabled

        override fun activeProfile(): CloudProviderProfile = profile

        override fun profile(profileId: String): CloudProviderProfile? =
            profile.takeIf { it.profileId == profileId }

        override fun selectedModelTarget(): CloudModelTarget = CloudModelTarget(
            profileId = profile.profileId,
            profileName = profile.displayName,
            kind = profile.kind,
            baseUrl = profile.baseUrl,
            model = profile.models.single()
        )

        override fun createProvider(): Result<CloudEditProvider> =
            if (!enabled) {
                Result.failure(IllegalStateException("Cloud edits are disabled"))
            } else {
                provider?.let { Result.success(it) }
                    ?: Result.failure(IllegalStateException("No provider profile"))
            }
    }

    private companion object {
        const val PHOTO_ID = 9L
    }
}
