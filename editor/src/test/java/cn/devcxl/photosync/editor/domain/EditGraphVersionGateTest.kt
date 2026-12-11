package cn.devcxl.photosync.editor.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam under test: the schema probe of [EditGraphJsonCodec] and the [EditGraphVersionGate] that
 * guards spec §7 — a document written by a newer app version must be recognised before it is
 * decoded, so it is neither clamped to the current model nor re-serialized on the next save.
 *
 * [cn.devcxl.photosync.editor.ui.EditorSessionLoader] only wires these two together (read the row,
 * ask the gate, skip the decoder); constructing it here would need a live
 * `EditorPreviewSession`/`LiquifySession` pair, so its one extra line of logic is covered through
 * this gate instead of a fake-heavy loader test.
 */
class EditGraphVersionGateTest {

    @Test
    fun shouldReadTheRootSchema_whenTheDocumentWasWrittenByANewerApp() {
        assertEquals(99, EditGraphJsonCodec.schemaOf("""{"schema":99,"futureAxis":42}"""))
    }

    @Test
    fun shouldReadTheCurrentSchema_whenTheDocumentIsWhatThisBuildEncodes() {
        val json = EditGraphJsonCodec.encode(EditGraph(tone = ToneOps(exposure = 1.0f)))

        assertEquals(EditGraph.CURRENT_SCHEMA_VERSION, EditGraphJsonCodec.schemaOf(json))
    }

    @Test
    fun shouldReturnNull_whenTheDocumentHasNoSchemaField() {
        assertNull(EditGraphJsonCodec.schemaOf("""{"tone":{"exposure":1.0}}"""))
    }

    @Test
    fun shouldReturnNull_whenTheDocumentIsNotJson() {
        assertNull(EditGraphJsonCodec.schemaOf("not a document"))
        assertNull(EditGraphJsonCodec.schemaOf(""))
    }

    @Test
    fun shouldReportUnsupported_whenThePersistedSchemaIsNewer() {
        assertTrue(EditGraphVersionGate.isUnsupported(schemaVersion = 99, graphJson = """{"schema":99}"""))
    }

    @Test
    fun shouldReportSupported_whenThePersistedSchemaIsCurrent() {
        val json = EditGraphJsonCodec.encode(EditGraph())

        assertFalse(
            EditGraphVersionGate.isUnsupported(
                schemaVersion = EditGraph.CURRENT_SCHEMA_VERSION,
                graphJson = json
            )
        )
    }

    @Test
    fun shouldReportUnsupported_whenTheColumnIsNewerEvenThoughTheJsonIsMissing() {
        assertTrue(EditGraphVersionGate.isUnsupported(schemaVersion = 99, graphJson = ""))
    }

    @Test
    fun shouldReportUnsupported_whenTheColumnIsCurrentButTheJsonIsNewer() {
        assertTrue(
            EditGraphVersionGate.isUnsupported(
                schemaVersion = EditGraph.CURRENT_SCHEMA_VERSION,
                graphJson = """{"schema":99}"""
            )
        )
    }

    @Test
    fun shouldReportSupported_whenThereIsNoPersistedRow() {
        assertFalse(EditGraphVersionGate.isUnsupported(schemaVersion = null, graphJson = null))
    }
}
