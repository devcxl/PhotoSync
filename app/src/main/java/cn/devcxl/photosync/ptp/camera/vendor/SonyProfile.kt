package cn.devcxl.photosync.ptp.camera.vendor

import java.util.Locale

import timber.log.Timber

import cn.devcxl.photosync.ptp.camera.PtpDataExchange
import cn.devcxl.photosync.ptp.camera.PtpSession
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.protocol.PtpByteReader
import cn.devcxl.photosync.ptp.protocol.PtpByteWriter
import cn.devcxl.photosync.ptp.protocol.PtpDeviceInfo
import cn.devcxl.photosync.ptp.protocol.PtpException
import cn.devcxl.photosync.ptp.protocol.PtpProtocolException
import cn.devcxl.photosync.ptp.protocol.PtpStatus
import cn.devcxl.photosync.ptp.protocol.PtpTransportException

/**
 * Sony bodies in PC Remote mode.
 *
 * MTP-mode bodies do not advertise `0x9201` and keep the standard storage path. PC Remote
 * bodies hide the card, so the profile switches the sync loop to the PC-transfer channel:
 * `SDIO_GetAllExtDevicePropInfo` (`0x9209`) is polled for `Shooting File Info` (`0xD215`)
 * and host-bound captures are downloaded from `0xFFFFC001`.
 *
 * Every handshake step is gated by `DeviceInfo` and best effort: a body that refuses one
 * still keeps the session, and a body without `0x9209` simply stays on the storage path.
 */
internal class SonyProfile(
    private val captureTiming: SonyCaptureTiming = SonyCaptureTiming(),
) : VendorProfile {

    private var pcRemoteMode = false
    private var pcTransferMode = false
    private var protocolVersion = SonyProtocol.V2
    private var supportsControls = false
    private var diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp

    override val name: String = "Sony"

    override val eventChannelOperation: Int?
        get() = if (pcTransferMode) SonyOp.GET_ALL_EXTENDED_DEVICE_PROP_INFO else null

    override val requiresStorageForIngest: Boolean
        get() = !pcTransferMode

    override val canUseObjectListPoll: Boolean
        get() = !pcTransferMode

    override val supportsRemoteCapture: Boolean
        get() = pcTransferMode && supportsControls

    override fun onSessionStart(
        session: PtpSession,
        deviceInfo: PtpDeviceInfo?,
        diagnosticSink: PtpDiagnosticSink,
    ) {
        this.diagnosticSink = diagnosticSink
        val info = deviceInfo
        if (info == null || !info.supportsOperation(SonyOp.SDIO_CONNECT)) {
            pcRemoteMode = false
            val reason = if (info == null) "device_info_missing" else "op_9201_unsupported"
            diagnosticSink.record(
                tag = "vendor",
                event = "sony_sdio_skipped",
                fields = mapOf("profile" to name, "reason" to reason)
            )
            Timber.d("Sony SDIO handshake skipped (%s)", reason)
            return
        }
        pcRemoteMode = true

        connect(session, SDIO_MODE_CONNECT, diagnosticSink)
        connect(session, SDIO_MODE_CONNECT_2, diagnosticSink)
        protocolVersion = if (info.supportsOperation(SonyOp.GET_EXTENDED_DEVICE_INFO)) {
            requestExtendedDeviceInfo(session, diagnosticSink)
        } else {
            diagnosticSink.record(
                tag = "vendor",
                event = "sony_ext_info_skipped",
                fields = mapOf("profile" to name, "reason" to "op_9202_unsupported")
            )
            SonyProtocol.V2
        }
        connect(session, SDIO_MODE_ENUMERATED, diagnosticSink)

        pcTransferMode = info.supportsOperation(SonyOp.GET_ALL_EXTENDED_DEVICE_PROP_INFO)
        supportsControls = info.supportsOperation(SonyOp.SET_EXTENDED_DEVICE_PROP_VALUE) &&
            info.supportsOperation(SonyOp.CONTROL_DEVICE)
        diagnosticSink.record(
            tag = "vendor",
            event = "sony_mode",
            fields = linkedMapOf(
                "pc_remote" to pcRemoteMode,
                "pc_transfer" to pcTransferMode,
                "controls" to supportsControls,
                "protocol" to "0x%04x".format(Locale.US, protocolVersion),
            )
        )
        if (pcTransferMode) {
            preparePcTransferSession(session, diagnosticSink)
        }
    }

    override fun createEventChannel(session: PtpSession): CameraEventChannel? =
        if (pcTransferMode) SonyEventChannel(session, protocolVersion, diagnosticSink) else null

    override suspend fun remoteCapture(
        session: PtpSession,
        diagnosticSink: PtpDiagnosticSink,
    ): Boolean {
        if (!supportsRemoteCapture) {
            diagnosticSink.record(
                tag = "vendor",
                event = "sony_capture_unavailable",
                fields = mapOf("reason" to "pc_transfer_or_controls_unsupported")
            )
            return false
        }
        return SonyRemoteCapture.capture(session, protocolVersion, captureTiming, diagnosticSink)
    }

    private fun preparePcTransferSession(
        session: PtpSession,
        diagnosticSink: PtpDiagnosticSink,
    ) {
        if (!supportsControls) {
            diagnosticSink.record(
                tag = "vendor",
                event = "sony_pc_setup_skipped",
                fields = mapOf("reason" to "controls_unsupported")
            )
            return
        }
        // Hand the body to the host, matching gphoto2's SDIOConnect follow-up. Both writes
        // are best effort: the camera menu may already agree, and a refusal must not cost
        // the session.
        writeProperty(
            session,
            SonyProp.PRIORITY_MODE,
            PtpByteWriter().u8(SonyValue.PRIORITY_APPLICATION).build(),
            diagnosticSink,
        )
        writeProperty(
            session,
            SonyProp.STILL_IMAGE_SAVE_DESTINATION,
            PtpByteWriter().u16(SonyValue.SAVE_MEDIA_HOST_AND_CAMERA).build(),
            diagnosticSink,
        )
    }

    private fun connect(session: PtpSession, mode: Int, diagnosticSink: PtpDiagnosticSink) {
        runStep(
            opcode = SonyOp.SDIO_CONNECT,
            paramsText = "$mode,0,0",
            diagnosticSink = diagnosticSink,
        ) {
            session.transactForData(SonyOp.SDIO_CONNECT, mode, 0, 0)
        }
    }

    private fun requestExtendedDeviceInfo(
        session: PtpSession,
        diagnosticSink: PtpDiagnosticSink,
    ): Int {
        val opHex = "0x%04x".format(Locale.US, SonyOp.GET_EXTENDED_DEVICE_INFO)
        val paramsText = "0x%x,1".format(Locale.US, SonyProtocol.V3)
        return try {
            val exchange = session.transactForData(
                SonyOp.GET_EXTENDED_DEVICE_INFO,
                SonyProtocol.V3,
                1,
            )
            val fields = handshakeFields(opHex, paramsText, exchange)
            val version = parseVersion(exchange, fields)
            diagnosticSink.record(tag = "vendor", event = "sony_handshake", fields = fields)
            if (exchange.response.isOk) {
                return version
            }
            // Older SDIO v2 bodies (e.g. early A7M3/A6400 firmware) reject 0x012c with
            // InvalidParameter/GeneralError; retry with v2 (0x00c8) like libgphoto2 does.
            if (exchange.response.code != PtpStatus.OPERATION_NOT_SUPPORTED) {
                return requestExtendedDeviceInfoV2(session, opHex, diagnosticSink)
            }
            SonyProtocol.V2
        } catch (e: PtpTransportException) {
            recordHandshakeFailure(diagnosticSink, opHex, paramsText, "transport_error", e)
            throw e
        } catch (e: PtpException) {
            recordHandshakeFailure(diagnosticSink, opHex, paramsText, "rejected", e)
            Timber.d(e, "Sony extended device info rejected")
            SonyProtocol.V2
        }
    }

    private fun requestExtendedDeviceInfoV2(
        session: PtpSession,
        opHex: String,
        diagnosticSink: PtpDiagnosticSink,
    ): Int {
        val v2ParamsText = "0x%x".format(Locale.US, SonyProtocol.V2)
        return try {
            val exchange = session.transactForData(
                SonyOp.GET_EXTENDED_DEVICE_INFO,
                SonyProtocol.V2,
            )
            val fields = handshakeFields(opHex, v2ParamsText, exchange)
            val version = parseVersion(exchange, fields)
            diagnosticSink.record(tag = "vendor", event = "sony_handshake", fields = fields)
            if (exchange.response.isOk) version else SonyProtocol.V2
        } catch (e: PtpTransportException) {
            recordHandshakeFailure(diagnosticSink, opHex, v2ParamsText, "transport_error", e)
            throw e
        } catch (e: PtpException) {
            recordHandshakeFailure(diagnosticSink, opHex, v2ParamsText, "rejected", e)
            Timber.d(e, "Sony v2 extended device info rejected")
            SonyProtocol.V2
        }
    }

    private fun parseVersion(exchange: PtpDataExchange, fields: LinkedHashMap<String, Any?>): Int {
        val data = exchange.data ?: return SonyProtocol.V2
        if (data.size < 2) return SonyProtocol.V2
        return try {
            val reader = PtpByteReader(data)
            val version = reader.u16()
            fields["version"] = "0x%04x".format(Locale.US, version)
            val properties = reader.u16Array()
            val controls = reader.u16Array()
            fields["props_count"] = properties.size
            fields["controls_count"] = controls.size
            version
        } catch (e: PtpProtocolException) {
            fields["table"] = "unparsable"
            SonyProtocol.V2
        }
    }

    private fun handshakeFields(
        opHex: String,
        paramsText: String,
        exchange: PtpDataExchange,
    ): LinkedHashMap<String, Any?> {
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
        return fields
    }

    private fun runStep(
        opcode: Int,
        paramsText: String,
        diagnosticSink: PtpDiagnosticSink,
        execute: () -> PtpDataExchange,
    ) {
        val opHex = "0x%04x".format(Locale.US, opcode)
        try {
            val exchange = execute()
            diagnosticSink.record(
                tag = "vendor",
                event = "sony_handshake",
                fields = handshakeFields(opHex, paramsText, exchange)
            )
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

    private fun writeProperty(
        session: PtpSession,
        property: Int,
        payload: ByteArray,
        diagnosticSink: PtpDiagnosticSink,
    ): Boolean {
        val response = session.transactWithData(
            SonyOp.SET_EXTENDED_DEVICE_PROP_VALUE,
            intArrayOf(property),
            payload,
        )
        val ok = response.isOk
        diagnosticSink.record(
            tag = "vendor",
            event = "sony_set_property",
            fields = linkedMapOf(
                "property" to "0x%04x".format(Locale.US, property),
                "ok" to ok,
                "code" to "0x%04x".format(Locale.US, response.code),
            )
        )
        return ok
    }

    internal companion object {
        const val OP_SDIO_CONNECT = SonyOp.SDIO_CONNECT
        const val OP_GET_EXTENDED_DEVICE_INFO = SonyOp.GET_EXTENDED_DEVICE_INFO

        private const val SDIO_MODE_CONNECT = 0x01
        private const val SDIO_MODE_CONNECT_2 = 0x02
        private const val SDIO_MODE_ENUMERATED = 0x03
    }
}
