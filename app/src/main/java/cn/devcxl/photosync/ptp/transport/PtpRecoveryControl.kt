package cn.devcxl.photosync.ptp.transport

import kotlinx.coroutines.CancellationException

import cn.devcxl.photosync.ptp.protocol.PtpStatus

/**
 * Minimal USB Still Image Capture control primitives for an interrupted transaction.
 *
 * It does not reset the device, drain Bulk-IN or touch sessions; `UsbPtpTransport` coordinates
 * those. Only a real PIMA transaction id is accepted: `null` or reserved `0xFFFFFFFF` return
 * [RecoveryResult.Unavailable] without touching the device, because there is no transaction to
 * cancel. A negative control result is also unavailable, not proof of missing support: Android
 * cannot distinguish timeout, disconnect and STALL. Blocking and not thread-safe.
 */
internal class PtpRecoveryControl(
    private val controlTransfer: PtpControlTransfer,
    private val delay: (Long) -> Unit = { millis -> Thread.sleep(millis) },
) {
    /**
     * Sends Cancel Request (`0x64`) with `0x4001` + [transactionId], little-endian (SIC §5.2.1.2).
     * A negative control result is [RecoveryResult.Unavailable]: Android cannot tell timeout,
     * disconnect and STALL apart, so it is not evidence that cancel is unsupported.
     */
    fun sendCancel(transactionId: Int?): RecoveryResult {
        if (transactionId == null || transactionId == UNKNOWN_TRANSACTION_ID) {
            return RecoveryResult.Unavailable
        }
        val payload = cancelPayload(transactionId)
        val result = try {
            controlTransfer.transfer(
                requestType = REQUEST_TYPE_OUT,
                request = REQUEST_CANCEL,
                buffer = payload,
                length = payload.size,
                timeoutMs = CONTROL_TIMEOUT_MS,
            )
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return RecoveryResult.Error("CancelRequest failed", e)
        }
        return when {
            result < 0 -> RecoveryResult.Unavailable
            result != payload.size -> RecoveryResult.Error("CancelRequest wrote $result of ${payload.size} bytes")
            else -> RecoveryResult.Ready
        }
    }

    /**
     * Reads Get Device Status (`0x67`) once: `wLength`, code, then optional 32-bit parameters.
     * A declared length outside `4..received` or not 32-bit aligned is [DeviceStatus.Error].
     * A negative control result is [DeviceStatus.Unavailable] for the same ambiguity: timeout,
     * disconnect or STALL, not proof that the request is unsupported.
     */
    fun getDeviceStatus(): DeviceStatus {
        val buffer = ByteArray(STATUS_BYTES)
        val received = try {
            controlTransfer.transfer(
                requestType = REQUEST_TYPE_IN,
                request = REQUEST_GET_DEVICE_STATUS,
                buffer = buffer,
                length = buffer.size,
                timeoutMs = CONTROL_TIMEOUT_MS,
            )
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return DeviceStatus.Error("GetDeviceStatus failed", e)
        }
        if (received < 0) {
            return DeviceStatus.Unavailable
        }
        if (received < STATUS_HEADER_BYTES || received > buffer.size) {
            return DeviceStatus.Error("bad status read: $received bytes")
        }
        val declaredLength = leU16(buffer, 0)
        val code = leU16(buffer, 2)
        if (declaredLength < STATUS_HEADER_BYTES ||
            declaredLength > received ||
            (declaredLength - STATUS_HEADER_BYTES) % 4 != 0
        ) {
            return DeviceStatus.Error("bad status length: declared=$declaredLength, received=$received")
        }
        val endpoints = if (code != PtpStatus.OK && code != PtpStatus.DEVICE_BUSY) {
            parseStalledEndpoints(buffer, declaredLength)
        } else {
            emptyList()
        }
        return DeviceStatus.Code(code, endpoints)
    }

    /**
     * Polls until `OK` (0x2001), at most 20 times (2 s total).
     *
     * `DEVICE_BUSY` (0x2019) continues polling. If the camera reports stalled endpoint addresses
     * (such as `0x201F Transaction_Cancelled` with endpoint parameters per USB SIC 1.0 §7.2.1.1),
     * [onStalledEndpoints] is invoked to clear only those halted pipes and polling continues for
     * `OK`. Every other code, malformed payload, unavailable control call or exception stops
     * without claiming success.
     */
    fun pollUntilReady(onStalledEndpoints: ((List<Int>) -> Unit)? = null): StatusPollReport {
        val observedStalled = LinkedHashSet<Int>()
        val observedCodes = mutableListOf<Int>()
        var polls = 0
        for (attempt in 0 until POLL_ATTEMPTS) {
            if (attempt > 0) sleepPollInterval()
            polls++
            val terminal = evaluatePollStep(getDeviceStatus(), observedCodes, observedStalled, onStalledEndpoints)
            if (terminal != null) {
                return StatusPollReport(
                    result = terminal,
                    polls = polls,
                    lastCode = observedCodes.lastOrNull(),
                    observedCodes = observedCodes,
                    stalledEndpoints = observedStalled.toList()
                )
            }
        }
        return StatusPollReport(
            result = RecoveryResult.BusyTimeout,
            polls = polls,
            lastCode = observedCodes.lastOrNull(),
            observedCodes = observedCodes,
            stalledEndpoints = observedStalled.toList()
        )
    }

    /** Convenience wrapper returning only the terminal [RecoveryResult]. */
    fun awaitReady(): RecoveryResult = pollUntilReady().result

    private fun evaluatePollStep(
        status: DeviceStatus,
        observedCodes: MutableList<Int>,
        observedStalled: LinkedHashSet<Int>,
        onStalledEndpoints: ((List<Int>) -> Unit)?,
    ): RecoveryResult? = when (status) {
        is DeviceStatus.Code -> {
            if (observedCodes.lastOrNull() != status.code) observedCodes += status.code
            val newlyReported = status.stalledEndpoints.filter { observedStalled.add(it) }
            if (newlyReported.isNotEmpty() && onStalledEndpoints != null) {
                onStalledEndpoints(newlyReported)
            }
            when {
                status.code == PtpStatus.OK -> RecoveryResult.Ready
                status.code == PtpStatus.DEVICE_BUSY -> null
                newlyReported.isNotEmpty() && onStalledEndpoints != null -> null
                else -> RecoveryResult.Error("device status 0x%04x".format(status.code), fatal = false)
            }
        }
        DeviceStatus.Unavailable -> RecoveryResult.Unavailable
        is DeviceStatus.Error -> RecoveryResult.Error(status.detail, status.cause, fatal = status.cause != null)
    }

    private fun sleepPollInterval() {
        try {
            delay(POLL_INTERVAL_MS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        }
    }

    private fun parseStalledEndpoints(buffer: ByteArray, declaredLength: Int): List<Int> {
        if (declaredLength <= STATUS_HEADER_BYTES) return emptyList()
        val endpoints = mutableListOf<Int>()
        var offset = STATUS_HEADER_BYTES
        while (offset + 4 <= declaredLength) {
            val raw = (buffer[offset].toInt() and 0xff) or
                ((buffer[offset + 1].toInt() and 0xff) shl 8) or
                ((buffer[offset + 2].toInt() and 0xff) shl 16) or
                ((buffer[offset + 3].toInt() and 0xff) shl 24)
            // USB SIC 1.0 §5.2.4.2 encodes a USB endpoint address (bits 0..3 non-zero endpoint
            // number, bit 7 direction) in a 32-bit parameter; reject non-endpoint 32-bit values.
            val upperZero = (raw ushr 8) == 0
            val reservedBitsZero = (raw and 0x70) == 0
            val endpointNumber = raw and 0x0f
            if (upperZero && reservedBitsZero && endpointNumber != 0 && raw !in endpoints) {
                endpoints += raw
            }
            offset += 4
        }
        return endpoints
    }

    private fun cancelPayload(transactionId: Int): ByteArray = byteArrayOf(
        (CANCELLATION_CODE and 0xff).toByte(),
        ((CANCELLATION_CODE ushr 8) and 0xff).toByte(),
        transactionId.toByte(),
        (transactionId ushr 8).toByte(),
        (transactionId ushr 16).toByte(),
        (transactionId ushr 24).toByte(),
    )

    private fun leU16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

    private companion object {
        const val REQUEST_TYPE_OUT = 0x21
        const val REQUEST_TYPE_IN = 0xA1
        const val REQUEST_CANCEL = 0x64
        const val REQUEST_GET_DEVICE_STATUS = 0x67
        const val CANCELLATION_CODE = 0x4001
        const val UNKNOWN_TRANSACTION_ID = -1
        const val STATUS_BYTES = 16
        const val STATUS_HEADER_BYTES = 4
        const val CONTROL_TIMEOUT_MS = 500
        const val POLL_ATTEMPTS = 20
        const val POLL_INTERVAL_MS = 100L
    }
}

/** Outcome of one [PtpRecoveryControl.pollUntilReady] cycle with diagnostic metadata. */
internal data class StatusPollReport(
    val result: RecoveryResult,
    val polls: Int,
    val lastCode: Int?,
    val observedCodes: List<Int>,
    val stalledEndpoints: List<Int>,
)

/** Smallest result set the production path acts on. */
internal sealed interface RecoveryResult {
    /** Cancel accepted, or the device reported OK. */
    data object Ready : RecoveryResult

    data object BusyTimeout : RecoveryResult // still busy after every poll

    /** No usable id, or a negative control result: timeout, disconnect or STALL, not "unsupported". */
    data object Unavailable : RecoveryResult

    data class Error(
        val detail: String,
        val cause: Throwable? = null,
        val fatal: Boolean = cause != null,
    ) : RecoveryResult
}

/** One Get Device Status read. */
internal sealed interface DeviceStatus {
    data class Code(val code: Int, val stalledEndpoints: List<Int> = emptyList()) : DeviceStatus

    /** The status read failed (timeout, disconnect or STALL), not proof of missing support. */
    data object Unavailable : DeviceStatus

    data class Error(val detail: String, val cause: Throwable? = null) : DeviceStatus
}

/**
 * Injected class-specific transfer. The adapter supplies `wValue = 0`, the PTP interface's
 * `wIndex` and buffer offset `0`, then returns Android's `controlTransfer` result unchanged.
 */
internal fun interface PtpControlTransfer {
    /** @return bytes received for IN, non-negative on OUT, negative on timeout, disconnect or STALL */
    fun transfer(
        requestType: Int,
        request: Int,
        buffer: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): Int
}
