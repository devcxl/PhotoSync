package cn.devcxl.photosync.editor.ui

import java.io.File

import android.app.Application

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController

/**
 * Guards the feedback migration: every editor message, including export completion/failure and
 * missing-sink feedback, goes through [EditorFeedback] instead of Android toasts/snackbars, and
 * the legacy full-screen export progress overlay stays removed from the layout and sources.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class EditorFeedbackMigrationTest {

    @Test
    fun shouldNotUseAndroidToastSnackbarOrExportOverlayInEditorSources() {
        val mainDir = editorMainDir()
        val offending = mutableListOf<String>()
        mainDir.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "xml") }
            .forEach { file ->
                val text = file.readText()
                if (text.contains("Toast.makeText") ||
                    text.contains("android.widget.Toast") ||
                    text.contains("Snackbar") ||
                    text.contains("exportProgressOverlay") ||
                    text.contains("fadeOverlay") ||
                    text.contains("compareStatusPill") ||
                    text.contains("newSyncedPhotoPill") ||
                    text.contains("rawDenoiseIsoSpinner") ||
                    text.contains("PopupWindow") ||
                    text.contains("ProgressDialog")
                ) {
                    offending += file.relativeTo(mainDir).path
                }
            }
        assertTrue(
            "Editor sources must not reference Toast/Snackbar/export overlay: $offending",
            offending.isEmpty()
        )
    }

    @Test
    fun shouldRemoveLegacyFloatingPillIdsFromEditorLayout() {
        val layout = File(editorMainDir(), "res/layout/activity_editor.xml")
        assertTrue("activity_editor.xml must exist at $layout", layout.isFile)
        val xml = layout.readText()
        assertFalse(xml.contains("compareStatusPill"))
        assertFalse(xml.contains("newSyncedPhotoPill"))
        assertTrue(xml.contains("editorStatusSlot"))
        assertTrue(xml.contains("editorStatusSlotText"))
        assertFalse(xml.contains("exportProgressOverlay"))
        assertFalse(xml.contains("bg_editor_progress_card"))
        assertFalse(xml.contains("editor_exporting_detail"))
    }

    @Test
    fun shouldResolveNoLegacyOverlayPillsStringsOrSpinnerIdsFromResources() {
        val application = RuntimeEnvironment.getApplication()
        val removed = listOf(
            "exportProgressOverlay" to "id",
            "compareStatusPill" to "id",
            "newSyncedPhotoPill" to "id",
            "rawDenoiseIsoSpinner" to "id",
            "bg_editor_progress_card" to "drawable",
            "editor_exporting_detail" to "string"
        )
        removed.forEach { (name, type) ->
            assertResourceAbsent(application, name, type)
        }

        // Guard self-check: a real existing string must be detected, and the guard must fail for it.
        assertEquals(
            R.string.editor_exporting,
            application.resources.getIdentifier(
                "editor_exporting",
                "string",
                application.packageName
            )
        )
        assertThrows(AssertionError::class.java) {
            assertResourceAbsent(application, "editor_exporting", "string")
        }
    }

    private fun assertResourceAbsent(application: Application, name: String, type: String) {
        assertEquals(
            "Legacy resource $type/$name must stay removed",
            0,
            application.resources.getIdentifier(name, type, application.packageName)
        )
    }

    @Test
    fun shouldShowInlineFeedbackWithoutToast_whenGallerySinkIsMissing() {
        val originalSink = EditorHostRegistry.gallerySink
        val application = RuntimeEnvironment.getApplication()
        try {
            ShadowToast.reset()
            EditorHostRegistry.gallerySink = null
            val feedback = RecordingFeedback()
            val exportedChanges = mutableListOf<Boolean>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val coordinator = EditorExportCoordinator(
                context = application,
                scope = scope,
                filesDir = File(application.filesDir, "export-test"),
                onExportingChanged = { exportedChanges += it },
                onFinished = {},
                feedback = feedback
            )

            coordinator.export("source.jpg", 1L, isRaw = false, graph = EditGraph())

            assertEquals(listOf(R.string.editor_export_no_sink), feedback.resources)
            assertTrue(feedback.messages.isEmpty())
            assertTrue(exportedChanges.isEmpty())
            assertFalse(coordinator.isExporting)
            assertEquals(0, ShadowToast.shownToastCount())
        } finally {
            EditorHostRegistry.gallerySink = originalSink
        }
    }

    @Test
    fun shouldForwardCloudHostFeedbackToFeedbackSinkWithoutToast() {
        val application: Application = RuntimeEnvironment.getApplication()
        ShadowToast.reset()
        val feedback = RecordingFeedback()
        val bridge = EditorCloudHostBridge(
            context = application,
            inferenceBar = dummyInferenceBar(),
            postPassAProvider = { null },
            paintedMaskProvider = { null },
            subjectMaskProvider = { null },
            onConsentAccepted = {},
            onGraphChanged = {},
            onCloudLayerPreview = {},
            feedback = feedback
        )

        bridge.showFeedback(R.string.editor_cloud_failed)

        assertEquals(listOf(R.string.editor_cloud_failed), feedback.resources)
        assertEquals(0, ShadowToast.shownToastCount())
    }


    @Test
    fun shouldShowSubjectModelUnavailableThroughFeedbackWithoutToast() {
        val application: Application = RuntimeEnvironment.getApplication()
        ShadowToast.reset()
        val feedback = RecordingFeedback()
        val installer = SubjectModelInstaller(
            context = application,
            filesDir = File(application.cacheDir, "feedback-subject-model"),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            inferenceBar = dummyInferenceBar(),
            onImportRequested = {},
            feedback = feedback
        )

        installer.showUnavailable()

        assertEquals(
            listOf(application.getString(R.string.editor_subject_model_unavailable)),
            feedback.messages
        )
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun shouldShowInpaintNoStrokesThroughFeedbackWithoutToast() {
        val application: Application = RuntimeEnvironment.getApplication()
        ShadowToast.reset()
        val feedback = RecordingFeedback()
        val controller = EditorInpaintController(
            context = application,
            filesDir = File(application.cacheDir, "feedback-inpaint"),
            photoId = 1L,
            sourcePath = "source.jpg",
            isRaw = false,
            undoController = EditorUndoController(),
            inferenceBar = dummyInferenceBar(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            sourceProvider = { null },
            warpFieldProvider = { null },
            onCanvasTransform = {},
            onGraphCommitted = { _, _ -> },
            onPatchesApplied = {},
            onImportRequested = {},
            onConfirmRequested = {},
            feedback = feedback
        )

        controller.onInpaintNoStrokes()

        assertEquals(
            listOf(application.getString(R.string.editor_inpaint_no_strokes)),
            feedback.messages
        )
        assertEquals(0, ShadowToast.shownToastCount())
    }

    private fun dummyInferenceBar(): AiInferenceBarController = AiInferenceBarController(
        host = object : AiInferenceBarController.Host {
            override fun setVisible(visible: Boolean) = Unit
            override fun setLabel(label: CharSequence) = Unit
            override fun setProgress(percent: Int) = Unit
        },
        onCancelRequested = {}
    )

    private fun editorMainDir(): File {
        val candidates = listOf(
            File("src/main"),
            File("editor/src/main")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Cannot locate editor src/main from ${File(".").absolutePath}")
    }

    private class RecordingFeedback : EditorFeedback {
        val resources = mutableListOf<Int>()
        val messages = mutableListOf<String>()

        override fun show(messageRes: Int) {
            resources += messageRes
        }

        override fun show(message: CharSequence) {
            messages += message.toString()
        }
    }
}
