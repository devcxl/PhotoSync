package cn.devcxl.photosync.ptp.transport

import cn.devcxl.photosync.ptp.protocol.PtpStatus
import cn.devcxl.photosync.ptp.protocol.PtpTransportException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam under test: [PtpUsbRecovery], driven through real [PtpRecoveryControl] logic over a
 * scripted control transfer. Verifies the USB step order and every terminal outcome.
 */
class PtpUsbRecoveryTest {

    private val events = mutableListOf<String>()
    private val control = ScriptedControl(events)

    @Test
    fun shouldDrainResetPollAndDrainWithoutBlindClearHalt_whenResetStatusIsOk() {
        control.statuses += StatusReply(PtpStatus.OK)

        recovery().resetDevice()

        assertEquals(listOf("drain", "reset", "status", "drain"), events)
    }

    @Test
    fun shouldClearOnlyReportedStalledEndpoints_whenStatusReportsHaltedPipes() {
        control.statuses += StatusReply(0x201F, intArrayOf(0x81, 0x02))
        control.statuses += StatusReply(PtpStatus.OK)

        recovery().resetDevice()

        assertEquals(
            listOf("drain", "reset", "status", "clear:0x81", "clear:0x02", "status", "drain"),
            events,
        )
    }

    @Test
    fun shouldCancelPollThenReset_whenTransactionIdIsKnown() {
        control.statuses += StatusReply(PtpStatus.DEVICE_BUSY)
        control.statuses += StatusReply(PtpStatus.OK)
        control.statuses += StatusReply(PtpStatus.OK)

        recovery().cancelAndResetDevice(0x2A)

        assertEquals(listOf(0x2A), control.cancelledIds)
        assertEquals(
            listOf(
                "drain", "cancel:0x2a", "status", "status", "drain",
                "reset", "status", "drain",
            ),
            events,
        )
    }

    @Test
    fun shouldNotSendCancel_whenTransactionIdIsUnknown() {
        control.statuses += StatusReply(PtpStatus.OK)

        recovery().cancelAndResetDevice(null)

        assertTrue(control.cancelledIds.isEmpty())
        assertEquals(listOf("drain", "reset", "status", "drain"), events)
    }

    @Test
    fun shouldFail_whenDeviceStaysBusyAfterReset() {
        control.defaultStatus = StatusReply(PtpStatus.DEVICE_BUSY)

        assertThrows(PtpTransportException::class.java) { recovery().resetDevice() }

        assertEquals(20, control.statusCalls)
        assertEquals(listOf("drain", "reset") + List(20) { "status" }, events)
    }

    @Test
    fun shouldStillReset_whenDeviceStatusIsErrorDuringCancel() {
        control.statuses += StatusReply(0x201F)
        control.statuses += StatusReply(PtpStatus.OK)

        recovery().cancelAndResetDevice(7)

        assertEquals(
            listOf("drain", "cancel:0x07", "status", "drain", "reset", "status", "drain"),
            events,
        )
    }

    @Test
    fun shouldDegradeAndProceed_whenResetStatusReturnsNonStandardCodeWithoutStalledEndpoints() {
        control.statuses += StatusReply(0x201F)

        recovery().resetDevice()

        assertEquals(listOf("drain", "reset", "status", "drain"), events)
    }

    @Test
    fun shouldProceedWithFallback_whenStatusIsUnavailableAfterReset() {
        control.statusResult = -1

        recovery().resetDevice()

        assertEquals(listOf("drain", "reset", "status", "drain"), events)
    }

    @Test
    fun shouldPreserveStatusException_whenResetStatusRequestThrows() {
        val boom = IllegalStateException("synthetic")
        control.throwOnStatus = boom

        val error = assertThrows(PtpTransportException::class.java) { recovery().resetDevice() }

        assertSame(boom, error.cause)
    }

    private fun recovery(): PtpUsbRecovery = PtpUsbRecovery(
        recoveryControl = PtpRecoveryControl(control) { },
        drain = { events += "drain" },
        reset = { events += "reset" },
        clearHalt = { ep ->
            events += "clear:0x%02x".format(ep)
            0
        },
    )
}

private data class StatusReply(val code: Int, val endpoints: IntArray = IntArray(0))

private class ScriptedControl(private val events: MutableList<String>) : PtpControlTransfer {
    val statuses = ArrayDeque<StatusReply>()
    val cancelledIds = mutableListOf<Int>()
    var defaultStatus = StatusReply(PtpStatus.OK)
    var statusResult = 0
    var throwOnStatus: Throwable? = null
    var statusCalls = 0

    override fun transfer(
        requestType: Int,
        request: Int,
        buffer: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): Int = when (request) {
        0x64 -> {
            val id = (buffer[2].toInt() and 0xff) or
                ((buffer[3].toInt() and 0xff) shl 8) or
                ((buffer[4].toInt() and 0xff) shl 16) or
                ((buffer[5].toInt() and 0xff) shl 24)
            cancelledIds += id
            events += "cancel:0x%02x".format(id)
            CANCEL_PAYLOAD_BYTES
        }
        0x67 -> {
            statusCalls++
            events += "status"
            throwOnStatus?.let { throw it }
            if (statusResult < 0) {
                statusResult
            } else {
                val reply = statuses.removeFirstOrNull() ?: defaultStatus
                writeStatus(buffer, reply)
            }
        }
        else -> -1
    }

    private fun writeStatus(buffer: ByteArray, reply: StatusReply): Int {
        val totalLength = 4 + reply.endpoints.size * 4
        buffer[0] = (totalLength and 0xff).toByte()
        buffer[1] = ((totalLength ushr 8) and 0xff).toByte()
        buffer[2] = (reply.code and 0xff).toByte()
        buffer[3] = ((reply.code ushr 8) and 0xff).toByte()
        reply.endpoints.forEachIndexed { idx, ep ->
            val offset = 4 + idx * 4
            buffer[offset] = (ep and 0xff).toByte()
            buffer[offset + 1] = ((ep ushr 8) and 0xff).toByte()
            buffer[offset + 2] = ((ep ushr 16) and 0xff).toByte()
            buffer[offset + 3] = ((ep ushr 24) and 0xff).toByte()
        }
        return totalLength
    }

    private companion object {
        const val CANCEL_PAYLOAD_BYTES = 6
    }
}
