package cn.devcxl.photosync.editor.settings

import android.app.Application
import android.content.Context

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.editor.domain.LayerTarget

/**
 * Seam under test: [PreferencesCloudLayerTargetStore] — the last selected subject/background target
 * survives a new store instance (i.e. an editor reopen).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CloudLayerTargetStoreTest {

    @Test
    fun shouldPersistTheTargetAcrossInstances_whenSelected() {
        val application = RuntimeEnvironment.getApplication() as Application
        val preferences = application.getSharedPreferences("target-store-test", Context.MODE_PRIVATE)
        val store = PreferencesCloudLayerTargetStore(preferences)

        assertNull("the legacy single-layer mode is the default", store.read())

        store.write(LayerTarget.BACKGROUND)

        assertEquals(
            LayerTarget.BACKGROUND,
            PreferencesCloudLayerTargetStore(preferences).read()
        )

        store.write(LayerTarget.SUBJECT)
        assertEquals(LayerTarget.SUBJECT, PreferencesCloudLayerTargetStore(preferences).read())

        store.write(null)
        assertNull(PreferencesCloudLayerTargetStore(preferences).read())
    }
}
