package cn.devcxl.photosync.ptp.camera

import cn.devcxl.photosync.data.CameraImportJobDao
import cn.devcxl.photosync.data.entity.CameraImportJobEntity
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.data.sync.SyncRecordKey
import cn.devcxl.photosync.data.sync.SyncRecordKeys

/**
 * Room-backed [CameraImportJournal].
 *
 * `markCommitted` is called from inside the photo-row transaction by the ingest pipeline, so
 * it joins that transaction. The journal itself never deletes a photo file; only a `PENDING`
 * partial is removed by the recovery pass.
 */
internal class RoomCameraImportJournal(
    private val dao: CameraImportJobDao,
    private val clock: () -> Long = System::currentTimeMillis,
) : CameraImportJournal {

    override suspend fun begin(
        deviceKey: String,
        key: SyncRecordKey,
        mediaKind: CameraMediaKind,
    ): CameraImportJob {
        val jobKey = jobKeyOf(deviceKey, key)
        val now = clock()
        val descriptor = key.descriptor
        // INSERT OR IGNORE: a job already in flight (or a committed one) is never reset.
        dao.insert(
            CameraImportJobEntity(
                jobKey = jobKey,
                deviceKey = deviceKey,
                state = CameraImportJobEntity.STATE_PENDING,
                mediaKind = mediaKind.name,
                partialPath = null,
                photoPath = null,
                photoId = null,
                publishBytes = null,
                publishDigest = null,
                storageKey = descriptor.storageKey,
                strongId = descriptor.strongId,
                folder = descriptor.folder,
                fileName = descriptor.fileName,
                sizeBytes = descriptor.sizeBytes,
                modifiedAt = descriptor.modifiedAtEpochSeconds,
                objectFormat = descriptor.objectFormat,
                occurrenceIndex = key.occurrenceIndex,
                attempts = 0,
                createdAt = now,
                updatedAt = now,
            )
        )
        return requireNotNull(dao.byKey(jobKey)).toModel()
    }

    override suspend fun job(jobKey: String): CameraImportJob? = dao.byKey(jobKey)?.toModel()

    override suspend fun jobs(deviceKey: String): List<CameraImportJob> =
        dao.byDevice(deviceKey).map { it.toModel() }

    override suspend fun jobsWithDevicePrefix(prefix: String): List<CameraImportJob> =
        dao.byDevicePrefix(prefix).map { it.toModel() }

    override suspend fun updateDescriptor(jobKey: String, descriptor: SyncObjectDescriptor) {
        requireUpdated(
            dao.updateDescriptor(
                jobKey = jobKey,
                storageKey = descriptor.storageKey,
                strongId = descriptor.strongId,
                folder = descriptor.folder,
                fileName = descriptor.fileName,
                sizeBytes = descriptor.sizeBytes,
                modifiedAt = descriptor.modifiedAtEpochSeconds,
                objectFormat = descriptor.objectFormat,
                now = clock(),
            ),
        )
    }

    override suspend fun markPartial(jobKey: String, path: String) {
        requireUpdated(dao.markPartial(jobKey, path, clock()))
    }

    override suspend fun markPublishing(
        jobKey: String,
        photoPath: String,
        partialPath: String,
        bytes: Long,
        digest: String,
    ) {
        requireUpdated(dao.markPublishing(jobKey, photoPath, partialPath, bytes, digest, clock()))
    }

    override suspend fun markFileReady(jobKey: String, photoPath: String) {
        requireUpdated(dao.markFileReady(jobKey, photoPath, clock()))
    }

    override suspend fun markCommitted(jobKey: String, photoId: Long) {
        // Called inside the photo-row transaction: a missing row must fail the transaction
        // instead of committing a photo without its success marker.
        requireUpdated(dao.markCommitted(jobKey, photoId, clock()))
    }

    override suspend fun remove(jobKey: String) {
        dao.delete(jobKey)
    }

    private fun CameraImportJobEntity.toModel(): CameraImportJob = CameraImportJob(
        jobKey = jobKey,
        deviceKey = deviceKey,
        key = SyncRecordKey(
            descriptor = SyncObjectDescriptor(
                storageKey = storageKey,
                strongId = strongId,
                folder = folder,
                fileName = fileName,
                sizeBytes = sizeBytes,
                modifiedAtEpochSeconds = modifiedAt,
                objectFormat = objectFormat,
            ),
            occurrenceIndex = occurrenceIndex,
        ),
        mediaKind = CameraMediaKind.entries.firstOrNull { it.name == mediaKind } ?: CameraMediaKind.OTHER,
        state = CameraImportJobState.entries.firstOrNull { it.name == state } ?: CameraImportJobState.UNKNOWN,
        partialPath = partialPath,
        photoPath = photoPath,
        photoId = photoId,
        publishBytes = publishBytes,
        publishDigest = publishDigest,
    )

    private fun requireUpdated(rows: Int) {
        check(rows == 1) { "camera import journal row was not updated exactly once" }
    }

    private companion object {
        fun jobKeyOf(deviceKey: String, key: SyncRecordKey): String =
            "import:" + SyncRecordKeys.rowKey(deviceKey, key)
    }
}
