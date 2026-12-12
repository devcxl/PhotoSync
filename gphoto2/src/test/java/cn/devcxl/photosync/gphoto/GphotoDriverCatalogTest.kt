package cn.devcxl.photosync.gphoto

import java.io.File

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Pins the catalog's failure modes: a test build without staged modules, a native probe that
 * cannot link, and a native probe that reports an upstream error must all come back as data
 * rather than as a crash.
 */
class GphotoDriverCatalogTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun shouldReportModulesMissing_whenPtp2ModuleIsAbsent() {
        val directory = stagedDirectory(includeCamlib = false)

        val report = GphotoDriverCatalog.probeDirectory(directory.absolutePath) {
            error("native probe must not run when the module set is incomplete")
        }

        assertEquals(DriverCatalogReport.Status.MODULES_MISSING, report.status)
        assertEquals(listOf(GphotoDriverCatalog.IOLIB_MODULE), report.iolibModules)
        assertTrue(report.detail.orEmpty().contains(GphotoDriverCatalog.CAMLIB_MODULE))
    }

    @Test
    fun shouldParseEnumeration_whenNativeProbeSucceeds() {
        val directory = stagedDirectory()

        val report = GphotoDriverCatalog.probeDirectory(directory.absolutePath) {
            """
            OK
            version=2.5.34
            camera_count=3
            port_count=1
            model=Canon EOS R5
            model=Nikon Z 6
            model=Sony PC Remote
            """.trimIndent()
        }

        assertEquals(DriverCatalogReport.Status.AVAILABLE, report.status)
        assertEquals("2.5.34", report.libraryVersion)
        assertEquals(3, report.cameraDriverCount)
        assertEquals(1, report.portDriverCount)
        assertEquals(listOf("Canon EOS R5", "Nikon Z 6", "Sony PC Remote"), report.cameraModels)
        assertEquals(listOf(GphotoDriverCatalog.CAMLIB_MODULE), report.camlibModules)
        assertEquals(listOf(GphotoDriverCatalog.IOLIB_MODULE), report.iolibModules)
    }

    @Test
    fun shouldReportLoadFailed_whenNativeLibraryCannotLink() {
        val directory = stagedDirectory()

        val report = GphotoDriverCatalog.probeDirectory(directory.absolutePath) {
            throw UnsatisfiedLinkError("dlopen failed: libgphoto2.so not found")
        }

        assertEquals(DriverCatalogReport.Status.LOAD_FAILED, report.status)
        assertTrue(report.detail.orEmpty().contains("libgphoto2.so"))
    }

    @Test
    fun shouldReportLoadFailed_whenNativeProbeReturnsUpstreamError() {
        val directory = stagedDirectory()

        val report = GphotoDriverCatalog.probeDirectory(directory.absolutePath) {
            "ERROR\ncode=-2\nreason=Camera library could not be found\n"
        }

        assertEquals(DriverCatalogReport.Status.LOAD_FAILED, report.status)
        assertTrue(report.detail.orEmpty().contains("Camera library could not be found"))
    }

    private fun stagedDirectory(includeCamlib: Boolean = true): File {
        val directory = tempFolder.newFolder("native-libs")
        listOf(
            "libgphoto2.so",
            "libgphoto2_port.so",
            "libltdl.so",
            "libusb-1.0.so",
            "libgphoto2_driver_probe.so",
            GphotoDriverCatalog.IOLIB_MODULE,
        ).forEach { File(directory, it).createNewFile() }
        if (includeCamlib) {
            File(directory, GphotoDriverCatalog.CAMLIB_MODULE).createNewFile()
        }
        return directory
    }
}
