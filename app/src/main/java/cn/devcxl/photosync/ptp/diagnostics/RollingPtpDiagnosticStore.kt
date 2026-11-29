package cn.devcxl.photosync.ptp.diagnostics

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStreamWriter
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Always-on, sanitize-on-write, two-file rolling diagnostic store (`2 × 256 KB = 512 KB` cap).
 *
 * - [record] sanitizes and formats on the caller thread, then enqueues non-blockingly onto a
 *   bounded in-memory ring (dropping oldest entries under backpressure).
 * - A single serialized IO dispatcher drains the queue, flushes after every drained batch, rotates
 *   between `ptp-current.log` and `ptp-previous.log`, and serializes snapshot reads and clears so
 *   exports never observe half-written lines.
 * - All disk/permission errors are isolated and rate-limited to `Timber.w`; they never propagate
 *   back to USB/PTP callers.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RollingPtpDiagnosticStore(
    private val directory: File,
    private val saltStore: DiagnosticSaltStore,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
    private val queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
    private val writerDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val clockUtc: () -> String = { DiagnosticReportBundler.currentIsoUtc() },
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) : PtpDiagnosticSink {

    override val sanitizer: DiagnosticSanitizer = DiagnosticSanitizer(saltStore)

    private val scope = CoroutineScope(SupervisorJob() + writerDispatcher)
    private val queueLock = Any()
    private val pendingLines = ArrayDeque<String>()
    private var droppedCount = 0
    private var drainScheduled = false

    private val sessionCounter = AtomicInteger(0)
    private val lastIoWarnAtMs = AtomicLong(0L)

    @Volatile
    private var activeSessionTag: String = "s0"

    private val currentFile: File get() = File(directory, CURRENT_FILE_NAME)
    private val previousFile: File get() = File(directory, PREVIOUS_FILE_NAME)

    override fun nextSessionTag(): String {
        val next = "s${sessionCounter.incrementAndGet()}"
        activeSessionTag = next
        return next
    }

    override fun record(
        tag: String,
        event: String,
        fields: Map<String, Any?>,
        error: Throwable?,
        sessionTag: String?
    ) {
        val mergedFields = if (error == null) {
            fields
        } else {
            LinkedHashMap<String, Any?>(fields.size + 2).apply {
                putAll(fields)
                put("err", error.javaClass.simpleName)
                val msg = error.message
                if (!msg.isNullOrBlank()) put("err_msg", msg)
            }
        }
        val session = sessionTag ?: activeSessionTag
        val payload = sanitizer.formatKv(event, mergedFields)
        val line = "${clockUtc()} [$session] [$tag] $payload"
        enqueue(line)
    }

    /**
     * Flushes any queued records on the serialized writer and returns the chronological log text
     * (`previous` followed by `current`), or `null` when nothing has been recorded yet.
     */
    suspend fun readMergedLog(): String? = withContext(writerDispatcher) {
        drainQueueToDisk()
        try {
            val prev = readFileSafely(previousFile)
            val curr = readFileSafely(currentFile)
            val merged = buildString {
                if (!prev.isNullOrEmpty()) append(prev)
                if (!curr.isNullOrEmpty()) append(curr)
            }
            merged.takeIf { it.isNotBlank() }
        } catch (error: IOException) {
            warnIoRateLimited("Failed to read diagnostic logs", error)
            null
        } catch (error: SecurityException) {
            warnIoRateLimited("Permission denied reading diagnostic logs", error)
            null
        }
    }

    /** Flushes pending records and returns total bytes currently stored across both rolling files. */
    suspend fun recordedBytes(): Long = withContext(writerDispatcher) {
        drainQueueToDisk()
        try {
            val prevLen = if (previousFile.isFile) previousFile.length() else 0L
            val currLen = if (currentFile.isFile) currentFile.length() else 0L
            prevLen + currLen
        } catch (error: SecurityException) {
            warnIoRateLimited("Permission denied measuring diagnostic logs", error)
            0L
        }
    }

    /**
     * Clears queued and persisted logs, cleans any optional temporary share directory, and rotates
     * the installation serial salt so future logs cannot be correlated with cleared ones.
     */
    suspend fun clearAndRotateSalt(extraCleanupDir: File? = null) = withContext(writerDispatcher) {
        synchronized(queueLock) {
            pendingLines.clear()
            droppedCount = 0
        }
        deleteQuietly(currentFile)
        deleteQuietly(previousFile)
        extraCleanupDir?.let { dir ->
            if (dir.isDirectory) {
                dir.listFiles()?.forEach(::deleteQuietly)
            }
        }
        try {
            saltStore.rotateSalt()
        } catch (error: RuntimeException) {
            warnIoRateLimited("Failed to rotate diagnostic salt during clear", error)
        }
    }

    private fun enqueue(line: String) {
        val shouldSchedule: Boolean
        synchronized(queueLock) {
            while (pendingLines.size >= queueCapacity) {
                pendingLines.removeFirst()
                droppedCount++
            }
            pendingLines.addLast(line)
            if (drainScheduled) {
                shouldSchedule = false
            } else {
                drainScheduled = true
                shouldSchedule = true
            }
        }
        if (shouldSchedule) {
            scope.launch { drainQueueToDisk() }
        }
    }

    private fun drainQueueToDisk() {
        while (true) {
            val batch: List<String>
            val dropped: Int
            synchronized(queueLock) {
                if (pendingLines.isEmpty() && droppedCount == 0) {
                    drainScheduled = false
                    return
                }
                dropped = droppedCount
                droppedCount = 0
                batch = ArrayList(pendingLines)
                pendingLines.clear()
            }
            writeBatchSafely(dropped, batch)
        }
    }

    private fun writeBatchSafely(dropped: Int, batch: List<String>) {
        try {
            if (!ensureDirectory()) return
            if (dropped > 0) {
                appendLineWithRotation("${clockUtc()} [$activeSessionTag] [diag] queue_dropped count=$dropped")
            }
            batch.forEach { line -> appendLineWithRotation(line) }
        } catch (error: IOException) {
            warnIoRateLimited("Diagnostic log write failed", error)
        } catch (error: SecurityException) {
            warnIoRateLimited("Diagnostic log write denied", error)
        } catch (error: RuntimeException) {
            warnIoRateLimited("Unexpected diagnostic log write error", error)
        }
    }

    private fun appendLineWithRotation(line: String) {
        val entryBytes = (line + "\n").toByteArray(Charsets.UTF_8)
        if (entryBytes.size > maxFileBytes) {
            val truncated = entryBytes.copyOf(maxFileBytes.toInt().coerceAtLeast(1))
            truncated[truncated.lastIndex] = '\n'.code.toByte()
            rotateIfNeeded(truncated.size.toLong())
            appendAndFlush(truncated)
            return
        }
        rotateIfNeeded(entryBytes.size.toLong())
        appendAndFlush(entryBytes)
    }

    private fun rotateIfNeeded(nextBytes: Long) {
        val currentSize = if (currentFile.isFile) currentFile.length() else 0L
        if (currentSize > 0L && currentSize + nextBytes > maxFileBytes) {
            deleteQuietly(previousFile)
            if (!currentFile.renameTo(previousFile)) {
                currentFile.copyTo(previousFile, overwrite = true)
                deleteQuietly(currentFile)
            }
        }
    }

    private fun appendAndFlush(bytes: ByteArray) {
        FileOutputStream(currentFile, true).use { fos ->
            OutputStreamWriter(fos, Charsets.UTF_8).use { writer ->
                writer.write(String(bytes, Charsets.UTF_8))
                writer.flush()
            }
        }
    }

    private fun ensureDirectory(): Boolean {
        if (directory.isDirectory) return true
        if (directory.exists()) {
            warnIoRateLimited("Diagnostic log path is not a directory", IOException("Path conflict"))
            return false
        }
        return directory.mkdirs() || directory.isDirectory
    }

    private fun readFileSafely(file: File): String? {
        if (!file.isFile || file.length() <= 0L) return null
        return file.readText(Charsets.UTF_8)
    }

    private fun deleteQuietly(file: File) {
        try {
            if (file.exists() && !file.deleteRecursively()) {
                Timber.d("Could not delete diagnostic log file %s", file.name)
            }
        } catch (error: SecurityException) {
            warnIoRateLimited("Permission denied deleting diagnostic file", error)
        }
    }

    private fun warnIoRateLimited(message: String, error: Throwable) {
        val now = nowMs()
        val prev = lastIoWarnAtMs.get()
        if (now - prev >= IO_WARN_INTERVAL_MS && lastIoWarnAtMs.compareAndSet(prev, now)) {
            Timber.w(error, "%s", message)
        }
    }

    companion object {
        const val DIR_NAME = "ptp_diagnostics"
        const val DEFAULT_MAX_FILE_BYTES = 256L * 1024L
        const val DEFAULT_QUEUE_CAPACITY = 256
        private const val CURRENT_FILE_NAME = "ptp-current.log"
        private const val PREVIOUS_FILE_NAME = "ptp-previous.log"
        private const val IO_WARN_INTERVAL_MS = 30_000L
    }
}
