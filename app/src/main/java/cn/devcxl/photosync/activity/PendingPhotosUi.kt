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
 * @property id Opaque, stable identity supplied by the sync layer; never a file path.
 * @property name User-visible file name (no full path, see the diagnostics boundary).
 * @property folder User-visible camera folder label; may be blank.
 * @property sizeBytes Object size when known; never used as identity proof.
 */
data class PendingPhotoItem(
    val id: String,
    val name: String,
    val folder: String,
    val sizeBytes: Long?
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
     * Successful decisions regenerate every remaining id, so this lets the screen drop a
     * selection that is no longer addressable before it submits anything.
     */
    fun currentPendingIds(): Set<String>

    /** Imports only [ids]; returns true when the whole batch succeeded. */
    suspend fun importPendingPhotos(ids: Set<String>): Boolean

    /** Marks only [ids] as handled without downloading them. */
    suspend fun markPendingPhotosHandled(ids: Set<String>): Boolean
}

/** The two non-destructive batch decisions the queue offers. Deleting is deliberately absent. */
internal enum class PendingBatchAction {
    IMPORT,
    MARK_HANDLED
}

/** Reacts to queue, selection and batch actions; the activity only renders and forwards taps. */
internal interface PendingPhotosView {

    fun renderItems(items: List<PendingPhotoItem>, selectedIds: Set<String>)

    fun renderCount(total: Int, selected: Int)

    fun renderSelectAll(checked: Boolean, enabled: Boolean)

    fun renderActions(busy: Boolean, hasSelection: Boolean)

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

    /** Drops ids that are no longer pending, leaving the rest selected. */
    fun retainOnly(pendingIds: Set<String>) {
        selected.retainAll(pendingIds)
    }

    /** True only when every pending id is selected and the queue is not empty. */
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
 * A failed batch shows a retry action only while the failed selection is unchanged and still
 * addressable. Any selection edit, any regenerated id set or an invalidated snapshot clears the
 * failure and asks the user to select again. Cancellation clears the busy state and leaves the
 * persisted queue to the source.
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
        selection.retainOnly(newItems.mapTo(LinkedHashSet()) { it.id })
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
        clearFailure()
        selection.toggle(id)
        view.renderItems(items, selection.selectedIds())
        renderChrome()
    }

    fun onSelectAll() {
        if (busy) return
        clearFailure()
        val pendingIds = items.map { it.id }
        selection.replaceAll(resolveSelectAllTarget(selection.allSelected(pendingIds), pendingIds))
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
        // A successful decision regenerates every remaining id. Refuse to send a selection the
        // current snapshot no longer addresses, so a stale tap can never act on a different item.
        if (!source.currentPendingIds().containsAll(selected)) {
            invalidateFailure()
            return
        }
        val requested = selected
        busy = true
        failedAction = null
        failedIds = emptySet()
        view.renderStatus(progressMessage(action), isError = false, retryable = false)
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
            // The contract says a true result removed exactly the requested ids; drop them now so
            // the last batch closes the screen even if the flow emission is still in flight.
            items = items.filterNot { it.id in requested }
            view.renderStatus(messageRes = null, isError = false, retryable = false)
            if (shouldClosePendingScreen(items.size)) {
                view.renderItems(emptyList(), selection.selectedIds())
                onClose()
                return
            }
        } else if (source.currentPendingIds().containsAll(requested)) {
            // Ids survived: the same selection is safe to retry.
            selection.replaceAll(requested)
            failedAction = action
            failedIds = requested
            view.renderStatus(R.string.pending_photos_batch_failed, isError = true, retryable = true)
        } else {
            // Some or all remaining ids were regenerated; a retry would address different rows.
            invalidateFailure()
            return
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

    private fun renderChrome() {
        val pendingIds = items.map { it.id }
        view.renderCount(items.size, selection.size())
        view.renderSelectAll(
            checked = selection.allSelected(pendingIds),
            enabled = !busy && items.isNotEmpty()
        )
        view.renderActions(busy = busy, hasSelection = selection.size() > 0)
    }

    @StringRes
    private fun progressMessage(action: PendingBatchAction): Int = when (action) {
        PendingBatchAction.IMPORT -> R.string.pending_photos_importing
        PendingBatchAction.MARK_HANDLED -> R.string.pending_photos_marking
    }
}
