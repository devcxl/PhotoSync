package cn.devcxl.photosync.editor.ui

import cn.devcxl.photosync.editor.ui.workspace.EditorWorkspaceHost

import java.io.File

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.editor.contract.EditorLaunchArgs
import cn.devcxl.photosync.editor.ui.workspace.EditorWorkspaceController

/**
 * Regression for the production [EditorActivity] initialization order: the first
 * [EditorWorkspaceController.bind] layout pass calls back into the activity's workspace host,
 * which reaches [EditorActivity.onCompareChanged] and the render/gesture coordinators. Launching
 * the real activity through Robolectric with the production host (`hostOverride == null`)
 * exercises the same bind callback that previously crashed on an uninitialized `lateinit`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "land-mdpi")
class EditorActivityInitOrderTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun shouldInitializeWorkspaceDependenciesBeforeBind_whenRealEditorActivityCreates() {
        val application = RuntimeEnvironment.getApplication()
        val originalOverride = EditorWorkspaceHost.hostOverride
        EditorWorkspaceHost.hostOverride = null
        val source = File(temporaryFolder.root, "missing.jpg")
        val intent = EditorActivity.createIntent(
            application,
            EditorLaunchArgs(
                photoId = 42L,
                sourcePath = source.absolutePath,
                displayName = source.name,
                isRaw = false
            )
        )
        val controller = Robolectric.buildActivity(EditorActivity::class.java, intent)
        var created = false
        try {
            val activity = controller.create().get()
            created = true

            val workspace = lateinitField<EditorWorkspaceController>(activity, "workspaceController")
            assertNotNull("workspace must bind during onCreate", workspace.currentLayout)
            assertFalse("workspace must not be released after onCreate", workspace.isReleased)
            assertTrue("gestureHost must be initialized before workspace bind", isInitialized(activity, "gestureHost"))
            assertTrue("renderCoordinator must be initialized", isInitialized(activity, "renderCoordinator"))
            assertTrue("aiTools must be initialized", isInitialized(activity, "aiTools"))
            assertTrue("portraitHost must be initialized", isInitialized(activity, "portraitHost"))
            assertTrue("overlaySync must be initialized", isInitialized(activity, "overlaySync"))
        } finally {
            if (created) controller.destroy()
            EditorWorkspaceHost.hostOverride = originalOverride
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> lateinitField(target: Any, name: String): T {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return checkNotNull(field.get(target)) { "$name was not initialized" } as T
    }

    private fun isInitialized(target: Any, name: String): Boolean {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return field.get(target) != null
    }
}
