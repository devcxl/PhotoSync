package cn.devcxl.photosync.gphoto

import android.app.Application

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.ptp.manager.AndroidUsbCameraGateway

/**
 * Release variant: the driver catalog class and its native payload must not be reachable, and
 * the gateway's discovery seam must degrade to a plain "not bundled" diagnostic.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GphotoDriverReleaseExclusionTest {

    @Test
    fun shouldNotBundleDriverCatalogClass_whenReleaseVariantIsBuilt() {
        assertThrows(ClassNotFoundException::class.java) {
            Class.forName("cn.devcxl.photosync.gphoto.GphotoDriverCatalog")
        }
    }

    @Test
    fun shouldReportNotBundled_whenReleaseGatewayInspectsDrivers() {
        val gateway = AndroidUsbCameraGateway(RuntimeEnvironment.getApplication())

        val fields = gateway.inspectBundledCameraDrivers()

        assertEquals("not_bundled", fields["status"])
    }
}
