package cn.devcxl.photosync.activity

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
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
        val view = RecordingView()
        val presenter = presenter(source = FakeSource(), view = view)

        presenter.onItemsChanged(emptyList())

        assertTrue(view.closed)
        assertNull("an empty queue must not render an empty page", view.items)
    }

    @Test
    fun shouldRenderCountAndChrome_whenItemsArrive() {
        val view = RecordingView()
        val presenter = presenter(source = FakeSource(), view = view)

        presenter.onItemsChanged(listOf(first, second))

        assertEquals(listOf(first, second), view.items)
        assertEquals(0, view.selectedIds?.size)
        assertEquals(2 to 0, view.count)
        assertEquals(false to true, view.selectAll)
        assertEquals(false to false, view.actions)
        assertFalse(view.closed)
    }

    @Test
    fun shouldToggleOnlyTappedRow_whenRowTapped() {
        val view = RecordingView()
        val presenter = presenter(source = FakeSource(), view = view)
        presenter.onItemsChanged(listOf(first, second))

        presenter.onToggle(first.id)

        assertEquals(setOf(first.id), view.selectedIds)
        assertEquals(2 to 1, view.count)
        assertEquals(false to true, view.actions)
    }

    @Test
    fun shouldSelectAllThenClear_whenSelectAllTappedTwice() {
        val view = RecordingView()
        val presenter = presenter(source = FakeSource(), view = view)
        presenter.onItemsChanged(listOf(first, second, third))

        presenter.onSelectAll()
        assertEquals(setOf(first.id, second.id, third.id), view.selectedIds)
        assertEquals(true to true, view.selectAll)

        presenter.onSelectAll()
        assertEquals(emptySet<String>(), view.selectedIds)
        assertEquals(false to true, view.selectAll)
    }

    @Test
    fun shouldImportOnlySelectedIds_whenImportTapped() {
        val source = FakeSource()
        val view = RecordingView()
        val presenter = presenter(source = source, view = view)
        presenter.onItemsChanged(listOf(first, second, third))
        presenter.onToggle(second.id)

        runBlocking { presenter.importSelected() }

        assertEquals(listOf(setOf(second.id)), source.imported)
        assertTrue("a successful batch clears the selection", view.selectedIds.isNullOrEmpty())
    }

    @Test
    fun shouldClearSelectionAndStatus_whenBatchSucceeds() {
        val view = RecordingView()
        val presenter = presenter(source = FakeSource(), view = view)
        presenter.onItemsChanged(listOf(first, second))
        presenter.onSelectAll()

        runBlocking { presenter.importSelected() }

        assertEquals(emptySet<String>(), view.selectedIds)
        assertEquals(null, view.status?.first)
    }

    @Test
    fun shouldKeepUnselectedItems_whenSelectedBatchSucceeds() {
        val view = RecordingView()
        val presenter = presenter(source = FakeSource(), view = view)
        presenter.onItemsChanged(listOf(first, second))
        presenter.onToggle(first.id)

        runBlocking { presenter.importSelected() }

        assertEquals(listOf(second), view.items)
        assertEquals(emptySet<String>(), view.selectedIds)
        assertFalse(view.closed)
    }

    @Test
    fun shouldCloseImmediately_whenSuccessfulBatchEmptiesQueue() {
        val source = FakeSource()
        val view = RecordingView()
        val presenter = presenter(source = source, view = view)
        presenter.onItemsChanged(listOf(first))
        presenter.onToggle(first.id)

        runBlocking { presenter.importSelected() }

        assertTrue(view.closed)
        assertEquals(listOf(setOf(first.id)), source.imported)
    }

    @Test
    fun shouldKeepUnsuccessfulItemsSelected_whenBatchFails() {
        val source = FakeSource(importResult = false)
        val view = RecordingView()
        val presenter = presenter(source = source, view = view)
        presenter.onItemsChanged(listOf(first, second))
        presenter.onSelectAll()

        runBlocking { presenter.importSelected() }

        assertFalse("failure keeps the retry set", view.selectedIds.isNullOrEmpty())
        assertEquals(true, view.status?.second)
        assertEquals(true, view.status?.third)

        // The sync layer drops the item it did process; the remaining one stays selected.
        presenter.onItemsChanged(listOf(second))

        assertEquals(setOf(second.id), view.selectedIds)
    }

    @Test
    fun shouldRetrySameAction_whenRetryTapped() {
        val source = FakeSource(importResult = false)
        val view = RecordingView()
        val presenter = presenter(source = source, view = view)
        presenter.onItemsChanged(listOf(first))
        presenter.onToggle(first.id)
        runBlocking { presenter.importSelected() }

        source.importResult = true
        runBlocking { presenter.retry() }

        assertEquals(2, source.imported.size)
        assertEquals(setOf(first.id), source.imported.last())
        assertEquals(emptySet<String>(), view.selectedIds)
    }

    @Test
    fun shouldNotTouchQueueOrSelection_whenLaterTapped() {
        val source = FakeSource()
        val view = RecordingView()
        val presenter = presenter(source = source, view = view)
        presenter.onItemsChanged(listOf(first, second))
        presenter.onToggle(first.id)

        presenter.onLater()

        assertTrue(view.closed)
        assertTrue(source.imported.isEmpty())
        assertTrue(source.marked.isEmpty())
    }

    @Test
    fun shouldShowSelectHint_whenNothingSelected() {
        val source = FakeSource()
        val view = RecordingView()
        val presenter = presenter(source = source, view = view)
        presenter.onItemsChanged(listOf(first))

        runBlocking { presenter.importSelected() }

        assertEquals(R.string.pending_photos_select_hint, view.status?.first)
        assertTrue(source.imported.isEmpty())
    }

    @Test
    fun shouldMarkHandledSelectedIds_whenMarkTapped() {
        val source = FakeSource()
        val view = RecordingView()
        val presenter = presenter(source = source, view = view)
        presenter.onItemsChanged(listOf(first, second))
        presenter.onToggle(second.id)

        runBlocking { presenter.markHandledSelected() }

        assertEquals(listOf(setOf(second.id)), source.marked)
        assertTrue(source.imported.isEmpty())
    }

    @Test
    fun shouldTreatThrownSourceAsRetryable_whenBatchThrows() {
        val source = FakeSource(failWith = IllegalStateException("camera busy"))
        val view = RecordingView()
        val presenter = presenter(source = source, view = view)
        presenter.onItemsChanged(listOf(first))
        presenter.onToggle(first.id)

        runBlocking { presenter.importSelected() }

        assertEquals(true, view.status?.second)
        assertEquals(true, view.status?.third)
        assertEquals(setOf(first.id), view.selectedIds)
    }

    @Test
    fun shouldCloseOnlyForEmptyQueue() {
        assertTrue(shouldClosePendingScreen(0))
        assertFalse(shouldClosePendingScreen(1))
        assertFalse(shouldClosePendingScreen(42))
    }

    @Test
    fun shouldFormatMeta_whenSizeIsKnown() {
        assertEquals("100CANON · 512 B", formatPendingPhotoMeta("100CANON", 512L))
        assertEquals("100CANON · 2.0 KB", formatPendingPhotoMeta("100CANON", 2048L))
        assertEquals("— · 1.0 MB", formatPendingPhotoMeta("", 1024L * 1024L))
        assertEquals("100CANON", formatPendingPhotoMeta("100CANON", null))
        assertEquals("100CANON", formatPendingPhotoMeta("100CANON", 0L))
    }

    @Test
    fun shouldRetainOnlyStillPendingIds() {
        val selection = PendingSelectionState()
        selection.replaceAll(listOf("a", "b", "c"))

        selection.retainOnly(setOf("b", "c"))

        assertEquals(setOf("b", "c"), selection.selectedIds())
    }

    @Test
    fun shouldTargetAllPendingIds_whenSelectAllIsOff() {
        assertEquals(setOf("a", "b"), resolveSelectAllTarget(false, listOf("a", "b")))
        assertEquals(emptySet<String>(), resolveSelectAllTarget(true, listOf("a", "b")))
    }

    @Test
    fun shouldKeepOnlyRemainingRequestedIds_whenBatchFails() {
        assertEquals(
            setOf("b"),
            reconcileSelectionAfterBatch(setOf("a", "b"), setOf("b", "c"), success = false)
        )
        assertEquals(
            emptySet<String>(),
            reconcileSelectionAfterBatch(setOf("a", "b"), setOf("b"), success = true)
        )
    }

    private fun presenter(
        source: PendingPhotosSource,
        view: PendingPhotosView
    ): PendingPhotosPresenter = PendingPhotosPresenter(source, view) { view.closeScreen() }

    private class RecordingView : PendingPhotosView {
        var items: List<PendingPhotoItem>? = null
        var selectedIds: Set<String>? = null
        var count: Pair<Int, Int>? = null
        var selectAll: Pair<Boolean, Boolean>? = null
        var actions: Pair<Boolean, Boolean>? = null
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

        override fun renderActions(busy: Boolean, hasSelection: Boolean) {
            actions = busy to hasSelection
        }

        override fun renderStatus(messageRes: Int?, isError: Boolean, retryable: Boolean) {
            status = Triple(messageRes, isError, retryable)
        }

        override fun closeScreen() {
            closed = true
        }
    }

    private class FakeSource(
        override val pendingPhotos: Flow<List<PendingPhotoItem>> = flowOf(emptyList()),
        var importResult: Boolean = true,
        var markResult: Boolean = true,
        private val failWith: Exception? = null
    ) : PendingPhotosSource {

        val imported = mutableListOf<Set<String>>()
        val marked = mutableListOf<Set<String>>()

        override suspend fun importPendingPhotos(ids: Set<String>): Boolean {
            imported += ids
            failWith?.let { throw it }
            return importResult
        }

        override suspend fun markPendingPhotosHandled(ids: Set<String>): Boolean {
            marked += ids
            failWith?.let { throw it }
            return markResult
        }
    }
}
