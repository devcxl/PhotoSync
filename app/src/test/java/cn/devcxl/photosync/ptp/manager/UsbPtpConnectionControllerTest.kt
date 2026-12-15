package cn.devcxl.photosync.ptp.manager

import java.io.File

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.protocol.PtpStatus
import cn.devcxl.photosync.ptp.protocol.PtpStorageUnavailableException

/**
 * Pins the connection behaviour ADR 0001 makes a contract, through the controller's public
 * surface and the replaceable camera boundary.
 *
 * Every test drives [UsbPtpConnectionController] exactly as the app does — attach/refresh,
 * connect, permission result, unplug — and observes only what a caller or the camera could
 * see: the connection state, which session the gateway opened, and whether it was released.
 */
class UsbPtpConnectionControllerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val camera = testCameraId()
    private val otherCamera = testCameraId(deviceId = 12, name = "/dev/bus/usb/001/003", vendorId = 0x054c)

    private fun controller(gateway: ScriptedUsbCameraGateway) =
        UsbPtpConnectionController(gateway, Dispatchers.Unconfined, PtpDiagnosticSink.NoOp)

    @Test
    fun shouldDetectOnlyAndNotConnect_whenCameraIsAttached() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)

        controller.refreshAvailableCameras()

        assertEquals(listOf(camera), controller.availableCameras.value)
        assertEquals(UsbPtpConnectionState.Idle, controller.connectionState.value)
        assertEquals(0, gateway.openCount)
    }

    @Test
    fun shouldReportNoDeviceAndStayIdle_whenConnectRequestedWithNothingAttached() {
        val gateway = ScriptedUsbCameraGateway()
        val controller = controller(gateway)

        controller.connectToAvailableCamera()

        val state = controller.connectionState.value as UsbPtpConnectionState.Disconnected
        assertEquals("no_device", state.reason)
        assertEquals(0, gateway.openCount)
    }

    @Test
    fun shouldAskForPermissionAndOpenNothing_whenConnectWithoutGrant() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.attach(camera)
        val controller = controller(gateway)

        controller.connectToAvailableCamera()

        assertTrue(controller.connectionState.value is UsbPtpConnectionState.PermissionRequested)
        assertEquals(listOf(camera), gateway.requestedPermissions)
        assertEquals(0, gateway.openCount)
    }

    @Test
    fun shouldOpenExactlyOneSession_whenUserGrantsPermission() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.attach(camera)
        val controller = controller(gateway)

        controller.connectToAvailableCamera()
        gateway.grant(camera)
        controller.onUsbPermissionResult()

        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertEquals(1, gateway.openCount)
        assertEquals(1, gateway.lastSession.openCalls)
        assertFalse(gateway.lastSession.closed)
    }

    @Test
    fun shouldReportPermissionDeniedAndOpenNothing_whenUserRejects() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.attach(camera)
        val controller = controller(gateway)

        controller.connectToAvailableCamera()
        gateway.revoke(camera)
        controller.onUsbPermissionResult()

        val state = controller.connectionState.value as UsbPtpConnectionState.Error
        assertEquals("permission_denied", state.reason)
        assertEquals(0, gateway.openCount)
    }

    @Test
    fun shouldReportMissingDevice_whenPermissionResultArrivesAfterUnplug() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.attach(camera)
        val controller = controller(gateway)

        controller.connectToAvailableCamera()
        gateway.detach(camera)
        controller.onUsbPermissionResult()

        val state = controller.connectionState.value as UsbPtpConnectionState.Error
        assertEquals("permission_missing_device", state.reason)
        assertEquals(0, gateway.openCount)
    }

    @Test
    fun shouldKeepSingleSession_whenConnectRequestedTwice() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)

        controller.connectToAvailableCamera()
        controller.connectToAvailableCamera()

        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertEquals(1, gateway.openCount)
        assertEquals(1, gateway.lastSession.openCalls)
    }

    @Test
    fun shouldReleaseSessionImmediately_whenCableIsUnplugged() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)
        controller.connectToAvailableCamera()

        gateway.detach(camera)
        controller.onCameraDetached(camera)

        val state = controller.connectionState.value as UsbPtpConnectionState.Disconnected
        assertEquals("usb_detached", state.reason)
        assertEquals(1, gateway.openCount)
        assertEquals(1, gateway.lastSession.closeCalls)
        assertTrue(gateway.lastSession.closed)
    }

    @Test
    fun shouldNotReconnectOnItsOwn_afterUnplug() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)
        controller.connectToAvailableCamera()

        gateway.detach(camera)
        controller.onCameraDetached(camera)
        controller.refreshAvailableCameras()

        assertEquals(1, gateway.openCount)
        assertFalse(controller.connectionState.value is UsbPtpConnectionState.Connected)
    }

    @Test
    fun shouldNotTearDownSession_whenCamerasAreRefreshedForUiRecreation() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)
        controller.connectToAvailableCamera()

        controller.refreshAvailableCameras()

        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertEquals(1, gateway.openCount)
        assertEquals(0, gateway.lastSession.closeCalls)
    }

    @Test
    fun shouldStopAtErrorWithReason_whenConnectFails() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        gateway.openFailure = IllegalStateException("handshake refused")
        val controller = controller(gateway)

        controller.connectToAvailableCamera()

        val state = controller.connectionState.value as UsbPtpConnectionState.Error
        assertEquals("connect_failed", state.reason)
        assertFalse(controller.connectionState.value is UsbPtpConnectionState.Connected)
        assertEquals(1, gateway.openAttempts)
    }

    @Test
    fun shouldNotRetryByItself_whenConnectFailed() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        gateway.openFailure = IllegalStateException("handshake refused")
        val controller = controller(gateway)
        controller.connectToAvailableCamera()

        controller.refreshAvailableCameras()

        assertEquals(1, gateway.openAttempts)
    }

    @Test
    fun shouldConnectOnUserRetry_whenPreviousConnectFailed() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        gateway.openFailure = IllegalStateException("handshake refused")
        val controller = controller(gateway)
        controller.connectToAvailableCamera()

        gateway.openFailure = null
        controller.connectToAvailableCamera()

        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertEquals(2, gateway.openAttempts)
        assertEquals(1, gateway.openCount)
    }

    @Test
    fun shouldTearDownSession_whenSyncLoopFails() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        gateway.configureSession = { session ->
            session.syncBody = { throw IllegalStateException("link lost") }
        }
        val controller = controller(gateway)

        controller.connectToAvailableCamera()

        assertFalse(controller.connectionState.value is UsbPtpConnectionState.Connected)
        val state = controller.connectionState.value as UsbPtpConnectionState.Disconnected
        assertEquals("sync_failed", state.reason)
        assertEquals(1, gateway.lastSession.closeCalls)
        assertEquals(1, gateway.openCount)
    }

    @Test
    fun shouldReportModeMismatch_whenSessionHasNoStorage() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        gateway.configureSession = { session ->
            session.syncBody = { throw PtpStorageUnavailableException("no storage") }
        }
        val controller = controller(gateway)

        controller.connectToAvailableCamera()

        val state = controller.connectionState.value as UsbPtpConnectionState.Error
        assertEquals("camera_storage_unavailable", state.reason)
    }

    @Test
    fun shouldRouteTransferProgressToNewestListener_whenListenerIsReplaced() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)
        controller.connectToAvailableCamera()

        val first = RecordingTransferListener()
        val second = RecordingTransferListener()
        controller.setFileTransferListener(first)
        gateway.lastSession.syncEnvironment.transferListener.onFileTransfer(7, 100, 40)
        controller.setFileTransferListener(second)
        gateway.lastSession.syncEnvironment.transferListener.onFileTransfer(7, 100, 80)

        assertEquals(listOf(Triple(7, 100, 40)), first.events)
        assertEquals(listOf(Triple(7, 100, 80)), second.events)
    }

    @Test
    fun shouldRouteDownloadCompletionToNewestListener_whenListenerIsReplaced() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)
        controller.connectToAvailableCamera()

        val first = RecordingDownloadedListener()
        val second = RecordingDownloadedListener()
        val firstFile = tempFolder.newFile("first.jpg")
        val secondFile = tempFolder.newFile("second.jpg")
        controller.setFileDownloadedListener(first)
        gateway.lastSession.syncEnvironment.downloadedListener.onFileDownloaded(1, firstFile, 5)
        controller.setFileDownloadedListener(second)
        gateway.lastSession.syncEnvironment.downloadedListener.onFileDownloaded(2, secondFile, 6)

        assertEquals(listOf(firstFile), first.files)
        assertEquals(listOf(secondFile), second.files)
    }

    @Test
    fun shouldRouteTransferFinishedToNewestListener_whenListenerIsReplaced() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)
        controller.connectToAvailableCamera()

        val first = mutableListOf<String>()
        val second = mutableListOf<String>()
        controller.setFileTransferFinishedListener { success -> first += "first:$success" }
        gateway.lastSession.syncEnvironment.transferFinishedListener.onFileTransferFinished(true)
        controller.setFileTransferFinishedListener { success -> second += "second:$success" }
        gateway.lastSession.syncEnvironment.transferFinishedListener.onFileTransferFinished(false)

        assertEquals(listOf("first:true"), first)
        assertEquals(listOf("second:false"), second)
    }

    @Test
    fun shouldKeepNewTransferFinishedSeparateFromOldDownloadedIngest() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)
        controller.connectToAvailableCamera()

        val progress = mutableListOf<Int>()
        val downloaded = mutableListOf<File>()
        var finished = 0
        controller.setFileTransferListener { handle, _, _ -> progress += handle }
        controller.setFileDownloadedListener { _, file, _ -> downloaded += file }
        controller.setFileTransferFinishedListener { _ -> finished++ }
        val environment = gateway.lastSession.syncEnvironment

        // Old stack: progress, then the downloaded listener performs ingest once.
        environment.transferListener.onFileTransfer(1, 100, 50)
        val oldFile = tempFolder.newFile("old-stack.jpg")
        environment.downloadedListener.onFileDownloaded(1, oldFile, 5)

        assertEquals(listOf(1), progress)
        assertEquals(listOf(oldFile), downloaded)
        assertEquals("old ingest must not fire the new-stack finish callback", 0, finished)

        // New stack: completion ends transfer state without invoking the old ingest listener.
        environment.transferFinishedListener.onFileTransferFinished(true)

        assertEquals(1, finished)
        assertEquals("new-stack finish must not re-trigger old ingest", listOf(oldFile), downloaded)
    }

    @Test
    fun shouldStopDeliveringCallbacks_whenListenerIsCleared() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)
        controller.connectToAvailableCamera()

        val listener = RecordingTransferListener()
        controller.setFileTransferListener(listener)
        controller.setFileTransferListener(null)
        gateway.lastSession.syncEnvironment.transferListener.onFileTransfer(7, 100, 40)

        assertTrue(listener.events.isEmpty())
    }

    @Test
    fun shouldOpenNewSessionAfterOldOneWasUnplugged_whenUserConnectsAgain() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)
        controller.connectToAvailableCamera()
        gateway.detach(camera)
        controller.onCameraDetached(camera)

        gateway.grant(camera)
        controller.connectToAvailableCamera()

        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertEquals(2, gateway.openCount)
        assertEquals(1, gateway.sessions.first().closeCalls)
    }

    @Test
    fun shouldAllowOneSessionPerProcess_whenTwoCamerasAreAttached() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        gateway.grant(otherCamera)
        val controller = controller(gateway)

        controller.connectToAvailableCamera()
        controller.connectToAvailableCamera()

        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertEquals(1, gateway.openCount)
    }

    @Test
    fun shouldOpenOneSession_whenSameDeviceIsConnectedConcurrently() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val openGate = CompletableDeferred<Unit>()
        gateway.openSessionGate = openGate
        val controller = controller(gateway)

        controller.connectToAvailableCamera()
        assertEquals(UsbPtpConnectionState.Connecting(camera), controller.connectionState.value)

        // A second tap arrives while the first handshake is suspended.
        controller.connectToAvailableCamera()
        assertEquals(1, gateway.openAttempts)

        openGate.complete(Unit)

        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertEquals(1, gateway.openCount)
    }

    @Test
    fun shouldDisconnectWithoutOpening_whenUnpluggedWhileWaitingForPermission() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.attach(camera)
        val controller = controller(gateway)
        controller.connectToAvailableCamera()

        gateway.detach(camera)
        controller.onCameraDetached(camera)

        val state = controller.connectionState.value as UsbPtpConnectionState.Disconnected
        assertEquals("usb_detached", state.reason)
        assertEquals(0, gateway.openCount)
    }

    @Test
    fun shouldIgnoreLatePermissionResult_whenUnpluggedWhileWaiting() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.attach(camera)
        val controller = controller(gateway)
        controller.connectToAvailableCamera()
        gateway.detach(camera)
        controller.onCameraDetached(camera)

        // The dialog result lands after the user already pulled the cable.
        controller.onUsbPermissionResult()

        val state = controller.connectionState.value as UsbPtpConnectionState.Disconnected
        assertEquals("usb_detached", state.reason)
        assertEquals(0, gateway.openCount)
    }

    @Test
    fun shouldCloseLateSession_whenUnpluggedWhileHandshakeIsInFlight() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val openGate = CompletableDeferred<Unit>()
        gateway.configureSession = { session -> session.openGate = openGate }
        val controller = controller(gateway)

        controller.connectToAvailableCamera()
        assertEquals(1, gateway.openCount)
        assertTrue(controller.connectionState.value is UsbPtpConnectionState.Connecting)

        gateway.detach(camera)
        controller.onCameraDetached(camera)
        assertEquals(
            UsbPtpConnectionState.Disconnected(camera, "usb_detached"),
            controller.connectionState.value,
        )

        // The handshake that was already in flight now completes.
        openGate.complete(Unit)

        assertEquals(
            UsbPtpConnectionState.Disconnected(camera, "usb_detached"),
            controller.connectionState.value,
        )
        assertEquals(1, gateway.lastSession.closeCalls)
        assertTrue(gateway.lastSession.closed)
        assertEquals(1, gateway.openAttempts)
    }

    @Test
    fun shouldStayConnected_whenAnUnrelatedDeviceIsUnplugged() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)
        controller.connectToAvailableCamera()

        controller.onCameraDetached(otherCamera)

        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertEquals(0, gateway.lastSession.closeCalls)
        assertEquals(1, gateway.openCount)
    }

    @Test
    fun shouldKeepNewSession_whenOldSyncFailureFinishesClosing() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        gateway.grant(otherCamera)
        val closeGate = CompletableDeferred<Unit>()
        gateway.configureSession = { session ->
            session.closeGate = closeGate
            session.syncBody = { throw IllegalStateException("link lost") }
        }
        val controller = controller(gateway)

        // The first session's loop fails and its teardown is suspended inside close().
        controller.connectToAvailableCamera()
        val failing = gateway.lastSession
        assertTrue(controller.connectionState.value is UsbPtpConnectionState.Disconnecting)

        // The user reconnects while that teardown is still in flight.
        gateway.detach(camera)
        gateway.configureSession = {}
        controller.connectToAvailableCamera()
        val replacement = gateway.lastSession
        assertEquals(UsbPtpConnectionState.Connected(otherCamera), controller.connectionState.value)

        closeGate.complete(Unit)

        assertEquals(UsbPtpConnectionState.Connected(otherCamera), controller.connectionState.value)
        assertEquals(1, failing.closeCalls)
        assertEquals(0, replacement.closeCalls)
        assertFalse(replacement.closed)
        assertEquals(2, gateway.openCount)
    }

    @Test
    fun shouldCloseLateSession_whenReconnectedSameDeviceBeforeOldHandshakeFinishes() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val oldOpenGate = CompletableDeferred<Unit>()
        gateway.configureSession = { session -> session.openGate = oldOpenGate }
        val controller = controller(gateway)

        controller.connectToAvailableCamera()
        val oldSession = gateway.lastSession

        // Unplug, then reconnect the same device while the old handshake is still suspended.
        gateway.detach(camera)
        controller.onCameraDetached(camera)
        gateway.grant(camera)
        gateway.configureSession = {}
        controller.connectToAvailableCamera()
        val newSession = gateway.lastSession
        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)

        // The superseded handshake now completes; it must not replace the live session.
        oldOpenGate.complete(Unit)

        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertEquals(1, oldSession.closeCalls)
        assertEquals(0, newSession.closeCalls)
        assertFalse(newSession.closed)
        assertEquals(2, gateway.openCount)
    }

    @Test
    fun shouldForwardDeleteToTheConnectedSession_whenConnected() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)
        controller.connectToAvailableCamera()
        val session = gateway.lastSession
        session.objectSnapshotResult = CameraObjectSnapshot(
            storageId = 1,
            isFolder = false,
            isProtected = false,
        )
        session.storageAcceptsWritesResult = true
        session.deleteResponse = PtpStatus.OK

        val result = runBlocking { controller.deleteOnCamera(42) }

        assertEquals(CameraDeleteResult.Deleted, result)
        assertEquals(1, session.deleteCalls)
    }

    @Test
    fun shouldRethrowCancellation_whenDeleteIsCancelled() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)
        controller.connectToAvailableCamera()
        gateway.lastSession.objectSnapshotResult = CameraObjectSnapshot(
            storageId = 1,
            isFolder = false,
            isProtected = false,
        )
        gateway.lastSession.deleteFailure = CancellationException("cancelled")

        val thrown = runCatching {
            runBlocking { controller.deleteOnCamera(42) }
        }.exceptionOrNull()

        // A generic catch-all in the delete path would have turned this into Failed(...).
        assertTrue(thrown is CancellationException)
    }

    @Test
    fun shouldForwardRemoteCaptureToSession_whenSupported() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val controller = controller(gateway)
        controller.connectToAvailableCamera()
        val session = gateway.lastSession
        session.supportsRemoteCapture = true
        session.remoteCaptureResult = true

        val captured = runBlocking { controller.remoteCapture() }

        assertTrue(captured)
        assertEquals(1, session.remoteCaptureCalls)
    }

    @Test
    fun shouldNotStartSyncLoop_whenDisconnectedBetweenInstallAndStart() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val dispatcher = ManualDispatcher()
        val controller = UsbPtpConnectionController(gateway, dispatcher, PtpDiagnosticSink.NoOp)

        // Let the connect task install the session and queue the lazy loop, but not start it.
        controller.connectToAvailableCamera()
        dispatcher.runNext()
        val session = gateway.lastSession
        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)

        // A detach arrives before the queued loop is allowed to run.
        controller.onCameraDetached(camera)
        dispatcher.runLast()
        dispatcher.runAll()

        assertEquals(
            UsbPtpConnectionState.Disconnected(camera, "usb_detached"),
            controller.connectionState.value,
        )
        assertEquals(0, session.syncCalls)
        assertEquals(1, session.closeCalls)
    }

    @Test
    fun shouldNotPublishConnectError_whenHandshakeFailsAfterUnplug() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        val openGate = CompletableDeferred<Unit>()
        gateway.configureSession = { session ->
            session.openGate = openGate
            session.openFailure = IllegalStateException("handshake refused")
        }
        val controller = controller(gateway)
        controller.connectToAvailableCamera()

        gateway.detach(camera)
        controller.onCameraDetached(camera)
        openGate.complete(Unit)

        assertEquals(
            UsbPtpConnectionState.Disconnected(camera, "usb_detached"),
            controller.connectionState.value,
        )
        assertEquals(1, gateway.lastSession.closeCalls)
    }

    @Test
    fun shouldPublishConnectedBeforeSyncLoopRuns() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        lateinit var controller: UsbPtpConnectionController
        var stateDuringSync: UsbPtpConnectionState? = null
        gateway.configureSession = { session ->
            session.syncBody = { stateDuringSync = controller.connectionState.value }
        }
        controller = controller(gateway)

        controller.connectToAvailableCamera()

        assertEquals(UsbPtpConnectionState.Connected(camera), stateDuringSync)
    }

    @Test
    fun shouldKeepNewConnection_whenPermissionFailureIsRecordedAfterReconnect() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.attach(camera)
        val dispatcher = ManualDispatcher()
        val controller = UsbPtpConnectionController(gateway, dispatcher, PtpDiagnosticSink.NoOp)
        controller.connectToAvailableCamera()
        dispatcher.runAll()
        assertEquals(
            UsbPtpConnectionState.PermissionRequested(camera),
            controller.connectionState.value,
        )

        // A reconnect lands while the denied result is being recorded, i.e. exactly in the
        // gap between deciding the request failed and committing that failure.
        gateway.onPermissionResult = {
            gateway.onPermissionResult = null
            gateway.grant(camera)
            controller.connectToAvailableCamera()
            dispatcher.runAll()
        }
        controller.onUsbPermissionResult()
        dispatcher.runAll()

        // The late "permission denied" must not overwrite the session that just connected.
        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertEquals(1, gateway.openCount)
    }

    @Test
    fun shouldKeepNewConnection_whenConnectFailureIsRecordedAfterReconnect() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.grant(camera)
        gateway.openFailure = IllegalStateException("handshake refused")
        val dispatcher = ManualDispatcher()
        lateinit var controller: UsbPtpConnectionController
        val sink = TriggeringDiagnosticSink { event ->
            if (event == "connect_failed") {
                gateway.openFailure = null
                controller.connectToAvailableCamera()
                dispatcher.runAll()
            }
        }
        controller = UsbPtpConnectionController(gateway, dispatcher, sink)

        controller.connectToAvailableCamera()
        dispatcher.runAll()

        // The failure outcome must be committed before the retry it triggered can connect.
        assertEquals(UsbPtpConnectionState.Connected(camera), controller.connectionState.value)
        assertEquals(1, gateway.openCount)
    }

    @Test
    fun shouldExposeAndClearCameraInfo_whenSessionDescribesCamera() {
        val gateway = ScriptedUsbCameraGateway()
        gateway.attach(camera)
        val info = CameraSessionInfo(
            model = "Canon EOS R5",
            storages = listOf(
                CameraStorageInfo(
                    label = "Card A",
                    description = "Main card",
                    readOnly = false,
                    capacityKb = 64_000_000,
                    freeKb = 32_000_000,
                )
            )
        )
        gateway.configureSession = { it.describeInfo = info }
        val controller = controller(gateway)

        controller.connectToAvailableCamera()
        gateway.grant(camera)
        controller.onUsbPermissionResult()

        assertEquals(info, controller.cameraInfo())
        assertEquals(1, gateway.lastSession.describeCalls)

        controller.disconnect()

        assertNull(controller.cameraInfo())
    }
}
