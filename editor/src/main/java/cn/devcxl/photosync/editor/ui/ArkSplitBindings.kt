package cn.devcxl.photosync.editor.ui

import android.content.Context
import android.graphics.Bitmap
import android.widget.Toast

import kotlinx.coroutines.CoroutineScope

import cn.devcxl.photosync.editor.cloud.ArkSplitEditService
import cn.devcxl.photosync.editor.cloud.CloudConsentStore
import cn.devcxl.photosync.editor.cloud.CloudEditService
import cn.devcxl.photosync.editor.cloud.CloudProviderConfigStore
import cn.devcxl.photosync.editor.cloud.CloudProviderSource
import cn.devcxl.photosync.editor.cloud.ConfigStoreArkSplitProviderSource
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditorUndoController
import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController
import cn.devcxl.photosync.editor.vision.SubjectMask

/** Builds the Ark split controller of one editor session. */
internal object ArkSplitBindings {

    /**
     * @param store Persisted provider catalogue; the split transport is built from the same profile
     *   and credential as the ordinary editor, never from a second configuration store.
     */
    fun create(
        context: Context,
        photoId: Long,
        store: CloudProviderConfigStore,
        providers: CloudProviderSource,
        consent: CloudConsentStore,
        undoController: EditorUndoController,
        scope: CoroutineScope,
        inferenceBar: AiInferenceBarController,
        frameProvider: () -> Bitmap?,
        subjectMaskProvider: () -> SubjectMask?,
        sourceAspectProvider: () -> Float?,
        onGraphCommitted: (EditGraph) -> Unit
    ): ArkSplitController = ArkSplitController(
        scope = scope,
        host = ArkSplitHostBridge(
            context = context,
            inferenceBar = inferenceBar,
            frameProvider = frameProvider,
            subjectMaskProvider = subjectMaskProvider,
            sourceAspectProvider = sourceAspectProvider,
            onConsentAccepted = consent::accept,
            graphCommitted = onGraphCommitted
        ),
        undoController = undoController,
        providers = providers,
        executor = ArkSplitEditService(
            context = context,
            photoId = photoId,
            providers = providers,
            splitProviders = ConfigStoreArkSplitProviderSource(store)
        ),
        fallbackExecutor = CloudEditService(context, photoId, providers),
        consent = consent
    )
}

/**
 * Activity-side implementation of [ArkSplitHost].
 *
 * Forwarding only: frames, the fixed mask, the shared inference bar and the two dialogs.
 */
internal class ArkSplitHostBridge(
    private val context: Context,
    private val inferenceBar: AiInferenceBarController,
    private val frameProvider: () -> Bitmap?,
    private val subjectMaskProvider: () -> SubjectMask?,
    private val sourceAspectProvider: () -> Float?,
    private val onConsentAccepted: () -> Unit,
    private val graphCommitted: (EditGraph) -> Unit
) : ArkSplitHost {

    override fun currentFrame(): Bitmap? = frameProvider()

    override fun subjectMask(): SubjectMask? = subjectMaskProvider()

    override fun sourceFrameAspect(): Float? = sourceAspectProvider()

    override fun showProgress(labelRes: Int, initialPercent: Int) {
        inferenceBar.show(context.getString(labelRes), initialPercent)
    }

    override fun updateProgress(labelRes: Int, percent: Int) {
        inferenceBar.updateLabel(context.getString(labelRes))
        inferenceBar.updateProgress(percent)
    }

    override fun hideProgress() = inferenceBar.dismiss()

    override fun showToast(messageRes: Int) {
        Toast.makeText(context, messageRes, Toast.LENGTH_SHORT).show()
    }

    override fun showConsentDialog(onAccepted: () -> Unit) {
        CloudDialogs.showConsent(context) {
            onConsentAccepted()
            onAccepted()
        }
    }

    override fun showSplitConfirmation(
        confirmation: ArkSplitConfirmation,
        onConfirm: () -> Unit
    ) {
        ArkSplitDialogs.showConfirmation(context, confirmation, onConfirm)
    }

    override fun showSplitFailure(
        reasonRes: Int,
        canFallback: Boolean,
        onFallback: () -> Unit
    ) {
        ArkSplitDialogs.showFailure(context, reasonRes, canFallback, onFallback)
    }

    override fun onGraphCommitted(graph: EditGraph) = graphCommitted(graph)
}
