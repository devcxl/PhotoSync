package cn.devcxl.photosync.editor.ui.panels

import java.util.UUID

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView

import androidx.appcompat.view.ContextThemeWrapper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.CloudConsentStore
import cn.devcxl.photosync.editor.cloud.PromptTemplate
import cn.devcxl.photosync.editor.cloud.TetherCloudGate
import cn.devcxl.photosync.editor.contract.EditStore
import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.editor.contract.PhotoEditRecord
import cn.devcxl.photosync.editor.contract.UserPresetRecord
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditGraphJsonCodec
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.ToneOps
import cn.devcxl.photosync.editor.ui.EditorFeedback
import cn.devcxl.photosync.editor.ui.workspace.EditorModalRequest

/**
 * Seam under test: [PresetPanelBinder] live-tether toggling — a preset carrying a cloud prompt
 * template requires cloud readiness and the automatic-sending consent before becoming live, while
 * ordinary presets, disabling a live preset and cancelling consent keep their existing behaviour.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class PresetCloudTemplateLiveTest {

    private lateinit var context: ContextThemeWrapper
    private lateinit var binding: ActivityEditorBinding
    private lateinit var store: FakeStore
    private lateinit var owner: TestLifecycleOwner
    private lateinit var undo: EditorUndoController
    private lateinit var feedback: RecordingFeedback
    private lateinit var host: RecordingHost
    private lateinit var consent: CloudConsentStore
    private lateinit var gate: FakeGate
    private lateinit var binder: PresetPanelBinder
    private val requests = mutableListOf<EditorModalRequest>()
    private var originalStore: EditStore? = null

    private val templatePreset = UserPresetRecord(
        id = "user_ai",
        name = "AI Look",
        graphSubsetJson = EditGraphJsonCodec.encode(EditGraph(tone = ToneOps(exposure = 0.3f))),
        cloudTemplateId = "tpl_a"
    )
    private val plainPreset = UserPresetRecord(
        id = "user_plain",
        name = "Plain Look",
        graphSubsetJson = EditGraphJsonCodec.encode(EditGraph(tone = ToneOps(contrast = 10)))
    )

    @Before
    fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        context = ContextThemeWrapper(
            application,
            androidx.appcompat.R.style.Theme_AppCompat_NoActionBar
        )
        binding = ActivityEditorBinding.inflate(LayoutInflater.from(context))
        store = FakeStore(listOf(templatePreset, plainPreset))
        originalStore = EditorHostRegistry.editStore
        EditorHostRegistry.editStore = store
        owner = TestLifecycleOwner()
        undo = EditorUndoController()
        feedback = RecordingFeedback()
        host = RecordingHost()
        consent = CloudConsentStore(
            application.getSharedPreferences(
                "live-consent-${UUID.randomUUID()}",
                Context.MODE_PRIVATE
            )
        )
        gate = FakeGate()
        binder = PresetPanelBinder(
            context = context,
            binding = binding,
            undoController = undo,
            owner = owner,
            feedback = feedback,
            host = host,
            modalRequester = { request ->
                requests += request
                true
            },
            cloudConsent = consent,
            tetherCloudGate = gate
        )
        binder.setVisible(true)
        ShadowLooper.idleMainLooper()
    }

    @After
    fun tearDown() {
        EditorHostRegistry.editStore = originalStore
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun shouldRejectEnablingCloudPreset_whenCloudOrProviderIsNotReady() {
        gate.ready = false
        openLiveAction(templatePreset.id)

        clickLiveAction()

        awaitCondition { feedback.lastRes == R.string.editor_preset_live_requires_cloud }
        assertNull(store.liveFlow.value)
        assertTrue("no consent sheet may be shown when the gate fails", requests.isEmpty())
        assertFalse(consent.isAccepted())
        assertFalse(consent.isAutoTetherAccepted())
    }

    @Test
    fun shouldRequireConsentAndEnableAfterAccept_whenCloudPresetIsEnabled() {
        gate.ready = true
        openLiveAction(templatePreset.id)

        clickLiveAction()

        awaitCondition { requests.size == 1 }
        val request = requests.single() as EditorModalRequest.CloudAutoTetherConsent
        assertNull("preset must not become live before consent", store.liveFlow.value)
        assertFalse(consent.isAutoTetherAccepted())

        request.onAccept()

        assertEquals(templatePreset.id, store.liveFlow.value)
        assertTrue(consent.isAutoTetherAccepted())
        assertEquals(R.string.editor_preset_live_on, feedback.lastRes)
    }

    @Test
    fun shouldKeepPreviousLivePreset_whenConsentIsCancelled() {
        store.liveFlow.value = plainPreset.id
        gate.ready = true
        openLiveAction(templatePreset.id)

        clickLiveAction()

        awaitCondition { requests.size == 1 }
        val request = requests.single() as EditorModalRequest.CloudAutoTetherConsent
        request.onCancel()

        assertEquals(plainPreset.id, store.liveFlow.value)
        assertFalse(consent.isAutoTetherAccepted())
        assertEquals(1, requests.size)
    }

    @Test
    fun shouldEnableWithoutDialogAndKeepManualConsentSeparate_whenAutoConsentWasAlreadyAccepted() {
        gate.ready = true
        consent.acceptAutoTether()
        assertFalse(consent.isAccepted())
        openLiveAction(templatePreset.id)

        clickLiveAction()

        awaitCondition { store.liveFlow.value == templatePreset.id }
        assertTrue(requests.isEmpty())
        assertEquals(R.string.editor_preset_live_on, feedback.lastRes)
        assertFalse(consent.isAccepted())
    }

    @Test
    fun shouldTogglePlainPresetWithoutGateOrConsent() {
        gate.ready = false
        openLiveAction(plainPreset.id)

        clickLiveAction()

        assertEquals(plainPreset.id, store.liveFlow.value)
        assertEquals(0, gate.calls)
        assertTrue(requests.isEmpty())
        assertEquals(R.string.editor_preset_live_on, feedback.lastRes)

        openLiveAction(plainPreset.id)
        clickLiveAction()

        assertNull(store.liveFlow.value)
        assertEquals(0, gate.calls)
        assertTrue(requests.isEmpty())
        assertEquals(R.string.editor_preset_live_off, feedback.lastRes)
    }

    @Test
    fun shouldDisableCloudPresetWithoutGateOrConsent_whenItIsAlreadyLive() {
        store.liveFlow.value = templatePreset.id
        gate.ready = false
        openLiveAction(templatePreset.id)

        clickLiveAction()

        assertNull(store.liveFlow.value)
        assertEquals(0, gate.calls)
        assertTrue(requests.isEmpty())
        assertEquals(R.string.editor_preset_live_off, feedback.lastRes)
    }

    @Test
    fun shouldShowConsentOnlyOnce_whenCloudPresetIsEnabledAgainAfterDisabling() {
        gate.ready = true
        openLiveAction(templatePreset.id)
        clickLiveAction()
        awaitCondition { requests.size == 1 }
        (requests.single() as EditorModalRequest.CloudAutoTetherConsent).onAccept()

        openLiveAction(templatePreset.id)
        clickLiveAction()
        assertNull(store.liveFlow.value)

        openLiveAction(templatePreset.id)
        clickLiveAction()
        awaitCondition { store.liveFlow.value == templatePreset.id }

        assertEquals(1, requests.size)
    }

    private fun openLiveAction(presetId: String) {
        ShadowLooper.idleMainLooper()
        val chip = requireNotNull(findChipByTag(binding.presetPanel.presetChipContainer, presetId))
        assertTrue(chip.performLongClick())
        ShadowLooper.idleMainLooper()
        assertEquals(View.VISIBLE, binding.presetPanel.presetActionRow.visibility)
    }

    private fun clickLiveAction() {
        assertTrue(binding.presetPanel.presetActionLive.performClick())
        ShadowLooper.idleMainLooper()
    }

    private fun findChipByTag(container: android.view.ViewGroup, tag: String): TextView? {
        for (index in 0 until container.childCount) {
            val child = container.getChildAt(index)
            if (child is TextView && child.tag == tag) return child
        }
        return null
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            if (condition()) return
            Thread.sleep(5)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Timed out waiting for live preset action", condition())
    }

    private class FakeGate(var ready: Boolean = false) : TetherCloudGate {
        var calls = 0

        override fun isReady(): Boolean {
            calls++
            return ready
        }
    }

    private class RecordingHost : PresetPanelBinder.Host {
        override fun onPresetApplied(graph: EditGraph) = Unit
        override fun onPresetCleared(): Boolean = true
    }

    private class RecordingFeedback : EditorFeedback {
        var lastRes: Int? = null

        override fun show(messageRes: Int) {
            lastRes = messageRes
        }

        override fun show(message: CharSequence) = Unit
    }

    private class TestLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this).apply {
            currentState = Lifecycle.State.RESUMED
        }

        override val lifecycle: Lifecycle
            get() = registry
    }

    private class FakeStore(initial: List<UserPresetRecord>) : EditStore {
        private val presetsFlow = MutableStateFlow(initial)
        val liveFlow = MutableStateFlow<String?>(null)

        override suspend fun getEditForPhoto(photoId: Long): PhotoEditRecord? = null

        override suspend fun saveEditForPhoto(
            photoId: Long,
            graph: EditGraph,
            previewCachePath: String?
        ) = Unit

        override suspend fun deleteEditForPhoto(photoId: Long) = Unit

        override fun observeEditedPhotoMap(): Flow<Map<Long, PhotoEditRecord>> = emptyFlow()

        override fun observePresets(): Flow<List<UserPresetRecord>> = presetsFlow

        override suspend fun listPresets(): List<UserPresetRecord> = presetsFlow.value

        override suspend fun getPreset(id: String): UserPresetRecord? =
            presetsFlow.value.firstOrNull { it.id == id }

        override suspend fun savePreset(preset: UserPresetRecord) {
            presetsFlow.value = presetsFlow.value.filterNot { it.id == preset.id } + preset
        }

        override suspend fun renamePreset(id: String, newName: String) = Unit

        override suspend fun deletePreset(id: String) = Unit

        override fun getLiveTetherPresetId(): String? = liveFlow.value

        override fun setLiveTetherPresetId(presetId: String?) {
            liveFlow.value = presetId
        }

        override fun observeLiveTetherPresetId(): Flow<String?> = liveFlow
    }
}
