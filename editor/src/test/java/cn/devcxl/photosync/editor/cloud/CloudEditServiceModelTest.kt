package cn.devcxl.photosync.editor.cloud

import java.io.File
import java.util.UUID

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
import cn.devcxl.photosync.editor.domain.GeometryOps

/**
 * Seam under test: [CloudEditService] against a loopback HTTP endpoint — the request that actually
 * leaves the device carries the confirmed model, and a model without a declared capability never
 * produces a request at all.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CloudEditServiceModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var uploadDir: File
    private lateinit var maskDir: File
    private lateinit var assets: AiAssetStore
    private lateinit var consent: CloudConsentStore
    private lateinit var secretDir: File
    private var server: LoopbackHttpServer? = null

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        uploadDir = tempFolder.newFolder("uploads")
        maskDir = tempFolder.newFolder("masks")
        assets = AiAssetStore(tempFolder.newFolder("files"))
        consent = CloudConsentStore(
            context.getSharedPreferences("consent-model-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        )
        secretDir = tempFolder.newFolder("secrets")
        consent.accept()
    }

    @After
    fun tearDown() {
        server?.close()
    }

    @Test
    fun shouldSendTheSelectedModel_whenTheCommandCarriesAModelTarget() = runBlocking {
        val resultBytes = imageBytes(color = Color.GREEN)
        startServer { jsonResponse(successBody(resultBytes)) }
        val store = enabledStore("model-fast", capability = declaredCapability())
        val target = store.selectedModelTarget()

        val outcome = service(store).execute(command(target)) {}

        assertTrue("The edit must be applied, not rejected", outcome is CloudEditOutcome.Applied)
        val request = server!!.requests.single()
        assertEquals("/v1/images/edits", request.path)
        assertEquals(
            "The request must carry the confirmed model, not the legacy profile field",
            "model-fast",
            parseMultipart(request).text("model")
        )
    }

    @Test
    fun shouldNotSendAnything_whenTheSelectedModelCapabilityIsUnknown() = runBlocking {
        startServer { jsonResponse(successBody(imageBytes())) }
        val store = enabledStore("model-blank", capability = null)
        val target = store.selectedModelTarget()

        val outcome = service(store).execute(command(target)) {}

        assertEquals(
            CloudEditInputIssue.UNKNOWN_MODEL_CAPABILITY,
            (outcome as? CloudEditOutcome.InvalidInput)?.issue
        )
        assertEquals("No photo may leave the device", 0, server!!.requestCount())
    }

    @Test
    fun shouldFallBackToTheStoredModel_whenNoModelTargetIsAttached() = runBlocking {
        startServer { jsonResponse(successBody(imageBytes())) }
        val store = enabledStore("model-fast", capability = declaredCapability())

        val outcome = service(store).execute(command(target = null)) {}

        assertTrue(outcome is CloudEditOutcome.Applied)
        assertEquals(
            "Without a target the service uses the source's selected model",
            "model-fast",
            parseMultipart(server!!.requests.single()).text("model")
        )
    }

    @Test
    fun shouldRejectAMaskedMode_whenTheSelectedModelDeclaresNoMaskChannel() = runBlocking {
        startServer { jsonResponse(successBody(imageBytes())) }
        val store = enabledStore("model-text-only", capability = declaredCapability(CloudMaskMode.NONE))
        val target = store.selectedModelTarget()

        val outcome = service(store).execute(
            CloudEditCommand(
                mode = CloudEditMode.PAINTED_MASK,
                prompt = "repaint",
                geometry = GeometryOps(),
                source = bitmap(),
                paintedMask = bitmap(),
                modelTarget = target
            )
        ) {}

        assertEquals(
            CloudEditInputIssue.MASK_NOT_SUPPORTED,
            (outcome as? CloudEditOutcome.InvalidInput)?.issue
        )
        assertEquals(0, server!!.requestCount())
    }

    @Test
    fun shouldNotSendAnything_whenTheModelOnlyDeclaresAnotherTask() = runBlocking {
        startServer { jsonResponse(successBody(imageBytes())) }
        val store = enabledStore(
            "painted-only",
            capability = CloudModelCapability(
                tasks = setOf(CloudModelTask.PAINTED_MASK_EDIT),
                maskMode = CloudMaskMode.HARD
            )
        )
        val target = store.selectedModelTarget()

        val outcome = service(store).execute(command(target)) {}

        assertEquals(
            "A declared capability is not a licence to upload any task",
            CloudEditInputIssue.MODEL_TASK_NOT_SUPPORTED,
            (outcome as? CloudEditOutcome.InvalidInput)?.issue
        )
        assertEquals(0, server!!.requestCount())
    }

    @Test
    fun shouldNotSendAnything_whenTheUploadExceedsTheDeclaredLongEdge() = runBlocking {
        startServer { jsonResponse(successBody(imageBytes())) }
        val store = enabledStore(
            "tiny-model",
            capability = CloudModelCapability(
                tasks = setOf(CloudModelTask.WHOLE_IMAGE_EDIT),
                maskMode = CloudMaskMode.HARD,
                maxLongEdgePx = 32
            )
        )
        val target = store.selectedModelTarget()

        val outcome = service(store).execute(command(target)) {}

        assertEquals(
            CloudEditInputIssue.UPLOAD_LIMIT_EXCEEDED,
            (outcome as? CloudEditOutcome.InvalidInput)?.issue
        )
        assertEquals(0, server!!.requestCount())
    }

    @Test
    fun shouldFailClosed_whenTheProfileWasDeletedAfterConfirmation() = runBlocking {
        startServer { jsonResponse(successBody(imageBytes())) }
        val store = enabledStore("model-fast", capability = declaredCapability())
        val approved = store.selectedModelTarget()
        check(store.deleteProfile(PROFILE_ID).isSuccess)

        val outcome = service(store).execute(command(approved)) {}

        assertEquals(
            "A deleted profile must never fall back to whatever is active now",
            CloudEditInputIssue.PROVIDER_CONFIG_CHANGED,
            (outcome as? CloudEditOutcome.InvalidInput)?.issue
        )
        assertEquals(0, server!!.requestCount())
    }

    @Test
    fun shouldFailClosed_whenTheEndpointChangedAfterConfirmation() = runBlocking {
        startServer { jsonResponse(successBody(imageBytes())) }
        val store = enabledStore("model-fast", capability = declaredCapability())
        val approved = store.selectedModelTarget()
        val profile = checkNotNull(store.findProfile(PROFILE_ID))
        check(
            store.saveProfile(profile.copy(baseUrl = "https://moved.example.test")).isSuccess
        )

        val outcome = service(store).execute(command(approved)) {}

        assertEquals(
            CloudEditInputIssue.PROVIDER_CONFIG_CHANGED,
            (outcome as? CloudEditOutcome.InvalidInput)?.issue
        )
        assertEquals(0, server!!.requestCount())
    }

    @Test
    fun shouldRefuseMaskedModes_whenALegacyGeminiProfileHasNoMaskProtocol() = runBlocking {
        startServer { jsonResponse(successBody(imageBytes())) }
        val store = enabledStore(
            "legacy-gemini-model",
            capability = null,
            kind = CloudProviderKind.GEMINI,
            legacy = true
        )
        val target = store.selectedModelTarget()

        val outcome = service(store).execute(
            CloudEditCommand(
                mode = CloudEditMode.PAINTED_MASK,
                prompt = "repaint",
                geometry = GeometryOps(),
                source = bitmap(),
                paintedMask = bitmap(),
                modelTarget = target
            )
        ) {}

        assertEquals(
            "A legacy Gemini entry must not claim a mask task it cannot prove",
            CloudEditInputIssue.MODEL_TASK_NOT_SUPPORTED,
            (outcome as? CloudEditOutcome.InvalidInput)?.issue
        )
        assertEquals(0, server!!.requestCount())
    }

    @Test
    fun shouldSendTwoIndependentRequests_whenTheUserSubmitsTwice() = runBlocking {
        startServer { jsonResponse(successBody(imageBytes())) }
        val store = enabledStore("model-fast", capability = declaredCapability())
        val target = store.selectedModelTarget()
        val service = service(store)

        val first = service.execute(command(target)) {}
        val second = service.execute(command(target)) {}

        assertTrue(first is CloudEditOutcome.Applied)
        assertTrue(second is CloudEditOutcome.Applied)
        assertEquals(2, server!!.requestCount())
        server!!.requests.forEach { request ->
            assertEquals("model-fast", parseMultipart(request).text("model"))
        }
    }

    private fun service(store: CloudProviderConfigStore): CloudEditService = CloudEditService(
        photoId = PHOTO_ID,
        providers = ConfigStoreCloudProviderSource(store),
        consent = consent,
        uploads = CloudUploadSanitizer(uploadDir),
        assets = assets,
        maskDirectory = maskDir
    )

    /**
     * Builds an enabled store whose single model ([modelName]) is the stored default.
     *
     * [capability] `null` keeps the model undeclared, which is the state the editor must refuse.
     * [legacy] stores no model list at all, exercising the synthesized legacy entry.
     */
    private fun enabledStore(
        modelName: String,
        capability: CloudModelCapability?,
        kind: CloudProviderKind = CloudProviderKind.OPENAI_COMPATIBLE,
        legacy: Boolean = false,
        baseUrl: String = server!!.url("")
    ): CloudProviderConfigStore {
        val store = CloudProviderConfigStore(
            context.getSharedPreferences("cloud-model-${UUID.randomUUID()}", Context.MODE_PRIVATE),
            ByokSecretStore(secretDir, FakeCipherBackend())
        )
        val profile = CloudProviderProfile(
            profileId = PROFILE_ID,
            displayName = "Loopback gateway",
            kind = kind,
            baseUrl = baseUrl,
            model = if (legacy) modelName else "legacy-profile-model",
            allowLanCleartextHttp = true,
            models = if (legacy) {
                emptyList()
            } else {
                listOf(
                    CloudModel(
                        modelId = "m-selected",
                        displayName = modelName,
                        modelName = modelName,
                        capability = capability
                    )
                )
            },
            activeModelId = if (legacy) "" else "m-selected"
        )
        check(store.saveProfile(profile, ByokCredential(PROFILE_ID, apiKey = "sk-loopback")).isSuccess)
        store.setCloudEnabled(true)
        return store
    }

    private fun command(target: CloudModelTarget?) = CloudEditCommand(
        mode = CloudEditMode.WHOLE_IMAGE,
        prompt = "make it cinematic",
        geometry = GeometryOps(),
        source = bitmap(),
        modelTarget = target
    )

    private fun bitmap(): Bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.BLUE)
    }

    private fun declaredCapability(
        maskMode: CloudMaskMode = CloudMaskMode.HARD
    ) = CloudModelCapability(
        tasks = setOf(
            CloudModelTask.WHOLE_IMAGE_EDIT,
            CloudModelTask.PAINTED_MASK_EDIT
        ),
        maskMode = maskMode
    )

    private fun successBody(bytes: ByteArray): String =
        """{"created":1,"data":[{"b64_json":"${encodeBase64(bytes)}","output_format":"png"}]}"""

    private fun encodeBase64(bytes: ByteArray): String =
        android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)

    private fun startServer(handler: (TestHttpRequest) -> TestHttpResponse) {
        server = LoopbackHttpServer(handler).also { it.start() }
    }

    private companion object {
        const val PHOTO_ID = 11L
        const val PROFILE_ID = "loopback-profile"
    }
}
