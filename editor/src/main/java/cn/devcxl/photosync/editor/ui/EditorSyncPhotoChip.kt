package cn.devcxl.photosync.editor.ui

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch

import cn.devcxl.photosync.editor.ui.workspace.EditorStatusSlot

/**
 * Counts photos the camera synced while the editor was in front and surfaces them as the clickable
 * `+N` chip inside the top bar status slot.
 *
 * Only `RESUMED` collects: an editor in the background must not accumulate a chip the user never
 * saw, and the ingest itself never touches this activity's window, so an active slider drag or a
 * liquify stroke keeps its focus. Tapping the chip resets the counter via [EditorStatusSlot].
 */
internal class EditorSyncPhotoChip(
    private val statusSlot: EditorStatusSlot,
    private val scope: LifecycleCoroutineScope,
    private val lifecycle: Lifecycle,
    private val events: Flow<Long>?
) {

    /** Starts observing the host's ingest events; the chip tap wiring lives in the status slot. */
    fun observe() {
        val source = events ?: emptyFlow()
        scope.launch {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                source.collect { statusSlot.recordSyncedPhoto() }
            }
        }
    }
}
