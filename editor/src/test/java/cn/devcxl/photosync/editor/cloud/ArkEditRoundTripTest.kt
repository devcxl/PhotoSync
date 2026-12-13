package cn.devcxl.photosync.editor.cloud

import java.io.File
import java.util.UUID

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Base64

import kotlinx.coroutines.runBlocking

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/**
 * Seam under test: the Ark provider reached through [CloudEditService] and the persisted catalogue —
 * from a user command to the loopback endpoint and back into a committed edit layer.
 *
 * This is the issue's round trip: no real Ark call, only the protocol stand-in.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArkEditRoundTripTest {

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
            context.getSharedPreferences("consent-ark-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        )
        consent.accept()
        secretDir = tempFolder.newFolder("secrets")
    }

    @After
    fun tearDown() {
        server?.close()
    }

    @Test
    fun shouldCommitTheLoopbackImageAsAnArkLayer_whenAPaintedEditRuns() = runBlocking {
        val resultBytes = imageBytes(width = 32, height = 24, color = Color.GREEN)
        startServer { jsonResponse("""{"data":[{"b64_json":"${encodeBase64(resultBytes)}"}]}""") }
        val store = arkStore()
        val target = store.selectedModelTarget()

        val outcome = service(store).execute(
            CloudEditCommand(
                mode = CloudEditMode.PAINTED_MASK,
                prompt = "把左半边换成木地板",
                geometry = GeometryOps(),
                source = solidBitmap(64, 48, Color.BLUE),
                paintedMask = paintedHalfBitmap(64, 48),
                modelTarget = target
            )
        ) {}

        val applied = outcome as? CloudEditOutcome.Applied
            ?: throw AssertionError("Expected the loopback image to become a layer")
        assertEquals("ark", applied.layer.providerTag)
        assertNotNull("A local edit keeps its blend mask", applied.layer.maskRelPath)
        assertNotNull(assets.read(applied.layer.imageRelPath, applied.layer.sha256))

        val request = server!!.requests.single()
        assertEquals("POST", request.method)
        assertEquals("/api/v3/images/generations", request.path)
        assertEquals("Bearer ark-loopback-key", request.header("authorization"))
        val body = request.jsonObject()
        assertEquals("ark-model-loopback", body.getString("model"))
        assertFalse("Ark has no mask parameter", body.has("mask"))
        val prompt = body.getString("prompt")
        assertTrue("The user prompt must be kept", prompt.startsWith("把左半边换成木地板"))
        val box = bboxOf(prompt) ?: throw AssertionError("No <bbox> marker in: $prompt")
        assertEquals(0, box[0])
        assertEquals(0, box[1])
        assertTrue(
            "The editable left half must map to roughly half of the 0-999 space: ${box[2]}",
            box[2] in 480..510
        )
        assertEquals(999, box[3])
        assertTrue(
            "The sanitized upload is re-encoded as JPEG before it leaves the device",
            dataUrlBytes(body.getString("image")).let { it.size >= 3 && it[0] == 0xFF.toByte() }
        )

        assertTrue("The upload folder must be empty", uploadDir.listFiles().isNullOrEmpty())
        assertTrue("The mask folder must be empty", maskDir.listFiles().isNullOrEmpty())
    }

    private fun service(store: CloudProviderConfigStore): CloudEditService = CloudEditService(
        photoId = PHOTO_ID,
        providers = ConfigStoreCloudProviderSource(store),
        consent = consent,
        uploads = CloudUploadSanitizer(uploadDir),
        assets = assets,
        maskDirectory = maskDir
    )

    private fun arkStore(): CloudProviderConfigStore {
        val store = CloudProviderConfigStore(
            context.getSharedPreferences("cloud-ark-${UUID.randomUUID()}", Context.MODE_PRIVATE),
            ByokSecretStore(secretDir, FakeCipherBackend())
        )
        val profile = CloudProviderProfile(
            profileId = PROFILE_ID,
            displayName = "Ark loopback",
            kind = CloudProviderKind.ARK,
            baseUrl = server!!.url(""),
            model = "ark-model-loopback",
            allowLanCleartextHttp = true,
            models = listOf(
                CloudModel(
                    modelId = "m-ark",
                    displayName = "Ark loopback model",
                    modelName = "ark-model-loopback",
                    capability = CloudModelCapability(
                        tasks = setOf(
                            CloudModelTask.WHOLE_IMAGE_EDIT,
                            CloudModelTask.PAINTED_MASK_EDIT
                        ),
                        maskMode = CloudMaskMode.SOFT
                    )
                )
            ),
            activeModelId = "m-ark"
        )
        check(store.saveProfile(profile, ByokCredential(PROFILE_ID, apiKey = "ark-loopback-key")).isSuccess)
        store.setCloudEnabled(true)
        return store
    }

    private fun bboxOf(prompt: String): List<Int>? = Regex("""<bbox>(\d+) (\d+) (\d+) (\d+)</bbox>""")
        .find(prompt)
        ?.groupValues
        ?.drop(1)
        ?.map(String::toInt)

    private fun dataUrlBytes(dataUrl: String): ByteArray {
        assertTrue("The image must be a base64 data URL", dataUrl.startsWith("data:image/jpeg;base64,"))
        return Base64.decode(dataUrl.substringAfter(','), Base64.DEFAULT)
    }

    private fun solidBitmap(width: Int, height: Int, color: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun paintedHalfBitmap(width: Int, height: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).drawRect(
            0f,
            0f,
            width / 2f,
            height.toFloat(),
            Paint().apply { color = Color.WHITE }
        )
        return bitmap
    }

    private fun encodeBase64(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun startServer(handler: (TestHttpRequest) -> TestHttpResponse) {
        server = LoopbackHttpServer(handler).also { it.start() }
    }

    private companion object {
        const val PHOTO_ID = 12L
        const val PROFILE_ID = "ark-loopback-profile"
    }
}
