package cn.devcxl.photosync.editor.render

import kotlin.math.roundToInt

import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

import android.opengl.GLES20
import android.opengl.GLSurfaceView

import cn.devcxl.photosync.editor.domain.ColorGradingParams
import cn.devcxl.photosync.editor.domain.EditGraph
import cn.devcxl.photosync.editor.domain.GeometryMath
import cn.devcxl.photosync.editor.domain.LiquifyMesh
import cn.devcxl.photosync.editor.domain.Lut3dSamples
import cn.devcxl.photosync.editor.domain.PassDEffectsParams
import cn.devcxl.photosync.editor.domain.PortraitWarpComposer
import cn.devcxl.photosync.editor.domain.ProceduralSky
import cn.devcxl.photosync.editor.domain.SkyBlendParams
import cn.devcxl.photosync.editor.domain.SkyRelightStats
import cn.devcxl.photosync.editor.domain.SpatialDetailParams
import cn.devcxl.photosync.editor.domain.SubjectOps
import cn.devcxl.photosync.editor.domain.ToneShaderParams

/**
 * GLES 3.0 renderer for the editor preview canvas.
 *
 * Runs the physical four-pass preview pipeline owned by [PreviewPassPipeline]:
 * 1. **Pass A** ([GeometryCaGlProgram]) renders the upright source through `H^-1`, `uWarpTex` and
 *    aspect-corrected lateral CA resampling.
 * 2. **Pass B** ([ExposureGlProgram]) applies `BaseLook`, Bradford WB, Pass B1 tone and Pass B2
 *    display color grading.
 * 3. **Pass C** ([SpatialDetailRenderer]) runs the 1024px Pre-pass, guided NR, dark-channel
 *    dehaze, Clarity/Texture and Y sharpening (short-circuited to 0 FBO draw calls when neutral).
 * 4. **Pass D** ([EffectsOutputStage]) composites the subject cut-out, then applies tetrahedral 3D
 *    LUT, post-crop grain, vignette and `1/255` triangular dithering.
 */
internal class EditorGlRenderer : GLSurfaceView.Renderer {

    private val pipeline = PreviewPassPipeline()
    private val stateLock = Any()

    @Volatile
    private var viewportWidth: Int = 1

    @Volatile
    private var viewportHeight: Int = 1

    /**
     * Canvas rectangle in pixels matching the hosting GLSurfaceView.
     *
     * The surface receives the final size in [onSurfaceChanged]; [updateCanvasRect] publishes the
     * workspace rectangle (including its parent/window origin and zero width while hidden) so the
     * viewport is never derived from full-window metrics or a hardcoded origin.
     */
    @Volatile
    var canvasRect: CanvasRect = CanvasRect(0f, 0f, 1f, 1f)
        private set

    @Volatile
    private var prepassRevision: Int = 0

    @Volatile
    private var lastPrepassInputSignature: Int = 0

    @Volatile private var imageWidth: Int = 1
    @Volatile private var imageHeight: Int = 1
    @Volatile private var linearInput: Boolean = false
    @Volatile private var autoBrightGain: Float = 1.0f
    @Volatile private var stagedSource: EditorSource? = null

    @Volatile private var liquifyMesh: LiquifyMesh? = null

    @Volatile private var portraitFaceWarp: FloatArray? = null

    @Volatile private var portraitBodyWarp: FloatArray? = null

    @Volatile
    var preferEs3: Boolean = true

    @Volatile
    var compareOriginal: Boolean = false

    @Volatile
    var frameState: RenderFrameState = RenderFrameState()

    @Volatile
    private var skyStats: SkyRelightStats = SkyRelightStats.NEUTRAL

    @Volatile
    var canvasTransform: CanvasViewportTransform = CanvasViewportTransform()

    /** FBO draw calls Pass C issued in the most recent frame; `0` when short-circuited. */
    @Volatile
    var lastPassCDrawCalls: Int = 0
        private set

    /** True when the current graph activates Pass C outside a fast proxy drag. */
    @Volatile
    var isPassCActive: Boolean = false
        private set

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        pipeline.init(preferEs3)
        applySourceMetadata(stagedSource)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportWidth = width.coerceAtLeast(1)
        viewportHeight = height.coerceAtLeast(1)
        val origin = canvasRect
        canvasRect = CanvasRect(
            x = origin.x,
            y = origin.y,
            width = viewportWidth.toFloat(),
            height = viewportHeight.toFloat()
        )
        // The GLSurfaceView itself is laid out on the canvas rectangle, so the GL viewport is the
        // surface-local origin; the canvas rectangle's window offset is applied by the view tree.
        GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
    }

    /**
     * Publishes the workspace canvas rectangle in pixels.
     *
     * A non-empty rectangle also updates the renderer's viewport size so the letterbox math and
     * draw requests match the new canvas before the single resize redraw. An empty rectangle
     * (single-window drawer state) keeps the viewport untouched and disables coordinate operations
     * through [canvasRect]'s empty state.
     */
    fun updateCanvasRect(rect: CanvasRect) {
        synchronized(stateLock) {
            if (rect.isEmpty) {
                canvasRect = CanvasRect(
                    x = rect.x,
                    y = rect.y,
                    width = 0f,
                    height = rect.height.takeIf { it.isFinite() && it > 0f } ?: 0f
                )
            } else {
                canvasRect = rect
                viewportWidth = rect.width.roundToInt().coerceAtLeast(1)
                viewportHeight = rect.height.roundToInt().coerceAtLeast(1)
            }
        }
    }

    override fun onDrawFrame(gl: GL10?) {
        if (pipeline.uploadPending(preferEs3)) {
            synchronized(stateLock) {
                frameState = frameState.copy(warpActive = false)
            }
        }
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        val state = frameState
        val compareTexture = if (compareOriginal) pipeline.compareActiveTexture(state.useFastProxy) else 0
        val useCompare = compareTexture != 0
        val activeTexture = if (useCompare) compareTexture else pipeline.activeTexture(state.useFastProxy)
        if (activeTexture == 0) {
            lastPassCDrawCalls = 0
            return
        }
        val (srcW, srcH) = if (useCompare) {
            pipeline.compareActiveDimensions(state.useFastProxy)
        } else {
            pipeline.activeDimensions(state.useFastProxy)
        }
        pipeline.drawFrame(
            PreviewFrameRequest(
                sourceTextureId = activeTexture,
                sourceWidth = srcW,
                sourceHeight = srcH,
                fullResolutionShortEdge = minOf(imageWidth, imageHeight),
                sourceAspect = sourceAspect(),
                isLinearInput = linearInput,
                autoBrightGain = autoBrightGain,
                viewportWidth = viewportWidth,
                viewportHeight = viewportHeight,
                canvas = canvasTransform,
                state = state,
                compareOriginal = compareOriginal,
                graphRevision = prepassRevision,
                subjectTextureId = pipeline.subjectTextureId,
                subjectWeightTextureId = pipeline.subjectWeightTextureId,
                subjectWarpTextureId = pipeline.warpTextureId,
                subjectWarpScale = pipeline.warpDecodeScale,
                subjectWarpOffset = pipeline.warpDecodeOffset,
                cloudLayerTextureId = pipeline.cloudLayerTextureId,
                cloudMaskTextureId = pipeline.cloudMaskTextureId
            )
        )
        lastPassCDrawCalls = pipeline.lastPassCDrawCalls
    }

    /** Stages [source] for upload on the GL thread and adopts its dimensions and gain metadata. */
    fun setSource(source: EditorSource) {
        stagedSource = source
        pipeline.setSource(source)
        applySourceMetadata(source)
        pipeline.invalidatePrepass()
        prepassRevision++
    }

    /** Clears staged source references when the hosting activity is destroyed. */
    fun releaseSource() {
        stagedSource = null
        pipeline.releaseSource()
    }

    /**
     * Stages the untouched decode that press-and-hold comparison must show.
     *
     * `null` restores the old behaviour, where "before" is the same source the canvas samples (that
     * is exact while no repair patch exists).
     */
    fun setCompareSource(source: EditorSource?) {
        if (source == null) pipeline.clearCompareSource() else pipeline.setCompareSource(source)
    }

    /** Stages the liquify displacement grid for the next frame. */
    fun setLiquifyMesh(mesh: LiquifyMesh?) {
        synchronized(stateLock) {
            liquifyMesh = mesh
            publishWarpLocked()
        }
    }

    /**
     * Stages the portrait face MLS and body warp meshes.
     *
     * The renderer is the single composition point: `uWarpTex` receives
     * `Δuv_face + Δuv_body + Δuv_liquify`, so Pass A still performs exactly one texture fetch.
     */
    fun setPortraitWarp(faceWarp: FloatArray?, bodyWarp: FloatArray?) {
        synchronized(stateLock) {
            portraitFaceWarp = faceWarp
            portraitBodyWarp = bodyWarp
            publishWarpLocked()
        }
    }

    /** Stages the portrait `skinMask` that gates Pass C Stage 0 and the sharpening suppression. */
    fun setSkinMask(mask: FloatArray?) {
        pipeline.stageSkinMask(mask)
    }

    /** Stages the source-space subject composite for the next Pass D draw. */
    fun setSubjectComposite(composite: SubjectComposite?) {
        pipeline.stageSubjectComposite(composite)
        pipeline.invalidatePrepass()
        prepassRevision++
    }

    /**
     * Stages the decoded Post-Pass A cloud layer, or `null` to unbind it.
     *
     * The caller decodes and digest-verifies the layer off the GL thread
     * ([CloudLayerBlender.prepare]); this only hands the pixels to the GL upload.
     */
    fun setCloudLayer(pixels: CloudLayerPixels?) {
        pipeline.stageCloudLayer(pixels)
        prepassRevision++
    }

    /**
     * Stages the decoded P3 sky layer, or `null` to render the original sky.
     *
     * The caller verifies the mask digest, decodes the replacement image and computes the Pre-pass
     * OKLab delta off the GL thread; this only publishes the mask/asset pixels and the shared stats.
     */
    fun setSkyLayer(layer: SkyLayerPixels?) {
        synchronized(stateLock) {
            skyStats = layer?.stats ?: SkyRelightStats.NEUTRAL
            // The graph state may already be published while the layer was still decoding; the
            // uniform snapshot must pick up the Pre-pass delta or the relight would stay neutral.
            frameState = frameState.copy(skyStats = skyStats)
        }
        pipeline.stageSkyLayer(layer)
        prepassRevision++
    }

    private fun publishWarpLocked() {
        val composed = PortraitWarpComposer.compose(portraitFaceWarp, portraitBodyWarp, liquifyMesh)
        frameState = frameState.copy(warpActive = pipeline.stageWarpField(composed))
        pipeline.invalidatePrepass()
        prepassRevision++
    }

    /** Stages the imported 3D LUT samples for the next frame, or `null` to unbind it. */
    fun setLut3d(samples: Lut3dSamples?) = pipeline.stageLut(samples)

    /** Width/height ratio of the upright source texture, used when geometry is neutral. */
    fun sourceAspect(): Float = imageWidth.toFloat() / imageHeight.toFloat()

    /** Atomically compiles and publishes all render parameters for [graph]. */
    fun applyState(graph: EditGraph, useFastProxy: Boolean) {
        val aspect = sourceAspect()
        val geometry = graph.geometry
        val aberration = graph.effects.ca
        synchronized(stateLock) {
            val warpActive = pipeline.isWarpActive
            val geometryActive = graph.requiresPassAGeometry(hasWarp = warpActive)
            val outputAspect = if (geometryActive) GeometryMath.outputAspect(geometry, aspect) else aspect
            val inverseMatrix = if (geometryActive) {
                GeometryMath.buildPassAInverseMatrix(geometry, aspect).toColumnMajorFloatArray()
            } else {
                RenderFrameState.IDENTITY_MATRIX
            }
            val spatialParams = SpatialDetailParams.from(graph)
            pipeline.stageCurve(graph.color.curve)
            val subjectPlan = SubjectRenderContract.plan(
                graph = graph,
                hasMask = pipeline.isSubjectCompositeAvailable
            )
            frameState = RenderFrameState(
                toneParams = ToneShaderParams.from(graph),
                colorParams = ColorGradingParams.from(graph),
                spatialParams = spatialParams,
                effectsParams = PassDEffectsParams.from(graph, outputAspect),
                baseLook = graph.baseLook,
                useFastProxy = useFastProxy,
                geometryActive = geometryActive,
                geometryInverseMatrix = inverseMatrix,
                lateralCaRedK = GeometryMath.lateralCaKFromSlider(aberration.redCyan),
                lateralCaBlueK = GeometryMath.lateralCaKFromSlider(aberration.blueYellow),
                outputAspectRatio = outputAspect,
                warpActive = warpActive,
                subjectMode = subjectPlan?.shaderMode ?: SUBJECT_MODE_OFF,
                subjectColorRgb = subjectPlan?.solidColorRgb
                    ?: (SubjectOps.DEFAULT_BG_COLOR_ARGB and RGB_MASK),
                subjectUvMatrix = if (geometryActive) inverseMatrix else RenderFrameState.IDENTITY_MATRIX,
                subjectWarpActive = pipeline.isSubjectCompositeAvailable && warpActive,
                subjectOps = graph.subject,
                cloudLayerOpacity = EditorRenderStateMath.cloudLayerOpacity(graph),
                skyOps = graph.sky,
                skyStats = skyStats,
                skyBlend = SkyBlendParams.from(graph),
                skyProcedural = ProceduralSky.of(graph)
            )
            isPassCActive = !useFastProxy && !spatialParams.isZeroDrawCallShortCircuit
            val prepassSig = EditorRenderStateMath.prepassSignature(
                graph,
                warpActive,
                portraitFaceWarp,
                portraitBodyWarp
            )
            if (prepassSig != lastPrepassInputSignature) {
                lastPrepassInputSignature = prepassSig
                pipeline.invalidatePrepass()
                prepassRevision++
            }
        }
    }

    private fun applySourceMetadata(source: EditorSource?) {
        if (source == null) return
        imageWidth = source.width.coerceAtLeast(1)
        imageHeight = source.height.coerceAtLeast(1)
        linearInput = source.isLinear
        autoBrightGain = (source as? EditorSource.LinearRawSource)?.autoBrightGain ?: 1.0f
    }

    private companion object {
        const val SUBJECT_MODE_OFF = 0
        const val RGB_MASK = 0x00FFFFFF
    }
}
