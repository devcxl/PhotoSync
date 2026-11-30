package cn.devcxl.photosync.ptp.camera.vendor

import java.util.Locale

import timber.log.Timber

import cn.devcxl.photosync.ptp.camera.PtpSession
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.protocol.PtpDeviceException
import cn.devcxl.photosync.ptp.protocol.PtpDeviceInfo
import cn.devcxl.photosync.ptp.protocol.PtpEvent
import cn.devcxl.photosync.ptp.protocol.PtpException
import cn.devcxl.photosync.ptp.protocol.PtpTransportException

/**
 * What differs between camera families, as seen from the sync loop.
 *
 * A profile only names the vendor's event operation and the handshake its firmware needs.
 * Neither the trigger decision nor the object import has a vendor branch.
 */
internal interface VendorProfile {
    /** Name for logs. */
    val name: String

    /** Operation the vendor event channel polls, or null when the camera has none. */
    val eventChannelOperation: Int?

    /**
     * Runs once per session, before any storage is read.
     *
     * Best effort by contract: a body that refuses the vendor handshake still syncs over the
     * object list, so a rejection here must not cost the connection.
     */
    fun onSessionStart(
        session: PtpSession,
        deviceInfo: PtpDeviceInfo? = null,
        diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
    ) = Unit

    /** Runs after the storage ids were read and accepted. Best effort, like [onSessionStart]. */
    fun afterStorageEnumeration(session: PtpSession, storageIds: IntArray) = Unit

    /** Builds the event channel when this vendor has one. */
    fun createEventChannel(session: PtpSession): CameraEventChannel? = null
}

/**
 * Runs a vendor handshake step, treating a camera rejection as "this body does not do that".
 *
 * Only protocol-level failures are swallowed: a broken USB link still propagates, because
 * continuing on it would turn one clean error into a stream of timeouts.
 */
private inline fun ignoreRejection(step: () -> Unit) {
    try {
        step()
    } catch (e: PtpTransportException) {
        throw e
    } catch (e: PtpException) {
        Timber.d(e, "Vendor handshake step rejected")
    }
}

/** Cameras that speak plain PTP: object-list polling, no vendor handshake. */
internal object GenericProfile : VendorProfile {
    override val name: String = "PTP standard"
    override val eventChannelOperation: Int? = null
}

/**
 * Canon EOS bodies, which announce new files on their own event operation.
 *
 * The body only reports events after it is put into remote mode and then into event mode;
 * both are best effort, because a body that refuses them still syncs through the poll loop.
 */
internal class CanonEosProfile : VendorProfile {
    override val name: String = "Canon EOS"
    override val eventChannelOperation: Int = OP_GET_EVENT

    override fun onSessionStart(
        session: PtpSession,
        deviceInfo: PtpDeviceInfo?,
        diagnosticSink: PtpDiagnosticSink,
    ) {
        // Remote mode is what stops the body from going to sleep mid-transfer, and the
        // object-list poll path needs it just as much as the event channel does. A body that
        // rejects it still transfers, so this is not allowed to fail the session.
        ignoreRejection { session.transact(OP_SET_REMOTE_MODE, 1) }
    }

    override fun createEventChannel(session: PtpSession): CameraEventChannel =
        CanonEosEventChannel(session)

    companion object {
        const val OP_GET_EVENT = 0x9116
        const val OP_SET_REMOTE_MODE = 0x9114
        const val OP_SET_EVENT_MODE = 0x9115
    }
}

/** Polls `EosGetEvent` and decodes the records it returns. */
internal class CanonEosEventChannel(private val session: PtpSession) : CameraEventChannel {
    override val description: String = "Canon EOS GetEvent 0x9116"

    override fun prepare() {
        // Only an event-mode session asks the body to queue events. A body that refuses
        // stays silent on the channel, which the loop reads as a quiet camera and then
        // degrades after three failed polls.
        ignoreRejection { session.transact(CanonEosProfile.OP_SET_EVENT_MODE, 1) }
    }

    override fun poll(): List<CameraEvent> {
        val exchange = session.transactForData(CanonEosProfile.OP_GET_EVENT)
        if (!exchange.response.isOk) {
            throw PtpDeviceException(exchange.response.code, "EosGetEvent rejected")
        }
        val payload = exchange.data ?: return emptyList()
        return CanonEosEventReader.read(payload)
    }
}

/**
 * Nikon bodies, whose `CheckEvent` returns events accumulated since the last poll.
 *
 * This is the only vendor channel that carries the standard `ObjectAdded` code as well as
 * its own: a card capture arrives as `0x4002`, a capture held in camera memory as `0xC101`.
 */
internal class NikonProfile : VendorProfile {
    override val name: String = "Nikon"
    override val eventChannelOperation: Int = OP_CHECK_EVENT

    override fun createEventChannel(session: PtpSession): CameraEventChannel =
        NikonEventChannel(session)

    companion object {
        const val OP_CHECK_EVENT = 0x90c7
        const val OBJECT_ADDED_STANDARD = PtpEvent.OBJECT_ADDED
    }
}

/** Polls Nikon `CheckEvent` (0x90C7). */
internal class NikonEventChannel(private val session: PtpSession) : CameraEventChannel {
    override val description: String = "Nikon CheckEvent 0x90C7"

    override fun poll(): List<CameraEvent> {
        val exchange = session.transactForData(NikonProfile.OP_CHECK_EVENT)
        if (!exchange.response.isOk) {
            throw PtpDeviceException(exchange.response.code, "CheckEvent rejected")
        }
        val payload = exchange.data ?: return emptyList()
        return NikonEventReader.read(payload)
    }
}

/**
 * Sony bodies, which need a 3-parameter SDIO handshake when operating in PC Remote mode.
 *
 * Bodies running in plain MTP mode do not advertise `0x9201` (`SDIOConnect`); sending the
 * vendor opcode blindly can stall newer firmwares, so every step is gated by `DeviceInfo`.
 */
internal class SonyProfile : VendorProfile {
    override val name: String = "Sony"
    override val eventChannelOperation: Int? = null

    override fun onSessionStart(
        session: PtpSession,
        deviceInfo: PtpDeviceInfo?,
        diagnosticSink: PtpDiagnosticSink,
    ) {
        if (deviceInfo == null || !deviceInfo.supportsOperation(OP_SDIO_CONNECT)) {
            val reason = if (deviceInfo == null) "device_info_missing" else "op_9201_unsupported"
            diagnosticSink.record(
                tag = "vendor",
                event = "sony_sdio_skipped",
                fields = mapOf("profile" to name, "reason" to reason)
            )
            Timber.d("Sony SDIO handshake skipped (%s)", reason)
            return
        }
        connect(session, SDIO_MODE_CONNECT, diagnosticSink)
        connect(session, SDIO_MODE_CONNECT_2, diagnosticSink)
        if (deviceInfo.supportsOperation(OP_GET_EXTENDED_DEVICE_INFO)) {
            requestExtendedDeviceInfo(session, diagnosticSink)
        } else {
            diagnosticSink.record(
                tag = "vendor",
                event = "sony_ext_info_skipped",
                fields = mapOf("profile" to name, "reason" to "op_9202_unsupported")
            )
        }
        connect(session, SDIO_MODE_ENUMERATED, diagnosticSink)
    }

    private fun connect(session: PtpSession, mode: Int, diagnosticSink: PtpDiagnosticSink) {
        runStep(
            opcode = OP_SDIO_CONNECT,
            paramsText = "$mode,0,0",
            diagnosticSink = diagnosticSink,
        ) {
            session.transactForData(OP_SDIO_CONNECT, mode, 0, 0)
        }
    }

    private fun requestExtendedDeviceInfo(session: PtpSession, diagnosticSink: PtpDiagnosticSink) {
        runStep(
            opcode = OP_GET_EXTENDED_DEVICE_INFO,
            paramsText = "0x%x".format(Locale.US, EXTENDED_INFO_PARAM),
            diagnosticSink = diagnosticSink,
        ) {
            session.transactForData(OP_GET_EXTENDED_DEVICE_INFO, EXTENDED_INFO_PARAM)
        }
    }

    private fun runStep(
        opcode: Int,
        paramsText: String,
        diagnosticSink: PtpDiagnosticSink,
        execute: () -> cn.devcxl.photosync.ptp.camera.PtpDataExchange,
    ) {
        val opHex = "0x%04x".format(Locale.US, opcode)
        try {
            val exchange = execute()
            val fields = linkedMapOf<String, Any?>(
                "profile" to name,
                "op" to opHex,
                "params" to paramsText,
                "code" to "0x%04x".format(Locale.US, exchange.response.code),
                "ok" to exchange.response.isOk,
                "data_bytes" to (exchange.data?.size ?: 0),
            )
            if (exchange.response.params.isNotEmpty()) {
                fields["resp_params"] = exchange.response.params.joinToString(",") {
                    "0x%08x".format(Locale.US, it)
                }
            }
            diagnosticSink.record(tag = "vendor", event = "sony_handshake", fields = fields)
        } catch (e: PtpTransportException) {
            recordHandshakeFailure(diagnosticSink, opHex, paramsText, "transport_error", e)
            throw e
        } catch (e: PtpException) {
            recordHandshakeFailure(diagnosticSink, opHex, paramsText, "rejected", e)
            Timber.d(e, "Sony handshake step %s (%s) rejected", opHex, paramsText)
        }
    }

    private fun recordHandshakeFailure(
        diagnosticSink: PtpDiagnosticSink,
        opHex: String,
        paramsText: String,
        outcome: String,
        error: PtpException,
    ) {
        diagnosticSink.record(
            tag = "vendor",
            event = "sony_handshake",
            fields = linkedMapOf(
                "profile" to name,
                "op" to opHex,
                "params" to paramsText,
                "outcome" to outcome,
            ),
            error = error
        )
    }

    companion object {
        const val OP_SDIO_CONNECT = 0x9201
        const val OP_GET_EXTENDED_DEVICE_INFO = 0x9202

        private const val EXTENDED_INFO_PARAM = 0xc8
        private const val SDIO_MODE_CONNECT = 0x01
        private const val SDIO_MODE_CONNECT_2 = 0x02
        private const val SDIO_MODE_ENUMERATED = 0x03
    }
}
