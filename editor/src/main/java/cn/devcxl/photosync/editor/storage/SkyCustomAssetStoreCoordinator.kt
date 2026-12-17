package cn.devcxl.photosync.editor.storage

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * One in-flight custom-sky import tracked by [SkyCustomAssetStoreCoordinator].
 *
 * The [startDeleteSequence] snapshot is taken atomically with registration; a deletion recorded
 * afterwards advances its tombstone above this snapshot so the import can no longer publish.
 */
internal data class SkyImportLease(
    val token: Long,
    val startDeleteSequence: Long
)

/**
 * Process-wide coordination state shared by every [SkyCustomAssetStore] pointing at the same
 * canonical storage directory.
 *
 * The settings screen and the editor each own a separate store instance; sharing this state makes
 * deletion tombstones, the monotonic deletion epoch and atomic publish checks visible across those
 * instances. All mutable fields are guarded by [lock], which is also used as the controller's
 * asset lock so task/epoch checks and publication happen under one lock.
 *
 * Tombstones are reclaimed while no active import can still observe them: an import only needs a
 * deletion tombstone when its snapshot predates that deletion. [deleteSequence] itself is never
 * reset, so a younger import after reclamation can proceed while any older in-flight import remains
 * blocked until it ends.
 */
internal class SkyCustomAssetStoreCoordinator private constructor(
    @Suppress("unused") private val storageDirPath: String
) {

    /** Shared lock guarding deletions, staged publication, tombstones and active import leases. */
    val lock: Any = Any()

    private var deleteSequence: Long = 0L
    private val tombstones = mutableMapOf<String, Long>()
    private val activeImports = mutableMapOf<Long, Long>()
    private var nextImportToken: Long = 0L

    /** Registers a new import lease at the current deletion epoch under [lock]. */
    fun beginImportLocked(): SkyImportLease = registerImportLocked(deleteSequence)

    /**
     * Registers an in-flight import or staged-file reference under [lock].
     *
     * Stage/publish references reuse the import's original [startDeleteSequence] so a deletion
     * racing with staging keeps its tombstone until the staged file is either published or
     * discarded.
     */
    fun registerImportLocked(startDeleteSequence: Long): SkyImportLease {
        val token = ++nextImportToken
        activeImports[token] = startDeleteSequence
        pruneTombstonesLocked()
        return SkyImportLease(token = token, startDeleteSequence = startDeleteSequence)
    }

    /** Ends [lease] under [lock]; idempotent so completion and finally guards can both call it. */
    fun endImportLocked(lease: SkyImportLease) {
        if (activeImports.remove(lease.token) != null) {
            pruneTombstonesLocked()
        }
    }

    /** Advances the monotonic deletion epoch and records a tombstone for [sha256] under [lock]. */
    fun recordDeleteLocked(sha256: String): Long {
        val sequence = ++deleteSequence
        tombstones[sha256] = sequence
        pruneTombstonesLocked()
        return sequence
    }

    /** Latest deletion sequence recorded for [sha256], or `0` when it was not deleted recently. */
    fun tombstoneSequenceLocked(sha256: String): Long = tombstones[sha256] ?: 0L

    /** Current directory-level deletion epoch. */
    fun deleteSequenceLocked(): Long = deleteSequence

    /** Number of retained tombstones; exposed internally for reclamation tests. */
    fun tombstoneCountLocked(): Int = tombstones.size

    /** Number of registered in-flight import leases; exposed internally for lifecycle tests. */
    fun activeImportCountLocked(): Int = activeImports.size

    /**
     * Drops tombstones no active import needs anymore.
     *
     * A tombstone with sequence `d` only blocks imports whose snapshot is `< d`. If every active
     * import started at `>= d`, or there is no active import at all, the tombstone can never
     * prevent a resurrection and is reclaimed. The monotonic [deleteSequence] stays intact.
     */
    private fun pruneTombstonesLocked() {
        if (activeImports.isEmpty()) {
            tombstones.clear()
            return
        }
        val oldestActiveStart = activeImports.values.minOrNull() ?: return
        tombstones.entries.removeAll { (_, sequence) -> sequence <= oldestActiveStart }
    }

    companion object {
        private val registry = ConcurrentHashMap<String, SkyCustomAssetStoreCoordinator>()

        /** Returns the shared coordinator for the canonical storage directory [directory]. */
        fun forStorageDir(directory: File): SkyCustomAssetStoreCoordinator {
            val key = try {
                directory.canonicalPath
            } catch (_: Exception) {
                directory.absoluteFile.normalize().path
            }
            return registry.computeIfAbsent(key) { SkyCustomAssetStoreCoordinator(it) }
        }
    }
}
