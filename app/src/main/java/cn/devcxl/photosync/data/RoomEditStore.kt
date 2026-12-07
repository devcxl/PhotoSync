package cn.devcxl.photosync.data

import android.content.SharedPreferences

import androidx.core.content.edit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import timber.log.Timber

import cn.devcxl.photosync.data.entity.PhotoEditEntity
import cn.devcxl.photosync.data.entity.UserPresetEntity
import cn.devcxl.photosync.editor.contract.EditStore
import cn.devcxl.photosync.editor.contract.PhotoEditRecord
import cn.devcxl.photosync.editor.contract.UserPresetRecord
import cn.devcxl.photosync.editor.domain.BuiltinPresets
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditGraphJsonCodec
import cn.devcxl.photosync.editor.domain.EditGraphVersionGate
import cn.devcxl.photosync.editor.domain.EditValidator

/**
 * Room-backed implementation of [EditStore].
 *
 * When a saved [EditGraph] is identity (all sliders at neutral defaults), any existing row
 * for that photo is deleted and [onClearPhotoEditCache] is invoked so no identity rows or
 * stale preview files remain. The same delete path invokes [onClearPhotoExternalAssets] so the
 * content-addressed AI payloads under `filesDir/edits/<photoId>/` are removed with the row; wire it
 * to `AiAssetStore::deletePhotoAssets` (or an equivalent lambda) at the composition root.
 *
 * The active `LiveTetherPreset` lives in [liveTetherPrefs] rather than a table: it is a single
 * process-wide choice, and reading it must be synchronous because the USB download callback decides
 * whether to render a preview before it commits a row. [livePresetEnabled] is the master switch:
 * while it is off the id stays stored (so re-enabling restores it) but is never handed to the ingest
 * path.
 *
 * A row whose `schema_version` or JSON `schema` is newer than [EditGraph.CURRENT_SCHEMA_VERSION] is
 * read-only for this build: [saveEditForPhoto] writes nothing and deletes nothing, so an older app
 * can never drop the fields a newer one persisted (spec §7, [EditGraphVersionGate]).
 */
class RoomEditStore(
    private val photoEditDao: PhotoEditDao,
    private val userPresetDao: UserPresetDao,
    private val liveTetherPrefs: SharedPreferences,
    private val onClearPhotoEditCache: (Long) -> Unit,
    private val builtinNameResolver: (String) -> String = { it },
    private val onClearPhotoExternalAssets: (Long) -> Unit = {},
    private val livePresetEnabled: () -> Boolean = { true }
) : EditStore {

    private val liveTetherPresetId = MutableStateFlow(readLiveTetherPresetId())

    override suspend fun getEditForPhoto(photoId: Long): PhotoEditRecord? {
        return photoEditDao.getByPhotoId(photoId)?.toRecord()
    }

    override suspend fun saveEditForPhoto(
        photoId: Long,
        graph: EditGraph,
        previewCachePath: String?
    ) {
        // Second line of defence for spec §7: a row written by a newer app version is never
        // overwritten. The editor already refuses to open such a photo, but a tethered ingest, a
        // preset apply or a stale editor instance could still reach this method.
        val existing = photoEditDao.getByPhotoId(photoId)
        if (existing != null && EditGraphVersionGate.isUnsupported(existing.schemaVersion, existing.graphJson)) {
            // Nothing is written *and nothing is deleted*: an identity graph would otherwise take the
            // delete branch below and drop the newer edit outright.
            Timber.w(
                "Refusing to overwrite the schema-%d edit of photoId=%d; this build writes schema %d",
                existing.schemaVersion,
                photoId,
                EditGraph.CURRENT_SCHEMA_VERSION
            )
            return
        }
        val sanitized = EditValidator.sanitize(graph)
        if (sanitized.isIdentity()) {
            deleteEditForPhoto(photoId)
            return
        }
        // Migration-on-write: a v1 row loaded into the editor is persisted back as a v2 document
        // even when the user only touched a v1 axis, so every new row advertises the current schema.
        val upgraded = sanitized.copy(schema = EditGraph.CURRENT_SCHEMA_VERSION)
        val entity = PhotoEditEntity(
            id = 0L,
            photoId = photoId,
            schemaVersion = upgraded.schema,
            graphJson = EditGraphJsonCodec.encode(upgraded),
            previewCachePath = previewCachePath,
            updatedAt = System.currentTimeMillis()
        )
        photoEditDao.upsertByPhotoId(entity)
    }

    override suspend fun deleteEditForPhoto(photoId: Long) {
        photoEditDao.deleteByPhotoId(photoId)
        onClearPhotoEditCache(photoId)
        onClearPhotoExternalAssets(photoId)
    }

    override fun observeEditedPhotoMap(): Flow<Map<Long, PhotoEditRecord>> {
        return photoEditDao.observeAllEditsFlow().map { list ->
            list.associate { entity -> entity.photoId to entity.toRecord() }
        }
    }

    override fun observePresets(): Flow<List<UserPresetRecord>> =
        userPresetDao.observeAllFlow().map { list -> list.map { it.toRecord() } }

    override suspend fun listPresets(): List<UserPresetRecord> =
        userPresetDao.getAll().map { it.toRecord() }

    override suspend fun getPreset(id: String): UserPresetRecord? =
        userPresetDao.getById(id)?.toRecord()

    override suspend fun savePreset(preset: UserPresetRecord) {
        val name = preset.name.trim()
        if (preset.id.isBlank() || name.isEmpty()) {
            Timber.w("Refusing to save a preset without an id or a name")
            return
        }
        if (preset.isBuiltin || userPresetDao.getById(preset.id)?.isBuiltin == true) {
            Timber.w("Refusing to overwrite a built-in preset")
            return
        }
        userPresetDao.upsertUserPreset(preset.copy(name = name).toEntity())
    }

    override suspend fun renamePreset(id: String, newName: String) {
        val name = newName.trim()
        if (name.isEmpty()) {
            Timber.w("Refusing to rename a preset to a blank name")
            return
        }
        val existing = userPresetDao.getById(id)
        if (existing == null) {
            Timber.w("Preset rename skipped: unknown preset")
            return
        }
        if (existing.isBuiltin) {
            Timber.w("Preset rename skipped: built-in presets are read-only")
            return
        }
        userPresetDao.rename(id, name)
    }

    override suspend fun deletePreset(id: String) {
        val existing = userPresetDao.getById(id)
        if (existing == null) {
            Timber.w("Preset delete skipped: unknown preset")
            return
        }
        if (existing.isBuiltin) {
            Timber.w("Preset delete skipped: built-in presets are read-only")
            return
        }
        userPresetDao.deleteById(id)
        if (liveTetherPresetId.value == id) {
            setLiveTetherPresetId(null)
        }
    }

    /**
     * The remembered `LiveTetherPreset` id, or `null` while the master switch is off.
     *
     * Disabling the switch only hides the id from the ingest path and the preset strip; the stored
     * preference keeps its value, so enabling it again restores the exact same preset without the
     * user having to pick it again.
     */
    override fun getLiveTetherPresetId(): String? =
        liveTetherPresetId.value.takeIf { livePresetEnabled() }

    override fun setLiveTetherPresetId(presetId: String?) {
        val sanitized = presetId?.takeIf { it.isNotBlank() }
        liveTetherPrefs.edit { putString(PREF_LIVE_TETHER_PRESET_ID, sanitized) }
        liveTetherPresetId.value = sanitized
    }

    /** Mirrors [getLiveTetherPresetId]: a disabled switch emits `null`, never a stale preset. */
    override fun observeLiveTetherPresetId(): Flow<String?> =
        liveTetherPresetId.asStateFlow().map { id -> id.takeIf { livePresetEnabled() } }

    /**
     * Seeds the curated [BuiltinPresets] library and refreshes localized names on existing rows.
     */
    suspend fun seedBuiltinPresets() {
        val entities = BuiltinPresets.specs().map { spec ->
            UserPresetEntity(
                id = spec.id,
                name = builtinNameResolver(spec.id),
                graphSubsetJson = spec.graphSubsetJson,
                lutFilePath = null,
                isBuiltin = true,
                createdAt = spec.createdAt
            )
        }
        userPresetDao.insertAllIgnore(entities)
        entities.forEach { userPresetDao.updateBuiltinName(it.id, it.name) }
    }

    private fun readLiveTetherPresetId(): String? =
        liveTetherPrefs.getString(PREF_LIVE_TETHER_PRESET_ID, null)?.takeIf { it.isNotBlank() }

    private fun PhotoEditEntity.toRecord(): PhotoEditRecord = PhotoEditRecord(
        photoId = photoId,
        schemaVersion = schemaVersion,
        graphJson = graphJson,
        previewCachePath = previewCachePath,
        updatedAt = updatedAt
    )

    private fun UserPresetEntity.toRecord(): UserPresetRecord = UserPresetRecord(
        id = id,
        name = name,
        graphSubsetJson = graphSubsetJson,
        lutFilePath = lutFilePath,
        isBuiltin = isBuiltin,
        createdAt = createdAt
    )

    private fun UserPresetRecord.toEntity(): UserPresetEntity = UserPresetEntity(
        id = id,
        name = name,
        graphSubsetJson = graphSubsetJson,
        lutFilePath = lutFilePath,
        isBuiltin = isBuiltin,
        createdAt = createdAt
    )

    companion object {
        /** `SharedPreferences` key for the active `LiveTetherPreset` id (`String?`). */
        const val PREF_LIVE_TETHER_PRESET_ID = "pref_live_tether_preset_id"
    }
}
