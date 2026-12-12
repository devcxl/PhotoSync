package cn.devcxl.photosync.activity

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

import cn.devcxl.photosync.R

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingPhotosActionableTest {

    private val normal = PendingPhotoItem("a", "DSC0001.ARW", "100CANON", 24L * 1024L * 1024L)
    private val waiting = PendingPhotoItem(
        id = "b",
        name = "DSC0002.ARW",
        folder = "100CANON",
        sizeBytes = 25L * 1024L * 1024L,
        downloadedWaitingForRecord = true
    )
    private val readOnly = PendingPhotoItem(
        id = "c",
        name = "DSC0003.JPG",
        folder = "101CANON",
        sizeBytes = null,
        actionable = false
    )

    @Test
    fun shouldExcludeReadOnlyRowFromSelectionAndSelectAll() {
        val source = PendingPhotosFakeSource()
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(normal, waiting, readOnly))

        presenter.onSelectAll()

        assertEquals("select all covers only actionable rows", setOf(normal.id, waiting.id), view.selectedIds)
        assertEquals(true, view.hints?.readOnlyVisible)

        presenter.onToggle(readOnly.id)

        assertEquals("a read-only row cannot be selected", setOf(normal.id, waiting.id), view.selectedIds)
    }

    @Test
    fun shouldDropSelection_whenRowBecomesReadOnlyInNewSnapshot() {
        val source = PendingPhotosFakeSource()
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(normal))
        presenter.onToggle(normal.id)

        presentPending(presenter, source, listOf(normal.copy(actionable = false)))

        assertTrue(view.selectedIds.isNullOrEmpty())
        assertEquals(true, view.hints?.readOnlyVisible)
        assertEquals(false, view.selectAll?.second)
    }

    @Test
    fun shouldUseRecordOnlyActionAndDisableMark_whenOnlyWaitingRowsSelected() {
        val source = PendingPhotosFakeSource()
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(waiting))
        presenter.onToggle(waiting.id)

        assertEquals(PendingImportSelection.RECORD_ONLY, view.actions?.importSelection)
        assertEquals(false, view.actions?.canMarkHandled)
        assertEquals(PENDING_RECORD_PENDING_HINT, view.hints?.selectionHintRes)
    }

    @Test
    fun shouldUseMixedActionAndDisableMark_whenWaitingAndNormalRowsSelected() {
        val source = PendingPhotosFakeSource()
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(normal, waiting))

        presenter.onSelectAll()

        assertEquals(PendingImportSelection.MIXED, view.actions?.importSelection)
        assertEquals(false, view.actions?.canMarkHandled)
        assertEquals(PENDING_RECORD_PENDING_HINT, view.hints?.selectionHintRes)
    }

    @Test
    fun shouldKeepNormalImportAndMark_whenOnlyNormalRowsSelected() {
        val source = PendingPhotosFakeSource()
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(normal, readOnly))
        presenter.onToggle(normal.id)

        assertEquals(PendingImportSelection.SELECTED, view.actions?.importSelection)
        assertEquals(true, view.actions?.canMarkHandled)
        assertEquals(null, view.hints?.selectionHintRes)
    }

    @Test
    fun shouldRefuseMarkHandled_whenSelectionContainsWaitingRow() {
        val source = PendingPhotosFakeSource()
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(waiting))
        presenter.onToggle(waiting.id)

        runBlocking { presenter.markHandledSelected() }

        assertTrue(source.marked.isEmpty())
        assertEquals(R.string.pending_photos_record_pending_hint, view.status?.first)
    }

    @Test
    fun shouldImportWaitingRowThroughTheSameImportCall() {
        val source = PendingPhotosFakeSource()
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(waiting))
        presenter.onToggle(waiting.id)

        runBlocking { presenter.importSelected() }

        assertEquals(listOf(setOf(waiting.id)), source.imported)
        assertTrue(source.marked.isEmpty())
    }

    @Test
    fun shouldShowRecordProgress_whenOnlyWaitingRowsSelected() = runBlocking {
        val source = PendingPhotosFakeSource(suspendForever = true)
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(waiting))
        presenter.onToggle(waiting.id)

        val job = launch { presenter.importSelected() }
        source.started.await()

        assertEquals(R.string.pending_photos_recording, view.status?.first)

        job.cancelAndJoin()
    }

    @Test
    fun shouldShowMixedProgress_whenWaitingAndNormalRowsSelected() = runBlocking {
        val source = PendingPhotosFakeSource(suspendForever = true)
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)
        presentPending(presenter, source, listOf(normal, waiting))
        presenter.onSelectAll()

        val job = launch { presenter.importSelected() }
        source.started.await()

        assertEquals(R.string.pending_photos_importing_and_recording, view.status?.first)

        job.cancelAndJoin()
    }

    @Test
    fun shouldReportReadOnlyHintOnlyWhenSuchRowsExist() {
        val source = PendingPhotosFakeSource()
        val view = PendingPhotosRecordingView()
        val presenter = pendingPresenter(source, view)

        presentPending(presenter, source, listOf(normal))
        assertFalse(view.hints?.readOnlyVisible == true)

        presentPending(presenter, source, listOf(normal, readOnly))
        assertTrue(view.hints?.readOnlyVisible == true)
    }
}
