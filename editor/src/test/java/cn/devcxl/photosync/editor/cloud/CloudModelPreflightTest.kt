package cn.devcxl.photosync.editor.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam under test: [CloudModelPreflight] — the rules that decide whether a declared model may serve
 * one concrete request, and which typed issue the editor and the service report.
 */
class CloudModelPreflightTest {

    @Test
    fun shouldAcceptARequestThatFitsTheDeclaration() {
        val blockers = CloudModelPreflight.blockersOf(
            capability = capability(),
            mode = CloudEditMode.PAINTED_MASK,
            uploadLongEdgePx = 2048,
            uploadBytes = 1_000L
        )

        assertTrue(blockers.isEmpty())
        assertNull(CloudModelPreflight.issueFor(blockers))
    }

    @Test
    fun shouldAcceptAMaskedTask_whenTheModelDeclaresSoftSemanticsOnly() {
        // Ark has no mask field: the staged mask becomes a bbox prompt, so SOFT must pass a masked
        // request instead of being treated like "no mask support".
        val blockers = CloudModelPreflight.blockersOf(
            capability = capability(
                tasks = setOf(
                    CloudModelTask.WHOLE_IMAGE_EDIT,
                    CloudModelTask.PAINTED_MASK_EDIT,
                    CloudModelTask.BACKGROUND_REPLACE
                ),
                maskMode = CloudMaskMode.SOFT
            ),
            mode = CloudEditMode.SUBJECT_BACKGROUND,
            uploadLongEdgePx = 2048
        )

        assertTrue(blockers.toString(), blockers.isEmpty())
        assertNull(CloudModelPreflight.issueFor(blockers))
    }

    @Test
    fun shouldReportTheMissingMaskChannel_whenTheModelDeclaresNone() {
        val blockers = CloudModelPreflight.blockersOf(
            capability = capability(
                tasks = setOf(
                    CloudModelTask.WHOLE_IMAGE_EDIT,
                    CloudModelTask.PAINTED_MASK_EDIT
                ),
                maskMode = CloudMaskMode.NONE
            ),
            mode = CloudEditMode.PAINTED_MASK,
            uploadLongEdgePx = 2048
        )

        assertEquals(listOf(CloudModelBlocker.MASK_NOT_SUPPORTED), blockers)
        assertEquals(
            CloudEditInputIssue.MASK_NOT_SUPPORTED,
            CloudModelPreflight.issueFor(blockers)
        )
    }

    @Test
    fun shouldReportUnknownCapability_whenNothingWasDeclared() {
        val blockers = CloudModelPreflight.blockersOf(null, CloudEditMode.WHOLE_IMAGE, 2048)

        assertEquals(listOf(CloudModelBlocker.CAPABILITY_UNKNOWN), blockers)
        assertEquals(
            CloudEditInputIssue.UNKNOWN_MODEL_CAPABILITY,
            CloudModelPreflight.issueFor(blockers)
        )
    }

    @Test
    fun shouldReportTheTaskBeforeTheMask_whenTheModelDeclaresAnotherTask() {
        val blockers = CloudModelPreflight.blockersOf(
            capability = capability(
                tasks = setOf(CloudModelTask.WHOLE_IMAGE_EDIT),
                maskMode = CloudMaskMode.NONE
            ),
            mode = CloudEditMode.PAINTED_MASK,
            uploadLongEdgePx = 1024
        )

        assertEquals(
            listOf(CloudModelBlocker.TASK_NOT_SUPPORTED, CloudModelBlocker.MASK_NOT_SUPPORTED),
            blockers
        )
        assertEquals(
            CloudEditInputIssue.MODEL_TASK_NOT_SUPPORTED,
            CloudModelPreflight.issueFor(blockers)
        )
    }

    @Test
    fun shouldReportBothSizeCeilings_whenTheUploadIsTooBig() {
        val blockers = CloudModelPreflight.blockersOf(
            capability = capability(maxLongEdgePx = 1024, maxUploadBytes = 500L),
            mode = CloudEditMode.WHOLE_IMAGE,
            uploadLongEdgePx = 2048,
            uploadBytes = 900L
        )

        assertEquals(
            listOf(
                CloudModelBlocker.LONG_EDGE_EXCEEDED,
                CloudModelBlocker.UPLOAD_BYTES_EXCEEDED
            ),
            blockers
        )
        assertEquals(
            CloudEditInputIssue.UPLOAD_LIMIT_EXCEEDED,
            CloudModelPreflight.issueFor(blockers)
        )
    }

    @Test
    fun shouldIgnoreByteLimits_whenNothingWasStagedYet() {
        val blockers = CloudModelPreflight.blockersOf(
            capability = capability(maxUploadBytes = 1L),
            mode = CloudEditMode.WHOLE_IMAGE,
            uploadLongEdgePx = 512
        )

        assertTrue(blockers.isEmpty())
    }

    @Test
    fun shouldReportUnsupportedInputShape_whenTheSanitizedJpegIsNotDeclared() {
        val blockers = CloudModelPreflight.blockersOf(
            capability = capability(inputFormats = setOf("image/png")),
            mode = CloudEditMode.WHOLE_IMAGE,
            uploadLongEdgePx = 512
        )

        assertEquals(listOf(CloudModelBlocker.INPUT_FORMAT_UNSUPPORTED), blockers)
        assertEquals(
            CloudEditInputIssue.MODEL_FORMAT_UNSUPPORTED,
            CloudModelPreflight.issueFor(blockers)
        )
    }

    @Test
    fun shouldReportUndecodableOutput_whenNoDeclaredShapeIsSupported() {
        val blockers = CloudModelPreflight.blockersOf(
            capability = capability(outputFormats = setOf("application/octet-stream")),
            mode = CloudEditMode.WHOLE_IMAGE,
            uploadLongEdgePx = 512
        )

        assertEquals(listOf(CloudModelBlocker.OUTPUT_FORMAT_UNSUPPORTED), blockers)
    }

    private fun capability(
        tasks: Set<CloudModelTask> = setOf(
            CloudModelTask.WHOLE_IMAGE_EDIT,
            CloudModelTask.PAINTED_MASK_EDIT
        ),
        maskMode: CloudMaskMode = CloudMaskMode.HARD,
        maxLongEdgePx: Int? = null,
        maxUploadBytes: Long? = null,
        inputFormats: Set<String> = DEFAULT_MODEL_FORMATS,
        outputFormats: Set<String> = DEFAULT_MODEL_FORMATS
    ) = CloudModelCapability(
        tasks = tasks,
        maskMode = maskMode,
        maxLongEdgePx = maxLongEdgePx,
        maxUploadBytes = maxUploadBytes,
        inputFormats = inputFormats,
        outputFormats = outputFormats
    )
}
