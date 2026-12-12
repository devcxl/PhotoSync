package cn.devcxl.photosync.gphoto

import java.util.ServiceLoader

import android.app.Application

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.ptp.manager.AndroidUsbCameraGateway
import cn.devcxl.photosync.ptp.manager.CameraDriverCatalogProbe

/**
 * Debug-only wiring: the driver catalog probe must be discoverable through the service seam,
 * and a debug APK built without staged native modules must report a diagnosable status instead
 * of throwing while the connection gateway enumerates cameras.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GphotoDriverDebugWiringTest {

    @Test
    fun shouldRegisterCatalogProbe_whenDebugVariantIsBuilt() {
        val probes = ServiceLoader.load(
            CameraDriverCatalogProbe::class.java,
            javaClass.classLoader,
        ).toList()

        assertEquals(1, probes.size)
        assertTrue(probes.single() is GphotoDriverCatalogProbe)
    }

    @Test
    fun shouldReportModulesMissing_whenNativeModulesAreNotStaged() {
        val gateway = AndroidUsbCameraGateway(RuntimeEnvironment.getApplication())

        val fields = gateway.inspectBundledCameraDrivers()

        assertEquals(fields.toString(), "modules_missing", fields["status"])
        assertTrue(fields["detail"].toString().contains(GphotoDriverCatalog.CAMLIB_MODULE))
    }
}
