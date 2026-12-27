package cn.devcxl.photosync.editor.cloud

import java.util.UUID

import android.app.Application
import android.content.Context
import android.content.SharedPreferences

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Seam under test: [CloudConsentStore] — manual-send and automatic-tether-send acknowledgements live
 * in the same preferences file but never affect one another.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CloudConsentStoreTest {

    private lateinit var context: Application
    private lateinit var prefs: SharedPreferences
    private lateinit var store: CloudConsentStore

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        prefs = context.getSharedPreferences(
            "consent-test-${UUID.randomUUID()}",
            Context.MODE_PRIVATE
        )
        store = CloudConsentStore(prefs)
    }

    @Test
    fun shouldDefaultBothConsentsToFalse() {
        assertFalse(store.isAccepted())
        assertFalse(store.isAutoTetherAccepted())
        assertTrue(prefs.all.isEmpty())
    }

    @Test
    fun shouldKeepManualAndAutoTetherConsentsIndependent() {
        store.accept()
        assertTrue(store.isAccepted())
        assertFalse("manual consent must not enable automatic tether sending", store.isAutoTetherAccepted())

        store.acceptAutoTether()
        assertTrue(store.isAccepted())
        assertTrue(store.isAutoTetherAccepted())
        assertTrue(prefs.getBoolean(CloudConsentStore.KEY_CONSENT_ACCEPTED, false))
        assertTrue(prefs.getBoolean(CloudConsentStore.KEY_AUTO_TETHER_CONSENT_ACCEPTED, false))
        assertTrue(store.isAutoTetherAccepted())

        store.reset()
        assertFalse(store.isAccepted())
        assertTrue("resetting manual consent must keep automatic consent", store.isAutoTetherAccepted())

        store.resetAutoTether()
        assertFalse(store.isAutoTetherAccepted())
    }

    @Test
    fun shouldPersistAutoTetherConsentInTheCloudConsentPreferencesFile() {
        val appStore = CloudConsentStore(context)
        assertFalse(appStore.isAccepted())
        assertFalse(appStore.isAutoTetherAccepted())

        appStore.acceptAutoTether()

        val appPrefs = context.getSharedPreferences(
            CloudConsentStore.PREFERENCES_NAME,
            Context.MODE_PRIVATE
        )
        assertTrue(appPrefs.getBoolean("cloud_auto_tether_consent_accepted", false))
        assertFalse(appPrefs.getBoolean("cloud_consent_accepted", false))
        assertTrue(CloudConsentStore(context).isAutoTetherAccepted())
    }
}
