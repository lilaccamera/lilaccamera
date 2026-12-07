package com.hinnka.mycamera.preview

import android.graphics.Bitmap

data class EyeFocusPreviewFrame(
    val bitmap: Bitmap,
    val sampleStartedAtNanos: Long,
    val captureDurationNanos: Long,
    val viewportAspectRatio: Float,
)

data class EyeFocusProcessingTiming(
    val captureDurationNanos: Long,
    val processingDurationNanos: Long,
    val endToEndDurationNanos: Long,
)

/** Face-region soft mask derived from one validated face-detection bounding box. */
data class PortraitMaskSnapshot(
    val width: Int,
    val height: Int,
    val confidence: FloatArray,
    val sampleElapsedRealtimeNanos: Long,
    val cameraId: String? = null,
    val sensorOrientationDegrees: Int = 0,
    val isFrontFacing: Boolean = false,
    /** Clockwise rotation applied to the original preview bitmap used for RAW matching. */
    val previewToCaptureRotationDegrees: Int = 0,
) {
    init {
        require(width > 0 && height > 0)
        require(confidence.size == width * height)
        require(confidence.all { it.isFinite() && it in 0f..1f })
        require(sampleElapsedRealtimeNanos > 0L)
        require(Math.floorMod(previewToCaptureRotationDegrees, 90) == 0)
    }
}

/**
 * A detected face as a box in the viewfinder, normalized to its width and height (origin top left).
 * [downX], [downY] is the unit direction from the eyes toward the chin, in viewfinder pixels.
 */
data class PortraitFace(
    val centerX: Float,
    val centerY: Float,
    val width: Float,
    val height: Float,
    val downX: Float = 0f,
    val downY: Float = 1f,
)
