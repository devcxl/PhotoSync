package cn.devcxl.photosync.activity

import java.text.NumberFormat
import java.util.Locale

import androidx.annotation.StringRes

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow

import cn.devcxl.photosync.R

/**
 * One ambiguous camera object the sync layer could not confirm on its own.
 *
 * This is the presentation model of the manager-layer pending entry. The integration adapter
 * maps `cn.devcxl.photosync.ptp.manager.PendingPhoto` into it so this screen compiles and is
 * testable without the sync stack.
 *
 * @property id Opaque identity supplied by the sync layer; stable within one snapshot, never
 *   a file path.
 * @property name User-visible file name (no full path, see the diagnostics boundary).
 * @property folder User-visible camera folder label; may be blank.
 * @property sizeBytes Object size when known; never used as identity proof.
 * @property actionable False when the session is a read-only migration view; neither decision
 *   may download or write, so the row cannot be selected.
 * @property downloadedWaitingForRecord The file is already on disk but its record write has not
 *   succeeded; retrying it backfills the record instead of downloading again.
 */
data class PendingPhotoItem(
    val id: String,
    val name: String,
    val folder: String,
    val sizeBytes: Long?,
    val actionable: Boolean = true,
    val downloadedWaitingForRecord: Boolean = false
)

/**
 * Boundary this screen needs from the sync layer.
 *
 * The integration adapter implements it on top of
 * `UsbPtpConnectionController.pendingPhotos` / `importPendingPhotos` / `markPendingPhotosHandled`.
 * Returning `false` means the batch was not fully applied; the sync layer keeps the unsuccessful
 * items in the queue and this screen keeps them selected for a retry.
 */
interface PendingPhotosSource {

    /** Live pending queue; emitting an empty list closes the screen. */
    val pendingPhotos: Flow<List<PendingPhotoItem>>

    /**
     * Ids present in the latest published snapshot.
     *
     * Ids stay stable for items that remain in the same snapshot, so a successful decision only
     * filters the list. A reconnect or a new enumeration publishes a new snapshot and rejects
     * the old ids; this screen drops any selection that is no longer addressable.
     */
    fun currentPendingIds(): Set<String>

    /** Imports only [ids]; also backfills already-downloaded rows without downloading again. */
    suspend fun importPendingPhotos(ids: Set<String>): Boolean

    /** Marks only [ids] as handled without downloading them. */
    suspend fun markPendingPhotosHandled(ids: Set<String>): Boolean
}

/** The two non-destructive batch decisions the queue offers. Deleting is deliberately absent. */
internal enum class PendingBatchAction {
    IMPORT,
    MARK_HANDLED
}

/** What the current import selection will actually do, used for the action label. */
enum class PendingImportSelection {
    SELECTED,
    RECORD_ONLY,
    MIXED
}

/** Reacts to queue, selection and batch actions; the activity only renders and forwards taps. */
internal interface PendingPhotosView {

    fun renderItems(items: List<PendingPhotoItem>, selectedIds: Set<String>)

    fun renderCount(total: Int, selected: Int)

    fun renderSelectAll(checked: Boolean, enabled: Boolean)

    fun renderActions(
        busy: Boolean,
        hasSelection: Boolean,
        canMarkHandled: Boolean,
        importSelection: PendingImportSelection
    )

    /** Read-only explanation plus the record-pending selection hint, when either applies. */
    fun renderQueueHints(readOnlyVisible: Boolean, @StringRes selectionHintRes: Int?)

    /** Passing a null [messageRes] clears the status row. */
    fun renderStatus(@StringRes messageRes: Int?, isError: Boolean, retryable: Boolean)

    fun closeScreen()
}

/**
 * Selection of pending ids.
 *
 * Kept independent from the adapter so selection survives list emissions, re-entry and failed
 * batches without touching the source.
 */
internal class PendingSelectionState {

    private val selected = LinkedHashSet<String>()

    fun size(): Int = selected.size

    fun isEmpty(): Boolean = selected.isEmpty()

    fun isSelected(id: String): Boolean = selected.contains(id)

    fun selectedIds(): Set<String> = LinkedHashSet(selected)

    fun toggle(id: String) {
        if (!selected.remove(id)) selected.add(id)
    }

    fun replaceAll(ids: Collection<String>) {
        selected.clear()
        selected.addAll(ids)
    }

    fun clear() = selected.clear()

    /** Drops ids that are no longer selectable, leaving the rest selected. */
    fun retainOnly(pendingIds: Set<String>) {
        selected.retainAll(pendingIds)
    }

    /** True only when every selectable id is selected and the queue is not empty. */
    fun allSelected(pendingIds: Collection<String>): Boolean =
        pendingIds.isNotEmpty() && selected.containsAll(pendingIds)
}

/**
 * Computes the target selection when the "select all" control is tapped.
 */
internal fun resolveSelectAllTarget(
    allSelected: Boolean,
    pendingIds: Collection<String>
): Set<String> = if (allSelected) emptySet() else pendingIds.toSet()

/** The queue disappears once nothing is left to decide; no empty page remains. */
internal fun shouldClosePendingScreen(pendingCount: Int): Boolean = pendingCount <= 0

/**
 * Localized labels for the folder · size line, resolved from resources by the screen.
 *
 * [separator] takes the folder and size, the size patterns take the already formatted number so
 * the decimal separator follows the device locale.
 */
internal data class PendingPhotoMetaLabels(
    val separator: String,
    val bytes: String,
    val kilobytes: String,
    val megabytes: String,
    val unknown: String
)

/**
 * Formats the folder · size line for a pending row.
 *
 * Size is display-only and never used as identity proof; unknown values collapse to the folder
 * label alone or a localized placeholder.
 */
internal fun formatPendingPhotoMeta(
    folder: String,
    sizeBytes: Long?,
    labels: PendingPhotoMetaLabels,
    locale: Locale = Locale.getDefault()
): String {
    val folderText = folder.ifBlank { labels.unknown }
    val numberFormat = NumberFormat.getNumberInstance(locale).apply {
        minimumFractionDigits = 1
        maximumFractionDigits = 1
        isGroupingUsed = false
    }
    val sizeText = when {
        sizeBytes == null || sizeBytes <= 0L -> ""
        sizeBytes < 1024L -> String.format(locale, labels.bytes, sizeBytes)
        sizeBytes < 1024L * 1024L ->
            String.format(locale, labels.kilobytes, numberFormat.format(sizeBytes / 1024.0))
        else ->
            String.format(
                locale,
                labels.megabytes,
                numberFormat.format(sizeBytes / (1024.0 * 1024.0))
            )
    }
    return if (sizeText.isEmpty()) {
        folderText
    } else {
        String.format(locale, labels.separator, folderText, sizeText)
    }
}

/**
 * Drives [PendingPhotosView] from a [PendingPhotosSource].
 *
 * Read-only rows are never selected, and "select all" covers only actionable rows. A batch that
 * includes a downloaded-but-unrecorded row may only be imported (record backfill); marking it
 * handled is refused. A failed batch keeps a retry action only for the rows that are still
 * selected, still actionable and whose ids survived in the same snapshot. Any selection edit
 * clears the old failure; a new snapshot clears the selection and asks for a reselect.
 *
 * Cancellation clears the busy state and leaves the persisted queue to the source.
 */
internal class PendingPhotosPresenter(
    private val source: PendingPhotosSource,
    private val view: PendingPhotosView,
    private val onClose: () -> Unit
) {

    private var items: List<PendingPhotoItem> = emptyList()
    private var busy = false
    private var failedAction: PendingBatchAction? = null
    private var failedIds: Set<String> = emptySet()
    private val selection = PendingSelectionState()

    fun onItemsChanged(newItems: List<PendingPhotoItem>) {
        items = newItems
        selection.retainOnly(selectableIds())
        if (shouldClosePendingScreen(newItems.size)) {
            onClose()
            return
        }
        reconcileFailureWithQueue()
        view.renderItems(newItems, selection.selectedIds())
        renderChrome()
    }

    fun onToggle(id: String) {
        if (busy) return
        val item = items.firstOrNull { it.id == id } ?: return
        if (!item.actionable) return
        clearFailure()
        selection.toggle(id)
        view.renderItems(items, selection.selectedIds())
        renderChrome()
    }

    fun onSelectAll() {
        if (busy) return
        val selectable = selectableIds()
        if (selectable.isEmpty()) return
        clearFailure()
        selection.replaceAll(resolveSelectAllTarget(selection.allSelected(selectable), selectable))
        view.renderItems(items, selection.selectedIds())
        renderChrome()
    }

    /** Leaves without mutating anything; the queue is read back on the next entry. */
    fun onLater() {
        if (!busy) onClose()
    }

    suspend fun importSelected() = submit(PendingBatchAction.IMPORT)

    suspend fun markHandledSelected() = submit(PendingBatchAction.MARK_HANDLED)

    suspend fun retry() {
        if (busy) return
        val action = failedAction ?: return
        if (!failureStillAddressable()) {
            invalidateFailure()
            return
        }
        submit(action)
    }

    private suspend fun submit(action: PendingBatchAction) {
        if (busy) return
        val selected = selection.selectedIds()
        if (selected.isEmpty()) {
            view.renderStatus(R.string.pending_photos_select_hint, isError = false, retryable = false)
            return
        }
        val selectedItems = items.filter { it.id in selected }
        if (selectedItems.any { !it.actionable } || !source.currentPendingIds().containsAll(selected)) {
            invalidateFailure()
            return
        }
        if (action == PendingBatchAction.MARK_HANDLED &&
            selectedItems.any { it.downloadedWaitingForRecord }
        ) {
            view.renderStatus(
                R.string.pending_photos_record_pending_hint,
                isError = false,
                retryable = false
            )
            return
        }
        val requested = selected
        busy = true
        failedAction = null
        failedIds = emptySet()
        view.renderStatus(progressMessage(action, selectedItems), isError = false, retryable = false)
        renderChrome()

        val success = try {
            when (action) {
                PendingBatchAction.IMPORT -> source.importPendingPhotos(requested)
                PendingBatchAction.MARK_HANDLED -> source.markPendingPhotosHandled(requested)
            }
        } catch (cancelled: CancellationException) {
            busy = false
            failedAction = null
            failedIds = emptySet()
            view.renderStatus(
                R.string.pending_photos_batch_cancelled,
                isError = false,
                retryable = false
            )
            view.renderItems(items, selection.selectedIds())
            renderChrome()
            throw cancelled
        } catch (failure: Exception) {
            // A thrown source is treated like an unsuccessful batch.
            false
        }

        busy = false
        if (success) {
            selection.clear()
            // A true result removed exactly the requested rows; remaining ids are stable, but
            // dropping them now closes the screen even if the flow emission is still in flight.
            items = items.filterNot { it.id in requested }
            view.renderStatus(messageRes = null, isError = false, retryable = false)
            if (shouldClosePendingScreen(items.size)) {
                view.renderItems(emptyList(), selection.selectedIds())
                onClose()
                return
            }
        } else {
            // The same snapshot keeps the ids of rows that remain. Retry only those that are
            // still selected, still actionable, and still addressable.
            val failed = requested
                .intersect(source.currentPendingIds())
                .intersect(selectableIds())
            selection.replaceAll(failed)
            if (failed.isEmpty()) {
                invalidateFailure()
                return
            }
            failedAction = action
            failedIds = failed
            view.renderStatus(R.string.pending_photos_batch_failed, isError = true, retryable = true)
        }
        view.renderItems(items, selection.selectedIds())
        renderChrome()
    }

    /**
     * Drops the failure when the queue or selection moved away from it; a stale retry must never
     * act on a different row.
     */
    private fun reconcileFailureWithQueue() {
        if (failedAction == null) return
        if (!failureStillAddressable()) {
            invalidateFailure()
        }
    }

    private fun failureStillAddressable(): Boolean {
        val ids = failedIds
        return ids.isNotEmpty() &&
            selection.selectedIds() == ids &&
            selectableIds().containsAll(ids) &&
            source.currentPendingIds().containsAll(ids)
    }

    private fun invalidateFailure() {
        failedAction = null
        failedIds = emptySet()
        selection.clear()
        view.renderItems(items, emptySet())
        renderChrome()
        view.renderStatus(
            R.string.pending_photos_selection_expired,
            isError = false,
            retryable = false
        )
    }

    private fun clearFailure() {
        if (failedAction == null && failedIds.isEmpty()) return
        failedAction = null
        failedIds = emptySet()
        view.renderStatus(messageRes = null, isError = false, retryable = false)
    }

    private fun selectableIds(): Set<String> =
        items.filter { it.actionable }.mapTo(LinkedHashSet()) { it.id }

    private fun renderChrome() {
        val selectable = selectableIds()
        val selectedItems = items.filter { selection.isSelected(it.id) }
        val hasWaiting = selectedItems.any { it.downloadedWaitingForRecord }
        val hasNormal = selectedItems.any { !it.downloadedWaitingForRecord }
        val importSelection = when {
            !hasWaiting -> PendingImportSelection.SELECTED
            hasNormal -> PendingImportSelection.MIXED
            else -> PendingImportSelection.RECORD_ONLY
        }
        view.renderCount(items.size, selection.size())
        view.renderSelectAll(
            checked = selection.allSelected(selectable),
            enabled = !busy && selectable.isNotEmpty()
        )
        view.renderActions(
            busy = busy,
            hasSelection = selection.size() > 0,
            canMarkHandled = selection.size() > 0 && !hasWaiting,
            importSelection = importSelection
        )
        view.renderQueueHints(
            readOnlyVisible = items.any { !it.actionable },
            selectionHintRes = if (hasWaiting) R.string.pending_photos_record_pending_hint else null
        )
    }

    @StringRes
    private fun progressMessage(
        action: PendingBatchAction,
        selectedItems: List<PendingPhotoItem>
    ): Int {
        if (action == PendingBatchAction.MARK_HANDLED) return R.string.pending_photos_marking
        val waiting = selectedItems.count { it.downloadedWaitingForRecord }
        return when {
            waiting == 0 -> R.string.pending_photos_importing
            waiting == selectedItems.size -> R.string.pending_photos_recording
            else -> R.string.pending_photos_importing_and_recording
        }
    }
}
