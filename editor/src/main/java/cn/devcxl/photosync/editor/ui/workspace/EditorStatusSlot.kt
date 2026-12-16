package cn.devcxl.photosync.editor.ui.workspace

import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView

import androidx.annotation.StringRes

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.databinding.ActivityEditorBinding
import cn.devcxl.photosync.editor.ui.EditorFeedback

/**
 * What the top bar status slot currently displays.
 *
 * Priority is fixed: [COMPARE] > [PROGRESS] > [FEEDBACK] > [NEW_PHOTOS] > [NONE].
 */
enum class EditorStatusSlotContent {
    NONE,
    PROGRESS,
    COMPARE,
    FEEDBACK,
    NEW_PHOTOS
}

/** Cancellable delayed task returned by [EditorStatusScheduler.schedule]. */
fun interface EditorStatusScheduledTask {
    /** Cancels the pending task; calling this after it ran is a no-op. */
    fun cancel()
}

/** Narrow clock/scheduler seam for the feedback timeout, so tests never sleep. */
fun interface EditorStatusScheduler {
    /**
     * Runs [action] after [delayMs] milliseconds unless cancelled first.
     *
     * @param delayMs Delay in milliseconds.
     * @param action Callback to run on the main thread.
     * @return Handle that cancels the pending callback.
     */
    fun schedule(delayMs: Long, action: () -> Unit): EditorStatusScheduledTask
}

/** Production scheduler backed by the main looper [Handler]. */
class HandlerEditorStatusScheduler(
    private val handler: Handler = Handler(Looper.getMainLooper())
) : EditorStatusScheduler {

    override fun schedule(delayMs: Long, action: () -> Unit): EditorStatusScheduledTask {
        val runnable = Runnable { action() }
        handler.postDelayed(runnable, delayMs)
        return EditorStatusScheduledTask { handler.removeCallbacks(runnable) }
    }
}

/**
 * Coordinates the flexible top bar status slot: press-and-hold compare, inline auto-dismissing
 * feedback and the clickable new-photo chip.
 *
 * The slot itself never takes focus and stays inside the top bar, so it cannot cover the canvas or
 * intercept canvas gestures. Feedback uses the fixed [FEEDBACK_DURATION_MS] timeout; a new message
 * replaces the previous one and restarts the timer. Feedback produced while the user is comparing
 * is remembered as the latest pending message and displayed with a fresh full timeout once compare
 * ends.
 *
 * @param binding Inflated editor layout binding.
 * @param scheduler Injectable timeout scheduler; production uses the main looper.
 */
class EditorStatusSlot(
    private val binding: ActivityEditorBinding,
    private val scheduler: EditorStatusScheduler = HandlerEditorStatusScheduler()
) : EditorFeedback {

    /** True while the user is holding compare (top bar button or canvas long press). */
    var isComparing: Boolean = false
        private set

    /** Currently displayed feedback message, or `null` when none is active. */
    var feedbackText: CharSequence? = null
        private set

    /** Latest feedback received during compare, shown after compare ends. */
    var pendingFeedbackText: CharSequence? = null
        private set

    /** Sticky non-blocking progress text (for example an in-flight export), or `null` when idle. */
    var progressText: CharSequence? = null
        private set

    /** Number of photos synced while the editor was in front. */
    var syncedPhotoCount: Int = 0
        private set

    private var feedbackTimeout: EditorStatusScheduledTask? = null
    private var feedbackToken: Int = 0
    private val textView: TextView = binding.editorStatusSlotText

    init {
        textView.isFocusable = false
        textView.isFocusableInTouchMode = false
        textView.isLongClickable = false
        textView.setOnClickListener {
            if (content == EditorStatusSlotContent.NEW_PHOTOS) {
                resetSyncedPhotos()
            }
        }
        render()
    }

    /** Highest-priority content currently visible in the slot. */
    val content: EditorStatusSlotContent
        get() = when {
            isComparing -> EditorStatusSlotContent.COMPARE
            progressText != null -> EditorStatusSlotContent.PROGRESS
            feedbackText != null -> EditorStatusSlotContent.FEEDBACK
            syncedPhotoCount > 0 -> EditorStatusSlotContent.NEW_PHOTOS
            else -> EditorStatusSlotContent.NONE
        }

    /** Text currently shown by the slot view, or `null` when hidden. */
    val displayedText: CharSequence?
        get() = if (content == EditorStatusSlotContent.NONE) null else textView.text

    /**
     * Shows sticky non-blocking progress text from [messageRes] until [clearProgress] is called.
     *
     * Progress does not auto-dismiss and never fabricates a percentage; compare still has higher
     * priority and returns to the progress wording when released.
     */
    fun setProgress(@StringRes messageRes: Int) {
        progressText = binding.root.context.getString(messageRes)
        render()
    }

    /** Clears the sticky progress text, revealing feedback or the new-photo chip again. */
    fun clearProgress() {
        if (progressText == null) return
        progressText = null
        render()
    }

    override fun show(messageRes: Int) {
        show(binding.root.context.getString(messageRes))
    }

    override fun show(message: CharSequence) {
        if (isComparing) {
            // Keep only the latest feedback until the user releases compare; it gets a fresh
            // full timeout when the compare state ends.
            pendingFeedbackText = message
            feedbackText = null
            cancelFeedbackTimeout()
            render()
            return
        }
        feedbackText = message
        pendingFeedbackText = null
        scheduleFeedbackTimeout()
        render()
    }

    /**
     * Enters or leaves the press-and-hold compare state.
     *
     * While comparing the slot shows the Before/After wording. Leaving compare promotes the latest
     * feedback received during compare, or restores the previous feedback/new-photo content.
     *
     * @param comparing True while the original is held visible.
     */
    fun setComparing(comparing: Boolean) {
        if (isComparing == comparing) return
        isComparing = comparing
        if (!comparing) {
            val pending = pendingFeedbackText
            if (pending != null) {
                pendingFeedbackText = null
                feedbackText = pending
                scheduleFeedbackTimeout()
            }
        }
        render()
    }

    /** Records one newly synced photo and shows/updates the `+N` chip when priority allows. */
    fun recordSyncedPhoto() {
        syncedPhotoCount++
        render()
    }

    /** Clears the new-photo counter, used by the chip's tap action. */
    fun resetSyncedPhotos() {
        syncedPhotoCount = 0
        render()
    }

    private fun scheduleFeedbackTimeout() {
        cancelFeedbackTimeout()
        val token = ++feedbackToken
        feedbackTimeout = scheduler.schedule(FEEDBACK_DURATION_MS) {
            if (token != feedbackToken) return@schedule
            feedbackTimeout = null
            feedbackText = null
            render()
        }
    }

    private fun cancelFeedbackTimeout() {
        feedbackToken++
        feedbackTimeout?.cancel()
        feedbackTimeout = null
    }

    private fun render() {
        val context = binding.root.context
        val current = content
        if (current == EditorStatusSlotContent.NONE) {
            textView.visibility = View.GONE
            textView.text = null
            textView.background = null
            textView.isClickable = false
            return
        }
        textView.visibility = View.VISIBLE
        when (current) {
            EditorStatusSlotContent.COMPARE -> {
                textView.text = context.getString(R.string.editor_comparing_original)
                textView.background = null
                textView.isClickable = false
            }
            EditorStatusSlotContent.PROGRESS -> {
                textView.text = progressText
                textView.background = null
                textView.isClickable = false
            }
            EditorStatusSlotContent.FEEDBACK -> {
                textView.text = feedbackText
                textView.background = null
                textView.isClickable = false
            }
            EditorStatusSlotContent.NEW_PHOTOS -> {
                textView.text = context.getString(
                    R.string.editor_new_photos_pill,
                    syncedPhotoCount
                )
                textView.setBackgroundResource(R.drawable.bg_editor_new_photos_pill)
                textView.isClickable = true
            }
            EditorStatusSlotContent.NONE -> Unit
        }
    }

    companion object {
        /** Fixed auto-dismiss duration for inline status-slot feedback. */
        const val FEEDBACK_DURATION_MS = 2400L
    }
}
