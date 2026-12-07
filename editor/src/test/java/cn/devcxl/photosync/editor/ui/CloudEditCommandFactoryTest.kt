package cn.devcxl.photosync.editor.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

import cn.devcxl.photosync.editor.cloud.CloudEditProvider
import cn.devcxl.photosync.editor.cloud.CloudMaskPngEncoder
import cn.devcxl.photosync.editor.cloud.CloudProviderKind
import cn.devcxl.photosync.editor.cloud.CloudProviderProfile
import cn.devcxl.photosync.editor.cloud.CloudProviderSource
import cn.devcxl.photosync.editor.domain.CloudEditLayerRef
import cn.devcxl.photosync.editor.domain.CropRect
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.GeometryOps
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

    private fun solidBitmap(width: Int, height: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLUE)
        }

    private class FakeHost(
        private val source: Bitmap,
        private val subject: SubjectMask
    ) : EditorCloudHost {

        override fun currentPostPassABitmap(): Bitmap = source

        override fun paintedMaskBitmap(): Bitmap? = null

        override fun subjectMask(): SubjectMask = subject

        override fun showProgress(labelRes: Int, initialPercent: Int) = Unit

        override fun updateProgress(labelRes: Int, percent: Int) = Unit

        override fun hideProgress() = Unit

        override fun showToast(messageRes: Int) = Unit

        override fun showConsentDialog(onAccepted: () -> Unit) = Unit

        override fun showGeometryConflictDialog(onRemoveLayer: () -> Unit, onCancel: () -> Unit) = Unit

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
