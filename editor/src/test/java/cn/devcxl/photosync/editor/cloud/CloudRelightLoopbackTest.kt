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

import cn.devcxl.photosync.editor.domain.AiAssetKind
import cn.devcxl.photosync.editor.domain.AiAssetStore
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.domain.LayerRole
import cn.devcxl.photosync.editor.vision.SubjectMask
import cn.devcxl.photosync.editor.vision.SubjectMaskCodec

/**
 * Seam under test: [CloudRelightService] against a loopback endpoint — what actually leaves the
 * device for the extra relight request.
 *
 * The relight is a second upload of the same photo, so the tests assert the two things a second path
 * can silently get wrong: (1) a configuration or capability change after the confirmation spends no
 * request and uploads nothing; (2) the uploaded frame is the background candidate the user is about
 * to accept, and the uploaded mask follows the same Pass A mapping as the main edit.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CloudRelightLoopbackTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var uploadDir: File
    private lateinit var maskDir: File
    private lateinit var filesDir: File
    private lateinit var assets: AiAssetStore
    private lateinit var consent: CloudConsentStore
    private lateinit var secretDir: File
    private var server: LoopbackHttpServer? = null

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        uploadDir = tempFolder.newFolder("uploads")
        maskDir = tempFolder.newFolder("masks")
        filesDir = tempFolder.newFolder("files")
        assets = AiAssetStore(filesDir)
        consent = CloudConsentStore(
            context.getSharedPreferences("consent-relight-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        )
        secretDir = tempFolder.newFolder("secrets")
        consent.accept()
    }

    @After
    fun tearDown() {
        server?.close()
    }

    @Test
    fun shouldSendNothing_whenTheProfileWasDeletedAfterTheRelightWasConfirmed() = runBlocking {
        startServer { jsonResponse(successBody(imageBytes(WIDTH, HEIGHT))) }
        val store = enabledStore(capability = relightCapability())
        val approved = store.selectedModelTarget()
        val command = command(target = approved, geometry = GeometryOps())
        check(store.deleteProfile(PROFILE_ID).isSuccess)

        val outcome = service(store).executeRelight(command, onStage = {})

        assertEquals(
            CloudEditInputIssue.PROVIDER_CONFIG_CHANGED,
            (outcome as? CloudRelightOutcome.InvalidInput)?.issue
        )
        assertEquals("The relight must never fall back to whatever is active", 0, server!!.requestCount())
    }

    @Test
    fun shouldSendNothing_whenTheEndpointMovedAfterTheRelightWasConfirmed() = runBlocking {
        startServer { jsonResponse(successBody(imageBytes(WIDTH, HEIGHT))) }
        val store = enabledStore(capability = relightCapability())
        val approved = store.selectedModelTarget()
        val command = command(target = approved, geometry = GeometryOps())
        val profile = checkNotNull(store.findProfile(PROFILE_ID))
        check(store.saveProfile(profile.copy(baseUrl = "https://moved.example.test")).isSuccess)

        val outcome = service(store).executeRelight(command, onStage = {})

        assertEquals(
            CloudEditInputIssue.PROVIDER_CONFIG_CHANGED,
            (outcome as? CloudRelightOutcome.InvalidInput)?.issue
        )
        assertEquals(0, server!!.requestCount())
    }

    @Test
    fun shouldSendNothing_whenTheModelWasRenamedAfterTheRelightWasConfirmed() = runBlocking {
        startServer { jsonResponse(successBody(imageBytes(WIDTH, HEIGHT))) }
        val store = enabledStore(capability = relightCapability())
        val approved = store.selectedModelTarget()
        val command = command(target = approved, geometry = GeometryOps())
        check(
            store.saveModel(
                PROFILE_ID,
                CloudModel(
                    modelId = "m-relight",
                    displayName = "Relight model",
                    modelName = "renamed-model",
                    capability = relightCapability()
                )
            ).isSuccess
        )

        val outcome = service(store).executeRelight(command, onStage = {})

        assertEquals(
            CloudEditInputIssue.PROVIDER_CONFIG_CHANGED,
            (outcome as? CloudRelightOutcome.InvalidInput)?.issue
        )
        assertEquals(0, server!!.requestCount())
    }

    @Test
    fun shouldSendNothing_whenTheModelCannotDoASubjectLocalRelight() = runBlocking {
        startServer { jsonResponse(successBody(imageBytes(WIDTH, HEIGHT))) }
        val store = enabledStore(
            capability = CloudModelCapability(
                tasks = setOf(CloudModelTask.WHOLE_IMAGE_EDIT),
                maskMode = CloudMaskMode.HARD
            )
        )
        val command = command(target = store.selectedModelTarget(), geometry = GeometryOps())

        val outcome = service(store).executeRelight(command, onStage = {})

        assertEquals(
            "A whole-image model must not be asked for a subject-local relight",
            CloudEditInputIssue.MODEL_TASK_NOT_SUPPORTED,
            (outcome as? CloudRelightOutcome.InvalidInput)?.issue
        )
        assertEquals(0, server!!.requestCount())
    }

    @Test
    fun shouldUploadTheBackgroundCandidate_theUserIsAboutToAccept() = runBlocking {
        startServer { jsonResponse(successBody(imageBytes(WIDTH, HEIGHT))) }
        val store = enabledStore(capability = relightCapability())
        val command = command(
            target = store.selectedModelTarget(),
            geometry = GeometryOps(),
            frame = splitFrame(subject = Color.GRAY, oldBackground = Color.RED),
            candidateColor = Color.BLUE
        )

        val outcome = service(store).executeRelight(command, onStage = {})

        assertTrue("expected a preview, got $outcome", outcome is CloudRelightOutcome.Preview)
        val upload = parseMultipart(server!!.requests.single()).part("image").bytes
        val bitmap = decode(upload)
        try {
            val subject = bitmap.getPixel(WIDTH / 4, HEIGHT / 2)
            val background = bitmap.getPixel(WIDTH * 3 / 4, HEIGHT / 2)
            assertNear("the subject half must stay the original subject", Color.GRAY, subject)
            assertNear("the background half must be the candidate, not the old background", Color.BLUE, background)
            assertTrue(
                "the old background colour must not be uploaded",
                !closeTo(Color.RED, background)
            )
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun shouldMapTheUploadedMaskThroughPassA_whenTheCanvasIsMirrored() = runBlocking {
        startServer { jsonResponse(successBody(imageBytes(WIDTH, HEIGHT))) }
        val store = enabledStore(capability = relightCapability())

        service(store).executeRelight(
            command(target = store.selectedModelTarget(), geometry = GeometryOps()),
            onStage = {}
        )
        service(store).executeRelight(
            command(
                target = store.selectedModelTarget(),
                geometry = GeometryOps(flipH = true)
            ),
            onStage = {}
        )

        val identityMask = decode(parseMultipart(server!!.requests[0]).part("mask").bytes)
        val flippedMask = decode(parseMultipart(server!!.requests[1]).part("mask").bytes)
        try {
            // The fixed mask keeps the left half of the pre-crop source as the subject.
            assertEquals(
                "identity: the subject half is the editable (transparent) half",
                0,
                Color.alpha(identityMask.getPixel(WIDTH / 4, HEIGHT / 2))
            )
            assertEquals(
                255,
                Color.alpha(identityMask.getPixel(WIDTH * 3 / 4, HEIGHT / 2))
            )
            assertEquals(
                "a horizontal flip must move the editable half to the right",
                255,
                Color.alpha(flippedMask.getPixel(WIDTH / 4, HEIGHT / 2))
            )
            assertEquals(
                0,
                Color.alpha(flippedMask.getPixel(WIDTH * 3 / 4, HEIGHT / 2))
            )
        } finally {
            identityMask.recycle()
            flippedMask.recycle()
        }
    }

    private fun service(store: CloudProviderConfigStore): CloudRelightService = CloudRelightService(
        photoId = PHOTO_ID,
        providers = ConfigStoreCloudProviderSource(store),
        consent = consent,
        uploads = CloudUploadSanitizer(uploadDir),
        assets = assets,
        maskDirectory = maskDir
    )

    private fun command(
        target: CloudModelTarget?,
        geometry: GeometryOps,
        frame: Bitmap = splitFrame(subject = Color.GRAY, oldBackground = Color.RED),
        candidateColor: Int = Color.BLUE
    ): CloudRelightCommand {
        val mask = subjectMask()
        val maskBytes = SubjectMaskCodec.encode(mask)
            ?: throw AssertionError("the fixed mask could not be encoded")
        val fixedMaskRef = assets.write(PHOTO_ID, AiAssetKind.SUBJECT_MASK, maskBytes)
            ?.relativePath
            ?: throw AssertionError("the fixed mask could not be stored")
        val candidate = assets.write(
            PHOTO_ID,
            AiAssetKind.CLOUD_LAYER,
            imageBytes(WIDTH, HEIGHT, Bitmap.CompressFormat.PNG, candidateColor)
        ) ?: throw AssertionError("the candidate background could not be stored")
        return CloudRelightCommand(
            geometry = geometry,
            source = frame,
            subjectMask = mask,
            fixedMaskRef = fixedMaskRef,
            backgroundLayer = CloudEditLayerRef(
                imageRelPath = candidate.relativePath,
                sha256 = candidate.sha256,
                geometryDigest = CloudGeometryDigest.digest(geometry),
                role = LayerRole.BACKGROUND,
                fixedMaskRef = fixedMaskRef
            ),
            sourceAspect = WIDTH.toFloat() / HEIGHT.toFloat(),
            modelTarget = target
        )
    }

    /** 4:3 fixed mask whose subject is the left half of the pre-crop source. */
    private fun subjectMask(): SubjectMask = SubjectMask(
        width = 8,
        height = 6,
        alpha = FloatArray(48) { index -> if (index % 8 < 4) 1.0f else 0.0f }
    )

    /** Left half subject, right half background: the two halves a masked edit must keep apart. */
    private fun splitFrame(subject: Int, oldBackground: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint()
        paint.color = subject
        canvas.drawRect(0f, 0f, WIDTH / 2f, HEIGHT.toFloat(), paint)
        paint.color = oldBackground
        canvas.drawRect(WIDTH / 2f, 0f, WIDTH.toFloat(), HEIGHT.toFloat(), paint)
        return bitmap
    }

    private fun decode(bytes: ByteArray): Bitmap =
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw AssertionError("the uploaded part was not a decodable image")

    private fun assertNear(what: String, expected: Int, actual: Int) {
        if (closeTo(expected, actual)) return
        throw AssertionError(
            "$what: expected ${channel(expected)} but was ${channel(actual)}"
        )
    }

    private fun closeTo(expected: Int, actual: Int): Boolean =
        kotlin.math.abs(Color.red(expected) - Color.red(actual)) <= JPEG_TOLERANCE &&
            kotlin.math.abs(Color.green(expected) - Color.green(actual)) <= JPEG_TOLERANCE &&
            kotlin.math.abs(Color.blue(expected) - Color.blue(actual)) <= JPEG_TOLERANCE

    private fun channel(color: Int): String =
        "(${Color.red(color)}, ${Color.green(color)}, ${Color.blue(color)})"

    /**
     * Builds an enabled store with one model that declares [capability].
     *
     * The loopback endpoint keeps LAN cleartext allowed, exactly like the existing service tests.
     */
    private fun enabledStore(capability: CloudModelCapability?): CloudProviderConfigStore {
        val store = CloudProviderConfigStore(
            context.getSharedPreferences("cloud-relight-${UUID.randomUUID()}", Context.MODE_PRIVATE),
            ByokSecretStore(secretDir, FakeCipherBackend())
        )
        val profile = CloudProviderProfile(
            profileId = PROFILE_ID,
            displayName = "Loopback relight",
            kind = CloudProviderKind.OPENAI_COMPATIBLE,
            baseUrl = server!!.url(""),
            model = "legacy-profile-model",
            allowLanCleartextHttp = true,
            models = listOf(
                CloudModel(
                    modelId = "m-relight",
                    displayName = "Relight model",
                    modelName = "model-relight",
                    capability = capability
                )
            ),
            activeModelId = "m-relight"
        )
        check(
            store.saveProfile(profile, ByokCredential(PROFILE_ID, apiKey = "sk-loopback")).isSuccess
        )
        store.setCloudEnabled(true)
        return store
    }

    private fun relightCapability(): CloudModelCapability = CloudModelCapability(
        tasks = setOf(
            CloudModelTask.WHOLE_IMAGE_EDIT,
            CloudModelTask.PAINTED_MASK_EDIT,
            CloudModelTask.BACKGROUND_REPLACE
        ),
        maskMode = CloudMaskMode.HARD
    )

    private fun successBody(bytes: ByteArray): String =
        """{"created":1,"data":[{"b64_json":"${encodeBase64(bytes)}","output_format":"png"}]}"""

    private fun encodeBase64(bytes: ByteArray): String =
        android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)

    private fun startServer(handler: (TestHttpRequest) -> TestHttpResponse) {
        server = LoopbackHttpServer(handler).also { it.start() }
    }

    private companion object {
        const val PHOTO_ID = 13L
        const val PROFILE_ID = "loopback-relight"
        const val WIDTH = 64
        const val HEIGHT = 48

        /** JPEG round-trip plus chroma subsampling; the frames are flat colour regions. */
        const val JPEG_TOLERANCE = 24
    }
}
