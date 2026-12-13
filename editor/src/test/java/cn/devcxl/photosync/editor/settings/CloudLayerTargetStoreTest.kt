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
 * survives a new store instance (i.e. an editor reopen) and stays scoped to its photo.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CloudLayerTargetStoreTest {

    @Test
    fun shouldPersistTheTargetAcrossInstances_whenSelected() {
        val preferences = preferences()
        val store = PreferencesCloudLayerTargetStore(preferences, PHOTO_ID)

        assertNull("the legacy single-layer mode is the default", store.read())

        store.write(LayerTarget.BACKGROUND)

        assertEquals(
            LayerTarget.BACKGROUND,
            PreferencesCloudLayerTargetStore(preferences, PHOTO_ID).read()
        )

        store.write(LayerTarget.SUBJECT)
        assertEquals(
            LayerTarget.SUBJECT,
            PreferencesCloudLayerTargetStore(preferences, PHOTO_ID).read()
        )

        store.write(null)
        assertNull(PreferencesCloudLayerTargetStore(preferences, PHOTO_ID).read())
    }

    @Test
    fun shouldNotBleedTheTarget_whenAnotherPhotoReopensTheEditor() {
        val preferences = preferences()
        PreferencesCloudLayerTargetStore(preferences, PHOTO_ID).write(LayerTarget.BACKGROUND)

        val otherPhoto = PreferencesCloudLayerTargetStore(preferences, OTHER_PHOTO_ID)

        assertNull(
            "a second photo must open on the legacy single layer, not the first photo's pick",
            otherPhoto.read()
        )

        otherPhoto.write(LayerTarget.SUBJECT)

        assertEquals(
            "the first photo keeps its own selection",
            LayerTarget.BACKGROUND,
            PreferencesCloudLayerTargetStore(preferences, PHOTO_ID).read()
        )
        assertEquals(
            LayerTarget.SUBJECT,
            PreferencesCloudLayerTargetStore(preferences, OTHER_PHOTO_ID).read()
        )
    }

    private fun preferences() =
        (RuntimeEnvironment.getApplication() as Application)
            .getSharedPreferences("target-store-test", Context.MODE_PRIVATE)
            .also { it.edit().clear().apply() }

    private companion object {
        const val PHOTO_ID = 4242L
        const val OTHER_PHOTO_ID = 9001L
    }
}
