package cn.devcxl.photosync.editor.ui.workspace

import java.io.File
import java.io.InputStream
import kotlin.math.roundToInt

import android.os.SystemClock
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.View.MeasureSpec
import android.widget.TextView

import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowListPopupWindow
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowPopupMenu

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.PromptTemplate
import cn.devcxl.photosync.editor.cloud.PromptTemplateStore
import cn.devcxl.photosync.editor.contract.EditStore
import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.editor.contract.PhotoEditRecord
import cn.devcxl.photosync.editor.contract.UserPresetRecord
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.BaseLook
import cn.devcxl.photosync.editor.domain.BuiltinPresets
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditGraphJsonCodec
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.LiquifyBrushSettings
import cn.devcxl.photosync.editor.domain.RawDenoiseOps
import cn.devcxl.photosync.editor.domain.SkyAssetType
import cn.devcxl.photosync.editor.storage.SkyCustomAsset
import cn.devcxl.photosync.editor.domain.SkyOps
import cn.devcxl.photosync.editor.domain.SubjectBackgroundMode
import cn.devcxl.photosync.editor.domain.ToneOps
import cn.devcxl.photosync.editor.lut.CubeLutStore
import cn.devcxl.photosync.editor.ui.EditorEditLock
import cn.devcxl.photosync.editor.ui.EditorFeedback
import cn.devcxl.photosync.editor.ui.EditorTestWindow
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool
import cn.devcxl.photosync.editor.ui.panels.EditorPanelController
import cn.devcxl.photosync.editor.ui.panels.EditorPanelKey

/**
 * Seam under test: the real landscape layout, [EditorWorkspaceController],
 * [EditorPanelController] and inline drawer panels. Covers ticket #78: preset long-press action
 * row with inline delete confirmation and arbitrated rename modal, sky inline delete confirmation,
 * RAW ISO expandable inline choices, no PopupMenu/Spinner/AlertDialog, export edit-lock and modal
 * input blocking without treating these affordances as application modals.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class EditorNonModalControlsTest {

    private lateinit var application: android.app.Application
    private lateinit var context: ContextThemeWrapper
    private lateinit var binding: ActivityEditorBinding
    private lateinit var testWindow: EditorTestWindow
    private lateinit var store: FakePresetStore
    private var originalStore: EditStore? = null
    private lateinit var editLock: EditorEditLock
    private lateinit var undo: EditorUndoController
    private lateinit var owner: TestLifecycleOwner
    private lateinit var presenter: RecordingModalPresenter
    private lateinit var ime: FakeImeController
    private lateinit var panelHost: RecordingPanelHost
    private lateinit var panel: EditorPanelController
    private lateinit var workspaceHost: ConnectedWorkspaceHost
    private lateinit var controller: EditorWorkspaceController
    private lateinit var feedback: RecordingFeedback

    private val density: Float
        get() = binding.root.resources.displayMetrics.density
    private var lastWidthDp: Float = 800f
    private var lastHeightDp: Float = 360f

    private val builtinPreset = UserPresetRecord(
        id = BuiltinPresets.CLEAN_PORTRAIT_ID,
        name = "Clean Portrait",
        graphSubsetJson = BuiltinPresets.specs().first().graphSubsetJson,
        isBuiltin = true
    )

    private val userPreset = UserPresetRecord(
        id = "user_1",
        name = "My Look",
        graphSubsetJson = EditGraphJsonCodec.encode(EditGraph(tone = ToneOps(exposure = 0.5f)))
    )

    private val customSkySha = "a".repeat(64)
    private val customSkyAsset = SkyCustomAsset(
        sha256 = customSkySha,
        relativePath = "skies/sky_$customSkySha.jpg",
        width = 64,
        height = 64,
        byteSize = 256L
    )

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        ShadowDialog.reset()
        ShadowPopupMenu.setLatestPopupMenu(null)
        context = ContextThemeWrapper(
            application,
            androidx.appcompat.R.style.Theme_AppCompat_NoActionBar
        )
        context.getSharedPreferences(PromptTemplateStore.PREFERENCES_NAME, android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
        binding = ActivityEditorBinding.inflate(LayoutInflater.from(context))
        testWindow = EditorTestWindow()
        testWindow.attach(binding.root)
        store = FakePresetStore(listOf(builtinPreset, userPreset))
        originalStore = EditorHostRegistry.editStore
        EditorHostRegistry.editStore = store
        editLock = EditorEditLock()
        undo = EditorUndoController().apply { editGuard = { editLock.allowsEdits() } }
        owner = TestLifecycleOwner()
        presenter = RecordingModalPresenter()
        ime = FakeImeController()
        feedback = RecordingFeedback()
        panelHost = RecordingPanelHost(undo)
        var controllerRef: EditorWorkspaceController? = null
        panel = EditorPanelController(
            context = context,
            binding = binding,
            undoController = undo,
            host = panelHost,
            lutStore = CubeLutStore(File(application.filesDir, "nonmodal-luts-${System.nanoTime()}")),
            owner = owner,
            feedback = feedback,
            modalRequester = { request -> controllerRef?.requestModal(request) ?: false },
            editLock = editLock
        )
        workspaceHost = ConnectedWorkspaceHost(panel)
        controller = EditorWorkspaceController(
            binding = binding,
            host = workspaceHost,
            imeController = ime,
            modalPresenter = presenter,
            editLock = editLock
        )
        controllerRef = controller
        panelHost.onToolChanged = { tool -> controller.syncPanelSelection(panel.currentGroup, tool) }
        panelHost.onModifiedStates = { states ->
            controller.updateCategoryModifiedStates(states)
        }
        panel.onControlsRefreshed = { controller.refreshEditLockViews() }
        controller.bind()
        panel.selectGroup(EditorGroup.TONE)
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()
    }

    @After
    fun tearDown() {
        EditorHostRegistry.editStore = originalStore
        context.getSharedPreferences(PromptTemplateStore.PREFERENCES_NAME, android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
        ShadowDialog.reset()
        ShadowPopupMenu.setLatestPopupMenu(null)
        testWindow.close()
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun shouldShowInlinePresetActionsAndRouteRenameThroughModalArbiter() {
        preparePresetPanel()
        val presetPanel = binding.presetPanel
        val userChip = requireNotNull(findChipByTag(presetPanel.presetChipContainer, userPreset.id))

        assertTrue(userChip.performLongClick())
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()

        assertEquals(View.VISIBLE, presetPanel.presetActionRow.visibility)
        assertEquals(View.GONE, presetPanel.presetDeleteConfirmRow.visibility)
        assertEquals(
            context.getString(R.string.editor_preset_action_title, "My Look"),
            presetPanel.presetActionTarget.text.toString()
        )
        assertEquals(
            context.getString(R.string.editor_preset_action_set_live),
            presetPanel.presetActionLive.text.toString()
        )
        assertEquals(View.VISIBLE, presetPanel.presetActionRename.visibility)
        assertEquals(View.VISIBLE, presetPanel.presetActionDelete.visibility)
        assertEquals(
            context.getString(R.string.editor_preset_chip_description, "My Look"),
            userChip.contentDescription
        )
        assertNull(ShadowPopupMenu.getLatestPopupMenu())
        assertNull(ShadowListPopupWindow.getLatestListPopupWindow())
        assertNull(ShadowDialog.getLatestDialog())
        assertFalse(controller.isModalActive)
        assertEquals(View.GONE, binding.editorModalScrim.visibility)
        assertTrue(presenter.requests.isEmpty())

        val actionButtons = listOf(
            presetPanel.presetActionLive,
            presetPanel.presetActionRename,
            presetPanel.presetActionDelete,
            presetPanel.presetActionClose
        )
        actionButtons.forEach { button ->
            assertTrue("action ${button.id} must be clickable", button.isClickable)
            assertTrue("action ${button.id} must be focusable", button.isFocusable)
            assertTrue(button.visibility == View.VISIBLE)
            assertTrue("action ${button.id} must have touch height", button.height >= (40f * density).toInt() - 1)
        }
        assertTrue(presetPanel.presetActionRow.right <= presetPanel.presetPanelRoot.width + 1)
        assertTrue(presetPanel.presetActionButtons.right <= presetPanel.presetActionRow.width + 1)

        assertTrue(presetPanel.presetActionRename.performClick())
        ShadowLooper.idleMainLooper()
        assertTrue(controller.isModalActive)
        assertEquals(EditorModalKind.PRESET_NAME_INPUT, controller.activeModalKind)
        assertEquals(View.VISIBLE, binding.editorModalScrim.visibility)
        assertEquals(1, presenter.requests.size)
        val renameRequest = presenter.latestRequest as EditorModalRequest.PresetNameInput
        assertEquals(R.string.editor_preset_rename_title, renameRequest.titleRes)
        assertEquals("My Look", renameRequest.initialName)
        assertSame(presetPanel.presetActionRename, renameRequest.trigger)
        assertEquals(View.VISIBLE, presetPanel.presetActionRow.visibility)

        // Back closes the modal before the drawer, then focus returns to the visible action trigger.
        assertTrue(controller.handleBackPressed())
        ShadowLooper.idleMainLooper()
        assertFalse(controller.isModalActive)
        assertEquals(View.GONE, binding.editorModalScrim.visibility)
        assertTrue(controller.isDrawerExpanded)
        assertEquals(View.VISIBLE, presetPanel.presetActionRow.visibility)
        assertSame(presetPanel.presetActionRename, binding.root.findFocus())

        // Confirming rename still updates storage through the arbitrated modal request.
        assertTrue(presetPanel.presetActionRename.performClick())
        ShadowLooper.idleMainLooper()
        assertTrue(controller.isModalActive)
        presenter.confirmLatest("Renamed Look")
        ShadowLooper.idleMainLooper()
        assertFalse(controller.isModalActive)
        assertEquals(listOf(userPreset.id to "Renamed Look"), store.renamed)
        assertEquals(
            context.getString(R.string.editor_preset_action_title, "Renamed Look"),
            presetPanel.presetActionTarget.text.toString()
        )

        // Built-in presets expose only the live toggle, never rename/delete.
        val builtinChip = requireNotNull(
            findChipByTag(presetPanel.presetChipContainer, BuiltinPresets.CLEAN_PORTRAIT_ID)
        )
        assertTrue(builtinChip.performLongClick())
        layout(800f, 360f)
        assertEquals(View.VISIBLE, presetPanel.presetActionRow.visibility)
        assertEquals(View.VISIBLE, presetPanel.presetActionLive.visibility)
        assertEquals(View.GONE, presetPanel.presetActionRename.visibility)
        assertEquals(View.GONE, presetPanel.presetActionDelete.visibility)
    }

    @Test
    fun shouldConfirmPresetDeleteAndLiveToggleInline_withoutDialogs() {
        preparePresetPanel()
        val presetPanel = binding.presetPanel
        val userChip = requireNotNull(findChipByTag(presetPanel.presetChipContainer, userPreset.id))

        // Toggle live preset from the inline action row.
        assertTrue(userChip.performLongClick())
        layout(800f, 360f)
        assertTrue(presetPanel.presetActionLive.performClick())
        ShadowLooper.idleMainLooper()
        assertEquals(listOf<String?>(userPreset.id), store.liveSets)
        assertEquals(userPreset.id, store.liveFlow.value)
        assertEquals(View.GONE, presetPanel.presetActionRow.visibility)
        assertEquals(R.string.editor_preset_live_on, feedback.lastRes)

        // Delete step 1 + cancel keeps the preset and returns to the action row.
        val livedChip = requireNotNull(findChipByTag(presetPanel.presetChipContainer, userPreset.id))
        assertTrue(livedChip.performLongClick())
        layout(800f, 360f)
        assertEquals(
            context.getString(R.string.editor_preset_action_clear_live),
            presetPanel.presetActionLive.text.toString()
        )
        assertTrue(presetPanel.presetActionDelete.performClick())
        layout(800f, 360f)
        assertEquals(View.GONE, presetPanel.presetActionRow.visibility)
        assertEquals(View.VISIBLE, presetPanel.presetDeleteConfirmRow.visibility)
        assertEquals(
            context.getString(R.string.editor_preset_delete_title, "My Look"),
            presetPanel.presetDeleteConfirmTitle.text.toString()
        )
        assertNull(ShadowDialog.getLatestDialog())
        assertNull(ShadowPopupMenu.getLatestPopupMenu())
        assertFalse(controller.isModalActive)
        assertTrue(store.deleted.isEmpty())

        assertTrue(presetPanel.presetDeleteCancel.performClick())
        layout(800f, 360f)
        assertEquals(View.GONE, presetPanel.presetDeleteConfirmRow.visibility)
        assertEquals(View.VISIBLE, presetPanel.presetActionRow.visibility)
        assertTrue(store.deleted.isEmpty())
        assertNotNull(findChipByTag(presetPanel.presetChipContainer, userPreset.id))

        // Delete step 2 confirms and keeps the store's live-preset dependency cleanup.
        assertTrue(presetPanel.presetActionDelete.performClick())
        layout(800f, 360f)
        assertTrue(presetPanel.presetDeleteConfirm.performClick())
        ShadowLooper.idleMainLooper()
        layout(800f, 360f)
        assertEquals(listOf(userPreset.id), store.deleted)
        assertNull(store.liveFlow.value)
        assertNull(findChipByTag(presetPanel.presetChipContainer, userPreset.id))
        assertEquals(View.GONE, presetPanel.presetDeleteConfirmRow.visibility)
        assertEquals(View.GONE, presetPanel.presetActionRow.visibility)
        assertNull(ShadowDialog.getLatestDialog())
        assertNull(ShadowPopupMenu.getLatestPopupMenu())
        assertFalse(controller.isModalActive)
        assertNull(presenter.latestRequest)
    }

    @Test
    fun shouldLockPresetInlineActionsDuringExportAndRejectLockedMutations() {
        preparePresetPanel()
        val presetPanel = binding.presetPanel
        val userChip = requireNotNull(findChipByTag(presetPanel.presetChipContainer, userPreset.id))
        assertTrue(userChip.performLongClick())
        layout(800f, 360f)

        controller.setExporting(true)
        listOf(
            presetPanel.presetActionLive,
            presetPanel.presetActionRename,
            presetPanel.presetActionDelete,
            presetPanel.presetActionClose
        ).forEach { assertFalse("${it.id} must be disabled while exporting", it.isEnabled) }
        presetPanel.presetActionLive.performClick()
        presetPanel.presetActionRename.performClick()
        presetPanel.presetActionDelete.performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(View.VISIBLE, presetPanel.presetActionRow.visibility)
        assertEquals(View.GONE, presetPanel.presetDeleteConfirmRow.visibility)
        assertTrue(store.liveSets.isEmpty())
        assertTrue(store.deleted.isEmpty())
        assertFalse(controller.isModalActive)
        assertTrue(presenter.requests.isEmpty())

        controller.setExporting(false)
        assertTrue(presetPanel.presetActionDelete.isEnabled)
        assertTrue(presetPanel.presetActionDelete.performClick())
        layout(800f, 360f)
        assertEquals(View.VISIBLE, presetPanel.presetDeleteConfirmRow.visibility)
        controller.setExporting(true)
        assertFalse(presetPanel.presetDeleteConfirm.isEnabled)
        assertFalse(presetPanel.presetDeleteCancel.isEnabled)
        presetPanel.presetDeleteConfirm.performClick()
        ShadowLooper.idleMainLooper()
        assertTrue(store.deleted.isEmpty())
        assertEquals(View.VISIBLE, presetPanel.presetDeleteConfirmRow.visibility)

        controller.setExporting(false)
        assertTrue(presetPanel.presetDeleteConfirm.isEnabled)
        assertTrue(presetPanel.presetDeleteConfirm.performClick())
        ShadowLooper.idleMainLooper()
        assertEquals(listOf(userPreset.id), store.deleted)
    }

    @Test
    fun shouldCancelPendingSkyDeleteWhenSelectingOrRefreshingAnotherTarget() {
        val assetB = SkyCustomAsset(
            sha256 = "b".repeat(64),
            relativePath = "skies/sky_${"b".repeat(64)}.jpg",
            width = 80,
            height = 64,
            byteSize = 321L
        )
        panelHost.skyAssets = mutableListOf(customSkyAsset, assetB)
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.AI)
        controller.selectTool(EditorTool.AI_SKY)
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(800f, 360f)
        val skyPanel = binding.skyPanel
        val chipA = requireNotNull(
            findText(skyPanel.root, context.getString(R.string.editor_sky_custom_name, 1))
        )
        val chipB = requireNotNull(
            findText(skyPanel.root, context.getString(R.string.editor_sky_custom_name, 2))
        )

        assertTrue(chipA.performLongClick())
        layout(800f, 360f)
        assertEquals(View.VISIBLE, skyPanel.skyDeleteConfirmRow.visibility)
        assertEquals(
            context.getString(R.string.editor_sky_delete_target, 1),
            skyPanel.skyDeleteConfirmTarget.text.toString()
        )

        // Selecting B cancels the unconfirmed A target, so A can never be deleted by accident.
        assertTrue(chipB.performClick())
        layout(800f, 360f)
        assertEquals(View.GONE, skyPanel.skyDeleteConfirmRow.visibility)
        assertEquals("", skyPanel.skyDeleteConfirmTarget.text.toString())
        assertTrue(panelHost.skyDeleteRequests.isEmpty())
        assertTrue(
            panelHost.skySelections.any { it.assetSha256 == assetB.sha256 }
        )
        skyPanel.skyDeleteConfirm.performClick()
        assertTrue(panelHost.skyDeleteRequests.isEmpty())

        // A fresh long press on B binds and labels B as the delete target.
        assertTrue(chipB.performLongClick())
        layout(800f, 360f)
        assertEquals(View.VISIBLE, skyPanel.skyDeleteConfirmRow.visibility)
        assertEquals(
            context.getString(R.string.editor_sky_delete_target, 2),
            skyPanel.skyDeleteConfirmTarget.text.toString()
        )
        assertTrue(skyPanel.skyDeleteCancel.performClick())
        assertEquals(View.GONE, skyPanel.skyDeleteConfirmRow.visibility)
        assertTrue(panelHost.skyDeleteRequests.isEmpty())

        // Refresh/asset-list change also invalidates an unconfirmed target before confirmation.
        assertTrue(chipB.performLongClick())
        layout(800f, 360f)
        assertEquals(View.VISIBLE, skyPanel.skyDeleteConfirmRow.visibility)
        panelHost.skyAssets = mutableListOf(customSkyAsset, assetB.copy(byteSize = 999L))
        panel.refresh()
        layout(800f, 360f)
        assertEquals(View.GONE, skyPanel.skyDeleteConfirmRow.visibility)
        assertTrue(panelHost.skyDeleteRequests.isEmpty())

        // Confirming after a fresh long press targets only B, never A.
        val chipBAfterRefresh = requireNotNull(
            findText(skyPanel.root, context.getString(R.string.editor_sky_custom_name, 2))
        )
        assertTrue(chipBAfterRefresh.performLongClick())
        layout(800f, 360f)
        assertTrue(skyPanel.skyDeleteConfirm.performClick())
        assertEquals(listOf(assetB.sha256), panelHost.skyDeleteRequests)
        assertEquals(View.GONE, skyPanel.skyDeleteConfirmRow.visibility)
    }

    @Test
    fun shouldConfirmSkyDeleteInline_andCancelKeepsAssetWithoutDialogs() {
        prepareSkyPanel()
        val skyPanel = binding.skyPanel
        val customChip = requireNotNull(
            findText(
                skyPanel.root,
                context.getString(R.string.editor_sky_custom_name, 1)
            )
        )
        assertEquals(
            context.getString(R.string.editor_sky_custom_description, 1),
            customChip.contentDescription
        )

        assertTrue(customChip.performLongClick())
        layout(800f, 360f)
        assertEquals(View.VISIBLE, skyPanel.skyDeleteConfirmRow.visibility)
        assertEquals(
            context.getString(R.string.editor_sky_delete_title),
            skyPanel.skyDeleteConfirmTitle.text.toString()
        )
        assertEquals(
            context.getString(R.string.editor_sky_delete_target, 1),
            skyPanel.skyDeleteConfirmTarget.text.toString()
        )
        assertEquals(
            context.getString(R.string.editor_sky_delete_message),
            skyPanel.skyDeleteConfirmMessage.text.toString()
        )
        assertEquals(
            context.getString(R.string.editor_sky_cancel),
            skyPanel.skyDeleteCancel.text.toString()
        )
        assertEquals(
            context.getString(R.string.editor_sky_delete_confirm),
            skyPanel.skyDeleteConfirm.text.toString()
        )
        assertNull(ShadowDialog.getLatestDialog())
        assertNull(ShadowPopupMenu.getLatestPopupMenu())
        assertFalse(controller.isModalActive)
        assertTrue(panelHost.skyDeleteRequests.isEmpty())
        assertTrue(skyPanel.skyDeleteConfirmRow.right <= skyPanel.root.width + 1)
        assertTrue(skyPanel.skyDeleteConfirmRow.width > 0)
        assertDrawerDoesNotCoverCanvas()

        assertTrue(skyPanel.skyDeleteCancel.performClick())
        layout(800f, 360f)
        assertEquals(View.GONE, skyPanel.skyDeleteConfirmRow.visibility)
        assertEquals("", skyPanel.skyDeleteConfirmTarget.text.toString())
        assertTrue(panelHost.skyDeleteRequests.isEmpty())
        assertTrue(panelHost.skyAssets.any { it.sha256 == customSkySha })
        assertNull(ShadowDialog.getLatestDialog())

        assertTrue(customChip.performLongClick())
        layout(800f, 360f)
        assertEquals(View.VISIBLE, skyPanel.skyDeleteConfirmRow.visibility)
        assertTrue(skyPanel.skyDeleteConfirm.performClick())
        ShadowLooper.idleMainLooper()
        assertEquals(listOf(customSkySha), panelHost.skyDeleteRequests)
        assertEquals(View.GONE, skyPanel.skyDeleteConfirmRow.visibility)
        assertEquals("", skyPanel.skyDeleteConfirmTarget.text.toString())
        assertNull(ShadowDialog.getLatestDialog())

        // Host refresh after deletion removes the chip and keeps the confirmation closed.
        panelHost.skyAssets = mutableListOf()
        panel.refresh()
        layout(800f, 360f)
        assertNull(findText(skyPanel.root, context.getString(R.string.editor_sky_custom_name, 1)))
        assertEquals(View.GONE, skyPanel.skyDeleteConfirmRow.visibility)
        assertFalse(controller.isModalActive)
    }

    @Test
    fun shouldRestoreSkyDeleteConfirmationOnlyWhenSelectionIdentityMatches() {
        val assetB = SkyCustomAsset(
            sha256 = "b".repeat(64),
            relativePath = "skies/sky_${"b".repeat(64)}.jpg",
            width = 80,
            height = 64,
            byteSize = 321L
        )
        panelHost.skyAssets = mutableListOf(customSkyAsset, assetB)
        val skyA = SkyOps(
            assetType = SkyAssetType.CUSTOM,
            assetIdOrRelPath = customSkyAsset.relativePath,
            assetSha256 = customSkyAsset.sha256
        )
        val skyB = SkyOps(
            assetType = SkyAssetType.CUSTOM,
            assetIdOrRelPath = assetB.relativePath,
            assetSha256 = assetB.sha256
        )
        undo.resetTo(EditGraph(sky = skyA))
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.AI)
        controller.selectTool(EditorTool.AI_SKY)
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(800f, 360f)
        val skyPanel = binding.skyPanel
        val chipA = requireNotNull(
            findText(skyPanel.root, context.getString(R.string.editor_sky_custom_name, 1))
        )

        assertTrue(chipA.performLongClick())
        layout(800f, 360f)
        assertEquals(View.VISIBLE, skyPanel.skyDeleteConfirmRow.visibility)
        assertEquals(
            context.getString(R.string.editor_sky_delete_target, 1),
            skyPanel.skyDeleteConfirmTarget.text.toString()
        )

        controller.selectTool(EditorTool.AI_SUBJECT)
        layout(800f, 360f)
        undo.resetTo(EditGraph(sky = skyB))
        panel.refresh()
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()
        controller.selectTool(EditorTool.AI_SKY)
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(800f, 360f)

        assertEquals(View.GONE, skyPanel.skyDeleteConfirmRow.visibility)
        assertEquals("", skyPanel.skyDeleteConfirmTarget.text.toString())
        skyPanel.skyDeleteConfirm.performClick()
        assertTrue(panelHost.skyDeleteRequests.isEmpty())

        // Returning to the same selection still remembers and restores the confirmation state.
        undo.resetTo(EditGraph(sky = skyA))
        panel.refresh()
        layout(800f, 360f)
        val restoredChipA = requireNotNull(
            findText(skyPanel.root, context.getString(R.string.editor_sky_custom_name, 1))
        )
        assertTrue(restoredChipA.performLongClick())
        layout(800f, 360f)
        assertEquals(View.VISIBLE, skyPanel.skyDeleteConfirmRow.visibility)
        controller.selectTool(EditorTool.AI_SUBJECT)
        layout(800f, 360f)
        controller.selectTool(EditorTool.AI_SKY)
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(800f, 360f)
        assertEquals(View.VISIBLE, skyPanel.skyDeleteConfirmRow.visibility)
        assertEquals(
            context.getString(R.string.editor_sky_delete_target, 1),
            skyPanel.skyDeleteConfirmTarget.text.toString()
        )
        assertTrue(skyPanel.skyDeleteCancel.performClick())
        assertEquals(View.GONE, skyPanel.skyDeleteConfirmRow.visibility)
        assertTrue(panelHost.skyDeleteRequests.isEmpty())
    }

    @Test
    fun shouldLockSkyDeleteConfirmationDuringExportAndRestoreAfterUnlock() {
        prepareSkyPanel()
        val skyPanel = binding.skyPanel
        val customChip = requireNotNull(
            findText(skyPanel.root, context.getString(R.string.editor_sky_custom_name, 1))
        )
        assertTrue(customChip.performLongClick())
        layout(800f, 360f)
        assertEquals(View.VISIBLE, skyPanel.skyDeleteConfirmRow.visibility)

        controller.setExporting(true)
        assertFalse(customChip.isEnabled)
        assertFalse(skyPanel.skyDeleteConfirm.isEnabled)
        assertFalse(skyPanel.skyDeleteCancel.isEnabled)
        skyPanel.skyDeleteConfirm.performClick()
        ShadowLooper.idleMainLooper()
        assertTrue(panelHost.skyDeleteRequests.isEmpty())
        assertEquals(View.VISIBLE, skyPanel.skyDeleteConfirmRow.visibility)

        controller.setExporting(false)
        assertTrue(customChip.isEnabled)
        assertTrue(skyPanel.skyDeleteConfirm.isEnabled)
        assertTrue(skyPanel.skyDeleteCancel.isEnabled)
        assertTrue(skyPanel.skyDeleteCancel.performClick())
        assertEquals(View.GONE, skyPanel.skyDeleteConfirmRow.visibility)

        // Locked long-press cannot open the delete confirmation entry.
        controller.setExporting(true)
        customChip.performLongClick()
        layout(800f, 360f)
        assertEquals(View.GONE, skyPanel.skyDeleteConfirmRow.visibility)
        assertTrue(panelHost.skyDeleteRequests.isEmpty())
        controller.setExporting(false)

        assertTrue(customChip.performLongClick())
        layout(800f, 360f)
        assertTrue(skyPanel.skyDeleteConfirm.performClick())
        assertEquals(listOf(customSkySha), panelHost.skyDeleteRequests)
    }

    @Test
    fun shouldShowRawIsoInlineChoicesAndCommitSelectionWithoutSpinnerPopup() {
        prepareRawPanel(enabled = true, isoOverride = null)
        val rawPanel = binding.rawDenoisePanel
        val pkg = binding.root.context.packageName
        assertEquals(
            0,
            binding.root.resources.getIdentifier("rawDenoiseIsoSpinner", "id", pkg)
        )
        assertEquals(View.GONE, rawPanel.rawDenoiseIsoSelectorRow.visibility)
        assertEquals(View.GONE, rawPanel.rawDenoiseIsoOptionScroll.visibility)
        assertEquals(
            context.getString(R.string.editor_raw_denoise_iso_auto_fmt, 800),
            rawPanel.rawDenoiseIsoAutoChip.text.toString()
        )

        rawPanel.rawDenoiseIsoManualChip.performClick()
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()
        assertEquals(1600, undo.currentGraph.rawDenoise.isoOverride)
        assertEquals(View.VISIBLE, rawPanel.rawDenoiseIsoSelectorRow.visibility)
        assertEquals(View.VISIBLE, rawPanel.rawDenoiseIsoOptionScroll.visibility)
        assertTrue(rawPanel.rawDenoiseIsoOptionRow.childCount >= 12)
        assertTrue(rawPanel.rawDenoiseIsoSelectorRow.text.toString().contains("1600"))
        assertNotNull(rawPanel.rawDenoiseIsoSelectorRow.contentDescription)
        val chip1600 = requireNotNull(
            findText(rawPanel.rawDenoiseIsoOptionRow, context.getString(R.string.editor_raw_denoise_iso_value, 1600))
        )
        val chip3200 = requireNotNull(
            findText(rawPanel.rawDenoiseIsoOptionRow, context.getString(R.string.editor_raw_denoise_iso_value, 3200))
        )
        assertNotNull(
            findText(rawPanel.rawDenoiseIsoOptionRow, context.getString(R.string.editor_raw_denoise_iso_value, 50))
        )
        assertNotNull(
            findText(rawPanel.rawDenoiseIsoOptionRow, context.getString(R.string.editor_raw_denoise_iso_value, 65_535))
        )
        assertTrue(chip1600.isSelected)
        assertFalse(chip3200.isSelected)
        assertSelectedChip(chip1600)
        assertNull(ShadowListPopupWindow.getLatestListPopupWindow())
        assertNull(ShadowDialog.getLatestDialog())
        assertFalse(controller.isModalActive)

        // Expand/collapse row remembers its state without touching the graph.
        val graphBeforeToggle = undo.currentGraph
        rawPanel.rawDenoiseIsoSelectorRow.performClick()
        assertEquals(View.GONE, rawPanel.rawDenoiseIsoOptionScroll.visibility)
        assertEquals(graphBeforeToggle, undo.currentGraph)
        rawPanel.rawDenoiseIsoSelectorRow.performClick()
        assertEquals(View.VISIBLE, rawPanel.rawDenoiseIsoOptionScroll.visibility)
        assertEquals(graphBeforeToggle, undo.currentGraph)

        // Selecting an ISO commits immediately with an undo step and collapses the chooser.
        val depthBefore = undo.undoDepth
        chip3200.performClick()
        ShadowLooper.idleMainLooper()
        layout(800f, 360f)
        assertEquals(3200, undo.currentGraph.rawDenoise.isoOverride)
        assertEquals(depthBefore + 1, undo.undoDepth)
        assertEquals(listOf(EditParameterKey.AI_RAW_DENOISE), panelHost.graphCommits.takeLast(1))
        assertEquals(View.GONE, rawPanel.rawDenoiseIsoOptionScroll.visibility)
        assertTrue(rawPanel.rawDenoiseIsoSelectorRow.text.toString().contains("3200"))
        assertTrue(chip3200.isSelected)
        assertFalse(chip1600.isSelected)

        // Undo restores the previous manual ISO and keeps the chooser collapsed.
        assertEquals(1600, undo.undo().rawDenoise.isoOverride)
        panel.refresh()
        layout(800f, 360f)
        assertTrue(rawPanel.rawDenoiseIsoSelectorRow.text.toString().contains("1600"))
        assertEquals(View.GONE, rawPanel.rawDenoiseIsoOptionScroll.visibility)

        // Auto clears the manual override and hides the expandable row.
        rawPanel.rawDenoiseIsoAutoChip.performClick()
        layout(800f, 360f)
        assertNull(undo.currentGraph.rawDenoise.isoOverride)
        assertEquals(View.GONE, rawPanel.rawDenoiseIsoSelectorRow.visibility)
        assertEquals(View.GONE, rawPanel.rawDenoiseIsoOptionScroll.visibility)
        assertNull(ShadowListPopupWindow.getLatestListPopupWindow())
        assertNull(ShadowDialog.getLatestDialog())
        assertNull(ShadowPopupMenu.getLatestPopupMenu())
    }

    @Test
    fun shouldKeepExpandedRawIsoChoicesInsideDrawerAndReachable() {
        prepareRawPanel(enabled = true, isoOverride = 1600)
        layout(800f, 360f)
        val rawPanel = binding.rawDenoisePanel
        val optionScroll = rawPanel.rawDenoiseIsoOptionScroll
        val optionRow = rawPanel.rawDenoiseIsoOptionRow
        assertEquals(View.VISIBLE, rawPanel.rawDenoiseIsoSelectorRow.visibility)
        assertEquals(View.VISIBLE, optionScroll.visibility)
        assertTrue(optionScroll.width > 0)
        assertTrue(rawPanel.root.width <= binding.drawerContent.width + 1)
        assertTrue(optionScroll.right <= binding.drawerContent.width + 1)
        assertTrue(rawPanel.rawDenoiseIsoSelectorRow.right <= binding.drawerContent.width + 1)
        assertDrawerDoesNotCoverCanvas()

        // Bottom of the drawer scroll remains reachable with the inline options expanded.
        val scroll = binding.drawerScroll
        scroll.scrollTo(0, 0)
        ShadowLooper.idleMainLooper()
        assertEquals(0, scroll.scrollY)
        val maxScroll = (binding.drawerContent.height - scroll.height).coerceAtLeast(0)
        scroll.scrollTo(0, maxScroll)
        ShadowLooper.idleMainLooper()
        assertEquals(maxScroll, scroll.scrollY)
        val visibleBottom = optionScroll.bottom - scroll.scrollY
        assertTrue(
            "expanded ISO row must be reachable within the scroll viewport",
            visibleBottom <= scroll.height + optionScroll.height + 1
        )

        // Last ISO option is horizontally reachable inside the drawer, not in a popup window.
        optionScroll.scrollTo(0, 0)
        ShadowLooper.idleMainLooper()
        optionScroll.scrollTo(optionRow.width, 0)
        ShadowLooper.idleMainLooper()
        val lastChip = optionRow.getChildAt(optionRow.childCount - 1)
        assertNotNull(lastChip)
        assertTrue(optionScroll.scrollX > 0)
        assertTrue(lastChip.right <= optionScroll.scrollX + optionScroll.width + 1)
        assertNull(ShadowListPopupWindow.getLatestListPopupWindow())
        assertNull(ShadowDialog.getLatestDialog())
        assertFalse(controller.isModalActive)
    }

    @Test
    fun shouldEnforceRawIsoManualModeAvailabilityAndDisabledConditions() {
        panelHost.linearRaw = false
        undo.resetTo(
            EditGraph(rawDenoise = RawDenoiseOps(enabled = true, isoOverride = 1600))
        )
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.AI)
        controller.selectTool(EditorTool.AI_RAW_DENOISE)
        layout(800f, 360f)
        val rawPanel = binding.rawDenoisePanel
        assertEquals(View.VISIBLE, rawPanel.rawDenoiseRawOnlyHint.visibility)
        assertEquals(0.4f, rawPanel.root.alpha, 0.001f)
        assertFalse(rawPanel.rawDenoiseIsoAutoChip.isEnabled)
        assertFalse(rawPanel.rawDenoiseIsoManualChip.isEnabled)
        assertEquals(View.VISIBLE, rawPanel.rawDenoiseIsoSelectorRow.visibility)
        assertEquals(View.VISIBLE, rawPanel.rawDenoiseIsoOptionScroll.visibility)
        assertFalse(rawPanel.rawDenoiseIsoSelectorRow.isEnabled)
        val nonRawOptionRow = rawPanel.rawDenoiseIsoOptionRow
        val nonRawChips = (0 until nonRawOptionRow.childCount).map {
            nonRawOptionRow.getChildAt(it) as TextView
        }
        nonRawChips.forEach { assertFalse(it.isEnabled) }
        val chip3200 = requireNotNull(
            findText(nonRawOptionRow, context.getString(R.string.editor_raw_denoise_iso_value, 3200))
        )
        val before = undo.currentGraph
        val beforeDepth = undo.undoDepth
        val beforeCommits = panelHost.graphCommits.size
        val beforeText = rawPanel.rawDenoiseIsoSelectorRow.text.toString()
        val beforeSelection = nonRawChips.map { it.isSelected }
        assertFalse(rawPanel.rawDenoiseSwitch.isEnabled)
        rawPanel.rawDenoiseSwitch.performClick()
        rawPanel.rawDenoiseIsoAutoChip.performClick()
        rawPanel.rawDenoiseIsoManualChip.performClick()
        rawPanel.rawDenoiseIsoSelectorRow.performClick()
        rawPanel.rawDenoiseStrengthSeekBar.performClick()
        nonRawChips.forEach { it.performClick() }
        ShadowLooper.idleMainLooper()
        layout(800f, 360f)
        assertEquals(before, undo.currentGraph)
        assertEquals(beforeDepth, undo.undoDepth)
        assertEquals(beforeCommits, panelHost.graphCommits.size)
        assertEquals(beforeText, rawPanel.rawDenoiseIsoSelectorRow.text.toString())
        assertEquals(beforeSelection, nonRawChips.map { it.isSelected })
        assertEquals(View.VISIBLE, rawPanel.rawDenoiseIsoSelectorRow.visibility)
        assertEquals(View.VISIBLE, rawPanel.rawDenoiseIsoOptionScroll.visibility)
        assertTrue(rawPanel.rawDenoiseSwitch.isChecked)

        // JPEG/linear availability restored, but RAW denoise disabled: manual selector disappears
        // and disabled touch input cannot bypass that condition.
        panelHost.linearRaw = true
        undo.resetTo(EditGraph(rawDenoise = RawDenoiseOps(enabled = false)))
        panel.refresh()
        layout(800f, 360f)
        assertEquals(View.GONE, rawPanel.rawDenoiseRawOnlyHint.visibility)
        assertEquals(1.0f, rawPanel.root.alpha, 0.001f)
        assertFalse(rawPanel.rawDenoiseIsoAutoChip.isEnabled)
        assertFalse(rawPanel.rawDenoiseIsoManualChip.isEnabled)
        assertEquals(View.GONE, rawPanel.rawDenoiseIsoSelectorRow.visibility)
        assertEquals(View.GONE, rawPanel.rawDenoiseIsoOptionScroll.visibility)
        val disabledGraph = undo.currentGraph
        dispatchViewTouch(rawPanel.rawDenoiseIsoManualChip, MotionEvent.ACTION_DOWN)
        dispatchViewTouch(rawPanel.rawDenoiseIsoManualChip, MotionEvent.ACTION_UP)
        ShadowLooper.idleMainLooper()
        assertEquals(disabledGraph, undo.currentGraph)

        // Enabled + RAW restores the manual condition and expands inline choices.
        undo.resetTo(EditGraph(rawDenoise = RawDenoiseOps(enabled = true)))
        panel.refresh()
        layout(800f, 360f)
        assertTrue(rawPanel.rawDenoiseIsoManualChip.isEnabled)
        rawPanel.rawDenoiseIsoManualChip.performClick()
        layout(800f, 360f)
        assertEquals(1600, undo.currentGraph.rawDenoise.isoOverride)
        assertEquals(View.VISIBLE, rawPanel.rawDenoiseIsoSelectorRow.visibility)
        assertEquals(View.VISIBLE, rawPanel.rawDenoiseIsoOptionScroll.visibility)
    }

    @Test
    fun shouldBlockAllRawIsoEntriesWhenDisabledOrLocked_andRestoreAfterUnlock() {
        panelHost.linearRaw = true
        panelHost.effectiveIsoValue = 800f
        undo.resetTo(
            EditGraph(
                rawDenoise = RawDenoiseOps(enabled = false, strength = 70, isoOverride = 1600)
            )
        )
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.AI)
        controller.selectTool(EditorTool.AI_RAW_DENOISE)
        layout(800f, 360f)
        panel.refresh()
        layout(800f, 360f)
        val rawPanel = binding.rawDenoisePanel
        val optionRow = rawPanel.rawDenoiseIsoOptionRow
        val optionChips = (0 until optionRow.childCount).map {
            optionRow.getChildAt(it) as TextView
        }
        assertEquals(View.VISIBLE, rawPanel.rawDenoiseIsoSelectorRow.visibility)
        assertEquals(View.VISIBLE, rawPanel.rawDenoiseIsoOptionScroll.visibility)
        assertFalse(rawPanel.rawDenoiseIsoAutoChip.isEnabled)
        assertFalse(rawPanel.rawDenoiseIsoManualChip.isEnabled)
        assertFalse(rawPanel.rawDenoiseIsoSelectorRow.isEnabled)
        assertFalse(rawPanel.rawDenoiseStrengthSeekBar.isEnabled)
        optionChips.forEach { assertFalse(it.isEnabled) }

        val disabledGraph = undo.currentGraph
        val disabledDepth = undo.undoDepth
        val disabledCommits = panelHost.graphCommits.size
        val disabledText = rawPanel.rawDenoiseIsoSelectorRow.text.toString()
        val disabledSelection = optionChips.map { it.isSelected }
        rawPanel.rawDenoiseIsoAutoChip.performClick()
        rawPanel.rawDenoiseIsoManualChip.performClick()
        rawPanel.rawDenoiseIsoSelectorRow.performClick()
        rawPanel.rawDenoiseStrengthSeekBar.performClick()
        optionChips.forEach { it.performClick() }
        ShadowLooper.idleMainLooper()
        assertEquals(disabledGraph, undo.currentGraph)
        assertEquals(disabledDepth, undo.undoDepth)
        assertEquals(disabledCommits, panelHost.graphCommits.size)
        assertEquals(disabledText, rawPanel.rawDenoiseIsoSelectorRow.text.toString())
        assertEquals(disabledSelection, optionChips.map { it.isSelected })
        assertEquals(View.VISIBLE, rawPanel.rawDenoiseIsoOptionScroll.visibility)

        undo.resetTo(
            EditGraph(
                rawDenoise = RawDenoiseOps(enabled = true, strength = 70, isoOverride = 1600)
            )
        )
        panel.refresh()
        layout(800f, 360f)
        assertEquals(View.VISIBLE, rawPanel.rawDenoiseIsoSelectorRow.visibility)
        assertEquals(View.VISIBLE, rawPanel.rawDenoiseIsoOptionScroll.visibility)
        assertTrue(rawPanel.rawDenoiseIsoAutoChip.isEnabled)
        assertTrue(rawPanel.rawDenoiseIsoManualChip.isEnabled)
        assertTrue(rawPanel.rawDenoiseIsoSelectorRow.isEnabled)
        assertTrue(rawPanel.rawDenoiseStrengthSeekBar.isEnabled)
        optionChips.forEach { assertTrue(it.isEnabled) }
        val chip3200 = requireNotNull(
            findText(
                optionRow,
                context.getString(R.string.editor_raw_denoise_iso_value, 3200)
            )
        )

        controller.setExporting(true)
        assertFalse(rawPanel.rawDenoiseSwitch.isEnabled)
        assertFalse(rawPanel.rawDenoiseIsoAutoChip.isEnabled)
        assertFalse(rawPanel.rawDenoiseIsoManualChip.isEnabled)
        assertFalse(rawPanel.rawDenoiseIsoSelectorRow.isEnabled)
        assertFalse(rawPanel.rawDenoiseStrengthSeekBar.isEnabled)
        optionChips.forEach { assertFalse(it.isEnabled) }
        val lockedGraph = undo.currentGraph
        val lockedDepth = undo.undoDepth
        val lockedCommits = panelHost.graphCommits.size
        val lockedText = rawPanel.rawDenoiseIsoSelectorRow.text.toString()
        val lockedSelection = optionChips.map { it.isSelected }
        rawPanel.rawDenoiseSwitch.performClick()
        rawPanel.rawDenoiseIsoAutoChip.performClick()
        rawPanel.rawDenoiseIsoManualChip.performClick()
        rawPanel.rawDenoiseIsoSelectorRow.performClick()
        rawPanel.rawDenoiseStrengthSeekBar.performClick()
        optionChips.forEach { it.performClick() }
        ShadowLooper.idleMainLooper()
        assertEquals(lockedGraph, undo.currentGraph)
        assertEquals(lockedDepth, undo.undoDepth)
        assertEquals(lockedCommits, panelHost.graphCommits.size)
        assertEquals(lockedText, rawPanel.rawDenoiseIsoSelectorRow.text.toString())
        assertEquals(lockedSelection, optionChips.map { it.isSelected })
        assertEquals(View.VISIBLE, rawPanel.rawDenoiseIsoOptionScroll.visibility)
        assertTrue(rawPanel.rawDenoiseSwitch.isChecked)

        controller.setExporting(false)
        assertTrue(rawPanel.rawDenoiseSwitch.isEnabled)
        assertTrue(rawPanel.rawDenoiseIsoAutoChip.isEnabled)
        assertTrue(rawPanel.rawDenoiseIsoManualChip.isEnabled)
        assertTrue(rawPanel.rawDenoiseIsoSelectorRow.isEnabled)
        assertTrue(rawPanel.rawDenoiseStrengthSeekBar.isEnabled)
        optionChips.forEach { assertTrue(it.isEnabled) }

        chip3200.performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(3200, undo.currentGraph.rawDenoise.isoOverride)
        assertTrue(chip3200.isSelected)
        assertEquals(View.GONE, rawPanel.rawDenoiseIsoOptionScroll.visibility)
        rawPanel.rawDenoiseIsoAutoChip.performClick()
        layout(800f, 360f)
        assertNull(undo.currentGraph.rawDenoise.isoOverride)
        assertEquals(View.GONE, rawPanel.rawDenoiseIsoSelectorRow.visibility)
        rawPanel.rawDenoiseIsoManualChip.performClick()
        layout(800f, 360f)
        assertEquals(1600, undo.currentGraph.rawDenoise.isoOverride)
        assertEquals(View.VISIBLE, rawPanel.rawDenoiseIsoSelectorRow.visibility)
        assertEquals(View.VISIBLE, rawPanel.rawDenoiseIsoOptionScroll.visibility)
        rawPanel.rawDenoiseSwitch.performClick()
        layout(800f, 360f)
        assertFalse(undo.currentGraph.rawDenoise.enabled)
        assertFalse(rawPanel.rawDenoiseSwitch.isChecked)
        assertEquals(View.GONE, rawPanel.rawDenoiseIsoSelectorRow.visibility)
    }

    @Test
    fun shouldNotTreatInlineAffordancesAsModals_andBlockInputWhileModalOwnsFocus() {
        prepareRawPanel(enabled = true, isoOverride = 1600)
        val rawPanel = binding.rawDenoisePanel
        val chip3200 = requireNotNull(
            findText(rawPanel.rawDenoiseIsoOptionRow, context.getString(R.string.editor_raw_denoise_iso_value, 3200))
        )
        val graphBefore = undo.currentGraph
        assertFalse(controller.isModalActive)
        assertTrue(presenter.requests.isEmpty())
        assertNull(ShadowDialog.getLatestDialog())
        assertNull(ShadowPopupMenu.getLatestPopupMenu())

        assertTrue(
            controller.requestModal(
                EditorModalRequest.PresetNameInput(
                    titleRes = R.string.editor_preset_rename_title,
                    initialName = "My Look",
                    onConfirm = {}
                ),
                trigger = rawPanel.rawDenoiseIsoSelectorRow
            )
        )
        layoutRoot(800f, 360f)
        assertTrue(controller.isModalActive)
        assertEquals(EditorModalKind.PRESET_NAME_INPUT, controller.activeModalKind)
        assertEquals(View.VISIBLE, binding.editorModalScrim.visibility)
        assertEquals(View.VISIBLE, rawPanel.rawDenoiseIsoOptionScroll.visibility)

        dispatchRootTouchAt(chip3200, MotionEvent.ACTION_DOWN)
        dispatchRootTouchAt(chip3200, MotionEvent.ACTION_UP)
        ShadowLooper.idleMainLooper()
        assertEquals("modal scrim must block inline ISO option touches", graphBefore, undo.currentGraph)
        assertTrue(rawPanel.rawDenoiseIsoSelectorRow.text.toString().contains("1600"))

        ime.visible = true
        assertTrue(controller.handleBackPressed())
        assertEquals(1, ime.hideCalls)
        assertFalse(ime.visible)
        assertTrue(controller.isModalActive)
        assertTrue(controller.isDrawerExpanded)

        assertTrue(controller.handleBackPressed())
        ShadowLooper.idleMainLooper()
        assertFalse(controller.isModalActive)
        assertEquals(View.GONE, binding.editorModalScrim.visibility)
        assertTrue(controller.isDrawerExpanded)
        assertEquals(EditorTool.AI_RAW_DENOISE, controller.selectedTool)
        assertEquals(View.VISIBLE, rawPanel.rawDenoiseIsoOptionScroll.visibility)
        assertSame(rawPanel.rawDenoiseIsoSelectorRow, binding.root.findFocus())

        chip3200.performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(3200, undo.currentGraph.rawDenoise.isoOverride)
        assertTrue(controller.handleBackPressed())
        assertFalse(controller.isDrawerExpanded)

        // Sky inline confirmation is likewise blocked by the modal scrim and survives Back.
        prepareSkyPanel()
        val skyPanel = binding.skyPanel
        val customChip = requireNotNull(
            findText(skyPanel.root, context.getString(R.string.editor_sky_custom_name, 1))
        )
        assertTrue(customChip.performLongClick())
        layout(800f, 360f)
        assertEquals(View.VISIBLE, skyPanel.skyDeleteConfirmRow.visibility)
        assertTrue(
            controller.requestModal(
                EditorModalRequest.CloudConsent(onAccept = {}),
                trigger = skyPanel.skyDeleteConfirm
            )
        )
        layoutRoot(800f, 360f)
        assertTrue(controller.isModalActive)
        assertEquals(View.VISIBLE, binding.editorModalScrim.visibility)
        dispatchRootTouchAt(skyPanel.skyDeleteConfirm, MotionEvent.ACTION_DOWN)
        dispatchRootTouchAt(skyPanel.skyDeleteConfirm, MotionEvent.ACTION_UP)
        ShadowLooper.idleMainLooper()
        assertTrue(panelHost.skyDeleteRequests.isEmpty())
        assertEquals(View.VISIBLE, skyPanel.skyDeleteConfirmRow.visibility)

        assertTrue(controller.handleBackPressed())
        ShadowLooper.idleMainLooper()
        assertFalse(controller.isModalActive)
        assertTrue(controller.isDrawerExpanded)
        assertEquals(EditorTool.AI_SKY, controller.selectedTool)
        assertSame(skyPanel.skyDeleteConfirm, binding.root.findFocus())
        assertTrue(skyPanel.skyDeleteConfirm.performClick())
        assertEquals(listOf(customSkySha), panelHost.skyDeleteRequests)
    }

    @Test
    fun shouldRememberPresetActionSkyConfirmAndRawIsoSubSelectionsPerTool() {
        preparePresetPanel()
        val presetPanel = binding.presetPanel
        val userChip = requireNotNull(findChipByTag(presetPanel.presetChipContainer, userPreset.id))
        assertTrue(userChip.performLongClick())
        layout(800f, 360f)
        assertTrue(presetPanel.presetActionDelete.performClick())
        layout(800f, 360f)
        assertEquals(View.VISIBLE, presetPanel.presetDeleteConfirmRow.visibility)

        controller.selectCategory(EditorGroup.TONE)
        layout(800f, 360f)
        controller.selectCategory(EditorGroup.PRESET)
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()
        assertEquals(View.VISIBLE, presetPanel.presetDeleteConfirmRow.visibility)
        val presetState = panel.subSelections.get(
            EditorPanelKey(EditorGroup.PRESET, EditorTool.PRESET)
        )
        assertEquals(userPreset.id, presetState.presetActionRow)
        assertEquals(userPreset.id, presetState.presetConfirmState)

        // Sky delete confirmation memory across a tool round trip.
        prepareSkyPanel()
        val skyPanel = binding.skyPanel
        val customChip = requireNotNull(
            findText(skyPanel.root, context.getString(R.string.editor_sky_custom_name, 1))
        )
        assertTrue(customChip.performLongClick())
        layout(800f, 360f)
        assertEquals(View.VISIBLE, skyPanel.skyDeleteConfirmRow.visibility)
        controller.selectTool(EditorTool.AI_SUBJECT)
        layout(800f, 360f)
        controller.selectTool(EditorTool.AI_SKY)
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()
        assertEquals(View.VISIBLE, skyPanel.skyDeleteConfirmRow.visibility)
        val skyState = panel.subSelections.get(EditorPanelKey(EditorGroup.AI, EditorTool.AI_SKY))
        assertEquals(customSkySha, skyState.skyConfirmState)

        // RAW ISO manual/expanded memory across a tool round trip.
        controller.selectTool(EditorTool.AI_RAW_DENOISE)
        layout(800f, 360f)
        undo.resetTo(EditGraph(rawDenoise = RawDenoiseOps(enabled = true)))
        panel.refresh()
        controller.selectTool(EditorTool.AI_SUBJECT)
        layout(800f, 360f)
        controller.selectTool(EditorTool.AI_RAW_DENOISE)
        layout(800f, 360f)
        binding.rawDenoisePanel.rawDenoiseIsoManualChip.performClick()
        layout(800f, 360f)
        controller.selectTool(EditorTool.AI_SUBJECT)
        layout(800f, 360f)
        controller.selectTool(EditorTool.AI_RAW_DENOISE)
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()
        assertEquals(View.VISIBLE, binding.rawDenoisePanel.rawDenoiseIsoSelectorRow.visibility)
        assertEquals(View.VISIBLE, binding.rawDenoisePanel.rawDenoiseIsoOptionScroll.visibility)
        val rawState = panel.subSelections.get(
            EditorPanelKey(EditorGroup.AI, EditorTool.AI_RAW_DENOISE)
        )
        assertEquals(true, rawState.rawIsoManual)
        assertEquals(true, rawState.rawIsoExpanded)
    }

    @Test
    @Config(fontScale = 1.3f)
    fun shouldWrapEmptyPresetHintWithoutClippingAtCompactLargeFont() {
        preparePresetPanel()
        store.presetsFlow.value = emptyList()
        ShadowLooper.idleMainLooper()
        layout(640f, 320f)
        ShadowLooper.idleMainLooper()

        val hint = binding.presetPanel.presetEmptyHint
        assertEquals(View.VISIBLE, hint.visibility)
        assertEquals(
            context.getString(R.string.editor_preset_empty),
            hint.text.toString()
        )
        assertDrawerTextViewsAllowWrap(binding.bottomPanel)
        assertNoUnexpectedTextClipping(binding.bottomPanel)
        assertTextViewNotTruncated(hint)
    }

    @Test
    fun shouldRemovePopupMenuSpinnerAndInlineDialogSourcesForReplacedControls() {
        val mainDir = editorMainDir()
        val replacedFiles = listOf(
            "java/cn/devcxl/photosync/editor/ui/panels/PresetPanelBinder.kt",
            "java/cn/devcxl/photosync/editor/ui/widgets/PresetPanelView.kt",
            "java/cn/devcxl/photosync/editor/ui/panels/SkyPanelBinder.kt",
            "java/cn/devcxl/photosync/editor/ui/widgets/SkyPanelView.kt",
            "java/cn/devcxl/photosync/editor/ui/EditorSkyController.kt",
            "java/cn/devcxl/photosync/editor/ui/panels/RawDenoisePanelBinder.kt",
            "res/layout/editor_preset_panel.xml",
            "res/layout/editor_sky_panel.xml",
            "res/layout/editor_raw_denoise_panel.xml"
        )
        replacedFiles.forEach { relative ->
            val file = File(mainDir, relative)
            assertTrue("$relative must exist", file.isFile)
            val text = file.readText()
            assertFalse("$relative must not use PopupMenu", text.contains("PopupMenu"))
            assertFalse("$relative must not use Spinner", text.contains("Spinner"))
            assertFalse("$relative must not use AlertDialog", text.contains("AlertDialog"))
        }
        mainDir.walkTopDown()
            .filter { it.isFile && it.extension == "xml" && it.parentFile?.name == "layout" }
            .forEach { layout ->
                assertFalse(
                    "${layout.name} must not contain a Spinner widget",
                    layout.readText().contains("<Spinner")
                )
            }
        mainDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { source ->
                val text = source.readText()
                assertFalse("${source.name} must not import PopupMenu", text.contains("android.widget.PopupMenu"))
                assertFalse("${source.name} must not use Spinner", text.contains("android.widget.Spinner"))
                assertFalse("${source.name} must not reference spinner id", text.contains("rawDenoiseIsoSpinner"))
            }
        val allowedDialogUsers = setOf(
            "AndroidEditorModalPresenter.kt",
            "CloudDialogs.kt",
            "AiModelPromptDialog.kt"
        )
        mainDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name !in allowedDialogUsers }
            .forEach { source ->
                assertFalse(
                    "${source.name} must route modals through the arbiter",
                    source.readText().contains("import androidx.appcompat.app.AlertDialog")
                )
            }
    }

    @Test
    fun shouldShowAiBadgeAndKeepLongPressActionsForTemplatePreset() {
        val templated = userPreset.copy(
            id = "user_ai",
            name = "AI Look",
            cloudTemplateId = "tpl_a"
        )
        store.presetsFlow.value = listOf(builtinPreset, userPreset, templated)
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.PRESET)
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()

        val aiChip = requireNotNull(findChipByTag(binding.presetPanel.presetChipContainer, "user_ai"))
        assertEquals("AI AI Look", aiChip.text.toString())
        val plainChip = requireNotNull(findChipByTag(binding.presetPanel.presetChipContainer, userPreset.id))
        assertEquals("My Look", plainChip.text.toString())

        assertTrue(aiChip.performLongClick())
        layout(800f, 360f)
        assertEquals(View.VISIBLE, binding.presetPanel.presetActionRow.visibility)
        assertEquals(View.VISIBLE, binding.presetPanel.presetActionRename.visibility)
        assertEquals(View.VISIBLE, binding.presetPanel.presetActionDelete.visibility)
        assertEquals(View.VISIBLE, binding.presetPanel.presetActionLive.visibility)
    }

    @Test
    fun shouldSavePresetWithSelectedCloudTemplate_whenLocalGraphIsIdentity() {
        PromptTemplateStore(context).saveTemplate(
            PromptTemplate("tpl_a", "Portrait", "Make it warm")
        )
        undo.resetTo(EditGraph())
        panelHost.selectedCloudTemplateIdValue = "tpl_a"
        preparePresetPanel()

        assertTrue(binding.presetPanel.presetSaveCurrentChip.performClick())
        val request = presenter.latestRequest as EditorModalRequest.PresetNameInput
        presenter.confirmLatest("AI Only")
        ShadowLooper.idleMainLooper()

        awaitCondition { store.presetsFlow.value.any { it.name == "AI Only" } }
        val saved = store.presetsFlow.value.first { it.name == "AI Only" }
        assertEquals("tpl_a", saved.cloudTemplateId)
        val decoded = checkNotNull(EditGraphJsonCodec.decode(saved.graphSubsetJson))
        assertTrue("identity local parameters must still be saved with a template", decoded.isIdentity())
        assertTrue(feedback.messages.any { it.toString() == context.getString(R.string.editor_preset_saved, "AI Only") })
    }

    @Test
    fun shouldRejectIdentityPresetSave_whenNoTemplateIsSelected() {
        undo.resetTo(EditGraph())
        panelHost.selectedCloudTemplateIdValue = null
        preparePresetPanel()
        val messagesBefore = feedback.messages.size

        assertTrue(binding.presetPanel.presetSaveCurrentChip.performClick())
        ShadowLooper.idleMainLooper()

        assertNull(presenter.latestRequest)
        assertEquals(messagesBefore, feedback.messages.size)
        assertEquals(R.string.editor_preset_save_failed, feedback.lastRes)
    }

    @Test
    fun shouldApplyLocalPresetAndSelectCurrentTemplate_whenTemplatePresetIsTapped() {
        PromptTemplateStore(context).saveTemplate(
            PromptTemplate("tpl_a", "Portrait", "Make it warm")
        )
        val templated = UserPresetRecord(
            id = "user_ai",
            name = "AI Look",
            graphSubsetJson = EditGraphJsonCodec.encode(EditGraph(tone = ToneOps(exposure = 0.5f))),
            cloudTemplateId = "tpl_a"
        )
        store.presetsFlow.value = listOf(templated)
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.PRESET)
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()

        val chip = requireNotNull(findChipByTag(binding.presetPanel.presetChipContainer, "user_ai"))
        assertTrue(chip.performClick())
        ShadowLooper.idleMainLooper()

        awaitCondition { panelHost.appliedCloudTemplates.isNotEmpty() }
        val template = panelHost.appliedCloudTemplates.single()
        assertEquals("tpl_a", template.id)
        assertEquals("Portrait", template.name)
        assertEquals("Make it warm", template.prompt)
        assertEquals(0.5f, undo.currentGraph.tone.exposure, 0.0001f)
        assertTrue(
            feedback.messages.any {
                it.toString() == context.getString(R.string.editor_preset_applied, "AI Look")
            }
        )
    }

    @Test
    fun shouldApplyLocalPresetAndHint_whenReferencedTemplateIsMissing() {
        val templated = UserPresetRecord(
            id = "user_ai",
            name = "AI Look",
            graphSubsetJson = EditGraphJsonCodec.encode(EditGraph(tone = ToneOps(exposure = 0.5f))),
            cloudTemplateId = "tpl_missing"
        )
        store.presetsFlow.value = listOf(templated)
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.PRESET)
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()

        val chip = requireNotNull(findChipByTag(binding.presetPanel.presetChipContainer, "user_ai"))
        assertTrue(chip.performClick())
        ShadowLooper.idleMainLooper()

        awaitCondition {
            feedback.messages.any {
                it.toString() == context.getString(
                    R.string.editor_preset_applied_template_missing,
                    "AI Look"
                )
            }
        }
        assertEquals(0.5f, undo.currentGraph.tone.exposure, 0.0001f)
        assertTrue(panelHost.appliedCloudTemplates.isEmpty())
    }

    @Test
    fun shouldClearCloudTemplateSelection_whenNoPresetIsTapped() {
        PromptTemplateStore(context).saveTemplate(
            PromptTemplate("tpl_a", "Portrait", "Make it warm")
        )
        panelHost.selectedCloudTemplateIdValue = "tpl_a"
        preparePresetPanel()
        undo.resetTo(EditGraph(tone = ToneOps(exposure = 0.5f)))
        panel.refresh()

        val noneChip = requireNotNull(
            findChipByTag(binding.presetPanel.presetChipContainer, "__none__")
        )
        assertTrue(noneChip.performClick())
        ShadowLooper.idleMainLooper()

        assertEquals(1, panelHost.clearedCloudTemplates)
        assertNull(panelHost.selectedCloudTemplateIdValue)
        assertTrue(undo.currentGraph.isIdentity())
        assertEquals(R.string.editor_preset_cleared, feedback.lastRes)
    }

    private fun preparePresetPanel() {
        store.presetsFlow.value = listOf(builtinPreset, userPreset)
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.PRESET)
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(800f, 360f)
    }

    private fun prepareSkyPanel() {
        panelHost.skyAssets = mutableListOf(customSkyAsset)
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.AI)
        controller.selectTool(EditorTool.AI_SKY)
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(800f, 360f)
    }

    private fun prepareRawPanel(enabled: Boolean, isoOverride: Int?) {
        panelHost.linearRaw = true
        panelHost.effectiveIsoValue = 800f
        undo.resetTo(
            EditGraph(
                rawDenoise = RawDenoiseOps(
                    enabled = enabled,
                    strength = 70,
                    isoOverride = isoOverride
                )
            )
        )
        controller.setDrawerExpanded(true)
        controller.selectCategory(EditorGroup.AI)
        controller.selectTool(EditorTool.AI_RAW_DENOISE)
        layout(800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(800f, 360f)
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            if (condition()) return
            Thread.sleep(5)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Timed out waiting for preset action", condition())
    }

    private fun layout(widthDp: Float, heightDp: Float) {
        lastWidthDp = widthDp
        lastHeightDp = heightDp
        controller.updateWindowMetrics(widthDp, heightDp)
        ShadowLooper.idleMainLooper()
        layoutRoot(widthDp, heightDp)
    }

    private fun layoutRoot(widthDp: Float, heightDp: Float) {
        val widthPx = Math.round(widthDp * density)
        val heightPx = Math.round(heightDp * density)
        binding.root.measure(
            MeasureSpec.makeMeasureSpec(widthPx, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(heightPx, MeasureSpec.EXACTLY)
        )
        binding.root.layout(0, 0, widthPx, heightPx)
        ShadowLooper.idleMainLooper()
        // A focus request can let Robolectric's small default Activity window re-run its layout
        // traversal; restore the explicit test window layout before geometry/touch assertions.
        controller.updateWindowMetrics(widthDp, heightDp)
        binding.root.measure(
            MeasureSpec.makeMeasureSpec(widthPx, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(heightPx, MeasureSpec.EXACTLY)
        )
        binding.root.layout(0, 0, widthPx, heightPx)
    }

    private fun assertDrawerDoesNotCoverCanvas() {
        controller.updateWindowMetrics(lastWidthDp, lastHeightDp)
        val layout = requireNotNull(controller.currentLayout)
        val canvas = layout.canvasRect
        val drawer = layout.drawerRect
        assertTrue(canvas.width > 0f)
        assertTrue(drawer.width > 0f)
        assertTrue(
            "drawer must start after canvas right edge",
            drawer.x >= canvas.x + canvas.width - 0.5f
        )
    }

    private fun dispatchViewTouch(view: View, action: Int) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, view.width / 2f, view.height / 2f, 0)
        try {
            view.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun dispatchRootTouchAt(target: View, action: Int) {
        val targetLoc = IntArray(2)
        val rootLoc = IntArray(2)
        target.getLocationInWindow(targetLoc)
        binding.root.getLocationInWindow(rootLoc)
        val x = targetLoc[0] - rootLoc[0] + target.width / 2f
        val y = targetLoc[1] - rootLoc[1] + target.height / 2f
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, x, y, 0)
        try {
            binding.root.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun findChipByTag(container: ViewGroup, tag: String): TextView? {
        for (index in 0 until container.childCount) {
            val child = container.getChildAt(index)
            if (child is TextView && child.tag == tag) return child
        }
        return null
    }

    private fun findText(root: View, expected: CharSequence): TextView? {
        val result = mutableListOf<TextView>()
        collectTextViews(root, result)
        return result.firstOrNull { it.text.toString() == expected.toString() }
    }

    private fun collectTextViews(root: View, result: MutableList<TextView>) {
        if (root is TextView) result += root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                collectTextViews(root.getChildAt(index), result)
            }
        }
    }

    private fun assertSelectedChip(chip: TextView) {
        assertTrue("chip '${chip.text}' must be selected", chip.isSelected)
        val background = chip.background as? android.graphics.drawable.GradientDrawable
        assertNotNull(background)
        assertEquals(
            ContextCompat.getColor(binding.root.context, R.color.editor_accent_blue),
            background!!.color?.defaultColor
        )
    }

    private fun editorMainDir(): File {
        val candidates = listOf(
            File("src/main"),
            File("editor/src/main")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Cannot locate editor src/main from ${File(".").absolutePath}")
    }

    private class FakePresetStore(initial: List<UserPresetRecord>) : EditStore {
        val presetsFlow = MutableStateFlow(initial)
        val liveFlow = MutableStateFlow<String?>(null)
        val deleted = mutableListOf<String>()
        val renamed = mutableListOf<Pair<String, String>>()
        val liveSets = mutableListOf<String?>()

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

        override suspend fun renamePreset(id: String, newName: String) {
            renamed += id to newName
            presetsFlow.value = presetsFlow.value.map { preset ->
                if (preset.id == id && !preset.isBuiltin) preset.copy(name = newName) else preset
            }
        }

        override suspend fun deletePreset(id: String) {
            deleted += id
            val target = presetsFlow.value.firstOrNull { it.id == id } ?: return
            if (target.isBuiltin) return
            presetsFlow.value = presetsFlow.value.filterNot { it.id == id }
            if (liveFlow.value == id) liveFlow.value = null
        }

        override fun getLiveTetherPresetId(): String? = liveFlow.value

        override fun setLiveTetherPresetId(presetId: String?) {
            liveSets += presetId
            liveFlow.value = presetId
        }

        override fun observeLiveTetherPresetId(): Flow<String?> = liveFlow
    }

    private class RecordingModalPresenter : EditorModalPresenter {
        val requests = mutableListOf<EditorModalRequest>()
        var latestRequest: EditorModalRequest? = null
            private set
        private var dismissCallback: (() -> Unit)? = null

        override fun show(request: EditorModalRequest, onDismissed: () -> Unit): EditorModalHandle {
            requests += request
            latestRequest = request
            dismissCallback = onDismissed
            return object : EditorModalHandle {
                override fun dismiss() {
                    when (request) {
                        is EditorModalRequest.CloudGeometryConflict -> request.onCancel()
                        is EditorModalRequest.PresetNameInput -> request.onCancel()
                        else -> Unit
                    }
                    onDismissed()
                }
            }
        }

        fun confirmLatest(name: String) {
            val request = latestRequest as EditorModalRequest.PresetNameInput
            request.onConfirm(name)
            dismissCallback?.invoke()
        }
    }

    private class RecordingFeedback : EditorFeedback {
        var lastRes: Int? = null
        val messages = mutableListOf<CharSequence>()

        override fun show(messageRes: Int) {
            lastRes = messageRes
        }

        override fun show(message: CharSequence) {
            messages += message
        }
    }

    private class FakeImeController : EditorImeController {
        var visible = false
        var hideCalls = 0

        override fun isImeVisible(): Boolean = visible

        override fun hideIme() {
            hideCalls++
            visible = false
        }
    }

    private class TestLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this).apply {
            currentState = Lifecycle.State.RESUMED
        }

        override val lifecycle: Lifecycle
            get() = registry
    }

    private class ConnectedWorkspaceHost(
        private val panel: EditorPanelController
    ) : EditorWorkspaceHost {
        override fun applyWorkspaceLayout(layout: EditorWorkspaceLayout) = Unit

        override fun onCategorySelected(group: EditorGroup, tool: EditorTool) {
            panel.selectGroup(group)
            if (tool != EditorTool.NONE && panel.currentTool != tool) panel.selectTool(tool)
        }

        override fun onToolSelected(tool: EditorTool) = panel.selectTool(tool)

        override fun onDrawerExpandedChanged(expanded: Boolean) = Unit

        override fun onUndoRequested() = Unit

        override fun onRedoRequested() = Unit

        override fun onCompareChanged(comparing: Boolean) = Unit

        override fun onBaseLookSelected(baseLook: BaseLook) = Unit

        override fun onSaveAndFinishRequested() = Unit

        override fun onExportRequested() = Unit

        override fun launchModelImport(importer: (InputStream) -> Unit) = Unit
    }

    private class RecordingPanelHost(
        private val undo: EditorUndoController
    ) : EditorPanelController.Host {
        var linearRaw = true
        var effectiveIsoValue: Float? = null
        var skyAssets: MutableList<SkyCustomAsset> = mutableListOf()
        val skySelections = mutableListOf<SkyOps>()
        val skyDeleteRequests = mutableListOf<String>()
        val graphCommits = mutableListOf<EditParameterKey>()
        var selectedCloudTemplateIdValue: String? = null
        val appliedCloudTemplates = mutableListOf<PromptTemplate>()
        var clearedCloudTemplates = 0
        var onToolChanged: (EditorTool) -> Unit = {}
        var onModifiedStates: (Map<EditorGroup, Boolean>) -> Unit = {}

        override fun onEditorToolChanged(tool: EditorTool) = onToolChanged(tool)

        override fun onGraphEdited(graph: EditGraph, parameterKey: EditParameterKey) = Unit

        override fun onGraphCommitted(graph: EditGraph, parameterKey: EditParameterKey) {
            graphCommits += parameterKey
        }

        override fun onResetAllRequested(): Boolean {
            undo.resetTo(EditGraph())
            return true
        }

        override fun previewAspect(): Float = 16f / 9f

        override fun onLiquifySettingsChanged(settings: LiquifyBrushSettings) = Unit

        override fun onLiquifyResetRequested() = Unit

        override fun onLutImportRequested() = Unit

        override fun onSubjectModeRequested(mode: SubjectBackgroundMode) = Unit

        override fun onSubjectColorRequested(argb: Int) = Unit

        override fun isCloudToolAvailable(): Boolean = false

        override fun onSkySelected(sky: SkyOps) {
            skySelections += sky
        }

        override fun onSkyAdjusted(sky: SkyOps) = Unit

        override fun onSkyAdjustmentStopped() = Unit

        override fun onSkyImportRequested() = Unit

        override fun onSkyDeleteRequested(sha256: String) {
            skyDeleteRequests += sha256
        }

        override fun skyCustomAssets(): List<SkyCustomAsset> = skyAssets.toList()

        override fun skyHasSky(): Boolean = true

        override fun isLinearRawSource(): Boolean = linearRaw

        override fun effectiveRawDenoiseIso(): Float? = effectiveIsoValue

        override fun isRawDenoiseModelInstalled(): Boolean = true

        override fun requestRawDenoiseModel(onReady: () -> Unit) = onReady()

        override fun defaultRawDenoiseStrength(): Int = 70

        override fun onModifiedStatesChanged(states: Map<EditorGroup, Boolean>) =
            onModifiedStates(states)

        override fun selectedCloudTemplateId(): String? = selectedCloudTemplateIdValue

        override fun applyCloudTemplate(template: PromptTemplate) {
            appliedCloudTemplates += template
            selectedCloudTemplateIdValue = template.id
        }

        override fun clearCloudTemplate() {
            clearedCloudTemplates++
            selectedCloudTemplateIdValue = null
        }
    }
}
