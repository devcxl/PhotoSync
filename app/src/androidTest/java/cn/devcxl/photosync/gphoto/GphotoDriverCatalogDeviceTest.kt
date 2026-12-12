package cn.devcxl.photosync.gphoto

import java.io.File

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SmallTest
import androidx.test.platform.app.InstrumentationRegistry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device-side proof that the test APK can load the pinned libgphoto2 modules and enumerate the
 * camera and port drivers from a real extracted native-library directory.
 *
 * These tests are only meaningful when the debug APK was built after running
 * `gphoto2/scripts/build-gphoto-android.sh`; without staged modules the availability test is
 * skipped instead of turning an ordinary CI device run into a false failure.
 */
@RunWith(AndroidJUnit4::class)
@SmallTest
class GphotoDriverCatalogDeviceTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun shouldLoadPtp2AndUsb1AndEnumerateDrivers() {
        val report = GphotoDriverCatalog.probe(context)

        assumeTrue(
            "Driver modules are not staged in this test APK; run build-gphoto-android.sh first.",
            report.status == DriverCatalogReport.Status.AVAILABLE,
        )

        assertEquals("2.5.34", report.libraryVersion)
        assertEquals(listOf(GphotoDriverCatalog.CAMLIB_MODULE), report.camlibModules)
        assertEquals(listOf(GphotoDriverCatalog.IOLIB_MODULE), report.iolibModules)
        assertTrue(
            "ptp2 should expose the modern camera table",
            report.cameraDriverCount > 100,
        )
        assertTrue(report.cameraModels.any { it.contains("Canon EOS") })
        assertTrue(report.cameraModels.any { it.contains("Nikon") })
        assertTrue(report.cameraModels.any { it.contains("Sony") })
        assertTrue(report.portDriverCount >= 1)
    }

    @Test
    fun shouldReturnDiagnosableResult_whenModuleDirectoryIsMissing() {
        val missing = File(context.cacheDir, "missing-gphoto2-modules").absolutePath

        val report = GphotoDriverCatalog.probeDirectory(missing)

        assertEquals(DriverCatalogReport.Status.MODULES_MISSING, report.status)
        assertTrue(report.detail.orEmpty().contains(GphotoDriverCatalog.CAMLIB_MODULE))
    }
}
