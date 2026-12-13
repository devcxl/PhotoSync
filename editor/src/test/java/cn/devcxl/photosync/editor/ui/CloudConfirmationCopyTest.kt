package cn.devcxl.photosync.editor.ui

import android.content.Context

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.CloudEditConfirmation
import cn.devcxl.photosync.editor.cloud.CloudEditMode

/**
 * Seam under test: the pre-send confirmation bodies of the ordinary edit and the Ark split.
 *
 * Both sheets promise the same endpoint and model, so those fields are built by
 * [CloudDialogs.commonConfirmationLines]; the upload line, the split's native layer cap and the
 * cost notice stay each sheet's own. These tests lock the composition, because the two sheets used
 * to hold six copies of the same line and could drift into describing different uploads.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CloudConfirmationCopyTest {

    private val context: Context = RuntimeEnvironment.getApplication()

    @Test
    fun shouldDescribeTheOrdinaryRequestInTheDocumentedOrder() {
        val lines = CloudDialogs.sendConfirmationMessage(context, cloudConfirmation()).lines()

        assertEquals(context.getString(R.string.editor_cloud_confirm_provider, PROVIDER), lines[0])
        assertEquals(context.getString(R.string.editor_cloud_confirm_endpoint, ENDPOINT), lines[1])
        assertEquals(context.getString(R.string.editor_cloud_confirm_model, MODEL), lines[2])
        assertEquals(
            "a masked request names the mask it uploads",
            context.getString(R.string.editor_cloud_confirm_mask, 640, 480),
            lines[4]
        )
        assertEquals(context.getString(R.string.editor_cloud_confirm_requests, 1), lines[5])
        assertEquals(context.getString(R.string.editor_cloud_confirm_cost), lines[6])
        assertEquals(7, lines.size)
    }

    @Test
    fun shouldDescribeTheSplitRequestInTheDocumentedOrder() {
        val lines = ArkSplitDialogs.confirmationMessage(context, splitConfirmation()).lines()

        assertEquals(context.getString(R.string.editor_cloud_confirm_provider, PROVIDER), lines[0])
        assertEquals(context.getString(R.string.editor_cloud_confirm_endpoint, ENDPOINT), lines[1])
        assertEquals(context.getString(R.string.editor_cloud_confirm_model, MODEL), lines[2])
        assertEquals(
            "the split keeps its own upload wording",
            context.getString(R.string.editor_ark_split_confirm_upload, 2048, 1536),
            lines[3]
        )
        assertEquals(
            context.getString(R.string.editor_ark_split_confirm_layers, MAX_NATIVE_LAYERS),
            lines[4]
        )
        assertEquals(context.getString(R.string.editor_ark_split_confirm_mask), lines[5])
        assertEquals(context.getString(R.string.editor_cloud_confirm_requests, 1), lines[6])
        assertEquals(context.getString(R.string.editor_ark_split_confirm_cost), lines[7])
        assertEquals(8, lines.size)
    }

    @Test
    fun shouldShareTheProviderEndpointAndModelLinesBetweenBothSheets() {
        val cloud = CloudDialogs.sendConfirmationMessage(context, cloudConfirmation()).lines()
        val split = ArkSplitDialogs.confirmationMessage(context, splitConfirmation()).lines()

        assertEquals(
            "the header of both sheets must be the same five-line promise",
            cloud.take(3),
            split.take(3)
        )
        assertEquals(
            "the request count line is worded once",
            cloud[cloud.size - 2],
            split[split.size - 2]
        )
    }

    @Test
    fun shouldDropTheBlankProviderAndEndpointAndTheUnknownModelWarning() {
        val lines = CloudDialogs.sendConfirmationMessage(
            context,
            cloudConfirmation(providerName = " ", endpoint = "", capabilityKnown = false)
        ).lines()

        assertEquals(
            context.getString(R.string.editor_cloud_confirm_model_unknown, MODEL),
            lines[0]
        )
        assertFalse(
            "an empty endpoint must not produce a line",
            lines.any { it.startsWith(context.getString(R.string.editor_cloud_confirm_endpoint, "")) }
        )
        assertEquals(
            "model, upload, mask, requests and cost remain",
            5,
            lines.size
        )
    }

    @Test
    fun shouldOmitTheCostNoticeOfBothSheets_whenTheRequestCarriesNone() {
        val cloud = CloudDialogs.sendConfirmationMessage(
            context,
            cloudConfirmation(extraCostNotice = false)
        )
        val split = ArkSplitDialogs.confirmationMessage(
            context,
            splitConfirmation(extraCostNotice = false)
        )

        assertFalse(cloud.contains(context.getString(R.string.editor_cloud_confirm_cost)))
        assertFalse(split.contains(context.getString(R.string.editor_ark_split_confirm_cost)))
        assertTrue(cloud.contains(context.getString(R.string.editor_cloud_confirm_requests, 1)))
        assertTrue(split.contains(context.getString(R.string.editor_cloud_confirm_requests, 1)))
    }

    private fun cloudConfirmation(
        providerName: String = PROVIDER,
        endpoint: String = ENDPOINT,
        capabilityKnown: Boolean = true,
        extraCostNotice: Boolean = true
    ): CloudEditConfirmation = CloudEditConfirmation(
        profileId = "profile-1",
        providerName = providerName,
        endpoint = endpoint,
        modelName = MODEL,
        capabilityKnown = capabilityKnown,
        mode = CloudEditMode.PAINTED_MASK,
        uploadLongEdgePx = 2048,
        uploadShortEdgePx = 1536,
        maskWidthPx = 640,
        maskHeightPx = 480,
        requestCount = 1,
        extraCostNotice = extraCostNotice
    )

    private fun splitConfirmation(
        extraCostNotice: Boolean = true
    ): ArkSplitConfirmation = ArkSplitConfirmation(
        profileName = PROVIDER,
        endpoint = ENDPOINT,
        modelName = MODEL,
        uploadLongEdgePx = 2048,
        uploadShortEdgePx = 1536,
        maxNativeLayers = MAX_NATIVE_LAYERS,
        extraCostNotice = extraCostNotice
    )

    private companion object {
        const val PROVIDER = "Ark"
        const val ENDPOINT = "https://ark.example.test"
        const val MODEL = "doubao-seedream"
        const val MAX_NATIVE_LAYERS = 4
    }
}
