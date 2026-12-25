package cn.devcxl.photosync.editor.ui

import android.content.DialogInterface
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.EditText

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.ui.workspace.EditorImeController
import cn.devcxl.photosync.editor.ui.workspace.EditorModalKind
import cn.devcxl.photosync.editor.ui.workspace.EditorModalRequest
import cn.devcxl.photosync.editor.ui.workspace.EditorWorkspaceController
import cn.devcxl.photosync.editor.ui.workspace.EditorWorkspaceHost
import cn.devcxl.photosync.editor.ui.workspace.EditorWorkspaceLayout
import cn.devcxl.photosync.editor.ui.workspace.EditorWorkspaceInsets
import cn.devcxl.photosync.editor.vision.AiModelCatalog
import java.io.InputStream

/**
 * Seam under test: [AndroidEditorModalPresenter] with real AppCompat AlertDialogs in Robolectric.
 * Verifies the naming modal's single-line input, landscape IME adjustResize window policy,
 * centered window, compact visible layout, input retention across configuration changes, and
 * cancellation semantics of the approved modals without starting GL or AI engines.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class EditorModalPresenterTest {

    private lateinit var context: ContextThemeWrapper
    private lateinit var presenter: AndroidEditorModalPresenter

    private val density: Float
        get() = context.resources.displayMetrics.density

    @Before
    fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        context = ContextThemeWrapper(
            application,
            androidx.appcompat.R.style.Theme_AppCompat_NoActionBar
        )
        presenter = AndroidEditorModalPresenter(context)
    }

    @Test
    fun shouldShowSingleLineCenteredNameInputWithAdjustResizeVisibleAboveIme() {
        var dismissed = 0
        var confirmed: String? = null
        presenter.show(
            EditorModalRequest.PresetNameInput(
                titleRes = R.string.editor_preset_save_title,
                initialName = "Old Name",
                onConfirm = { confirmed = it }
            ),
            onDismissed = { dismissed++ }
        )

        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(dialog.isShowing)
        val input = checkNotNull(dialog.findViewById<EditText>(R.id.editorPresetNameInput))
        val confirm = checkNotNull(dialog.findViewById<View>(R.id.editorPresetNameConfirm))
        val cancel = checkNotNull(dialog.findViewById<View>(R.id.editorPresetNameCancel))
        val content = checkNotNull(dialog.findViewById<View>(R.id.editorPresetNameDialogRoot))
        assertEquals("Old Name", input.text.toString())
        assertEquals(1, input.maxLines)
        assertEquals(0, input.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE)
        assertEquals(View.VISIBLE, confirm.visibility)
        assertEquals(View.VISIBLE, cancel.visibility)

        val window = checkNotNull(dialog.window)
        val softInputMode = window.attributes.softInputMode
        assertEquals(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
            softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST
        )
        val gravity = window.attributes.gravity
        assertTrue("name dialog must be centered", Gravity.isVertical(gravity))
        assertTrue("name dialog must be centered", Gravity.isHorizontal(gravity))

        // Compact content must fit a short landscape window even with the IME visible.
        val widthPx = Math.round(320f * density)
        val availableHeightPx = Math.round(160f * density)
        content.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(availableHeightPx, View.MeasureSpec.AT_MOST)
        )
        content.layout(0, 0, content.measuredWidth, content.measuredHeight)
        assertTrue(
            "name input and buttons must fit in a short landscape IME window",
            content.measuredHeight <= availableHeightPx
        )
        assertTrue(confirm.top >= 0)
        assertTrue(confirm.bottom <= content.measuredHeight)
        assertTrue(cancel.bottom <= content.measuredHeight)
        assertTrue(input.bottom <= content.measuredHeight)

        input.setText("  Trimmed Name  ")
        confirm.performClick()
        ShadowLooper.idleMainLooper()
        assertEquals("Trimmed Name", confirmed)
        assertEquals(1, dismissed)
        assertFalse(dialog.isShowing)
    }

    @Test
    fun shouldNotConfirmOrCallCancelTwice_whenNameDialogIsCancelled() {
        var confirmed: String? = null
        var cancelled = 0
        var dismissed = 0
        val handle = presenter.show(
            EditorModalRequest.PresetNameInput(
                titleRes = R.string.editor_preset_rename_title,
                initialName = "Old",
                onConfirm = { confirmed = it },
                onCancel = { cancelled++ }
            ),
            onDismissed = { dismissed++ }
        )
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        checkNotNull(dialog.findViewById<View>(R.id.editorPresetNameCancel)).performClick()
        ShadowLooper.idleMainLooper()

        assertEquals(null, confirmed)
        assertEquals(1, cancelled)
        assertEquals(1, dismissed)
        assertFalse(dialog.isShowing)
        handle.dismiss()
        ShadowLooper.idleMainLooper()
        assertEquals(1, cancelled)
        assertEquals(1, dismissed)
    }

    @Test
    fun shouldCloseCloudConsentWithoutAccepting_whenCancelledOrDismissedAsBack() {
        var accepted = 0
        var dismissed = 0
        presenter.show(
            EditorModalRequest.CloudConsent(onAccept = { accepted++ }),
            onDismissed = { dismissed++ }
        )
        val first = ShadowDialog.getLatestDialog() as AlertDialog
        first.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(0, accepted)
        assertEquals(1, dismissed)
        assertFalse(first.isShowing)

        val handle = presenter.show(
            EditorModalRequest.CloudConsent(onAccept = { accepted++ }),
            onDismissed = { dismissed++ }
        )
        val second = ShadowDialog.getLatestDialog() as AlertDialog
        handle.dismiss()
        ShadowLooper.idleMainLooper()
        assertEquals(0, accepted)
        assertEquals(2, dismissed)
        assertFalse(second.isShowing)
    }

    @Test
    fun shouldConfirmOrCancelCloudAutoTetherConsentExactlyOnce() {
        var accepted = 0
        var cancelled = 0
        var dismissed = 0
        presenter.show(
            EditorModalRequest.CloudAutoTetherConsent(
                onAccept = { accepted++ },
                onCancel = { cancelled++ }
            ),
            onDismissed = { dismissed++ }
        )
        val first = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(
            context.getString(R.string.editor_cloud_auto_tether_title),
            (first.findViewById<android.widget.TextView>(androidx.appcompat.R.id.alertTitle))
                ?.text?.toString()
        )
        val message = first.findViewById<android.widget.TextView>(android.R.id.message)
            ?.text?.toString().orEmpty()
        assertTrue(message.contains("EXIF"))
        assertTrue(message.contains("2048"))
        first.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(1, accepted)
        assertEquals(0, cancelled)
        assertEquals(1, dismissed)
        assertFalse(first.isShowing)

        presenter.show(
            EditorModalRequest.CloudAutoTetherConsent(
                onAccept = { accepted++ },
                onCancel = { cancelled++ }
            ),
            onDismissed = { dismissed++ }
        )
        val second = ShadowDialog.getLatestDialog() as AlertDialog
        second.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(1, accepted)
        assertEquals(1, cancelled)
        assertEquals(2, dismissed)
        assertFalse(second.isShowing)

        val handle = presenter.show(
            EditorModalRequest.CloudAutoTetherConsent(
                onAccept = { accepted++ },
                onCancel = { cancelled++ }
            ),
            onDismissed = { dismissed++ }
        )
        val third = ShadowDialog.getLatestDialog() as AlertDialog
        handle.dismiss()
        ShadowLooper.idleMainLooper()
        assertEquals(1, accepted)
        assertEquals(2, cancelled)
        assertEquals(3, dismissed)
        assertFalse(third.isShowing)
    }

    @Test
    fun shouldKeepBothCloudGeometryConflictChoicesExplicit() {
        var removed = 0
        var cancelled = 0
        var dismissed = 0
        presenter.show(
            EditorModalRequest.CloudGeometryConflict(
                onRemoveLayer = { removed++ },
                onCancel = { cancelled++ }
            ),
            onDismissed = { dismissed++ }
        )
        val first = ShadowDialog.getLatestDialog() as AlertDialog
        first.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(1, removed)
        assertEquals(0, cancelled)
        assertEquals(1, dismissed)

        presenter.show(
            EditorModalRequest.CloudGeometryConflict(
                onRemoveLayer = { removed++ },
                onCancel = { cancelled++ }
            ),
            onDismissed = { dismissed++ }
        )
        val second = ShadowDialog.getLatestDialog() as AlertDialog
        second.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(1, removed)
        assertEquals(1, cancelled)
        assertEquals(2, dismissed)

        val handle = presenter.show(
            EditorModalRequest.CloudGeometryConflict(
                onRemoveLayer = { removed++ },
                onCancel = { cancelled++ }
            ),
            onDismissed = { dismissed++ }
        )
        val third = ShadowDialog.getLatestDialog() as AlertDialog
        handle.dismiss()
        ShadowLooper.idleMainLooper()
        assertEquals(1, removed)
        assertEquals(2, cancelled)
        assertEquals(3, dismissed)
        assertFalse(third.isShowing)
    }

    @Test
    fun shouldForwardAiModelInstallPromptActionsAndDismissal() {
        var downloaded = 0
        var imported = 0
        var dismissed = 0
        presenter.show(
            EditorModalRequest.AiModelInstall(
                spec = AiModelCatalog.MODNET_PORTRAIT,
                onDownload = { downloaded++ },
                onImport = { imported++ },
                onDismiss = {}
            ),
            onDismissed = { dismissed++ }
        )
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(1, downloaded)
        assertEquals(0, imported)
        assertEquals(1, dismissed)
        assertFalse(dialog.isShowing)
    }

    @Test
    fun shouldRetainNameDialogInputAndCenterAcrossConfigurationChanges() {
        val application = RuntimeEnvironment.getApplication()
        val binding = ActivityEditorBinding.inflate(LayoutInflater.from(context))
        val controller = EditorWorkspaceController(
            binding = binding,
            host = EmptyWorkspaceHost(),
            imeController = object : EditorImeController {
                override fun isImeVisible(): Boolean = false
                override fun hideIme() = Unit
            },
            modalPresenter = presenter
        )
        controller.bind()
        controller.updateWindowMetrics(800f, 360f, EditorWorkspaceInsets.None)
        var confirmed: String? = null
        assertTrue(
            controller.requestModal(
                EditorModalRequest.PresetNameInput(
                    titleRes = R.string.editor_preset_save_title,
                    initialName = "Draft",
                    onConfirm = { confirmed = it }
                )
            )
        )
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val input = checkNotNull(dialog.findViewById<EditText>(R.id.editorPresetNameInput))
        input.setText("Draft Edited")

        controller.onConfigurationChanged()
        controller.updateWindowMetrics(1024f, 640f, EditorWorkspaceInsets.None)
        assertEquals(EditorModalKind.PRESET_NAME_INPUT, controller.activeModalKind)
        assertSame(dialog, ShadowDialog.getLatestDialog())
        assertTrue(dialog.isShowing)
        assertEquals("Draft Edited", input.text.toString())
        val window = checkNotNull(dialog.window)
        assertTrue(Gravity.isVertical(window.attributes.gravity))
        assertTrue(Gravity.isHorizontal(window.attributes.gravity))
        assertEquals(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
            window.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST
        )

        checkNotNull(dialog.findViewById<View>(R.id.editorPresetNameConfirm)).performClick()
        ShadowLooper.idleMainLooper()
        assertEquals("Draft Edited", confirmed)
        assertFalse(controller.isModalActive)
        assertEquals(View.GONE, binding.editorModalScrim.visibility)
    }


    @Test
    fun shouldDismissActiveDialogSilentlyAndRemainIdempotent_whenPresenterReleased() {
        var accepted = 0
        var removed = 0
        var cancelled = 0
        var confirmed = 0
        var downloaded = 0
        var imported = 0
        var dismissed = 0
        val requests = listOf<() -> EditorModalRequest>(
            { EditorModalRequest.CloudConsent(onAccept = { accepted++ }) },
            {
                EditorModalRequest.CloudGeometryConflict(
                    onRemoveLayer = { removed++ },
                    onCancel = { cancelled++ }
                )
            },
            {
                EditorModalRequest.PresetNameInput(
                    titleRes = R.string.editor_preset_save_title,
                    initialName = null,
                    onConfirm = { confirmed++ },
                    onCancel = { cancelled++ }
                )
            },
            {
                EditorModalRequest.AiModelInstall(
                    spec = AiModelCatalog.MODNET_PORTRAIT,
                    onDownload = { downloaded++ },
                    onImport = { imported++ },
                    onDismiss = {}
                )
            },
            {
                EditorModalRequest.CloudAutoTetherConsent(
                    onAccept = { accepted++ },
                    onCancel = { cancelled++ }
                )
            }
        )

        requests.forEach { createRequest ->
            val presenter = AndroidEditorModalPresenter(context)
            presenter.show(createRequest()) { dismissed++ }
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            assertTrue(dialog.isShowing)

            presenter.release()
            presenter.release()
            ShadowLooper.idleMainLooper()

            assertFalse("released dialog window must be dismissed", dialog.isShowing)
        }

        assertEquals(0, accepted)
        assertEquals(0, removed)
        assertEquals(0, cancelled)
        assertEquals(0, confirmed)
        assertEquals(0, downloaded)
        assertEquals(0, imported)
        assertEquals(0, dismissed)
    }

    @Test
    fun shouldDismissActiveDialogAndSkipFocusRestore_whenControllerDestroys() {
        val binding = ActivityEditorBinding.inflate(LayoutInflater.from(context))
        val window = EditorTestWindow()
        window.attach(binding.root)
        try {
            val presenter = AndroidEditorModalPresenter(context)
            val controller = EditorWorkspaceController(
                binding = binding,
                host = EmptyWorkspaceHost(),
                imeController = object : EditorImeController {
                    override fun isImeVisible(): Boolean = false
                    override fun hideIme() = Unit
                },
                modalPresenter = presenter
            )
            controller.bind()
            controller.updateWindowMetrics(800f, 360f, EditorWorkspaceInsets.None)
            val widthPx = Math.round(800f * context.resources.displayMetrics.density)
            val heightPx = Math.round(360f * context.resources.displayMetrics.density)
            binding.root.measure(
                View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
            )
            binding.root.layout(0, 0, widthPx, heightPx)
            binding.btnExport.isFocusableInTouchMode = true
            assertTrue(binding.root.isAttachedToWindow)
            assertTrue(binding.btnExport.requestFocus())
            assertTrue(
                controller.requestModal(
                    EditorModalRequest.PresetNameInput(
                        titleRes = R.string.editor_preset_save_title,
                        initialName = "Draft",
                        onConfirm = {}
                    ),
                    trigger = binding.btnExport
                )
            )
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            assertTrue(dialog.isShowing)
            assertFalse(binding.btnExport.isFocused)

            controller.release()
            controller.release()
            ShadowLooper.idleMainLooper()

            assertFalse("activity destroy must dismiss the active dialog", dialog.isShowing)
            assertFalse(controller.isModalActive)
            assertTrue(controller.isReleased)
            assertEquals(View.GONE, binding.editorModalScrim.visibility)
            assertFalse(binding.btnExport.isFocused)
            assertFalse(
                controller.requestModal(EditorModalRequest.CloudConsent(onAccept = {}))
            )
            assertSame(dialog, ShadowDialog.getLatestDialog())
        } finally {
            window.close()
        }
    }

    private class EmptyWorkspaceHost : EditorWorkspaceHost {
        override fun applyWorkspaceLayout(layout: EditorWorkspaceLayout) = Unit
        override fun onCategorySelected(
            group: cn.devcxl.photosync.editor.ui.gesture.EditorGroup,
            tool: cn.devcxl.photosync.editor.ui.gesture.EditorTool
        ) = Unit

        override fun onToolSelected(tool: cn.devcxl.photosync.editor.ui.gesture.EditorTool) = Unit
        override fun onDrawerExpandedChanged(expanded: Boolean) = Unit
        override fun onUndoRequested() = Unit
        override fun onRedoRequested() = Unit
        override fun onCompareChanged(comparing: Boolean) = Unit
        override fun onBaseLookSelected(baseLook: cn.devcxl.photosync.editor.domain.BaseLook) = Unit
        override fun onSaveAndFinishRequested() = Unit
        override fun onExportRequested() = Unit
        override fun launchModelImport(importer: (InputStream) -> Unit) = Unit
    }
}
