package cn.devcxl.photosync.editor.ui

import java.io.File

import android.content.Context

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.render.EditorSource
import cn.devcxl.photosync.editor.render.SubjectComposite
import cn.devcxl.photosync.editor.render.SubjectCompositeLoader
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.vision.ModnetSubjectSegmenter

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Carries the owning install bar token into the download -> inference handoff coroutine. */
internal class SubjectInferenceHandoff(val token: Long) :
    AbstractCoroutineContextElement(SubjectInferenceHandoff) {

    companion object Key : CoroutineContext.Key<SubjectInferenceHandoff>
}

/**
 * Runs one MODNet pass and turns it into a persisted mask plus a source-space composite.
 *
 * Kept apart from [EditorSubjectController] so the controller owns only the interaction policy
 * (mode chips, install prompts, undo commits) while the inference progress, failure toasts and
 * asset write live in one place.
 *
 * Every bar mutation carries the token of the run that owns it and runs on [mainDispatcher]; a late
 * progress, label, failure or dismissal from an older run can never overwrite or hide another
 * tool's shared inference bar.
 */
internal open class SubjectInferenceRunner(
    private val context: Context,
    private val photoId: Long,
    private val inferenceBar: AiInferenceBarController,
    private val sourceProvider: () -> EditorSource?,
    private val composites: SubjectCompositeRefresher,
    private val segmenter: ModnetSubjectSegmenter,
    private val feedback: EditorFeedback = NoOpEditorFeedback,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
) {

    /** What one successful inference produced. */
    data class Result(val maskRef: String, val composite: SubjectComposite?)

    /**
     * Segments the staged source with [modelFile].
     *
     * @return The persisted mask reference and its composite, or `null` after a localized failure.
     */
    open suspend fun run(modelFile: File): Result? {
        val source = sourceProvider()
        val image = source?.let { composites.subjectImage(it) }
        if (image == null) {
            withContext(NonCancellable + mainDispatcher) {
                feedback.show(R.string.editor_subject_inference_failed)
            }
            return null
        }
        val inheritedToken = currentCoroutineContext()[SubjectInferenceHandoff]?.token
        val token = if (inheritedToken != null) {
            withContext(mainDispatcher) {
                inferenceBar.updateLabelIfCurrent(
                    inheritedToken,
                    context.getString(R.string.editor_subject_inference_label)
                )
            }
            inheritedToken
        } else {
            withContext(mainDispatcher) {
                inferenceBar.show(context.getString(R.string.editor_subject_inference_label))
            }
        }
        try {
            updateProgress(token, PROGRESS_INFERENCE_START)
            val segmented = withContext(Dispatchers.Default) {
                segmenter.withModelInference(modelFile) {
                    currentCoroutineContext().ensureActive()
                    segmenter.segment(image, modelFile)
                }
            }
            currentCoroutineContext().ensureActive()
            updateProgress(token, PROGRESS_INFERENCE_DONE)
            val mask = segmented.getOrElse { error ->
                Timber.e(error, "MODNet subject segmentation failed")
                currentCoroutineContext().ensureActive()
                failInference(token)
                return null
            }
            val reference = segmenter.saveMask(photoId, mask)
            currentCoroutineContext().ensureActive()
            if (reference == null) {
                failInference(token)
                return null
            }
            withContext(mainDispatcher) {
                inferenceBar.updateLabelIfCurrent(
                    token,
                    context.getString(R.string.editor_subject_refine_label)
                )
            }
            val composite = withContext(Dispatchers.Default) {
                SubjectCompositeLoader.fromSource(source, mask)
            }
            currentCoroutineContext().ensureActive()
            dismissBar(token)
            return Result(reference.relativePath, composite)
        } catch (cancelled: CancellationException) {
            Timber.i(cancelled, "MODNet subject inference cancelled")
            dismissBar(token)
            throw cancelled
        } catch (error: Throwable) {
            Timber.e(error, "MODNet subject inference failed")
            dismissBar(token)
            throw error
        }
    }

    private suspend fun updateProgress(token: Long, percent: Int) {
        withContext(mainDispatcher) {
            inferenceBar.updateProgressIfCurrent(token, percent)
        }
    }

    private suspend fun failInference(token: Long) {
        withContext(NonCancellable + mainDispatcher) {
            if (inferenceBar.dismissIfCurrent(token)) {
                feedback.show(R.string.editor_subject_inference_failed)
            }
        }
    }

    private suspend fun dismissBar(token: Long) {
        withContext(NonCancellable + mainDispatcher) {
            inferenceBar.dismissIfCurrent(token)
        }
    }

    private companion object {
        const val PROGRESS_INFERENCE_START = 35
        const val PROGRESS_INFERENCE_DONE = 75
    }
}
