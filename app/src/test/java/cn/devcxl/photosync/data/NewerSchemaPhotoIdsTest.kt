package cn.devcxl.photosync.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

import cn.devcxl.photosync.data.entity.PhotoEditEntity
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.EditGraphJsonCodec
import cn.devcxl.photosync.editor.domain.ToneOps

/**
 * Seam under test: [newerSchemaPhotoIds], the filter that keeps photos edited by a newer app version
 * out of the cold-start AI asset sweep. Decoding such a row with this build's model would hide the
 * asset paths of its unknown fields, so the sweep must skip its directory instead of collecting
 * references from it.
 */
class NewerSchemaPhotoIdsTest {

    private fun row(
        photoId: Long,
        schemaVersion: Int = EditGraph.CURRENT_SCHEMA_VERSION,
        graphJson: String = currentGraphJson()
    ): PhotoEditEntity = PhotoEditEntity(
        id = photoId,
        photoId = photoId,
        schemaVersion = schemaVersion,
        graphJson = graphJson,
        previewCachePath = "/cache/edits/$photoId/preview.jpg",
        updatedAt = 1_000L
    )

    private fun currentGraphJson(): String =
        EditGraphJsonCodec.encode(EditGraph(tone = ToneOps(exposure = 1.25f)))

    @Test
    fun shouldIdentifyThePhoto_whenTheColumnIsNewerThanTheCurrentSchema() {
        val rows = listOf(row(photoId = 7L, schemaVersion = 99))

        assertEquals(setOf(7L), newerSchemaPhotoIds(rows))
    }

    @Test
    fun shouldIdentifyThePhoto_whenOnlyTheJsonIsNewerThanTheCurrentSchema() {
        val rows = listOf(row(photoId = 8L, graphJson = """{"schema":99,"futureAxis":42}"""))

        assertEquals(setOf(8L), newerSchemaPhotoIds(rows))
    }

    @Test
    fun shouldNotIdentifyAPhoto_whenItsEditIsTheCurrentSchema() {
        val rows = listOf(row(photoId = 9L))

        assertTrue(newerSchemaPhotoIds(rows).isEmpty())
    }

    @Test
    fun shouldReturnOnlyTheNewerPhotos_whenTheListIsMixed() {
        val rows = listOf(
            row(photoId = 1L),
            row(photoId = 2L, schemaVersion = 99),
            row(photoId = 3L),
            row(photoId = 4L, graphJson = """{"schema":99,"futureAxis":42}""")
        )

        assertEquals(setOf(2L, 4L), newerSchemaPhotoIds(rows))
    }
}
