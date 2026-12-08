package com.hinnka.mycamera.raw

import kotlin.math.pow
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.Matrix
import com.hinnka.mycamera.utils.PLog

/**
 * Gives a RAW render the viewfinder frame's large-scale brightness: the render keeps its own
 * detail, noise and colour, but its local tone mapping no longer lifts dark regions (corners,
 * deep shadows) beyond what the scene looked like. Where the viewfinder clips, the render is
 * never brightened, so highlights it recovered stay.
 */
object ViewfinderToneGuide {
    private const val TAG = "ViewfinderToneGuide"
    private const val GRID_X = 24

    /**
     * The HDR ratio as the guide's strength: at 1 (HDR off) the render takes the viewfinder's brightness fully, above
     * it keeps more of its own shadow lift and highlight compression (8: half way, 20: a fifth of the guide), smoothly
     * in between. cpp/viewfinder_tone_guide_jni.cpp inverts this.
     */
    fun strengthForHdrRatio(ratio: Float?): Float {
        if (ratio == null || !ratio.isFinite()) return 1f
        val r = ratio.coerceIn(1f, 20f)
        return if (r <= 8f) r.pow(-1f / 3f) else 4f / r
    }

    /**
     * Applies the guide to [render] in place, moving it [strength] (0 to 1, in log brightness) of the way to the
     * viewfinder; false (render unchanged) when the frames do not match.
     */
    fun apply(render: Bitmap, viewfinder: Bitmap, strength: Float = 1f): Boolean {
        val start = System.currentTimeMillis()
        val f16 = render.config == Bitmap.Config.RGBA_F16
        if (!render.isMutable || !(f16 || render.config == Bitmap.Config.ARGB_8888)) {
            PLog.w(TAG, "Skipped: render bitmap is ${render.config}, mutable=${render.isMutable}")
            return false
        }
        // A half-float render may hold linear values rather than display codes.
        val linearF16 = f16 && (
            render.colorSpace == ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB) ||
                render.colorSpace == ColorSpace.get(ColorSpace.Named.LINEAR_SRGB)
            )
        val candidates = orientations(viewfinder, render.width > render.height)
        val result = try {
            guideNative(render, candidates.toTypedArray(), GRID_X, linearF16, strength.coerceIn(0f, 1f))
        } finally {
            candidates.forEach { if (it !== viewfinder) it.recycle() }
        }
        if (result == null) {
            PLog.w(TAG, "Skipped: native guide failed for ${render.config}")
            return false
        }
        if (result[0] == 0f) {
            PLog.w(TAG, "Skipped: viewfinder does not match the render (correlation=${result[2]})")
            return false
        }
        PLog.i(
            TAG,
            "Applied: config=${render.config} colorSpace=${render.colorSpace?.name} correlation=${"%.3f".format(result[2])} " +
                "candidate=${result[1].toInt()} strength=${"%.2f".format(strength)} gain=${"%.2f".format(result[3])}..${"%.2f".format(result[4])} black=${"%.3f".format(result[5])} saturation=${"%.2f".format(result[6])} lift=${"%.2f".format(result[7])} " +
                "took=${System.currentTimeMillis() - start}ms",
        )
        return true
    }

    /** {applied, candidate, correlation, gain min, gain max, black point, saturation factor, shadow lift}, or null; cpp/viewfinder_tone_guide_jni.cpp. */
    private external fun guideNative(
        render: Bitmap,
        candidates: Array<Bitmap>,
        gx: Int,
        linear: Boolean,
        strength: Float,
    ): FloatArray?

    init {
        System.loadLibrary("my-native-lib")
    }

    /** The viewfinder rotated and mirrored every way that keeps the render's landscape/portrait. */
    private fun orientations(viewfinder: Bitmap, landscape: Boolean): List<Bitmap> {
        val result = ArrayList<Bitmap>()
        for (degrees in intArrayOf(0, 90, 180, 270)) {
            val swaps = degrees % 180 != 0
            val isLandscape = if (swaps) viewfinder.height > viewfinder.width else viewfinder.width > viewfinder.height
            if (isLandscape != landscape) continue
            for (mirror in booleanArrayOf(false, true)) {
                if (degrees == 0 && !mirror) {
                    result += viewfinder
                    continue
                }
                val matrix = Matrix().apply {
                    if (mirror) postScale(-1f, 1f)
                    postRotate(degrees.toFloat())
                }
                result += Bitmap.createBitmap(viewfinder, 0, 0, viewfinder.width, viewfinder.height, matrix, false)
            }
        }
        return result
    }
}
