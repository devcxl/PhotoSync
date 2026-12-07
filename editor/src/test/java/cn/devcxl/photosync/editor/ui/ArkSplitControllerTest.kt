package cn.devcxl.photosync.editor.ui

import android.graphics.Bitmap
import android.graphics.Color

import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.ArkSplitCommand
import cn.devcxl.photosync.editor.cloud.ArkSplitExecutor
import cn.devcxl.photosync.editor.cloud.ArkSplitLayerDecision
import cn.devcxl.photosync.editor.cloud.ArkSplitOutcome
import cn.devcxl.photosync.editor.cloud.ArkSplitUse
import cn.devcxl.photosync.editor.cloud.CloudConsentStore
import cn.devcxl.photosync.editor.cloud.CloudEditCommand
import cn.devcxl.photosync.editor.cloud.CloudEditError
import cn.devcxl.photosync.editor.cloud.CloudEditExecutor
import cn.devcxl.photosync.editor.cloud.CloudEditOutcome
import cn.devcxl.photosync.editor.cloud.CloudGeometryDigest
import cn.devcxl.photosync.editor.cloud.CloudMaskMode
import cn.devcxl.photosync.editor.cloud.CloudModel
import cn.devcxl.photosync.editor.cloud.CloudModelCapability
import cn.devcxl.photosync.editor.cloud.CloudModelTarget
import cn.devcxl.photosync.editor.cloud.CloudModelTask
import cn.devcxl.photosync.editor.cloud.CloudProviderKind
import cn.devcxl.photosync.editor.cloud.CloudProviderProfile
import cn.devcxl.photosync.editor.cloud.CloudProviderSource
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.LayerRole
import cn.devcxl.photosync.editor.vision.SubjectMask

/**
 * Seam under test: [ArkSplitController] — the user-visible gates (capability, fixed mask, per-request
 * confirmation), one undo step for both roles, and a fallback that exists only behind a second
 * confirmation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArkSplitControllerTest {

    private val frame: Bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.BLUE)
    }
    private val mask = SubjectMask(
        width = 64,
        height = 48,
        alpha = FloatArray(64 * 48) { index -> if (index % 64 < 32) 1.0f else 0.0f }
    )
    private val undo = EditorUndoController(
        EditGraph().copy(subject = EditGraph().subject.copy(maskRef = FIXED_MASK_REF))
    )

    @Test
    fun shouldNotRequestAnything_whenTheModelDoesNotDeclareSplit() {
        val split = FakeSplitExecutor()
        val host = FakeHost()
        val controller = controller(
            source = source(TASKS_WITHOUT_SPLIT),
            executor = split,
            host = host
        )

        controller.requestSplit()

        assertEquals(0, split.calls)
        assertEquals(R.string.editor_ark_split_model_unsupported, host.lastToast)
        assertNull(host.confirmation)
    }

    @Test
    fun shouldRequireAnArkProfile_beforeShowingTheConfirmation() {
        val split = FakeSplitExecutor()
        val host = FakeHost()
        val controller = controller(
            source = source(SPLIT_TASKS, kind = CloudProviderKind.OPENAI_COMPATIBLE),
            executor = split,
            host = host
        )

        controller.requestSplit()

        assertEquals(0, split.calls)
        assertEquals(R.string.editor_ark_split_requires_ark, host.lastToast)
    }

    @Test
    fun shouldShowTheConfirmationBeforeAnyRequest_whenTheGatesPass() {
        val split = FakeSplitExecutor()
        val host = FakeHost(autoConfirm = false)
        val controller = controller(source = source(SPLIT_TASKS), executor = split, host = host)

        controller.requestSplit()

        assertNotNull("The user must see endpoint, model, upload and cost", host.confirmation)
        assertEquals(0, split.calls)
        assertEquals(1, host.confirmation!!.requestCount)
        assertTrue(host.confirmation!!.extraCostNotice)
        assertEquals(
            cn.devcxl.photosync.editor.cloud.ArkSplitLimits.MAX_LAYERS,
            host.confirmation!!.maxNativeLayers
        )
    }

    @Test
    fun shouldNotSendTheSplit_whenTheFixedMaskChangedAfterConfirmation() {
        val split = FakeSplitExecutor()
        val host = FakeHost(autoConfirm = false)
        val controller = controller(source = source(SPLIT_TASKS), executor = split, host = host)
        controller.requestSplit()
        undo.resetTo(undo.currentGraph.copy(subject = undo.currentGraph.subject.copy(maskRef = OTHER_MASK_REF)))

        val confirmAction = host.pendingConfirm
            ?: throw AssertionError("No confirmation was shown")
        confirmAction()
        flush()

        assertEquals(0, split.calls)
        assertEquals(R.string.editor_cloud_mask_changed, host.lastToast)
    }

    @Test
    fun shouldCommitBothRolesInOneUndoStep_whenTheSplitApplies() {
        val split = FakeSplitExecutor(result = ArkSplitOutcome.Applied(
            subject = layer("subject.png", LayerRole.SUBJECT),
            background = layer("background.png", LayerRole.BACKGROUND),
            decisions = listOf(
                ArkSplitLayerDecision("person", 1, 1.0f, ArkSplitUse.SUBJECT)
            )
        ))
        val host = FakeHost(autoConfirm = true)
        val controller = controller(source = source(SPLIT_TASKS), executor = split, host = host)

        controller.requestSplit()
        flush()

        assertEquals(1, split.calls)
        assertEquals(1, undo.undoDepth)
        assertNotNull(undo.currentGraph.layerForRole(LayerRole.SUBJECT))
        assertNotNull(undo.currentGraph.layerForRole(LayerRole.BACKGROUND))
        assertEquals(FIXED_MASK_REF, undo.currentGraph.layerForRole(LayerRole.SUBJECT)?.fixedMaskRef)
        assertEquals(R.string.editor_ark_split_applied, host.lastToast)
    }

    @Test
    fun shouldNotFallBackAutomatically_whenTheSplitFails() {
        val split = FakeSplitExecutor(
            result = ArkSplitOutcome.Failed(CloudEditError.Timeout())
        )
        val fallback = FakeFallbackExecutor()
        val host = FakeHost(autoConfirm = true)
        val controller = controller(
            source = source(SPLIT_TASKS),
            executor = split,
            host = host,
            fallback = fallback
        )

        controller.requestSplit()
        flush()

        assertEquals(1, split.calls)
        assertEquals("A failed split must not send a second request", 0, fallback.calls)
        assertNotNull(host.failure)
        assertTrue("The model can fall back, so the sheet must offer it", host.failure!!.canFallback)
        assertEquals(R.string.editor_ark_split_reason_timeout, host.failure!!.reasonRes)
        assertEquals(0, undo.undoDepth)
    }

    @Test
    fun shouldRunTheFallbackOnlyAfterItsOwnConfirmation() {
        val split = FakeSplitExecutor(
            result = ArkSplitOutcome.Failed(CloudEditError.Server(500))
        )
        val fallback = FakeFallbackExecutor(
            result = CloudEditOutcome.Applied(layer("fallback.png", LayerRole.BACKGROUND))
        )
        val host = FakeHost(autoConfirm = true)
        val controller = controller(
            source = source(SPLIT_TASKS),
            executor = split,
            host = host,
            fallback = fallback
        )
        controller.requestSplit()
        flush()
        assertEquals(0, fallback.calls)

        host.failure!!.onFallback()
        flush()

        assertEquals(1, fallback.calls)
        assertEquals(1, undo.undoDepth)
        val committed = undo.currentGraph.layerForRole(LayerRole.BACKGROUND)
        assertEquals("fallback.png", committed?.imageRelPath)
        assertEquals(FIXED_MASK_REF, committed?.fixedMaskRef)
        assertEquals(R.string.editor_ark_split_fallback_applied, host.lastToast)
    }

    @Test
    fun shouldHideTheFallback_whenTheModelCannotDoAnOrdinaryMaskedEdit() {
        val split = FakeSplitExecutor(result = ArkSplitOutcome.Failed(CloudEditError.Server(500)))
        val host = FakeHost(autoConfirm = true)
        val controller = controller(
            source = source(setOf(CloudModelTask.LAYER_DECOMPOSITION)),
            executor = split,
            host = host
        )

        controller.requestSplit()
        flush()

        assertTrue(host.failure != null)
        assertEquals(false, host.failure!!.canFallback)
    }

    @Test
    fun shouldIgnoreTheSplitConfirmation_whenItArrivesAfterCancel() {
        val split = FakeSplitExecutor()
        val host = FakeHost(autoConfirm = false)
        val controller = controller(source = source(SPLIT_TASKS), executor = split, host = host)
        controller.requestSplit()
        assertNotNull("The split sheet must be waiting for the user", host.pendingConfirm)

        controller.cancel()
        host.pendingConfirm!!.invoke()

        assertEquals("A cancelled split sheet must never send", 0, split.calls)
        assertEquals(0, undo.undoDepth)
        assertNull(undo.currentGraph.layerForRole(LayerRole.SUBJECT))
    }

    @Test
    fun shouldNotCommit_whenTheSplitIsCancelledInFlight() {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val split = FakeSplitExecutor().apply { this.gate = gate }
        val host = FakeHost(autoConfirm = true)
        val controller = controller(source = source(SPLIT_TASKS), executor = split, host = host)
        controller.requestSplit()
        assertEquals(1, split.calls)

        controller.cancel()
        gate.complete(Unit)

        assertEquals(
            "A split completion that lands after cancel must not write layers",
            0,
            undo.undoDepth
        )
        assertNull(undo.currentGraph.layerForRole(LayerRole.SUBJECT))
    }

    @Test
    fun shouldIgnoreTheFallback_whenItArrivesAfterCancel() {
        val split = FakeSplitExecutor(result = ArkSplitOutcome.Failed(CloudEditError.Server(500)))
        val fallback = FakeFallbackExecutor()
        val host = FakeHost(autoConfirm = true)
        val controller = controller(
            source = source(SPLIT_TASKS),
            executor = split,
            host = host,
            fallback = fallback
        )
        controller.requestSplit()
        assertNotNull(host.failure)

        controller.cancel()
        host.failure!!.onFallback()

        assertEquals("A cancelled failure sheet must not send a fallback", 0, fallback.calls)
        assertEquals(0, undo.undoDepth)
    }

    private fun controller(
        source: CloudProviderSource,
        executor: ArkSplitExecutor,
        host: FakeHost,
        fallback: CloudEditExecutor = FakeFallbackExecutor()
    ): ArkSplitController = ArkSplitController(
        scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
        host = host,
        undoController = undo,
        providers = source,
        executor = executor,
        fallbackExecutor = fallback,
        consent = acceptedConsent(),
        frameDispatcher = kotlinx.coroutines.Dispatchers.Unconfined
    )

    /** The test scope uses [kotlinx.coroutines.Dispatchers.Unconfined], so nothing is pending. */
    private fun flush() = Unit

    private fun acceptedConsent(): CloudConsentStore {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val store = CloudConsentStore(
            context.getSharedPreferences(
                "consent-split-${java.util.UUID.randomUUID()}",
                android.content.Context.MODE_PRIVATE
            )
        )
        store.accept()
        return store
    }

    private fun source(
        tasks: Set<CloudModelTask>,
        kind: CloudProviderKind = CloudProviderKind.ARK
    ): CloudProviderSource {
        val model = CloudModel(
            modelId = "model-ark",
            displayName = "Ark split",
            modelName = "ark-split-model",
            capability = CloudModelCapability(tasks = tasks, maskMode = CloudMaskMode.SOFT)
        )
        val target = CloudModelTarget(
            profileId = PROFILE_ID,
            profileName = "Ark",
            kind = kind,
            baseUrl = "https://ark.example.test",
            model = model
        )
        val profile = CloudProviderProfile(
            profileId = PROFILE_ID,
            displayName = "Ark",
            kind = kind,
            baseUrl = "https://ark.example.test",
            model = "ark-split-model",
            models = listOf(model),
            activeModelId = "model-ark"
        )
        return object : CloudProviderSource {
            override fun isCloudEnabled(): Boolean = true

            /** These suites exercise the experimental layered flows, so they opt in. */
            var layeredEnabled = true

            override fun isLayeredEditingEnabled(): Boolean = layeredEnabled

            override fun activeProfile(): CloudProviderProfile = profile

            override fun createProvider(): Result<cn.devcxl.photosync.editor.cloud.CloudEditProvider> =
                Result.failure(IllegalStateException("not used"))

            override fun selectedModelTarget(): CloudModelTarget = target

            override fun profile(profileId: String): CloudProviderProfile? =
                profile.takeIf { it.profileId == profileId }
        }
    }

    private fun layer(path: String, role: LayerRole): CloudEditLayerRef = CloudEditLayerRef(
        imageRelPath = path,
        sha256 = "0".repeat(64),
        opacity = 100,
        geometryDigest = CloudGeometryDigest.digest(GeometryOpsForTest),
        providerTag = "ark-split",
        role = role,
        fixedMaskRef = FIXED_MASK_REF
    )

    private class FakeSplitExecutor(
        private val result: ArkSplitOutcome = ArkSplitOutcome.Applied(
            subject = CloudEditLayerRef(imageRelPath = "subject.png", role = LayerRole.SUBJECT),
            background = CloudEditLayerRef(imageRelPath = "background.png", role = LayerRole.BACKGROUND),
            decisions = emptyList()
        )
    ) : ArkSplitExecutor {

        var calls = 0
            private set

        /** When set, the request stays in flight until the test completes it. */
        var gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

        override suspend fun execute(
            command: ArkSplitCommand,
            onStage: (cn.devcxl.photosync.editor.cloud.CloudJobStage) -> Unit
        ): ArkSplitOutcome {
            calls++
            gate?.await()
            return result
        }
    }

    private class FakeFallbackExecutor(
        private val result: CloudEditOutcome = CloudEditOutcome.Failed(CloudEditError.Server(500))
    ) : CloudEditExecutor {

        var calls = 0
            private set

        override suspend fun execute(
            command: CloudEditCommand,
            onStage: (cn.devcxl.photosync.editor.cloud.CloudJobStage) -> Unit
        ): CloudEditOutcome {
            calls++
            return result
        }
    }

    private class FakeHost(private val autoConfirm: Boolean = true) : ArkSplitHost {

        var confirmation: ArkSplitConfirmation? = null
            private set
        var pendingConfirm: (() -> Unit)? = null
            private set
        var failure: Failure? = null
            private set
        var lastToast: Int? = null
            private set

        override fun currentFrame(): Bitmap? = Bitmap.createBitmap(
            64,
            48,
            Bitmap.Config.ARGB_8888
        ).apply { eraseColor(Color.BLUE) }

        override fun subjectMask(): SubjectMask = SubjectMask(
            width = 64,
            height = 48,
            alpha = FloatArray(64 * 48) { index -> if (index % 64 < 32) 1.0f else 0.0f }
        )

        override fun sourceFrameAspect(): Float = 64.0f / 48.0f

        override fun showProgress(labelRes: Int, initialPercent: Int) = Unit

        override fun updateProgress(labelRes: Int, percent: Int) = Unit

        override fun hideProgress() = Unit

        override fun showToast(messageRes: Int) {
            lastToast = messageRes
        }

        override fun showConsentDialog(onAccepted: () -> Unit) = onAccepted()

        override fun showSplitConfirmation(
            confirmation: ArkSplitConfirmation,
            onConfirm: () -> Unit
        ) {
            this.confirmation = confirmation
            pendingConfirm = onConfirm
            if (autoConfirm) onConfirm()
        }

        override fun showSplitFailure(
            reasonRes: Int,
            canFallback: Boolean,
            onFallback: () -> Unit
        ) {
            failure = Failure(reasonRes, canFallback, onFallback)
        }

        override fun onGraphCommitted(graph: EditGraph) = Unit
    }

    private class Failure(val reasonRes: Int, val canFallback: Boolean, val onFallback: () -> Unit)

    private companion object {
        const val PROFILE_ID = "ark-profile"
        const val FIXED_MASK_REF = "subject_mask_0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef.png"
        const val OTHER_MASK_REF = "subject_mask_fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210.png"
        val GeometryOpsForTest = cn.devcxl.photosync.editor.domain.GeometryOps()
        val SPLIT_TASKS: Set<CloudModelTask> = setOf(
            CloudModelTask.LAYER_DECOMPOSITION,
            CloudModelTask.BACKGROUND_REPLACE
        )
        val TASKS_WITHOUT_SPLIT: Set<CloudModelTask> = setOf(CloudModelTask.BACKGROUND_REPLACE)
    }
}

