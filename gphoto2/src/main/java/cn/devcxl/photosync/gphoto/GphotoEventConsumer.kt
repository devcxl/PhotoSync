package cn.devcxl.photosync.gphoto

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

import kotlin.coroutines.cancellation.CancellationException

/**
 * Internal shared event consumer for the Canon EOS, Nikon and Sony PC Remote paths.
 *
 * A consumer is bound to exactly one session-scoped [GphotoEventLease]. The wait and the
 * transient stage phase run inside [GphotoEventLease.withNativeLock], which is the same
 * monitor used by `GphotoSession.open/close`. The suspend ingest notification runs after that
 * monitor is released, so a slow ingest cannot block a close and the monitor is never held
 * across a coroutine suspension.
 *
 * The whole [consumeNext] step, including suspend callbacks, is single-flight. A second worker
 * gets [GphotoEventOutcome.Busy] and never touches the source, the staging handoff or a sink.
 *
 * Before every wait the consumer validates the actual session capability, the policy
 * permission and the transient staging readiness. Upstream `gp_camera_wait_for_event` can
 * prefetch a RAM capture object, so a wait must never start unless the session is known to be
 * safe without transient staging, or staging is permitted and ready.
 *
 * Stop is a request, not an interrupt. An in-flight wait or stage finishes; a consumed RAM
 * object is staged or parked for recovery, but no new ingest/sink callback is dispatched after
 * stop is observed. The in-flight flag stays set until the suspend callback returns, so the
 * caller must not close the fd while [status] reports `running`.
 */
internal class GphotoEventConsumer private constructor(
    private val lease: GphotoEventLease,
    private val policy: GphotoEventPolicy,
    private val sessionCapability: GphotoEventSessionCapability,
    private val source: GphotoEventSource,
    private val transientHandoff: GphotoTransientHandoff,
    private val transientIngest: GphotoTransientIngest,
    private val storageSink: GphotoStorageCandidateSink,
) {
    init {
        check(lease.tryClaim()) {
            "this event lease already has a consumer"
        }
    }

    val generation: Long
        get() = lease.generation

    private val inFlight = AtomicBoolean(false)

    @Volatile
    private var retainedStagingFileValue: File? = null

    @Volatile
    private var retainedTransientItemValue: GphotoTransientItem? = null

    @Volatile
    private var completeFileRetainedValue = false

    @Volatile
    private var stoppedValue: GphotoEventStopReason? = null

    @Volatile
    private var pendingTransientValue: PendingTransient? = null

    private var consecutiveFailures = 0
    private var nextSequence = 0L
    private val seenPersistentTokens = mutableSetOf<String>()
    private val seenTransientTokens = mutableSetOf<String>()

    val status: GphotoEventSessionStatus
        get() = GphotoEventSessionStatus(
            generation = generation,
            running = inFlight.get(),
            stopped = stoppedValue,
            pendingTransient = pendingTransientValue?.item,
            pendingStagingTarget = pendingTransientValue?.stagingTarget,
            retainedStagingFile = retainedStagingFileValue,
            retainedTransientItem = retainedTransientItemValue,
            completeFileRetained = completeFileRetainedValue,
        )

    /** Stops future callbacks without interrupting an in-flight wait or stage. */
    fun stop() {
        stoppedValue = GphotoEventStopReason.CONSUMER_STOPPED
    }

    /**
     * Performs one serial step: one native wait, one stage retry for a pending transient item,
     * or nothing when another worker is already inside this method.
     */
    suspend fun consumeNext(): GphotoEventOutcome {
        if (!inFlight.compareAndSet(false, true)) {
            return GphotoEventOutcome.Busy(generation)
        }
        return try {
            consumeNextSerial()
        } finally {
            inFlight.set(false)
        }
    }

    /**
     * Retries the retained transient handoff without any native wait.
     *
     * A retained complete file is offered to ingest again (the ingest contract is idempotent).
     * A partial/unknown file is re-staged to a new attempt target first. The method never calls
     * the event source and never dispatches ingest for unproven-complete data.
     */
    suspend fun retryRetainedTransient(): GphotoEventOutcome {
        if (!inFlight.compareAndSet(false, true)) {
            return GphotoEventOutcome.Busy(generation)
        }
        return try {
            retryRetainedTransientSerial()
        } finally {
            inFlight.set(false)
        }
    }

    private suspend fun consumeNextSerial(): GphotoEventOutcome {
        stoppedValue?.let { return GphotoEventOutcome.Stopped(generation, it) }
        initialStopReason()?.let { reason ->
            stoppedValue = reason
            return GphotoEventOutcome.Stopped(generation, reason)
        }
        if (!lease.isActive()) {
            return stopWith(GphotoEventStopReason.STALE_GENERATION)
        }
        retainedTransientItemValue?.let {
            // A retained handoff must be resolved explicitly; never start another wait while
            // it still owns a captured RAM object.
            return GphotoEventOutcome.TransientRetained(generation, it.sequence)
        }
        pendingTransientValue?.let { return retryPendingTransient(it) }
        capabilityStopReason()?.let { reason ->
            stoppedValue = reason
            return GphotoEventOutcome.Stopped(generation, reason)
        }

        val locked = lease.withNativeLock { consumeLockedStep() }
        return when (locked) {
            is LockedStep.Outcome -> locked.outcome
            is LockedStep.Storage -> finishStorage(locked.envelope)
            is LockedStep.TransientStaged -> finishTransient(locked)
        }
    }

    private fun initialStopReason(): GphotoEventStopReason? = when {
        !policy.allowEventChannel -> GphotoEventStopReason.EVENTS_NOT_PERMITTED
        policy.mode == GphotoEventCameraMode.CANON_EOS_REMOTE && !policy.allowCanonEosPrepare ->
            GphotoEventStopReason.CANON_EOS_PREPARE_NOT_PERMITTED
        policy.mode == GphotoEventCameraMode.SONY_CARDLESS && !policy.allowSonyCardlessEvents ->
            GphotoEventStopReason.SONY_CARDLESS_NOT_PERMITTED
        else -> null
    }

    /**
     * Pre-wait gate. Nothing below this point may call the source unless the session really
     * advertises events, the mode/capability pair is consistent, and a transient-capable
     * session has explicit staging permission plus a ready staging target.
     */
    private fun capabilityStopReason(): GphotoEventStopReason? = when {
        !sessionCapability.eventChannelAvailable ->
            GphotoEventStopReason.EVENT_CHANNEL_UNAVAILABLE
        policy.mode == GphotoEventCameraMode.SONY_CARDLESS &&
            sessionCapability.objectCapability != GphotoEventObjectCapability.TRANSIENT_CAPABLE ->
            GphotoEventStopReason.CAPABILITY_MODE_MISMATCH
        policy.mode == GphotoEventCameraMode.CANON_EOS_REMOTE &&
            sessionCapability.objectCapability != GphotoEventObjectCapability.TRANSIENT_CAPABLE ->
            GphotoEventStopReason.CAPABILITY_MODE_MISMATCH
        sessionCapability.objectCapability == GphotoEventObjectCapability.UNKNOWN ->
            GphotoEventStopReason.CAPABILITY_UNKNOWN
        sessionCapability.model.isNullOrBlank() &&
            sessionCapability.objectCapability == GphotoEventObjectCapability.STORAGE_ONLY ->
            GphotoEventStopReason.CAPABILITY_UNKNOWN
        sessionCapability.objectCapability == GphotoEventObjectCapability.TRANSIENT_CAPABLE &&
            !policy.allowTransientHandoff ->
            GphotoEventStopReason.TRANSIENT_HANDOFF_NOT_PERMITTED
        sessionCapability.objectCapability == GphotoEventObjectCapability.TRANSIENT_CAPABLE &&
            !stagingReady() ->
            GphotoEventStopReason.STAGING_NOT_READY
        else -> null
    }

    private fun stagingReady(): Boolean =
        runCatching { transientHandoff.isReady() }.getOrDefault(false)

    /** Runs under [GphotoEventLease.withNativeLock]; must never suspend. */
    private fun consumeLockedStep(): LockedStep {
        stoppedValue?.let {
            return LockedStep.Outcome(GphotoEventOutcome.Stopped(generation, it))
        }
        if (!lease.isActive()) {
            return LockedStep.Outcome(stopWith(GphotoEventStopReason.STALE_GENERATION))
        }
        val envelope = try {
            source.awaitEvent(policy.timeoutMs)
        } catch (error: GphotoEventException) {
            if (error.code == GphotoEventChannel.SESSION_INACTIVE) {
                return LockedStep.Outcome(stopWith(GphotoEventStopReason.STALE_GENERATION))
            }
            return LockedStep.Outcome(onEventFailure(error))
        }
        consecutiveFailures = 0

        if (envelope.generation != generation) {
            return LockedStep.Outcome(stopWith(GphotoEventStopReason.STALE_GENERATION))
        }
        if (!lease.isActive()) {
            return LockedStep.Outcome(stopWith(GphotoEventStopReason.STALE_GENERATION))
        }

        val stop = stoppedValue
        if (stop != null) {
            return preserveAfterStopLocked(envelope, stop)
        }

        return when (envelope.event.type) {
            GphotoEventType.TIMEOUT -> LockedStep.Outcome(GphotoEventOutcome.Idle(generation))
            GphotoEventType.FILE_ADDED -> when (envelope.event.objectScope) {
                GphotoObjectScope.TRANSIENT -> stageTransientLocked(envelope)
                GphotoObjectScope.STORAGE -> LockedStep.Storage(envelope)
                GphotoObjectScope.NONE ->
                    LockedStep.Outcome(GphotoEventOutcome.Ignored(generation, envelope.event.type))
            }
            else -> LockedStep.Outcome(GphotoEventOutcome.Ignored(generation, envelope.event.type))
        }
    }

    /**
     * A stop arrived while the wait was in flight. A consumed transient object is preserved by
     * staging it (or parking it when staging is not ready); no ingest/sink is dispatched.
     */
    private fun preserveAfterStopLocked(
        envelope: GphotoEventEnvelope,
        stop: GphotoEventStopReason,
    ): LockedStep {
        if (envelope.event.type != GphotoEventType.FILE_ADDED ||
            envelope.event.objectScope != GphotoObjectScope.TRANSIENT
        ) {
            return LockedStep.Outcome(GphotoEventOutcome.Stopped(generation, stop))
        }
        val token = when (val identity = envelope.identity) {
            is GphotoEventIdentity.Persistent ->
                return LockedStep.Outcome(GphotoEventOutcome.Stopped(generation, stop))
            is GphotoEventIdentity.Transient -> identity.token
            GphotoEventIdentity.Unknown -> null
        }
        if (token != null && token.isBlank()) {
            return LockedStep.Outcome(GphotoEventOutcome.Stopped(generation, stop))
        }
        if (token != null && token in seenTransientTokens) {
            return LockedStep.Outcome(GphotoEventOutcome.Stopped(generation, stop))
        }

        val sequence = ++nextSequence
        val item = GphotoTransientItem(generation, sequence, envelope.event, token)
        preserveItemLocked(item, token)
        return LockedStep.Outcome(GphotoEventOutcome.Stopped(generation, stop))
    }

    private fun preserveItemLocked(
        item: GphotoTransientItem,
        token: String?,
    ) {
        if (!lease.isActive()) {
            // No VFS read is allowed after close; retain only the item clue.
            retain(item, null, complete = false)
            return
        }
        val target = stagingTargetSafely(item)
        if (target == null) {
            retain(item, null, complete = false)
            return
        }
        if (!stagingReady()) {
            pendingTransientValue = PendingTransient(item, token, target)
            return
        }
        when (val staged = stageSafely(item, target)) {
            is PendingStageResult.Staged -> retain(item, staged.stagingFile, complete = true)
            is PendingStageResult.Failed ->
                retain(item, staged.stagingFile ?: target, staged.completeFileRetained)
            PendingStageResult.NotReady ->
                pendingTransientValue = PendingTransient(item, token, target)
            PendingStageResult.Inactive ->
                stoppedValue = GphotoEventStopReason.STALE_GENERATION
        }
    }

    private fun stageTransientLocked(envelope: GphotoEventEnvelope): LockedStep {
        if (!policy.allowTransientHandoff) {
            return LockedStep.Outcome(stopWith(GphotoEventStopReason.TRANSIENT_HANDOFF_NOT_PERMITTED))
        }
        val token = when (val identity = envelope.identity) {
            is GphotoEventIdentity.Persistent ->
                return LockedStep.Outcome(stopWith(GphotoEventStopReason.IDENTITY_SCOPE_MISMATCH))
            is GphotoEventIdentity.Transient -> identity.token
            GphotoEventIdentity.Unknown -> null
        }
        if (token != null && token.isBlank()) {
            return LockedStep.Outcome(stopWith(GphotoEventStopReason.IDENTITY_INVALID))
        }
        if (token != null && token in seenTransientTokens) {
            return LockedStep.Outcome(
                GphotoEventOutcome.DuplicateSuppressed(generation, GphotoObjectScope.TRANSIENT),
            )
        }

        val sequence = ++nextSequence
        val item = GphotoTransientItem(generation, sequence, envelope.event, token)
        val target = stagingTargetSafely(item)
        if (target == null) {
            if (stoppedValue != null) {
                retain(item, null, complete = false)
                return LockedStep.Outcome(
                    GphotoEventOutcome.Stopped(generation, stoppedValue!!),
                )
            }
            if (!stagingReady()) {
                // The wait already prefetched this capture. Keep the item even though no
                // target can be built yet; the next call retries staging only.
                pendingTransientValue = PendingTransient(item, token, null)
                return LockedStep.Outcome(
                    GphotoEventOutcome.TransientStagePending(generation, sequence),
                )
            }
            return LockedStep.Outcome(stopWith(GphotoEventStopReason.STAGING_NOT_READY))
        }
        if (stoppedValue != null) {
            preserveItemLocked(item, token)
            return LockedStep.Outcome(GphotoEventOutcome.Stopped(generation, stoppedValue!!))
        }
        if (!stagingReady()) {
            pendingTransientValue = PendingTransient(item, token, target)
            return LockedStep.Outcome(GphotoEventOutcome.TransientStagePending(generation, sequence))
        }

        return when (val staged = stageSafely(item, target)) {
            is PendingStageResult.Staged -> {
                if (stoppedValue != null) {
                    retain(item, staged.stagingFile, complete = true)
                    LockedStep.Outcome(GphotoEventOutcome.Stopped(generation, stoppedValue!!))
                } else {
                    LockedStep.TransientStaged(item, sequence, token, staged.stagingFile)
                }
            }
            is PendingStageResult.Failed -> {
                retain(item, staged.stagingFile ?: target, staged.completeFileRetained)
                if (stoppedValue != null) {
                    LockedStep.Outcome(GphotoEventOutcome.Stopped(generation, stoppedValue!!))
                } else {
                    LockedStep.Outcome(
                        stopTransient(
                            item = item,
                            sequence = sequence,
                            stagingFile = staged.stagingFile,
                            completeFileRetained = staged.completeFileRetained,
                            reason = staged.reason,
                        ),
                    )
                }
            }
            PendingStageResult.NotReady -> {
                pendingTransientValue = PendingTransient(item, token, target)
                if (stoppedValue != null) {
                    LockedStep.Outcome(GphotoEventOutcome.Stopped(generation, stoppedValue!!))
                } else {
                    LockedStep.Outcome(GphotoEventOutcome.TransientStagePending(generation, sequence))
                }
            }
            PendingStageResult.Inactive ->
                LockedStep.Outcome(stopWith(GphotoEventStopReason.STALE_GENERATION))
        }
    }

    /**
     * Retries only the stage step for a transient item already delivered by a previous wait.
     *
     * No source call is made here. The item, sequence and target stay owned by the consumer
     * until staging succeeds, fails, or the lease becomes inactive.
     */
    private suspend fun retryPendingTransient(
        pending: PendingTransient,
        explicitRetry: Boolean = false,
    ): GphotoEventOutcome {
        if (!lease.isActive()) {
            // The session is gone; the item cannot be read again. Keep the pending handoff
            // visible instead of clearing it or pretending it was preserved.
            return stopWith(GphotoEventStopReason.STALE_GENERATION)
        }
        val stop = stoppedValue
        if (stop != null && !explicitRetry) {
            // A normal consume step must not wait or stage after stop. Preserve the item; if
            // preserveItemLocked cannot stage it, it leaves a new pending handoff behind.
            pendingTransientValue = null
            preserveItemLocked(pending.item, pending.identityToken)
            return GphotoEventOutcome.Stopped(generation, stop)
        }
        if (explicitRetry) {
            // Explicit retry is the only path that may stage an item after a transient stop.
            // It still never calls wait; the item already owns the captured objects.
            stoppedValue = null
        }
        val retried = lease.withNativeLock {
            if (!lease.isActive()) {
                PendingStageResult.Inactive
            } else if (!stagingReady()) {
                PendingStageResult.NotReady
            } else {
                val target = pending.stagingTarget ?: stagingTargetSafely(pending.item)
                if (target == null) {
                    PendingStageResult.NotReady
                } else {
                    stageSafely(pending.item, target)
                }
            }
        }
        return when (retried) {
            PendingStageResult.Inactive -> {
                // Keep the pending item so status can report that it was not preserved.
                stopWith(GphotoEventStopReason.STALE_GENERATION)
            }
            PendingStageResult.NotReady ->
                GphotoEventOutcome.TransientStagePending(generation, pending.item.sequence)
            is PendingStageResult.Failed -> {
                pendingTransientValue = null
                retain(pending.item, retried.stagingFile, retried.completeFileRetained)
                stopTransient(
                    item = pending.item,
                    sequence = pending.item.sequence,
                    stagingFile = retried.stagingFile,
                    completeFileRetained = retried.completeFileRetained,
                    reason = retried.reason,
                )
            }
            is PendingStageResult.Staged -> {
                pendingTransientValue = null
                finishTransient(
                    LockedStep.TransientStaged(
                        item = pending.item,
                        sequence = pending.item.sequence,
                        identityToken = pending.identityToken,
                        stagingFile = retried.stagingFile,
                    ),
                )
            }
        }
    }

    private suspend fun retryRetainedTransientSerial(): GphotoEventOutcome {
        pendingTransientValue?.let { pending ->
            if (!lease.isActive()) {
                // Nothing may read the VFS after the session is gone; keep the pending item.
                return GphotoEventOutcome.Stopped(generation, GphotoEventStopReason.STALE_GENERATION)
            }
            // The explicit retry is allowed after CONSUMER_STOPPED and the transient failure
            // stops; it retries only staging/ingest, never wait.
            return retryPendingTransient(pending, explicitRetry = true)
        }
        val stop = stoppedValue
        if (stop != null && stop != GphotoEventStopReason.CONSUMER_STOPPED &&
            stop != GphotoEventStopReason.TRANSIENT_HANDOFF_FAILED &&
            stop != GphotoEventStopReason.INGEST_CANCELLED
        ) {
            return GphotoEventOutcome.Stopped(generation, stop)
        }
        val retainedItem = retainedTransientItemValue
            ?: return GphotoEventOutcome.Stopped(generation, GphotoEventStopReason.NOTHING_TO_RETRY)
        if (!lease.isActive()) {
            return stopWith(GphotoEventStopReason.STALE_GENERATION)
        }
        // An explicit retry clears the previous transient-failure/cancel stop. A later failure
        // re-establishes it; a success leaves the consumer able to continue.
        stoppedValue = null

        if (completeFileRetainedValue && retainedStagingFileValue != null) {
            return ingestRetainedFile(retainedStagingFileValue!!, retainedItem)
        }

        val retryItem = retainedItem.copy(attempt = retainedItem.attempt + 1)
        retainedTransientItemValue = retryItem
        val retried = lease.withNativeLock {
            if (!lease.isActive()) {
                PendingStageResult.Inactive
            } else if (!stagingReady()) {
                PendingStageResult.NotReady
            } else {
                val target = stagingTargetSafely(retryItem)
                if (target == null) {
                    PendingStageResult.NotReady
                } else {
                    stageSafely(retryItem, target)
                }
            }
        }
        return when (retried) {
            PendingStageResult.Inactive -> stopWith(GphotoEventStopReason.STALE_GENERATION)
            PendingStageResult.NotReady ->
                GphotoEventOutcome.TransientRetained(generation, retryItem.sequence)
            is PendingStageResult.Failed -> {
                retain(retryItem, retried.stagingFile, retried.completeFileRetained)
                stopTransient(
                    item = retryItem,
                    sequence = retryItem.sequence,
                    stagingFile = retried.stagingFile,
                    completeFileRetained = retried.completeFileRetained,
                    reason = retried.reason,
                )
            }
            is PendingStageResult.Staged ->
                ingestRetainedFile(retried.stagingFile, retryItem)
        }
    }

    private suspend fun ingestRetainedFile(
        stagingFile: File,
        item: GphotoTransientItem,
    ): GphotoEventOutcome {
        stoppedValue?.let {
            // Stop arrived before this callback was dispatched. Preserve the complete file and
            // do not start a new ingest.
            retain(item, stagingFile, complete = true)
            return GphotoEventOutcome.Stopped(generation, it)
        }
        val accepted = try {
            transientIngest.ingest(stagingFile, item)
        } catch (cancel: CancellationException) {
            retain(item, stagingFile, complete = true)
            stoppedValue = GphotoEventStopReason.INGEST_CANCELLED
            throw cancel
        } catch (error: Exception) {
            retain(item, stagingFile, complete = true)
            return stopTransient(
                item = item,
                sequence = item.sequence,
                stagingFile = stagingFile,
                completeFileRetained = true,
                reason = error.message ?: "ingest threw ${error.javaClass.simpleName}",
            )
        }
        if (!accepted) {
            retain(item, stagingFile, complete = true)
            return stopTransient(
                item = item,
                sequence = item.sequence,
                stagingFile = stagingFile,
                completeFileRetained = true,
                reason = "ingest did not accept the complete staging file",
            )
        }
        clearRetained()
        item.identityToken?.let { seenTransientTokens += it }
        stoppedValue?.let {
            // The callback was already dispatched and completed before anyone can undo it.
            // Do not repeat it; report the stop and leave the completion recorded.
            return GphotoEventOutcome.Stopped(generation, it)
        }
        return GphotoEventOutcome.TransientStaged(
            generation = generation,
            sequence = item.sequence,
            hadIdentityToken = item.identityToken != null,
            stagingFile = stagingFile,
        )
    }

    private fun stageSafely(item: GphotoTransientItem, target: File): PendingStageResult {
        if (!lease.isActive()) {
            return PendingStageResult.Inactive
        }
        val staged = try {
            transientHandoff.stage(item, target)
        } catch (cancel: CancellationException) {
            retain(item, target.takeIf { it.exists() }, complete = false)
            stoppedValue = GphotoEventStopReason.CONSUMER_STOPPED
            throw cancel
        } catch (error: Exception) {
            return PendingStageResult.Failed(
                stagingFile = target.takeIf { it.exists() },
                completeFileRetained = false,
                reason = error.message ?: "transient staging failed",
            )
        }
        return when (staged) {
            is GphotoTransientStageResult.Staged -> PendingStageResult.Staged(staged.stagingFile)
            is GphotoTransientStageResult.Failed -> PendingStageResult.Failed(
                stagingFile = staged.stagingFile,
                completeFileRetained = staged.completeFileRetained,
                reason = staged.reason,
            )
            GphotoTransientStageResult.NotReady -> PendingStageResult.NotReady
        }
    }

    private fun stagingTargetSafely(item: GphotoTransientItem): File? = try {
        transientHandoff.stagingTarget(item)
    } catch (cancel: CancellationException) {
        retain(item, null, complete = false)
        stoppedValue = GphotoEventStopReason.CONSUMER_STOPPED
        throw cancel
    } catch (_: Exception) {
        null
    }

    private suspend fun finishTransient(staged: LockedStep.TransientStaged): GphotoEventOutcome {
        if (stoppedValue != null) {
            retain(staged.item, staged.stagingFile, complete = true)
            return GphotoEventOutcome.Stopped(generation, stoppedValue!!)
        }
        return ingestRetainedFile(staged.stagingFile, staged.item)
    }

    private suspend fun finishStorage(envelope: GphotoEventEnvelope): GphotoEventOutcome {
        if (stoppedValue != null) {
            return GphotoEventOutcome.Stopped(generation, stoppedValue!!)
        }
        val token = when (val identity = envelope.identity) {
            is GphotoEventIdentity.Transient ->
                return stopWith(GphotoEventStopReason.IDENTITY_SCOPE_MISMATCH)
            is GphotoEventIdentity.Persistent -> identity.token
            GphotoEventIdentity.Unknown -> null
        }
        if (token != null && token.isBlank()) {
            return stopWith(GphotoEventStopReason.IDENTITY_INVALID)
        }
        if (token != null && token in seenPersistentTokens) {
            return GphotoEventOutcome.DuplicateSuppressed(generation, GphotoObjectScope.STORAGE)
        }

        val sequence = nextSequence + 1
        storageSink.submit(
            GphotoStorageCandidate(generation, sequence, envelope.event, envelope.identity),
        )
        nextSequence = sequence
        if (token != null) {
            seenPersistentTokens += token
        }
        stoppedValue?.let {
            return GphotoEventOutcome.Stopped(generation, it)
        }
        return GphotoEventOutcome.StorageCandidateSubmitted(
            generation = generation,
            sequence = sequence,
            persistentIdentityConfirmed = token != null,
        )
    }

    private fun onEventFailure(error: GphotoEventException): GphotoEventOutcome {
        consecutiveFailures++
        if (consecutiveFailures < policy.failureThreshold) {
            return GphotoEventOutcome.Failure(
                generation = generation,
                consecutiveFailures = consecutiveFailures,
                code = error.code,
                reason = error.message ?: "event wait failed",
            )
        }

        val reason = when {
            policy.mode == GphotoEventCameraMode.SONY_CARDLESS ->
                GphotoEventStopReason.CARDLESS_MODE_REQUIRES_EVENTS
            policy.allowObjectListFallback -> GphotoEventStopReason.DEGRADED_TO_POLLING
            else -> GphotoEventStopReason.EVENT_CHANNEL_UNAVAILABLE
        }
        stoppedValue = reason
        return if (reason == GphotoEventStopReason.DEGRADED_TO_POLLING) {
            GphotoEventOutcome.FallbackToPolling(
                generation = generation,
                consecutiveFailures = consecutiveFailures,
                code = error.code,
                reason = error.message ?: "event wait failed",
            )
        } else {
            GphotoEventOutcome.Stopped(generation, reason)
        }
    }

    private fun retain(item: GphotoTransientItem, file: File?, complete: Boolean) {
        retainedTransientItemValue = item
        retainedStagingFileValue = file
        completeFileRetainedValue = complete
    }

    private fun clearRetained() {
        retainedTransientItemValue = null
        retainedStagingFileValue = null
        completeFileRetainedValue = false
    }

    private fun stopTransient(
        item: GphotoTransientItem,
        sequence: Long,
        stagingFile: File?,
        completeFileRetained: Boolean,
        reason: String,
    ): GphotoEventOutcome {
        retain(item, stagingFile, completeFileRetained)
        stoppedValue = GphotoEventStopReason.TRANSIENT_HANDOFF_FAILED
        return GphotoEventOutcome.TransientStagingFailed(
            generation = generation,
            sequence = sequence,
            stagingFile = stagingFile,
            completeFileRetained = completeFileRetained,
            reason = reason,
        )
    }

    private fun stopWith(reason: GphotoEventStopReason): GphotoEventOutcome.Stopped {
        stoppedValue = reason
        return GphotoEventOutcome.Stopped(generation, reason)
    }

    private data class PendingTransient(
        val item: GphotoTransientItem,
        val identityToken: String?,
        val stagingTarget: File?,
    )

    private sealed interface PendingStageResult {
        data object Inactive : PendingStageResult

        data object NotReady : PendingStageResult

        data class Staged(val stagingFile: File) : PendingStageResult

        data class Failed(
            val stagingFile: File?,
            val completeFileRetained: Boolean,
            val reason: String,
        ) : PendingStageResult
    }

    private sealed interface LockedStep {
        data class Outcome(val outcome: GphotoEventOutcome) : LockedStep

        data class Storage(val envelope: GphotoEventEnvelope) : LockedStep

        data class TransientStaged(
            val item: GphotoTransientItem,
            val sequence: Long,
            val identityToken: String?,
            val stagingFile: File,
        ) : LockedStep
    }

    companion object {
        /** Internal-only construction; callers cannot bypass policy or staging. */
        internal fun create(
            lease: GphotoEventLease,
            policy: GphotoEventPolicy,
            sessionCapability: GphotoEventSessionCapability,
            source: GphotoEventSource,
            transientHandoff: GphotoTransientHandoff,
            transientIngest: GphotoTransientIngest,
            storageSink: GphotoStorageCandidateSink,
        ): GphotoEventConsumer = GphotoEventConsumer(
            lease = lease,
            policy = policy,
            sessionCapability = sessionCapability,
            source = source,
            transientHandoff = transientHandoff,
            transientIngest = transientIngest,
            storageSink = storageSink,
        )
    }
}
