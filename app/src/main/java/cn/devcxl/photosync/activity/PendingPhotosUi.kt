package cn.devcxl.photosync.activity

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

/**
 * Reconciles selection after a batch.
 *
 * On success everything requested is gone; on failure only the ids still pending stay selected,
 * which is exactly the retry set.
 */
internal fun reconcileSelectionAfterBatch(
    requested: Set<String>,
    remainingIds: Set<String>,
    success: Boolean
): Set<String> = if (success) emptySet() else requested.intersect(remainingIds)

/** The queue disappears once nothing is left to decide; no empty page remains. */
internal fun shouldClosePendingScreen(pendingCount: Int): Boolean = pendingCount <= 0

/**
 * Formats the folder · size line for a pending row.
 *
 * Size is display-only and never used as identity proof; unknown values collapse to the folder
 * label alone or an em dash.
 */
internal fun formatPendingPhotoMeta(folder: String, sizeBytes: Long?): String {
    val folderText = folder.ifBlank { "—" }
    val sizeText = when {
        sizeBytes == null || sizeBytes <= 0L -> ""
        sizeBytes < 1024L -> "$sizeBytes B"
        sizeBytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", sizeBytes / 1024.0)
        else -> String.format(Locale.US, "%.1f MB", sizeBytes / (1024.0 * 1024.0))
    }
    return if (sizeText.isEmpty()) folderText else "$folderText · $sizeText"
}

/**
 * Drives [PendingPhotosView] from a [PendingPhotosSource].
 *
 * All state transitions are synchronous and testable on the JVM; [submit] suspends only while the
 * source is working, so a cancelled scope leaves the queue and selection untouched.
 */
internal class PendingPhotosPresenter(
    private val source: PendingPhotosSource,
    private val view: PendingPhotosView,
    private val onClose: () -> Unit
) {

    private var items: List<PendingPhotoItem> = emptyList()
    private var busy = false
    private var failedAction: PendingBatchAction? = null
    private val selection = PendingSelectionState()

    fun onItemsChanged(newItems: List<PendingPhotoItem>) {
        items = newItems
        selection.retainOnly(newItems.mapTo(LinkedHashSet()) { it.id })
        if (shouldClosePendingScreen(newItems.size)) {
            onClose()
            return
        }
        view.renderItems(newItems, selection.selectedIds())
        renderChrome()
    }

    fun onToggle(id: String) {
        if (busy) return
        selection.toggle(id)
        view.renderItems(items, selection.selectedIds())
        renderChrome()
    }

    fun onSelectAll() {
        if (busy) return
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
        val action = failedAction ?: return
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
            selection.clear()
            failedAction = null
            view.renderItems(items, emptySet())
            renderChrome()
            view.renderStatus(
                R.string.pending_photos_selection_expired,
                isError = false,
                retryable = false
            )
            return
        }
        val requested = selected
        busy = true
        failedAction = null
        view.renderStatus(progressMessage(action), isError = false, retryable = false)
        renderChrome()

        val success = try {
            when (action) {
                PendingBatchAction.IMPORT -> source.importPendingPhotos(requested)
                PendingBatchAction.MARK_HANDLED -> source.markPendingPhotosHandled(requested)
            }
        } catch (cancelled: CancellationException) {
            busy = false
            throw cancelled
        } catch (failure: Exception) {
            // A thrown source is treated like an unsuccessful batch so the user can retry.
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
        } else {
            // Remaining ids may have been regenerated by the items that did succeed; keep only
            // ids that are still addressable, otherwise the user reselects from the fresh list.
            selection.replaceAll(
                reconcileSelectionAfterBatch(
                    requested = requested,
                    remainingIds = source.currentPendingIds(),
                    success = false
                )
            )
            failedAction = action
            view.renderStatus(R.string.pending_photos_batch_failed, isError = true, retryable = true)
        }
        view.renderItems(items, selection.selectedIds())
        renderChrome()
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
