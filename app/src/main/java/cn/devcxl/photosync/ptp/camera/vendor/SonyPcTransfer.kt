package cn.devcxl.photosync.ptp.camera.vendor

import java.util.Locale

import kotlinx.coroutines.delay

import cn.devcxl.photosync.ptp.camera.PtpSession
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.protocol.PtpByteWriter
import cn.devcxl.photosync.ptp.protocol.PtpDeviceException
import cn.devcxl.photosync.ptp.protocol.PtpException
import cn.devcxl.photosync.ptp.protocol.PtpTransportException

/**
 * The Sony PC-transfer trigger channel.
 *
 * In PC Remote mode the camera does not expose its card through the standard PTP storage
 * operations. A capture destined for the host is instead announced by `Shooting File Info`
 * (`0xD215`, bit 15) and downloaded from the fixed `0xFFFFC001` handle. The channel polls
 * the all-properties blob because `GetExtDeviceProp` (0x9251) is not supported by the
 * original ZV-E10, then emits an object event only once per capture.
 *
 * @property protocolVersion SDIO version negotiated during the session handshake; 3.00
 *   properties carry a second enumeration list that the parser must consume.
 */
internal class SonyEventChannel(
    private val session: PtpSession,
    private val protocolVersion: Int,
    private val diagnosticSink: PtpDiagnosticSink = PtpDiagnosticSink.NoOp,
) : CameraEventChannel {

    override val description: String = "Sony PC transfer (0x9209/0xD215)"

    private var lastReady = false
    private var lastQueuedCount = 0
    private var lastImageId: Long? = null
    private var lastShootingFileInfo: Int? = null
    private var importsForZeroCountImageId = 0
    private var reportedMissing = false

    override fun onObjectImported(handle: Int) {
        if (handle != SONY_PC_TRANSFER_HANDLE) return
        // Re-arm immediately after draining one RAM object so paired RAW+JPEG (e.g. 0x8002 ->
        // 0x8001) or burst shots queued behind 0xFFFFC001 are pulled on the very next poll.
        lastReady = false
        if (lastQueuedCount == 0 && lastImageId != null) {
            importsForZeroCountImageId += 1
        }
    }

    override fun poll(): List<CameraEvent> {
        val properties = SonyDeviceProperties.read(session, protocolVersion)
        val shootingFileInfo = properties[SonyProp.SHOOTING_FILE_INFO]
        if (shootingFileInfo == null) {
            if (!reportedMissing) {
                reportedMissing = true
                diagnosticSink.record(
                    tag = "vendor",
                    event = "sony_pc_property_missing",
                    fields = mapOf("property" to "0x%04x".format(Locale.US, SonyProp.SHOOTING_FILE_INFO))
                )
            }
            return emptyList()
        }

        val value = shootingFileInfo.currentValue.toInt()
        val queuedCount = value and COUNT_MASK
        val ready = value and READY_FLAG != 0
        if (value != lastShootingFileInfo) {
            lastShootingFileInfo = value
            diagnosticSink.record(
                tag = "vendor",
                event = "sony_shooting_file_info",
                fields = linkedMapOf(
                    "value" to "0x%04x".format(Locale.US, value),
                    "ready" to ready,
                    "queued" to queuedCount,
                )
            )
        }
        if (!ready) {
            lastReady = false
            lastQueuedCount = 0
            importsForZeroCountImageId = 0
            return emptyList()
        }

        val imageId = properties[SonyProp.IMAGE_ID]?.currentValue
        if (imageId != null) {
            if (imageId != lastImageId) {
                lastImageId = imageId
                lastReady = true
                lastQueuedCount = queuedCount
                importsForZeroCountImageId = 0
                return listOf(objectReady("image_id=0x%x".format(Locale.US, imageId), value))
            }
            if (queuedCount > 0 && (!lastReady || queuedCount != lastQueuedCount)) {
                lastReady = true
                lastQueuedCount = queuedCount
                return listOf(objectReady("queue=$queuedCount,image_id=0x%x".format(Locale.US, imageId), value))
            }
            if (queuedCount == 0 && !lastReady && importsForZeroCountImageId < MAX_ZERO_COUNT_PAIR_IMPORTS) {
                lastReady = true
                return listOf(objectReady("pair,image_id=0x%x".format(Locale.US, imageId), value))
            }
            return emptyList()
        }

        if (lastReady && (queuedCount == 0 || queuedCount == lastQueuedCount)) {
            return emptyList()
        }
        val reason = if (queuedCount > 0 && lastReady) "queue=$queuedCount" else "edge"
        lastReady = true
        lastQueuedCount = queuedCount
        return listOf(objectReady(reason, value))
    }

    private fun objectReady(reason: String, value: Int): CameraEvent {
        diagnosticSink.record(
            tag = "vendor",
            event = "sony_pc_object",
            fields = linkedMapOf(
                "reason" to reason,
                "shooting_file_info" to "0x%04x".format(Locale.US, value),
            )
        )
        return CameraEvent(
            code = SonyProp.SHOOTING_FILE_INFO,
            newObjectHandle = SONY_PC_TRANSFER_HANDLE,
            description = "Sony PC transfer object (0x%04x, %s)".format(Locale.US, value, reason),
        )
    }

    private companion object {
        const val READY_FLAG = 0x8000
        const val COUNT_MASK = 0x7FFF
        /** Bounds follow-up drains on count-less (0x8000) firmware to at most one JPEG+RAW pair. */
        const val MAX_ZERO_COUNT_PAIR_IMPORTS = 2
    }
}

/** Delays used between shutter controls; tests pass zeroes. */
internal data class SonyCaptureTiming(
    val s1HoldMs: Long = 1_500L,
    val s2HoldMs: Long = 400L,
    val releaseGapMs: Long = 100L,
)

/**
 * The host-side half of Sony PC Remote still capture.
 *
 * Puts the body into still/standby mode, keeps the save destination on host and camera so
 * the shot is both backed up and announced to the host, then presses S1/S2 and releases
 * both. The image itself arrives through [SonyEventChannel]; this object never downloads
 * it, which keeps the capture and the ingest paths independently retryable.
 */
internal object SonyRemoteCapture {

    suspend fun capture(
        session: PtpSession,
        protocolVersion: Int,
        timing: SonyCaptureTiming,
        diagnosticSink: PtpDiagnosticSink,
    ): Boolean {
        return try {
            val properties = SonyDeviceProperties.read(session, protocolVersion)
            if (!ensureStillMode(session, properties, protocolVersion, diagnosticSink)) {
                return false
            }
            if (!setSaveMedia(session, properties, diagnosticSink)) {
                return false
            }
            fireShutter(session, timing, diagnosticSink)
            true
        } catch (e: PtpTransportException) {
            throw e
        } catch (e: PtpException) {
            diagnosticSink.record(tag = "vendor", event = "sony_capture_failed", error = e)
            false
        }
    }

    private suspend fun ensureStillMode(
        session: PtpSession,
        properties: Map<Int, SonyPropertyValue>,
        protocolVersion: Int,
        diagnosticSink: PtpDiagnosticSink,
    ): Boolean {
        val mode = properties[SonyProp.OPERATING_MODE]?.currentValue
        if (mode == null) {
            diagnosticSink.record(
                tag = "vendor",
                event = "sony_capture_mode_unknown",
                fields = mapOf("property" to "0x%04x".format(Locale.US, SonyProp.OPERATING_MODE))
            )
            return false
        }
        if (mode == SonyValue.OPERATING_MODE_STILL_STANDBY.toLong()) {
            return true
        }

        // PriorityMode hands the body to the host; it is the same step gphoto2 performs
        // after SDIOConnect. It is best effort because the camera menu may already agree.
        writeProperty(
            session,
            SonyProp.PRIORITY_MODE,
            PtpByteWriter().u8(SonyValue.PRIORITY_APPLICATION).build(),
            diagnosticSink,
        )
        writeProperty(
            session,
            SonyProp.OPERATING_MODE,
            PtpByteWriter().u32(SonyValue.OPERATING_MODE_STILL_STANDBY).build(),
            diagnosticSink,
        )

        repeat(MODE_POLL_ATTEMPTS) {
            delay(MODE_POLL_INTERVAL_MS)
            val currentProperties = SonyDeviceProperties.read(session, protocolVersion)
            val current = currentProperties[SonyProp.OPERATING_MODE]?.currentValue
            if (current == SonyValue.OPERATING_MODE_STILL_STANDBY.toLong()) {
                return true
            }
        }
        diagnosticSink.record(
            tag = "vendor",
            event = "sony_capture_mode_rejected",
            fields = mapOf("mode" to "0x%x".format(Locale.US, mode))
        )
        return false
    }

    private fun setSaveMedia(
        session: PtpSession,
        properties: Map<Int, SonyPropertyValue>,
        diagnosticSink: PtpDiagnosticSink,
    ): Boolean {
        val current = properties[SonyProp.STILL_IMAGE_SAVE_DESTINATION]?.currentValue
        val ok = writeProperty(
            session,
            SonyProp.STILL_IMAGE_SAVE_DESTINATION,
            PtpByteWriter().u16(SonyValue.SAVE_MEDIA_HOST_AND_CAMERA).build(),
            diagnosticSink,
        )
        if (ok) {
            return true
        }
        // The camera menu may already be set to PC+Camera while the property is read-only
        // on this firmware. A camera-only destination, however, would release the shutter
        // without ever producing a host object, so that case is a failure.
        if (current == SonyValue.SAVE_MEDIA_HOST.toLong() ||
            current == SonyValue.SAVE_MEDIA_HOST_AND_CAMERA.toLong()
        ) {
            return true
        }
        diagnosticSink.record(
            tag = "vendor",
            event = "sony_save_media_rejected",
            fields = mapOf(
                "value" to "0x%04x".format(Locale.US, SonyValue.SAVE_MEDIA_HOST_AND_CAMERA),
                "current" to (current?.let { "0x%04x".format(Locale.US, it) } ?: "unknown"),
            )
        )
        return false
    }

    private suspend fun fireShutter(
        session: PtpSession,
        timing: SonyCaptureTiming,
        diagnosticSink: PtpDiagnosticSink,
    ) {
        var s1Pressed = false
        var s2Pressed = false
        try {
            control(session, SonyProp.S1_BUTTON, SonyValue.CONTROL_PRESS, diagnosticSink)
            s1Pressed = true
            delay(timing.s1HoldMs)
            control(session, SonyProp.S2_BUTTON, SonyValue.CONTROL_PRESS, diagnosticSink)
            s2Pressed = true
            delay(timing.s2HoldMs)
            control(session, SonyProp.S2_BUTTON, SonyValue.CONTROL_RELEASE, diagnosticSink)
            s2Pressed = false
            delay(timing.releaseGapMs)
            control(session, SonyProp.S1_BUTTON, SonyValue.CONTROL_RELEASE, diagnosticSink)
            s1Pressed = false
        } finally {
            if (s2Pressed) {
                runCatching { control(session, SonyProp.S2_BUTTON, SonyValue.CONTROL_RELEASE, diagnosticSink) }
            }
            if (s1Pressed) {
                runCatching { control(session, SonyProp.S1_BUTTON, SonyValue.CONTROL_RELEASE, diagnosticSink) }
            }
        }
    }

    private fun control(
        session: PtpSession,
        controlCode: Int,
        value: Int,
        diagnosticSink: PtpDiagnosticSink,
    ) {
        val response = session.transactWithData(
            SonyOp.CONTROL_DEVICE,
            intArrayOf(controlCode),
            PtpByteWriter().u16(value).build(),
        )
        if (!response.isOk) {
            throw PtpDeviceException(
                response.code,
                "SDIO_ControlDevice(0x%04x)".format(Locale.US, controlCode)
            )
        }
        diagnosticSink.record(
            tag = "vendor",
            event = "sony_capture_step",
            fields = linkedMapOf(
                "control" to "0x%04x".format(Locale.US, controlCode),
                "value" to "0x%04x".format(Locale.US, value),
            )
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

    private const val MODE_POLL_ATTEMPTS = 30
    private const val MODE_POLL_INTERVAL_MS = 100L
}
