package cn.devcxl.photosync.editor.cloud

import java.io.File
import java.util.UUID

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64

import kotlinx.coroutines.runBlocking

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
import cn.devcxl.photosync.editor.domain.LayerRole
import cn.devcxl.photosync.editor.vision.SubjectMask

/**
 * Seam under test: persisted profile → Ark split transport → loopback endpoint → two committed role
 * layers. This is the end-to-end shape of the entry, with no real Ark call.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArkSplitRoundTripTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var uploadDir: File
    private lateinit var assets: AiAssetStore
    private lateinit var consent: CloudConsentStore
    private lateinit var secretDir: File
    private var server: LoopbackHttpServer? = null

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        uploadDir = tempFolder.newFolder("uploads")
        assets = AiAssetStore(tempFolder.newFolder("files"))
        consent = CloudConsentStore(
            context.getSharedPreferences("consent-split-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        )
        consent.accept()
        secretDir = tempFolder.newFolder("secrets")
    }

    @After
    fun tearDown() {
        server?.close()
    }

    @Test
    fun shouldCommitBothRolesFromTheLoopbackEndpoint_whenTheConfiguredModelDeclaresSplit() =
        runBlocking {
            lateinit var captured: TestHttpRequest
            startServer { request ->
                captured = request
                jsonResponse(loopbackSplitBody())
            }
            val store = enabledStore()

            val outcome = service(store).execute(command(), {}) as ArkSplitOutcome.Applied

            assertEquals(LayerRole.SUBJECT, outcome.subject.role)
            assertEquals(LayerRole.BACKGROUND, outcome.background.role)
            assertEquals("ark-split", outcome.subject.providerTag)
            assertEquals(FIXED_MASK_REF, outcome.background.fixedMaskRef)
            assertNotNull(assets.read(outcome.subject.imageRelPath, outcome.subject.sha256))
            assertNotNull(assets.read(outcome.background.imageRelPath, outcome.background.sha256))

            assertEquals("POST", captured.method)
            assertEquals("/api/v3/images/generations", captured.path)
            assertEquals("Bearer ark-loopback-key", captured.header("authorization"))
            val body = captured.jsonObject()
            assertEquals(true, body.getBoolean("layer_decomposition"))
            assertTrue(body.getString("image").startsWith("data:image/jpeg;base64,"))
            assertEquals(false, body.has("background"))
            assertEquals(false, body.has("watermark"))
            assertEquals(false, body.has("mask"))
            assertEquals(1, server!!.requestCount())
            assertTrue("The staged upload must be deleted", uploadDir.listFiles().isNullOrEmpty())
        }

    private fun service(store: CloudProviderConfigStore): ArkSplitEditService = ArkSplitEditService(
        photoId = PHOTO_ID,
        providers = ConfigStoreCloudProviderSource(store),
        splitProviders = ConfigStoreArkSplitProviderSource(store),
        consent = consent,
        uploads = CloudUploadSanitizer(uploadDir),
        assets = assets
    )

    private fun enabledStore(): CloudProviderConfigStore {
        val store = CloudProviderConfigStore(
            context.getSharedPreferences("cloud-split-${UUID.randomUUID()}", Context.MODE_PRIVATE),
            ByokSecretStore(secretDir, FakeCipherBackend())
        )
        val model = CloudModel(
            modelId = "m-ark",
            displayName = "Ark split",
            modelName = "ark-split-model",
            capability = CloudModelCapability(
                tasks = setOf(
                    CloudModelTask.LAYER_DECOMPOSITION,
                    CloudModelTask.BACKGROUND_REPLACE
                ),
                maskMode = CloudMaskMode.SOFT
            )
        )
        val profile = CloudProviderProfile(
            profileId = PROFILE_ID,
            displayName = "Ark loopback",
            kind = CloudProviderKind.ARK,
            baseUrl = server!!.url(""),
            model = model.modelName,
            allowLanCleartextHttp = true,
            models = listOf(model),
            activeModelId = model.modelId
        )
        check(store.saveProfile(profile, ByokCredential(PROFILE_ID, apiKey = "ark-loopback-key")).isSuccess)
        store.setCloudEnabled(true)
        return store
    }

    private fun command(): ArkSplitCommand = ArkSplitCommand(
        prompt = "拆出人物",
        geometry = GeometryOps(),
        source = solidBitmap(64, 48, Color.BLUE),
        subjectMask = SubjectMask(
            width = 64,
            height = 48,
            alpha = FloatArray(64 * 48) { index -> if (index % 64 < 32) 1.0f else 0.0f }
        ),
        sourceAspect = 64.0f / 48.0f,
        fixedMaskRef = FIXED_MASK_REF,
        modelTarget = null
    )

    private fun loopbackSplitBody(): String = JSONObject()
        .put(
            "data",
            JSONArray()
                .put(
                    JSONObject()
                        .put("name", "layer-0")
                        .put("z_index", 0)
                        .put("b64_json", encodeBase64(imageBytes(64, 48, Color.GREEN)))
                )
                .put(
                    JSONObject()
                        .put("name", "person")
                        .put("z_index", 1)
                        .put("bounding_box", JSONObject().put("absolute", JSONArray(listOf(0, 0, 32, 48))))
                        .put("b64_json", encodeBase64(imageBytes(32, 48, Color.RED)))
                )
        )
        .toString()

    private fun solidBitmap(width: Int, height: Int, color: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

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

    private fun encodeBase64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun startServer(handler: (TestHttpRequest) -> TestHttpResponse) {
        server = LoopbackHttpServer(handler).also { it.start() }
    }

    private companion object {
        const val PHOTO_ID = 22L
        const val PROFILE_ID = "ark-split-loopback"
        val FIXED_MASK_REF = "subject_mask_" + "0123456789abcdef".repeat(4) + ".png"
    }
}
