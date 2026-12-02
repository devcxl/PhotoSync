package cn.devcxl.photosync.ptp.camera

import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.protocol.PtpContainer
import cn.devcxl.photosync.ptp.protocol.PtpContainerHeader
import cn.devcxl.photosync.ptp.protocol.PtpDeviceException
import cn.devcxl.photosync.ptp.protocol.PtpOp
import cn.devcxl.photosync.ptp.protocol.PtpProtocolException
import cn.devcxl.photosync.ptp.protocol.PtpResponsePacket
import cn.devcxl.photosync.ptp.protocol.PtpSessionException
import cn.devcxl.photosync.ptp.protocol.PtpStatus
import cn.devcxl.photosync.ptp.transport.PtpBody
import cn.devcxl.photosync.ptp.transport.PtpTransport

/**
 * One PTP session on top of a transport: transaction ids, open/close recovery, and the
 * command -> data -> response exchange every operation follows.
 *
 * A session is single-threaded by contract; [PtpCamera] serializes access so the transaction id
 * always matches the container on the wire.
 */
internal class PtpSession(
    private val transport: PtpTransport,
    diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
) {
    private val diagnostics = PtpSessionDiagnostics(diagnosticSink)
    private var inFlightStream: InFlightStream? = null

    /** Suppresses per-call logging for steady-state OK polls; non-OK and errors are always logged. */
    internal var suppressOkLogging: Boolean = false

    var isOpen: Boolean = false
        private set

    /** Next transaction id, or 0 while the session is closed. */
    var transactionId: Int = 0
        private set

    /** Transaction that may still be active on the device, or null after a complete response. */
    var inFlightTransactionId: Int? = null
        private set

    /** Opens the session, recovering from a camera that still holds one (`SessionAlreadyOpen`). */
    fun open(supportsCloseSession: Boolean) {
        check(!isOpen) { "A PTP session is already open" }
        val opened = exchange(PtpOp.OPEN_SESSION, intArrayOf(NEW_SESSION_ID), allowClosed = true)
        when (opened.code) {
            PtpStatus.OK -> activate()
            PtpStatus.SESSION_ALREADY_OPEN -> recoverFromOpenSession(supportsCloseSession)
            else -> throw PtpSessionException(opened.code, "OpenSession rejected")
        }
    }

    /** Closes the camera session; `SessionNotOpen` counts as success. */
    fun closeSession() {
        if (!isOpen) return
        val response = exchange(PtpOp.CLOSE_SESSION, IntArray(0), allowClosed = true)
        isOpen = false
        if (response.code != PtpStatus.OK && response.code != PtpStatus.SESSION_NOT_OPEN) {
            throw PtpDeviceException(response.code, "CloseSession rejected")
        }
    }

    /** Marks the session closed without talking to the camera, for teardown paths. */
    fun abandon() {
        isOpen = false
        transactionId = 0
        inFlightTransactionId = null
        inFlightStream = null
    }

    /** Runs an operation with no data phase. */
    fun transact(opcode: Int, vararg params: Int): PtpResponsePacket =
        exchange(opcode, params, allowClosed = opcode == PtpOp.GET_DEVICE_INFO)

    /** Runs an operation whose answer is a dataset, and returns the dataset bytes. */
    fun transactForData(opcode: Int, vararg params: Int): PtpDataExchange {
        checkOpen(opcode, allowClosed = opcode == PtpOp.GET_DEVICE_INFO)
        val tid = nextTransactionId()
        val startedNs = System.nanoTime()
        try {
            transport.writeContainer(PtpContainer.command(opcode, tid, params))
            val header = transport.readHeader()
            if (header.type == PtpContainer.TYPE_RESPONSE) {
                val response = readResponse(header, tid)
                diagnostics.recordTransaction(opcode, tid, params, null, null, response, startedNs, suppressOkLogging)
                return PtpDataExchange(response, null)
            }
            requireDataHeader(header, opcode, tid)
            val payloadLength = header.length - PtpContainer.HEADER_BYTES
            if (payloadLength > MAX_DATASET_BYTES) {
                throw PtpProtocolException("Data container for 0x%04x declares %d bytes".format(opcode, payloadLength))
            }
            val body = transport.readBody(payloadLength)
            val response = readResponseFromWire(tid)
            diagnostics.recordTransaction(
                opcode, tid, params, payloadLength, body.size, response, startedNs, suppressOkLogging
            )
            return PtpDataExchange(response, body)
        } catch (error: RuntimeException) {
            diagnostics.recordError(opcode, tid, params, startedNs, error)
            throw error
        }
    }

    /** Sends an operation whose data phase the host provides, and returns the response. */
    fun transactWithData(opcode: Int, params: IntArray, payload: ByteArray): PtpResponsePacket {
        checkOpen(opcode, allowClosed = false)
        if (payload.size > MAX_DATASET_BYTES) {
            throw PtpProtocolException("Dataset for 0x%04x is ${payload.size} bytes".format(opcode))
        }
        val tid = nextTransactionId()
        val startedNs = System.nanoTime()
        try {
            transport.writeContainer(PtpContainer.command(opcode, tid, params))
            val header = PtpContainer.dataHeader(payload.size, opcode, tid)
            val container = ByteArray(header.size + payload.size)
            System.arraycopy(header, 0, container, 0, header.size)
            System.arraycopy(payload, 0, container, header.size, payload.size)
            transport.writeContainer(container)
            val responseHeader = transport.readHeader()
            if (responseHeader.type != PtpContainer.TYPE_RESPONSE) {
                throw PtpProtocolException(
                    "Expected a response to 0x%04x, got container type ${responseHeader.type}"
                        .format(opcode)
                )
            }
            val response = readResponse(responseHeader, tid)
            diagnostics.recordTransaction(
                opcode, tid, params, payload.size, payload.size, response, startedNs, suppressOkLogging
            )
            return response
        } catch (error: RuntimeException) {
            diagnostics.recordError(
                opcode, tid, params, startedNs, error,
                declaredBytes = payload.size, actualBytes = payload.size
            )
            throw error
        }
    }

    /** Sends an operation whose data phase is streamed by the caller. */
    fun beginData(opcode: Int, vararg params: Int): PtpDataStart {
        checkOpen(opcode, allowClosed = false)
        val tid = nextTransactionId()
        val startedNs = System.nanoTime()
        try {
            transport.writeContainer(PtpContainer.command(opcode, tid, params))
            val header = transport.readHeader()
            if (header.type == PtpContainer.TYPE_RESPONSE) {
                val response = readResponse(header, tid)
                diagnostics.recordTransaction(opcode, tid, params, 0, 0, response, startedNs, suppressOkLogging)
                return PtpDataStart.Rejected(response)
            }
            requireDataHeader(header, opcode, tid)
            val declaredLength = header.length - PtpContainer.HEADER_BYTES
            inFlightStream = InFlightStream(opcode, tid, params.copyOf(), declaredLength, startedNs)
            return PtpDataStart.Streaming(
                body = transport.openBody(declaredLength),
                declaredLength = declaredLength,
            )
        } catch (error: RuntimeException) {
            diagnostics.recordError(opcode, tid, params, startedNs, error)
            throw error
        }
    }

    /** Reads the closing response for an exchange started by [beginData]. */
    fun finishData(actualBytesRead: Int? = null): PtpResponsePacket {
        val tid = checkNotNull(inFlightTransactionId) { "No streaming PTP transaction is active" }
        val stream = inFlightStream
        inFlightStream = null
        return try {
            val response = readResponseFromWire(tid)
            if (stream != null) {
                diagnostics.recordTransaction(
                    opcode = stream.opcode,
                    tid = stream.tid,
                    params = stream.params,
                    declaredBytes = stream.declaredBytes,
                    actualBytes = actualBytesRead ?: stream.declaredBytes,
                    response = response,
                    startedNs = stream.startedNs,
                    suppressOk = suppressOkLogging
                )
            }
            response
        } catch (error: RuntimeException) {
            if (stream != null) {
                diagnostics.recordError(
                    opcode = stream.opcode,
                    tid = stream.tid,
                    params = stream.params,
                    startedNs = stream.startedNs,
                    error = error,
                    declaredBytes = stream.declaredBytes,
                    actualBytes = actualBytesRead
                )
            }
            throw error
        }
    }

    /** Records an aborted streaming transfer before tearing down the broken USB link. */
    fun abortStream(actualBytesRead: Int, error: Throwable) {
        val stream = inFlightStream ?: return
        inFlightStream = null
        diagnostics.recordError(
            opcode = stream.opcode,
            tid = stream.tid,
            params = stream.params,
            startedNs = stream.startedNs,
            error = error,
            declaredBytes = stream.declaredBytes,
            actualBytes = actualBytesRead
        )
    }

    private fun recoverFromOpenSession(supportsCloseSession: Boolean) {
        if (!supportsCloseSession) {
            activate()
            return
        }
        val closed = exchange(PtpOp.CLOSE_SESSION, IntArray(0), allowClosed = true)
        if (closed.code != PtpStatus.OK && closed.code != PtpStatus.SESSION_NOT_OPEN) {
            activate()
            return
        }
        transactionId = 0
        val retried = exchange(PtpOp.OPEN_SESSION, intArrayOf(NEW_SESSION_ID), allowClosed = true)
        when (retried.code) {
            PtpStatus.OK, PtpStatus.SESSION_ALREADY_OPEN -> activate()
            else -> throw PtpSessionException(retried.code, "OpenSession retry rejected")
        }
    }

    private fun activate() {
        isOpen = true
        transactionId = FIRST_TRANSACTION_ID
    }

    private fun exchange(opcode: Int, params: IntArray, allowClosed: Boolean): PtpResponsePacket {
        checkOpen(opcode, allowClosed)
        val tid = nextTransactionId()
        val startedNs = System.nanoTime()
        try {
            transport.writeContainer(PtpContainer.command(opcode, tid, params))
            val header = transport.readHeader()
            if (header.type != PtpContainer.TYPE_RESPONSE) {
                throw PtpProtocolException(
                    "Expected a response to 0x%04x, got container type ${header.type}".format(opcode)
                )
            }
            val response = readResponse(header, tid)
            diagnostics.recordTransaction(opcode, tid, params, null, null, response, startedNs, suppressOkLogging)
            return response
        } catch (error: RuntimeException) {
            diagnostics.recordError(opcode, tid, params, startedNs, error)
            throw error
        }
    }

    private fun readResponse(header: PtpContainerHeader, expectedTid: Int): PtpResponsePacket {
        if (header.transactionId != expectedTid) {
            throw PtpProtocolException(
                "Response transaction ${header.transactionId} does not match expected transaction $expectedTid"
            )
        }
        val payloadLength = header.length - PtpContainer.HEADER_BYTES
        val bytes = transport.readBody(payloadLength)
        val response = PtpResponsePacket(
            code = header.code,
            transactionId = header.transactionId,
            params = IntArray(payloadLength / 4) { index ->
                (bytes[index * 4].toInt() and 0xff) or
                    ((bytes[index * 4 + 1].toInt() and 0xff) shl 8) or
                    ((bytes[index * 4 + 2].toInt() and 0xff) shl 16) or
                    ((bytes[index * 4 + 3].toInt() and 0xff) shl 24)
            },
        )
        inFlightTransactionId = null
        return response
    }

    private fun readResponseFromWire(expectedTid: Int): PtpResponsePacket {
        val header = transport.readHeader()
        if (header.type != PtpContainer.TYPE_RESPONSE) {
            throw PtpProtocolException("Expected the closing response, got container type ${header.type}")
        }
        return readResponse(header, expectedTid)
    }

    private fun requireDataHeader(header: PtpContainerHeader, opcode: Int, tid: Int) {
        if (header.type != PtpContainer.TYPE_DATA) {
            throw PtpProtocolException(
                "Expected a data container for 0x%04x, got type ${header.type}".format(opcode)
            )
        }
        if (header.code != opcode || header.transactionId != tid) {
            throw PtpProtocolException(
                "Data container mismatch: code 0x%04x tid %d, expected 0x%04x tid %d"
                    .format(header.code, header.transactionId, opcode, tid)
            )
        }
    }

    private fun checkOpen(opcode: Int, allowClosed: Boolean) {
        if (isOpen || allowClosed) return
        throw IllegalStateException("No PTP session is open; 0x%04x needs one".format(opcode))
    }

    private fun nextTransactionId(): Int {
        val next = if (isOpen) transactionId++ else CLOSED_TRANSACTION_ID
        inFlightTransactionId = next
        return next
    }

    private companion object {
        const val MAX_DATASET_BYTES = 16 * 1024 * 1024
        const val NEW_SESSION_ID = 1
        const val FIRST_TRANSACTION_ID = 1
        const val CLOSED_TRANSACTION_ID = 0
    }
}

/** Result of an operation that returns a dataset. */
internal data class PtpDataExchange(
    val response: PtpResponsePacket,
    val data: ByteArray?,
)

/** How a streamed data phase started. */
internal sealed interface PtpDataStart {
    /** The camera is streaming the body; [body] reads it. */
    data class Streaming(val body: PtpBody, val declaredLength: Int) : PtpDataStart

    /** The camera answered without sending data, typically with an error code. */
    data class Rejected(val response: PtpResponsePacket) : PtpDataStart
}
