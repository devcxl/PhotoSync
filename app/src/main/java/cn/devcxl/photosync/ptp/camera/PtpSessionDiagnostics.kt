package cn.devcxl.photosync.ptp.camera

import java.util.Locale

import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.protocol.PtpResponsePacket

/** Holds metadata of an active streaming PTP data phase so `finishData` / `abortStream` can log it. */
internal data class InFlightStream(
    val opcode: Int,
    val tid: Int,
    val params: IntArray,
    val declaredBytes: Int,
    val startedNs: Long
)

/** Formats PTP transaction success and error records onto [PtpDiagnosticSink]. */
internal class PtpSessionDiagnostics(
    private val sink: PtpDiagnosticSink
) {

    fun recordTransaction(
        opcode: Int,
        tid: Int,
        params: IntArray,
        declaredBytes: Int?,
        actualBytes: Int?,
        response: PtpResponsePacket,
        startedNs: Long,
        suppressOk: Boolean
    ) {
        if (suppressOk && response.isOk) return
        val fields = linkedMapOf<String, Any?>(
            "op" to formatOpcode(opcode),
            "tid" to tid,
            "code" to formatOpcode(response.code),
            "ms" to elapsedMs(startedNs)
        )
        if (params.isNotEmpty()) fields["req_params"] = formatParams(params)
        if (declaredBytes != null) fields["data_bytes"] = declaredBytes
        if (actualBytes != null && actualBytes != declaredBytes) fields["actual_bytes"] = actualBytes
        if (response.params.isNotEmpty()) fields["resp_params"] = formatParams(response.params)
        sink.record(tag = "ptp", event = "tx", fields = fields)
    }

    fun recordError(
        opcode: Int,
        tid: Int,
        params: IntArray,
        startedNs: Long,
        error: Throwable,
        declaredBytes: Int? = null,
        actualBytes: Int? = null
    ) {
        val fields = linkedMapOf<String, Any?>(
            "op" to formatOpcode(opcode),
            "tid" to tid,
            "ms" to elapsedMs(startedNs)
        )
        if (params.isNotEmpty()) fields["req_params"] = formatParams(params)
        if (declaredBytes != null) fields["data_bytes"] = declaredBytes
        if (actualBytes != null) fields["actual_bytes"] = actualBytes
        sink.record(tag = "ptp", event = "tx_error", fields = fields, error = error)
    }

    private fun formatOpcode(code: Int): String = "0x%04x".format(Locale.US, code)

    private fun formatParams(values: IntArray): String =
        values.joinToString(",") { "0x%08x".format(Locale.US, it) }

    private fun elapsedMs(startedNs: Long): Long =
        ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
}
