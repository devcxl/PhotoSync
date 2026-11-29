package cn.devcxl.photosync.ptp.diagnostics

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam under test: [DiagnosticSanitizer] and [DiagnosticReportBundler] — the pure-JVM boundary that
 * sanitizes hardware identifiers/paths and emits the downloadable `.zip` diagnostic bundle.
 */
class DiagnosticReportBundlerTest {

    @Test
    fun shouldBundleWhitelistedEnvironmentAndAllUsbDevicesIntoZip_whenNoHistoryExists() {
        val saltStore = InMemoryDiagnosticSaltStore("fixed-install-salt")
        val sanitizer = DiagnosticSanitizer(saltStore)
        val bundler = DiagnosticReportBundler(sanitizer)
        val rawSerial = "PANASONIC-S5-987654321"

        val snapshot = DiagnosticEnvironmentSnapshot(
            appVersionName = "0.3.1",
            appVersionCode = 4L,
            buildType = "release",
            androidSdkInt = 35,
            androidRelease = "15",
            deviceManufacturer = "Xiaomi",
            deviceModel = "23043RP34C",
            primaryAbi = "arm64-v8a",
            libRawVersion = "0.21.2",
            autoFollowEnabled = true,
            deleteOnCamera = false,
            keepScreenOn = true,
            livePresetEnabled = true,
            livePresetApplyAi = false,
            usbDevices = listOf(
                UsbDeviceSnapshot(
                    busName = "/dev/bus/usb/001/002",
                    vendorId = 0x04DA,
                    productId = 0x2372,
                    bcdVersion = "2.9",
                    deviceClass = 0,
                    deviceSubclass = 0,
                    deviceProtocol = 0,
                    manufacturerName = "Panasonic",
                    productName = "DC-S5",
                    hasPermission = true,
                    isSupportedCamera = true,
                    serialNumber = rawSerial,
                    interfaces = listOf(
                        UsbInterfaceSnapshot(
                            id = 0,
                            interfaceClass = 6,
                            interfaceSubclass = 1,
                            interfaceProtocol = 1,
                            endpoints = listOf(
                                UsbEndpointSnapshot(0x82, "IN", "BULK", 512),
                                UsbEndpointSnapshot(0x01, "OUT", "BULK", 512),
                                UsbEndpointSnapshot(0x83, "IN", "INT", 64)
                            )
                        )
                    )
                ),
                UsbDeviceSnapshot(
                    busName = "/dev/bus/usb/001/003",
                    vendorId = 0x0781,
                    productId = 0x5583,
                    bcdVersion = "1.0",
                    deviceClass = 0,
                    deviceSubclass = 0,
                    deviceProtocol = 0,
                    manufacturerName = "SanDisk",
                    productName = "Ultra Fit",
                    hasPermission = false,
                    isSupportedCamera = false,
                    serialNumber = null,
                    interfaces = listOf(
                        UsbInterfaceSnapshot(
                            id = 0,
                            interfaceClass = 8,
                            interfaceSubclass = 6,
                            interfaceProtocol = 80,
                            endpoints = listOf(
                                UsbEndpointSnapshot(0x81, "IN", "BULK", 512),
                                UsbEndpointSnapshot(0x02, "OUT", "BULK", 512)
                            )
                        )
                    )
                )
            ),
            generatedAtUtc = "2026-11-30T14:30:22Z"
        )

        val zipBytes = ByteArrayOutputStream().also { out ->
            bundler.writeZip(out, snapshot) { null }
        }.toByteArray()

        val entries = unzipUtf8(zipBytes)
        assertEquals(setOf("environment.txt", "ptp-log.txt"), entries.keys)

        val env = entries.getValue("environment.txt")
        assertTrue(env.contains("app_version=0.3.1 (4)"))
        assertTrue(env.contains("android=15 (API 35)"))
        assertTrue(env.contains("device=Xiaomi 23043RP34C"))
        assertTrue(env.contains("abi=arm64-v8a"))
        assertTrue(env.contains("libraw=0.21.2"))
        assertTrue(env.contains("auto_follow=true"))
        assertTrue(env.contains("delete_on_camera=false"))
        assertTrue(env.contains("live_preset_apply_ai=false"))
        assertTrue(env.contains("vid=0x04da pid=0x2372"))
        assertTrue(env.contains("vid=0x0781 pid=0x5583"))
        assertTrue(env.contains("supported_camera=true"))
        assertTrue(env.contains("supported_camera=false"))
        assertTrue(env.contains("bus=usb/001/002"))
        assertTrue(env.contains("addr=0x82 dir=IN type=BULK max_packet=512"))
        assertFalse("Raw serial must never appear in environment.txt", env.contains(rawSerial))
        assertTrue(env.contains("serial=${sanitizer.fingerprintSerial(rawSerial)}"))
        assertTrue(env.contains("serial=unprivileged"))

        val log = entries.getValue("ptp-log.txt")
        assertTrue("Empty log bundle must state no history exists", log.contains("No historical"))
    }

    @Test
    fun shouldSanitizePathsFilenamesAndRotateSaltedSerialFingerprints() {
        val saltStore = InMemoryDiagnosticSaltStore("salt-alpha")
        val sanitizer = DiagnosticSanitizer(saltStore)

        val fp1 = sanitizer.fingerprintSerial("SN-00123456")
        val fp2 = sanitizer.fingerprintSerial("SN-00123456")
        assertEquals(fp1, fp2)
        assertTrue("Fingerprint must follow sn#<8hex> format: $fp1", Regex("^sn#[0-9a-f]{8}$").matches(fp1))
        assertFalse(fp1.contains("00123456"))

        saltStore.rotateSalt()
        val fpRotated = sanitizer.fingerprintSerial("SN-00123456")
        assertNotEquals("Rotating salt must unlink serial fingerprints", fp1, fpRotated)

        val sanitizedMessage = sanitizer.sanitizePathText(
            "Failed to open /data/user/0/cn.devcxl.photosync/cache/DSC_0099.ARW " +
                "and /storage/emulated/0/DCIM/ClientShoot/IMG.JPG on /dev/bus/usb/001/005"
        )
        assertFalse(sanitizedMessage.contains("/data/user"))
        assertFalse(sanitizedMessage.contains("/storage/emulated"))
        assertFalse(sanitizedMessage.contains("ClientShoot"))
        assertTrue(sanitizedMessage.contains("<path>"))
        assertTrue("USB bus path must remain diagnosable", sanitizedMessage.contains("usb/001/005"))

        assertEquals(".arw", sanitizer.sanitizeExtension("CLIENT_SECRET_0042.ARW"))
        assertEquals("none", sanitizer.sanitizeExtension("README"))
        assertEquals("none", sanitizer.sanitizeExtension(null))
    }

    @Test
    fun shouldFormatDefaultArchiveFileName_whenGivenVersionAndTimestamp() {
        val name = DiagnosticReportBundler.defaultArchiveFileName("0.3.1", "20261130-143022")
        assertEquals("photosync-ptp-diag-0.3.1-20261130-143022.zip", name)
    }

    private fun unzipUtf8(bytes: ByteArray): Map<String, String> {
        val result = linkedMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                result[entry.name] = zis.readBytes().toString(Charsets.UTF_8)
                zis.closeEntry()
            }
        }
        return result
    }
}
