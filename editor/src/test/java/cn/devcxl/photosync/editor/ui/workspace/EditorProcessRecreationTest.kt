package cn.devcxl.photosync.editor.ui.workspace

import java.io.File
import java.io.InputStream

import android.app.Application
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.EditText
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
import org.junit.Assert.assertNotNull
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
import cn.devcxl.photosync.editor.cloud.CloudEditMode
import cn.devcxl.photosync.editor.contract.EditStore
import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.editor.contract.PhotoEditRecord
import cn.devcxl.photosync.editor.contract.UserPresetRecord
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.BaseLook
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditGraphJsonCodec
import cn.devcxl.photosync.editor.domain.EditParameterKey
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.domain.LiquifyBrushMode
import cn.devcxl.photosync.editor.domain.LiquifyBrushSettings
import cn.devcxl.photosync.editor.domain.RawDenoiseOps
import cn.devcxl.photosync.editor.domain.SkyAssetType
import cn.devcxl.photosync.editor.storage.SkyCustomAsset
import cn.devcxl.photosync.editor.domain.SkyOps
import cn.devcxl.photosync.editor.domain.SubjectBackgroundMode
import cn.devcxl.photosync.editor.domain.ToneOps
import cn.devcxl.photosync.editor.lut.CubeLutStore
import cn.devcxl.photosync.editor.settings.InpaintQualityMode
import cn.devcxl.photosync.editor.ui.EditorEditLock
import cn.devcxl.photosync.editor.ui.InpaintBrushMode
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool
import cn.devcxl.photosync.editor.ui.panels.EditorPanelController
import cn.devcxl.photosync.editor.ui.panels.EditorPanelKey
import cn.devcxl.photosync.editor.ui.panels.EditorPanelSubSelection
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelListener
import cn.devcxl.photosync.editor.ui.widgets.CloudPanelState
import cn.devcxl.photosync.editor.ui.widgets.CurveChannel

/**
 * Seam under test: real landscape layout + [EditorWorkspaceController] + [EditorPanelController] +
 * [EditorStateStore] with fake hosts. Covers ticket #79 process recreation: the saved snapshot
 * restores only navigation, per-tool scroll and panel sub-selections, while gestures, compare,
 * feedback, new-photo chips, modals/drafts, unsaved graph edits and undo history stay out and the
 * recreated UI is idle. No GL renderer, MediaPipe session or database is started.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class EditorProcessRecreationTest {

    private var originalStore: EditStore? = null

    @Before
    fun setUp() {
        originalStore = EditorHostRegistry.editStore
    }

    @After
    fun tearDown() {
        EditorHostRegistry.editStore = originalStore
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun shouldRestoreOnlyNavigationScrollAndPanelSubSelections_whenProcessRecreated() {
        val userPreset = UserPresetRecord(
            id = "user_1",
            name = "My Look",
            graphSubsetJson = EditGraphJsonCodec.encode(EditGraph(tone = ToneOps(exposure = 0.5f)))
        )
        val customSky = customSkyAsset()
        val persistedGraph = EditGraph(
            rawDenoise = RawDenoiseOps(enabled = true, strength = 70, isoOverride = 1600),
            sky = SkyOps(
                assetType = SkyAssetType.CUSTOM,
                assetIdOrRelPath = "skies/sky_${customSky.sha256}.jpg",
                assetSha256 = customSky.sha256
            )
        )
        val first = createSession(
            initialGraph = persistedGraph,
            presets = listOf(userPreset),
            skyAssets = listOf(customSky)
        )
        val binding = first.binding
        first.controller.setDrawerExpanded(true)
        layout(first, 800f, 360f)

        first.controller.selectCategory(EditorGroup.COLOR)
        first.controller.selectTool(EditorTool.HSL)
        layout(first, 800f, 360f)
        binding.colorPanels.hslPanelView.selectBand(5)
        assertEquals(5, binding.colorPanels.hslPanelView.selectedBandIndex)

        first.controller.selectTool(EditorTool.CURVE)
        layout(first, 800f, 360f)
        binding.colorPanels.curveEditorView.selectChannel(CurveChannel.G)
        assertEquals(CurveChannel.G, binding.colorPanels.curveEditorView.selectedChannel)

        first.controller.selectTool(EditorTool.SPLIT_TONING)
        layout(first, 800f, 360f)
        binding.colorPanels.splitToningPanelView.selectZone(1)
        assertEquals(1, binding.colorPanels.splitToningPanelView.selectedZoneIndex)

        first.controller.selectCategory(EditorGroup.GEOMETRY)
        first.controller.selectTool(EditorTool.LIQUIFY)
        layout(first, 800f, 360f)
        val restoreChip = findText(binding.liquifyPanel, R.string.editor_liquify_mode_restore)
        assertNotNull(restoreChip)
        assertTrue(restoreChip!!.performClick())
        assertEquals(LiquifyBrushMode.RESTORE, first.panel.currentLiquifySettings.mode)

        first.controller.selectCategory(EditorGroup.AI)
        first.controller.selectTool(EditorTool.AI_ERASE)
        layout(first, 800f, 360f)
        binding.inpaintPanelView.findViewById<View>(R.id.inpaintModeEraseChip).performClick()
        binding.inpaintPanelView.findViewById<View>(R.id.inpaintQualityFastChip).performClick()
        assertEquals(InpaintBrushMode.ERASE, binding.inpaintPanelView.brushMode)
        assertEquals(InpaintQualityMode.FAST, binding.inpaintPanelView.qualityMode)

        first.controller.selectTool(EditorTool.AI_CLOUD)
        layout(first, 800f, 360f)
        val paintedChip = findText(binding.cloudPanelView, R.string.editor_cloud_mode_painted)
        assertNotNull(paintedChip)
        assertTrue(paintedChip!!.performClick())
        assertEquals(CloudEditMode.PAINTED_MASK, binding.cloudPanelView.lastRenderedMode)

        first.controller.selectTool(EditorTool.AI_RAW_DENOISE)
        layout(first, 800f, 360f)
        assertEquals(View.VISIBLE, binding.rawDenoisePanel.rawDenoiseIsoSelectorRow.visibility)
        assertEquals(View.VISIBLE, binding.rawDenoisePanel.rawDenoiseIsoOptionScroll.visibility)

        first.controller.selectCategory(EditorGroup.PRESET)
        layout(first, 800f, 360f)
        val userChip = findChipByTag(binding.presetPanel.presetChipContainer, userPreset.id)
        assertNotNull(userChip)
        assertTrue(userChip!!.performLongClick())
        layout(first, 800f, 360f)
        assertEquals(View.VISIBLE, binding.presetPanel.presetActionRow.visibility)
        assertTrue(binding.presetPanel.presetActionDelete.performClick())
        layout(first, 800f, 360f)
        assertEquals(View.VISIBLE, binding.presetPanel.presetDeleteConfirmRow.visibility)

        first.controller.selectTool(EditorTool.AI_SKY)
        layout(first, 800f, 360f)
        val skyChip = findText(
            binding.skyPanel.root,
            binding.root.context.getString(R.string.editor_sky_custom_name, 1)
        )
        assertNotNull(skyChip)
        assertTrue(skyChip!!.performLongClick())
        layout(first, 800f, 360f)
        assertEquals(View.VISIBLE, binding.skyPanel.skyDeleteConfirmRow.visibility)

        first.controller.selectTool(EditorTool.AI_SUBJECT)
        layout(first, 800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(first, 800f, 360f)
        val maxScroll = binding.drawerContent.height - binding.drawerScroll.height
        assertTrue("AI subject must be scrollable for the scroll memory check", maxScroll > 20)
        val scrollTarget = maxScroll / 2
        assertTrue(scrollTarget > 0)
        binding.drawerScroll.scrollTo(0, scrollTarget)
        ShadowLooper.idleMainLooper()
        assertEquals(scrollTarget, binding.drawerScroll.scrollY)

        // An unsaved in-memory edit and undo history must not enter saved state.
        first.undo.onParameterDrag(
            first.undo.currentGraph.copy(
                tone = first.undo.currentGraph.tone.copy(exposure = 0.8f)
            ),
            EditParameterKey.TONE_EXPOSURE
        )
        first.undo.onParameterRelease()
        assertEquals(1, first.undo.undoDepth)

        // Transient state that must not be restored after process death.
        first.controller.showFeedback(R.string.editor_save_failed)
        first.controller.setComparing(true)
        first.controller.recordSyncedPhoto()
        first.controller.setExporting(true)
        assertTrue(first.controller.isExporting)
        assertTrue(first.controller.isEditLocked)
        assertTrue(
            first.controller.requestModal(
                EditorModalRequest.PresetNameInput(
                    titleRes = R.string.editor_preset_save_title,
                    initialName = "Draft Name",
                    onConfirm = {}
                )
            )
        )
        assertTrue(first.controller.isModalActive)

        val subSelections = first.panel.snapshotSubSelections()
        val state = first.controller.snapshotNavigationState(42L, subSelections)
        val saved = Bundle().apply { putString("unrelated", "keep") }
        EditorStateStore.save(saved, state)
        assertEquals(
            setOf(
                EditorStateStore.KEY_VERSION,
                EditorStateStore.KEY_PHOTO_ID,
                EditorStateStore.KEY_GROUP,
                EditorStateStore.KEY_TOOL,
                EditorStateStore.KEY_DRAWER_OPEN,
                EditorStateStore.KEY_SCROLL_KEYS,
                EditorStateStore.KEY_SCROLL_VALUES,
                EditorStateStore.KEY_SUB_SELECTIONS,
                "unrelated"
            ),
            saved.keySet()
        )
        assertEquals("keep", saved.getString("unrelated"))
        assertNoTransientKeys(saved)

        assertEquals(42L, state.photoId)
        assertEquals(EditorGroup.AI, state.group)
        assertEquals(EditorTool.AI_SUBJECT, state.tool)
        assertTrue(state.drawerExpanded)
        assertEquals(scrollTarget, state.scrollPositions[EditorPanelKey(EditorGroup.AI, EditorTool.AI_SUBJECT)])
        val hslStored = state.panelSubSelections[EditorPanelKey(EditorGroup.COLOR, EditorTool.HSL)]
        assertEquals(5, hslStored?.hslBandIndex)
        val curveStored = state.panelSubSelections[EditorPanelKey(EditorGroup.COLOR, EditorTool.CURVE)]
        assertEquals(CurveChannel.G.name, curveStored?.curveChannel)
        val splitStored = state.panelSubSelections[EditorPanelKey(EditorGroup.COLOR, EditorTool.SPLIT_TONING)]
        assertEquals(1, splitStored?.splitToneZone)
        val liquifyStored = state.panelSubSelections[EditorPanelKey(EditorGroup.GEOMETRY, EditorTool.LIQUIFY)]
        assertEquals(LiquifyBrushMode.RESTORE.name, liquifyStored?.liquifyMode)
        val inpaintStored = state.panelSubSelections[EditorPanelKey(EditorGroup.AI, EditorTool.AI_ERASE)]
        assertEquals(InpaintBrushMode.ERASE.name, inpaintStored?.inpaintBrushMode)
        assertEquals(InpaintQualityMode.FAST.name, inpaintStored?.inpaintQualityMode)
        val rawStored = state.panelSubSelections[EditorPanelKey(EditorGroup.AI, EditorTool.AI_RAW_DENOISE)]
        assertEquals(true, rawStored?.rawIsoManual)
        assertEquals(true, rawStored?.rawIsoExpanded)
        val presetStored = state.panelSubSelections[EditorPanelKey(EditorGroup.PRESET, EditorTool.PRESET)]
        assertEquals(userPreset.id, presetStored?.presetActionRow)
        assertEquals(userPreset.id, presetStored?.presetConfirmState)
        val skyStored = state.panelSubSelections[EditorPanelKey(EditorGroup.AI, EditorTool.AI_SKY)]
        assertTrue(skyStored?.skySelection?.startsWith("custom|") == true)
        assertEquals(customSky.sha256, skyStored?.skyConfirmState)
        val cloudStored = state.panelSubSelections[EditorPanelKey(EditorGroup.AI, EditorTool.AI_CLOUD)]
        assertEquals(CloudEditMode.PAINTED_MASK.name, cloudStored?.cloudMode)

        val restored = EditorStateStore.restore(saved, expectedPhotoId = 42L)
        assertNotNull(restored)
        assertNull(EditorStateStore.restore(saved, expectedPhotoId = 99L))
        assertEquals(42L, restored!!.photoId)
        assertEquals(EditorGroup.AI, restored.group)
        assertEquals(EditorTool.AI_SUBJECT, restored.tool)
        assertTrue(restored.drawerExpanded)

        val second = createSession(
            initialGraph = persistedGraph,
            presets = listOf(userPreset),
            skyAssets = listOf(customSky)
        )
        second.panel.importSubSelections(restored.panelSubSelections)
        assertTrue(second.controller.restoreNavigationState(restored))
        assertEquals(scrollTarget, second.controller.pendingScrollTarget)
        layout(second, 800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(second, 800f, 360f)

        assertEquals(EditorGroup.AI, second.controller.selectedGroup)
        assertEquals(EditorTool.AI_SUBJECT, second.controller.selectedTool)
        assertEquals(EditorGroup.AI, second.panel.currentGroup)
        assertEquals(EditorTool.AI_SUBJECT, second.panel.currentTool)
        assertTrue(second.controller.isDrawerExpanded)
        assertTrue(second.binding.railAi.isSelected)
        assertEquals(
            second.binding.root.context.getString(R.string.editor_tab_ai),
            second.binding.drawerCategoryTitle.text.toString()
        )
        assertEquals(scrollTarget, second.binding.drawerScroll.scrollY)
        assertNull(second.controller.pendingScrollTarget)

        // Recreated UI is idle: no export/save spinner, edit lock, compare, feedback, chip or modal.
        assertFalse(second.controller.isExporting)
        assertFalse(second.controller.isEditLocked)
        assertFalse(second.controller.statusSlot.isComparing)
        assertEquals(EditorStatusSlotContent.NONE, second.controller.statusSlot.content)
        assertEquals(0, second.controller.statusSlot.syncedPhotoCount)
        assertFalse(second.controller.isModalActive)
        assertNull(second.controller.activeModalKind)
        assertTrue(second.presenter.requests.isEmpty())
        assertEquals(View.GONE, second.binding.editorModalScrim.visibility)
        assertEquals(View.GONE, second.binding.btnExportSpinner.visibility)
        assertTrue(second.binding.btnExport.isEnabled)
        assertTrue(second.binding.btnDone.isEnabled)
        assertEquals(persistedGraph, second.undo.currentGraph)
        assertEquals(0, second.undo.undoDepth)
        assertEquals(
            "",
            second.binding.cloudPanelView.findViewById<EditText>(R.id.cloudPromptInput)
                .text.toString()
        )

        // Remembered sub-selections restore when their tools are opened again.
        second.controller.selectTool(EditorTool.AI_RAW_DENOISE)
        layout(second, 800f, 360f)
        assertEquals(View.VISIBLE, second.binding.rawDenoisePanel.rawDenoiseIsoSelectorRow.visibility)
        assertEquals(View.VISIBLE, second.binding.rawDenoisePanel.rawDenoiseIsoOptionScroll.visibility)

        second.controller.selectCategory(EditorGroup.COLOR)
        second.controller.selectTool(EditorTool.HSL)
        layout(second, 800f, 360f)
        assertEquals(5, second.binding.colorPanels.hslPanelView.selectedBandIndex)
        second.controller.selectTool(EditorTool.CURVE)
        layout(second, 800f, 360f)
        assertEquals(CurveChannel.G, second.binding.colorPanels.curveEditorView.selectedChannel)
        second.controller.selectTool(EditorTool.SPLIT_TONING)
        layout(second, 800f, 360f)
        assertEquals(1, second.binding.colorPanels.splitToningPanelView.selectedZoneIndex)

        second.controller.selectCategory(EditorGroup.GEOMETRY)
        second.controller.selectTool(EditorTool.LIQUIFY)
        layout(second, 800f, 360f)
        assertEquals(LiquifyBrushMode.RESTORE, second.panel.currentLiquifySettings.mode)
        assertEquals(LiquifyBrushMode.RESTORE, second.panelHost.lastLiquifySettings.mode)

        second.controller.selectCategory(EditorGroup.AI)
        second.controller.selectTool(EditorTool.AI_ERASE)
        layout(second, 800f, 360f)
        assertEquals(InpaintBrushMode.ERASE, second.binding.inpaintPanelView.brushMode)
        assertEquals(InpaintQualityMode.FAST, second.binding.inpaintPanelView.qualityMode)

        second.controller.selectTool(EditorTool.AI_CLOUD)
        layout(second, 800f, 360f)
        assertEquals(CloudEditMode.PAINTED_MASK, second.binding.cloudPanelView.lastRenderedMode)
        assertTrue(second.panelHost.restoredCloudModes.contains(CloudEditMode.PAINTED_MASK))

        second.controller.selectCategory(EditorGroup.PRESET)
        layout(second, 800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(second, 800f, 360f)
        assertEquals(View.VISIBLE, second.binding.presetPanel.presetDeleteConfirmRow.visibility)
        assertEquals(View.GONE, second.binding.presetPanel.presetActionRow.visibility)
        assertEquals(
            second.binding.root.context.getString(R.string.editor_preset_delete_title, "My Look"),
            second.binding.presetPanel.presetDeleteConfirmTitle.text.toString()
        )

        second.controller.selectTool(EditorTool.AI_SKY)
        layout(second, 800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(second, 800f, 360f)
        assertEquals(View.VISIBLE, second.binding.skyPanel.skyDeleteConfirmRow.visibility)
        assertEquals(
            second.binding.root.context.getString(R.string.editor_sky_delete_target, 1),
            second.binding.skyPanel.skyDeleteConfirmTarget.text.toString()
        )

        // The pending scroll-restore marker is consumed; later scroll/layout does not re-jump.
        second.binding.drawerScroll.scrollTo(0, 0)
        layout(second, 800f, 360f)
        assertEquals(0, second.binding.drawerScroll.scrollY)
        assertNull(second.controller.pendingScrollTarget)
    }

    @Test
    fun shouldRestoreCustomSkyDeleteConfirmationOnlyAfterGraphLoads_whenProcessRecreated() {
        val customSky = customSkyAsset()
        val persistedGraph = EditGraph(
            sky = SkyOps(
                assetType = SkyAssetType.CUSTOM,
                assetIdOrRelPath = "skies/sky_${customSky.sha256}.jpg",
                assetSha256 = customSky.sha256
            )
        )
        val first = createSession(
            initialGraph = persistedGraph,
            skyAssets = listOf(customSky)
        )
        first.controller.setDrawerExpanded(true)
        first.controller.selectCategory(EditorGroup.AI)
        first.controller.selectTool(EditorTool.AI_SKY)
        layout(first, 800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(first, 800f, 360f)
        val skyChip = findText(
            first.binding.skyPanel.root,
            first.binding.root.context.getString(R.string.editor_sky_custom_name, 1)
        )
        assertNotNull(skyChip)
        assertTrue(skyChip!!.performLongClick())
        layout(first, 800f, 360f)
        assertEquals(View.VISIBLE, first.binding.skyPanel.skyDeleteConfirmRow.visibility)

        val saved = Bundle()
        EditorStateStore.save(
            saved,
            first.controller.snapshotNavigationState(42L, first.panel.snapshotSubSelections())
        )
        val restored = requireNotNull(EditorStateStore.restore(saved, expectedPhotoId = 42L))
        val savedSky = restored.panelSubSelections[EditorPanelKey(EditorGroup.AI, EditorTool.AI_SKY)]
        assertEquals(customSky.sha256, savedSky?.skyConfirmState)

        // A fresh process has no persisted graph yet: only the navigation shell is restored.
        val second = createSession(
            initialGraph = EditGraph(),
            skyAssets = listOf(customSky),
            selectDefaultGroup = false
        )
        val pending = EditorPendingNavigationRestore(second.controller, second.panel)
        assertTrue(pending.restoreShell(restored))
        assertTrue(pending.hasPendingState)
        assertEquals(EditorGroup.AI, second.controller.selectedGroup)
        assertEquals(EditorTool.AI_SKY, second.controller.selectedTool)
        assertEquals(EditorTool.AI_SKY, second.panel.currentTool)
        layout(second, 800f, 360f)
        assertTrue("layout before graph load must not consume the restore marker", pending.hasPendingState)
        assertTrue(second.panel.subSelections.keys().isEmpty())
        assertNull(second.controller.pendingScrollTarget)
        assertEquals(View.GONE, second.binding.skyPanel.skyDeleteConfirmRow.visibility)

        // The persisted graph arrives and the deferred panel restore runs exactly once.
        second.undo.resetTo(persistedGraph)
        assertTrue(pending.onGraphLoaded())
        assertFalse(pending.hasPendingState)
        assertFalse("second graph-loaded callback must not replay restore", pending.onGraphLoaded())
        layout(second, 800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(second, 800f, 360f)
        assertEquals(View.VISIBLE, second.binding.skyPanel.skyDeleteConfirmRow.visibility)
        assertEquals(
            second.binding.root.context.getString(R.string.editor_sky_delete_target, 1),
            second.binding.skyPanel.skyDeleteConfirmTarget.text.toString()
        )
        assertNull(second.controller.pendingScrollTarget)

        // Further layouts keep the restored confirmation and never re-consume the marker.
        layout(second, 800f, 360f)
        assertEquals(View.VISIBLE, second.binding.skyPanel.skyDeleteConfirmRow.visibility)
        assertFalse(pending.hasPendingState)
    }

    @Test
    fun shouldRestoreManualRawIsoCollapsedOnlyAfterGraphLoads_whenProcessRecreated() {
        val persistedGraph = EditGraph(
            rawDenoise = RawDenoiseOps(enabled = true, strength = 70, isoOverride = 1600)
        )
        val first = createSession(initialGraph = persistedGraph)
        first.controller.setDrawerExpanded(true)
        first.controller.selectCategory(EditorGroup.AI)
        first.controller.selectTool(EditorTool.AI_RAW_DENOISE)
        layout(first, 800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(first, 800f, 360f)
        assertEquals(View.VISIBLE, first.binding.rawDenoisePanel.rawDenoiseIsoSelectorRow.visibility)
        assertEquals(View.VISIBLE, first.binding.rawDenoisePanel.rawDenoiseIsoOptionScroll.visibility)
        assertTrue(first.binding.rawDenoisePanel.rawDenoiseIsoSelectorRow.performClick())
        layout(first, 800f, 360f)
        assertEquals(View.GONE, first.binding.rawDenoisePanel.rawDenoiseIsoOptionScroll.visibility)

        val saved = Bundle()
        EditorStateStore.save(
            saved,
            first.controller.snapshotNavigationState(42L, first.panel.snapshotSubSelections())
        )
        val restored = requireNotNull(EditorStateStore.restore(saved, expectedPhotoId = 42L))
        val savedRaw = restored.panelSubSelections[
            EditorPanelKey(EditorGroup.AI, EditorTool.AI_RAW_DENOISE)
        ]
        assertEquals(true, savedRaw?.rawIsoManual)
        assertEquals(false, savedRaw?.rawIsoExpanded)

        // Before the graph loads the raw panel cannot resolve manual ISO state and stays pending.
        val second = createSession(
            initialGraph = EditGraph(),
            selectDefaultGroup = false
        )
        val pending = EditorPendingNavigationRestore(second.controller, second.panel)
        assertTrue(pending.restoreShell(restored))
        layout(second, 800f, 360f)
        assertTrue(pending.hasPendingState)
        assertEquals(EditorTool.AI_RAW_DENOISE, second.controller.selectedTool)
        assertEquals(EditorTool.AI_RAW_DENOISE, second.panel.currentTool)
        assertTrue(second.panel.subSelections.keys().isEmpty())
        assertNull(second.controller.pendingScrollTarget)
        assertEquals(View.GONE, second.binding.rawDenoisePanel.rawDenoiseIsoOptionScroll.visibility)

        second.undo.resetTo(persistedGraph)
        assertTrue(pending.onGraphLoaded())
        assertFalse(pending.hasPendingState)
        assertFalse(pending.onGraphLoaded())
        layout(second, 800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(second, 800f, 360f)
        assertEquals(View.VISIBLE, second.binding.rawDenoisePanel.rawDenoiseIsoSelectorRow.visibility)
        assertEquals(View.GONE, second.binding.rawDenoisePanel.rawDenoiseIsoOptionScroll.visibility)
        assertEquals(
            false,
            second.panel.subSelections.get(
                EditorPanelKey(EditorGroup.AI, EditorTool.AI_RAW_DENOISE)
            ).rawIsoExpanded
        )
        layout(second, 800f, 360f)
        assertEquals(View.GONE, second.binding.rawDenoisePanel.rawDenoiseIsoOptionScroll.visibility)
    }

    @Test
    fun shouldPreserveNonZeroScrollAcrossResaveBeforeGraphLoad_whenRecreatedRepeatedly() {
        val persistedGraph = EditGraph()
        val first = createSession(initialGraph = persistedGraph)
        first.controller.setDrawerExpanded(true)
        first.controller.selectCategory(EditorGroup.AI)
        first.controller.selectTool(EditorTool.AI_SUBJECT)
        layout(first, 800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(first, 800f, 360f)
        val maxScroll = first.binding.drawerContent.height - first.binding.drawerScroll.height
        assertTrue(maxScroll > 20)
        val target = maxScroll / 2
        assertTrue(target > 0)
        first.binding.drawerScroll.scrollTo(0, target)
        ShadowLooper.idleMainLooper()
        assertEquals(target, first.binding.drawerScroll.scrollY)

        val firstBundle = Bundle()
        EditorStateStore.save(
            firstBundle,
            first.controller.snapshotNavigationState(42L, first.panel.snapshotSubSelections())
        )
        val restoredFirst = requireNotNull(EditorStateStore.restore(firstBundle, expectedPhotoId = 42L))
        val key = EditorPanelKey(EditorGroup.AI, EditorTool.AI_SUBJECT)
        assertEquals(target, restoredFirst.scrollPositions[key])

        // Process dies again (rotation/resave) before the graph finishes loading.
        val second = createSession(
            initialGraph = EditGraph(),
            selectDefaultGroup = false
        )
        val pendingFirst = EditorPendingNavigationRestore(second.controller, second.panel)
        assertTrue(pendingFirst.restoreShell(restoredFirst))
        layout(second, 800f, 360f)
        second.controller.onConfigurationChanged()
        layout(second, 800f, 360f)
        assertTrue(pendingFirst.hasPendingState)
        assertEquals(target, second.controller.rememberedScrollY(EditorGroup.AI, EditorTool.AI_SUBJECT))

        val resaved = Bundle()
        EditorStateStore.save(
            resaved,
            second.controller.snapshotNavigationState(42L, restoredFirst.panelSubSelections)
        )
        val restoredAgain = requireNotNull(EditorStateStore.restore(resaved, expectedPhotoId = 42L))
        assertEquals(target, restoredAgain.scrollPositions[key])
        assertEquals(target, second.controller.rememberedScrollY(EditorGroup.AI, EditorTool.AI_SUBJECT))

        // The final process loads the graph and actually restores the nonzero scroll offset.
        val third = createSession(
            initialGraph = EditGraph(),
            selectDefaultGroup = false
        )
        val pendingAgain = EditorPendingNavigationRestore(third.controller, third.panel)
        assertTrue(pendingAgain.restoreShell(restoredAgain))
        layout(third, 800f, 360f)
        assertEquals(EditorTool.AI_SUBJECT, third.panel.currentTool)
        third.undo.resetTo(persistedGraph)
        assertTrue(pendingAgain.onGraphLoaded())
        assertFalse(pendingAgain.hasPendingState)
        assertEquals(target, third.controller.pendingScrollTarget)
        layout(third, 800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(third, 800f, 360f)
        assertEquals(EditorGroup.AI, third.controller.selectedGroup)
        assertEquals(EditorTool.AI_SUBJECT, third.controller.selectedTool)
        assertEquals(target, third.binding.drawerScroll.scrollY)
        assertNull(third.controller.pendingScrollTarget)
    }

    @Test
    fun shouldFallBackToDefaults_whenStateIsMissingOldInvalidOrToolUnavailable() {
        val validKey = EditorPanelKey(EditorGroup.COLOR, EditorTool.HSL)
        val validState = EditorSavedNavigationState(
            photoId = 7L,
            group = EditorGroup.COLOR,
            tool = EditorTool.HSL,
            drawerExpanded = true,
            scrollPositions = mapOf(validKey to 40),
            panelSubSelections = mapOf(
                validKey to EditorPanelSubSelection(
                    hslBandIndex = 5,
                    curveChannel = CurveChannel.G.name,
                    liquifyMode = LiquifyBrushMode.RESTORE.name
                )
            )
        )
        val saved = Bundle()
        EditorStateStore.save(saved, validState)
        assertEquals(validState, EditorStateStore.restore(saved, expectedPhotoId = 7L))

        assertNull(EditorStateStore.restore(null))
        assertNull(EditorStateStore.restore(Bundle()))
        assertNull(EditorStateStore.restore(saved, expectedPhotoId = 99L))
        val missingPhotoId = Bundle(saved).apply { remove(EditorStateStore.KEY_PHOTO_ID) }
        assertNull(EditorStateStore.restore(missingPhotoId, expectedPhotoId = 7L))
        val sentinelPhotoId = Bundle(saved).apply {
            putLong(EditorStateStore.KEY_PHOTO_ID, -1L)
        }
        assertNull(EditorStateStore.restore(sentinelPhotoId, expectedPhotoId = 7L))
        val negativePhotoId = Bundle(saved).apply {
            putLong(EditorStateStore.KEY_PHOTO_ID, -2L)
        }
        assertNull(EditorStateStore.restore(negativePhotoId, expectedPhotoId = 7L))
        val otherPhotoId = Bundle(saved).apply { putLong(EditorStateStore.KEY_PHOTO_ID, 8L) }
        assertNull(EditorStateStore.restore(otherPhotoId, expectedPhotoId = 7L))
        assertEquals(validState, EditorStateStore.restore(saved, expectedPhotoId = 7L))

        val oldVersion = Bundle(saved).apply {
            putInt(EditorStateStore.KEY_VERSION, EditorStateStore.STATE_VERSION + 1)
        }
        assertNull(EditorStateStore.restore(oldVersion))

        val malformedVersion = Bundle(saved).apply {
            putString(EditorStateStore.KEY_VERSION, "not-an-int")
        }
        assertNull(EditorStateStore.restore(malformedVersion))

        val invalidGroup = Bundle(saved).apply {
            putString(EditorStateStore.KEY_GROUP, "NO_SUCH_GROUP")
        }
        assertNull(EditorStateStore.restore(invalidGroup))

        val mismatchedTool = Bundle(saved).apply {
            putString(EditorStateStore.KEY_TOOL, EditorTool.LIQUIFY.name)
        }
        assertNull(EditorStateStore.restore(mismatchedTool))

        // Invalid scroll/sub-selection entries are dropped while valid ones still restore.
        val partlyInvalid = Bundle(saved)
        partlyInvalid.putStringArray(
            EditorStateStore.KEY_SCROLL_KEYS,
            arrayOf("COLOR:HSL", "COLOR:BOGUS")
        )
        partlyInvalid.putIntArray(EditorStateStore.KEY_SCROLL_VALUES, intArrayOf(-10, 20))
        val invalidSub = Bundle().apply {
            putInt("hsl_band_index", 99)
            putString("curve_channel", "BOGUS")
            putString("liquify_mode", LiquifyBrushMode.RESTORE.name)
            putString("inpaint_quality_mode", InpaintQualityMode.FAST.name)
            putString("cloud_mode", "NO_SUCH_MODE")
            putString("preset_action_row", "")
        }
        val subContainer = Bundle().apply {
            putBundle("COLOR:HSL", invalidSub)
            putBundle("COLOR:BOGUS", Bundle())
        }
        partlyInvalid.putBundle(EditorStateStore.KEY_SUB_SELECTIONS, subContainer)
        val sanitized = EditorStateStore.restore(partlyInvalid)
        assertNotNull(sanitized)
        assertTrue(sanitized!!.scrollPositions.isEmpty())
        val sub = sanitized.panelSubSelections[validKey]
        assertNotNull(sub)
        assertNull(sub!!.hslBandIndex)
        assertNull(sub.curveChannel)
        assertNull(sub.cloudMode)
        assertNull(sub.presetActionRow)
        assertEquals(LiquifyBrushMode.RESTORE.name, sub.liquifyMode)
        assertEquals(InpaintQualityMode.FAST.name, sub.inpaintQualityMode)

        // Safe save clears stale editor keys while preserving unrelated entries.
        val stale = Bundle().apply {
            putString("unrelated", "keep")
            putString(EditorStateStore.KEY_GROUP, "STALE")
            putInt(EditorStateStore.KEY_VERSION, 999)
            putString("editor.state.stale_marker", "old")
        }
        EditorStateStore.save(stale, validState)
        assertEquals("keep", stale.getString("unrelated"))
        assertEquals(validState, EditorStateStore.restore(stale, expectedPhotoId = 7L))
        assertEquals("old", stale.getString("editor.state.stale_marker"))
        EditorStateStore.clear(stale)
        assertEquals(setOf("unrelated", "editor.state.stale_marker"), stale.keySet())

        val session = createSession(initialGraph = EditGraph(), cloudAvailable = false)
        assertEquals(EditorGroup.TONE, session.controller.selectedGroup)
        assertEquals(EditorTool.EXPOSURE, session.controller.selectedTool)
        assertFalse(session.controller.isDrawerExpanded)
        assertFalse(
            session.controller.restoreNavigationState(
                EditorSavedNavigationState(
                    photoId = 7L,
                    group = EditorGroup.COLOR,
                    tool = EditorTool.LIQUIFY,
                    drawerExpanded = true,
                    scrollPositions = emptyMap(),
                    panelSubSelections = emptyMap()
                )
            )
        )
        assertEquals(EditorGroup.TONE, session.controller.selectedGroup)
        assertEquals(EditorTool.EXPOSURE, session.controller.selectedTool)
        assertFalse(session.controller.isDrawerExpanded)

        assertTrue(
            session.controller.restoreNavigationState(
                EditorSavedNavigationState(
                    photoId = 7L,
                    group = EditorGroup.AI,
                    tool = EditorTool.AI_CLOUD,
                    drawerExpanded = true,
                    scrollPositions = emptyMap(),
                    panelSubSelections = emptyMap()
                )
            )
        )
        assertEquals(EditorGroup.AI, session.controller.selectedGroup)
        assertEquals(EditorTool.AI_SUBJECT, session.controller.selectedTool)
        assertEquals(EditorTool.AI_SUBJECT, session.panel.currentTool)
    }

    @Test
    fun shouldPreserveNavigationAndClearRestoreMarkerAcrossConfigAndSingleWindowChanges() {
        val session = createSession(initialGraph = EditGraph())
        session.controller.setDrawerExpanded(true)
        session.controller.selectCategory(EditorGroup.AI)
        session.controller.selectTool(EditorTool.AI_SUBJECT)
        layout(session, 800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(session, 800f, 360f)
        val maxScroll = session.binding.drawerContent.height - session.binding.drawerScroll.height
        assertTrue(maxScroll > 20)
        val scrollTarget = maxScroll / 2
        session.binding.drawerScroll.scrollTo(0, scrollTarget)
        ShadowLooper.idleMainLooper()
        assertEquals(scrollTarget, session.binding.drawerScroll.scrollY)

        session.controller.selectCategory(EditorGroup.COLOR)
        session.controller.selectTool(EditorTool.HSL)
        layout(session, 800f, 360f)
        session.binding.colorPanels.hslPanelView.selectBand(5)
        session.controller.selectTool(EditorTool.AI_SUBJECT)
        layout(session, 800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(session, 800f, 360f)
        assertEquals(scrollTarget, session.binding.drawerScroll.scrollY)
        assertEquals(scrollTarget, session.controller.rememberedScrollY(EditorGroup.AI, EditorTool.AI_SUBJECT))
        assertEquals(
            5,
            session.panel.subSelections.get(EditorPanelKey(EditorGroup.COLOR, EditorTool.HSL))
                .hslBandIndex
        )
        assertEquals(0, session.workspaceHost.restoredCallbacks.size)

        // Declared configuration/window changes reuse the same instance and restore nothing.
        session.controller.updateWindowMetrics(500f, 260f)
        session.controller.onConfigurationChanged()
        assertEquals(EditorGroup.AI, session.controller.selectedGroup)
        assertEquals(EditorTool.AI_SUBJECT, session.controller.selectedTool)
        assertTrue(session.controller.isDrawerExpanded)
        assertEquals(EditorGroup.AI, session.panel.currentGroup)
        assertEquals(EditorTool.AI_SUBJECT, session.panel.currentTool)
        assertEquals(
            5,
            session.panel.subSelections.get(EditorPanelKey(EditorGroup.COLOR, EditorTool.HSL))
                .hslBandIndex
        )
        assertEquals(scrollTarget, session.controller.rememberedScrollY(EditorGroup.AI, EditorTool.AI_SUBJECT))

        session.controller.updateWindowMetrics(800f, 360f)
        session.controller.onConfigurationChanged()
        layout(session, 800f, 360f)
        ShadowLooper.idleMainLooper()
        layout(session, 800f, 360f)
        assertEquals(EditorGroup.AI, session.controller.selectedGroup)
        assertEquals(EditorTool.AI_SUBJECT, session.controller.selectedTool)
        assertEquals(scrollTarget, session.binding.drawerScroll.scrollY)
        assertEquals(0, session.workspaceHost.restoredCallbacks.size)

        // Releasing the workspace clears the pending restore marker and rejects later restores.
        val pending = session.controller.restoreNavigationState(
            EditorSavedNavigationState(
                photoId = 1L,
                group = EditorGroup.AI,
                tool = EditorTool.AI_SUBJECT,
                drawerExpanded = true,
                scrollPositions = mapOf(
                    EditorPanelKey(EditorGroup.AI, EditorTool.AI_SUBJECT) to 111
                ),
                panelSubSelections = emptyMap()
            )
        )
        assertTrue(pending)
        assertEquals(111, session.controller.pendingScrollTarget)
        session.controller.release()
        assertNull(session.controller.pendingScrollTarget)
        assertFalse(
            session.controller.restoreNavigationState(
                EditorSavedNavigationState(
                    photoId = 1L,
                    group = EditorGroup.COLOR,
                    tool = EditorTool.HSL,
                    drawerExpanded = true,
                    scrollPositions = emptyMap(),
                    panelSubSelections = emptyMap()
                )
            )
        )
    }

    private fun customSkyAsset(): SkyCustomAsset = SkyCustomAsset(
        sha256 = "c".repeat(64),
        relativePath = "skies/sky_${"c".repeat(64)}.jpg",
        width = 64,
        height = 48,
        byteSize = 512L
    )

    private fun createSession(
        initialGraph: EditGraph,
        presets: List<UserPresetRecord> = emptyList(),
        skyAssets: List<SkyCustomAsset> = emptyList(),
        cloudAvailable: Boolean = true,
        selectDefaultGroup: Boolean = true
    ): Session {
        val application: Application = RuntimeEnvironment.getApplication()
        val context = ContextThemeWrapper(
            application,
            androidx.appcompat.R.style.Theme_AppCompat_NoActionBar
        )
        val binding = ActivityEditorBinding.inflate(LayoutInflater.from(context))
        val editLock = EditorEditLock()
        val undo = EditorUndoController().apply {
            editGuard = { editLock.allowsEdits() }
            resetTo(initialGraph)
        }
        val store = FakePresetStore(presets)
        EditorHostRegistry.editStore = store
        val ime = FakeImeController()
        val presenter = RecordingModalPresenter()
        val panelHost = FakePanelHost(undo).apply {
            this.cloudAvailable = cloudAvailable
            this.skyAssets = skyAssets.toMutableList()
        }
        var controllerRef: EditorWorkspaceController? = null
        val panel = EditorPanelController(
            context = context,
            binding = binding,
            undoController = undo,
            host = panelHost,
            lutStore = CubeLutStore(File(application.filesDir, "recreation-luts-${nanoTime()}")),
            owner = TestLifecycleOwner(),
            feedback = NoOpFeedback,
            modalRequester = { request -> controllerRef?.requestModal(request) ?: false },
            editLock = editLock
        )
        val workspaceHost = ConnectedWorkspaceHost(panel)
        val controller = EditorWorkspaceController(
            binding = binding,
            host = workspaceHost,
            imeController = ime,
            modalPresenter = presenter,
            editLock = editLock
        )
        controllerRef = controller
        panelHost.onToolChanged = { tool ->
            controller.syncPanelSelection(panel.currentGroup, tool)
        }
        panelHost.onModifiedStates = { states ->
            controller.updateCategoryModifiedStates(states)
        }
        panelHost.cloudModeRestoredHandler = { mode ->
            panelHost.restoredCloudModes += mode
        }
        panel.onControlsRefreshed = { controller.refreshEditLockViews() }
        installFakeCloudListener(binding)
        controller.bind()
        if (selectDefaultGroup) panel.selectGroup(EditorGroup.TONE)
        ShadowLooper.idleMainLooper()
        return Session(
            binding = binding,
            undo = undo,
            panel = panel,
            panelHost = panelHost,
            workspaceHost = workspaceHost,
            controller = controller,
            presenter = presenter
        )
    }

    private fun installFakeCloudListener(binding: ActivityEditorBinding) {
        var state = CloudPanelState(
            mode = CloudEditMode.WHOLE_IMAGE,
            prompt = "",
            hasLayer = false,
            opacity = 100,
            featherPx = 16,
            supportsMask = false,
            softMaskWarning = false
        )
        binding.cloudPanelView.bindListener(object : CloudPanelListener {
            override fun onCloudModeSelected(mode: CloudEditMode) {
                state = state.copy(mode = mode)
                binding.cloudPanelView.renderCloudPanel(state)
            }

            override fun onCloudPromptChanged(text: String) {
                state = state.copy(prompt = text)
            }

            override fun onCloudGenerateClicked() = Unit

            override fun onCloudOpacityChanged(opacity: Int) = Unit

            override fun onCloudOpacityCommitted(opacity: Int) = Unit

            override fun onCloudFeatherChanged(featherPx: Int) =
                Unit

            override fun onCloudRemoveLayerClicked() = Unit
        })
    }

    private fun layout(session: Session, widthDp: Float, heightDp: Float) {
        session.controller.updateWindowMetrics(widthDp, heightDp)
        ShadowLooper.idleMainLooper()
        relayoutDrawer(session)
        ShadowLooper.idleMainLooper()
    }

    private fun relayoutDrawer(session: Session) {
        val binding = session.binding
        val density = binding.root.resources.displayMetrics.density
        val drawerWidthDp = session.controller.currentLayout?.drawerWidth ?: 0f
        val drawerHeightDp = session.controller.currentLayout?.drawerRect?.height ?: 0f
        if (drawerWidthDp > 0f && drawerHeightDp > 0f) {
            val widthPx = Math.round(drawerWidthDp * density)
            val heightPx = Math.round(drawerHeightDp * density)
            binding.bottomPanel.measure(
                MeasureSpec.makeMeasureSpec(widthPx, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(heightPx, MeasureSpec.EXACTLY)
            )
            binding.bottomPanel.layout(0, 0, widthPx, heightPx)
        }
        val railWidthDp = session.controller.currentLayout?.railWidth ?: 0f
        val workspaceHeightDp = session.controller.currentLayout?.workspaceRect?.height ?: 0f
        if (railWidthDp > 0f && workspaceHeightDp > 0f) {
            val widthPx = Math.round(railWidthDp * density)
            val heightPx = Math.round(workspaceHeightDp * density)
            binding.categoryRail.measure(
                MeasureSpec.makeMeasureSpec(widthPx, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(heightPx, MeasureSpec.EXACTLY)
            )
            binding.categoryRail.layout(0, 0, widthPx, heightPx)
        }
    }

    private fun findText(root: View, stringRes: Int): TextView? =
        findText(root, root.context.getString(stringRes))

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

    private fun findChipByTag(container: ViewGroup, tag: String): TextView? {
        for (index in 0 until container.childCount) {
            val child = container.getChildAt(index)
            if (child is TextView && child.tag == tag) return child
        }
        return null
    }

    private fun assertNoTransientKeys(bundle: Bundle) {
        val keys = collectKeys(bundle)
        val forbidden = listOf(
            "prompt",
            "draft",
            "export",
            "modal",
            "compare",
            "feedback",
            "gesture",
            "undo",
            "graph",
            "viewHierarchy"
        )
        forbidden.forEach { fragment ->
            assertFalse(
                "Saved editor state must not contain transient key fragment '$fragment': $keys",
                keys.any { it.contains(fragment, ignoreCase = true) }
            )
        }
    }

    private fun collectKeys(bundle: Bundle): Set<String> {
        val result = mutableSetOf<String>()
        bundle.keySet().forEach { key ->
            result += key
            val nested = runCatching { bundle.getBundle(key) }.getOrNull()
            if (nested != null) result += collectKeys(nested)
        }
        return result
    }

    private fun nanoTime(): Long = System.nanoTime()

    private data class Session(
        val binding: ActivityEditorBinding,
        val undo: EditorUndoController,
        val panel: EditorPanelController,
        val panelHost: FakePanelHost,
        val workspaceHost: ConnectedWorkspaceHost,
        val controller: EditorWorkspaceController,
        val presenter: RecordingModalPresenter
    )

    private object NoOpFeedback : cn.devcxl.photosync.editor.ui.EditorFeedback {
        override fun show(messageRes: Int) = Unit
        override fun show(message: CharSequence) = Unit
    }

    private class FakeImeController : EditorImeController {
        override fun isImeVisible(): Boolean = false
        override fun hideIme() = Unit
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
        val restoredCallbacks = mutableListOf<Pair<EditorGroup, EditorTool>>()

        override fun applyWorkspaceLayout(layout: EditorWorkspaceLayout) = Unit

        override fun onCategorySelected(group: EditorGroup, tool: EditorTool) {
            panel.selectGroup(group)
            if (tool != EditorTool.NONE && panel.currentTool != tool) panel.selectTool(tool)
        }

        override fun onNavigationStateRestored(group: EditorGroup, tool: EditorTool) {
            restoredCallbacks += group to tool
            panel.restoreSelection(group, tool)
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

    private class RecordingModalPresenter : EditorModalPresenter {
        val requests = mutableListOf<EditorModalRequest>()
        private var dismissCallback: (() -> Unit)? = null

        override fun show(request: EditorModalRequest, onDismissed: () -> Unit): EditorModalHandle {
            requests += request
            dismissCallback = onDismissed
            return object : EditorModalHandle {
                override fun dismiss() {
                    onDismissed()
                }
            }
        }
    }

    private class FakePresetStore(initial: List<UserPresetRecord>) : EditStore {
        private val presetsFlow = MutableStateFlow(initial)
        private val liveFlow = MutableStateFlow<String?>(null)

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
            presetsFlow.value = presetsFlow.value.map { preset ->
                if (preset.id == id && !preset.isBuiltin) preset.copy(name = newName) else preset
            }
        }

        override suspend fun deletePreset(id: String) {
            val target = presetsFlow.value.firstOrNull { it.id == id } ?: return
            if (target.isBuiltin) return
            presetsFlow.value = presetsFlow.value.filterNot { it.id == id }
            if (liveFlow.value == id) liveFlow.value = null
        }

        override fun getLiveTetherPresetId(): String? = liveFlow.value

        override fun setLiveTetherPresetId(presetId: String?) {
            liveFlow.value = presetId
        }

        override fun observeLiveTetherPresetId(): Flow<String?> = liveFlow
    }

    private class FakePanelHost(
        private val undo: EditorUndoController
    ) : EditorPanelController.Host {
        var cloudAvailable = true
        var skyAssets: MutableList<SkyCustomAsset> = mutableListOf()
        var lastLiquifySettings = LiquifyBrushSettings()
        val restoredCloudModes = mutableListOf<CloudEditMode>()
        var onToolChanged: (EditorTool) -> Unit = {}
        var onModifiedStates: (Map<EditorGroup, Boolean>) -> Unit = {}
        var cloudModeRestoredHandler: (CloudEditMode) -> Unit = {}

        override fun onEditorToolChanged(tool: EditorTool) = onToolChanged(tool)

        override fun onGraphEdited(graph: EditGraph, parameterKey: EditParameterKey) = Unit

        override fun onGraphCommitted(graph: EditGraph, parameterKey: EditParameterKey) = Unit

        override fun onResetAllRequested(): Boolean {
            undo.resetTo(EditGraph())
            return true
        }

        override fun previewAspect(): Float = 16f / 9f

        override fun onLiquifySettingsChanged(settings: LiquifyBrushSettings) {
            lastLiquifySettings = settings
        }

        override fun onLiquifyResetRequested() = Unit

        override fun onLutImportRequested() = Unit

        override fun onSubjectModeRequested(mode: SubjectBackgroundMode) = Unit

        override fun onSubjectColorRequested(argb: Int) = Unit

        override fun isCloudToolAvailable(): Boolean = cloudAvailable

        override fun onSkySelected(sky: SkyOps) = Unit

        override fun onSkyAdjusted(sky: SkyOps) = Unit

        override fun onSkyAdjustmentStopped() = Unit

        override fun onSkyImportRequested() = Unit

        override fun onSkyDeleteRequested(sha256: String) = Unit

        override fun skyCustomAssets(): List<SkyCustomAsset> = skyAssets

        override fun skyHasSky(): Boolean = true

        override fun isLinearRawSource(): Boolean = true

        override fun effectiveRawDenoiseIso(): Float? = 800f

        override fun isRawDenoiseModelInstalled(): Boolean = true

        override fun requestRawDenoiseModel(onReady: () -> Unit) = onReady()

        override fun defaultRawDenoiseStrength(): Int = 70

        override fun onModifiedStatesChanged(states: Map<EditorGroup, Boolean>) =
            onModifiedStates(states)

        override fun onCloudModeRestored(mode: CloudEditMode) =
            cloudModeRestoredHandler.invoke(mode)
    }
}
