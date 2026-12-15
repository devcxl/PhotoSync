package cn.devcxl.photosync.gphoto

import android.content.Context
import android.hardware.usb.UsbManager

import java.io.File

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.BuildConfig
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.ptp.camera.CameraEnumeration
import cn.devcxl.photosync.ptp.camera.CameraObjectSource
import cn.devcxl.photosync.ptp.diagnostics.PtpDiagnosticSink
import cn.devcxl.photosync.ptp.manager.AndroidUsbCameraGateway
import cn.devcxl.photosync.ptp.manager.CameraObjectSnapshot
import cn.devcxl.photosync.ptp.manager.CameraSession
import cn.devcxl.photosync.ptp.manager.CameraSessionInfo
import cn.devcxl.photosync.ptp.manager.CameraStorageInfo
import cn.devcxl.photosync.ptp.manager.CameraSyncEnvironment
import cn.devcxl.photosync.ptp.manager.UsbCameraGateway
import cn.devcxl.photosync.ptp.manager.UsbPtpDeviceId
import cn.devcxl.photosync.ptp.manager.toUsbPtpDeviceId
import cn.devcxl.photosync.ptp.protocol.PtpStatus

/**
 * Debug-only gphoto2 gateway.
 *
 * Enumeration and USB permission stay on [AndroidUsbCameraGateway]; only the session open
 * changes, so Android still owns the authorization prompt and the attached-device list.
 */
internal class GphotoUsbCameraGateway(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher,
    private val diagnosticSink: PtpDiagnosticSink,
) : UsbCameraGateway by AndroidUsbCameraGateway(context.applicationContext, ioDispatcher, diagnosticSink) {
    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager

    override suspend fun openSession(deviceId: UsbPtpDeviceId): CameraSession {
        var created: GphotoCameraSession? = null
        try {
            return withContext(ioDispatcher) {
                val device = usbManager.deviceList.values
                    .firstOrNull { it.toUsbPtpDeviceId() == deviceId }
                    ?: throw IllegalStateException("USB device is no longer attached")
                if (!usbManager.hasPermission(device)) {
                    throw IllegalStateException("USB permission is missing")
                }
                val connection = usbManager.openDevice(device)
                    ?: throw IllegalStateException("USB device could not be opened")
                val fd = try {
                    connection.fileDescriptor
                } catch (error: RuntimeException) {
                    connection.close()
                    throw error
                }
                if (fd < 0) {
                    connection.close()
                    throw IllegalStateException("USB file descriptor is unavailable")
                }

                val fdHandle = object : GphotoFdHandle {
                    override val fd: Int = fd
                    override fun close() {
                        connection.close()
                    }
                }
                val runtime = try {
                    GphotoSessionRuntime.create(
                        fdHandle = fdHandle,
                        camlibDirectory = appContext.applicationInfo.nativeLibraryDir,
                        homeDirectory = appContext.filesDir.absolutePath,
                    )
                } catch (error: LinkageError) {
                    connection.close()
                    throw error
                } catch (error: RuntimeException) {
                    connection.close()
                    throw error
                }
                GphotoCameraSession(deviceId, runtime, ioDispatcher, diagnosticSink)
                    .also { created = it }
            }
        } catch (error: CancellationException) {
            // A cancelled withContext discards an already-completed result, so the session
            // that owns the authorized fd would otherwise be leaked. close() is
            // NonCancellable and idempotent, so releasing here is safe even if the caller
            // also closes the session it never received. Cleanup failure must not replace
            // the original cancellation.
            releaseAfterCancelledOpen(
                close = { created?.close() },
                recordFailure = { cleanupError ->
                    recordCloseFailure(
                        diagnosticSink = diagnosticSink,
                        event = "session_cancel_cleanup_failed",
                        error = cleanupError,
                    )
                },
            )
            throw error
        }
    }
}

/**
 * Records a close/cleanup failure without copying the native message into logs.
 *
 * The native reason can contain camera-reported text; diagnostics keep only the typed code
 * and a fixed stage marker. The original cancellation/close exception remains the caller's
 * failure, so this function never throws.
 */
private fun recordCloseFailure(
    diagnosticSink: PtpDiagnosticSink,
    event: String,
    error: Throwable?,
) {
    val code = (error as? GphotoSessionException)?.code ?: 0
    Timber.w("gphoto2 %s failed (code=%d)", event, code)
    runCatching {
        diagnosticSink.record(
            tag = "gphoto2",
            event = event,
            fields = mapOf("code" to code, "stage" to "native_close"),
        )
    }
}

/**
 * Runs a best-effort close after a cancelled open.
 *
 * The caller must still rethrow its original CancellationException. This helper only records
 * the cleanup failure, so a close error can neither replace the cancellation nor disappear.
 */
internal suspend fun releaseAfterCancelledOpen(
    close: suspend () -> Unit,
    recordFailure: (Throwable?) -> Unit,
) {
    try {
        close()
    } catch (error: Throwable) {
        recordFailure(error)
    }
}

/**
 * CameraSession over one libgphoto2 fd session.
 *
 * Read-only unless the explicit handle-automatic build switch selects real handles. The old
 * directory/name import and the removed manual pending path are never used automatically.
 */
internal class GphotoCameraSession(
    override val deviceId: UsbPtpDeviceId,
    private val runtime: GphotoSessionRuntime,
    private val ioDispatcher: CoroutineDispatcher,
    private val diagnosticSink: PtpDiagnosticSink,
) : CameraSession {
    private val lock = Mutex()
    private var closed = false
    private var info: GphotoSessionInfo? = null
    @Volatile
    private var eventSession: GphotoEventSession? = null
    @Volatile
    private var deferredCloseScheduled = false
    /** Deletion is offered only for the explicit real-handle build and active handle path. */
    override val supportsObjectDeletion: Boolean
        get() = handleAutoSyncEnabled()
    override val supportsHandleLedgerDeletion: Boolean
        get() = supportsObjectDeletion
    override val supportsRemoteCapture: Boolean = false

    private val deletion = GphotoHandleDeletion(
        access = object : GphotoDeleteAccess {
            override fun describe(): GphotoSessionInfo? = runtime.describe()

            override fun listObjectHandleRefs(): GphotoObjectHandleRefListing =
                runtime.listObjectHandleRefs()

            override fun getObjectHandleDetail(storageId: Long, handle: Long): GphotoObjectHandle =
                runtime.getObjectHandleDetail(storageId, handle)

            override fun deleteObjectByHandle(handle: GphotoObjectHandle): GphotoObjectDeleteResult =
                runtime.deleteObjectByHandle(handle)

            override fun currentSessionGeneration(): Long = runtime.currentSessionGeneration()

            override fun isActiveGeneration(generation: Long): Boolean =
                runtime.isActiveGeneration(generation)
        },
        enabled = ::handleAutoSyncEnabled,
    )
    override val newStackImportAllowed: Boolean
        get() = importEnabled()

    override suspend fun open() = lock.withLock {
        if (closed) {
            throw GphotoSessionException(0, "gphoto2 camera session is closed")
        }
        val opened = try {
            withContext(ioDispatcher) { runtime.open() }
        } catch (error: CancellationException) {
            // The native open is a blocking call and withContext drops its result when the
            // caller is cancelled. Do not leave the fd or a half-open native session behind:
            // release both here and mark the session closed so the caller's close is a no-op.
            // A cleanup failure is recorded, but the original cancellation still wins.
            releaseAfterCancelledOpen(
                close = {
                    withContext(ioDispatcher + NonCancellable) {
                        if (!closed) {
                            closed = true
                            info = null
                            val closeError = runtime.close()
                            if (closeError != null) {
                                throw GphotoSessionException(0, "native camera close failed")
                            }
                        }
                    }
                },
                recordFailure = { cleanupError ->
                    recordCloseFailure(
                        diagnosticSink = diagnosticSink,
                        event = "session_cancel_cleanup_failed",
                        error = cleanupError,
                    )
                },
            )
            throw error
        }
        info = opened
        Timber.d("gphoto2 session ready: model=%s storages=%d", opened.model, opened.storages.size)
        diagnosticSink.record(
            tag = "gphoto2",
            event = "session_ready",
            fields = mapOf(
                "model" to opened.model,
                "storages" to opened.storages.size,
            ),
        )
    }

    override suspend fun close() {
        // Teardown must finish even when the caller was cancelled: native exit runs first,
        // then the Android fd is released by the runtime. A timeout must not cancel between
        // those two steps: closing the fd while libgphoto2 is still inside gp_camera_exit
        // would invalidate the descriptor it is using.
        withContext(NonCancellable) {
            lock.withLock {
                if (closed) return@withLock
                // Stop future event steps and let an in-flight wait/stage/ingest finish. If it
                // does not drain, keep the session open and report it instead of closing the
                // fd underneath a native/VFS read.
                if (deferredCloseScheduled) return@withLock
                val activeEvent = eventSession
                if (activeEvent != null) {
                    activeEvent.stop()
                    val drained = GphotoEventCloseBudget.awaitDrained(
                        running = { activeEvent.status.running },
                        budgetMs = EVENT_CLOSE_DRAIN_TIMEOUT_MS,
                    )
                    if (drained) {
                        // Re-check after the in-flight wait/stage/ingest drained. A pending
                        // transient is preserved before the fd is released, but a capture
                        // that exists only in the camera VFS must not be dropped: keep the
                        // session (and its owner) alive so a later close can retry.
                        if (preservePendingBeforeRelease(activeEvent) ==
                            TransientPreservation.UNPERSISTED
                        ) {
                            return@withLock
                        }
                    } else {
                        // The stop request was delivered, but a native wait/stage/ingest is
                        // still in flight. Schedule a drain-and-close instead of leaving the
                        // fd permanently owned. runtime.close() still waits on the session
                        // monitor, so it cannot close the descriptor under a native read.
                        recordCloseFailure(diagnosticSink, "event_close_deferred", null)
                        deferredCloseScheduled = true
                        scheduleEventDrainAndClose(activeEvent)
                        return@withLock
                    }
                }
                closed = true
                info = null
                eventSession = null
                        val closeError = try {
                    withContext(ioDispatcher) { runtime.close() }
                } catch (error: Throwable) {
                    recordCloseFailure(diagnosticSink, "session_close_failed", error)
                    throw error
                }
                if (closeError != null) {
                    recordCloseFailure(diagnosticSink, "session_close_failed", null)
                    throw GphotoSessionException(0, "native camera close failed")
                }
            }
        }
    }

    override suspend fun describeCamera(): CameraSessionInfo? = lock.withLock {
        info?.toCameraSessionInfo()
    }

    /**
     * First-connect directory for the explicit event-test path only.
     *
     * Ordinary new-stack sessions stay read-only and never list the card by themselves.
     * Automatic import uses [handleObjectCatalogue] instead of this weak path.
     */
    override suspend fun objectCatalogue(): CameraEnumeration? {
        // The ordinary new-stack session is read-only. A directory catalogue is exposed only
        // to the explicit event-test path, which needs the initial snapshot for its journal;
        // automatic import never uses this weak path.
        if (!eventTestEnabled()) return null
        return withContext(ioDispatcher) { runtime.catalogue() }
    }

    /**
     * Real-handle automatic catalogue.
     *
     * Only the explicit `handles` build switch selects this path. It re-enumerates the
     * active session through `GetObjectHandles`; the returned descriptors carry the
     * explicit `ptp-handle:` identity and a per-storage scope. Partial listings stay
     * incomplete so the first complete scan can establish the baseline.
     */
    override suspend fun handleObjectCatalogue(): CameraEnumeration? {
        if (!handleAutoSyncEnabled()) return null
        return withContext(ioDispatcher) {
            runtime.listObjectHandleRefs().toCameraEnumeration()
        }
    }

    /**
     * Automatic source: real handles only.
     *
     * There is no directory/name fallback. A non-handle session returns null, and the
     * controller keeps it read-only (or drives the explicit event-test path via [runSync]).
     */
    override suspend fun openObjectSource(environment: CameraSyncEnvironment): CameraObjectSource? {
        if (environment.handleAutoSync) {
            val acceptance = if (BuildConfig.GPHOTO2_HANDLE_ACCEPTANCE) {
                GphotoHandleAcceptance(
                    records = environment.syncRecords,
                    journal = environment.photoJournal,
                    initialPlan = environment.initialPlan,
                    diagnosticSink = environment.diagnosticSink,
                )
            } else {
                null
            }
            return GphotoHandleObjectSource(
                handles = GphotoRuntimeHandleAccess(runtime),
                ioDispatcher = ioDispatcher,
                transferListener = environment.transferListener,
                acceptance = acceptance,
                transferFinishedListener = environment.transferFinishedListener,
                diagnosticSink = environment.diagnosticSink,
            )
        }
        return null
    }

    /** The new stack no longer exposes the removed pending/manual import path. */
    override suspend fun importObject(key: SyncRecordKey, destination: File?): Boolean? = null

    override suspend fun remoteCapture(): Boolean = false

    override suspend fun objectSnapshot(handle: Int): CameraObjectSnapshot? = withContext(ioDispatcher) {
        deletion.objectSnapshot(handle)
    }

    override suspend fun storageAcceptsWrites(storageId: Int): Boolean = withContext(ioDispatcher) {
        deletion.storageAcceptsWrites(storageId)
    }

    override suspend fun deleteObject(handle: Int): Int = withContext(ioDispatcher) {
        deletion.deleteObject(handle)
    }

    override suspend fun deleteObject(handle: Int, snapshot: CameraObjectSnapshot): Int =
        withContext(ioDispatcher) {
            deletion.deleteObject(handle, snapshot)
        }

    /**
     * Without event mode there is no source and the session stays read-only: hold the
     * connection until the controller cancels it on disconnect. With the explicit event test
     * switch, start one policy-checked event session and drive it; unknown capability or a
     * missing permission returns here without ever calling wait.
     */
    override suspend fun runSync(environment: CameraSyncEnvironment) {
        if (!eventTestEnabled()) {
            awaitCancellation()
            return
        }
        val session = GphotoEventTestAdapter(runtime, environment, ioDispatcher).start()
        if (session == null) {
            // No trusted capability/permission/staging: stay read-only, do not wait.
            awaitCancellation()
            return
        }
        val shouldRun = lock.withLock {
            if (closed) {
                false
            } else {
                eventSession = session
                true
            }
        }
        if (!shouldRun) {
            session.stop()
            return
        }
        GphotoEventTestDriver(session, environment.diagnosticSink).run()
    }

    private fun importEnabled(): Boolean =
        GphotoImportPolicy.enabled(
            importFlag = BuildConfig.GPHOTO2_INCREMENTAL_IMPORT,
            newStack = BuildConfig.GPHOTO2_NEW_STACK,
        )

    /** The standalone handle build is the only variant that selects real-handle auto sync. */
    private fun handleAutoSyncEnabled(): Boolean =
        BuildConfig.GPHOTO2_HANDLE_AUTOSYNC &&
            importEnabled() &&
            !eventTestEnabled()

    private fun eventTestEnabled(): Boolean =
        GphotoEventTestSwitch.enabled(
            eventFlag = BuildConfig.GPHOTO2_EVENT_TEST,
            importFlag = BuildConfig.GPHOTO2_INCREMENTAL_IMPORT,
            newStack = BuildConfig.GPHOTO2_NEW_STACK,
        )

    private enum class TransientPreservation {
        /** Nothing was waiting for the session. */
        NOTHING,

        /** The capture is durable: a complete host file (with journal proof) exists. */
        PERSISTED,

        /** The capture still lives only in the camera VFS and must not be released. */
        UNPERSISTED,
    }

    /**
     * Explicit, no-wait preservation of a pending/retained transient before fd release.
     *
     * A complete host file is already durable even when ingest still fails, so it is reported
     * separately from a capture that has not been streamed out of the camera VFS. The latter
     * blocks release: closing the fd would discard the only copy and lose the owner/pending
     * item, so [close] keeps the session open and retryable instead.
     */
    private suspend fun preservePendingBeforeRelease(event: GphotoEventSession): TransientPreservation {
        val status = event.status
        if (status.pendingTransient == null && status.retainedTransientItem == null) {
            return TransientPreservation.NOTHING
        }
        return try {
            when (event.retryRetainedTransient()) {
                is GphotoEventOutcome.TransientStaged -> {
                    diagnosticSink.record(
                        "gphoto2",
                        "event_close_pending_preserved",
                        emptyMap(),
                    )
                    TransientPreservation.PERSISTED
                }
                else -> classifyPreservationFailure(event)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            recordCloseFailure(
                diagnosticSink,
                "event_close_pending_preserve_failed",
                error,
            )
            classifyPreservationFailure(event)
        }
    }

    private fun classifyPreservationFailure(event: GphotoEventSession): TransientPreservation {
        val status = event.status
        if (status.completeFileRetained && status.retainedStagingFile != null) {
            // The bytes are already on the host and recorded in the journal; recovery can
            // finish the ingest after the fd is released.
            diagnosticSink.record(
                "gphoto2",
                "event_close_pending_persisted",
                emptyMap(),
            )
            return TransientPreservation.PERSISTED
        }
        diagnosticSink.record(
            "gphoto2",
            "event_close_blocked_unpersisted",
            mapOf("retryable" to true),
        )
        return TransientPreservation.UNPERSISTED
    }

    /**
     * Lets an in-flight event step finish, then releases the native session/fd.
     *
     * The thread is a last-resort scheduler only: runtime.close() waits on the same native
     * monitor as the wait/stage, so a forced release cannot close the descriptor underneath
     * libgphoto2. If the step still has not drained by the hard deadline, the close attempt is
     * still queued and reported rather than silently dropping the fd.
     */
    private fun scheduleEventDrainAndClose(event: GphotoEventSession) {
        Thread({
            val noticeAt = System.currentTimeMillis() + EVENT_CLOSE_WAIT_NOTICE_MS
            var noticed = false
            // Never force-close while the event consumer is still inside a native wait/stage/
            // ingest. If it never drains, keep the session released-from-new-opens (the
            // one-shot fd contract blocks a second session) and report the unreleased state.
            while (event.status.running) {
                if (!noticed && System.currentTimeMillis() >= noticeAt) {
                    noticed = true
                    recordCloseFailure(diagnosticSink, "event_close_still_running", null)
                }
                Thread.sleep(50)
            }
            val preserved = runBlocking { preservePendingBeforeRelease(event) }
            if (preserved == TransientPreservation.UNPERSISTED) {
                // Keep the fd and the pending/retained item owned; a later close can retry.
                // Never report this as recovered, and never start a new session over it.
                deferredCloseScheduled = false
                return@Thread
            }
            runBlocking {
                lock.withLock {
                    if (closed) return@withLock
                    closed = true
                    info = null
                    eventSession = null
                    deferredCloseScheduled = false
                    val closeError = try {
                        runtime.close()
                    } catch (error: Throwable) {
                        recordCloseFailure(diagnosticSink, "session_close_failed", error)
                        return@withLock
                    }
                    if (closeError != null) {
                        recordCloseFailure(diagnosticSink, "session_close_failed", null)
                    }
                }
            }
        }, "gphoto-event-close-drain").apply {
            isDaemon = true
        }.start()
    }

    private companion object {
        /** The native wait is bounded; this leaves room for one stage/ingest drain. */
        const val EVENT_CLOSE_DRAIN_TIMEOUT_MS = 35_000L

        /** When to report that the deferred drain is still waiting; it never force-closes. */
        const val EVENT_CLOSE_WAIT_NOTICE_MS = 60_000L
    }

    private fun GphotoSessionInfo.toCameraSessionInfo(): CameraSessionInfo = CameraSessionInfo(
        model = model,
        storages = storages.map { storage ->
            CameraStorageInfo(
                label = storage.label,
                description = storage.description,
                readOnly = storage.readOnly,
                capacityKb = storage.capacityKb,
                freeKb = storage.freeKb,
            )
        },
        serialNumber = serialNumber,
    )
}
