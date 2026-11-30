package cn.devcxl.photosync.ptp.detect

import java.io.ByteArrayOutputStream

import android.hardware.usb.UsbConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

import cn.devcxl.photosync.ptp.diagnostics.DiagnosticReportBundler
import cn.devcxl.photosync.ptp.diagnostics.DiagnosticSanitizer
import cn.devcxl.photosync.ptp.diagnostics.DiagnosticTestFixtures
import cn.devcxl.photosync.ptp.diagnostics.InMemoryDiagnosticSaltStore
import cn.devcxl.photosync.ptp.diagnostics.RollingPtpDiagnosticStore
import cn.devcxl.photosync.ptp.diagnostics.UsbDeviceSnapshot
import cn.devcxl.photosync.ptp.diagnostics.UsbEndpointSnapshot
import cn.devcxl.photosync.ptp.diagnostics.UsbInterfaceSnapshot
import cn.devcxl.photosync.ptp.diagnostics.recordUsbEnumeration

class CameraDetectionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun shouldReportCamera_whenDeviceClassIsStillImage() {
        val traits = UsbDeviceTraits(
            deviceClass = UsbConstants.USB_CLASS_STILL_IMAGE,
            interfaceClasses = emptyList(),
            vendorId = 0x1234
        )

        assertTrue(isSupportedCamera(traits))
    }

    @Test
    fun shouldReportCamera_whenOnlyInterfaceIsStillImage() {
        val traits = UsbDeviceTraits(
            deviceClass = UsbConstants.USB_CLASS_PER_INTERFACE,
            interfaceClasses = listOf(UsbConstants.USB_CLASS_HID, UsbConstants.USB_CLASS_STILL_IMAGE),
            vendorId = 0x1234
        )

        assertTrue(isSupportedCamera(traits))
    }

    @Test
    fun shouldReportCamera_whenVendorIsSupportedEvenWithVendorSpecificClass() {
        val traits = UsbDeviceTraits(
            deviceClass = UsbConstants.USB_CLASS_VENDOR_SPEC,
            interfaceClasses = listOf(UsbConstants.USB_CLASS_VENDOR_SPEC),
            vendorId = CameraDetector.VENDOR_ID_CANON
        )

        assertTrue(isSupportedCamera(traits))
    }

    @Test
    fun shouldReportCamera_whenKnownVendorExposesPerInterfaceVendorSpecificClass() {
        val traits = UsbDeviceTraits(
            deviceClass = UsbConstants.USB_CLASS_PER_INTERFACE,
            interfaceClasses = listOf(UsbConstants.USB_CLASS_VENDOR_SPEC),
            vendorId = CameraDetector.VENDOR_ID_SONY
        )

        assertTrue(isSupportedCamera(traits))
    }

    @Test
    fun shouldRejectKnownVendor_whenDeviceClassIsVendorSpecButInterfaceIsMassStorage() {
        val traits = UsbDeviceTraits(
            deviceClass = UsbConstants.USB_CLASS_VENDOR_SPEC,
            interfaceClasses = listOf(UsbConstants.USB_CLASS_MASS_STORAGE),
            vendorId = CameraDetector.VENDOR_ID_SONY
        )

        assertFalse(isSupportedCamera(traits))
        assertEquals("non_ptp_mass_storage", nonPtpRejectionReason(traits))
    }

    @Test
    fun shouldRejectKnownVendor_whenOnlyMassStorageVideoOrAudioInterfacesExist() {
        val massStorage = UsbDeviceTraits(
            deviceClass = UsbConstants.USB_CLASS_PER_INTERFACE,
            interfaceClasses = listOf(UsbConstants.USB_CLASS_MASS_STORAGE),
            vendorId = CameraDetector.VENDOR_ID_SONY
        )
        val uvcStreaming = UsbDeviceTraits(
            deviceClass = UsbConstants.USB_CLASS_MISC,
            interfaceClasses = listOf(UsbConstants.USB_CLASS_VIDEO, UsbConstants.USB_CLASS_AUDIO),
            vendorId = CameraDetector.VENDOR_ID_SONY
        )
        val audioOnly = UsbDeviceTraits(
            deviceClass = UsbConstants.USB_CLASS_PER_INTERFACE,
            interfaceClasses = listOf(UsbConstants.USB_CLASS_AUDIO),
            vendorId = CameraDetector.VENDOR_ID_CANON
        )

        assertFalse(
            "Sony Mass Storage (e.g. ZV-E10 0x0d95) must not be treated as PTP camera",
            isSupportedCamera(massStorage)
        )
        assertFalse(
            "Sony USB Streaming (UVC) must not be treated as PTP camera",
            isSupportedCamera(uvcStreaming)
        )
        assertFalse(
            "Known vendor Audio device must not be treated as PTP camera",
            isSupportedCamera(audioOnly)
        )
        assertEquals("non_ptp_mass_storage", nonPtpRejectionReason(massStorage))
        assertEquals("non_ptp_usb_streaming", nonPtpRejectionReason(uvcStreaming))
        assertEquals("non_ptp_audio", nonPtpRejectionReason(audioOnly))
    }

    @Test
    fun shouldIgnoreDevice_whenClassAndVendorAreUnknown() {
        val traits = UsbDeviceTraits(
            deviceClass = UsbConstants.USB_CLASS_MASS_STORAGE,
            interfaceClasses = listOf(UsbConstants.USB_CLASS_MASS_STORAGE),
            vendorId = 0x1234
        )

        assertFalse(isSupportedCamera(traits))
        assertNull(nonPtpRejectionReason(traits))
    }

    @Test
    fun shouldPreferStillImageAndFallbackOnlyToVendorSpecific_whenSelectingPtpInterface() {
        val stillImageWins = listOf(
            PtpInterfaceCandidate(0, UsbConstants.USB_CLASS_VENDOR_SPEC, hasBulkOut = true, hasBulkIn = true),
            PtpInterfaceCandidate(1, UsbConstants.USB_CLASS_STILL_IMAGE, hasBulkOut = true, hasBulkIn = true),
        )
        assertEquals(1, selectPtpInterfaceIndex(stillImageWins))

        val vendorFallback = listOf(
            PtpInterfaceCandidate(0, UsbConstants.USB_CLASS_MASS_STORAGE, hasBulkOut = true, hasBulkIn = true),
            PtpInterfaceCandidate(1, UsbConstants.USB_CLASS_VENDOR_SPEC, hasBulkOut = true, hasBulkIn = true),
        )
        assertEquals(1, selectPtpInterfaceIndex(vendorFallback))

        val massStorageOnly = listOf(
            PtpInterfaceCandidate(0, UsbConstants.USB_CLASS_MASS_STORAGE, hasBulkOut = true, hasBulkIn = true),
        )
        assertNull(
            "Mass Storage interface must never be selected as a PTP fallback",
            selectPtpInterfaceIndex(massStorageOnly)
        )

        val incompleteStillImage = listOf(
            PtpInterfaceCandidate(0, UsbConstants.USB_CLASS_STILL_IMAGE, hasBulkOut = true, hasBulkIn = false),
            PtpInterfaceCandidate(1, UsbConstants.USB_CLASS_MASS_STORAGE, hasBulkOut = true, hasBulkIn = true),
        )
        assertNull(selectPtpInterfaceIndex(incompleteStillImage))
    }

    @Test
    fun shouldRecordNonPtpRejectionReasonInDiagnosticZip_whenKnownVendorMountsInMassStorageMode() =
        runBlocking {
            val logDir = tempFolder.newFolder("ptp_non_ptp_diag")
            val saltStore = InMemoryDiagnosticSaltStore("non-ptp-salt")
            val store = RollingPtpDiagnosticStore(
                directory = logDir,
                saltStore = saltStore,
                writerDispatcher = Dispatchers.Unconfined
            )
            val rawSerial = "SONY-ZVE10-RAW-SECRET-001"
            val sonyMsc = UsbDeviceSnapshot(
                busName = "/dev/bus/usb/001/006",
                vendorId = CameraDetector.VENDOR_ID_SONY,
                productId = 0x0d95,
                bcdVersion = "2.00",
                deviceClass = UsbConstants.USB_CLASS_PER_INTERFACE,
                deviceSubclass = 0,
                deviceProtocol = 0,
                manufacturerName = "Sony",
                productName = "ZV-E10",
                hasPermission = true,
                isSupportedCamera = false,
                serialNumber = rawSerial,
                interfaces = listOf(
                    UsbInterfaceSnapshot(
                        id = 0,
                        interfaceClass = UsbConstants.USB_CLASS_MASS_STORAGE,
                        interfaceSubclass = 6,
                        interfaceProtocol = 80,
                        endpoints = listOf(
                            UsbEndpointSnapshot(0x01, "OUT", "BULK", 512),
                            UsbEndpointSnapshot(0x82, "IN", "BULK", 512),
                        )
                    )
                )
            )

            store.recordUsbEnumeration(trigger = "connect_request", devices = listOf(sonyMsc))
            val merged = store.readMergedLog()

            val bundler = DiagnosticReportBundler(DiagnosticSanitizer(saltStore))
            val zipBytes = ByteArrayOutputStream().also { out ->
                bundler.writeZip(out, DiagnosticTestFixtures.minimalEnvSnapshot()) { merged }
            }.toByteArray()
            val ptpLog = DiagnosticTestFixtures.unzipUtf8(zipBytes).getValue("ptp-log.txt")

            assertTrue("Missing camera_rejected: $ptpLog", ptpLog.contains("camera_rejected"))
            assertTrue("Missing mass storage reason: $ptpLog", ptpLog.contains("reason=non_ptp_mass_storage"))
            assertTrue("Missing VID/PID: $ptpLog", ptpLog.contains("vid=0x054c") && ptpLog.contains("pid=0x0d95"))
            assertTrue("Missing interface classes: $ptpLog", ptpLog.contains("iface_classes=8"))
            assertFalse("Raw serial must never leak into diagnostic zip", ptpLog.contains(rawSerial))
        }
}
