package cn.devcxl.photosync.editor.ui.workspace

import java.io.InputStream

import android.view.LayoutInflater
import android.view.View
import android.widget.TextView

import androidx.appcompat.view.ContextThemeWrapper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.domain.BaseLook
import cn.devcxl.photosync.editor.ui.EditorTestWindow
import cn.devcxl.photosync.editor.ui.EditorCloudHostBridge
import cn.devcxl.photosync.editor.ui.gesture.EditorGroup
import cn.devcxl.photosync.editor.ui.gesture.EditorTool
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.ui.panels.SubjectPanelBinder
import cn.devcxl.photosync.editor.vision.AiModelCatalog

/**
 * Seam under test: [EditorModalFocusAnchors] + [EditorWorkspaceController] + cloud bridge / subject
 * panel anchor wiring. Verifies focus returns to real visible anchors after modal close instead of
 * a hidden cloud generate button or a missing touch-mode focus target, and degrades safely when
 * no visible anchor exists.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class EditorModalFocusAnchorTest {

    private lateinit var binding: ActivityEditorBinding
    private lateinit var context: ContextThemeWrapper
    private lateinit var presenter: TestModalPresenter
    private lateinit var controller: EditorWorkspaceController
    private lateinit var window: EditorTestWindow

    private val density: Float
        get() = binding.root.resources.displayMetrics.density

    @Before
    fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        context = ContextThemeWrapper(
            application,
            androidx.appcompat.R.style.Theme_AppCompat_NoActionBar
        )
        binding = ActivityEditorBinding.inflate(LayoutInflater.from(context))
        window = EditorTestWindow()
        window.attach(binding.root)
        presenter = TestModalPresenter()
        controller = EditorWorkspaceController(
            binding = binding,
            host = EmptyHost(),
            imeController = object : EditorImeController {
                override fun isImeVisible(): Boolean = false
                override fun hideIme() = Unit
            },
            modalPresenter = presenter
        )
    }

    @After
    fun tearDown() {
        window.close()
    }

    @Test
    fun shouldFallbackToVisibleRailAnchor_whenCloudGenerateButtonIsGone() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        controller.selectCategory(EditorGroup.GEOMETRY)
        layoutRoot(800f, 360f)
        binding.cloudPanelView.visibility = View.GONE
        val hiddenGenerate = binding.cloudPanelView.findViewById<View>(R.id.cloudGenerateButton)
        assertFalse(EditorModalFocusAnchors.isEffectivelyVisible(hiddenGenerate))

        val bridge = cloudBridge(
            modalTrigger = { hiddenGenerate },
            geometryTrigger = { null }
        )
        assertTrue(
            bridge.requestGeometryConflictDialog(
                onRemoveLayer = {},
                onCancel = {}
            )
        )

        assertTrue(controller.isModalActive)
        assertEquals(EditorModalKind.CLOUD_GEOMETRY_CONFLICT, controller.activeModalKind)
        assertNotNull(presenter.latestRequest)
        val expectedAnchor = binding.railGeometry
        assertTrue(EditorModalFocusAnchors.isUsableFocusAnchor(expectedAnchor))
        assertNotSame(hiddenGenerate, expectedAnchor)

        presenter.completeLatest()
        ShadowLooper.idleMainLooper()

        assertFalse(controller.isModalActive)
        assertSame(expectedAnchor, binding.root.findFocus())
        assertFalse(hiddenGenerate.isFocused)
        assertTrue(EditorModalFocusAnchors.isEffectivelyVisible(binding.root.findFocus()))
    }

    @Test
    fun shouldFocusActualVisibleGeometryControl_whenBridgePassesItsAnchor() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        controller.setDrawerExpanded(true)
        binding.rotateFlipPanel.rotateFlipPanelRoot.visibility = View.VISIBLE
        layoutRoot(800f, 360f)
        val rotate = binding.rotateFlipPanel.btnRotateCw
        assertTrue(EditorModalFocusAnchors.isUsableFocusAnchor(rotate))

        val bridge = cloudBridge(
            modalTrigger = { binding.cloudPanelView.findViewById(R.id.cloudGenerateButton) },
            geometryTrigger = { rotate }
        )
        assertTrue(
            bridge.requestGeometryConflictDialog(
                onRemoveLayer = {},
                onCancel = {}
            )
        )
        val request = presenter.latestRequest as EditorModalRequest.CloudGeometryConflict
        assertSame(rotate, request.trigger)

        presenter.completeLatest()
        ShadowLooper.idleMainLooper()

        assertFalse(controller.isModalActive)
        assertSame(rotate, binding.root.findFocus())
    }

    @Test
    fun shouldFocusClickedSubjectChipAndSwatch_whenSubjectInstallPromptCloses() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        controller.setDrawerExpanded(true)
        layoutRoot(800f, 360f)
        val anchors = mutableListOf<View?>()
        val binder = SubjectPanelBinder(
            binding = binding,
            host = object : SubjectPanelBinder.Host {
                override fun onSubjectModeRequested(
                    mode: cn.devcxl.photosync.editor.domain.SubjectBackgroundMode,
                    anchor: View?
                ) {
                    requestSubjectInstall(anchor, anchors)
                }

                override fun onSubjectColorRequested(argb: Int, anchor: View?) {
                    requestSubjectInstall(anchor, anchors)
                }
            }
        )
        binder.setVisible(true)
        layoutRoot(800f, 360f)
        val chip = binding.subjectPanel.root
            .findViewById<android.view.ViewGroup>(R.id.subjectModeRow)
            .getChildAt(1)
        val swatch = binding.subjectPanel.root
            .findViewById<android.view.ViewGroup>(R.id.subjectSwatchRow)
            .getChildAt(0)
        assertNotNull(chip)
        assertNotNull(swatch)

        assertTrue(chip.performClick())
        assertTrue(controller.isModalActive)
        assertEquals(EditorModalKind.AI_MODEL_INSTALL, controller.activeModalKind)
        assertSame(chip, anchors.last())
        presenter.completeLatest()
        ShadowLooper.idleMainLooper()
        assertSame(chip, binding.root.findFocus())

        assertTrue(swatch.performClick())
        assertTrue(controller.isModalActive)
        assertSame(swatch, anchors.last())
        presenter.completeLatest()
        ShadowLooper.idleMainLooper()
        assertSame(swatch, binding.root.findFocus())
        assertTrue(EditorModalFocusAnchors.isEffectivelyVisible(binding.root.findFocus()))
    }

    @Test
    fun shouldOpenWithoutFocusRestore_whenNoVisibleAnchorExists() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        layoutRoot(800f, 360f)
        binding.categoryRail.visibility = View.GONE
        binding.bottomPanel.visibility = View.GONE
        binding.editorTopBar.visibility = View.GONE
        binding.cloudPanelView.visibility = View.GONE
        val hiddenGenerate = binding.cloudPanelView.findViewById<View>(R.id.cloudGenerateButton)
        assertNull(EditorModalFocusAnchors.preferred(binding))

        assertTrue(
            controller.requestModal(
                EditorModalRequest.CloudConsent(onAccept = {}),
                trigger = hiddenGenerate
            )
        )
        assertTrue(controller.isModalActive)

        presenter.completeLatest()
        ShadowLooper.idleMainLooper()

        assertFalse(controller.isModalActive)
        assertFalse(controller.isFocusRestorePending)
        assertFalse(hiddenGenerate.isFocused)
    }

    @Test
    fun shouldFallbackToCurrentFocus_whenSelectedRailIsDisabled() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        controller.selectCategory(EditorGroup.GEOMETRY)
        layoutRoot(800f, 360f)
        val selectedRail = binding.railGeometry
        val unselectedRail = binding.railTone
        assertTrue(selectedRail.isSelected)
        assertFalse(unselectedRail.isSelected)
        assertTrue(EditorModalFocusAnchors.isUsableFocusAnchor(selectedRail))
        assertTrue(EditorModalFocusAnchors.isUsableFocusAnchor(unselectedRail))

        selectedRail.isEnabled = false
        assertFalse(EditorModalFocusAnchors.isUsableFocusAnchor(selectedRail))
        val currentFocus = binding.btnDone
        currentFocus.isFocusableInTouchMode = true
        assertTrue(currentFocus.requestFocus())
        assertSame(currentFocus, binding.root.findFocus())

        val preferred = EditorModalFocusAnchors.preferred(binding)
        assertSame(currentFocus, preferred)
        assertNotSame(unselectedRail, preferred)
        assertTrue(EditorModalFocusAnchors.focusAnchor(binding, null))
        assertSame(currentFocus, binding.root.findFocus())
        assertFalse(unselectedRail.isSelected)
    }

    @Test
    fun shouldFallbackToOtherVisibleAnchorNotUnselectedRail_whenSelectedRailIsHidden() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        controller.selectCategory(EditorGroup.GEOMETRY)
        layoutRoot(800f, 360f)
        val selectedRail = binding.railGeometry
        val unselectedRail = binding.railTone
        selectedRail.visibility = View.GONE
        layoutRoot(800f, 360f)
        assertFalse(EditorModalFocusAnchors.isUsableFocusAnchor(selectedRail))
        assertTrue(EditorModalFocusAnchors.isUsableFocusAnchor(unselectedRail))
        assertFalse(unselectedRail.isSelected)

        val resolved = EditorModalFocusAnchors.resolve(binding)
        assertNotNull(resolved)
        assertNotSame(unselectedRail, resolved)

        assertTrue(controller.requestModal(EditorModalRequest.CloudConsent(onAccept = {})))
        presenter.completeLatest()
        ShadowLooper.idleMainLooper()

        assertFalse(controller.isModalActive)
        val focused = binding.root.findFocus()
        assertNotNull(focused)
        assertTrue(EditorModalFocusAnchors.isUsableFocusAnchor(focused))
        assertNotSame(unselectedRail, focused)
        assertFalse(unselectedRail.isSelected)
    }

    @Test
    fun shouldRejectDetachedHiddenDisabledNonFocusableAndZeroSizeAnchors() {
        layoutRoot(800f, 360f)
        val probe = TextView(context).apply {
            text = "probe"
            isFocusable = true
        }
        binding.root.addView(
            probe,
            android.widget.FrameLayout.LayoutParams(
                Math.round(120f * density),
                Math.round(48f * density)
            )
        )
        layoutRoot(800f, 360f)

        assertTrue(probe.isAttachedToWindow)
        assertTrue(EditorModalFocusAnchors.isUsableFocusAnchor(probe))

        probe.visibility = View.INVISIBLE
        assertFalse(EditorModalFocusAnchors.isUsableFocusAnchor(probe))
        probe.visibility = View.GONE
        assertFalse(EditorModalFocusAnchors.isUsableFocusAnchor(probe))
        probe.visibility = View.VISIBLE

        probe.isEnabled = false
        assertFalse(EditorModalFocusAnchors.isUsableFocusAnchor(probe))
        probe.isEnabled = true

        probe.isFocusable = false
        probe.isFocusableInTouchMode = false
        assertFalse(EditorModalFocusAnchors.isUsableFocusAnchor(probe))
        probe.isFocusable = true

        probe.layoutParams.width = 0
        probe.layoutParams.height = 0
        layoutRoot(800f, 360f)
        assertEquals(0, probe.width)
        assertEquals(0, probe.height)
        assertFalse(EditorModalFocusAnchors.isUsableFocusAnchor(probe))

        binding.root.removeView(probe)
        assertFalse(probe.isAttachedToWindow)
        assertFalse(EditorModalFocusAnchors.isUsableFocusAnchor(probe))
    }

    @Test
    fun shouldResolveDetachedExplicitTriggerToVisiblePreferredAnchor() {
        controller.bind()
        controller.updateWindowMetrics(800f, 360f)
        layoutRoot(800f, 360f)
        val expectedAnchor = binding.railTone
        assertTrue(EditorModalFocusAnchors.isUsableFocusAnchor(expectedAnchor))
        assertTrue(expectedAnchor.requestFocus())
        val detachedTrigger = TextView(context).apply {
            isFocusable = true
            visibility = View.VISIBLE
            measure(
                View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(48, View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 120, 48)
        }
        assertFalse(detachedTrigger.isAttachedToWindow)
        assertTrue(detachedTrigger.width > 0 && detachedTrigger.height > 0)
        assertFalse(EditorModalFocusAnchors.isUsableFocusAnchor(detachedTrigger))
        assertFalse(EditorModalFocusAnchors.isEffectivelyVisible(detachedTrigger))

        assertTrue(
            controller.requestModal(
                EditorModalRequest.CloudConsent(onAccept = {}),
                trigger = detachedTrigger
            )
        )
        presenter.completeLatest()
        ShadowLooper.idleMainLooper()

        assertFalse(controller.isModalActive)
        assertSame(expectedAnchor, binding.root.findFocus())
        assertNotSame(detachedTrigger, binding.root.findFocus())

        // The arbiter must retain the controller-resolved anchor, not the raw detached trigger.
        val heldGeometryAnchor = binding.railGeometry
        controller.selectCategory(EditorGroup.GEOMETRY)
        layoutRoot(800f, 360f)
        assertTrue(EditorModalFocusAnchors.isUsableFocusAnchor(heldGeometryAnchor))
        val hiddenTrigger = binding.cloudPanelView.findViewById<View>(R.id.cloudGenerateButton)
        assertTrue(
            controller.requestModal(
                EditorModalRequest.CloudGeometryConflict(
                    onRemoveLayer = {},
                    onCancel = {},
                    trigger = hiddenTrigger
                )
            )
        )
        binding.railGeometry.isSelected = false
        binding.railColor.isSelected = true
        presenter.completeLatest()
        ShadowLooper.idleMainLooper()
        assertSame(heldGeometryAnchor, binding.root.findFocus())
    }

    @Test
    fun shouldNotUseAnchorsFromDetachedRoot_andOpenSafely() {
        val detachedBinding = ActivityEditorBinding.inflate(LayoutInflater.from(context))
        val detachedPresenter = TestModalPresenter()
        val detachedController = EditorWorkspaceController(
            binding = detachedBinding,
            host = EmptyHost(),
            imeController = object : EditorImeController {
                override fun isImeVisible(): Boolean = false
                override fun hideIme() = Unit
            },
            modalPresenter = detachedPresenter
        )
        detachedController.bind()
        detachedController.updateWindowMetrics(800f, 360f)
        val widthPx = Math.round(800f * density)
        val heightPx = Math.round(360f * density)
        detachedBinding.root.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
        )
        detachedBinding.root.layout(0, 0, widthPx, heightPx)

        assertFalse(detachedBinding.root.isAttachedToWindow)
        assertFalse(EditorModalFocusAnchors.isUsableFocusAnchor(detachedBinding.railTone))
        assertNull(EditorModalFocusAnchors.preferred(detachedBinding))
        assertTrue(
            detachedController.requestModal(
                EditorModalRequest.CloudConsent(onAccept = {}),
                trigger = detachedBinding.railTone
            )
        )
        assertTrue(detachedController.isModalActive)

        detachedPresenter.completeLatest()
        ShadowLooper.idleMainLooper()

        assertFalse(detachedController.isModalActive)
        assertFalse(detachedController.isFocusRestorePending)
        assertFalse(detachedBinding.railTone.isFocused)
    }

    private fun requestSubjectInstall(anchor: View?, anchors: MutableList<View?>) {
        anchors += anchor
        assertTrue(
            controller.requestModal(
                EditorModalRequest.AiModelInstall(
                    spec = AiModelCatalog.MODNET_PORTRAIT,
                    onDownload = {},
                    onImport = {},
                    trigger = anchor
                )
            )
        )
    }

    private fun cloudBridge(
        modalTrigger: () -> View?,
        geometryTrigger: () -> View?
    ): EditorCloudHostBridge = EditorCloudHostBridge(
        context = context,
        inferenceBar = dummyInferenceBar(),
        postPassAProvider = { null },
        paintedMaskProvider = { null },
        subjectMaskProvider = { null },
        onConsentAccepted = {},
        onGraphChanged = {},
        onCloudLayerPreview = {},
        modalRequester = { controller.requestModal(it) },
        modalTrigger = modalTrigger,
        geometryTrigger = geometryTrigger
    )

    private fun dummyInferenceBar(): AiInferenceBarController = AiInferenceBarController(
        host = object : AiInferenceBarController.Host {
            override fun setVisible(visible: Boolean) = Unit
            override fun setLabel(label: CharSequence) = Unit
            override fun setProgress(percent: Int) = Unit
        },
        onCancelRequested = {}
    )

    private fun layoutRoot(widthDp: Float, heightDp: Float) {
        val widthPx = Math.round(widthDp * density)
        val heightPx = Math.round(heightDp * density)
        val widthSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
        binding.root.measure(widthSpec, heightSpec)
        binding.root.layout(0, 0, widthPx, heightPx)
    }

    private class TestModalPresenter : EditorModalPresenter {
        var latestRequest: EditorModalRequest? = null
            private set
        private var latestDismiss: (() -> Unit)? = null

        override fun show(
            request: EditorModalRequest,
            onDismissed: () -> Unit
        ): EditorModalHandle {
            latestRequest = request
            latestDismiss = onDismissed
            return object : EditorModalHandle {
                override fun dismiss() = onDismissed()
            }
        }

        fun completeLatest() {
            latestDismiss?.invoke()
        }
    }

    private class EmptyHost : EditorWorkspaceHost {
        override fun applyWorkspaceLayout(layout: EditorWorkspaceLayout) = Unit
        override fun onCategorySelected(group: EditorGroup, tool: EditorTool) = Unit
        override fun onToolSelected(tool: EditorTool) = Unit
        override fun onDrawerExpandedChanged(expanded: Boolean) = Unit
        override fun onUndoRequested() = Unit
        override fun onRedoRequested() = Unit
        override fun onCompareChanged(comparing: Boolean) = Unit
        override fun onBaseLookSelected(baseLook: BaseLook) = Unit
        override fun onSaveAndFinishRequested() = Unit
        override fun onExportRequested() = Unit
        override fun launchModelImport(importer: (InputStream) -> Unit) = Unit
    }
}
