package cn.devcxl.photosync.ptp.transport

import java.util.Locale

import timber.log.Timber

import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.protocol.PtpTransportException

/**
 * Orders the USB-level recovery steps for an interrupted PTP pipe.
 *
 * The sequence is: drain Bulk-IN, optionally send a `CancelRequest`, issue the class-specific
 * device reset, poll `GetDeviceStatus` (clearing endpoint halts only for endpoints the device
 * explicitly reports as stalled), then drain again. The USB primitives are injected, so the
 * orchestration is testable on the JVM.
 *
 * Blocking and not thread-safe, like [PtpTransport].
 */
internal class PtpUsbRecovery(
    private val recoveryControl: PtpRecoveryControl,
    private val drain: () -> Unit,
    private val reset: () -> Unit,
    private val clearHalt: (endpointAddress: Int) -> Int?,
    private val diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
) {
    /** Full reset of a wedged pipe, without a transaction id to cancel. */
    fun resetDevice() {
        diagnosticSink.record("usb", "recovery_reset_start")
        drain()
        reset()
        awaitDeviceReady(operation = "reset", failWhenBusy = true, failOnException = true)
        drain()
    }

    /**
     * Cancels [transactionId] when it is known, then resets anyway.
     *
     * A reserved or unknown id means no cancel request is sent: the transaction is not guessed
     * and the result is [RecoveryResult.Unavailable]. Every cancel outcome except
     * [RecoveryResult.BusyTimeout] still proceeds to the reset, which is what actually clears
     * the pipe; a device-status failure at that point is reported only and does not hide the
     * later reset.
     */
    fun cancelAndResetDevice(transactionId: Int?) {
        diagnosticSink.record(
            tag = "usb",
            event = "recovery_cancel_reset_start",
            fields = mapOf("tid" to (transactionId ?: "unknown"))
        )
        drain()
        when (val result = recoveryControl.sendCancel(transactionId)) {
            RecoveryResult.Ready -> {
                diagnosticSink.record("usb", "recovery_cancel", mapOf("outcome" to "ready"))
                // SIC §7.2.1.1 requires polling status while cancellation is in progress.
                awaitDeviceReady(operation = "cancel", failWhenBusy = false, failOnException = false)
                drain()
            }
            RecoveryResult.Unavailable -> {
                diagnosticSink.record("usb", "recovery_cancel", mapOf("outcome" to "unavailable"))
                Timber.w(
                    "PTP CancelRequest unavailable (timeout, disconnect, STALL or unknown " +
                        "transaction id); resetting device",
                )
            }
            is RecoveryResult.Error -> {
                diagnosticSink.record(
                    tag = "usb",
                    event = "recovery_cancel",
                    fields = mapOf("outcome" to "error", "detail" to result.detail),
                    error = result.cause
                )
                Timber.w(result.cause, "PTP CancelRequest failed: %s; resetting device", result.detail)
            }
            RecoveryResult.BusyTimeout -> error("CancelRequest does not poll device status")
        }
        reset()
        awaitDeviceReady(operation = "reset", failWhenBusy = true, failOnException = true)
        drain()
    }

    /**
     * Polls `GetDeviceStatus (0x67)` until `OK`, issuing targeted `ClearHalt` only for endpoints
     * the device explicitly reports as stalled.
     *
     * After a reset, a device that stays `DEVICE_BUSY` through the entire 2-second poll window or
     * throws an unexpected exception aborts the attempt. An unavailable status or a non-standard
     * status code without a thrown cause logs diagnostics and degrades cleanly into the caller's
     * bounded retry instead of aborting before `GetDeviceInfo` can be tried.
     */
    private fun awaitDeviceReady(operation: String, failWhenBusy: Boolean, failOnException: Boolean) {
        val report = recoveryControl.pollUntilReady { stalledEndpoints ->
            stalledEndpoints.forEach(::clearReportedEndpointHalt)
        }
        val fields = linkedMapOf<String, Any?>(
            "op" to operation,
            "polls" to report.polls,
        )
        if (report.observedCodes.isNotEmpty()) {
            fields["codes"] = report.observedCodes.joinToString(",") { "0x%04x".format(Locale.US, it) }
        }
        report.lastCode?.let { fields["last_code"] = "0x%04x".format(Locale.US, it) }
        if (report.stalledEndpoints.isNotEmpty()) {
            fields["stalled_eps"] = report.stalledEndpoints.joinToString(",") { "0x%02x".format(Locale.US, it) }
        }
        when (val status = report.result) {
            RecoveryResult.Ready -> {
                fields["outcome"] = "ready"
                diagnosticSink.record("usb", "recovery_status", fields)
                Timber.d("PTP device ready after %s (%d polls)", operation, report.polls)
            }
            RecoveryResult.BusyTimeout -> {
                fields["outcome"] = "busy_timeout"
                diagnosticSink.record("usb", "recovery_status", fields)
                Timber.w("PTP device remained busy after %s (%d polls)", operation, report.polls)
                if (failWhenBusy) throw PtpTransportException("PTP device remained busy after $operation")
            }
            RecoveryResult.Unavailable -> {
                fields["outcome"] = "unavailable"
                diagnosticSink.record("usb", "recovery_status", fields)
                Timber.w(
                    "PTP device status unavailable after %s (timeout, disconnect or STALL); " +
                        "proceeding with bounded retry",
                    operation,
                )
            }
            is RecoveryResult.Error -> {
                fields["outcome"] = if (status.fatal) "error" else "non_standard_degraded"
                fields["detail"] = status.detail
                diagnosticSink.record(tag = "usb", event = "recovery_status", fields = fields, error = status.cause)
                Timber.w(status.cause, "PTP device status after %s: %s", operation, status.detail)
                if (failOnException && status.fatal) {
                    throw PtpTransportException(
                        "PTP device reported an error after $operation: ${status.detail}",
                        status.cause,
                    )
                }
            }
        }
    }

    private fun clearReportedEndpointHalt(endpointAddress: Int) {
        val epHex = "0x%02x".format(Locale.US, endpointAddress)
        try {
            val result = clearHalt(endpointAddress)
            if (result == null) {
                diagnosticSink.record("usb", "clear_halt_ignored", mapOf("ep" to epHex))
            } else {
                diagnosticSink.record("usb", "clear_halt", mapOf("ep" to epHex, "result" to result))
                if (result < 0) Timber.w("PTP clear endpoint halt on %s failed (result=%d)", epHex, result)
            }
        } catch (error: RuntimeException) {
            diagnosticSink.record(tag = "usb", event = "clear_halt", fields = mapOf("ep" to epHex), error = error)
            Timber.w(error, "PTP clear endpoint halt on %s failed", epHex)
        }
    }
}
