package cn.devcxl.photosync.gphoto

import java.io.File

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Pins the catalog's success contract: an "OK" native frame is only AVAILABLE when it is
 * internally complete and consistent. Empty camera tables, missing or non-numeric counters,
 * port load errors and a non-loaded usb1 module are all failures.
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
    fun shouldParseStrictEnumeration_whenNativeProbeSucceeds() {
        val directory = stagedDirectory()

        val report = GphotoDriverCatalog.probeDirectory(directory.absolutePath) {
            okResponse(models = listOf("Canon EOS R5", "Nikon Z 6", "Sony PC Remote"), portCount = 1)
        }

        assertEquals(DriverCatalogReport.Status.AVAILABLE, report.status)
        assertEquals("2.5.34", report.libraryVersion)
        assertEquals(3, report.cameraDriverCount)
        assertEquals(1, report.portDriverCount)
        assertTrue(report.iolibLoaded)
        assertTrue(report.usbDiscoveryDisabled)
        assertEquals(listOf("Canon EOS R5", "Nikon Z 6", "Sony PC Remote"), report.cameraModels)
        assertEquals(listOf(GphotoDriverCatalog.CAMLIB_MODULE), report.camlibModules)
        assertEquals(listOf(GphotoDriverCatalog.IOLIB_MODULE), report.iolibModules)
    }

    @Test
    fun shouldReportAvailable_whenPortCountIsZeroButUsb1WasIndependentlyLoaded() {
        val directory = stagedDirectory()

        val report = GphotoDriverCatalog.probeDirectory(directory.absolutePath) {
            okResponse(portCount = 0)
        }

        assertEquals(DriverCatalogReport.Status.AVAILABLE, report.status)
        assertEquals(0, report.portDriverCount)
        assertTrue(report.iolibLoaded)
    }

    @Test
    fun shouldReportLoadFailed_whenCameraTableIsEmpty() {
        val directory = stagedDirectory()

        val report = GphotoDriverCatalog.probeDirectory(directory.absolutePath) {
            okResponse(models = emptyList())
        }

        assertEquals(DriverCatalogReport.Status.LOAD_FAILED, report.status)
        assertTrue(report.detail.orEmpty().contains("camera"))
    }

    @Test
    fun shouldReportLoadFailed_whenCameraCountIsMissing() {
        val directory = stagedDirectory()

        val report = GphotoDriverCatalog.probeDirectory(directory.absolutePath) {
            """
            OK
            version=2.5.34
            model=Canon EOS R5
            port_count=0
            iolib_loaded=usb1
            """.trimIndent()
        }

        assertEquals(DriverCatalogReport.Status.LOAD_FAILED, report.status)
    }

    @Test
    fun shouldReportLoadFailed_whenCameraCountIsNotNumeric() {
        val directory = stagedDirectory()

        val report = GphotoDriverCatalog.probeDirectory(directory.absolutePath) {
            """
            OK
            version=2.5.34
            camera_count=many
            model=Canon EOS R5
            port_count=0
            iolib_loaded=usb1
            """.trimIndent()
        }

        assertEquals(DriverCatalogReport.Status.LOAD_FAILED, report.status)
    }

    @Test
    fun shouldReportLoadFailed_whenCameraCountDisagreesWithModelLines() {
        val directory = stagedDirectory()

        val report = GphotoDriverCatalog.probeDirectory(directory.absolutePath) {
            """
            OK
            version=2.5.34
            camera_count=4
            model=Canon EOS R5
            model=Nikon Z 6
            model=Sony PC Remote
            port_count=0
            iolib_loaded=usb1
            """.trimIndent()
        }

        assertEquals(DriverCatalogReport.Status.LOAD_FAILED, report.status)
    }

    @Test
    fun shouldReportLoadFailed_whenPortCountIsMissing() {
        val directory = stagedDirectory()

        val report = GphotoDriverCatalog.probeDirectory(directory.absolutePath) {
            okResponse(includePortCount = false)
        }

        assertEquals(DriverCatalogReport.Status.LOAD_FAILED, report.status)
    }

    @Test
    fun shouldReportLoadFailed_whenPortCountIsNegative() {
        val directory = stagedDirectory()

        val report = GphotoDriverCatalog.probeDirectory(directory.absolutePath) {
            okResponse(portCount = -1)
        }

        assertEquals(DriverCatalogReport.Status.LOAD_FAILED, report.status)
    }

    @Test
    fun shouldReportLoadFailed_whenPortErrorLineIsPresent() {
        val directory = stagedDirectory()

        val report = GphotoDriverCatalog.probeDirectory(directory.absolutePath) {
            okResponse() + "\nport_error=-2\n"
        }

        assertEquals(DriverCatalogReport.Status.LOAD_FAILED, report.status)
    }

    @Test
    fun shouldReportLoadFailed_whenUsbDeviceDiscoveryWasNotDisabled() {
        val directory = stagedDirectory()

        val report = GphotoDriverCatalog.probeDirectory(directory.absolutePath) {
            okResponse(usbDiscovery = null)
        }

        assertEquals(DriverCatalogReport.Status.LOAD_FAILED, report.status)
        assertFalse(report.usbDiscoveryDisabled)
    }

    @Test
    fun shouldReportLoadFailed_whenUsbDeviceDiscoveryIsExplicitlyEnabled() {
        val directory = stagedDirectory()

        val report = GphotoDriverCatalog.probeDirectory(directory.absolutePath) {
            okResponse(usbDiscovery = "enabled")
        }

        assertEquals(DriverCatalogReport.Status.LOAD_FAILED, report.status)
        assertFalse(report.usbDiscoveryDisabled)
    }

    @Test
    fun shouldReportLoadFailed_whenUsb1WasNotIndependentlyLoaded() {
        val directory = stagedDirectory()

        val report = GphotoDriverCatalog.probeDirectory(directory.absolutePath) {
            okResponse(iolibLoaded = null)
        }

        assertEquals(DriverCatalogReport.Status.LOAD_FAILED, report.status)
        assertFalse(report.iolibLoaded)
    }

    @Test
    fun shouldReportLoadFailed_whenUsb1LoadLineNamesAnotherModule() {
        val directory = stagedDirectory()

        val report = GphotoDriverCatalog.probeDirectory(directory.absolutePath) {
            okResponse(iolibLoaded = "ptpip")
        }

        assertEquals(DriverCatalogReport.Status.LOAD_FAILED, report.status)
    }

    @Test
    fun shouldReportLoadFailed_whenVersionIsMissing() {
        val directory = stagedDirectory()

        val report = GphotoDriverCatalog.probeDirectory(directory.absolutePath) {
            okResponse(version = null)
        }

        assertEquals(DriverCatalogReport.Status.LOAD_FAILED, report.status)
    }

    @Test
    fun shouldReportLoadFailed_whenNativeResponseIsEmpty() {
        val directory = stagedDirectory()

        val report = GphotoDriverCatalog.probeDirectory(directory.absolutePath) { "" }

        assertEquals(DriverCatalogReport.Status.LOAD_FAILED, report.status)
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

    @Test
    fun shouldRejectUnexpectedCameraDriverWithoutCallingNativeCode() {
        val directory = stagedDirectory(extraCamlib = "libgphoto2_camlib_canon.so")

        val report = GphotoDriverCatalog.probeDirectory(directory.absolutePath) {
            error("native probe must not run when an unapproved camlib is staged")
        }

        assertEquals(DriverCatalogReport.Status.LOAD_FAILED, report.status)
        assertTrue(report.detail.orEmpty().contains("libgphoto2_camlib_canon.so"))
    }

    @Test
    fun shouldRejectUnexpectedPortDriverWithoutCallingNativeCode() {
        val directory = stagedDirectory(extraIolib = "libgphoto2_iolib_ptpip.so")

        val report = GphotoDriverCatalog.probeDirectory(directory.absolutePath) {
            error("native probe must not run when an unapproved iolib is staged")
        }

        assertEquals(DriverCatalogReport.Status.LOAD_FAILED, report.status)
        assertTrue(report.detail.orEmpty().contains("libgphoto2_iolib_ptpip.so"))
    }

    private fun okResponse(
        models: List<String> = listOf("Canon EOS R5", "Nikon Z 6", "Sony PC Remote"),
        version: String? = "2.5.34",
        portCount: Int = 0,
        iolibLoaded: String? = "usb1",
        usbDiscovery: String? = "disabled",
        includePortCount: Boolean = true,
    ): String = buildString {
        appendLine("OK")
        version?.let { appendLine("version=$it") }
        appendLine("camera_count=${models.size}")
        models.forEach { appendLine("model=$it") }
        if (includePortCount) {
            appendLine("port_count=$portCount")
        }
        iolibLoaded?.let { appendLine("iolib_loaded=$it") }
        usbDiscovery?.let { appendLine("usb_discovery=$it") }
    }

    private fun stagedDirectory(
        includeCamlib: Boolean = true,
        extraCamlib: String? = null,
        extraIolib: String? = null,
    ): File {
        val directory = tempFolder.newFolder("native-libs-${System.nanoTime()}")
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
        extraCamlib?.let { File(directory, it).createNewFile() }
        extraIolib?.let { File(directory, it).createNewFile() }
        return directory
    }
}
