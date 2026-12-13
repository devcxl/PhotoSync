package cn.devcxl.photosync.editor.cloud

import java.net.URI

/**
 * Safe rendering of a stored endpoint for user-facing sheets and lists.
 *
 * A base URL is user input, so it may carry inline credentials (`https://key:secret@host`) or query
 * parameters that look like tokens. The confirmation sheet is a screenshot-and-share surface, so it
 * shows only `scheme://host[:port]/path`: never user-info, query or fragment. Anything unparsable is
 * stripped by hand instead of being echoed verbatim.
 */
object CloudEndpointDisplay {

    /** Returns a display-only form of [baseUrl] that cannot contain credentials. */
    fun of(baseUrl: String): String {
        val trimmed = baseUrl.trim()
        if (trimmed.isEmpty()) return ""
        val parsed = runCatching { URI(trimmed) }.getOrNull()
        if (parsed != null && !parsed.scheme.isNullOrBlank() && !parsed.host.isNullOrBlank()) {
            val port = if (parsed.port > 0) ":${parsed.port}" else ""
            val path = parsed.path.orEmpty().trimEnd('/')
            return "${parsed.scheme}://${parsed.host}$port$path"
        }
        // Not a URI we can decompose: drop everything that could hold a secret.
        return trimmed.substringAfterLast('@')
            .substringBefore('?')
            .substringBefore('#')
            .trimEnd('/')
    }
}
