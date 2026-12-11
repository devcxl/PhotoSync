package cn.devcxl.photosync.editor.cloud

import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color

import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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

import cn.devcxl.photosync.editor.domain.AiAssetStore
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.domain.LayerRole
import cn.devcxl.photosync.editor.vision.SubjectMask

/**
 * Seam under test: [ArkSplitEditService] — explicit capability and fixed-mask gates, the staged
 * upload lifecycle, role persistence, and the absence of any automatic fallback or retry.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArkSplitEditServiceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var uploadDir: File
    private lateinit var assets: AiAssetStore
    private lateinit var consent: CloudConsentStore
    private lateinit var sanitizer: CloudUploadSanitizer

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        uploadDir = tempFolder.newFolder("uploads")
        assets = AiAssetStore(tempFolder.newFolder("files"))
        consent = CloudConsentStore(
            context.getSharedPreferences("consent-split-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        )
        consent.accept()
        sanitizer = CloudUploadSanitizer(uploadDir)
    }

    @Test
    fun shouldPersistSubjectAndBackgroundRoleLayers_whenTheModelDeclaresSplit() = runBlocking {
        val provider = FakeSplitProvider(ArkSplitResult.Success(successParse()))

        val outcome = service(provider).execute(command(), {}) as ArkSplitOutcome.Applied

        assertEquals(LayerRole.SUBJECT, outcome.subject.role)
        assertEquals(LayerRole.BACKGROUND, outcome.background.role)
        assertEquals(FIXED_MASK_REF, outcome.subject.fixedMaskRef)
        assertEquals(FIXED_MASK_REF, outcome.background.fixedMaskRef)
        assertEquals(CloudGeometryDigest.digest(GeometryOps()), outcome.subject.geometryDigest)
        assertEquals("ark-split", outcome.subject.providerTag)
        assertEquals(1, provider.calls.get())
        assertNotNull(assets.read(outcome.subject.imageRelPath, outcome.subject.sha256))
        assertNotNull(assets.read(outcome.background.imageRelPath, outcome.background.sha256))
        assertTrue("The staged upload must be deleted", uploadDir.listFiles().isNullOrEmpty())

        val subject = decode(outcome.subject)
        assertEquals("Subject pixels come from the native layer", Color.RED, subject.getPixel(8, 24))
        assertEquals("The base must not leak into the subject buffer", 0, Color.alpha(subject.getPixel(48, 24)))
        subject.recycle()
        val background = decode(outcome.background)
        assertEquals(
            "The background candidate is the regenerated base; the mask protects the subject region",
            Color.GREEN,
            background.getPixel(8, 24)
        )
        assertEquals(Color.GREEN, background.getPixel(48, 24))
        background.recycle()
    }

    @Test
    fun shouldRefuseTheSplit_whenTheModelDoesNotDeclareLayerDecomposition() = runBlocking {
        val provider = FakeSplitProvider(ArkSplitResult.Success(successParse()))
        val target = target(declaresSplit = false)

        val outcome = service(provider, tasks = WHOLE_ONLY).execute(command(modelTarget = target), {})

        assertEquals(
            ArkSplitInputIssue.SPLIT_NOT_DECLARED,
            (outcome as ArkSplitOutcome.InvalidInput).issue
        )
        assertEquals("No photo may leave the device", 0, provider.calls.get())
    }

    @Test
    fun shouldRefuseTheSplit_whenTheFixedMaskReferenceIsMissing() = runBlocking {
        val provider = FakeSplitProvider(ArkSplitResult.Success(successParse()))

        val outcome = service(provider).execute(command(fixedMaskRef = ""), {})

        assertEquals(
            ArkSplitInputIssue.MISSING_FIXED_MASK,
            (outcome as ArkSplitOutcome.InvalidInput).issue
        )
        assertEquals(0, provider.calls.get())
    }

    @Test
    fun shouldRefuseTheSplit_whenTheFixedMaskBelongsToAnotherFraming() = runBlocking {
        val provider = FakeSplitProvider(ArkSplitResult.Success(successParse()))

        val outcome = service(provider).execute(command(sourceAspect = 1.0f), {})

        assertEquals(
            ArkSplitInputIssue.FIXED_MASK_MISMATCH,
            (outcome as ArkSplitOutcome.InvalidInput).issue
        )
        assertEquals(0, provider.calls.get())
    }

    @Test
    fun shouldRefuseTheSplit_whenTheProfileIsNotArk() = runBlocking {
        val provider = FakeSplitProvider(ArkSplitResult.Success(successParse()))
        val target = target(declaresSplit = true, kind = CloudProviderKind.OPENAI_COMPATIBLE)

        val outcome = service(
            provider,
            tasks = SPLIT_TASKS,
            profileKind = CloudProviderKind.OPENAI_COMPATIBLE
        ).execute(command(modelTarget = target), {})

        assertEquals(
            ArkSplitInputIssue.PROVIDER_NOT_ARK,
            (outcome as ArkSplitOutcome.InvalidInput).issue
        )
        assertEquals(0, provider.calls.get())
    }

    @Test
    fun shouldRefuseTheSplit_whenTheApprovedProfileWasRepointed() = runBlocking {
        val provider = FakeSplitProvider(ArkSplitResult.Success(successParse()))

        val outcome = service(provider, profileBaseUrl = "https://ark.moved.test")
            .execute(command(), {})

        assertEquals(
            ArkSplitInputIssue.PROVIDER_CONFIG_CHANGED,
            (outcome as ArkSplitOutcome.InvalidInput).issue
        )
        assertEquals("A re-pointed endpoint must not receive the photo", 0, provider.calls.get())
    }

    @Test
    fun shouldReportAFailureWithoutRetrying_whenTheProviderFails() = runBlocking {
        val provider = FakeSplitProvider(
            result = ArkSplitResult.Failure(CloudEditError.Timeout())
        )

        val outcome = service(provider).execute(command(), {})

        assertEquals(CloudEditError.Timeout(), (outcome as ArkSplitOutcome.Failed).error)
        assertEquals("A failed split is never retried or re-routed", 1, provider.calls.get())
        assertTrue(uploadDir.listFiles().isNullOrEmpty())
        assertNull("A failed split must persist nothing", photoDirectory())
    }

    @Test
    fun shouldRejectABaseOfAnotherAspect_whenTheProviderReturnsAnUnexpectedFrame() = runBlocking {
        val provider = FakeSplitProvider(
            ArkSplitResult.Success(
                ArkSplitParse.Ok(
                    base = ArkSplitLayerDescriptor(
                        name = "base",
                        zIndex = 0,
                        bounds = null,
                        payload = ArkSplitPayload.Inline(imageBytes(48, 48, Color.GREEN))
                    ),
                    layers = listOf(placedLayer(name = "person", left = 0, top = 0, right = 24, bottom = 48))
                )
            )
        )

        val outcome = service(provider).execute(command(), {})

        assertTrue(outcome is ArkSplitOutcome.Failed)
        assertNull(photoDirectory())
    }

    @Test
    fun shouldReportTheDefect_whenTheResponseHasNoSubjectLayer() = runBlocking {
        val provider = FakeSplitProvider(
            ArkSplitResult.Success(
                ArkSplitParse.Ok(
                    base = baseLayer(),
                    layers = listOf(
                        placedLayer(name = "floor", left = 32, top = 0, right = 64, bottom = 48)
                    )
                )
            )
        )

        val outcome = service(provider).execute(command(), {})

        assertTrue(outcome is ArkSplitOutcome.Failed)
        assertNull(photoDirectory())
    }

    private fun service(
        provider: ArkSplitProvider,
        tasks: Set<CloudModelTask> = SPLIT_TASKS,
        profileKind: CloudProviderKind = CloudProviderKind.ARK,
        enabled: Boolean = true,
        profileBaseUrl: String = BASE_URL
    ): ArkSplitEditService = ArkSplitEditService(
        photoId = PHOTO_ID,
        providers = FakeProviderSource(enabled, profileKind, tasks, profileBaseUrl),
        splitProviders = { Result.success(provider) },
        consent = consent,
        uploads = sanitizer,
        assets = assets
    )

    private fun command(
        modelTarget: CloudModelTarget? = target(declaresSplit = true),
        fixedMaskRef: String = FIXED_MASK_REF,
        sourceAspect: Float = 64.0f / 48.0f
    ): ArkSplitCommand = ArkSplitCommand(
        prompt = "拆出主体",
        geometry = GeometryOps(),
        source = solidBitmap(64, 48, Color.BLUE),
        subjectMask = leftHalfMask(64, 48),
        sourceAspect = sourceAspect,
        fixedMaskRef = fixedMaskRef,
        modelTarget = modelTarget
    )

    private fun target(
        declaresSplit: Boolean,
        kind: CloudProviderKind = CloudProviderKind.ARK
    ): CloudModelTarget = modelTarget(if (declaresSplit) SPLIT_TASKS else WHOLE_ONLY, kind)

    private fun modelTarget(
        tasks: Set<CloudModelTask>,
        kind: CloudProviderKind = CloudProviderKind.ARK
    ): CloudModelTarget = CloudModelTarget(
        profileId = PROFILE_ID,
        profileName = "Ark",
        kind = kind,
        baseUrl = BASE_URL,
        model = modelOf(tasks)
    )

    private fun modelOf(tasks: Set<CloudModelTask>): CloudModel = CloudModel(
        modelId = MODEL_ID,
        displayName = "Ark split",
        modelName = MODEL_NAME,
        capability = CloudModelCapability(tasks = tasks, maskMode = CloudMaskMode.SOFT)
    )

    private fun successParse(): ArkSplitParse.Ok = ArkSplitParse.Ok(
        base = baseLayer(),
        layers = listOf(placedLayer(name = "person", left = 0, top = 0, right = 32, bottom = 48))
    )

    private fun baseLayer(): ArkSplitLayerDescriptor = ArkSplitLayerDescriptor(
        name = "base",
        zIndex = 0,
        bounds = null,
        payload = ArkSplitPayload.Inline(imageBytes(64, 48, Color.GREEN))
    )

    private fun placedLayer(
        name: String,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int
    ): ArkSplitLayerDescriptor = ArkSplitLayerDescriptor(
        name = name,
        zIndex = 1,
        bounds = ArkSplitBounds(left, top, right, bottom),
        payload = ArkSplitPayload.Inline(
            imageBytes(right - left, bottom - top, Color.RED)
        )
    )

    private fun decode(layer: CloudEditLayerRef): Bitmap =
        BitmapFactory.decodeByteArray(
            assets.read(layer.imageRelPath, layer.sha256)!!,
            0,
            assets.read(layer.imageRelPath, layer.sha256)!!.size
        ) ?: throw AssertionError("The persisted layer was not decodable")

    private fun photoDirectory(): File? =
        File(tempFolder.root, "files/${AiAssetStore.EDITS_DIR}/$PHOTO_ID").takeIf { it.exists() }

    private fun solidBitmap(width: Int, height: Int, color: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun leftHalfMask(width: Int, height: Int): SubjectMask =
        SubjectMask(
            width = width,
            height = height,
            alpha = FloatArray(width * height) { index -> if (index % width < width / 2) 1.0f else 0.0f }
        )

    private fun imageBytes(width: Int, height: Int, color: Int): ByteArray {
        val bitmap = solidBitmap(width, height, color)
        try {
            val output = java.io.ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            return output.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private class FakeSplitProvider(
        private val result: ArkSplitResult
    ) : ArkSplitProvider {

        val calls = AtomicInteger()

        override suspend fun split(
            request: ArkSplitRequest,
            onStage: (CloudJobStage) -> Unit
        ): ArkSplitResult {
            calls.incrementAndGet()
            onStage(CloudJobStage.SUBMITTING)
            return result
        }
    }

    private class FakeProviderSource(
        private val enabled: Boolean,
        private val kind: CloudProviderKind,
        private val tasks: Set<CloudModelTask>,
        private val baseUrl: String
    ) : CloudProviderSource {

        override fun isCloudEnabled(): Boolean = enabled

        override fun activeProfile(): CloudProviderProfile? = profile()

        override fun createProvider(): Result<CloudEditProvider> =
            Result.failure(IllegalStateException("Not used by the split service"))

        override fun profile(profileId: String): CloudProviderProfile? =
            profile()?.takeIf { it.profileId == profileId }

        private fun profile(): CloudProviderProfile? = if (!enabled) {
            null
        } else {
            CloudProviderProfile(
                profileId = PROFILE_ID,
                displayName = "Ark",
                kind = kind,
                baseUrl = baseUrl,
                model = MODEL_NAME,
                models = listOf(
                    CloudModel(
                        modelId = MODEL_ID,
                        displayName = "Ark split",
                        modelName = MODEL_NAME,
                        capability = CloudModelCapability(
                            tasks = tasks,
                            maskMode = CloudMaskMode.SOFT
                        )
                    )
                ),
                activeModelId = MODEL_ID
            )
        }
    }

    private companion object {
        val SPLIT_TASKS: Set<CloudModelTask> = setOf(
            CloudModelTask.WHOLE_IMAGE_EDIT,
            CloudModelTask.BACKGROUND_REPLACE,
            CloudModelTask.LAYER_DECOMPOSITION
        )
        val WHOLE_ONLY: Set<CloudModelTask> = setOf(CloudModelTask.WHOLE_IMAGE_EDIT)

        const val MODEL_ID = "model-ark"
        const val MODEL_NAME = "ark-split-model"
        const val BASE_URL = "https://ark.example.test"
        const val PHOTO_ID = 21L
        const val PROFILE_ID = "ark-split-profile"
        const val FIXED_MASK_REF = "subject_mask_0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef.png"
    }
}
