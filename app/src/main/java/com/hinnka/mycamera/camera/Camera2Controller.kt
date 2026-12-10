package com.hinnka.mycamera.camera

import com.hinnka.mycamera.BuildConfig
import com.hinnka.mycamera.video.VideoInputMode
import com.hinnka.mycamera.video.VideoPipelineSettings
import com.hinnka.mycamera.lut.SharedEisRgbFrameChannel
import android.annotation.SuppressLint
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.ColorSpace
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.HardwareBuffer
import android.hardware.camera2.*
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import com.hinnka.mycamera.data.RawTuningConfiguration
import com.hinnka.mycamera.data.RawTuningOverride
import com.hinnka.mycamera.raw.RawEnginePreviewSource
import com.hinnka.mycamera.raw.RawSceneExposureMath
import com.hinnka.mycamera.raw.RawCameraCalibration
import com.hinnka.mycamera.raw.RawCfaCorrection
import com.hinnka.mycamera.raw.RawColorCalibrationMode
import com.hinnka.mycamera.raw.RawColorCalibrationPolicy
import com.hinnka.mycamera.raw.RawMetadata
import com.hinnka.mycamera.utils.PLog
import com.hinnka.mycamera.utils.RawProcessor
import com.hinnka.mycamera.utils.SystemPropertiesUtil
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.suspendCancellableCoroutine
import com.hinnka.mycamera.livephoto.LivePhotoRecorder
import com.hinnka.mycamera.lut.LutConfig
import com.hinnka.mycamera.lut.VideoColorEffectLayer
import com.hinnka.mycamera.model.SafeImage
import com.hinnka.mycamera.model.ColorRecipeParams
import com.hinnka.mycamera.processor.MgcRawMaxMode
import com.hinnka.mycamera.stabilization.ExternalLensStabilizationConfig
import com.hinnka.mycamera.stabilization.RealtimeStabilizationCoordinator
import com.hinnka.mycamera.stabilization.StabilizationImageReader
import com.hinnka.mycamera.stabilization.normalizeStabilizationLookahead
import com.hinnka.mycamera.stabilization.normalizeStabilizationStrength
import com.hinnka.mycamera.utils.DeviceUtil
import com.hinnka.mycamera.utils.OrientationObserver
import com.hinnka.mycamera.slowmotion.SlowMotionRecorder
import com.hinnka.mycamera.slowmotion.BurstPhase
import com.hinnka.mycamera.slowmotion.SlowMotionSpec
import com.hinnka.mycamera.slowmotion.SonyBridgeClient
import com.hinnka.mycamera.slowmotion.SonyVideoMode
import io.github.lilaccamera.sonybridge.IFrameSink
import com.hinnka.mycamera.video.CaptureMode
import com.hinnka.mycamera.video.VideoAspectRatio
import com.hinnka.mycamera.video.VIDEO_AUDIO_INPUT_AUTO
import com.hinnka.mycamera.video.VideoBitratePreset
import com.hinnka.mycamera.video.VideoCapabilitiesResolver
import com.hinnka.mycamera.video.VideoFpsPreset
import com.hinnka.mycamera.video.VideoFrameSnapshot
import com.hinnka.mycamera.video.VideoEncoderColorRequest
import com.hinnka.mycamera.video.VideoLogProfile
import com.hinnka.mycamera.video.VideoLogLutMode
import com.hinnka.mycamera.video.VideoRecorder
import com.hinnka.mycamera.video.StabiliseNotice
import com.hinnka.mycamera.video.VideoConfig
import com.hinnka.mycamera.video.VideoRecordingPath
import com.hinnka.mycamera.video.VideoResolutionPreset
import com.hinnka.mycamera.video.VideoRecordingState
import com.hinnka.mycamera.video.VideoStabilizationMode
import com.hinnka.mycamera.video.resolveSurfaceTextureVideoOrientationDegrees
import java.util.ArrayDeque
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

sealed interface EnhancedStabilizationFallback {
    data class Video(val mode: VideoStabilizationMode) : EnhancedStabilizationFallback
    data object PhotoPreview : EnhancedStabilizationFallback
}

/**
 * Camera2 相机控制器
 *
 * 使用原生 Camera2 API 直接控制相机，支持：
 * - 绑定隐藏的物理摄像头（通过探测发现的 Camera ID）
 * - 手动曝光控制（ISO、快门速度）
 * - 变焦控制
 */
class Camera2Controller(private val context: Context) {

    companion object {
        private const val COMPANION_JPEG_SHOTS_KEPT = 8
        private const val SLOW_MOTION_DEFAULT_FRAMES = 177
        // Exposure the scene would need at 1/960 s, as an ISO: above this the burst comes out dark and noisy.
        private const val SLOW_MOTION_DARK_ISO = 1600
        private const val TAG = "Camera2Controller"

        // 自定义错误代码
        const val ERROR_CAMERA_DISCONNECTED = 1000
        const val ERROR_CAMERA_OPEN_FAILED = 1001
        const val ERROR_CAMERA_CHARACTERISTICS_UNAVAILABLE = 1002
        const val ERROR_CAMERA_SESSION_CONFIG_FAILED = 1003

        private const val CAPTURE_READER_MAX_IMAGES = 50
        // lilac (XZ1 Compact) raw19 shim: a failed RAW capture breaks RAW for every app until the camera is reopened.
        private val IS_LILAC = DeviceQuirks.isLilac
        private const val ULTRA_HIGH_RESOLUTION_PREVIEW_MAX_IMAGES = 6
        private const val CAPTURE_IMAGE_DELIVERY_TIMEOUT_MS = 10_000L
        private const val ZSL_STREAM_IMAGE_TIMEOUT_MS = 500L
        private const val ZSL_STREAM_TIMESTAMPS_KEPT = 32
        // Stream images waiting for their result; they hold reader buffers beside the ring.
        private const val ZSL_PENDING_STREAM_IMAGES_MAX = 4
        private const val ZSL_LOG_INTERVAL_MS = 1_000L
        private const val ZSL_PRESS_WINDOW_NS = 1_500_000_000L
        private const val ZSL_EXPOSURE_TOLERANCE = 0.05
        private const val ZSL_AFTER_FRAMES_TIMEOUT_MS = 1_000L
        private const val ZSL_AFTER_FRAME_TIMEOUT_MS = 300L
        private const val ZSL_AFTER_REJECTIONS_MAX = 3
        // How long after the press a frame shot while focus moves is still left out; AF can hunt for seconds in dim light.
        private const val ZSL_LENS_SETTLE_WAIT_NS = 500_000_000L

        @Volatile
        private var current: java.lang.ref.WeakReference<Camera2Controller>? = null

        /** Memory pressure from the application: empties the frame ring of the live controller. */
        fun onTrimMemory(level: Int) {
            current?.get()?.trimZslRing(level)
        }
        private const val BURST_CAPTURE_BATCH_SIZE = 8

        // 拍照状态机常量
        private const val PRECAPTURE_TIMEOUT_MS = 3_000L
        private const val PRECAPTURE_MAX_WAIT_FRAMES = 60L
        private const val MULTI_FRAME_TORCH_WARMUP_TIMEOUT_MS = 2_000L
        private const val EIS_PLUS_INPUT_WATCHDOG_MS = 2_000L
        private const val OPTICAL_FRAME_HISTORY = 128
        private const val OPPO_SUPER_STABILIZATION_REAR_SESSION_MODE = 0x8028
        private const val OPPO_SUPER_STABILIZATION_FRONT_SESSION_MODE = 0x802B

        // 场景变化检测阈值
        private const val SCENE_CHANGE_EXPOSURE_RATIO = 1.5   // 曝光乘积变化判定为场景变化
        private const val SCENE_CHANGE_FOCUS_DISTANCE_DELTA = 0.2f // 焦距跳变阈值（diopters），对焦锁定后逐帧跟踪
        private const val FOCUS_LOCK_SETTLE_FRAMES = 5        // 对焦锁定后等待镜头稳定的帧数
        private const val SCENE_CHANGE_CONFIRM_FRAMES = 3     // 连续 N 帧检测到变化才确认
        private const val EYE_TARGET_RECENT_MS = 1_500L
        private const val MAX_SUBJECT_FACES = 5
        private const val SUBJECT_LOG_MS = 200L
        // The driver drops faces for a few frames at a time; a frame stays this long before it goes.
        private const val FACE_SHOW_MS = 400L
        private const val MAIN_FACE_HOLD_MS = 1_000L
        private const val FACE_MATCH_MIN_DISTANCE = 0.08f
        // Another face this much larger for this long becomes the main face, unless the user chose the main face.
        private const val RIVAL_AREA_RATIO = 1.5f
        private const val RIVAL_HOLD_MS = 2_000L
        // A half-press with no face in sight waits this long for the app's detector before locking on the centre.
        private const val HALF_PRESS_FACE_WAIT_MS = 400L
        private const val FACE_RESELECT_AFTER_MS = 500L
        private const val FACE_RESELECT_EVERY_MS = 1_000L
        // Face metering stays on this long after the last face, so a blink of the detector does not flip exposure.
        private const val FACE_AE_HOLD_MS = 1_000L
        private const val TRACK_FAINT_MS = 500L
        private const val TRACK_STOP_MS = 3_000L
        private const val TRACK_BOX_FOLLOW = 0.6f
        private const val TRACK_GROWTH_LIMIT = 4f
        // A tap on no real object: in its first moments the driver's box wanders off or is lost. Results in the first
        // TRACK_SETTLE_MS may still carry the previous object's box.
        private const val TRACK_SETTLE_MS = 300L
        private const val TRACK_CHECK_MS = 1_500L
        private const val TRACK_DRIFT_LIMIT = 0.10f
        private const val TRACK_FACE_TAKEOVER_MS = 200L
        private const val TAP_CHECK_WAIT_MS = 150L
        private const val FACE_FRAME_SCALE = 1.2f
        private const val FACE_FRAME_CHIN_SHIFT = 0.05f
        // Subject AF: the region follows the subject without restarting the driver's AF on every frame.
        private const val SUBJECT_AF_MIN_INTERVAL_MS = 150L
        private const val SUBJECT_AF_MOVE_FRACTION = 0.03f
        private const val SUBJECT_AF_RESIZE_FRACTION = 0.10f
        // A one-shot AF scan when the subject came nearer or went away, or continuous AF has not settled on it.
        private const val AF_KICK_RESIZE_FRACTION = 0.25f
        private const val AF_KICK_UNFOCUSED_MS = 1_500L
        private const val AF_KICK_EVERY_MS = 1_500L
        // At 10 fps a full search takes up to 25 frames after a 6-frame wait; 2 s cut searches short.
        private const val AF_KICK_TIMEOUT_MS = 4_000L
        // Too dark to find focus: after this many misses in a row the lens stops sweeping until the subject changes.
        private const val AF_KICK_MISS_LIMIT = 2
        // In dim light a small AF region holds too little detail for the driver's search; it grows to this share.
        private const val DIM_AF_ISO = 1600
        private const val DIM_AF_REGION_FRACTION = 0.20f
        // A late answer can still turn the new track into a face; after this it is ignored.
        private const val TAP_CHECK_GIVE_UP_MS = 1_000L
        private const val TAP_FACE_MARGIN = 0.15f
        // Half the tap mark (42 dp), the area that clears a selection when tapped again.
        private const val TAP_MARK_HALF_DP = 21f
        private const val EYE_METERING_MOVE_THRESHOLD = 0.035f
        private const val AF_REGION_WIDTH_FRACTION = 0.10f
        private const val AF_REGION_HEIGHT_FRACTION = 0.10f
        private const val SPOT_AE_REGION_FRACTION = 0.06f
        private const val CENTER_WEIGHTED_AE_REGION_FRACTION = 0.40f
        private const val HIGHLIGHT_AE_REGION_FRACTION = 0.16f
        private const val DEFAULT_HYPERFOCAL_FOCAL_LENGTH_MM = 4.0f
        private const val DEFAULT_HYPERFOCAL_APERTURE = 1.8f
        private const val HYPERFOCAL_COC_DIAGONAL_DIVISOR = 1500.0
        private const val NO_IMAGE_READER_FORMAT = -1
        private const val RAW_PREVIEW_RESULT_HISTORY = 32
        private const val RAW_PREVIEW_FAILURE_HISTORY = 128
        private const val MAX_PENDING_RAW_PREVIEW_IMAGES = 2
        private const val RAW_ZSL_FALLBACK_FRAME_DURATION_NS = 1_000_000_000L / 30
        private const val RAW_ZSL_MAX_HISTORY_NS = 1_000_000_000L
        private const val RAW_PREVIEW_FIRST_IMAGE_TIMEOUT_MS = 3_000L
        private const val RAW_PREVIEW_FIRST_RENDER_TIMEOUT_MS = 15_000L
        private const val RAW_PREVIEW_STALL_TIMEOUT_MS = 3_000L
        private const val RAW_PREVIEW_WATCHDOG_INTERVAL_MS = 500L
        private const val RAW_PREVIEW_FALLBACK_RETRY_MS = 250L
        private const val RAW_CAPTURE_OUTPUT_RETRY_MS = 250L
        private val FORCED_VENDOR_SESSION_PARAMETER_KEYS = setOf(
            VendorCaptureKey.VIVO_FORCE_SENSOR_MODE
        )
    }

    private data class PhysicalOutputFailureKey(
        val openCameraId: String,
        val physicalCameraId: String,
        val captureMode: CaptureMode,
        val readerFormat: Int
    )

    private data class CameraOpenRequest(
        /** Null opens the camera before the preview surface exists; [openCamera] attaches it later. */
        val surfaceTexture: SurfaceTexture?,
        val preserveVideoRecording: Boolean,
    )

    /** A photo session configured with a deferred preview output, waiting for the preview surface. */
    private class DeferredPreview(
        val output: OutputConfiguration,
        val buildRequest: (Surface) -> CaptureRequest.Builder,
        val openGeneration: Long,
        val sessionGeneration: Long,
        val yuvEnginePreviewLensId: String?,
    ) {
        var session: CameraCaptureSession? = null
    }

    private enum class CameraDeviceLifecycle {
        CLOSED,
        OPENING,
        OPEN,
        CLOSING,
    }

    private data class HyperfocalFocusResult(
        val cameraId: String,
        val focalLengthMm: Float,
        val aperture: Float,
        val circleOfConfusionMm: Float,
        val distanceMeters: Float,
        val focusDistanceDiopters: Float
    )

    private data class AutoWhiteBalanceReference(
        val kelvin: Int,
        val correction: ManualWhiteBalanceMatrix,
    )

    private data class InitialSessionParametersResult(
        val applied: Boolean,
        val usedVendorParameters: Boolean
    )

    private enum class StillFlashPhase {
        APPLYING_SESSION,
        WAITING_AF_CONVERGENCE,
        WAITING_AE_AF,
    }

    private data class StillFlashRequestTag(
        val generation: Long,
        val phase: StillFlashPhase,
        val isTrigger: Boolean,
    )

    private data class StillFlashPrecapture(
        val generation: Long,
        val afMode: Int,
        val triggerAf: Boolean,
        var phase: StillFlashPhase = StillFlashPhase.APPLYING_SESSION,
        var triggerFrameNumber: Long? = null,
        var triggerSequenceId: Int? = null,
        var repeatingSequenceId: Int? = null,
        var firstResultFrameNumber: Long? = null,
        var lastResult: TotalCaptureResult? = null,
        var aeReady: Boolean = false,
        var afReady: Boolean = false,
    )

    private data class MultiFrameTorchWarmupRequestTag(
        val generation: Long,
        val isAePrecaptureTrigger: Boolean = false,
    )

    private val cameraManager: CameraManager by lazy {
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    }

    private val cameraDiscovery = CameraDiscovery(context)

    // --- 拍照状态机相关 ---

    // 缓存拍照所需的设备和 Reader，供状态机回调使用
    private var pendingCaptureDevice: CameraDevice? = null
    private var pendingCaptureReader: ImageReader? = null
    private var pendingCaptureBaseExposureResult: CaptureResult? = null
    private var precaptureGeneration = 0L
    private var stillFlashPrecapture: StillFlashPrecapture? = null
    private var stillFlashCaptureState: CameraState? = null
    // Keep the capture-owned AF mode until the still request finishes and AF is cancelled.
    private var stillFlashAfMode: Int? = null
    private var stillFlashFocusDistance: Float? = null
    private var precaptureTimeoutRunnable: Runnable? = null
    private var multiFrameTorchWarmupGeneration = 0L
    private var activeMultiFrameTorchWarmupGeneration = 0L
    private var multiFrameTorchWarmupTimeoutRunnable: Runnable? = null
    private var lastMultiFrameTorchWarmupResult: TotalCaptureResult? = null
    private var pendingMultiFrameTorchWarmupAction: ((TotalCaptureResult?) -> Unit)? = null
    private var multiFrameTorchWarmupNeedsAePrecapture = false
    private var multiFrameTorchWarmupPrecaptureSubmitted = false
    private var multiFrameTorchWarmupTriggerResultSeen = false
    private var isMultiFrameTorchCaptureActive = false
    private var isContinuousBurstTorchActive = false
    private var previewModifiedForCapture = false
    @Volatile
    private var isCaptureFocusFrozen = false
    // ---------------------

    private var cameraDevice: CameraDevice? = null
    private var cameraDeviceLifecycle = CameraDeviceLifecycle.CLOSED
    private var pendingCameraOpenRequest: CameraOpenRequest? = null
    @Volatile
    private var releaseCloseLatch: java.util.concurrent.CountDownLatch? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var previewRawMeteringRequest: RawMeteringRequest? = null

    private data class PreviewEyeMeteringRequest(
        val builder: CaptureRequest.Builder,
        val scalerCrop: Rect?,
        val zoomRatio: Float?,
        val viewPoint: Pair<Float, Float>,
        val viewAspectRatio: Float,
        val mapping: PreviewMeteringMapping,
    )

    private var previewEyeMeteringRequest: PreviewEyeMeteringRequest? = null
    private var previewSessionGeneration: Long = 0L
    // Camera-thread state: only this configured input and its request epoch may feed EIS.
    private var activeStabilizationInput: StabilizationImageReader? = null
    private var stabilizationInputFirstTimestampNs: Long = 0L
    private val previewUpdateScheduled = AtomicBoolean(false)
    private var pendingVendorSessionParameterRestart = false
    private var oppoSuperStabilizationEnabled = false

    private var previewSurface: Surface? = null
    private var previewSurfaceTexture: SurfaceTexture? = null
    /** YUV input for standard photo and video sessions that require it. */
    private var previewYuvReader: StabilizationImageReader? = null
    private var videoPreviewSurfaceSize: Size? = null
    val previewYuvChannel = PreviewYuvFrameChannel()
    // Camera opened before the preview surface existed: its generation, the settings it was
    // configured with, and the preview buffer size the surface must get when it attaches.
    private var surfacelessOpenGeneration = -1L
    private var surfacelessOpenSettings: List<Any?>? = null
    private var previewBufferSize = Size(0, 0)
    private var deferredPreview: DeferredPreview? = null
    private var deferredPreviewUnsupported = false
    private var imageReader: ImageReader? = null
    // lilac raw19 shim: serves full-res RAW only when the same request also targets a full-size JPEG; the JPEG is discarded
    private var rawCompanionJpegReader: ImageReader? = null
    // lilac front camera, low-light YUV stills: the same slot holds a small discarded JPEG (see frontStillJpegReader)
    var frontStillJpegActive = false
        private set
    private var frontStillJpegStallNs = 0L
    // Measured burst frame spacing by still format and size: the first frame of the next burst has no measurement
    // yet, and exposure times underestimate a camera that waits between frames.
    private val measuredFrameSpacingNs = mutableMapOf<Triple<Int, Int, Int>, Long>()
    private val ambientLightReader = AmbientLightReader(context)
    val previewRawChannel = PreviewRawFrameChannel()
    private var rawPreviewReader: ImageReader? = null
    private var rawPreviewLensId: String? = null
    @Volatile
    private var rawPreviewLevelOverrides: Map<String, RawPreviewLevelOverrides> = emptyMap()
    @Volatile
    private var requestedRawPreviewStream = if (IS_LILAC) RawPreviewStream.YUV else RawPreviewStream.deviceDefault
    private var sessionRawPreviewStream = requestedRawPreviewStream
    private val applyRawPreviewStream = Runnable { reconfigureRawPreviewStreamIfNeeded() }
    @Volatile
    private var rawPreviewLensShadingCorrectionEnabled = true
    private var ultraHighResolutionPreviewReader: ImageReader? = null
    private var ultraHighResolutionCompanionReader: ImageReader? = null
    private data class UltraHighResolutionAttempt(
        val cameraId: String,
        val profile: UltraHighResolutionProfile,
        val variant: UltraHighResolutionVariant,
    )
    private var ultraHighResolutionAttempt: UltraHighResolutionAttempt? = null
    private val failedUltraHighResolutionVariants = mutableMapOf<String, MutableSet<UltraHighResolutionVariant>>()
    private val acquiredUltraHighResolutionStills = AtomicInteger()
    private var rawPreviewBlackBorderCrop: RawBlackBorderCrop? = null

    // These maps and both callbacks run on the camera handler. A shared RAW
    // reader can receive either a viewfinder frame or a shutter frame.
    private data class RawPreviewResult(
        val result: CaptureResult,
        val totalResult: TotalCaptureResult,
        val characteristics: CameraCharacteristics,
        val cameraId: String,
        val cfaPatternOverride: Int?,
        val levelOverrides: RawPreviewLevelOverrides?,
        val timestamps: List<Long>,
        val exposureCompensationEv: Float,
    )

    private enum class RawPreviewFailure {
        RESULT,
        BUFFER,
    }

    private val rawPreviewStartedTimestamps = LinkedHashMap<Long, Long>()
    private val pendingRawPreviewResults = LinkedHashMap<Long, RawPreviewResult>()
    private val pendingRawPreviewImages = TreeMap<Long, SafeImage>()
    private val pendingRawPreviewFailures = LinkedHashMap<Long, RawPreviewFailure>()
    private var lastPublishedRawPreviewTimestampNs = 0L
    private var lastPublishedRawPreviewFrameNumber = -1L
    private var lastPublishedRawPreviewAtMs = -1L
    private var rawPreviewWatchdog: Runnable? = null
    private var pendingRawPreviewFallback: Runnable? = null
    private val rawZslCache = RawZslFrameCache()
    private var rawZslRepeatingRequest: CaptureRequest? = null
    private var rawZslCameraId: String? = null
    private var rawZslExpiryScheduled = false
    private val rawZslExpiry = Runnable {
        rawZslExpiryScheduled = false
        rawZslCache.expire(SystemClock.elapsedRealtimeNanos())
        scheduleRawZslExpiry()
    }

    private fun noteRawPreviewStarted(frameNumber: Long, timestamp: Long) {
        rawPreviewStartedTimestamps[frameNumber] = timestamp
        while (rawPreviewStartedTimestamps.size > RAW_PREVIEW_RESULT_HISTORY) {
            rawPreviewStartedTimestamps.remove(rawPreviewStartedTimestamps.keys.first())
        }
        pendingImages.remove(timestamp)?.let(::bufferRawPreviewImage)
    }

    private fun matchRawPreviewResult(result: TotalCaptureResult) {
        val startedTimestamp = rawPreviewStartedTimestamps.remove(result.frameNumber)
        val activePhysicalId = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
        val physicalId = activeOutputPhysicalCameraId ?: activePhysicalId
        val physicalResult = physicalId?.let { result.physicalCameraResults[it] }
        val frameResult = physicalResult ?: result

        val timestamps = listOfNotNull(
            frameResult.get(CaptureResult.SENSOR_TIMESTAMP),
            result.get(CaptureResult.SENSOR_TIMESTAMP),
            startedTimestamp,
        ).filter { it > 0L }.distinct()
        if (timestamps.isEmpty()) return
        val cameraId = physicalId ?: getActiveOpenCameraId()
        if (result.request === rawZslRepeatingRequest && rawZslCameraId != cameraId) {
            clearRawZslFrames()
            rawZslCameraId = cameraId
        }
        val characteristics = physicalId?.let { getCameraCharacteristicsOrNull(it, "RAW preview") }
            ?: getActiveOpenCameraCharacteristics() ?: return
        val state = _state.value
        if (!supportsRawPreviewCfa(characteristics, state)) {
            for (timestamp in timestamps) {
                pendingRawPreviewImages.remove(timestamp)?.close()
                pendingImages.remove(timestamp)?.close()
            }
            fallbackFromRawPreview("unsupported CFA on camera $cameraId") {
                !supportsRawPreviewCfa(characteristics, _state.value)
            }
            return
        }
        val aeMode = frameResult.get(CaptureResult.CONTROL_AE_MODE) ?: result.request.get(CaptureRequest.CONTROL_AE_MODE)
        val compensationSteps = if (aeMode != null && aeMode != CaptureRequest.CONTROL_AE_MODE_OFF) {
            result.request.get(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION)
                ?: result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION) ?: 0
        } else null
        val frame = RawPreviewResult(
            result = frameResult,
            totalResult = result,
            characteristics = characteristics,
            cameraId = cameraId,
            cfaPatternOverride = rawPreviewCfaOverride(state),
            levelOverrides = rawPreviewLensId?.let { rawPreviewLevelOverrides[it] },
            timestamps = timestamps,
            exposureCompensationEv = (compensationSteps ?: 0) * state.getExposureCompensationStep(),
        )
        for (candidate in timestamps) {
            val image = pendingRawPreviewImages.remove(candidate) ?: pendingImages.remove(candidate) ?: continue
            publishRawPreviewImage(image, frame)
            return
        }
        for (candidate in timestamps) pendingRawPreviewResults[candidate] = frame
        while (pendingRawPreviewResults.size > RAW_PREVIEW_RESULT_HISTORY) {
            pendingRawPreviewResults.remove(pendingRawPreviewResults.keys.first())
        }
    }

    private fun processSharedRawImage(reader: ImageReader, image: SafeImage) {
        val timestamp = image.timestamp
        if (timestamp in photoCaptureByTimestamp || timestamp in discardedCaptureTimestamps) {
            processOrBufferImageForCaptureResult(image)
            return
        }
        val hasStillCapture = photoCaptures.values.any { it.reader === reader && it.submitted && !it.delivered }
        if (reader !== rawPreviewReader || captureSession == null) {
            if (hasStillCapture) processOrBufferImageForCaptureResult(image) else image.close()
            return
        }
        val frame = pendingRawPreviewResults[timestamp]
        if (frame != null) {
            for (candidate in frame.timestamps) pendingRawPreviewResults.remove(candidate, frame)
            publishRawPreviewImage(image, frame)
        } else if (timestamp in rawPreviewStartedTimestamps.values || !hasStillCapture) {
            bufferRawPreviewImage(image)
        } else {
            // Keep unclassified buffers on the still path while a shutter sequence
            // is outstanding. Its started/completed callback reserves the timestamp.
            processOrBufferImageForCaptureResult(image)
        }
    }

    private fun bufferRawPreviewImage(image: SafeImage) {
        val timestamp = image.timestamp
        if (timestamp <= lastPublishedRawPreviewTimestampNs || !canRetainRawPreviewImage()) {
            image.close()
            return
        }
        pendingRawPreviewImages.put(timestamp, image)?.close()
        while (pendingRawPreviewImages.size > MAX_PENDING_RAW_PREVIEW_IMAGES) {
            pendingRawPreviewImages.pollFirstEntry()?.value?.close()
        }
    }

    private fun canRetainRawPreviewImage(): Boolean =
        openImagesCount.get() + reservedImageCount() <= imageReaderMaxImages

    private fun publishRawPreviewImage(image: SafeImage, frame: RawPreviewResult) {
        val timestamp = image.timestamp
        if (timestamp <= lastPublishedRawPreviewTimestampNs || !canRetainRawPreviewImage()) {
            image.close()
            return
        }
        try {
            image.validateBufferLayout()
        } catch (error: IllegalStateException) {
            image.close()
            fallbackFromRawPreview("invalid RAW buffer: ${error.message}")
            return
        }
        lastPublishedRawPreviewTimestampNs = timestamp
        lastPublishedRawPreviewFrameNumber = frame.totalResult.frameNumber
        lastPublishedRawPreviewAtMs = SystemClock.uptimeMillis()
        val olderImages = pendingRawPreviewImages.headMap(timestamp, true).values.iterator()
        while (olderImages.hasNext()) {
            val staleImage = olderImages.next()
            olderImages.remove()
            staleImage.close()
        }
        cacheRawZslFrame(image, frame)
        previewRawChannel.publish(
            PreviewRawFrame(
                image = image,
                result = frame.result,
                characteristics = frame.characteristics,
                timestampNs = timestamp,
                sessionGeneration = previewSessionGeneration,
                cameraId = frame.cameraId,
                cfaPatternOverride = frame.cfaPatternOverride,
                levelOverrides = frame.levelOverrides,
                rawBlackBorderCrop = rawPreviewBlackBorderCrop,
                exposureCompensationEv = frame.exposureCompensationEv,
                lensShadingCorrectionEnabled = rawPreviewLensShadingCorrectionEnabled,
            )
        )
    }

    private fun cacheRawZslFrame(image: SafeImage, frame: RawPreviewResult) {
        val state = _state.value
        if (frame.totalResult.request !== rawZslRepeatingRequest || frame.cameraId != rawZslCameraId ||
            !canUseRawZsl(state) || state.isCapturing ||
            openImagesCount.get() + reservedImageCount() + MAX_PENDING_RAW_PREVIEW_IMAGES >= imageReaderMaxImages
        ) return
        val bufferBytes = image.rawBufferByteCount() ?: return
        val timestampSource = frame.characteristics.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
            ?: CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN
        val requestedFrames = state.activeMultiFrameCount
        val frameDurationNs = frame.result.get(CaptureResult.SENSOR_FRAME_DURATION)
            ?.takeIf { it > 0L } ?: RAW_ZSL_FALLBACK_FRAME_DURATION_NS
        val historyNs = (rawZslCache.maxAgeNs +
            (requestedFrames - 1) * frameDurationNs.coerceAtMost(RAW_ZSL_MAX_HISTORY_NS))
            .coerceAtMost(RAW_ZSL_MAX_HISTORY_NS)
        rawZslCache.offer(
            RawZslFrameCache.Frame(
                image = image.retain(),
                result = frame.totalResult,
                sourceResult = frame.result,
                arrivedElapsedNs = SystemClock.elapsedRealtimeNanos(),
                cameraId = frame.cameraId,
                sensorTimestampSource = timestampSource,
                bufferBytes = bufferBytes,
            ),
            frameLimit = requestedFrames,
            retentionAgeNs = historyNs,
        )
        scheduleRawZslExpiry()
    }

    private fun scheduleRawZslExpiry() {
        if (rawZslExpiryScheduled) return
        val deadline = rawZslCache.nextExpiryElapsedNs ?: return
        val delayNs = (deadline - SystemClock.elapsedRealtimeNanos()).coerceAtLeast(1L)
        rawZslExpiryScheduled = cameraHandler?.postDelayed(rawZslExpiry, (delayNs + 999_999L) / 1_000_000L) == true
    }

    private fun clearRawZslFrames() {
        cameraHandler?.removeCallbacks(rawZslExpiry)
        rawZslExpiryScheduled = false
        rawZslCache.clear()
    }

    private fun discardFailedRawPreviewFrame(frameNumber: Long) {
        val timestamp = rawPreviewStartedTimestamps.remove(frameNumber) ?: return
        pendingRawPreviewImages.remove(timestamp)?.close()
        pendingImages.remove(timestamp)?.close()
    }

    private fun noteRawPreviewFailure(request: CaptureRequest, frameNumber: Long, failure: RawPreviewFailure) {
        if (request !== rawZslRepeatingRequest || frameNumber <= lastPublishedRawPreviewFrameNumber) return

        // The result error and the lost RAW buffer for one frame can arrive in either order.
        val previous = pendingRawPreviewFailures.put(frameNumber, failure)
        if (pendingRawPreviewFailures.size > RAW_PREVIEW_FAILURE_HISTORY) {
            pendingRawPreviewFailures.remove(pendingRawPreviewFailures.keys.first())
        }
        if (previous == null || previous == failure) return

        fallbackFromRawPreview("lost both result and RAW buffer for frame $frameNumber") {
            request === rawZslRepeatingRequest && frameNumber > lastPublishedRawPreviewFrameNumber
        }
    }

    private fun clearRawPreview() {
        rawPreviewReader = null
        rawPreviewLensId = null
        rawPreviewBlackBorderCrop = null
        rawZslRepeatingRequest = null
        rawZslCameraId = null
        clearRawZslFrames()
        rawPreviewWatchdog?.let { cameraHandler?.removeCallbacks(it) }
        rawPreviewWatchdog = null
        pendingRawPreviewFallback?.let { cameraHandler?.removeCallbacks(it) }
        pendingRawPreviewFallback = null
        previewRawChannel.stopMonitoring()
        previewRawChannel.isActive = false
        previewRawChannel.discard()
        rawPreviewStartedTimestamps.clear()
        pendingRawPreviewResults.clear()
        pendingRawPreviewFailures.clear()
        pendingRawPreviewImages.values.forEach(SafeImage::close)
        pendingRawPreviewImages.clear()
        lastPublishedRawPreviewTimestampNs = 0L
        lastPublishedRawPreviewFrameNumber = -1L
        lastPublishedRawPreviewAtMs = -1L
    }

    private fun rawPreviewCfaOverride(state: CameraState): Int? =
        RawCfaCorrection.patternFromMode(state.rawCfaCorrectionModes[state.currentCameraId])
            ?.takeUnless { state.ultraHighResolutionEnabled && RawMetadata.isQuadBayer(it) }

    private fun supportsRawPreviewCfa(characteristics: CameraCharacteristics, state: CameraState): Boolean {
        val cfa = characteristics.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
        val cameraBayerPatterns = CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB..
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR
        return cfa != null && cfa in cameraBayerPatterns &&
            rawPreviewCfaOverride(state)?.let { !RawMetadata.isQuadBayer(it) } != false
    }

    // 降噪等级 (0=Off, 1=Fast, 2=High Quality, 3=ZSL, 4=Minimal)
    private var nrLevel = NoiseReductionLevel.DEFAULT

    // 锐化等级 (0=Off, 1=Fast, 2=High Quality, 3=Zero Shutter Lag/Real-time)
    private var edgeLevel = 1

    private var videoNrLevel = NoiseReductionLevel.DEFAULT
    private var videoEdgeLevel = 1

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private val burstGyroRecorder = BurstGyroRecorder(context)

    private val cameraCharacteristicsCache = ConcurrentHashMap<String, CameraCharacteristics>()
    private var cachedCharacteristics: CameraCharacteristics? = null
    private var cachedCharacteristicsCameraId: String = ""
    private var activeOpenCameraId: String = ""
    private var activeOutputPhysicalCameraId: String? = null
    @Volatile
    private var activeOpticalCameraId: String? = null
    @Volatile
    private var hasOpticalInversionHistory = false
    private val opticalFrameInversions = TreeMap<Long, Boolean>()
    private var apertureSelectedCameraId: String = ""
    private var apertureCameraId: String? = null
    private var lensAperture = LensApertureCapabilities()
    private var defaultPreviewAperture: Float? = null
    private val requestedAperturesByCamera = mutableMapOf<String, Float>()
    private val failedPhysicalOutputProfiles = mutableSetOf<PhysicalOutputFailureKey>()
    private val failedLogicalRawOutputProfiles = mutableSetOf<Pair<String, Int>>()
    // "streamCameraId:format" profiles whose high-resolution-only capture size failed session configuration
    private val failedHighResolutionCaptureProfiles = mutableSetOf<String>()
    private var activeHighResolutionCaptureProfile: String? = null

    // What the open Photo session chose its viewfinder and capture sizes from; null while no Photo session is open.
    private class PhotoStreamSizing(
        val characteristics: CameraCharacteristics,
        val rawSize: Size?,
        val format: Int,
        val includeHighResolution: Boolean,
        val maxMegapixels: Int,
        val previewSize: Size,
        val captureSize: Size,
    )
    @Volatile private var photoStreamSizing: PhotoStreamSizing? = null
    private var cachedSensorOrientation: Int = 0
    private var cachedLensFacing: Int = CameraCharacteristics.LENS_FACING_BACK
    private var cachedHardwareLevel: Int = CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED
    private var isManualSensorSupported = false
    private var isManualPostProcessingSupported = false
    private var isFlashSupported = false
    private var maxAfRegions = 0
    private var maxAeRegions = 0
    private var pointMeteringViewAspectRatio: Float? = null
    private var availableAfModes: IntArray = intArrayOf()
    private var availableEdgeModes: IntArray = intArrayOf()
    private var availableNoiseReductionModes: IntArray = intArrayOf()
    private var availableTonemapModes: IntArray = intArrayOf()
    private var availableColorCorrectionAberrationModes: IntArray = intArrayOf()
    private var availableHotPixelModes: IntArray = intArrayOf()
    private var availableShadingModes: IntArray = intArrayOf()
    private var availableDistortionCorrectionModes: IntArray = intArrayOf()
    private var availableVideoStabilizationModes: IntArray = intArrayOf()
    private var availableOpticalStabilizationModes: IntArray = intArrayOf()
    private var availableLensShadingMapModes: IntArray = intArrayOf()
    private var availableFaceDetectModes: IntArray = intArrayOf()
    private var maxFaceCount: Int = 0
    private var faceDetectMode: Int = CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
    private var availableColorCorrectionModes: IntArray = intArrayOf()
    private val calibratedWhiteBalanceRange = Range(
        CameraWhiteBalanceCalibration.MIN_TEMPERATURE,
        CameraWhiteBalanceCalibration.MAX_TEMPERATURE,
    )
    private var cctWhiteBalanceRange: Range<Int>? = null
    private var whiteBalanceCameraId: String? = null
    private var whiteBalanceCalibration: CameraWhiteBalanceCalibration? = null
    private var latestAutoWhiteBalanceReference: AutoWhiteBalanceReference? = null
    @Volatile
    private var requestedRawCaptureEnabled = false
    @Volatile
    private var requestedRawCaptureFormat = RawCaptureFormat.AUTO
    private val applyRawCaptureOutput = Runnable { restartCameraForRawCaptureOutputMismatch("RAW settings changed") }
    private var isRawSupported = false
    private var isP010Supported = false
    private var isStreamUseCaseSupported = false
    private var availableStreamUseCases: LongArray = longArrayOf()
    private var isZslControlSupported: Boolean? = null
    private var availableCaptureRequestKeyNames: Set<String>? = null
    private var availableAeModes: IntArray = intArrayOf()
    private var availableAwbModes: IntArray = intArrayOf()
    private val supportsManualSensorExposure: Boolean
        get() = isManualSensorSupported && CaptureRequest.CONTROL_AE_MODE_OFF in availableAeModes
    private val videoTimingDiagnosticsEnabled = BuildConfig.DEBUG &&
        com.hinnka.mycamera.utils.SystemPropertiesUtil.get("debug.photon.video.timing") == "true"
    private var videoCaptureStatsWindowStartMs: Long = 0L
    private var videoCaptureStatsFrames: Int = 0
    private var videoCaptureStatsFirstTimestampNs: Long = 0L
    private var stabilizationInputStatsFirstTimestampNs: Long = 0L
    private var stabilizationInputStatsFrames: Int = 0
    private var stabilizationInputFrameCount: Long = 0L
    private var mirrorFrontCameraEnabled: Boolean = true
    @Volatile
    private var cameraOpenGeneration: Long = 0L

    private val _state = MutableStateFlow(CameraState())
    val state: StateFlow<CameraState> = _state.asStateFlow()

    // Kept out of CameraState, which every frame copies whole.
    private val _subjectOverlay = MutableStateFlow(SubjectOverlay())
    val subjectOverlay: StateFlow<SubjectOverlay> = _subjectOverlay.asStateFlow()
    /** The driver's faces and the main one, every frame while Portrait is on; called on the camera thread. */
    @Volatile
    var onPortraitFaces: ((List<ViewRect>, Int) -> Unit)? = null
    // Why the app's own face detector should look at the viewfinder now ("tap", "track", "face"), or null for no work.
    private val _faceCheckReason = MutableStateFlow<String?>(null)
    val faceCheckReason: StateFlow<String?> = _faceCheckReason.asStateFlow()
    private val _photoCaptureCapabilities = MutableStateFlow(PhotoCaptureCapabilities())
    val photoCaptureCapabilities: StateFlow<PhotoCaptureCapabilities> = _photoCaptureCapabilities.asStateFlow()

    @Volatile
    var retainCaptureSettingsEnabled: Boolean = false
        private set
    private var retainedCaptureSettings: CustomCaptureSettings? = null
    private var pendingRetainedAwbTemperature: Int? = null

    // Live Photo 录制器
    val livePhotoRecorder = LivePhotoRecorder(context)
    val realtimeStabilizationCoordinator = RealtimeStabilizationCoordinator(context)
    val sharedEisRgbFrames = SharedEisRgbFrameChannel()
    val videoRecorder = VideoRecorder(context, realtimeStabilizationCoordinator, sharedEisRgbFrames)
    var onEnhancedStabilizationUnavailable: ((EnhancedStabilizationFallback) -> Unit)? = null
    var onVideoSaved: ((Uri?) -> Unit)? = null
    /** The recording was saved and stopped because the phone got too hot; the reading that reached its limit, if any. */
    var onVideoStoppedForHeat: ((CameraHeat.Gauge?) -> Unit)? = null
    private var previousVideoStabilizationMode = VideoStabilizationMode.OIS
    private val enhancedStabilizationUnavailableCameraIds =
        ConcurrentHashMap.newKeySet<String>()

    private var slowMotionDebugReceiver: android.content.BroadcastReceiver? = null

    init {
        current = java.lang.ref.WeakReference(this)
        if (BuildConfig.DEBUG && DeviceQuirks.isLilac) registerSlowMotionDebugReceiver()
        realtimeStabilizationCoordinator.onEnhancedStabilizationUnavailable = {
            handleEnhancedStabilizationUnavailable(
                reason = "Camera HAL stabilization conflicts with algorithmic stabilization"
            )
        }
    }

    private var videoRecordingStartElapsedMs: Long = 0L
    private var videoRecordingPausedMs: Long = 0L
    private var videoRecordingPauseStartElapsedMs: Long = 0L
    private var lastHeatCheckElapsedMs: Long = 0L
    private val videoRecordingTicker = object : Runnable {
        override fun run() {
            var recordingState = _state.value.videoRecordingState
            if (!recordingState.isRecording) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastHeatCheckElapsedMs >= 1000L) {
                lastHeatCheckElapsedMs = now
                val heat = CameraHeat.read(context)
                if (heat.level == CameraHeat.Level.STOP) {
                    PLog.w(TAG, "Stopping video recording: too hot, $heat")
                    stopVideoRecording()
                    onVideoStoppedForHeat?.invoke(heat.closest?.takeIf { it.fraction >= 1f })
                    return
                }
                if (heat.level == CameraHeat.Level.WARN && !recordingState.isHot) {
                    PLog.w(TAG, "Video recording hot warning: $heat")
                }
                val isHot = recordingState.isHot || heat.level == CameraHeat.Level.WARN
                recordingState = recordingState.copy(isHot = isHot, heatGauge = heat.closest.takeIf { isHot })
            }
            if (recordingState.isPaused) {
                _state.update { s -> s.copy(videoRecordingState = recordingState) }
                cameraHandler?.postDelayed(this, 250)
                return
            }
            val elapsed =
                (now - videoRecordingStartElapsedMs - videoRecordingPausedMs).coerceAtLeast(
                    0L
                )
            _state.update { s -> s.copy(
                videoRecordingState = recordingState.copy(elapsedMs = elapsed)
            ) }
            cameraHandler?.postDelayed(this, 250)
        }
    }

    // 缓存 CaptureResult 和 Image 用于配对 (timestamp -> Data)
    private val pendingResults = ConcurrentHashMap<Long, TotalCaptureResult>()
    private val pendingImages = ConcurrentHashMap<Long, SafeImage>()
    private val pendingFrameMetadata = ConcurrentHashMap<Long, CapturedFrameMetadata>()
    private val pendingCaptureStartedTimestamps = ConcurrentHashMap<Long, Long>()
    private val pendingCloseReaders = mutableListOf<ImageReader>()
    private val openImagesCount = AtomicInteger(0)
    private var imageReaderMaxImages = CAPTURE_READER_MAX_IMAGES

    // The newest viewfinder frames from the capture reader; null while ZSL is inactive.
    @Volatile
    private var zslRing: ZslRing? = null
    // The request builder whose requests carry the frame-ring stream tag.
    private var zslFeedingBuilder: CaptureRequest.Builder? = null
    // Timestamps of repeating-request frames from onCaptureStarted, with their result once it completes.
    private val zslStreamResults = LinkedHashMap<Long, TotalCaptureResult?>()
    private val pendingStreamImages = ConcurrentHashMap<Long, SafeImage>()
    private var zslLastLogMs = 0L
    private var zslBudgetMb = 0
    // The stream shot taking the next matching stream frames; owned by cameraHandler.
    private var zslCollectingShot: PhotoCaptureContext? = null

    /** The viewfinder feeds the frame ring: YUV Photo shots that a ring frame could stand in for. */
    val zslActive: Boolean
        get() {
            val s = _state.value
            return s.zeroShutterLag && s.captureMode == CaptureMode.PHOTO && !s.useRaw && !s.isNightMode &&
                !s.useMultipleExposure && !s.useLivePhoto && s.flashMode == 0 && !frontStillJpegActive &&
                imageReader?.imageFormat == ImageFormat.YUV_420_888
        }

    // Owned by cameraHandler. Acquired images are counted atomically until their
    // processing owner closes them; reservations cover buffers still in the HAL.
    private class PhotoCaptureContext(
        val id: Long,
        var state: CameraState,
        val photoCaptureOptions: PhotoCaptureOptions,
        val reader: ImageReader,
        var expectedFrames: Int,
        val characteristics: CameraCharacteristics?,
        val physicalCameraId: String?,
        val opticalCameraId: String,
        val continuousBurst: Boolean = false,
        val cachedFrameCount: Int = 0,
        val captureTime: Long = System.currentTimeMillis(),
        val exposureCompensationStep: Float,
        val ultraHighResolutionAttempt: UltraHighResolutionAttempt? = null,
    ) {
        val freshFrameCount: Int get() = expectedFrames - cachedFrameCount
        var reservedFrames = expectedFrames
        var submitted = false
        var sequenceCompleted = false
        var failed = false
        var delivered = false
        var livePhotoCapture: LivePhotoRecorder.Capture? = null
        var rawZslAnchorTimestampNs: Long? = null
        var cachedAnchorInfo: CaptureInfo? = null
        var animationCaptureResult: TotalCaptureResult? = null
        var inspectRawIspCcm = false
        var previewColorResult: TotalCaptureResult? = null
        var timeout: Runnable? = null
        val timestamps = mutableSetOf<Long>()
        val startedFrameNumbers = mutableSetOf<Long>()
        val expectedImageTimestamps = mutableSetOf<Long>()
        val timestampByFrameNumber = mutableMapOf<Long, Long>()
        val lostImageFrameNumbers = mutableSetOf<Long>()
        val acquiredTimestamps = mutableSetOf<Long>()
        val frames = sortedMapOf<Long, CapturedPhotoFrame>()
        var companionJpegTaken = false
        // Set when the burst is shot darker than the viewfinder: the camera JPEG then comes from one extra
        // frame at this viewfinder exposure (ISO, ns), so it shows the scene as framed.
        var normalJpegExposure: Pair<Int, Long>? = null
        // Stream shots take their frames from the viewfinder stream instead of capture requests.
        var fromStream = false
        var zslFramesBeforePress = 0
        // The newest pre-press frame: the press moment, which the stack merges onto.
        var zslPressTimestampNs: Long? = null
        var zslAfterRejections = 0
        var zslAccept: ((ZslFrame) -> Boolean)? = null
        // The viewfinder's AE and AWB locks before the shot, given back once it ends.
        var zslLocksBefore: Pair<Boolean?, Boolean?>? = null
    }

    private var nextPhotoCaptureId = 0L
    private var activePhotoCapture: PhotoCaptureContext? = null
    // Focus releases asked for while a still capture runs, sent once it has ended.
    private val focusReleasesAfterCapture = ArrayList<() -> Unit>()
    // Exposure for the YUV burst being captured, when it is planned for low light.
    private var nightPlan: NightCapturePlan? = null
    private var pendingContinuousBurstCapture: PhotoCaptureContext? = null
    private val photoCaptures = mutableMapOf<Long, PhotoCaptureContext>()
    private val photoCaptureByTimestamp = mutableMapOf<Long, PhotoCaptureContext>()
    private val discardedCaptureTimestamps = linkedSetOf<Long>()

    private var burstCapturing = false
    // 保留最近的一个结果作为后备
    @Volatile
    private var lastCaptureResult: TotalCaptureResult? = null

    internal class YuvEnginePreviewSession(val lensId: String) {
        private val _source = MutableStateFlow<RawEnginePreviewSource?>(null)
        val source = _source.asStateFlow()
        private var lastMetadataFailure: String? = null

        val needsMetadata: Boolean
            get() = _source.subscriptionCount.value > 0

        fun publishSource(source: RawEnginePreviewSource?, error: Exception? = null) {
            val failure = error?.toString()
            if (failure != null && failure != lastMetadataFailure) {
                PLog.e(TAG, "Cannot resolve YUV preview metadata for lens $lensId", error)
            }
            lastMetadataFailure = failure
            _source.value = source
        }
    }

    private val _yuvEnginePreviewSession = MutableStateFlow<YuvEnginePreviewSession?>(null)
    internal val yuvEnginePreviewSession = _yuvEnginePreviewSession.asStateFlow()
    private var enginePreviewCharacteristics: CameraCharacteristics? = null
    private var enginePreviewCalibration: RawCameraCalibration? = null
    private var enginePreviewCalibrationMode: RawColorCalibrationMode? = null
    private var latestEnginePreviewResult: TotalCaptureResult? = null

    /** Snapshot metadata on its owning camera thread, without changing live-preview subscriptions. */
    fun captureEnginePreviewSource(onCaptured: (RawEnginePreviewSource?) -> Unit) {
        val handler = cameraHandler
        if (handler == null || !handler.post {
            val source = try {
                latestEnginePreviewResult?.let(::resolveEnginePreviewSource)
            } catch (error: Exception) {
                PLog.e(TAG, "Cannot snapshot preset preview source", error)
                null
            }
            onCaptured(source)
        }) onCaptured(null)
    }

    private fun updateEnginePreviewSource(result: TotalCaptureResult) {
        latestEnginePreviewResult = result
        val session = _yuvEnginePreviewSession.value ?: return
        if (!session.needsMetadata) return
        try {
            session.publishSource(resolveEnginePreviewSource(result))
        } catch (error: Exception) {
            session.publishSource(null, error)
        }
    }

    private fun clearEnginePreviewSession() {
        latestEnginePreviewResult = null
        _yuvEnginePreviewSession.value = null
        enginePreviewCharacteristics = null
        enginePreviewCalibration = null
        enginePreviewCalibrationMode = null
    }

    private fun resolveEnginePreviewSource(result: TotalCaptureResult): RawEnginePreviewSource? {
        val physicalId = activeOutputPhysicalCameraId
            ?: result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
        val cameraId = physicalId ?: getActiveOpenCameraId()
        val frame = physicalId?.let { result.physicalCameraResults[it] } ?: result
        val characteristics = getCameraCharacteristicsOrNull(cameraId, "Engine preview") ?: return null
        val gains = frame.get(CaptureResult.COLOR_CORRECTION_GAINS)
            ?: result.get(CaptureResult.COLOR_CORRECTION_GAINS)
        if (gains == null) return null
        val calibrationMode = RawColorCalibrationPolicy.mode
        if (enginePreviewCharacteristics !== characteristics || enginePreviewCalibrationMode != calibrationMode) {
            enginePreviewCalibration = RawColorCalibrationPolicy.fromCharacteristics(characteristics).toRawCalibration()
            enginePreviewCharacteristics = characteristics
            enginePreviewCalibrationMode = calibrationMode
            PLog.d(TAG, "Engine preview source camera=$cameraId")
        }
        val mode = frame.get(CaptureResult.COLOR_CORRECTION_MODE)
            ?: result.get(CaptureResult.COLOR_CORRECTION_MODE)
        val transform = if (mode == CaptureResult.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX) {
            frame.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
                ?: result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
        } else null
        val source = RawEnginePreviewSource(
            cameraId = cameraId,
            iso = frame.get(CaptureResult.SENSOR_SENSITIVITY) ?: result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100,
            calibration = requireNotNull(enginePreviewCalibration),
            whiteBalanceGains = listOf(gains.red, gains.greenEven, gains.greenOdd, gains.blue),
            camera2Transform = transform?.let { matrix ->
                List(9) { index -> matrix.getElement(index % 3, index / 3).toFloat() }
            },
        )
        return source
    }

    // 场景变化检测：用于替代固定延迟恢复连续对焦
    private var isFocusLockedWaitingForSceneChange = false
    // A tap that moves the metering region changes exposure itself; the scene reference waits until AE settles.
    private var sceneExposureReferencePending = false
    // Results already in flight when a point-focus trigger is sent still report the previous lock.
    private var pointAfTriggerPending = false
    private var focusLockedReferenceIso: Int = 0
    private var focusLockedReferenceExposureNs: Long = 0L
    private var focusLockedReferenceDistance: Float = 0f
    private var focusLockSettleFrames = 0       // 对焦锁定后等待镜头稳定的帧数
    private var sceneChangeFrameCount = 0
    private var eyeTargetLastSeenElapsedMs = 0L
    private var focusModeBeforeHyperfocal: Boolean? = null
    private var focusDistanceBeforeHyperfocal: Float? = null

    // 高光优先测光：最亮区域坐标（归一化 0-1）及平滑状态
    @Volatile
    private var highlightPointX: Float = 0.5f
    @Volatile
    private var highlightPointY: Float = 0.5f
    private var highlightPointSmoothedX: Float = 0.5f
    private var highlightPointSmoothedY: Float = 0.5f
    private var highlightPointInitialized = false
    private var lastSentHighlightPointX: Float = -1f
    private var lastSentHighlightPointY: Float = -1f

    // 图片拍摄回调（携带 CaptureInfo, CameraCharacteristics 和 CaptureResult 用于 RAW 处理）
    var onImageCaptured: ((SafeImage, CaptureInfo, CameraCharacteristics?, CaptureResult?, CapturedFrameMetadata?) -> Unit)? = null
    var onPhotoCaptureReady: ((CapturedPhoto) -> Unit)? = null
    var onPhotoCaptureCompleted: ((Long, CaptureInfo) -> Unit)? = null
    var onPhotoCaptureFailed: ((Long) -> Unit)? = null
    var onHdrBracketCaptureFailed: (() -> Unit)? = null
    /** Pro: when [keepRawCompanionJpeg], gets the bytes of each shot's first companion JPEG with the shot id. */
    var onRawCompanionJpeg: ((Long, ByteArray) -> Unit)? = null
    @Volatile
    var keepRawCompanionJpeg = false
    /** Sensor timestamp of each Pro shot's first frame to its shot id, until its camera JPEG arrives (oldest dropped). */
    private val companionJpegShotIds = LinkedHashMap<Long, Long>()

    private fun reservedImageCount(): Int = photoCaptures.values.sumOf { it.reservedFrames }

    /** The failed RAW shot that made us reopen the camera; cleared by the next good RAW shot. */
    @Volatile
    private var rawFailureBeforeReopen: PhotoCaptureContext? = null

    /** Set when RAW failed again after a reopen; only an app restart clears it. */
    @Volatile
    private var rawBlockedUntilAppRestart = false

    private fun showLongToast(resId: Int) {
        Handler(Looper.getMainLooper()).post {
            android.widget.Toast.makeText(context, resId, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    /** A shutter press that takes no photo says so, so the user does not press again and get a late extra shot. */
    private fun showCaptureBusyMessage() {
        Handler(Looper.getMainLooper()).post {
            android.widget.Toast.makeText(context, com.hinnka.mycamera.R.string.capture_busy, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    /** lilac: the first failed RAW shot reopens the camera (that clears the shim); a second one in a row blocks RAW. */
    private fun markRawHalPoisoned(shot: PhotoCaptureContext, why: String) {
        if (!IS_LILAC || !isRawCaptureReader(shot.reader) || rawBlockedUntilAppRestart) return
        val earlier = rawFailureBeforeReopen
        if (earlier === shot) return // one shot can report several failures
        if (earlier != null) {
            rawBlockedUntilAppRestart = true
            PLog.e(TAG, "lilac RAW HAL poisoned again after a camera reopen ($why); RAW blocked until app restart")
            showLongToast(com.hinnka.mycamera.R.string.raw_hal_restart_required)
            return
        }
        rawFailureBeforeReopen = shot
        PLog.e(TAG, "lilac RAW HAL poisoned ($why); reopening the camera")
        showLongToast(com.hinnka.mycamera.R.string.raw_failed_camera_reopened)
        // the error-4 path releases the preview texture, so keep it now and reopen after this callback returns
        val surfaceTexture = previewSurfaceTexture ?: return
        cameraHandler?.post { openCamera(surfaceTexture) }
    }

    private fun reservePhotoCapture(
        state: CameraState,
        reader: ImageReader,
        photoCaptureOptions: PhotoCaptureOptions,
        continuousBurst: Boolean = false,
        cachedFrames: Collection<RawZslFrameCache.Frame> = emptyList(),
    ): PhotoCaptureContext? {
        val frameCount = if (continuousBurst) BURST_CAPTURE_BATCH_SIZE else captureImageRequestCount(state, reader)
        // The ZSL frames already occupy reader slots. Reserve only the missing frames.
        val requested = frameCount - cachedFrames.size
        check(requested >= 0)
        val capacity = CAPTURE_READER_MAX_IMAGES - zslReservedImages()
        var occupied = shotImagesOccupied()
        while (occupied + requested > capacity) {
            if (!rawZslCache.evictOldest()) {
                PLog.w(TAG, "Capture rejected: occupied=$occupied requested=$requested capacity=$capacity")
                showCaptureBusyMessage()
                return null
            }
            occupied = shotImagesOccupied()
        }
        if (!continuousBurst && lilacBracketWaits(state, reader)) {
            PLog.w(TAG, "lilac: HDR bracket refused while an earlier shot still holds frames: occupied=$occupied")
            showCaptureBusyMessage()
            return null
        }
        // The raw19 shim fails a RAW still started while a previous RAW image is still open, and RAW stays broken until the camera reopens.
        if (IS_LILAC && isRawCaptureReader(reader) && occupied > 0) {
            PLog.w(TAG, "lilac: RAW capture refused while a RAW image is still open: occupied=$occupied")
            Handler(Looper.getMainLooper()).post {
                android.widget.Toast.makeText(context, com.hinnka.mycamera.R.string.raw_capture_busy, android.widget.Toast.LENGTH_SHORT).show()
            }
            return null
        }
        val shot = PhotoCaptureContext(
            id = ++nextPhotoCaptureId,
            state = state,
            photoCaptureOptions = resolvePhotoCaptureOptions(state, reader, photoCaptureOptions),
            reader = reader,
            expectedFrames = frameCount,
            characteristics = activeOutputPhysicalCameraId
                ?.let { getCameraCharacteristicsOrNull(it, "capture snapshot") }
                ?: getActiveOpenCameraCharacteristics(),
            physicalCameraId = activeOutputPhysicalCameraId,
            opticalCameraId = activeOutputPhysicalCameraId ?: activeOpticalCameraId ?: getActiveOpenCameraId(),
            continuousBurst = continuousBurst,
            cachedFrameCount = cachedFrames.size,
            exposureCompensationStep = state.getExposureCompensationStep(),
            ultraHighResolutionAttempt = ultraHighResolutionAttempt,
        )
        cachedFrames.forEach { accountAcquiredPhotoImage(shot, it.timestampNs) }
        photoCaptures[shot.id] = shot
        updateCaptureBusy()
        PLog.d(TAG, "Capture reserved: id=${shot.id} frames=$frameCount cached=${cachedFrames.size} occupied=$occupied")
        return shot
    }

    private fun resolvePhotoCaptureOptions(
        state: CameraState,
        reader: ImageReader,
        requested: PhotoCaptureOptions,
    ): PhotoCaptureOptions {
        if (state.captureMode != CaptureMode.PHOTO || state.isProfessionalMode ||
            ultraHighResolutionAttempt != null || isRawCaptureReader(reader)
        ) return PhotoCaptureOptions()

        val supported = _photoCaptureCapabilities.value
        val template = requested.template.takeIf { it in supported.templates } ?: PhotoCaptureTemplate.STILL_CAPTURE
        val intent = requested.intent.takeIf { it in supported.intents } ?: PhotoCaptureIntent.DEFAULT
        if (template != requested.template || intent != requested.intent) {
            PLog.i(
                TAG,
                "Photo capture options for camera ${getActiveOpenCameraId()}: requested=$requested, " +
                    "template=$template, intent=$intent",
            )
        }
        return PhotoCaptureOptions(template = template, intent = intent)
    }

    private fun registerPhotoTimestamp(shot: PhotoCaptureContext, timestamp: Long) {
        if (shot.delivered) {
            discardCaptureTimestamp(timestamp)
            return
        }
        shot.timestamps.add(timestamp)
        photoCaptureByTimestamp[timestamp] = shot
        // The camera JPEG often arrives after the shot is delivered and unmapped, so its shot is kept apart.
        if (keepRawCompanionJpeg && !shot.continuousBurst && !shot.companionJpegTaken && shot.normalJpegExposure == null) {
            shot.companionJpegTaken = true
            synchronized(companionJpegShotIds) {
                companionJpegShotIds[timestamp] = shot.id
                while (companionJpegShotIds.size > COMPANION_JPEG_SHOTS_KEPT) {
                    companionJpegShotIds.remove(companionJpegShotIds.keys.first())
                }
            }
        }
        if (pendingImages.containsKey(timestamp)) {
            accountAcquiredPhotoImage(shot, timestamp)
            if (shot.failed) pendingImages.remove(timestamp)?.close()
        }
    }

    private fun accountAcquiredPhotoImage(shot: PhotoCaptureContext, timestamp: Long) {
        if (shot.acquiredTimestamps.add(timestamp)) {
            check(shot.reservedFrames > 0) { "Capture ${shot.id} received more images than requested" }
            shot.reservedFrames--
        }
    }

    private fun discardCaptureTimestamp(timestamp: Long) {
        discardedCaptureTimestamps.add(timestamp)
        while (discardedCaptureTimestamps.size > CAPTURE_READER_MAX_IMAGES * 4) {
            discardedCaptureTimestamps.remove(discardedCaptureTimestamps.first())
        }
        photoCaptureByTimestamp.remove(timestamp)
        pendingImages.remove(timestamp)?.close()
        pendingResults.remove(timestamp)
        pendingFrameMetadata.remove(timestamp)
    }

    private fun failPhotoCapture(
        shot: PhotoCaptureContext,
        reason: String,
        drainQueue: Boolean = true,
        retryUltra: Boolean = false,
    ) {
        if (shot.failed || shot.delivered) return
        shot.failed = true
        shot.livePhotoCapture?.let(livePhotoRecorder::cancelCapture)
        shot.livePhotoCapture = null
        clearPhotoCaptureProgress(shot)
        if (shot.ultraHighResolutionAttempt != null && shot.sequenceCompleted) {
            _state.update { it.copy(isCapturing = false) }
        }
        shot.timeout?.let { cameraHandler?.removeCallbacks(it) }
        shot.timeout = null
        shot.timestamps.forEach { timestamp ->
            pendingImages.remove(timestamp)?.close()
            pendingResults.remove(timestamp)
            pendingFrameMetadata.remove(timestamp)
        }
        shot.frames.values.forEach { it.image.close() }
        shot.frames.clear()
        PLog.e(TAG, "Capture failed: id=${shot.id} reason=$reason")
        if (!shot.continuousBurst) onPhotoCaptureFailed?.invoke(shot.id)
        settleFailedPhotoCapture(shot)
        if (zslCollectingShot === shot) endZslCollection(shot, successful = false)
        if (drainQueue) deliverNextPhotoCaptureIfReady()
        if (retryUltra) shot.ultraHighResolutionAttempt?.let { attempt ->
            retryUltraHighResolution(attempt, reason, cameraOpenGeneration, notifyCaptureFailure = true)
        }
    }

    private fun disposeFailedPhotoCapture(shot: PhotoCaptureContext) {
        shot.reservedFrames = 0
        shot.delivered = true
        shot.timeout?.let { cameraHandler?.removeCallbacks(it) }
        shot.timeout = null
        photoCaptures.remove(shot.id)
        updateCaptureBusy()
        shot.startedFrameNumbers.forEach { pendingCaptureStartedTimestamps.remove(it) }
        shot.startedFrameNumbers.clear()
        shot.timestamps.forEach(::discardCaptureTimestamp)
    }

    private fun settleFailedPhotoCapture(shot: PhotoCaptureContext) {
        if (!shot.failed || shot.delivered) return
        // A failed frame does not cancel its sibling requests. Hold their slots
        // until the sequence tells us which requests actually produced images.
        if (shot.submitted && !shot.sequenceCompleted) {
            // If the HAL never completes or aborts the sequence, isCapturing would stay true forever.
            if (shot.timeout == null) {
                val timeout = Runnable {
                    shot.timeout = null
                    PLog.e(TAG, "Failed capture sequence never completed: id=${shot.id}")
                    finishPhotoCaptureSequence(shot, successful = false)
                }
                shot.timeout = timeout
                cameraHandler?.postDelayed(timeout, CAPTURE_IMAGE_DELIVERY_TIMEOUT_MS)
            }
            return
        }
        shot.timeout?.let { cameraHandler?.removeCallbacks(it) }
        shot.timeout = null
        shot.reservedFrames = if (shot.submitted) {
            shot.expectedImageTimestamps.count { it !in shot.acquiredTimestamps }
        } else {
            0
        }
        if (shot.reservedFrames == 0) {
            disposeFailedPhotoCapture(shot)
        } else if (shot.timeout == null) {
            val timeout = Runnable {
                PLog.e(TAG, "Failed capture image drain timed out: id=${shot.id} remaining=${shot.reservedFrames}")
                disposeFailedPhotoCapture(shot)
            }
            shot.timeout = timeout
            cameraHandler?.postDelayed(timeout, CAPTURE_IMAGE_DELIVERY_TIMEOUT_MS)
        }
    }

    /** One JPEG-only frame at the viewfinder's exposure after a darker Pro burst; it becomes the camera JPEG. */
    private fun captureNormalExposureJpeg(shot: PhotoCaptureContext, session: CameraCaptureSession) {
        val (iso, exposureNs) = shot.normalJpegExposure ?: return
        val device = cameraDevice
        if (shot.failed || rawCompanionJpegReader == null || device == null || session !== captureSession) {
            PLog.w(TAG, "Normal-exposure camera JPEG skipped for shot ${shot.id}")
            return
        }
        try {
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                // As a RAW still, so the camera JPEG target is added the same way as beside the burst frames.
                applyBaseCameraSettings(this, isCapture = true, isRawCapture = true, currentState = shot.state)
                setAePrecaptureTriggerIfSupported(this, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE)
                set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                copyStillFocusSettingsFromPreview(this)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs)
                if (shot.state.awbMode != CameraMetadata.CONTROL_AWB_MODE_OFF) set(CaptureRequest.CONTROL_AWB_LOCK, true)
            }.build()
            session.capture(request, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(session: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long) {
                    synchronized(companionJpegShotIds) { companionJpegShotIds[timestamp] = shot.id }
                    PLog.i(TAG, "Normal-exposure camera JPEG for shot ${shot.id}: ISO$iso ${exposureNs}ns")
                }

                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    PLog.w(TAG, "Normal-exposure camera JPEG failed for shot ${shot.id}: ${failure.reason}")
                }
            }, cameraHandler)
        } catch (e: Exception) {
            PLog.e(TAG, "Normal-exposure camera JPEG request failed for shot ${shot.id}", e)
        }
    }

    private fun finishPhotoCaptureSequence(shot: PhotoCaptureContext, successful: Boolean) {
        shot.sequenceCompleted = true
        nightPlan = null
        shot.timeout?.let { cameraHandler?.removeCallbacks(it) }
        shot.timeout = null
        clearPhotoCaptureProgress(shot)
        if (!successful) failPhotoCapture(shot, "capture sequence aborted")
        if (shot.failed) settleFailedPhotoCapture(shot)
        if (activePhotoCapture === shot) {
            activePhotoCapture = null
            if (shot.expectedFrames > 1) {
                PLog.i(TAG, "Ambient light at the shot: ${ambientLightReader.latestLux ?: "no reading"} lux " +
                    "(${ambientLightReader.readings} readings), front still JPEG=$frontStillJpegActive")
            }
            stopShotSensors()
            val waitingForUltraImage = shot.ultraHighResolutionAttempt != null &&
                !shot.failed && !hasAllPhotoFrames(shot)
            _state.update {
                it.copy(isCapturing = waitingForUltraImage, hdrBracketCapturing = false, hdrBracketFrameCount = 0)
            }
            resetPreviewAfterCapture()
        }
        if (!shot.failed) {
            if (isRawCaptureReader(shot.reader)) rawFailureBeforeReopen = null
            if (!shot.continuousBurst) {
                val ultraProfile = shot.ultraHighResolutionAttempt?.profile
                val captureInfo = shot.cachedAnchorInfo ?: rebuildCaptureInfo(
                    result = shot.animationCaptureResult,
                    imageWidth = shot.reader.width,
                    imageHeight = shot.reader.height,
                    latitude = shot.state.latitude,
                    longitude = shot.state.longitude,
                    effectiveCharacteristics = shot.characteristics,
                    captureState = shot.state,
                    captureTime = shot.captureTime,
                    exposureCompensationStep = shot.exposureCompensationStep,
                ).copy(
                    opticalCameraId = shot.physicalCameraId ?: shot.animationCaptureResult
                        ?.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) ?: shot.opticalCameraId,
                    isUltraHighResolutionRaw = ultraProfile != null,
                    ultraHighResolutionCfaMode = ultraProfile?.cfaMode,
                    useDynamicRawWhiteLevel = ultraProfile?.useDynamicRawWhiteLevel == true,
                )
                try {
                    onPhotoCaptureCompleted?.invoke(shot.id, captureInfo)
                } catch (e: Exception) {
                    PLog.e(TAG, "Capture completion notification failed: id=${shot.id}", e)
                }
            }
            deliverPhotoCaptureIfReady(shot)
            if (!shot.delivered && !hasAllPhotoFrames(shot)) {
                val timeout = Runnable {
                    failPhotoCapture(shot, "image delivery timed out after sequence completion", retryUltra = true)
                    disposeFailedPhotoCapture(shot)
                }
                shot.timeout = timeout
                cameraHandler?.postDelayed(timeout, CAPTURE_IMAGE_DELIVERY_TIMEOUT_MS)
            }
        }
        if (shot.continuousBurst) {
            if (successful && !shot.failed) {
                checkBurstCaptureContinue(shot.photoCaptureOptions)
            } else if (_state.value.burstCapturing) {
                burstCapturing = false
                _state.update { it.copy(burstCapturing = false, isCapturing = false) }
                resetPreviewAfterCapture()
            }
        }
    }

    private fun hasAllPhotoFrames(shot: PhotoCaptureContext): Boolean =
        shot.acquiredTimestamps.size == shot.expectedFrames &&
            if (shot.continuousBurst) {
                shot.timestamps.none { pendingResults.containsKey(it) || pendingImages.containsKey(it) }
            } else {
                shot.frames.size == shot.expectedFrames
            }

    private fun deliverNextPhotoCaptureIfReady() {
        photoCaptures.values.filter { !it.continuousBurst && !it.failed }.minByOrNull { it.id }
            ?.let(::deliverPhotoCaptureIfReady)
    }

    private fun deliverPhotoCaptureIfReady(shot: PhotoCaptureContext) {
        if (shot.failed || shot.delivered || !shot.sequenceCompleted ||
            !hasAllPhotoFrames(shot)
        ) return
        shot.timeout?.let { cameraHandler?.removeCallbacks(it) }
        shot.timeout = null
        // Delivery preserves shutter order even when a preceding reader buffer is late.
        if (!shot.continuousBurst && photoCaptures.values.any { !it.continuousBurst && !it.failed && it.id < shot.id }) return
        shot.delivered = true
        shot.timeout?.let { cameraHandler?.removeCallbacks(it) }
        shot.timeout = null
        photoCaptures.remove(shot.id)
        shot.timestamps.forEach { photoCaptureByTimestamp.remove(it) }
        if (shot.ultraHighResolutionAttempt != null) {
            _state.update { it.copy(isCapturing = false) }
        }
        if (shot.continuousBurst) return
        val capture = shot.livePhotoCapture
        shot.livePhotoCapture = null
        val photo = CapturedPhoto(
            shot.id, shot.state, shot.frames.values.toList(), shot.zslPressTimestampNs, shot.zslFramesBeforePress,
            shot.rawZslAnchorTimestampNs, capture,
        )
        shot.frames.clear()
        val callback = onPhotoCaptureReady
        if (callback == null) {
            capture?.let(livePhotoRecorder::cancelCapture)
            photo.frames.forEach { it.image.close() }
            onPhotoCaptureFailed?.invoke(shot.id)
            deliverNextPhotoCaptureIfReady()
            return
        }
        try {
            callback(photo)
        } catch (e: Exception) {
            photo.frames.forEach { it.image.close() }
            onPhotoCaptureFailed?.invoke(shot.id)
            PLog.e(TAG, "Photo capture callback failed: id=${shot.id}", e)
        } finally {
            // The callback claims the capture synchronously when it starts the export.
            capture?.let(livePhotoRecorder::cancelCapture)
        }
        deliverNextPhotoCaptureIfReady()
    }

    private fun clearPhotoCaptureProgress(shot: PhotoCaptureContext) {
        _state.update {
            if (it.photoCaptureProgress?.captureId == shot.id) {
                it.copy(photoCaptureProgress = null)
            } else {
                it
            }
        }
    }

    private fun submitPhotoCapture(
        shot: PhotoCaptureContext,
        session: CameraCaptureSession,
        requests: List<CaptureRequest>,
        baseExposureResult: CaptureResult? = lastCaptureResult,
    ) {
        check(requests.size == shot.freshFrameCount - shot.zslFramesBeforePress) {
            "Capture ${shot.id} needs ${shot.freshFrameCount} new frames with ${shot.zslFramesBeforePress} from the ring " +
                "but built ${requests.size} requests"
        }
        shot.inspectRawIspCcm = !shot.continuousBurst && isRawCaptureReader(shot.reader) &&
            RawColorCalibrationPolicy.mode == RawColorCalibrationMode.AUTO
        if (shot.inspectRawIspCcm && session === captureSession && _state.value.previewFirstFrameTimestampNs != null) {
            shot.previewColorResult = latestEnginePreviewResult
        }
        val captureSurface = shot.reader.surface
        // Sum the actual request plan so HDR frames with different exposures contribute
        // their own duration. Keep one timeline for the entire photo, including frame gaps.
        val spacingKey = Triple(shot.reader.imageFormat, shot.reader.width, shot.reader.height)
        // A request that also targets a JPEG waits for the JPEG encoder between frames (the front camera's still JPEG,
        // the full-size JPEG beside every lilac RAW frame: advertised 500 ms, measured 0.27 to 0.36 s).
        val jpegStallNs = when {
            frontStillJpegActive -> frontStillJpegStallNs
            shot.reader.imageFormat == ImageFormat.RAW_SENSOR || shot.reader.imageFormat == ImageFormat.RAW10 ->
                rawCompanionJpegReader?.let { jpeg ->
                    runCatching {
                        shot.characteristics?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                            ?.getOutputStallDuration(ImageFormat.JPEG, Size(jpeg.width, jpeg.height))
                    }.getOrNull()
                } ?: 0L
            else -> 0L
        }
        val exposureDurationNs = requests.sumOf { request ->
            val manualExposure = request.get(CaptureRequest.CONTROL_AE_MODE) ==
                CaptureRequest.CONTROL_AE_MODE_OFF
            val exposureNs = if (manualExposure) {
                request.get(CaptureRequest.SENSOR_EXPOSURE_TIME) ?: shot.state.shutterSpeed
            } else {
                baseExposureResult?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: shot.state.shutterSpeed
            }
            val frameDurationNs = if (manualExposure) {
                request.get(CaptureRequest.SENSOR_FRAME_DURATION)
            } else {
                baseExposureResult?.get(CaptureResult.SENSOR_FRAME_DURATION)
            }
            maxOf(exposureNs, frameDurationNs ?: 0L, jpegStallNs, 1L)
        }
        // Until frames arrive, the ring runs on the spacing measured in the last burst of this kind, else on the
        // exposure plan; the ring has no other way to find out, and it cannot hold back once started.
        val guessedFrameNs = measuredFrameSpacingNs[spacingKey] ?: (exposureDurationNs / requests.size)
        var firstStartTimestamp = 0L
        var startedFrames = 0
        var completedFrames = 0
        // elapsedRealtime when each frame started, and the measured mean delay from a frame's start to its result
        val frameStartedElapsedNs = HashMap<Long, Long>()
        var arrivalDelayNs = -1L
        var lastEstimatedEndNs = 0L
        val callback = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureStarted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                timestamp: Long,
                frameNumber: Long,
            ) {
                if (shot.delivered) {
                    discardCaptureTimestamp(timestamp)
                    return
                }
                shot.startedFrameNumbers.add(frameNumber)
                shot.timestampByFrameNumber[frameNumber] = timestamp
                pendingCaptureStartedTimestamps[frameNumber] = timestamp
                registerPhotoTimestamp(shot, timestamp)
                startedFrames++
                if (startedFrames == 1) firstStartTimestamp = timestamp
                // The ring shows how long to hold still: it aims to fill when the last frame's result arrives, from
                // the guess above and, from the second frame on, the measured spacing (the camera may report no
                // exposure, as lilac's front camera does, or wait between frames for a JPEG), plus the measured
                // delay from a frame's start to its result.
                // Sensor timestamps may use a different clock from elapsedRealtime, so they only give the spacing.
                val nowNs = SystemClock.elapsedRealtimeNanos()
                frameStartedElapsedNs[frameNumber] = nowNs
                val frameNs = if (startedFrames >= 2) {
                    ((timestamp - firstStartTimestamp) / (startedFrames - 1)).also { measuredFrameSpacingNs[spacingKey] = it }
                } else {
                    guessedFrameNs
                }
                if (activePhotoCapture === shot && !shot.continuousBurst && !shot.failed) {
                    lastEstimatedEndNs = nowNs + frameNs * (requests.size - startedFrames) +
                        (if (arrivalDelayNs >= 0) arrivalDelayNs else frameNs)
                    val progress = PhotoCaptureProgress(captureId = shot.id, estimatedEndElapsedNs = lastEstimatedEndNs)
                    _state.update { s ->
                        val current = s.photoCaptureProgress
                        if (current == null || current.captureId == shot.id) s.copy(photoCaptureProgress = progress) else s
                    }
                }
            }

            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult,
            ) {
                val timestamp = getCaptureTimestamp(result)
                shot.startedFrameNumbers.remove(result.frameNumber)
                val arrivedNs = SystemClock.elapsedRealtimeNanos()
                frameStartedElapsedNs.remove(result.frameNumber)?.let { startedNs ->
                    val delayNs = arrivedNs - startedNs
                    arrivalDelayNs = if (arrivalDelayNs < 0) delayNs else (arrivalDelayNs * completedFrames + delayNs) / (completedFrames + 1)
                }
                completedFrames++
                if (completedFrames == requests.size) {
                    PLog.d(TAG, "Capture ring: last frame arrived ${(arrivedNs - lastEstimatedEndNs) / 1_000_000} ms " +
                        "after the estimate")
                    _state.update { s ->
                        val current = s.photoCaptureProgress
                        if (current?.captureId != shot.id) s
                        else s.copy(photoCaptureProgress = current.copy(estimatedEndElapsedNs = arrivedNs, lastFrameArrived = true))
                    }
                }
                if (timestamp == null) {
                    failPhotoCapture(shot, "capture result has no timestamp", retryUltra = true)
                    return
                }
                PLog.d(TAG, "shot frame $timestamp ${focusSummary(result)}")
                shot.timestampByFrameNumber[result.frameNumber] = timestamp
                if (result.frameNumber !in shot.lostImageFrameNumbers) {
                    shot.expectedImageTimestamps.add(timestamp)
                }
                registerPhotoTimestamp(shot, timestamp)
                if (shot.failed || shot.delivered) {
                    settleFailedPhotoCapture(shot)
                    return
                }
                captureFrameMetadata(result, timestamp)?.let { pendingFrameMetadata[timestamp] = it }
                if (shot.animationCaptureResult == null) {
                    shot.animationCaptureResult = result
                }
                val image = pendingImages.remove(timestamp)
                if (image != null) {
                    processAndTriggerCapture(image, result, shot)
                } else {
                    pendingResults[timestamp] = result
                }
                val role = request.operationTag as? MultiFrameCaptureRole
                if (role == null || role == MultiFrameCaptureRole.BASE) {
                    lastCaptureResult = result
                }
                if (shot.state.hdrBracketCapturing) logHdrBracketActualExposure(request, result)
            }

            override fun onCaptureSequenceCompleted(
                session: CameraCaptureSession,
                sequenceId: Int,
                frameNumber: Long,
            ) {
                finishPhotoCaptureSequence(shot, successful = true)
                captureNormalExposureJpeg(shot, session)
            }

            override fun onCaptureSequenceAborted(session: CameraCaptureSession, sequenceId: Int) {
                if (shot.ultraHighResolutionAttempt != null && captureSession === session) {
                    failPhotoCapture(shot, "capture sequence aborted", retryUltra = true)
                }
                finishPhotoCaptureSequence(shot, successful = false)
            }

            override fun onCaptureFailed(
                session: CameraCaptureSession,
                request: CaptureRequest,
                failure: CaptureFailure,
            ) {
                val timestamp = pendingCaptureStartedTimestamps.remove(failure.frameNumber)
                shot.startedFrameNumbers.remove(failure.frameNumber)
                if (failure.wasImageCaptured() && timestamp != null) {
                    shot.expectedImageTimestamps.add(timestamp)
                } else if (!failure.wasImageCaptured()) {
                    shot.lostImageFrameNumbers.add(failure.frameNumber)
                    timestamp?.let { shot.expectedImageTimestamps.remove(it) }
                }
                if (failure.reason == CaptureFailure.REASON_ERROR) {
                    markRawHalPoisoned(shot, "frame ${failure.frameNumber} failed")
                }
                failPhotoCapture(shot, "frame ${failure.frameNumber} failed: ${failure.reason}", retryUltra = true)
            }

            override fun onCaptureBufferLost(
                session: CameraCaptureSession,
                request: CaptureRequest,
                target: Surface,
                frameNumber: Long,
            ) {
                if (target == captureSurface) {
                    shot.lostImageFrameNumbers.add(frameNumber)
                    shot.timestampByFrameNumber[frameNumber]?.let { shot.expectedImageTimestamps.remove(it) }
                    markRawHalPoisoned(shot, "image buffer lost for frame $frameNumber")
                    failPhotoCapture(shot, "image buffer lost for frame $frameNumber", retryUltra = true)
                }
            }
        }
        session.captureBurst(requests, callback, cameraHandler)
        shot.submitted = true
        // A HAL that silently drops a frame never ends the sequence; fail the shot rather than wait forever.
        // RAW bursts on the XZ1 Compact run about 0.3 s per frame beyond the exposure, so allow 1 s per frame.
        val estimatedDurationNs = maxOf(exposureDurationNs, guessedFrameNs * requests.size)
        val stallTimeoutMs = estimatedDurationNs / 1_000_000 + requests.size * 1_000L + CAPTURE_IMAGE_DELIVERY_TIMEOUT_MS
        cameraHandler?.postDelayed({
            if (shot.sequenceCompleted || shot.failed || shot.delivered) return@postDelayed
            PLog.e(TAG, "Capture sequence stalled: id=${shot.id} after ${stallTimeoutMs} ms")
            markRawHalPoisoned(shot, "capture sequence stalled")
            failPhotoCapture(shot, "capture sequence stalled")
        }, stallTimeoutMs)
        if (shot.ultraHighResolutionAttempt != null) {
            val timeout = Runnable {
                failPhotoCapture(shot, "Ultra HD capture sequence timed out", retryUltra = true)
                finishPhotoCaptureSequence(shot, successful = false)
            }
            shot.timeout = timeout
            cameraHandler?.postDelayed(timeout, CAPTURE_IMAGE_DELIVERY_TIMEOUT_MS + estimatedDurationNs / 1_000_000L)
        }
    }

    private fun startZslRing(reader: ImageReader) {
        retireZslRing("ring replaced")
        val budgetMb = (if (BuildConfig.DEBUG) SystemPropertiesUtil.get("debug.lilac.zsl.budget_mb")?.trim()?.toIntOrNull() else null)
            ?.takeIf { it > 0 } ?: ZslRing.DEFAULT_BUDGET_MB
        val ring = ZslRing(ZslRing.capacityFor(reader.width, reader.height, budgetMb))
        zslBudgetMb = budgetMb
        zslRing = ring
        burstGyroRecorder.startContinuous(cameraHandler)
        PLog.d(TAG, "zsl ring created: capacity=${ring.capacity} " +
            "frameBytes=${reader.width.toLong() * reader.height * 3 / 2} budgetMb=$budgetMb")
        updateCaptureBusy()
    }

    /** Closes every ring and pending stream frame; stream frames still in flight are closed on arrival. */
    private fun retireZslRing(reason: String) {
        val ring = zslRing
        zslRing = null
        ring?.clear()
        burstGyroRecorder.stopContinuous()
        pendingStreamImages.keys.toList().forEach { pendingStreamImages.remove(it)?.close() }
        // zslStreamResults stays: images of frames already started still arrive and must be told apart to be closed.
        if (ring != null) {
            PLog.d(TAG, "zsl ring cleared: $reason, open=${openImagesCount.get()}")
            updateCaptureBusy()
        }
    }

    private fun trimZslRing(level: Int) {
        if (level < ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) return
        val ring = zslRing ?: return
        ring.clear()
        PLog.d(TAG, "zsl ring cleared: trim memory level $level, open=${openImagesCount.get()}")
    }

    /** Points the viewfinder's repeating [builder] at the capture reader, or away from it. */
    private fun applyZslStream(builder: CaptureRequest.Builder, feed: Boolean) {
        val surface = imageReader?.surface ?: return
        if (feed) {
            builder.addTarget(surface)
            builder.setTag(ZslStreamTag)
        } else {
            builder.removeTarget(surface)
            builder.setTag(null)
        }
        zslFeedingBuilder = builder.takeIf { feed }
    }

    /** Starts or retires the ring after a setting changed whether the viewfinder may feed it. */
    private fun syncZslStream(reason: String) {
        val handler = cameraHandler ?: return
        if (Looper.myLooper() != handler.looper) {
            handler.post { syncZslStream(reason) }
            return
        }
        // Without a session, session creation owns the ring; onSessionConfigured syncs again.
        if (captureSession == null) return
        val builder = previewRequestBuilder ?: return
        val reader = imageReader ?: return
        val feed = zslActive
        if (feed == (zslRing != null)) return
        if (feed) startZslRing(reader) else retireZslRing(reason)
        applyZslStream(builder, feed)
        applyStillPostProcessingSettings(builder, _state.value, isCapture = false)
        updatePreview()
    }

    private fun onZslStreamStarted(timestamp: Long) {
        synchronized(zslStreamResults) {
            zslStreamResults[timestamp] = null
            while (zslStreamResults.size > ZSL_STREAM_TIMESTAMPS_KEPT) zslStreamResults.remove(zslStreamResults.keys.first())
        }
        // An image that came before its onCaptureStarted waits in pendingImages as a frame of no known request.
        pendingImages.remove(timestamp)?.let(::routeZslStreamImage)
    }

    private fun onZslStreamCompleted(result: TotalCaptureResult) {
        val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
        val image = pendingStreamImages.remove(timestamp)
        synchronized(zslStreamResults) {
            if (image != null) zslStreamResults.remove(timestamp)
            else if (zslStreamResults.containsKey(timestamp)) zslStreamResults[timestamp] = result
        }
        image?.let { offerZslFrame(it, result) }
    }

    /** False when [image] is not a viewfinder stream frame. */
    private fun routeZslStreamImage(image: SafeImage): Boolean {
        val timestamp = image.timestamp
        val result = synchronized(zslStreamResults) {
            if (!zslStreamResults.containsKey(timestamp)) return false
            zslStreamResults[timestamp]?.also { zslStreamResults.remove(timestamp) }
        }
        if (result != null) {
            offerZslFrame(image, result)
            return true
        }
        pendingStreamImages.put(timestamp, image)?.close()
        while (pendingStreamImages.size > ZSL_PENDING_STREAM_IMAGES_MAX) {
            pendingStreamImages.keys.minOrNull()?.let { pendingStreamImages.remove(it)?.close() }
        }
        val handler = cameraHandler
        // A retirement on another thread may have emptied the pending images just before this one went in.
        if (zslRing == null || handler == null) {
            if (pendingStreamImages.remove(timestamp, image)) image.close()
        } else {
            handler.postDelayed({
                if (pendingStreamImages.remove(timestamp, image)) image.close()
            }, ZSL_STREAM_IMAGE_TIMEOUT_MS)
        }
        return true
    }

    private fun offerZslFrame(image: SafeImage, result: TotalCaptureResult) {
        val ring = zslRing
        if (ring == null) {
            image.close()
            return
        }
        val frame = ZslFrame(image, result, image.timestamp)
        zslCollectingShot?.let { if (takeZslAfterFrame(it, frame)) return }
        ring.offer(frame)
        // A retirement on another thread may have emptied the ring just before this frame went in.
        if (zslRing !== ring) ring.clear()
        val now = SystemClock.elapsedRealtime()
        if (now - zslLastLogMs >= ZSL_LOG_INTERVAL_MS) {
            zslLastLogMs = now
            PLog.d(TAG, "zsl ring held=${ring.size} open=${openImagesCount.get()}")
        }
    }

    /** Whether a shot of [state] on [reader] may use ring frames: an AE-auto YUV shot taken without the torch. */
    private fun zslEligible(state: CameraState, reader: ImageReader): Boolean =
        // Front still requests carry a JPEG target that removes a dim-light pink cast; stream frames have none.
        zslActive && reader === imageReader && state.isAutoExposure && !frontStillJpegActive && !shouldUseMultiFrameTorch(state)

    /** Why a press of [state] on [reader] does not use the ring: null with the setting off or when the ring serves it. */
    private fun zslSkipReason(state: CameraState, reader: ImageReader): String? = when {
        !state.zeroShutterLag -> null
        state.isNightMode -> "night"
        state.flashMode != 0 -> "flash"
        state.useLivePhoto -> "live photo"
        state.useMultipleExposure -> "multiple exposure"
        state.burstCapturing -> "continuous burst"
        !state.isAutoExposure -> "manual exposure"
        frontStillJpegActive -> "front still JPEG"
        state.useRaw -> "raw"
        shouldUseMultiFrameTorch(state) -> "torch"
        state.captureMode != CaptureMode.PHOTO -> "not photo mode"
        zslRing == null || !zslEligible(state, reader) -> "no ring"
        else -> null
    }

    private fun logZslSkip(reason: String) = PLog.i(TAG, "zsl skipped: $reason")

    /**
     * Starts [shot] with the ring frames that match the press when it is a plain AE-auto stack, and collects any
     * frames still missing from the stream. False leaves the shot to the capture-request path.
     */
    private fun startZslCapture(shot: PhotoCaptureContext, reader: ImageReader, reference: CaptureResult?): Boolean {
        zslSkipReason(shot.state, reader)?.let { logZslSkip(it); return false }
        val ring = zslRing ?: return false
        // A JPGmax bracket takes its own ring frames and logs its own miss.
        if (!zslEligible(shot.state, reader) || shouldUseJpgMaxHdrCapture(shot.state, false)) return false
        val accept = reference?.let { zslFrameFilter(it) }
        if (accept == null) {
            logZslSkip("no matching frame")
            return false
        }
        val frameCount = shot.expectedFrames
        // Frames taken from the ring become the shot's, so they must fit beside the other shots' buffers.
        val room = CAPTURE_READER_MAX_IMAGES - zslReservedImages() - (shotImagesOccupied() - shot.reservedFrames)
        val maxTake = if (frameCount == 1) 1 else minOf(room, MultiFrameConfig.MAX_FRAME_COUNT)
        val taken = ring.takeNewest(maxTake, accept)
        // With focus moving at the press every stored frame is soft; capture requests would be too, so wait for the stream.
        if (taken.isEmpty() && !(reference != null && lensMoving(reference))) {
            PLog.d(TAG, "zsl: no ring frame matches the press, capturing with requests")
            logZslSkip("no matching frame")
            return false
        }
        // Taken frames not yet handed to the shot; closed in the finally if anything throws.
        val unhanded = taken.toMutableList()
        val total = maxOf(frameCount, taken.size).coerceIn(1, MultiFrameConfig.MAX_FRAME_COUNT)
        val after = total - taken.size
        val builder = previewRequestBuilder
        try {
            shot.fromStream = true
            shot.zslFramesBeforePress = taken.size
            shot.zslPressTimestampNs = taken.lastOrNull()?.timestampNs
            shot.zslAccept = accept
            shot.expectedFrames = total
            shot.reservedFrames = after
            shot.animationCaptureResult = taken.lastOrNull()?.result
            PLog.i(TAG, "zsl k=${taken.size} after=$after total=$total budgetMb=$zslBudgetMb")
            updateCaptureBusy()
            shot.zslLocksBefore = builder?.let { it.get(CaptureRequest.CONTROL_AE_LOCK) to it.get(CaptureRequest.CONTROL_AWB_LOCK) }
            zslCollectingShot = shot
            while (unhanded.isNotEmpty()) {
                val frame = unhanded.removeAt(0)
                if (shot.failed) {
                    frame.image.close()
                } else {
                    shot.acquiredTimestamps.add(frame.timestampNs)
                    processAndTriggerCapture(frame.image, frame.result, shot)
                }
            }
        } finally {
            unhanded.forEach { it.image.close() }
        }
        if (shot.failed) return true
        if (after == 0) {
            endZslCollection(shot, successful = true)
            return true
        }
        // lilac: re-sending the viewfinder request mid-shot makes Sony's HAL fault on the GPU while the merge runs,
        // and the failed GPU reset freezes the whole phone. The frame filter already drops frames whose exposure moved.
        if (IS_LILAC) {
            shot.zslLocksBefore = null
        } else {
            val characteristics = getActiveOpenCameraCharacteristics()
            builder?.apply {
                if (characteristics?.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true) {
                    set(CaptureRequest.CONTROL_AE_LOCK, true)
                }
                if (characteristics?.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true) {
                    set(CaptureRequest.CONTROL_AWB_LOCK, true)
                }
            }
            updatePreview()
        }
        // The stream can stop feeding the reader mid-shot (a setting change retires the ring), or never match again.
        val timeout = Runnable {
            shot.timeout = null
            stackZslFramesHeld(shot, "timed out")
        }
        shot.timeout = timeout
        cameraHandler?.postDelayed(timeout, ZSL_AFTER_FRAMES_TIMEOUT_MS + after * ZSL_AFTER_FRAME_TIMEOUT_MS)
        return true
    }

    /** Hands a stream [frame] to the collecting [shot]; false when the frame stays with the ring. */
    private fun takeZslAfterFrame(shot: PhotoCaptureContext, frame: ZslFrame): Boolean {
        if (shot.failed || shot.frames.size >= shot.expectedFrames) return false
        if (shot.zslAccept?.invoke(frame) != true) {
            // Focus moving is waited out by the filter's own bound, so only other rejections count here.
            if (lensMoving(frame.result)) return false
            // AE may have locked away from the press; waiting would only reach the timeout.
            if (++shot.zslAfterRejections >= ZSL_AFTER_REJECTIONS_MAX) stackZslFramesHeld(shot, "rejected $ZSL_AFTER_REJECTIONS_MAX frames in a row")
            return false
        }
        shot.zslAfterRejections = 0
        if (shot.animationCaptureResult == null) shot.animationCaptureResult = frame.result
        accountAcquiredPhotoImage(shot, frame.timestampNs)
        processAndTriggerCapture(frame.image, frame.result, shot)
        if (!shot.failed && shot.frames.size == shot.expectedFrames) endZslCollection(shot, successful = true)
        return true
    }

    /** Ends a stream shot that is still missing frames with the frames it holds. */
    private fun stackZslFramesHeld(shot: PhotoCaptureContext, why: String) {
        if (zslCollectingShot !== shot) return
        PLog.w(TAG, "zsl: after-frames $why: got ${shot.frames.size - shot.zslFramesBeforePress} of " +
            "${shot.expectedFrames - shot.zslFramesBeforePress}; stacking ${shot.frames.size}")
        shot.expectedFrames = shot.frames.size
        shot.reservedFrames = 0
        // A shot that waited out focus may hold no frame at all.
        endZslCollection(shot, successful = shot.frames.isNotEmpty())
    }

    /** Ends a stream shot as the end of a capture sequence would, then gives the viewfinder back its locks. */
    private fun endZslCollection(shot: PhotoCaptureContext, successful: Boolean) {
        if (zslCollectingShot !== shot) return
        zslCollectingShot = null
        shot.timeout?.let { cameraHandler?.removeCallbacks(it) }
        shot.timeout = null
        finishPhotoCaptureSequence(shot, successful)
        // The preview reset after a shot clears AE lock, which would drop a half-press hold; one released
        // during the shot stays released.
        val builder = previewRequestBuilder ?: return
        val (aeLock, awbLock) = shot.zslLocksBefore ?: return
        aeLock?.let { builder.set(CaptureRequest.CONTROL_AE_LOCK, it && shutterKeyHold) }
        awbLock?.let { builder.set(CaptureRequest.CONTROL_AWB_LOCK, it) }
        updatePreview()
    }

    /**
     * Keeps stream frames that match the newest viewfinder result at the press: exposure time x ISO within 5 %,
     * within 1.5 s, not taken while focus moves (until [ZSL_LENS_SETTLE_WAIT_NS] after the press), and with the same
     * crop, zoom and physical camera.
     */
    private fun zslFrameFilter(reference: CaptureResult): ((ZslFrame) -> Boolean)? {
        val pressNs = reference.get(CaptureResult.SENSOR_TIMESTAMP) ?: return null
        var pressExposure = zslExposureProduct(reference)
        // A focus tap also re-meters, and the shot locks AE after the press; with focus moving at the press no stored
        // frame is taken, so the first frame after the press sets the exposure to match.
        var matchFirstAfterPress = lensMoving(reference)
        var noExposureLogged = false
        var lensMovingAccepted = 0
        return accept@{ frame ->
            PLog.d(TAG, "zsl frame ${frame.timestampNs} ${focusSummary(frame.result)}")
            if (abs(frame.timestampNs - pressNs) > ZSL_PRESS_WINDOW_NS) {
                PLog.d(TAG, "zsl reject: frame ${frame.timestampNs} vs press $pressNs, more than 1.5 s apart")
                return@accept false
            }
            // A key either result lacks counts as a match.
            ZSL_FIELD_OF_VIEW_KEYS.firstOrNull { key ->
                val frameValue = frame.result.get(key)
                val pressValue = reference.get(key)
                frameValue != null && pressValue != null && frameValue != pressValue
            }?.let { key ->
                PLog.d(TAG, "zsl reject ${frame.timestampNs}: ${key.name} differs from the press")
                return@accept false
            }
            val lensMoving = lensMoving(frame.result)
            if (lensMoving && frame.timestampNs - pressNs < ZSL_LENS_SETTLE_WAIT_NS) {
                PLog.d(TAG, "zsl reject ${frame.timestampNs}: lens moving")
                return@accept false
            }
            val exposure = zslExposureProduct(frame.result)
            if (matchFirstAfterPress && exposure != null && frame.timestampNs > pressNs) {
                matchFirstAfterPress = false
                PLog.d(TAG, "zsl: focus moved at the press, matching exposure x ISO $exposure of the first frame after it")
                pressExposure = exposure
            }
            val base = pressExposure
            if (exposure == null || base == null) {
                // lilac's front camera reports no exposure time or ISO
                if (!noExposureLogged) {
                    noExposureLogged = true
                    PLog.d(TAG, "zsl: no exposure metadata, frames matched on time alone")
                }
            } else if (abs(exposure - base) > ZSL_EXPOSURE_TOLERANCE * base) {
                PLog.d(TAG, "zsl reject ${frame.timestampNs}: exposure x ISO $exposure vs press $base")
                return@accept false
            }
            if (lensMoving) PLog.w(TAG, "zsl: lens moving, accepted after fallback (${++lensMovingAccepted})")
            true
        }
    }

    private val ZSL_FIELD_OF_VIEW_KEYS = listOf(
        CaptureResult.SCALER_CROP_REGION,
        CaptureResult.CONTROL_ZOOM_RATIO,
        CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID,
    )

    /** Whether focus was moving while [result]'s frame was exposed: the lens says so, or AF is scanning. */
    private fun lensMoving(result: CaptureResult): Boolean {
        val af = result.get(CaptureResult.CONTROL_AF_STATE)
        return result.get(CaptureResult.LENS_STATE) == CaptureResult.LENS_STATE_MOVING ||
            af == CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN || af == CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN
    }

    private fun focusSummary(result: CaptureResult): String =
        "lens=${result.get(CaptureResult.LENS_STATE)} af=${result.get(CaptureResult.CONTROL_AF_STATE)} " +
            "focus=${result.get(CaptureResult.LENS_FOCUS_DISTANCE)}"

    private fun zslExposureProduct(result: CaptureResult): Double? {
        val exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.takeIf { it > 0L } ?: return null
        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)?.takeIf { it > 0 } ?: return null
        return exposureNs.toDouble() * iso
    }

    private fun trackImage(image: Image?, ultraHighResolutionStill: Boolean = false): SafeImage? {
        image ?: return null
        openImagesCount.incrementAndGet()
        // while the ring runs, the reader listener recomputes after routing, so stream frames do not flicker it
        if (zslRing == null) updateCaptureBusy()
        if (!ultraHighResolutionStill) return SafeImage(image, this)
        acquiredUltraHighResolutionStills.incrementAndGet()
        return SafeImage(image, this) { acquiredUltraHighResolutionStills.decrementAndGet() }
    }

    private fun getCaptureTimestamp(result: TotalCaptureResult): Long? {
        val frameNumber = result.frameNumber
        val startedTimestamp = pendingCaptureStartedTimestamps.remove(frameNumber)
        return result.get(CaptureResult.SENSOR_TIMESTAMP) ?: startedTimestamp
    }

    private fun stopShotSensors(closingCamera: Boolean = false) {
        // Bracketing reads the gyro at the press to size its long shutter, so it keeps running with the viewfinder.
        // shortcut: turning bracketing off leaves it on until the next shot or camera close; fine for a test switch.
        burstGyroRecorder.stop()
        if (closingCamera || !_state.value.isJpgMaxHdrEnabled) burstGyroRecorder.stopSession()
        ambientLightReader.stop()
    }

    /**
     * lilac front camera, "Accurate" colour: a small JPEG output whose images are dropped. A still request that targets a
     * JPEG gets Sony's still processing for its YUV output too: about 1/15 s instead of 1/30 s and colours as in
     * Sony's own JPEG, without the violet-magenta black floor of plain YUV requests. It costs about 240 ms per frame,
     * and it holds per request only, so every burst frame carries it.
     */
    private fun frontStillJpegReader(captureFormat: Int, characteristics: CameraCharacteristics): ImageReader? {
        if (!DeviceQuirks.isLilac || !_state.value.frontStillJpeg ||
            captureFormat == ImageFormat.RAW_SENSOR || captureFormat == ImageFormat.RAW10 ||
            characteristics.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_FRONT
        ) return null
        val sizes = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.JPEG).orEmpty()
        // any size works the same and is as slow; the smallest at least 640 wide keeps the encoder's work small
        val size = sizes.filter { it.width >= 640 }.minByOrNull { it.width.toLong() * it.height }
            ?: sizes.maxByOrNull { it.width.toLong() * it.height } ?: return null
        // measured on lilac: frames about 240 ms apart against an advertised 200 ms stall
        frontStillJpegStallNs = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputStallDuration(ImageFormat.JPEG, size)?.takeIf { it > 0L } ?: 200_000_000L
        PLog.i(TAG, "Front still JPEG on: ${size.width}x${size.height} beside the YUV stills, images dropped, " +
            "stall ${frontStillJpegStallNs / 1_000_000} ms")
        return ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2).apply {
            setOnImageAvailableListener({ reader ->
                while (true) {
                    val image = reader.acquireNextImage() ?: break
                    image.close()
                }
            }, cameraHandler)
        }
    }

    /** The id of the shot whose first companion JPEG has [timestamp], when it is to be kept. */
    private fun takeRawCompanionJpeg(timestamp: Long): Long? =
        if (!keepRawCompanionJpeg) null else synchronized(companionJpegShotIds) { companionJpegShotIds.remove(timestamp) }

    private fun processOrBufferImageForCaptureResult(image: SafeImage) {
        val timestamp = image.timestamp
        if (timestamp in discardedCaptureTimestamps) {
            image.close()
            return
        }
        val shot = photoCaptureByTimestamp[timestamp]
        if (shot != null) {
            if (shot.delivered) {
                image.close()
                return
            }
            accountAcquiredPhotoImage(shot, timestamp)
            if (shot.failed) {
                image.close()
                settleFailedPhotoCapture(shot)
                return
            }
        }
        val pendingResult = pendingResults.remove(timestamp)
        if (pendingResult != null && shot != null) {
            processAndTriggerCapture(image, pendingResult, shot)
        } else {
            pendingImages.put(timestamp, image)?.close()
            // An Image callback can precede onCaptureStarted. Keep it until its
            // request timestamp arrives; never assign it using current UI state.
            if (shot == null) {
                cameraHandler?.postDelayed({
                    if (photoCaptureByTimestamp[timestamp] == null &&
                        pendingImages.remove(timestamp, image)
                    ) {
                        PLog.w(TAG, "Discarding image without a capture request: timestamp=$timestamp")
                        image.close()
                    }
                }, CAPTURE_IMAGE_DELIVERY_TIMEOUT_MS)
            }
        }
    }

    private fun gyroWindowExposureNs(
        result: CaptureResult?,
        sensorTimestampNs: Long,
        shot: PhotoCaptureContext,
    ): Long {
        val request = result?.request
        val manualExposure = request?.get(CaptureRequest.CONTROL_AE_MODE) == CaptureRequest.CONTROL_AE_MODE_OFF ||
            request?.get(CaptureRequest.CONTROL_MODE) == CaptureRequest.CONTROL_MODE_OFF
        val frameNumber = result?.frameNumber
        return GyroWindowSpan.exposureNs(
            resultExposureNs = result?.get(CaptureResult.SENSOR_EXPOSURE_TIME),
            manualRequestExposureNs = request?.get(CaptureRequest.SENSOR_EXPOSURE_TIME)?.takeIf { manualExposure },
            frameDurationNs = result?.get(CaptureResult.SENSOR_FRAME_DURATION),
            startTimestampNs = sensorTimestampNs,
            neighbourStartTimestampsNs = frameNumber?.let {
                listOf(shot.timestampByFrameNumber[it - 1], shot.timestampByFrameNumber[it + 1])
            }.orEmpty(),
        )
    }

    private fun captureFrameMetadata(
        result: TotalCaptureResult,
        sensorTimestampNs: Long,
    ): CapturedFrameMetadata? {
        val exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return null
        val sensitivityIso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return null
        val exposureProduct = RawExposureMath.productOrNull(exposureTimeNs, sensitivityIso)
            ?: return null
        val desiredExposureProduct = RawExposureMath.requestedProductOrNull(result.request)
        val channelNoiseProfile = captureChannelNoiseProfile(result)
        val framePhysicalCameraId = activeOutputPhysicalCameraId
            ?: result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
        val sensorCharacteristics = framePhysicalCameraId
            ?.let { cameraId ->
                getCameraCharacteristicsOrNull(cameraId, "RAW frame gain limits")
            }
            ?: getActiveOpenCameraCharacteristics()
        val sensitivityLimits = sensorSensitivityLimits(sensorCharacteristics)
        return CapturedFrameMetadata(
            sensorTimestampNs = sensorTimestampNs,
            frameNumber = result.frameNumber,
            exposureTimeNs = exposureTimeNs,
            sensitivityIso = sensitivityIso,
            minimumSensitivityIso = sensitivityLimits.minimumIso,
            maximumAnalogSensitivityIso = sensitivityLimits.maximumAnalogIso,
            exposureProduct = exposureProduct,
            focusDistanceDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: Float.NaN,
            lensState = result.get(CaptureResult.LENS_STATE),
            rollingShutterSkewNs = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW),
            gyroWindow = burstGyroRecorder.exposureWindow(sensorTimestampNs, exposureTimeNs),
            channelNoiseProfile = channelNoiseProfile,
            multiFrameCaptureRole = result.request.operationTag as? MultiFrameCaptureRole,
            desiredExposureProduct = desiredExposureProduct,
            dynamicBlackLevelByCfaPosition = result
                .get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
                ?.takeIf { it.size >= 4 }
                ?.copyOf(4),
        )
    }

    private data class SensorSensitivityLimits(
        val minimumIso: Int,
        val maximumAnalogIso: Int,
    )

    private fun sensorSensitivityLimits(
        characteristics: CameraCharacteristics?,
    ): SensorSensitivityLimits = SensorSensitivityLimits(
        minimumIso = characteristics
            ?.readMetadataOrNull(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            ?.lower
            ?: 0,
        maximumAnalogIso = characteristics
            ?.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY)
            ?: 0,
    )

    private fun captureChannelNoiseProfile(result: CaptureResult): FloatArray? {
        return result.get(CaptureResult.SENSOR_NOISE_PROFILE)
            ?.takeIf { it.isNotEmpty() }
            ?.let { profile ->
                FloatArray(profile.size * 2) { coefficientIndex ->
                    val pair = profile[coefficientIndex / 2]
                    val coefficient = if ((coefficientIndex and 1) == 0) {
                        pair.first
                    } else {
                        pair.second
                    }
                    coefficient.toFloat().takeIf { it.isFinite() && it >= 0f } ?: 0f
                }
            }
    }

    private fun logRawIspCcmComparison(
        shot: PhotoCaptureContext,
        still: CaptureResult,
        stillCameraId: String?,
        stillActivePhysicalId: String?,
    ) {
        shot.inspectRawIspCcm = false
        val preview = shot.previewColorResult
        shot.previewColorResult = null
        val stillCcm = still.readMetadataOrNull(CaptureResult.COLOR_CORRECTION_TRANSFORM, stillCameraId)
            ?.let(::extractMatrix3x3)
        if (stillCcm != null && stillCcm.indices.any { index ->
                val identity = if (index % 4 == 0) 1f else 0f
                abs(stillCcm[index] - identity) >= 0.001f
            }
        ) return

        val previewActivePhysicalId = preview?.readMetadataOrNull(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
        val previewFrame = if (preview != null) {
            val physicalResults = preview.physicalCameraResults
            stillCameraId?.let(physicalResults::get)
                ?: previewActivePhysicalId?.let(physicalResults::get)
                ?: preview
        } else null
        val previewCcm = previewFrame?.readMetadataOrNull(CaptureResult.COLOR_CORRECTION_TRANSFORM)
            ?.let(::extractMatrix3x3)

        fun describe(frame: CaptureResult, ccm: FloatArray?): String {
            val cameraId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) frame.cameraId else null
            val request = frame.request
            val gains = frame.readMetadataOrNull(CaptureResult.COLOR_CORRECTION_GAINS, cameraId)
                ?.let { listOf(it.red, it.greenEven, it.greenOdd, it.blue) }
            val timestamp = frame.readMetadataOrNull(CaptureResult.SENSOR_TIMESTAMP, cameraId)
            return "frame=${frame.frameNumber} camera=$cameraId ts=$timestamp " +
                "ccmRequest=${request.get(CaptureRequest.COLOR_CORRECTION_MODE)} " +
                "ccmResult=${frame.readMetadataOrNull(CaptureResult.COLOR_CORRECTION_MODE, cameraId)} " +
                "awbRequest=${request.get(CaptureRequest.CONTROL_AWB_MODE)} " +
                "awbLock=${request.get(CaptureRequest.CONTROL_AWB_LOCK)} " +
                "awbState=${frame.readMetadataOrNull(CaptureResult.CONTROL_AWB_STATE, cameraId)} " +
                "gains=$gains ccm=${ccm?.contentToString()}"
        }

        PLog.i(
            TAG,
            "RAW_ISP_CCM_COMPARISON captureId=${shot.id} selected=${shot.state.currentCameraId} " +
                "rawCamera=$stillCameraId stillActivePhysical=$stillActivePhysicalId " +
                "previewActivePhysical=$previewActivePhysicalId " +
                "still={${describe(still, stillCcm)}} preview={${previewFrame?.let { describe(it, previewCcm) }}}",
        )
    }

    // 快门音效播放回调
    var onPlayShutterSound: (() -> Unit)? = null

    // 相机错误回调（供上层处理错误恢复）
    // errorCode: CameraDevice 的错误代码或自定义错误码
    // canRetry: 是否可以重试打开相机
    var onCameraError: ((errorCode: Int, message: String, canRetry: Boolean) -> Unit)? = null
    var onUltraHighResolutionFailure: ((exhausted: Boolean) -> Unit)? = null
    var onRawPreviewFallback: (() -> Unit)? = null

    /**
     * Runs on the camera thread: false before the preview stream can stop (its buffers are then
     * freed), true once a new preview session runs. The preview renderer must stop sampling the
     * camera texture synchronously, so this is not a StateFlow.
     */
    var onPreviewStreamActive: ((Boolean) -> Unit)? = null

    fun onImageRelease() {
        if (openImagesCount.decrementAndGet() == 0) {
            checkAndClosePendingReaders()
        }
        updateCaptureBusy()
    }

    /**
     * lilac: a 12 MP HDR bracket taken while an earlier shot was still in the camera got the app killed for memory,
     * both beside another bracket's 13 frames and beside a Pro merge (whose frames are no longer reader images).
     * So a bracket waits until earlier shots are saved; the shutter shows it as busy.
     */
    private fun lilacBracketWaits(state: CameraState, reader: ImageReader): Boolean =
        IS_LILAC && !isRawCaptureReader(reader) && shouldUseJpgMaxHdrCapture(state, false) &&
            !shouldUseMultiFrameTorch(state) &&
            (shotImagesOccupied() > 0 || com.hinnka.mycamera.render.RenderQueue.shotsInCamera > 0)

    /**
     * Mirrors the refusals in [reservePhotoCapture] so the shutter button can show them before a press:
     * the lilac RAW and bracket guards, and buffers too full for the next shot (Photo mode shots still being stacked hold their frames).
     */
    private fun updateCaptureBusy() {
        val reader = imageReader
        val open = openImagesCount.get()
        val rawBusy = IS_LILAC && isRawCaptureReader(reader) && open > 0
        val full = reader != null &&
            shotImagesOccupied() + captureImageRequestCount(_state.value, reader) >
            CAPTURE_READER_MAX_IMAGES - zslReservedImages()
        val busy = rawBusy || full || (reader != null && lilacBracketWaits(_state.value, reader))
        _state.update { if (it.captureBusy == busy) it else it.copy(captureBusy = busy) }
    }

    private fun resolveImageReaderMaxImages(): Int = CAPTURE_READER_MAX_IMAGES

    /** Reader buffers held or promised for shots; viewfinder stream frames are left out. */
    private fun shotImagesOccupied(): Int =
        (openImagesCount.get() - (zslRing?.size ?: 0) - pendingStreamImages.size).coerceAtLeast(0) + reservedImageCount()

    /** Reader buffers kept for the viewfinder stream, so a shot always has room. */
    private fun zslReservedImages(): Int = zslRing?.let { it.capacity + ZSL_PENDING_STREAM_IMAGES_MAX } ?: 0

    private fun captureImageRequestCount(state: CameraState, reader: ImageReader): Int = when {
        shouldUseJpgMaxHdrCapture(state, isRawCaptureReader(reader)) && !shouldUseMultiFrameTorch(state) ->
            buildHdrBracketEvOffsets(resolveHdrBracketZeroEvFrameCount(state)).size
        state.requiresMultiFrameCaptureSequence -> state.activeMultiFrameCount
        else -> 1
    }

    private fun canAcquireImage(logPrefix: String): Boolean {
        val openImages = openImagesCount.get()
        if (openImages >= imageReaderMaxImages) {
            PLog.w(TAG, "$logPrefix ($openImages/$imageReaderMaxImages), skipping acquire")
            return false
        }
        return true
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureStarted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            timestamp: Long,
            frameNumber: Long
        ) {
            super.onCaptureStarted(session, request, timestamp, frameNumber)
            if (request.operationTag === ZslStreamTag) {
                onZslStreamStarted(timestamp)
                return
            }
            if (session === captureSession && rawPreviewReader != null) {
                noteRawPreviewStarted(frameNumber, timestamp)
            }
            val tag = request.tag as? StillFlashRequestTag ?: return
            val pending = stillFlashPrecapture ?: return
            if (tag.generation == pending.generation && tag.phase == pending.phase && tag.isTrigger) {
                pending.triggerFrameNumber = frameNumber
            }
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: CaptureFailure,
        ) {
            if (request.get(CaptureRequest.CONTROL_AF_TRIGGER) == CaptureRequest.CONTROL_AF_TRIGGER_START) {
                pointAfTriggerPending = false
            }
            if (session === captureSession && rawPreviewReader != null) {
                discardFailedRawPreviewFrame(failure.frameNumber)
                if (failure.reason == CaptureFailure.REASON_ERROR && failure.wasImageCaptured()) {
                    noteRawPreviewFailure(request, failure.frameNumber, RawPreviewFailure.RESULT)
                }
            }
            val flashTag = request.tag as? StillFlashRequestTag
            if (flashTag != null) {
                val pending = stillFlashPrecapture ?: return
                if (flashTag.generation == pending.generation && flashTag.phase == pending.phase) {
                    abortStillFlashPrecapture("request failed: frame=${failure.frameNumber} reason=${failure.reason}")
                }
                return
            }
        }

        override fun onCaptureBufferLost(
            session: CameraCaptureSession,
            request: CaptureRequest,
            target: Surface,
            frameNumber: Long,
        ) {
            if (session === captureSession && target == rawPreviewReader?.surface) {
                discardFailedRawPreviewFrame(frameNumber)
                noteRawPreviewFailure(request, frameNumber, RawPreviewFailure.BUFFER)
            }
        }

        override fun onCaptureSequenceAborted(session: CameraCaptureSession, sequenceId: Int) {
            if (session !== captureSession) return
            stillFlashPrecapture?.let { pending ->
                if (sequenceId == pending.triggerSequenceId || sequenceId == pending.repeatingSequenceId) {
                    abortStillFlashPrecapture("capture sequence aborted: $sequenceId")
                    return
                }
            }
        }

        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            super.onCaptureCompleted(session, request, result)
            if (request.operationTag === ZslStreamTag) onZslStreamCompleted(result)
            if (session === captureSession && _state.value.captureMode == CaptureMode.VIDEO) updateSlowMotionDark(result)

            if (session === captureSession) {
                val physicalCameraId = activeOutputPhysicalCameraId
                    ?: result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
                val cameraId = physicalCameraId ?: getActiveOpenCameraId()
                val physicalResult = physicalCameraId?.let { result.physicalCameraResults[it] }
                val externalLens = realtimeStabilizationCoordinator.externalLensStabilizationConfig
                activeOpticalCameraId = cameraId
                recordOpticalFrameInversion(result, physicalResult, externalLens.isInvertedFor(cameraId))
                if (rawPreviewReader != null) matchRawPreviewResult(result)
                if (_state.value.previewFirstFrameTimestampNs == null) {
                    result.get(CaptureResult.SENSOR_TIMESTAMP)?.let { timestamp ->
                        _state.update { it.copy(previewFirstFrameTimestampNs = timestamp) }
                    }
                }
                if (session === captureSession) {
                    submitCurrentStabilizationResult(request, result, cameraId, physicalResult, externalLens)
                }
            }

            lastCaptureResult = result
            logVideoCaptureStats(result)
            if (session === captureSession) updateEnginePreviewSource(result)

            // 处理拍照状态机
            processStillFlashPrecapture(request, result)
            processMultiFrameTorchWarmupState(request, result)
            if (session === captureSession) {
                readLaser(result)
                handleSubjectResult(result)
                handleHintResult(result)
            }

            // 监听对焦状态
            val afState = result.get(CaptureResult.CONTROL_AF_STATE)
            val afStateChanged = afState != null && afState != lastAfState
            if (afStateChanged) {
                lastAfState = afState
            }
            if (pointAfTriggerPending && (
                    result.request.get(CaptureRequest.CONTROL_AF_TRIGGER) == CaptureRequest.CONTROL_AF_TRIGGER_START ||
                        afState == CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN
                    )
            ) {
                pointAfTriggerPending = false
            }
            if (_state.value.isAutoFocus && _state.value.isFocusing && !pointAfTriggerPending) {
                when (afState) {
                    CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> {
                        logFocusTerminalResult(result, afState)
                        _state.update { s -> s.copy(isFocusing = false, focusSuccess = true) }
                        // 只在首次锁定时记录一次，后续 AF 狩猎重新锁定不再覆盖
                        if (!_state.value.isFocusLocked && !isFocusLockedWaitingForSceneChange) {
                            recordFocusLockExposure(result)
                        }
                    }

                    CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> {
                        logFocusTerminalResult(result, afState)
                        _state.update { s -> s.copy(isFocusing = false, focusSuccess = false) }
                        if (!_state.value.isFocusLocked && !isFocusLockedWaitingForSceneChange) {
                            recordFocusLockExposure(result)
                        }
                        if (_state.value.focusPointSource == FocusPointSource.MANUAL && parkLensIfFar("tap focus missed")) {
                            // The parked lens is the new reference, so the scene watch does not read the move as a change.
                            focusLockedReferenceDistance = previewRequestBuilder?.get(CaptureRequest.LENS_FOCUS_DISTANCE) ?: 0f
                            focusLockSettleFrames = FOCUS_LOCK_SETTLE_FRAMES
                        }
                    }
                }
            }

            // 独立测光会主动改变曝光，期间保留用户选定的 AF 点，直到重新点按或解锁。
            // 其余状态在对焦后持续监测曝光变化和焦距跳变。
            if (_state.value.isAutoFocus && isFocusLockedWaitingForSceneChange && _state.value.meteringPoint == null && !shutterKeyHold) {
                // 对焦锁定后前几帧镜头还在微调，跳过不检测
                if (focusLockSettleFrames > 0) {
                    focusLockSettleFrames--
                } else {
                    val currentIso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                    val currentExposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                    val currentFocusDistance = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f
                    var sceneChanged = false

                    if (sceneExposureReferencePending &&
                        result.get(CaptureResult.CONTROL_AE_STATE) != CaptureResult.CONTROL_AE_STATE_SEARCHING
                    ) {
                        updateFocusLockSceneReference(result)
                        sceneExposureReferencePending = false
                    }

                    // 1. 曝光变化检测
                    if (!sceneExposureReferencePending && focusLockedReferenceIso > 0 && focusLockedReferenceExposureNs > 0 &&
                        currentIso > 0 && currentExposure > 0L
                    ) {
                        val refProduct = focusLockedReferenceIso.toDouble() * focusLockedReferenceExposureNs.toDouble()
                        val curProduct = currentIso.toDouble() * currentExposure.toDouble()
                        if (refProduct > 0) {
                            val ratio = if (curProduct > refProduct) curProduct / refProduct else refProduct / curProduct
                            if (ratio > SCENE_CHANGE_EXPOSURE_RATIO) {
//                                PLog.d(TAG, "scene change: exposure ratio=$ratio")
                                sceneChanged = true
                            }
                        }
                    }

                    // 2. 焦距跳变检测：逐帧跟踪，CONTINUOUS_PICTURE 模式下 AF 系统持续工作
                    //    当场景距离变化时，AF 会重新对焦导致焦距大幅跳变
                    if (focusLockedReferenceDistance > 0f && currentFocusDistance > 0f) {
                        val delta = abs(currentFocusDistance - focusLockedReferenceDistance)
                        if (delta > SCENE_CHANGE_FOCUS_DISTANCE_DELTA) {
//                            PLog.d(TAG, "scene change: focusDistance delta=$delta (ref=$focusLockedReferenceDistance, cur=$currentFocusDistance)")
                            sceneChanged = true
                        }
                    }

                    if (sceneChanged) {
                        if (isEyeTargetRecentlySeen()) {
                            // 人眼目标仍在持续更新时，以当前状态作为新的参考，避免场景变化
                            // 检测把正在跟踪的人眼区域恢复成全画面连续对焦。
                            updateFocusLockSceneReference(result)
                            sceneChangeFrameCount = 0
                        } else {
                            sceneChangeFrameCount++
                            if (sceneChangeFrameCount >= SCENE_CHANGE_CONFIRM_FRAMES) {
                                PLog.d(TAG, "Scene changed: tap focus released")
                                restoreContinuousAf(preserveMeteringPoint = _state.value.focusPointSource == FocusPointSource.EYE)
                            }
                        }
                    } else {
                        sceneChangeFrameCount = 0
                    }
                }
            }

            // 获取相机实际使用的参数
            val actualIso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            val actualExposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val aeMode = result.get(CaptureResult.CONTROL_AE_MODE)
            // 判断是否为自动曝光模式（包括所有 AE_MODE_ON 的变体）
            val isAutoExposure = aeMode == CaptureResult.CONTROL_AE_MODE_ON
                    || aeMode == CaptureResult.CONTROL_AE_MODE_ON_AUTO_FLASH
                    || aeMode == CaptureResult.CONTROL_AE_MODE_ON_ALWAYS_FLASH
            val exposureCompensation = result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION) ?: 0
            if (session === captureSession && apertureSelectedCameraId == _state.value.currentCameraId) {
                updatePhysicalApertureFromResult(result)
            }
            val focusDistance = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f

            // 关键修复：只在自动曝光模式下更新 ISO 和快门速度
            // 手动模式下保持用户设置不变（因为预览使用的是限制后的曝光时间，不是用户设置的值）
            val currentState = _state.value
            val readAutoExposure = session === captureSession && isAutoExposure &&
                currentState.currentCameraId == apertureSelectedCameraId &&
                usesCameraAutoExposure(currentState)
            _state.update { s -> s.copy(
                iso = if (readAutoExposure && s.isIsoAuto) actualIso ?: s.iso else s.iso,
                shutterSpeed = if (readAutoExposure && s.isShutterSpeedAuto) actualExposureTimeNs
                    ?: s.shutterSpeed else s.shutterSpeed,
                // 手动对焦保留用户目标值，避免镜头移动中的回报值改变后续拍摄和预览请求。
                focusDistance = if (s.isAutoFocus) focusDistance else s.focusDistance
            ) }
            if (session === captureSession && apertureSelectedCameraId == currentState.currentCameraId) {
                updateWhiteBalanceFromPreview(result)
            }
        }
    }

    private var lastAfState: Int? = null

    private fun logVideoCaptureStats(result: TotalCaptureResult) {
        if (_state.value.captureMode != CaptureMode.VIDEO) return
        if (!_state.value.videoRecordingState.isRecording && !videoTimingDiagnosticsEnabled) return

        val sensorTimestampNs = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
        val nowMs = SystemClock.elapsedRealtime()
        if (videoCaptureStatsWindowStartMs == 0L) {
            videoCaptureStatsWindowStartMs = nowMs
            videoCaptureStatsFrames = 1
            videoCaptureStatsFirstTimestampNs = sensorTimestampNs
            return
        }

        videoCaptureStatsFrames += 1
        val elapsedMs = nowMs - videoCaptureStatsWindowStartMs
        if (elapsedMs < 1000L) return

        val sensorElapsedNs =
            (sensorTimestampNs - videoCaptureStatsFirstTimestampNs).coerceAtLeast(0L)
        val callbackFps = videoCaptureStatsFrames * 1000f / elapsedMs.toFloat()
        val sensorFps = if (sensorElapsedNs > 0L && videoCaptureStatsFrames > 1) {
            (videoCaptureStatsFrames - 1) * 1_000_000_000f / sensorElapsedNs.toFloat()
        } else {
            0f
        }
        val fpsRange = result.readMetadataOrNull(CaptureResult.CONTROL_AE_TARGET_FPS_RANGE)
        PLog.i(
            TAG,
            "Video capture stats: requested=${_state.value.videoConfig.fps.fps}, " +
                "aeRange=$fpsRange, callbackFps=${"%.1f".format(callbackFps)}, " +
                "sensorFps=${"%.1f".format(sensorFps)}, preview=${_state.value.currentPreviewSize.width}x${_state.value.currentPreviewSize.height}"
        )

        videoCaptureStatsWindowStartMs = nowMs
        videoCaptureStatsFrames = 1
        videoCaptureStatsFirstTimestampNs = sensorTimestampNs
    }

    /** MGC forced flash: AE converged, AF locked when supported, AWB unrestricted. */
    private fun processStillFlashPrecapture(request: CaptureRequest, result: TotalCaptureResult) {
        val pending = stillFlashPrecapture ?: return
        val tag = request.tag as? StillFlashRequestTag ?: return
        if (tag.generation != pending.generation || tag.phase != pending.phase) return

        if (tag.isTrigger && pending.triggerFrameNumber == null) {
            pending.triggerFrameNumber = result.frameNumber
        }
        if (pending.phase != StillFlashPhase.APPLYING_SESSION) {
            val triggerFrame = pending.triggerFrameNumber ?: return
            if (result.frameNumber < triggerFrame) return
        }
        if (pending.firstResultFrameNumber == null) {
            pending.firstResultFrameNumber = result.frameNumber
        }
        pending.lastResult = result

        val aeMode = result.get(CaptureResult.CONTROL_AE_MODE)
        val afMode = result.get(CaptureResult.CONTROL_AF_MODE)
        val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
        val afState = result.get(CaptureResult.CONTROL_AF_STATE)
        PLog.d(
            TAG,
            "Still flash 3A: generation=${pending.generation} phase=${pending.phase} " +
                "frame=${result.frameNumber} trigger=${tag.isTrigger} " +
                "aeMode=$aeMode ae=$aeState afMode=$afMode af=$afState " +
                "awb=${result.get(CaptureResult.CONTROL_AWB_STATE)} " +
                "flash=${result.get(CaptureResult.FLASH_STATE)}",
        )
        when (pending.phase) {
            StillFlashPhase.APPLYING_SESSION -> {
                val flashMode = result.get(CaptureResult.FLASH_MODE)
                if (aeMode == request.get(CaptureRequest.CONTROL_AE_MODE) &&
                    afMode == pending.afMode &&
                    flashMode == request.get(CaptureRequest.FLASH_MODE)
                ) {
                    val continuousAf = pending.afMode == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE ||
                        pending.afMode == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                    submitStillFlashPhase(
                        pending,
                        if (pending.triggerAf && continuousAf) StillFlashPhase.WAITING_AF_CONVERGENCE
                        else StillFlashPhase.WAITING_AE_AF,
                    )
                    return
                }
            }
            StillFlashPhase.WAITING_AF_CONVERGENCE -> {
                // CANCEL releases any previous continuous-AF lock before starting a new sweep.
                if (afMode == pending.afMode &&
                    (afState == CaptureResult.CONTROL_AF_STATE_INACTIVE ||
                        afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ||
                        afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED)
                ) {
                    submitStillFlashPhase(pending, StillFlashPhase.WAITING_AE_AF)
                    return
                }
            }
            StillFlashPhase.WAITING_AE_AF -> {
                // The trigger result is eligible. Like MGC's per-key listeners, retain each
                // completed condition while waiting for the other; AWB is not a prerequisite.
                // Some (e.g. LEGACY) devices never report AE state; treat null as ready like the
                // Android screen-flash guideline instead of waiting for the full timeout.
                pending.aeReady = pending.aeReady ||
                    ((aeMode == null || aeMode == request.get(CaptureRequest.CONTROL_AE_MODE)) &&
                        (aeState == null ||
                            aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                            aeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED))
                pending.afReady = pending.afReady || !pending.triggerAf ||
                    (afMode == pending.afMode &&
                        (afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                            afState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED))
                if (pending.aeReady && pending.afReady) {
                    completePrecapture(result, "AE converged and AF ready")
                    return
                }
            }
        }
        if (result.frameNumber - pending.firstResultFrameNumber!! > PRECAPTURE_MAX_WAIT_FRAMES) {
            onStillFlashPhaseTimeout(pending, "frame limit")
        }
    }

    private fun createPhotoPreparationRequestBuilder(device: CameraDevice): CaptureRequest.Builder {
        val previewTarget = checkNotNull(previewSurface) {
            "Preview surface unavailable for photo preparation"
        }
        return device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            // These requests use previewCallback so all their frame timestamps can be matched.
            addPreviewTargets(this, previewTarget, activeStabilizationInput != null)
        }
    }

    private fun addPreviewTargets(
        builder: CaptureRequest.Builder,
        previewTarget: Surface,
        stabilize: Boolean,
    ) {
        val rawTarget = rawPreviewReader?.surface
        rawTarget?.let(builder::addTarget)
        if (rawTarget == null || (stabilize && previewTarget !== rawTarget)) {
            builder.addTarget(previewTarget)
        }
        ultraHighResolutionCompanionReader?.surface?.let(builder::addTarget)
    }

    private fun buildStillFlashPreviewRequest(
        device: CameraDevice,
        pending: StillFlashPrecapture,
        isTrigger: Boolean,
    ): CaptureRequest {
        val triggerAe = isTrigger && pending.phase == StillFlashPhase.WAITING_AE_AF
        return createPhotoPreparationRequestBuilder(device).apply {
            applyBaseCameraSettings(
                builder = this,
                isCapture = false,
                useStillFlashAeMode = true,
                useStillFlashTrigger = triggerAe,
                currentState = checkNotNull(stillFlashCaptureState),
            )
            set(CaptureRequest.CONTROL_CAPTURE_INTENT, CaptureRequest.CONTROL_CAPTURE_INTENT_PREVIEW)
            set(CaptureRequest.CONTROL_AE_LOCK, false)
            set(CaptureRequest.CONTROL_AF_MODE, pending.afMode)
            set(
                CaptureRequest.CONTROL_AF_TRIGGER,
                when {
                    !isTrigger || !pending.triggerAf -> CaptureRequest.CONTROL_AF_TRIGGER_IDLE
                    pending.phase == StillFlashPhase.WAITING_AF_CONVERGENCE -> CaptureRequest.CONTROL_AF_TRIGGER_CANCEL
                    else -> CaptureRequest.CONTROL_AF_TRIGGER_START
                },
            )
            setAePrecaptureTriggerIfSupported(
                this,
                if (triggerAe) CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START
                else CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE,
            )
            previewRequestBuilder?.let { preview ->
                preview.get(CaptureRequest.CONTROL_AF_REGIONS)?.let { set(CaptureRequest.CONTROL_AF_REGIONS, it) }
                preview.get(CaptureRequest.CONTROL_AE_REGIONS)?.let { set(CaptureRequest.CONTROL_AE_REGIONS, it) }
            }
            setTag(StillFlashRequestTag(pending.generation, pending.phase, isTrigger))
        }.build()
    }

    private fun submitStillFlashPhase(pending: StillFlashPrecapture, phase: StillFlashPhase) {
        if (stillFlashPrecapture !== pending) return
        val session = captureSession
        val device = cameraDevice
        val handler = cameraHandler
        if (session == null || device == null || previewSurface == null || handler == null) {
            abortStillFlashPrecapture("camera unavailable")
            return
        }
        precaptureTimeoutRunnable?.let(handler::removeCallbacks)
        pending.phase = phase
        pending.triggerFrameNumber = null
        pending.triggerSequenceId = null
        pending.repeatingSequenceId = null
        pending.firstResultFrameNumber = null
        pending.lastResult = null
        pending.aeReady = false
        pending.afReady = !pending.triggerAf
        try {
            val repeating = buildStillFlashPreviewRequest(device, pending, isTrigger = false)
            if (phase != StillFlashPhase.APPLYING_SESSION) {
                val trigger = buildStillFlashPreviewRequest(device, pending, isTrigger = true)
                pending.triggerSequenceId = session.capture(trigger, previewCallback, handler)
            }
            pending.repeatingSequenceId = session.setRepeatingRequest(repeating, previewCallback, handler)
            val timeout = Runnable {
                if (stillFlashPrecapture === pending && pending.phase == phase) {
                    onStillFlashPhaseTimeout(pending, "time limit")
                }
            }
            precaptureTimeoutRunnable = timeout
            handler.postDelayed(timeout, PRECAPTURE_TIMEOUT_MS)
            PLog.i(TAG, "Still flash phase submitted: generation=${pending.generation} phase=$phase " +
                "afMode=${pending.afMode} triggerAf=${pending.triggerAf} " +
                "aeMode=${repeating.get(CaptureRequest.CONTROL_AE_MODE)} " +
                "stabilizationTarget=${shouldUseAlgorithmicStabilization()}")
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to submit still flash phase $phase", e)
            abortStillFlashPrecapture("phase submission failed: $phase")
        }
    }

    private fun onStillFlashPhaseTimeout(pending: StillFlashPrecapture, reason: String) {
        PLog.w(TAG, "Still flash wait expired: generation=${pending.generation} phase=${pending.phase} " +
            "reason=$reason aeReady=${pending.aeReady} afReady=${pending.afReady}")
        if (pending.lastResult == null) {
            abortStillFlashPrecapture("no capture results for ${pending.phase}")
            return
        }
        when (pending.phase) {
            StillFlashPhase.APPLYING_SESSION -> abortStillFlashPrecapture("flash session did not apply")
            StillFlashPhase.WAITING_AF_CONVERGENCE -> submitStillFlashPhase(pending, StillFlashPhase.WAITING_AE_AF)
            StillFlashPhase.WAITING_AE_AF -> completePrecapture(pending.lastResult, reason)
        }
    }

    private fun abortStillFlashPrecapture(reason: String) {
        PLog.e(TAG, "Still flash preparation failed: $reason")
        // The reserved shot has not been submitted; resetPreviewAfterCapture fails it and
        // releases its buffers, AF ownership and pending capture references together.
        resetPreviewAfterCapture()
    }

    /**
     * CameraX does not wait for an AF lock when continuous AF, manual focus, or an unknown AF
     * mode is active. For a one-shot AF mode it waits for one of the terminal AF states.
     */
    private fun isTorchWarmupAfReady(result: CaptureResult): Boolean {
        val afMode = result.get(CaptureResult.CONTROL_AF_MODE)
        if (afMode == null ||
            afMode == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE ||
            afMode == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO ||
            afMode == CaptureRequest.CONTROL_AF_MODE_OFF
        ) {
            return true
        }

        return when (result.get(CaptureResult.CONTROL_AF_STATE)) {
            CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED,
            CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED,
            CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED,
            CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> true

            else -> false
        }
    }

    private fun completePrecapture(result: CaptureResult?, reason: String) {
        val pending = stillFlashPrecapture ?: return
        pendingCaptureBaseExposureResult = result ?: pendingCaptureBaseExposureResult
        clearPrecaptureTracking()
        PLog.i(
            TAG,
            "Precapture complete: generation=${pending.generation}, reason=$reason, " +
                "aeReady=${pending.aeReady} afReady=${pending.afReady} " +
                "ae=${result?.get(CaptureResult.CONTROL_AE_STATE)} " +
                "af=${result?.get(CaptureResult.CONTROL_AF_STATE)} " +
                "iso=${result?.get(CaptureResult.SENSOR_SENSITIVITY)} " +
                "shutter=${result?.get(CaptureResult.SENSOR_EXPOSURE_TIME)}",
        )
        runCaptureSequence()
    }

    private fun clearPrecaptureTracking() {
        precaptureTimeoutRunnable?.let { cameraHandler?.removeCallbacks(it) }
        precaptureTimeoutRunnable = null
        stillFlashPrecapture = null
    }

    private fun processMultiFrameTorchWarmupState(
        request: CaptureRequest,
        result: TotalCaptureResult,
    ) {
        val tag = request.tag as? MultiFrameTorchWarmupRequestTag ?: return
        if (tag.generation != activeMultiFrameTorchWarmupGeneration) return

        lastMultiFrameTorchWarmupResult = result
        if (tag.isAePrecaptureTrigger) {
            multiFrameTorchWarmupTriggerResultSeen = true
            return
        }

        if (multiFrameTorchWarmupNeedsAePrecapture &&
            !multiFrameTorchWarmupPrecaptureSubmitted
        ) {
            if (isTorchSessionUpdateApplied(request, result)) {
                submitMultiFrameTorchWarmupPrecapture(tag.generation)
            }
            return
        }

        if (multiFrameTorchWarmupNeedsAePrecapture &&
            !multiFrameTorchWarmupTriggerResultSeen
        ) {
            return
        }

        if (isTorchWarmup3aReady(result)) {
            completeMultiFrameTorchWarmup(result, "torch and 3A ready")
        }
    }

    private fun isTorchSessionUpdateApplied(
        request: CaptureRequest,
        result: TotalCaptureResult,
    ): Boolean {
        val requestedAeMode = request.get(CaptureRequest.CONTROL_AE_MODE)
        val appliedAeMode = result.get(CaptureResult.CONTROL_AE_MODE)
        val requestedFlashMode = request.get(CaptureRequest.FLASH_MODE)
        val appliedFlashMode = result.get(CaptureResult.FLASH_MODE)
        return (appliedAeMode == null || appliedAeMode == requestedAeMode) &&
            (appliedFlashMode == null || appliedFlashMode == requestedFlashMode)
    }

    private fun submitMultiFrameTorchWarmupPrecapture(generation: Long) {
        if (multiFrameTorchWarmupPrecaptureSubmitted) return

        val session = captureSession
        val device = cameraDevice
        val handler = cameraHandler
        if (session == null || device == null || previewSurface == null || handler == null) {
            completeMultiFrameTorchWarmup(lastMultiFrameTorchWarmupResult, "torch precapture unavailable")
            return
        }

        try {
            val triggerRequest = createPhotoPreparationRequestBuilder(device).apply {
                set(
                    CaptureRequest.CONTROL_CAPTURE_INTENT,
                    CaptureRequest.CONTROL_CAPTURE_INTENT_PREVIEW
                )
                applyBaseCameraSettings(this, isCapture = false)
                if (usesCameraAutoExposure(_state.value)) {
                    set(
                        CaptureRequest.CONTROL_AE_MODE,
                        resolveSupportedAeMode(CaptureRequest.CONTROL_AE_MODE_ON)
                    )
                }
                set(CaptureRequest.CONTROL_AE_LOCK, false)
                set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                setAePrecaptureTriggerIfSupported(
                    this,
                    CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START,
                )
                setTag(
                    MultiFrameTorchWarmupRequestTag(
                        generation = generation,
                        isAePrecaptureTrigger = true,
                    )
                )
            }.build()

            multiFrameTorchWarmupPrecaptureSubmitted = true
            session.capture(triggerRequest, previewCallback, handler)
            PLog.d(
                TAG,
                "Multi-frame torch precapture submitted: generation=$generation, " +
                    "aeMode=${triggerRequest.get(CaptureRequest.CONTROL_AE_MODE)}, " +
                    "stabilizationTarget=${shouldUseAlgorithmicStabilization()}"
            )
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to submit multi-frame torch precapture", e)
            completeMultiFrameTorchWarmup(lastMultiFrameTorchWarmupResult, "torch precapture submission failed")
        }
    }

    private fun isTorchWarmup3aReady(result: CaptureResult): Boolean {
        val aeMode = result.get(CaptureResult.CONTROL_AE_MODE)
        val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
        val aeReady = aeMode == CaptureResult.CONTROL_AE_MODE_OFF ||
            aeState == null ||
            aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
            aeState == CaptureResult.CONTROL_AE_STATE_LOCKED
        val awbState = result.get(CaptureResult.CONTROL_AWB_STATE)
        val awbReady = result.get(CaptureResult.CONTROL_AWB_MODE) == CaptureResult.CONTROL_AWB_MODE_OFF ||
            awbState == null ||
            awbState == CaptureResult.CONTROL_AWB_STATE_CONVERGED
        return aeReady && awbReady && isTorchWarmupAfReady(result)
    }

    private fun completeMultiFrameTorchWarmup(
        result: TotalCaptureResult?,
        reason: String,
    ) {
        val generation = activeMultiFrameTorchWarmupGeneration
        if (generation == 0L) return

        val onReady = pendingMultiFrameTorchWarmupAction
        clearMultiFrameTorchWarmupTracking()
        PLog.i(
            TAG,
            "Multi-frame torch warm-up complete: generation=$generation, reason=$reason, " +
                "aeState=${result?.get(CaptureResult.CONTROL_AE_STATE)}, " +
                "flashState=${result?.get(CaptureResult.FLASH_STATE)}, " +
                "iso=${result?.get(CaptureResult.SENSOR_SENSITIVITY)}, " +
                "shutter=${result?.get(CaptureResult.SENSOR_EXPOSURE_TIME)}"
        )
        onReady?.invoke(result)
    }

    private fun clearMultiFrameTorchWarmupTracking() {
        multiFrameTorchWarmupTimeoutRunnable?.let { cameraHandler?.removeCallbacks(it) }
        multiFrameTorchWarmupTimeoutRunnable = null
        activeMultiFrameTorchWarmupGeneration = 0L
        lastMultiFrameTorchWarmupResult = null
        pendingMultiFrameTorchWarmupAction = null
        multiFrameTorchWarmupNeedsAePrecapture = false
        multiFrameTorchWarmupPrecaptureSubmitted = false
        multiFrameTorchWarmupTriggerResultSeen = false
    }

    private fun abortMultiFrameTorchWarmup(reason: String, error: Throwable? = null) {
        if (error != null) {
            PLog.e(TAG, "Multi-frame torch warm-up failed: $reason", error)
        } else {
            PLog.e(TAG, "Multi-frame torch warm-up failed: $reason")
        }
        clearMultiFrameTorchWarmupTracking()
        pendingCaptureDevice = null
        pendingCaptureReader = null
        pendingCaptureBaseExposureResult = null
        burstCapturing = false
        pendingContinuousBurstCapture?.let {
            failPhotoCapture(it, "continuous burst preparation cancelled")
        }
        pendingContinuousBurstCapture = null
        isMultiFrameTorchCaptureActive = false
        isContinuousBurstTorchActive = false
        _state.update { s -> s.copy(isCapturing = false, burstCapturing = false) }
        resetPreviewAfterCapture()
    }

    /**
     * 运行最终的拍照序列
     */
    private fun runCaptureSequence() {
        val device = pendingCaptureDevice
        val reader = pendingCaptureReader
        val baseExposureResult = pendingCaptureBaseExposureResult
        if (device != null && reader != null) {
            performCapture(device, reader, baseExposureResult)
        }
        // 清理缓存的数据
        pendingCaptureDevice = null
        pendingCaptureReader = null
        pendingCaptureBaseExposureResult = null
    }

    /**
     * 多帧模式不能连续触发单次主闪。先用持续补光让 AE 收敛，再保持补光完成整组拍摄。
     */
    private fun runMultiFrameTorchWarmupSequence(
        onReady: (TotalCaptureResult?) -> Unit,
    ) {
        val session = captureSession
        val device = cameraDevice
        val handler = cameraHandler
        if (session == null || device == null || previewSurface == null || handler == null) {
            abortMultiFrameTorchWarmup("camera session unavailable")
            return
        }

        val generation = ++multiFrameTorchWarmupGeneration
        activeMultiFrameTorchWarmupGeneration = generation
        lastMultiFrameTorchWarmupResult = null
        pendingMultiFrameTorchWarmupAction = onReady
        multiFrameTorchWarmupPrecaptureSubmitted = false
        multiFrameTorchWarmupTriggerResultSeen = false

        try {
            val torchRequestBuilder = createPhotoPreparationRequestBuilder(device).apply {
                set(
                    CaptureRequest.CONTROL_CAPTURE_INTENT,
                    CaptureRequest.CONTROL_CAPTURE_INTENT_PREVIEW
                )
                applyBaseCameraSettings(this, isCapture = false)
                if (usesCameraAutoExposure(_state.value)) {
                    set(
                        CaptureRequest.CONTROL_AE_MODE,
                        resolveSupportedAeMode(CaptureRequest.CONTROL_AE_MODE_ON)
                    )
                }
                set(CaptureRequest.CONTROL_AE_LOCK, false)
                set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                setAePrecaptureTriggerIfSupported(
                    this,
                    CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE,
                )
                setTag(MultiFrameTorchWarmupRequestTag(generation))
            }
            val torchRequest = torchRequestBuilder.build()

            previewModifiedForCapture = true
            session.setRepeatingRequest(torchRequest, previewCallback, handler)
            multiFrameTorchWarmupNeedsAePrecapture = usesCameraAutoExposure(_state.value) &&
                torchRequest.get(CaptureRequest.CONTROL_AE_MODE) != CaptureRequest.CONTROL_AE_MODE_OFF &&
                isAePrecaptureSupported()
            val timeout = Runnable {
                if (activeMultiFrameTorchWarmupGeneration != generation) return@Runnable
                val latestResult = lastMultiFrameTorchWarmupResult
                PLog.w(
                    TAG,
                    "Multi-frame torch warm-up timeout: generation=$generation, " +
                        "aeState=${latestResult?.get(CaptureResult.CONTROL_AE_STATE)}, " +
                        "flashState=${latestResult?.get(CaptureResult.FLASH_STATE)}"
                )
                completeMultiFrameTorchWarmup(latestResult, "timeout")
            }
            multiFrameTorchWarmupTimeoutRunnable = timeout
            handler.postDelayed(timeout, MULTI_FRAME_TORCH_WARMUP_TIMEOUT_MS)
            PLog.i(
                TAG,
                "Multi-frame torch warm-up started: generation=$generation, " +
                    "aeMode=${torchRequest.get(CaptureRequest.CONTROL_AE_MODE)}, " +
                    "flashMode=${torchRequest.get(CaptureRequest.FLASH_MODE)}, " +
                    "stabilizationTarget=${shouldUseAlgorithmicStabilization()}"
            )
        } catch (e: Exception) {
            abortMultiFrameTorchWarmup("request submission", e)
        }
    }

    /**
     * 运行预取序列（预闪）
     */
    private fun runPrecaptureSequence() {
        val state = activePhotoCapture?.state ?: _state.value
        stillFlashCaptureState = state
        val afMode = if (state.isAutoFocus) {
            previewRequestBuilder?.get(CaptureRequest.CONTROL_AF_MODE)
                ?: resolveAutoFocusMode(state.captureMode)
        } else {
            CaptureRequest.CONTROL_AF_MODE_OFF
        }
        val triggerAf = state.isAutoFocus && supportsAfTrigger(afMode) &&
            isCaptureRequestKeyAvailable(CaptureRequest.CONTROL_AF_TRIGGER.name)
        val pending = StillFlashPrecapture(++precaptureGeneration, afMode, triggerAf)
        stillFlashPrecapture = pending
        stillFlashAfMode = afMode
        stillFlashFocusDistance = if (afMode == CaptureRequest.CONTROL_AF_MODE_OFF) {
            previewRequestBuilder?.get(CaptureRequest.LENS_FOCUS_DISTANCE)
                ?: resolveValidFocusDistance(pendingCaptureBaseExposureResult, state)
        } else {
            null
        }
        isCaptureFocusFrozen = true
        previewModifiedForCapture = true
        submitStillFlashPhase(pending, StillFlashPhase.APPLYING_SESSION)
    }

    // ==================== 初始化 ====================

    /**
     * 初始化相机
     */
    fun initialize() {
        PLog.i(TAG, "初始化相机控制器")
        startBackgroundThread()
    }

    private suspend fun runOnCameraThread(action: () -> Boolean): Boolean =
        suspendCancellableCoroutine { continuation ->
            val handler = cameraHandler
            if (handler == null) {
                continuation.resume(false)
                return@suspendCancellableCoroutine
            }
            handler.post {
                val result = action()
                if (continuation.isActive) continuation.resume(result)
            }
        }

    /** Runs coroutine code on the camera thread, in order with the controller's own camera work. */
    val cameraDispatcher: CoroutineDispatcher
        get() = checkNotNull(cameraHandler) { "Camera thread not started" }.asCoroutineDispatcher()

    /**
     * 在首次打开前完成相机发现，让调用方可以先确定最终镜头和倍率。
     */
    suspend fun prepareCameras(): Boolean = runOnCameraThread {
        if (_state.value.availableCameras.isNotEmpty()) {
            return@runOnCameraThread true
        }
        try {
            discoverCameras()
            if (_state.value.availableCameras.isEmpty()) {
                handleCameraOpenFailure(
                    cameraId = "",
                    errorCode = ERROR_CAMERA_CHARACTERISTICS_UNAVAILABLE,
                    message = "未发现可用摄像头",
                    error = IllegalStateException("Camera discovery returned no available camera"),
                )
                false
            } else {
                true
            }
        } catch (error: Exception) {
            handleCameraOpenFailure(
                cameraId = "",
                errorCode = ERROR_CAMERA_CHARACTERISTICS_UNAVAILABLE,
                message = "摄像头列表加载失败",
                error = error,
            )
            false
        }
    }

    /**
     * 在创建预览 Surface 前确定最终尺寸，避免首次打开过程中因尺寸变化重建 Surface。
     */
    suspend fun preparePreviewSize(): Boolean = runOnCameraThread {
        try {
            val state = _state.value
            val cameraId = state.getCurrentCameraInfo()?.getOpenCameraId()
                ?: state.currentCameraId
            if (cameraId.isEmpty()) {
                false
            } else {
                val characteristics = getCameraCharacteristicsCached(cameraId)
                val previewSize = when (state.captureMode) {
                    CaptureMode.PHOTO -> CameraUtils.getFixedPreviewSize(
                        characteristics,
                        state.aspectRatio,
                    )
                    CaptureMode.VIDEO -> {
                        availableTonemapModes = characteristics.get(
                            CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES
                        ) ?: intArrayOf()
                        availableVideoStabilizationModes = characteristics.get(
                            CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES
                        ) ?: intArrayOf()
                        availableOpticalStabilizationModes = characteristics.get(
                            CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION
                        ) ?: intArrayOf()
                        isFlashSupported = characteristics.get(
                            CameraCharacteristics.FLASH_INFO_AVAILABLE
                        ) ?: false
                        refreshVideoCapabilities(characteristics)
                    }
                }
                _state.update { it.copy(currentPreviewSize = previewSize) }
                true
            }
        } catch (error: Exception) {
            handleCameraOpenFailure(
                cameraId = _state.value.currentCameraId,
                errorCode = ERROR_CAMERA_CHARACTERISTICS_UNAVAILABLE,
                message = "相机特性不可用",
                error = error,
            )
            false
        }
    }

    private fun startBackgroundThread() {
        cameraThread = HandlerThread("CameraBackground").also { it.start() }
        cameraHandler = Handler(cameraThread!!.looper)
    }

    private fun stopBackgroundThread() {
        cameraThread?.quitSafely()
        try {
            cameraThread?.join()
            cameraThread = null
            cameraHandler = null
        } catch (e: InterruptedException) {
            PLog.e(TAG, "Error stopping background thread", e)
        }
    }

    /**
     * 发现所有可用摄像头（包括隐藏摄像头）
     */
    private fun discoverCameras(preferredCameraId: String? = null) {
        val cameras = cameraDiscovery.discoverAllCameras()

        PLog.d(TAG, "Discovered ${cameras.size} cameras:")
        PLog.d(TAG, "发现 ${cameras.size} 个摄像头")
        cameras.forEach { cam ->
            PLog.d(
                TAG,
                "  - ${cam.cameraId}: ${cam.lensType}, intrinsicZoom=${cam.intrinsicZoomRatio}, " +
                        "displayZoom=${cam.displayIntrinsicZoomRatio}"
            )
            PLog.d(
                TAG,
                "摄像头: ${cam.cameraId}, 类型: ${cam.lensType}, 变焦: ${cam.displayIntrinsicZoomRatio}, " +
                        "提交倍率基准: ${cam.intrinsicZoomRatio}"
            )
        }

        // 默认选择主摄
        val defaultCamera = cameras.firstOrNull { it.cameraId == preferredCameraId }
            ?: cameras.firstOrNull { it.lensType == LensType.BACK_MAIN }
            ?: cameras.firstOrNull { it.lensFacing == CameraCharacteristics.LENS_FACING_BACK }
            ?: cameras.firstOrNull()

        PLog.i(TAG, "选择默认摄像头: ${defaultCamera?.cameraId}, 类型: ${defaultCamera?.lensType}")

        val selectedId = defaultCamera?.cameraId.orEmpty()
        _state.update { state ->
            val selectedState = if (state.currentCameraId == selectedId) state else state.withoutPhysicalAperture()
            selectedState.copy(
                availableCameras = cameras,
                currentCameraId = selectedId,
                currentLensType = defaultCamera?.lensType ?: LensType.BACK_MAIN
            )
        }
    }

    fun refreshCameraList() {
        PLog.i(TAG, "刷新摄像头列表")
        val currentCameraId = _state.value.currentCameraId
        cameraDiscovery.clearCache()
        discoverCameras(preferredCameraId = currentCameraId.takeIf { it.isNotEmpty() })
    }

    private fun getCurrentOpenCameraId(): String {
        val state = _state.value
        return state.getCurrentCameraInfo()?.getOpenCameraId() ?: state.currentCameraId
    }

    private fun getActiveOpenCameraId(): String {
        return activeOpenCameraId.takeIf { it.isNotEmpty() } ?: getCurrentOpenCameraId()
    }

    private fun getCameraCharacteristicsCached(cameraId: String): CameraCharacteristics {
        require(cameraId.isNotEmpty()) { "cameraId must not be empty" }
        cachedCharacteristics?.let { characteristics ->
            if (cachedCharacteristicsCameraId == cameraId) {
                return characteristics
            }
        }
        cameraCharacteristicsCache[cameraId]?.let { return it }
        return cameraManager.getCameraCharacteristics(cameraId).also {
            it.associateMetadataCameraId(cameraId)
            cameraCharacteristicsCache[cameraId] = it
        }
    }

    private fun getCameraCharacteristicsOrNull(cameraId: String, reason: String): CameraCharacteristics? {
        if (cameraId.isEmpty()) return null
        return try {
            getCameraCharacteristicsCached(cameraId)
        } catch (e: Exception) {
            PLog.v(TAG, "Failed to load characteristics for camera $cameraId during $reason: ${e.message}")
            null
        }
    }

    private fun cacheActiveCameraCharacteristics(
        cameraId: String,
        characteristics: CameraCharacteristics
    ) {
        cachedCharacteristics = characteristics
        cachedCharacteristicsCameraId = cameraId
        cameraCharacteristicsCache[cameraId] = characteristics
    }

    private fun getActiveOpenCameraCharacteristics(): CameraCharacteristics? {
        val openCameraId = getActiveOpenCameraId()
        return getCameraCharacteristicsOrNull(openCameraId, "active open camera")
    }

    private fun clearCameraCapabilityCache() {
        clearEnginePreviewSession()
        cachedCharacteristics = null
        cachedCharacteristicsCameraId = ""
        activeOpenCameraId = ""
        activeOutputPhysicalCameraId = null
        activeOpticalCameraId = null
        synchronized(opticalFrameInversions) {
            opticalFrameInversions.clear()
            hasOpticalInversionHistory = false
        }
        apertureCameraId = null
        apertureSelectedCameraId = ""
        lensAperture = LensApertureCapabilities()
        defaultPreviewAperture = null
        _state.update { it.withoutPhysicalAperture() }
        cachedSensorOrientation = 0
        cachedLensFacing = CameraCharacteristics.LENS_FACING_BACK
        cachedHardwareLevel = CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED
        isManualSensorSupported = false
        isManualPostProcessingSupported = false
        isFlashSupported = false
        maxAfRegions = 0
        maxAeRegions = 0
        availableAfModes = intArrayOf()
        availableAeModes = intArrayOf()
        availableAwbModes = intArrayOf()
        availableEdgeModes = intArrayOf()
        availableNoiseReductionModes = intArrayOf()
        availableTonemapModes = intArrayOf()
        availableColorCorrectionAberrationModes = intArrayOf()
        availableHotPixelModes = intArrayOf()
        availableShadingModes = intArrayOf()
        availableDistortionCorrectionModes = intArrayOf()
        availableVideoStabilizationModes = intArrayOf()
        availableOpticalStabilizationModes = intArrayOf()
        availableLensShadingMapModes = intArrayOf()
        availableFaceDetectModes = intArrayOf()
        maxFaceCount = 0
        faceDetectMode = CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
        sonyFeatures = SonySubjectFeatures()
        resetSubjectState()
        resetHintState(SonyHintFeatures())
        availableColorCorrectionModes = intArrayOf()
        cctWhiteBalanceRange = null
        whiteBalanceCameraId = null
        whiteBalanceCalibration = null
        latestAutoWhiteBalanceReference = null
        isRawSupported = false
        isP010Supported = false
        isStreamUseCaseSupported = false
        availableStreamUseCases = longArrayOf()
        lastAfState = null
        isZslControlSupported = null
        availableCaptureRequestKeyNames = null
    }

    private fun clearCameraSessionState(reason: String, closeImageReader: Boolean = true) {
        // The shot is failed below; its locks go with the session's request builder.
        zslCollectingShot = null
        cameraHandler?.removeCallbacks(applyRawCaptureOutput)
        burstCapturing = false
        _state.update { it.copy(burstCapturing = false) }
        photoCaptures.values.toList().forEach {
            failPhotoCapture(it, "session cleared: $reason", drainQueue = false)
            disposeFailedPhotoCapture(it)
        }
        activePhotoCapture = null
        runFocusReleasesAfterCapture()
        pendingContinuousBurstCapture = null
        retireZslRing("session cleared: $reason")
        pendingImages.values.toList().forEach(SafeImage::close)
        pendingImages.clear()
        pendingResults.clear()
        pendingFrameMetadata.clear()
        pendingCaptureStartedTimestamps.clear()
        photoCaptureByTimestamp.clear()
        _state.update {
            it.copy(
                isCapturing = false,
                hdrBracketCapturing = false,
                hdrBracketFrameCount = 0,
                previewFirstFrameTimestampNs = null,
                eyeMeteringPoint = null,
            )
        }
        previewSessionGeneration++
        previewUpdateScheduled.set(false)
        clearPrecaptureTracking()
        clearMultiFrameTorchWarmupTracking()
        isMultiFrameTorchCaptureActive = false
        isContinuousBurstTorchActive = false
        previewModifiedForCapture = false
        pendingCaptureDevice = null
        pendingCaptureReader = null
        pendingCaptureBaseExposureResult = null
        clearCaptureFocusState("session cleared: $reason")
        deferredPreview = null
        safeCloseCaptureSession(captureSession, reason)
        captureSession = null
        clearRawPreview()
        clearEnginePreviewSession()
        previewRequestBuilder = null
        previewRawMeteringRequest = null
        previewEyeMeteringRequest = null
        safeReleasePreviewSurface(reason)
        if (closeImageReader) {
            safeCloseImageReader(imageReader)
            imageReader = null
            safeCloseImageReader(rawCompanionJpegReader)
            rawCompanionJpegReader = null
            safeCloseImageReader(ultraHighResolutionPreviewReader)
            ultraHighResolutionPreviewReader = null
            ultraHighResolutionCompanionReader?.close()
            ultraHighResolutionCompanionReader = null
            ultraHighResolutionAttempt = null
        }
    }

    private fun safeReleasePreviewSurface(reason: String) {
        val surface = previewSurface
        val yuvReader = previewYuvReader
        videoPreviewSurfaceSize = null
        previewSurface = null
        previewSurfaceTexture = null
        previewYuvReader = null
        try {
            // The reader owns its surface and outlives frames still leased to the renderer.
            if (yuvReader != null) {
                retirePreviewYuvReader(yuvReader)
            } else if (surface != null && surface !== ultraHighResolutionPreviewReader?.surface) {
                surface.release()
            }
        } catch (e: Exception) {
            PLog.w(TAG, "Ignoring error while releasing preview surface ($reason): ${e.message}")
        }
    }

    private fun retirePreviewYuvReader(reader: StabilizationImageReader) {
        reader.close()
        previewYuvChannel.discardFrom(reader)
        realtimeStabilizationCoordinator.discardStabilizationImages(reader)
    }

    private fun createPreviewYuvReader(size: Size): StabilizationImageReader {
        val handler = checkNotNull(cameraHandler) { "Camera thread is not running" }
        previewYuvReader?.let(::retirePreviewYuvReader)
        return StabilizationImageReader(
            width = size.width,
            height = size.height,
            maxImages = RealtimeStabilizationCoordinator.STABILIZATION_IMAGE_READER_MAX_IMAGES,
        ).also { reader ->
            reader.setOnImageAvailableListener(handler) { source ->
                val stabilize = shouldUseAlgorithmicStabilization()
                val recordYuv = _state.value.captureMode == CaptureMode.VIDEO && videoRecorder.acceptsYuvFrames
                val fifo = stabilize || recordYuv
                while (true) {
                    val image = try {
                        // EIS and recording require FIFO; preview alone only needs the latest.
                        if (fifo) source.acquireNextImage() else source.acquireLatestImage()
                    } catch (error: IllegalStateException) {
                        PLog.w(TAG, "Cannot acquire shared preview YUV image: ${error.message}")
                        null
                    } ?: break
                    when {
                        stabilize -> submitCurrentStabilizationImage(image)
                        captureSession == null -> image.close()
                        else -> {
                            // Retain before publishing: preview may immediately consume and close its lease.
                            if (recordYuv) videoRecorder.submitYuvFrame(image.retain())
                            previewYuvChannel.publish(image)
                        }
                    }
                    if (!fifo) break
                }
            }
            previewYuvReader = reader
            stabilizationInputStatsFirstTimestampNs = 0L
            stabilizationInputStatsFrames = 0
            PLog.i(TAG, "Shared preview/recording YUV input configured: ${size.width}x${size.height}")
        }
    }

    private fun clearCameraRuntimeState(reason: String, closeImageReader: Boolean = true) {
        clearCameraSessionState(reason, closeImageReader)
        clearCameraCapabilityCache()
    }

    private fun setCameraInactive(resetVideoState: Boolean = true) {
        _state.update { s ->
            s.copy(
                isPreviewActive = false,
                isCapturing = false,
                actualAwbTemperature = null,
                actualAwbTint = null,
                actualAwbGains = null,
                canAdjustWhiteBalance = false,
                videoRecordingState = if (resetVideoState) VideoRecordingState() else s.videoRecordingState
            )
        }
    }

    private fun closeCameraDeviceSafely(camera: CameraDevice?, reason: String) {
        try {
            camera?.close()
        } catch (e: Exception) {
            PLog.w(TAG, "Ignoring exception while closing camera device ($reason): ${e.message}")
        }
    }

    private fun closeCameraDeviceAndAwait(camera: CameraDevice, reason: String) {
        if (cameraDevice === camera) {
            cameraDevice = null
        }
        cameraDeviceLifecycle = CameraDeviceLifecycle.CLOSING
        closeCameraDeviceSafely(camera, reason)
    }

    private fun handleCameraDeviceClosed(camera: CameraDevice) {
        if (cameraDevice === camera) {
            cameraDevice = null
        }
        cameraDeviceLifecycle = CameraDeviceLifecycle.CLOSED
        PLog.d(TAG, "Camera device closed: ${camera.id}")
        releaseSonyVideoMode()
        openPendingCameraRequest()
        if (cameraDeviceLifecycle == CameraDeviceLifecycle.CLOSED) {
            releaseCloseLatch?.countDown()
        }
    }

    private fun handleCameraDeviceUnavailable(
        camera: CameraDevice,
        reason: String,
        resetVideoState: Boolean = true
    ) {
        cameraOpenGeneration++
        videoRecorder.forceStop()
        stopVideoRecordingTicker()
        clearCameraSessionState(reason)
        closeCameraDeviceAndAwait(camera, reason)
        clearCameraCapabilityCache()
        livePhotoRecorder.stopRecording()
        setCameraInactive(resetVideoState)
    }

    private fun handleCameraOpenFailure(
        cameraId: String,
        errorCode: Int,
        message: String,
        error: Exception
    ) {
        cameraOpenGeneration++
        PLog.e(TAG, "Camera open failed for $cameraId: $message", error)
        val device = cameraDevice
        cameraDevice = null
        if (device != null) {
            closeCameraDeviceAndAwait(device, "open failure")
        } else {
            cameraDeviceLifecycle = CameraDeviceLifecycle.CLOSED
        }
        clearCameraRuntimeState("open failure: $cameraId")
        livePhotoRecorder.stopRecording()
        setCameraInactive(resetVideoState = true)
        onCameraError?.invoke(errorCode, message, true)
    }

    private fun handlePreviewSessionFailure(
        reason: String,
        openGeneration: Long,
        error: Exception? = null
    ) {
        if (openGeneration != cameraOpenGeneration) {
            PLog.w(TAG, "Ignoring stale preview session failure: $reason")
            return
        }
        ultraHighResolutionAttempt?.let { attempt ->
            if (retryUltraHighResolution(attempt, reason, openGeneration)) return
        }
        cameraOpenGeneration++
        if (error != null) {
            PLog.e(TAG, "Preview session failed: $reason", error)
        } else {
            PLog.e(TAG, "Preview session failed: $reason")
        }
        if (videoRecorder.isRecording()) {
            videoRecorder.forceStop()
            stopVideoRecordingTicker()
        }
        val device = cameraDevice
        if (device != null) {
            closeCameraDeviceAndAwait(device, "preview session failure: $reason")
        } else {
            cameraDeviceLifecycle = CameraDeviceLifecycle.CLOSED
        }
        clearCameraRuntimeState("preview session failure: $reason")
        livePhotoRecorder.stopRecording()
        setCameraInactive(resetVideoState = true)
        onCameraError?.invoke(
            ERROR_CAMERA_SESSION_CONFIG_FAILED,
            "预览会话配置失败",
            true
        )
    }

    private fun resolveActiveFocusCharacteristics(
        fallbackCharacteristics: CameraCharacteristics? = null
    ): Pair<String, CameraCharacteristics>? {
        val state = _state.value
        val camera = state.getCurrentCameraInfo()
        val targetZoomRatioByMain = getTargetZoomRatioByMain(state, camera)
        val candidateIds = buildList {
            activeOutputPhysicalCameraId?.let(::add)
            camera?.getBoundPhysicalCameraId(targetZoomRatioByMain)?.let(::add)
            camera?.baseCameraId?.let(::add)
            camera?.cameraId?.takeUnless { camera.isVirtualIszLens }?.let(::add)
            activeOpenCameraId.takeIf { it.isNotEmpty() }?.let(::add)
            state.currentCameraId.takeIf { it.isNotEmpty() }?.let(::add)
        }.distinct()

        for (cameraId in candidateIds) {
            getCameraCharacteristicsOrNull(cameraId, "focus characteristics")?.let {
                return cameraId to it
            }
        }

        return (fallbackCharacteristics ?: getActiveOpenCameraCharacteristics())?.let {
            val fallbackId = activeOpenCameraId.takeIf { id -> id.isNotEmpty() }
                ?: state.currentCameraId
            fallbackId to it
        }
    }

    private fun refreshActiveFocusLimit() {
        val focusCharacteristics = resolveActiveFocusCharacteristics()?.second
        val minimumFocusDistance =
            focusCharacteristics?.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        if (focusCharacteristics != null) {
            maxAfRegions = focusCharacteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            availableAfModes =
                focusCharacteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        }
        _state.update { s -> s.copy(
            minimumFocusDistance = minimumFocusDistance,
            supportsPointAutoFocus = supportsPointAutoFocus(
                minimumFocusDistance = minimumFocusDistance,
                maxRegions = maxAfRegions,
                afModes = availableAfModes,
            ),
        ) }
    }

    private fun supportsPointAutoFocus(
        minimumFocusDistance: Float,
        maxRegions: Int,
        afModes: IntArray,
    ): Boolean {
        return minimumFocusDistance > 0f &&
            maxRegions > 0 &&
            afModes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO)
    }

    private fun refreshVideoCapabilities(characteristics: CameraCharacteristics? = null): Size {
        val openGeneration = cameraOpenGeneration
        val openCameraId = getCurrentOpenCameraId()
        if (openCameraId.isEmpty()) return _state.value.currentPreviewSize
        val resolvedCharacteristics = characteristics
            ?: getCameraCharacteristicsOrNull(openCameraId, "video capabilities")
        if (resolvedCharacteristics == null) {
            PLog.e(TAG, "Failed to load video capabilities")
            return _state.value.currentPreviewSize
        }

        // Capability resolution may overlap a camera-thread pipeline change. All decisions
        // must refer to this request, never to a newer stabilization mode in _state.
        val requestedConfig = _state.value.videoConfig
        val sonyVideoModesHere =
            if (DeviceQuirks.isLilac && !isCurrentCameraFrontFacing() && !_state.value.slowMotion.enabled) sonyVideoModes
            else emptyList()
        val cameraSupported = realtimeStabilizationCoordinator.isCameraSupported(resolvedCharacteristics)
        val runtimeUnavailable = isEnhancedStabilizationUnavailableForCurrentCamera()
        val snapshot = VideoCapabilitiesResolver.resolve(
            characteristics = resolvedCharacteristics,
            requestedConfig = requestedConfig,
            algorithmicStabilizationSupported = cameraSupported && !runtimeUnavailable,
            sonyVideoModes = sonyVideoModesHere,
        )
        // With Sony's stabilisers on offer the resolver already picked the fallback; the note line says which.
        val enhancedFallbackMode = if (
            sonyVideoModesHere.isEmpty() &&
            requestedConfig.stabilizationMode == VideoStabilizationMode.ENHANCED &&
            snapshot.config.stabilizationMode != VideoStabilizationMode.ENHANCED
        ) {
            resolvePreviousVideoStabilizationMode(snapshot.capabilities.availableStabilizationModes)
        } else null
        val resolvedConfig = enhancedFallbackMode?.let { snapshot.config.copy(stabilizationMode = it) }
            ?: snapshot.config
        val stabiliseNotice = if (
            sonyVideoModesHere.isNotEmpty() && resolvedConfig.stabilizationMode != requestedConfig.stabilizationMode
        ) {
            StabiliseNotice(
                requestedConfig.stabilizationMode, resolvedConfig.stabilizationMode,
                resolvedConfig.resolution, resolvedConfig.fps.fps, failed = false, serial = ++stabiliseNoticeSerial,
            )
        } else {
            null
        }

        // Commit only while the input configuration and camera still match. An old OFF/OES
        // calculation must not overwrite a newer EIS+/YUV selection or publish a fallback.
        while (true) {
            val current = _state.value
            if (current.videoConfig != requestedConfig || cameraOpenGeneration != openGeneration ||
                getCurrentOpenCameraId() != openCameraId ||
                isEnhancedStabilizationUnavailableForCurrentCamera() != runtimeUnavailable
            ) {
                PLog.d(TAG, "Discarding stale video capabilities: requested=${requestedConfig.stabilizationMode}/" +
                    "${requestedConfig.effectiveInputMode}, current=${current.videoConfig.stabilizationMode}/" +
                    "${current.videoConfig.effectiveInputMode}")
                return current.currentPreviewSize
            }
            val updated = current.copy(
                videoConfig = resolvedConfig,
                videoCapabilities = snapshot.capabilities,
                stabiliseNotice = stabiliseNotice ?: current.stabiliseNotice,
                currentPreviewSize = if (current.captureMode == CaptureMode.VIDEO) snapshot.previewSize
                    else current.currentPreviewSize,
            )
            if (_state.compareAndSet(current, updated)) break
        }
        if (snapshot.config.logProfile != requestedConfig.logProfile) {
            PLog.w(TAG, "Video Log capability resolved: camera=$openCameraId, " +
                "requested=${requestedConfig.logProfile.name}, resolved=${snapshot.config.logProfile.name}, " +
                "available=${snapshot.capabilities.availableLogProfiles.map { it.name }}, " +
                "lifecycle=$cameraDeviceLifecycle")
        }
        if (requestedConfig.stabilizationMode == VideoStabilizationMode.ENHANCED) {
            val enhancedInput = snapshot.capabilities.enhancedStabilizationInputSizesByResolution[
                snapshot.config.resolution
            ]
            if (resolvedConfig.stabilizationMode == VideoStabilizationMode.ENHANCED) {
                PLog.i(TAG, "EIS+ capability accepted: resolution=${resolvedConfig.resolution.displayName}, " +
                    "fps=${resolvedConfig.fps.fps}, yuvInput=$enhancedInput")
            } else {
                val reason = when {
                    runtimeUnavailable -> "previous runtime stabilization failure for this camera"
                    !cameraSupported -> "camera calibration, timestamp source or gyroscope unsupported"
                    enhancedInput == null -> "missing YUV output for the selected resolution"
                    else -> "requested stabilization mode unavailable"
                }
                PLog.e(TAG, "EIS+ capability rejected: resolution=${resolvedConfig.resolution.displayName}, " +
                    "fps=${resolvedConfig.fps.fps}, yuvInput=$enhancedInput, reason=$reason")
            }
        }
        if (enhancedFallbackMode != null) {
            previousVideoStabilizationMode = enhancedFallbackMode
            notifyEnhancedStabilizationUnavailable(EnhancedStabilizationFallback.Video(enhancedFallbackMode))
        }
        return snapshot.previewSize
    }

    private fun startVideoRecordingTicker() {
        stopVideoRecordingTicker()
        videoRecordingStartElapsedMs = SystemClock.elapsedRealtime()
        cameraHandler?.post(videoRecordingTicker)
    }

    private fun stopVideoRecordingTicker() {
        cameraHandler?.removeCallbacks(videoRecordingTicker)
    }

    // ==================== 相机控制 ====================

    /**
     * 打开相机并开始预览
     *
     * @param surfaceTexture SurfaceTexture 用于预览
     */
    @SuppressLint("MissingPermission")
    fun openCamera(surfaceTexture: SurfaceTexture, preserveVideoRecording: Boolean = false) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post {
                openCamera(surfaceTexture, preserveVideoRecording)
            }
            return
        }
        if (
            surfacelessOpenGeneration == cameraOpenGeneration &&
            previewSurfaceTexture == null &&
            pendingCameraOpenRequest == null &&
            surfacelessOpenSettings == surfacelessOpenSettings()
        ) {
            attachPreviewSurface(surfaceTexture)
            return
        }
        queueCameraOpen(CameraOpenRequest(surfaceTexture, preserveVideoRecording))
    }

    private fun queueCameraOpen(request: CameraOpenRequest) {
        pendingCameraOpenRequest = request
        when (cameraDeviceLifecycle) {
            CameraDeviceLifecycle.CLOSED -> openPendingCameraRequest()
            CameraDeviceLifecycle.OPENING,
            CameraDeviceLifecycle.OPEN -> closeCameraInternal(
                preserveVideoRecording = request.preserveVideoRecording,
                clearPendingOpen = false,
            )
            CameraDeviceLifecycle.CLOSING -> {
                PLog.d(TAG, "Camera open queued while previous device is closing")
            }
        }
    }

    /**
     * Opens the camera in Photo mode before the preview surface exists, so opening and session
     * configuration overlap the UI start-up. [openCamera] later attaches the surface to this open.
     */
    fun openCameraWithoutPreview() {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { openCameraWithoutPreview() }
            return
        }
        if (
            _state.value.captureMode != CaptureMode.PHOTO ||
            cameraDeviceLifecycle != CameraDeviceLifecycle.CLOSED ||
            pendingCameraOpenRequest != null
        ) {
            return
        }
        pendingCameraOpenRequest = CameraOpenRequest(surfaceTexture = null, preserveVideoRecording = false)
        openPendingCameraRequest()
    }

    /** Closes a camera opened by [openCameraWithoutPreview] whose preview surface never arrived. */
    fun closeCameraWithoutPreview() {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { closeCameraWithoutPreview() }
            return
        }
        if (surfacelessOpenGeneration == cameraOpenGeneration && previewSurfaceTexture == null) {
            PLog.d(TAG, "Closing camera opened without a preview surface")
            closeCameraInternal(preserveVideoRecording = false, clearPendingOpen = true)
        }
    }

    // What the session of a camera opened without a surface was built from; if any of it changed
    // before the surface arrived, the camera reopens instead of reusing that session.
    private fun surfacelessOpenSettings(): List<Any?> = _state.value.let {
        listOf(
            it.currentCameraId, it.captureMode, it.aspectRatio, requestedRawCaptureEnabled,
            it.useP010, it.useP3ColorSpace, it.photoResolutionCapMp, it.activeFrontPhotoResolutionCapMp, it.frontStillJpeg,
            it.multiFrameOutputScale,
            it.photoPreviewStabilizationEnabled, it.useLivePhoto,
            it.vendorCaptureSettingsByLens, it.customVendorKeySettings,
        )
    }

    private fun attachPreviewSurface(surfaceTexture: SurfaceTexture) {
        surfaceTexture.setDefaultBufferSize(previewBufferSize.width, previewBufferSize.height)
        previewSurfaceTexture = surfaceTexture
        // A YUV preview reader (preview stabilization) already is the camera's preview output.
        if (previewYuvReader == null) previewSurface = Surface(surfaceTexture)
        PLog.d(TAG, "Preview surface attached to the open camera: deferredSession=${deferredPreview != null}")
        // Still opening: onOpened creates the session with this surface.
        if (cameraDevice == null) return
        if (deferredPreview != null) {
            finalizeDeferredPreview()
        } else {
            createPreviewSession()
        }
    }

    private fun openPendingCameraRequest() {
        if (cameraDeviceLifecycle != CameraDeviceLifecycle.CLOSED) return
        val request = pendingCameraOpenRequest ?: return
        pendingCameraOpenRequest = null
        cameraDeviceLifecycle = CameraDeviceLifecycle.OPENING
        openCameraNow(request)
    }

    @SuppressLint("MissingPermission")
    private fun openCameraNow(request: CameraOpenRequest) {
        val surfaceTexture = request.surfaceTexture
        val preserveVideoRecording = request.preserveVideoRecording
        clearPointFocusState()
        val openGeneration = ++cameraOpenGeneration

        // 确保在权限已授予后才发现相机（延迟初始化）
        if (_state.value.availableCameras.isEmpty()) {
            PLog.i(TAG, "首次打开相机，开始发现可用摄像头")
            try {
                discoverCameras()
            } catch (error: Exception) {
                handleCameraOpenFailure(
                    cameraId = "",
                    errorCode = ERROR_CAMERA_CHARACTERISTICS_UNAVAILABLE,
                    message = "摄像头列表加载失败",
                    error = error
                )
                return
            }
        }

        val cameraId = _state.value.currentCameraId
        val selectedCamera = _state.value.getCurrentCameraInfo()
        val openCameraId = selectedCamera?.getOpenCameraId() ?: cameraId
        val targetZoomRatioByMain = getTargetZoomRatioByMain(_state.value, selectedCamera)
        val captureMode = _state.value.captureMode
        if (cameraId.isEmpty()) {
            handleCameraOpenFailure(
                cameraId = cameraId,
                errorCode = ERROR_CAMERA_CHARACTERISTICS_UNAVAILABLE,
                message = "未发现可用摄像头",
                error = IllegalStateException("Camera discovery returned no available camera")
            )
            return
        }

        activeOpenCameraId = openCameraId
        val requestedPhysicalCameraId = resolveRequestedPhysicalCameraId(_state.value, selectedCamera)
        var outputPhysicalCameraId = requestedPhysicalCameraId
        activeOutputPhysicalCameraId = outputPhysicalCameraId

        PLog.i(
            TAG,
            "Opening camera: selected=$cameraId, open=$openCameraId, targetZoom=$targetZoomRatioByMain, " +
                    "physicalOutput=$outputPhysicalCameraId, " +
                    "mode: ${captureMode.name}"
        )

        var previewSize = _state.value.currentPreviewSize
        val targetPhotoCaptureCapabilities: PhotoCaptureCapabilities
        availableCaptureRequestKeyNames = null

        try {
            try {
                val openCharacteristics = getCameraCharacteristicsCached(openCameraId)
                cacheActiveCameraCharacteristics(openCameraId, openCharacteristics)
                availableCaptureRequestKeyNames = loadAvailableCaptureRequestKeyNames(openCharacteristics)

                // 缓存固定属性（传感器方向、镜头朝向、硬件级别）
                // 这些值在相机生命周期内不会改变，避免在每帧预览中重复获取
                cachedSensorOrientation = openCharacteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
                cachedLensFacing = openCharacteristics.get(CameraCharacteristics.LENS_FACING)
                    ?: CameraCharacteristics.LENS_FACING_BACK
                cachedHardwareLevel = openCharacteristics.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                    ?: CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED

                val hardwareLevelName = when (cachedHardwareLevel) {
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                    else -> "UNKNOWN($cachedHardwareLevel)"
                }

                // 更新硬件能力缓存
                val capabilities =
                    openCharacteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
                targetPhotoCaptureCapabilities = PhotoCaptureCapabilities.fromCamera(cachedHardwareLevel, capabilities)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    isStreamUseCaseSupported = capabilities.contains(
                        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_STREAM_USE_CASE
                    )
                    availableStreamUseCases = openCharacteristics.get(
                        CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES
                    ) ?: longArrayOf()
                } else {
                    isStreamUseCaseSupported = false
                    availableStreamUseCases = longArrayOf()
                }
                var capabilityCameraId = outputPhysicalCameraId ?: openCameraId
                val capabilityCharacteristics = if (capabilityCameraId == openCameraId) {
                    openCharacteristics
                } else {
                    getCameraCharacteristicsOrNull(
                        capabilityCameraId,
                        "physical output capability preload"
                    ) ?: run {
                        PLog.w(
                            TAG,
                            "Physical output camera $capabilityCameraId characteristics unavailable; " +
                                    "falling back to open camera $openCameraId"
                        )
                        outputPhysicalCameraId = null
                        activeOutputPhysicalCameraId = null
                        capabilityCameraId = openCameraId
                        openCharacteristics
                    }
                }
                realtimeStabilizationCoordinator.configureCamera(
                    cameraId = capabilityCameraId,
                    characteristics = capabilityCharacteristics,
                    timingCharacteristics = openCharacteristics,
                )
                if (_state.value.captureMode == CaptureMode.PHOTO &&
                    _state.value.isPhotoPreviewStabilizationEnabled &&
                    !realtimeStabilizationCoordinator.isCurrentCameraSupported
                ) {
                    PLog.e(
                        TAG,
                        "Disabling photo preview stabilization: current camera is unsupported"
                    )
                    _state.update { s -> s.copy(
                        photoPreviewStabilizationEnabled = false
                    ) }
                    notifyEnhancedStabilizationUnavailable(
                        EnhancedStabilizationFallback.PhotoPreview
                    )
                }
                isManualSensorSupported =
                    capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) &&
                        openCharacteristics.readMetadataOrNull(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) != null &&
                        openCharacteristics.readMetadataOrNull(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) != null
                isManualPostProcessingSupported =
                    capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING)
                isFlashSupported = openCharacteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: false
                maxAfRegions = openCharacteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
                maxAeRegions = openCharacteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
                val maxAwbRegions = openCharacteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AWB) ?: 0
                availableAfModes =
                    openCharacteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
                availableEdgeModes =
                    openCharacteristics.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
                availableNoiseReductionModes =
                    openCharacteristics.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
                        ?: intArrayOf()
                availableTonemapModes =
                    openCharacteristics.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: intArrayOf()
                availableColorCorrectionAberrationModes =
                    openCharacteristics.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES)
                        ?: intArrayOf()
                availableHotPixelModes =
                    openCharacteristics.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES)
                        ?: intArrayOf()
                availableShadingModes =
                    openCharacteristics.get(CameraCharacteristics.SHADING_AVAILABLE_MODES) ?: intArrayOf()
                availableDistortionCorrectionModes =
                    openCharacteristics.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES)
                        ?: intArrayOf()
                availableVideoStabilizationModes =
                    openCharacteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                        ?: intArrayOf()
                availableOpticalStabilizationModes =
                    openCharacteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                        ?: intArrayOf()
                availableLensShadingMapModes =
                    openCharacteristics.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)
                        ?: intArrayOf()
                availableFaceDetectModes =
                    openCharacteristics.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
                        ?: intArrayOf()
                maxFaceCount =
                    openCharacteristics.get(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT) ?: 0
                faceDetectMode = resolveFaceDetectMode(availableFaceDetectModes, maxFaceCount)
                sonyFeatures = SonySubjectFeatures.of(
                    openCharacteristics,
                    faceDetection = faceDetectMode != CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF,
                )
                resetSubjectState()
                Log.i(SonySubjectKeys.LOG_TAG, "camera=$capabilityCameraId $sonyFeatures")
                resetHintState(SonyHintFeatures.of(
                    openCharacteristics,
                    faceDetection = faceDetectMode != CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF,
                ))
                Log.i(SonyHintKeys.LOG_TAG, "camera=$capabilityCameraId $hintFeatures")
                availableColorCorrectionModes = loadAvailableColorCorrectionModes(openCharacteristics)
                isRawSupported = resolveRawCaptureOutput(capabilityCharacteristics, outputPhysicalCameraId) != null

                availableAeModes =
                    openCharacteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES) ?: intArrayOf()
                availableAwbModes =
                    openCharacteristics.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
                cctWhiteBalanceRange = loadCctWhiteBalanceRange(openCharacteristics)
                configureWhiteBalanceOutput(capabilityCameraId, capabilityCharacteristics)

                PLog.i(
                    TAG,
                    "Flash capabilities: available=$isFlashSupported, " +
                            "aeModes=${availableAeModes.joinToString()}, " +
                            "alwaysFlash=${availableAeModes.contains(CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)}, " +
                            "aeOn=${availableAeModes.contains(CaptureRequest.CONTROL_AE_MODE_ON)}, " +
                            "aeOff=${availableAeModes.contains(CaptureRequest.CONTROL_AE_MODE_OFF)}"
                )
                PLog.i(
                    TAG,
                    "Face detection: available=${availableFaceDetectModes.joinToString()}, " +
                            "maxFaces=$maxFaceCount, selected=${faceDetectModeName(faceDetectMode)}"
                )

                isP010Supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        isOutputFormatAdvertised(capabilityCharacteristics, ImageFormat.YCBCR_P010) &&
                        (outputPhysicalCameraId?.let {
                            !isPhysicalOutputProfileFailed(it, ImageFormat.YCBCR_P010)
                        } ?: true)
                val resolvedVideoPreviewSize = refreshVideoCapabilities(openCharacteristics)
                // In every mode: connecting also tells the bridge Lilac is here, so it offers Lilac to other apps.
                checkSlowMotionAvailable()
                previewSize = when (captureMode) {
                    CaptureMode.VIDEO -> resolvedVideoPreviewSize
                    CaptureMode.PHOTO -> CameraUtils.getFixedPreviewSize(openCharacteristics, _state.value.aspectRatio)
                }
                surfaceTexture?.setDefaultBufferSize(previewSize.width, previewSize.height)

                val profile = if (cameraId == openCameraId && outputPhysicalCameraId == null &&
                    selectedCamera?.isVirtualIszLens != true
                ) UltraHighResolutionProfiles.find(openCameraId, openCharacteristics) else null
                val variant = profile?.variants?.firstOrNull {
                    failedUltraHighResolutionVariants[openCameraId]?.contains(it) != true
                }
                ultraHighResolutionAttempt = if (captureMode == CaptureMode.PHOTO &&
                    _state.value.ultraHighResolutionEnabled && profile != null && variant != null
                ) {
                    UltraHighResolutionAttempt(openCameraId, profile, variant)
                } else null

                PLog.i(
                    TAG, "Camera characteristics cached - selected=$cameraId, open=$openCameraId, " +
                            "capability=$capabilityCameraId, Level: $hardwareLevelName, " +
                            "ManualSensor: $isManualSensorSupported, ManualPost: $isManualPostProcessingSupported, " +
                            "RAW: $isRawSupported, P010: $isP010Supported, " +
                            "StreamUseCase: $isStreamUseCaseSupported " +
                            "[${availableStreamUseCases.joinToString()}], " +
                            "MaxRegions(AF/AE/AWB): $maxAfRegions/$maxAeRegions/$maxAwbRegions, " +
                            "AF modes: ${availableAfModes.joinToString()}, " +
                            "AWB modes: ${availableAwbModes.joinToString()}, " +
                            "ColorCorrection modes: ${availableColorCorrectionModes.joinToString()}, " +
                            "CCT range: $cctWhiteBalanceRange"
                )

                val selectableNrModes = buildSelectableNoiseReductionModes(availableNoiseReductionModes)

                val focusCharacteristics = resolveActiveFocusCharacteristics(openCharacteristics)?.second
                    ?: openCharacteristics
                val minimumFocusDistance =
                    focusCharacteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                maxAfRegions =
                    focusCharacteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
                availableAfModes =
                    focusCharacteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
                val supportsPointAutoFocus = supportsPointAutoFocus(
                    minimumFocusDistance = minimumFocusDistance,
                    maxRegions = maxAfRegions,
                    afModes = availableAfModes,
                )

                // A camera without manual exposure (such as a front camera) always meters on its own. A manual
                // ISO or shutter left from another camera would otherwise freeze its readings and grey out EV.
                val supportsManualExposure = isManualSensorSupported &&
                    availableAeModes.contains(CaptureRequest.CONTROL_AE_MODE_OFF)
                _state.update { currentState ->
                    currentState.copy(
                        useRaw = requestedRawCaptureEnabled,
                        isRawSupported = isRawSupported,
                        isManualSensorSupported = isManualSensorSupported,
                        isIsoAuto = currentState.isIsoAuto || !supportsManualExposure,
                        isShutterSpeedAuto = currentState.isShutterSpeedAuto || !supportsManualExposure,
                        exposureBias = if (supportsManualExposure) currentState.exposureBias
                        else currentState.exposureCompensation * currentState.getExposureCompensationStep(),
                        ultraHighResolutionSupported = variant != null,
                        ultraHighResolutionEnabled = ultraHighResolutionAttempt != null,
                        isP010Supported = isP010Supported,
                        availableNrModes = selectableNrModes,
                        availableEdgeModes = availableEdgeModes,
                        currentPreviewSize = previewSize,
                        currentCaptureSize = if (captureMode == CaptureMode.VIDEO) {
                            previewSize
                        } else {
                            currentState.currentCaptureSize
                        },
                        minimumFocusDistance = minimumFocusDistance,
                        supportsPointAutoFocus = supportsPointAutoFocus,
                        supportsPointMetering = maxAeRegions > 0,
                        supportsManualSensorExposure = supportsManualSensorExposure,
                    )
                }
                if (_state.value.isLivePhotoEnabled) livePhotoRecorder.startRecording()
                refreshHyperfocalFocusDistanceIfEnabled(updatePreview = false)
                applyRetainedCaptureSettings()
            } catch (e: Exception) {
                handleCameraOpenFailure(
                    cameraId = openCameraId,
                    errorCode = ERROR_CAMERA_CHARACTERISTICS_UNAVAILABLE,
                    message = "相机特性不可用",
                    error = e
                )
                surfaceTexture?.setDefaultBufferSize(previewSize.width, previewSize.height)
                return
            }

            // Photo preview is attached after the RAW or YUV reader is created.
            previewSurfaceTexture = surfaceTexture
            previewSurface = if (
                captureMode == CaptureMode.VIDEO && _state.value.videoConfig.effectiveInputMode == VideoInputMode.YUV
            ) {
                createPreviewYuvReader(previewSize).surface
            } else {
                surfaceTexture?.let(::Surface)
            }
            if (captureMode == CaptureMode.VIDEO) videoPreviewSurfaceSize = previewSize

            if (captureMode == CaptureMode.PHOTO) {
                val aspectRatio = state.value.aspectRatio
                val ultraProfile = ultraHighResolutionAttempt?.profile
                val effectivelyUseRaw = requestedRawCaptureEnabled && isRawSupported
                val openCharacteristics = getCameraCharacteristicsCached(openCameraId)
                var outputCameraIdForStreams = outputPhysicalCameraId ?: openCameraId
                var outputCharacteristicsForStreams = if (outputCameraIdForStreams == openCameraId) {
                    openCharacteristics
                } else {
                    getCameraCharacteristicsCached(outputCameraIdForStreams)
                }
                var rawOutput = if (effectivelyUseRaw && ultraProfile == null) {
                    resolveRawCaptureOutput(outputCharacteristicsForStreams, outputPhysicalCameraId)
                } else {
                    null
                }
                val wantsP010 = !effectivelyUseRaw &&
                        isP010Supported &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        state.value.useP010
                var captureFormat = if (ultraProfile != null) {
                    ultraProfile.rawFormat
                } else if (rawOutput != null) {
                    rawOutput.format
                } else if (wantsP010 && isOutputFormatAdvertised(outputCharacteristicsForStreams, ImageFormat.YCBCR_P010)) {
                    ImageFormat.YCBCR_P010
                } else {
                    ImageFormat.YUV_420_888
                }
                if (outputPhysicalCameraId != null && isPhysicalOutputProfileFailed(outputPhysicalCameraId, captureFormat)) {
                    val failedPhysicalCameraId = outputPhysicalCameraId
                    PLog.w(
                        TAG,
                        "Skipping previously failed physical output profile: " +
                                "physicalCameraId=$failedPhysicalCameraId, format=${imageFormatToString(captureFormat)}. " +
                                "Falling back to logical output for this profile."
                    )
                    outputPhysicalCameraId = null
                    activeOutputPhysicalCameraId = null
                    outputCameraIdForStreams = openCameraId
                    outputCharacteristicsForStreams = openCharacteristics
                    rawOutput = null
                    captureFormat = ImageFormat.YUV_420_888
                }
                previewSize = ultraProfile?.previewSize
                    ?: CameraUtils.getFixedPreviewSize(outputCharacteristicsForStreams, aspectRatio)
                surfaceTexture?.setDefaultBufferSize(previewSize.width, previewSize.height)
                previewBufferSize = previewSize
                if (ultraProfile == null && shouldUseAlgorithmicStabilization()) {
                    // Preview stabilization reads the frames as YUV; otherwise the viewfinder keeps the camera
                    // texture, which allows the deferred preview and needs no conversion pass.
                    previewSurface?.release()
                    previewSurface = createPreviewYuvReader(previewSize).surface
                }
                val highResolutionProfile = "$outputCameraIdForStreams:$captureFormat"
                val maxCaptureMegapixels = if (
                    outputCharacteristicsForStreams.get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_FRONT
                ) {
                    _state.value.activeFrontPhotoResolutionCapMp
                } else {
                    _state.value.photoResolutionCapMp
                }
                val captureSizeSelection = if (rawOutput != null || ultraProfile != null) {
                    null
                } else {
                    CameraUtils.selectCaptureSize(
                        outputCharacteristicsForStreams,
                        aspectRatio,
                        captureFormat,
                        includeHighResolution = highResolutionProfile !in failedHighResolutionCaptureProfiles,
                        maxMegapixels = maxCaptureMegapixels,
                    )
                }
                val captureSize = ultraProfile?.captureSize ?: rawOutput?.size ?: captureSizeSelection!!.size
                photoStreamSizing = PhotoStreamSizing(
                    outputCharacteristicsForStreams, rawOutput?.size, captureFormat,
                    highResolutionProfile !in failedHighResolutionCaptureProfiles, maxCaptureMegapixels,
                    previewSize, captureSize,
                )
                activeHighResolutionCaptureProfile =
                    highResolutionProfile.takeIf { captureSizeSelection?.isHighResolution == true }
                captureSizeSelection?.let { selection ->
                    PLog.i(
                        TAG,
                        "Capture size candidates: selected=${selection.size.width}x${selection.size.height}, " +
                                "highResolution=${selection.isHighResolution}, " +
                                "maxStandard=${selection.maxStandardSize?.let { "${it.width}x${it.height}" }}, " +
                                "maxHighResolution=${selection.maxHighResolutionSize?.let { "${it.width}x${it.height}" }}, " +
                                "highResolutionDisabled=${highResolutionProfile in failedHighResolutionCaptureProfiles}"
                    )
                    val maxPixels = listOfNotNull(selection.maxStandardSize, selection.maxHighResolutionSize)
                        .maxOfOrNull { it.width.toLong() * it.height } ?: 0L
                    // Same 5% slack as the cap itself: at or below 8 MP, Full, 12 MP and 8 MP all pick one size.
                    _state.update { it.copy(photoResolutionAdjustable = maxPixels > 8 * 1_050_000L) }
                }

                val isP3Supported = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    outputCharacteristicsForStreams.get(CameraCharacteristics.REQUEST_AVAILABLE_COLOR_SPACE_PROFILES)
                        ?.getSupportedColorSpaces(captureFormat)
                        ?.contains(ColorSpace.Named.DISPLAY_P3) == true
                } else false

                _state.update { s -> s.copy(
                    isP3Supported = isP3Supported,
                    currentPreviewSize = previewSize,
                    currentCaptureSize = captureSize
                ) }

                val readerMaxImages = resolveImageReaderMaxImages()
                imageReaderMaxImages = readerMaxImages

                PLog.d(
                    TAG,
                    "拍照尺寸: ${captureSize.width}x${captureSize.height}, 预览尺寸: ${previewSize.width}x${previewSize.height}, " +
                        "格式: ${imageFormatToString(captureFormat)}, stream=$outputCameraIdForStreams, " +
                        "isP3Supported: $isP3Supported, imageReaderMaxImages: $readerMaxImages"
                )
                try {
                    val captureReader = if (ultraProfile != null) {
                        ImageReader.newInstance(
                            captureSize.width, captureSize.height, captureFormat,
                            MultiFrameConfig.MAX_ULTRA_HIGH_RESOLUTION_FRAME_COUNT, ultraProfile.rawUsage,
                        )
                    } else {
                        ImageReader.newInstance(captureSize.width, captureSize.height, captureFormat, readerMaxImages)
                    }
                    imageReader = captureReader
                    // A new reader changes the rule (RAW refuses while an earlier shot's frames are open); show it before a press.
                    updateCaptureBusy()
                    if (ultraProfile != null) {
                        val rawReader = ImageReader.newInstance(
                            previewSize.width, previewSize.height, ultraProfile.rawFormat,
                            ULTRA_HIGH_RESOLUTION_PREVIEW_MAX_IMAGES, ultraProfile.previewRawUsage,
                        )
                        ultraHighResolutionPreviewReader = rawReader
                        previewSurface = rawReader.surface
                        attachPhotoImageListener(rawReader)
                        ultraProfile.companionSize?.let { size ->
                            val companion = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
                            ultraHighResolutionCompanionReader = companion
                            companion.setOnImageAvailableListener({ source ->
                                if (source === ultraHighResolutionCompanionReader) source.acquireLatestImage()?.close()
                            }, cameraHandler)
                        }
                    }
                    attachPhotoImageListener(captureReader, ultraHighResolutionStill = ultraProfile != null)
                } catch (error: RuntimeException) {
                    val attempt = ultraHighResolutionAttempt ?: throw error
                    // The readers are prepared before CameraManager.openCamera is called.
                    // This failure precedes any device callback that could finish a close.
                    PLog.w(TAG, "Unable to allocate Ultra HD readers", error)
                    cameraDeviceLifecycle = CameraDeviceLifecycle.CLOSED
                    if (retryUltraHighResolution(attempt, "reader allocation", openGeneration)) {
                        clearCameraSessionState("Ultra HD reader allocation")
                        return
                    }
                    throw error
                }
                safeCloseImageReader(rawCompanionJpegReader)
                rawCompanionJpegReader = if (captureFormat == ImageFormat.RAW_SENSOR || captureFormat == ImageFormat.RAW10) {
                    // shortcut: assumes JPEG is offered at the RAW size (true on lilac); check the stream map before upstreaming
                    ImageReader.newInstance(captureSize.width, captureSize.height, ImageFormat.JPEG, 2).apply {
                        // drain anything that arrives so the stream can never stall the camera,
                        // and drop the freed buffer so the discarded JPEG holds no memory between shots
                        setOnImageAvailableListener({ reader ->
                            // Next, not latest: a burst's first frame is the one kept.
                            while (true) {
                                val image = reader.acquireNextImage() ?: break
                                val bytes = try {
                                    takeRawCompanionJpeg(image.timestamp)?.let { shotId ->
                                        val buffer = image.planes[0].buffer
                                        shotId to ByteArray(buffer.remaining()).also(buffer::get)
                                    }
                                } catch (e: Exception) {
                                    PLog.e(TAG, "Cannot copy the camera JPEG", e)
                                    null
                                } finally {
                                    image.close()
                                }
                                bytes?.let { (shotId, jpeg) -> onRawCompanionJpeg?.invoke(shotId, jpeg) }
                            }
                            reader.discardFreeBuffers()
                        }, cameraHandler)
                    }
                } else frontStillJpegReader(captureFormat, outputCharacteristicsForStreams)
                frontStillJpegActive = rawCompanionJpegReader != null &&
                    captureFormat != ImageFormat.RAW_SENSOR && captureFormat != ImageFormat.RAW10

            } else {
                retireZslRing("no capture reader")
                safeCloseImageReader(imageReader)
                imageReader = null
                safeCloseImageReader(rawCompanionJpegReader)
                rawCompanionJpegReader = null
                frontStillJpegActive = false
                activeHighResolutionCaptureProfile = null
                _state.update { s -> s.copy(isP3Supported = false) }
            }

            if (surfaceTexture == null) {
                surfacelessOpenGeneration = openGeneration
                surfacelessOpenSettings = surfacelessOpenSettings()
            }
            prepareSonyVideoMode()
            PLog.d(TAG, "Opening camera: open=$openCameraId, selected=$cameraId, previewSurface=${surfaceTexture != null}")

            cameraManager.openCamera(openCameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (
                        openGeneration != cameraOpenGeneration ||
                        cameraDeviceLifecycle != CameraDeviceLifecycle.OPENING
                    ) {
                        PLog.w(TAG, "Ignoring stale camera open callback: camera=${camera.id}")
                        closeCameraDeviceAndAwait(camera, "stale camera open")
                        return
                    }
                    PLog.d(TAG, "Camera opened: ${camera.id}")
                    cameraDeviceLifecycle = CameraDeviceLifecycle.OPEN
                    cameraDevice = camera
                    _photoCaptureCapabilities.value = targetPhotoCaptureCapabilities
                    if (restartCameraForRawCaptureOutputMismatch("camera opened")) {
                        return
                    }
                    createPreviewSession(openGeneration = openGeneration)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    if (openGeneration != cameraOpenGeneration) {
                        closeCameraDeviceAndAwait(camera, "stale camera disconnect")
                        return
                    }
                    PLog.w(TAG, "Camera disconnected: ${camera.id} - 相机被其他应用或系统接管")
                    handleCameraDeviceUnavailable(
                        camera = camera,
                        reason = "camera disconnected: ${camera.id}"
                    )

                    // 通知上层：相机断开连接，可以在 onResume 时重试
                    onCameraError?.invoke(
                        ERROR_CAMERA_DISCONNECTED,
                        "相机已被其他应用或系统接管",
                        true  // canRetry = true
                    )
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    if (openGeneration != cameraOpenGeneration) {
                        closeCameraDeviceAndAwait(camera, "stale camera error")
                        return
                    }
                    if (error == ERROR_CAMERA_DEVICE && camera === cameraDevice) {
                        ultraHighResolutionAttempt?.let { attempt ->
                            if (retryUltraHighResolution(
                                    attempt, "camera device error", openGeneration,
                                    notifyCaptureFailure = _state.value.isCapturing,
                                    useYuvWhenExhausted = true,
                                )
                            ) return
                        }
                        if (restartWithYuvPreview("camera device error")) return
                    }
                    val errorMessage = when (error) {
                        ERROR_CAMERA_IN_USE ->
                            "相机正在被其他应用使用"

                        ERROR_MAX_CAMERAS_IN_USE ->
                            "已达到相机最大打开数量"

                        ERROR_CAMERA_DISABLED ->
                            "相机被系统策略禁用"

                        ERROR_CAMERA_DEVICE ->
                            "相机设备遇到严重错误"

                        ERROR_CAMERA_SERVICE ->
                            "相机服务遇到严重错误"

                        else -> "未知相机错误 ($error)"
                    }

                    PLog.e(TAG, "Camera error: ${camera.id}, error=$error - $errorMessage")
                    if (error == ERROR_CAMERA_DEVICE) {
                        // only while a RAW shot is in flight: preview-only error 4s (e.g. turning on preview stabilization in Pro mode) leave the shim healthy
                        activePhotoCapture?.let { markRawHalPoisoned(it, "camera error 4 during capture") }
                    }
                    handleCameraDeviceUnavailable(
                        camera = camera,
                        reason = "camera error ${camera.id}: $error"
                    )

                    // 判断是否可以重试
                    val canRetry = when (error) {
                        ERROR_CAMERA_IN_USE,
                        ERROR_MAX_CAMERAS_IN_USE -> true

                        ERROR_CAMERA_DISABLED,
                        ERROR_CAMERA_DEVICE,
                        ERROR_CAMERA_SERVICE -> false

                        else -> false
                    }

                    // 通知上层
                    onCameraError?.invoke(error, errorMessage, canRetry)
                    _state.update { s -> s.copy(isCapturing = false) }
                }

                override fun onClosed(camera: CameraDevice) {
                    handleCameraDeviceClosed(camera)
                }
            }, cameraHandler)

        } catch (e: Exception) {
            handleCameraOpenFailure(
                cameraId = openCameraId,
                errorCode = ERROR_CAMERA_OPEN_FAILED,
                message = "相机打开失败",
                error = e
            )
        }
    }

    fun updateHistogram(histogram: IntArray) {
        _state.update { s -> s.copy(histogram = histogram) }
    }

    private fun attachPhotoImageListener(reader: ImageReader, ultraHighResolutionStill: Boolean = false) {
        reader.setOnImageAvailableListener({ source ->
            if (source !== imageReader && source !== ultraHighResolutionPreviewReader) return@setOnImageAvailableListener
            try {
                val sharedRaw = isRawCaptureReader(source) && !ultraHighResolutionStill
                while ((!ultraHighResolutionStill || acquiredUltraHighResolutionStills.get() < source.maxImages) &&
                    canAcquireImage("Too many open images")
                ) {
                    val image = trackImage(source.acquireNextImage(), ultraHighResolutionStill) ?: break
                    if (sharedRaw) {
                        processSharedRawImage(source, image)
                    } else if (!routeZslStreamImage(image)) {
                        processOrBufferImageForCaptureResult(image)
                    }
                }
                // trackImage counted the stream frames as shot images before they were routed
                if (zslRing != null) updateCaptureBusy()
            } catch (error: Exception) {
                PLog.e(TAG, "Error in onImageAvailable", error)
                photoCaptures.values.filter { it.reader === source }.toList().forEach {
                    failPhotoCapture(it, "image acquisition failed", retryUltra = true)
                }
            }
        }, cameraHandler)
    }

    fun calculateAutoMetering(totalWeight: Double, weightedSumLuminance: Double) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { calculateAutoMetering(totalWeight, weightedSumLuminance) }
            return
        }
        if (captureSession == null || stillFlashCaptureState != null || activeMultiFrameTorchWarmupGeneration != 0L) {
            return
        }
        val currentState = _state.value
        if (!usesCameraAutoExposure(currentState) && (currentState.isIsoAuto || currentState.isShutterSpeedAuto)) {

            // --- 1. 计算亮度 ---
            val rawAvgLuminance = if (totalWeight > 0) weightedSumLuminance / totalWeight else 0.0

            // 保护：如果画面全黑，避免除以0或Log错误
            if (rawAvgLuminance < 1.0) return

            // --- 2. 按自动调整的参数选择测光域 ---
            val currentShutter = currentState.shutterSpeed
            val clampedPreviewTime = currentShutter.coerceAtMost(getMaxPreviewExposureTime(currentState))
            val aperturePriority = currentState.isIsoAuto && currentState.isShutterSpeedAuto
            // 手动快门、自动 ISO：以实际预览亮度为目标。超过预览快门上限后，
            // 不能用拍摄快门放大测光亮度，否则会持续降低 ISO，反而压暗取景器。
            // 手动 ISO、自动快门：仍需换算拍摄亮度，才能在预览曝光不再变化时
            // 求出正确的长曝光快门，而不是一直增加到传感器上限。
            val exposureRatio = if (currentState.isShutterSpeedAuto && !aperturePriority) {
                currentShutter.toDouble() / clampedPreviewTime.toDouble()
            } else {
                1.0
            }
            val meteredLuminance = rawAvgLuminance * exposureRatio

            val targetLuminance = 128.0 // Target (Gamma Corrected 18% Gray)

            // --- 3. 计算 EV 误差 ---
            // 使用 Log2 计算差了多少档光圈 (Stops)
            // 这是一个更符合人眼和相机光学的度量方式
            val evErrorStops = ln(targetLuminance / meteredLuminance) / ln(2.0)

            // --- 4. 稳定性控制 (Deadband) ---
            // 如果误差在 +/- 0.3 EV (约 1/3 档) 以内，认为曝光准确，不调整
            // 这能极大减少画面“呼吸感”
            if (abs(evErrorStops) < 0.3) {
                return
            }

            // --- 5. 计算修正系数 (P控制 + 阻尼) ---
            // 阻尼系数 0.2 ~ 0.5 比较合适，太小收敛慢，太大容易震荡
            val damping = 0.3
            // 限制单次最大调整幅度，防止突变 (例如限制在 +/- 1 EV 内)
            val limitedEvError = evErrorStops.coerceIn(-1.0, 1.0)
            val correctionFactor = 2.0.pow(limitedEvError * damping)

            // --- 6. 应用调整 ---
            var newIso = currentState.iso
            var newShutter = currentState.shutterSpeed
            var needsUpdate = false

            if (aperturePriority) {
                val (iso, shutter) = meterAperturePriority(currentState, clampedPreviewTime, correctionFactor)
                newIso = iso
                newShutter = shutter
                needsUpdate = newIso != currentState.iso || newShutter != currentShutter
            } else if (currentState.isIsoAuto) {
                // 快门优先模式：快门固定，调 ISO
                val calculatedIso = (currentState.iso * correctionFactor).toInt()
                val range = currentState.getIsoRange()
                val clampedIso = calculatedIso.coerceIn(range.lower, range.upper)

                // 只有变化量超过一定阈值才应用（防止 ISO 在 100 和 101 之间跳动）
                if (abs(clampedIso - currentState.iso) > currentState.iso * 0.05) {
                    newIso = clampedIso
                    needsUpdate = true
                }
            } else {
                // ISO 优先模式：ISO 固定，调快门
                val calculatedShutter = (currentState.shutterSpeed * correctionFactor).toLong()
                val range = currentState.getManualShutterSpeedRange()
                val clampedShutter = calculatedShutter.coerceIn(range.lower, range.upper)

                if (abs(clampedShutter - currentState.shutterSpeed) > currentState.shutterSpeed * 0.05) {
                    newShutter = clampedShutter
                    needsUpdate = true
                }
            }

            // --- 7. 下发指令 ---
            if (needsUpdate) {
                PLog.d(
                    TAG,
                    "SEMI_AUTO_METERING aperture=${currentState.requestedPhysicalAperture} " +
                        "isoAuto=${currentState.isIsoAuto} shutterAuto=${currentState.isShutterSpeedAuto} " +
                        "previewLuma=$rawAvgLuminance meteredLuma=$meteredLuminance " +
                        "exposureRatio=$exposureRatio evError=$evErrorStops " +
                        "previewShutterNs=$clampedPreviewTime " +
                        "captureShutterNs=$currentShutter->$newShutter " +
                        "iso=${currentState.iso}->$newIso",
                )
                // 更新状态
                _state.update { s -> s.copy(iso = newIso, shutterSpeed = newShutter) }

                previewRequestBuilder?.let { builder ->
                    applyExposureSettings(builder, _state.value, isCapture = false)
                    updatePreview()
                }
            }
        }
    }

    private fun meterAperturePriority(
        state: CameraState,
        previewShutter: Long,
        correctionFactor: Double,
    ): Pair<Int, Long> {
        val isoRange = state.getIsoRange()
        val shutterRange = getAperturePriorityShutterRange(state)
        val targetExposure = state.iso.toDouble() * previewShutter * correctionFactor

        // Split the EV change between the automatic axes, then let the other axis
        // absorb the remainder when a sensor or frame-rate limit is reached.
        val balancedShutter = (previewShutter * correctionFactor.pow(0.5)).roundToLong()
            .coerceIn(shutterRange.lower, shutterRange.upper)
        val iso = (targetExposure / balancedShutter).roundToInt().coerceIn(isoRange.lower, isoRange.upper)
        val shutter = (targetExposure / iso).roundToLong().coerceIn(shutterRange.lower, shutterRange.upper)
        return iso to shutter
    }

    private fun getAperturePriorityShutterRange(state: CameraState): Range<Long> {
        val range = state.getManualShutterSpeedRange()
        val limit = if (state.captureMode == CaptureMode.VIDEO) {
            1_000_000_000L / state.videoConfig.fps.fps
        } else {
            getMaxPreviewExposureTime(state)
        }
        return Range(range.lower, limit.coerceIn(range.lower, range.upper))
    }

    private fun CameraState.withAperturePriorityShutterLimit(): CameraState {
        if (isApertureAuto || !isIsoAuto || !isShutterSpeedAuto || !supportsManualSensorExposure) return this
        val shutter = getAperturePriorityShutterRange(this).clamp(shutterSpeed)
        return if (shutter != shutterSpeed) copy(shutterSpeed = shutter) else this
    }

    /** Recreate the consumer when its format or size changes, including EIS+ transitions. */
    private fun configureVideoPreviewSurface() {
        if (_state.value.captureMode != CaptureMode.VIDEO) return
        val texture = previewSurfaceTexture ?: return
        val size = _state.value.currentPreviewSize
        val usesYuv = _state.value.videoConfig.effectiveInputMode == VideoInputMode.YUV
        if (previewSurface != null && (previewYuvReader != null) == usesYuv &&
            videoPreviewSurfaceSize == size
        ) return
        val oldSession = captureSession
        invalidateCaptureSession(oldSession, "video input changed")
        safeCloseCaptureSession(oldSession, "video input changed")
        clearStabilizationInput()
        safeReleasePreviewSurface("video input changed")
        previewSurfaceTexture = texture
        texture.setDefaultBufferSize(size.width, size.height)
        previewSurface = if (usesYuv) createPreviewYuvReader(size).surface else Surface(texture)
        videoPreviewSurfaceSize = size
        PLog.i(TAG, "Video preview input configured: ${_state.value.videoConfig.effectiveInputMode}, size=$size")
    }

    private fun createPreviewSession(
        forceWithoutVendorSessionParameters: Boolean = false,
        openGeneration: Long = cameraOpenGeneration
    ) {
        val handler = cameraHandler ?: return
        if (Looper.myLooper() != handler.looper) {
            handler.post { createPreviewSession(forceWithoutVendorSessionParameters, openGeneration) }
            return
        }
        if (openGeneration != cameraOpenGeneration) {
            PLog.w(TAG, "Skipping stale preview session creation")
            return
        }
        val device = cameraDevice ?: return
        try {
            configureVideoPreviewSurface()
        } catch (error: Exception) {
            handlePreviewSessionFailure("configure video input", openGeneration, error)
            return
        }
        val surface = previewSurface
        val captureMode = _state.value.captureMode
        // Camera opened before the GL preview existed: configure the photo session now with a
        // deferred preview output and add the surface when it arrives.
        val deferPreview = surface == null && captureMode == CaptureMode.PHOTO && !deferredPreviewUnsupported
        if (surface == null && !deferPreview) return
        deferredPreview = null
        // createCaptureSession closes the previous session before onConfigured runs.
        // Stop exposing it while the replacement is being configured.
        invalidateCaptureSession(captureSession, "preview session replacement")
        // A session still being configured has no captureSession to invalidate, so its ring is retired here.
        retireZslRing("preview session replacement")
        val sonyMode = enteredSonyMode
        lastSonySessionMode = sonyMode.takeIf { captureMode == CaptureMode.VIDEO && surface != null && slowMotionSpec == null }
        if (captureMode == CaptureMode.VIDEO && slowMotionSpec != null && surface != null) {
            createSlowMotionSession(device, surface, handler, openGeneration)
            return
        }
        if (captureMode == CaptureMode.VIDEO && sonyMode != null && surface != null) {
            createSonyVideoSession(device, surface, handler, openGeneration)
            return
        }
        val sessionState = _state.value
        val reader = imageReader
        val ultraAttempt = ultraHighResolutionAttempt
        val companionSurface = ultraHighResolutionCompanionReader?.surface
        sessionRawPreviewStream = requestedRawPreviewStream
        rawPreviewReader = ultraHighResolutionPreviewReader ?: reader?.takeIf {
            // lilac's raw19 shim serves RAW only beside a full-size JPEG, so RAW cannot be a repeating stream there.
            !IS_LILAC && sessionState.isProfessionalMode && isRawCaptureReader(it) &&
                sessionRawPreviewStream == RawPreviewStream.RAW
        }
            ?.takeIf {
                val characteristics = activeOutputPhysicalCameraId
                    ?.let { id -> getCameraCharacteristicsOrNull(id, "RAW preview capabilities") }
                    ?: getActiveOpenCameraCharacteristics()
                val supported = characteristics != null && supportsRawPreviewCfa(characteristics, sessionState)
                if (!supported) PLog.w(TAG, "RAW preview unavailable for the configured CFA; using preview YUV")
                supported
            }
        rawPreviewLensId = rawPreviewReader?.let { sessionState.currentCameraId }
        rawPreviewBlackBorderCrop = rawPreviewReader?.let {
            sessionState.getCurrentCameraInfo()
                ?.takeIf { it.isVirtualIszLens && it.rawBlackBorderCrop.hasCrop }
                ?.rawBlackBorderCrop
        }
        val useP3ColorSpace = shouldUseP3ColorSpace()
        val stabilizationInput = if (shouldUseAlgorithmicStabilization()) {
            previewYuvReader
        } else {
            null
        }
        val useEnhancedStabilization = shouldUseVideoEnhancedStabilization()
        // Keep the recorder surface configured while paused; only repeating targets change.
        val videoSurface = videoRecorder.cameraInputSurface.takeIf {
            captureMode == CaptureMode.VIDEO && _state.value.videoRecordingState.isRecording &&
                _state.value.videoConfig.effectiveInputMode == VideoInputMode.OES
        }
        val sessionGeneration = ++previewSessionGeneration
        pendingVendorSessionParameterRestart = false
        val templateType = if (
            captureMode == CaptureMode.VIDEO &&
            !useEnhancedStabilization
        ) {
            CameraDevice.TEMPLATE_RECORD
        } else {
            CameraDevice.TEMPLATE_PREVIEW
        }
        PLog.i(
            TAG,
            "Creating repeating request: " +
                "outputs=${1 + listOfNotNull(reader?.surface, videoSurface, companionSurface).size}, " +
                "input=${rawPreviewReader?.imageFormat?.let(::imageFormatToString) ?: if (previewYuvReader != null) "YUV_420_888" else "OES"}, " +
                "template=${if (templateType == CameraDevice.TEMPLATE_PREVIEW) "PREVIEW" else "RECORD"}, " +
                "captureMode=$captureMode, enhancedStabilization=$useEnhancedStabilization"
        )
        var vendorSessionParametersApplied = false

        if (captureMode == CaptureMode.PHOTO && reader != null && zslActive) startZslRing(reader)
        val buildPreviewRequest = { target: Surface ->
            device.createCaptureRequest(templateType).apply {
                val selectedCameraId = _state.value.currentCameraId
                val previousLensId = apertureCameraId.takeIf { apertureSelectedCameraId == selectedCameraId }
                apertureSelectedCameraId = selectedCameraId
                refreshLensApertureCapabilities(
                    activeOutputPhysicalCameraId ?: previousLensId ?: activeOpenCameraId,
                    this,
                )
                defaultPreviewAperture = get(CaptureRequest.LENS_APERTURE)
                addPreviewTargets(this, target, stabilizationInput != null)
                videoSurface?.takeIf { _state.value.videoRecordingState.shouldAttachCameraInput() }
                    ?.let(::addTarget)
                if (zslRing != null) applyZslStream(this, true)

                // 应用所有相机参数（曝光、白平衡、闪光灯、变焦）
                applyBaseCameraSettings(this, isCapture = false)
            }
        }

        try {
            previewRequestBuilder = surface?.let(buildPreviewRequest)
            PLog.i(
                TAG,
                "Preview stabilization request: generation=$sessionGeneration, mode=$captureMode, " +
                    "algorithmic=${stabilizationInput != null}, " +
                    "videoRequested=${previewRequestBuilder?.get(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE)}, " +
                    "opticalRequested=${previewRequestBuilder?.get(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE)}, " +
                    "advertisedOpticalModes=${availableOpticalStabilizationModes.contentToString()}"
            )

            val surfaces = mutableListOf(surface)
            videoSurface?.let(surfaces::add)
            if (captureMode == CaptureMode.PHOTO) {
                val captureReader = reader ?: return
                surfaces += captureReader.surface
            }

            if (captureMode == CaptureMode.VIDEO) {
                val sessionOperatingMode = resolveVideoSessionOperatingMode()
                PLog.i(
                    TAG,
                    "Creating video session: operatingMode=0x${sessionOperatingMode.toString(16)}, " +
                        "oppoSuperStabilization=${isOppoSuperStabilizationActive()}, " +
                        "lensFacing=${if (isCurrentCameraFrontFacing()) "front" else "rear"}"
                )
                val sessionConfig = SessionConfiguration(
                    sessionOperatingMode,
                    buildList {
                        add(createOutputConfiguration(surface))
                        videoSurface?.let { add(createOutputConfiguration(it)) }
                    },
                    Executor { handler.post(it) },
                    object : CameraCaptureSession.StateCallback() {
                        override fun onClosed(session: CameraCaptureSession) {
                            invalidateCaptureSession(session, "video session closed")
                        }

                        override fun onConfigured(session: CameraCaptureSession) {
                            if (openGeneration != cameraOpenGeneration || sessionGeneration != previewSessionGeneration) {
                                PLog.w(TAG, "Closing stale video preview session")
                                safeCloseCaptureSession(session, "stale video preview session")
                                return
                            }
                            onSessionConfigured(session, openGeneration, sessionGeneration, stabilizationInput)
                        }

                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            if (openGeneration != cameraOpenGeneration || sessionGeneration != previewSessionGeneration) {
                                safeCloseCaptureSession(session, "stale video configure failure")
                                return
                            }
                            PLog.e(TAG, "Video session configuration failed")
                            safeCloseCaptureSession(session, "video configure failure")
                            if (vendorSessionParametersApplied &&
                                retryPreviewSessionWithoutVendorSessionParameters(
                                    reason = "video configure failed",
                                    openGeneration = openGeneration
                                )
                            ) {
                                return
                            }
                            if (retryPreviewSessionWithoutPhysicalOutput("video configure failed", openGeneration)) {
                                return
                            }
                            handlePreviewSessionFailure("video configure failed", openGeneration)
                        }
                    }
                )
                vendorSessionParametersApplied = applyInitialSessionParameters(
                    sessionConfig = sessionConfig,
                    device = device,
                    templateType = templateType,
                    includeVendorSessionParameters = !forceWithoutVendorSessionParameters
                ).usedVendorParameters
                device.createCaptureSession(sessionConfig)
                return
            }

            // Android 9+ 使用 SessionConfiguration
            val readerFormat = reader?.imageFormat ?: ImageFormat.YUV_420_888
            if (_state.value.isJpgMaxHdrEnabled) burstGyroRecorder.startSession(cameraHandler)
            PLog.i(
                TAG,
                "Creating preview session: readerFormat=${imageFormatToString(readerFormat)}, " +
                        "isP010Supported=$isP010Supported"
            )
            val previewOutput = createOutputConfiguration(surface)
            val outputConfigs = buildList {
                add(previewOutput)
                companionSurface?.let { add(createOutputConfiguration(it)) }
                reader?.surface?.let { captureSurface ->
                    add(createOutputConfiguration(captureSurface).apply {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            ultraAttempt?.profile?.captureStreamUseCase?.let(::setStreamUseCase)
                        }
                    })
                }
                rawCompanionJpegReader?.surface?.let { add(createOutputConfiguration(it)) }
            }
            val yuvEnginePreviewLensId = sessionState.currentCameraId.takeIf {
                sessionState.isRawCaptureEnabled && surface === previewYuvReader?.surface
            }
            val sessionConfig = SessionConfiguration(
                ultraAttempt?.variant?.operationMode ?: SessionConfiguration.SESSION_REGULAR,
                outputConfigs,
                Executor { handler.post(it) },
                object : CameraCaptureSession.StateCallback() {
                    override fun onClosed(session: CameraCaptureSession) {
                        invalidateCaptureSession(session, "photo session closed")
                    }

                    override fun onConfigured(session: CameraCaptureSession) {
                        if (openGeneration != cameraOpenGeneration || sessionGeneration != previewSessionGeneration) {
                            PLog.w(TAG, "Closing stale preview session")
                            safeCloseCaptureSession(session, "stale preview session")
                            return
                        }
                        if (deferPreview) {
                            val pending = deferredPreview
                            if (pending == null) {
                                safeCloseCaptureSession(session, "stale deferred preview session")
                                return
                            }
                            PLog.d(TAG, "Deferred preview session configured: surfaceReady=${previewSurface != null}")
                            pending.session = session
                            finalizeDeferredPreview()
                            return
                        }
                        onSessionConfigured(
                            session, openGeneration, sessionGeneration, stabilizationInput, yuvEnginePreviewLensId,
                        )
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (openGeneration != cameraOpenGeneration || sessionGeneration != previewSessionGeneration) {
                            safeCloseCaptureSession(session, "stale configure failure")
                            return
                        }
                        PLog.e(
                            TAG,
                            "Session configuration failed: readerFormat=${imageFormatToString(readerFormat)}, " +
                                    "sessionColorSpace=${if (useP3ColorSpace) "DISPLAY_P3" else "DEFAULT"}"
                        )
                        safeCloseCaptureSession(session, "photo configure failure")
                        if (deferPreview) {
                            fallBackFromDeferredPreview("configure failed", openGeneration)
                            return
                        }
                        if (ultraAttempt != null && retryUltraHighResolution(ultraAttempt, "configure failed", openGeneration)) return
                        if (vendorSessionParametersApplied &&
                            retryPreviewSessionWithoutVendorSessionParameters(
                                reason = "photo configure failed",
                                openGeneration = openGeneration
                            )
                        ) {
                            return
                        }
                        if (retryPhotoSessionWithoutHighResolutionCapture("photo configure failed", openGeneration)) {
                            return
                        }
                        if (retryPreviewSessionWithoutPhysicalOutput("photo configure failed", openGeneration)) {
                            return
                        }
                        if (activeOutputPhysicalCameraId == null &&
                            retryPhotoSessionAfterRawFailure("photo configure failed", openGeneration)
                        ) {
                            return
                        }
                        handlePreviewSessionFailure("photo configure failed", openGeneration)
                    }
                }
            )
            if (ultraAttempt == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                if (useP3ColorSpace) {
                    sessionConfig.setColorSpace(ColorSpace.Named.DISPLAY_P3)
                }
            }
            if (ultraAttempt != null) {
                val builder = device.createCaptureRequest(ultraAttempt.profile.sessionTemplate)
                ultraAttempt.profile.applySessionParameters(builder)
                sessionConfig.setSessionParameters(builder.build())
                PLog.i(TAG, "Ultra HD session: camera=${ultraAttempt.cameraId}, variant=${ultraAttempt.variant}")
            } else {
                vendorSessionParametersApplied = applyInitialSessionParameters(
                    sessionConfig = sessionConfig,
                    device = device,
                    templateType = templateType,
                    includeVendorSessionParameters = !forceWithoutVendorSessionParameters
                ).usedVendorParameters
            }
            if (deferPreview) {
                deferredPreview = DeferredPreview(
                    previewOutput, buildPreviewRequest, openGeneration, sessionGeneration, yuvEnginePreviewLensId,
                )
                PLog.d(TAG, "Creating photo session with a deferred preview output: ${previewBufferSize.width}x${previewBufferSize.height}")
            }
            device.createCaptureSession(sessionConfig)
        } catch (e: IllegalStateException) {
            PLog.w(TAG, "Failed to create preview session", e)
            if (deferPreview) {
                fallBackFromDeferredPreview("create session illegal state: ${e.message}", openGeneration)
                return
            }
            if (ultraAttempt != null && retryUltraHighResolution(ultraAttempt, "create session illegal state", openGeneration)) return
            if (vendorSessionParametersApplied &&
                retryPreviewSessionWithoutVendorSessionParameters(
                    reason = "create session illegal state: ${e.message}",
                    openGeneration = openGeneration
                )
            ) {
                return
            }
            if (retryPreviewSessionWithoutPhysicalOutput(
                    "create session illegal state: ${e.message}",
                    openGeneration
                )
            ) {
                return
            }
            handlePreviewSessionFailure("create session illegal state", openGeneration, e)
        } catch (e: Exception) {
            PLog.w(TAG, "Failed to create preview session", e)
            if (deferPreview) {
                fallBackFromDeferredPreview("create session exception: ${e.message}", openGeneration)
                return
            }
            if (ultraAttempt != null && retryUltraHighResolution(ultraAttempt, "create session exception", openGeneration)) return
            if (vendorSessionParametersApplied &&
                retryPreviewSessionWithoutVendorSessionParameters(
                    reason = "create session exception: ${e.message}",
                    openGeneration = openGeneration
                )
            ) {
                return
            }
            if (retryPreviewSessionWithoutPhysicalOutput(
                    "create session exception: ${e.message}",
                    openGeneration
                )
            ) {
                return
            }
            if (e is IllegalArgumentException && activeOutputPhysicalCameraId == null &&
                retryPhotoSessionAfterRawFailure("create session: ${e.message}", openGeneration)
            ) {
                return
            }
            handlePreviewSessionFailure("create session exception", openGeneration, e)
        }
    }

    private fun submitCurrentStabilizationResult(
        request: CaptureRequest,
        result: TotalCaptureResult,
        cameraId: String,
        physicalResult: CaptureResult?,
        externalLens: ExternalLensStabilizationConfig,
    ) {
        // Check the configured input as well as mutable UI state: selecting EIS can precede
        // camera-thread reconfiguration, while the current session still runs OIS requests.
        if (activeStabilizationInput == null || !shouldUseAlgorithmicStabilization()) {
            return
        }
        val timestampNs = physicalResult?.get(CaptureResult.SENSOR_TIMESTAMP)
            ?: result.get(CaptureResult.SENSOR_TIMESTAMP)
            ?: return
        if (timestampNs <= 0L) return
        if (stabilizationInputFirstTimestampNs == 0L) {
            stabilizationInputFirstTimestampNs = timestampNs
            PLog.i(
                TAG,
                "EIS+ current request confirmed: generation=$previewSessionGeneration, " +
                    "firstTimestamp=$timestampNs, frame=${result.frameNumber}, " +
                    "videoRequested=${request.get(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE)}, " +
                    "opticalRequested=${request.get(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE)}",
            )
        }
        if (timestampNs < stabilizationInputFirstTimestampNs) return
        realtimeStabilizationCoordinator.submitCaptureResult(
            result = result,
            request = request,
            cameraId = cameraId,
            physicalResult = physicalResult,
            externalLens = externalLens,
            captureRequestGeneration = previewSessionGeneration,
        )
    }

    private fun submitCurrentStabilizationImage(image: StabilizationImageReader.AcquiredImage) {
        val firstTimestampNs = stabilizationInputFirstTimestampNs
        if (!shouldUseAlgorithmicStabilization() || image.owner !== activeStabilizationInput ||
            firstTimestampNs == 0L || image.timestampNs < firstTimestampNs
        ) {
            // The photo reader is shared across sessions and can still contain old OIS frames.
            image.close()
            return
        }
        logStabilizationInputStats(image)
        realtimeStabilizationCoordinator.submitStabilizationImage(image)
    }

    private fun clearStabilizationInput() {
        val input = activeStabilizationInput
        activeStabilizationInput = null
        stabilizationInputFirstTimestampNs = 0L
        input?.let(realtimeStabilizationCoordinator::discardStabilizationImages)
    }

    private fun logStabilizationInputStats(image: StabilizationImageReader.AcquiredImage) {
        val timestampNs = image.timestampNs
        if (timestampNs <= 0L) return
        stabilizationInputFrameCount += 1L
        if (stabilizationInputStatsFirstTimestampNs == 0L) {
            stabilizationInputStatsFirstTimestampNs = timestampNs
            stabilizationInputStatsFrames = 1
            return
        }

        stabilizationInputStatsFrames += 1
        val elapsedNs = timestampNs - stabilizationInputStatsFirstTimestampNs
        if (elapsedNs < 1_000_000_000L) return
        val actualFps = if (stabilizationInputStatsFrames > 1 && elapsedNs > 0L) {
            (stabilizationInputStatsFrames - 1) * 1_000_000_000f / elapsedNs.toFloat()
        } else {
            0f
        }
        PLog.i(
            TAG,
            "EIS+ YUV input stats: requested=${_state.value.videoConfig.fps.fps}, " +
                "actual=${"%.1f".format(actualFps)}, " +
                "frames=$stabilizationInputStatsFrames, size=${image.width}x${image.height}"
        )
        stabilizationInputStatsFirstTimestampNs = timestampNs
        stabilizationInputStatsFrames = 1
    }

    private fun scheduleEnhancedStabilizationInputWatchdog(
        sessionGeneration: Long,
        baselineFrameCount: Long = stabilizationInputFrameCount,
    ) {
        val handler = cameraHandler ?: return
        handler.postDelayed({
            if (sessionGeneration != previewSessionGeneration ||
                !shouldUseAlgorithmicStabilization()
            ) {
                return@postDelayed
            }
            if (stabilizationInputFrameCount == baselineFrameCount) {
                disableAlgorithmicStabilizationForMissingInput(sessionGeneration)
                return@postDelayed
            }
            scheduleEnhancedStabilizationInputWatchdog(
                sessionGeneration = sessionGeneration,
                baselineFrameCount = stabilizationInputFrameCount,
            )
        }, EIS_PLUS_INPUT_WATCHDOG_MS)
    }

    private fun disableAlgorithmicStabilizationForMissingInput(sessionGeneration: Long) {
        if (sessionGeneration != previewSessionGeneration ||
            !shouldUseAlgorithmicStabilization()
        ) {
            return
        }
        handleEnhancedStabilizationUnavailable(
            reason = "YUV input produced no frames for ${EIS_PLUS_INPUT_WATCHDOG_MS}ms"
        )
    }

    private fun handleEnhancedStabilizationUnavailable(reason: String) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { handleEnhancedStabilizationUnavailable(reason) }
            return
        }

        val state = _state.value
        currentStabilizationCameraId()
            .takeIf { it.isNotEmpty() }
            ?.let(enhancedStabilizationUnavailableCameraIds::add)
        when {
            state.captureMode == CaptureMode.VIDEO &&
                state.videoConfig.stabilizationMode == VideoStabilizationMode.ENHANCED -> {
                val fallbackMode = resolvePreviousVideoStabilizationMode(
                    state.videoCapabilities.availableStabilizationModes
                )
                PLog.e(
                    TAG,
                    "Disabling EIS+: $reason at " +
                        "${state.videoConfig.resolution.displayName}@" +
                        "${state.videoConfig.fps.fps}; fallback=$fallbackMode"
                )
                previousVideoStabilizationMode = fallbackMode
                _state.update { s -> s.copy(
                    videoConfig = state.videoConfig.copy(stabilizationMode = fallbackMode)
                ) }
                refreshVideoCapabilities()
                previousVideoStabilizationMode =
                    _state.value.videoConfig.stabilizationMode
                notifyEnhancedStabilizationUnavailable(
                    EnhancedStabilizationFallback.Video(
                        _state.value.videoConfig.stabilizationMode
                    )
                )
                if (_state.value.videoRecordingState.isRecording) {
                    videoRecorder.forceStop()
                } else if (cameraDevice != null && previewSurface != null) {
                    createPreviewSession(openGeneration = cameraOpenGeneration)
                }
            }

            state.captureMode == CaptureMode.PHOTO &&
                state.photoPreviewStabilizationEnabled -> {
                PLog.e(TAG, "Disabling photo preview stabilization: $reason")
                _state.update { s -> s.copy(photoPreviewStabilizationEnabled = false) }
                refreshVideoCapabilities()
                notifyEnhancedStabilizationUnavailable(
                    EnhancedStabilizationFallback.PhotoPreview
                )
                if (cameraDevice != null && previewSurface != null) {
                    createPreviewSession(openGeneration = cameraOpenGeneration)
                }
            }

            else -> PLog.w(TAG, "Ignoring stale stabilization unavailable callback: $reason")
        }
    }

    private fun notifyEnhancedStabilizationUnavailable(
        fallback: EnhancedStabilizationFallback
    ) {
        try {
            onEnhancedStabilizationUnavailable?.invoke(fallback)
        } catch (error: RuntimeException) {
            PLog.w(TAG, "Stabilization unavailable callback failed: ${error.message}")
        }
    }

    private fun retryPreviewSessionWithoutVendorSessionParameters(
        reason: String,
        openGeneration: Long
    ): Boolean {
        if (openGeneration != cameraOpenGeneration) return false
        PLog.w(TAG, "Retrying preview session without vendor session parameters: $reason")
        createPreviewSession(
            forceWithoutVendorSessionParameters = true,
            openGeneration = openGeneration
        )
        return true
    }

    private fun retryPhotoSessionWithoutHighResolutionCapture(
        reason: String,
        openGeneration: Long
    ): Boolean {
        val profile = activeHighResolutionCaptureProfile ?: return false
        val surfaceTexture = previewSurfaceTexture ?: return false
        val handler = cameraHandler ?: return false
        if (!failedHighResolutionCaptureProfiles.add(profile)) return false
        activeHighResolutionCaptureProfile = null
        PLog.w(TAG, "Retrying photo session without high-resolution capture size: profile=$profile, reason=$reason")
        // The standard-size capture needs a new ImageReader.
        return handler.post {
            if (openGeneration == cameraOpenGeneration) {
                openCamera(surfaceTexture)
            }
        }
    }

    private fun retryUltraHighResolution(
        attempt: UltraHighResolutionAttempt,
        reason: String,
        openGeneration: Long,
        notifyCaptureFailure: Boolean = false,
        useYuvWhenExhausted: Boolean = false,
    ): Boolean {
        val current = _state.value
        if (openGeneration != cameraOpenGeneration || ultraHighResolutionAttempt !== attempt ||
            current.currentCameraId != attempt.cameraId || current.captureMode != CaptureMode.PHOTO
        ) return false
        val texture = previewSurfaceTexture ?: return false
        val handler = cameraHandler ?: return false
        val failed = failedUltraHighResolutionVariants.getOrPut(attempt.cameraId) { mutableSetOf() }
        if (attempt.variant in failed) return true
        if (!current.ultraHighResolutionEnabled) return false
        failed.add(attempt.variant)
        val exhausted = attempt.profile.variants.all { it in failed }
        PLog.w(TAG, "Ultra HD variant failed: camera=${attempt.cameraId}, ${attempt.variant}, reason=$reason, exhausted=$exhausted")
        _state.update {
            if (it.currentCameraId != attempt.cameraId || it.captureMode != CaptureMode.PHOTO ||
                !it.ultraHighResolutionEnabled
            ) it else it.copy(
                ultraHighResolutionSupported = !exhausted,
                ultraHighResolutionEnabled = !exhausted,
                isPreviewActive = false,
                previewFirstFrameTimestampNs = null,
            )
        }
        return handler.post {
            val state = _state.value
            if (openGeneration == cameraOpenGeneration && state.currentCameraId == attempt.cameraId &&
                state.captureMode == CaptureMode.PHOTO
            ) {
                if (exhausted || notifyCaptureFailure) onUltraHighResolutionFailure?.invoke(exhausted)
                if (exhausted && useYuvWhenExhausted) {
                    reopenWithoutRawPreview(texture)
                } else {
                    openCamera(texture)
                }
            }
        }
    }

    private fun retryPreviewSessionWithoutPhysicalOutput(
        reason: String,
        openGeneration: Long
    ): Boolean {
        val failedPhysicalCameraId = activeOutputPhysicalCameraId ?: return false
        rememberPhysicalOutputProfileFailure(failedPhysicalCameraId, reason = reason)
        if (isRawCaptureReader(imageReader)) {
            val remainingRawOutput = getCameraCharacteristicsOrNull(failedPhysicalCameraId, "RAW output retry")
                ?.let { resolveRawCaptureOutput(it, failedPhysicalCameraId) }
            val surfaceTexture = previewSurfaceTexture
            val handler = cameraHandler
            if (remainingRawOutput != null && surfaceTexture != null && handler != null) {
                PLog.w(
                    TAG,
                    "Retrying physical RAW output: physicalCameraId=$failedPhysicalCameraId, " +
                            "format=${imageFormatToString(remainingRawOutput.format)}, reason=$reason"
                )
                // The other format needs its own ImageReader and advertised dimensions.
                return handler.post {
                    if (openGeneration == cameraOpenGeneration) {
                        openCamera(surfaceTexture)
                    }
                }
            }
        }
        PLog.w(
            TAG,
            "Retrying preview session without physical output binding: " +
                    "physicalCameraId=$failedPhysicalCameraId, " +
                    "format=${imageFormatToString(imageReader?.imageFormat ?: NO_IMAGE_READER_FORMAT)}, " +
                    "reason=$reason"
        )
        activeOutputPhysicalCameraId = null
        switchWhiteBalanceOutput(getActiveOpenCameraId())
        createPreviewSession(openGeneration = openGeneration)
        return true
    }

    private fun retryPhotoSessionAfterRawFailure(
        reason: String,
        openGeneration: Long,
    ): Boolean {
        val reader = imageReader?.takeIf(::isRawCaptureReader) ?: return false
        val currentFormat = reader.imageFormat
        val physicalId = activeOutputPhysicalCameraId
        val cameraId = (physicalId ?: activeOpenCameraId).takeIf(String::isNotEmpty) ?: return false
        val surfaceTexture = previewSurfaceTexture ?: return false
        val handler = cameraHandler ?: return false
        if (physicalId != null) {
            rememberPhysicalOutputProfileFailure(physicalId, currentFormat, reason)
        } else if (!failedLogicalRawOutputProfiles.add(cameraId to currentFormat)) {
            return false
        }
        PLog.w(TAG, "Trying another RAW output: camera=$cameraId, format=${imageFormatToString(currentFormat)}, reason=$reason")
        return handler.post {
            if (openGeneration == cameraOpenGeneration) openCamera(surfaceTexture)
        }
    }

    /** A null [surface] makes the deferred preview output that [finalizeDeferredPreview] completes. */
    private fun createOutputConfiguration(surface: Surface?): OutputConfiguration {
        val config = surface?.let(::OutputConfiguration)
            ?: OutputConfiguration(previewBufferSize, SurfaceTexture::class.java)
        return config.apply {
            activeOutputPhysicalCameraId?.let { physicalCameraId ->
                setPhysicalCameraId(physicalCameraId)
                PLog.i(
                    TAG,
                    "OutputConfiguration bound to physicalCameraId=$physicalCameraId " +
                            "(openCameraId=$activeOpenCameraId)"
                )
            }
        }
    }

    private fun applyInitialSessionParameters(
        sessionConfig: SessionConfiguration,
        device: CameraDevice,
        templateType: Int,
        includeVendorSessionParameters: Boolean
    ): InitialSessionParametersResult {
        val state = _state.value
        val sessionKeys = try {
            getActiveOpenCameraCharacteristics()?.availableSessionKeys
        } catch (e: Exception) {
            PLog.w(TAG, "Failed to query available session keys", e)
            null
        }

        val shouldApplyQualitySessionParameters =
            sessionKeys?.contains(CaptureRequest.NOISE_REDUCTION_MODE) == true
        val shouldApplyStandardSessionParameters = shouldApplyQualitySessionParameters ||
            sessionKeys?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE) == true ||
                sessionKeys?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE) == true
        val vendorSessionValues = if (includeVendorSessionParameters) {
            forcedVendorSessionParameterValues(state)
        } else {
            emptyMap()
        }
        val customVendorSessionKeys = if (includeVendorSessionParameters) {
            customVendorSessionParameterKeys(state)
        } else {
            emptyList()
        }

        if (
            !shouldApplyStandardSessionParameters &&
            vendorSessionValues.isEmpty() &&
            customVendorSessionKeys.isEmpty()
        ) {
            return InitialSessionParametersResult(applied = false, usedVendorParameters = false)
        }

        try {
            val builder = device.createCaptureRequest(templateType)
            if (shouldApplyStandardSessionParameters) {
                applyStabilizationSettings(builder, state)
            }
            if (shouldApplyQualitySessionParameters && state.captureMode == CaptureMode.VIDEO) {
                applyEdgeSettings(builder, state)
            }
            if (vendorSessionValues.isNotEmpty()) {
                applyVendorCaptureSettings(
                    builder = builder,
                    lensId = state.currentCameraId,
                    values = vendorSessionValues,
                    target = "session"
                )
            }
            applyCustomVendorKeys(
                builder = builder,
                lensId = state.currentCameraId,
                keys = customVendorSessionKeys,
                target = "session"
            )
            if (shouldApplyQualitySessionParameters) {
                applyNoiseReductionSettings(builder, state, isCapture = false)
            }
            sessionConfig.setSessionParameters(builder.build())
            PLog.d(
                TAG,
                "Initial session parameters applied: standard=$shouldApplyStandardSessionParameters, " +
                        "vendorKeys=${vendorSessionValues.keys.map { it.requestKeyName }}, " +
                        "customVendorKeys=${customVendorSessionKeys.map { it.keyName }}"
            )
            return InitialSessionParametersResult(
                applied = true,
                usedVendorParameters =
                    vendorSessionValues.isNotEmpty() || customVendorSessionKeys.isNotEmpty()
            )
        } catch (e: Exception) {
            PLog.w(TAG, "Failed to set initial session parameters", e)
            return InitialSessionParametersResult(applied = false, usedVendorParameters = false)
        }
    }

    private fun getTargetZoomRatioByMain(
        state: CameraState,
        camera: CameraInfo?
    ): Float {
        return camera?.let { it.intrinsicZoomRatio * state.zoomRatio } ?: state.zoomRatio
    }

    private fun resolveRequestedPhysicalCameraId(
        state: CameraState = _state.value,
        camera: CameraInfo? = state.getCurrentCameraInfo()
    ): String? {
        return camera
            ?.getBoundPhysicalCameraId(getTargetZoomRatioByMain(state, camera))
    }

    private fun resolveOutputPhysicalCameraId(
        state: CameraState = _state.value,
        camera: CameraInfo? = state.getCurrentCameraInfo()
    ): String? {
        if (state.videoConfig.shouldLockLens(
                captureMode = state.captureMode,
                isRecording = state.videoRecordingState.isRecording
            )
        ) {
            return activeOutputPhysicalCameraId
        }
        return resolveRequestedPhysicalCameraId(state, camera)
            ?.takeUnless { isPhysicalOutputProfileFailed(it) }
    }

    private fun physicalOutputFailureKey(
        physicalCameraId: String,
        readerFormat: Int = imageReader?.imageFormat ?: NO_IMAGE_READER_FORMAT
    ): PhysicalOutputFailureKey? {
        val openCameraId = activeOpenCameraId.takeIf { it.isNotEmpty() } ?: return null
        return PhysicalOutputFailureKey(
            openCameraId = openCameraId,
            physicalCameraId = physicalCameraId,
            captureMode = _state.value.captureMode,
            readerFormat = readerFormat
        )
    }

    private fun isPhysicalOutputProfileFailed(
        physicalCameraId: String,
        readerFormat: Int = imageReader?.imageFormat ?: NO_IMAGE_READER_FORMAT
    ): Boolean {
        return physicalOutputFailureKey(physicalCameraId, readerFormat)?.let { key ->
            failedPhysicalOutputProfiles.contains(key)
        } ?: false
    }

    private fun rememberPhysicalOutputProfileFailure(
        physicalCameraId: String,
        readerFormat: Int = imageReader?.imageFormat ?: NO_IMAGE_READER_FORMAT,
        reason: String
    ) {
        val key = physicalOutputFailureKey(physicalCameraId, readerFormat) ?: return
        if (failedPhysicalOutputProfiles.add(key)) {
            PLog.w(
                TAG,
                "Physical output profile disabled: open=${key.openCameraId}, " +
                        "physical=${key.physicalCameraId}, mode=${key.captureMode}, " +
                        "format=${imageFormatToString(key.readerFormat)}, reason=$reason"
            )
            updateCurrentOutputSupportAfterPhysicalFailure(key)
        }
    }

    private fun updateCurrentOutputSupportAfterPhysicalFailure(key: PhysicalOutputFailureKey) {
        val selectedPhysicalCameraId = resolveRequestedPhysicalCameraId()
        if (selectedPhysicalCameraId != key.physicalCameraId) return

        when (key.readerFormat) {
            ImageFormat.RAW_SENSOR, ImageFormat.RAW10, ImageFormat.RAW12 -> {
                isRawSupported = getCameraCharacteristicsOrNull(key.physicalCameraId, "RAW output support")
                    ?.let { resolveRawCaptureOutput(it, key.physicalCameraId) } != null
                _state.update { s -> s.copy(isRawSupported = isRawSupported) }
            }

            ImageFormat.YCBCR_P010 -> {
                isP010Supported = false
                _state.update { s -> s.copy(isP010Supported = false) }
            }
        }
    }

    private fun isOutputFormatAdvertised(
        characteristics: CameraCharacteristics,
        format: Int
    ): Boolean {
        val outputFormats = characteristics
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.outputFormats
            ?: return false
        return outputFormats.contains(format)
    }

    private fun resolveRawCaptureOutput(
        characteristics: CameraCharacteristics,
        physicalCameraId: String?,
    ): CameraUtils.RawCaptureOutput? = CameraUtils.getRawCaptureOutput(characteristics, requestedRawCaptureFormat) { format ->
        if (physicalCameraId != null) {
            !isPhysicalOutputProfileFailed(physicalCameraId, format)
        } else {
            (activeOpenCameraId to format) !in failedLogicalRawOutputProfiles
        }
    }

    /** Runs once both the deferred photo session and the preview surface are ready. */
    private fun finalizeDeferredPreview() {
        val pending = deferredPreview ?: return
        val session = pending.session ?: return
        val surface = previewSurface ?: return
        deferredPreview = null
        try {
            pending.output.addSurface(surface)
            session.finalizeOutputConfigurations(listOf(pending.output))
            previewRequestBuilder = pending.buildRequest(surface)
        } catch (e: Exception) {
            PLog.w(TAG, "Deferred preview output could not be finalized", e)
            safeCloseCaptureSession(session, "deferred preview finalize failure")
            fallBackFromDeferredPreview("finalize failed: ${e.message}", pending.openGeneration)
            return
        }
        onSessionConfigured(
            session, pending.openGeneration, pending.sessionGeneration,
            yuvEnginePreviewLensId = pending.yuvEnginePreviewLensId,
        )
    }

    // Deferred outputs are tried once per process; afterwards the session is created the regular
    // way with the real surface, which has its own retries.
    private fun fallBackFromDeferredPreview(reason: String, openGeneration: Long) {
        PLog.w(TAG, "Deferred preview output unavailable ($reason); waiting for the preview surface")
        deferredPreviewUnsupported = true
        deferredPreview = null
        if (previewSurface != null) createPreviewSession(openGeneration = openGeneration)
    }

    private fun onSessionConfigured(
        session: CameraCaptureSession,
        openGeneration: Long,
        sessionGeneration: Long,
        stabilizationInput: StabilizationImageReader? = null,
        yuvEnginePreviewLensId: String? = null,
    ) {
        if (openGeneration != cameraOpenGeneration || sessionGeneration != previewSessionGeneration) {
            PLog.w(TAG, "Ignoring stale configured session")
            safeCloseCaptureSession(session, "stale configured session")
            return
        }
        captureSession = session
        if (reconfigureRawPreviewStreamIfNeeded()) return
        activeStabilizationInput = stabilizationInput
        stabilizationInputFirstTimestampNs = 0L
        syncZslStream("session configured")
        _state.update { it.copy(previewFirstFrameTimestampNs = null) }

        try {
            // 根据测光模式设置默认 AE 区域
            applyMeteringRegions()

            // 开始预览
            // 关键修复: 不再动态添加 surface，因为已经在创建 builder 时添加了
            previewRequestBuilder?.let { builder ->
                applyPhysicalApertureSettings(builder, _state.value)
                startPreviewRepeatingRequest(session, builder)
                _yuvEnginePreviewSession.value = yuvEnginePreviewLensId
                    ?.takeUnless { previewRawChannel.isActive }
                    ?.let(::YuvEnginePreviewSession)
            }
            if (rawPreviewReader != null) watchRawPreview(session, sessionGeneration)
            onPreviewStreamActive?.invoke(true)
            if (shouldUseAlgorithmicStabilization()) {
                scheduleEnhancedStabilizationInputWatchdog(sessionGeneration)
            }
            if (_state.value.captureMode == CaptureMode.VIDEO &&
                _state.value.videoRecordingState.shouldAttachCameraInput()
            ) {
                if (videoRecorder.onCameraInputStarted()) {
                    startVideoRecordingTicker()
                }
            }

            _state.update { s -> s.copy(isPreviewActive = true) }
            PLog.d(TAG, "Preview started")
            settleFrontAutoExposure(sessionGeneration)

        } catch (e: CameraAccessException) {
            if (recoverRawPreview("start RAW repeating: ${e.message}")) return
            PLog.e(TAG, "Failed to start preview")
            handlePreviewSessionFailure("start preview camera access", openGeneration, e)
        } catch (e: IllegalStateException) {
            if (recoverRawPreview("start RAW repeating: ${e.message}")) return
            PLog.e(TAG, "Failed to start preview - illegal state")
            handlePreviewSessionFailure("start preview illegal state", openGeneration, e)
        } catch (e: IllegalArgumentException) {
            if (recoverRawPreview("start RAW repeating: ${e.message}")) return
            PLog.e(TAG, "Failed to start preview - unconfigured surface")
            handlePreviewSessionFailure("start preview unconfigured surface", openGeneration, e)
        }
    }

    /**
     * lilac front camera at full size: the viewfinder's brightness swings for as long as the camera is open,
     * with the same request on every frame, until one focus trigger is sent (a tap or a half-press does this).
     * An exposure lock alone did not stop it. Send that trigger once after the preview starts.
     */
    private fun settleFrontAutoExposure(sessionGeneration: Long) {
        val handler = cameraHandler ?: return
        if (!DeviceQuirks.isLilac || !isFrontCameraOpen() || _state.value.captureMode != CaptureMode.PHOTO) return
        handler.postDelayed({
            if (sessionGeneration != previewSessionGeneration || shutterKeyHold) return@postDelayed
            val builder = previewRequestBuilder ?: return@postDelayed
            val previousAfMode = builder.get(CaptureRequest.CONTROL_AF_MODE) ?: return@postDelayed
            if (!submitOneShotAfTrigger(CaptureRequest.CONTROL_AF_MODE_AUTO, "settle front exposure")) return@postDelayed
            handler.postDelayed({
                if (sessionGeneration != previewSessionGeneration || _state.value.focusPoint != null) return@postDelayed
                builder.set(CaptureRequest.CONTROL_AF_MODE, previousAfMode)
                updatePreview()
            }, 1100)
        }, 200)
    }

    private fun shouldDisplayRawPreview(): Boolean = rawPreviewReader != null &&
        (ultraHighResolutionAttempt != null || sessionRawPreviewStream == RawPreviewStream.RAW)

    private fun startPreviewRepeatingRequest(
        session: CameraCaptureSession,
        builder: CaptureRequest.Builder,
    ) {
        submitRegularPreviewRequest(session, builder)
        val rawActive = rawPreviewReader != null
        if (rawActive) previewRawChannel.startMonitoring(previewSessionGeneration)
        previewRawChannel.isActive = rawActive
    }

    private fun submitRegularPreviewRequest(session: CameraCaptureSession, builder: CaptureRequest.Builder) {
        clearUnavailableMeteringPoint()
        refreshUnavailableEyeMetering()
        val request = buildRawMeteredRequest(builder)
        session.setRepeatingRequest(request, previewCallback, cameraHandler)
        if (rawPreviewReader != null) {
            rawZslRepeatingRequest = request
            rawZslCameraId = null
            pendingRawPreviewFailures.clear()
            clearRawZslFrames()
        }
    }

    private fun buildRawMeteredRequest(
        builder: CaptureRequest.Builder,
        operation: Any? = null,
        metering: RawMeteringRequest? = currentRawMeteringRequest(),
    ): CaptureRequest {
        // Setting the tag replaces the builder's own, so a builder that feeds the frame ring keeps its stream tag.
        val tag = operation ?: ZslStreamTag.takeIf { builder === zslFeedingBuilder }
        builder.setTag(metering?.let { RawMeteredRequestTag(it, tag) } ?: tag)
        return builder.build()
    }

    private fun currentRawMeteringRequest(): RawMeteringRequest? {
        val metering = previewRawMeteringRequest ?: return null
        val eyeMapping = currentEyeMeteringRequest()?.mapping ?: return metering
        val active = eyeMapping.activeArray
        val eyeCenter = (eyeMapping.centerX - active.left).toFloat() / active.width to
            (eyeMapping.centerY - active.top).toFloat() / active.height
        return metering.copy(eyeFocusActive = true, eyeCenter = eyeCenter)
    }

    private fun currentEyeMeteringRequest(): PreviewEyeMeteringRequest? {
        val request = previewEyeMeteringRequest ?: return null
        if (!isEyeTargetRecentlySeen() && !isCaptureFocusFrozen) return null
        return request.takeIf {
            request.builder === previewRequestBuilder &&
                request.scalerCrop == request.builder.get(CaptureRequest.SCALER_CROP_REGION) &&
                request.zoomRatio == request.builder.get(CaptureRequest.CONTROL_ZOOM_RATIO)
        }
    }

    private fun refreshUnavailableEyeMetering() {
        if (previewRawMeteringRequest?.target == RawMeteringTarget.EYE && currentEyeMeteringRequest() == null) {
            applyMeteringRegions()
        }
    }

    private fun isRawPreviewInterruptedByCapture(): Boolean =
        _state.value.isCapturing || photoCaptures.isNotEmpty() || previewModifiedForCapture

    private fun watchRawPreview(session: CameraCaptureSession, generation: Long) {
        val handler = cameraHandler ?: return
        var checkSinceMs = SystemClock.uptimeMillis()
        var firstInputAtMs = -1L
        val watchdog = object : Runnable {
            override fun run() {
                if (session !== captureSession || generation != previewSessionGeneration ||
                    rawPreviewReader == null || rawPreviewLensId != _state.value.currentCameraId
                ) return

                val now = SystemClock.uptimeMillis()
                if (isRawPreviewInterruptedByCapture()) {
                    checkSinceMs = now
                    firstInputAtMs = -1L
                } else if (pendingRawPreviewFallback == null) {
                    val inputAtMs = lastPublishedRawPreviewAtMs
                    val progress = previewRawChannel.renderProgress
                    if (progress == null && inputAtMs >= 0) {
                        // A hidden RAW ZSL stream has passed the startup check. It has no viewfinder output to monitor.
                        rawPreviewWatchdog = null
                        return
                    }
                    val renderedAtMs = progress?.lastRenderedAtMs ?: -1L
                    val reconfiguredAtMs = progress?.reconfiguredAtMs ?: -1L
                    val renderFailure = progress?.failure
                    if (inputAtMs >= 0 && firstInputAtMs < 0) firstInputAtMs = maxOf(inputAtMs, checkSinceMs)
                    // A new adaptive mode or an EGL context rebuild may compile its programs on the next draw.
                    val renderWarmingUp = renderedAtMs < 0 || reconfiguredAtMs >= 0
                    val renderTimeoutMs =
                        if (renderWarmingUp) RAW_PREVIEW_FIRST_RENDER_TIMEOUT_MS else RAW_PREVIEW_STALL_TIMEOUT_MS
                    val renderWaitSinceMs = maxOf(maxOf(renderedAtMs, reconfiguredAtMs, firstInputAtMs), checkSinceMs)
                    val reason = when {
                        renderFailure != null -> "render failed: $renderFailure"
                        inputAtMs < 0 && now - checkSinceMs >= RAW_PREVIEW_FIRST_IMAGE_TIMEOUT_MS ->
                            "no matching RAW buffer"
                        progress == null -> null
                        renderedAtMs >= 0 && now - maxOf(inputAtMs, checkSinceMs) >= RAW_PREVIEW_STALL_TIMEOUT_MS ->
                            "RAW buffer delivery stalled"
                        firstInputAtMs >= 0 && now - renderWaitSinceMs >= renderTimeoutMs ->
                            if (renderWarmingUp) "no rendered RAW frame after renderer startup" else "RAW rendering stalled"
                        else -> null
                    }
                    if (reason != null) fallbackFromRawPreview(reason)
                }
                if (rawPreviewWatchdog === this) handler.postDelayed(this, RAW_PREVIEW_WATCHDOG_INTERVAL_MS)
            }
        }
        rawPreviewWatchdog = watchdog
        handler.postDelayed(watchdog, RAW_PREVIEW_WATCHDOG_INTERVAL_MS)
    }

    private fun fallbackFromRawPreview(reason: String, shouldFallback: () -> Boolean = { true }) {
        val handler = cameraHandler ?: return
        val session = captureSession ?: return
        if (rawPreviewReader == null || pendingRawPreviewFallback != null) return
        val generation = previewSessionGeneration
        val attempt = object : Runnable {
            override fun run() {
                if (session !== captureSession || generation != previewSessionGeneration ||
                    rawPreviewLensId != _state.value.currentCameraId || !shouldFallback()
                ) {
                    pendingRawPreviewFallback = null
                    return
                }
                if (isRawPreviewInterruptedByCapture()) {
                    handler.postDelayed(this, RAW_PREVIEW_FALLBACK_RETRY_MS)
                    return
                }
                pendingRawPreviewFallback = null
                recoverRawPreview(reason)
            }
        }
        pendingRawPreviewFallback = attempt
        attempt.run()
    }

    private fun recoverRawPreview(reason: String): Boolean {
        val attempt = ultraHighResolutionAttempt
        return if (attempt != null) {
            retryUltraHighResolution(attempt, reason, cameraOpenGeneration, useYuvWhenExhausted = true)
        } else {
            restartWithYuvPreview(reason)
        }
    }

    private fun restartWithYuvPreview(reason: String): Boolean {
        val reader = rawPreviewReader ?: return false
        val texture = previewSurfaceTexture ?: return false
        val state = _state.value
        if (!state.isProfessionalMode || state.captureMode != CaptureMode.PHOTO ||
            rawPreviewLensId != state.currentCameraId || ultraHighResolutionAttempt != null ||
            isRawPreviewInterruptedByCapture()
        ) return false
        PLog.w(TAG, "RAW preview unavailable ($reason); reopening in YUV: lens=${state.currentCameraId}, " +
            "format=${imageFormatToString(reader.imageFormat)}, session=$previewSessionGeneration")
        reopenWithoutRawPreview(texture)
        return true
    }

    private fun reopenWithoutRawPreview(texture: SurfaceTexture) {
        val wasRaw = requestedRawPreviewStream == RawPreviewStream.RAW
        requestedRawPreviewStream = RawPreviewStream.YUV
        // A session-only replacement can reuse a stalled HAL stream. Reopen the device
        // with no RAW target in the repeating request and keep the still output configured.
        openCamera(texture, preserveVideoRecording = false)
        if (wasRaw) onRawPreviewFallback?.invoke()
    }

    private fun imageFormatToString(format: Int): String {
        return when (format) {
            NO_IMAGE_READER_FORMAT -> "NO_IMAGE_READER"
            ImageFormat.RAW_SENSOR -> "RAW_SENSOR"
            ImageFormat.RAW10 -> "RAW10"
            ImageFormat.RAW12 -> "RAW12"
            ImageFormat.PRIVATE -> "PRIVATE"
            ImageFormat.YCBCR_P010 -> "YCBCR_P010"
            ImageFormat.YUV_420_888 -> "YUV_420_888"
            ImageFormat.JPEG -> "JPEG"
            else -> format.toString()
        }
    }

    private fun isRawCaptureReader(reader: ImageReader?): Boolean {
        return when (reader?.imageFormat) {
            ImageFormat.RAW_SENSOR, ImageFormat.RAW10, ImageFormat.RAW12 -> true
            else -> false
        }
    }

    /**
     * The RAW format is fixed when the ImageReader is created. Reopen with the resolved
     * output after any capture in progress has finished.
     *
     * This check also runs from CameraDevice.onOpened so a preference restored while the
     * initial camera open is in flight is applied before the first preview session starts.
     */
    private fun restartCameraForRawCaptureOutputMismatch(reason: String): Boolean {
        val currentState = _state.value
        if (currentState.captureMode != CaptureMode.PHOTO || cameraDevice == null) return false

        val currentReader = imageReader ?: return false
        val currentFormat = currentReader.takeIf(::isRawCaptureReader)?.imageFormat
        val expectedFormat = ultraHighResolutionAttempt?.profile?.rawFormat ?: if (requestedRawCaptureEnabled && isRawSupported) {
            val physicalId = activeOutputPhysicalCameraId
            val characteristics = if (physicalId == null) getActiveOpenCameraCharacteristics()
                else getCameraCharacteristicsOrNull(physicalId, "RAW capture output update")
            if (characteristics == null) return false
            resolveRawCaptureOutput(characteristics, physicalId)?.format
        } else null
        if (expectedFormat == currentFormat) return false

        val surfaceTexture = previewSurfaceTexture ?: return false
        if (currentState.isCapturing || photoCaptures.isNotEmpty()) {
            cameraHandler?.let { handler ->
                handler.removeCallbacks(applyRawCaptureOutput)
                handler.postDelayed(applyRawCaptureOutput, RAW_CAPTURE_OUTPUT_RETRY_MS)
            }
            return false
        }

        PLog.i(
            TAG,
            "Restarting camera for RAW capture output update: " +
                    "reason=$reason, current=${imageFormatToString(currentReader.imageFormat)}, " +
                    "requested=$requestedRawCaptureFormat, expectedRaw=${expectedFormat?.let(::imageFormatToString)}"
        )
        openCamera(surfaceTexture)
        return true
    }

// ==================== 统一参数配置 ====================

    private fun resolveFaceDetectMode(availableModes: IntArray, maximumFaceCount: Int): Int {
        if (maximumFaceCount <= 0) {
            return CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
        }
        return when {
            availableModes.contains(CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL) ->
                CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL

            availableModes.contains(CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE) ->
                CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE

            else -> CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
        }
    }

    private fun faceDetectModeName(mode: Int): String {
        return when (mode) {
            CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL -> "FULL"
            CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE -> "SIMPLE"
            else -> "OFF"
        }
    }

    /**
     * 将当前状态中的相机参数应用到 CaptureRequest.Builder
     *
     * 统一应用共享参数，并显式处理预览与拍摄阶段的必要差异
     *
     * @param builder 需要配置的 Builder
     * @param isCapture 是否为拍摄请求（预览时某些参数有限制）
     * @param isRawCapture 是否为 RAW 拍摄请求（跳过 RAW 不需要的 ISP 后处理参数）
     * @param useStillFlashAeMode 是否强制进入静态拍摄的闪光 AE 流程；全自动曝光下的强制闪光预览在设备支持
     * ON_ALWAYS_FLASH 时也会使用同一 AE 模式，预闪和主闪由同一闪光 AE 流程控制
     * @param useStillFlashTrigger 是否允许当前请求本身触发 SINGLE 闪光；会话更新和预览请求必须关闭
     * @param currentState 本次请求使用的设置；单帧闪光从预闪到主闪使用快门按下时的快照
     */
    private fun applyBaseCameraSettings(
        builder: CaptureRequest.Builder,
        isCapture: Boolean = false,
        isRawCapture: Boolean = false,
        disableZslForHdrCapture: Boolean = false,
        useStillFlashAeMode: Boolean = isCapture,
        useStillFlashTrigger: Boolean = isCapture,
        currentState: CameraState = _state.value,
    ) {
        // every RAW still request passes through here; the raw19 shim needs the JPEG beside the RAW (see rawCompanionJpegReader)
        // and on the lilac front camera in low light every YUV still request carries the small JPEG (see frontStillJpegReader)
        if (isCapture && (isRawCapture || frontStillJpegActive)) rawCompanionJpegReader?.surface?.let { builder.addTarget(it) }

        // 1. 曝光设置
        applyExposureSettings(
            builder = builder,
            state = currentState,
            isCapture = isCapture,
            useStillFlashAeMode = useStillFlashAeMode
        )

        // 2. 白平衡设置
        applyWhiteBalanceSettings(builder, currentState, isCapture)

        // 3. 闪光灯设置（触发权限与 AE 模式分开控制）
        applyFlashSettings(builder, currentState, isCapture, useStillFlashTrigger)

        // 4. 变焦设置
        applyZoomSettings(builder, currentState, isCapture, isRawCapture)

        // 5. 对焦设置
        applyFocusSettings(builder, currentState)

        if (!isRawCapture) {
            // 6. 图像质量设置（锐化、降噪）
            applyEdgeSettings(builder, currentState)
            if (isCapture) {
                applyNoiseReductionSettings(builder, currentState, isCapture = true)
            }

        }

        // 8. 防抖设置
        applyStabilizationSettings(builder, currentState, isCapture)

        if (!isRawCapture) {
            // 9. 静态拍照后处理质量设置
            applyStillPostProcessingSettings(builder, currentState, isCapture)
        }

        // 10. 统计信息设置
        if (availableLensShadingMapModes.contains(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)) {
            builder.set(
                CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
                CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON
            )
        }
        if (faceDetectMode != CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF) {
            builder.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, faceDetectMode)
        }
        applySonySubjectKeys(builder)
        applySonyHintKeys(builder)

        if (disableZslForHdrCapture) {
            setZslDisabledIfSupported(builder)
        }
        val ultraProfile = ultraHighResolutionAttempt?.profile
        if (ultraProfile == null) {
            applyVendorCaptureSettings(builder, isCapture)
            applyCustomVendorCaptureRequestKeys(builder, isCapture)
        } else if (!isCapture) {
            ultraProfile.applyPreviewParameters(builder)
        }
        applyPhysicalApertureSettings(builder, currentState)
        if (!isCapture) {
            // Preview NR is a pipeline constraint, including custom request keys and RAW preview.
            applyNoiseReductionSettings(builder, currentState, isCapture = false)
        }
        if (isCapture) {
            PLog.i(
                TAG,
                "RAW_CROP_TRACE stage=CAMERA2_REQUEST isRaw=$isRawCapture " +
                    "selectedCamera=${currentState.currentCameraId} openCamera=${getActiveOpenCameraId()} " +
                    "physicalOutput=$activeOutputPhysicalCameraId stateZoom=${currentState.zoomRatio} " +
                    "requestZoom=${builder.get(CaptureRequest.CONTROL_ZOOM_RATIO)} " +
                    "requestScalerCrop=${builder.get(CaptureRequest.SCALER_CROP_REGION)} " +
                    "requestDistortion=${builder.get(CaptureRequest.DISTORTION_CORRECTION_MODE)}"
            )
        }
    }

    private fun refreshLensApertureCapabilities(cameraId: String, builder: CaptureRequest.Builder) {
        val characteristics = getCameraCharacteristicsOrNull(cameraId, "lens aperture")
        val logicalCharacteristics = getActiveOpenCameraCharacteristics()
            ?.takeIf { cameraId != activeOpenCameraId && cameraId in it.physicalCameraIds }
        val supportsStandardControl = supportsManualSensorExposure &&
            isCaptureRequestKeyAvailable(CaptureRequest.LENS_APERTURE.name)
        val capabilities = LensApertureControl.readCapabilities(
            activeOpenCameraId, characteristics, logicalCharacteristics, builder, supportsStandardControl,
        )
        val sameLens = apertureCameraId == cameraId
        lensAperture = capabilities
        apertureCameraId = cameraId
        val control = capabilities.control
        val apertures = control?.apertures.orEmpty()
        _state.update {
            if (it.currentCameraId != apertureSelectedCameraId) return@update it
            it.copy(
                physicalAperture = it.physicalAperture.takeIf { sameLens } ?: capabilities.fixedAperture,
                availableApertures = apertures,
                requestedPhysicalAperture = requestedAperturesByCamera[cameraId]?.takeIf { it in apertures },
            ).withAperturePriorityShutterLimit()
        }
        if (!sameLens) {
            PLog.d(TAG, "Aperture capabilities: camera=$cameraId, fixed=${capabilities.fixedAperture}, " +
                "available=$apertures, requiresManualExposure=${control?.requiresManualExposure}")
        }
    }

    private fun updatePhysicalApertureFromResult(result: TotalCaptureResult) {
        val outputPhysicalId = activeOutputPhysicalCameraId
        val logicalPhysicalId = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
        val physicalId = outputPhysicalId ?: logicalPhysicalId
        val cameraId = physicalId ?: apertureCameraId ?: activeOpenCameraId
        val builder = previewRequestBuilder ?: return
        val lensChanged = cameraId != apertureCameraId
        val previousControl = lensAperture.control?.takeIf {
            lensChanged && (!it.requiresManualExposure || !_state.value.isApertureAuto)
        }
        if (lensChanged) {
            refreshLensApertureCapabilities(cameraId, builder)
        }

        val logicalAperture = result.readPhysicalAperture(cameraId)
        val actualAperture = if (outputPhysicalId == null && logicalAperture != null) {
            logicalAperture
        } else {
            physicalId?.let { result.physicalCameraResults[it]?.readPhysicalAperture(it) }
                ?: logicalAperture.takeIf {
                    logicalPhysicalId == outputPhysicalId ||
                        (logicalPhysicalId == null && lensAperture.fixedAperture == null)
                }
        }
        val state = _state.value
        if (actualAperture != null && actualAperture != state.physicalAperture) {
            _state.update {
                if (it.currentCameraId == apertureSelectedCameraId) {
                    it.copy(physicalAperture = actualAperture)
                } else it
            }
        }

        val hasApertureRequest = !state.isApertureAuto || lensAperture.control?.requiresManualExposure == false
        if (lensChanged && (previousControl != null || hasApertureRequest)) {
            previousControl?.clearFrom(builder, defaultPreviewAperture)
            if (previousControl != null) applyCustomVendorCaptureRequestKeys(builder, isCapture = false)
            updatePreviewExposureAndFlash()
        }
    }

    private fun applyPhysicalApertureSettings(builder: CaptureRequest.Builder, state: CameraState) {
        if (state.currentCameraId != apertureSelectedCameraId) return
        val control = lensAperture.control ?: return
        val aperture = state.requestedPhysicalAperture?.takeIf { it in control.apertures }
        if (control.requiresManualExposure &&
            builder.get(CaptureRequest.CONTROL_AE_MODE) != CaptureRequest.CONTROL_AE_MODE_OFF
        ) return
        control.applyTo(builder, aperture)
    }

    private fun forcedVendorSessionParameterValues(state: CameraState): Map<VendorCaptureKey, Int> {
        val lensId = state.currentCameraId
        val settings = state.vendorCaptureSettingsByLens.settingsFor(lensId)
        if (!settings.isEnabled) return emptyMap()

        return settings.values.filterKeys { key ->
            FORCED_VENDOR_SESSION_PARAMETER_KEYS.contains(key)
        }
    }

    private fun customVendorSessionParameterKeys(state: CameraState): List<CustomVendorKey> {
        return customVendorKeysFor(state, CustomVendorKeyTarget.SESSION_PARAMETER)
    }

    private fun customVendorKeysFor(state: CameraState, target: CustomVendorKeyTarget): List<CustomVendorKey> {
        val keys = state.customVendorKeySettings.keysFor(cameraId = state.currentCameraId, target = target)
        return if (Xiaomi17UltraOpticalZoom.supports(state.getCurrentCameraInfo())) {
            keys.filterNot { Xiaomi17UltraOpticalZoom.ownsTag(it.keyName) }
        } else keys
    }

    private fun applyVendorCaptureSettings(builder: CaptureRequest.Builder, isCapture: Boolean) {
        val state = _state.value
        val lensId = state.currentCameraId
        val settings = state.vendorCaptureSettingsByLens.settingsFor(lensId)
        if (!settings.isEnabled) return

        applyVendorCaptureSettings(
            builder = builder,
            lensId = lensId,
            values = settings.values,
            target = if (isCapture) "capture" else "preview"
        )
    }

    private fun applyVendorCaptureSettings(
        builder: CaptureRequest.Builder,
        lensId: String,
        values: Map<VendorCaptureKey, Int>,
        target: String
    ) {
        values.forEach { (key, value) ->
            val normalizedValue = key.normalizeValue(value)
            try {
                when (key.valueType) {
                    VendorCaptureValueType.INT -> {
                        builder.set(
                            CaptureRequest.Key(key.requestKeyName, Int::class.java),
                            normalizedValue
                        )
                    }

                    VendorCaptureValueType.BYTE -> {
                        builder.set(
                            CaptureRequest.Key(key.requestKeyName, Byte::class.java),
                            normalizedValue.toByte()
                        )
                    }
                }
                PLog.d(TAG, "Applied vendor $target key for lens $lensId: ${key.requestKeyName}=$normalizedValue")
            } catch (e: Exception) {
                PLog.w(TAG, "Failed to apply vendor $target key for lens $lensId: ${key.requestKeyName}", e)
            }
        }
    }

    private fun applyCustomVendorCaptureRequestKeys(
        builder: CaptureRequest.Builder,
        isCapture: Boolean
    ) {
        val state = _state.value
        val lensId = state.currentCameraId
        val keys = customVendorKeysFor(state, CustomVendorKeyTarget.CAPTURE_REQUEST)
        applyCustomVendorKeys(
            builder = builder,
            lensId = lensId,
            keys = keys,
            target = if (isCapture) "capture" else "preview"
        )
    }

    private fun applyCustomVendorKeys(
        builder: CaptureRequest.Builder,
        lensId: String,
        keys: List<CustomVendorKey>,
        target: String
    ) {
        keys.forEach { key ->
            try {
                when (key.valueType) {
                    CustomVendorKeyValueType.INT32 -> {
                        builder.set(
                            CaptureRequest.Key(key.keyName, Int::class.java),
                            key.normalizedValue
                        )
                    }

                    CustomVendorKeyValueType.U8 -> {
                        // Camera2 exposes byte vendor tags as Java Byte. Values 128..255
                        // keep their unsigned bit pattern when converted to Byte.
                        builder.set(
                            CaptureRequest.Key(key.keyName, Byte::class.java),
                            key.normalizedValue.toByte()
                        )
                    }
                }
                PLog.d(
                    TAG,
                    "Applied custom vendor $target key for lens $lensId: " +
                        "${key.keyName}=${key.normalizedValue} (${key.valueType})"
                )
            } catch (e: Exception) {
                PLog.w(
                    TAG,
                    "Failed to apply custom vendor $target key for lens $lensId: ${key.keyName}",
                    e
                )
            }
        }
    }

    private fun isCaptureRequestKeyAvailable(requestKeyName: String): Boolean {
        val keyNames = availableCaptureRequestKeyNames
            ?: loadAvailableCaptureRequestKeyNames(getActiveOpenCameraCharacteristics()).also {
                availableCaptureRequestKeyNames = it
            }
        return keyNames.contains(requestKeyName)
    }

    private fun loadAvailableCaptureRequestKeyNames(characteristics: CameraCharacteristics?): Set<String> {
        if (characteristics == null) return emptySet()
        return try {
            characteristics.availableCaptureRequestKeys
                .map { it.name }
                .toSet()
        } catch (e: Exception) {
            PLog.w(TAG, "Failed to query available capture request keys", e)
            emptySet()
        }
    }

    private fun loadAvailableColorCorrectionModes(characteristics: CameraCharacteristics): IntArray {
        return if (Build.VERSION.SDK_INT >= 36) {
            characteristics.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_MODES)
                ?: intArrayOf(
                    CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX,
                    CameraMetadata.COLOR_CORRECTION_MODE_FAST,
                    CameraMetadata.COLOR_CORRECTION_MODE_HIGH_QUALITY
                )
        } else {
            intArrayOf(
                CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX,
                CameraMetadata.COLOR_CORRECTION_MODE_FAST,
                CameraMetadata.COLOR_CORRECTION_MODE_HIGH_QUALITY
            )
        }
    }

    private fun loadCctWhiteBalanceRange(characteristics: CameraCharacteristics): Range<Int>? {
        if (Build.VERSION.SDK_INT < 36 ||
            CameraMetadata.COLOR_CORRECTION_MODE_CCT !in availableColorCorrectionModes ||
            CameraMetadata.CONTROL_AWB_MODE_OFF !in availableAwbModes ||
            !isCaptureRequestKeyAvailable(CaptureRequest.COLOR_CORRECTION_COLOR_TEMPERATURE.name) ||
            !isCaptureRequestKeyAvailable(CaptureRequest.COLOR_CORRECTION_COLOR_TINT.name)
        ) return null

        val advertised = characteristics.readMetadataOrNull(
            CameraCharacteristics.COLOR_CORRECTION_COLOR_TEMPERATURE_RANGE
        ) ?: return null
        val lower = maxOf(advertised.lower, calibratedWhiteBalanceRange.lower)
        val upper = minOf(advertised.upper, calibratedWhiteBalanceRange.upper)
        return if (lower < upper) Range(lower, upper) else null
    }

    private fun usesSensorCalibratedWhiteBalance(): Boolean {
        return whiteBalanceCalibration != null &&
            isManualPostProcessingSupported &&
            CameraMetadata.CONTROL_AWB_MODE_OFF in availableAwbModes &&
            CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX in availableColorCorrectionModes &&
            isCaptureRequestKeyAvailable(CaptureRequest.COLOR_CORRECTION_MODE.name) &&
            isCaptureRequestKeyAvailable(CaptureRequest.COLOR_CORRECTION_GAINS.name) &&
            isCaptureRequestKeyAvailable(CaptureRequest.COLOR_CORRECTION_TRANSFORM.name)
    }

    private fun canAdjustManualWhiteBalance(): Boolean =
        latestAutoWhiteBalanceReference != null || cctWhiteBalanceRange != null

    private fun whiteBalanceTemperatureRange(useMatrix: Boolean): Range<Int> =
        if (useMatrix) calibratedWhiteBalanceRange else cctWhiteBalanceRange ?: calibratedWhiteBalanceRange

    private fun configureWhiteBalanceOutput(
        cameraId: String,
        characteristics: CameraCharacteristics?,
        preserveManualTemperature: Boolean = false,
    ) {
        val state = _state.value
        pendingRetainedAwbTemperature = if (preserveManualTemperature) {
            pendingRetainedAwbTemperature ?: state.awbTemperature.takeIf {
                state.awbMode == CameraMetadata.CONTROL_AWB_MODE_OFF
            }
        } else null
        whiteBalanceCameraId = cameraId
        whiteBalanceCalibration = characteristics?.let(CameraWhiteBalanceCalibration::fromCharacteristics)
        latestAutoWhiteBalanceReference = null
        val range = whiteBalanceTemperatureRange(useMatrix = false)
        _state.update {
            it.copy(
                awbMode = it.awbMode.takeIf {
                    it != CameraMetadata.CONTROL_AWB_MODE_OFF && it in availableAwbModes
                } ?: CameraMetadata.CONTROL_AWB_MODE_AUTO,
                manualWhiteBalanceMatrix = null,
                actualAwbTemperature = null,
                actualAwbTint = null,
                actualAwbGains = null,
                supportsCctWhiteBalance = cctWhiteBalanceRange != null,
                canAdjustWhiteBalance = canAdjustManualWhiteBalance(),
                awbTemperatureMin = range.lower,
                awbTemperatureMax = range.upper,
            )
        }
        PLog.d(
            TAG,
            "White balance output: camera=$cameraId, calibrated=${usesSensorCalibratedWhiteBalance()}, " +
                "CCT=$cctWhiteBalanceRange"
        )
    }

    private fun switchWhiteBalanceOutput(cameraId: String): Boolean {
        if (cameraId == whiteBalanceCameraId) return false
        configureWhiteBalanceOutput(
            cameraId,
            getCameraCharacteristicsOrNull(cameraId, "white balance"),
            preserveManualTemperature = true,
        )
        return true
    }

    private fun updateWhiteBalanceFromPreview(result: TotalCaptureResult) {
        val logicalPhysicalId = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
        val physicalId = activeOutputPhysicalCameraId ?: logicalPhysicalId
        val manualMode = CameraMetadata.CONTROL_AWB_MODE_OFF
        val wasManual = _state.value.awbMode == manualMode
        val outputChanged = physicalId?.let(::switchWhiteBalanceOutput) == true
        val state = _state.value
        val frame = physicalId?.let { result.physicalCameraResults[it] }
            ?: result.takeIf { logicalPhysicalId == null || logicalPhysicalId == physicalId }
        val resultMode = frame?.get(CaptureResult.CONTROL_AWB_MODE)
            ?: result.get(CaptureResult.CONTROL_AWB_MODE)
        if (frame != null && resultMode == state.awbMode) {
            val gains = frame.readMetadataOrNull(CaptureResult.COLOR_CORRECTION_GAINS, whiteBalanceCameraId)
            // The CCT result fields describe the manual CCT mode. Auto uses the applied gains.
            val isNativeCct = Build.VERSION.SDK_INT >= 36 && resultMode == manualMode &&
                frame.get(CaptureResult.COLOR_CORRECTION_MODE) == CaptureResult.COLOR_CORRECTION_MODE_CCT
            val temperature = if (isNativeCct) {
                frame.readMetadataOrNull(CaptureResult.COLOR_CORRECTION_COLOR_TEMPERATURE, whiteBalanceCameraId)
                    ?.takeIf { it > 0 }
            } else if (resultMode != manualMode && gains != null) {
                whiteBalanceCalibration?.estimateTemperature(gains)
            } else null
            val tint = if (isNativeCct) {
                frame.readMetadataOrNull(CaptureResult.COLOR_CORRECTION_COLOR_TINT, whiteBalanceCameraId)
            } else null
            if (resultMode != manualMode && temperature != null && gains != null &&
                gains.hasValidWhiteBalanceGains() && usesSensorCalibratedWhiteBalance()
            ) {
                val transform = frame.readMetadataOrNull(CaptureResult.COLOR_CORRECTION_TRANSFORM, whiteBalanceCameraId)
                if (transform != null) {
                    latestAutoWhiteBalanceReference = AutoWhiteBalanceReference(
                        temperature, ManualWhiteBalanceMatrix(gains, transform),
                    )
                }
            }
            val useMatrix = if (state.awbMode == manualMode) {
                state.manualWhiteBalanceMatrix != null
            } else {
                latestAutoWhiteBalanceReference != null
            }
            val range = whiteBalanceTemperatureRange(useMatrix)
            _state.update {
                it.copy(
                    actualAwbTemperature = temperature,
                    actualAwbTint = tint,
                    actualAwbGains = gains?.toStateGains(),
                    canAdjustWhiteBalance = canAdjustManualWhiteBalance(),
                    awbTemperatureMin = range.lower,
                    awbTemperatureMax = range.upper,
                )
            }
        }
        val pendingTemperature = pendingRetainedAwbTemperature
        if (pendingTemperature != null && canAdjustManualWhiteBalance() &&
            (!usesSensorCalibratedWhiteBalance() || resultMode != manualMode)
        ) {
            setAwbTemperature(pendingTemperature)
        } else if (outputChanged && wasManual) {
            updatePreviewWhiteBalance()
        }
    }

    private fun RggbChannelVector.hasValidWhiteBalanceGains(): Boolean =
        minOf(red, greenEven, greenOdd, blue) > 0f && maxOf(red, greenEven, greenOdd, blue).isFinite()

    private fun RggbChannelVector.toStateGains(): WhiteBalanceGains {
        return WhiteBalanceGains(
            red = red,
            greenEven = greenEven,
            greenOdd = greenOdd,
            blue = blue
        )
    }

    private fun setZslDisabledIfSupported(builder: CaptureRequest.Builder) {
        if (!isZslControlAvailable()) return
        builder.set(CaptureRequest.CONTROL_ENABLE_ZSL, false)
    }

    private fun isZslControlAvailable(): Boolean {
        isZslControlSupported?.let { return it }
        val supported = try {
            getActiveOpenCameraCharacteristics()
                ?.availableCaptureRequestKeys
                ?.contains(CaptureRequest.CONTROL_ENABLE_ZSL)
                ?: true
        } catch (e: Exception) {
            PLog.w(TAG, "Failed to query available capture request keys for ZSL control", e)
            true
        }
        isZslControlSupported = supported
        if (!supported) {
            PLog.i(TAG, "CONTROL_ENABLE_ZSL is not listed in available capture request keys")
        }
        return supported
    }

    /**
     * 应用连续自动对焦设置。
     *
     * 一些设备不会很好地处理未声明支持的 AF 模式，或者在单次 AF 触发后保持旧触发状态。
     * 这里统一按能力选择默认 AF 模式，并显式复位触发器，避免预览请求停在不稳定状态。
     */
    private fun applyAutoFocusSettings(builder: CaptureRequest.Builder, state: CameraState) {
        val afMode = resolveAutoFocusMode(state.captureMode)

        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
        builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)

        if (_state.value.currentAfMode != afMode) {
            _state.update { s -> s.copy(currentAfMode = afMode) }
        }
    }

    private fun applyFocusSettings(builder: CaptureRequest.Builder, state: CameraState) {
        if (applyFrozenCaptureFocus(builder)) return
        if (state.isAutoFocus) {
            applyAutoFocusSettings(builder, state)
            return
        }

        val clampedDistance = if (state.minimumFocusDistance > 0f) {
            state.focusDistance.coerceIn(0f, state.minimumFocusDistance)
        } else {
            0f
        }

        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
        builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, clampedDistance)

        if (_state.value.currentAfMode != CaptureRequest.CONTROL_AF_MODE_OFF) {
            _state.update { s -> s.copy(currentAfMode = CaptureRequest.CONTROL_AF_MODE_OFF) }
        }
    }

    /** Keep preview updates from resetting the single-flash AF sweep/lock. */
    private fun applyFrozenCaptureFocus(builder: CaptureRequest.Builder): Boolean {
        if (!isCaptureFocusFrozen) return false
        val afMode = stillFlashAfMode ?: return false
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
        builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
        if (afMode == CaptureRequest.CONTROL_AF_MODE_OFF) {
            stillFlashFocusDistance?.let { builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, it) }
        }
        return true
    }

    private fun resolveAutoFocusMode(captureMode: CaptureMode): Int {
        if (availableAfModes.isEmpty()) {
            return CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        }

        val preferredModes = if (captureMode == CaptureMode.VIDEO) {
            intArrayOf(
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                CaptureRequest.CONTROL_AF_MODE_AUTO,
                CaptureRequest.CONTROL_AF_MODE_OFF
            )
        } else {
            intArrayOf(
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO,
                CaptureRequest.CONTROL_AF_MODE_AUTO,
                CaptureRequest.CONTROL_AF_MODE_OFF
            )
        }

        return preferredModes.firstOrNull { availableAfModes.contains(it) }
            ?: availableAfModes.first()
    }

    private fun getMaxPreviewExposureTime(state: CameraState): Long {
        return state.getPreviewExposureTimeLimitNs()
    }

    private fun coerceManualShutterSpeed(state: CameraState, value: Long): Long {
        val range = state.getManualShutterSpeedRange()
        return value.coerceIn(range.lower, range.upper)
    }

    private fun coercePreviewExposureTime(state: CameraState): Long {
        return state.shutterSpeed.coerceAtMost(getMaxPreviewExposureTime(state))
    }

    /**
     * 应用曝光设置
     *
     * 统一管理 CONTROL_AE_MODE，确保与闪光灯模式正确配合
     */
    private fun resolveSupportedAeMode(preferredMode: Int): Int {
        if (availableAeModes.contains(preferredMode)) return preferredMode
        if (availableAeModes.contains(CaptureRequest.CONTROL_AE_MODE_ON)) {
            return CaptureRequest.CONTROL_AE_MODE_ON
        }
        if (availableAeModes.contains(CaptureRequest.CONTROL_AE_MODE_OFF)) {
            return CaptureRequest.CONTROL_AE_MODE_OFF
        }
        // CameraX deliberately falls back to OFF instead of selecting an arbitrary AE mode.
        // This is also required for FLASH_MODE_TORCH, whose AE mode may only be ON or OFF.
        return CaptureRequest.CONTROL_AE_MODE_OFF
    }

    private fun isAePrecaptureSupported(): Boolean {
        return cachedHardwareLevel != CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY &&
            isCaptureRequestKeyAvailable(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER.name)
    }

    private fun setAePrecaptureTriggerIfSupported(
        builder: CaptureRequest.Builder,
        trigger: Int,
    ) {
        if (isAePrecaptureSupported()) {
            builder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, trigger)
        }
    }

    private fun resolveStillFlashAeMode(): Int {
        return if (availableAeModes.contains(CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)) {
            resolveSupportedAeMode(CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)
        } else {
            resolveSupportedAeMode(CaptureRequest.CONTROL_AE_MODE_ON)
        }
    }

    private fun shouldUsePreviewStillFlashAeMode(state: CameraState): Boolean {
        return isFlashSupported &&
            state.captureMode == CaptureMode.PHOTO &&
            state.flashMode == CameraMetadata.FLASH_MODE_SINGLE &&
            usesCameraAutoExposure(state) &&
            availableAeModes.contains(CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)
    }

    private fun usesCameraAutoExposure(state: CameraState): Boolean =
        state.isAutoExposure || !supportsManualSensorExposure

    private fun applyExposureSettings(
        builder: CaptureRequest.Builder,
        state: CameraState,
        isCapture: Boolean,
        useStillFlashAeMode: Boolean = isCapture
    ) {
        if (state.captureMode == CaptureMode.VIDEO) {
            applyVideoFpsRange(builder, state.videoConfig.fps.fps)
        }

        val effectiveUseStillFlashAeMode = useStillFlashAeMode ||
            (!isCapture && shouldUsePreviewStillFlashAeMode(state))

        val useCameraAe = usesCameraAutoExposure(state)
        val aeMode = when {
            !useCameraAe -> CaptureRequest.CONTROL_AE_MODE_OFF
            // The front camera's "flash on" is the screen: its requests stay in plain auto exposure.
            state.captureMode == CaptureMode.PHOTO && isFlashSupported &&
                state.flashMode == CameraMetadata.FLASH_MODE_SINGLE &&
                effectiveUseStillFlashAeMode -> resolveStillFlashAeMode()
            else -> resolveSupportedAeMode(CaptureRequest.CONTROL_AE_MODE_ON)
        }

        builder.set(CaptureRequest.CONTROL_AE_MODE, aeMode)

        if (useCameraAe) {
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, state.exposureCompensation)
        } else {
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, state.iso)
            val exposureTime = if (isCapture) state.shutterSpeed else coercePreviewExposureTime(state)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureTime)

            // 仅在实际长曝光超出预览帧周期时降低帧率范围，避免常规手动快门触发 sensor 模式切换
            if (isCapture &&
                state.captureMode == CaptureMode.PHOTO &&
                state.shutterSpeed > getMaxPreviewExposureTime(state)
            ) {
                try {
                    val characteristics = getActiveOpenCameraCharacteristics() ?: return
                    val availableFpsRanges =
                        characteristics.readMetadataOrNull(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    val lowestFpsRange = availableFpsRanges?.minByOrNull { it.upper }
                    lowestFpsRange?.let {
                        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
                    }
                } catch (e: Exception) {
                    PLog.e(TAG, "Failed to set FPS range", e)
                }
            }
        }
    }

    private fun calculateRawMinShutterAdjustedExposure(
        state: CameraState,
        baseIso: Int,
        baseShutter: Long
    ): Pair<Int, Long> {
        if (!shouldApplyRawMinShutterLimit(state)) {
            return Pair(baseIso, baseShutter)
        }
        if (baseIso <= 0 || baseShutter <= 0L) return Pair(baseIso, baseShutter)

        val isoRange = state.getIsoRange()
        val shutterRange = state.getShutterSpeedRange()
        val targetShutterLimit = state.rawMinShutterSpeedNs.coerceIn(shutterRange.lower, shutterRange.upper)
        if (baseShutter == targetShutterLimit) return Pair(baseIso, baseShutter)

        val exposureProduct = baseIso.toDouble() * baseShutter.toDouble()
        val adjusted = if (baseShutter < targetShutterLimit) {
            if (baseIso <= isoRange.lower) {
                Pair(baseIso, baseShutter)
            } else {
                val isoAtLimit = (exposureProduct / targetShutterLimit).roundToInt()
                if (isoAtLimit >= isoRange.lower) {
                    Pair(isoAtLimit.coerceIn(isoRange.lower, isoRange.upper), targetShutterLimit)
                } else {
                    val shutterAtMinIso = (exposureProduct / isoRange.lower).roundToLong()
                        .coerceIn(baseShutter, targetShutterLimit)
                        .coerceIn(shutterRange.lower, shutterRange.upper)
                    Pair(isoRange.lower, shutterAtMinIso)
                }
            }
        } else {
            val isoAtLimit = (exposureProduct / targetShutterLimit).roundToInt()
            if (isoAtLimit <= isoRange.upper) {
                Pair(isoAtLimit.coerceIn(isoRange.lower, isoRange.upper), targetShutterLimit)
            } else {
                val shutterAtMaxIso = (exposureProduct / isoRange.upper).roundToLong()
                    .coerceIn(targetShutterLimit, baseShutter)
                    .coerceIn(shutterRange.lower, shutterRange.upper)
                Pair(isoRange.upper, shutterAtMaxIso)
            }
        }

        if (adjusted.first != baseIso || adjusted.second != baseShutter) {
            PLog.d(
                TAG,
                "RAW min shutter override: ISO=$baseIso->${adjusted.first}, shutter=$baseShutter->${adjusted.second}, min=$targetShutterLimit"
            )
        }
        return adjusted
    }

    private fun shouldApplyRawMinShutterLimit(state: CameraState): Boolean {
        return supportsManualSensorExposure &&
                state.captureMode == CaptureMode.PHOTO &&
                state.rawMinShutterSpeedNs > 0L &&
                state.isIsoAuto &&
                state.isShutterSpeedAuto &&
                state.flashMode != CameraMetadata.FLASH_MODE_SINGLE
    }

    private fun applyVideoFpsRange(builder: CaptureRequest.Builder, targetFps: Int) {
        // Sony's route records at its own rate; the camera's viewfinder stays at 30 like in Sony's app.
        if (enteredSonyMode != null || _state.value.videoCapabilities.sonyRouteFps.any { it.fps == targetFps }) {
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, android.util.Range(30, 30))
            return
        }
        val characteristics = getActiveOpenCameraCharacteristics() ?: return
        val availableRanges =
            characteristics.readMetadataOrNull(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return

        // 寻找完全匹配的固定帧率区间，例如 [60, 60]
        val exactRange = availableRanges.firstOrNull { it.lower == targetFps && it.upper == targetFps }

        val resolvedRange = if (exactRange != null) {
            exactRange
        } else {
            // 如果设备未宣传 [60, 60]，但为了稳定吐出 60fps，我们强行构造并锁定固定区间 [targetFps, targetFps]
            val forced = android.util.Range(targetFps, targetFps)
            PLog.w(
                TAG,
                "Camera characteristics do not advertise exact $targetFps fps range, forcing $forced. " +
                    "Advertised ranges=${availableRanges.joinToString()}"
            )
            forced
        }
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, resolvedRange)
    }

    /**
     * 应用白平衡设置
     */
    private fun applyWhiteBalanceSettings(
        builder: CaptureRequest.Builder,
        state: CameraState,
        isCapture: Boolean,
    ) {
        if (state.awbMode != CameraMetadata.CONTROL_AWB_MODE_OFF) {
            applyAutoWhiteBalanceSettings(builder, state, isCapture)
            return
        }

        val matrix = state.manualWhiteBalanceMatrix
        if (matrix != null) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            builder.set(CaptureRequest.CONTROL_AWB_LOCK, false)
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, matrix.gains)
            builder.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, matrix.transform)
        } else if (Build.VERSION.SDK_INT >= 36) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            builder.set(CaptureRequest.CONTROL_AWB_LOCK, false)
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_CCT)
            builder.set(CaptureRequest.COLOR_CORRECTION_COLOR_TEMPERATURE, state.awbTemperature)
            builder.set(CaptureRequest.COLOR_CORRECTION_COLOR_TINT, 0)
        }
    }

    private fun applyAutoWhiteBalanceSettings(
        builder: CaptureRequest.Builder,
        state: CameraState,
        isCapture: Boolean
    ) {
        // Debug builds: `adb shell setprop debug.lilac.awbmode <CONTROL_AWB_MODE>` forces one of the camera's
        // presets, to test whether a fixed white balance keeps the front camera's dim blacks consistent.
        val forcedMode = if (BuildConfig.DEBUG) SystemPropertiesUtil.get("debug.lilac.awbmode")?.trim()?.toIntOrNull() else null
        val requestedMode = forcedMode ?: state.awbMode
        val awbMode = if (availableAwbModes.isEmpty() || requestedMode in availableAwbModes) {
            requestedMode
        } else {
            CameraMetadata.CONTROL_AWB_MODE_AUTO
        }
        builder.set(CaptureRequest.CONTROL_AWB_MODE, awbMode)
        val shouldLockAwb = state.videoConfig.shouldLockWhiteBalance(
            captureMode = state.captureMode,
            isRecording = state.videoRecordingState.isRecording
        ) &&
            getActiveOpenCameraCharacteristics()
                ?.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true
        builder.set(CaptureRequest.CONTROL_AWB_LOCK, shouldLockAwb)

        // 自动白平衡：拍照优先高质量色彩校正，预览维持快速路径
        if (isManualPostProcessingSupported || cctWhiteBalanceRange != null) {
            val colorCorrectionMode = if (
                isCapture && state.captureMode == CaptureMode.PHOTO && isManualPostProcessingSupported
            ) {
                CaptureRequest.COLOR_CORRECTION_MODE_HIGH_QUALITY
            } else {
                CaptureRequest.COLOR_CORRECTION_MODE_FAST
            }
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, colorCorrectionMode)
        }
    }

    private fun extractMatrix3x3(transform: ColorSpaceTransform): FloatArray {
        return FloatArray(9) { index ->
            val row = index / 3
            val col = index % 3
            transform.getElement(col, row).toFloat()
        }
    }

    /**
     * 应用闪光灯设置
     *
     * 注意：只设置 FLASH_MODE，AE_MODE 由 applyExposureSettings 统一管理
     *
     * @param isCapture 是否为拍摄请求（预览时某些闪光模式需要特殊处理）
     */
    private fun applyFlashSettings(
        builder: CaptureRequest.Builder,
        state: CameraState,
        isCapture: Boolean,
        useStillFlashTrigger: Boolean = isCapture,
    ) {
        if (!isFlashSupported) {
            builder.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)
            return
        }

        if (state.captureMode == CaptureMode.VIDEO) {
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (state.videoConfig.torchEnabled) {
                    CameraMetadata.FLASH_MODE_TORCH
                } else {
                    CameraMetadata.FLASH_MODE_OFF
                }
            )
            return
        }

        when (state.flashMode) {
            CameraMetadata.FLASH_MODE_SINGLE -> {
                if (!usesCameraAutoExposure(state)) {
                    // Manual/semi-manual exposure has no AE precapture convergence.
                    // Fire a single flash only for the still request.
                    builder.set(
                        CaptureRequest.FLASH_MODE,
                        if (isCapture) {
                            CameraMetadata.FLASH_MODE_SINGLE
                        } else {
                            CameraMetadata.FLASH_MODE_OFF
                        }
                    )
                } else {
                    val alwaysFlashAeSupported = availableAeModes.contains(
                        CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                    )
                    if (alwaysFlashAeSupported) {
                        // AE_MODE_ON_ALWAYS_FLASH owns precapture and main-flash control.
                        builder.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)
                    } else {
                        // Some devices advertise AE_MODE_ON but not ON_ALWAYS_FLASH. Keep the
                        // repeating session at FLASH_OFF; only the one-shot precapture request
                        // and the final still request use FLASH_SINGLE.
                        builder.set(
                            CaptureRequest.FLASH_MODE,
                            if (isCapture || useStillFlashTrigger) {
                                CameraMetadata.FLASH_MODE_SINGLE
                            } else {
                                CameraMetadata.FLASH_MODE_OFF
                            }
                        )
                    }
                }
            }

            CameraMetadata.FLASH_MODE_TORCH -> {
                builder.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
            }

            else -> {
                builder.set(
                    CaptureRequest.FLASH_MODE,
                    if (selfTimerLampOn && !isCapture) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF
                )
            }
        }
    }

    // The flash LED as a self-timer lamp, like a camera's front lamp; only while the flash is off.
    private var selfTimerLampOn = false

    fun setSelfTimerLamp(on: Boolean) {
        if (!isFlashSupported || selfTimerLampOn == on) return
        selfTimerLampOn = on
        previewRequestBuilder?.apply {
            applyFlashSettings(this, _state.value, isCapture = false)
            updatePreview()
        }
    }

    /** Whether the camera's own face detection sees a face in the latest preview frame. */
    fun facesInView(): Boolean = (lastCaptureResult?.get(CaptureResult.STATISTICS_FACES)?.size ?: 0) > 0

    /**
     * 应用变焦设置
     */
    private fun applyZoomSettings(
        builder: CaptureRequest.Builder,
        state: CameraState,
        isCapture: Boolean = false,
        isRawCapture: Boolean = false,
    ) {
        val openCameraId = getActiveOpenCameraId()
        if (openCameraId.isEmpty()) return

        try {
            val characteristics = resolveZoomRequestCharacteristics(openCameraId)
            val camera = state.getCurrentCameraInfo()
            val zoomRatioRange = characteristics.readMetadataOrNull(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            val activeRect = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            // On lilac a cropped RAW still is sent through the camera's second image front-end, which the RAW
            // shim cannot copy, and the shim is poisoned. Ask for the full sensor; the RAW is cropped in software.
            val fullSensorRaw = IS_LILAC && isCapture && isRawCapture

            applyZoomRequestSettings(
                builder = builder,
                camera = camera,
                zoomRatio = if (fullSensorRaw) 1f else clampZoomRatio(state.zoomRatio, camera, characteristics, zoomRatioRange),
                activeRect = activeRect,
                zoomRatioRange = zoomRatioRange,
                resetCropAtUnitZoom = fullSensorRaw
            )
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to apply zoom settings", e)
        }
    }

    private fun resolveZoomRequestCharacteristics(openCameraId: String): CameraCharacteristics {
        val physicalCameraId = activeOutputPhysicalCameraId
        if (physicalCameraId != null) {
            getCameraCharacteristicsOrNull(physicalCameraId, "physical zoom request")?.let {
                return it
            }
        }
        return getCameraCharacteristicsCached(openCameraId)
    }

    private fun hasActiveXiaomiOpticalZoom(camera: CameraInfo?): Boolean =
        camera?.cameraId == activeOpenCameraId && activeOutputPhysicalCameraId == null &&
            Xiaomi17UltraOpticalZoom.supports(camera)

    private fun clampZoomRatio(
        ratio: Float,
        camera: CameraInfo?,
        characteristics: CameraCharacteristics,
        zoomRatioRange: Range<Float>?,
    ): Float {
        val maxDigitalZoom = zoomRatioRange?.upper
            ?: characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
            ?: 1f
        val maxZoom = if (hasActiveXiaomiOpticalZoom(camera)) {
            maxOf(maxDigitalZoom, Xiaomi17UltraOpticalZoom.MAX_ZOOM_RATIO)
        } else maxDigitalZoom
        return ratio.coerceIn(zoomRatioRange?.lower ?: 1f, maxZoom)
    }

    private fun applyZoomRequestSettings(
        builder: CaptureRequest.Builder,
        camera: CameraInfo?,
        zoomRatio: Float,
        activeRect: Rect?,
        zoomRatioRange: android.util.Range<Float>?,
        resetCropAtUnitZoom: Boolean
    ) {
        if (hasActiveXiaomiOpticalZoom(camera)) {
            val focalLength = Xiaomi17UltraOpticalZoom.requestedFocalLengthMm(camera, zoomRatio)
            Xiaomi17UltraOpticalZoom.applyFocalLength(builder, focalLength)
            if (focalLength != null) {
                zoomRatioRange?.let { builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, 1f) }
                // Let Camera2 use the full active array in the request's distortion coordinate space.
                builder.set(CaptureRequest.SCALER_CROP_REGION, null)
                return
            }
        }

        if (shouldUseControlZoomRatio(zoomRatioRange)) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio)
            return
        }

        activeRect ?: return
        if (zoomRatio <= 1f && !resetCropAtUnitZoom) return

        zoomRatioRange?.let {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, 1f)
        }
        builder.set(CaptureRequest.SCALER_CROP_REGION, buildCenteredCropRegion(activeRect, zoomRatio))
    }

    private fun shouldUseControlZoomRatio(zoomRatioRange: android.util.Range<Float>?): Boolean {
        zoomRatioRange ?: return false
        return _state.value.availableCameras.size <= 1 || zoomRatioRange.lower < 1f
    }

    private fun buildCenteredCropRegion(activeRect: Rect, zoomRatio: Float): Rect {
        val safeZoomRatio = zoomRatio.coerceAtLeast(1f)
        if (safeZoomRatio == 1f) return Rect(activeRect)

        val cropWidth = (activeRect.width() / safeZoomRatio).roundToInt().coerceAtLeast(1)
        val cropHeight = (activeRect.height() / safeZoomRatio).roundToInt().coerceAtLeast(1)
        val cropLeft = activeRect.left + (activeRect.width() - cropWidth) / 2
        val cropTop = activeRect.top + (activeRect.height() - cropHeight) / 2
        return Rect(
            cropLeft,
            cropTop,
            cropLeft + cropWidth,
            cropTop + cropHeight
        )
    }

    private fun Rect.toCameraCoordinateRect(): CameraCoordinateRect {
        return CameraCoordinateRect(
            left = left,
            top = top,
            right = right,
            bottom = bottom,
        )
    }

    private fun CameraCoordinateRect.toAndroidRect(): Rect {
        return Rect(left, top, right, bottom)
    }

    /**
     * 应用防抖设置
     *
     * 视频模式按用户选项启用 EIS/OIS。EIS+始终请求关闭 Camera2 EIS 和 HAL OIS；
     * 仅当 HAL 忽略 OIS OFF 时，才用逐时刻镜头内参或 OIS 位移修正滚快门网格。
     */
    private fun applyStabilizationSettings(
        builder: CaptureRequest.Builder,
        state: CameraState,
        isCapture: Boolean = false,
    ) {
        try {
            val enhancedSelected = when (state.captureMode) {
                CaptureMode.VIDEO -> state.videoConfig.stabilizationMode == VideoStabilizationMode.ENHANCED
                CaptureMode.PHOTO -> state.isPhotoPreviewStabilizationEnabled && !isCapture
            }
            if (enhancedSelected) {
                // Some HALs advertise only OIS OFF while their preview template defaults to ON.
                // Both photo and video EIS+ must explicitly disable HAL stabilization, based on
                // request-key support rather than whether OIS ON is advertised.
                if (isCaptureRequestKeyAvailable(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE.name)) {
                    builder.set(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
                    )
                }
                if (isCaptureRequestKeyAvailable(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE.name)) {
                    builder.set(
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF,
                    )
                }
                applyOisDataMode(builder, realtimeStabilizationCoordinator.shouldRequestOisSamples)
                return
            }
            if (state.captureMode == CaptureMode.VIDEO) {
                val mode = state.videoConfig.stabilizationMode
                val requestedVideoMode = resolveVideoStabilizationRequestMode(mode)
                requestedVideoMode?.let { videoStabilizationMode ->
                    builder.set(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        videoStabilizationMode
                    )
                }
                if (availableOpticalStabilizationModes.contains(
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                    )
                ) {
                    builder.set(
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        if (mode == VideoStabilizationMode.OIS) {
                            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                        } else {
                            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
                        }
                    )
                }
                applyOisDataMode(builder, false)
                return
            }

            if (availableOpticalStabilizationModes.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)) {
                builder.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                )
            }
            applyOisDataMode(builder, false)
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to apply stabilization settings", e)
        }
    }

    private fun applyOisDataMode(builder: CaptureRequest.Builder, enabled: Boolean) {
        if (!isCaptureRequestKeyAvailable(CaptureRequest.STATISTICS_OIS_DATA_MODE.name)) return
        // A listed request key does not mean ON is supported; HALs without OIS samples reject
        // the whole request, which ends in a camera error.
        val onSupported = getActiveOpenCameraCharacteristics()
            ?.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_OIS_DATA_MODES)
            ?.contains(CaptureRequest.STATISTICS_OIS_DATA_MODE_ON) == true
        builder.set(
            CaptureRequest.STATISTICS_OIS_DATA_MODE,
            if (enabled && onSupported) {
                CaptureRequest.STATISTICS_OIS_DATA_MODE_ON
            } else {
                CaptureRequest.STATISTICS_OIS_DATA_MODE_OFF
            },
        )
    }

    private fun resolveVideoStabilizationRequestMode(mode: VideoStabilizationMode): Int? {
        return when (mode) {
            VideoStabilizationMode.EIS -> when {
                isPreviewVideoStabilizationAvailable() ->
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION

                availableVideoStabilizationModes.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) ->
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON

                else -> null
            }

            VideoStabilizationMode.ENHANCED,
            VideoStabilizationMode.OIS,
            VideoStabilizationMode.SONY_STEADYSHOT, // Sony's service stabilises, not the camera request
            VideoStabilizationMode.SONY_ACTIVE,
            VideoStabilizationMode.OFF -> {
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                    .takeIf { availableVideoStabilizationModes.contains(it) }
            }
        }
    }

    private fun isPreviewVideoStabilizationAvailable(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                availableVideoStabilizationModes.contains(
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                )
    }

    /**
     * 应用锐化设置。
     *
     * 照片与视频使用各自的参数，视频预览和录制保持一致。
     *
     * @param builder 需要配置的 Builder
     * @param currentState 当前拍摄模式及多帧配置
     */
    private fun applyEdgeSettings(builder: CaptureRequest.Builder, currentState: CameraState) {
        try {
            val isVideo = currentState.captureMode == CaptureMode.VIDEO
            val selectedEdgeLevel = if (isVideo) videoEdgeLevel else edgeLevel
            val isBurst = !isVideo && currentState.requiresMultiFrameCaptureSequence
            val effectiveEdgeLevel = if (isBurst && selectedEdgeLevel == 2) 1 else selectedEdgeLevel
            val edgeMode = when (effectiveEdgeLevel) {
                0 -> CaptureRequest.EDGE_MODE_OFF
                1 -> CaptureRequest.EDGE_MODE_FAST
                2 -> CaptureRequest.EDGE_MODE_HIGH_QUALITY
                3 -> if (availableEdgeModes.contains(CaptureRequest.EDGE_MODE_ZERO_SHUTTER_LAG)) {
                    CaptureRequest.EDGE_MODE_ZERO_SHUTTER_LAG
                } else {
                    CaptureRequest.EDGE_MODE_FAST
                }

                else -> CaptureRequest.EDGE_MODE_FAST
            }
            if (availableEdgeModes.contains(edgeMode)) {
                builder.set(CaptureRequest.EDGE_MODE, edgeMode)
            } else if (availableEdgeModes.contains(CaptureRequest.EDGE_MODE_FAST)) {
                builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
            }
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to apply edge settings", e)
        }
    }

    /**
     * 预览（含视频录制的重复请求）将高质量降噪限制为快速；实际拍照保留拍摄降噪策略。
     * OFF、MINIMAL 和 ZERO_SHUTTER_LAG 保留各自语义，不能按枚举数值比较质量等级。
     */
    private fun applyNoiseReductionSettings(
        builder: CaptureRequest.Builder,
        currentState: CameraState,
        isCapture: Boolean
    ) {
        try {
            val isVideo = currentState.captureMode == CaptureMode.VIDEO
            val selectedNrLevel = if (isVideo) {
                currentState.videoConfig.effectiveInputMode.resolveNoiseReduction(videoNrLevel)
            } else nrLevel
            val isBurst = !isVideo && currentState.requiresMultiFrameCaptureSequence
            val effectiveNrLevel = when {
                !isCapture && selectedNrLevel == NoiseReductionLevel.HIGH_QUALITY -> NoiseReductionLevel.FAST
                isBurst && selectedNrLevel == NoiseReductionLevel.HIGH_QUALITY -> NoiseReductionLevel.FAST
                else -> selectedNrLevel
            }
            val noiseReductionMode = when (effectiveNrLevel) {
                NoiseReductionLevel.OFF -> CaptureRequest.NOISE_REDUCTION_MODE_OFF
                NoiseReductionLevel.MINIMAL -> if (availableNoiseReductionModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)) {
                    CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
                } else {
                    CaptureRequest.NOISE_REDUCTION_MODE_FAST
                }

                NoiseReductionLevel.FAST -> CaptureRequest.NOISE_REDUCTION_MODE_FAST
                NoiseReductionLevel.HIGH_QUALITY -> CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                NoiseReductionLevel.ZERO_SHUTTER_LAG -> if (availableNoiseReductionModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_ZERO_SHUTTER_LAG)) {
                    CaptureRequest.NOISE_REDUCTION_MODE_ZERO_SHUTTER_LAG
                } else {
                    CaptureRequest.NOISE_REDUCTION_MODE_FAST
                }

                else -> CaptureRequest.NOISE_REDUCTION_MODE_FAST
            }

            if (availableNoiseReductionModes.contains(noiseReductionMode)) {
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, noiseReductionMode)
            } else if (availableNoiseReductionModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_FAST)) {
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
            } else if (!isCapture || (isVideo && currentState.videoConfig.effectiveInputMode == VideoInputMode.YUV)) {
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
            }
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to apply noise reduction settings", e)
        }
    }

    private fun applyStillPostProcessingSettings(
        builder: CaptureRequest.Builder,
        state: CameraState,
        isCapture: Boolean
    ) {
        // Ring frames stand in for shots, so while the viewfinder feeds the ring it gets the still keys too.
        if ((!isCapture && zslRing == null) || state.captureMode != CaptureMode.PHOTO) {
            applyFastStillPostProcessingSettings(builder)
            return
        }

        applyHighQualityStillPostProcessingSettings(builder)
    }

    private fun applyFastStillPostProcessingSettings(builder: CaptureRequest.Builder) {
        selectBestMode(
            availableColorCorrectionAberrationModes,
            CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_FAST,
            CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_OFF
        )?.let { builder.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, it) }

        selectBestMode(
            availableHotPixelModes,
            CaptureRequest.HOT_PIXEL_MODE_FAST,
            CaptureRequest.HOT_PIXEL_MODE_OFF
        )?.let { builder.set(CaptureRequest.HOT_PIXEL_MODE, it) }

        selectBestMode(
            availableShadingModes,
            CaptureRequest.SHADING_MODE_FAST,
            CaptureRequest.SHADING_MODE_OFF
        )?.let { builder.set(CaptureRequest.SHADING_MODE, it) }

        selectBestMode(
            availableDistortionCorrectionModes,
            CaptureRequest.DISTORTION_CORRECTION_MODE_FAST,
            CaptureRequest.DISTORTION_CORRECTION_MODE_OFF
        )?.let { builder.set(CaptureRequest.DISTORTION_CORRECTION_MODE, it) }
    }

    private fun applyHighQualityStillPostProcessingSettings(builder: CaptureRequest.Builder) {
        selectBestMode(
            availableColorCorrectionAberrationModes,
            CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY,
            CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_FAST,
            CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_OFF
        )?.let { builder.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, it) }

        selectBestMode(
            availableHotPixelModes,
            CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY,
            CaptureRequest.HOT_PIXEL_MODE_FAST,
            CaptureRequest.HOT_PIXEL_MODE_OFF
        )?.let { builder.set(CaptureRequest.HOT_PIXEL_MODE, it) }

        selectBestMode(
            availableShadingModes,
            CaptureRequest.SHADING_MODE_HIGH_QUALITY,
            CaptureRequest.SHADING_MODE_FAST,
            CaptureRequest.SHADING_MODE_OFF
        )?.let { builder.set(CaptureRequest.SHADING_MODE, it) }

        selectBestMode(
            availableDistortionCorrectionModes,
            CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY,
            CaptureRequest.DISTORTION_CORRECTION_MODE_FAST,
            CaptureRequest.DISTORTION_CORRECTION_MODE_OFF
        )?.let { builder.set(CaptureRequest.DISTORTION_CORRECTION_MODE, it) }
    }

    private fun selectBestMode(availableModes: IntArray, vararg preferredModes: Int): Int? {
        return preferredModes.firstOrNull { availableModes.contains(it) }
    }

    private fun buildSelectableNoiseReductionModes(hardwareModes: IntArray): IntArray {
        val orderedModes = mutableListOf<Int>()
        val preferredOrder = listOf(
            CaptureRequest.NOISE_REDUCTION_MODE_OFF,
            CaptureRequest.NOISE_REDUCTION_MODE_FAST,
            CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY,
            CaptureRequest.NOISE_REDUCTION_MODE_ZERO_SHUTTER_LAG,
            CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
        )
        preferredOrder.forEach { mode ->
            if (hardwareModes.contains(mode)) {
                orderedModes += mode
            }
        }
        return orderedModes.toIntArray()
    }

    /**
     * 设置锐化等级
     */
    fun setEdgeLevel(level: Int) {
        edgeLevel = level
    }

    /**
     * 设置降噪等级
     */
    fun setNRLevel(level: Int) {
        val normalizedLevel = NoiseReductionLevel.normalize(level)
        nrLevel = normalizedLevel
        _state.update { s -> s.copy(nrLevel = normalizedLevel) }
    }

    fun setVendorCaptureSettingsByLens(settingsByLens: VendorCaptureSettingsByLens) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post {
                setVendorCaptureSettingsByLens(settingsByLens)
            }
            return
        }

        val previousState = _state.value
        if (previousState.vendorCaptureSettingsByLens == settingsByLens) return

        val previousVendorSessionValues = forcedVendorSessionParameterValues(previousState)
        val updatedState = previousState.copy(vendorCaptureSettingsByLens = settingsByLens)
        val updatedVendorSessionValues = forcedVendorSessionParameterValues(updatedState)

        _state.update { s -> s.copy(vendorCaptureSettingsByLens = settingsByLens) }
        PLog.d(TAG, "Vendor capture lens settings count: ${settingsByLens.settingsByLensId.size}")

        val shouldRecreateSession =
            previousVendorSessionValues != updatedVendorSessionValues &&
                    cameraDevice != null &&
                    previewSurface != null
        if (shouldRecreateSession) {
            if (_state.value.videoRecordingState.isRecording) {
                pendingVendorSessionParameterRestart = true
                PLog.w(
                    TAG,
                    "Vendor session parameter changed during recording; keeping active request until session restart"
                )
                return
            }
            PLog.d(
                TAG,
                "Recreating preview session for vendor session parameter change: " +
                        "old=$previousVendorSessionValues, new=$updatedVendorSessionValues"
            )
            createPreviewSession(openGeneration = cameraOpenGeneration)
            return
        }

        previewRequestBuilder?.apply {
            applyBaseCameraSettings(this, isCapture = false)
            updatePreview()
        }
    }

    fun setCustomVendorKeySettings(settings: CustomVendorKeySettings) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post {
                setCustomVendorKeySettings(settings)
            }
            return
        }

        val previousState = _state.value
        if (previousState.customVendorKeySettings == settings) return

        val previousSessionKeys = customVendorSessionParameterKeys(previousState)
        val updatedState = previousState.copy(customVendorKeySettings = settings)
        val updatedSessionKeys = customVendorSessionParameterKeys(updatedState)

        _state.update { s -> s.copy(customVendorKeySettings = settings) }
        PLog.d(TAG, "Custom vendor key count: ${settings.keys.size}")

        val shouldRecreateSession =
            previousSessionKeys != updatedSessionKeys &&
                cameraDevice != null &&
                previewSurface != null
        if (shouldRecreateSession) {
            if (_state.value.videoRecordingState.isRecording) {
                pendingVendorSessionParameterRestart = true
                PLog.w(
                    TAG,
                    "Custom vendor session parameter changed during recording; " +
                        "keeping active request until session restart"
                )
                return
            }
            PLog.d(
                TAG,
                "Recreating preview session for custom vendor session parameter change: " +
                    "old=${previousSessionKeys.map { it.keyName }}, " +
                    "new=${updatedSessionKeys.map { it.keyName }}"
            )
            createPreviewSession(openGeneration = cameraOpenGeneration)
            return
        }

        previewRequestBuilder?.apply {
            applyBaseCameraSettings(this, isCapture = false)
            updatePreview()
        }
    }

    /**
     * 设置是否使用 RAW 格式拍照
     */
    fun setUseRaw(
        enabled: Boolean,
        reconfigureCaptureOutputIfNeeded: Boolean = true
    ) {
        requestedRawCaptureEnabled = enabled
        _state.update { it.copy(useRaw = enabled) }
        PLog.d(TAG, "RAW 格式拍照: $enabled")

        if (!reconfigureCaptureOutputIfNeeded) return

        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post {
                restartCameraForRawCaptureOutputMismatch("RAW setting changed")
            }
            return
        }
        restartCameraForRawCaptureOutputMismatch("RAW setting changed")
    }

    fun setRawPreviewStream(stream: RawPreviewStream) {
        // lilac's viewfinder stays YUV: its RAW shim cannot stream RAW.
        if (IS_LILAC || requestedRawPreviewStream == stream) return
        requestedRawPreviewStream = stream
        cameraHandler?.let { handler ->
            handler.removeCallbacks(applyRawPreviewStream)
            handler.post(applyRawPreviewStream)
        }
    }

    fun setRawCaptureFormat(format: RawCaptureFormat) {
        if (requestedRawCaptureFormat == format) return
        requestedRawCaptureFormat = format
        cameraHandler?.let { handler ->
            handler.removeCallbacks(applyRawCaptureOutput)
            handler.post(applyRawCaptureOutput)
        }
    }

    internal fun setRawPreviewLensShadingCorrectionEnabled(enabled: Boolean) {
        rawPreviewLensShadingCorrectionEnabled = enabled
    }

    private fun reconfigureRawPreviewStreamIfNeeded(): Boolean {
        val state = _state.value
        if (sessionRawPreviewStream == requestedRawPreviewStream || captureSession == null ||
            !state.isProfessionalMode || ultraHighResolutionAttempt != null || !isRawCaptureReader(imageReader)
        ) return false
        if (isRawPreviewInterruptedByCapture()) {
            cameraHandler?.let { handler ->
                handler.removeCallbacks(applyRawPreviewStream)
                handler.postDelayed(applyRawPreviewStream, RAW_PREVIEW_FALLBACK_RETRY_MS)
            }
            return false
        }
        PLog.i(TAG, "Changing professional preview stream: $sessionRawPreviewStream -> $requestedRawPreviewStream")
        createPreviewSession(openGeneration = cameraOpenGeneration)
        return true
    }

    fun setRawMinShutterSpeedNs(value: Long) {
        val resolvedValue = value.coerceAtLeast(0L)
        _state.update { s -> s.copy(rawMinShutterSpeedNs = resolvedValue) }
        PLog.d(TAG, "RAW 最低快门速度: $resolvedValue ns")
    }

    /**
     * 设置虚化模拟光圈大小
     */
    fun setAperture(value: Float) {
        _state.update { s -> s.copy(virtualAperture = value) }
        PLog.d(TAG, "设置虚拟光圈: $value")
    }

    fun setPortraitMode(enabled: Boolean) {
        _state.update { s -> s.copy(isPortraitMode = enabled) }
    }

    /**
     * 启用/禁用虚拟光圈控制
     */
    fun setVirtualApertureEnabled(enabled: Boolean) {
        _state.update { s -> s.copy(isVirtualApertureEnabled = enabled) }
        PLog.d(TAG, "虚拟光圈开关: $enabled")
    }

    /**
     * 获取当前摄像头 ID
     */
    fun getCurrentCameraId(): String {
        return _state.value.currentCameraId
    }

    /** 获取传感器方向（供外部 YUV 处理使用） */
    fun getSensorOrientation(): Int {
        return cachedSensorOrientation
    }

    /**
     * 获取镜头朝向
     */
    fun getLensFacing(): Int {
        return cachedLensFacing
    }

    /**
     * 获取最后一次拍摄结果（用于异步获取 EXIF 信息）
     */
    fun getLastCaptureResult(): CaptureResult? {
        return lastCaptureResult
    }

// ==================== 镜头切换 ====================

    /**
     * 获取所有后置摄像头
     */
    fun getBackCameras(): List<CameraInfo> {
        return _state.value.availableCameras.filter {
            it.lensFacing == CameraCharacteristics.LENS_FACING_BACK
        }
    }

    /**
     * 切换摄像头（前后置切换）
     */
    fun switchCamera() {
        val currentLensType = _state.value.currentLensType

        val nextLensType = if (currentLensType == LensType.FRONT) {
            LensType.BACK_MAIN
        } else {
            LensType.FRONT
        }

        switchToLens(nextLensType)
    }

    /**
     * 切换到指定的镜头类型
     */
    fun switchToLens(lensType: LensType) {
        val cameras = _state.value.availableCameras
        val currentLensType = _state.value.currentLensType

        if (currentLensType == lensType) return

        val targetCamera = cameras.find { it.lensType == lensType }

        targetCamera?.let { cam ->
            PLog.d(TAG, "Switching to lens: $lensType, cameraId: ${cam.cameraId}")
            selectCamera(cam)
        } ?: PLog.w(TAG, "Camera with lens type $lensType not found")
    }

    /**
     * 切换到指定的相机 ID
     */
    fun switchToCameraId(cameraId: String) {
        val cameras = _state.value.availableCameras
        val targetCamera = cameras.find { it.cameraId == cameraId }

        targetCamera?.let { cam ->
            PLog.d(TAG, "Switching to camera ID: $cameraId")
            selectCamera(cam)
        } ?: PLog.w(TAG, "Camera with ID $cameraId not found")
    }

    private fun selectCamera(camera: CameraInfo) {
        _state.update { state ->
            val selected = if (state.currentCameraId == camera.cameraId) state else state.withoutPhysicalAperture()
            selected.copy(currentCameraId = camera.cameraId, currentLensType = camera.lensType, zoomRatio = 1f)
        }
    }

    private fun CameraState.withoutPhysicalAperture(): CameraState = copy(
        physicalAperture = null,
        availableApertures = emptyList(),
        requestedPhysicalAperture = null,
    )

// ==================== 曝光控制 ====================

    fun setPhysicalAperture(aperture: Float) = changePhysicalAperture { aperture }

    fun setPhysicalApertureAuto(enabled: Boolean) = changePhysicalAperture { state ->
        if (enabled) {
            null
        } else {
            state.requestedPhysicalAperture ?: state.availableApertures.minByOrNull { aperture ->
                abs(aperture - (state.physicalAperture ?: aperture))
            }
        }
    }

    private fun changePhysicalAperture(select: (CameraState) -> Float?) {
        val handler = cameraHandler ?: return
        if (Looper.myLooper() != handler.looper) {
            handler.post { changePhysicalAperture(select) }
            return
        }
        val state = _state.value
        if (apertureSelectedCameraId != state.currentCameraId || !state.isApertureAdjustable) return
        val aperture = select(state)
        if (aperture == state.requestedPhysicalAperture ||
            (aperture != null && aperture !in state.availableApertures)
        ) return

        val previousAperture = state.requestedPhysicalAperture ?: state.physicalAperture
        val exposureBias = if (!state.isIsoAuto && !state.isShutterSpeedAuto &&
            aperture != null && previousAperture != null
        ) {
            state.exposureBias + (2.0 * ln(previousAperture.toDouble() / aperture) / ln(2.0)).toFloat()
        } else {
            state.exposureCompensation * state.getExposureCompensationStep()
        }
        rememberPhysicalAperture(aperture)
        _state.update {
            if (it.currentCameraId != state.currentCameraId) return@update it
            it.copy(
                requestedPhysicalAperture = aperture,
                exposureBias = exposureBias,
            ).withAperturePriorityShutterLimit()
        }
        PLog.d(TAG, "Aperture selected: camera=$apertureCameraId, requested=$aperture, actual=${state.physicalAperture}")
        updatePreviewExposureAndFlash()
    }

    private fun rememberPhysicalAperture(aperture: Float?) {
        val cameraId = apertureCameraId ?: return
        if (aperture != null) {
            requestedAperturesByCamera[cameraId] = aperture
        } else {
            requestedAperturesByCamera.remove(cameraId)
            previewRequestBuilder?.let { builder ->
                lensAperture.control?.clearFrom(builder, defaultPreviewAperture)
                applyCustomVendorCaptureRequestKeys(builder, isCapture = false)
            }
        }
    }

    private fun updatePreviewExposureAndFlash() {
        val builder = previewRequestBuilder ?: return
        val state = _state.value
        applyExposureSettings(builder, state, isCapture = false)
        applyFlashSettings(builder, state, isCapture = false, useStillFlashTrigger = false)
        updatePreview()
    }

    /** Serialize user changes and their snapshots with the asynchronous focus controls. */
    fun updateUserCaptureSettings(
        update: Camera2Controller.() -> Unit,
        onUpdated: (CustomCaptureSettings) -> Unit,
    ) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { updateUserCaptureSettings(update, onUpdated) }
            return
        }
        update(this)
        val settings = snapshotCustomCaptureSettings()
        if (retainCaptureSettingsEnabled) {
            retainedCaptureSettings = settings
            onUpdated(settings)
        }
    }

    fun setCaptureSettingsRetention(
        enabled: Boolean,
        savedSettings: CustomCaptureSettings? = null,
        onConfigured: ((CustomCaptureSettings?) -> Unit)? = null,
    ) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { setCaptureSettingsRetention(enabled, savedSettings, onConfigured) }
            return
        }
        retainCaptureSettingsEnabled = enabled
        retainedCaptureSettings = if (enabled) savedSettings ?: snapshotCustomCaptureSettings() else null
        if (!enabled) pendingRetainedAwbTemperature = null
        onConfigured?.invoke(retainedCaptureSettings)
    }

    private fun snapshotCustomCaptureSettings(): CustomCaptureSettings {
        val current = _state.value
        return CustomCaptureSettings.fromState(current).copy(
            // Preserve the mode to return to when hyperfocal focus is turned off.
            isAutoFocus = focusModeBeforeHyperfocal ?: current.isAutoFocus,
            focusDistance = focusDistanceBeforeHyperfocal ?: current.focusDistance,
            awbMode = if (pendingRetainedAwbTemperature != null) {
                CameraMetadata.CONTROL_AWB_MODE_OFF
            } else current.awbMode,
            awbTemperature = pendingRetainedAwbTemperature ?: current.awbTemperature,
        )
    }

    /** Apply after lens capabilities are loaded, before constructing the first preview request. */
    private fun applyRetainedCaptureSettings() {
        val settings = retainedCaptureSettings ?: return
        val current = _state.value
        val evStep = current.getExposureCompensationStep()
        val evRange = current.getExposureCompensationRange()
        val compensation = if (evStep > 0f) {
            (settings.exposureCompensationEv / evStep).roundToInt()
                .coerceIn(evRange.lower, evRange.upper)
        } else 0
        val isoAuto = settings.isIsoAuto || !supportsManualSensorExposure
        val shutterAuto = settings.isShutterSpeedAuto || !supportsManualSensorExposure
        val isoRange = current.getIsoRange()
        val restoredIso = settings.iso.coerceIn(isoRange.lower, isoRange.upper)
        val restoredShutter = coerceManualShutterSpeed(current, settings.shutterSpeedNs)
        val manualExposureAdjustment = if (!isoAuto && !shutterAuto) {
            (ln(restoredIso.toDouble() / settings.iso) +
                ln(restoredShutter.toDouble() / settings.shutterSpeedNs)) / ln(2.0)
        } else 0.0
        _state.update { s -> s.copy(
            exposureCompensation = compensation,
            exposureBias = if (isoAuto || shutterAuto) {
                compensation * evStep
            } else settings.exposureBiasEv + manualExposureAdjustment.toFloat(),
            isIsoAuto = isoAuto,
            iso = restoredIso,
            isShutterSpeedAuto = shutterAuto,
            shutterSpeed = restoredShutter,
        ) }
        setAutoFocus(settings.isAutoFocus || current.minimumFocusDistance <= 0f)
        if (!settings.isAutoFocus) setFocusDistance(settings.focusDistance)
        if (settings.isHyperfocalFocusEnabled) setHyperfocalFocusEnabled(true)

        if (settings.awbMode == CameraMetadata.CONTROL_AWB_MODE_OFF) {
            setAwbMode(CameraMetadata.CONTROL_AWB_MODE_AUTO)
            if (!usesSensorCalibratedWhiteBalance() && cctWhiteBalanceRange != null) {
                setAwbTemperature(settings.awbTemperature)
            } else {
                pendingRetainedAwbTemperature = settings.awbTemperature
            }
        } else {
            setAwbMode(settings.awbMode)
        }
        PLog.d(TAG, "Restored custom capture settings for camera=${current.currentCameraId}: $settings")
    }

    /**
     * 设置曝光补偿
     */
    fun setExposureCompensation(value: Int) {
        val range = _state.value.getExposureCompensationRange()
        val evStep = _state.value.getExposureCompensationStep()
        val clampedValue = value.coerceIn(range.lower, range.upper)
        val exposureBias = clampedValue * evStep
        _state.update { s -> s.copy(exposureCompensation = clampedValue, exposureBias = exposureBias) }

        previewRequestBuilder?.apply {
            // 使用统一的曝光设置方法，确保与闪光灯模式正确配合
            applyExposureSettings(this, _state.value, false)
            updatePreview()
        }
    }

    /**
     * 设置 ISO
     */
    fun setIso(value: Int) {
        val currentState = _state.value
        val range = currentState.getIsoRange()
        val clampedValue = value.coerceIn(range.lower, range.upper)

        val evStep = currentState.getExposureCompensationStep()
        val sliderBias = currentState.exposureCompensation * evStep
        // 只有当两者都是手动时，才需要计算并叠加曝光偏移
        val isFullManual = !currentState.isShutterSpeedAuto

        val newBias = if (isFullManual) {
            val deltaEv = if (currentState.iso > 0) {
                ln(clampedValue.toDouble() / currentState.iso.toDouble()) / ln(2.0)
            } else 0.0
            currentState.exposureBias + deltaEv.toFloat()
        } else {
            sliderBias
        }

        _state.update { s -> s.copy(
            iso = clampedValue,
            isIsoAuto = false,
            exposureBias = newBias
        ) }

        previewRequestBuilder?.apply {
            applyExposureSettings(this, _state.value, false)
            updatePreview()
        }
    }

    /**
     * 设置快门速度
     *
     * 注意：照片预览会限制最大曝光时间为 1/15 秒，视频模式限制为 1/6 秒
     * 照片拍摄请求会使用完整的用户设置
     */
    fun setShutterSpeed(value: Long) {
        val currentState = _state.value
        val clampedValue = coerceManualShutterSpeed(currentState, value)

        val evStep = currentState.getExposureCompensationStep()
        val sliderBias = currentState.exposureCompensation * evStep
        // 只有当两者都是手动时，才需要计算并叠加曝光偏移
        val isFullManual = !currentState.isIsoAuto

        val newBias = if (isFullManual) {
            val deltaEv = if (currentState.shutterSpeed > 0) {
                ln(clampedValue.toDouble() / currentState.shutterSpeed.toDouble()) / ln(2.0)
            } else 0.0
            currentState.exposureBias + deltaEv.toFloat()
        } else {
            sliderBias
        }

        _state.update { s -> s.copy(
            shutterSpeed = clampedValue,
            isShutterSpeedAuto = false,
            exposureBias = newBias
        ) }

        previewRequestBuilder?.apply {
            applyExposureSettings(this, _state.value, false)
            updatePreview()
        }
    }

    /* ... flash mode ... */

    fun setFlashMode(value: Int) {
        _state.update { s -> s.copy(flashMode = value) }
        syncZslStream("flash mode: $value")

        previewRequestBuilder?.apply {
            // 预览不发送预闪触发器；支持 ON_ALWAYS_FLASH 时由 AE 模式保留闪光会话配置，
            // 实际闪光仍只由静态拍摄/预闪序列触发。
            applyBaseCameraSettings(this, isCapture = false)
            setAePrecaptureTriggerIfSupported(
                this,
                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE,
            )
            updatePreview()
        }
    }

    /**
     * 设置自动曝光模式 (Legacy / Global)
     */
    fun setAutoExposure(enabled: Boolean) {
        val currentState = _state.value
        val evStep = currentState.getExposureCompensationStep()
        val sliderBias = currentState.exposureCompensation * evStep

        if (enabled && !currentState.isApertureAuto && apertureSelectedCameraId == currentState.currentCameraId) {
            rememberPhysicalAperture(null)
        }
        _state.update { s -> s.copy(
            isIsoAuto = enabled,
            isShutterSpeedAuto = enabled,
            requestedPhysicalAperture = currentState.requestedPhysicalAperture.takeUnless { enabled },
            exposureBias = if (enabled) sliderBias else currentState.exposureBias
        ) }
        updatePreviewExposureAndFlash()
    }

    /**
     * 设置 ISO 自动模式
     */
    fun setIsoAuto(enabled: Boolean) {
        val currentState = _state.value
        val evStep = currentState.getExposureCompensationStep()
        val sliderBias = currentState.exposureCompensation * evStep

        // 只要 ISO 变成自动，或者快门已经是自动，都属于自动/半自动模式，重置偏移量
        val isAutoOrSemi = enabled || currentState.isShutterSpeedAuto
        val exposureBias = if (isAutoOrSemi) sliderBias else currentState.exposureBias

        _state.update { s -> s.copy(
            isIsoAuto = enabled,
            exposureBias = exposureBias
        ).withAperturePriorityShutterLimit() }
        previewRequestBuilder?.apply {
            applyExposureSettings(this, _state.value, false)
            updatePreview()
        }
    }

    /**
     * 设置快门自动模式
     */
    fun setShutterSpeedAuto(enabled: Boolean) {
        val currentState = _state.value
        val evStep = currentState.getExposureCompensationStep()
        val sliderBias = currentState.exposureCompensation * evStep

        // 只要快门变成自动，或者 ISO 已经是自动，都属于自动/半自动模式，重置偏移量
        val isAutoOrSemi = enabled || currentState.isIsoAuto
        val exposureBias = if (isAutoOrSemi) sliderBias else currentState.exposureBias

        _state.update { s -> s.copy(
            isShutterSpeedAuto = enabled,
            exposureBias = exposureBias
        ).withAperturePriorityShutterLimit() }
        previewRequestBuilder?.apply {
            applyExposureSettings(this, _state.value, false)
            updatePreview()
        }
    }

    fun setAwbMode(mode: Int) {
        pendingRetainedAwbTemperature = null
        if (mode == CameraMetadata.CONTROL_AWB_MODE_OFF) {
            val state = _state.value
            if (state.awbMode != CameraMetadata.CONTROL_AWB_MODE_OFF) {
                setAwbTemperature(state.actualAwbTemperature ?: state.awbTemperature)
            }
            return
        }

        val normalizedMode = mode.takeIf { availableAwbModes.isEmpty() || it in availableAwbModes }
            ?: CameraMetadata.CONTROL_AWB_MODE_AUTO
        if (_state.value.awbMode == normalizedMode) return
        latestAutoWhiteBalanceReference = null
        val range = whiteBalanceTemperatureRange(useMatrix = false)
        _state.update {
            it.copy(
                awbMode = normalizedMode,
                manualWhiteBalanceMatrix = null,
                actualAwbTemperature = null,
                actualAwbTint = null,
                actualAwbGains = null,
                canAdjustWhiteBalance = canAdjustManualWhiteBalance(),
                awbTemperatureMin = range.lower,
                awbTemperatureMax = range.upper,
            )
        }
        updatePreviewWhiteBalance()
    }

    fun setAwbTemperature(kelvin: Int) {
        val state = _state.value
        val reference = latestAutoWhiteBalanceReference
        if (reference == null && cctWhiteBalanceRange == null) return
        val range = whiteBalanceTemperatureRange(useMatrix = reference != null)
        val temperature = kelvin.coerceIn(range.lower, range.upper)
        val matrix = if (reference != null) {
            val gains = whiteBalanceCalibration?.changeTemperature(
                reference.correction.gains, reference.kelvin, temperature,
            ) ?: return
            reference.correction.copy(gains = gains)
        } else null
        pendingRetainedAwbTemperature = null
        if (state.awbMode == CameraMetadata.CONTROL_AWB_MODE_OFF &&
            state.awbTemperature == temperature && state.manualWhiteBalanceMatrix == matrix
        ) return

        _state.update {
            it.copy(
                awbMode = CameraMetadata.CONTROL_AWB_MODE_OFF,
                awbTemperature = temperature,
                manualWhiteBalanceMatrix = matrix,
                actualAwbTemperature = null,
                actualAwbTint = null,
                actualAwbGains = null,
                canAdjustWhiteBalance = true,
                awbTemperatureMin = range.lower,
                awbTemperatureMax = range.upper,
            )
        }
        if (state.awbMode != CameraMetadata.CONTROL_AWB_MODE_OFF && reference != null) {
            PLog.d(
                TAG,
                "Manual white balance reference: camera=$whiteBalanceCameraId, ${reference.kelvin}K, " +
                    "gains=${reference.correction.gains}, transform=${reference.correction.transform}",
            )
        }
        val path = if (matrix != null) "gains=${matrix.gains}" else "Camera2 CCT"
        PLog.d(TAG, "White balance: ${temperature}K ($path)")
        updatePreviewWhiteBalance()
    }

    private fun updatePreviewWhiteBalance() {
        val builder = previewRequestBuilder ?: return
        applyWhiteBalanceSettings(builder, _state.value, isCapture = false)
        updatePreview()
    }

    /**
     * 设置测光模式
     */
    fun setMeteringMode(mode: MeteringMode) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { setMeteringMode(mode) }
            return
        }
        _state.update { s -> s.copy(meteringMode = mode, meteringPoint = null) }
        if (mode == MeteringMode.HIGHLIGHT_PRIORITY) {
            highlightPointInitialized = false
            lastSentHighlightPointX = -1f
            lastSentHighlightPointY = -1f
        }
        applyMeteringRegions()
        updatePreview()
        PLog.d(TAG, "测光模式: $mode")
    }

    fun setRawAdaptiveMeteringEnabled(enabled: Boolean) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { setRawAdaptiveMeteringEnabled(enabled) }
            return
        }
        _state.update { it.copy(rawAdaptiveMeteringEnabled = enabled) }
        if (clearUnavailableMeteringPoint()) updatePreview()
    }

    private fun clearUnavailableMeteringPoint(): Boolean {
        val state = _state.value
        if (state.meteringPoint == null || state.canSetMeteringPoint) return false
        _state.update { it.copy(meteringPoint = null) }
        applyMeteringRegions()
        return true
    }

    /**
     * 更新高光区域坐标（由 GL 测光回调调用）
     * 使用 EMA 平滑防止 AE 频繁跳动
     */
    fun updateHighlightPoint(x: Float, y: Float) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { updateHighlightPoint(x, y) }
            return
        }
        highlightPointX = x
        highlightPointY = y
        if (!highlightPointInitialized) {
            highlightPointSmoothedX = x
            highlightPointSmoothedY = y
            highlightPointInitialized = true
        } else {
            val alpha = 0.1 // 降低平滑系数，增加稳定性
            highlightPointSmoothedX = (alpha * x + (1 - alpha) * highlightPointSmoothedX).toFloat()
            highlightPointSmoothedY = (alpha * y + (1 - alpha) * highlightPointSmoothedY).toFloat()
        }
        val state = _state.value
        if (state.effectiveMeteringMode == MeteringMode.HIGHLIGHT_PRIORITY &&
            state.meteringReferencePoint == null && currentEyeMeteringRequest() == null
        ) {
            // 计算当前平滑点与上次发送点的位移距离
            val dist = hypot(
                highlightPointSmoothedX.toDouble() - lastSentHighlightPointX,
                highlightPointSmoothedY.toDouble() - lastSentHighlightPointY
            )

            // 只有位移超过 8% (0.08) 或者这是初始化后的第一帧，才更新测光区域并触发预览
            // 这样可以避免微小的坐标抖动导致 AE 系统频繁重算测光
            if (dist > 0.08 || lastSentHighlightPointX < 0) {
                applyMeteringRegions()
                updatePreview()
            }
        }
    }

    /** 使用已确认的眼部位置更新当前模式的 AE 区域。 */
    private fun applyMeteringRegions(updateHardware: Boolean = true) {
        val builder = previewRequestBuilder ?: return
        val currentState = _state.value
        val eyeRequest = currentEyeMeteringRequest()
        val eyeMapping = eyeRequest?.mapping
        val eyePoint = eyeRequest?.viewPoint
        if (currentState.eyeMeteringPoint != eyePoint) {
            _state.update { it.copy(eyeMeteringPoint = eyePoint) }
        }
        val mode = if (eyeMapping != null) currentState.meteringMode else currentState.effectiveMeteringMode
        val explicitPoint = currentState.meteringReferencePoint
        val target = when {
            eyeMapping != null -> RawMeteringTarget.EYE
            currentState.meteringPoint != null -> RawMeteringTarget.INDEPENDENT
            mode == MeteringMode.AVERAGE -> RawMeteringTarget.CENTER
            // Centre-weighted stays centred; a tap only focuses.
            explicitPoint != null && mode != MeteringMode.CENTER_WEIGHTED -> RawMeteringTarget.TOUCH
            mode == MeteringMode.SYSTEM_DEFAULT -> RawMeteringTarget.DEFAULT
            mode == MeteringMode.HIGHLIGHT_PRIORITY && highlightPointInitialized -> RawMeteringTarget.HIGHLIGHT
            else -> RawMeteringTarget.CENTER
        }
        previewRawMeteringRequest = RawMeteringRequest(mode, target)
        if (mode == MeteringMode.SYSTEM_DEFAULT && target != RawMeteringTarget.EYE && updateHardware) {
            clearCustomAeRegions(builder)
        }
        if (target == RawMeteringTarget.DEFAULT) return
        try {
            val point = when (target) {
                RawMeteringTarget.HIGHLIGHT -> highlightPointSmoothedX to highlightPointSmoothedY
                RawMeteringTarget.TOUCH, RawMeteringTarget.INDEPENDENT -> explicitPoint
                else -> null
            } ?: (0.5f to 0.5f)
            val mapping = eyeMapping
                ?: mapPreviewMeteringPoint(point.first, point.second, pointMeteringViewAspectRatio)
                ?: return
            val rect = when (mode) {
                MeteringMode.AVERAGE -> if (target == RawMeteringTarget.EYE) {
                    val visible = mapping.visibleRegion
                    val left = mapping.centerX - visible.width / 2
                    val top = mapping.centerY - visible.height / 2
                    CameraCoordinateRect(left, top, left + visible.width, top + visible.height).intersect(visible)
                } else mapping.visibleRegion
                MeteringMode.SPOT -> PreviewMeteringMapper.buildCenteredRegion(mapping, SPOT_AE_REGION_FRACTION)
                MeteringMode.CENTER_WEIGHTED -> PreviewMeteringMapper.buildCenteredRegion(mapping, CENTER_WEIGHTED_AE_REGION_FRACTION)
                MeteringMode.HIGHLIGHT_PRIORITY -> PreviewMeteringMapper.buildCenteredRegion(mapping, HIGHLIGHT_AE_REGION_FRACTION)
                MeteringMode.SYSTEM_DEFAULT -> if (target == RawMeteringTarget.EYE) {
                    PreviewMeteringMapper.buildCenteredRegion(mapping, CENTER_WEIGHTED_AE_REGION_FRACTION)
                } else null
            }
            val active = mapping.activeArray
            previewRawMeteringRequest = RawMeteringRequest(
                mode = mode,
                target = target,
                area = rect?.let {
                    CameraCoordinateRect(it.left - active.left, it.top - active.top,
                        it.right - active.left, it.bottom - active.top)
                },
                centerX = mapping.centerX - active.left,
                centerY = mapping.centerY - active.top,
                coordinateWidth = active.width,
                coordinateHeight = active.height,
            )
            if (updateHardware && rect != null && maxAeRegions > 0) {
                builder.set(
                    CaptureRequest.CONTROL_AE_REGIONS,
                    arrayOf(MeteringRectangle(rect.toAndroidRect(), MeteringRectangle.METERING_WEIGHT_MAX)),
                )
            }
            if (target == RawMeteringTarget.HIGHLIGHT) {
                lastSentHighlightPointX = highlightPointSmoothedX
                lastSentHighlightPointY = highlightPointSmoothedY
            }
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to apply metering regions", e)
        }
    }

    // AF 和 AE 共享预览裁切、前摄镜像和变焦坐标映射。
    private fun mapPreviewMeteringPoint(
        normX: Float,
        normY: Float,
        previewViewAspectRatio: Float?,
    ): PreviewMeteringMapping? {
        val builder = previewRequestBuilder ?: return null
        val openCameraId = getActiveOpenCameraId().takeIf { it.isNotEmpty() } ?: return null
        val characteristics = resolveZoomRequestCharacteristics(openCameraId)
        val activeRect = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
        val zoomRatioRange = characteristics.readMetadataOrNull(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        val zoomMode = if (shouldUseControlZoomRatio(zoomRatioRange)) {
            PreviewMeteringZoomMode.POST_ZOOM_ACTIVE_ARRAY
        } else {
            PreviewMeteringZoomMode.SCALER_CROP_REGION
        }
        val requestedScalerCrop = if (zoomMode == PreviewMeteringZoomMode.SCALER_CROP_REGION) {
            builder.get(CaptureRequest.SCALER_CROP_REGION) ?: if (
                Xiaomi17UltraOpticalZoom.matches(openCameraId) &&
                Xiaomi17UltraOpticalZoom.hasFocalLengthRequest(builder)
            ) activeRect else buildCenteredCropRegion(activeRect, _state.value.zoomRatio)
        } else {
            null
        }
        val opticallyInverted = isFrameOpticallyInverted(0L)
        return PreviewMeteringMapper.mapPoint(
            normalizedX = if (opticallyInverted) 1f - normX else normX,
            normalizedY = if (opticallyInverted) 1f - normY else normY,
            activeArray = activeRect.toCameraCoordinateRect(),
            scalerCropRegion = requestedScalerCrop?.toCameraCoordinateRect(),
            zoomMode = zoomMode,
            previewViewAspectRatio = previewViewAspectRatio?.takeIf { it.isFinite() && it > 0f }
                ?: _state.value.getPreviewAspectRatio(),
            sensorOrientationDegrees = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION)
                ?: getSensorOrientation(),
            isFrontFacing = (characteristics.get(CameraCharacteristics.LENS_FACING) ?: getLensFacing()) ==
                CameraCharacteristics.LENS_FACING_FRONT,
        )
    }

    /** 拖动测光圈仅更新 AE，保留原有 AF 区域与镜头位置。 */
    fun moveMeteringPoint(normX: Float, normY: Float, viewAspectRatio: Float) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { moveMeteringPoint(normX, normY, viewAspectRatio) }
            return
        }
        val currentState = _state.value
        if (!normX.isFinite() || !normY.isFinite() || !viewAspectRatio.isFinite() || viewAspectRatio <= 0f) return
        if (isCaptureFocusFrozen || currentState.isCapturing || !currentState.canSetMeteringPoint) return
        if (previewRequestBuilder == null) return
        if (currentState.isAutoFocus && (currentState.focusPoint == null ||
                currentState.focusPointSource != FocusPointSource.MANUAL)) return
        val point = normX.coerceIn(0f, 1f) to normY.coerceIn(0f, 1f)
        pointMeteringViewAspectRatio = viewAspectRatio
        _state.update { s -> s.copy(meteringPoint = point) }
        if (currentState.meteringPoint == null) {
            PLog.d(TAG, "Separate metering point: focus=${currentState.focusPoint} metering=$point")
        }
        applyMeteringRegions()
        updatePreview()
    }

    fun mergeMeteringPoint() {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { mergeMeteringPoint() }
            return
        }
        val currentState = _state.value
        if (isCaptureFocusFrozen || currentState.isCapturing || currentState.meteringPoint == null) return
        _state.update { s -> s.copy(meteringPoint = null) }
        applyMeteringRegions()
        updatePreview()
        PLog.d(TAG, "Merge metering point into focus=${currentState.focusPoint}")
    }

    private fun clearCustomAeRegions(builder: CaptureRequest.Builder) {
        builder.set(CaptureRequest.CONTROL_AE_REGIONS, null)
    }

    private fun clearCustomAfRegions(builder: CaptureRequest.Builder) {
        builder.set(CaptureRequest.CONTROL_AF_REGIONS, null)
    }

    /**
     * 更新预览
     */
    private fun updatePreview() {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            if (!previewUpdateScheduled.compareAndSet(false, true)) return
            handler.post {
                previewUpdateScheduled.set(false)
                updatePreview()
            }
            return
        }

        // Flash preparation owns repeating requests until the sequence is finished.
        // Parameter setters may update the preview builder; apply them when restoring preview.
        if (stillFlashCaptureState != null || activeMultiFrameTorchWarmupGeneration != 0L) return

        // 检查相机和会话是否仍然有效，避免在相机关闭后的回调中调用 setRepeatingRequest。
        val device = cameraDevice
        val session = captureSession
        val builder = previewRequestBuilder

        if (device == null || session == null || builder == null) {
            PLog.v(TAG, "updatePreview: camera not ready (device=$device, session=$session, builder=$builder)")
            return
        }

        try {
            applyPhysicalApertureSettings(builder, _state.value)
            applyFrozenCaptureFocus(builder)
            applyLaserKey(builder)
            submitRegularPreviewRequest(session, builder)
        } catch (e: CameraAccessException) {
            PLog.e(TAG, "Failed to update preview", e)
        } catch (e: IllegalStateException) {
            // 相机已关闭或处于错误状态
            PLog.w(TAG, "Failed to update preview - camera closed or in error state", e)
        } catch (e: IllegalArgumentException) {
            PLog.w(TAG, "Failed to update preview - request settings error", e)
        }
    }

// ==================== 变焦控制 ====================

    /**
     * 设置变焦倍数
     * 注意：优先使用 Camera2 CONTROL_ZOOM_RATIO；设备不支持时才回退到 SCALER_CROP_REGION。
     */
    fun setZoomRatio(ratio: Float) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post {
                setZoomRatio(ratio)
            }
            return
        }
        val requestedRatio = sanitizeZoomRatio(ratio)
        val requestedState = _state.updateAndGet { it.copy(zoomRatio = requestedRatio) }
        val builder = previewRequestBuilder ?: return
        val openCameraId = activeOpenCameraId.takeIf { it.isNotEmpty() } ?: return
        val camera = requestedState.getCurrentCameraInfo()
        if ((Xiaomi17UltraOpticalZoom.supports(camera) || Xiaomi17UltraOpticalZoom.matches(openCameraId)) &&
            camera != null && camera.getOpenCameraId() != openCameraId
        ) return

        try {
            val characteristics = resolveZoomRequestCharacteristics(openCameraId)
            val zoomRatioRange = characteristics.readMetadataOrNull(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            val clampedRatio = clampZoomRatio(requestedRatio, camera, characteristics, zoomRatioRange)

            _state.update { s -> s.copy(zoomRatio = clampedRatio) }
            if (recreateSessionForPhysicalZoomIfNeeded(_state.value)) {
                PLog.d(TAG, "setZoomRatio: $ratio -> $clampedRatio (physical output session recreated)")
                return
            }

            val activeRect = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            applyZoomRequestSettings(
                builder = builder,
                camera = camera,
                zoomRatio = clampedRatio,
                activeRect = activeRect,
                zoomRatioRange = zoomRatioRange,
                resetCropAtUnitZoom = true
            )
            val updateMeteringRegion = _state.value.meteringPoint != null ||
                previewRawMeteringRequest?.target == RawMeteringTarget.EYE
            applyMeteringRegions(updateHardware = updateMeteringRegion)
            if (cameraDevice != null && captureSession != null) {
                updatePreview()
            }

            val zoomMode = if (shouldUseControlZoomRatio(zoomRatioRange)) {
                "CONTROL_ZOOM_RATIO"
            } else {
                "SCALER_CROP_REGION"
            }
            val applyTiming = if (captureSession == null) "builder-only" else "preview"
            PLog.d(TAG, "setZoomRatio: $ratio -> $clampedRatio ($zoomMode, $applyTiming)")

        } catch (e: Exception) {
            PLog.e(TAG, "Failed to set zoom", e)
        }
    }

    private fun sanitizeZoomRatio(ratio: Float): Float {
        return if (ratio.isFinite()) ratio.coerceAtLeast(0.01f) else 1f
    }

    private fun recreateSessionForPhysicalZoomIfNeeded(state: CameraState): Boolean {
        if (ultraHighResolutionAttempt != null) return false
        val desiredPhysicalCameraId = resolveOutputPhysicalCameraId(state)
        if (desiredPhysicalCameraId == activeOutputPhysicalCameraId) return false
        if (cameraDevice == null || previewSurface == null) return false

        PLog.i(
            TAG,
            "Recreating session for zoom physical output: " +
                    "old=$activeOutputPhysicalCameraId, new=$desiredPhysicalCameraId, " +
                    "targetZoom=${getTargetZoomRatioByMain(state, state.getCurrentCameraInfo())}"
        )

        activeOutputPhysicalCameraId = desiredPhysicalCameraId
        switchWhiteBalanceOutput(desiredPhysicalCameraId ?: getActiveOpenCameraId())
        refreshActiveFocusLimit()
        refreshHyperfocalFocusDistanceIfEnabled(updatePreview = false)
        safeCloseCaptureSession(captureSession, "physical zoom output changed")
        captureSession = null
        clearEnginePreviewSession()
        createPreviewSession(openGeneration = cameraOpenGeneration)
        return true
    }

    /**
     * 设置自动对焦开关
     */
    fun setAutoFocus(auto: Boolean) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { setAutoFocus(auto) }
            return
        }
        clearHyperfocalFocusMemory()
        clearPointFocusState()
        _state.update { s -> s.copy(
            isAutoFocus = auto,
            isHyperfocalFocusEnabled = false,
            hyperfocalDistanceMeters = 0f,
            isFocusLocked = false
        ) }
        if (!isCaptureFocusFrozen) {
            previewRequestBuilder?.apply {
                clearCustomAfRegions(this)
                applyFocusSettings(this, _state.value)
                applyMeteringRegions()
                updatePreview()
            }
        } else {
            PLog.d(TAG, "Auto-focus mode update deferred until multi-frame capture completes")
        }
    }

    /**
     * 设置对焦距离 (0.0 ~ minimumFocusDistance)
     */
    fun setFocusDistance(distance: Float) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { setFocusDistance(distance) }
            return
        }
        val minFocusDistance = _state.value.minimumFocusDistance
        if (minFocusDistance <= 0) return

        val clampedDistance = distance.coerceIn(0f, minFocusDistance)
        clearHyperfocalFocusMemory()
        _state.update { s -> s.copy(
            focusDistance = clampedDistance,
            isHyperfocalFocusEnabled = false,
            hyperfocalDistanceMeters = 0f,
            isFocusLocked = false
        ) }

        if (!_state.value.isAutoFocus && !isCaptureFocusFrozen) {
            previewRequestBuilder?.apply {
                applyFocusSettings(this, _state.value)
                updatePreview()
            }
        } else if (isCaptureFocusFrozen) {
            PLog.d(TAG, "Manual focus-distance update deferred until multi-frame capture completes")
        }
    }

    fun setHyperfocalFocusEnabled(enabled: Boolean) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { setHyperfocalFocusEnabled(enabled) }
            return
        }
        if (enabled) {
            applyHyperfocalFocus(storePreviousFocus = true, updatePreview = true)
        } else {
            restoreFocusBeforeHyperfocal(updatePreview = true)
        }
    }

    private fun refreshHyperfocalFocusDistanceIfEnabled(updatePreview: Boolean) {
        if (!_state.value.isHyperfocalFocusEnabled) return
        applyHyperfocalFocus(storePreviousFocus = false, updatePreview = updatePreview)
    }

    private fun applyHyperfocalFocus(
        storePreviousFocus: Boolean,
        updatePreview: Boolean
    ): Boolean {
        refreshActiveFocusLimit()

        val minFocusDistance = _state.value.minimumFocusDistance
        if (minFocusDistance <= 0f) {
            PLog.w(TAG, "Hyperfocal focus unavailable: manual focus is not supported")
            if (_state.value.isHyperfocalFocusEnabled) {
                restoreFocusBeforeHyperfocal(updatePreview = updatePreview)
            }
            return false
        }

        val result = calculateHyperfocalFocusResult()
        if (result == null) {
            PLog.w(TAG, "Hyperfocal focus unavailable: unable to resolve physical camera optics")
            if (_state.value.isHyperfocalFocusEnabled) {
                restoreFocusBeforeHyperfocal(updatePreview = updatePreview)
            }
            return false
        }

        if (storePreviousFocus && !_state.value.isHyperfocalFocusEnabled) {
            focusModeBeforeHyperfocal = _state.value.isAutoFocus
            focusDistanceBeforeHyperfocal = _state.value.focusDistance
        }

        val clampedFocusDistance = result.focusDistanceDiopters.coerceIn(0f, minFocusDistance)
        clearPointFocusState()
        _state.update { s -> s.copy(
            isAutoFocus = false,
            focusDistance = clampedFocusDistance,
            isHyperfocalFocusEnabled = true,
            hyperfocalDistanceMeters = result.distanceMeters,
            isFocusLocked = false
        ) }

        if (updatePreview && !isCaptureFocusFrozen) {
            previewRequestBuilder?.apply {
                clearCustomAfRegions(this)
                applyFocusSettings(this, _state.value)
                applyMeteringRegions()
                updatePreview()
            }
        }

        PLog.i(
            TAG,
            "Hyperfocal focus enabled: camera=${result.cameraId}, " +
                    "f=${result.focalLengthMm}mm, N=${result.aperture}, " +
                    "c=${result.circleOfConfusionMm}mm, H=${result.distanceMeters}m, " +
                    "focus=${clampedFocusDistance}D"
        )
        return true
    }

    private fun restoreFocusBeforeHyperfocal(updatePreview: Boolean) {
        val restoreAutoFocus = focusModeBeforeHyperfocal ?: true
        val restoreFocusDistance = focusDistanceBeforeHyperfocal
            ?.coerceIn(0f, _state.value.minimumFocusDistance.takeIf { it > 0f } ?: Float.MAX_VALUE)
            ?: _state.value.focusDistance

        clearHyperfocalFocusMemory()
        clearPointFocusState()
        _state.update { s -> s.copy(
            isAutoFocus = restoreAutoFocus,
            focusDistance = restoreFocusDistance,
            isHyperfocalFocusEnabled = false,
            hyperfocalDistanceMeters = 0f,
            isFocusLocked = false
        ) }

        if (updatePreview && !isCaptureFocusFrozen) {
            previewRequestBuilder?.apply {
                clearCustomAfRegions(this)
                applyFocusSettings(this, _state.value)
                applyMeteringRegions()
                updatePreview()
            }
        }

        PLog.i(TAG, "Hyperfocal focus disabled: restoreAutoFocus=$restoreAutoFocus")
    }

    private fun clearHyperfocalFocusMemory() {
        focusModeBeforeHyperfocal = null
        focusDistanceBeforeHyperfocal = null
    }

    private fun calculateHyperfocalFocusResult(): HyperfocalFocusResult? {
        val (cameraId, characteristics) = resolveActiveFocusCharacteristics() ?: return null

        val focalLengthMm = characteristics
            .get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.firstOrNull()
            ?.takeIf { it.isFinite() && it > 0f }
            ?: DEFAULT_HYPERFOCAL_FOCAL_LENGTH_MM

        val aperture = characteristics
            .get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
            ?.firstOrNull()
            ?.takeIf { it.isFinite() && it > 0f }
            ?: DEFAULT_HYPERFOCAL_APERTURE

        val physicalSize = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            ?: return null
        val diagonal = hypot(
            physicalSize.width.toDouble(),
            physicalSize.height.toDouble()
        )
        if (!diagonal.isFinite() || diagonal <= 0.0) return null

        val circleOfConfusionMm = (diagonal / HYPERFOCAL_COC_DIAGONAL_DIVISOR).toFloat()
        if (!circleOfConfusionMm.isFinite() || circleOfConfusionMm <= 0f) return null

        val hyperfocalDistanceMm =
            (focalLengthMm * focalLengthMm) / (aperture * circleOfConfusionMm) + focalLengthMm
        val hyperfocalDistanceMeters = hyperfocalDistanceMm / 1000f
        if (!hyperfocalDistanceMeters.isFinite() || hyperfocalDistanceMeters <= 0f) return null

        return HyperfocalFocusResult(
            cameraId = cameraId,
            focalLengthMm = focalLengthMm,
            aperture = aperture,
            circleOfConfusionMm = circleOfConfusionMm,
            distanceMeters = hyperfocalDistanceMeters,
            focusDistanceDiopters = 1f / hyperfocalDistanceMeters
        )
    }

// ==================== 对焦控制 ====================

    private fun logFocusTerminalResult(result: CaptureResult, afState: Int) {
        PLog.d(
            TAG,
            "Focus terminal: afState=$afState " +
                "source=${_state.value.focusPointSource} " +
                "afRegions=${result.get(CaptureResult.CONTROL_AF_REGIONS)?.contentToString()} " +
                "zoom=${result.get(CaptureResult.CONTROL_ZOOM_RATIO)} " +
                "crop=${result.get(CaptureResult.SCALER_CROP_REGION)} " +
                "lensDistance=${result.get(CaptureResult.LENS_FOCUS_DISTANCE)}"
        )
    }

    private fun recordFocusLockExposure(result: CaptureResult) {
        updateFocusLockSceneReference(result)
        sceneExposureReferencePending = true
        isFocusLockedWaitingForSceneChange = true
        focusLockSettleFrames = FOCUS_LOCK_SETTLE_FRAMES
        sceneChangeFrameCount = 0
    }

    private fun updateFocusLockSceneReference(result: CaptureResult) {
        focusLockedReferenceIso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
        focusLockedReferenceExposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
        focusLockedReferenceDistance = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f
    }

    /** [spot] keeps a separate metering point there instead of clearing it with the focus point. */
    private fun restoreContinuousAf(
        spot: Pair<Float, Float>? = null,
        spotViewAspectRatio: Float? = null,
        preserveMeteringPoint: Boolean = false,
    ) {
        if (isCaptureFocusFrozen) {
            PLog.d(TAG, "Continuous AF restore deferred while multi-frame focus is frozen")
            return
        }
        clearPointFocusState(spot, spotViewAspectRatio, preserveMeteringPoint)
        previewRequestBuilder?.apply {
            // 解锁触屏 AF 不能改变用户选择的手动对焦模式。
            applyFocusSettings(this, _state.value)
            clearCustomAfRegions(this)
            applySonySubjectKeys(this)
            applyMeteringRegions()
            updatePreview()
        }
    }

    fun unlockFocus() {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { unlockFocus() }
            return
        }
        if (deferWhileCapturing(::unlockFocus)) return
        PLog.d(TAG, "Unlock focus")
        restoreContinuousAf()
    }

    /**
     * Holds [action] until the still capture in progress has ended. An AF cancel or AF mode change sent during a
     * burst reaches the camera right after the burst's last request; the XZ1 Compact HAL then drops the RAW frame
     * still in flight, the capture sequence never completes, and the camera stays stuck until the camera service
     * restarts.
     */
    private fun deferWhileCapturing(action: () -> Unit): Boolean {
        if (activePhotoCapture == null) return false
        focusReleasesAfterCapture += action
        return true
    }

    private fun runFocusReleasesAfterCapture() {
        if (activePhotoCapture != null || focusReleasesAfterCapture.isEmpty()) return
        val actions = focusReleasesAfterCapture.toList()
        focusReleasesAfterCapture.clear()
        PLog.d(TAG, "Sending ${actions.size} focus release(s) held during the capture")
        actions.forEach { it() }
    }

    private fun clearPointFocusState(
        spot: Pair<Float, Float>? = null,
        spotViewAspectRatio: Float? = null,
        preserveMeteringPoint: Boolean = false,
    ) {
        if (!preserveMeteringPoint) pointMeteringViewAspectRatio = spotViewAspectRatio
        isFocusLockedWaitingForSceneChange = false
        sceneChangeFrameCount = 0
        focusLockedReferenceIso = 0
        focusLockedReferenceExposureNs = 0L
        focusLockedReferenceDistance = 0f
        focusLockSettleFrames = 0
        eyeTargetLastSeenElapsedMs = 0L
        pointAfTriggerPending = false
        previewEyeMeteringRequest = null
        _state.update { s -> s.copy(
            focusPoint = null,
            meteringPoint = spot ?: s.meteringPoint.takeIf { preserveMeteringPoint },
            eyeMeteringPoint = null,
            focusPointSource = FocusPointSource.MANUAL,
            isFocusLocked = false,
            isFocusing = false,
            focusSuccess = null
        ) }
        refreshUnavailableEyeMetering()
    }

    /**
     * 点击对焦
     */
    fun focusOnPoint(x: Float, y: Float, viewWidth: Int, viewHeight: Int, allowSubject: Boolean = true) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        // A tap on the current selection's mark clears it, back to automatic.
        val markHalf = TAP_MARK_HALF_DP * context.resources.displayMetrics.density
        fun onMark(point: Pair<Float, Float>?) =
            point != null && abs(point.first * viewWidth - x) <= markHalf && abs(point.second * viewHeight - y) <= markHalf
        val overlay = _subjectOverlay.value
        if (overlay.tracking && onMark(overlay.trackBox?.let { it.centerX to it.centerY } ?: overlay.trackStart)) {
            cameraHandler?.post { clearSelection("object") }
            return
        }
        if (_state.value.focusPointSource == FocusPointSource.MANUAL && onMark(_state.value.focusPoint)) {
            Log.i(SonySubjectKeys.LOG_TAG, "selection cleared (point)")
            unlockFocus()
            return
        }
        if (allowSubject && selectSubjectAt(x / viewWidth, y / viewHeight, viewWidth.toFloat() / viewHeight)) return
        focusOnNormalizedPoint(
            normX = x / viewWidth,
            normY = y / viewHeight,
            source = FocusPointSource.MANUAL,
            previewViewAspectRatio = viewWidth.toFloat() / viewHeight,
        )
    }

    // A half-pressed camera key holds focus and exposure, like a camera's shutter button with AE lock.
    private var shutterKeyHold = false

    fun setShutterKeyHold(held: Boolean) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { setShutterKeyHold(held) }
            return
        }
        if (!held && deferWhileCapturing { setShutterKeyHold(false) }) return
        shutterKeyHold = held
        if (held) {
            // A half-press locks focus on the subject: the tracked object (a driver that tracks during the lock keeps
            // following it) or the main face.
            if (trackingSinceMs > 0L) {
                if (sonyFeatures.trackingDuringLock) lockSubjectAf("object", subjectAfRegion)
            } else if (_state.value.focusPoint == null) {
                // A tap or eye point keeps its own lock.
                keptFaces.firstOrNull { it.id == mainFaceId }?.let { lockSubjectAf("face ${it.id}", it.sensor) }
            }
        } else {
            halfPressCheck?.let { cameraHandler?.removeCallbacks(it) }
            halfPressCheck = null
            // A search cancelled by the release has no outcome to wait for, so the laser stops reporting.
            halfPressOutcomePending = false
            afTriggerAwaited = false
            unparkLens()
            if (subjectAfLocked) {
                subjectAfLocked = false
                submitOneShot(
                    "half-press released: AF cancel",
                    set = { it.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL) },
                    reset = { it.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE) },
                )
            }
        }
        val aeLockAvailable = getActiveOpenCameraCharacteristics()
            ?.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true
        previewRequestBuilder?.apply {
            if (aeLockAvailable) set(CaptureRequest.CONTROL_AE_LOCK, held)
            updatePreview()
        }
        _state.update { s -> s.copy(
            shutterKeyHeld = held,
            exposureHeld = held && aeLockAvailable && _state.value.isAutoExposure,
        ) }
    }

    // The pending half-press search for a face: runs the centre lock if the app's detector does not answer in time.
    private var halfPressCheck: Runnable? = null
    private var halfPressOutcomePending = false

    /** AF START on the subject's region in continuous mode; exposure is held by the half-press itself. */
    private fun lockSubjectAf(kind: String, sensor: CameraCoordinateRect?) {
        val state = _state.value
        val visible = mapPreviewMeteringPoint(0.5f, 0.5f, null)?.visibleRegion
        val region = sensor?.let { visible?.let(it::intersect) ?: it }
        if (maxAfRegions <= 0 || !state.supportsPointAutoFocus || !state.isAutoFocus || eyeFocusOwnsAf || region == null) {
            Log.i(SonySubjectKeys.LOG_TAG, "half-press: $kind, exposure lock only")
            return
        }
        val builder = previewRequestBuilder ?: return
        subjectAfRegion = region
        subjectAfSentMs = SystemClock.elapsedRealtime()
        afKickPending = false
        halfPressOutcomePending = true
        afTriggerAwaited = true
        applySonySubjectKeys(builder)
        subjectAfLocked = submitOneShot(
            "half-press: $kind, AF start on $region",
            set = { it.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START) },
            reset = { it.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE) },
        )
        halfPressOutcomePending = subjectAfLocked
        afTriggerAwaited = subjectAfLocked
    }

    /**
     * A half-press with no subject: a face the camera reports now; else focus starts on the centre at once while the
     * app's detector looks for a face for up to 400 ms. A face found moves the lock onto it; otherwise the centre
     * lock stays and its mark appears. Call after [setShutterKeyHold].
     */
    fun halfPressFindFace() {
        val handler = cameraHandler ?: return
        if (Looper.myLooper() != handler.looper) {
            handler.post { halfPressFindFace() }
            return
        }
        if (!shutterKeyHold) return
        keptFaces.firstOrNull { it.id == mainFaceId }?.let {
            lockSubjectAf("face ${it.id}", it.sensor)
            return
        }
        // Fixed focus (the front camera): a face would only change exposure, which the half-press already holds.
        if (!_state.value.supportsPointAutoFocus) {
            lockCentre()
            return
        }
        val centre = mapPreviewMeteringPoint(0.5f, 0.5f, null)?.let {
            PreviewMeteringMapper.buildCenteredRegion(it, AF_REGION_WIDTH_FRACTION, AF_REGION_HEIGHT_FRACTION)
        }
        if (centre == null) {
            lockCentre()
            return
        }
        lockSubjectAf("centre (searching for a face)", centre)
        val fallback = Runnable {
            halfPressCheck = null
            showCentreMark()
        }
        halfPressCheck = fallback
        _faceCheckReason.value = "half"
        handler.postDelayed(fallback, HALF_PRESS_FACE_WAIT_MS)
    }

    /** No face after all: the centre lock already running shows its mark, as today's centre lock does. */
    private fun showCentreMark() {
        if (!shutterKeyHold) return
        Log.i(SonySubjectKeys.LOG_TAG, "half-press: centre")
        // isFocusing lets the usual AF result handling turn the mark green or blink it from the lock's state.
        _state.update { s -> s.copy(
            focusPoint = 0.5f to 0.5f,
            meteringPoint = null,
            focusPointSource = FocusPointSource.MANUAL,
            isFocusLocked = true,
            isFocusing = true,
            focusSuccess = null,
        ) }
    }

    private fun lockCentre() {
        if (!shutterKeyHold) return
        Log.i(SonySubjectKeys.LOG_TAG, "half-press: centre")
        focusOnNormalizedPoint(0.5f, 0.5f, FocusPointSource.MANUAL, lockFocus = true)
    }

    /** Focuses again on the tapped point (a half-press after a miss), keeping the exposure point as it is. */
    fun refocusTapPoint() {
        val point = _state.value.focusPoint?.takeIf { _state.value.focusPointSource == FocusPointSource.MANUAL } ?: return
        focusOnNormalizedPoint(
            normX = point.first,
            normY = point.second,
            source = FocusPointSource.MANUAL,
            previewViewAspectRatio = pointMeteringViewAspectRatio,
            preserveMeteringPoint = true,
        )
    }

    /** 拖动中更新 AF 区域，松手后扫描一次；整个过程保持独立 AE 区域。 */
    fun moveFocusPoint(normX: Float, normY: Float, viewAspectRatio: Float, finished: Boolean) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { moveFocusPoint(normX, normY, viewAspectRatio, finished) }
            return
        }
        val currentState = _state.value
        if (currentState.meteringPoint == null || currentState.focusPointSource != FocusPointSource.MANUAL) return
        if (!normX.isFinite() || !normY.isFinite() || !viewAspectRatio.isFinite() || viewAspectRatio <= 0f) return
        focusOnNormalizedPoint(
            normX = normX,
            normY = normY,
            source = FocusPointSource.MANUAL,
            lockFocus = currentState.isFocusLocked,
            previewViewAspectRatio = viewAspectRatio,
            preserveMeteringPoint = true,
            triggerFocus = finished,
        )
    }

    fun focusOnNormalizedPoint(
        normX: Float,
        normY: Float,
        source: FocusPointSource,
        lockFocus: Boolean = false,
        previewViewAspectRatio: Float? = null,
        preserveMeteringPoint: Boolean = false,
        triggerFocus: Boolean = true,
    ) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post {
                focusOnNormalizedPoint(
                    normX = normX,
                    normY = normY,
                    source = source,
                    lockFocus = lockFocus,
                    previewViewAspectRatio = previewViewAspectRatio,
                    preserveMeteringPoint = preserveMeteringPoint,
                    triggerFocus = triggerFocus,
                )
            }
            return
        }
        if (isCaptureFocusFrozen || _state.value.isCapturing) {
            PLog.d(TAG, "Ignoring focus update while capture focus is frozen")
            return
        }
        if (!_state.value.isAutoFocus) {
            if (source == FocusPointSource.MANUAL && !lockFocus && !preserveMeteringPoint && triggerFocus) {
                moveMeteringPoint(normX, normY, previewViewAspectRatio ?: _state.value.getPreviewAspectRatio())
            }
            return
        }
        if (
            source == FocusPointSource.EYE &&
            !_state.value.supportsPointAutoFocus
        ) {
            PLog.d(TAG, "Ignoring eye-focus AF trigger on a fixed-focus camera")
            return
        }
        if (
            source == FocusPointSource.EYE &&
            _state.value.focusPoint != null &&
            _state.value.focusPointSource == FocusPointSource.MANUAL
        ) {
            PLog.d(TAG, "Ignoring stale eye-focus update while manual point focus is active")
            return
        }
        val openCameraId = getActiveOpenCameraId()
        if (openCameraId.isEmpty()) return

        // 重置场景变化检测状态（新的对焦覆盖旧的）
        isFocusLockedWaitingForSceneChange = false
        sceneChangeFrameCount = 0

        try {
            val builder = previewRequestBuilder ?: return
            val previousEyeAfRegions = if (source == FocusPointSource.EYE && maxAfRegions > 0) {
                builder.get(CaptureRequest.CONTROL_AF_REGIONS)
            } else null
            val normalizedX = normX.coerceIn(0f, 1f)
            val normalizedY = normY.coerceIn(0f, 1f)
            val mapping = mapPreviewMeteringPoint(normalizedX, normalizedY, previewViewAspectRatio) ?: return
            if (source == FocusPointSource.MANUAL) {
                eyeTargetLastSeenElapsedMs = 0L
                previewEyeMeteringRequest = null
                if (!preserveMeteringPoint) pointMeteringViewAspectRatio = previewViewAspectRatio
            }

            // 存储UI坐标用于显示对焦框
            _state.update { s -> s.copy(
                focusPoint = Pair(normalizedX, normalizedY),
                meteringPoint = if (preserveMeteringPoint || source == FocusPointSource.EYE) {
                    _state.value.meteringPoint
                } else null,
                eyeMeteringPoint = _state.value.eyeMeteringPoint.takeIf { source == FocusPointSource.EYE },
                focusPointSource = source,
                isFocusLocked = lockFocus,
                isFocusing = triggerFocus,
                focusSuccess = null
            ) }
            // AF 区域保持为可见画面的 10%，避免 SCALER_CROP_REGION 变焦后区域相对画面膨胀。
            val afRect = dimLightAfRegion(PreviewMeteringMapper.buildCenteredRegion(
                mapping = mapping,
                widthFraction = AF_REGION_WIDTH_FRACTION,
                heightFraction = AF_REGION_HEIGHT_FRACTION,
            ), mapping.visibleRegion).toAndroidRect()
            val afRegion = MeteringRectangle(afRect, MeteringRectangle.METERING_WEIGHT_MAX)

            if (triggerFocus) {
                PLog.d(
                    TAG,
                    "Focus mapping: ui=($normalizedX,$normalizedY) " +
                        "source=$source preserveMetering=$preserveMeteringPoint " +
                        "coordinateCamera=${activeOutputPhysicalCameraId ?: openCameraId} " +
                        "requestZoom=${builder.get(CaptureRequest.CONTROL_ZOOM_RATIO)} " +
                        "requestCrop=${builder.get(CaptureRequest.SCALER_CROP_REGION)} " +
                        "visible=${mapping.visibleRegion} center=(${mapping.centerX},${mapping.centerY}) " +
                        "af=$afRect metering=${_state.value.effectiveMeteringMode}"
                )
            }

            if (maxAfRegions > 0) {
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(afRegion))
                // Sony's driver steers AF to the region only in its user AF region mode.
                if (subjectAfRegion == null) applySonySubjectKeys(builder)
            }
            if (source == FocusPointSource.MANUAL &&
                (!preserveMeteringPoint || previewRawMeteringRequest?.target == RawMeteringTarget.EYE)
            ) {
                applyMeteringRegions()
            }
            val afMode = CaptureRequest.CONTROL_AF_MODE_AUTO
            _state.update { s -> s.copy(currentAfMode = afMode) }
            if (!triggerFocus) {
                updatePreview()
            } else if (!submitOneShotAfTrigger(afMode, "point focus")) {
                PLog.w(TAG, "Unable to submit point-focus AF trigger")
                if (source == FocusPointSource.EYE) {
                    if (maxAfRegions > 0) builder.set(CaptureRequest.CONTROL_AF_REGIONS, previousEyeAfRegions)
                }
                _state.update { s -> s.copy(isFocusing = false, focusSuccess = false) }
            }

            // 对焦后通过场景变化检测自动恢复连续对焦（不再使用固定延迟）

        } catch (e: Exception) {
            PLog.e(TAG, "Failed to focus", e)
            _state.update { s -> s.copy(isFocusing = false, focusSuccess = false) }
        }
    }

    /** 更新已确认的人眼测光位置，AF 扫描仍由调用方节流。 */
    fun updateEyeFocusTarget(normX: Float, normY: Float, previewViewAspectRatio: Float? = null) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { updateEyeFocusTarget(normX, normY, previewViewAspectRatio) }
            return
        }
        if (!normX.isFinite() || !normY.isFinite()) return
        val currentState = _state.value
        if (!currentState.isAutoFocus || currentState.isCapturing || isCaptureFocusFrozen) return
        if (currentState.focusPoint != null && currentState.focusPointSource == FocusPointSource.MANUAL) {
            return
        }
        eyeTargetLastSeenElapsedMs = SystemClock.elapsedRealtime()
        val point = normX.coerceIn(0f, 1f) to normY.coerceIn(0f, 1f)
        _state.update { s -> s.copy(
            focusPoint = point,
            focusPointSource = FocusPointSource.EYE,
            isFocusLocked = false,
        ) }
        val builder = previewRequestBuilder ?: return
        val aspect = previewViewAspectRatio?.takeIf { it.isFinite() && it > 0f } ?: currentState.getPreviewAspectRatio()
        val previous = currentEyeMeteringRequest()
        if (previous != null && currentState.eyeMeteringPoint == previous.viewPoint &&
            previous.viewAspectRatio == aspect &&
            hypot(point.first - previous.viewPoint.first, point.second - previous.viewPoint.second) < EYE_METERING_MOVE_THRESHOLD
        ) {
            return
        }
        val mapping = mapPreviewMeteringPoint(point.first, point.second, aspect) ?: return
        previewEyeMeteringRequest = PreviewEyeMeteringRequest(
            builder = builder,
            scalerCrop = builder.get(CaptureRequest.SCALER_CROP_REGION)?.let(::Rect),
            zoomRatio = builder.get(CaptureRequest.CONTROL_ZOOM_RATIO),
            viewPoint = point,
            viewAspectRatio = aspect,
            mapping = mapping,
        )
        applyMeteringRegions()
        updatePreview()
    }

    fun cancelEyeFocus(reason: String) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { cancelEyeFocus(reason) }
            return
        }
        if (_state.value.focusPointSource != FocusPointSource.EYE) return
        PLog.d(TAG, "Cancel eye focus: $reason")
        if (isCaptureFocusFrozen || !_state.value.supportsPointAutoFocus) {
            val wasEyeMetering = previewRawMeteringRequest?.target == RawMeteringTarget.EYE
            clearPointFocusState(preserveMeteringPoint = true)
            if (wasEyeMetering && !isCaptureFocusFrozen) updatePreview()
            return
        }
        if (_state.value.isAutoFocus) {
            restoreContinuousAf(preserveMeteringPoint = true)
        } else {
            clearPointFocusState(preserveMeteringPoint = true)
            previewRequestBuilder?.apply {
                clearCustomAfRegions(this)
                applyFocusSettings(this, _state.value)
                applyMeteringRegions()
                updatePreview()
            }
        }
    }

    // ==================== Sony smile scores and scene hints ====================

    private var hintFeatures = SonyHintFeatures()
    private val _smileScore = MutableStateFlow<SmileScore?>(null)
    /** The main face's smile score on the latest preview frame, or null with no face or no smile scores. */
    val smileScore: StateFlow<SmileScore?> = _smileScore.asStateFlow()
    private val _sceneHints = MutableStateFlow<List<SceneHint>>(emptyList())
    /** What the camera reports about the scene (one scene, then one condition), for icons only. */
    val sceneHints: StateFlow<List<SceneHint>> = _sceneHints.asStateFlow()
    private var pendingHints: List<SceneHint> = emptyList()
    private var pendingHintsSinceMs = 0L
    private var lastHintLogMs = 0L

    private fun resetHintState(features: SonyHintFeatures) {
        hintFeatures = features
        pendingHints = emptyList()
        _smileScore.value = null
        _sceneHints.value = emptyList()
    }

    private fun applySonyHintKeys(builder: CaptureRequest.Builder) {
        try {
            if (hintFeatures.smile) builder.set(SonyHintKeys.SMILE_MODE, SonyHintKeys.ON)
            if (hintFeatures.scene) builder.set(SonyHintKeys.SCENE_MODE, SonyHintKeys.ON)
            if (hintFeatures.condition) builder.set(SonyHintKeys.CONDITION_MODE, SonyHintKeys.ON)
        } catch (e: Exception) {
            Log.w(SonyHintKeys.LOG_TAG, "Sony hint keys rejected", e)
        }
    }

    /** Runs after [handleSubjectResult], so the main face is this frame's. Camera thread. */
    private fun handleHintResult(result: CaptureResult) {
        if (hintFeatures == SonyHintFeatures()) return
        val now = SystemClock.elapsedRealtime()
        val faces = result.get(CaptureResult.STATISTICS_FACES).orEmpty().take(MAX_SUBJECT_FACES)
        val scores = if (hintFeatures.smile) SonySubjectKeys.read(result, SonyHintKeys.SMILE_SCORES) else null
        // Scores come in the driver's face order; the main face is the driver face nearest its kept box.
        val main = keptFaces.firstOrNull { it.id == mainFaceId && it.fromDriver && now - it.seenMs <= FACE_SHOW_MS }?.sensor
        val mainIndex = main?.let { m ->
            faces.indices.minByOrNull { i ->
                val b = faces[i].bounds
                hypot((b.centerX() - (m.left + m.right) / 2).toFloat(), (b.centerY() - (m.top + m.bottom) / 2).toFloat())
            }
        }
        _smileScore.value = mainIndex?.let { scores?.getOrNull(it) }?.let { SmileScore(it, result.frameNumber) }

        val scene = if (hintFeatures.scene) SonySubjectKeys.read(result, SonyHintKeys.SCENE)?.toInt()?.and(0xFF) else null
        val condition = if (hintFeatures.condition) SonySubjectKeys.read(result, SonyHintKeys.CONDITION)?.toInt()?.and(0xFF) else null
        // Macro is the app's own, as in Sony's camera: the lens focused at 14.5 cm or closer.
        val lens = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
        val macro = _state.value.supportsPointAutoFocus && lens != null && lens >= SonyHintKeys.MACRO_DIOPTERS
        val hints = listOfNotNull(
            if (macro) SceneHint.MACRO else scene?.let(SceneHint::ofScene),
            condition?.let(SceneHint::ofCondition),
        )
        // A hint shows once reported for a moment, so a result flickering between two scenes does not blink the icons.
        if (hints != pendingHints) {
            pendingHints = hints
            pendingHintsSinceMs = now
        } else if (now - pendingHintsSinceMs >= SonyHintKeys.HINT_SETTLE_MS) {
            _sceneHints.value = hints
        }

        if (now - lastHintLogMs >= SUBJECT_LOG_MS) {
            lastHintLogMs = now
            Log.d(
                SonyHintKeys.LOG_TAG,
                "faceSmileScores=${scores?.contentToString()} faces=${faces.size} mainIndex=$mainIndex " +
                    "scene=$scene condition=$condition lens=$lens shown=${_sceneHints.value}",
            )
        }
    }

    // ==================== Sony driver faces and object tracking ====================

    private var sonyFeatures = SonySubjectFeatures()
    /** The camera reports face boxes itself (STATISTICS_FACES). */
    val hasDriverFaces: Boolean get() = faceDetectMode != CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
    // Camera thread only. 0 = not tracking.
    private var trackingSinceMs = 0L
    private var trackingLostSinceMs = 0L
    private var trackStart: Pair<Float, Float>? = null
    private var trackViewAspectRatio: Float? = null
    private var subjectAfLocked = false
    private var trackBox: ViewRect? = null
    // Area of the first box the driver found; a box grown far past it has usually lost the object.
    private var trackFirstArea = 0f
    private var trackTooBig = false
    private var trackFaceSinceMs = 0L
    private var lastSubjectLogMs = 0L
    private var facesLastSeenMs = 0L
    // Faces matched frame to frame by their centres, so each keeps its id while the driver reorders them.
    // fromDriver is false for a face only the app's detector has seen so far.
    // sensor is the face in camera coordinates, unenlarged: the AF region.
    private class KeptFace(
        val id: Int,
        var box: ViewRect,
        var seenMs: Long,
        var fromDriver: Boolean = true,
        var sensor: CameraCoordinateRect? = null,
    )
    // A tap off the driver's faces: tracking starts unless the app's detector finds a face there first.
    private class TapCheck(val x: Float, val y: Float, val startedMs: Long, val startTracking: Runnable) {
        var trackingStarted = false
    }
    private var tapCheck: TapCheck? = null
    private val keptFaces = mutableListOf<KeptFace>()
    private var nextFaceId = 0
    private var mainFaceId = -1
    private var mainFaceUserChosen = false
    private var rivalFaceId = -1
    private var rivalSinceMs = 0L
    private var driverMismatchSinceMs = 0L
    private var lastFaceSelectMs = 0L
    private var faceAeActive = false
    // The driver's own metering mode, restored when face metering ends.
    private var aeRegionModeBaseline: Byte? = null
    private var afRegionModeBaseline: Byte? = null
    /** Eye focus is on and owns the AF regions. */
    @Volatile
    var eyeFocusOwnsAf = false
    private var subjectAfRegion: CameraCoordinateRect? = null
    private var subjectAfSentMs = 0L
    private var afFocusedMs = 0L
    private var afKickArea = 0f
    private var afKickMs = 0L
    private var afKickPending = false
    // A search the app started (kick, half-press) reads no lock until its own trigger's result: results already in
    // flight still carry the previous lock.
    private var afTriggerAwaited = false
    private var afKickMisses = 0
    // The laser's last reading (-1 none) and zone, [left, right, top, bottom] in percent of the frame.
    private var laserStrength = -1
    private var laserZone: IntArray? = null

    private fun resetSubjectState() {
        trackingSinceMs = 0L
        trackingLostSinceMs = 0L
        trackStart = null
        trackBox = null
        subjectAfLocked = false
        trackFaceSinceMs = 0L
        facesLastSeenMs = 0L
        keptFaces.clear()
        tapCheck?.let { cameraHandler?.removeCallbacks(it.startTracking) }
        tapCheck = null
        halfPressCheck?.let { cameraHandler?.removeCallbacks(it) }
        halfPressCheck = null
        _faceCheckReason.value = null
        mainFaceId = -1
        mainFaceUserChosen = false
        rivalFaceId = -1
        driverMismatchSinceMs = 0L
        faceAeActive = false
        aeRegionModeBaseline = null
        afRegionModeBaseline = null
        subjectAfRegion = null
        afKickPending = false
        _subjectOverlay.value = SubjectOverlay()
    }

    /** Dim light: an AF region smaller than [DIM_AF_REGION_FRACTION] of the visible frame grows around its centre. */
    private fun dimLightAfRegion(
        rect: CameraCoordinateRect,
        visible: CameraCoordinateRect? = mapPreviewMeteringPoint(0.5f, 0.5f, null)?.visibleRegion,
    ): CameraCoordinateRect {
        if (visible == null || _state.value.iso < DIM_AF_ISO) return rect
        val w = maxOf(rect.width, (visible.width * DIM_AF_REGION_FRACTION).toInt())
        val h = maxOf(rect.height, (visible.height * DIM_AF_REGION_FRACTION).toInt())
        if (w == rect.width && h == rect.height) return rect
        val left = ((rect.left + rect.right) / 2 - w / 2).coerceIn(visible.left, maxOf(visible.left, visible.right - w))
        val top = ((rect.top + rect.bottom) / 2 - h / 2).coerceIn(visible.top, maxOf(visible.top, visible.bottom - h))
        return CameraCoordinateRect(left, top, left + w, top + h).intersect(visible) ?: rect
    }

    private fun readLaser(result: CaptureResult) {
        if (!sonyFeatures.laser) return
        val area = SonySubjectKeys.read(result, SonySubjectKeys.TOF_MEASURE_AREA) ?: return
        if (area.size < 5 || area[4] < 0 || area[1] <= area[0] || area[3] <= area[2]) return
        laserStrength = area[4]
        laserZone = area.copyOf(4)
    }

    private fun isLensParked(): Boolean = _state.value.isAutoFocus &&
        previewRequestBuilder?.get(CaptureRequest.CONTROL_AF_MODE) == CaptureRequest.CONTROL_AF_MODE_OFF

    /**
     * A search that failed on a subject inside the laser's zone with no laser return was looking at something beyond
     * about 2 m (a black surface at 30 cm still returns): park the lens at the hyperfocal distance, sharp from about
     * half that distance to infinity, instead of where the sweep gave up. The next tap, search or scene change resumes AF.
     */
    private fun parkLensIfFar(reason: String): Boolean {
        val zone = laserZone
        if (!sonyFeatures.laser || laserStrength != 0 || zone == null || isCaptureFocusFrozen) return false
        val builder = previewRequestBuilder ?: return false
        val region = builder.get(CaptureRequest.CONTROL_AF_REGIONS)?.firstOrNull()?.rect ?: return false
        val characteristics = getActiveOpenCameraCharacteristics() ?: return false
        val array = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return false
        val x = region.exactCenterX() * 100f / array.width()
        val y = region.exactCenterY() * 100f / array.height()
        if (x < zone[0] || x > zone[1] || y < zone[2] || y > zone[3]) return false
        val diopters = characteristics.get(CameraCharacteristics.LENS_INFO_HYPERFOCAL_DISTANCE)?.takeIf { it > 0f }
            ?: calculateHyperfocalFocusResult()?.focusDistanceDiopters
            ?: return false
        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
        builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, diopters)
        updatePreview()
        Log.i(SonySubjectKeys.LOG_TAG, "laser far: lens parked at $diopters D ($reason, region at $x,$y %)")
        return true
    }

    /** Back to the AF mode the settings ask for, if [parkLensIfFar] parked the lens. */
    private fun unparkLens() {
        if (!isLensParked()) return
        previewRequestBuilder?.let {
            applyFocusSettings(it, _state.value)
            updatePreview()
        }
        Log.i(SonySubjectKeys.LOG_TAG, "lens unparked")
    }

    /**
     * Laser reporting makes the driver's continuous focus hunt in some scenes, so the laser reports only while focus is
     * not continuous (a tap search, a parked lens) or a search the app started still waits for its result.
     */
    private fun applyLaserKey(builder: CaptureRequest.Builder) {
        if (!sonyFeatures.laser) return
        val afMode = builder.get(CaptureRequest.CONTROL_AF_MODE)
        val continuous = afMode == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE ||
            afMode == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
        val wanted = !continuous || afTriggerAwaited || afKickPending || halfPressOutcomePending
        try {
            // A reading from before the laser was switched off must not decide this search's far park.
            if (wanted && builder.get(SonySubjectKeys.TOF_MEASURE_MODE) != 1.toByte()) laserStrength = -1
            // An explicit 0: the driver keeps the last value when the key is left out.
            builder.set(SonySubjectKeys.TOF_MEASURE_MODE, if (wanted) 1.toByte() else 0.toByte())
        } catch (e: Exception) {
            Log.w(SonySubjectKeys.LOG_TAG, "laser key rejected", e)
        }
    }

    private fun applySonySubjectKeys(builder: CaptureRequest.Builder) {
        try {
            if (sonyFeatures.objectTracking) {
                builder.set(SonySubjectKeys.OBJECT_SELECT_TRIGGER, SonySubjectKeys.TRIGGER_IDLE)
            }
            if (sonyFeatures.faceAe) {
                builder.set(
                    SonySubjectKeys.AE_REGION_MODE,
                    if (faceAeActive) SonySubjectKeys.AE_REGION_MODE_FACE else aeRegionModeBaseline,
                )
            }
            applyLaserKey(builder)
            subjectAfRegion?.let {
                val region = dimLightAfRegion(it)
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(MeteringRectangle(region.toAndroidRect(), MeteringRectangle.METERING_WEIGHT_MAX)))
            }
            if (sonyFeatures.afUserRegion) {
                builder.set(
                    SonySubjectKeys.AF_REGION_MODE,
                    if (subjectAfRegion != null || _state.value.focusPoint != null) SonySubjectKeys.AF_REGION_MODE_USER else afRegionModeBaseline,
                )
            }
        } catch (e: Exception) {
            Log.w(SonySubjectKeys.LOG_TAG, "Sony subject keys rejected", e)
        }
    }

    /** Sends [set] on one request, then resumes the repeating request after [reset], as the AF trigger does. */
    private fun submitOneShot(
        reason: String,
        set: (CaptureRequest.Builder) -> Unit,
        reset: (CaptureRequest.Builder) -> Unit,
    ): Boolean {
        val session = captureSession ?: return false
        val builder = previewRequestBuilder ?: return false
        var submitted = false
        try {
            set(builder)
            applyLaserKey(builder)
            session.capture(builder.build(), previewCallback, cameraHandler)
            submitted = true
            Log.i(SonySubjectKeys.LOG_TAG, "sent $reason")
        } catch (e: Exception) {
            Log.w(SonySubjectKeys.LOG_TAG, "failed to send $reason", e)
        } finally {
            reset(builder)
        }
        if (submitted) updatePreview()
        return submitted
    }

    private fun sendSonyTrigger(
        triggerKey: CaptureRequest.Key<Byte>,
        trigger: Byte,
        areaKey: CaptureRequest.Key<IntArray>?,
        point: PreviewMeteringMapping?,
        idle: Byte?,
    ): Boolean = submitOneShot(
        "${triggerKey.name}=$trigger at ${point?.let { "${it.centerX},${it.centerY}" }}",
        set = { builder ->
            builder.set(triggerKey, trigger)
            if (areaKey != null && point != null) {
                builder.set(areaKey, intArrayOf(point.centerX, point.centerY, point.centerX + 1, point.centerY + 1))
            }
        },
        reset = { builder ->
            builder.set(triggerKey, idle)
            if (areaKey != null) builder.set(areaKey, null)
        },
    )

    /**
     * A tap on a face makes it the main face; elsewhere, a camera whose driver tracks objects starts tracking there.
     * Returns false when the tap should focus as before. Called on the main thread.
     */
    private fun selectSubjectAt(normX: Float, normY: Float, viewAspectRatio: Float): Boolean {
        val state = _state.value
        if (state.isCapturing || previewRequestBuilder == null) return false
        val face = _subjectOverlay.value.faces.firstOrNull { it.box.contains(normX, normY) }
        val canTrack = sonyFeatures.objectTracking && state.isAutoFocus && !state.isPortraitMode
        if (face == null && !canTrack) return false
        cameraHandler?.post {
            when {
                face == null -> beginTapCheck(normX, normY, viewAspectRatio)
                face.id == mainFaceId && mainFaceUserChosen -> clearSelection("face")
                else -> selectFace(face, viewAspectRatio)
            }
        } ?: return false
        return true
    }

    private fun beginTapCheck(normX: Float, normY: Float, viewAspectRatio: Float) {
        tapCheck?.let { cameraHandler?.removeCallbacks(it.startTracking) }
        lateinit var check: TapCheck
        check = TapCheck(normX, normY, SystemClock.elapsedRealtime(), Runnable {
            if (tapCheck !== check) return@Runnable
            check.trackingStarted = true
            startTracking(normX, normY, viewAspectRatio)
        })
        tapCheck = check
        _faceCheckReason.value = "tap"
        // The tap stays responsive: tracking starts if the detector has not answered by then.
        cameraHandler?.postDelayed(check.startTracking, TAP_CHECK_WAIT_MS)
    }

    /** Faces the app's detector found in the viewfinder, asked for by [faceCheckReason]. */
    fun onAppFaces(boxes: List<ViewRect>, durationMs: Long, reason: String) {
        val handler = cameraHandler ?: return
        if (Looper.myLooper() != handler.looper) {
            handler.post { onAppFaces(boxes, durationMs, reason) }
            return
        }
        Log.i(SonySubjectKeys.LOG_TAG, "blazeface reason=$reason ms=$durationMs faces=${boxes.size} ${boxes.joinToString(" ")}")
        val now = SystemClock.elapsedRealtime()
        // A face the driver has not found yet stays on screen while the app's detector still sees it.
        keptFaces.firstOrNull { it.id == mainFaceId && !it.fromDriver }?.let { main ->
            boxes.minByOrNull { hypot(it.centerX - main.box.centerX, it.centerY - main.box.centerY) }
                ?.takeIf { hypot(it.centerX - main.box.centerX, it.centerY - main.box.centerY) < maxOf(main.box.width, main.box.height) }
                ?.let { main.box = it; main.seenMs = now; main.sensor = viewRectToSensor(it) }
        }
        halfPressCheck?.let { fallback ->
            cameraHandler?.removeCallbacks(fallback)
            halfPressCheck = null
            val box = boxes.maxByOrNull { it.width * it.height }
            if (box == null) {
                fallback.run()
            } else {
                val face = KeptFace(nextFaceId++, box, now, fromDriver = false, sensor = viewRectToSensor(box))
                keptFaces.add(face)
                mainFaceId = face.id
                mainFaceUserChosen = false
                sendFaceSelect(box, null)
                lockSubjectAf("blazeface face ${face.id}", face.sensor)
            }
        }
        val check = tapCheck
        if (check != null) {
            val face = boxes.firstOrNull { box ->
                val marginX = box.width * TAP_FACE_MARGIN
                val marginY = box.height * TAP_FACE_MARGIN
                ViewRect(box.left - marginX, box.top - marginY, box.right + marginX, box.bottom + marginY).contains(check.x, check.y)
            }
            if (face != null) {
                cameraHandler?.removeCallbacks(check.startTracking)
                tapCheck = null
                selectAppFace(face, now)
                return
            }
            if (!check.trackingStarted) {
                cameraHandler?.removeCallbacks(check.startTracking)
                check.startTracking.run()
            }
            tapCheck = null
        }
        val box = trackBox
        if (trackingSinceMs > 0L && box != null) {
            boxes.firstOrNull { box.contains(it.centerX, it.centerY) }?.let { selectAppFace(it, now) }
        }
    }

    private fun selectAppFace(box: ViewRect, now: Long) {
        val face = KeptFace(nextFaceId++, box, now, fromDriver = false, sensor = viewRectToSensor(box))
        keptFaces.add(face)
        selectFace(SubjectFace(face.id, box), null)
    }

    /** Drops the user's subject: continuous AF on the whole frame and the app's own choice of main face again. */
    private fun clearSelection(kind: String) {
        stopTracking("cleared")
        mainFaceUserChosen = false
        mainFaceId = -1
        rivalFaceId = -1
        unparkLens()
        if (subjectAfRegion != null) {
            subjectAfRegion = null
            afKickPending = false
            previewRequestBuilder?.let {
                clearCustomAfRegions(it)
                applySonySubjectKeys(it)
                updatePreview()
            }
        }
        Log.i(SonySubjectKeys.LOG_TAG, "selection cleared ($kind)")
    }

    private fun selectFace(face: SubjectFace, viewAspectRatio: Float?) {
        stopTracking("face chosen")
        if (_state.value.focusPoint != null) restoreContinuousAf()
        mainFaceId = face.id
        afKickMisses = 0
        mainFaceUserChosen = true
        rivalFaceId = -1
        Log.i(SonySubjectKeys.LOG_TAG, "main face=${face.id} (chosen)")
        sendFaceSelect(face.box, viewAspectRatio)
    }

    private fun sendFaceSelect(box: ViewRect, viewAspectRatio: Float?) {
        if (!sonyFeatures.faceSelect) return
        val point = mapPreviewMeteringPoint(box.centerX, box.centerY, viewAspectRatio) ?: return
        lastFaceSelectMs = SystemClock.elapsedRealtime()
        driverMismatchSinceMs = 0L
        sendSonyTrigger(
            SonySubjectKeys.FACE_SELECT_TRIGGER, SonySubjectKeys.TRIGGER_START,
            SonySubjectKeys.FACE_SELECT_TRIGGER_AREA, point, idle = null,
        )
    }

    private fun startTracking(normX: Float, normY: Float, viewAspectRatio: Float) {
        if (isCaptureFocusFrozen || _state.value.isCapturing) return
        // The driver focuses and meters on the tracked object itself, with continuous AF and no regions.
        // Spot metering moves to the tap at once, so it never falls back to the centre while tracking starts.
        val state = _state.value
        val spot = (normX to normY).takeIf { state.meteringMode == MeteringMode.SPOT && state.supportsPointMetering }
        if (state.focusPoint != null) {
            restoreContinuousAf(spot, viewAspectRatio)
        } else if (spot != null) {
            pointMeteringViewAspectRatio = viewAspectRatio
            _state.update { it.copy(meteringPoint = spot) }
            applyMeteringRegions()
        }
        val builder = previewRequestBuilder ?: return
        val afMode = resolveAutoFocusMode(_state.value.captureMode)
        builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
        val point = mapPreviewMeteringPoint(normX, normY, viewAspectRatio) ?: return
        if (trackingSinceMs > 0L) {
            sendSonyTrigger(SonySubjectKeys.OBJECT_SELECT_TRIGGER, SonySubjectKeys.TRIGGER_STOP, null, null, SonySubjectKeys.TRIGGER_IDLE)
        }
        // An AF lock left from an earlier trigger would hold the lens still for the whole track: cancel it here.
        val sent = submitOneShot(
            "objectSelectTrigger=${SonySubjectKeys.TRIGGER_START} at ${point.centerX},${point.centerY} afMode=$afMode +cancel",
            set = {
                it.set(SonySubjectKeys.OBJECT_SELECT_TRIGGER, SonySubjectKeys.TRIGGER_START)
                it.set(
                    SonySubjectKeys.OBJECT_SELECT_TRIGGER_AREA,
                    intArrayOf(point.centerX, point.centerY, point.centerX + 1, point.centerY + 1),
                )
                it.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
            },
            reset = {
                it.set(SonySubjectKeys.OBJECT_SELECT_TRIGGER, SonySubjectKeys.TRIGGER_IDLE)
                it.set(SonySubjectKeys.OBJECT_SELECT_TRIGGER_AREA, null)
                it.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            },
        )
        if (!sent) return
        trackingSinceMs = SystemClock.elapsedRealtime()
        trackingLostSinceMs = 0L
        afKickMisses = 0
        subjectAfLocked = false
        trackStart = normX to normY
        trackViewAspectRatio = viewAspectRatio
        trackBox = null
        trackFirstArea = 0f
        trackTooBig = false
        trackFaceSinceMs = 0L
        if (faceAeActive) setFaceAe(false)
        _subjectOverlay.update { it.copy(tracking = true, trackStart = trackStart, trackBox = null, trackLost = false) }
    }

    /** Tracking found no real object at the tap: focus on the tapped spot as a fixed point instead. */
    private fun trackToTapPoint(point: Pair<Float, Float>, reason: String) {
        if (trackStart != point) return
        val aspect = trackViewAspectRatio
        stopTracking("no object ($reason)")
        subjectAfRegion = null
        afKickPending = false
        focusOnNormalizedPoint(point.first, point.second, FocusPointSource.MANUAL, previewViewAspectRatio = aspect)
    }

    /** Ends tracking, back to plain continuous AF; [reason] goes to the log. */
    fun stopTracking(reason: String) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { stopTracking(reason) }
            return
        }
        if (trackingSinceMs == 0L) return
        trackingSinceMs = 0L
        trackingLostSinceMs = 0L
        trackStart = null
        trackBox = null
        sendSonyTrigger(SonySubjectKeys.OBJECT_SELECT_TRIGGER, SonySubjectKeys.TRIGGER_STOP, null, null, SonySubjectKeys.TRIGGER_IDLE)
        Log.i(SonySubjectKeys.LOG_TAG, "tracking stopped: $reason")
        _subjectOverlay.update { it.copy(tracking = false, trackStart = null, trackBox = null, trackLost = false) }
    }

    private fun setFaceAe(active: Boolean) {
        faceAeActive = active
        previewRequestBuilder?.let {
            applySonySubjectKeys(it)
            updatePreview()
        }
        Log.i(SonySubjectKeys.LOG_TAG, "aeRegionMode=${if (active) SonySubjectKeys.AE_REGION_MODE_FACE else aeRegionModeBaseline}")
    }

    /**
     * The driver's face box is a square on the middle of the face that cuts through forehead and chin. Grown and
     * moved toward the chin (the person's down, from the phone's rotation) it holds the whole face.
     */
    private fun wholeFaceFrame(box: ViewRect): ViewRect {
        val rotation = Math.toRadians(OrientationObserver.captureRotationDegrees.toDouble())
        val centerX = box.centerX + sin(rotation).toFloat() * box.width * FACE_FRAME_CHIN_SHIFT
        val centerY = box.centerY + cos(rotation).toFloat() * box.height * FACE_FRAME_CHIN_SHIFT
        val halfWidth = box.width * FACE_FRAME_SCALE / 2
        val halfHeight = box.height * FACE_FRAME_SCALE / 2
        return ViewRect(
            (centerX - halfWidth).coerceAtLeast(0f), (centerY - halfHeight).coerceAtLeast(0f),
            (centerX + halfWidth).coerceAtMost(1f), (centerY + halfHeight).coerceAtMost(1f),
        )
    }

    /** A viewfinder box in camera coordinates, through the same mapping as a tap. */
    private fun viewRectToSensor(box: ViewRect): CameraCoordinateRect? {
        val a = mapPreviewMeteringPoint(box.left, box.top, null) ?: return null
        val b = mapPreviewMeteringPoint(box.right, box.bottom, null) ?: return null
        return CameraCoordinateRect(
            minOf(a.centerX, b.centerX), minOf(a.centerY, b.centerY), maxOf(a.centerX, b.centerX), maxOf(a.centerY, b.centerY),
        ).takeUnless { it.isEmpty }
    }

    /**
     * Continuous AF on the subject: the driver does not steer AF to its tracker or the chosen face by itself, so the
     * subject becomes the AF region. Cameras without AF regions (the fixed-focus front) never get one.
     */
    private fun updateSubjectAf(
        subject: CameraCoordinateRect?,
        visible: CameraCoordinateRect,
        afState: Int?,
        state: CameraState,
        now: Long,
    ) {
        val builder = previewRequestBuilder ?: return
        // The half-press holds focus where it is.
        if (shutterKeyHold) return
        // A tap point and eye focus set their own AF regions.
        val allowed = maxAfRegions > 0 && state.supportsPointAutoFocus && state.isAutoFocus && !eyeFocusOwnsAf &&
            state.focusPoint == null
        val rect = subject?.intersect(visible)?.takeIf { allowed }
        if (rect == null) {
            if (subjectAfRegion != null) {
                subjectAfRegion = null
                afKickPending = false
                unparkLens()
                if (state.focusPoint == null) clearCustomAfRegions(builder)
                applySonySubjectKeys(builder)
                updatePreview()
                Log.i(SonySubjectKeys.LOG_TAG, "subject AF off, afRegionMode=$afRegionModeBaseline")
            }
            return
        }
        val area = rect.width.toFloat() * rect.height
        val last = subjectAfRegion
        val changed = last == null || builder.get(CaptureRequest.CONTROL_AF_REGIONS).isNullOrEmpty() ||
            (now - subjectAfSentMs >= SUBJECT_AF_MIN_INTERVAL_MS && (
                abs((rect.left + rect.right) - (last.left + last.right)) / 2f > visible.width * SUBJECT_AF_MOVE_FRACTION ||
                    abs((rect.top + rect.bottom) - (last.top + last.bottom)) / 2f > visible.height * SUBJECT_AF_MOVE_FRACTION ||
                    abs(area / (last.width.toFloat() * last.height) - 1f) > SUBJECT_AF_RESIZE_FRACTION
                ))
        if (changed) {
            if (last == null) {
                afFocusedMs = now
                afKickArea = 0f
                afKickMisses = 0
            }
            subjectAfRegion = rect
            subjectAfSentMs = now
            applySonySubjectKeys(builder)
            updatePreview()
            Log.i(
                SonySubjectKeys.LOG_TAG,
                "AF region $rect afRegionMode=${if (sonyFeatures.afUserRegion) SonySubjectKeys.AF_REGION_MODE_USER else "-"}",
            )
        }

        if (afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED || afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED) {
            afFocusedMs = now
            afKickMisses = 0
            if (afKickArea == 0f) afKickArea = area
        }
        if (afKickPending) {
            val locked = !afTriggerAwaited && (afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                afState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED)
            if (locked || now - afKickMs > AF_KICK_TIMEOUT_MS) {
                afKickPending = false
                afKickArea = area
                afKickMisses = if (locked && afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED) 0 else afKickMisses + 1
                if (afKickMisses == AF_KICK_MISS_LIMIT) Log.i(SonySubjectKeys.LOG_TAG, "AF kicks paused after $afKickMisses misses")
                if (afState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED && locked &&
                    parkLensIfFar("subject search missed after ${now - afKickMs} ms")
                ) {
                    afFocusedMs = now
                    return
                }
                submitOneShot(
                    "AF cancel after kick: af=$afState after ${now - afKickMs} ms",
                    set = { it.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL) },
                    reset = { it.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE) },
                )
            }
            return
        }
        if (now - afKickMs < AF_KICK_EVERY_MS) return
        val parked = isLensParked()
        if (parked) afFocusedMs = now
        val reason = when {
            afKickArea > 0f && abs(area / afKickArea - 1f) > AF_KICK_RESIZE_FRACTION -> "size ${area / afKickArea}x"
            parked && laserStrength > 0 -> "laser return $laserStrength"
            afKickMisses < AF_KICK_MISS_LIMIT && now - afFocusedMs > AF_KICK_UNFOCUSED_MS -> "unfocused ${now - afFocusedMs} ms"
            else -> return
        }
        if (reason.startsWith("size")) afKickMisses = 0
        unparkLens()
        afKickMs = now
        afTriggerAwaited = true
        afKickPending = submitOneShot(
            "AF kick ($reason) on $rect",
            set = { it.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START) },
            reset = { it.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE) },
        )
    }

    /** Matches this frame's faces to the kept ones by nearest centre; a face missing a moment keeps its frame. */
    private fun updateKeptFaces(detected: List<Pair<ViewRect, CameraCoordinateRect>>, now: Long) {
        val unmatched = keptFaces.toMutableList()
        for ((box, sensor) in detected) {
            val match = unmatched.minByOrNull { hypot(it.box.centerX - box.centerX, it.box.centerY - box.centerY) }
                ?.takeIf {
                    hypot(it.box.centerX - box.centerX, it.box.centerY - box.centerY) <
                        maxOf(it.box.width, it.box.height, FACE_MATCH_MIN_DISTANCE)
                }
            if (match != null) {
                match.box = box
                match.seenMs = now
                match.fromDriver = true
                match.sensor = sensor
                unmatched.remove(match)
            } else {
                keptFaces.add(KeptFace(nextFaceId++, box, now, sensor = sensor))
            }
        }
        // The main face is remembered longer than it is shown, so a short absence does not hand it to someone else.
        keptFaces.removeAll { now - it.seenMs > if (it.id == mainFaceId) MAIN_FACE_HOLD_MS else FACE_SHOW_MS }
    }

    /**
     * The main face is ours and sticky. One the user chose stays until it has gone or another tap; one the app chose
     * (the largest) also gives way to a clearly larger face.
     */
    private fun updateMainFace(visible: List<KeptFace>, now: Long) {
        if (keptFaces.none { it.id == mainFaceId }) {
            mainFaceId = visible.maxByOrNull { it.box.width * it.box.height }?.id ?: -1
            mainFaceUserChosen = false
            rivalFaceId = -1
            return
        }
        if (mainFaceUserChosen) return
        val main = keptFaces.first { it.id == mainFaceId }
        val rival = visible.filter { it.id != mainFaceId }.maxByOrNull { it.box.width * it.box.height }
        if (rival == null || rival.box.width * rival.box.height <= main.box.width * main.box.height * RIVAL_AREA_RATIO) {
            rivalFaceId = -1
            return
        }
        if (rival.id != rivalFaceId) {
            rivalFaceId = rival.id
            rivalSinceMs = now
        } else if (now - rivalSinceMs >= RIVAL_HOLD_MS) {
            mainFaceId = rival.id
            rivalFaceId = -1
            Log.i(SonySubjectKeys.LOG_TAG, "main face=${rival.id} (larger)")
        }
    }

    private fun handleSubjectResult(result: CaptureResult) {
        if (faceDetectMode == CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF && !sonyFeatures.objectTracking) return
        val state = _state.value
        // No trigger may slip between the frames of a shot.
        if (state.isCapturing) return
        val now = SystemClock.elapsedRealtime()
        if (trackingSinceMs > 0L && (state.isPortraitMode || !state.isAutoFocus)) {
            stopTracking(if (state.isPortraitMode) "portrait" else "manual focus")
        }
        val mapping = mapPreviewMeteringPoint(0.5f, 0.5f, null) ?: return

        val raw = result.get(CaptureResult.STATISTICS_FACES).orEmpty().take(MAX_SUBJECT_FACES)
        val detected = raw.mapNotNull { face ->
            val sensor = face.bounds.toCameraCoordinateRect()
            PreviewMeteringMapper.mapRectToView(sensor, mapping)?.let { wholeFaceFrame(it) to sensor }
        }
        if (detected.isNotEmpty()) facesLastSeenMs = now
        updateKeptFaces(detected, now)
        val visible = keptFaces.filter { now - it.seenMs <= FACE_SHOW_MS }
        updateMainFace(visible, now)
        val main = visible.firstOrNull { it.id == mainFaceId }
        onPortraitFaces?.takeIf { state.isPortraitMode }?.invoke(visible.map { it.box }, visible.indexOf(main))

        // The driver picks its own face now and then; keep it focusing on ours.
        val selectArea = if (sonyFeatures.faceSelect) SonySubjectKeys.read(result, SonySubjectKeys.FACE_SELECT_AREA) else null
        if (main != null && selectArea != null && selectArea.size >= 5 && trackingSinceMs == 0L) {
            val driverBox = PreviewMeteringMapper.mapRectToView(
                CameraCoordinateRect(selectArea[0], selectArea[1], selectArea[2], selectArea[3]), mapping,
            )
            val agrees = selectArea[4] != 0 && driverBox != null && main.box.contains(driverBox.centerX, driverBox.centerY)
            if (agrees) {
                driverMismatchSinceMs = 0L
            } else if (driverMismatchSinceMs == 0L) {
                driverMismatchSinceMs = now
            } else if (now - driverMismatchSinceMs >= FACE_RESELECT_AFTER_MS && now - lastFaceSelectMs >= FACE_RESELECT_EVERY_MS) {
                sendFaceSelect(main.box, null)
            }
        }

        val afState = result.get(CaptureResult.CONTROL_AF_STATE)
        if (result.request.get(CaptureRequest.CONTROL_AF_TRIGGER) == CaptureRequest.CONTROL_AF_TRIGGER_START ||
            afState == CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN
        ) {
            afTriggerAwaited = false
        }
        val focused = state.supportsPointAutoFocus && (afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ||
            afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED)

        var objectArea: IntArray? = null
        if (trackingSinceMs > 0L) {
            objectArea = SonySubjectKeys.read(result, SonySubjectKeys.OBJECT_SELECT_AREA)
            val box = objectArea?.takeIf { it.size >= 5 && it[4] == 0 }?.let {
                PreviewMeteringMapper.mapRectToView(CameraCoordinateRect(it[0], it[1], it[2], it[3]), mapping)
            }
            if (box == null) {
                if (trackingLostSinceMs == 0L) trackingLostSinceMs = now
                if (now - trackingLostSinceMs >= TRACK_STOP_MS) stopTracking("lost")
            } else {
                // Any sighting before the stop means the driver found the object again.
                trackingLostSinceMs = 0L
                trackBox = trackBox?.let { old ->
                    fun ease(from: Float, to: Float) = from + (to - from) * TRACK_BOX_FOLLOW
                    ViewRect(ease(old.left, box.left), ease(old.top, box.top), ease(old.right, box.right), ease(old.bottom, box.bottom))
                } ?: box
                val area = box.width * box.height
                if (trackFirstArea == 0f) trackFirstArea = area
                val tooBig = area > trackFirstArea * TRACK_GROWTH_LIMIT
                if (tooBig != trackTooBig) Log.i(SonySubjectKeys.LOG_TAG, "tracked box ${if (tooBig) "grew past" else "back within"} ${TRACK_GROWTH_LIMIT}x: $box")
                trackTooBig = tooBig
                // As on a Sony Alpha, a face found on the tracked object takes over.
                val face = visible.firstOrNull { it.box.contains(box.centerX, box.centerY) || box.contains(it.box.centerX, it.box.centerY) }
                if (face == null) {
                    trackFaceSinceMs = 0L
                } else if (trackFaceSinceMs == 0L) {
                    trackFaceSinceMs = now
                } else if (now - trackFaceSinceMs >= TRACK_FACE_TAKEOVER_MS) {
                    selectFace(SubjectFace(face.id, face.box), null)
                }
            }
            val age = now - trackingSinceMs
            val start = trackStart
            if (start != null && age in TRACK_SETTLE_MS..TRACK_CHECK_MS) {
                val reason = when {
                    box != null && (abs(box.centerX - start.first) > TRACK_DRIFT_LIMIT ||
                        abs(box.centerY - start.second) > TRACK_DRIFT_LIMIT) -> "drifted to ${box.centerX},${box.centerY}"
                    trackingLostSinceMs > 0L && now - trackingLostSinceMs >= TRACK_SETTLE_MS -> "lost"
                    else -> null
                }
                // After this result is handled, so its subject AF does not undo the tap's region.
                if (reason != null) cameraHandler?.post { trackToTapPoint(start, reason) }
            }
        }

        // The tracked object, or else the main face; a lost object keeps its last region until tracking stops.
        val subject = if (trackingSinceMs > 0L) {
            objectArea?.takeIf { it.size >= 5 && it[4] == 0 }?.let { CameraCoordinateRect(it[0], it[1], it[2], it[3]) }
                ?: subjectAfRegion
        } else {
            keptFaces.firstOrNull { it.id == mainFaceId }?.sensor
        }
        if (sonyFeatures.afUserRegion && subjectAfRegion == null && afRegionModeBaseline == null) {
            afRegionModeBaseline = SonySubjectKeys.read(result, SonySubjectKeys.AF_REGION_MODE_RESULT)
                ?.takeIf { it != SonySubjectKeys.AF_REGION_MODE_USER }
        }
        updateSubjectAf(subject, mapping.visibleRegion, afState, state, now)

        // Face metering only in the default metering mode, and never mid-lock: the half-press holds exposure and
        // a tap point waits for the exposure to change.
        if (sonyFeatures.faceAe) {
            if (!faceAeActive && aeRegionModeBaseline == null) {
                aeRegionModeBaseline = SonySubjectKeys.read(result, SonySubjectKeys.AE_REGION_MODE_RESULT)
                    ?.takeIf { it != SonySubjectKeys.AE_REGION_MODE_FACE }
            }
            val wantFaceAe = state.effectiveMeteringMode == MeteringMode.SYSTEM_DEFAULT && state.isAutoExposure &&
                trackingSinceMs == 0L && facesLastSeenMs > 0L && now - facesLastSeenMs <= FACE_AE_HOLD_MS
            if (wantFaceAe != faceAeActive && !shutterKeyHold && !isFocusLockedWaitingForSceneChange) setFaceAe(wantFaceAe)
        }

        val check = tapCheck
        if (check != null && check.trackingStarted && now - check.startedMs > TAP_CHECK_GIVE_UP_MS) tapCheck = null
        if (halfPressOutcomePending && !afTriggerAwaited && (afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                afState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED)
        ) {
            halfPressOutcomePending = false
            val focusedLock = afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
            Log.i(SonySubjectKeys.LOG_TAG, "half-press lock: ${if (focusedLock) "focused" else "missed"} after ${now - subjectAfSentMs} ms")
            // A park sends its own request; otherwise resend so the laser stops reporting.
            if (focusedLock || !parkLensIfFar("half-press missed")) updatePreview()
        }
        _faceCheckReason.value = when {
            halfPressCheck != null -> "half"
            tapCheck != null -> "tap"
            trackingSinceMs > 0L -> "track"
            keptFaces.any { it.id == mainFaceId && !it.fromDriver } -> "face"
            else -> null
        }

        val lostFor = if (trackingLostSinceMs > 0L) now - trackingLostSinceMs else 0L
        _subjectOverlay.value = SubjectOverlay(
            faces = visible.map { SubjectFace(it.id, it.box) },
            mainFace = main?.id ?: -1,
            focused = focused,
            tracking = trackingSinceMs > 0L,
            trackStart = trackStart,
            trackBox = trackBox,
            trackLost = lostFor >= TRACK_FAINT_MS,
        )

        if (now - lastSubjectLogMs >= SUBJECT_LOG_MS) {
            lastSubjectLogMs = now
            Log.d(
                SonySubjectKeys.LOG_TAG,
                "faces=${raw.size} ${raw.joinToString(" ") { it.bounds.toShortString() }} " +
                    "kept=${visible.joinToString(",") { "${it.id}" }} main=$mainFaceId " +
                    "faceSelect=${selectArea?.contentToString()} " +
                    (if (trackingSinceMs > 0L) "object=${objectArea?.contentToString()} lostMs=$lostFor big=$trackTooBig " else "") +
                    "afMode=${result.get(CaptureResult.CONTROL_AF_MODE)} af=$afState " +
                    "lens=${result.get(CaptureResult.LENS_FOCUS_DISTANCE)} " +
                    "aeMode=${if (sonyFeatures.faceAe) SonySubjectKeys.read(result, SonySubjectKeys.AE_REGION_MODE_RESULT) else "-"} " +
                    "faceAe=$faceAeActive laser=$laserStrength iso=${result.get(CaptureResult.SENSOR_SENSITIVITY)} " +
                    "exp=${result.get(CaptureResult.SENSOR_EXPOSURE_TIME)}"
            )
        }
    }

    private fun isEyeTargetRecentlySeen(): Boolean {
        return _state.value.focusPointSource == FocusPointSource.EYE &&
            eyeTargetLastSeenElapsedMs > 0L &&
            SystemClock.elapsedRealtime() - eyeTargetLastSeenElapsedMs <= EYE_TARGET_RECENT_MS
    }

// ==================== 其他设置 ====================

    /**
     * 设置画面比例
     */
    fun setAspectRatio(ratio: AspectRatio) {
        // As in setCaptureMode: a new viewfinder size is published with the ratio, so the preview view is
        // rebuilt before the camera reopens and the camera opens once, on the new surface, not twice.
        val previewSize = photoStreamSizing?.takeIf { _state.value.captureMode == CaptureMode.PHOTO }
            ?.let { CameraUtils.getFixedPreviewSize(it.characteristics, ratio) }
        _state.update { s -> s.copy(aspectRatio = ratio, currentPreviewSize = previewSize ?: s.currentPreviewSize) }
    }

    /**
     * Whether switching to [ratio] needs a new camera session. Photo ratios that pick the same viewfinder and
     * capture sizes as the open session (on lilac's rear camera 4:3, 3:2, 1:1, 21:9 and XPAN all use 4000x3000)
     * only change the crop, which the viewfinder and the save already take from the current ratio.
     */
    fun aspectRatioChangeNeedsReopen(ratio: AspectRatio): Boolean {
        if (_state.value.captureMode != CaptureMode.PHOTO) return true
        val sizing = photoStreamSizing ?: return true
        val previewSize = CameraUtils.getFixedPreviewSize(sizing.characteristics, ratio)
        val captureSize = sizing.rawSize ?: CameraUtils.selectCaptureSize(
            sizing.characteristics, ratio, sizing.format, sizing.includeHighResolution, sizing.maxMegapixels,
        ).size
        val reopen = previewSize != sizing.previewSize || captureSize != sizing.captureSize
        PLog.i(TAG, "Aspect ratio ${ratio.name}: viewfinder $previewSize, capture $captureSize, " +
            "open session ${sizing.previewSize} / ${sizing.captureSize}, reopen=$reopen")
        return reopen
    }

    /**
     * 设置 LUT 启用状态
     */
    // Neither LUT flag shapes the capture session (the preview LUT is applied in GL), so switching
    // them must not restart the camera.
    fun setLutEnabled(enabled: Boolean) {
        if (_state.value.lutEnabled == enabled) return
        _state.update { s -> s.copy(lutEnabled = enabled) }
    }

    fun setLogLutActive(isLogLut: Boolean) {
        if (_state.value.isLogLutActive == isLogLut) return
        _state.update { s -> s.copy(isLogLutActive = isLogLut) }
    }

    fun setCaptureMode(mode: CaptureMode, ultraHighResolution: Boolean? = null) {
        val state = _state.value
        // Preference updates only select the base Camera2 mode. They leave an active Ultra HD mode intact.
        val enableUltraHighResolution = mode == CaptureMode.PHOTO &&
            (ultraHighResolution ?: state.ultraHighResolutionEnabled)
        val baseModeChanged = state.captureMode != mode
        val ultraModeChanged = state.ultraHighResolutionEnabled != enableUltraHighResolution
        if ((!baseModeChanged && !ultraModeChanged) ||
            state.videoRecordingState.isRecording || state.videoRecordingState.isProcessing
        ) {
            return
        }
        _state.update { current ->
            current.copy(
                captureMode = mode,
                ultraHighResolutionEnabled = enableUltraHighResolution,
                videoConfig = if (mode == CaptureMode.VIDEO) current.videoConfig
                    else current.videoConfig.copy(logProfile = VideoLogProfile.OFF),
                countdownValue = 0,
                isCapturingLivePhoto = false,
                isPreviewActive = if (ultraModeChanged) false else current.isPreviewActive,
                previewFirstFrameTimestampNs = if (ultraModeChanged) null else current.previewFirstFrameTimestampNs,
            ).let { next ->
                if (mode == CaptureMode.VIDEO) {
                    next.copy(shutterSpeed = coerceManualShutterSpeed(next, next.shutterSpeed))
                } else next
            }
        }
        if (!baseModeChanged) return
        if (mode == CaptureMode.VIDEO) {
            livePhotoRecorder.stopRecording()
            refreshVideoCapabilities()
        } else {
            stopVideoRecordingTicker()
            // Like Video above, Photo gets its preview size with the mode change. Otherwise the size only
            // changes once the camera has reopened, the preview view is rebuilt a second time and the
            // camera opens twice (about 0.4 s lost on every switch out of Video).
            val photoCameraId = _state.value.getCurrentCameraInfo()?.getOpenCameraId()
                ?: _state.value.currentCameraId
            val photoPreviewSize = getCameraCharacteristicsOrNull(photoCameraId, "photo preview size")
                ?.let { CameraUtils.getFixedPreviewSize(it, _state.value.aspectRatio) }
            _state.update { s -> s.copy(
                videoRecordingState = VideoRecordingState(),
                currentPreviewSize = photoPreviewSize ?: _state.value.currentPreviewSize,
            ) }
            if (_state.value.isLivePhotoEnabled) {
                livePhotoRecorder.startRecording()
            }
        }
    }

    private var resolutionBeforeOpenGate: VideoResolutionPreset? = null

    fun setVideoResolution(resolution: VideoResolutionPreset) {
        val currentConfig = _state.value.videoConfig
        _state.update { it.copy(videoConfig = it.videoConfig.copy(resolution = resolution)) }
        refreshVideoCapabilities()
        // a rate this size does not have (120 at 1080p, say) fell back: say so
        if (_state.value.videoConfig.fps != currentConfig.fps) {
            _state.update { s -> s.copy(slowMotion = s.slowMotion.copy(rateNotice = s.slowMotion.rateNotice + 1)) }
        }
    }

    fun setVideoFps(fps: VideoFpsPreset) {
        _state.update { it.copy(videoConfig = it.videoConfig.copy(fps = fps)).withAperturePriorityShutterLimit() }
        refreshVideoCapabilities()
        previewRequestBuilder?.apply {
            applyBaseCameraSettings(this, isCapture = false)
            updatePreview()
        }
    }

    fun setVideoAspectRatio(aspectRatio: VideoAspectRatio) {
        val currentConfig = _state.value.videoConfig
        val enteringOpenGate = aspectRatio == VideoAspectRatio.OPEN_GATE &&
            currentConfig.aspectRatio != VideoAspectRatio.OPEN_GATE
        val leavingOpenGate = aspectRatio != VideoAspectRatio.OPEN_GATE &&
            currentConfig.aspectRatio == VideoAspectRatio.OPEN_GATE
        if (enteringOpenGate) {
            resolutionBeforeOpenGate = currentConfig.resolution
        }
        val resolution = when {
            enteringOpenGate -> VideoResolutionPreset.MAX
            leavingOpenGate && currentConfig.resolution == VideoResolutionPreset.MAX ->
                resolutionBeforeOpenGate ?: currentConfig.resolution
            else -> currentConfig.resolution
        }
        _state.update { it.copy(videoConfig = it.videoConfig.copy(aspectRatio = aspectRatio, resolution = resolution)) }
        refreshVideoCapabilities()
    }

    fun setVideoLogLutMode(mode: VideoLogLutMode) {
        if (_state.value.videoRecordingState.isRecording || _state.value.videoRecordingState.isProcessing) return
        _state.update { it.copy(videoConfig = it.videoConfig.copy(logLutMode = mode)) }
    }

    fun setVideoLogProfile(logProfile: VideoLogProfile) {
        val previousProfile = _state.value.videoConfig.logProfile
        val resolvedProfile = if (_state.value.captureMode == CaptureMode.VIDEO) {
            logProfile
        } else {
            VideoLogProfile.OFF
        }
        _state.update { it.copy(videoConfig = it.videoConfig.copy(logProfile = resolvedProfile)) }
        refreshVideoCapabilities()
        val appliedProfile = _state.value.videoConfig.logProfile
        if (previousProfile != appliedProfile || logProfile != appliedProfile) {
            PLog.d(
                TAG,
                "Video Log selection: requested=${logProfile.name}, previous=${previousProfile.name}, " +
                    "applied=${appliedProfile.name}, mode=${_state.value.captureMode}, " +
                    "lifecycle=$cameraDeviceLifecycle"
            )
        }
        previewRequestBuilder?.apply {
            applyBaseCameraSettings(this, isCapture = false)
            updatePreview()
        }
    }

    fun setVideoPipelineSettings(settings: VideoPipelineSettings) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { setVideoPipelineSettings(settings) }
            return
        }
        applyVideoPipelineSettings(settings)
    }

    /**
     * Applies a stabilization mode at once, so the caller can read the resolved configuration and reopen the
     * camera when Sony's route or the output size changed. The saved settings arrive later and change nothing.
     */
    fun setVideoStabilizationMode(mode: VideoStabilizationMode) = applyVideoPipelineSettings(
        VideoPipelineSettings(
            _state.value.videoConfig.inputMode, mode, videoNrLevel, videoEdgeLevel, oppoSuperStabilizationEnabled,
        )
    )

    private fun applyVideoPipelineSettings(settings: VideoPipelineSettings) {
        val state = _state.value
        if (state.videoRecordingState.isRecording || state.videoRecordingState.isProcessing) return
        val previousConfig = state.videoConfig
        val mode = if (settings.stabilizationMode == VideoStabilizationMode.ENHANCED &&
            isEnhancedStabilizationUnavailableForCurrentCamera()
        ) previousConfig.stabilizationMode else settings.stabilizationMode
        val nextConfig = previousConfig.copy(inputMode = settings.inputMode, stabilizationMode = mode)
        val qualityChanged = videoNrLevel != settings.noiseReduction || videoEdgeLevel != settings.edge
        val vendorChanged = oppoSuperStabilizationEnabled != (settings.oppoSuperStabilization && DeviceUtil.isOppo)
        if (mode != settings.stabilizationMode) {
            notifyEnhancedStabilizationUnavailable(EnhancedStabilizationFallback.Video(mode))
        }
        if (nextConfig == previousConfig && !qualityChanged && !vendorChanged) return
        if (mode == VideoStabilizationMode.ENHANCED && previousConfig.stabilizationMode != mode) {
            previousVideoStabilizationMode = previousConfig.stabilizationMode
        } else if (mode != VideoStabilizationMode.ENHANCED) {
            previousVideoStabilizationMode = mode
        }
        videoNrLevel = NoiseReductionLevel.normalize(settings.noiseReduction)
        videoEdgeLevel = settings.edge
        oppoSuperStabilizationEnabled = settings.oppoSuperStabilization && DeviceUtil.isOppo
        _state.update {
            it.copy(videoConfig = it.videoConfig.copy(inputMode = settings.inputMode, stabilizationMode = mode))
        }
        refreshVideoCapabilities()
        val resolvedConfig = _state.value.videoConfig
        PLog.i(TAG, "Video pipeline: selected=${settings.inputMode}, input=${resolvedConfig.effectiveInputMode}, " +
            "stabilization=${resolvedConfig.stabilizationMode}, nr=${resolvedConfig.effectiveInputMode.resolveNoiseReduction(videoNrLevel)}, " +
            "oppoSuperStabilization=${isOppoSuperStabilizationActive()}")
        if (state.captureMode != CaptureMode.VIDEO) return
        // Sony's mode changes only with the camera closed: the caller reopens it.
        if (sonyRouteChanges(previousConfig, resolvedConfig)) return
        val outputGeometryChanged = previousConfig.resolution != resolvedConfig.resolution ||
            previousConfig.fps != resolvedConfig.fps
        val sessionChanged = previousConfig.effectiveInputMode != resolvedConfig.effectiveInputMode ||
            previousConfig.stabilizationMode != resolvedConfig.stabilizationMode || vendorChanged
        if (sessionChanged && !outputGeometryChanged && cameraDevice != null && previewSurface != null) {
            createPreviewSession()
        } else {
            previewRequestBuilder?.let {
                applyBaseCameraSettings(it, isCapture = false)
                updatePreview()
            }
        }
    }

    fun setVideoBitrate(bitrate: VideoBitratePreset) {
        _state.update { it.copy(videoConfig = it.videoConfig.copy(bitrate = bitrate)) }
        refreshVideoCapabilities()
    }

    fun setVideoCodec(codec: com.hinnka.mycamera.video.VideoCodec) {
        _state.update { it.copy(videoConfig = it.videoConfig.copy(codec = codec)) }
        refreshVideoCapabilities()
    }

    fun setVideoAudioInputId(audioInputId: String) {
        val normalizedAudioInputId = audioInputId.ifBlank { VIDEO_AUDIO_INPUT_AUTO }
        _state.update { current ->
            current.copy(videoConfig = current.videoConfig.copy(audioInputId = normalizedAudioInputId))
        }
        videoRecorder.setPreferredAudioInputId(normalizedAudioInputId)
    }

    fun setVideoEnhancedStabilizationStrength(strength: Float) {
        _state.update { current ->
            current.copy(videoConfig = current.videoConfig.copy(
                enhancedStabilizationStrength = normalizeStabilizationStrength(strength)
            ))
        }
    }

    fun setVideoEnhancedStabilizationLookahead(lookahead: Int) {
        _state.update { current ->
            current.copy(videoConfig = current.videoConfig.copy(
                enhancedStabilizationLookahead = normalizeStabilizationLookahead(lookahead)
            ))
        }
    }

    fun setExternalLensStabilizationConfig(config: ExternalLensStabilizationConfig) {
        realtimeStabilizationCoordinator.setExternalLensStabilizationConfig(config)
    }

    /** Caps the Photo-mode (YUV) capture size of the back cameras; 0 = full sensor size. RAW is always full size. */
    fun setPhotoResolutionCapMp(megapixels: Int) {
        val megapixels = quickCap(megapixels, 12)
        if (_state.value.photoResolutionCapMp == megapixels) return
        _state.update { s -> s.copy(photoResolutionCapMp = megapixels) }
        if (!isFrontCameraOpen()) restartPhotoSession("photo resolution cap: $megapixels MP")
    }

    /** Caps the front camera's Photo-mode capture size; 0 = full sensor size. */
    fun setFrontPhotoResolutionCapMp(megapixels: Int) = updateFrontSession("front photo resolution cap: $megapixels MP") {
        it.copy(frontPhotoResolutionCapMp = quickCap(megapixels, 2))
    }

    /** Front camera "Accurate" colour (see frontStillJpegReader); the JPEG output is part of the session. */
    fun setFrontAccurateColour(enabled: Boolean) = updateFrontSession("front accurate colour: $enabled") {
        it.copy(frontAccurateColour = enabled)
    }

    /** Night on the mode dial: every Photo shot is a stack planned for low light (see planNightCapture). */
    fun setNightMode(enabled: Boolean) {
        updateFrontSession("night mode: $enabled") { it.copy(isNightMode = enabled) }
        syncZslStream("night mode: $enabled")
    }

    /** Night's Fast choice: 1/30 s frames on the back camera; on lilac's front camera, no JPEG in the requests. */
    fun setNightFast(fast: Boolean) = updateFrontSession("night fast: $fast") { it.copy(nightFast = fast) }

    /** Night's frame count; 0 = Auto. */
    fun setNightFrameCount(frames: Int) {
        _state.update { s -> s.copy(nightFrameCount = if (frames > 0) MultiFrameConfig.normalizeDenoiseFrameCount(frames) else 0) }
    }

    fun setNightHoldMs(holdMs: Int) {
        _state.update { s -> s.copy(nightHoldMs = holdMs.coerceIn(0, NightCapturePlanner.MAX_HOLD_MS)) }
    }

    // The front camera's still JPEG and capture size are part of the session, so a change to either reopens it.
    private fun updateFrontSession(reason: String, change: (CameraState) -> CameraState) {
        val session = { s: CameraState -> s.frontStillJpeg to s.activeFrontPhotoResolutionCapMp }
        val before = session(_state.value)
        _state.update(change)
        if (session(_state.value) != before && isFrontCameraOpen()) restartPhotoSession(reason)
    }

    private fun isFrontCameraOpen(): Boolean =
        _state.value.getCurrentCameraInfo()?.lensFacing == CameraCharacteristics.LENS_FACING_FRONT

    private fun restartPhotoSession(reason: String) {
        // The capture outputs are fixed when the camera opens, so a running YUV camera must reopen.
        val reader = imageReader ?: return
        if (isRawCaptureReader(reader) || _state.value.captureMode != CaptureMode.PHOTO || _state.value.isCapturing) return
        val surfaceTexture = previewSurfaceTexture ?: return
        if (cameraDevice == null) return
        PLog.i(TAG, "Restarting camera for $reason")
        openCamera(surfaceTexture)
    }

    private fun recordOpticalFrameInversion(
        result: CaptureResult,
        physicalResult: CaptureResult?,
        inverted: Boolean,
    ) {
        if (!inverted && !hasOpticalInversionHistory) return
        val logicalTimestamp = result.get(CaptureResult.SENSOR_TIMESTAMP)
            ?.takeIf { it > 0L }
        val physicalTimestamp = physicalResult?.get(CaptureResult.SENSOR_TIMESTAMP)
            ?.takeIf { it > 0L }
        synchronized(opticalFrameInversions) {
            // ImageReader can carry the physical timestamp. Logical output uses the logical one.
            logicalTimestamp?.let { opticalFrameInversions[it] = inverted }
            physicalTimestamp?.let { opticalFrameInversions[it] = inverted }
            while (opticalFrameInversions.size > OPTICAL_FRAME_HISTORY) {
                opticalFrameInversions.pollFirstEntry()
            }
            hasOpticalInversionHistory = opticalFrameInversions.isNotEmpty()
        }
    }

    fun isFrameOpticallyInverted(timestampNs: Long): Boolean {
        if (timestampNs > 0L && hasOpticalInversionHistory) {
            // OES and ordinary YUV can be delivered before their CaptureResult. The nearest
            // previous result preserves orientation until the HAL reports a different source.
            return synchronized(opticalFrameInversions) {
                opticalFrameInversions.floorEntry(timestampNs)?.value ?: false
            }
        }
        return realtimeStabilizationCoordinator.externalLensStabilizationConfig
            .isInvertedFor(activeOpticalCameraId)
    }

    fun setPhotoPreviewStabilizationEnabled(enabled: Boolean) {
        if (enabled && IS_LILAC) {
            // lilac: the extra stabilization stream makes the HAL refuse requests (-38) and close the camera.
            PLog.w(TAG, "Photo preview stabilization blocked on lilac")
            if (_state.value.photoPreviewStabilizationEnabled) setPhotoPreviewStabilizationEnabled(false)
            return
        }
        if (_state.value.ultraHighResolutionEnabled) {
            _state.update { it.copy(photoPreviewStabilizationEnabled = enabled) }
            return
        }
        if (enabled && cameraDevice != null &&
            !realtimeStabilizationCoordinator.isCurrentCameraSupported
        ) {
            if (_state.value.photoPreviewStabilizationEnabled) {
                _state.update { s -> s.copy(
                    photoPreviewStabilizationEnabled = false
                ) }
            }
            PLog.e(TAG, "Photo preview stabilization rejected: current camera is unsupported")
            notifyEnhancedStabilizationUnavailable(
                EnhancedStabilizationFallback.PhotoPreview
            )
            return
        }
        if (_state.value.photoPreviewStabilizationEnabled == enabled) return
        _state.update { s -> s.copy(photoPreviewStabilizationEnabled = enabled) }
        if (_state.value.captureMode == CaptureMode.PHOTO &&
            cameraDevice != null && previewSurface != null
        ) {
            createPreviewSession(openGeneration = cameraOpenGeneration)
            return
        }
        previewRequestBuilder?.apply {
            applyBaseCameraSettings(this, isCapture = false)
            updatePreview()
        }
    }

    fun setVideoRecordingPath(recordingPath: VideoRecordingPath, recordingTreeUri: String? = null) {
        _state.update { current ->
            current.copy(videoConfig = current.videoConfig.copy(
                recordingPath = recordingPath,
                recordingTreeUri = recordingTreeUri?.takeIf { it.isNotBlank() }
            ))
        }
    }

    fun setVideoTorchEnabled(enabled: Boolean) {
        _state.update { current ->
            current.copy(videoConfig = current.videoConfig.copy(
                torchEnabled = enabled && current.videoCapabilities.supportsTorch
            ))
        }
        previewRequestBuilder?.apply {
            applyBaseCameraSettings(this, isCapture = false)
            updatePreview()
        }
    }

    fun setVideoLensLockEnabled(enabled: Boolean) {
        if (_state.value.videoConfig.lensLockEnabled == enabled) return
        _state.update { current ->
            current.copy(videoConfig = current.videoConfig.copy(lensLockEnabled = enabled))
        }
    }

    fun setVideoWhiteBalanceLockEnabled(enabled: Boolean) {
        if (_state.value.videoConfig.whiteBalanceLockEnabled == enabled) return
        _state.update { current ->
            current.copy(videoConfig = current.videoConfig.copy(whiteBalanceLockEnabled = enabled))
        }
        previewRequestBuilder?.apply {
            applyWhiteBalanceSettings(this, _state.value, isCapture = false)
            updatePreview()
        }
    }

    fun setMirrorFrontCameraEnabled(enabled: Boolean) {
        mirrorFrontCameraEnabled = enabled
    }

    fun startVideoRecording(
        creativeLutConfig: LutConfig? = null,
        creativeRecipeParams: ColorRecipeParams? = null,
        orientationOffsetDegrees: Int = 0
    ) {
        if (_state.value.slowMotion.enabled && _state.value.slowMotion.available && !isCurrentCameraFrontFacing()) {
            startSlowMotion(SlowMotionSpec(frames = SLOW_MOTION_DEFAULT_FRAMES))
            return
        }
        if (_state.value.captureMode != CaptureMode.VIDEO ||
            _state.value.videoRecordingState.isRecording ||
            _state.value.videoRecordingState.isProcessing
        ) {
            return
        }

        if (_state.value.videoCapabilities.availableFps.isEmpty()) {
            onCameraError?.invoke(
                -1,
                context.getString(com.hinnka.mycamera.R.string.camera_video_fps_unavailable),
                false,
            )
            return
        }

        val startHeat = CameraHeat.read(context)
        if (startHeat.level == CameraHeat.Level.STOP) {
            PLog.w(TAG, "Not starting video recording: too hot, $startHeat")
            val stopGauge = startHeat.closest?.takeIf { it.fraction >= 1f }
            val message = if (stopGauge != null) {
                context.getString(
                    com.hinnka.mycamera.R.string.video_too_hot_to_start,
                    context.getString(stopGauge.source.label),
                    stopGauge.nowC
                )
            } else {
                context.getString(com.hinnka.mycamera.R.string.video_too_hot_to_start_no_temp)
            }
            Handler(Looper.getMainLooper()).post {
                android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
            }
            return
        }

        videoCaptureStatsWindowStartMs = 0L
        videoCaptureStatsFrames = 0
        videoCaptureStatsFirstTimestampNs = 0L
        val isFrontCamera = isCurrentCameraFrontFacing()
        val sonyMode = enteredSonyMode
        val useEnhancedStabilization = sonyMode == null && shouldUseVideoEnhancedStabilization()
        val cameraInputSize = if (sonyMode != null) {
            Size(sonyMode.width, sonyMode.height)
        } else if (useEnhancedStabilization) {
            _state.value.videoCapabilities.enhancedStabilizationInputSizesByResolution[
                _state.value.videoConfig.resolution
            ]
        } else {
            _state.value.videoCapabilities.cameraInputSizesByResolution[
                _state.value.videoConfig.resolution
            ]
        } ?: _state.value.currentPreviewSize
        if (_state.value.videoConfig.effectiveInputMode == VideoInputMode.YUV) {
            check(cameraInputSize == _state.value.currentPreviewSize) { "Recording must use the configured shared YUV input" }
        }
        val outputSize = _state.value.videoConfig.resolveOutputSize(
            _state.value.videoCapabilities.openGatePortraitAspectRatio,
            cameraInputSize
        )
        val shouldFlipEncodedFrame = isFrontCamera && mirrorFrontCameraEnabled
        val logProfile = _state.value.videoConfig.logProfile
        val monitorOnly = logProfile.isEnabled &&
            _state.value.videoConfig.logLutMode == VideoLogLutMode.MONITOR_ONLY
        val recordingLut = creativeLutConfig?.takeIf {
            !monitorOnly && logProfile.matchesLut(it.curve, it.colorSpace)
        }
        val recordingRecipe = creativeRecipeParams.takeUnless { monitorOnly }
        val colorLayers = buildList {
            if (recordingLut != null || recordingRecipe?.isDefault() == false) {
                add(VideoColorEffectLayer(recordingLut, recordingRecipe))
            }
        }
        PLog.d(
            TAG,
            "Video color output: log=${logProfile.name}, mode=${_state.value.videoConfig.logLutMode}, " +
                "monitorLut=${creativeLutConfig?.title}, recordingLut=${recordingLut?.title}"
        )
        val started = videoRecorder.startRecording(
            size = outputSize,
            cameraInputSize = cameraInputSize,
            fps = _state.value.videoConfig.fps.fps,
            // Sony's rates keep the chosen quality per frame: the bitrate grows with the rate
            bitrateMbps = _state.value.videoConfig.bitrate.bitrateMbps * (sonyMode?.fps ?: 30) / 30,
            codecMime = _state.value.videoConfig.codec.mimeType,
            colorConfig = VideoEncoderColorRequest(
                logProfile = logProfile,
                hasActiveLut = recordingLut != null && (recordingRecipe?.lutIntensity ?: 1f) > 0f
            ),
            colorLayers = colorLayers,
            cameraTimestampSource = if (sonyMode != null) {
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME // the frame sink moves Sony's frames to BOOTTIME
            } else {
                getActiveOpenCameraCharacteristics()
                    ?.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
                    ?: CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN
            },
            sensorOrientationDegrees = _state.value.getCurrentCameraInfo()?.sensorOrientation
                ?: cachedSensorOrientation,
            orientationHintDegrees = resolveDedicatedVideoOrientationHintDegrees(orientationOffsetDegrees),
            isFrameOpticallyInverted = ::isFrameOpticallyInverted,
            flipEncodedFrame = shouldFlipEncodedFrame,
            inputMode = _state.value.videoConfig.effectiveInputMode,
            enhancedStabilization = useEnhancedStabilization,
            enhancedStabilizationStrength =
                _state.value.videoConfig.enhancedStabilizationStrength,
            enhancedStabilizationLookahead =
                _state.value.videoConfig.enhancedStabilizationLookahead,
            recordingPath = _state.value.videoConfig.recordingPath,
            recordingTreeUri = _state.value.videoConfig.recordingTreeUri,
            externalFrameInput = sonyMode != null,
            onError = { message ->
                PLog.e(TAG, "Video recording error: $message")
                onCameraError?.invoke(-1, message, false)
            }
        ) { uri ->
            PLog.i(TAG, "Video saved: $uri")
            val completeRecording = Runnable {
                _state.update { s -> s.copy(videoRecordingState = VideoRecordingState()) }
                if (sonyMode != null) {
                    sonyRecording = false
                    // a fresh mode change and session for the next recording, as in every tested run
                    if (cameraDevice != null && enteredSonyMode != null) previewSurfaceTexture?.let { openCamera(it) }
                } else if (cameraDevice != null && previewSurface != null) {
                    createPreviewSession(openGeneration = cameraOpenGeneration)
                }
                onVideoSaved?.invoke(uri)
            }
            cameraHandler?.post(completeRecording) ?: completeRecording.run()
        }
        if (!started) {
            return
        }
        _state.update { s -> s.copy(
            videoRecordingState = VideoRecordingState(isRecording = true, elapsedMs = 0L)
        ) }
        videoRecordingPausedMs = 0L
        if (sonyMode != null) startSonyFrames() else createPreviewSession(openGeneration = cameraOpenGeneration)
    }

    private fun isCurrentCameraFrontFacing(): Boolean {
        return cachedLensFacing == CameraCharacteristics.LENS_FACING_FRONT ||
            _state.value.getCurrentCameraInfo()?.lensType == LensType.FRONT
    }

    // ==================== 960 fps slow motion (lilac, through the Sony bridge companion app) ====================
    private var slowMotion: SlowMotionRecorder? = null
    private var slowMotionSpec: SlowMotionSpec? = null
    private var slowMotionReader: ImageReader? = null
    private var slowMotionTexture: SurfaceTexture? = null
    private var slowMotionCycling = false // the camera is being closed and reopened on purpose
    /**
     * Starts a slow-motion recording: ordinary video, then a 960 fps burst on [triggerSlowMotion], then ordinary
     * video until [stopVideoRecording]. Rear camera of the lilac phone, video mode, camera open. Returns false when
     * it cannot start. While it runs the camera session has the shape Sony's service needs (see [SlowMotionSpec]).
     */
    fun startSlowMotion(spec: SlowMotionSpec): Boolean {
        val state = _state.value
        if (!DeviceQuirks.isLilac || state.captureMode != CaptureMode.VIDEO || slowMotion != null ||
            state.videoRecordingState.isRecording || state.videoRecordingState.isProcessing ||
            cameraDevice == null || previewSurface == null || isCurrentCameraFrontFacing()
        ) {
            PLog.w(TAG, "Slow motion cannot start now")
            return false
        }
        if (CameraHeat.read(context).level == CameraHeat.Level.STOP) {
            PLog.w(TAG, "Not starting slow motion: too hot")
            return false
        }
        val recorder = SlowMotionRecorder(
            context, spec, state.videoConfig.recordingPath, state.videoConfig.recordingTreeUri, channels = 1,
            orientationDegrees = slowMotionOrientationDegrees(),
            listener = object : SlowMotionRecorder.Listener {
                override fun onEntered() {
                    // the service now waits for a camera session of its shape: reopen the camera, its first session is that one
                    cameraHandler?.post {
                        slowMotionCycling = false
                        slowMotionTexture?.let { openCamera(it) }
                    }
                }

                override fun onRecording() {
                    cameraHandler?.post {
                        _state.update { s -> s.copy(
                            videoRecordingState = VideoRecordingState(isRecording = true, elapsedMs = 0L),
                            slowMotion = s.slowMotion.copy(active = true, canTrigger = true)
                        ) }
                        videoRecordingPausedMs = 0L
                        startVideoRecordingTicker()
                    }
                }

                override fun onBurstProgress(frames: Int) {
                    _state.update { st -> st.copy(slowMotion = st.slowMotion.copy(burstPhase = BurstPhase.CAPTURING, burstFrames = frames, burstTotal = spec.frames)) }
                }

                override fun onBurstDone(arrived: Boolean) {
                    PLog.i(TAG, "Slow-motion burst done, arrived=$arrived")
                    cameraHandler?.post {
                        slowMotionBursts++
                        _state.update { s -> s.copy(slowMotion = s.slowMotion.copy(
                            bursts = slowMotionBursts,
                            canTrigger = slowMotionBursts < SlowMotionSpec.MAX_BURSTS,
                            burstPhase = if (arrived) BurstPhase.DONE else BurstPhase.NONE,
                            burstFrames = if (arrived) spec.frames else 0
                        )) }
                        // the check mark stays for a moment
                        cameraHandler?.postDelayed({
                            _state.update { s -> if (s.slowMotion.burstPhase == BurstPhase.DONE) s.copy(slowMotion = s.slowMotion.copy(burstPhase = BurstPhase.NONE)) else s }
                        }, 2000)
                    }
                }

                override fun onFinished(uri: Uri?) {
                    cameraHandler?.post {
                        endSlowMotion()
                        onVideoSaved?.invoke(uri)
                    }
                }

                override fun onError(message: String) {
                    cameraHandler?.post {
                        endSlowMotion()
                        onCameraError?.invoke(-1, message, false)
                    }
                }
            }
        )
        val texture = previewSurfaceTexture ?: return false
        slowMotion = recorder
        slowMotionSpec = spec
        slowMotionBursts = 0
        _state.update { s -> s.copy(slowMotion = s.slowMotion.copy(bursts = 0)) }
        slowMotionTexture = texture
        // Sony's service changes mode only while no camera device is open (with one open, even without a session,
        // the mode change does not return until it is closed): close the camera, change the mode, reopen the camera
        // in the session shape the service expects.
        slowMotionCycling = true
        closeCameraInternal(preserveVideoRecording = false, clearPendingOpen = false)
        whenCameraClosed { recorder.enter() }
        return true
    }

    /**
     * Rotation for the finished file. Sony's service draws the frames in the camera's own orientation (no
     * SurfaceTexture transform as in the normal video path), so the sensor orientation is added to the phone's rotation.
     */
    private fun slowMotionOrientationDegrees(): Int {
        val deviceRotation = OrientationObserver.captureRotationDegrees.toInt()
        val sensor = _state.value.getCurrentCameraInfo()?.sensorOrientation ?: cachedSensorOrientation
        return Math.floorMod(deviceRotation + sensor, 360)
    }

    private fun whenCameraClosed(attemptsLeft: Int = 60, action: () -> Unit) {
        when {
            cameraDeviceLifecycle == CameraDeviceLifecycle.CLOSED -> action()
            attemptsLeft > 0 -> cameraHandler?.postDelayed({ whenCameraClosed(attemptsLeft - 1, action) }, 50)
            else -> {
                PLog.e(TAG, "The camera did not close for slow motion")
                slowMotion?.abort()
                endSlowMotion()
                onCameraError?.invoke(-1, "The camera would not start slow motion", false)
            }
        }
    }

    /** Fires the 960 fps burst of the running slow-motion recording. */
    fun triggerSlowMotion() {
        if (!_state.value.slowMotion.canTrigger) return
        setSlowMotionCanTrigger(false) // until this burst has arrived
        slowMotion?.trigger()
    }

    private fun setSlowMotionCanTrigger(value: Boolean) {
        _state.update { s -> s.copy(slowMotion = s.slowMotion.copy(canTrigger = value)) }
    }

    /** The switch next to resolution and fps; it only takes effect for the next recording. */
    fun setSlowMotionEnabled(enabled: Boolean, becauseOfResolution: Boolean = false) {
        if (_state.value.videoRecordingState.isRecording || _state.value.videoRecordingState.isProcessing) return
        _state.update { s -> s.copy(slowMotion = s.slowMotion.copy(
            enabled = enabled && s.slowMotion.available,
            resolutionNotice = s.slowMotion.resolutionNotice + if (becauseOfResolution) 1 else 0
        )) }
        refreshVideoCapabilities() // slow motion and Sony's high frame rates exclude each other
    }

    /** Asks the companion once whether 960 fps exists here (off the main thread); the switch appears when it does. */
    private fun checkSlowMotionAvailable() {
        if (slowMotionChecked || !DeviceQuirks.isLilac) return
        slowMotionChecked = true
        Thread {
            val caps = SonyBridgeClient.queryCapabilities(context)
            val ok = caps != null && (SlowMotionSpec.VIEWFINDER_WIDTH to SlowMotionSpec.VIEWFINDER_HEIGHT) in caps.sizes
            PLog.i(TAG, "Slow motion available: $ok ($caps)")
            _state.update { s -> s.copy(slowMotion = s.slowMotion.copy(available = ok)) }
            sonyVideoModes = caps?.videoModes.orEmpty()
            // Sony's rates join the frame-rate choices once known
            if (sonyVideoModes.isNotEmpty()) cameraHandler?.post { refreshVideoCapabilities() }
        }.apply { isDaemon = true }.start()
    }

    private var slowMotionChecked = false
    private var slowMotionBursts = 0
    private var darkSmoothedIso = 0f
    private var lastDarkLogMs = 0L

    /** Watches how much light the scene gives: the ISO it would need at 1/960 s, from the viewfinder's own exposure. */
    private fun updateSlowMotionDark(result: TotalCaptureResult) {
        val sm = _state.value.slowMotion
        if (!sm.available || !sm.enabled) return
        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
        val exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
        val needed = iso * exposureNs / SlowMotionSpec(frames = 91).exposureLimitNs.toFloat()
        darkSmoothedIso = if (darkSmoothedIso == 0f) needed else darkSmoothedIso * 0.9f + needed * 0.1f
        if (SystemClock.elapsedRealtime() - lastDarkLogMs > 1000) {
            lastDarkLogMs = SystemClock.elapsedRealtime()
            PLog.d(TAG, "Slow-motion light: iso=$iso exposure=${exposureNs / 1000} us, needs ISO ${darkSmoothedIso.toInt()} at 1/960 s")
        }
        val dark = if (sm.dark) darkSmoothedIso > SLOW_MOTION_DARK_ISO * 0.8f else darkSmoothedIso > SLOW_MOTION_DARK_ISO
        if (dark != sm.dark) _state.update { s -> s.copy(slowMotion = s.slowMotion.copy(dark = dark)) }
    }

    private fun stopSlowMotion() {
        stopVideoRecordingTicker()
        _state.update { s -> s.copy(videoRecordingState = s.videoRecordingState.copy(isRecording = false, isProcessing = true), slowMotion = s.slowMotion.copy(canTrigger = false)) }
        slowMotion?.stop()
    }

    /** Camera closing or screen left before a normal stop: give Sony's service back at once, no file is saved. */
    private fun abortSlowMotion() {
        slowMotion?.abort()
        endSlowMotion(reopen = false)
    }

    /** Back to the ordinary video session once slow motion is over (saved, failed or aborted). */
    private fun endSlowMotion(reopen: Boolean = true) {
        val reader = slowMotionReader
        slowMotion = null
        slowMotionSpec = null
        slowMotionReader = null
        slowMotionTexture = null
        slowMotionCycling = false
        stopVideoRecordingTicker()
        _state.update { s -> s.copy(videoRecordingState = VideoRecordingState(), slowMotion = s.slowMotion.copy(active = false, canTrigger = false, burstPhase = BurstPhase.NONE)) }
        previewSurfaceTexture?.setDefaultBufferSize(previewBufferSize.width, previewBufferSize.height)
        if (reopen && cameraDevice != null && previewSurface != null) {
            createPreviewSession(openGeneration = cameraOpenGeneration)
        }
        // the old session is closed by the new one; the reader goes after it
        cameraHandler?.post { reader?.close() } ?: reader?.close()
    }

    /**
     * The only session shape Sony's service accepts: a 1280x720 viewfinder and a 1280x720 YUV reader, nothing else,
     * opened in vendor mode 0x8000, with the exposure capped to one frame of the 960 fps capture.
     */
    private fun createSlowMotionSession(device: CameraDevice, surface: Surface, handler: Handler, openGeneration: Long) {
        val spec = slowMotionSpec ?: return
        val sessionGeneration = ++previewSessionGeneration
        pendingVendorSessionParameterRestart = false
        previewSurfaceTexture?.setDefaultBufferSize(SlowMotionSpec.VIEWFINDER_WIDTH, SlowMotionSpec.VIEWFINDER_HEIGHT)
        val reader = slowMotionReader ?: ImageReader.newInstance(
            SlowMotionSpec.VIEWFINDER_WIDTH, SlowMotionSpec.VIEWFINDER_HEIGHT, ImageFormat.YUV_420_888, 2
        ).also { r ->
            r.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, handler)
            slowMotionReader = r
        }
        try {
            previewRequestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.Key(SlowMotionSpec.EXPOSURE_LIMIT_KEY, Long::class.javaObjectType), spec.exposureLimitNs)
            }
            PLog.i(TAG, "Creating slow-motion session: mode 0x${SlowMotionSpec.SESSION_MODE.toString(16)}, exposure cap ${spec.exposureLimitNs} ns")
            device.createCaptureSession(SessionConfiguration(
                SlowMotionSpec.SESSION_MODE,
                listOf(createOutputConfiguration(surface), createOutputConfiguration(reader.surface)),
                Executor { handler.post(it) },
                object : CameraCaptureSession.StateCallback() {
                    override fun onClosed(session: CameraCaptureSession) {
                        invalidateCaptureSession(session, "slow-motion session closed")
                    }

                    override fun onConfigured(session: CameraCaptureSession) {
                        if (openGeneration != cameraOpenGeneration || sessionGeneration != previewSessionGeneration) {
                            safeCloseCaptureSession(session, "stale slow-motion session")
                            return
                        }
                        onSessionConfigured(session, openGeneration, sessionGeneration)
                        // the service wants a settled viewfinder before the recording starts
                        handler.postDelayed({
                            if (sessionGeneration == previewSessionGeneration) slowMotion?.startRecording()
                        }, SlowMotionSpec.VIEWFINDER_SETTLE_MS)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        PLog.e(TAG, "Slow-motion session configuration failed")
                        safeCloseCaptureSession(session, "slow-motion configure failure")
                        slowMotion?.abort()
                        endSlowMotion()
                        onCameraError?.invoke(-1, "The camera would not start slow motion", false)
                    }
                }
            ))
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to create the slow-motion session", e)
            slowMotion?.abort()
            endSlowMotion()
            onCameraError?.invoke(-1, "The camera would not start slow motion", false)
        }
    }

    // ==================== Sony's video route (lilac: 60 and 120 fps through the Sony bridge) ====================

    private var stabiliseNoticeSerial = 0

    /** Sony's video modes the bridge reported (version 3 and later). */
    @Volatile private var sonyVideoModes: List<SonyVideoMode> = emptyList()
    private var sonyVideoBridge: SonyBridgeClient? = null
    /** The mode the bridge entered for the camera now opening or open; its session then has Sony's shape. */
    private var enteredSonyMode: SonyVideoMode? = null
    private var sonyVideoReader: ImageReader? = null
    /** The Sony mode of the last camera session, null when it was an ordinary one: decides one mode change or two. */
    private var lastSonySessionMode: SonyVideoMode? = null

    /** True when going from [before] to [after] enters, leaves or changes Sony's video mode. */
    fun sonyRouteChanges(before: VideoConfig, after: VideoConfig): Boolean =
        before.stabilizationMode != after.stabilizationMode &&
            (before.stabilizationMode.sonyMode != null || after.stabilizationMode.sonyMode != null)

    /** The mode the current video settings need, or null for the camera's own route. */
    private fun wantedSonyVideoMode(): SonyVideoMode? {
        val state = _state.value
        if (!DeviceQuirks.isLilac || state.captureMode != CaptureMode.VIDEO || slowMotion != null ||
            state.slowMotion.enabled || isCurrentCameraFrontFacing()
        ) return null
        val fps = state.videoConfig.fps
        val mode = state.videoConfig.stabilizationMode.sonyMode
            ?: SonyVideoMode.NORMAL.takeIf { fps in state.videoCapabilities.sonyRouteFps }
            ?: return null
        val resolution = state.videoConfig.resolution
        return sonyVideoModes.firstOrNull {
            it.mode == mode && it.fps == fps.fps &&
                maxOf(it.width, it.height) == resolution.longEdge && minOf(it.width, it.height) == resolution.shortEdge
        }
    }

    /**
     * Runs while no camera device is open, just before one opens: Sony's service changes mode only then. Enters the
     * mode the video settings need; if the bridge refuses, the rate falls back to 30 and the screen says so.
     */
    private fun prepareSonyVideoMode() {
        enteredSonyMode = null
        val wanted = wantedSonyVideoMode() ?: return
        val client = sonyVideoBridge ?: SonyBridgeClient(context) {
            PLog.w(TAG, "Sony bridge died while in a Sony video mode")
            cameraHandler?.post { if (enteredSonyMode != null) onSonyVideoFailed() }
        }.also { sonyVideoBridge = it }
        val started = SystemClock.elapsedRealtime()
        val result = try {
            if (!client.connect() || client.version < SonyBridgeClient.VIDEO_MODES_SINCE) -100 else {
                val bridge = client.bridge ?: throw IllegalStateException("bridge gone")
                // Sony's camera software takes its streaming rate from the previous Sony mode change; an ordinary camera
                // session in between resets it to 30 fps. So the mode is changed twice (the second change costs about
                // 200 ms) unless the last session was Sony's at this same mode.
                var r = 0
                repeat(if (lastSonySessionMode == wanted) 1 else 2) {
                    if (r == 0) r = bridge.open(0).takeIf { it != 0 } ?: bridge.enterVideoMode(
                        wanted.mode, SonyVideoMode.PREVIEW_WIDTH, SonyVideoMode.PREVIEW_HEIGHT, wanted.width, wanted.height, wanted.fps
                    )
                }
                r
            }
        } catch (e: Exception) {
            PLog.e(TAG, "Sony video mode change failed", e)
            -99
        }
        PLog.i(TAG, "Sony video mode $wanted entered: result=$result in ${SystemClock.elapsedRealtime() - started} ms")
        if (result == 0) {
            enteredSonyMode = wanted
        } else {
            releaseSonyVideoMode()
            fallBackFromSonyRate()
        }
    }

    /** A recording through Sony's route is running: its frames come from the bridge, not from the camera session. */
    @Volatile private var sonyRecording = false

    private val sonyFrameSink = object : IFrameSink.Stub() {
        override fun onFrame(buffer: HardwareBuffer, sonyTimestampNs: Long, frameId: Int) {
            // Sony stamps frames on the monotonic clock, which stops in deep sleep; audio and the recorder use BOOTTIME.
            val timestampNs = sonyTimestampNs + SystemClock.elapsedRealtimeNanos() - System.nanoTime()
            lastSonyFrameNs = timestampNs
            val bridge = sonyVideoBridge?.bridge
            videoRecorder.submitExternalFrame(buffer, timestampNs) {
                buffer.close()
                runCatching { bridge?.releaseFrame(frameId) }
            }
        }
    }

    /** Sony's prepare and start wait for the service's callbacks (up to seconds): off the camera thread. */
    private fun startSonyFrames() {
        sonyRecording = true
        Thread({
            val result = try {
                sonyVideoBridge?.bridge?.startFrames(sonyFrameSink) ?: -100
            } catch (e: Exception) {
                PLog.e(TAG, "Sony frames did not start", e)
                -99
            }
            PLog.i(TAG, "Sony frames started: result=$result")
            cameraHandler?.post {
                if (result == 0 && videoRecorder.onCameraInputStarted()) {
                    startVideoRecordingTicker()
                } else {
                    sonyRecording = false
                    videoRecorder.forceStop()
                    _state.update { s -> s.copy(videoRecordingState = VideoRecordingState()) }
                    onCameraError?.invoke(-1, "Sony's video route did not start", false)
                }
            }
        }, "sony-frames-start").start()
    }

    /** Sensor time of the newest frame from Sony's route (same clock as elapsedRealtimeNanos). */
    @Volatile private var lastSonyFrameNs = 0L

    /**
     * The file ends at the press. Intelligent Active hands each frame over about 1.5 s after it was taken, so Sony's
     * stop waits until a frame from the press time has arrived (or 2.5 s); then Sony's stop, then the file.
     */
    private fun stopSonyRecording() {
        val pressNs = SystemClock.elapsedRealtimeNanos()
        videoRecorder.endAt(pressNs)
        stopVideoRecordingTicker()
        _state.update { s -> s.copy(
            videoRecordingState = s.videoRecordingState.copy(isRecording = false, isPaused = false, isProcessing = true)
        ) }
        val bridge = sonyVideoBridge?.bridge
        Thread({
            val waitUntil = SystemClock.elapsedRealtime() + 2_500
            while (lastSonyFrameNs < pressNs && SystemClock.elapsedRealtime() < waitUntil) Thread.sleep(10)
            PLog.i(TAG, "Sony tail waited: newest frame ${(lastSonyFrameNs - pressNs) / 1_000_000} ms after the press")
            val result = runCatching { bridge?.stopFrames() }.getOrElse { PLog.e(TAG, "Sony frames stop failed", it); -99 }
            PLog.i(TAG, "Sony frames stopped: result=$result")
            videoRecorder.stopRecording()
        }, "sony-frames-stop").start()
    }

    /** Gives Sony's native session back; only with the camera closed (Sony's order). Slow motion keeps its own. */
    private fun releaseSonyVideoMode() {
        enteredSonyMode = null
        val client = sonyVideoBridge ?: return
        if (slowMotion != null) return
        runCatching { client.bridge?.release() }
        sonyVideoReader?.let { reader -> cameraHandler?.post { reader.close() } ?: reader.close() }
        sonyVideoReader = null
    }

    /**
     * The settings ask for a Sony mode that cannot run now: a Sony stabiliser goes off, a Sony rate goes back to
     * 30 fps, with a notice.
     */
    private fun fallBackFromSonyRate() {
        val config = _state.value.videoConfig
        if (config.stabilizationMode.sonyMode != null) {
            _state.update { s -> s.copy(
                videoConfig = config.copy(stabilizationMode = VideoStabilizationMode.OFF),
                stabiliseNotice = StabiliseNotice(
                    config.stabilizationMode, VideoStabilizationMode.OFF, config.resolution, config.fps.fps,
                    failed = true, serial = ++stabiliseNoticeSerial,
                ),
            ) }
        } else {
            _state.update { s -> s.copy(
                videoConfig = config.copy(fps = VideoFpsPreset.FPS_30),
                slowMotion = s.slowMotion.copy(rateNotice = s.slowMotion.rateNotice + 1),
            ) }
        }
        refreshVideoCapabilities()
    }

    /** The bridge or Sony's session failed while in a Sony mode: reopen at 30 fps. */
    private fun onSonyVideoFailed() {
        fallBackFromSonyRate()
        previewSurfaceTexture?.let { openCamera(it) }
    }

    /**
     * Sony's video session shape: vendor mode 0x8003, a 1280x720 viewfinder and a one-buffer 1280x720 YUV reader,
     * TEMPLATE_RECORD at 30 fps. Sony's service draws the recording itself, from its mode change.
     */
    private fun createSonyVideoSession(device: CameraDevice, surface: Surface, handler: Handler, openGeneration: Long) {
        val sessionGeneration = ++previewSessionGeneration
        pendingVendorSessionParameterRestart = false
        previewSurfaceTexture?.setDefaultBufferSize(SonyVideoMode.PREVIEW_WIDTH, SonyVideoMode.PREVIEW_HEIGHT)
        val reader = sonyVideoReader ?: ImageReader.newInstance(
            SonyVideoMode.PREVIEW_WIDTH, SonyVideoMode.PREVIEW_HEIGHT, ImageFormat.YUV_420_888, 1
        ).also { r ->
            r.setOnImageAvailableListener({ it.acquireNextImage()?.close() }, handler) // one buffer: latest needs two
            sonyVideoReader = r
        }
        try {
            previewRequestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(surface)
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, android.util.Range(30, 30))
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                if (_state.value.videoConfig.torchEnabled) set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
            }
            PLog.i(TAG, "Creating Sony video session for $enteredSonyMode: mode 0x${SonyVideoMode.SESSION_MODE.toString(16)}")
            device.createCaptureSession(SessionConfiguration(
                SonyVideoMode.SESSION_MODE,
                listOf(createOutputConfiguration(surface), createOutputConfiguration(reader.surface)),
                Executor { handler.post(it) },
                object : CameraCaptureSession.StateCallback() {
                    override fun onClosed(session: CameraCaptureSession) {
                        invalidateCaptureSession(session, "Sony video session closed")
                    }

                    override fun onConfigured(session: CameraCaptureSession) {
                        if (openGeneration != cameraOpenGeneration || sessionGeneration != previewSessionGeneration) {
                            safeCloseCaptureSession(session, "stale Sony video session")
                            return
                        }
                        onSessionConfigured(session, openGeneration, sessionGeneration)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        PLog.e(TAG, "Sony video session configuration failed")
                        safeCloseCaptureSession(session, "Sony video configure failure")
                        onSonyVideoFailed()
                    }
                }
            ))
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to create the Sony video session", e)
            onSonyVideoFailed()
        }
    }

    /**
     * Debug builds on lilac: `adb shell am broadcast -a io.github.lilaccamera.SLOWMO -p <package> --es cmd start`
     * (extras `--ei frames 91`, `--ei width 1280 --ei height 720`), then `--es cmd trigger`, then `--es cmd stop`.
     * Needs the camera open in video mode.
     */
    private fun registerSlowMotionDebugReceiver() {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, intent: android.content.Intent) {
                when (intent.getStringExtra("cmd")) {
                    "start" -> cameraHandler?.post {
                        startSlowMotion(SlowMotionSpec(
                            intent.getIntExtra("width", 1280), intent.getIntExtra("height", 720), intent.getIntExtra("frames", 91)
                        ))
                    }
                    "trigger" -> triggerSlowMotion()
                    "stop" -> cameraHandler?.post { stopVideoRecording() }
                }
            }
        }
        context.registerReceiver(receiver, android.content.IntentFilter("io.github.lilaccamera.SLOWMO"), Context.RECEIVER_EXPORTED)
        slowMotionDebugReceiver = receiver
    }
    private fun isOppoSuperStabilizationActive(): Boolean =
        oppoSuperStabilizationEnabled && DeviceUtil.isOppo &&
            _state.value.videoConfig.effectiveInputMode.allowsOppoSuperStabilization()

    private fun resolveVideoSessionOperatingMode(): Int {
        if (!isOppoSuperStabilizationActive()) {
            return SessionConfiguration.SESSION_REGULAR
        }
        return if (isCurrentCameraFrontFacing()) {
            OPPO_SUPER_STABILIZATION_FRONT_SESSION_MODE
        } else {
            OPPO_SUPER_STABILIZATION_REAR_SESSION_MODE
        }
    }

    private fun shouldUseVideoEnhancedStabilization(): Boolean {
        val state = _state.value
        return state.videoConfig.stabilizationMode == VideoStabilizationMode.ENHANCED &&
            state.captureMode == CaptureMode.VIDEO &&
            VideoStabilizationMode.ENHANCED in
                state.videoCapabilities.availableStabilizationModes &&
            !isCurrentCameraFrontFacing() &&
            realtimeStabilizationCoordinator.isCurrentCameraSupported
    }

    private fun shouldUseAlgorithmicStabilization(): Boolean {
        val state = _state.value
        return when (state.captureMode) {
            CaptureMode.PHOTO -> state.isPhotoPreviewStabilizationEnabled &&
                realtimeStabilizationCoordinator.isCurrentCameraSupported
            CaptureMode.VIDEO -> shouldUseVideoEnhancedStabilization()
        }
    }

    private fun currentStabilizationCameraId(): String {
        return activeOutputPhysicalCameraId
            ?.takeIf { it.isNotEmpty() }
            ?: getActiveOpenCameraId()
    }

    private fun isEnhancedStabilizationUnavailableForCurrentCamera(): Boolean {
        return currentStabilizationCameraId() in enhancedStabilizationUnavailableCameraIds
    }

    private fun resolvePreviousVideoStabilizationMode(
        availableModes: List<VideoStabilizationMode>
    ): VideoStabilizationMode {
        return previousVideoStabilizationMode.takeIf { mode ->
            mode != VideoStabilizationMode.ENHANCED && mode in availableModes
        } ?: when {
            VideoStabilizationMode.OIS in availableModes -> VideoStabilizationMode.OIS
            VideoStabilizationMode.EIS in availableModes -> VideoStabilizationMode.EIS
            else -> VideoStabilizationMode.OFF
        }
    }

    private fun preferredHardwareVideoStabilizationMode(): VideoStabilizationMode {
        val availableModes = _state.value.videoCapabilities.availableStabilizationModes
        return when {
            VideoStabilizationMode.OIS in availableModes -> VideoStabilizationMode.OIS
            VideoStabilizationMode.EIS in availableModes -> VideoStabilizationMode.EIS
            else -> VideoStabilizationMode.OFF
        }
    }

    internal fun captureVideoFrame(onCaptured: (VideoFrameSnapshot) -> Unit): Boolean =
        videoRecorder.requestFrameSnapshot(onCaptured)

    fun pauseVideoRecording() {
        if (!_state.value.videoRecordingState.isRecording || _state.value.videoRecordingState.isPaused) return
        if (_state.value.videoConfig.effectiveInputMode == VideoInputMode.OES && !sonyRecording &&
            !updateOesVideoRepeatingTarget(false)
        ) return
        videoRecorder.pauseRecording()
        videoRecordingPauseStartElapsedMs = SystemClock.elapsedRealtime()
        _state.update { s -> s.copy(
            videoRecordingState = _state.value.videoRecordingState.copy(isPaused = true)
        ) }
    }

    fun resumeVideoRecording() {
        if (!_state.value.videoRecordingState.isRecording || !_state.value.videoRecordingState.isPaused) return
        if (_state.value.videoConfig.effectiveInputMode == VideoInputMode.OES && !sonyRecording &&
            !updateOesVideoRepeatingTarget(true)
        ) return
        videoRecorder.resumeRecording()
        videoRecordingPausedMs += SystemClock.elapsedRealtime() - videoRecordingPauseStartElapsedMs
        _state.update { s -> s.copy(
            videoRecordingState = _state.value.videoRecordingState.copy(isPaused = false)
        ) }
    }

    fun stopVideoRecording() {
        if (!_state.value.videoRecordingState.isRecording) return
        if (slowMotion != null) {
            stopSlowMotion()
            return
        }
        if (sonyRecording) {
            stopSonyRecording()
            return
        }
        videoCaptureStatsWindowStartMs = 0L
        videoCaptureStatsFrames = 0
        videoCaptureStatsFirstTimestampNs = 0L
        stopVideoRecordingTicker()
        _state.update { s -> s.copy(
            videoRecordingState = _state.value.videoRecordingState.copy(
                isRecording = false,
                isPaused = false,
                isProcessing = videoRecorder.isRecording()
            )
        ) }
        previewRequestBuilder?.apply {
            applyWhiteBalanceSettings(this, _state.value, isCapture = false)
            updatePreview()
        }
        if (_state.value.videoConfig.effectiveInputMode == VideoInputMode.OES) {
            updateOesVideoRepeatingTarget(false)
        }
        videoRecorder.stopRecording()
        if (pendingVendorSessionParameterRestart && cameraDevice != null && previewSurface != null) {
            PLog.d(TAG, "Restarting preview session after recording for pending vendor session parameter change")
            createPreviewSession(openGeneration = cameraOpenGeneration)
        }
    }

    private fun updateOesVideoRepeatingTarget(includeVideoSurface: Boolean): Boolean {
        val device = cameraDevice ?: return false
        val session = captureSession ?: return false
        val previewTarget = previewSurface ?: return false
        val videoTarget = videoRecorder.cameraInputSurface
        if (includeVideoSurface && videoTarget == null) return false
        return try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            val defaultAperture = builder.get(CaptureRequest.LENS_APERTURE)
            builder.apply {
                addTarget(previewTarget)
                if (includeVideoSurface) videoTarget?.let(::addTarget)
                applyBaseCameraSettings(this, isCapture = false)
            }
            session.setRepeatingRequest(builder.build(), previewCallback, cameraHandler)
            previewRequestBuilder = builder
            defaultPreviewAperture = defaultAperture
            true
        } catch (error: Exception) {
            PLog.e(TAG, "Failed to update OES recording target", error)
            false
        }
    }

    private fun resolveDedicatedVideoOrientationHintDegrees(orientationOffsetDegrees: Int): Int {
        // UI 在反向竖屏时保持 0°，录像必须使用包含 180° 的拍摄方向。
        val captureRotationDegrees = OrientationObserver.captureRotationDegrees.toInt()
        val orientationHintDegrees = resolveSurfaceTextureVideoOrientationDegrees(
            deviceRotationDegrees = captureRotationDegrees,
            calibrationOffsetDegrees = orientationOffsetDegrees,
        )
        PLog.d(
            TAG,
            "Video orientation: capture=$captureRotationDegrees, " +
                "calibrationOffset=$orientationOffsetDegrees, orientationHint=$orientationHintDegrees"
        )
        return orientationHintDegrees
    }

// ==================== 延时拍摄和网格线 ====================

    /**
     * 设置延时拍摄秒数
     */
    fun setTimerSeconds(seconds: Int) {
        _state.update { s -> s.copy(timerSeconds = seconds) }
    }

    /**
     * 设置倒计时值（用于UI显示）
     */
    fun setCountdownValue(value: Int) {
        _state.update { s -> s.copy(countdownValue = value) }
    }

    fun setGridOverlay(visible: Boolean, style: GridStyle) {
        _state.update { it.copy(showGrid = visible, gridStyle = style) }
    }

    internal fun setRawPreviewLevelOverrides(overrides: Map<String, RawPreviewLevelOverrides>) {
        rawPreviewLevelOverrides = overrides
    }

    fun setRawCfaCorrectionModes(modes: Map<String, String>) {
        val previous = _state.value
        _state.update { it.copy(rawCfaCorrectionModes = modes.toMap()) }
        val state = _state.value
        val wasQuadBayer = rawPreviewCfaOverride(previous)?.let(RawMetadata::isQuadBayer) == true
        val isQuadBayer = rawPreviewCfaOverride(state)?.let(RawMetadata::isQuadBayer) == true
        if (!state.isProfessionalMode || requestedRawPreviewStream != RawPreviewStream.RAW ||
            !wasQuadBayer || isQuadBayer
        ) return
        val handler = cameraHandler ?: return
        handler.post(object : Runnable {
            override fun run() {
                val current = _state.value
                if (current.currentCameraId != state.currentCameraId || !current.isProfessionalMode ||
                    requestedRawPreviewStream != RawPreviewStream.RAW ||
                    rawPreviewReader != null || cameraDevice == null || previewSurface == null ||
                    rawPreviewCfaOverride(current)?.let(RawMetadata::isQuadBayer) == true
                ) return
                if (current.isCapturing || photoCaptures.isNotEmpty()) {
                    handler.postDelayed(this, RAW_PREVIEW_FALLBACK_RETRY_MS)
                } else {
                    createPreviewSession(openGeneration = cameraOpenGeneration)
                }
            }
        })
    }

    /**
     * Another app's photo is a quick one: always stacked, whatever the settings say, and at most
     * 12 MP from the back cameras and 2 MP from the front.
     */
    var quickCapture = false

    private fun quickCap(megapixels: Int, limit: Int): Int = when {
        !quickCapture -> megapixels
        megapixels == 0 -> limit
        else -> minOf(megapixels, limit)
    }

    fun setMultiFrameOutputScale(outputScale: Float?) {
        val currentState = _state.value
        val normalizedScale = (outputScale ?: MultiFrameConfig.DEFAULT_SUPER_RESOLUTION_SCALE.takeIf { quickCapture })
            ?.let(MultiFrameConfig::normalizeOutputScale)
        _state.update { s -> s.copy(
            multiFrameOutputScale = normalizedScale,
        ) }
    }

    fun setUseMultipleExposure(useMultipleExposure: Boolean) {
        _state.update { s -> s.copy(useMultipleExposure = useMultipleExposure) }
        syncZslStream("multiple exposure: $useMultipleExposure")
    }

    fun onHdrBracketFramesCollected() {
        _state.update { s -> s.copy(
            hdrBracketCapturing = false,
            hdrBracketFrameCount = 0
        ) }
    }

    fun setJpgMultiFrameDenoiseFrameCount(frameCount: Int) {
        _state.update { s -> s.copy(
            jpgMultiFrameDenoiseFrameCount = MultiFrameConfig.normalizeDenoiseFrameCount(frameCount),
        ) }
    }

    internal fun setRawTuningFrameCounts(configuration: RawTuningConfiguration) {
        _state.update { it.withRawTuningFrameCounts(configuration) }
    }

    private fun CameraState.withRawTuningFrameCounts(configuration: RawTuningConfiguration): CameraState {
        val common = configuration.settingsForLens(null)
        val bundledLenses = RawTuningConfiguration.bundled.lenses
        val scopeKeys = bundledLenses.keys + configuration.lenses.keys
        fun effectiveFrameCount(key: String, field: (RawTuningOverride) -> Int?): Int? =
            configuration.lenses[key]?.let(field) ?: bundledLenses[key]?.let(field)
        return copy(
            hdrPlusFrameCount = common.hdrPlusFrameCount,
            ultraHighResolutionFrameCount = common.ultraHighResolutionFrameCount,
            hdrPlusFrameCountsByCameraId = scopeKeys.mapNotNull { key ->
                effectiveFrameCount(key, RawTuningOverride::hdrPlusFrameCount)?.let { key to it }
            }.toMap(),
            ultraHighResolutionFrameCountsByCameraId = scopeKeys.mapNotNull { key ->
                effectiveFrameCount(key, RawTuningOverride::ultraHighResolutionFrameCount)?.let { key to it }
            }.toMap(),
        )
    }

    fun setHdrPlusMergeMode(mode: MgcRawMaxMode) {
        val currentState = _state.value
        _state.update { s -> s.copy(
            hdrPlusMergeMode = mode,
            hdrPlusBracketExposureEnabled = currentState.hdrPlusBracketExposureEnabled &&
                mode.supportsBracketExposure,
        ) }
    }

    /** Photo mode HDR ratio: above 1 the shot is bracketed, its frames at most log2(ratio) EV from normal. */
    fun setPhotoHdrRatio(ratio: Float) {
        val r = RawSceneExposureMath.normalizeConfiguredMaxHdrRatio(ratio)
        _state.update { s -> s.copy(photoHdrRatio = r, useJpgMaxHdrComposition = r > RawSceneExposureMath.MIN_CONFIGURED_MAX_HDR_RATIO) }
    }

    fun setHdrPlusBracketExposureEnabled(enabled: Boolean) {
        val currentState = _state.value
        val bracketExposureEnabled = enabled && currentState.hdrPlusMergeMode.supportsBracketExposure
        _state.update { s -> s.copy(
            hdrPlusBracketExposureEnabled = bracketExposureEnabled,
        ) }
    }

    fun setHdrPlusLongFrameExposureEv(value: Float) {
        _state.update { s -> s.copy(
            hdrPlusLongFrameExposureEv = MultiFrameConfig.normalizeLongFrameExposureEv(value),
        ) }
    }

    fun setHdrPlusShortFrameExposureEv(value: Float) {
        _state.update { s -> s.copy(
            hdrPlusShortFrameExposureEv = MultiFrameConfig.normalizeShortFrameExposureEv(value),
        ) }
    }


    fun setCapturingLivePhoto(enabled: Boolean) {
        _state.update { s -> s.copy(isCapturingLivePhoto = enabled) }
    }

    fun setApplyUltraHDR(enabled: Boolean) {
        _state.update { s -> s.copy(applyUltraHDR = enabled) }
    }

// ==================== 拍照 ====================

    private fun supportsAfTrigger(afMode: Int): Boolean {
        return afMode == CaptureRequest.CONTROL_AF_MODE_AUTO ||
            afMode == CaptureRequest.CONTROL_AF_MODE_MACRO ||
            afMode == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE ||
            afMode == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
    }

    private fun resolveValidFocusDistance(result: CaptureResult?, state: CameraState): Float? {
        val resultDistance = result?.get(CaptureResult.LENS_FOCUS_DISTANCE)
            ?.takeIf { it.isFinite() && it >= 0f }
        if (resultDistance != null) return resultDistance
        return if (!state.isAutoFocus) {
            state.focusDistance.takeIf { it.isFinite() && it >= 0f }
        } else {
            null
        }
    }

    private fun submitOneShotAfTrigger(
        afMode: Int,
        reason: String,
    ): Boolean {
        val session = captureSession ?: return false
        val builder = previewRequestBuilder ?: return false
        var submitted = false
        try {
            builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            applyLaserKey(builder)
            pointAfTriggerPending = true
            session.capture(buildRawMeteredRequest(builder), previewCallback, cameraHandler)
            submitted = true
        } catch (e: Exception) {
            pointAfTriggerPending = false
            PLog.e(TAG, "Failed to submit one-shot AF trigger for $reason", e)
        } finally {
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
        }

        if (submitted) {
            try {
                submitRegularPreviewRequest(session, builder)
            } catch (e: Exception) {
                // The one-shot request is already queued and its callback can still complete the lock.
                PLog.w(TAG, "Unable to resume IDLE repeating request after $reason AF trigger", e)
            }
        }
        return submitted
    }

    private fun prepareCaptureLighting(
        device: CameraDevice,
        reader: ImageReader,
        baseExposureResult: CaptureResult?,
        currentState: CameraState,
    ) {
        val useMultiFrameTorch = shouldUseMultiFrameTorch(currentState)
        val needsPrecapture =
            isFlashSupported &&
            isAePrecaptureSupported() &&
            currentState.flashMode == CameraMetadata.FLASH_MODE_SINGLE &&
            usesCameraAutoExposure(currentState) &&
            resolveStillFlashAeMode() != CaptureRequest.CONTROL_AE_MODE_OFF

        if (useMultiFrameTorch) {
            pendingCaptureDevice = device
            pendingCaptureReader = reader
            pendingCaptureBaseExposureResult = baseExposureResult
            isMultiFrameTorchCaptureActive = true
            PLog.d(TAG, "Starting multi-frame torch warm-up")
            runMultiFrameTorchWarmupSequence { torchResult ->
                pendingCaptureBaseExposureResult = torchResult ?: pendingCaptureBaseExposureResult
                runCaptureSequence()
            }
        } else if (needsPrecapture) {
            pendingCaptureDevice = device
            pendingCaptureReader = reader
            pendingCaptureBaseExposureResult = baseExposureResult
            PLog.d(TAG, "启动状态机拍照流程")
            runPrecaptureSequence()
        } else {
            PLog.d(TAG, "直接拍照")
            performCapture(device, reader, baseExposureResult)
        }
    }

    private fun canUseRawZsl(state: CameraState): Boolean =
        ultraHighResolutionAttempt == null && state.isProfessionalMode &&
            state.flashMode == CameraMetadata.FLASH_MODE_OFF &&
            !state.isHdrPlusBracketExposureEnabled &&
            !shouldApplyRawMinShutterLimit(state) &&
            (usesCameraAutoExposure(state) || coercePreviewExposureTime(state) == state.shutterSpeed)

    private fun takeRawZslFrames(
        state: CameraState,
        reader: ImageReader,
        shutterElapsedNs: Long,
    ): List<RawZslFrameCache.Frame> {
        if (reader !== rawPreviewReader || !canUseRawZsl(state) ||
            state.isFocusing || previewUpdateScheduled.get()
        ) return emptyList()
        val repeatingRequest = rawZslRepeatingRequest ?: return emptyList()
        val frameCount = state.activeMultiFrameCount
        // Auto-exposure Live Photo keeps its existing AE mode throughout capture.
        val canTopUp = supportsManualSensorExposure && (!state.isLivePhotoEnabled || !usesCameraAutoExposure(state))
        val eligible = { frame: RawZslFrameCache.Frame ->
            frame.result.request === repeatingRequest && frame.cameraId == rawZslCameraId &&
                matchesRawZslCapture(frame, state)
        }
        return rawZslCache.takeLatest(
            nowElapsedNs = SystemClock.elapsedRealtimeNanos(),
            frameLimit = frameCount,
            minimumCount = if (canTopUp) 1 else frameCount,
            isAnchor = { isRawZslFrameFresh(it, shutterElapsedNs) && eligible(it) },
            isCompatible = { anchor, prior -> eligible(prior) && matchesRawZslStack(anchor, prior) },
        )
    }

    private fun matchesRawZslStack(anchor: RawZslFrameCache.Frame, frame: RawZslFrameCache.Frame): Boolean {
        val reference = anchor.sourceResult
        val candidate = frame.sourceResult
        return candidate.get(CaptureResult.SENSOR_EXPOSURE_TIME) == reference.get(CaptureResult.SENSOR_EXPOSURE_TIME) &&
            candidate.get(CaptureResult.SENSOR_SENSITIVITY) == reference.get(CaptureResult.SENSOR_SENSITIVITY) &&
            candidate.get(CaptureResult.LENS_APERTURE) == reference.get(CaptureResult.LENS_APERTURE) &&
            candidate.get(CaptureResult.LENS_FOCUS_DISTANCE) == reference.get(CaptureResult.LENS_FOCUS_DISTANCE) &&
            candidate.get(CaptureResult.SCALER_CROP_REGION) == reference.get(CaptureResult.SCALER_CROP_REGION) &&
            candidate.get(CaptureResult.CONTROL_ZOOM_RATIO) == reference.get(CaptureResult.CONTROL_ZOOM_RATIO)
    }

    private fun isRawZslFrameFresh(frame: RawZslFrameCache.Frame, shutterElapsedNs: Long): Boolean {
        // The result's sensor clock can be compared with the shutter only on REALTIME devices.
        val frameElapsedNs = if (
            frame.sensorTimestampSource == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        ) frame.timestampNs else frame.arrivedElapsedNs
        return shutterElapsedNs - frameElapsedNs in 0L until rawZslCache.maxAgeNs
    }

    private fun matchesRawZslCapture(frame: RawZslFrameCache.Frame, state: CameraState): Boolean {
        val request = frame.result.request
        val result = frame.sourceResult
        val exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return false
        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return false
        if (exposureNs !in 1L until rawZslCache.maxAgeNs || iso <= 0 ||
            request.get(CaptureRequest.FLASH_MODE) != CaptureRequest.FLASH_MODE_OFF ||
            result.get(CaptureResult.LENS_STATE) == CaptureResult.LENS_STATE_MOVING
        ) return false
        when (result.get(CaptureResult.FLASH_STATE) ?: frame.result.get(CaptureResult.FLASH_STATE)) {
            CaptureResult.FLASH_STATE_FIRED, CaptureResult.FLASH_STATE_PARTIAL -> return false
        }
        when (result.get(CaptureResult.CONTROL_AF_STATE) ?: frame.result.get(CaptureResult.CONTROL_AF_STATE)) {
            CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN,
            CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN,
            CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED,
            CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED -> return false
        }
        if (!usesCameraAutoExposure(state)) {
            return request.get(CaptureRequest.CONTROL_AE_MODE) == CaptureRequest.CONTROL_AE_MODE_OFF &&
                request.get(CaptureRequest.SENSOR_SENSITIVITY) == state.iso &&
                request.get(CaptureRequest.SENSOR_EXPOSURE_TIME) == state.shutterSpeed
        }
        when (result.get(CaptureResult.CONTROL_AE_STATE) ?: frame.result.get(CaptureResult.CONTROL_AE_STATE)) {
            CaptureResult.CONTROL_AE_STATE_SEARCHING,
            CaptureResult.CONTROL_AE_STATE_PRECAPTURE,
            CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED -> return false
        }
        val compensation = request.get(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION) ?: 0
        return request.get(CaptureRequest.CONTROL_AE_MODE) == resolveSupportedAeMode(CaptureRequest.CONTROL_AE_MODE_ON) &&
            compensation == state.exposureCompensation
    }

    /**
     * 拍照
     */
    internal fun capture(
        cameraId: String,
        rawTuningConfiguration: RawTuningConfiguration,
        photoCaptureOptions: PhotoCaptureOptions,
        onAccepted: ((Long) -> Unit)? = null,
    ) {
        val shutterElapsedNs = SystemClock.elapsedRealtimeNanos()
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post {
                captureAt(shutterElapsedNs, cameraId, rawTuningConfiguration, photoCaptureOptions, onAccepted)
            }
            return
        }
        captureAt(shutterElapsedNs, cameraId, rawTuningConfiguration, photoCaptureOptions, onAccepted)
    }

    private fun captureAt(
        shutterElapsedNs: Long,
        cameraId: String,
        rawTuningConfiguration: RawTuningConfiguration,
        photoCaptureOptions: PhotoCaptureOptions,
        onAccepted: ((Long) -> Unit)?,
    ) {
        val currentState = _state.value
        if (currentState.currentCameraId != cameraId) return
        val state = currentState.withRawTuningFrameCounts(rawTuningConfiguration)
        if (state.captureMode != CaptureMode.PHOTO) return
        if (state.ultraHighResolutionEnabled != (ultraHighResolutionAttempt != null)) return
        ultraHighResolutionAttempt?.let { attempt ->
            if (state.currentCameraId != attempt.cameraId) return
            if (!state.ultraHighResolutionEnabled || !state.isPreviewActive || photoCaptures.isNotEmpty()) return
            if (acquiredUltraHighResolutionStills.get() + state.activeMultiFrameCount >
                MultiFrameConfig.MAX_ULTRA_HIGH_RESOLUTION_FRAME_COUNT
            ) return
        }
        if (state.isCapturing) {
            PLog.d(TAG, "Ignoring capture request while a capture is already active")
            showCaptureBusyMessage()
            return
        }
        val device = cameraDevice ?: return
        val reader = imageReader ?: return
        if (captureSession == null) return
        if (isRawCaptureReader(reader) && rawBlockedUntilAppRestart) {
            PLog.w(TAG, "RAW capture blocked: lilac RAW failed again after a camera reopen")
            showLongToast(com.hinnka.mycamera.R.string.raw_hal_restart_required)
            return
        }
        val cachedFrames = ArrayDeque(takeRawZslFrames(state, reader, shutterElapsedNs))
        val cachedLivePhotoCapture = if (state.isLivePhotoEnabled) {
            cachedFrames.peekLast()?.let { livePhotoRecorder.snapshotAt(it.timestampNs / 1_000L) }
        } else null
        if (state.isLivePhotoEnabled && cachedLivePhotoCapture == null) {
            cachedFrames.forEach(RawZslFrameCache.Frame::close)
            cachedFrames.clear()
        }
        if (cachedFrames.isEmpty()) clearRawZslFrames()
        val shot = reservePhotoCapture(state, reader, photoCaptureOptions, cachedFrames = cachedFrames)
        if (shot == null) {
            cachedFrames.forEach(RawZslFrameCache.Frame::close)
            cachedLivePhotoCapture?.let(livePhotoRecorder::cancelCapture)
            return
        }
        activePhotoCapture = shot
        shot.livePhotoCapture = cachedLivePhotoCapture
        _state.update { it.copy(isCapturing = true, photoCaptureProgress = null) }
        try {
            onAccepted?.invoke(shot.id)
        } catch (e: Exception) {
            cachedFrames.forEach(RawZslFrameCache.Frame::close)
            failPhotoCapture(shot, "capture acceptance callback failed")
            finishPhotoCaptureSequence(shot, successful = false)
            PLog.e(TAG, "Capture acceptance callback failed", e)
            return
        }

        try {
            if (state.isLivePhotoEnabled && cachedLivePhotoCapture == null) {
                shot.livePhotoCapture = livePhotoRecorder.snapshot()
            }

            if (!state.isLivePhotoEnabled) {
                // 播放快门音效
                onPlayShutterSound?.invoke()
            }

            val anchor = cachedFrames.peekLast()
            if (anchor != null) {
                rawZslCache.discardThrough(anchor.timestampNs)
                shot.rawZslAnchorTimestampNs = anchor.timestampNs
                while (!shot.failed) {
                    val frame = cachedFrames.pollFirst() ?: break
                    // The regular capture path now owns this frame's lease.
                    processAndTriggerCapture(frame.image, frame.result, shot, fromRawZsl = true)
                }
                shot.cachedAnchorInfo = shot.frames[anchor.timestampNs]?.captureInfo
                if (shot.cachedAnchorInfo == null) {
                    finishPhotoCaptureSequence(shot, successful = false)
                    return
                }
                PLog.i(
                    TAG,
                    "RAW ZSL capture: id=${shot.id} cached=${shot.cachedFrameCount} " +
                        "fresh=${shot.freshFrameCount} anchor=${anchor.result.frameNumber}",
                )
                if (shot.freshFrameCount == 0) {
                    finishPhotoCaptureSequence(shot, successful = true)
                } else {
                    lastCaptureResult = null
                    burstGyroRecorder.start(cameraHandler)
                    performCapture(device, reader, baseExposureResult = anchor.sourceResult)
                }
                return
            }

            val baseExposureResult = lastCaptureResult
            // 关键修复：每次拍照前重置拍摄结果
            lastCaptureResult = null
            PLog.i(
                TAG,
                "开始拍照 - 闪光模式: ${_state.value.flashMode}, ISO模式: ${if (_state.value.isIsoAuto) "自动" else "手动(${_state.value.iso})"}"
            )
            // 只有在【自动曝光 + 单次闪光】时才使用预闪流程
            // 手动曝光模式下，AE_PRECAPTURE_TRIGGER 不生效（因为 AE_MODE=OFF），直接拍照
            val currentState = if (isRawCaptureReader(reader)) shot.state else _state.value
            if (currentState.requiresMultiFrameCaptureSequence) {
                burstGyroRecorder.start(cameraHandler)
                ambientLightReader.start(cameraHandler)
            }
            nightPlan = null
            val planNight = isNightPlanCandidate(currentState)
            _state.update { s -> s.copy(nightShotPlan = null, nightSteadying = planNight) }
            if (planNight) {
                zslSkipReason(shot.state, reader)?.let(::logZslSkip)
                // Measure how steady the phone is before choosing the exposure.
                val start = { startNightCapture(device, reader, baseExposureResult) }
                cameraHandler?.postDelayed(start, NightCapturePlanner.STEADINESS_WINDOW_MS) ?: start()
            } else if (!startZslCapture(shot, reader, baseExposureResult)) {
                prepareCaptureLighting(device, reader, baseExposureResult, currentState)
            }

        } catch (e: Exception) {
            PLog.e(TAG, "Failed to capture", e)
            PLog.e(TAG, "拍照失败", e)
            _state.update { s -> s.copy(isCapturing = false) }
            stopShotSensors()
            resetPreviewAfterCapture()
        } finally {
            cachedFrames.forEach(RawZslFrameCache.Frame::close)
        }
    }

    // The plan sets the exposure by hand, so a camera without manual exposure (lilac's front) shoots at once.
    private fun isNightPlanCandidate(state: CameraState): Boolean =
        state.isNightMode &&
            isManualSensorSupported && availableAeModes.contains(CaptureRequest.CONTROL_AE_MODE_OFF) &&
            state.isJpgMaxEnabled &&
            !state.isJpgMaxHdrEnabled &&
            state.requiresMultiFrameCaptureSequence &&
            state.isAutoExposure &&
            !shouldUseMultiFrameTorch(state)

    private fun startNightCapture(device: CameraDevice, reader: ImageReader, baseExposureResult: CaptureResult?) {
        try {
            check(cameraDevice === device && imageReader === reader && captureSession != null) {
                "camera changed while measuring steadiness"
            }
            nightPlan = planNightCapture(_state.value, reader, baseExposureResult)?.also { plan ->
                activePhotoCapture?.let {
                    it.state = it.state.copy(nightBrightenGain = plan.brightenGain, nightShotPlan = plan)
                }
            }
            // The burst reads its frame count from the state, so the plan goes there before it starts.
            _state.update { s -> s.copy(nightShotPlan = nightPlan, nightSteadying = false) }
            prepareCaptureLighting(device, reader, baseExposureResult, _state.value)
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to start low-light capture", e)
            nightPlan = null
            _state.update { s -> s.copy(nightShotPlan = null, nightSteadying = false) }
            _state.update { s -> s.copy(isCapturing = false) }
            stopShotSensors()
            resetPreviewAfterCapture()
        }
    }

    private fun planNightCapture(
        state: CameraState,
        reader: ImageReader,
        baseExposureResult: CaptureResult?,
    ): NightCapturePlan? {
        val characteristics = getActiveOpenCameraCharacteristics()
        val aeIso = baseExposureResult?.get(CaptureResult.SENSOR_SENSITIVITY)?.takeIf { it > 0 }
        val aeExposureNs = baseExposureResult?.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.takeIf { it > 0L }
        val focalMm = characteristics?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.firstOrNull()?.takeIf { it > 0f }
        val sensorWidthMm = characteristics?.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            ?.width?.takeIf { it > 0f }
        val shake = burstGyroRecorder.recentAngularSpeed(NightCapturePlanner.STEADINESS_WINDOW_MS * 1_000_000L)
        val manualExposure = isManualSensorSupported &&
            availableAeModes.contains(CaptureRequest.CONTROL_AE_MODE_OFF)
        if (!manualExposure || aeIso == null || aeExposureNs == null || focalMm == null ||
            sensorWidthMm == null || shake == null
        ) {
            PLog.w(
                TAG,
                "Low-light plan unavailable: manual=$manualExposure aeIso=$aeIso aeShutter=$aeExposureNs " +
                    "focal=$focalMm sensorWidth=$sensorWidthMm shake=$shake",
            )
            return null
        }
        // The frame spans the sensor's long side, so this is the focal length in frame pixels.
        val focalPx = focalMm / sensorWidthMm * maxOf(reader.width, reader.height)
        val plan = NightCapturePlanner.plan(
            aeIso = aeIso,
            aeExposureNs = aeExposureNs,
            angularSpeedRadS = shake,
            focalLengthPx = focalPx,
            frames = state.nightFrameCount,
            isoRange = state.getIsoRange(),
            exposureRangeNs = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE),
            fast = state.nightFast,
            holdMs = state.nightHoldMs,
        )
        PLog.i(
            TAG,
            "Low-light plan: shake=%.4f rad/s focalPx=%.0f ae=ISO%d %.1fms -> frames=%d ISO%d %.1fms gain=%.2f".format(
                shake, focalPx, aeIso, aeExposureNs / 1e6, plan.frames,
                plan.iso, plan.exposureTimeNs / 1e6, plan.brightenGain,
            ),
        )
        return plan
    }

    private fun performHdrBracketCapture(
        device: CameraDevice,
        reader: ImageReader,
        session: CameraCaptureSession,
        zeroEvFrameCount: Int,
        playShutterSound: Boolean,
        baseExposureResult: CaptureResult?
    ) {
        val currentState = _state.value
        val normalizedZeroEvFrameCount = zeroEvFrameCount.coerceIn(
            0,
            MultiFrameConfig.MAX_FRAME_COUNT
        )
        val evOffsets = buildHdrBracketEvOffsets(normalizedZeroEvFrameCount)
        val hdrFrameCount = evOffsets.size
        _state.update { s -> s.copy(
            isCapturing = true,
            hdrBracketCapturing = true,
            hdrBracketFrameCount = hdrFrameCount
        ) }

        // Ring frames taken for this bracket until the shot owns them.
        var ringFrames = emptyList<ZslFrame>()
        try {
            if (playShutterSound && !_state.value.isLivePhotoEnabled) {
                onPlayShutterSound?.invoke()
            }
            val shot = activePhotoCapture ?: error("Missing HDR capture reservation")
            val captureOptions = shot.photoCaptureOptions
            val manualBaseExposure = resolveHdrBracketManualBaseExposure(currentState, baseExposureResult)
            logHdrBracketBaseExposure(currentState, baseExposureResult, manualBaseExposure)
            val longShutterLimitNs = hdrBracketLongShutterLimitNs(reader, manualBaseExposure?.second)
            PLog.i(TAG, "HDR bracket plan: evs=$evOffsets longShutterLimit=${longShutterLimitNs / 1e6}ms")
            val zeroEvIndices = evOffsets.indices.filter { evOffsets[it] == 0f }
            val ring = zslRing
            val accept = if (ring != null && baseExposureResult != null && zslEligible(shot.state, reader)) {
                zslFrameFilter(baseExposureResult)
            } else {
                null
            }
            if (ring != null && accept != null) ringFrames = ring.takeNewest(zeroEvIndices.size, accept)
            // Other skip reasons were logged when the press started.
            if (ringFrames.isEmpty() && ring != null && zslEligible(shot.state, reader)) logZslSkip("no matching frame")
            // The ring stands in for the first 0 EV requests; the rest of the bracket is captured as before.
            val burstIndices = evOffsets.indices - zeroEvIndices.take(ringFrames.size).toSet()
            if (accept != null) {
                PLog.i(TAG, "zsl bracket k=${ringFrames.size} burst0ev=${zeroEvIndices.size - ringFrames.size} " +
                    "evs=${burstIndices.map(evOffsets::get)} reference=${ringFrames.lastOrNull()?.timestampNs} " +
                    "press=${baseExposureResult?.get(CaptureResult.SENSOR_TIMESTAMP)}")
            }
            val requests = burstIndices.map { index ->
                val evOffset = evOffsets[index]
                device.createCaptureRequest(captureOptions.template.camera2Value).apply {
                    setTag(index)
                    addTarget(reader.surface)
                    applyBaseCameraSettings(
                        builder = this,
                        isCapture = true,
                        isRawCapture = false,
                        disableZslForHdrCapture = true,
                        currentState = currentState,
                    )
                    applyHdrBracketExposure(this, currentState, evOffset, manualBaseExposure, longShutterLimitNs)
                    setAePrecaptureTriggerIfSupported(
                        this,
                        CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE,
                    )
                    set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                    if (currentState.awbMode != CameraMetadata.CONTROL_AWB_MODE_OFF) {
                        set(CaptureRequest.CONTROL_AWB_LOCK, true)
                    }
                    copyStillFocusSettingsFromPreview(this)
                    applyMultiFrameCaptureConsistency(
                        builder = this,
                        state = currentState,
                        baseResult = baseExposureResult,
                        lockExposure = false,
                        isRawCapture = false,
                    )
                    captureOptions.intent.camera2Value?.let { set(CaptureRequest.CONTROL_CAPTURE_INTENT, it) }
                    PLog.d(TAG, "HDR bracket request[$index]: ev=$evOffset, manual=${manualBaseExposure != null}")
                }.build()
            }

            shot.state = shot.state.copy(hdrBracketCapturing = true, hdrBracketFrameCount = hdrFrameCount)
            shot.zslFramesBeforePress = ringFrames.size
            // With the 0 EV frames from the ring, the side frames would otherwise wait behind every viewfinder
            // request already queued (up to the pipeline depth: 8 on lilac's rear camera, 0.8 s at 10 fps).
            // Flush only when no other shot's requests are in flight; the abort also clears the repeating request.
            val flush = ringFrames.isNotEmpty() && hdrBracketFlushEnabled() &&
                photoCaptures.values.none { it !== shot && it.submitted && !it.sequenceCompleted }
            if (flush) session.abortCaptures()
            submitPhotoCapture(shot, session, requests, baseExposureResult)
            if (flush) updatePreview()
            if (accept != null) PLog.i(TAG, "zsl bracket flush=$flush")
            if (ringFrames.isEmpty()) return
            // The ring frames replace reserved burst frames; the shot owns them from here, failure paths included.
            val taken = ringFrames
            ringFrames = emptyList()
            shot.reservedFrames -= taken.size
            shot.zslPressTimestampNs = taken.last().timestampNs
            shot.animationCaptureResult = taken.last().result
            taken.forEach { frame ->
                if (shot.failed) {
                    frame.image.close()
                } else {
                    shot.acquiredTimestamps.add(frame.timestampNs)
                    processAndTriggerCapture(frame.image, frame.result, shot)
                }
            }
            updateCaptureBusy()
        } catch (e: Exception) {
            ringFrames.forEach { it.image.close() }
            PLog.e(TAG, "Failed to capture HDR bracket", e)
            _state.update { s -> s.copy(
                isCapturing = false,
                hdrBracketCapturing = false,
                hdrBracketFrameCount = 0
            ) }
            stopShotSensors()
            onHdrBracketCaptureFailed?.invoke()
            resetPreviewAfterCapture()
        }
    }

    /**
     * Debug builds can compare with `adb shell setprop debug.lilac.bracket_flush off` (or `on`).
     * lilac: off by default. Aborting the queue mid-shot and re-sending the viewfinder request made Sony's HAL
     * fault on the GPU while the merge ran, which can freeze the whole phone; the flush saved only about 0.2 s there.
     */
    private fun hdrBracketFlushEnabled(): Boolean {
        val override = if (BuildConfig.DEBUG) SystemPropertiesUtil.get("debug.lilac.bracket_flush")?.trim()?.lowercase() else null
        return when (override) {
            "off" -> false
            "on" -> true
            else -> !IS_LILAC
        }
    }

    private fun buildHdrBracketEvOffsets(zeroEvFrameCount: Int): List<Float> {
        val zeroCount = zeroEvFrameCount.coerceAtLeast(1)
        val (adaptiveShort, adaptiveLong) = HdrBracketConfig.adaptiveEvs(_state.value.histogram)
        // The HDR ratio caps how far the dark and bright frames go; the histogram still picks within it.
        val maxEv = log2(_state.value.photoHdrRatio)
        val shortEv = adaptiveShort.coerceAtLeast(-maxEv)
        val longEv = adaptiveLong.coerceAtMost(maxEv)
        return buildList {
            add(0f)
            add(longEv)
            add(shortEv)
            repeat((zeroCount - 1).coerceAtLeast(0)) {
                add(0f)
            }
        }
    }

    /**
     * 执行实际的拍照操作
     */
    private fun resolveHdrBracketManualBaseExposure(
        state: CameraState,
        baseExposureResult: CaptureResult?
    ): Pair<Int, Long>? {
        if (!isManualSensorSupported || !availableAeModes.contains(CaptureRequest.CONTROL_AE_MODE_OFF)) {
            return null
        }
        val baseIso = if (usesCameraAutoExposure(state)) {
            baseExposureResult?.get(CaptureResult.SENSOR_SENSITIVITY)
        } else {
            state.iso
        } ?: return null
        val baseShutter = if (usesCameraAutoExposure(state)) {
            baseExposureResult?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        } else {
            state.shutterSpeed
        } ?: return null
        if (baseIso <= 0 || baseShutter <= 0L) return null
        return Pair(baseIso, baseShutter)
    }

    private fun logHdrBracketBaseExposure(
        state: CameraState,
        baseExposureResult: CaptureResult?,
        manualBaseExposure: Pair<Int, Long>?
    ) {
        val resultIso = baseExposureResult?.get(CaptureResult.SENSOR_SENSITIVITY)
        val resultShutter = baseExposureResult?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val resultCompensation = baseExposureResult?.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION)
        PLog.d(
            TAG,
            "HDR bracket base exposure: auto=${state.isAutoExposure}, " +
                    "userComp=${state.exposureCompensation}, userBias=${state.exposureBias}, " +
                    "resultIso=$resultIso, resultShutter=$resultShutter, resultComp=$resultCompensation, " +
                    "manualBase=${manualBaseExposure?.first}/${manualBaseExposure?.second}"
        )
    }

    private fun logHdrBracketActualExposure(request: CaptureRequest, result: CaptureResult) {
        val requestIndex = request.tag as? Int
        val actualIso = result.get(CaptureResult.SENSOR_SENSITIVITY)
        val actualShutter = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val actualCompensation = result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION)
        val aeMode = result.get(CaptureResult.CONTROL_AE_MODE)
        val afMode = result.get(CaptureResult.CONTROL_AF_MODE)
        val afState = result.get(CaptureResult.CONTROL_AF_STATE)
        val focusDistance = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
        val lensState = result.get(CaptureResult.LENS_STATE)
        PLog.d(
            TAG,
            "HDR bracket result[$requestIndex]: ts=${result.get(CaptureResult.SENSOR_TIMESTAMP)}, " +
                    "ISO=$actualIso, shutter=$actualShutter, " +
                    "aeComp=$actualCompensation, aeMode=$aeMode, afMode=$afMode, " +
                    "afState=$afState, focus=$focusDistance, lensState=$lensState"
        )
    }

    private fun applyHdrBracketExposure(
        builder: CaptureRequest.Builder,
        state: CameraState,
        evOffset: Float,
        manualBaseExposure: Pair<Int, Long>?,
        longShutterLimitNs: Long,
    ) {
        if (manualBaseExposure != null) {
            val (iso, shutter) = calculateHdrBracketManualExposure(
                baseIso = manualBaseExposure.first,
                baseShutter = manualBaseExposure.second,
                evOffset = evOffset,
                state = state,
                longShutterLimitNs = longShutterLimitNs,
            )
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shutter)
            PLog.d(TAG, "HDR bracket manual exposure: ev=$evOffset, ISO=$iso, shutter=$shutter")
            return
        }

        val compensation = calculateHdrBracketExposureCompensation(state, evOffset)
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, compensation)
        PLog.d(TAG, "HDR bracket AE compensation: ev=$evOffset, compensation=$compensation")
    }

    private fun calculateHdrBracketManualExposure(
        baseIso: Int,
        baseShutter: Long,
        evOffset: Float,
        state: CameraState,
        longShutterLimitNs: Long,
    ): Pair<Int, Long> {
        val isoRange = state.getIsoRange()
        val shutterRange = state.getShutterSpeedRange()
        return HdrBracketConfig.planManualExposure(
            baseIso = baseIso,
            baseShutterNs = baseShutter,
            evOffset = evOffset,
            isoLower = isoRange.lower,
            isoUpper = isoRange.upper,
            shutterLowerNs = shutterRange.lower,
            shutterUpperNs = shutterRange.upper,
            longShutterLimitNs = longShutterLimitNs,
        )
    }

    /**
     * The long frame lights the shadows. Rather than 1/100 s plus ISO gain, it may take as long a shutter as
     * the hands allow (Night's gyro rule): more light, less noise. Never shorter than the base frame.
     */
    private fun hdrBracketLongShutterLimitNs(reader: ImageReader, baseShutterNs: Long?): Long {
        val floor = maxOf(HdrBracketConfig.YUV_LONG_MAX_SHUTTER_NS, baseShutterNs ?: 0L)
        val characteristics = getActiveOpenCameraCharacteristics() ?: return floor
        val focalMm = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.firstOrNull()?.takeIf { it > 0f } ?: return floor
        val sensorWidthMm = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            ?.width?.takeIf { it > 0f } ?: return floor
        // The gyro runs with the viewfinder here, so measure before the tap: the press itself shakes a tripod.
        val shake = burstGyroRecorder.recentAngularSpeed(windowNs = 800_000_000L, skipLatestNs = 250_000_000L)
            ?: return floor
        val focalPx = focalMm / sensorWidthMm * maxOf(reader.width, reader.height)
        return maxOf(floor, NightCapturePlanner.steadyShutterNs(shake, focalPx))
    }

    private fun calculateHdrBracketExposureCompensation(state: CameraState, evOffset: Float): Int {
        val evStep = state.getExposureCompensationStep().takeIf { it > 0f } ?: return state.exposureCompensation
        val range = state.getExposureCompensationRange()
        val steps = roundHdrBracketCompensationSteps(evOffset, evStep)
        return (state.exposureCompensation + steps).coerceIn(range.lower, range.upper)
    }

    private fun roundHdrBracketCompensationSteps(evOffset: Float, evStep: Float): Int {
        if (evOffset == 0f) return 0
        val magnitude = (abs(evOffset / evStep) + 0.0001f).roundToInt()
        return if (evOffset < 0f) -magnitude else magnitude
    }

    private fun copyStillFocusSettingsFromPreview(builder: CaptureRequest.Builder) {
        // Single and multi-frame stills inherit preview focus without starting a new AF sweep.
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
        previewRequestBuilder?.let { preview ->
            preview.get(CaptureRequest.CONTROL_AF_MODE)?.let {
                builder.set(CaptureRequest.CONTROL_AF_MODE, it)
            }
            preview.get(CaptureRequest.LENS_FOCUS_DISTANCE)?.let {
                builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, it)
            }
            preview.get(CaptureRequest.CONTROL_AF_REGIONS)?.let {
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, it)
            }
            preview.get(CaptureRequest.CONTROL_AE_REGIONS)?.let {
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, it)
            }
        }
        applyFrozenCaptureFocus(builder)
    }

    private fun applyMultiFrameCaptureConsistency(
        builder: CaptureRequest.Builder,
        state: CameraState,
        baseResult: CaptureResult?,
        lockExposure: Boolean,
        isRawCapture: Boolean,
        preferManualExposureLock: Boolean = false,
    ) {
        if (!state.requiresMultiFrameCaptureSequence) return

        if (lockExposure) {
            val useMultiFrameTorch = isMultiFrameTorchCaptureActive
            if (!useMultiFrameTorch) {
                builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            }
            val requestUsesManualExposure =
                builder.get(CaptureRequest.CONTROL_AE_MODE) == CaptureRequest.CONTROL_AE_MODE_OFF
            val aeLockAvailable = getActiveOpenCameraCharacteristics()
                ?.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true
            val shouldSwitchToManualExposure =
                isRawCapture &&
                !requestUsesManualExposure &&
                !useMultiFrameTorch &&
                !state.isLivePhotoEnabled &&
                (preferManualExposureLock || !aeLockAvailable ||
                    // A darker burst needs manual exposure; AE lock alone would keep the clipped highlights.
                    (!state.isHdrPlusBracketExposureEnabled && MultiFrameExposurePlanner.clipsHighlights(state.histogram)))
            if (shouldSwitchToManualExposure) {
                val lockedIso = baseResult?.get(CaptureResult.SENSOR_SENSITIVITY)
                val lockedExposure = baseResult?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                val canUseManualExposure = isManualSensorSupported &&
                        availableAeModes.contains(CaptureRequest.CONTROL_AE_MODE_OFF) &&
                        lockedIso != null && lockedIso > 0 &&
                        lockedExposure != null && lockedExposure > 0L
                if (canUseManualExposure) {
                    // Auto exposure can report ISO above the manual range (extra digital gain),
                    // which the HAL refuses in a manual request. Above the analog limit the gain is
                    // digital, so a lower ISO at the same shutter loses nothing the render cannot
                    // restore, and the flicker-safe shutter auto exposure chose is kept.
                    val isoRange = state.getIsoRange()
                    val fittedIso = checkNotNull(lockedIso).coerceIn(isoRange.lower, isoRange.upper)
                    if (fittedIso != lockedIso) {
                        PLog.i(
                            TAG,
                            "Multi-frame locked ISO$lockedIso is outside " +
                                "ISO${isoRange.lower}-${isoRange.upper}; using ISO$fittedIso",
                        )
                    }
                    // Bracketed bursts plan their own short frame from this base, so only same-exposure bursts go darker.
                    val darker = if (state.isHdrPlusBracketExposureEnabled) null else
                        MultiFrameExposurePlanner.planHighlightUnderexposure(
                            viewfinderHistogram = state.histogram,
                            frameCount = state.activeMultiFrameCount,
                            baseIso = fittedIso,
                            baseExposureTimeNs = checkNotNull(lockedExposure),
                            isoLower = isoRange.lower,
                            exposureTimeLowerNs = state.getShutterSpeedRange().lower,
                        )
                    darker?.let {
                        activePhotoCapture?.takeIf { keepRawCompanionJpeg }?.normalJpegExposure = fittedIso to lockedExposure
                        PLog.i(
                            TAG,
                            "RAW burst highlight underexposure: clipped=${"%.3f".format(it.clippedFraction)} " +
                                "frames=${state.activeMultiFrameCount} ev=${"%.2f".format(it.plannedDeltaEv)} " +
                                "ISO$fittedIso ${lockedExposure}ns -> ISO${it.sensitivityIso} ${it.exposureTimeNs}ns",
                        )
                    }
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    builder.set(CaptureRequest.SENSOR_SENSITIVITY, darker?.sensitivityIso ?: fittedIso)
                    builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, darker?.exposureTimeNs ?: lockedExposure)
                    applyPreservedPostRawBoostIfSupported(builder, baseResult)
                }
            }
            val plan = nightPlan
            if (!isRawCapture && plan != null && !requestUsesManualExposure && !useMultiFrameTorch) {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, plan.iso)
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, plan.exposureTimeNs)
            }

            if (builder.get(CaptureRequest.CONTROL_AE_MODE) != CaptureRequest.CONTROL_AE_MODE_OFF) {
                if (aeLockAvailable) {
                    builder.set(CaptureRequest.CONTROL_AE_LOCK, true)
                }
            }
        }

        val awbLockAvailable = getActiveOpenCameraCharacteristics()
            ?.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true
        if (state.awbMode != CameraMetadata.CONTROL_AWB_MODE_OFF && awbLockAvailable) {
            builder.set(CaptureRequest.CONTROL_AWB_LOCK, true)
        }

        PLog.d(
            TAG,
            "Multi-frame capture locked exposure=$lockExposure " +
                    "preferManual=$preferManualExposureLock " +
                    "ae=${builder.get(CaptureRequest.CONTROL_AE_MODE)} " +
                    "aeLock=${builder.get(CaptureRequest.CONTROL_AE_LOCK)} " +
                    "flash=${builder.get(CaptureRequest.FLASH_MODE)} " +
                    "iso=${builder.get(CaptureRequest.SENSOR_SENSITIVITY)} " +
                    "shutter=${builder.get(CaptureRequest.SENSOR_EXPOSURE_TIME)} " +
                    "boost=${builder.get(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST)} " +
                    "af=${builder.get(CaptureRequest.CONTROL_AF_MODE)} " +
                    "focus=${builder.get(CaptureRequest.LENS_FOCUS_DISTANCE)}"
        )
    }

    private fun applyPreservedPostRawBoostIfSupported(
        builder: CaptureRequest.Builder,
        baseResult: CaptureResult?,
    ) {
        if (!isCaptureRequestKeyAvailable(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST.name)) return
        val boost = baseResult?.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: return
        val range = getActiveOpenCameraCharacteristics()
            ?.readMetadataOrNull(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE)
        val clampedBoost = range?.clamp(boost) ?: boost
        if (clampedBoost > 0) {
            builder.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, clampedBoost)
        }
    }

    private fun buildMultiFrameShortCaptureRequest(
        device: CameraDevice,
        reader: ImageReader,
        state: CameraState,
        baseResult: CaptureResult?,
        baseRequest: CaptureRequest,
        isRawCapture: Boolean,
    ): CaptureRequest {
        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(reader.surface)
            applyBaseCameraSettings(this, isCapture = true, isRawCapture = isRawCapture, currentState = state)
            setAePrecaptureTriggerIfSupported(
                this,
                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE,
            )
            set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            copyStillFocusSettingsFromPreview(this)
            applyMultiFrameCaptureConsistency(
                builder = this,
                state = state,
                baseResult = baseResult,
                lockExposure = true,
                isRawCapture = isRawCapture,
                preferManualExposureLock = true,
            )
            applyMultiFrameShortExposure(
                builder = this,
                state = state,
                baseResult = baseResult,
                baseRequest = baseRequest,
            )
        }
        return buildRawMeteredRequest(builder, MultiFrameCaptureRole.SHORT, baseRequest.rawMeteringRequest)
    }

    private fun applyMultiFrameShortExposure(
        builder: CaptureRequest.Builder,
        state: CameraState,
        baseResult: CaptureResult?,
        baseRequest: CaptureRequest,
    ) {
        val baseIso = baseRequest.get(CaptureRequest.SENSOR_SENSITIVITY)
            ?: baseResult?.get(CaptureResult.SENSOR_SENSITIVITY)
        val baseShutter = baseRequest.get(CaptureRequest.SENSOR_EXPOSURE_TIME)
            ?: baseResult?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val canUseManualExposure = isManualSensorSupported &&
            availableAeModes.contains(CaptureRequest.CONTROL_AE_MODE_OFF) &&
            baseIso != null && baseIso > 0 &&
            baseShutter != null && baseShutter > 0L
        if (canUseManualExposure) {
            val manualBaseIso = checkNotNull(baseIso)
            val manualBaseShutter = checkNotNull(baseShutter)
            val (shortIso, shortShutter) = calculateMultiFrameShortExposure(
                baseIso = manualBaseIso,
                baseShutter = manualBaseShutter,
                state = state,
            )
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.CONTROL_AE_LOCK, false)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, shortIso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shortShutter)
            val achievedRatio = shortIso.toDouble() * shortShutter.toDouble() /
                (manualBaseIso.toDouble() * manualBaseShutter.toDouble())
            PLog.i(
                TAG,
                "Multi-frame short request: base=ISO$manualBaseIso/${manualBaseShutter}ns " +
                    "short=ISO$shortIso/${shortShutter}ns " +
                    "targetEv=${state.hdrPlusShortFrameExposureEv} exposureRatio=$achievedRatio",
            )
            return
        }

        val shortEv = state.hdrPlusShortFrameExposureEv
        val compensation = calculateHdrBracketExposureCompensation(state, shortEv)
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        builder.set(CaptureRequest.CONTROL_AE_LOCK, false)
        builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, compensation)
        PLog.w(
            TAG,
            "Manual sensor exposure unavailable for multi-frame short request; " +
                "using AE compensation=$compensation for ${shortEv}EV",
        )
    }

    private fun calculateMultiFrameShortExposure(
        baseIso: Int,
        baseShutter: Long,
        state: CameraState,
    ): Pair<Int, Long> {
        val isoRange = state.getIsoRange()
        val shutterRange = state.getShutterSpeedRange()
        val exposureMultiplier = 2.0.pow(state.hdrPlusShortFrameExposureEv.toDouble())
        val targetProduct = baseIso.toDouble() * baseShutter.toDouble() * exposureMultiplier
        val initialShutter = (baseShutter.toDouble() * exposureMultiplier)
            .roundToLong()
            .coerceIn(shutterRange.lower, shutterRange.upper)
        val shortIso = (targetProduct / initialShutter.toDouble())
            .roundToInt()
            .coerceIn(isoRange.lower, isoRange.upper)
        val shortShutter = (targetProduct / shortIso.toDouble())
            .roundToLong()
            .coerceIn(shutterRange.lower, shutterRange.upper)
        return shortIso to shortShutter
    }

    private fun buildMultiFrameLongCaptureRequest(
        device: CameraDevice,
        reader: ImageReader,
        state: CameraState,
        baseResult: CaptureResult?,
        baseRequest: CaptureRequest,
        isRawCapture: Boolean,
    ): CaptureRequest? {
        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(reader.surface)
            applyBaseCameraSettings(this, isCapture = true, isRawCapture = isRawCapture, currentState = state)
            setAePrecaptureTriggerIfSupported(
                this,
                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE,
            )
            set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            copyStillFocusSettingsFromPreview(this)
            applyMultiFrameCaptureConsistency(
                builder = this,
                state = state,
                baseResult = baseResult,
                lockExposure = true,
                isRawCapture = isRawCapture,
                preferManualExposureLock = true,
            )
        }
        if (!applyMultiFrameLongExposure(builder, state, baseResult, baseRequest)) return null
        return buildRawMeteredRequest(builder, MultiFrameCaptureRole.LONG, baseRequest.rawMeteringRequest)
    }

    private fun applyMultiFrameLongExposure(
        builder: CaptureRequest.Builder,
        state: CameraState,
        baseResult: CaptureResult?,
        baseRequest: CaptureRequest,
    ): Boolean {
        val baseIso = baseRequest.get(CaptureRequest.SENSOR_SENSITIVITY)
            ?: baseResult?.get(CaptureResult.SENSOR_SENSITIVITY)
        val baseShutter = baseRequest.get(CaptureRequest.SENSOR_EXPOSURE_TIME)
            ?: baseResult?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val canUseManualExposure = isManualSensorSupported &&
            availableAeModes.contains(CaptureRequest.CONTROL_AE_MODE_OFF) &&
            baseIso != null && baseIso > 0 &&
            baseShutter != null && baseShutter > 0L
        if (canUseManualExposure) {
            val manualBaseIso = checkNotNull(baseIso)
            val manualBaseShutter = checkNotNull(baseShutter)
            val isoRange = state.getIsoRange()
            val shutterRange = state.getShutterSpeedRange()
            val sensorCharacteristics = activeOutputPhysicalCameraId?.let { cameraId ->
                getCameraCharacteristicsOrNull(cameraId, "multi-frame long exposure")
            } ?: getActiveOpenCameraCharacteristics()
            val reportedMaxAnalogIso = sensorCharacteristics
                ?.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY)
                ?.takeIf { it > 0 }
            val longFrameIsoUpper = minOf(
                isoRange.upper,
                reportedMaxAnalogIso
                    ?: MultiFrameConfig.LONG_FRAME_FALLBACK_MAX_ANALOG_SENSITIVITY,
            )
            if (longFrameIsoUpper < isoRange.lower) {
                PLog.w(
                    TAG,
                    "Multi-frame long ISO limit ISO$longFrameIsoUpper is below the sensor " +
                        "minimum ISO${isoRange.lower}; long slots will remain normal",
                )
                return false
            }
            val plan = runCatching {
                MultiFrameExposurePlanner.planLongExposure(
                    baseIso = manualBaseIso,
                    baseExposureTimeNs = manualBaseShutter,
                    isoLower = isoRange.lower,
                    isoUpper = longFrameIsoUpper,
                    exposureTimeLowerNs = shutterRange.lower,
                    exposureTimeUpperNs = shutterRange.upper,
                    targetExposureEv = state.hdrPlusLongFrameExposureEv,
                )
            }.onFailure { error ->
                PLog.e(TAG, "Unable to plan bounded multi-frame long exposure", error)
            }.getOrNull()
            if (plan != null) {
                if (plan.upperLimitsProduceLowerExposureThanBase) {
                    PLog.w(
                        TAG,
                        "Multi-frame long exposure cannot reach the normal frame after both " +
                            "limits: base=ISO$manualBaseIso/${manualBaseShutter}ns " +
                            "bounded=ISO${plan.sensitivityIso}/${plan.exposureTimeNs}ns " +
                            "maxAnalogIso=$longFrameIsoUpper; long slots will remain normal",
                    )
                    return false
                }
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                builder.set(CaptureRequest.CONTROL_AE_LOCK, false)
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, plan.sensitivityIso)
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, plan.exposureTimeNs)
                PLog.i(
                    TAG,
                    "Multi-frame long request: base=ISO$manualBaseIso/${manualBaseShutter}ns " +
                        "long=ISO${plan.sensitivityIso}/${plan.exposureTimeNs}ns " +
                        "targetEv=${state.hdrPlusLongFrameExposureEv} " +
                        "plannedEv=${plan.plannedDeltaEv} isoUpperLimited=${plan.isoUpperLimited} " +
                        "shutterUpperLimited=${plan.shutterUpperLimited} " +
                        "maxAnalogIso=$longFrameIsoUpper " +
                        "shutterUpperLimitNs=${plan.exposureTimeUpperLimitNs}",
                )
                return true
            }
        }
        PLog.w(
            TAG,
            "Manual sensor exposure unavailable for bounded multi-frame long request; " +
                "long slots will remain normal",
        )
        return false
    }

    private fun shouldUseJpgMaxHdrCapture(state: CameraState, isRawCapture: Boolean): Boolean {
        return state.captureMode == CaptureMode.PHOTO &&
                state.isJpgMaxHdrEnabled &&
                !isMultiFrameTorchCaptureActive &&
                !isRawCapture &&
                !state.burstCapturing &&
                !state.hdrBracketCapturing &&
                !state.useMultipleExposure &&
                !state.isLivePhotoEnabled
    }

    private fun shouldUseMultiFrameTorch(state: CameraState): Boolean {
        return state.requiresMultiFrameCaptureSequence &&
                isFlashSupported &&
                state.flashMode == CameraMetadata.FLASH_MODE_SINGLE
    }

    private fun shouldUseContinuousBurstTorch(state: CameraState): Boolean {
        return state.burstCapturing &&
                isFlashSupported &&
                state.flashMode == CameraMetadata.FLASH_MODE_SINGLE
    }

    private fun resolveHdrBracketZeroEvFrameCount(state: CameraState): Int {
        return if (state.isMultiFrameEnabled) {
            state.activeMultiFrameCount
        } else {
            0
        }
    }

    private fun performCapture(
        device: CameraDevice,
        reader: ImageReader,
        baseExposureResult: CaptureResult? = lastCaptureResult
    ) {
        try {
            val isRawCapture = isRawCaptureReader(reader)
            val shot = activePhotoCapture ?: error("Missing photo capture reservation")
            val isRawZslTopUp = shot.cachedFrameCount > 0
            val currentState = if (isRawCapture) {
                shot.state
            } else {
                stillFlashCaptureState ?: _state.value
            }
            val useMultiFrameTorch = isMultiFrameTorchCaptureActive
            if (shouldUseJpgMaxHdrCapture(currentState, isRawCapture)) {
                val session = captureSession ?: run {
                    PLog.e(TAG, "Failed to capture JPGmax bracket: capture session unavailable")
                    _state.update { s -> s.copy(isCapturing = false) }
                    onHdrBracketCaptureFailed?.invoke()
                    resetPreviewAfterCapture()
                    return
                }
                PLog.d(TAG, "JPGmax YUV bracket capture: options=${shot.photoCaptureOptions}")
                performHdrBracketCapture(
                    device = device,
                    reader = reader,
                    session = session,
                    zeroEvFrameCount = resolveHdrBracketZeroEvFrameCount(currentState),
                    playShutterSound = false,
                    baseExposureResult = baseExposureResult
                )
                return
            }
            val session = captureSession
                ?: throw IllegalStateException("Capture session unavailable")
            refreshUnavailableEyeMetering()

            val useHdrPlusBracketExposurePlan =
                currentState.isHdrPlusBracketExposureEnabled &&
                    !useMultiFrameTorch &&
                    !(currentState.isLivePhotoEnabled && usesCameraAutoExposure(currentState))
            val captureOptions = shot.photoCaptureOptions
            val captureBuilder = device.createCaptureRequest(captureOptions.template.camera2Value).apply {
                addTarget(reader.surface)
                // Xiaomi requires the YUV companion on stills. The binned RAW remains preview-only.
                ultraHighResolutionCompanionReader?.surface?.let(::addTarget)

                // Do not mirror still capture frames to the GL preview SurfaceTexture.
                // Some camera HALs occasionally deliver a still-capture buffer that
                // SurfaceTexture.updateTexImage cannot bind as an external OES image.
                // if (!isRawCapture && shouldMirrorStillCaptureToPreview()) {
                //     previewSurface?.let { addTarget(it) }
                // }

                // 应用所有相机参数（曝光、白平衡、闪光灯、变焦）
                // isCapture = true 确保使用完整的曝光时间（不限制长曝光）
                applyBaseCameraSettings(
                    this,
                    isCapture = true,
                    isRawCapture = isRawCapture,
                    currentState = currentState,
                )
                captureOptions.intent.camera2Value?.let { set(CaptureRequest.CONTROL_CAPTURE_INTENT, it) }
                shot.ultraHighResolutionAttempt?.let { attempt ->
                    setZslDisabledIfSupported(this)
                    attempt.profile.applyStillParameters(this, attempt.variant.sensorModeRow)
                }
                // A previous multi-frame/torch sequence may have used AE_LOCK. Standard
                // single-frame flash capture must let the flash AE routine choose exposure.
                if (!currentState.requiresMultiFrameCaptureSequence) {
                    set(CaptureRequest.CONTROL_AE_LOCK, false)
                }

                if (useMultiFrameTorch) {
                    if (usesCameraAutoExposure(currentState)) {
                        set(
                            CaptureRequest.CONTROL_AE_MODE,
                            resolveSupportedAeMode(CaptureRequest.CONTROL_AE_MODE_ON)
                        )
                    }
                    set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                }

                if (isRawCapture && shouldApplyRawMinShutterLimit(currentState)) {
                    if (isManualSensorSupported) {
                        val (adjustedIso, adjustedShutter) = calculateRawMinShutterAdjustedExposure(
                            currentState,
                            currentState.iso,
                            currentState.shutterSpeed
                        )
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                        set(CaptureRequest.SENSOR_SENSITIVITY, adjustedIso)
                        set(CaptureRequest.SENSOR_EXPOSURE_TIME, adjustedShutter)
                        PLog.d(
                            TAG,
                            "Capture RAW min shutter override: minShutter=${currentState.rawMinShutterSpeedNs}, ISO=$adjustedIso, shutter=$adjustedShutter"
                        )
                    } else {
                        PLog.w(TAG, "RAW min shutter requires MANUAL_SENSOR support")
                    }
                }

                // 强制将此请求的触发器设为 IDLE，防止携带预览中的触发状态
                setAePrecaptureTriggerIfSupported(
                    this,
                    CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE,
                )

                copyStillFocusSettingsFromPreview(this)

                applyMultiFrameCaptureConsistency(
                    builder = this,
                    state = currentState,
                    baseResult = baseExposureResult,
                    lockExposure = true,
                    isRawCapture = isRawCapture,
                    preferManualExposureLock = isRawCapture &&
                        (useHdrPlusBracketExposurePlan || shot.ultraHighResolutionAttempt != null),
                )
                if (isRawZslTopUp) {
                    val anchor = checkNotNull(baseExposureResult)
                    setZslDisabledIfSupported(this)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.CONTROL_AE_LOCK, false)
                    set(CaptureRequest.SENSOR_SENSITIVITY, checkNotNull(anchor.get(CaptureResult.SENSOR_SENSITIVITY)))
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, checkNotNull(anchor.get(CaptureResult.SENSOR_EXPOSURE_TIME)))
                    applyPreservedPostRawBoostIfSupported(this, anchor)
                    val aperture = anchor.readPhysicalAperture(apertureCameraId)
                    if (aperture != null && aperture in currentState.availableApertures) {
                        applyPhysicalApertureSettings(this, currentState.copy(requestedPhysicalAperture = aperture))
                    }
                    val focus = resolveValidFocusDistance(anchor, currentState)
                    if (focus != null && CaptureRequest.CONTROL_AF_MODE_OFF in availableAfModes) {
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                        set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
                    }
                }

                PLog.d(
                    TAG,
                    "Capture request built and ready to send: " +
                        "template=${captureOptions.template}, " +
                        "intent=${get(CaptureRequest.CONTROL_CAPTURE_INTENT)}, " +
                        "aeMode=${get(CaptureRequest.CONTROL_AE_MODE)}, " +
                        "aeTrigger=${get(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER)}, " +
                        "aeLock=${get(CaptureRequest.CONTROL_AE_LOCK)}, " +
                        "flashMode=${get(CaptureRequest.FLASH_MODE)}, " +
                        "iso=${get(CaptureRequest.SENSOR_SENSITIVITY)}, " +
                        "shutter=${get(CaptureRequest.SENSOR_EXPOSURE_TIME)}"
                )
            }

            if (currentState.requiresMultiFrameCaptureSequence) {
                // Burst Mode
                val frameCount = currentState.activeMultiFrameCount
                val metering = if (isRawZslTopUp) baseExposureResult?.request?.rawMeteringRequest else null
                val baseRequest = buildRawMeteredRequest(
                    captureBuilder, MultiFrameCaptureRole.BASE, metering ?: currentRawMeteringRequest(),
                )
                val requests = if (!useHdrPlusBracketExposurePlan) {
                    List(shot.freshFrameCount) { baseRequest }
                } else {
                    val normalFrameCount = MultiFrameConfig.hdrPlusNormalFrameCount(frameCount)
                    val shortFrameCount = MultiFrameConfig.hdrPlusShortFrameCount(frameCount)
                    val longFrameCount = MultiFrameConfig.hdrPlusLongFrameCount(frameCount)
                    val shortRequest = if (shortFrameCount > 0) {
                        buildMultiFrameShortCaptureRequest(
                            device = device,
                            reader = reader,
                            state = currentState,
                            baseResult = baseExposureResult,
                            baseRequest = baseRequest,
                            isRawCapture = isRawCapture,
                        )
                    } else {
                        null
                    }
                    val longRequest = if (longFrameCount > 0) {
                        buildMultiFrameLongCaptureRequest(
                            device = device,
                            reader = reader,
                            state = currentState,
                            baseResult = baseExposureResult,
                            baseRequest = baseRequest,
                            isRawCapture = isRawCapture,
                        )
                    } else {
                        null
                    }
                    val leadingNormalFrameCount = if (normalFrameCount >= 2) 1 else 0
                    val trailingNormalFrameCount = (normalFrameCount - leadingNormalFrameCount).coerceAtLeast(0)
                    val radianceRequests = buildList(
                        MultiFrameConfig.hdrPlusCaptureFrameCount(frameCount)
                    ) {
                        // Place short/long bracket frames before trailing 0EV base frames so the
                        // sensor exposure pipeline settles back to normal exposure before preview resumes.
                        repeat(leadingNormalFrameCount) {
                            add(baseRequest)
                        }
                        shortRequest?.let(::add)
                        repeat(longFrameCount) {
                            add(longRequest ?: baseRequest)
                        }
                        repeat(trailingNormalFrameCount) {
                            add(baseRequest)
                        }
                    }
                    val scheduledLongFrameCount = if (longRequest != null) longFrameCount else 0
                    PLog.i(
                        TAG,
                        "HDR+ burst plan: normalFrames=$normalFrameCount " +
                            "(leading=$leadingNormalFrameCount, trailing=$trailingNormalFrameCount) " +
                            "shortFrames=$shortFrameCount " +
                            "longFrames=$scheduledLongFrameCount " +
                            "fallbackNormalFrames=${longFrameCount - scheduledLongFrameCount} " +
                            "shortTargetEv=${currentState.hdrPlusShortFrameExposureEv} " +
                            "longTargetEv=${currentState.hdrPlusLongFrameExposureEv} " +
                            "longNominalMaxShutterNs=" +
                            "${MultiFrameConfig.LONG_FRAME_MAX_EXPOSURE_TIME_NS} " +
                            "total=${radianceRequests.size}",
                    )
                    radianceRequests
                }
                if (useMultiFrameTorch) {
                    PLog.i(
                        TAG,
                        "Multi-frame torch denoise burst plan: frames=${requests.size} " +
                            "hdr=false aeMode=${baseRequest.get(CaptureRequest.CONTROL_AE_MODE)} " +
                            "aeLock=${baseRequest.get(CaptureRequest.CONTROL_AE_LOCK)} " +
                            "flashMode=${baseRequest.get(CaptureRequest.FLASH_MODE)}",
                    )
                } else if (currentState.isJpgMaxEnabled) {
                    PLog.i(
                        TAG,
                        "JPGmax denoise burst plan: zeroEvFrames=${requests.size} hdr=false",
                    )
                } else if (!useHdrPlusBracketExposurePlan) {
                    PLog.i(
                        TAG,
                        "RAWmax same-exposure burst plan: baseFrames=${requests.size} " +
                            "hdr=false shortFrames=0 longFrames=0",
                    )
                }

                submitPhotoCapture(shot, session, requests, baseExposureResult)
            } else {
                submitPhotoCapture(shot, session, listOf(buildRawMeteredRequest(captureBuilder)), baseExposureResult)
            }
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to perform capture", e)
            activePhotoCapture?.takeIf { it.ultraHighResolutionAttempt != null }?.let { shot ->
                failPhotoCapture(shot, "Ultra HD capture request rejected", retryUltra = true)
                finishPhotoCaptureSequence(shot, successful = false)
                return
            }
            _state.update { s -> s.copy(isCapturing = false) }
            stopShotSensors()
            resetPreviewAfterCapture()
        }
    }

    private fun resetPreviewAfterCapture() {
        pendingContinuousBurstCapture?.let {
            failPhotoCapture(it, "continuous burst preparation cancelled")
        }
        pendingContinuousBurstCapture = null
        activePhotoCapture?.takeIf { !it.submitted }?.let { shot ->
            failPhotoCapture(shot, "capture preparation cancelled")
            activePhotoCapture = null
            _state.update { it.copy(isCapturing = false, hdrBracketCapturing = false, hdrBracketFrameCount = 0) }
        }
        val needsPreviewRestore =
            previewModifiedForCapture ||
            stillFlashPrecapture != null ||
            stillFlashCaptureState != null ||
            stillFlashAfMode != null ||
            isCaptureFocusFrozen ||
            isMultiFrameTorchCaptureActive ||
            isContinuousBurstTorchActive ||
            activeMultiFrameTorchWarmupGeneration != 0L
        val afTriggerModeToCancel = stillFlashAfMode?.takeIf {
            supportsAfTrigger(it) && isCaptureRequestKeyAvailable(CaptureRequest.CONTROL_AF_TRIGGER.name)
        }
        val shouldCancelAePrecapture =
            previewModifiedForCapture ||
            stillFlashPrecapture != null ||
            stillFlashCaptureState != null ||
            isMultiFrameTorchCaptureActive ||
            isContinuousBurstTorchActive ||
            activeMultiFrameTorchWarmupGeneration != 0L

        // 重置拍照状态机
        clearPrecaptureTracking()
        clearMultiFrameTorchWarmupTracking()
        isMultiFrameTorchCaptureActive = false
        isContinuousBurstTorchActive = false
        previewModifiedForCapture = false
        pendingCaptureDevice = null
        pendingCaptureReader = null
        pendingCaptureBaseExposureResult = null

        if (!needsPreviewRestore) {
            clearCaptureFocusState("capture sequence finished without preview override")
            return
        }

        // 关键修复：检查相机和会话是否仍然有效
        val device = cameraDevice
        val session = captureSession
        val builder = previewRequestBuilder

        if (device == null || session == null || builder == null) {
            PLog.v(TAG, "resetPreviewAfterCapture: camera not ready, skipping")
            clearCaptureFocusState("preview unavailable after capture")
            runFocusReleasesAfterCapture()
            return
        }

        try {
            if (afTriggerModeToCancel != null || shouldCancelAePrecapture) {
                if (afTriggerModeToCancel != null) {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, afTriggerModeToCancel)
                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                } else {
                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                }
                if (shouldCancelAePrecapture) {
                    setAePrecaptureTriggerIfSupported(
                        builder,
                        CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_CANCEL,
                    )
                } else {
                    setAePrecaptureTriggerIfSupported(
                        builder,
                        CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE,
                    )
                }
                // The preview builder also targets the stabilization ImageReader. Keep this one-shot
                // AF/AE reset request on the normal preview callback so its YUV image has matching
                // CaptureResult metadata; otherwise the stabilizer must emit an identity-pose frame.
                // It does not feed the frame ring: its AF/AE cancel frame is not a viewfinder frame.
                val zslStream = zslRing != null
                if (zslStream) applyZslStream(builder, false)
                try {
                    session.capture(buildRawMeteredRequest(builder), previewCallback, cameraHandler)
                } finally {
                    if (zslStream) applyZslStream(builder, true)
                }
            }

            clearCaptureFocusState("capture sequence finished")
            applyBaseCameraSettings(builder, isCapture = false)
            builder.set(CaptureRequest.CONTROL_AE_LOCK, false)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            setAePrecaptureTriggerIfSupported(
                builder,
                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE,
            )
            submitRegularPreviewRequest(session, builder)
            PLog.i(TAG, "Capture preview restored: cancelledAfMode=$afTriggerModeToCancel " +
                "cancelledAePrecapture=$shouldCancelAePrecapture " +
                "previewAfMode=${builder.get(CaptureRequest.CONTROL_AF_MODE)}")
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to reset preview", e)
            clearCaptureFocusState("preview reset failure")
        }
        runFocusReleasesAfterCapture()
    }

    private fun clearCaptureFocusState(reason: String) {
        val hadFocusState = isCaptureFocusFrozen
        stillFlashAfMode = null
        stillFlashFocusDistance = null
        stillFlashCaptureState = null
        isCaptureFocusFrozen = false
        if (hadFocusState) {
            PLog.i(TAG, "Capture focus state released: reason=$reason")
        }
    }


    /**
     * 构建 CaptureInfo
     *
     * 从 CaptureResult 和 CameraCharacteristics 提取拍摄信息
     */
    fun rebuildCaptureInfo(
        result: CaptureResult?,
        imageWidth: Int,
        imageHeight: Int,
        latitude: Double? = null,
        longitude: Double? = null,
        effectiveCharacteristics: CameraCharacteristics? = null,
        captureState: CameraState = _state.value,
        captureTime: Long = System.currentTimeMillis(),
        exposureCompensationStep: Float = captureState.getExposureCompensationStep(),
    ): CaptureInfo {
        val openCameraId = getCurrentOpenCameraId()
        val zoomRatio = captureState.zoomRatio

        var fixedAperture: Float? = null
        var characteristicsForMetadata: CameraCharacteristics? = null

        try {
            val characteristics = effectiveCharacteristics ?: getCameraCharacteristicsCached(openCameraId)
            characteristicsForMetadata = characteristics

            fixedAperture = characteristics
                .readMetadataOrNull(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
                ?.singleOrNull()
                ?.takeIf { it.isFinite() && it > 0f }

        } catch (e: Exception) {
            PLog.e(TAG, "Failed to get camera characteristics for EXIF", e)
        }

        // 从 CaptureResult 获取曝光信息
        val exposureTime = result?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: captureState.shutterSpeed
        val iso = result?.get(CaptureResult.SENSOR_SENSITIVITY) ?: captureState.iso
        val awbModeForExif = result?.get(CaptureResult.CONTROL_AWB_MODE) ?: captureState.awbMode
        val whiteBalance = if (awbModeForExif == CameraMetadata.CONTROL_AWB_MODE_AUTO) 0 else 1
        val flashState = result?.get(CaptureResult.FLASH_STATE) ?: captureState.flashMode

        val aperture = result?.readPhysicalAperture() ?: when {
            effectiveCharacteristics == null -> captureState.physicalAperture ?: fixedAperture
            captureState.isApertureAdjustable -> null
            else -> fixedAperture
        }
        val resolvedFocalLength = resolveCaptureFocalLength(
            characteristics = characteristicsForMetadata,
            result = result,
            zoomRatio = zoomRatio,
            captureState = captureState,
        )

        return CaptureInfo(
            exposureTime = exposureTime,
            iso = iso,
            aperture = aperture,
            focalLength = resolvedFocalLength.focalLength,
            focalLength35mm = resolvedFocalLength.focalLength35mm,
            exposureBias = captureState.exposureBias,
            exposureCompensation = captureState.run {
                exposureCompensation * exposureCompensationStep
            },
            whiteBalance = whiteBalance,
            flashState = flashState,
            // 传给下游的方向永远是 NORMAL (1)
            orientation = ExifInterface.ORIENTATION_NORMAL,
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            captureTime = captureTime,
            latitude = latitude,
            longitude = longitude,
            colorSpace = when {
                captureState.isP3Supported && captureState.useP3ColorSpace -> ColorSpace.Named.DISPLAY_P3
                else -> ColorSpace.Named.SRGB
            }
        )
    }

    private data class ResolvedCaptureFocalLength(
        val focalLength: Float?,
        val focalLength35mm: Int?
    )

    private fun resolveCaptureFocalLength(
        characteristics: CameraCharacteristics?,
        result: CaptureResult?,
        zoomRatio: Float,
        captureState: CameraState = _state.value,
    ): ResolvedCaptureFocalLength {
        val selectedCamera = captureState.getCurrentCameraInfo()
        val captureResultFocalLength = result?.get(CaptureResult.LENS_FOCAL_LENGTH)
        val selectedCameraFocalLength = selectedCamera?.focalLength?.takeIf { it > 0f }
        val selectedCameraFocalLength35mm = selectedCamera?.focalLength35mmEquivalent?.takeIf { it > 0f }
        val characteristicsFocalLength = characteristics
            ?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.firstOrNull()
            ?.takeIf { it > 0f }

        val requestedOpticalFocalLength = if (result == null) {
            Xiaomi17UltraOpticalZoom.requestedFocalLengthMm(selectedCamera, zoomRatio)?.toFloat()
        } else if (Xiaomi17UltraOpticalZoom.supports(selectedCamera)) {
            Xiaomi17UltraOpticalZoom.requestFocalLengthMm(result.request)
        } else null
        if (requestedOpticalFocalLength != null) {
            val shortEndEquivalent = Xiaomi17UltraOpticalZoom.MIN_FOCAL_LENGTH_MM.toFloat()
            val shortEndFocalLength = selectedCameraFocalLength ?: characteristicsFocalLength
            val reportedFocalLength = captureResultFocalLength?.takeIf { it.isFinite() && it > 0f }
            // The HAL can report the short-end focal length for every position of the optics.
            val movedFocalLength = reportedFocalLength?.takeIf { focalLength ->
                shortEndFocalLength?.let { abs(focalLength - it) > 0.01f } ?: (focalLength >= 21f)
            }
            val opticalFocalLength = Xiaomi17UltraOpticalZoom.resultFocalLengthMm(result)
                ?: movedFocalLength?.let { focalLength ->
                    shortEndFocalLength?.let { focalLength / it * shortEndEquivalent }
                }
                ?: requestedOpticalFocalLength
            return ResolvedCaptureFocalLength(
                focalLength = movedFocalLength
                    ?: (reportedFocalLength ?: shortEndFocalLength)?.times(opticalFocalLength / shortEndEquivalent),
                focalLength35mm = opticalFocalLength.roundToInt(),
            )
        }

        val baseFocalLength = selectedCameraFocalLength
            ?: captureResultFocalLength?.takeIf { it > 0f }
            ?: characteristicsFocalLength
        val baseFocalLength35mm = selectedCameraFocalLength35mm
            ?: characteristics?.let(::calculate35mmEquivalent)?.toFloat()

        return ResolvedCaptureFocalLength(
            focalLength = baseFocalLength?.times(zoomRatio),
            focalLength35mm = baseFocalLength35mm?.times(zoomRatio)?.roundToInt()
        )
    }

    private fun shouldUseP3ColorSpace(): Boolean {
        return _state.value.isP3Supported && _state.value.useP3ColorSpace
    }

    /**
     * 计算等效35mm焦距
     *
     * 基于传感器尺寸计算裁切系数
     */
    private fun calculate35mmEquivalent(characteristics: CameraCharacteristics): Int? {
        try {
            val focalLengths = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            val sensorSize = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)

            if (focalLengths == null || focalLengths.isEmpty() || sensorSize == null) {
                return null
            }

            val focalLength = focalLengths[0]

            // 计算传感器对角线
            val sensorDiagonal = kotlin.math.sqrt(
                (sensorSize.width * sensorSize.width + sensorSize.height * sensorSize.height).toDouble()
            ).toFloat()

            // 35mm 全画幅对角线 (36mm x 24mm)
            val filmDiagonal = 43.2666f

            if (sensorDiagonal <= 0) return null

            return (focalLength * filmDiagonal / sensorDiagonal).roundToInt()
        } catch (e: Exception) {
            return null
        }
    }

// ==================== 生命周期 ====================

    /**
     * 关闭相机
     */
    fun closeCamera(
        preserveVideoRecording: Boolean = false,
        expectedSurfaceTexture: SurfaceTexture? = null
    ) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post {
                closeCamera(preserveVideoRecording, expectedSurfaceTexture)
            }
            return
        }
        val expectedSurfaceIsCurrent = previewSurfaceTexture === expectedSurfaceTexture
        val expectedSurfaceIsPending = pendingCameraOpenRequest?.surfaceTexture === expectedSurfaceTexture
        if (
            expectedSurfaceTexture != null &&
            !expectedSurfaceIsCurrent &&
            !expectedSurfaceIsPending
        ) {
            PLog.d(
                TAG,
                "closeCamera skipped for stale SurfaceTexture: expected=" +
                        "${System.identityHashCode(expectedSurfaceTexture)}, current=" +
                        "${previewSurfaceTexture?.let { System.identityHashCode(it) }}"
            )
            return
        }
        closeCameraInternal(
            preserveVideoRecording = preserveVideoRecording,
            clearPendingOpen = true,
        )
    }

    private fun closeCameraInternal(
        preserveVideoRecording: Boolean,
        clearPendingOpen: Boolean,
    ) {
        if (clearPendingOpen) {
            pendingCameraOpenRequest = null
        }
        try {
            stopShotSensors(closingCamera = true)
            pendingFrameMetadata.clear()
            cameraOpenGeneration++
            photoStreamSizing = null
            val lifecycleBeforeClose = cameraDeviceLifecycle
            if (slowMotion != null && !slowMotionCycling && !_state.value.videoRecordingState.isRecording) abortSlowMotion()
            val keepVideoRecording = preserveVideoRecording && _state.value.videoRecordingState.isRecording
            if (keepVideoRecording) {
                PLog.d(TAG, "Closing camera while keeping active video recording")
            }
            if (_state.value.videoRecordingState.isRecording && !keepVideoRecording) {
                stopVideoRecording()
            } else if (!keepVideoRecording && !_state.value.videoRecordingState.isProcessing) {
                videoRecorder.forceStop()
                stopVideoRecordingTicker()
                _state.update { s -> s.copy(videoRecordingState = VideoRecordingState()) }
            }
            val videoStateAfterStopRequest = _state.value.videoRecordingState
            if (videoStateAfterStopRequest.isProcessing) {
                PLog.d(TAG, "Closing camera while video recording is finalizing")
            }

            clearCameraSessionState("closeCamera")
            val deviceToClose = cameraDevice
            cameraDevice = null
            clearCameraCapabilityCache()

            _state.update { s ->
                if (keepVideoRecording) {
                    s.copy(isPreviewActive = false)
                } else {
                    s.copy(
                        isPreviewActive = false,
                        videoRecordingState = if (videoStateAfterStopRequest.isProcessing) {
                            videoStateAfterStopRequest
                        } else {
                            VideoRecordingState()
                        }
                    )
                }
            }

            // 停止 Live Photo 录制，释放旧环境下的 EGL 资源
            livePhotoRecorder.stopRecording()

            when {
                deviceToClose != null -> {
                    closeCameraDeviceAndAwait(deviceToClose, "closeCamera")
                }
                lifecycleBeforeClose == CameraDeviceLifecycle.OPENING -> {
                    // CameraManager 没有取消打开的 API；等待其回调后立即关闭。
                    cameraDeviceLifecycle = CameraDeviceLifecycle.OPENING
                }
                lifecycleBeforeClose == CameraDeviceLifecycle.CLOSING -> {
                    cameraDeviceLifecycle = CameraDeviceLifecycle.CLOSING
                }
                else -> {
                    cameraDeviceLifecycle = CameraDeviceLifecycle.CLOSED
                    openPendingCameraRequest()
                }
            }
            PLog.d(TAG, "Camera close requested: lifecycle=$cameraDeviceLifecycle")
        } catch (e: Exception) {
            PLog.e(TAG, "Error closing camera", e)
        }
    }

    private fun invalidateCaptureSession(session: CameraCaptureSession?, reason: String) {
        // A delayed close callback from the old session must not clear its replacement.
        if (session == null || captureSession !== session) return
        onPreviewStreamActive?.invoke(false)
        clearStabilizationInput()
        clearRawPreview()
        captureSession = null
        clearEnginePreviewSession()
        previewRequestBuilder = null
        retireZslRing("session closed: $reason")
        previewRawMeteringRequest = null
        previewEyeMeteringRequest = null
        val wasBurstCapturing = _state.value.burstCapturing
        burstCapturing = false
        _state.update {
            it.copy(
                isPreviewActive = false,
                previewFirstFrameTimestampNs = null,
                eyeMeteringPoint = null,
                burstCapturing = false,
                isCapturing = if (wasBurstCapturing) false else it.isCapturing,
            )
        }
        if (wasBurstCapturing) {
            // Release burst preparation without submitting requests to the retired session.
            resetPreviewAfterCapture()
        }
        PLog.d(TAG, "Capture session invalidated: $reason")
    }

    private fun safeCloseCaptureSession(session: CameraCaptureSession?, reason: String) {
        invalidateCaptureSession(session, reason)
        try {
            session?.close()
        } catch (e: SecurityException) {
            PLog.w(TAG, "Ignoring SecurityException while closing capture session ($reason): ${e.message}")
        } catch (e: Exception) {
            PLog.e(TAG, "Error closing capture session ($reason)", e)
        }
    }

    private fun safeCloseImageReader(reader: ImageReader?) {
        reader?.let {
            if (openImagesCount.get() == 0) {
                it.close()
                PLog.d(TAG, "ImageReader closed immediately")
            } else {
                synchronized(pendingCloseReaders) {
                    pendingCloseReaders.add(it)
                }
                PLog.d(TAG, "ImageReader added to pending close list, open images: ${openImagesCount.get()}")
            }
        }
    }

    private fun checkAndClosePendingReaders() {
        synchronized(pendingCloseReaders) {
            val iterator = pendingCloseReaders.iterator()
            while (iterator.hasNext()) {
                val reader = iterator.next()
                try {
                    reader.close()
                    PLog.d(TAG, "Closed pending ImageReader")
                } catch (e: Exception) {
                    PLog.e(TAG, "Error closing pending ImageReader", e)
                }
                iterator.remove()
            }
        }
    }

    private fun processAndTriggerCapture(
        image: SafeImage,
        result: TotalCaptureResult?,
        shot: PhotoCaptureContext,
        fromRawZsl: Boolean = false,
    ) {
        try {
            // Reject malformed HAL buffers while this capture still owns its failure/cleanup path.
            image.validateBufferLayout()
            val width = image.width
            val height = image.height
            val ultraAttempt = shot.ultraHighResolutionAttempt
            if (ultraAttempt != null) {
                require(width == ultraAttempt.profile.captureSize.width && height == ultraAttempt.profile.captureSize.height &&
                    image.sourceFormat == ultraAttempt.profile.rawFormat
                ) { "Unexpected Ultra HD RAW: ${width}x$height, format=${image.sourceFormat}" }
                if (image.sourceFormat == ImageFormat.RAW10) {
                    val blackLevel = result?.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
                        ?.maxOrNull()?.takeIf { it.isFinite() && it in 0f..1023f }?.roundToInt()
                        ?: shot.characteristics?.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
                            ?.getOffsetForIndex(0, 0)?.takeIf { it in 0..1023 } ?: 0
                    image.requireUltraHighResolutionRawReadout(blackLevel)
                }
                PLog.i(TAG, "Ultra HD RAW accepted: camera=${ultraAttempt.cameraId}, ${width}x$height, ${ultraAttempt.variant}")
            }
            val reportedPhysicalCameraId = result
                ?.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
            var effectivePhysicalCameraId = if (ultraAttempt == null) {
                shot.physicalCameraId ?: reportedPhysicalCameraId
            } else null
            var effectiveCharacteristics = effectivePhysicalCameraId
                ?.let { cameraId ->
                    getCameraCharacteristicsOrNull(cameraId, "captured RAW physical camera")
                }
                ?: shot.characteristics
            var effectiveResult: CaptureResult? = effectivePhysicalCameraId
                ?.let { physicalId -> result?.physicalCameraResults?.get(physicalId) }
                ?: result
            if (IS_LILAC && image.format == ImageFormat.RAW_SENSOR && result != null && shot.state.zoomRatio > 1f) {
                // The request went out at the full sensor (applyZoomSettings); keep the framed crop for the RAW.
                shot.characteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let { activeRect ->
                    RawProcessor.rememberFramedCrop(result.request, buildCenteredCropRegion(activeRect, shot.state.zoomRatio))
                }
            }

            // For RAW images, ensure characteristics match image dimensions to avoid DngCreator crash.
            // This is especially important for logical multi-camera devices where the RAW might come from a physical sub-camera.
            if (ultraAttempt == null && image.format == ImageFormat.RAW_SENSOR && result != null) {
                val checkMatch = { chars: CameraCharacteristics? ->
                    val pixelArray = chars?.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                    val preCorrectionArray = chars?.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)
                    val matchesPixelArray = pixelArray != null &&
                            pixelArray.width == width &&
                            pixelArray.height == height
                    val matchesPreCorrectionArray = preCorrectionArray != null &&
                            preCorrectionArray.width() == width &&
                            preCorrectionArray.height() == height
                    matchesPixelArray || matchesPreCorrectionArray
                }

                if (!checkMatch(effectiveCharacteristics)) {
                    PLog.d(TAG, "RAW dimensions $width x $height mismatch logical characteristics. Searching physical cameras...")
                    for ((physicalId, physicalResult) in result.physicalCameraResults) {
                        try {
                            val physicalChars = getCameraCharacteristicsCached(physicalId)
                            if (checkMatch(physicalChars)) {
                                PLog.i(TAG, "Found matching physical camera $physicalId for RAW image")
                                effectiveCharacteristics = physicalChars
                                effectiveResult = physicalResult
                                effectivePhysicalCameraId = physicalId
                                break
                            }
                        } catch (e: Exception) {
                            PLog.w(TAG, "Failed to check physical camera $physicalId", e)
                        }
                    }
                }
            }

            // 构建 CaptureInfo
            val captureInfo = rebuildCaptureInfo(
                result = effectiveResult ?: result,
                imageWidth = width,
                imageHeight = height,
                latitude = shot.state.latitude,
                longitude = shot.state.longitude,
                effectiveCharacteristics = effectiveCharacteristics,
                captureState = shot.state,
                captureTime = shot.captureTime,
                exposureCompensationStep = shot.exposureCompensationStep,
            ).copy(
                opticalCameraId = effectivePhysicalCameraId ?: shot.opticalCameraId,
                isUltraHighResolutionRaw = ultraAttempt != null,
                ultraHighResolutionCfaMode = ultraAttempt?.profile?.cfaMode,
                useDynamicRawWhiteLevel = ultraAttempt?.profile?.useDynamicRawWhiteLevel == true,
            )
            val frameResult = effectiveResult ?: result
            val sensorTimestampNs = frameResult?.get(CaptureResult.SENSOR_TIMESTAMP) ?: image.timestamp
            val exposureTimeNs = frameResult?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
            val sensitivityIso = frameResult?.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
            val frozenMetadata = pendingFrameMetadata.remove(image.timestamp)
            val gyroWindow = frozenMetadata?.gyroWindow
                ?: burstGyroRecorder.exposureWindow(
                    sensorTimestampNs,
                    gyroWindowExposureNs(frameResult, sensorTimestampNs, shot),
                )
            val sensitivityLimits = sensorSensitivityLimits(effectiveCharacteristics)
            val frameMetadata = if (image.format == ImageFormat.RAW_SENSOR && frameResult != null) {
                CapturedFrameMetadata(
                    sensorTimestampNs = sensorTimestampNs,
                    frameNumber = frozenMetadata?.frameNumber ?: result?.frameNumber ?: -1L,
                    exposureTimeNs = exposureTimeNs,
                    sensitivityIso = sensitivityIso,
                    minimumSensitivityIso = sensitivityLimits.minimumIso
                        .takeIf { it > 0 }
                        ?: frozenMetadata?.minimumSensitivityIso
                        ?: 0,
                    maximumAnalogSensitivityIso = sensitivityLimits.maximumAnalogIso
                        .takeIf { it > 0 }
                        ?: frozenMetadata?.maximumAnalogSensitivityIso
                        ?: 0,
                    exposureProduct = RawExposureMath.productOrNull(
                        exposureTimeNs,
                        sensitivityIso,
                    ) ?: frozenMetadata?.exposureProduct ?: 0.0,
                    desiredExposureProduct = RawExposureMath.requestedProductOrNull(
                        request = frameResult.request,
                        fallback = frozenMetadata?.desiredExposureProduct,
                    ),
                    focusDistanceDiopters = frameResult
                        .get(CaptureResult.LENS_FOCUS_DISTANCE)
                        ?: Float.NaN,
                    lensState = frameResult.get(CaptureResult.LENS_STATE),
                    rollingShutterSkewNs = frameResult.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW),
                    gyroWindow = if (fromRawZsl) null else gyroWindow,
                    // Resolve noise from the same result as this RAW's ISO/CFA. The early
                    // snapshot belongs to the logical result, while dimension matching above
                    // may select a different physical sensor. If its profile is absent, let
                    // the noise resolver use its declared fallback, not another sensor's model.
                    channelNoiseProfile = captureChannelNoiseProfile(frameResult),
                    multiFrameCaptureRole = if (fromRawZsl && shot.expectedFrames > 1) MultiFrameCaptureRole.BASE
                        else frozenMetadata?.multiFrameCaptureRole ?: (frameResult.request.operationTag as? MultiFrameCaptureRole),
                    dynamicBlackLevelByCfaPosition = frameResult
                        .get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
                        ?.takeIf { it.size >= 4 }
                        ?.copyOf(4)
                        ?: frozenMetadata?.dynamicBlackLevelByCfaPosition?.copyOf(),
                    fromRawZsl = fromRawZsl,
                )
            } else {
                null
            }
            if (shot.inspectRawIspCcm && frameResult != null) {
                val role = frameMetadata?.multiFrameCaptureRole ?: (frameResult.request.operationTag as? MultiFrameCaptureRole)
                if (role == null || role == MultiFrameCaptureRole.BASE) {
                    try {
                        logRawIspCcmComparison(
                            shot, frameResult, effectiveCharacteristics?.associatedMetadataCameraId(), reportedPhysicalCameraId,
                        )
                    } catch (error: RuntimeException) {
                        PLog.w(TAG, "Unable to compare RAW and preview CCM for capture ${shot.id}", error)
                    }
                }
            }

            if (shot.continuousBurst) {
                val callback = onImageCaptured
                if (callback != null) {
                    callback(image, captureInfo, effectiveCharacteristics, frameResult, frameMetadata)
                } else {
                    image.close()
                }
            } else {
                shot.frames.put(
                    image.timestamp,
                    CapturedPhotoFrame(
                        image,
                        captureInfo,
                        effectiveCharacteristics,
                        frameResult,
                        frameMetadata,
                        gyroWindow = gyroWindow,
                    ),
                )?.image?.close()
            }
            deliverPhotoCaptureIfReady(shot)
        } catch (e: Exception) {
            PLog.e(TAG, "Error processing joined capture data", e)
            image.close()
            failPhotoCapture(shot, "failed to construct captured frame: ${e.message}", retryUltra = true)
        }
    }

    /**
     * 释放资源
     */
    fun release() {
        slowMotionDebugReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        slowMotionDebugReceiver = null
        val handler = cameraHandler
        if (handler != null) {
            val latch = java.util.concurrent.CountDownLatch(1)
            releaseCloseLatch = latch
            handler.post {
                closeCamera()
                if (cameraDeviceLifecycle == CameraDeviceLifecycle.CLOSED) {
                    latch.countDown()
                }
            }
            try {
                latch.await(2000, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                PLog.e(TAG, "Interrupted while waiting for camera close during release", e)
            } finally {
                releaseCloseLatch = null
            }
        } else {
            closeCamera()
        }
        burstGyroRecorder.release()
        videoRecorder.release()
        stopBackgroundThread()
        cameraDiscovery.clearCache()
    }

    /**
     * 设置是否启用 Live Photo
     */
    fun setUseLivePhoto(enabled: Boolean) {
        _state.update { s -> s.copy(useLivePhoto = enabled) }
        syncZslStream("live photo: $enabled")
        if (_state.value.isLivePhotoEnabled) {
            livePhotoRecorder.startRecording()
        } else {
            livePhotoRecorder.stopRecording()
        }
    }

    fun setZeroShutterLag(enabled: Boolean) {
        if (_state.value.zeroShutterLag == enabled) return
        _state.update { s -> s.copy(zeroShutterLag = enabled) }
        syncZslStream("zero shutter lag: $enabled")
    }

    fun setUseP010(enabled: Boolean) {
        _state.update { s -> s.copy(useP010 = enabled) }
    }

    fun setUseP3ColorSpace(enabled: Boolean) {
        _state.update { s -> s.copy(useP3ColorSpace = enabled) }
    }

    fun setLocation(latitude: Double?, longitude: Double?) {
        PLog.d(TAG, "setLocation: $latitude, $longitude")
        _state.update { s -> s.copy(latitude = latitude, longitude = longitude) }
    }

    /**
     * 启动连拍
     */
    fun startBurstCapture(photoCaptureOptions: PhotoCaptureOptions, onAccepted: (() -> Unit)? = null) {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post { startBurstCapture(photoCaptureOptions, onAccepted) }
            return
        }
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        val reader = imageReader ?: return
        if (_state.value.ultraHighResolutionEnabled || ultraHighResolutionAttempt != null) return
        val isStartingNewBurst = !_state.value.burstCapturing
        if (isStartingNewBurst && (_state.value.isCapturing || photoCaptures.values.any { it.continuousBurst })) return
        if (!isStartingNewBurst && onAccepted != null) return
        if (isStartingNewBurst) clearRawZslFrames()
        val shot = pendingContinuousBurstCapture ?: reservePhotoCapture(
            _state.value.copy(burstCapturing = true, isCapturing = true),
            reader,
            photoCaptureOptions,
            continuousBurst = true,
        )
        pendingContinuousBurstCapture = null
        if (shot == null) {
            if (!isStartingNewBurst) {
                burstCapturing = false
                _state.update { it.copy(burstCapturing = false, isCapturing = false) }
                resetPreviewAfterCapture()
            }
            return
        }
        if (isStartingNewBurst) {
            PLog.d(TAG, "Start Burst Capture: options=${shot.photoCaptureOptions}")
            zslSkipReason(shot.state, reader)?.let(::logZslSkip)
            _state.update { it.copy(burstCapturing = true, isCapturing = true) }
            burstCapturing = true
            try {
                onAccepted?.invoke()
            } catch (e: Exception) {
                failPhotoCapture(shot, "continuous burst acceptance callback failed")
                burstCapturing = false
                _state.update { it.copy(burstCapturing = false, isCapturing = false) }
                resetPreviewAfterCapture()
                PLog.e(TAG, "Continuous burst acceptance callback failed", e)
                return
            }
        }
        if (isStartingNewBurst && shouldUseContinuousBurstTorch(_state.value)) {
            pendingContinuousBurstCapture = shot
            PLog.d(TAG, "Starting continuous burst torch warm-up")
            runMultiFrameTorchWarmupSequence {
                if (!_state.value.burstCapturing) return@runMultiFrameTorchWarmupSequence
                isContinuousBurstTorchActive = true
                startBurstCapture(shot.photoCaptureOptions)
            }
            return
        }

        try {
            val isRawCapture = isRawCaptureReader(imageReader)
            val captureOptions = shot.photoCaptureOptions
            val captureBuilder = device.createCaptureRequest(captureOptions.template.camera2Value).apply {
                imageReader?.surface?.let { addTarget(it) }
                if (!isRawCapture && shouldMirrorStillCaptureToPreview()) {
                    previewSurface?.let { addTarget(it) }
                } else if (isRawCapture) {
                    PLog.d(TAG, "RAW burst capture uses RAW target only to avoid unstable RAW+preview still requests")
                }

                applyBaseCameraSettings(this, isCapture = true, isRawCapture = isRawCapture)
                captureOptions.intent.camera2Value?.let { set(CaptureRequest.CONTROL_CAPTURE_INTENT, it) }

                if (isContinuousBurstTorchActive) {
                    if (usesCameraAutoExposure(_state.value)) {
                        set(
                            CaptureRequest.CONTROL_AE_MODE,
                            resolveSupportedAeMode(CaptureRequest.CONTROL_AE_MODE_ON)
                        )
                        val aeLockAvailable = getActiveOpenCameraCharacteristics()
                            ?.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true
                        if (aeLockAvailable) {
                            set(CaptureRequest.CONTROL_AE_LOCK, true)
                        }
                    }
                    set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                }

                setAePrecaptureTriggerIfSupported(
                    this,
                    CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE,
                )

                builder.get(CaptureRequest.CONTROL_AF_MODE)?.let { set(CaptureRequest.CONTROL_AF_MODE, it) }
                builder.get(CaptureRequest.LENS_FOCUS_DISTANCE)?.let { set(CaptureRequest.LENS_FOCUS_DISTANCE, it) }
                builder.get(CaptureRequest.CONTROL_AF_REGIONS)?.let { set(CaptureRequest.CONTROL_AF_REGIONS, it) }
                builder.get(CaptureRequest.CONTROL_AE_REGIONS)?.let { set(CaptureRequest.CONTROL_AE_REGIONS, it) }
            }

            val request = buildRawMeteredRequest(captureBuilder)
            val requests = mutableListOf<CaptureRequest>()
            for (i in 0 until BURST_CAPTURE_BATCH_SIZE) {
                requests.add(request)
            }
            submitPhotoCapture(shot, session, requests)
        } catch (e: Exception) {
            failPhotoCapture(shot, "continuous burst submission failed")
            PLog.e(TAG, "Failed to start hardware burst capture", e)
            burstCapturing = false
            _state.update { s -> s.copy(burstCapturing = false, isCapturing = false) }
            resetPreviewAfterCapture()
        }
    }

    private fun shouldMirrorStillCaptureToPreview(): Boolean {
        val isLivePhotoCapture = _state.value.isLivePhotoEnabled || _state.value.isCapturingLivePhoto
        if (isLivePhotoCapture) {
            PLog.i(
                TAG,
                "Skipping preview target on still capture to avoid Live Photo flash frame and preview flicker"
            )
            return false
        }
        return true
    }

    private fun checkBurstCaptureContinue(photoCaptureOptions: PhotoCaptureOptions) {
        if (!state.value.burstCapturing) return
        if (CAPTURE_READER_MAX_IMAGES - zslReservedImages() - shotImagesOccupied() < BURST_CAPTURE_BATCH_SIZE) {
            burstCapturing = false
            _state.update { it.copy(burstCapturing = false, isCapturing = false) }
            resetPreviewAfterCapture()
            return
        }
        startBurstCapture(photoCaptureOptions)
    }

    /**
     * 停止连拍
     */
    fun stopBurstCapture() {
        val handler = cameraHandler
        if (handler != null && Looper.myLooper() != handler.looper) {
            handler.post {
                stopBurstCapture()
            }
            return
        }
        if (!_state.value.burstCapturing) return
        PLog.d(TAG, "Stop Burst Capture")
        val session = captureSession
        // Disable continuation before aborting; completion callbacks must not queue another batch.
        burstCapturing = false
        _state.update { it.copy(burstCapturing = false, isCapturing = false) }
        try {
            session?.abortCaptures()
        } catch (e: CameraAccessException) {
            PLog.w(TAG, "Camera inaccessible during burst stop", e)
            invalidateCaptureSession(session, "camera inaccessible during burst stop")
        } catch (e: IllegalStateException) {
            // The framework can close the session before its onClosed callback reaches us.
            PLog.w(TAG, "Capture session closed during burst stop", e)
            invalidateCaptureSession(session, "session closed during burst stop")
        } finally {
            resetPreviewAfterCapture()
        }
    }
}
