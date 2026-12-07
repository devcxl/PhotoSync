package cn.devcxl.photosync.activity

import android.app.Application
import android.widget.LinearLayout
import android.widget.TextView

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.R
import cn.devcxl.photosync.editor.cloud.CloudMaskMode
import cn.devcxl.photosync.editor.cloud.CloudModel
import cn.devcxl.photosync.editor.cloud.CloudModelCapability
import cn.devcxl.photosync.editor.cloud.CloudModelTask
import cn.devcxl.photosync.editor.cloud.CloudProviderKind
import cn.devcxl.photosync.editor.cloud.CloudProviderProfile

/**
 * Seam under test: the cloud settings model section — form ↔ model mapping, capability validation
 * and the rendered per-model capability summary (including the "capability unknown" state).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CloudModelSettingsTest {

    private lateinit var context: Application

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
    }

    @Test
    fun shouldRoundTripEveryCapabilityField_whenTheFormIsSubmitted() {
        val model = CloudModel(
            modelId = "m1",
            displayName = "Fast model",
            modelName = "model-fast",
            capability = CloudModelCapability(
                tasks = setOf(CloudModelTask.WHOLE_IMAGE_EDIT, CloudModelTask.BACKGROUND_REPLACE),
                maskMode = CloudMaskMode.SOFT,
                maxLongEdgePx = 1536,
                maxUploadBytes = 4L * 1024L * 1024L,
                inputFormats = setOf("image/png"),
                outputFormats = setOf("image/png", "image/webp"),
                supportsTransparentOutput = true,
                safetyRequirement = "moderation applies",
                workflowRequirement = "mask node required"
            )
        )

        val reopened = CloudModelForm.toModel(CloudModelForm.valuesOf(model))

        assertEquals(model, reopened)
    }

    @Test
    fun shouldDefaultNewArkModelsToSoftMaskSemantics_whenTheDialogIsEmpty() {
        val ark = CloudModelForm.valuesOf(null, CloudProviderKind.ARK)
        val openAi = CloudModelForm.valuesOf(null, CloudProviderKind.OPENAI_COMPATIBLE)

        assertEquals(
            "Ark has no binary mask, so a new entry must not claim HARD",
            CloudMaskMode.SOFT,
            ark.maskMode
        )
        assertEquals(CloudMaskMode.HARD, openAi.maskMode)
    }

    @Test
    fun shouldRoundTripTheSplitTask_whenTheUserDeclaresLayerDecomposition() {
        val model = CloudModel(
            modelId = "m-split",
            displayName = "Ark split",
            modelName = "ark-split-model",
            capability = CloudModelCapability(
                tasks = setOf(
                    CloudModelTask.LAYER_DECOMPOSITION,
                    CloudModelTask.BACKGROUND_REPLACE
                ),
                maskMode = CloudMaskMode.SOFT
            )
        )

        val reopened = CloudModelForm.toModel(CloudModelForm.valuesOf(model))

        assertTrue(reopened.capability?.supports(CloudModelTask.LAYER_DECOMPOSITION) ?: false)
    }

    @Test
    fun shouldStoreTheDeclaredLayerLimit_whenTheSplitTaskIsChecked() {
        val values = CloudModelForm.valuesOf(null).copy(
            displayName = "Split model",
            modelName = "model-split",
            supportsLayerSplit = true,
            maxLayerImages = "4"
        )

        val model = CloudModelForm.toModel(values)

        assertEquals(4, model.capability?.maxLayerImages)
    }

    @Test
    fun shouldLeaveTheLayerLimitUnset_whenTheFieldIsBlank() {
        val values = CloudModelForm.valuesOf(null).copy(
            displayName = "Split model",
            modelName = "model-split",
            supportsLayerSplit = true,
            maxLayerImages = "   "
        )

        val model = CloudModelForm.toModel(values)

        assertNull(
            "A blank limit means the provider default, not zero layers",
            model.capability?.maxLayerImages
        )
    }

    @Test
    fun shouldRejectTheLayerLimit_whenItIsNotAPositiveWholeNumber() {
        val values = CloudModelForm.valuesOf(null).copy(
            displayName = "Split model",
            modelName = "model-split",
            supportsLayerSplit = true,
            maxLayerImages = "many"
        )

        assertEquals(
            CloudModelFormError.MAX_LAYERS_INVALID,
            CloudModelForm.validate(values, CloudProviderKind.OPENAI_COMPATIBLE)
        )
        assertEquals(
            CloudModelFormError.MAX_LAYERS_INVALID,
            CloudModelForm.validate(
                values.copy(maxLayerImages = "0"),
                CloudProviderKind.OPENAI_COMPATIBLE
            )
        )
    }

    @Test
    fun shouldDropTheLayerLimit_whenTheSplitTaskIsNotChecked() {
        val values = CloudModelForm.valuesOf(null).copy(
            displayName = "Whole-image model",
            modelName = "model-whole",
            supportsWholeImage = true,
            supportsLayerSplit = false,
            maxLayerImages = "4"
        )

        val model = CloudModelForm.toModel(values)

        assertNull(
            "Without the split task no request would ever read the layer cap",
            model.capability?.maxLayerImages
        )
        assertNull(
            "A dropped value must not block the save either",
            CloudModelForm.validate(values, CloudProviderKind.OPENAI_COMPATIBLE)
        )
    }

    @Test
    fun shouldNotDeclareLayerDecomposition_whenANewModelIsCreated() {
        val values = CloudModelForm.valuesOf(null).copy(
            displayName = "New model",
            modelName = "model-new"
        )

        val model = CloudModelForm.toModel(values)

        assertFalse(
            "Layer decomposition is an explicit gate and must never be assumed",
            model.capability?.supports(CloudModelTask.LAYER_DECOMPOSITION) ?: false
        )
    }

    @Test
    fun shouldStoreNoCapability_whenTheUserMarksTheModelAsUnknown() {
        val values = CloudModelForm.valuesOf(null).copy(
            displayName = "New model",
            modelName = "model-new",
            capabilityUnknown = true
        )

        val model = CloudModelForm.toModel(values)

        assertNull("An unknown model must stay undeclared", model.capability)
        assertFalse(model.capabilityKnown)
    }

    @Test
    fun shouldRequireANameAndAModelIdentifier_whenTheFormIsValidated() {
        val blank = CloudModelForm.valuesOf(null)

        assertEquals(
            CloudModelFormError.NAME_REQUIRED,
            CloudModelForm.validate(blank, CloudProviderKind.OPENAI_COMPATIBLE)
        )
        assertEquals(
            CloudModelFormError.MODEL_ID_REQUIRED,
            CloudModelForm.validate(
                blank.copy(displayName = "Named"),
                CloudProviderKind.OPENAI_COMPATIBLE
            )
        )
        assertNull(
            "A workflow-only provider carries no model identifier",
            CloudModelForm.validate(
                blank.copy(displayName = "Named"),
                CloudProviderKind.COMFY_UI
            )
        )
    }

    @Test
    fun shouldRequireAtLeastOneTask_whenTheCapabilityIsDeclared() {
        val values = CloudModelForm.valuesOf(null).copy(
            displayName = "Named",
            modelName = "model-x",
            supportsWholeImage = false,
            supportsPaintedMask = false,
            supportsBackgroundReplace = false
        )

        assertEquals(
            CloudModelFormError.TASKS_REQUIRED,
            CloudModelForm.validate(values, CloudProviderKind.OPENAI_COMPATIBLE)
        )
        assertNull(
            "An unknown capability needs no tasks",
            CloudModelForm.validate(
                values.copy(capabilityUnknown = true),
                CloudProviderKind.OPENAI_COMPATIBLE
            )
        )
    }

    @Test
    fun shouldRejectNonNumericLimits_whenTheyAreFilledIn() {
        val values = CloudModelForm.valuesOf(null).copy(
            displayName = "Named",
            modelName = "model-x",
            supportsWholeImage = true,
            maxLongEdgePx = "2k"
        )

        assertEquals(
            CloudModelFormError.LONG_EDGE_INVALID,
            CloudModelForm.validate(values, CloudProviderKind.OPENAI_COMPATIBLE)
        )
        assertEquals(
            CloudModelFormError.UPLOAD_BYTES_INVALID,
            CloudModelForm.validate(
                values.copy(maxLongEdgePx = "", maxUploadBytes = "4MB"),
                CloudProviderKind.OPENAI_COMPATIBLE
            )
        )
    }

    @Test
    fun shouldRenderOneRowPerModelWithItsOwnCapabilitySummary() {
        val binder = binder()
        val profile = profile()
        val models = listOf(
            knownModel(),
            CloudModel("m-blank", "No declaration", "model-blank", capability = null)
        )

        binder.render(profile, models, activeModelId = "m1", onActivate = {}, onEdit = {}, onDelete = {})

        assertEquals(2, binder.list.childCount)
        val known = rowTexts(binder, 0)
        val unknown = rowTexts(binder, 1)
        assertTrue(
            "The capability must be visible per model",
            known.any { it.contains(context.getString(R.string.cloud_model_task_whole)) }
        )
        assertTrue(known.any { it.contains(context.getString(R.string.cloud_model_mask_hard)) })
        val knownSummary = known.joinToString("\n")
        assertTrue(
            "Input/output shapes and limits must be visible per model",
            knownSummary.contains("image/webp") && knownSummary.contains("4194304")
        )
        assertTrue(
            "The safety requirement must be visible per model",
            knownSummary.contains("moderation applies")
        )
        assertTrue(unknown.any { it.contains(context.getString(R.string.cloud_model_capability_unknown)) })
        val knownBadge = binder.list.getChildAt(0)
            .findViewById<TextView>(R.id.cloudModelActiveBadge)
        val unknownBadge = binder.list.getChildAt(1)
            .findViewById<TextView>(R.id.cloudModelActiveBadge)
        assertEquals(
            "Only the stored default carries the badge",
            android.view.View.VISIBLE,
            knownBadge.visibility
        )
        assertEquals(
            "A non-default model must not show the badge",
            android.view.View.GONE,
            unknownBadge.visibility
        )
    }

    @Test
    fun shouldHideTheEmptyHint_whenModelsAreRendered() {
        val binder = binder()

        binder.render(profile(), listOf(knownModel()), "m1", {}, {}, {})

        assertEquals(LinearLayout.GONE, binder.emptyText.visibility)
    }

    @Test
    fun shouldShowTheEmptyHint_whenNoModelIsAvailable() {
        val binder = binder()

        binder.render(profile(), emptyList(), null, {}, {}, {})

        assertEquals(LinearLayout.VISIBLE, binder.emptyText.visibility)
        assertEquals(0, binder.list.childCount)
    }

    @Test
    fun shouldRefuseToAddModels_whenTheProfileIsStillADraft() {
        val binder = binder()

        binder.render(null, emptyList(), null, {}, {}, {})

        assertFalse(
            "A model needs a saved provider to own its endpoint and credential",
            binder.canAddModels
        )
        assertEquals(LinearLayout.VISIBLE, binder.emptyText.visibility)
    }

    @Test
    fun shouldRouteRowActions_whenTheUserTapsThem() {
        val binder = binder()
        val model = knownModel()
        var activated: String? = null
        var edited: CloudModel? = null
        var deleted: CloudModel? = null

        binder.render(profile(), listOf(model), "m1", { activated = it }, { edited = it }, { deleted = it })
        val row = binder.list.getChildAt(0)
        row.findViewById<TextView>(cn.devcxl.photosync.R.id.cloudModelDefaultButton).performClick()
        row.findViewById<TextView>(cn.devcxl.photosync.R.id.cloudModelEditTarget).performClick()
        row.findViewById<TextView>(cn.devcxl.photosync.R.id.cloudModelDeleteButton).performClick()

        assertEquals(model.modelId, activated)
        assertEquals(model, edited)
        assertEquals(model, deleted)
    }

    private fun binder() = CloudModelSettingsBinder(
        context,
        LinearLayout(context),
        TextView(context)
    )

    private fun rowTexts(binder: CloudModelSettingsBinder, index: Int): List<String> {
        val texts = mutableListOf<String>()
        fun visit(view: android.view.View) {
            if (view is TextView) texts += view.text.toString()
            if (view is android.view.ViewGroup) {
                for (child in 0 until view.childCount) visit(view.getChildAt(child))
            }
        }
        visit(binder.list.getChildAt(index))
        return texts
    }

    private fun knownModel() = CloudModel(
        modelId = "m1",
        displayName = "Fast model",
        modelName = "model-fast",
        capability = CloudModelCapability(
            tasks = setOf(CloudModelTask.WHOLE_IMAGE_EDIT),
            maskMode = CloudMaskMode.HARD,
            maxLongEdgePx = 2048,
            maxUploadBytes = 4_194_304L,
            outputFormats = setOf("image/png", "image/webp"),
            safetyRequirement = "moderation applies"
        )
    )

    private fun profile() = CloudProviderProfile(
        profileId = "openai-default",
        displayName = "OpenAI gateway",
        kind = CloudProviderKind.OPENAI_COMPATIBLE,
        baseUrl = "https://gateway.example.test",
        model = "model-fast"
    )
}
