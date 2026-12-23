package cn.devcxl.photosync.editor.ui

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit

import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

import cn.devcxl.photosync.editor.contract.EditStore
import cn.devcxl.photosync.editor.contract.PhotoEditRecord
import cn.devcxl.photosync.editor.contract.UserPresetRecord
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.storage.LiquifyMeshStore
import cn.devcxl.photosync.editor.domain.LiquifySession

/**
 * Deterministic commit-vs-teardown interleavings for [EditorSaveCoordinator]'s preview ownership
 * handoff.
 */
class EditorSaveDestroyRaceTest {

    private val root: File = Files.createTempDirectory("editor-save-race").toFile()

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun shouldKeepCommittedPreview_whenReleasedDuringCommitAndStoreSucceeds() {
        val store = ControllableEditStore()
        val previewFile = File(root, "preview_committed.jpg")
        val coordinator = coordinator(store, previewFile)
        val snapshot = snapshot(coordinator)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var result: Boolean? = null
        val job = scope.launch { result = coordinator.persist(snapshot) }

        assertTrue(store.saveStarted.await(5, TimeUnit.SECONDS))
        assertTrue(store.commitArmed.await(5, TimeUnit.SECONDS))
        coordinator.release()
        job.cancel()
        assertTrue("release during commit must not delete the preview yet", previewFile.isFile)

        store.completeCommit()
        runBlocking { withTimeout(5_000) { job.join() } }

        assertNull("cancelled save must not report a committed outcome", result)
        assertEquals(1, store.commits.size)
        assertEquals(previewFile.absolutePath, store.commits.single().second)
        assertTrue("a committed row still references this preview", previewFile.isFile)
        scope.cancel()
    }

    @Test
    fun shouldKeepCommittedPreview_whenReleasedAfterCommitSuccessBeforeReturn() {
        val store = ControllableEditStore()
        val previewFile = File(root, "preview_after_commit.jpg")
        val coordinator = coordinator(store, previewFile)
        val snapshot = snapshot(coordinator)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var job: Job? = null
        store.afterCommitHook = {
            coordinator.release()
            job?.cancel()
        }
        job = scope.launch {
            try {
                coordinator.persist(snapshot)
            } catch (_: CancellationException) {
                // Teardown won the return race after the DB commit linearized.
            }
        }

        assertTrue(store.saveStarted.await(5, TimeUnit.SECONDS))
        assertTrue(store.commitArmed.await(5, TimeUnit.SECONDS))
        store.completeCommit()
        runBlocking { withTimeout(5_000) { job!!.join() } }

        assertEquals(1, store.commits.size)
        assertEquals(previewFile.absolutePath, store.commits.single().second)
        assertTrue("post-commit teardown must not delete the referenced preview", previewFile.isFile)
        coordinator.release()
        assertTrue(previewFile.isFile)
        scope.cancel()
    }

    @Test
    fun shouldDeletePreview_whenCommitFailsAfterRelease() {
        val store = ControllableEditStore()
        val previewFile = File(root, "preview_failed_commit.jpg")
        val coordinator = coordinator(store, previewFile)
        val snapshot = snapshot(coordinator)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var result: Boolean? = null
        val job = scope.launch { result = coordinator.persist(snapshot) }

        assertTrue(store.saveStarted.await(5, TimeUnit.SECONDS))
        assertTrue(store.commitArmed.await(5, TimeUnit.SECONDS))
        coordinator.release()
        assertTrue(previewFile.isFile)

        store.failCommit(IOException("database write failed"))
        runBlocking { withTimeout(5_000) { job.join() } }

        assertEquals(false, result)
        assertTrue(store.commits.isEmpty())
        assertFalse("confirmed uncommitted preview must be deleted", previewFile.isFile)
        scope.cancel()
    }

    @Test
    fun shouldDeletePreview_whenReleasedBeforeCommitStarts() {
        val store = ControllableEditStore()
        val previewFile = File(root, "preview_before_commit.jpg")
        val coordinator = coordinator(store, previewFile)
        val snapshot = snapshot(coordinator)

        coordinator.release()
        var cancelled = false
        try {
            runBlocking { coordinator.persist(snapshot) }
        } catch (_: CancellationException) {
            cancelled = true
        }

        assertTrue(cancelled)
        assertTrue(store.commits.isEmpty())
        assertFalse(previewFile.isFile)
    }

    private fun coordinator(
        store: ControllableEditStore,
        previewFile: File
    ): EditorSaveCoordinator = EditorSaveCoordinator(
        photoId = SAVE_TEST_PHOTO_ID,
        meshStore = LiquifyMeshStore(root),
        previewRenderer = store.previewRenderer { _, _, _ ->
            previewFile.writeText("jpeg")
            previewFile.absolutePath
        },
        editStore = { store }
    )

    private fun snapshot(coordinator: EditorSaveCoordinator): EditorSaveSnapshot =
        coordinator.captureSnapshot(
            graph = toneGraph(),
            liquify = LiquifySession(LiquifyMeshStore(root)::read),
            portrait = null,
            hasSource = true
        )

    private class ControllableEditStore : EditStore {
        val commits = mutableListOf<Pair<Long, String?>>()
        val saveStarted = java.util.concurrent.CountDownLatch(1)
        val commitArmed = java.util.concurrent.CountDownLatch(1)
        var afterCommitHook: (() -> Unit)? = null
        @Volatile
        private var continuation: kotlin.coroutines.Continuation<Unit>? = null
        @Volatile
        private var pendingFailure: Throwable? = null

        fun previewRenderer(
            render: (EditGraph, cn.devcxl.photosync.editor.domain.WarpDisplacementField?, FloatArray?) -> String?
        ): EditorPreviewCacheRenderer = EditorPreviewCacheRenderer { graph, warpField, skinMask ->
            render(graph, warpField, skinMask)
        }

        fun completeCommit() {
            checkNotNull(continuation) { "commit continuation was not armed" }.resume(Unit)
        }

        fun failCommit(error: Throwable) {
            pendingFailure = error
            checkNotNull(continuation) { "commit continuation was not armed" }.resume(Unit)
        }

        override suspend fun saveEditForPhoto(
            photoId: Long,
            graph: EditGraph,
            previewCachePath: String?
        ) {
            saveStarted.countDown()
            suspendCoroutine<Unit> { cont ->
                continuation = cont
                commitArmed.countDown()
            }
            pendingFailure?.let { throw it }
            commits += photoId to previewCachePath
            afterCommitHook?.invoke()
        }

        override suspend fun getEditForPhoto(photoId: Long): PhotoEditRecord? = null

        override suspend fun deleteEditForPhoto(photoId: Long) = Unit

        override fun observeEditedPhotoMap(): Flow<Map<Long, PhotoEditRecord>> = emptyFlow()

        override fun observePresets(): Flow<List<UserPresetRecord>> = emptyFlow()

        override suspend fun listPresets(): List<UserPresetRecord> = emptyList()

        override suspend fun getPreset(id: String): UserPresetRecord? = null

        override suspend fun savePreset(preset: UserPresetRecord) = Unit

        override suspend fun renamePreset(id: String, newName: String) = Unit

        override suspend fun deletePreset(id: String) = Unit

        override fun getLiveTetherPresetId(): String? = null

        override fun setLiveTetherPresetId(presetId: String?) = Unit

        override fun observeLiveTetherPresetId(): Flow<String?> = emptyFlow()
    }
}
