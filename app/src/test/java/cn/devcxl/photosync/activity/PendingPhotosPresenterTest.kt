package cn.devcxl.photosync.activity

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

import cn.devcxl.photosync.R

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingPhotosPresenterTest {

    private val first = PendingPhotoItem("a", "DSC0001.ARW", "100CANON", 24L * 1024L * 1024L)
    private val second = PendingPhotoItem("b", "DSC0002.ARW", "100CANON", 25L * 1024L * 1024L)
    private val third = PendingPhotoItem("c", "DSC0003.JPG", "101CANON", null)

    @Test
    fun shouldCloseScreen_whenQueueBecomesEmpty() {
        val source = PendingPhotosFakeSource()
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)

        source.publish(emptyList())
        presenter.onItemsChanged(emptyList())

        assertTrue(view.closed)
        assertNull("an empty queue must not render an empty page", view.items)
    }

    @Test
    fun shouldRenderCountAndChrome_whenItemsArrive() {
        val source = PendingPhotosFakeSource()
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)

        presentPending(presenter, source, listOf(first, second))

        assertEquals(listOf(first, second), view.items)
        assertEquals(0, view.selectedIds?.size)
        assertEquals(2 to 0, view.count)
        assertEquals(false to true, view.selectAll)
        assertEquals(false, view.actions?.busy)
        assertEquals(false, view.actions?.hasSelection)
        assertEquals(false, view.actions?.canMarkHandled)
    }

    @Test
    fun shouldToggleOnlyTappedRow_whenRowTapped() {
        val source = PendingPhotosFakeSource()
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(first, second))

        presenter.onToggle(first.id)

        assertEquals(setOf(first.id), view.selectedIds)
        assertEquals(2 to 1, view.count)
        assertEquals(true, view.actions?.hasSelection)
    }

    @Test
    fun shouldSelectThenClearAll_whenSelectAllTappedTwice() {
        val source = PendingPhotosFakeSource()
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(first, second, third))

        presenter.onSelectAll()
        assertEquals(setOf(first.id, second.id, third.id), view.selectedIds)
        assertEquals(true to true, view.selectAll)

        presenter.onSelectAll()
        assertEquals(emptySet<String>(), view.selectedIds)
        assertEquals(false to true, view.selectAll)
    }

    @Test
    fun shouldImportOnlySelectedIds_whenImportTapped() {
        val source = PendingPhotosFakeSource()
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(first, second, third))
        presenter.onToggle(second.id)

        runBlocking { presenter.importSelected() }

        assertEquals(listOf(setOf(second.id)), source.imported)
        assertTrue("a successful batch clears the selection", view.selectedIds.isNullOrEmpty())
    }

    @Test
    fun shouldClearSelectionAndStatus_whenBatchSucceeds() {
        val source = PendingPhotosFakeSource()
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(first, second))
        presenter.onSelectAll()

        runBlocking { presenter.importSelected() }

        assertEquals(emptySet<String>(), view.selectedIds)
        assertNull(view.status?.first)
    }

    @Test
    fun shouldKeepUnselectedItems_whenSelectedBatchSucceeds() {
        val source = PendingPhotosFakeSource()
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(first, second))
        presenter.onToggle(first.id)

        runBlocking { presenter.importSelected() }

        assertEquals(listOf(second), view.items)
        assertEquals(emptySet<String>(), view.selectedIds)
        assertFalse(view.closed)
    }

    @Test
    fun shouldCloseImmediately_whenSuccessfulBatchEmptiesQueue() {
        val source = PendingPhotosFakeSource()
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(first))
        presenter.onToggle(first.id)

        runBlocking { presenter.importSelected() }

        assertTrue(view.closed)
        assertEquals(listOf(setOf(first.id)), source.imported)
    }

    @Test
    fun shouldOfferRetryAndKeepSelection_whenFailureLeavesIdsUnchanged() {
        val source = PendingPhotosFakeSource(importResult = false)
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(first, second))
        presenter.onToggle(first.id)

        runBlocking { presenter.importSelected() }

        assertEquals("unchanged ids remain addressable", setOf(first.id), view.selectedIds)
        assertEquals(R.string.pending_photos_batch_failed, view.status?.first)
        assertEquals(true, view.status?.third)

        source.importResult = true
        runBlocking { presenter.retry() }

        assertEquals(2, source.imported.size)
        assertEquals(setOf(first.id), source.imported.last())
    }

    @Test
    fun shouldRetryOnlyRemainingFailedRows_whenPartialFailureKeepsStableIds() {
        val source = PendingPhotosFakeSource(importResult = false)
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(first, second))
        presenter.onSelectAll()
        // The first row succeeded and left the snapshot; the second kept its id.
        source.idsAfterOperation = setOf(second.id)

        runBlocking { presenter.importSelected() }

        assertEquals("only the row that remains is retried", setOf(second.id), view.selectedIds)
        assertEquals(true, view.status?.third)

        source.importResult = true
        runBlocking { presenter.retry() }

        assertEquals(setOf(second.id), source.imported.last())
    }

    @Test
    fun shouldNotOfferRetryAndGuideReselect_whenSnapshotIdsChanged() {
        val source = PendingPhotosFakeSource(importResult = false)
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(first, second))
        presenter.onSelectAll()
        // A new snapshot reassigns ids, so the old selection addresses nothing.
        source.idsAfterOperation = setOf("a-regenerated", "b-regenerated")

        runBlocking { presenter.importSelected() }

        assertTrue("stale ids must be dropped", view.selectedIds.isNullOrEmpty())
        assertEquals(R.string.pending_photos_selection_expired, view.status?.first)
        assertEquals(false, view.status?.third)

        runBlocking { presenter.retry() }

        assertEquals("retry with no failure must not act", 1, source.imported.size)
    }

    @Test
    fun shouldClearFailureAndRetry_whenSelectionChangesAfterFailure() {
        val source = PendingPhotosFakeSource(importResult = false)
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(first, second))
        presenter.onToggle(first.id)
        runBlocking { presenter.importSelected() }
        assertEquals(true, view.status?.third)

        presenter.onToggle(second.id)

        assertNull("a selection edit drops the old failure", view.status?.first)
        source.importResult = true
        runBlocking { presenter.retry() }

        assertEquals("the cleared failure cannot be retried", 1, source.imported.size)
    }

    @Test
    fun shouldClearRetry_whenQueueEmissionInvalidatesFailedIds() {
        val source = PendingPhotosFakeSource(importResult = false)
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(first))
        presenter.onToggle(first.id)
        runBlocking { presenter.importSelected() }
        assertEquals(true, view.status?.third)

        val regenerated = first.copy(id = "a-regenerated")
        presentPending(presenter, source, listOf(regenerated))

        assertEquals(R.string.pending_photos_selection_expired, view.status?.first)
        assertEquals(false, view.status?.third)
        assertTrue(view.selectedIds.isNullOrEmpty())
    }

    @Test
    fun shouldRejectSelection_whenSnapshotIdsChangedBeforeSubmit() {
        val source = PendingPhotosFakeSource()
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(first, second))
        presenter.onToggle(first.id)
        source.currentIds = setOf("a-regenerated", "b-regenerated")

        runBlocking { presenter.importSelected() }

        assertTrue(source.imported.isEmpty())
        assertTrue(view.selectedIds.isNullOrEmpty())
        assertEquals(R.string.pending_photos_selection_expired, view.status?.first)
        assertEquals(2 to 0, view.count)
    }

    @Test
    fun shouldLeaveBusyAndKeepQueue_whenBatchIsCancelled() = runBlocking {
        val source = PendingPhotosFakeSource(suspendForever = true)
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(first, second))
        presenter.onToggle(first.id)

        val job = launch { presenter.importSelected() }
        source.started.await()
        job.cancelAndJoin()

        assertEquals(R.string.pending_photos_batch_cancelled, view.status?.first)
        assertEquals(false, view.actions?.busy)
        assertEquals(listOf(first, second), view.items)
        assertEquals(setOf(first.id), view.selectedIds)
    }

    @Test
    fun shouldNotStartSecondBatch_whenBusy() {
        val source = PendingPhotosFakeSource(suspendForever = true)
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(first))
        presenter.onToggle(first.id)

        runBlocking {
            val firstJob = launch { presenter.importSelected() }
            source.started.await()
            presenter.importSelected()
            firstJob.cancelAndJoin()
        }

        assertEquals("the second call must be ignored while busy", 1, source.imported.size)
    }

    @Test
    fun shouldNotTouchQueueOrSelection_whenLaterTapped() {
        val source = PendingPhotosFakeSource()
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(first, second))
        presenter.onToggle(first.id)

        presenter.onLater()

        assertTrue(view.closed)
        assertTrue(source.imported.isEmpty())
        assertTrue(source.marked.isEmpty())
    }

    @Test
    fun shouldShowSelectHint_whenNothingSelected() {
        val source = PendingPhotosFakeSource()
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(first))

        runBlocking { presenter.importSelected() }

        assertEquals(R.string.pending_photos_select_hint, view.status?.first)
        assertTrue(source.imported.isEmpty())
    }

    @Test
    fun shouldMarkHandledSelectedIds_whenMarkTapped() {
        val source = PendingPhotosFakeSource()
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(first, second))
        presenter.onToggle(second.id)

        runBlocking { presenter.markHandledSelected() }

        assertEquals(listOf(setOf(second.id)), source.marked)
        assertTrue(source.imported.isEmpty())
    }

    @Test
    fun shouldTreatThrownSourceAsRetryableOnlyWithUnchangedIds_whenBatchThrows() {
        val source = PendingPhotosFakeSource(failWith = IllegalStateException("camera busy"))
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(first))
        presenter.onToggle(first.id)

        runBlocking { presenter.importSelected() }

        assertEquals(R.string.pending_photos_batch_failed, view.status?.first)
        assertEquals(true, view.status?.third)
        assertEquals(setOf(first.id), view.selectedIds)
    }

    @Test
    fun shouldTargetAllPendingIds_whenSelectAllIsOff() {
        assertEquals(setOf("a", "b"), resolveSelectAllTarget(false, listOf("a", "b")))
        assertEquals(emptySet<String>(), resolveSelectAllTarget(true, listOf("a", "b")))
    }

    @Test
    fun shouldRetainOnlyStillPendingIds() {
        val selection = PendingSelectionState()
        selection.replaceAll(listOf("a", "b", "c"))

        selection.retainOnly(setOf("b", "c"))

        assertEquals(setOf("b", "c"), selection.selectedIds())
    }

    @Test
    fun shouldCloseOnlyForEmptyQueue() {
        assertTrue(shouldClosePendingScreen(0))
        assertFalse(shouldClosePendingScreen(1))
        assertFalse(shouldClosePendingScreen(42))
    }
}
