package com.hinnka.mycamera.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import com.hinnka.mycamera.livephoto.LivePhotoRecorder
import com.hinnka.mycamera.model.SafeImage

/** A complete shutter request. The receiver owns and must close every frame. */
data class CapturedPhoto(
    val id: Long,
    val state: CameraState,
    val frames: List<CapturedPhotoFrame>,
    /** The frame to merge onto when the shot was taken from the viewfinder stream: the one at the press. */
    val referenceTimestampNs: Long? = null,
    /** How many of [frames] came from the viewfinder stream before the press. */
    val zslFramesBeforePress: Int = 0,
    val rawZslAnchorTimestampNs: Long? = null,
    /** Claimed by the capture callback before it returns. */
    val livePhotoCapture: LivePhotoRecorder.Capture? = null,
)

data class CapturedPhotoFrame(
    val image: SafeImage,
    val captureInfo: CaptureInfo,
    val characteristics: CameraCharacteristics?,
    val captureResult: CaptureResult?,
    val frameMetadata: CapturedFrameMetadata?,
    /** Gyro motion during this frame's exposure; also kept for YUV frames, which have no [frameMetadata]. */
    val gyroWindow: GyroExposureWindow? = frameMetadata?.gyroWindow,
)
