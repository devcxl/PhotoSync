package cn.devcxl.photosync.ptp.diagnostics

import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Formats whitelisted environment snapshots and packages the `.zip` diagnostic report containing
 * `environment.txt` and `ptp-log.txt`.
 */
class DiagnosticReportBundler(
    private val sanitizer: DiagnosticSanitizer
) {

    /** Renders `environment.txt` from [snapshot] with every identifier and path sanitized. */
    fun formatEnvironmentText(snapshot: DiagnosticEnvironmentSnapshot): String = buildString {
        appendLine("# PhotoSync USB/PTP Diagnostic Report")
        appendLine("generated_at_utc=${sanitizer.sanitizeValue(snapshot.generatedAtUtc)}")
        appendLine("app_version=${sanitizer.sanitizePathText(snapshot.appVersionName)} (${snapshot.appVersionCode})")
        appendLine("build_type=${sanitizer.sanitizeValue(snapshot.buildType)}")
        appendLine("android=${sanitizer.sanitizePathText(snapshot.androidRelease)} (API ${snapshot.androidSdkInt})")
        appendLine(
            "device=${sanitizer.sanitizePathText(snapshot.deviceManufacturer)} " +
                sanitizer.sanitizePathText(snapshot.deviceModel)
        )
        appendLine("abi=${sanitizer.sanitizeValue(snapshot.primaryAbi)}")
        appendLine("libraw=${sanitizer.sanitizeValue(snapshot.libRawVersion)}")
        appendLine()
        appendLine("# Tether Settings (Whitelisted)")
        appendLine("auto_follow=${snapshot.autoFollowEnabled}")
        appendLine("delete_on_camera=${snapshot.deleteOnCamera}")
        appendLine("keep_screen_on=${snapshot.keepScreenOn}")
        appendLine("live_preset_enabled=${snapshot.livePresetEnabled}")
        appendLine("live_preset_apply_ai=${snapshot.livePresetApplyAi}")
        appendLine()
        appendLine("# Mounted USB Devices (${snapshot.usbDevices.size})")
        if (snapshot.usbDevices.isEmpty()) {
            appendLine("none")
        } else {
            snapshot.usbDevices.forEachIndexed { index, device ->
                appendUsbDevice(index, device)
            }
        }
    }

    /**
     * Writes a UTF-8 `.zip` diagnostic bundle with `environment.txt` and `ptp-log.txt` into
     * [output].
     */
    fun writeZip(
        output: OutputStream,
        snapshot: DiagnosticEnvironmentSnapshot,
        logContentProvider: () -> String?
    ) {
        val envText = formatEnvironmentText(snapshot)
        val rawLog = logContentProvider()
        val logText = if (rawLog.isNullOrBlank()) EMPTY_LOG_PLACEHOLDER else rawLog
        ZipOutputStream(output).use { zip ->
            writeUtf8Entry(zip, ENTRY_ENVIRONMENT, envText)
            writeUtf8Entry(zip, ENTRY_PTP_LOG, logText)
        }
    }

    private fun StringBuilder.appendUsbDevice(index: Int, device: UsbDeviceSnapshot) {
        val serialToken = when {
            !device.hasPermission -> DiagnosticSanitizer.SERIAL_UNPRIVILEGED
            else -> sanitizer.fingerprintSerial(device.serialNumber)
        }
        appendLine(
            "device[$index] bus=${sanitizer.sanitizeUsbBusName(device.busName)} " +
                "vid=0x%04x pid=0x%04x bcd=%s class=%d/%d/%d ".format(
                    Locale.US,
                    device.vendorId,
                    device.productId,
                    sanitizer.sanitizeValue(device.bcdVersion),
                    device.deviceClass,
                    device.deviceSubclass,
                    device.deviceProtocol
                ) +
                "manufacturer=${sanitizer.sanitizeValue(device.manufacturerName)} " +
                "product=${sanitizer.sanitizeValue(device.productName)} " +
                "has_permission=${device.hasPermission} " +
                "supported_camera=${device.isSupportedCamera} " +
                "serial=$serialToken"
        )
        device.interfaces.forEach { iface ->
            appendLine(
                "  interface id=${iface.id} class=${iface.interfaceClass}/" +
                    "${iface.interfaceSubclass}/${iface.interfaceProtocol} " +
                    "endpoints=${iface.endpoints.size}"
            )
            iface.endpoints.forEach { ep ->
                appendLine(
                    "    endpoint addr=0x%02x dir=%s type=%s max_packet=%d".format(
                        Locale.US,
                        ep.address,
                        sanitizer.sanitizeValue(ep.direction),
                        sanitizer.sanitizeValue(ep.type),
                        ep.maxPacketSize
                    )
                )
            }
        }
    }

    private fun writeUtf8Entry(zip: ZipOutputStream, name: String, content: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(content.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    companion object {
        const val MIME_ZIP = "application/zip"
        const val ENTRY_ENVIRONMENT = "environment.txt"
        const val ENTRY_PTP_LOG = "ptp-log.txt"
        const val EMPTY_LOG_PLACEHOLDER = "# No historical USB/PTP session logs recorded yet.\n"

        /** Builds the suggested `.zip` archive filename for SAF and share flows. */
        fun defaultArchiveFileName(versionName: String, timestamp: String = currentTimestamp()): String {
            val safeVersion = versionName
                .trim()
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .ifEmpty { "unknown" }
            return "photosync-ptp-diag-$safeVersion-$timestamp.zip"
        }

        /** Formats [now] as `yyyyMMdd-HHmmss` in UTC for deterministic archive filenames. */
        fun currentTimestamp(now: Date = Date()): String =
            SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(now)

        /** Formats [now] as ISO-8601 UTC timestamp (`yyyy-MM-dd'T'HH:mm:ss'Z'`). */
        fun currentIsoUtc(now: Date = Date()): String =
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(now)
    }
}
