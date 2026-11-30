package cn.devcxl.photosync.ptp.camera

import java.util.Locale

import kotlinx.coroutines.delay
import timber.log.Timber

import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.protocol.PtpDeviceException
import cn.devcxl.photosync.ptp.protocol.PtpDeviceInfo
import cn.devcxl.photosync.ptp.protocol.PtpException
import cn.devcxl.photosync.ptp.protocol.PtpProtocolException
import cn.devcxl.photosync.ptp.protocol.PtpStatus
import cn.devcxl.photosync.ptp.protocol.PtpTransportException
import cn.devcxl.photosync.ptp.transport.PtpTransport

/**
 * Brings a freshly opened USB link up to the point where it can carry a PTP session:
 * reset the device, let it settle, and read its device info.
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
            val failure = runAttempt(attempt, delays.size, delays[attempt])
            if (failure == null) return
            lastError = failure
        }
        throw lastError ?: PtpProtocolException("GetDeviceInfo failed after ${delays.size} attempts")
    }

    private suspend fun runAttempt(attempt: Int, total: Int, settleMs: Long): PtpException? = try {
        val isProbe = attempt == 0
        val attemptFields = linkedMapOf<String, Any?>(
            "attempt" to attempt + 1,
            "total" to total,
            "phase" to if (isProbe) "probe" else "recovery",
        )
        if (!isProbe) {
            attemptFields["settle_ms"] = settleMs
        }
        diagnosticSink.record(tag = "ptp", event = "init_attempt", fields = attemptFields)
        if (!isProbe) {
            transport.cancelAndResetDevice(session.inFlightTransactionId)
            if (settleMs > 0L) delay(settleMs)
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
        null
    } catch (e: PtpProtocolException) {
        logRetry(attempt, total, "framing", e)
        e
    } catch (e: PtpTransportException) {
        logRetry(attempt, total, "transport", e)
        e
    } catch (e: PtpDeviceException) {
        if (e.code != PtpStatus.DEVICE_BUSY) throw e
        logRetry(attempt, total, "device_busy", e, code = e.code)
        e
    }

    private fun logRetry(attempt: Int, total: Int, reason: String, error: PtpException, code: Int? = null) {
        val fields = linkedMapOf<String, Any?>(
            "attempt" to attempt + 1,
            "total" to total,
            "reason" to reason
        )
        if (code != null) fields["code"] = "0x%04x".format(Locale.US, code)
        diagnosticSink.record(tag = "ptp", event = "init_retry", fields = fields, error = error)
        val suffix = if (attempt + 1 < total) "retrying after pipe recovery" else "no retries remain"
        Timber.w(error, "GetDeviceInfo attempt %d/%d (%s); %s", attempt + 1, total, reason, suffix)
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
         * One non-invasive initial probe (no reset or settle delay) followed by four recovery
         * retries with increasing settle delays for cameras recovering from a killed host process.
         */
        val DEFAULT_SETTLE_DELAYS_MS: LongArray
            get() = longArrayOf(0L, 300L, 700L, 1200L, 2000L)
    }
}
