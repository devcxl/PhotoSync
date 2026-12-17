package cn.devcxl.photosync.activity

import android.os.Handler
import android.os.Looper

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

import cn.devcxl.photosync.gallery.resolveTransferPercent

/** Snapshot rendered by the top-right transfer card. */
internal data class TransferStatusUiState(
    val visible: Boolean = false,
    val percent: Int = 0,
)

/** A cancellable delayed transfer-card action. */
internal fun interface TransferStatusSchedule {
    fun cancel()
}

/**
 * Serializes transfer UI work onto one ordered queue and schedules the post-completion hold.
 *
 * Injected so unit tests can advance the completion display window without real delays.
 */
internal interface TransferStatusScheduler {
    fun dispatch(action: () -> Unit)

    fun schedule(delayMs: Long, action: () -> Unit): TransferStatusSchedule
}

/** Production scheduler backed by the main [Looper], so progress and completion run in order. */
internal class MainLooperTransferStatusScheduler(
    private val handler: Handler = Handler(Looper.getMainLooper()),
) : TransferStatusScheduler {
    override fun dispatch(action: () -> Unit) {
        handler.post { action() }
    }

    override fun schedule(delayMs: Long, action: () -> Unit): TransferStatusSchedule {
        val runnable = Runnable { action() }
        handler.postDelayed(runnable, delayMs)
        return TransferStatusSchedule { handler.removeCallbacks(runnable) }
    }
}

/**
 * Single main-thread state machine for the transfer progress card.
 *
 * Progress, success, failure/cancel and connection clears are all dispatched through the same
 * ordered scheduler. A successful transfer forces a visible 100% state and keeps it for
 * [successDisplayMs] before hiding; failure/cancel hides immediately without ever publishing
 * 100%. Only an active transfer can be completed into the visible 100% state, so a late exit
 * callback after a disconnect clear cannot resurrect the card.
 */
internal class TransferStatusController(
    private val scheduler: TransferStatusScheduler,
    private val successDisplayMs: Long = DEFAULT_SUCCESS_DISPLAY_MS,
) {
    private val _state = MutableStateFlow(TransferStatusUiState())

    val state: StateFlow<TransferStatusUiState> = _state.asStateFlow()

    private var active = false
    private var cleared = false
    private var completionPending = false
    private var generation = 0L
    private var hideSchedule: TransferStatusSchedule? = null

    /** Reports one progress tick for the currently active transfer. */
    fun onProgress(totalBytes: Int, transferredBytes: Int) {
        scheduler.dispatch {
            cancelHide()
            generation += 1
            active = true
            cleared = false
            completionPending = false
            publish(
                TransferStatusUiState(
                    visible = true,
                    percent = resolveTransferPercent(transferredBytes, totalBytes),
                ),
            )
        }
    }

    /**
     * Ends the active transfer.
     *
     * @param success true only for a completed transfer; false for failure or cancellation.
     */
    fun onFinished(success: Boolean) {
        scheduler.dispatch {
            cancelHide()
            generation += 1
            if (!success) {
                active = false
                cleared = true
                completionPending = false
                publish(TransferStatusUiState())
                return@dispatch
            }
            if (!active && cleared) {
                // Already cleared/disconnected (or duplicate completion): never resurrect the card.
                completionPending = false
                return@dispatch
            }
            active = false
            cleared = true
            completionPending = true
            publish(TransferStatusUiState(visible = true, percent = 100))
            val token = generation
            hideSchedule = scheduler.schedule(successDisplayMs) {
                if (token != generation || !completionPending) return@schedule
                completionPending = false
                publish(TransferStatusUiState())
            }
        }
    }

    /** Clears the card immediately (disconnect, connection error, or host exit). */
    fun clear() {
        scheduler.dispatch {
            cancelHide()
            generation += 1
            active = false
            cleared = true
            completionPending = false
            publish(TransferStatusUiState())
        }
    }

    private fun cancelHide() {
        hideSchedule?.cancel()
        hideSchedule = null
    }

    private fun publish(next: TransferStatusUiState) {
        if (_state.value != next) {
            _state.value = next
        }
    }

    companion object {
        /** Short hold so a fast successful transfer still visibly reaches 100% before hiding. */
        const val DEFAULT_SUCCESS_DISPLAY_MS = 320L
    }
}
