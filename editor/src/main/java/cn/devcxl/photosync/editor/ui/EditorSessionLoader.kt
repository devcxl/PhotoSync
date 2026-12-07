package cn.devcxl.photosync.editor.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

import cn.devcxl.photosync.editor.contract.EditorHostRegistry
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditGraphJsonCodec
import cn.devcxl.photosync.editor.domain.EditGraphVersionGate
import cn.devcxl.photosync.editor.domain.LiquifySession
import cn.devcxl.photosync.editor.render.EditorPreviewSession

/**
 * Restores everything the editor needs before the first frame: the persisted [EditGraph], the source
 * textures and the liquify displacement grid.
 *
 * A liquify reference whose payload is missing or fails its SHA-256 check is dropped instead of
 * rendering a warp the user cannot see or repair — the same "source missing" degradation the spec
 * asks for.
 *
 * A document written by a newer app version is never decoded: [LoadedState.unsupportedVersion]
 * reports it so the screen can refuse the edit instead of overwriting the newer data.
 */
internal class EditorSessionLoader(
    private val photoId: Long,
    private val previewSession: EditorPreviewSession,
    private val liquifySession: LiquifySession
) {

    /**
     * The state restored by [load].
     *
     * @property graph The graph to adopt, already stripped of a stale liquify reference. It is the
     *   neutral graph when [unsupportedVersion] is true, because that document is never decoded.
     * @property hasSource False when the photo's pixels could not be decoded at all.
     * @property unsupportedVersion True when the stored edit was written by a newer app version. The
     *   caller must refuse to edit the photo instead of saving over it (see
     *   [cn.devcxl.photosync.editor.domain.EditGraphVersionGate]).
     */
    internal data class LoadedState(
        val graph: EditGraph,
        val hasSource: Boolean,
        val unsupportedVersion: Boolean = false
    )

    /**
     * Loads the graph, the source textures and the liquify mesh. Switches to `Dispatchers.IO`, so it
     * is safe to await from a lifecycle coroutine.
     */
    suspend fun load(sourcePath: String, isRaw: Boolean, preferLinear: Boolean): LoadedState =
        withContext(Dispatchers.IO) {
            val persisted = readPersistedGraph()
            val source = previewSession.loadSource(
                sourcePath = sourcePath,
                isRaw = isRaw,
                preferLinear = preferLinear
            )
            val graph = if (persisted.unsupportedVersion) {
                // The pixels are still staged: only the newer document is left alone, so the caller
                // can report the version problem instead of a misleading "source missing".
                persisted.graph
            } else {
                dropMissingArtifacts(persisted.graph)
            }
            // Composing on the IO dispatcher keeps the first frame correct without a UI freeze: the
            // repaired copy of a 24MP preview is a ~33MB buffer copy plus the patch boxes.
            if (source != null && !persisted.unsupportedVersion) previewSession.applyInpaintOverlay(graph)
            LoadedState(
                graph = graph,
                hasSource = source != null,
                unsupportedVersion = persisted.unsupportedVersion
            )
        }

    /**
     * Drops references whose payload no longer exists: a liquify mesh that fails its SHA-256 check
     * and a `.cube` LUT whose pre-compiled cache was cleared.
     */
    private fun dropMissingArtifacts(graph: EditGraph): EditGraph {
        var adopted = graph
        val reference = graph.geometry.liquify
        val meshRestored = reference != null && liquifySession.load(reference)
        if (reference != null && !meshRestored) {
            Timber.w("Liquify mesh missing or corrupt for photoId=%d; clearing the reference", photoId)
            adopted = adopted.copy(geometry = adopted.geometry.copy(liquify = null))
        }
        if (!previewSession.preloadLut(adopted)) {
            Timber.w("3D LUT cache missing for photoId=%d; clearing the reference", photoId)
            adopted = adopted.copy(color = adopted.color.copy(lut = null))
            previewSession.preloadLut(adopted)
        }
        return adopted
    }

    /**
     * Reads the persisted graph, refusing to decode a document a newer app version wrote.
     *
     * The version probe happens on the raw columns and before any decoding or sanitizing, so the
     * newer document is neither clamped to the current model nor re-serialized on the next save.
     */
    private suspend fun readPersistedGraph(): PersistedGraph {
        val existingRecord = EditorHostRegistry.editStore?.getEditForPhoto(photoId)
        if (EditGraphVersionGate.isUnsupported(
                schemaVersion = existingRecord?.schemaVersion,
                graphJson = existingRecord?.graphJson
            )
        ) {
            Timber.w(
                "Photo %d holds a schema-%d edit newer than %d; leaving it untouched instead of decoding it",
                photoId,
                existingRecord?.schemaVersion,
                EditGraph.CURRENT_SCHEMA_VERSION
            )
            return PersistedGraph(graph = EditGraph(), unsupportedVersion = true)
        }
        val graph = existingRecord?.graphJson?.let { json ->
            EditGraphJsonCodec.decode(json) ?: run {
                Timber.w("Corrupt EditGraph JSON for photoId=%d; resetting to neutral", photoId)
                EditGraph()
            }
        } ?: EditGraph()
        return PersistedGraph(graph = graph, unsupportedVersion = false)
    }

    /** The graph to adopt plus whether it was withheld because a newer app version wrote it. */
    private data class PersistedGraph(
        val graph: EditGraph,
        val unsupportedVersion: Boolean
    )
}
