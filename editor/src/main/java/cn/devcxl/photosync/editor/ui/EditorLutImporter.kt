package cn.devcxl.photosync.editor.ui

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import timber.log.Timber

import cn.devcxl.photosync.editor.lut.CubeLutInfo
import cn.devcxl.photosync.editor.lut.CubeLutStore

/**
 * Reads a `.cube` document picked through the Storage Access Framework and installs it in
 * [CubeLutStore].
 *
 * Every failure path (no stream, malformed file, revoked permission) returns `null` so the caller
 * can show a localized error instead of crashing on a community LUT. The optional [isCancelled]
 * probe and [onStreamOpened] callback let the activity teardown close a blocked synchronous read
 * before the cache can be written.
 */
internal object EditorLutImporter {

    /** Installs the document behind [uri], or returns `null` when it cannot be imported. */
    fun import(
        resolver: ContentResolver,
        store: CubeLutStore,
        uri: Uri,
        isCancelled: () -> Boolean = { false },
        onStreamOpened: (InputStream) -> Unit = {}
    ): CubeLutInfo? {
        if (isCancelled()) return null
        return try {
            val opened = resolver.openInputStream(uri) ?: return null
            val input = CloseOnceInputStream(opened)
            if (isCancelled()) {
                input.close()
                return null
            }
            onStreamOpened(input)
            input.use { stream ->
                if (isCancelled()) return@use null
                val name = displayName(resolver, uri)
                if (isCancelled()) return@use null
                store.importFromStream(name, stream, isCancelled).getOrElse { error ->
                    if (error is CancellationException) {
                        Timber.i(error, "Cancelled the imported .cube LUT")
                    } else {
                        Timber.w(error, "Rejected the imported .cube LUT")
                    }
                    null
                }
            }
        } catch (cancelled: CancellationException) {
            Timber.i(cancelled, "Cancelled the imported .cube LUT")
            null
        } catch (error: IOException) {
            Timber.e(error, "Failed to read the imported .cube LUT")
            null
        } catch (error: SecurityException) {
            Timber.e(error, "No permission to read the picked .cube LUT")
            null
        }
    }

    private fun displayName(resolver: ContentResolver, uri: Uri): String = try {
        val projection = arrayOf(OpenableColumns.DISPLAY_NAME)
        resolver.query(uri, projection, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (nameIndex >= 0 && cursor.moveToFirst()) cursor.getString(nameIndex) else null
        } ?: DEFAULT_NAME
    } catch (error: SecurityException) {
        Timber.w(error, "Cannot query the picked LUT display name")
        DEFAULT_NAME
    }

    private class CloseOnceInputStream(private val delegate: InputStream) : InputStream() {
        private val closed = AtomicBoolean(false)

        override fun read(): Int = delegate.read()

        override fun read(buffer: ByteArray): Int = delegate.read(buffer)

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            delegate.read(buffer, offset, length)

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                delegate.close()
            }
        }
    }

    private const val DEFAULT_NAME = "imported.cube"
}
