package cn.devcxl.photosync.editor.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

import cn.devcxl.photosync.editor.R
import cn.devcxl.photosync.editor.cloud.CloudEditConfirmation
import cn.devcxl.photosync.editor.cloud.CloudEditProvider
import cn.devcxl.photosync.editor.cloud.CloudMaskPngEncoder
import cn.devcxl.photosync.editor.cloud.CloudModelTarget
import cn.devcxl.photosync.editor.cloud.CloudProviderKind
import cn.devcxl.photosync.editor.cloud.CloudProviderProfile
import cn.devcxl.photosync.editor.cloud.CloudProviderSource
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.CropRect
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.GeometryOps
import cn.devcxl.photosync.editor.domain.LayerRole
import cn.devcxl.photosync.editor.vision.SubjectMask

/**
 * Seam under test: [CloudEditCommandFactory] — the subject-role provider mask.
 *
 * The uploaded mask must be sampled through the same Pass A inverse as the frame, and the role
 * polarity must be respected: for the subject role the subject region becomes editable (alpha 0)
 * and the background stays preserved (alpha 255).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CloudEditCommandFactoryTest {

    @Test
    fun shouldBuildASubjectPaintedMaskInOutputSpace_whenTheSubjectRoleIsCropped() {
        val host = FakeHost(
            source = solidBitmap(64, 48),
            subject = SubjectMask(
                width = 64,
                height = 48,
                alpha = FloatArray(64 * 48) { index -> if (index % 64 < 32) 1.0f else 0.0f }
            )
        )
        val factory = CloudEditCommandFactory(
            host = host,
            graphProvider = { EditGraph() },
            providers = FakeProviders
        )

        // Identity framing: the subject's left half is editable, the right half is preserved.
        val identity = checkNotNull(
            factory.build(
                mode = cn.devcxl.photosync.editor.cloud.CloudEditMode.PAINTED_MASK,
                prompt = "retouch the subject",
                featherPx = 0.0f,
                subjectMaskAsPainted = true,
                geometryOverride = GeometryOps()
            )
        )
        val identityEditable = CloudMaskPngEncoder.createEditableMaskBitmap(
            checkNotNull(identity.paintedMask),
            64,
            48
        )
        assertEquals(0, Color.alpha(identityEditable.getPixel(4, 24)))
        assertEquals(255, Color.alpha(identityEditable.getPixel(60, 24)))

        // Crop to the right half: the output frame is background only, so nothing is editable.
        val cropped = checkNotNull(
            factory.build(
                mode = cn.devcxl.photosync.editor.cloud.CloudEditMode.PAINTED_MASK,
                prompt = "retouch the subject",
                featherPx = 0.0f,
                subjectMaskAsPainted = true,
                geometryOverride = GeometryOps(crop = CropRect(0.5f, 0f, 1f, 1f))
            )
        )
        val croppedEditable = CloudMaskPngEncoder.createEditableMaskBitmap(
            checkNotNull(cropped.paintedMask),
            64,
            48
        )
        assertEquals(255, Color.alpha(croppedEditable.getPixel(4, 24)))
        assertEquals(255, Color.alpha(croppedEditable.getPixel(60, 24)))
    }

    @Test
    fun shouldNotBuildACommand_whenTheFixedMaskBelongsToAnotherAspect() {
        // A portrait 48x64 mask against a 4:3 upright source: the pre-rotation frame, not this one.
        val host = FakeHost(
            source = solidBitmap(64, 48),
            subject = SubjectMask(
                width = 48,
                height = 64,
                alpha = FloatArray(48 * 64) { 1.0f }
            ),
            sourceAspect = 64.0f / 48.0f
        )
        val factory = CloudEditCommandFactory(
            host = host,
            graphProvider = { EditGraph() },
            providers = FakeProviders
        )

        val command = factory.build(
            mode = cn.devcxl.photosync.editor.cloud.CloudEditMode.PAINTED_MASK,
            prompt = "retouch the subject",
            featherPx = 0.0f,
            subjectMaskAsPainted = true,
            geometryOverride = GeometryOps()
        )

        assertNull("a mask for another framing must never become a command", command)
        assertTrue(
            "the user must be told why nothing was sent",
            host.toasts.contains(R.string.editor_cloud_mask_source_mismatch)
        )
    }

    @Test
    fun shouldBuildACommand_whenTheMaskAspectOnlyDriftsByItsDownscaleRounding() {
        // A 512-long-edge mask of a 5000x3000 source rounds its height to 307, so the mask aspect
        // differs from the upright source aspect by less than the rounding bound.
        val host = FakeHost(
            source = solidBitmap(64, 48),
            subject = SubjectMask(
                width = 512,
                height = 307,
                alpha = FloatArray(512 * 307) { 1.0f }
            ),
            sourceAspect = 5000.0f / 3000.0f
        )
        val factory = CloudEditCommandFactory(
            host = host,
            graphProvider = { EditGraph() },
            providers = FakeProviders
        )

        val command = factory.build(
            mode = cn.devcxl.photosync.editor.cloud.CloudEditMode.PAINTED_MASK,
            prompt = "retouch the subject",
            featherPx = 0.0f,
            subjectMaskAsPainted = true,
            geometryOverride = GeometryOps()
        )

        assertNotNull("downscale rounding must not be treated as a mismatch", command)
        assertEquals(
            "the verified upright aspect must travel with the command",
            5000.0f / 3000.0f,
            checkNotNull(command).sourceAspect ?: 0.0f,
            1e-6f
        )
    }

    private fun solidBitmap(width: Int, height: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLUE)
        }

    private class FakeHost(
        private val source: Bitmap,
        private val subject: SubjectMask,
        /** Upright pre-crop aspect; matches the source frame unless a test overrides it. */
        private val sourceAspect: Float? = source.width.toFloat() / source.height
    ) : EditorCloudHost {

        val toasts = mutableListOf<Int>()

        override fun currentPostPassABitmap(): Bitmap = source

        override fun paintedMaskBitmap(): Bitmap? = null

        override fun subjectMask(): SubjectMask = subject

        override fun sourceFrameAspect(): Float? = sourceAspect

        override fun showProgress(labelRes: Int, initialPercent: Int) = Unit

        override fun updateProgress(labelRes: Int, percent: Int) = Unit

        override fun hideProgress() = Unit

        override fun showToast(messageRes: Int) {
            toasts += messageRes
        }

        override fun showConsentDialog(onAccepted: () -> Unit) = Unit

        override fun showCloudSendConfirmation(
            confirmation: CloudEditConfirmation,
            onConfirm: () -> Unit
        ) = Unit

        override fun showCloudModelPicker(
            options: List<CloudModelPickerOption>,
            current: CloudModelTarget?,
            onPick: (CloudModelTarget) -> Unit
        ) = Unit

        override fun showGeometryConflictDialog(
            roles: List<LayerRole>,
            onRemoveLayer: () -> Unit,
            onCancel: () -> Unit
        ) = Unit

        override fun showBackgroundCandidateDecision(
            onAcceptBackground: () -> Unit,
            onPreviewRelight: () -> Unit,
            onDiscard: () -> Unit
        ) = Unit

        override fun showRelightConfirmation(
            confirmation: CloudEditConfirmation,
            onConfirm: () -> Unit,
            onDecline: () -> Unit
        ) = Unit

        override fun showRelightPreviewDecision(onAccept: () -> Unit, onReject: () -> Unit) = Unit

        override fun onCloudCandidatePreviewChanged(graph: EditGraph?) = Unit

        override fun onGraphCommitted(graph: EditGraph) = Unit

        override fun onCloudLayerPreviewChanged(layer: CloudEditLayerRef?) = Unit
    }

    private object FakeProviders : CloudProviderSource {

        override fun isCloudEnabled(): Boolean = true

        override fun activeProfile(): CloudProviderProfile = CloudProviderProfile(
            profileId = "openai",
            displayName = "OpenAI",
            kind = CloudProviderKind.OPENAI_COMPATIBLE,
            baseUrl = "https://example.test"
        )

        override fun createProvider(): Result<CloudEditProvider> =
            Result.failure(IllegalStateException("The factory must not create providers"))
    }
}
