package cn.devcxl.photosync.gphoto

import java.io.File

import android.os.Build

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SmallTest
import androidx.test.platform.app.InstrumentationRegistry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

import cn.devcxl.photosync.BuildConfig

/**
 * Device-side proof that the test APK can load the pinned libgphoto2 modules and enumerate the
 * camera and port drivers from a real extracted native-library directory.
 *
 * An ordinary CI run may build the debug APK without the driver package; only that explicit
 * "modules missing" case is skipped. Any load failure with modules present, and every forced
 * acceptance run (`-Pphotosync.gphoto2.requireDrivers=true`), must fail instead of skipping.
 * The test also pins the current ABI so an arm64/armv7 acceptance run cannot pass on another
 * architecture.
 */
@RunWith(AndroidJUnit4::class)
@SmallTest
class GphotoDriverCatalogDeviceTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun shouldLoadPtp2AndUsb1AndEnumerateDrivers() {
        val report = GphotoDriverCatalog.probe(context)

        if (report.status == DriverCatalogReport.Status.MODULES_MISSING &&
            !BuildConfig.GPHOTO2_DRIVERS_REQUIRED
        ) {
            assumeTrue(
                "Ordinary build without the driver package; use " +
                    "-Pphotosync.gphoto2.requireDrivers=true for acceptance.",
                false,
            )
        }

        assertEquals(
            "probe status must be AVAILABLE, not ${report.status}",
            DriverCatalogReport.Status.AVAILABLE,
            report.status,
        )
        assertEquals("2.5.34", report.libraryVersion)
        assertEquals(listOf(GphotoDriverCatalog.CAMLIB_MODULE), report.camlibModules)
        assertEquals(listOf(GphotoDriverCatalog.IOLIB_MODULE), report.iolibModules)
        assertTrue("ptp2 should expose the modern camera table", report.cameraDriverCount > 100)
        assertEquals(report.cameraDriverCount, report.cameraModels.size)
        assertTrue(report.cameraModels.any { it.contains("Canon EOS") })
        assertTrue(report.cameraModels.any { it.contains("Nikon") })
        assertTrue(report.cameraModels.any { it.contains("Sony") })

        // gp_port_info_list_load succeeds with zero ports when no USB device is attached.
        // The independent usb1 dlopen check, not the port count, proves the iolib loaded.
        assertTrue("port count must not be negative", report.portDriverCount >= 0)
        assertTrue("usb1 module must be independently loadable", report.iolibLoaded)
        assertTrue(
            "libusb device discovery must be disabled for the no-device Android probe",
            report.usbDiscoveryDisabled,
        )

        val abi = Build.SUPPORTED_ABIS.firstOrNull()
        assertTrue(
            "acceptance must run on arm64-v8a or armeabi-v7a, found $abi",
            abi == "arm64-v8a" || abi == "armeabi-v7a",
        )
    }

    @Test
    fun shouldReturnDiagnosableResult_whenModuleDirectoryIsMissing() {
        val missing = File(context.cacheDir, "missing-gphoto2-modules").absolutePath

        val report = GphotoDriverCatalog.probeDirectory(missing)

        assertEquals(DriverCatalogReport.Status.MODULES_MISSING, report.status)
        assertTrue(report.detail.orEmpty().contains(GphotoDriverCatalog.CAMLIB_MODULE))
    }
}
