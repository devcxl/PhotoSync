package cn.devcxl.photosync.ptp.camera

import java.util.Locale

import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.protocol.PtpDeviceException
import cn.devcxl.photosync.ptp.protocol.PtpDeviceInfo
import cn.devcxl.photosync.ptp.protocol.PtpException
import cn.devcxl.photosync.ptp.protocol.PtpProtocolException
import cn.devcxl.photosync.ptp.protocol.PtpStatus
import cn.devcxl.photosync.ptp.protocol.PtpTransportException
import cn.devcxl.photosync.ptp.transport.PtpTransport
import kotlinx.coroutines.delay
import timber.log.Timber

/**
 * Brings a freshly opened USB link up to the point where it can carry a PTP session:
 * reset the device, let it settle, and read its device info.
 *
 * Kept out of [PtpCamera] because the handshake is a bounded retry policy of its own. A camera
 * left mid-transfer may return an invalid frame, a transport error, or Device_Busy. When this
 * process has an unfinished transaction, recovery can cancel it with its actual id; the state of
 * a transaction left by a previous process remains unknown.
 *
 * The initializer owns no camera state. The camera hands over the link, the session whose
 * in-flight transaction id the cancel refers to, a reader for the device info, and a sink
 * the result is published to, so the recovery loop can run without reaching into the camera.
 */
internal class PtpCameraInitializer(
    private val transport: PtpTransport,
    private val session: PtpSession,
    private val readDeviceInfo: () -> PtpDeviceInfo,
    private val onDeviceInfo: (PtpDeviceInfo) -> Unit,
    private val diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
) {

    /**
     * Runs the connect handshake, making at most one attempt per entry in [settleDelaysMs].
     *
     * @throws PtpException when every attempt failed
     */
    suspend fun initialise(settleDelaysMs: LongArray = DEFAULT_SETTLE_DELAYS_MS) {
        var lastError: PtpException? = null
        val delays = if (settleDelaysMs.isNotEmpty()) settleDelaysMs else DEFAULT_SETTLE_DELAYS_MS
        for (attempt in delays.indices) {
            try {
                if (attempt == 0) {
                    transport.resetDevice()
                } else {
                    // Every retry resets again: a camera left busy by a killed process may ignore
                    // the first reset, and a plain GetDeviceInfo retry would stay busy forever.
                    // The id is this process's own in-flight transaction, never a guessed one.
                    transport.cancelAndResetDevice(session.inFlightTransactionId)
                }
                // Wait after reset or a completed DeviceBusy response, then flush late packets
                // before sending GetDeviceInfo (0x1001).
                val settleMs = delays[attempt]
                if (settleMs > 0L) {
                    delay(settleMs)
                }
                transport.drainPendingInput()
                val info = readDeviceInfo()
                onDeviceInfo(info)
                recordDeviceInfo(info)
                Timber.i(
                    "Connected to %s %s (fw %s, vendor extension 0x%04x, %d operations, %d events)",
                    info.manufacturer,
                    info.model,
                    info.deviceVersion,
                    info.vendorExtensionId,
                    info.operationsSupported.size,
                    info.eventsSupported.size,
                )
                return
            } catch (e: PtpProtocolException) {
                lastError = e
                diagnosticSink.record(
                    tag = "ptp",
                    event = "init_retry",
                    fields = mapOf(
                        "attempt" to attempt + 1,
                        "total" to delays.size,
                        "reason" to "framing"
                    ),
                    error = e
                )
                Timber.w(
                    e,
                    "GetDeviceInfo attempt %d/%d got unexpected framing; %s",
                    attempt + 1,
                    delays.size,
                    if (attempt + 1 < delays.size) "retrying after pipe recovery" else "no retries remain",
                )
            } catch (e: PtpTransportException) {
                lastError = e
                diagnosticSink.record(
                    tag = "ptp",
                    event = "init_retry",
                    fields = mapOf(
                        "attempt" to attempt + 1,
                        "total" to delays.size,
                        "reason" to "transport"
                    ),
                    error = e
                )
                Timber.w(
                    e,
                    "GetDeviceInfo attempt %d/%d transport failed; %s",
                    attempt + 1,
                    delays.size,
                    if (attempt + 1 < delays.size) "retrying after pipe recovery" else "no retries remain",
                )
            } catch (e: PtpDeviceException) {
                if (e.code != PtpStatus.DEVICE_BUSY) throw e
                lastError = e
                diagnosticSink.record(
                    tag = "ptp",
                    event = "init_retry",
                    fields = mapOf(
                        "attempt" to attempt + 1,
                        "total" to delays.size,
                        "reason" to "device_busy",
                        "code" to "0x%04x".format(Locale.US, e.code)
                    )
                )
                Timber.w(
                    "GetDeviceInfo attempt %d/%d: camera busy",
                    attempt + 1,
                    delays.size,
                )
            }
        }
        throw lastError ?: PtpProtocolException("GetDeviceInfo failed after ${delays.size} attempts")
    }

    private fun recordDeviceInfo(info: PtpDeviceInfo) {
        diagnosticSink.record(
            tag = "ptp",
            event = "device_info",
            fields = linkedMapOf(
                "manufacturer" to info.manufacturer,
                "model" to info.model,
                "fw" to info.deviceVersion,
                "serial" to diagnosticSink.sanitizer.fingerprintSerial(info.serialNumber),
                "standard_ver" to info.standardVersion,
                "vendor_ext" to "0x%08x".format(Locale.US, info.vendorExtensionId),
                "vendor_ext_ver" to info.vendorExtensionVersion,
                "vendor_ext_desc" to info.vendorExtensionDesc,
                "functional_mode" to info.functionalMode,
                "ops_count" to info.operationsSupported.size,
                "ops" to formatHexSet(info.operationsSupported),
                "events_count" to info.eventsSupported.size,
                "events" to formatHexSet(info.eventsSupported),
                "props_count" to info.devicePropertiesSupported.size,
                "props" to formatHexSet(info.devicePropertiesSupported),
                "capture_formats" to formatHexSet(info.captureFormats),
                "image_formats" to formatHexSet(info.imageFormats),
            )
        )
    }

    private fun formatHexSet(codes: Set<Int>): String =
        if (codes.isEmpty()) "none" else codes.sorted().joinToString(",") { "0x%04x".format(Locale.US, it) }

    internal companion object {
        /**
         * One attempt right after the reset plus four retries. The tail is deliberately longer:
         * after the app process is killed mid-transfer, a camera can spend seconds abandoning the
         * old transaction before it answers GetDeviceInfo again.
         */
        val DEFAULT_SETTLE_DELAYS_MS: LongArray
            get() = longArrayOf(300L, 700L, 1200L, 2000L, 3000L)
    }
}
