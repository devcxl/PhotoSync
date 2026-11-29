package cn.devcxl.photosync.ptp.diagnostics

/**
 * Coalesces steady-state idle polls (empty vendor event polls or unchanged object-list polls) so
 * long tethering sessions never flood the 512 KB rolling diagnostic log.
 *
 * The first successful poll on each channel is recorded immediately (`poll_first_ok`); subsequent
 * idle polls accumulate silently until [windowMs] elapses or [flush] is called on activity, error,
 * fallback, or session teardown.
 */
internal class IdlePollCoalescer(
    private val sink: PtpDiagnosticSink,
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {

    private var activeChannel: String? = null
    private var seenFirstSuccess = false
    private var idleCount = 0
    private var totalElapsedMs = 0L
    private var windowStartMs = 0L

    /** Records one steady-state idle poll on [channel]. */
    fun onIdlePoll(channel: String, elapsedMs: Long) {
        if (activeChannel != channel) {
            flush("channel_switch")
            activeChannel = channel
            seenFirstSuccess = false
        }
        val now = nowMs()
        if (!seenFirstSuccess) {
            seenFirstSuccess = true
            windowStartMs = now
            sink.record(
                tag = "sync",
                event = "poll_first_ok",
                fields = mapOf("channel" to channel, "ms" to elapsedMs.coerceAtLeast(0L))
            )
            return
        }
        if (idleCount == 0) {
            windowStartMs = now
        }
        idleCount++
        totalElapsedMs += elapsedMs.coerceAtLeast(0L)
        if (now - windowStartMs >= windowMs) {
            emitSummary("heartbeat")
        }
    }

    /** Flushes any accumulated idle polls before a state change, error, import, or teardown. */
    fun flush(reason: String) {
        if (idleCount > 0) {
            emitSummary(reason)
        }
    }

    private fun emitSummary(reason: String) {
        val count = idleCount
        val avgMs = if (count > 0) totalElapsedMs / count else 0L
        val channel = activeChannel ?: "unknown"
        idleCount = 0
        totalElapsedMs = 0L
        windowStartMs = nowMs()
        sink.record(
            tag = "sync",
            event = "poll_idle_summary",
            fields = linkedMapOf(
                "channel" to channel,
                "count" to count,
                "avg_ms" to avgMs,
                "reason" to reason
            )
        )
    }

    companion object {
        const val DEFAULT_WINDOW_MS = 60_000L
    }
}
