package cn.devcxl.photosync.editor.cloud

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Process-wide, memory-only markers for photos whose automatic tethered cloud edit failed.
 *
 * The marker only feeds the gallery's lightweight 「AI 修图失败」 hint; it is deliberately not
 * persisted, so a process restart forgets failed tasks while the local preset preview stays intact.
 * A manual regenerate that succeeds clears the marker for that photo.
 */
object TetherCloudFailureState {

    private val failed = MutableStateFlow<Set<Long>>(emptySet())

    /** Photo ids currently marked as failed, observed by the gallery chrome. */
    val failedPhotoIds: StateFlow<Set<Long>> = failed.asStateFlow()

    /** Marks [photoId] as failed; repeated marks are idempotent. */
    fun markFailed(photoId: Long) {
        if (photoId <= 0L) return
        failed.update { current -> if (photoId in current) current else current + photoId }
    }

    /** Clears the failure marker for [photoId], e.g. after a successful manual regenerate. */
    fun clear(photoId: Long) {
        failed.update { current -> if (photoId in current) current - photoId else current }
    }

    /** True when [photoId] currently carries a failure marker. */
    fun isFailed(photoId: Long): Boolean = photoId in failed.value

    /** Clears every marker; used by tests and explicit user-wide resets. */
    fun clearAll() {
        failed.value = emptySet()
    }
}
