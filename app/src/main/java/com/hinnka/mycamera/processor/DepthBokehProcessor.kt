package com.hinnka.mycamera.processor

import com.hinnka.mycamera.ml.SubjectMask

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.hinnka.mycamera.gallery.GalleryManager
import com.hinnka.mycamera.ml.DepthModel
import com.hinnka.mycamera.ml.DepthModelManager
import com.hinnka.mycamera.ml.RelativeDepthMap
import com.hinnka.mycamera.ml.RelativeDepthMapFile
import com.hinnka.mycamera.ml.SharedDepthEstimator
import com.hinnka.mycamera.ml.SharedPortraitMatteEstimator
import com.hinnka.mycamera.utils.PLog
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext

/**
 * Handles the post-processing of the Depth Map for high-quality optical bokeh.
 * This class coordinates the GPU compute pipeline for edge refinement (Guided Filter)
 * and realistic bokeh convolution.
 */
/** What a blur render is doing, for the editor's status line. */
enum class BokehStage { Subject, Depth, Render }

/** A photo's own Quick or Depth blur choice, kept in its custom properties; none follows the camera's setting. */
object PortraitBlurMetadata {
    const val QUICK_KEY = "lilac.portrait.quickBlur"

    fun quickBlur(metadata: com.hinnka.mycamera.gallery.MediaMetadata?): Boolean? =
        metadata?.customProperties?.get(QUICK_KEY)?.toBooleanStrictOrNull()

    /** The photo's own depth of field, −10 (shallow) to 10 (deep); none (0) is the automatic one. */
    const val DEPTH_OF_FIELD_KEY = "lilac.portrait.depthOfField"

    fun depthOfField(metadata: com.hinnka.mycamera.gallery.MediaMetadata?): Int? =
        metadata?.customProperties?.get(DEPTH_OF_FIELD_KEY)?.toIntOrNull()?.coerceIn(-10, 10)

    /** How much a depth of field widens the automatic in-focus range: ¼ at −10, 1 at 0, 3 at 10. */
    fun focalWidthScale(depthOfField: Int?): Float {
        val d = (depthOfField ?: 0).coerceIn(-10, 10) / 10f
        return if (d <= 0f) Math.pow(0.25, -d.toDouble()).toFloat() else Math.pow(3.0, d.toDouble()).toFloat()
    }
}

class DepthBokehProcessor(
    context: Context,
    /** True when the user chose the quick blur, which never uses the depth model. */
    private val quickBlurRequested: suspend () -> Boolean = { false },
) {
    companion object {
        private const val TAG = "DepthBokehProcessor"

        /** The subject cut-out for a preview: the portrait matte, else the depth's subject; null without either. */
        suspend fun previewSubjectMask(context: Context, image: Bitmap, depth: RelativeDepthMap?): SubjectMask? {
            val prior = depth?.let { DepthBokehSubject.detectWithPrior(it).coarsePrior }
            return SharedPortraitMatteEstimator.estimateMask(context, image, prior)?.base ?: prior
        }
    }

    private val appContext = context.applicationContext
    private val processor = OglBokehProcessor()
    private val mutex = Mutex()

    /**
     * Applies optical-grade computational bokeh to the high-res image.
     *
     * @param originalImage The high resolution RGB image (e.g. 12MP).
     * @param focusX The horizontal focus coordinate, normalized to the image.
     * @param focusY The vertical focus coordinate, normalized to the image. Focus is selected
     * from the detected portrait or the depth map when either coordinate is missing.
     * @param aperture The simulated f-number. Lower values increase blur.
     * @param bokehStyle The optical point-spread profile used for defocused highlights.
     * @param depthModel The depth model selected for this photo.
     * @param quickBlur The photo's own Quick (true) or Depth (false) choice; null follows the camera's setting.
     * @param onStage Called as the render moves on to finding the subject, estimating depth and rendering.
     * @param onMaps Called with the subject cut-out and, for Depth, the depth map, once both are known; they
     *        describe the original image and let a caller show a cheap preview while the GPU renders.
     * @param onRenderStart Called right before the GPU render; until then the call can still be cancelled.
     * @return The rendered bitmap, or the input if bokeh is disabled or unavailable.
     */
    suspend fun applyHighQualityBokeh(
        context: Context,
        photoId: String?,
        originalImage: Bitmap,
        focusX: Float?,
        focusY: Float?,
        aperture: Float,
        bokehStyle: BokehStyle = BokehStyle.DEFAULT,
        depthModel: DepthModel = DepthModel.DEPTH_ANYTHING_V3,
        quickBlur: Boolean? = null,
        focalWidthScale: Float = 1f,
        onStage: (BokehStage) -> Unit = {},
        onMaps: (SubjectMask, RelativeDepthMap?) -> Unit = { _, _ -> },
        onRenderStart: () -> Unit = {},
        /** For a smaller copy of the photo: the photo's own long edge (see OglBokehProcessor.applyBokeh). */
        photoLongEdge: Int? = null,
        /** Asked between the render's bands: true stops it, and the photo comes back unblurred. */
        isCancelled: () -> Boolean = { false },
    ): Bitmap = mutex.withLock {
        if (!aperture.isFinite() || aperture > 16.0f || aperture <= 0f) {
            return originalImage
        }

        val startedAt = SystemClock.elapsedRealtime()
        var depthMap: RelativeDepthMap? = null
        val quickRequested = quickBlur ?: quickBlurRequested()
        val floatDepthFile = photoId?.takeIf { !quickRequested }?.let {
            GalleryManager.getFloatDepthFile(context, it, depthModel).takeIf { file -> file.parentFile?.isDirectory == true }
        }
        if (floatDepthFile != null && floatDepthFile.exists()) {
            depthMap = try {
                RelativeDepthMapFile.read(floatDepthFile, depthModel.modelId)
            } catch (error: Exception) {
                // Another depth model's or format's cache: replace it with this model's depth.
                PLog.w(TAG, "Discarding depth cache: ${error.message}")
                floatDepthFile.delete()
                null
            }
        }

        val depthFromCache = depthMap != null
        // Without an installed depth model the blur is a quick one, evenly strong behind the subject.
        val quick = quickRequested || (depthMap == null && !DepthModelManager.isInstalled(appContext, depthModel))
        if (!quick && depthMap == null) {
            onStage(BokehStage.Depth)
            depthMap = SharedDepthEstimator.estimateDepth(appContext, originalImage, depthModel)

            if (depthMap != null && floatDepthFile != null) {
                try {
                    RelativeDepthMapFile.write(floatDepthFile, depthMap, depthModel.modelId)
                } catch (error: Exception) {
                    PLog.w(TAG, "Unable to write floating-point depth cache", error)
                }
            }
        }
        if (!quick && depthMap == null) return@withLock originalImage

        val depthReadyAt = SystemClock.elapsedRealtime()
        onStage(BokehStage.Subject)
        val depthDetection = depthMap?.let { DepthBokehSubject.detectWithPrior(it) }
        val matte = SharedPortraitMatteEstimator.estimateMask(appContext, originalImage, depthDetection?.coarsePrior)
        // The quick blur has no depth: the cut-out itself is the stand-in, subject near and everything else far.
        // It is not cached, so an installed depth model can replace it.
        val baseDepth = depthMap ?: matte?.base?.let { RelativeDepthMap(it.width, it.height, it.values.copyOf()) }
        if (baseDepth == null) {
            PLog.w(TAG, "Quick blur found no subject; bokeh was not applied")
            return@withLock originalImage
        }
        val detection = depthDetection ?: DepthBokehSubject.detectWithPrior(baseDepth)
        onMaps(matte?.base ?: detection.coarsePrior, if (quick) null else depthMap)
        val portrait = matte?.let {
            val fallbackDisparity = (detection.range.minDisparity + detection.range.maxDisparity) * 0.5f
            PortraitBokehDepth.fromMatte(baseDepth, it, fallbackDisparity)
        }
        currentCoroutineContext().ensureActive()
        onStage(BokehStage.Render)
        onRenderStart()
        val renderStartedAt = SystemClock.elapsedRealtime()
        val result = processor.applyBokeh(
            originalImage,
            baseDepth,
            focusX,
            focusY,
            aperture,
            bokehStyle,
            automaticSubject = detection.focusRange,
            portrait = portrait,
            focalWidthScale = focalWidthScale,
            photoLongEdge = photoLongEdge,
            isCancelled = isCancelled,
        )
        val finishedAt = SystemClock.elapsedRealtime()
        PLog.d(TAG, "Lens blur pipeline: model=$depthModel quick=$quick depthCache=$depthFromCache " +
            "depth=${depthReadyAt - startedAt}ms subjectAndMatte=${renderStartedAt - depthReadyAt}ms " +
            "renderAndRelease=${finishedAt - renderStartedAt}ms total=${finishedAt - startedAt}ms")
        result ?: originalImage
    }

    fun close() = Unit
}
