package cn.devcxl.photosync.ptp.manager

/**
 * A session that can enumerate objects has no usable records, so connecting must fail closed.
 *
 * Starting the loop anyway could download the whole card or skip it, which is exactly what the
 * upgrade path exists to prevent. The controller turns this into a visible session failure
 * (`sync_records_failed`) instead of a silent import.
 */
internal class SyncRecordsUnavailableException(cause: Throwable? = null) :
    IllegalStateException("sync records unavailable for a session that can enumerate objects", cause)
