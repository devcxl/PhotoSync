package cn.devcxl.photosync.gphoto

import java.io.File

/**
 * The single public event-driving facade for one camera session.
 *
 * Obtained only from [GphotoSessionRuntime.startEventSession]. It wraps one internal consumer
 * that owns the session-unique lease and enforces policy, capability, staging and generation
 * before any native wait. There is deliberately no public channel, owner or bare-wait entry.
 *
 * The caller must not close the fd while [status] reports `running`: that flag covers the
 * native wait/stage and the suspend ingest/sink callback. The native monitor also serializes
 * close with wait/stage, but ingest completion still needs the status check.
 *
 * When a transient ingest is cancelled or fails after the complete file was staged, the
 * recoverable file and its item stay available on this facade until the caller recovers them.
 */
class GphotoEventSession private constructor(
    private val consumer: GphotoEventConsumer,
) {
    /** Generation allocated by the camera session when it was opened. */
    val generation: Long
        get() = consumer.generation

    /** Observable running/stopped/pending/retained state for safe driving and close. */
    val status: GphotoEventSessionStatus
        get() = consumer.status

    /** Complete or partial staging file retained after failure, cancellation or pending stage. */
    val retainedStagingFile: File?
        get() = status.retainedStagingFile

    /** Original transient item that produced [retainedStagingFile]. */
    val retainedTransientItem: GphotoTransientItem?
        get() = status.retainedTransientItem

    /**
     * Performs one serial step: either one native wait, or one retry of a pending transient
     * stage without another wait.
     */
    suspend fun consumeNext(): GphotoEventOutcome = consumer.consumeNext()

    /**
     * Retries the retained transient handoff without waiting on the camera.
     *
     * A retained complete file is offered to idempotent ingest again; a partial/unknown file
     * is re-staged to a new attempt target first. No ingest runs for unproven-complete data.
     */
    suspend fun retryRetainedTransient(): GphotoEventOutcome = consumer.retryRetainedTransient()

    /** Stops future steps; an already blocked native wait still completes. */
    fun stop() = consumer.stop()

    companion object {
        /** Internal-only issuance; the runtime is the only producer of a facade. */
        internal fun wrap(consumer: GphotoEventConsumer): GphotoEventSession =
            GphotoEventSession(consumer)
    }
}
