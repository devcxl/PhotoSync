package cn.devcxl.photosync.activity

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

import cn.devcxl.photosync.R

internal class PendingPhotosRecordingView : PendingPhotosView {

    data class ActionState(
        val busy: Boolean,
        val hasSelection: Boolean,
        val canMarkHandled: Boolean,
        val importSelection: PendingImportSelection
    )

    data class HintState(val readOnlyVisible: Boolean, val selectionHintRes: Int?)

    var items: List<PendingPhotoItem>? = null
    var selectedIds: Set<String>? = null
    var count: Pair<Int, Int>? = null
    var selectAll: Pair<Boolean, Boolean>? = null
    var actions: ActionState? = null
    var hints: HintState? = null
    var status: Triple<Int?, Boolean, Boolean>? = null
    var closed = false

    override fun renderItems(items: List<PendingPhotoItem>, selectedIds: Set<String>) {
        this.items = items
        this.selectedIds = selectedIds
    }

    override fun renderCount(total: Int, selected: Int) {
        count = total to selected
    }

    override fun renderSelectAll(checked: Boolean, enabled: Boolean) {
        selectAll = checked to enabled
    }

    override fun renderActions(
        busy: Boolean,
        hasSelection: Boolean,
        canMarkHandled: Boolean,
        importSelection: PendingImportSelection
    ) {
        actions = ActionState(busy, hasSelection, canMarkHandled, importSelection)
    }

    override fun renderQueueHints(readOnlyVisible: Boolean, selectionHintRes: Int?) {
        hints = HintState(readOnlyVisible, selectionHintRes)
    }

    override fun renderStatus(messageRes: Int?, isError: Boolean, retryable: Boolean) {
        status = Triple(messageRes, isError, retryable)
    }

    override fun closeScreen() {
        closed = true
    }
}

internal class PendingPhotosFakeSource(
    var importResult: Boolean = true,
    var markResult: Boolean = true,
    private val failWith: Exception? = null,
    private val suspendForever: Boolean = false
) : PendingPhotosSource {

    private val published = MutableStateFlow<List<PendingPhotoItem>>(emptyList())
    override val pendingPhotos: Flow<List<PendingPhotoItem>> = published

    val started = CompletableDeferred<Unit>()
    var currentIds: Set<String> = emptySet()
    var idsAfterOperation: Set<String>? = null
    val imported = mutableListOf<Set<String>>()
    val marked = mutableListOf<Set<String>>()

    fun publish(items: List<PendingPhotoItem>) {
        published.value = items
        currentIds = items.mapTo(LinkedHashSet()) { it.id }
    }

    override fun currentPendingIds(): Set<String> = currentIds

    override suspend fun importPendingPhotos(ids: Set<String>): Boolean {
        imported += ids
        started.complete(Unit)
        if (suspendForever) awaitCancellation()
        failWith?.let { throw it }
        idsAfterOperation?.let { currentIds = it }
        return importResult
    }

    override suspend fun markPendingPhotosHandled(ids: Set<String>): Boolean {
        marked += ids
        started.complete(Unit)
        if (suspendForever) awaitCancellation()
        failWith?.let { throw it }
        idsAfterOperation?.let { currentIds = it }
        return markResult
    }
}

internal fun pendingPresenter(
    source: PendingPhotosSource,
    view: PendingPhotosView
): PendingPhotosPresenter = PendingPhotosPresenter(source, view) { view.closeScreen() }

internal fun presentPending(
    presenter: PendingPhotosPresenter,
    source: PendingPhotosFakeSource,
    items: List<PendingPhotoItem>
) {
    source.publish(items)
    presenter.onItemsChanged(items)
}

internal fun PendingPhotosRecordingView.assertStatus(messageRes: Int) {
    check(status?.first == messageRes) { "expected status $messageRes but was ${status?.first}" }
}

internal fun PendingPhotosRecordingView.assertUncheckedAll() {
    check(selectedIds.isNullOrEmpty()) { "expected no selection but was $selectedIds" }
}

internal val PENDING_RECORD_PENDING_HINT = R.string.pending_photos_record_pending_hint
