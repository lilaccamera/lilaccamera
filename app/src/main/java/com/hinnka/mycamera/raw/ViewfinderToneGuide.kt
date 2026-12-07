package com.hinnka.mycamera.raw

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.Matrix
import com.hinnka.mycamera.utils.PLog
import kotlin.math.pow

/**
 * Gives a RAW render the viewfinder frame's large-scale brightness: the render keeps its own
 * detail, noise and colour, but its local tone mapping no longer lifts dark regions (corners,
 * deep shadows) beyond what the scene looked like. Where the viewfinder clips, the render is
 * never brightened, so highlights it recovered stay.
 */
object ViewfinderToneGuide {
    private const val TAG = "ViewfinderToneGuide"
    private const val GRID_X = 24
    private const val MIN_CORRELATION = 0.8
    private const val MIN_GAIN = 1f / 16f
    private const val MAX_GAIN = 2f
    private const val CLIP_LUMA = 0.95f
    private const val SAMPLE_STEP = 4

    /** Applies the guide to [render] in place; false (render unchanged) when the frames do not match. */
    fun apply(render: Bitmap, viewfinder: Bitmap): Boolean {
        val start = System.currentTimeMillis()
        val f16 = render.config == Bitmap.Config.RGBA_F16
        if (!render.isMutable || !(f16 || render.config == Bitmap.Config.ARGB_8888)) {
            PLog.w(TAG, "Skipped: render bitmap is ${render.config}, mutable=${render.isMutable}")
            return false
        }
        val w = render.width
        val h = render.height
        val gx = GRID_X
        val gy = maxOf(1, (GRID_X * h + w / 2) / w)

        // Render cell luma, sampled, in display units; kept per sample for the masked means below.
        val sw = (w + SAMPLE_STEP - 1) / SAMPLE_STEP
        val sh = (h + SAMPLE_STEP - 1) / SAMPLE_STEP
        val renderSamples = FloatArray(sw * sh)
        val row = IntArray(w)
        for (sy in 0 until sh) {
            render.getPixels(row, 0, w, 0, sy * SAMPLE_STEP, w, 1)
            for (sx in 0 until sw) renderSamples[sy * sw + sx] = luma(row[sx * SAMPLE_STEP])
        }
        val renderGrid = gridMean(renderSamples, sw, sh, gx, gy, null)

        // The viewfinder in the render's orientation: the candidate whose layout matches best.
        var best: FloatArray? = null
        var bestW = 0
        var bestH = 0
        var bestCorrelation = -1.0
        for (candidate in orientations(viewfinder, w > h)) {
            val vw = candidate.width
            val vh = candidate.height
            val pixels = IntArray(vw * vh)
            candidate.getPixels(pixels, 0, vw, 0, 0, vw, vh)
            if (candidate !== viewfinder) candidate.recycle()
            val vl = FloatArray(vw * vh) { luma(pixels[it]) }
            val correlation = correlation(renderGrid, gridMean(vl, vw, vh, gx, gy, null))
            if (correlation > bestCorrelation) {
                bestCorrelation = correlation
                best = vl
                bestW = vw
                bestH = vh
            }
        }
        val vf = best
        if (vf == null || bestCorrelation < MIN_CORRELATION) {
            PLog.w(TAG, "Skipped: viewfinder does not match the render (correlation=$bestCorrelation)")
            return false
        }

        // Linear cell means over pixels the viewfinder did not clip, for both frames.
        val vfUnclipped = FloatArray(vf.size) { if (vf[it] < CLIP_LUMA) 1f else 0f }
        val maskAtSample = FloatArray(sw * sh) { i ->
            vfUnclipped[vfIndex(i % sw * SAMPLE_STEP, i / sw * SAMPLE_STEP, w, h, bestW, bestH)]
        }
        val linearRender = FloatArray(renderSamples.size) { lin(renderSamples[it]) }
        val linearVf = FloatArray(vf.size) { lin(vf[it]) }
        val cellMask = gridMean(maskAtSample, sw, sh, gx, gy, null)
        val vfMean = blur(gridMean(linearVf, bestW, bestH, gx, gy, vfUnclipped), gx, gy)
        val renderMean = blur(gridMean(linearRender, sw, sh, gx, gy, maskAtSample), gx, gy)
        val vfMaskBlur = blur(gridMean(vfUnclipped, bestW, bestH, gx, gy, null), gx, gy)
        val renderMaskBlur = blur(cellMask.copyOf(), gx, gy)
        val gain = FloatArray(gx * gy) { i ->
            val target = vfMean[i] / maxOf(vfMaskBlur[i], 1e-3f)
            val current = renderMean[i] / maxOf(renderMaskBlur[i], 1e-3f)
            val g = (target / maxOf(current, 1e-5f)).coerceIn(MIN_GAIN, MAX_GAIN)
            // Mostly clipped cells keep the render.
            1f + (g - 1f) * (cellMask[i] * 2f).coerceIn(0f, 1f)
        }
        // Where the viewfinder nears its clip, never brighten.
        val vfSoft = blurFull(vf.copyOf(), bestW, bestH, 3)

        // A half-float render may hold linear values; an encoded one (8-bit, or half-float sRGB) is
        // close to a 2.2 power, where scaling linear light by g scales the code by g^(1/2.2).
        val linearF16 = f16 && (
            render.colorSpace == ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB) ||
                render.colorSpace == ColorSpace.get(ColorSpace.Named.LINEAR_SRGB)
            )
        val power = if (linearF16) 1f else 1f / 2.2f
        val cellFactor = FloatArray(gain.size) { gain[it].pow(power) }
        if (!scaleNative(render, cellFactor, gx, gy, vfSoft, bestW, bestH)) {
            PLog.w(TAG, "Skipped: native scale failed for ${render.config}")
            return false
        }
        PLog.i(
            TAG,
            "Applied: config=${render.config} colorSpace=${render.colorSpace?.name} correlation=${"%.3f".format(bestCorrelation)} grid=${gx}x$gy " +
                "gain=${"%.2f".format(gain.min())}..${"%.2f".format(gain.max())} " +
                "took=${System.currentTimeMillis() - start}ms",
        )
        return true
    }

    /** Scales [bitmap] (RGBA_F16 or ARGB_8888) in place; cpp/viewfinder_tone_guide_jni.cpp. */
    private external fun scaleNative(
        bitmap: Bitmap,
        cellFactors: FloatArray,
        gx: Int,
        gy: Int,
        viewfinderLuma: FloatArray,
        vw: Int,
        vh: Int,
    ): Boolean

    init {
        System.loadLibrary("my-native-lib")
    }

    private fun luma(c: Int): Float =
        (0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)) / 255f

    private fun lin(v: Float): Float = v.coerceAtLeast(0f).pow(2.2f)

    private fun vfIndex(x: Int, y: Int, w: Int, h: Int, vw: Int, vh: Int): Int =
        minOf(y * vh / h, vh - 1) * vw + minOf(x * vw / w, vw - 1)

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

    /** Mean of [values] (an [vw] x [vh] image) per cell of a [gx] x [gy] grid, weighted by [weights]. */
    private fun gridMean(values: FloatArray, vw: Int, vh: Int, gx: Int, gy: Int, weights: FloatArray?): FloatArray {
        val sum = FloatArray(gx * gy)
        val count = IntArray(gx * gy)
        for (y in 0 until vh) {
            val cy = minOf(y * gy / vh, gy - 1)
            for (x in 0 until vw) {
                val i = y * vw + x
                val cell = cy * gx + minOf(x * gx / vw, gx - 1)
                val wgt = weights?.get(i) ?: 1f
                sum[cell] += values[i] * wgt
                count[cell]++
            }
        }
        // Weighted cells still divide by the cell size: the caller divides by the weights' own mean.
        return FloatArray(gx * gy) { sum[it] / maxOf(count[it], 1) }
    }

    private fun blur(a: FloatArray, gx: Int, gy: Int): FloatArray = blurFull(a, gx, gy, 2)

    /** [passes] separable [1 2 1] / 4 passes with edge clamping, in place. */
    private fun blurFull(a: FloatArray, w: Int, h: Int, passes: Int): FloatArray {
        val tmp = FloatArray(a.size)
        repeat(passes) {
            for (y in 0 until h) for (x in 0 until w) {
                val l = a[y * w + maxOf(x - 1, 0)]
                val r = a[y * w + minOf(x + 1, w - 1)]
                tmp[y * w + x] = 0.25f * l + 0.5f * a[y * w + x] + 0.25f * r
            }
            for (y in 0 until h) for (x in 0 until w) {
                val u = tmp[maxOf(y - 1, 0) * w + x]
                val d = tmp[minOf(y + 1, h - 1) * w + x]
                a[y * w + x] = 0.25f * u + 0.5f * tmp[y * w + x] + 0.25f * d
            }
        }
        return a
    }

    private fun correlation(a: FloatArray, b: FloatArray): Double {
        val ma = a.average()
        val mb = b.average()
        var ab = 0.0
        var aa = 0.0
        var bb = 0.0
        for (i in a.indices) {
            val da = a[i] - ma
            val db = b[i] - mb
            ab += da * db
            aa += da * da
            bb += db * db
        }
        return if (aa > 0 && bb > 0) ab / kotlin.math.sqrt(aa * bb) else -1.0
    }
}
