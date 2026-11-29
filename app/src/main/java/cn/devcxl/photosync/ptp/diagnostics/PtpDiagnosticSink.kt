package cn.devcxl.photosync.ptp.diagnostics

/**
 * Pure-JVM explicit sink for structured USB/PTP diagnostic events.
 *
 * Kept completely decoupled from `Timber` so unrelated application logs or legacy debug lines
 * cannot bypass the sanitize-on-write privacy gate. Callers outside production default to [NoOp].
 */
interface PtpDiagnosticSink {

    /** Sanitizer bound to the active installation salt, used when pre-fingerprinting serials. */
    val sanitizer: DiagnosticSanitizer

    /** Allocates a monotonically increasing connection session label (`s1`, `s2`, ...). */
    fun nextSessionTag(): String

    /**
     * Records one structured diagnostic event after applying sanitize-on-write formatting.
     *
     * Must never block the caller on disk I/O and must never throw on storage errors.
     */
    fun record(
        tag: String,
        event: String,
        fields: Map<String, Any?> = emptyMap(),
        error: Throwable? = null,
        sessionTag: String? = null
    )

    /** Zero-overhead sink used by default in pure-JVM tests. */
    object NoOp : PtpDiagnosticSink {
        override val sanitizer: DiagnosticSanitizer = DiagnosticSanitizer(InMemoryDiagnosticSaltStore("noop"))
        override fun nextSessionTag(): String = "s0"
        override fun record(
            tag: String,
            event: String,
            fields: Map<String, Any?>,
            error: Throwable?,
            sessionTag: String?
        ) = Unit
    }
}
