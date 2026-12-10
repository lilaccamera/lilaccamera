package com.hinnka.mycamera.viewmodel

import com.hinnka.mycamera.mgc.PhotonLookContract
import android.util.Log
import android.app.Application
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CaptureResult
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.hinnka.mycamera.camera.*
import com.hinnka.mycamera.render.RenderQueue
import com.hinnka.mycamera.render.defaultHdrEffectEnabled
import com.hinnka.mycamera.render.resolveCaptureDenoiseStrengths
import com.hinnka.mycamera.render.resolveCaptureRawRenderingEngine
import com.hinnka.mycamera.render.resolveCaptureSharpening
import com.hinnka.mycamera.data.ContentRepository
import com.hinnka.mycamera.data.CaptureButtonStyle
import com.hinnka.mycamera.data.CaptureSoundRepository
import com.hinnka.mycamera.R
import com.hinnka.mycamera.data.DevelopAnimationStyle
import com.hinnka.mycamera.frame.FrameRenderer
import com.hinnka.mycamera.data.PresetPackageManager
import com.hinnka.mycamera.data.RawTuningConfiguration
import com.hinnka.mycamera.data.RawTuningProfileInfo
import com.hinnka.mycamera.data.RawTuningProfileManager
import com.hinnka.mycamera.data.RawTuningSettings
import com.hinnka.mycamera.processor.PhotonSensorSizeGroup
import com.hinnka.mycamera.data.UserPreferences
import com.hinnka.mycamera.data.VolumeKeyAction
import com.hinnka.mycamera.data.builtInPresetRevision
import com.hinnka.mycamera.data.isBuiltInRecord
import com.hinnka.mycamera.data.resolveCameraPresets
import com.hinnka.mycamera.frame.FrameEditorDraft
import com.hinnka.mycamera.frame.FrameInfo
import com.hinnka.mycamera.frame.FramePreviewFactory
import com.hinnka.mycamera.frame.FramePreviewSelection
import com.hinnka.mycamera.gallery.GalleryManager
import com.hinnka.mycamera.gallery.MediaMetadata
import com.hinnka.mycamera.gallery.db.GalleryMediaStore
import com.hinnka.mycamera.gallery.PhotoColorRecipeEdits
import com.hinnka.mycamera.gallery.PhotoSavePath
import com.hinnka.mycamera.lut.BaselineColorCorrectionTarget
import com.hinnka.mycamera.lut.BakedLutExporter
import com.hinnka.mycamera.lut.LutConfig
import com.hinnka.mycamera.lut.LutConverter
import com.hinnka.mycamera.lut.sortLutsByUserOrder
import com.hinnka.mycamera.lut.LutInfo
import com.hinnka.mycamera.lut.creator.LutGenerator
import com.hinnka.mycamera.model.CameraPreset
import com.hinnka.mycamera.model.ColorRecipeParams
import com.hinnka.mycamera.model.LutSelectorMode
import com.hinnka.mycamera.model.RecipeParam
import com.hinnka.mycamera.model.SafeImage
import com.hinnka.mycamera.model.toEffectParams
import com.hinnka.mycamera.model.withoutIndependentEffects
import com.hinnka.mycamera.ml.DepthModelManager
import com.hinnka.mycamera.phantom.PhantomWidgetProvider
import com.hinnka.mycamera.preview.EyeFocusPreviewFrame
import com.hinnka.mycamera.preview.PortraitFace
import com.hinnka.mycamera.camera.ViewRect
import com.hinnka.mycamera.camera.SonySubjectKeys
import com.hinnka.mycamera.preview.PreviewEyeFocusProcessor
import com.hinnka.mycamera.processor.BokehStyle
import com.hinnka.mycamera.processor.CaptureProcessingQueue
import com.hinnka.mycamera.processor.RawBurstFrameRole
import com.hinnka.mycamera.processor.MgcSpatialOutputMode
import com.hinnka.mycamera.processor.MgcMergeMethod
import com.hinnka.mycamera.processor.MgcRawMaxMode
import com.hinnka.mycamera.processor.RawmaxExposurePlanner
import com.hinnka.mycamera.processor.RawStackFrame
import com.hinnka.mycamera.raw.ColorSpace
import com.hinnka.mycamera.raw.DcpProfileParser
import com.hinnka.mycamera.raw.DcpInfo
import com.hinnka.mycamera.raw.RawEnginePreviewAdjustments
import com.hinnka.mycamera.raw.RawEnginePreviewPlan
import com.hinnka.mycamera.raw.RawEnginePreviewResolver
import com.hinnka.mycamera.raw.RawEnginePreviewSettings
import com.hinnka.mycamera.raw.RawEnginePreviewSource
import com.hinnka.mycamera.raw.HncsFilmCurveMode
import com.hinnka.mycamera.raw.HncsRenderIntent
import com.hinnka.mycamera.raw.RawColorCalibrationMode
import com.hinnka.mycamera.raw.RawOutputUpscaleMode
import com.hinnka.mycamera.raw.HncsProfileManager
import com.hinnka.mycamera.color.TransferCurve
import com.hinnka.mycamera.model.EffectParams
import com.hinnka.mycamera.raw.RawProcessingPreferences
import com.hinnka.mycamera.raw.RawSceneExposureMath
import com.hinnka.mycamera.raw.RawProfile
import com.hinnka.mycamera.raw.RawCfaCorrection
import com.hinnka.mycamera.raw.RawCaptureExposureCompensationMetadata
import com.hinnka.mycamera.raw.RawDemosaicProcessor
import com.hinnka.mycamera.raw.RawDigitalZoomResampling
import com.hinnka.mycamera.raw.RawProfileToneMapMode
import com.hinnka.mycamera.raw.LumixPhotoStyle
import com.hinnka.mycamera.raw.CanonPictureStyle
import com.hinnka.mycamera.raw.RawRenderingEngine
import com.hinnka.mycamera.raw.RawDenoiseDefaults
import com.hinnka.mycamera.raw.SingleImageDenoiseTuning
import com.hinnka.mycamera.raw.RawSharpeningDefaults
import com.hinnka.mycamera.raw.RawToneMappingParameters
import com.hinnka.mycamera.raw.RawNoiseProfileInfo
import com.hinnka.mycamera.raw.RawNoiseProfileManager
import com.hinnka.mycamera.raw.RawWhiteLevelCorrection
import com.hinnka.mycamera.raw.SpectralFilmProfile
import com.hinnka.mycamera.raw.SpectralFilmSelection
import com.hinnka.mycamera.raw.SpectralFilmTuning
import com.hinnka.mycamera.raw.fotufilm.FotufilmDocument
import com.hinnka.mycamera.raw.fotufilm.FotufilmDocumentStorage
import com.hinnka.mycamera.screencapture.PhantomPipCrop
import com.hinnka.mycamera.stabilization.ExternalLensStabilizationConfig
import com.hinnka.mycamera.ui.camera.CameraGLSurfaceView
import com.hinnka.mycamera.ui.camera.captureLastFrame
import androidx.compose.ui.geometry.Rect
import com.hinnka.mycamera.ui.camera.ZoomDisplayMode
import com.hinnka.mycamera.utils.*
import com.hinnka.mycamera.video.CaptureMode
import com.hinnka.mycamera.video.VideoAudioInputManager
import com.hinnka.mycamera.video.VideoAudioInputOption
import com.hinnka.mycamera.video.VideoAspectRatio
import com.hinnka.mycamera.video.VideoBitratePreset
import com.hinnka.mycamera.video.VideoFpsPreset
import com.hinnka.mycamera.video.VideoLogProfile
import com.hinnka.mycamera.video.VideoLogLutMode
import com.hinnka.mycamera.video.VideoRecordingPath
import com.hinnka.mycamera.video.VideoResolutionPreset
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID
import kotlin.math.abs
import kotlin.math.hypot

data class MultipleExposureFrame(
    val index: Int,
    val file: File
)

private data class PendingRawStackFrame(
    val frame: RawStackFrame,
    val captureInfo: CaptureInfo,
    val characteristics: CameraCharacteristics?,
    val captureResult: CaptureResult?,
)

private data class CaptureSettingsSnapshot(
    @Volatile var state: CameraState,
    val preferences: UserPreferences,
    val lutId: String,
    val frameId: String?,
    val recipe: ColorRecipeParams,
    val photoColorRecipeEdits: String?,
    val cameraId: String,
    val sensorSizeGroup: PhotonSensorSizeGroup?,
    val sensorOrientation: Int,
    val lensFacing: Int,
    val deviceRotation: Int,
    val blackBorderCrop: RawBlackBorderCrop,
    val multipleExposure: Boolean,
    val photoId: String = UUID.randomUUID().toString(),
    val galleryRegistration: CompletableDeferred<Unit> = CompletableDeferred(),
    // Exposure matching needs the unfiltered source; UI placeholders need the displayed look.
    @Volatile var originalThumbnail: Bitmap? = null,
    @Volatile var displayThumbnail: Bitmap? = null,
    var livePhotoVideo: CompletableDeferred<Pair<File, Long>?>? = null,
    var captureId: Long = 0L,
    @Volatile var captureCompleted: Boolean = false,
    @Volatile var processingFinished: Boolean = false,
    @Volatile var savedPhotoId: String? = null,
) {
    val rawTuningSettings = preferences.rawTuningConfiguration.settingsForLens(cameraId, sensorSizeGroup)
    val rawTuningImaging by lazy { preferences.rawTuningConfiguration.imagingForLens(cameraId, sensorSizeGroup) }

    fun photoOrientationOffset(captureInfo: CaptureInfo): Int {
        val manualOffset = preferences.cameraOrientationOffsets[cameraId] ?: 0
        val opticallyInverted = preferences.externalLensStabilizationConfig
            .isInvertedFor(captureInfo.opticalCameraId)
        return (manualOffset + if (opticallyInverted) 180 else 0) % 360
    }
}

/** The shutter preview remains visible until the matching final thumbnail has loaded. */
class HeldPreviewFrame(val bitmap: Bitmap, val bounds: Rect)

const val THUMB_MOTION = "ThumbMotion"

data class CapturedThumbnail(
    val captureId: Long,
    val photoId: String,
    val bitmap: Bitmap?,
    val savedPhotoId: String?,
    val processingFinished: Boolean,
    val finalThumbnailLoaded: Boolean = false,
)

data class MultipleExposureSessionState(
    val enabled: Boolean = false,
    val sessionId: String? = null,
    val targetCount: Int = 2,
    val capturedCount: Int = 0,
    val frames: List<MultipleExposureFrame> = emptyList(),
    val isProcessing: Boolean = false,
    val previewBitmap: Bitmap? = null
) {
    val isSessionActive: Boolean
        get() = sessionId != null

    val canFinish: Boolean
        get() = capturedCount >= 2 && !isProcessing
}

private fun resolvePreviewBaselineTarget(prefs: UserPreferences, rawCaptureEnabled: Boolean): BaselineColorCorrectionTarget? {
    return BaselineColorCorrectionTarget.RAW.takeIf {
        rawCaptureEnabled && !prefs.phantomMode
    }
}

private fun CameraState.canSwitchShootingMode(): Boolean =
    !videoRecordingState.isRecording && !videoRecordingState.isProcessing &&
        !isCapturing && !isCapturingLivePhoto && countdownValue == 0

private data class RawSpectralFilmSettings(
    val stock: String?,
    val print: String?,
    val tuning: SpectralFilmTuning
)

// lilac keeps its YUV viewfinder: its ZSL ring, fixed viewfinder and GPU limits are built on it.
private fun UserPreferences.effectiveRawPreviewStream(): RawPreviewStream =
    if (DeviceQuirks.isLilac) RawPreviewStream.YUV else rawPreviewStream

private fun resolveEffectiveRawAutoExposure(
    userPrefs: UserPreferences? = null,
): Boolean = false

private fun rawProcessingMetadataProperties(
    userPrefs: UserPreferences?,
): Map<String, String> =
    RawDigitalZoomResampling.captureProperties(userPrefs?.rawDigitalZoomResamplingEnabled == true) +
        listOfNotNull(userPrefs?.let { MediaMetadata.RAW_HDR_RATIO_LIMIT to it.mlAeMaxHdrRatio.toString() })

private fun withZslFrames(properties: Map<String, String>, framesBeforePress: Int): Map<String, String> =
    if (framesBeforePress > 0) properties + (MediaMetadata.ZSL_FRAMES_BEFORE_PRESS to framesBeforePress.toString()) else properties
private fun resolveCaptureSharpening(
    isRawCapture: Boolean,
    tuning: RawTuningSettings,
    isUltraHighResolution: Boolean = false,
): Float = when {
    !isRawCapture -> 0f
    isUltraHighResolution -> tuning.ultraHighResolutionSharpening
    else -> tuning.rawMaxSharpening
}.let(RawSharpeningDefaults::normalize)

internal data class CaptureDenoiseStrengths(
    val editableLuma: Float,
    val editableChroma: Float,
    val bakedLuma: Float?,
    val bakedChroma: Float?,
)

/**
 * A merge bakes its configured strengths before writing the DNG and starts with zero editable
 * denoise. A single RAW starts with the fixed single-image strengths in the USER_ADJUSTMENT pass.
 */
internal fun resolveCaptureDenoiseStrengths(
    isRawCapture: Boolean,
    isMergedCapture: Boolean,
    tuning: RawTuningSettings,
    isUltraHighResolution: Boolean = false,
): CaptureDenoiseStrengths {
    if (!isRawCapture) return CaptureDenoiseStrengths(0f, 0f, null, null)
    if (!isMergedCapture) {
        return CaptureDenoiseStrengths(
            editableLuma = SingleImageDenoiseTuning.DEFAULT_LUMA_STRENGTH,
            editableChroma = SingleImageDenoiseTuning.DEFAULT_CHROMA_STRENGTH,
            bakedLuma = null,
            bakedChroma = null,
        )
    }
    val configuredLuma = if (isUltraHighResolution) {
        tuning.ultraHighResolutionNoiseReduction
    } else {
        tuning.rawMaxNoiseReduction
    }
    val configuredChroma = if (isUltraHighResolution) {
        tuning.ultraHighResolutionChromaNoiseReduction
    } else {
        tuning.rawMaxChromaNoiseReduction
    }
    return CaptureDenoiseStrengths(
        editableLuma = 0f,
        editableChroma = 0f,
        bakedLuma = RawDenoiseDefaults.normalize(configuredLuma),
        bakedChroma = RawDenoiseDefaults.normalize(configuredChroma),
    )
}

private data class PresetMatchSnapshot(
    val lutId: String?,
    val colorRecipe: ColorRecipeParams,
    val effects: EffectParams,
    val captureMode: CaptureMode,
    val aspectRatio: String,
    val isProfessionalMode: Boolean,
    val ultraHdrGainMapEnabled: Boolean,
    val frameId: String?,
    val rawDcpId: String?,
    val rawDcpIdsByLens: Map<String, String?>,
    val rawHncsProfileId: String?,
    val rawHncsRenderIntent: HncsRenderIntent,
    val rawHncsFilmCurveMode: HncsFilmCurveMode,
    val rawRenderingEngine: RawRenderingEngine,
    val rawMaxSharpening: Float,
    val rawMaxNoiseReduction: Float,
    val rawMaxChromaNoiseReduction: Float,
    val rawExposureCompensation: Float,
    val rawHighlightsAdjustment: Float,
    val rawShadowsAdjustment: Float,
    val rawBlackPointCorrection: Float,
    val rawWhitePointCorrection: Float,
    val rawOppoMasterToneMap: Boolean,
    val rawLumixPhotoStyle: LumixPhotoStyle,
    val rawCanonPictureStyle: CanonPictureStyle,
    val rawCanonExposureCompensationEv: Float,
    val rawLumixColorMatchingEnabled: Boolean,
    val rawHncsColorMatchingEnabled: Boolean,
    val rawCanonUseR5ColorMatrix: Boolean,
    val rawLeicaUseM9ColorMatrix: Boolean,
    /** 仅含 AgX / Filmic 曲线参数，见 [RawToneMappingParameters.engineToneCurve]。 */
    val rawEngineToneCurve: RawToneMappingParameters,
    val rawSpectralFilmStock: String?,
    val rawSpectralFilmPrint: String?,
    val rawFotufilmDocument: FotufilmDocument?,
    val rawDROMode: String,
    val rawBaselineLutId: String?
) {
    fun matches(preset: com.hinnka.mycamera.model.CameraPreset): Boolean {
        val colorRecipeMatches = colorRecipe.withoutIndependentEffects()
            .isSameAs(preset.colorRecipe.withoutIndependentEffects())
        val presetLutId = CameraPreset.normalizeLutId(preset.lutId)
//        PLog.d("PresetMatchSnapshot", "colorRecipe=$colorRecipe ${preset.colorRecipe} colorRecipe match: $colorRecipeMatches")
        val sharedSettingsMatch = lutId == presetLutId &&
            colorRecipeMatches &&
            effects == preset.effects &&
            frameId == preset.frameId
        if (!sharedSettingsMatch) return false

        if (captureMode == CaptureMode.PHOTO && aspectRatio != preset.aspectRatio) {
            return false
        }
        if (!isProfessionalMode) return true

        return ultraHdrGainMapEnabled == preset.ultraHdrGainMapEnabled &&
            rawDcpId == preset.rawDcpId &&
            rawDcpIdsByLens == preset.rawDcpIdsByLens &&
            rawHncsFilmCurveMode == HncsFilmCurveMode.fromPersistedValue(
                preset.rawHncsFilmCurveMode
            ) &&
            rawRenderingEngine == RawRenderingEngine.fromPersistedName(preset.rawRenderingEngine) &&
            rawMaxSharpening == preset.rawMaxSharpening &&
            rawMaxNoiseReduction == preset.rawMaxNoiseReduction &&
            rawMaxChromaNoiseReduction == preset.rawMaxChromaNoiseReduction &&
            rawExposureCompensation == preset.rawExposureCompensation &&
            rawHighlightsAdjustment == preset.rawHighlightsAdjustment &&
            rawShadowsAdjustment == preset.rawShadowsAdjustment &&
            rawBlackPointCorrection == preset.rawBlackPointCorrection &&
            rawWhitePointCorrection == preset.rawWhitePointCorrection &&
            rawLumixPhotoStyle == LumixPhotoStyle.fromPersistedValue(preset.rawLumixPhotoStyle) &&
            rawCanonPictureStyle == CanonPictureStyle.fromPersistedValue(preset.rawCanonPictureStyle) &&
            rawCanonExposureCompensationEv == preset.rawCanonExposureCompensationEv &&
            rawLumixColorMatchingEnabled == preset.rawLumixColorMatchingEnabled &&
            rawHncsColorMatchingEnabled == preset.rawHncsColorMatchingEnabled &&
            rawCanonUseR5ColorMatrix == preset.rawCanonUseR5ColorMatrix &&
            rawLeicaUseM9ColorMatrix == preset.rawLeicaUseM9ColorMatrix &&
            rawOppoMasterToneMap == preset.rawOppoMasterToneMap &&
            rawEngineToneCurve == preset.rawEngineToneCurve() &&
            rawSpectralFilmStock == preset.rawSpectralFilmStock &&
            rawSpectralFilmPrint == preset.rawSpectralFilmPrint &&
            rawFotufilmDocument == FotufilmDocumentStorage.decode(preset.rawFotufilmDocument, "preset ${preset.id}") &&
            rawDROMode == preset.rawDROMode &&
            rawBaselineLutId == preset.rawBaselineLutId
    }

    fun mismatchSummary(preset: com.hinnka.mycamera.model.CameraPreset): String {
        val presetLutId = CameraPreset.normalizeLutId(preset.lutId)
        val presetRawRenderingEngine = RawRenderingEngine.fromPersistedName(preset.rawRenderingEngine)
        val differences = buildList {
            if (lutId != presetLutId) add("lutId current=$lutId preset=$presetLutId")
            if (
                !colorRecipe.withoutIndependentEffects()
                    .isSameAs(preset.colorRecipe.withoutIndependentEffects())
            ) {
                add("colorRecipe differs")
            }
            if (effects != preset.effects) add("effects current=$effects preset=${preset.effects}")
            if (frameId != preset.frameId) add("frameId current=$frameId preset=${preset.frameId}")
            if (captureMode == CaptureMode.PHOTO && aspectRatio != preset.aspectRatio) {
                add("aspectRatio current=$aspectRatio preset=${preset.aspectRatio}")
            }
            if (isProfessionalMode) {
                if (ultraHdrGainMapEnabled != preset.ultraHdrGainMapEnabled) {
                    add(
                        "ultraHdrGainMapEnabled current=$ultraHdrGainMapEnabled " +
                            "preset=${preset.ultraHdrGainMapEnabled}"
                    )
                }
                if (rawDcpId != preset.rawDcpId) add("rawDcpId current=$rawDcpId preset=${preset.rawDcpId}")
                if (rawDcpIdsByLens != preset.rawDcpIdsByLens) {
                    add("rawDcpIdsByLens current=$rawDcpIdsByLens preset=${preset.rawDcpIdsByLens}")
                }
                val presetHncsFilmCurveMode = HncsFilmCurveMode.fromPersistedValue(
                    preset.rawHncsFilmCurveMode
                )
                if (rawHncsFilmCurveMode != presetHncsFilmCurveMode) {
                    add(
                        "rawHncsFilmCurveMode current=$rawHncsFilmCurveMode " +
                            "preset=$presetHncsFilmCurveMode"
                    )
                }
                if (rawRenderingEngine != presetRawRenderingEngine) {
                    add("rawRenderingEngine current=$rawRenderingEngine preset=$presetRawRenderingEngine")
                }
                if (rawMaxSharpening != preset.rawMaxSharpening) {
                    add("rawMaxSharpening current=$rawMaxSharpening preset=${preset.rawMaxSharpening}")
                }
                if (rawMaxNoiseReduction != preset.rawMaxNoiseReduction) {
                    add(
                        "rawMaxNoiseReduction current=$rawMaxNoiseReduction " +
                            "preset=${preset.rawMaxNoiseReduction}"
                    )
                }
                if (rawMaxChromaNoiseReduction != preset.rawMaxChromaNoiseReduction) {
                    add(
                        "rawMaxChromaNoiseReduction current=$rawMaxChromaNoiseReduction " +
                            "preset=${preset.rawMaxChromaNoiseReduction}"
                    )
                }
                if (rawExposureCompensation != preset.rawExposureCompensation) {
                    add(
                        "rawExposureCompensation current=$rawExposureCompensation " +
                            "preset=${preset.rawExposureCompensation}"
                    )
                }
                if (rawHighlightsAdjustment != preset.rawHighlightsAdjustment) {
                    add(
                        "rawHighlightsAdjustment current=$rawHighlightsAdjustment " +
                            "preset=${preset.rawHighlightsAdjustment}"
                    )
                }
                if (rawShadowsAdjustment != preset.rawShadowsAdjustment) {
                    add(
                        "rawShadowsAdjustment current=$rawShadowsAdjustment " +
                            "preset=${preset.rawShadowsAdjustment}"
                    )
                }
                if (rawBlackPointCorrection != preset.rawBlackPointCorrection) {
                    add(
                        "rawBlackPointCorrection current=$rawBlackPointCorrection " +
                            "preset=${preset.rawBlackPointCorrection}"
                    )
                }
                if (rawWhitePointCorrection != preset.rawWhitePointCorrection) {
                    add(
                        "rawWhitePointCorrection current=$rawWhitePointCorrection " +
                            "preset=${preset.rawWhitePointCorrection}"
                    )
                }
                if (rawLumixPhotoStyle != LumixPhotoStyle.fromPersistedValue(preset.rawLumixPhotoStyle)) {
                    add("rawLumixPhotoStyle current=$rawLumixPhotoStyle preset=${preset.rawLumixPhotoStyle}")
                }
                if (rawCanonPictureStyle != CanonPictureStyle.fromPersistedValue(preset.rawCanonPictureStyle)) {
                    add("rawCanonPictureStyle current=$rawCanonPictureStyle preset=${preset.rawCanonPictureStyle}")
                }
                if (rawCanonExposureCompensationEv != preset.rawCanonExposureCompensationEv) {
                    add("rawCanonExposureCompensationEv current=$rawCanonExposureCompensationEv preset=${preset.rawCanonExposureCompensationEv}")
                }
                if (rawLumixColorMatchingEnabled != preset.rawLumixColorMatchingEnabled ||
                    rawHncsColorMatchingEnabled != preset.rawHncsColorMatchingEnabled
                ) {
                    add(
                        "rawColorMatching current=$rawLumixColorMatchingEnabled/$rawHncsColorMatchingEnabled " +
                            "preset=${preset.rawLumixColorMatchingEnabled}/${preset.rawHncsColorMatchingEnabled}"
                    )
                }
                if (rawCanonUseR5ColorMatrix != preset.rawCanonUseR5ColorMatrix) {
                    add(
                        "rawCanonUseR5ColorMatrix current=$rawCanonUseR5ColorMatrix " +
                            "preset=${preset.rawCanonUseR5ColorMatrix}"
                    )
                }
                if (rawLeicaUseM9ColorMatrix != preset.rawLeicaUseM9ColorMatrix) {
                    add(
                        "rawLeicaUseM9ColorMatrix current=$rawLeicaUseM9ColorMatrix " +
                            "preset=${preset.rawLeicaUseM9ColorMatrix}"
                    )
                }
                if (rawOppoMasterToneMap != preset.rawOppoMasterToneMap) {
                    add(
                        "rawOppoMasterToneMap current=$rawOppoMasterToneMap " +
                            "preset=${preset.rawOppoMasterToneMap}"
                    )
                }
                if (rawEngineToneCurve != preset.rawEngineToneCurve()) {
                    add("rawEngineToneCurve current=$rawEngineToneCurve preset=${preset.rawEngineToneCurve()}")
                }
                if (rawSpectralFilmStock != preset.rawSpectralFilmStock) {
                    add("rawSpectralFilmStock current=$rawSpectralFilmStock preset=${preset.rawSpectralFilmStock}")
                }
                if (rawSpectralFilmPrint != preset.rawSpectralFilmPrint) {
                    add("rawSpectralFilmPrint current=$rawSpectralFilmPrint preset=${preset.rawSpectralFilmPrint}")
                }
                val presetFotufilmDocument =
                    FotufilmDocumentStorage.decode(preset.rawFotufilmDocument, "preset ${preset.id}")
                if (rawFotufilmDocument != presetFotufilmDocument) {
                    add("rawFotufilmDocument current=$rawFotufilmDocument preset=$presetFotufilmDocument")
                }
                if (rawDROMode != preset.rawDROMode) {
                    add("rawDROMode current=$rawDROMode preset=${preset.rawDROMode}")
                }
                if (rawBaselineLutId != preset.rawBaselineLutId) {
                    add("rawBaselineLutId current=$rawBaselineLutId preset=${preset.rawBaselineLutId}")
                }
            }
        }
        return differences.joinToString("; ").ifEmpty { "unknown" }
    }
}

private data class ActivePresetMatchState(
    val prefs: UserPreferences,
    val presets: List<com.hinnka.mycamera.model.CameraPreset>,
    val isProfessionalMode: Boolean,
    val aspectRatio: String,
    val lutId: String,
    val recipe: ColorRecipeParams,
    val effects: EffectParams
)

private data class SettingValue<T>(val value: T)

internal fun resolveMultiFrameOutputScale(
    useJpgMax: Boolean,
    useRawMax: Boolean,
    rawMaxOutputScale: Float,
    jpgMultiFrameDenoiseOutputScale: Float = MultiFrameConfig.DEFAULT_SUPER_RESOLUTION_SCALE,
): Float? = when {
    useRawMax -> MultiFrameConfig.normalizeOutputScale(
        outputScale = rawMaxOutputScale,
        fallback = MultiFrameConfig.DEFAULT_SUPER_RESOLUTION_SCALE,
    )
    useJpgMax -> MultiFrameConfig.normalizeOutputScale(jpgMultiFrameDenoiseOutputScale)
    else -> null
}

internal fun resolveLutIdForCaptureMode(
    photoLutId: String?,
    videoLutId: String?,
    separateVideoLutEnabled: Boolean,
    captureMode: CaptureMode,
    defaultLutId: String?,
): String? {
    val persistedLutId = if (captureMode == CaptureMode.VIDEO && separateVideoLutEnabled) {
        videoLutId ?: photoLutId
    } else {
        photoLutId
    }
    return persistedLutId ?: defaultLutId
}

private data class CameraFeatureUpdate(
    val captureMode: SettingValue<CaptureMode>? = null,
    val ultraHighResolution: Boolean? = null,
    val preset: SettingValue<CameraPreset?>? = null,
    val aspectRatio: SettingValue<AspectRatio>? = null,
    val useRaw: SettingValue<Boolean>? = null,
    val useJpgMax: SettingValue<Boolean>? = null,
    val useRawMax: SettingValue<Boolean>? = null,
    val ultraHdrGainMapEnabled: SettingValue<Boolean>? = null,
    val frameId: SettingValue<String?>? = null,
    val rawDcpId: SettingValue<String?>? = null,
    val rawDcpIdsByLens: SettingValue<Map<String, String?>>? = null,
    val rawHncsProfileId: SettingValue<String?>? = null,
    val rawHncsRenderIntent: SettingValue<HncsRenderIntent>? = null,
    val rawHncsFilmCurveMode: SettingValue<HncsFilmCurveMode>? = null,
    val rawRenderingEngine: SettingValue<RawRenderingEngine>? = null,
    val rawMaxSharpening: SettingValue<Float>? = null,
    val rawMaxNoiseReduction: SettingValue<Float>? = null,
    val rawMaxChromaNoiseReduction: SettingValue<Float>? = null,
    val rawExposureCompensation: SettingValue<Float>? = null,
    val rawHighlightsAdjustment: SettingValue<Float>? = null,
    val rawShadowsAdjustment: SettingValue<Float>? = null,
    val rawBlackPointCorrection: SettingValue<Float>? = null,
    val rawWhitePointCorrection: SettingValue<Float>? = null,
    val rawProfileToneMapMode: SettingValue<RawProfileToneMapMode>? = null,
    val rawOppoMasterToneMap: SettingValue<Boolean>? = null,
    val rawLumixPhotoStyle: SettingValue<LumixPhotoStyle>? = null,
    val rawCanonPictureStyle: SettingValue<CanonPictureStyle>? = null,
    val rawCanonExposureCompensationEv: SettingValue<Float>? = null,
    val rawLumixColorMatchingEnabled: SettingValue<Boolean>? = null,
    val rawHncsColorMatchingEnabled: SettingValue<Boolean>? = null,
    val rawCanonUseR5ColorMatrix: SettingValue<Boolean>? = null,
    val rawLeicaUseM9ColorMatrix: SettingValue<Boolean>? = null,
    /** 仅消费 AgX / Filmic 曲线参数。 */
    val rawEngineToneCurve: SettingValue<RawToneMappingParameters>? = null,
    val rawSpectralFilmStock: SettingValue<String?>? = null,
    val rawSpectralFilmTuning: SpectralFilmSelection? = null,
    val rawSpectralFilmPrint: SettingValue<String?>? = null,
    val rawFotufilmDocument: SettingValue<FotufilmDocument?>? = null,
    val droMode: SettingValue<String>? = null,
    val rawBaselineLutId: SettingValue<String?>? = null,
    val useMultipleExposure: SettingValue<Boolean>? = null,
)

internal data class CameraLookSelection(
    val lutId: String,
    val presetRecipe: ColorRecipeParams? = null,
) {
    companion object {
        val None = CameraLookSelection("none")
    }
}

data class CameraLutLook(
    val id: String,
    val config: LutConfig?,
    val recipe: ColorRecipeParams,
    val fromPreset: Boolean = false,
) {
    companion object {
        val None = CameraLutLook("none", null, ColorRecipeParams.DEFAULT)
    }
}

private fun CameraLutLook.photoColorRecipeEdits(): String? =
    if (id == "none" && (fromPreset || !recipe.isSameAs(ColorRecipeParams.DEFAULT))) {
        PhotoColorRecipeEdits(base = recipe).toJson()
    } else {
        null
    }

/**
 * 相机 ViewModel
 * 使用 Camera2Controller 支持隐藏摄像头
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CameraViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "CameraViewModel"

        /** Back camera stacks still being merged and saved; reopening the camera during one can run a 4 GB phone out of memory. */
        val backStacksInFlight = MutableStateFlow(0)

        /** YUV stacks pick their reference among the first frames only: later ones see more scene motion. */
        private const val GYRO_REFERENCE_CANDIDATES = 4
        private const val GYRO_REFERENCE_MIN_COVERAGE = 0.8f

        /** Another frame must have less than half the first frame's motion score to become the reference. */
        private const val GYRO_REFERENCE_MIN_GAIN = 0.5f
        private const val HDR_BRACKET_FRAME_COUNT = 3
        private const val HDR_BRACKET_ZERO_INDEX = 0
        private const val HDR_BRACKET_LOW_INDEX = 2
        private const val FIRST_PREVIEW_PREWARM_GRACE_MS = 1_000L
        private const val MIN_PREWARM_MEMORY_CLASS_MB = 384
        private const val EYE_FOCUS_MOVE_THRESHOLD = 0.035f
        private const val EYE_FOCUS_MAX_AF_TRIGGER_FPS = 15L
        private const val EYE_FOCUS_MIN_TRIGGER_INTERVAL_MS =
            (1_000L + EYE_FOCUS_MAX_AF_TRIGGER_FPS - 1L) / EYE_FOCUS_MAX_AF_TRIGGER_FPS
        private const val EYE_FOCUS_REFRESH_INTERVAL_MS = 1_800L
        private const val EYE_FOCUS_RETRY_INTERVAL_MS = 1_200L
        private const val PORTRAIT_FACE_MAX_AGE_MS = 1_500L
        private const val PORTRAIT_DEFAULT_APERTURE = 2.0f
        /** A manual exposure this long or longer keeps the hold-still light on like a multi-frame shot. */
        private const val LED_LONG_EXPOSURE_NS = 250_000_000L
        // The shot flash: white for 400 ms, then the LED's own off phase until the meter returns (see SMILE_SHOT).
        private const val SMILE_FLASH_MS = 700L
        private const val SMILE_METER_STEPS = 8
        // At most about 3 light updates a second, under Android's limit; a full ramp takes 2.4 s.
        private const val SMILE_METER_TICK_MS = 300L
        private const val SMILE_METER_SMOOTHING = 0.35f
        private const val SMILE_METER_FADE = 0.9f
    }

    private data class HdrBracketFrame(
        val image: SafeImage,
        val captureResult: CaptureResult?,
        val originalIndex: Int,
        val timestamp: Long
    )

    private data class HdrBracketFrameOrder(
        val images: List<SafeImage>,
        val captureResults: List<CaptureResult?>
    )

    private val cameraController = Camera2Controller(application)

    // 内容仓库（单例，与 GalleryViewModel 共享）
    private val contentRepository = ContentRepository.getInstance(application)
    private val presetPackageManager = PresetPackageManager(application, contentRepository)

    private val userPreferencesRepository = contentRepository.userPreferencesRepository
    private val previewEyeFocusProcessor = PreviewEyeFocusProcessor(application)

    // 计费管理器
    private val billingManager = com.hinnka.mycamera.billing.BillingManagerImpl(application)
    val isPurchased = billingManager.isPurchased

    // 快门音效播放器
    private val shutterSoundPlayer = ShutterSoundPlayer(application)
    private val captureSoundRepository = CaptureSoundRepository(application, userPreferencesRepository)
    private val _captureSoundImporting = MutableStateFlow(false)
    val captureSoundImporting = _captureSoundImporting.asStateFlow()
    private val _captureSoundErrors = MutableSharedFlow<Int>(extraBufferCapacity = 1)
    val captureSoundErrors = _captureSoundErrors.asSharedFlow()

    // 震动辅助类
    private val vibrationHelper = VibrationHelper(application)
    private val videoAudioInputManager = VideoAudioInputManager(application)

    private val locationManager = LocationManager(application)
    private var locationTrackingForeground = false

    val state: StateFlow<CameraState> = cameraController.state
    val photoCaptureCapabilities = cameraController.photoCaptureCapabilities
    val livePhotoRecorder get() = cameraController.livePhotoRecorder
    val realtimeStabilizationCoordinator get() = cameraController.realtimeStabilizationCoordinator
    val previewYuvChannel get() = cameraController.previewYuvChannel
    val sharedEisRgbFrames get() = cameraController.sharedEisRgbFrames
    val isAlgorithmicStabilizationSupported: Boolean
        get() = cameraController.realtimeStabilizationCoordinator.isGyroscopeAvailable

    // 照片保存完成事件
    private val _imageSavedEvent = MutableSharedFlow<String?>()
    val imageSavedEvent: SharedFlow<String?> = _imageSavedEvent.asSharedFlow()
    private val _ultraHighResolutionFailureEvent = MutableSharedFlow<Boolean>()
    val ultraHighResolutionFailureEvent: SharedFlow<Boolean> = _ultraHighResolutionFailureEvent.asSharedFlow()
    // A multi-frame shot that was taken but could not be saved.
    private val _burstNotSavedEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val burstNotSavedEvent: SharedFlow<Unit> = _burstNotSavedEvent.asSharedFlow()

    // Shutter completion is independent of image delivery and the render/save queue.
    private val _captureCompletedEvent = MutableSharedFlow<MediaMetadata>()
    val captureCompletedEvent = _captureCompletedEvent.asSharedFlow()

    private val _isInitialized = MutableStateFlow(false)
    val isInitialized = _isInitialized.asStateFlow()

    private val _canStartShutterAnimation = MutableStateFlow(false)
    val canStartShutterAnimation = _canStartShutterAnimation.asStateFlow()

    // The preview has drawn a camera frame. The capture result timestamp arrives about 0.1 s later on lilac.
    private val _previewFrameRendered = MutableStateFlow(false)
    val previewFrameRendered = _previewFrameRendered.asStateFlow()

    // 预览和拍摄使用同一个已加载快照，直到新 LUT 和配方都已就绪。
    private val _currentLutLook = MutableStateFlow(CameraLutLook.None)
    val currentLutLook = _currentLutLook.asStateFlow()

    var currentBaselineLutConfig: LutConfig? by mutableStateOf(null)
        private set

    private val _currentEnginePreviewSettings = MutableStateFlow<RawEnginePreviewSettings?>(null)
    val currentEnginePreviewSettings = _currentEnginePreviewSettings.asStateFlow()
    private var yuvEnginePreviewPlan: RawEnginePreviewPlan? = null

    private val _lutLookSelection = MutableStateFlow(CameraLookSelection("none"))
    internal val lutLookSelection = _lutLookSelection.asStateFlow()

    val allPresets: StateFlow<List<CameraPreset>> = userPreferencesRepository.userPreferences
        .map(UserPreferences::resolveCameraPresets)
        .stateIn(viewModelScope, SharingStarted.Eagerly, CameraPreset.BUILT_IN_PRESETS)

    private val activePresetMatchState: StateFlow<ActivePresetMatchState?> = combine(
        combine(
            userPreferencesRepository.userPreferences,
            allPresets,
            isInitialized
        ) { prefs, presets, initialized ->
            if (initialized) prefs to presets else null
        },
        state.map { it.aspectRatio.name to it.isProfessionalMode }.distinctUntilChanged(),
        currentLutLook
    ) { inputs, (aspectRatio, isProfessionalMode), look ->
        inputs?.let { (prefs, presets) ->
            ActivePresetMatchState(
                prefs = prefs,
                presets = presets,
                isProfessionalMode = isProfessionalMode,
                aspectRatio = aspectRatio,
                lutId = look.id,
                recipe = look.recipe,
                effects = look.recipe.toEffectParams()
            )
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val presetApplyInProgress = MutableStateFlow(false)

    /**
     * Whether the settings currently in use differ from the selected preset.
     * Selection and matching are deliberately independent: editing a setting keeps the preset
     * selected and only marks it as modified.
     */
    val isActivePresetModified: StateFlow<Boolean> = combine(
        activePresetMatchState,
        presetApplyInProgress
    ) { matchState, applyingPreset ->
        if (applyingPreset) {
            false
        } else {
            val presetId = matchState?.prefs?.activePresetId ?: return@combine false
            val preset = matchState.presets.firstOrNull { it.id == presetId }
                ?: return@combine false
            preset.isAvailableInMode(matchState.isProfessionalMode) && !matchState.toPresetMatchSnapshot().matches(preset)
        }
    }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    var draftPreset: com.hinnka.mycamera.model.CameraPreset? = null

    private val cameraLookMutex = Mutex()
    private val presetMutationMutex = Mutex()
    private var presetApplyGeneration = 0L
    private var lutLoadJob: Job? = null
    private var shootingModeSwitchJob: Job? = null

    fun prepareCurrentSettingsPresetDraft(name: String): com.hinnka.mycamera.model.CameraPreset {
        return createPresetFromCurrentSettings(
            id = UUID.randomUUID().toString(),
            name = name,
            isBuiltIn = false
        ).also {
            draftPreset = it
        }
    }

    private fun createPresetFromCurrentSettings(
        id: String,
        name: String,
        isBuiltIn: Boolean
    ): com.hinnka.mycamera.model.CameraPreset {
        val look = currentLutLook.value
        return com.hinnka.mycamera.model.CameraPreset(
            id = id,
            name = name,
            lutId = CameraPreset.normalizeLutId(look.id),
            colorRecipe = look.recipe.withoutIndependentEffects(),
            effects = look.recipe.toEffectParams(),
            aspectRatio = state.value.aspectRatio.name,
            ultraHdrGainMapEnabled = userPreferencesRepository.current.ultraHdrGainMapEnabled,
            frameId = currentFrameId,
            rawDcpId = userPreferencesRepository.current.rawDcpId,
            rawDcpIdsByLens = userPreferences.value.rawDcpIdsByLens,
            rawHncsProfileId = userPreferencesRepository.current.rawHncsProfileId,
            rawHncsRenderIntent = userPreferencesRepository.current.rawHncsRenderIntent.assetValue,
            rawHncsFilmCurveMode = userPreferencesRepository.current.rawHncsFilmCurveMode.persistedValue,
            rawRenderingEngine = userPreferencesRepository.current.rawRenderingEngine.name,
            rawMaxSharpening = userPreferences.value.rawMaxSharpening,
            rawMaxNoiseReduction = userPreferences.value.rawMaxNoiseReduction,
            rawMaxChromaNoiseReduction = userPreferences.value.rawMaxChromaNoiseReduction,
            rawExposureCompensation = userPreferences.value.rawExposureCompensation,
            rawHighlightsAdjustment = userPreferences.value.rawHighlightsAdjustment,
            rawShadowsAdjustment = userPreferences.value.rawShadowsAdjustment,
            rawBlackPointCorrection = userPreferences.value.rawBlackPointCorrection,
            rawWhitePointCorrection = userPreferences.value.rawWhitePointCorrection,
            rawOppoMasterToneMap = userPreferencesRepository.current.rawToneMappingParameters.useOppoMasterToneMap,
            rawLumixPhotoStyle = userPreferencesRepository.current.rawToneMappingParameters.lumixPhotoStyle.assetName,
            rawCanonPictureStyle = userPreferencesRepository.current.rawToneMappingParameters.canonPictureStyle.persistedValue,
            rawCanonExposureCompensationEv = userPreferencesRepository.current.rawToneMappingParameters.canonExposureCompensationEv,
            rawLumixColorMatchingEnabled = userPreferencesRepository.current.rawToneMappingParameters.lumixColorMatchingEnabled,
            rawHncsColorMatchingEnabled = userPreferencesRepository.current.rawToneMappingParameters.hncsColorMatchingEnabled,
            rawCanonUseR5ColorMatrix = userPreferencesRepository.current.rawToneMappingParameters.canonUseR5ColorMatrix,
            rawLeicaUseM9ColorMatrix = userPreferencesRepository.current.rawToneMappingParameters.leicaUseM9ColorMatrix,
            rawAgxBlackRelativeExposure = userPreferencesRepository.current.rawToneMappingParameters.agxBlackRelativeExposure,
            rawAgxWhiteRelativeExposure = userPreferencesRepository.current.rawToneMappingParameters.agxWhiteRelativeExposure,
            rawAgxToe = userPreferencesRepository.current.rawToneMappingParameters.agxToe,
            rawAgxShoulder = userPreferencesRepository.current.rawToneMappingParameters.agxShoulder,
            rawFilmicBlackRelativeExposure = userPreferencesRepository.current.rawToneMappingParameters.filmicBlackRelativeExposure,
            rawFilmicWhiteRelativeExposure = userPreferencesRepository.current.rawToneMappingParameters.filmicWhiteRelativeExposure,
            rawSpectralFilmStock = userPreferencesRepository.current.rawSpectralFilmStock,
            rawSpectralFilmPrint = userPreferencesRepository.current.rawSpectralFilmPrint,
            rawFotufilmDocument = FotufilmDocumentStorage.encode(rawFotufilmDocument.value),
            rawDROMode = userPreferencesRepository.current.droMode,
            rawBaselineLutId = userPreferencesRepository.current.rawBaselineLutId,
            isBuiltIn = isBuiltIn
        )
    }

    fun applyPreset(preset: com.hinnka.mycamera.model.CameraPreset?) {
        val applyGeneration = ++presetApplyGeneration
        presetApplyInProgress.value = true
        viewModelScope.launch {
            try {
                cameraLookMutex.withLock {
                    if (presetApplyGeneration != applyGeneration) {
                        return@withLock
                    }
                    val currentState = state.value
                    val includePhotoSettings = currentState.captureMode == CaptureMode.PHOTO
                    val includeProfessionalSettings = currentState.isProfessionalMode
                    if (preset != null && !preset.isAvailableInMode(includeProfessionalSettings)) return@withLock
                    PLog.d(
                        TAG,
                        "Applying preset id=${preset?.id}, captureMode=${currentState.captureMode}, " +
                            "professional=$includeProfessionalSettings, frameId=${preset?.frameId}"
                    )
                    applyCameraFeatureUpdate(
                        preset.toCameraFeatureUpdate(
                            includePhotoSettings = includePhotoSettings,
                            includeProfessionalSettings = includeProfessionalSettings
                        )
                    )
                }
            } finally {
                if (presetApplyGeneration == applyGeneration) {
                    presetApplyInProgress.value = false
                }
            }
        }
    }

    private fun com.hinnka.mycamera.model.CameraPreset?.toCameraFeatureUpdate(
        includePhotoSettings: Boolean,
        includeProfessionalSettings: Boolean
    ): CameraFeatureUpdate {
        val ratio = if (includePhotoSettings) {
            try {
                AspectRatio.valueOf(this?.aspectRatio ?: AspectRatio.RATIO_4_3.name)
            } catch (e: Exception) {
                PLog.e(TAG, "Failed to apply preset aspectRatio: ${this?.aspectRatio}", e)
                AspectRatio.RATIO_4_3
            }
        } else {
            null
        }
        val sharedUpdate = CameraFeatureUpdate(
            preset = SettingValue(this),
            aspectRatio = ratio?.let(::SettingValue),
            frameId = SettingValue(this?.frameId)
        )
        if (!includeProfessionalSettings) return sharedUpdate

        return sharedUpdate.copy(
            ultraHdrGainMapEnabled = SettingValue(this?.ultraHdrGainMapEnabled ?: false),
            rawDcpId = SettingValue(this?.rawDcpId),
            rawDcpIdsByLens = SettingValue(this?.rawDcpIdsByLens ?: emptyMap()),
            rawHncsProfileId = SettingValue(HncsProfileManager.DEFAULT_PROFILE_ID),
            rawHncsRenderIntent = SettingValue(HncsRenderIntent.Standard),
            rawHncsFilmCurveMode = SettingValue(
                HncsFilmCurveMode.fromPersistedValue(this?.rawHncsFilmCurveMode)
            ),
            rawRenderingEngine = SettingValue(
                RawRenderingEngine.fromPersistedName(this?.rawRenderingEngine)
            ),
            rawMaxSharpening = SettingValue(
                this?.rawMaxSharpening ?: RawSharpeningDefaults.DEFAULT_STRENGTH
            ),
            rawMaxNoiseReduction = SettingValue(
                this?.rawMaxNoiseReduction ?: RawDenoiseDefaults.RAW_MAX_LUMA_STRENGTH
            ),
            rawMaxChromaNoiseReduction = SettingValue(
                this?.rawMaxChromaNoiseReduction
                    ?: RawDenoiseDefaults.RAW_MAX_CHROMA_STRENGTH
            ),
            rawExposureCompensation = SettingValue(this?.rawExposureCompensation ?: 0f),
            rawHighlightsAdjustment = SettingValue(this?.rawHighlightsAdjustment ?: 0f),
            rawShadowsAdjustment = SettingValue(this?.rawShadowsAdjustment ?: 0f),
            rawBlackPointCorrection = SettingValue(this?.rawBlackPointCorrection ?: 0f),
            rawWhitePointCorrection = SettingValue(this?.rawWhitePointCorrection ?: 0f),
            rawOppoMasterToneMap = SettingValue(this?.rawOppoMasterToneMap ?: false),
            rawLumixPhotoStyle = SettingValue(LumixPhotoStyle.fromPersistedValue(this?.rawLumixPhotoStyle)),
            rawCanonPictureStyle = SettingValue(CanonPictureStyle.fromPersistedValue(this?.rawCanonPictureStyle)),
            rawCanonExposureCompensationEv = SettingValue(this?.rawCanonExposureCompensationEv
                ?: RawToneMappingParameters.CANON_EXPOSURE_COMPENSATION_DEFAULT),
            rawLumixColorMatchingEnabled = SettingValue(this?.rawLumixColorMatchingEnabled ?: true),
            rawHncsColorMatchingEnabled = SettingValue(this?.rawHncsColorMatchingEnabled ?: true),
            rawCanonUseR5ColorMatrix = SettingValue(this?.rawCanonUseR5ColorMatrix ?: false),
            rawLeicaUseM9ColorMatrix = SettingValue(this?.rawLeicaUseM9ColorMatrix ?: false),
            rawEngineToneCurve = SettingValue(
                this?.rawEngineToneCurve() ?: RawToneMappingParameters.DEFAULT
            ),
            rawSpectralFilmStock = SettingValue(this?.rawSpectralFilmStock),
            rawSpectralFilmPrint = SettingValue(this?.rawSpectralFilmPrint),
            rawFotufilmDocument = SettingValue(
                FotufilmDocumentStorage.decode(this?.rawFotufilmDocument, "preset ${this?.id}")
            ),
            droMode = SettingValue(
                this?.rawDROMode ?: RawProcessingPreferences.DROMode.OFF.name
            ),
            rawBaselineLutId = SettingValue(this?.rawBaselineLutId)
        )
    }

    private suspend fun applyCameraFeatureUpdate(
        update: CameraFeatureUpdate,
        reconfigureCameraIfNeeded: Boolean = true,
    ) {
        val prefs = userPreferencesRepository.userPreferences.first()
        // This preference read can suspend after the user has requested a mode switch.
        if (update.ultraHighResolution != null) {
            val current = state.value
            if (!current.canSwitchShootingMode() ||
                (update.ultraHighResolution && !current.ultraHighResolutionSupported)
            ) return
        }
        var desiredUseRaw = prefs.useRaw
        var desiredUseJpgMax = prefs.useJpgMax
        var desiredUseRawMax = prefs.useRawMax
        var desiredUseMultipleExposure = prefs.useMultipleExposure
        var desiredRawRenderingEngine = prefs.rawRenderingEngine

        update.useRaw?.let { desiredUseRaw = it.value }
        update.useJpgMax?.let { desiredUseJpgMax = it.value }
        update.useRawMax?.let { desiredUseRawMax = it.value }
        update.useMultipleExposure?.let { desiredUseMultipleExposure = it.value }
        update.rawRenderingEngine?.let { desiredRawRenderingEngine = it.value }

        if (update.useRaw?.value == true) {
            desiredUseMultipleExposure = false
            desiredUseRawMax = true
        } else if (update.useRaw?.value == false) {
            desiredUseRawMax = false
        }
        if (update.useJpgMax?.value == true) {
            desiredUseRaw = false
            desiredUseMultipleExposure = false
            desiredUseRawMax = false
        }
        if (update.useRawMax?.value == true) {
            desiredUseRaw = true
            desiredUseMultipleExposure = false
        }
        if (update.useMultipleExposure?.value == true) {
            desiredUseRaw = false
            desiredUseJpgMax = false
            desiredUseRawMax = false
        }
        // 专业模式与 HDR+ 是同一个拍摄能力，不再保留可独立关闭的状态。
        desiredUseRawMax = desiredUseRaw
        val activeUseJpgMax = desiredUseJpgMax && !desiredUseRaw
        if (activeUseJpgMax && prefs.useLivePhoto) {
            cameraController.setUseLivePhoto(false)
            userPreferencesRepository.update { useLivePhoto = false }
        }
        val desiredMultiFrameOutputScale = resolveMultiFrameOutputScale(
            useJpgMax = activeUseJpgMax,
            useRawMax = desiredUseRawMax,
            rawMaxOutputScale = prefs.rawMaxOutputScale,
            jpgMultiFrameDenoiseOutputScale = prefs.jpgMultiFrameDenoiseOutputScale,
        )
        val currentState = state.value
        val targetCaptureMode = update.captureMode?.value ?: currentState.captureMode
        val captureModeWillChange = targetCaptureMode != currentState.captureMode
        val targetUltraHighResolution = targetCaptureMode == CaptureMode.PHOTO &&
            (update.ultraHighResolution ?: currentState.ultraHighResolutionEnabled)
        val ultraModeWillChange = targetUltraHighResolution != currentState.ultraHighResolutionEnabled
        val persistLutInVideoSlot = currentState.captureMode == CaptureMode.VIDEO && prefs.separateVideoLutEnabled
        val targetAspectRatio = update.aspectRatio?.value
        val needsCameraReopen =
            targetAspectRatio != null && aspectRatioChangeRestartsCamera(targetAspectRatio) ||
                desiredUseRaw != prefs.useRaw ||
                desiredMultiFrameOutputScale != currentState.multiFrameOutputScale || ultraModeWillChange

        val preset = update.preset?.value
        val presetLook = update.preset?.let {
            CameraLookSelection(
                lutId = CameraPreset.normalizeLutId(preset?.lutId) ?: "none",
                presetRecipe = preset?.let { it.effects.applyTo(it.colorRecipe) },
            )
        }
        val presetLoadJob = presetLook?.let(::applyLut)

        val previewSizeBeforeRatio = cameraController.state.value.currentPreviewSize
        update.aspectRatio?.let {
            cameraController.setAspectRatio(it.value)
        }
        // A new viewfinder size rebuilds the preview view; the camera then opens on its new surface,
        // as after a mode switch. Reopening on the old surface first would open it twice, with black between.
        val reopenOnNewSurface = needsCameraReopen && !captureModeWillChange &&
            cameraController.state.value.currentPreviewSize != previewSizeBeforeRatio
        if (reopenOnNewSurface) {
            currentSurfaceTexture = null
            cameraController.closeCamera()
        }

        if (desiredUseMultipleExposure != prefs.useMultipleExposure) {
            if (!desiredUseMultipleExposure) {
                cancelMultipleExposureSession()
            }
            multipleExposureState = multipleExposureState.copy(enabled = desiredUseMultipleExposure)
        }
        if (update.useMultipleExposure != null || desiredUseMultipleExposure != prefs.useMultipleExposure) {
            cameraController.setUseMultipleExposure(desiredUseMultipleExposure)
        }

        if (update.useRaw != null || desiredUseRaw != prefs.useRaw) {
            cameraController.setUseRaw(
                enabled = desiredUseRaw,
                // This transaction already performs the required reopen below. Avoid a
                // duplicate restart, but still let same-value calls repair a stale output.
                reconfigureCaptureOutputIfNeeded =
                    reconfigureCameraIfNeeded &&
                        !needsCameraReopen &&
                        !captureModeWillChange
            )
        }
        if (update.useJpgMax != null || update.useRawMax != null ||
            desiredMultiFrameOutputScale != currentState.multiFrameOutputScale
        ) {
            cameraController.setMultiFrameOutputScale(desiredMultiFrameOutputScale)
        }

        if (captureModeWillChange || ultraModeWillChange) {
            cameraController.setCaptureMode(targetCaptureMode, targetUltraHighResolution)
        }
        if (captureModeWillChange) {
            if (targetCaptureMode == CaptureMode.VIDEO) {
                // Photo mode disables the active Log profile without clearing the saved selection.
                cameraController.setVideoLogProfile(prefs.videoLogProfile)
            }
            resolveLookForMode(prefs, targetCaptureMode)?.let(::applyLut)
            currentSurfaceTexture = null
            cameraController.closeCamera()
        }

        update.frameId?.let {
            currentFrameId = it.value
        }

        if (update.rawDcpId != null || update.rawDcpIdsByLens != null) {
            prewarmRawDcp(
                UserPreferences.resolveRawDcpIdForLens(
                    rawDcpId = update.rawDcpId?.value ?: prefs.rawDcpId,
                    rawDcpIdsByLens = update.rawDcpIdsByLens?.value ?: prefs.rawDcpIdsByLens,
                    lensId = currentState.currentCameraId,
                )
            )
        }

        val rawToneMappingUpdate = if (
            update.rawProfileToneMapMode != null ||
            update.rawOppoMasterToneMap != null || update.rawLumixPhotoStyle != null ||
            update.rawCanonPictureStyle != null || update.rawCanonExposureCompensationEv != null ||
            update.rawLumixColorMatchingEnabled != null || update.rawHncsColorMatchingEnabled != null ||
            update.rawCanonUseR5ColorMatrix != null ||
            update.rawLeicaUseM9ColorMatrix != null || update.rawEngineToneCurve != null
        ) {
            var toneMappingParameters = prefs.rawToneMappingParameters
            update.rawProfileToneMapMode?.let {
                toneMappingParameters = toneMappingParameters.withProfileToneMapMode(it.value)
            }
            update.rawOppoMasterToneMap?.let {
                toneMappingParameters = toneMappingParameters.withOppoMasterToneMap(it.value)
            }
            update.rawLumixPhotoStyle?.let {
                toneMappingParameters = toneMappingParameters.copy(lumixPhotoStyle = it.value)
            }
            update.rawCanonPictureStyle?.let {
                toneMappingParameters = toneMappingParameters.copy(canonPictureStyle = it.value)
            }
            update.rawCanonExposureCompensationEv?.let {
                toneMappingParameters = toneMappingParameters.copy(canonExposureCompensationEv = it.value)
            }
            update.rawLumixColorMatchingEnabled?.let {
                toneMappingParameters = toneMappingParameters.copy(lumixColorMatchingEnabled = it.value)
            }
            update.rawHncsColorMatchingEnabled?.let {
                toneMappingParameters = toneMappingParameters.copy(hncsColorMatchingEnabled = it.value)
            }
            update.rawCanonUseR5ColorMatrix?.let {
                toneMappingParameters = toneMappingParameters.copy(canonUseR5ColorMatrix = it.value)
            }
            update.rawLeicaUseM9ColorMatrix?.let {
                toneMappingParameters = toneMappingParameters.copy(leicaUseM9ColorMatrix = it.value)
            }
            update.rawEngineToneCurve?.let {
                toneMappingParameters = toneMappingParameters.withEngineToneCurveFrom(it.value)
            }
            toneMappingParameters
        } else {
            null
        }

        // Reopen before saving: the camera reads the controller's state, not the saved settings, and
        // waiting for the settings write held every Photo/Pro switch for 0.25 to 0.3 s on lilac.
        if (reconfigureCameraIfNeeded && needsCameraReopen && !captureModeWillChange && !reopenOnNewSurface) {
            reopenCamera()
        }

        userPreferencesRepository.update {
            update.captureMode?.let { captureMode = it.value }
            presetLook?.let { look ->
                photoPresetRecipe = null
                videoPresetRecipe = null
                if (persistLutInVideoSlot) {
                    videoLutId = look.lutId
                    videoPresetRecipe = look.presetRecipe
                } else {
                    lutId = look.lutId
                    photoPresetRecipe = look.presetRecipe
                }
                activePresetId = preset?.id
            }
            update.aspectRatio?.let { aspectRatio = it.value.name }
            if (update.useRaw != null || desiredUseRaw != prefs.useRaw) useRaw = desiredUseRaw
            if (update.useJpgMax != null || desiredUseJpgMax != prefs.useJpgMax) useJpgMax = desiredUseJpgMax
            if (update.useRawMax != null || desiredUseRawMax != prefs.useRawMax) useRawMax = desiredUseRawMax
            update.ultraHdrGainMapEnabled?.let { ultraHdrGainMapEnabled = it.value }
            if (update.useMultipleExposure != null || desiredUseMultipleExposure != prefs.useMultipleExposure) {
                useMultipleExposure = desiredUseMultipleExposure
            }
            update.frameId?.let { frameId = it.value }
            update.rawDcpId?.let { rawDcpId = it.value }
            update.rawDcpIdsByLens?.let { rawDcpIdsByLens = it.value }
            update.rawHncsFilmCurveMode?.let { rawHncsFilmCurveMode = it.value }
            if (update.rawRenderingEngine != null || desiredRawRenderingEngine != prefs.rawRenderingEngine) {
                rawRenderingEngine = desiredRawRenderingEngine
            }
            rawToneMappingUpdate?.let { rawToneMappingParameters = it }
            val bundledCommon = RawTuningConfiguration.bundled.settingsForLens(null)
            update.rawMaxSharpening?.let {
                val normalized = RawSharpeningDefaults.normalize(it.value)
                rawTuningConfiguration = rawTuningConfiguration.edit(null) { scope ->
                    scope.copy(rawMaxSharpening = normalized.takeUnless { it == bundledCommon.rawMaxSharpening })
                }
            }
            update.rawMaxNoiseReduction?.let {
                val normalized = RawDenoiseDefaults.normalize(it.value)
                rawTuningConfiguration = rawTuningConfiguration.edit(null) { scope ->
                    scope.copy(rawMaxNoiseReduction = normalized.takeUnless { it == bundledCommon.rawMaxNoiseReduction })
                }
            }
            update.rawMaxChromaNoiseReduction?.let {
                val normalized = RawDenoiseDefaults.normalize(it.value)
                rawTuningConfiguration = rawTuningConfiguration.edit(null) { scope ->
                    scope.copy(rawMaxChromaNoiseReduction = normalized.takeUnless { it == bundledCommon.rawMaxChromaNoiseReduction })
                }
            }
            update.rawExposureCompensation?.let { rawExposureCompensation = it.value }
            update.rawHighlightsAdjustment?.let { rawHighlightsAdjustment = it.value }
            update.rawShadowsAdjustment?.let { rawShadowsAdjustment = it.value }
            update.rawBlackPointCorrection?.let { rawBlackPointCorrection = it.value }
            update.rawWhitePointCorrection?.let { rawWhitePointCorrection = it.value }
            update.rawSpectralFilmTuning?.let { selection ->
                val previousStock = rawSpectralFilmStock ?: "kodak_portra_400"
                if (selection.id == previousStock || selection.tuning != SpectralFilmTuning.DEFAULT) {
                    rawSpectralFilmTuningsByStock = rawSpectralFilmTuningsByStock + (selection.id to selection.tuning)
                }
            }
            update.rawSpectralFilmStock?.let { rawSpectralFilmStock = it.value }
            update.rawSpectralFilmPrint?.let { rawSpectralFilmPrint = it.value }
            update.rawFotufilmDocument?.let { rawFotufilmDocument = FotufilmDocumentStorage.encode(it.value) }
            update.droMode?.let { droMode = it.value }
            update.rawBaselineLutId?.let {
                rawBaselineLutId = it.value
                rawBaselineLutConfigured = true
            }
        }
        if (presetLook != null) {
            PhotonLookContract.notifyLookChanged(getApplication<Application>())
        }
        presetLoadJob?.join()
    }

    private fun resolveCaptureRawToneMappingParameters(
        userPrefs: UserPreferences?,
        cameraId: String?,
        sensorSizeGroup: PhotonSensorSizeGroup?,
    ): RawToneMappingParameters {
        val prefs = userPrefs ?: return RawToneMappingParameters.DEFAULT
        return prefs.rawToneMappingParameters.withAdaptiveExposureMode(
            prefs.rawAdaptiveExposureModeForLens(cameraId, sensorSizeGroup),
        )
    }

    fun savePreset(preset: com.hinnka.mycamera.model.CameraPreset) {
        viewModelScope.launch {
            val resolvedPreset = presetMutationMutex.withLock {
                val normalizedPreset = preset.normalizedForPersistence()
                val currentList = userPreferencesRepository.userPreferences
                    .first()
                    .customPresets
                    .toMutableList()
                val index = currentList.indexOfFirst { it.id == normalizedPreset.id }
                if (index >= 0) {
                    currentList[index] = normalizedPreset
                } else {
                    currentList.add(normalizedPreset)
                }
                userPreferencesRepository.update {
                    customPresets = currentList
                    builtInPresetRevision(normalizedPreset.id)?.let { revision ->
                        builtInPresetEditRevisions = builtInPresetEditRevisions.orEmpty() + (normalizedPreset.id to revision)
                    }
                }
                normalizedPreset
            }
            applyPreset(resolvedPreset)
        }
    }

    fun unsavedCameraPreset(preset: CameraPreset): CameraPreset? {
        val matchState = activePresetMatchState.value ?: return null
        if (!preset.isAvailableInMode(matchState.isProfessionalMode)) return null
        if (presetApplyInProgress.value || matchState.prefs.activePresetId != preset.id) return null
        val snapshot = matchState.toPresetMatchSnapshot()
        if (snapshot.matches(preset)) return null
        if (snapshot.isProfessionalMode) {
            return createPresetFromCurrentSettings(preset.id, preset.name, preset.isBuiltIn)
                .copy(professionalModeOnly = preset.professionalModeOnly)
        }
        // Only merge fields this shooting mode actually applied from the preset.
        return preset.copy(
            lutId = snapshot.lutId,
            colorRecipe = snapshot.colorRecipe.withoutIndependentEffects(),
            effects = snapshot.effects,
            frameId = snapshot.frameId,
            aspectRatio = if (snapshot.captureMode == CaptureMode.PHOTO) snapshot.aspectRatio else preset.aspectRatio
        )
    }

    fun resetActivePreset() {
        val presetId = userPreferencesRepository.current.activePresetId ?: return
        val preset = allPresets.value.firstOrNull { it.id == presetId } ?: return
        applyPreset(preset)
    }

    fun saveCurrentSettingsToActivePreset() {
        val presetId = userPreferencesRepository.current.activePresetId ?: return
        val preset = allPresets.value.firstOrNull { it.id == presetId } ?: return
        savePreset(createPresetFromCurrentSettings(id = preset.id, name = preset.name, isBuiltIn = preset.isBuiltIn))
    }

    suspend fun exportPresetPackage(
        preset: com.hinnka.mycamera.model.CameraPreset,
        displayName: String,
    ): ByteArray? = withContext(Dispatchers.IO) {
        presetPackageManager.exportPreset(preset, displayName)
    }

    suspend fun importPresetPackage(uri: Uri): Boolean = presetMutationMutex.withLock {
        withContext(NonCancellable) transaction@{
            val imported = withContext(Dispatchers.IO) {
                presetPackageManager.importPreset(uri)
            } ?: return@transaction false

            try {
                val currentPresets = userPreferencesRepository.userPreferences.first().customPresets
                userPreferencesRepository.update { customPresets = currentPresets + imported.preset }
            } catch (e: Exception) {
                withContext(Dispatchers.IO) {
                    presetPackageManager.rollbackImport(imported)
                    runCatching { contentRepository.refreshCustomContent() }
                }
                PLog.e(TAG, "Failed to persist imported preset: $uri", e)
                return@transaction false
            }

            withContext(Dispatchers.IO) {
                runCatching { contentRepository.refreshCustomContent() }
                    .onFailure { PLog.e(TAG, "Failed to refresh imported preset resources", it) }
            }
            true
        }
    }

    fun deletePreset(presetId: String) {
        viewModelScope.launch {
            presetMutationMutex.withLock {
                userPreferencesRepository.update {
                    customPresets = customPresets.filterNot { it.id == presetId }
                    presetOrder = presetOrder.orEmpty() - presetId
                    builtInPresetEditRevisions = builtInPresetEditRevisions?.minus(presetId)?.takeIf { it.isNotEmpty() }
                    if (CameraPreset.BUILT_IN_PRESETS.any { it.id == presetId }) {
                        val deletedIds = deletedBuiltInIds.split(',').filter { it.isNotEmpty() }.toSet()
                        deletedBuiltInIds = (deletedIds + presetId).joinToString(",")
                    }
                }

                cameraLookMutex.withLock {
                    if (userPreferencesRepository.latest().activePresetId == presetId) {
                        userPreferencesRepository.update {
                            activePresetId = null
                            photoPresetRecipe = null
                            videoPresetRecipe = null
                        }
                        resolveLookForMode(userPreferencesRepository.latest(), state.value.captureMode)?.let(::applyLut)
                        PhotonLookContract.notifyLookChanged(getApplication<Application>())
                    }
                }
            }
        }
    }

    fun resetToDefaultPresets() {
        viewModelScope.launch {
            presetMutationMutex.withLock {
                userPreferencesRepository.update {
                    customPresets = resolveCameraPresets().filterNot { it.isBuiltInRecord }
                    deletedBuiltInIds = ""
                    builtInPresetEditRevisions = null
                    presetOrder = emptyList()
                }
            }
        }
    }

    fun savePresetOrder(presetIds: List<String>) {
        viewModelScope.launch {
            presetMutationMutex.withLock {
                userPreferencesRepository.update {
                    val currentIds = resolveCameraPresets().map { it.id }
                    val currentIdSet = currentIds.toSet()
                    val newOrder = (presetIds.filter { it in currentIdSet } + currentIds).distinct()
                    if (newOrder != currentIds) presetOrder = newOrder
                }
            }
        }
    }

    private fun ActivePresetMatchState.toPresetMatchSnapshot(): PresetMatchSnapshot {
        return PresetMatchSnapshot(
            lutId = CameraPreset.normalizeLutId(lutId),
            colorRecipe = recipe,
            effects = effects,
            captureMode = prefs.captureMode,
            aspectRatio = aspectRatio,
            isProfessionalMode = isProfessionalMode,
            ultraHdrGainMapEnabled = prefs.ultraHdrGainMapEnabled,
            frameId = prefs.frameId,
            rawDcpId = prefs.rawDcpId,
            rawDcpIdsByLens = prefs.rawDcpIdsByLens,
            rawHncsProfileId = prefs.rawHncsProfileId,
            rawHncsRenderIntent = prefs.rawHncsRenderIntent,
            rawHncsFilmCurveMode = prefs.rawHncsFilmCurveMode,
            rawRenderingEngine = prefs.rawRenderingEngine,
            rawMaxSharpening = prefs.rawMaxSharpening,
            rawMaxNoiseReduction = prefs.rawMaxNoiseReduction,
            rawMaxChromaNoiseReduction = prefs.rawMaxChromaNoiseReduction,
            rawExposureCompensation = prefs.rawExposureCompensation,
            rawHighlightsAdjustment = prefs.rawHighlightsAdjustment,
            rawShadowsAdjustment = prefs.rawShadowsAdjustment,
            rawBlackPointCorrection = prefs.rawBlackPointCorrection,
            rawWhitePointCorrection = prefs.rawWhitePointCorrection,
            rawOppoMasterToneMap = prefs.rawToneMappingParameters.useOppoMasterToneMap,
            rawLumixPhotoStyle = prefs.rawToneMappingParameters.lumixPhotoStyle,
            rawCanonPictureStyle = prefs.rawToneMappingParameters.canonPictureStyle,
            rawCanonExposureCompensationEv = prefs.rawToneMappingParameters.canonExposureCompensationEv,
            rawLumixColorMatchingEnabled = prefs.rawToneMappingParameters.lumixColorMatchingEnabled,
            rawHncsColorMatchingEnabled = prefs.rawToneMappingParameters.hncsColorMatchingEnabled,
            rawCanonUseR5ColorMatrix = prefs.rawToneMappingParameters.canonUseR5ColorMatrix,
            rawLeicaUseM9ColorMatrix = prefs.rawToneMappingParameters.leicaUseM9ColorMatrix,
            rawEngineToneCurve = prefs.rawToneMappingParameters.engineToneCurve(),
            rawSpectralFilmStock = prefs.rawSpectralFilmStock,
            rawSpectralFilmPrint = prefs.rawSpectralFilmPrint,
            rawFotufilmDocument = FotufilmDocumentStorage.decode(prefs.rawFotufilmDocument, "preferences"),
            rawDROMode = prefs.droMode,
            rawBaselineLutId = prefs.rawBaselineLutId
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    val currentBaselineRecipeParams: StateFlow<ColorRecipeParams> =
        combine(
            userPreferencesRepository.userPreferences,
            state.map { it.isRawCaptureEnabled }.distinctUntilChanged(),
        ) { prefs, rawCaptureEnabled -> prefs to rawCaptureEnabled }.flatMapLatest { (prefs, rawCaptureEnabled) ->
            val target = resolvePreviewBaselineTarget(prefs, rawCaptureEnabled)
            val lutId = prefs.rawBaselineLutId.takeIf { target != null }
            if (target == null || lutId == null) {
                flowOf(ColorRecipeParams.DEFAULT)
            } else {
                contentRepository.lutManager.getColorRecipeParams(lutId, target)
            }
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = ColorRecipeParams.DEFAULT
        )

    var availableLutList: List<LutInfo> by mutableStateOf(emptyList())
        private set

    val selectableLutList: List<LutInfo>
        get() {
            val profile = state.value.videoConfig.logProfile
            return if (state.value.captureMode == CaptureMode.VIDEO && profile.isEnabled) {
                availableLutList.filter {
                    it.id == "none" || profile.matchesLut(it.inputCurve, it.inputColorSpace)
                }
            } else availableLutList
        }

    // 未套引擎和滤镜的 ISP 预览帧，供滤镜与预设缩略图共用。
    var previewThumbnail by mutableStateOf<Bitmap?>(null)

    // 新请求使先前相机/拍摄模式的异步回调失效。
    private var thumbnailGeneration = 0L
    var presetThumbnailInput by mutableStateOf<com.hinnka.mycamera.lut.PresetThumbnailInput?>(null)
        private set

    // 边框相关状态
    var currentFrameId: String? by mutableStateOf(null)
        private set

    var availableFrameList: List<FrameInfo> by mutableStateOf(emptyList())
        private set

    var zoomRatioByMain by mutableFloatStateOf(1f)
    var isZooming by mutableStateOf(false)
    val globalMinZoom: Float
        get() = state.value.availableCameras.filter { it.lensType != LensType.FRONT }.minOfOrNull { it.minZoom * it.displayIntrinsicZoomRatio } ?: 1f
    val globalMaxZoom: Float
        get() = state.value.availableCameras.filter { it.lensType != LensType.FRONT }.maxOfOrNull { it.maxZoom * it.displayIntrinsicZoomRatio } ?: 20f

    // 付费弹窗状态
    var showPaymentDialog by mutableStateOf(false)

    var isExpanded by mutableStateOf(false)

    /** A volume key held for zoom: 1 in, -1 out, 0 none; the camera screen zooms while it is set. */
    var volumeZoomDirection by mutableIntStateOf(0)
        private set
    private var volumeZoomHold: Job? = null

    /** A volume-key tap's target zoom stop; a new object for every tap, so the same stop twice still animates. */
    class VolumeZoomStep(val targetZoom: Float)
    var volumeZoomStep by mutableStateOf<VolumeZoomStep?>(null)
        private set
    private var volumeZoomTapUp = true

    /** Key released: a tap steps one zoom stop, a hold ends the smooth zoom. True when the release is consumed. */
    fun handleVolumeKeyUp(): Boolean {
        val hold = volumeZoomHold
        if (hold != null) {
            hold.cancel()
            volumeZoomHold = null
            handleVolumeZoom(volumeZoomTapUp)
            return true
        }
        if (volumeZoomDirection == 0) return false
        volumeZoomDirection = 0
        return true
    }

    /** The camera screen is the one showing (not the gallery, settings or an editor); hardware keys act only then. */
    @Volatile var cameraScreenShown = true

    private var startupPrewarmJob: Job? = null
    private var startupPrewarmAttempted = false

    val availablePhotoAspectRatios: StateFlow<List<AspectRatio>> = userPreferencesRepository.userPreferences
        .map { AspectRatio.entries + it.customAspectRatios }
        .stateIn(viewModelScope, SharingStarted.Eagerly, AspectRatio.entries)
    val rawFotufilmDocument: StateFlow<FotufilmDocument?> = userPreferencesRepository.userPreferences
        .map { it.rawFotufilmDocument }
        .distinctUntilChanged()
        .map { FotufilmDocumentStorage.decode(it, "preferences") }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val rawSpectralFilmSelection: StateFlow<SpectralFilmSelection?> = userPreferencesRepository.userPreferences
        .map { prefs ->
            prefs.rawSpectralFilmStock?.let { stock ->
                SpectralFilmSelection(
                    id = stock,
                    tuning = prefs.rawSpectralFilmTuningsByStock[stock] ?: SpectralFilmTuning.DEFAULT
                )
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val zoomDisplayMode: StateFlow<ZoomDisplayMode> = userPreferencesRepository.userPreferences
        .map { ZoomDisplayMode.fromPersistedName(it.zoomDisplayMode) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, ZoomDisplayMode.FOCAL_LENGTH)
    val userPreferences: StateFlow<UserPreferences> = userPreferencesRepository.userPreferences
        .stateIn(viewModelScope, SharingStarted.Eagerly, UserPreferences())
    val rawBlackLevelMode: StateFlow<String> = combine(
        state.map { it.currentCameraId }.distinctUntilChanged(),
        userPreferencesRepository.userPreferences
    ) { cameraId, prefs ->
        prefs.rawBlackLevelModes[cameraId] ?: "Default"
    }.stateIn(viewModelScope, SharingStarted.Eagerly, "Default")
    val rawCustomBlackLevel: StateFlow<Float> = combine(
        state.map { it.currentCameraId }.distinctUntilChanged(),
        userPreferencesRepository.userPreferences
    ) { cameraId, prefs ->
        prefs.rawCustomBlackLevels[cameraId] ?: 0f
    }.stateIn(viewModelScope, SharingStarted.Eagerly, 0f)
    val rawWhiteLevelMode: StateFlow<String> = combine(
        state.map { it.currentCameraId }.distinctUntilChanged(),
        userPreferencesRepository.userPreferences
    ) { cameraId, prefs ->
        prefs.rawWhiteLevelModes[cameraId] ?: RawWhiteLevelCorrection.MODE_DEFAULT
    }.stateIn(viewModelScope, SharingStarted.Eagerly, RawWhiteLevelCorrection.MODE_DEFAULT)
    val rawCustomWhiteLevel: StateFlow<Float> = combine(
        state.map { it.currentCameraId }.distinctUntilChanged(),
        userPreferencesRepository.userPreferences
    ) { cameraId, prefs ->
        prefs.rawCustomWhiteLevels[cameraId] ?: 0f
    }.stateIn(viewModelScope, SharingStarted.Eagerly, 0f)
    val rawCfaCorrectionMode: StateFlow<String> = combine(
        state.map { it.currentCameraId }.distinctUntilChanged(),
        userPreferencesRepository.userPreferences
    ) { cameraId, prefs ->
        prefs.rawCfaCorrectionModes[cameraId] ?: RawCfaCorrection.MODE_DEFAULT
    }.stateIn(viewModelScope, SharingStarted.Eagerly, RawCfaCorrection.MODE_DEFAULT)
    var availableDcps: List<DcpInfo> by mutableStateOf(emptyList())
        private set
    var availableRawNoiseProfiles: List<RawNoiseProfileInfo> by mutableStateOf(emptyList())
        private set
    var availableRawTuningProfiles: List<RawTuningProfileInfo> by mutableStateOf(
        listOf(RawTuningProfileManager.BUILT_IN_DEFAULT_PROFILE),
    )
        private set
    val rawTuningProfileModified: StateFlow<Boolean> = combine(
        userPreferencesRepository.flow { it.rawTuningProfileId },
        contentRepository.availableRawTuningProfiles,
    ) { selectedId, profiles ->
        val effectiveId = selectedId.takeIf { id -> profiles.any { it.id == id } }
            ?: RawTuningProfileManager.DEFAULT_PROFILE_ID
        selectedId to effectiveId
    }.distinctUntilChanged().mapLatest { (selectedId, effectiveId) ->
        val baseline = withContext(Dispatchers.IO) {
            contentRepository.rawTuningProfileManager.loadConfiguration(effectiveId)
        }
        selectedId to baseline
    }.combine(userPreferencesRepository.userPreferences) { (selectedId, baseline), prefs ->
        baseline != null && selectedId == prefs.rawTuningProfileId && prefs.isRawTuningModified(baseline)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0), false)
    val jpgMultiFrameDenoiseOutputScale: StateFlow<Float> = userPreferencesRepository.userPreferences
        .map { MultiFrameConfig.normalizeOutputScale(it.jpgMultiFrameDenoiseOutputScale) }
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            MultiFrameConfig.DEFAULT_SUPER_RESOLUTION_SCALE,
        )
    val rawMaxOutputScale: StateFlow<Float> = userPreferencesRepository.userPreferences
        .map {
            MultiFrameConfig.normalizeOutputScale(
                outputScale = it.rawMaxOutputScale,
                fallback = MultiFrameConfig.DEFAULT_SUPER_RESOLUTION_SCALE,
            )
        }
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            MultiFrameConfig.DEFAULT_SUPER_RESOLUTION_SCALE,
        )

    val rawLut: StateFlow<String> = userPreferencesRepository.userPreferences
        .map { prefs ->
            prefs.rawLuts[prefs.logCurve.name] ?: RawProfile.defaultLutFor(prefs.colorSpace, prefs.logCurve)
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, RawProfile.default.rawLut)
    val rawProfile: StateFlow<RawProfile> = userPreferencesRepository.userPreferences
        .map { prefs ->
            RawProfile.fromComponents(
                colorSpace = prefs.colorSpace,
                logCurve = prefs.logCurve,
                rawLut = prefs.rawLuts[prefs.logCurve.name]
            )
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, RawProfile.default)

    val videoAudioInputOptions: StateFlow<List<VideoAudioInputOption>> = videoAudioInputManager.availableInputs

    val widgetTheme = userPreferencesRepository.userPreferences.map { it.widgetTheme }
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.hinnka.mycamera.data.WidgetTheme.FOLLOW_SYSTEM)

    // 动态获取可用的 AI 模型列表 (UI 层按需触发刷新)

    /** 在 ViewModel 生命周期内订阅设置中的一个字段（含当前值），用于把设置同步到副作用组件。 */
    private fun <T> syncPreference(select: (UserPreferences) -> T, apply: (T) -> Unit) {
        viewModelScope.launch { userPreferencesRepository.flow(select).collect { apply(it) } }
    }

    private fun resolveRawPreviewLevelOverrides(prefs: UserPreferences): Map<String, RawPreviewLevelOverrides> {
        val blackModes = prefs.rawBlackLevelModes
        val whiteModes = prefs.rawWhiteLevelModes
        val customBlackLevels = prefs.rawCustomBlackLevels
        val customWhiteLevels = prefs.rawCustomWhiteLevels
        return buildMap {
            for (lensId in blackModes.keys + whiteModes.keys) {
                val black = RawProcessor.resolveBlackLevelOverride(blackModes[lensId], customBlackLevels[lensId])
                val white = RawWhiteLevelCorrection.resolveWhiteLevelOverride(whiteModes[lensId], customWhiteLevels[lensId])
                if (black != null || white != null) put(lensId, RawPreviewLevelOverrides(black, white))
            }
        }
    }

    private val isShutterSoundEnabled: Boolean
        get() = userPreferencesRepository.current.shutterSoundEnabled
    private val isVibrationEnabled: Boolean
        get() = userPreferencesRepository.current.vibrationEnabled

    private var previewGlSurfaceView by mutableStateOf<CameraGLSurfaceView?>(null)
    var glSurfaceView: CameraGLSurfaceView?
        get() = previewGlSurfaceView
        set(value) {
            if (previewGlSurfaceView === value) return
            previewGlSurfaceView = value
            value?.let { view ->
                val prefs = userPreferencesRepository.current
                val camera = state.value
                val sensorSizeGroup = camera.getCurrentCameraInfo()?.sensorSizeGroup
                val meteringTuning = prefs.rawExposureTargetOverrides.applyTo(
                    prefs.rawTuningConfiguration.imagingForLens(camera.currentCameraId, sensorSizeGroup)
                        .profile.exposureMetering,
                )
                view.setPreviewRawChannel(cameraController.previewRawChannel)
                view.setYuvEnginePreview(yuvEnginePreviewPlan)
                view.setAdaptivePreviewMode(
                    prefs.rawAdaptiveExposureModeForLens(camera.currentCameraId, sensorSizeGroup),
                    prefs.mlAeMaxHdrRatio,
                    meteringTuning,
                )
            }
        }

    // Where the camera screen last laid out the picture and the thumbnail's photo, in root px: the viewer and the
    // camera screen's next start use them while the camera screen is not composed.
    var previewBoundsInRoot: Rect? = null
    var thumbnailBoundsInRoot: Rect? = null
    /** The last viewfinder frame, small, kept while the viewer is open; shown dimmed until the camera is live again. */
    var heldPreviewFrame by mutableStateOf<HeldPreviewFrame?>(null)
    private var warmUpJob: Job? = null

    fun holdPreviewFrame() {
        val view = glSurfaceView ?: return
        val bounds = previewBoundsInRoot ?: return
        val started = SystemClock.elapsedRealtime()
        viewModelScope.launch {
            heldPreviewFrame = view.captureLastFrame(maxLongEdge = 360)?.let { HeldPreviewFrame(it, bounds) }
            PLog.i(THUMB_MOTION, "frame held=${heldPreviewFrame != null} in ${SystemClock.elapsedRealtime() - started} ms")
        }
    }

    // The single place the way back from the viewer opens the camera early, as the move starts. If that stutters
    // the move, a delay(PHOTO_MORPH_MS) at the top of this launch moves it after the animation.
    fun warmUpCamera() {
        if (warmUpJob?.isActive == true) return
        PLog.i(THUMB_MOTION, "warm-up called")
        warmUpJob = viewModelScope.launch {
            val started = SystemClock.elapsedRealtime()
            val opened = prepareCamera()
            PLog.i(THUMB_MOTION, "warm-up prepared=$opened in ${SystemClock.elapsedRealtime() - started} ms")
        }
    }

    /** The swipe back went short after the warm-up: close the camera again until the viewer is really left. */
    fun abandonCameraWarmUp() {
        warmUpJob?.cancel()
        warmUpJob = null
        closeCameraWithoutPreview()
        PLog.i(THUMB_MOTION, "warm-up abandoned")
    }
    var isEyeFocusBusy by mutableStateOf(false)
        private set
    var isEyeFocusRuntimeAvailable by mutableStateOf(true)
        private set
    private var lastEyeFocusTriggerPoint: Pair<Float, Float>? = null
    private var lastEyeFocusTriggerElapsedMs = 0L
    // The main face, where the saved photo's blur is centred.
    private var latestPortraitFace: PortraitFace? = null
    private var latestPortraitFaceAtMs = 0L
    private var portraitFaceDown: Pair<Float, Float>? = null
    // The face check the last frame was sent for, and when; a tap check takes the next frame, the others 5 a second.
    @Volatile
    private var faceCheckSubmittedFor: String? = null
    private var lastFaceCheckMs = 0L
    private var faceCheckWaitJob: Job? = null
    // Inference takes 55-130 ms on the XZ1 Compact, so a running track checks only twice a second.
    private fun faceCheckIntervalMs(reason: String) = if (reason == "track") 500L else 200L
    val faceCheckReason get() = cameraController.faceCheckReason

    private fun showPortraitFaces(faces: List<PortraitFace>, main: PortraitFace?) {
        latestPortraitFace = main
        latestPortraitFaceAtMs = SystemClock.elapsedRealtime()
        // Also covers a viewfinder created after the aperture was last set.
        if (faces.isNotEmpty()) glSurfaceView?.setPortraitAperture(state.value.virtualAperture)
        glSurfaceView?.setPortraitFaces(faces)
    }

    /** The Portrait guide is open; it opens from the pill in the picture or a long press on Portrait blur. */
    var showPortraitIntro by mutableStateOf(false)
        private set
    /** The guide opens at its blur step, where the depth model can be downloaded. */
    var portraitGuideAtBlur by mutableStateOf(false)
        private set
    private var virtualApertureBeforePortrait: Pair<Boolean, Float>? = null

    // 保存当前的 SurfaceTexture 以便切换摄像头时重用
    private var currentSurfaceTexture: SurfaceTexture? = null
    private var cameraScreenResumed = false
    private var cameraNeedsResume = false
    private var cameraOpenInFlight = false
    private var cameraReopenJob: Job? = null
    private var cameraErrorRecoveryJob: Job? = null

    // 用于处理音量键连续按下的时间戳，防止抖动和过快响应
    private var lastVolumeKeyEventTime = 0L
    private val VOLUME_KEY_DEBOUNCE_TIME = 200L // 毫秒
    private val VOLUME_ZOOM_HOLD_MS = 150L // shorter is a tap (one zoom stop), longer a smooth zoom

    private var hasAppliedDefaultFocalLength = false
    private var earlyCameraStart: Deferred<Boolean?>? = null
    private var earlyCameraStartUsed = false

    val captureProcessingState = CaptureProcessingQueue.state
    private val _capturedThumbnail = MutableStateFlow<CapturedThumbnail?>(null)
    val capturedThumbnail = _capturedThumbnail.asStateFlow()
    private val pendingCaptureSettings = java.util.concurrent.ConcurrentHashMap<Long, CaptureSettingsSnapshot>()
    // Pro shots whose camera JPEG is to be saved, until it arrives; it may come after the shot is ready.
    private val cameraJpegShots = java.util.concurrent.ConcurrentHashMap<Long, CaptureSettingsSnapshot>()
    private val CAMERA_JPEG_GRACE_MS = 10_000L
    private var multipleExposureMetadata: MediaMetadata? = null
    var multipleExposureState by mutableStateOf(MultipleExposureSessionState())
        private set

    private var burstSettings: CaptureSettingsSnapshot? = null
    private var livePhotoIndicatorJob: Job? = null
    private var countdownJob: Job? = null
    /** Smile shutter: 0 off, else the smile score (40 small, 55 average, 70 big smile) that takes a shot. */
    var smileThreshold by mutableStateOf(0)
        private set
    /** A press armed the smile shutter: it shoots on smiles until the next press. */
    var smileWaiting by mutableStateOf(false)
        private set
    private var burstPhotoId: String? = null
    var burstImageCount by mutableStateOf(0)
        private set

    var showGhostPermissions by mutableStateOf(false)

    var showEnhancedStabilizationUnavailableDialog by mutableStateOf(false)
        private set

    var showVideoHeatStopDialog by mutableStateOf(false)
        private set
    /** The reading that reached its limit and stopped the recording; null when Android's thermal status did. */
    var videoHeatStop by mutableStateOf<CameraHeat.Gauge?>(null)
        private set
    /** Live phone temperature while the stop dialog is open (the camera sensor can't be read with the camera off). */
    var videoHeatPhone by mutableStateOf<CameraHeat.Gauge?>(null)
        private set
    /** The phone temperature when cooling started, so the dialog can show progress toward [CameraHeat.COOLED_C]. */
    var videoHeatCoolFromC by mutableStateOf<Int?>(null)
        private set
    private var videoHeatJob: Job? = null
    private val recordingStorageLow = MutableStateFlow(false)
    /** Counts smile shots, and when the light's flash for the last one ends. */
    private val smileShots = MutableStateFlow(0)
    /** Counts smile shots, for the screen's smile gauge. */
    val smileShotCount: StateFlow<Int> get() = smileShots
    private var smileFlashUntil = 0L
    private val stacksInFlight = MutableStateFlow(0)
    private val appInView = MutableStateFlow(true)
    private val viewingPhotos = MutableStateFlow(false)

    /** The activity is started (seen) or stopped, which includes the screen going off. */
    fun setAppInView(inView: Boolean) {
        appInView.value = inView
    }

    /** The gallery or a photo is the screen shown, for the processing light while viewing photos. */
    fun setViewingPhotos(viewing: Boolean) {
        viewingPhotos.value = viewing
    }

    /** The processing light: Photo stacks merging here or Pro photos rendering in `:queue`. */
    private val processingLights = combine(
        stacksInFlight, RenderQueue.status.map { it.running }.distinctUntilChanged(), viewingPhotos, appInView,
    ) { stacks, rendering, photos, inView ->
        when {
            // Out of sight; while `:queue` renders it shows this light itself.
            !inView -> if (stacks > 0 && !rendering) setOf(NotificationLed.Light.PROCESSING) else emptySet()
            photos && (stacks > 0 || rendering) -> setOf(NotificationLed.Light.PROCESSING_IN_GALLERY)
            else -> emptySet()
        }
    }

    /** The screen's storage reading while recording: nearly full or not. */
    fun setRecordingStorageLow(low: Boolean) {
        recordingStorageLow.value = low
    }

    /** Every camera state the notification LED could show now; the LED picks the most urgent. */
    private fun cameraLights(s: CameraState, storageLow: Boolean): Set<NotificationLed.Light> = buildSet {
        val video = s.videoRecordingState
        if (video.isRecording) {
            if (video.isHot) add(NotificationLed.Light.OVERHEATING)
            if (storageLow) add(NotificationLed.Light.STORAGE_LOW)
            if (s.slowMotion.burstPhase == com.hinnka.mycamera.slowmotion.BurstPhase.CAPTURING) {
                add(NotificationLed.Light.SLOW_MOTION_BURST)
            } else if (s.slowMotion.active) {
                add(NotificationLed.Light.SLOW_MOTION_ARMED)
            }
            add(if (video.isPaused) NotificationLed.Light.RECORDING_PAUSED else NotificationLed.Light.RECORDING)
        }
        if (s.countdownValue > 0) {
            add(if (s.countdownValue > 2) NotificationLed.Light.TIMER else NotificationLed.Light.TIMER_LAST_SECONDS)
        } else if (s.isCapturing && s.photoCaptureProgress?.lastFrameArrived != true &&
            (s.activeMultiFrameCount > 1 || (!s.isShutterSpeedAuto && s.shutterSpeed >= LED_LONG_EXPOSURE_NS))
        ) {
            // From the press until the last frame is in: "hold still until the light goes out".
            add(NotificationLed.Light.HOLD_STILL)
        }
    }
    private var videoHeatClosedSurface: SurfaceTexture? = null

    init {
        viewModelScope.launch {
            userPreferencesRepository.flow { it.saveLocation }.collect { applyLocationTracking(it) }
        }
        viewModelScope.launch {
            val led = NotificationLed(getApplication(), NotificationLed.CAMERA_ID)
            try {
                // The smile meter, 0 to 1; null when the smile shutter is not waiting. The score jumps from frame to
                // frame and each light update is a visible step, so it is smoothed, then moves one step per tick: a ramp.
                val smileMeter = snapshotFlow { smileThreshold.takeIf { smileWaiting && it > 0 } }.flatMapLatest { threshold ->
                    if (threshold == null) flowOf<Float?>(null) else flow<Float?> {
                        var smoothed = 0f
                        var step = 0
                        while (true) {
                            val score = cameraController.smileScore.value?.score
                            // No face this moment: fade slowly instead of dropping to dark.
                            smoothed = if (score == null) smoothed * SMILE_METER_FADE
                            else smoothed + ((score.toFloat() / threshold).coerceIn(0f, 1f) - smoothed) * SMILE_METER_SMOOTHING
                            step += ((smoothed * SMILE_METER_STEPS).roundToInt() - step).coerceIn(-1, 1)
                            emit(step / SMILE_METER_STEPS.toFloat())
                            delay(SMILE_METER_TICK_MS)
                        }
                    }
                }.distinctUntilChanged()
                combine(state, recordingStorageLow, processingLights, combine(smileMeter, smileShots, ::Pair)) {
                        s, storageLow, processing, (meter, _) ->
                    val smile = if (meter != null) setOf(NotificationLed.Light.SMILE_METER) else emptySet()
                    Triple(cameraLights(s, storageLow) + processing + smile, s.countdownValue == 1, meter ?: 0f)
                }
                    .distinctUntilChanged()
                    .collectLatest { (lights, lastTimerSecond, meter) ->
                        // Dim but visible at no smile, full at the shot; squared, as the eye sees small steps at the dark end.
                        val brightness = 0.06f + 0.94f * meter * meter
                        val flashLeftMs = smileFlashUntil - SystemClock.elapsedRealtime()
                        if (flashLeftMs > 0) {
                            led.show(lights + NotificationLed.Light.SMILE_SHOT, brightness)
                            delay(flashLeftMs)
                        }
                        led.show(lights, brightness)
                        // Like the self-timer lamp: dark for the last half second before the shot.
                        if (lastTimerSecond) {
                            delay(500)
                            led.show(lights - NotificationLed.Light.TIMER_LAST_SECONDS, brightness)
                        }
                    }
            } finally {
                led.show(null)
            }
        }
        // Pro shots render in :render; here the RAW renderer only meters and profiles before the DNG, yet keeps
        // its full-size textures (the GPU held 756 MB after 3 Pro bursts), so a bracket merge after Pro got the app
        // killed. Leaving Pro frees them once no shot is left to save; the next Pro shot sets the renderer up again.
        viewModelScope.launch {
            state.map { it.useRaw }.distinctUntilChanged().collectLatest { useRaw ->
                if (useRaw) return@collectLatest
                while (RenderQueue.shotsInCamera > 0) delay(500)
                RawDemosaicProcessor.getInstance().releaseOnGlThread()
            }
        }
        cameraController.onVideoStoppedForHeat = { gauge ->
            viewModelScope.launch(Dispatchers.Main.immediate) {
                videoHeatStop = gauge
                videoHeatCoolFromC = null
                showVideoHeatStopDialog = true
                videoHeatJob?.cancel()
                videoHeatJob = viewModelScope.launch {
                    launch {
                        // Close the camera only once the video file is finished, so the phone can cool down.
                        cameraController.state.first { !it.videoRecordingState.isProcessing }
                        videoHeatClosedSurface = currentSurfaceTexture
                        closeCamera()
                    }
                    while (true) {
                        val phone = withContext(Dispatchers.IO) { CameraHeat.readPhone(getApplication()) }
                        if (videoHeatCoolFromC == null) videoHeatCoolFromC = phone?.nowC
                        videoHeatPhone = phone
                        delay(1000)
                    }
                }
            }
        }
        cameraController.onEnhancedStabilizationUnavailable = { fallback ->
            viewModelScope.launch(Dispatchers.Main.immediate) {
                showEnhancedStabilizationUnavailableDialog = true
                when (fallback) {
                    is EnhancedStabilizationFallback.Video -> {
                        val resolvedConfig = cameraController.state.value.videoConfig
                        userPreferencesRepository.update {
                            videoStabilizationMode = fallback.mode
                            videoResolution = resolvedConfig.resolution
                            videoFps = resolvedConfig.fps
                        }
                    }

                    EnhancedStabilizationFallback.PhotoPreview -> {
                        userPreferencesRepository.update { photoPreviewStabilizationEnabled = false }
                    }
                }
            }
        }
        previewEyeFocusProcessor.onBusyStateChanged = { busy ->
            viewModelScope.launch(Dispatchers.Main.immediate) {
                isEyeFocusBusy = busy
                glSurfaceView?.setEyeFocusBusy(busy)
            }
        }
        previewEyeFocusProcessor.onFrameProcessed = { timing ->
            viewModelScope.launch(Dispatchers.Main.immediate) {
                glSurfaceView?.updateEyeFocusTiming(timing)
            }
        }
        previewEyeFocusProcessor.onEyeTarget = { target ->
            viewModelScope.launch(Dispatchers.Main.immediate) {
                handleEyeFocusTarget(target)
            }
        }
        previewEyeFocusProcessor.onPortraitFace = { face ->
            viewModelScope.launch(Dispatchers.Main.immediate) {
                // A late detection must not light the viewfinder after leaving Portrait.
                val shown = face.takeIf { state.value.isPortraitMode }
                if (cameraController.hasDriverFaces) {
                    // The camera's own face boxes place the faces; this detector only adds the eye line (which way is down).
                    portraitFaceDown = shown?.let { it.downX to it.downY }
                } else {
                    showPortraitFaces(listOfNotNull(shown), shown)
                }
            }
        }
        previewEyeFocusProcessor.onFaces = { boxes, durationMs ->
            // The detector reads the viewfinder as shown (mirrored on the front), so its boxes are already view boxes.
            cameraController.onAppFaces(
                boxes.map { ViewRect(it.left, it.top, it.right, it.bottom) },
                durationMs,
                faceCheckSubmittedFor ?: "",
            )
        }
        viewModelScope.launch {
            // A tap check must not wait out the pause between track checks.
            cameraController.faceCheckReason.collect { reason ->
                if ((reason == "tap" || reason == "half") && faceCheckWaitJob?.isActive == true) {
                    faceCheckWaitJob?.cancel()
                    completeEyeFocusInput()
                }
            }
        }
        cameraController.onPortraitFaces = { faces, main ->
            viewModelScope.launch(Dispatchers.Main.immediate) {
                if (!state.value.isPortraitMode) return@launch
                val (downX, downY) = portraitFaceDown ?: (0f to 1f)
                val portraitFaces = faces.map { PortraitFace(it.centerX, it.centerY, it.width, it.height, downX, downY) }
                showPortraitFaces(portraitFaces, portraitFaces.getOrNull(main))
            }
        }
        previewEyeFocusProcessor.onTargetLost = {
            viewModelScope.launch(Dispatchers.Main.immediate) {
                resetEyeFocusTracking(cancelCameraFocus = true, reason = "target_lost")
            }
        }
        previewEyeFocusProcessor.onInitializationError = { error ->
            viewModelScope.launch(Dispatchers.Main.immediate) {
                isEyeFocusRuntimeAvailable = false
                cameraController.eyeFocusOwnsAf = false
                resetEyeFocusTracking(cancelCameraFocus = true, reason = "initialization_failed")
                userPreferencesRepository.update { eyeFocusEnabled = false }
                PLog.e(TAG, "Human eye autofocus is unavailable", error)
            }
        }
        previewEyeFocusProcessor.onError = { error ->
            PLog.e(TAG, "Human eye autofocus inference failed", error)
        }
        viewModelScope.launch {
            userPreferencesRepository.flow { it.eyeFocusEnabled }.collect { enabled ->
                cameraController.eyeFocusOwnsAf = enabled && isEyeFocusRuntimeAvailable
                if (enabled && isEyeFocusRuntimeAvailable) {
                    previewEyeFocusProcessor.prewarm()
                    cameraController.stopTracking("eye focus on")
                } else if (!enabled) {
                    previewEyeFocusProcessor.resetTracking()
                    resetEyeFocusTracking(cancelCameraFocus = true, reason = "disabled")
                }
            }
        }
        cameraController.initialize()
        viewModelScope.launch {
            cameraController.state.collect { cameraState ->
                if (cameraState.isPreviewActive) {
                    cameraOpenInFlight = false
                }
                if (
                    cameraState.focusPointSource == FocusPointSource.EYE &&
                    (
                        !cameraState.isPreviewActive ||
                            !cameraState.isAutoFocus ||
                            cameraState.isHyperfocalFocusEnabled
                    )
                ) {
                    previewEyeFocusProcessor.resetTracking()
                    resetEyeFocusTracking(cancelCameraFocus = true, reason = "camera_state_changed")
                }
            }
        }
        cameraController.onImageCaptured = { image, captureInfo, _, _, _ ->
            val photoId = burstPhotoId
            val settings = burstSettings
            if (photoId == null || settings == null) {
                image.close()
            } else {
                burstImageCount++
                contentRepository.recordLutCapture(settings.lutId)
                CaptureProcessingQueue.enqueue(listOf(image)) {
                    val context = getApplication<Application>()
                    if (GalleryManager.loadMetadata(context, photoId) == null) {
                        prepareBurst(context, photoId, image, captureInfo, settings)
                    }
                    withContext(Dispatchers.IO) {
                        GalleryManager.saveBurstPhoto(
                            context, photoId, image, settings.preferences.autoSaveAfterCapture,
                            contentRepository.photoProcessor, settings.preferences.photoQuality,
                        )
                    }
                    _imageSavedEvent.emit(photoId)
                }
            }
        }
        cameraController.onPhotoCaptureCompleted = { id, captureInfo ->
            pendingCaptureSettings[id]?.let { settings ->
                viewModelScope.launch {
                    try {
                        val metadata = buildPhotoMetadata(
                            width = captureInfo.imageWidth,
                            height = captureInfo.imageHeight,
                            captureInfo = captureInfo,
                            settings = settings,
                        )
                        if (!settings.multipleExposure && !settings.processingFinished) {
                            GalleryManager.registerProcessingPhoto(
                                getApplication(), settings.photoId, metadata, settings.displayThumbnail
                            )
                        }
                        settings.captureCompleted = true
                        publishCapturedThumbnail(settings)
                        settings.galleryRegistration.complete(Unit)
                        _captureCompletedEvent.emit(metadata)
                    } catch (e: Exception) {
                        settings.galleryRegistration.completeExceptionally(e)
                        PLog.e(TAG, "Failed to register captured photo ${settings.photoId}", e)
                    }
                }.invokeOnCompletion { error ->
                    // A queued capture must also finish if the camera owner is cleared before registration starts.
                    if (error != null) settings.galleryRegistration.completeExceptionally(error)
                }
            }
        }
        cameraController.onPhotoCaptureReady = { photo ->
            val settings = pendingCaptureSettings.remove(photo.id)
            if (settings == null) {
                photo.frames.forEach { it.image.close() }
            } else {
                // 每次完成的拍摄仅计一次，HDR / 多帧合成不按输入帧数累加。
                contentRepository.recordLutCapture(settings.lutId)
                val shotSettings = settings
                shotSettings.state = photo.state
                photo.livePhotoCapture?.let { capture ->
                    val primaryFrame = photo.frames.firstOrNull { frame ->
                        val role = frame.frameMetadata?.multiFrameCaptureRole
                            ?: (frame.captureResult?.request?.operationTag as? MultiFrameCaptureRole)
                        role == null || role == MultiFrameCaptureRole.BASE
                    } ?: photo.frames.first()
                    shotSettings.livePhotoVideo = CompletableDeferred<Pair<File, Long>?>().also { deferred ->
                        livePhotoRecorder.recordVideo(
                            capture,
                            (photo.rawZslAnchorTimestampNs ?: primaryFrame.image.timestamp) / 1_000L,
                        ) { file, timestamp ->
                            deferred.complete(if (file.name == "error") null else file to timestamp)
                        }
                    }
                }
                CaptureProcessingQueue.enqueue(photo.frames.map { it.image }) {
                    try {
                        shotSettings.galleryRegistration.await()
                        processCapturedPhoto(photo, shotSettings)
                    } finally {
                        // The camera JPEG may still arrive after the shot is processed; give it a few seconds.
                        viewModelScope.launch { delay(CAMERA_JPEG_GRACE_MS); cameraJpegShots.remove(photo.id) }
                        GalleryManager.finishProcessingPhoto(
                            getApplication(), shotSettings.photoId, shotSettings.savedPhotoId != null
                        )
                        // A failed photo preparation must not orphan its already-recorded video.
                        withContext(Dispatchers.IO) {
                            shotSettings.livePhotoVideo?.await()?.first?.delete()
                        }
                        shotSettings.processingFinished = true
                        publishCapturedThumbnail(shotSettings)
                    }
                }
            }
        }
        cameraController.onRawCompanionJpeg = { id, jpeg ->
            cameraJpegShots.remove(id)?.let { settings -> viewModelScope.launch { saveCameraJpeg(settings, jpeg) } }
        }
        cameraController.onPhotoCaptureFailed = { id ->
            captureForCaller?.busy = false
            cameraJpegShots.remove(id)
            pendingCaptureSettings.remove(id)?.let { settings ->
                settings.processingFinished = true
                publishCapturedThumbnail(settings)
                viewModelScope.launch {
                    GalleryManager.finishProcessingPhoto(getApplication(), settings.photoId, false)
                }
            }
        }
        cameraController.onVideoSaved = { uri ->
            if (uri != null) {
                viewModelScope.launch {
                    val mediaId = GalleryManager.recordVideoCapture(getApplication(), uri)
                    if (mediaId != null) {
                        _imageSavedEvent.emit(mediaId)
                    }
                }
            }
        }

        cameraController.onPreviewStreamActive = { active ->
            glSurfaceView?.setCameraStreamActive(active)
            // An "Accurate" front session's photos lose the viewfinder's cast; show the viewfinder that way too.
            if (active) glSurfaceView?.setCastFixEnabled(cameraController.frontStillJpegActive)
        }

        cameraController.onUltraHighResolutionFailure = { exhausted ->
            viewModelScope.launch { _ultraHighResolutionFailureEvent.emit(exhausted) }
        }
        cameraController.onRawPreviewFallback = {
            userPreferencesRepository.updateAsync {
                if (rawPreviewStream == RawPreviewStream.RAW) rawPreviewStream = RawPreviewStream.YUV
            }
        }
        cameraController.onCameraError = { code, message, canRetry ->
            // 只记录错误日志，不在这里重试打开相机
            // 相机恢复应该由 CameraScreen 的 ON_RESUME 生命周期事件处理
            // 这样可以避免在相机被其他应用占用时的无限重试循环
            PLog.d(TAG, "onCameraError: code=$code, message=$message, canRetry=$canRetry")
            cameraOpenInFlight = false
            scheduleCameraListRefreshAfterError(code)
            resetExposureCompensationForCameraRestart()
            burstImageCount = 0
        }

        // 关闭快门声音时立即停止正在播放的连拍声
        syncPreference({ it.shutterSoundEnabled }) { enabled -> if (!enabled) shutterSoundPlayer.stopBurst() }
        syncPreference({ it.multipleExposureCount }) { count ->
            multipleExposureState = multipleExposureState.copy(targetCount = count)
        }
        // 设置项 -> 相机控制器
        syncPreference({ it.mirrorFrontCamera }, cameraController::setMirrorFrontCameraEnabled)
        syncPreference({ it.showGrid to it.gridStyle }) { (visible, style) ->
            cameraController.setGridOverlay(visible, style)
        }
        syncPreference({ it.nrLevel }) { level ->
            if (cameraController.state.value.nrLevel != level) cameraController.setNRLevel(level)
        }
        syncPreference({ it.edgeLevel }, cameraController::setEdgeLevel)
        syncPreference({ it.rawMinShutterSpeedNs }) { value ->
            if (cameraController.state.value.rawMinShutterSpeedNs != value) {
                cameraController.setRawMinShutterSpeedNs(value)
            }
        }
        syncPreference({ it.applyUltraHDR }, cameraController::setApplyUltraHDR)
        syncPreference({ it.rawCaptureFormat }, cameraController::setRawCaptureFormat)
        syncPreference({ it.effectiveRawPreviewStream() }, cameraController::setRawPreviewStream)
        syncPreference({ it.rawLensShadingCorrectionEnabled }, cameraController::setRawPreviewLensShadingCorrectionEnabled)
        syncPreference({ it.useP010 }, cameraController::setUseP010)
        syncPreference({ it.zeroShutterLag }, cameraController::setZeroShutterLag)
        syncPreference({ it.useP3ColorSpace }, cameraController::setUseP3ColorSpace)
        syncPreference({ it.videoAudioInputId }, cameraController::setVideoAudioInputId)
        syncPreference({ it.videoTorchEnabled }, cameraController::setVideoTorchEnabled)
        syncPreference({ it.videoLensLockEnabled }, cameraController::setVideoLensLockEnabled)
        syncPreference({ it.videoWhiteBalanceLockEnabled }, cameraController::setVideoWhiteBalanceLockEnabled)

        // 监听快门声音文件和软件处理设置
        viewModelScope.launch {
            var firstPreferencesLogged = false
            val preferenceCollectStart = SystemClock.elapsedRealtime()
            userPreferencesRepository.userPreferences.collect {
                if (!firstPreferencesLogged) {
                    firstPreferencesLogged = true

                    StartupTrace.mark(
                        "CameraViewModel.userPreferences first collect",
                        "costMs=${SystemClock.elapsedRealtime() - preferenceCollectStart}"
                    )
                }
                shutterSoundPlayer.configure(
                    it.shutterSoundFileName,
                    it.burstSoundFileName,
                )
                val currentCameraState = cameraController.state.value
                if (currentCameraState.vendorCaptureSettingsByLens != it.vendorCaptureSettingsByLens) {
                    cameraController.setVendorCaptureSettingsByLens(it.vendorCaptureSettingsByLens)
                }
                if (currentCameraState.customVendorKeySettings != it.customVendorKeySettings) {
                    cameraController.setCustomVendorKeySettings(it.customVendorKeySettings)
                }
                // 同步 RAW 设置到相机控制器
                if (currentCameraState.rawCfaCorrectionModes != it.rawCfaCorrectionModes) {
                    cameraController.setRawCfaCorrectionModes(it.rawCfaCorrectionModes)
                }
                val multipleExposureEnabled = it.useMultipleExposure
                val effectiveUseRaw = it.useRaw && !multipleExposureEnabled
                val effectiveUseJpgMax = it.effectiveUseJpgMax
                val effectiveUseRawMax =
                    it.useRawMax && effectiveUseRaw && !multipleExposureEnabled
                val effectiveMultiFrameOutputScale = resolveMultiFrameOutputScale(
                    useJpgMax = effectiveUseJpgMax,
                    useRawMax = effectiveUseRawMax,
                    rawMaxOutputScale = it.rawMaxOutputScale,
                    jpgMultiFrameDenoiseOutputScale = it.jpgMultiFrameDenoiseOutputScale,
                )
                val effectiveRawRenderingEngine = resolveCaptureRawRenderingEngine(it)
                if (effectiveRawRenderingEngine != it.rawRenderingEngine) {
                    viewModelScope.launch {
                        userPreferencesRepository.update { rawRenderingEngine = effectiveRawRenderingEngine }
                    }
                }
                if (currentCameraState.useMultipleExposure != multipleExposureEnabled) {
                    cameraController.setUseMultipleExposure(multipleExposureEnabled)
                }
                if (currentCameraState.useRaw != effectiveUseRaw) {
                    cameraController.setUseRaw(effectiveUseRaw)
                }
                if (currentCameraState.multiFrameOutputScale != effectiveMultiFrameOutputScale) {
                    cameraController.setMultiFrameOutputScale(effectiveMultiFrameOutputScale)
                }
                if (
                    currentCameraState.jpgMultiFrameDenoiseFrameCount !=
                    it.jpgMultiFrameDenoiseFrameCount
                ) {
                    cameraController.setJpgMultiFrameDenoiseFrameCount(
                        it.jpgMultiFrameDenoiseFrameCount
                    )
                }
                if (currentCameraState.hdrPlusMergeMode != it.hdrPlusMergeMode) {
                    cameraController.setHdrPlusMergeMode(it.hdrPlusMergeMode)
                }
                cameraController.setRawTuningFrameCounts(it.rawTuningConfiguration)
                if (currentCameraState.photoHdrRatio != it.photoHdrRatio) {
                    cameraController.setPhotoHdrRatio(it.photoHdrRatio)
                }
                if (
                    currentCameraState.hdrPlusBracketExposureEnabled !=
                    it.hdrPlusBracketExposureEnabled
                ) {
                    cameraController.setHdrPlusBracketExposureEnabled(
                        it.hdrPlusBracketExposureEnabled
                    )
                }
                if (currentCameraState.hdrPlusLongFrameExposureEv != it.hdrPlusLongFrameExposureEv) {
                    cameraController.setHdrPlusLongFrameExposureEv(it.hdrPlusLongFrameExposureEv)
                }
                if (currentCameraState.hdrPlusShortFrameExposureEv != it.hdrPlusShortFrameExposureEv) {
                    cameraController.setHdrPlusShortFrameExposureEv(it.hdrPlusShortFrameExposureEv)
                }
                if (multipleExposureEnabled && (it.useRaw || it.useJpgMax || it.useRawMax)) {
                    viewModelScope.launch {
                        userPreferencesRepository.update {
                            useRaw = false
                            useJpgMax = false
                            useRawMax = false
                        }
                    }
                }
                if (it.useLivePhoto && effectiveUseJpgMax) {
                    viewModelScope.launch {
                        userPreferencesRepository.update { useLivePhoto = false }
                    }
                }
                if (cameraController.state.value.meteringMode != it.meteringMode) {
                    cameraController.setMeteringMode(it.meteringMode)
                }
                cameraController.setVideoPipelineSettings(it.videoPipelineSettings)
                cameraController.setCaptureMode(it.captureMode)
                cameraController.setVideoResolution(it.videoResolution)
                cameraController.setVideoFps(it.videoFps)
                cameraController.setVideoAspectRatio(it.videoAspectRatio)
                cameraController.setVideoLogProfile(it.videoLogProfile)
                cameraController.setVideoLogLutMode(it.videoLogLutMode)
                cameraController.setVideoBitrate(it.videoBitrate)
                cameraController.setVideoRecordingPath(it.videoRecordingPath, it.videoRecordingTreeUri)
                cameraController.setVideoEnhancedStabilizationStrength(
                    it.videoEnhancedStabilizationStrength
                )
                cameraController.setVideoEnhancedStabilizationLookahead(
                    it.videoEnhancedStabilizationLookahead
                )
                cameraController.setExternalLensStabilizationConfig(
                    it.externalLensStabilizationConfig
                )
                cameraController.setPhotoPreviewStabilizationEnabled(
                    it.photoPreviewStabilizationEnabled
                )
                cameraController.setPhotoResolutionCapMp(it.photoResolutionCapMp)
                cameraController.setFrontPhotoResolutionCapMp(it.frontPhotoResolutionCapMp)
                cameraController.setFrontAccurateColour(it.frontAccurateColour)
                cameraController.setNightFast(it.nightFast)
                cameraController.setNightFrameCount(it.nightFrameCount)
                cameraController.setNightHoldMs(it.nightHoldMs)
                cameraController.keepRawCompanionJpeg = it.saveCameraJpeg
                cameraController.setVideoCodec(it.videoCodec)
                multipleExposureState = multipleExposureState.copy(enabled = it.useMultipleExposure)
                // 同步 Live Photo 设置到相机控制器
                cameraController.setUseLivePhoto(shouldEnableLivePhoto(it))
            }
        }

        // 设置快门音效和震动回调
        cameraController.onPlayShutterSound = {
            if (isShutterSoundEnabled) {
                shutterSoundPlayer.play()
            }
            if (isVibrationEnabled) {
                vibrationHelper.vibrate()
            }
        }

        // 订阅 ContentRepository 的 StateFlow，结合用户自定义排序
        viewModelScope.launch {
            contentRepository.availableLuts.combine(
                userPreferencesRepository.userPreferences.map { it.filterOrder }
            ) { luts, order ->
                sortLutsByUserOrder(luts, order)
            }.collect { sortedLuts ->
                availableLutList = sortedLuts
            }
        }

        viewModelScope.launch {
            contentRepository.availableDcps.collect { dcps ->
                availableDcps = dcps.sortedBy { it.getName() }
            }
        }

        viewModelScope.launch {
            contentRepository.availableRawNoiseProfiles.collect { profiles ->
                availableRawNoiseProfiles = profiles
            }
        }

        viewModelScope.launch {
            contentRepository.availableRawTuningProfiles.collect { profiles ->
                availableRawTuningProfiles = profiles
            }
        }

        viewModelScope.launch {
            contentRepository.availableFrames.combine(
                userPreferencesRepository.userPreferences.map { it.frameOrder }
            ) { frames, order ->
                if (order.isEmpty()) {
                    frames
                } else {
                    val orderMap = order.withIndex().associate { it.value to it.index }
                    frames.sortedBy { orderMap[it.id] ?: Int.MAX_VALUE }
                }
            }.collect { sortedFrames ->
                availableFrameList = sortedFrames
            }
        }

        viewModelScope.launch {
            combine(
                userPreferencesRepository.userPreferences,
                state.map { it.isRawCaptureEnabled }.distinctUntilChanged(),
            ) { prefs, rawCaptureEnabled -> prefs to rawCaptureEnabled }.collectLatest { (prefs, rawCaptureEnabled) ->
                currentBaselineLutConfig = withContext(Dispatchers.IO) {
                    resolvePreviewBaselineLut(prefs, rawCaptureEnabled)
                }
            }
        }

        viewModelScope.launch {
            combine(
                userPreferencesRepository.userPreferences,
                state.map { camera ->
                    camera.currentCameraId to camera.getCurrentCameraInfo()?.sensorSizeGroup
                }.distinctUntilChanged(),
            ) { prefs, (cameraId, sensorGroup) ->
                val meteringTuning = prefs.rawExposureTargetOverrides.applyTo(
                    prefs.rawTuningConfiguration.imagingForLens(cameraId, sensorGroup).profile.exposureMetering,
                )
                Triple(prefs.rawAdaptiveExposureModeForLens(cameraId, sensorGroup), prefs.mlAeMaxHdrRatio, meteringTuning)
            }
                .distinctUntilChanged()
                .collect { (mode, maxHdrRatio, meteringTuning) ->
                    cameraController.setRawAdaptiveMeteringEnabled(mode.generatesProfileGainTableMap)
                    glSurfaceView?.setAdaptivePreviewMode(mode, maxHdrRatio, meteringTuning)
                }
        }

        viewModelScope.launch {
            combine(
                userPreferencesRepository.userPreferences,
                contentRepository.availableDcps,
                state.map { camera ->
                    val isLinearRawCapture = camera.isRawMaxEnabled &&
                        camera.hdrPlusMergeMode.outputMode == MgcSpatialOutputMode.RGB
                    Triple(
                        camera.currentCameraId to camera.getCurrentCameraInfo()?.sensorSizeGroup,
                        isLinearRawCapture,
                        camera.isRawCaptureEnabled,
                    )
                }.distinctUntilChanged(),
            ) { prefs, dcps, (lens, isLinearRawCapture, rawCaptureEnabled) ->
                val (lensId, sensorSizeGroup) = lens
                val settings = if (resolvePreviewBaselineTarget(prefs, rawCaptureEnabled) == null) null else {
                    val film = resolveRawSpectralFilmSettings(prefs)
                    val engine = resolveCaptureRawRenderingEngine(prefs)
                    val dcpId = prefs.rawDcpIdForLens(lensId)
                    RawEnginePreviewSettings(
                        engine = engine,
                        dcp = dcps.firstOrNull { it.id == dcpId }
                            ?.takeIf { engine == RawRenderingEngine.AdobeCurve },
                        exposureEv = prefs.rawExposureCompensation,
                        tone = resolveCaptureRawToneMappingParameters(prefs, lensId, sensorSizeGroup),
                        hncsFilmCurve = prefs.rawHncsFilmCurveMode,
                        filmStock = requireNotNull(film.stock), filmPrint = requireNotNull(film.print), filmTuning = film.tuning,
                        fotufilmDocument = resolveRawFotufilmDocument(prefs)
                            ?.takeIf { engine == RawRenderingEngine.Fotufilm },
                        adjustments = RawEnginePreviewAdjustments(
                            highlights = prefs.rawHighlightsAdjustment,
                            shadows = prefs.rawShadowsAdjustment,
                            blacks = prefs.rawBlackPointCorrection,
                            whites = prefs.rawWhitePointCorrection,
                        ),
                        isLinearRawCapture = isLinearRawCapture,
                    )
                }
                lensId to settings
            }.onEach { (_, settings) -> _currentEnginePreviewSettings.value = settings }
                .map { (lensId, settings) ->
                    lensId to settings?.copy(adjustments = RawEnginePreviewAdjustments.NEUTRAL, isLinearRawCapture = false)
                }
                .distinctUntilChanged()
                .collectLatest { (lensId, selection) ->
                    updateYuvEnginePreviewPlan(null)
                    if (selection == null) return@collectLatest
                    cameraController.yuvEnginePreviewSession.collectLatest { session ->
                        updateYuvEnginePreviewPlan(null)
                        if (session?.lensId == lensId) resolveYuvEnginePreviewPlan(selection, session)
                    }
                }
        }

        // 加载用户偏好设置
        viewModelScope.launch {
            val prefs = userPreferencesRepository.userPreferences.firstOrNull()
            if (prefs != null) {
                cameraController.setRawCaptureFormat(prefs.rawCaptureFormat)
                cameraController.setRawPreviewStream(prefs.effectiveRawPreviewStream())
                cameraController.setRawPreviewLensShadingCorrectionEnabled(prefs.rawLensShadingCorrectionEnabled)
                cameraController.setCaptureSettingsRetention(
                    prefs.retainCaptureSettings,
                    prefs.customCaptureSettings,
                )
                // 应用保存的画面比例
                try {
                    val savedAspectRatio = AspectRatio.valueOf(prefs.aspectRatio)
                    cameraController.setAspectRatio(savedAspectRatio)
                } catch (e: IllegalArgumentException) {
                    // 如果保存的值无效，使用默认值
                }
                cameraController.setVideoPipelineSettings(prefs.videoPipelineSettings)
                cameraController.setCaptureMode(prefs.captureMode)
                cameraController.setVideoResolution(prefs.videoResolution)
                cameraController.setVideoFps(prefs.videoFps)
                cameraController.setVideoAspectRatio(prefs.videoAspectRatio)
                cameraController.setVideoLogProfile(prefs.videoLogProfile)
                cameraController.setVideoLogLutMode(prefs.videoLogLutMode)
                cameraController.setVideoBitrate(prefs.videoBitrate)
                cameraController.setVideoAudioInputId(userPreferencesRepository.latest().videoAudioInputId)
                cameraController.setVideoRecordingPath(prefs.videoRecordingPath, prefs.videoRecordingTreeUri)
                cameraController.setVideoEnhancedStabilizationStrength(
                    prefs.videoEnhancedStabilizationStrength
                )
                cameraController.setVideoEnhancedStabilizationLookahead(
                    prefs.videoEnhancedStabilizationLookahead
                )
                cameraController.setExternalLensStabilizationConfig(
                    prefs.externalLensStabilizationConfig
                )
                cameraController.setVideoTorchEnabled(userPreferencesRepository.latest().videoTorchEnabled)
                cameraController.setVideoLensLockEnabled(userPreferencesRepository.latest().videoLensLockEnabled)
                cameraController.setVideoWhiteBalanceLockEnabled(
                    userPreferencesRepository.latest().videoWhiteBalanceLockEnabled
                )
                cameraController.setVideoCodec(prefs.videoCodec)
                cameraController.setMeteringMode(prefs.meteringMode)

                // 根据启动时的拍摄模式应用照片 LUT 或独立的视频 LUT。
                resolveLookForMode(prefs, prefs.captureMode)?.let(::applyLut)

                // 应用保存的边框配置
                if (prefs.frameId != null) {
                    currentFrameId = prefs.frameId
                }

                cameraController.setUseMultipleExposure(prefs.useMultipleExposure)
                cameraController.setRawCfaCorrectionModes(prefs.rawCfaCorrectionModes)
                cameraController.setRawPreviewLevelOverrides(resolveRawPreviewLevelOverrides(prefs))
                cameraController.setMultiFrameOutputScale(
                    resolveMultiFrameOutputScale(
                        useJpgMax = prefs.effectiveUseJpgMax,
                        useRawMax = prefs.useRawMax && prefs.useRaw &&
                            !prefs.useMultipleExposure,
                        rawMaxOutputScale = prefs.rawMaxOutputScale,
                        jpgMultiFrameDenoiseOutputScale = prefs.jpgMultiFrameDenoiseOutputScale,
                    )
                )
                cameraController.setJpgMultiFrameDenoiseFrameCount(
                    prefs.jpgMultiFrameDenoiseFrameCount
                )
                cameraController.setHdrPlusMergeMode(prefs.hdrPlusMergeMode)
                cameraController.setRawTuningFrameCounts(prefs.rawTuningConfiguration)
                cameraController.setPhotoHdrRatio(prefs.photoHdrRatio)
                cameraController.setHdrPlusBracketExposureEnabled(
                    prefs.hdrPlusBracketExposureEnabled
                )
                cameraController.setHdrPlusLongFrameExposureEv(prefs.hdrPlusLongFrameExposureEv)
                cameraController.setHdrPlusShortFrameExposureEv(prefs.hdrPlusShortFrameExposureEv)
                cameraController.setUseLivePhoto(shouldEnableLivePhoto(prefs))
                // 应用保存的虚拟光圈
                applyDefaultVirtualAperture(userPreferencesRepository.latest().defaultVirtualAperture)
            } else {
                // 如果没有任何偏好设置，使用配置文件中的默认 LUT（第一个）
                val defaultLut = availableLutList.firstOrNull { it.isDefault }
                defaultLut?.let { applyLut(CameraLookSelection(it.id)) }
            }

            syncPreference(::resolveRawPreviewLevelOverrides, cameraController::setRawPreviewLevelOverrides)
            _isInitialized.value = true
            StartupTrace.mark("CameraViewModel.isInitialized set to true")
        }

        // 监听相机状态，用于同步预览渲染参数
        viewModelScope.launch {
            state.collect { currentState ->
                if (currentState.captureMode == CaptureMode.VIDEO) {
                    validateAndCancelNonMatchingVideoLut(currentState.videoConfig.logProfile)
                }
                glSurfaceView?.let { view ->
                    view.setVideoLogProfile(currentState.videoConfig.logProfile)
                    view.setAutoFocus(currentState.isAutoFocus)
                }
            }
        }

        StartupTrace.mark("CameraViewModel.init end")
    }

    fun dismissEnhancedStabilizationUnavailableDialog() {
        showEnhancedStabilizationUnavailableDialog = false
    }

    fun dismissVideoHeatStopDialog() {
        showVideoHeatStopDialog = false
        videoHeatJob?.cancel()
        videoHeatJob = null
        videoHeatPhone = null
        val surface = videoHeatClosedSurface
        videoHeatClosedSurface = null
        if (surface != null && !state.value.isPreviewActive) openCamera(surface)
    }

    fun getAvailableRawLutList(context: Context, logCurve: TransferCurve): List<String> {
        try {
            val files = logCurve.rawFolder?.let { context.assets.list(it) }
            return files?.filter { it.endsWith(".plut") }?.toList() ?: emptyList()
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to list raw luts", e)
        }
        return emptyList()
    }

    fun setRawDcpId(dcpId: String?) {
        viewModelScope.launch {
            applyCameraFeatureUpdate(
                CameraFeatureUpdate(
                    rawDcpId = SettingValue(dcpId),
                    rawProfileToneMapMode = dcpId?.let {
                        SettingValue(RawProfileToneMapMode.Profile)
                    },
                )
            )
        }
    }

    fun setRawDcpIdsByLens(rawDcpIdsByLens: Map<String, String?>) {
        viewModelScope.launch {
            applyCameraFeatureUpdate(
                CameraFeatureUpdate(
                    rawDcpIdsByLens = SettingValue(rawDcpIdsByLens),
                    rawProfileToneMapMode = if (rawDcpIdsByLens.values.any { it != null }) {
                        SettingValue(RawProfileToneMapMode.Profile)
                    } else {
                        null
                    },
                )
            )
        }
    }

    fun setRawHncsFilmCurveMode(mode: HncsFilmCurveMode) {
        viewModelScope.launch {
            applyCameraFeatureUpdate(
                CameraFeatureUpdate(rawHncsFilmCurveMode = SettingValue(mode))
            )
        }
    }

    fun setRawBaselineLutId(lutId: String?) {
        viewModelScope.launch {
            applyCameraFeatureUpdate(
                CameraFeatureUpdate(rawBaselineLutId = SettingValue(lutId))
            )
        }
    }
    fun setRawColorEngine(engine: RawRenderingEngine) {
        viewModelScope.launch {
            val prefs = userPreferencesRepository.userPreferences.first()
            applyCameraFeatureUpdate(
                CameraFeatureUpdate(
                    rawRenderingEngine = SettingValue(engine),
                    rawSpectralFilmStock = if (engine == RawRenderingEngine.Spektrafilm && prefs.rawSpectralFilmStock == null) {
                        SettingValue("kodak_portra_400")
                    } else {
                        null
                    },
                    rawSpectralFilmPrint = if (engine == RawRenderingEngine.Spektrafilm && prefs.rawSpectralFilmPrint == null) {
                        SettingValue("kodak_portra_endura")
                    } else {
                        null
                    },
                    rawFotufilmDocument = if (
                        engine == RawRenderingEngine.Fotufilm &&
                        FotufilmDocumentStorage.decode(prefs.rawFotufilmDocument, "preferences") == null
                    ) {
                        SettingValue(FotufilmDocumentStorage.defaultDocument())
                    } else {
                        null
                    }
                )
            )
        }
    }
    fun setRawSpectralFilmStock(stock: String?) {
        viewModelScope.launch {
            applyCameraFeatureUpdate(
                CameraFeatureUpdate(rawSpectralFilmStock = SettingValue(stock))
            )
        }
    }
    fun setRawSpectralFilmPrint(print: String?) {
        viewModelScope.launch {
            applyCameraFeatureUpdate(
                CameraFeatureUpdate(rawSpectralFilmPrint = SettingValue(print))
            )
        }
    }
    fun setRawFotufilmDocument(document: FotufilmDocument?) {
        viewModelScope.launch {
            applyCameraFeatureUpdate(
                CameraFeatureUpdate(rawFotufilmDocument = SettingValue(document))
            )
        }
    }
    fun setRawSpectralFilmSelection(selection: SpectralFilmSelection?) {
        viewModelScope.launch {
            applyCameraFeatureUpdate(
                CameraFeatureUpdate(
                    rawSpectralFilmStock = SettingValue(selection?.id),
                    rawSpectralFilmTuning = selection?.normalized(),
                )
            )
        }
    }

    fun setRawDngMetadataCorrections(
        cameraId: String,
        corrections: IszRawDngMetadataCorrections
    ) {
        viewModelScope.launch {
            userPreferencesRepository.update { putRawDngMetadataCorrections(cameraId, corrections) }
        }
    }
    fun setRawBlackLevelMode(mode: String) {
        val cameraId = state.value.currentCameraId
        viewModelScope.launch {
            userPreferencesRepository.update { rawBlackLevelModes = rawBlackLevelModes + (cameraId to mode) }
        }
    }
    fun setRawCustomBlackLevel(value: Float) {
        val cameraId = state.value.currentCameraId
        viewModelScope.launch {
            userPreferencesRepository.update { rawCustomBlackLevels = rawCustomBlackLevels + (cameraId to value) }
        }
    }
    fun setRawWhiteLevelMode(mode: String) {
        val cameraId = state.value.currentCameraId
        viewModelScope.launch {
            userPreferencesRepository.update { rawWhiteLevelModes = rawWhiteLevelModes + (cameraId to mode) }
        }
    }
    fun setRawCustomWhiteLevel(value: Float) {
        val cameraId = state.value.currentCameraId
        viewModelScope.launch {
            userPreferencesRepository.update { rawCustomWhiteLevels = rawCustomWhiteLevels + (cameraId to value) }
        }
    }
    fun setRawCfaCorrectionMode(mode: String) {
        val cameraId = state.value.currentCameraId
        viewModelScope.launch {
            userPreferencesRepository.update { rawCfaCorrectionModes = rawCfaCorrectionModes + (cameraId to mode) }
        }
    }
    fun importRawDcp(uri: Uri, onComplete: (Boolean) -> Unit) {
        viewModelScope.launch {
            val success = contentRepository.getCustomImportManager().importDcp(uri) != null
            if (success) {
                contentRepository.refreshCustomContent()
            }
            onComplete(success)
        }
    }

    fun importRawDcps(uris: List<Uri>, onComplete: (importedDcps: List<DcpInfo>, failedCount: Int) -> Unit) {
        viewModelScope.launch {
            val importedIds = withContext(Dispatchers.IO) {
                uris.mapNotNull { uri ->
                    contentRepository.getCustomImportManager().importDcp(uri)
                }
            }
            val importedDcps = if (importedIds.isNotEmpty()) {
                contentRepository.refreshCustomContent()
                val dcpById = contentRepository.getAvailableDcps().associateBy { it.id }
                importedIds.mapNotNull { dcpById[it] }
            } else {
                emptyList()
            }
            onComplete(importedDcps, uris.size - importedDcps.size)
        }
    }

    fun deleteRawDcp(dcpId: String, onComplete: (Boolean) -> Unit) {
        viewModelScope.launch {
            val success = withContext(Dispatchers.IO) {
                contentRepository.getCustomImportManager().deleteCustomDcp(dcpId)
            }
            if (success) {
                userPreferencesRepository.update {
                    if (rawDcpId == dcpId) rawDcpId = null
                    rawDcpIdsByLens = rawDcpIdsByLens.filterValues { it != dcpId }
                }
                contentRepository.refreshCustomContent()
            }
            onComplete(success)
        }
    }

    fun importRawNoiseProfiles(
        uris: List<Uri>,
        onComplete: (importedProfiles: List<RawNoiseProfileInfo>, failedCount: Int) -> Unit,
    ) {
        viewModelScope.launch {
            val importedIds = withContext(Dispatchers.IO) {
                uris.mapNotNull { uri ->
                    contentRepository.getCustomImportManager().importRawNoiseProfile(uri)
                }
            }
            val importedProfiles = if (importedIds.isNotEmpty()) {
                contentRepository.refreshCustomContent()
                val profilesById = contentRepository.getAvailableRawNoiseProfiles().associateBy { it.id }
                importedIds.mapNotNull(profilesById::get)
            } else {
                emptyList()
            }
            onComplete(importedProfiles, uris.size - importedProfiles.size)
        }
    }

    fun deleteRawNoiseProfile(profileId: String, onComplete: (Boolean) -> Unit) {
        viewModelScope.launch {
            val success = withContext(Dispatchers.IO) {
                contentRepository.getCustomImportManager().deleteCustomRawNoiseProfile(profileId)
            }
            if (success) {
                userPreferencesRepository.update {
                    if (rawNoiseProfileId == profileId) rawNoiseProfileId = RawNoiseProfileManager.DEFAULT_PROFILE_ID
                    rawNoiseProfileIdsByLens = rawNoiseProfileIdsByLens.filterValues { it != profileId }
                }
                contentRepository.refreshCustomContent()
            }
            onComplete(success)
        }
    }

    fun selectRawTuningProfile(profileId: String, onComplete: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            val success = try {
                val configuration = withContext(Dispatchers.IO) {
                    if (profileId == RawTuningProfileManager.DEFAULT_PROFILE_ID) {
                        RawTuningConfiguration.reloadBundled(getApplication<Application>().applicationContext)
                    }
                    contentRepository.rawTuningProfileManager.loadConfiguration(profileId)
                }
                if (configuration != null) {
                    userPreferencesRepository.update { applyRawTuningProfile(profileId, configuration) }
                }
                configuration != null
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                PLog.w(TAG, "Failed to apply RAW tuning profile $profileId", error)
                false
            }
            onComplete(success)
        }
    }

    fun importRawTuningProfiles(
        uris: List<Uri>,
        onComplete: (importedProfiles: List<RawTuningProfileInfo>, failedCount: Int, hasMissingNoiseProfiles: Boolean) -> Unit,
    ) {
        viewModelScope.launch {
            val results = withContext(Dispatchers.IO) {
                val availableNoiseIds = contentRepository.rawNoiseProfileManager
                    .getAvailableProfiles()
                    .mapTo(mutableSetOf()) { it.id }
                uris.mapNotNull { uri ->
                    runCatching {
                        contentRepository.rawTuningProfileManager.importProfile(uri, availableNoiseIds)
                    }.onFailure { error ->
                        PLog.w(TAG, "RAW tuning import failed for $uri", error)
                    }.getOrNull()
                }
            }
            if (results.isNotEmpty()) {
                val latest = results.last()
                userPreferencesRepository.update {
                    applyRawTuningProfile(latest.profile.id, latest.configuration)
                }
                contentRepository.refreshRawTuningProfiles()
            }
            onComplete(
                results.map { it.profile },
                uris.size - results.size,
                results.any { it.hasMissingNoiseProfiles },
            )
        }
    }

    fun renameRawTuningProfile(profileId: String, newName: String, onComplete: (Boolean) -> Unit) {
        viewModelScope.launch {
            val success = withContext(Dispatchers.IO) {
                contentRepository.rawTuningProfileManager.renameProfile(profileId, newName)
            }
            if (success) {
                contentRepository.refreshRawTuningProfiles()
            }
            onComplete(success)
        }
    }

    fun deleteRawTuningProfile(profileId: String, onComplete: (Boolean) -> Unit) {
        viewModelScope.launch {
            val success = withContext(Dispatchers.IO) {
                contentRepository.rawTuningProfileManager.deleteProfile(profileId)
            }
            if (success) {
                userPreferencesRepository.update {
                    if (rawTuningProfileId == profileId) {
                        RawTuningConfiguration.reloadBundled(getApplication<Application>().applicationContext)
                        resetRawTuning()
                    }
                }
                contentRepository.refreshRawTuningProfiles()
            }
            onComplete(success)
        }
    }

    fun exportRawTuningProfile(profileId: String, outputUri: Uri, onComplete: (Boolean) -> Unit) {
        viewModelScope.launch {
            val success = withContext(Dispatchers.IO) {
                runCatching {
                    val prefs = userPreferencesRepository.latest()
                    val document = checkNotNull(
                        contentRepository.rawTuningProfileManager.buildExportJson(
                            profileId = profileId,
                            activeProfileId = prefs.rawTuningProfileId,
                            activeConfiguration = prefs.rawTuningConfiguration,
                        )
                    ) { "RAW tuning profile unavailable for export: $profileId" }
                    checkNotNull(
                        getApplication<Application>().contentResolver.openOutputStream(outputUri, "wt")
                    ).bufferedWriter(Charsets.UTF_8).use { writer ->
                        writer.write(document)
                    }
                    true
                }.onFailure { error ->
                    PLog.w(TAG, "RAW tuning export failed for $profileId", error)
                }.getOrDefault(false)
            }
            onComplete(success)
        }
    }

    /**
     * 打开相机（Camera2 接口）
     */
    fun openCamera(surfaceTexture: SurfaceTexture) {
        PLog.d(TAG, "openCamera")
        if (!cameraScreenResumed) {
            currentSurfaceTexture = surfaceTexture
            PLog.d(TAG, "Deferring camera open while camera screen is paused")
            return
        }
        if (currentSurfaceTexture === surfaceTexture && (state.value.isPreviewActive || cameraOpenInFlight)) {
            PLog.d(
                TAG,
                "openCamera skipped: same SurfaceTexture active=${state.value.isPreviewActive}, inFlight=$cameraOpenInFlight"
            )
            return
        }
        currentSurfaceTexture = surfaceTexture
        requestCameraOpen(surfaceTexture)
    }

    private fun requestCameraOpen(
        surfaceTexture: SurfaceTexture,
        preserveVideoRecording: Boolean = false,
    ) {
        if (!cameraScreenResumed) return
        cameraReopenJob?.cancel()
        cameraOpenInFlight = true
        cameraReopenJob = viewModelScope.launch {
            isInitialized.first { it }
            if (!cameraScreenResumed || currentSurfaceTexture !== surfaceTexture) return@launch
            syncVendorCaptureSettingsToController()
            cameraNeedsResume = false
            cameraController.openCamera(
                surfaceTexture = surfaceTexture,
                preserveVideoRecording = preserveVideoRecording,
            )
        }
    }

    /**
     * Cold start into the camera: looks up and opens the camera as soon as the settings are loaded,
     * while the first composition still holds the main thread. The first [prepareCamera] uses it.
     */
    fun startCameraEarly() {
        if (earlyCameraStart != null) return
        // Main.immediate runs this right away when the settings are already loaded.
        earlyCameraStart = viewModelScope.async(Dispatchers.Main.immediate) {
            val prefs = userPreferencesRepository.flow { it }.first()
            // Video sizes its preview from settings applied later in init; it keeps the usual start.
            if (prefs.captureMode != CaptureMode.PHOTO) return@async null
            applyCameraSessionPreferences(prefs)
            StartupTrace.mark("CameraViewModel.early camera start")
            // On the camera thread so a close posted by a leaving camera screen is ordered after the open.
            withContext(cameraController.cameraDispatcher) { prepareCameraNow() }
        }
    }

    // Everything the first photo session is built from. Applied here as the settings collectors
    // would, so the early session still matches when the preview surface arrives.
    private fun applyCameraSessionPreferences(prefs: UserPreferences) {
        runCatching { AspectRatio.valueOf(prefs.aspectRatio) }.getOrNull()
            ?.let(cameraController::setAspectRatio)
        cameraController.setCaptureMode(prefs.captureMode)
        // Retained exposure settings are applied when the camera opens.
        cameraController.setCaptureSettingsRetention(prefs.retainCaptureSettings, prefs.customCaptureSettings)
        val useRaw = prefs.useRaw && !prefs.useMultipleExposure
        cameraController.setUseRaw(useRaw, reconfigureCaptureOutputIfNeeded = false)
        cameraController.setMultiFrameOutputScale(
            resolveMultiFrameOutputScale(
                useJpgMax = prefs.useJpgMax && !useRaw && !prefs.useMultipleExposure,
                useRawMax = prefs.useRawMax && useRaw,
                rawMaxOutputScale = prefs.rawMaxOutputScale,
                jpgMultiFrameDenoiseOutputScale = prefs.jpgMultiFrameDenoiseOutputScale,
            )
        )
        cameraController.setPhotoResolutionCapMp(prefs.photoResolutionCapMp)
        cameraController.setFrontPhotoResolutionCapMp(prefs.frontPhotoResolutionCapMp)
        cameraController.setFrontAccurateColour(prefs.frontAccurateColour)
        cameraController.setNightFast(prefs.nightFast)
        cameraController.setNightFrameCount(prefs.nightFrameCount)
        cameraController.setNightHoldMs(prefs.nightHoldMs)
        cameraController.setUseP010(prefs.useP010)
        cameraController.setZeroShutterLag(prefs.zeroShutterLag)
        cameraController.setUseP3ColorSpace(prefs.useP3ColorSpace)
        cameraController.setPhotoPreviewStabilizationEnabled(prefs.photoPreviewStabilizationEnabled)
        cameraController.setUseLivePhoto(shouldEnableLivePhoto(prefs))
    }

    suspend fun prepareCamera(): Boolean {
        val early = earlyCameraStart
        if (early != null && !earlyCameraStartUsed) {
            earlyCameraStartUsed = true
            early.await()?.let { return it }
        }
        return prepareCameraNow()
    }

    private suspend fun prepareCameraNow(): Boolean {
        if (!cameraController.prepareCameras()) return false
        if (!hasAppliedDefaultFocalLength) {
            val defaultFocalLength = userPreferencesRepository.latest().defaultFocalLength
            if (defaultFocalLength != 0f) {
                applyStartupDefaultFocalLength(defaultFocalLength)
            }
            hasAppliedDefaultFocalLength = true
        }
        if (!cameraController.preparePreviewSize()) return false
        // Open now so the camera and its session start while the UI builds the preview surface.
        syncVendorCaptureSettingsToController()
        cameraController.openCameraWithoutPreview()
        return true
    }

    fun closeCameraWithoutPreview() {
        // An early start still looking up the camera must not open it after this close.
        earlyCameraStart?.cancel()
        earlyCameraStartUsed = true
        cameraController.closeCameraWithoutPreview()
    }

    /**
     * 关闭相机
     */
    fun closeCamera(surfaceTexture: SurfaceTexture? = null) {
        // A preview surface destroyed while the heat dialog keeps the camera off must not be reopened later.
        if (surfaceTexture != null && surfaceTexture === videoHeatClosedSurface) videoHeatClosedSurface = null
        if (surfaceTexture != null && currentSurfaceTexture !== surfaceTexture) {
            PLog.d(
                TAG,
                "closeCamera skipped: stale SurfaceTexture destroyed=" +
                        "${System.identityHashCode(surfaceTexture)}, current=" +
                        "${currentSurfaceTexture?.let { System.identityHashCode(it) }}"
            )
            return
        }
        cameraReopenJob?.cancel()
        cameraOpenInFlight = false
        currentSurfaceTexture = null
        cameraController.closeCamera(expectedSurfaceTexture = surfaceTexture)
    }

    private fun scheduleCameraListRefreshAfterError(errorCode: Int) {
        val shouldRefreshCameraList = when (errorCode) {
            CameraDevice.StateCallback.ERROR_CAMERA_DEVICE,
            CameraDevice.StateCallback.ERROR_CAMERA_SERVICE,
            Camera2Controller.ERROR_CAMERA_OPEN_FAILED,
            Camera2Controller.ERROR_CAMERA_CHARACTERISTICS_UNAVAILABLE -> true

            else -> false
        }
        if (!shouldRefreshCameraList) return

        cameraErrorRecoveryJob?.cancel()
        cameraErrorRecoveryJob = viewModelScope.launch {
            delay(800)
            cameraController.refreshCameraList()
        }
    }

    private suspend fun prewarmCapturePipeline() {
        val prefs = userPreferencesRepository.userPreferences.firstOrNull()
            ?: return
        val currentState = state.value
        val captureSize = currentState.currentCaptureSize
        val rawCaptureEnabled = prefs.useRaw
        supervisorScope {
            val dcpPrewarmJob = if (rawCaptureEnabled) {
                async {
                    runCatching {
                        prewarmRawDcp(prefs.rawDcpIdForLens(currentState.currentCameraId))
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                        PLog.w(TAG, "RAW DCP prewarm failed", error)
                    }
                }
            } else {
                null
            }

            // Keep the two GL warmups sequential. They use independent contexts but still
            // share one GPU with preview, so running both at once only increases contention.
            if (rawCaptureEnabled) {
                runCatching {
                    RawDemosaicProcessor.getInstance().prewarmCapturePipeline(
                        getApplication<Application>().applicationContext,
                        prefs.rawRenderingEngine,
                        captureWidth = captureSize.width,
                        captureHeight = captureSize.height,
                    )
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    PLog.w(TAG, "RAW capture pipeline prewarm failed", error)
                }
            }
            currentCoroutineContext().ensureActive()
            runCatching {
                contentRepository.imageProcessor.prewarmCapturePipeline()
            }.onFailure { error ->
                if (error is CancellationException) throw error
                PLog.w(TAG, "LUT capture pipeline prewarm failed", error)
            }
            dcpPrewarmJob?.await()
        }
    }

    // A new camera screen's preview must draw its own first frame before its cover lifts.
    fun onPreviewViewGone() {
        _previewFrameRendered.value = false
    }

    fun onFirstPreviewFrame() {
        if (!_previewFrameRendered.value) PLog.i(THUMB_MOTION, "first preview frame")
        _previewFrameRendered.value = true
        if (startupPrewarmAttempted) return
        startupPrewarmAttempted = true
        startupPrewarmJob = viewModelScope.launch {
            delay(FIRST_PREVIEW_PREWARM_GRACE_MS)
            val appContext = getApplication<Application>().applicationContext
            val currentState = state.value
            if (
                !currentState.isPreviewActive ||
                currentState.captureMode != CaptureMode.PHOTO ||
                currentState.isCapturing
            ) {
                PLog.d(
                    TAG,
                    "Skip startup capture prewarm: preview=${currentState.isPreviewActive} " +
                        "mode=${currentState.captureMode} " +
                        "capturing=${currentState.isCapturing}",
                )
                return@launch
            }
            if (!isStartupCapturePrewarmAllowed(appContext)) return@launch
            prewarmCapturePipeline()
        }
    }

    private fun isStartupCapturePrewarmAllowed(context: Context): Boolean {
        val activityManager = context.getSystemService(ActivityManager::class.java)
        val powerManager = context.getSystemService(PowerManager::class.java)
        val constrainedMemory = activityManager?.let {
            it.isLowRamDevice || it.memoryClass < MIN_PREWARM_MEMORY_CLASS_MB
        } ?: true
        val powerSave = powerManager?.isPowerSaveMode ?: true
        val thermalStatus = powerManager?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
        val thermallyConstrained = thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
        val allowed = !constrainedMemory && !powerSave && !thermallyConstrained
        if (!allowed) {
            PLog.d(
                TAG,
                "Skip startup capture prewarm: lowMemory=$constrainedMemory " +
                    "memoryClass=${activityManager?.memoryClass}MB powerSave=$powerSave " +
                    "thermalStatus=$thermalStatus",
            )
        }
        return allowed
    }

    private suspend fun prewarmRawDcp(dcpId: String?) = withContext(Dispatchers.IO) {
        val dcpInfo = dcpId?.let { id ->
            contentRepository.getAvailableDcps().firstOrNull { it.id == id }
        } ?: return@withContext
        DcpProfileParser.prewarm(getApplication<Application>(), dcpInfo)
    }

    /**
     * 检查相机状态并在必要时恢复
     */
    fun pauseCameraScreen() {
        cameraScreenResumed = false
        cameraNeedsResume = true
        cameraReopenJob?.cancel()
        cameraOpenInFlight = false
        // Keep the texture identity for a retained GL surface, but release the Camera2 device.
        // A texture replacement on resume will supersede it through openCamera().
        PLog.i(TAG, "Camera screen paused: releasing Camera2 device")
        cameraController.closeCamera()
    }

    fun checkAndRecoverCamera() {
        cameraScreenResumed = true
        if (!state.value.isPreviewActive) {
            resetExposureCompensationForCameraRestart()
        }

        // 如果有保存的 SurfaceTexture，重新打开相机
        currentSurfaceTexture?.let { texture ->
            if ((cameraNeedsResume || !state.value.isPreviewActive) && !cameraOpenInFlight) {
                PLog.i(TAG, "Camera screen resumed: reopening Camera2 device")
                requestCameraOpen(texture)
            } else {
                PLog.d(
                    TAG,
                    "checkAndRecoverCamera skipped: active=${state.value.isPreviewActive}, inFlight=$cameraOpenInFlight"
                )
            }
        }
        restorePreviewLutAfterResume()
    }

    private fun resetExposureCompensationForCameraRestart() {
        if (cameraController.retainCaptureSettingsEnabled) return
        if (state.value.exposureCompensation == 0) return
        PLog.d(TAG, "Reset exposure compensation for camera restart")
        cameraController.setExposureCompensation(0)
    }

    private fun updateYuvEnginePreviewPlan(plan: RawEnginePreviewPlan?) {
        if (yuvEnginePreviewPlan === plan) return
        yuvEnginePreviewPlan = plan
        glSurfaceView?.setYuvEnginePreview(plan)
    }

    private suspend fun resolveYuvEnginePreviewPlan(
        settings: RawEnginePreviewSettings,
        session: Camera2Controller.YuvEnginePreviewSession,
    ) {
        try {
            val resolver = withContext(Dispatchers.IO) { RawEnginePreviewResolver(getApplication(), settings) }
            var lastFailure: String? = null
            suspend fun resolve(source: RawEnginePreviewSource?) {
                val result = withContext(Dispatchers.Default) { runCatching { resolver.resolve(source) } }
                if (cameraController.yuvEnginePreviewSession.value !== session ||
                    state.value.currentCameraId != session.lensId ||
                    (resolver.needsCameraMetadata && source?.cameraId != session.source.value?.cameraId)
                ) return
                updateYuvEnginePreviewPlan(result.getOrNull())
                val error = result.exceptionOrNull()
                if (error != null && lastFailure != error.message) {
                    PLog.e(TAG, "YUV engine preview ${settings.engine} rejected", error)
                }
                lastFailure = error?.message
            }

            if (resolver.needsCameraMetadata) {
                // StateFlow conflates frame metadata while resolving so Auto WB changes cannot starve plan generation.
                session.source.map { if (settings.engine.isLumix) it else it?.copy(iso = 100) }
                    .distinctUntilChanged().collect { resolve(it) }
            } else {
                resolve(null)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            PLog.e(TAG, "Unable to prepare ${settings.engine} YUV preview", error)
        }
    }

    private fun restorePreviewLutAfterResume() {
        updateLut(reload = true)
        val look = currentLutLook.value
        glSurfaceView?.let { view ->
            view.setEnginePreview(currentEnginePreviewSettings.value)
            view.setYuvEnginePreview(yuvEnginePreviewPlan)
            view.setCameraPreviewLooks(
                currentBaselineLutConfig, currentBaselineRecipeParams.value, look.config, look.recipe,
            )
            view.setVideoLogProfile(state.value.videoConfig.logProfile)
            view.restoreRenderStateAfterResume()
        }
    }

    private suspend fun buildPhotoMetadata(
        width: Int,
        height: Int,
        captureInfo: CaptureInfo,
        sharpeningValue: Float = 0f,
        noiseReductionValue: Float = 0f,
        chromaNoiseReductionValue: Float = 0f,
        captureMode: String? = null,
        multipleExposureFrameCount: Int? = null,
        zslFramesBeforePress: Int = 0,
        baselineTarget: BaselineColorCorrectionTarget? = null,
        settings: CaptureSettingsSnapshot = snapshotCaptureSettings(),
    ): MediaMetadata {
        val lutIdToSave = settings.lutId
        val aspectRatio = settings.state.aspectRatio
        val frameIdToSave = settings.frameId
        val currentCameraId = settings.cameraId

        val sensorOrientation = settings.sensorOrientation
        val lensFacing = settings.lensFacing
        val deviceRotation = settings.deviceRotation
        val baseRotation = if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
            (sensorOrientation - deviceRotation + 360) % 360
        } else {
            (sensorOrientation + deviceRotation) % 360
        }

        val userPrefs: UserPreferences? = settings.preferences
        val orientationOffset = settings.photoOrientationOffset(captureInfo)
        val rotation = (baseRotation + orientationOffset) % 360
        val shouldMirror = lensFacing == CameraCharacteristics.LENS_FACING_FRONT &&
            settings.preferences.mirrorFrontCamera
        val aperture = if (settings.state.isVirtualApertureEnabled) settings.state.virtualAperture else null

        val rawToneMappingParameters = resolveCaptureRawToneMappingParameters(
            userPrefs, currentCameraId, settings.sensorSizeGroup,
        )
        val defaultHdrEffectEnabled = defaultHdrEffectEnabled(
            hasEmbeddedGainmap = false,
            userPrefs = userPrefs,
        )
        val baselineMetadata = resolveBaselineMetadata(
            target = baselineTarget,
            userPrefs = userPrefs,
        )
        val effectiveRawAutoExposure = resolveEffectiveRawAutoExposure(userPrefs)

        val spectralFilmSettings = resolveRawSpectralFilmSettings(userPrefs)

        return MediaMetadata(
            lutId = lutIdToSave,
            frameId = frameIdToSave,
            colorRecipeParams = settings.recipe,
            photoColorRecipeEdits = settings.photoColorRecipeEdits,
            baselineTarget = baselineMetadata?.first,
            baselineLutId = baselineMetadata?.second,
            baselineColorRecipeParams = baselineMetadata?.third,
            sharpening = sharpeningValue,
            noiseReduction = noiseReductionValue,
            chromaNoiseReduction = chromaNoiseReductionValue,
            captureNoiseReductionLevel = settings.state.nrLevel,
            rawDcpId = userPrefs?.rawDcpIdForLens(currentCameraId),
            rawHncsProfileId = userPrefs?.rawHncsProfileId,
            rawHncsRenderIntent = userPrefs?.rawHncsRenderIntent
                ?: HncsRenderIntent.Standard,
            rawHncsFilmCurveMode = userPrefs?.rawHncsFilmCurveMode
                ?: HncsFilmCurveMode.Standard,
            rawExposureCompensation = userPrefs?.rawExposureCompensation ?: 0f,
            rawAutoExposure = effectiveRawAutoExposure,
            customProperties = withZslFrames(rawProcessingMetadataProperties(userPrefs), zslFramesBeforePress),
            rawHighlightsAdjustment = userPrefs?.rawHighlightsAdjustment ?: 0f,
            rawShadowsAdjustment = userPrefs?.rawShadowsAdjustment ?: 0f,
            rawBlackPointCorrection = userPrefs?.rawBlackPointCorrection ?: 0f,
            rawWhitePointCorrection = userPrefs?.rawWhitePointCorrection ?: 0f,
            rawLensShadingCorrectionEnabled = userPreferencesRepository.latest().rawLensShadingCorrectionEnabled,
            rawBlackLevelMode = userPrefs?.rawBlackLevelModes?.get(currentCameraId) ?: "Default",
            rawCustomBlackLevel = userPrefs?.rawCustomBlackLevels?.get(currentCameraId) ?: 0f,
            rawWhiteLevelMode = userPrefs?.rawWhiteLevelModes?.get(currentCameraId)
                ?: RawWhiteLevelCorrection.MODE_DEFAULT,
            rawCustomWhiteLevel = userPrefs?.rawCustomWhiteLevels?.get(currentCameraId) ?: 0f,
            rawCfaCorrectionMode = userPrefs?.rawCfaCorrectionModes?.get(currentCameraId) ?: RawCfaCorrection.MODE_DEFAULT,
            cameraId = currentCameraId,
            rawBlackBorderCrop = settings.blackBorderCrop,
            rawRenderingEngine = resolveCaptureRawRenderingEngine(userPrefs),
            rawToneMappingParameters = rawToneMappingParameters,
            rawOutputUpscaleMode = settings.rawTuningSettings.rawOutputUpscaleMode,
            spectralFilmStock = spectralFilmSettings.stock,
            spectralFilmPrint = spectralFilmSettings.print,
            spectralFilmParameters = spectralFilmSettings.tuning.encodeParameters(),
            fotufilmDocument = resolveRawFotufilmDocument(userPrefs)?.toJson(),
            width = width,
            height = height,
            ratio = aspectRatio,
            rotation = rotation,
            deviceModel = DeviceUtil.model,
            brand = captureInfo.make,
            dateTaken = captureInfo.captureTime,
            latitude = captureInfo.latitude,
            longitude = captureInfo.longitude,
            altitude = captureInfo.altitude,
            iso = captureInfo.iso,
            shutterSpeed = captureInfo.formatExposureTime(),
            focalLength = captureInfo.formatFocalLength(),
            focalLength35mm = captureInfo.formatFocalLength35mm(),
            aperture = captureInfo.formatAperture(),
            exposureBias = settings.state.exposureBias,
            droMode = settings.preferences.droMode,
            isMirrored = shouldMirror,
            colorSpace = captureInfo.colorSpace,
            computationalAperture = aperture,
            computationalBokehStyle = portraitBokehStyle(settings.state, settings.preferences),
            focusPointX = settings.state.focusPoint?.first,
            focusPointY = settings.state.focusPoint?.second,
            manualHdrEffectEnabled = defaultHdrEffectEnabled,
            captureMode = captureMode,
            multipleExposureFrameCount = multipleExposureFrameCount
        )
    }

    private fun resolveRawSpectralFilmSettings(
        userPrefs: UserPreferences?
    ): RawSpectralFilmSettings {
        val stock = userPrefs?.rawSpectralFilmStock ?: "kodak_portra_400"
        return RawSpectralFilmSettings(
            stock = stock,
            print = userPrefs?.rawSpectralFilmPrint ?: "kodak_portra_endura",
            tuning = (userPrefs?.rawSpectralFilmTuningsByStock?.get(stock) ?: SpectralFilmTuning.DEFAULT).normalized()
        )
    }

    /**
     * The Fotufilm document a capture records: the stored one, else the default film when the
     * capture renders with Fotufilm (as [resolveRawSpectralFilmSettings] supplies a default stock).
     */
    private fun resolveRawFotufilmDocument(userPrefs: UserPreferences?): FotufilmDocument? {
        return FotufilmDocumentStorage.decode(userPrefs?.rawFotufilmDocument, "preferences")
            ?: if (resolveCaptureRawRenderingEngine(userPrefs) == RawRenderingEngine.Fotufilm) {
                FotufilmDocumentStorage.defaultDocument()
            } else {
                null
            }
    }

    private fun resolvePreviewBaselineLut(userPrefs: UserPreferences, rawCaptureEnabled: Boolean): LutConfig? {
        val baselineLutId = userPrefs.rawBaselineLutId
            .takeIf { resolvePreviewBaselineTarget(userPrefs, rawCaptureEnabled) != null }
        return baselineLutId?.let { contentRepository.lutManager.loadLut(it) }
    }

    private suspend fun resolveBaselineMetadata(
        target: BaselineColorCorrectionTarget?,
        userPrefs: UserPreferences? = null
    ): Triple<BaselineColorCorrectionTarget, String, ColorRecipeParams>? {
        if (target != BaselineColorCorrectionTarget.RAW) return null
        val preferences = userPrefs ?: userPreferencesRepository.userPreferences.firstOrNull() ?: return null
        val baselineLutId = preferences.rawBaselineLutId ?: return null
        val params = contentRepository.lutManager.loadColorRecipeParams(baselineLutId, target)
        return Triple(target, baselineLutId, params)
    }

    private fun isRawCaptureFormat(format: Int): Boolean {
        return when (format) {
            ImageFormat.RAW_SENSOR,
            ImageFormat.RAW10,
            ImageFormat.RAW12 -> true
            else -> false
        }
    }

    private fun currentRawBlackBorderCrop(): RawBlackBorderCrop {
        val cameraInfo = state.value.getCurrentCameraInfo() ?: return RawBlackBorderCrop()
        return cameraInfo.rawBlackBorderCrop.takeIf { cameraInfo.isVirtualIszLens }
            ?: RawBlackBorderCrop()
    }

    fun setUseMultipleExposure(enabled: Boolean) {
        viewModelScope.launch {
            applyCameraFeatureUpdate(
                CameraFeatureUpdate(useMultipleExposure = SettingValue(enabled))
            )
            if (enabled) {
                userPreferencesRepository.update { useLivePhoto = false }
                cameraController.setUseLivePhoto(false)
            }
        }
    }

    fun cancelMultipleExposureSession() {
        multipleExposureState.sessionId?.let { sessionId ->
            GalleryManager.clearMultipleExposureSession(getApplication(), sessionId)
        }
        multipleExposureMetadata = null
        multipleExposureState = multipleExposureState.copy(
            sessionId = null,
            capturedCount = 0,
            frames = emptyList(),
            isProcessing = false,
            previewBitmap = null
        )
    }

    fun undoLastMultipleExposureFrame() {
        val sessionId = multipleExposureState.sessionId ?: return
        if (!GalleryManager.removeLastMultipleExposureFrame(getApplication(), sessionId)) return
        refreshMultipleExposurePreview(sessionId)
    }

    fun finishMultipleExposureSession() {
        if (!multipleExposureState.canFinish) return
        val captureId = _capturedThumbnail.value?.captureId
        multipleExposureState = multipleExposureState.copy(isProcessing = true)
        CaptureProcessingQueue.enqueue(emptyList()) {
            finishMultipleExposureSessionNow { photoId ->
                _capturedThumbnail.update { current ->
                    if (current?.captureId == captureId) {
                        current?.copy(savedPhotoId = photoId, processingFinished = true)
                    } else current
                }
            }
        }
    }

    private suspend fun finishMultipleExposureSessionNow(onSaved: (String) -> Unit) {
        val sessionId = multipleExposureState.sessionId ?: return
        val baseMetadata = multipleExposureMetadata ?: return
        withContext(Dispatchers.IO) {
            multipleExposureState = multipleExposureState.copy(isProcessing = true)
            try {
                val context = getApplication<Application>()
                val composedBitmap = GalleryManager.composeMultipleExposurePhoto(context, sessionId) ?: run {
                    multipleExposureState = multipleExposureState.copy(isProcessing = false)
                    return@withContext
                }
                val shouldAutoSave = userPreferencesRepository.latest().autoSaveAfterCapture && captureForCaller == null
                val photoQualityValue = userPreferencesRepository.latest().photoQuality
                val sharpeningValue = 0f
                val noiseReductionValue = 0f
                val chromaNoiseReductionValue = 0f

                val photoId = GalleryManager.preparePhoto(
                    context,
                    // preparePhoto derives output dimensions from the sensor dimensions and rotation.
                    // The composed bitmap has already been cropped and rotated once.
                    baseMetadata.copy(
                        captureMode = "multiple_exposure",
                        multipleExposureFrameCount = multipleExposureState.capturedCount
                    ),
                    null,
                    previewThumbnail,
                    false,
                    1.0f
                ) ?: run {
                    composedBitmap.recycle()
                    multipleExposureState = multipleExposureState.copy(isProcessing = false)
                    return@withContext
                }

                GalleryManager.saveBitmapPhoto(
                    context,
                    photoId,
                    composedBitmap,
                    shouldAutoSave,
                    contentRepository.photoProcessor,
                    sharpeningValue,
                    noiseReductionValue,
                    chromaNoiseReductionValue,
                    photoQualityValue
                )
                composedBitmap.recycle()
                cancelMultipleExposureSession()
                onSaved(photoId)
                _imageSavedEvent.emit(photoId)
            } catch (e: Exception) {
                PLog.e(TAG, "Failed to finish multiple exposure session", e)
                multipleExposureState = multipleExposureState.copy(isProcessing = false)
            }
        }
    }

    fun pauseVideoRecording() {
        cameraController.pauseVideoRecording()
    }

    fun resumeVideoRecording() {
        cameraController.resumeVideoRecording()
    }

    private fun refreshMultipleExposurePreview(sessionId: String): Job {
        return viewModelScope.launch(Dispatchers.IO) {
            val context = getApplication<Application>()
            val frameFiles = GalleryManager.getMultipleExposureFrameFiles(context, sessionId)
            val preview = if (frameFiles.isNotEmpty()) {
                GalleryManager.composeMultipleExposurePreview(context, sessionId)
            } else {
                null
            }
            multipleExposureState = multipleExposureState.copy(
                capturedCount = frameFiles.size,
                frames = frameFiles.mapIndexed { index, file -> MultipleExposureFrame(index + 1, file) },
                previewBitmap = preview,
                sessionId = if (frameFiles.isEmpty()) null else sessionId,
                isProcessing = false
            )
            if (frameFiles.isEmpty()) {
                multipleExposureMetadata = null
            }
        }
    }

    private suspend fun handleMultipleExposureFrameCaptured(
        image: SafeImage,
        captureInfo: CaptureInfo,
        settings: CaptureSettingsSnapshot
    ) {
        try {
            if (isRawCaptureFormat(image.format)) {
                image.close()
                PLog.w(TAG, "Multiple exposure currently supports processed YUV captures only")
                return
            }

            val context = getApplication<Application>()
            val sessionId = multipleExposureState.sessionId ?: UUID.randomUUID().toString()
            val frameIndex = multipleExposureState.capturedCount + 1
            val metadata = multipleExposureMetadata ?: buildPhotoMetadata(
                width = image.width,
                height = image.height,
                captureInfo = captureInfo,
                captureMode = "multiple_exposure",
                multipleExposureFrameCount = multipleExposureState.targetCount,
                settings = settings
            ).also { multipleExposureMetadata = it }

            val frameFile = GalleryManager.saveMultipleExposureFrame(
                context,
                sessionId,
                frameIndex,
                image,
                metadata.rotation,
                settings.state.aspectRatio,
                metadata.isMirrored,
                settings.preferences.photoQuality
            ) ?: return

            multipleExposureState = multipleExposureState.copy(
                sessionId = sessionId,
                frames = multipleExposureState.frames + MultipleExposureFrame(frameIndex, frameFile),
                capturedCount = frameIndex
            )
            if (frameIndex >= multipleExposureState.targetCount) {
                finishMultipleExposureSessionNow { markCapturedThumbnailSaved(settings, it) }
            } else {
                refreshMultipleExposurePreview(sessionId).join()
            }
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to handle multiple exposure frame", e)
        }
    }

    /**
     * Set while another app waits for a photo: one stacked photo at a time, from any shutter (screen,
     * camera key, volume key), and no copy in the system gallery.
     */
    var captureForCaller: com.hinnka.mycamera.ui.camera.CaptureForCaller? = null
        set(value) {
            field = value
            cameraController.quickCapture = value != null
            // Settings applied before this was known go through the limits again.
            val current = cameraController.state.value
            cameraController.setPhotoResolutionCapMp(current.photoResolutionCapMp)
            cameraController.setFrontPhotoResolutionCapMp(current.frontPhotoResolutionCapMp)
        }

    // The other app's photos, deleted when its screen closes.
    private val callerPhotoIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun undoCallerSession() {
        if (captureForCaller == null) return
        // The settings the screen changed (kept in the settings themselves, see UserPreferences.beginCallerCapture).
        userPreferencesRepository.updateAsync { endCallerCapture() }
        // A shot still being saved when the screen closes is not kept either.
        // shortcut: waits 10 s for the cancelled save to stop writing; a process killed sooner leaves the photo.
        val context = getApplication<Application>()
        val ids = callerPhotoIds.toList()
        if (ids.isNotEmpty()) {
            @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
            kotlinx.coroutines.GlobalScope.launch(Dispatchers.IO) {
                delay(10_000)
                ids.forEach { GalleryManager.deletePhoto(context, it) }
            }
        }
    }

    fun capture() {
        if (state.value.captureMode == CaptureMode.VIDEO) {
            if (state.value.videoRecordingState.isProcessing) {
                return
            }
            if (state.value.videoRecordingState.isRecording) {
                cameraController.stopVideoRecording()
            } else {
                val currentState = state.value
                val look = currentLutLook.value
                val orientationOffset = userPreferences.value.cameraOrientationOffsets[
                    currentState.currentCameraId
                ] ?: 0
                cameraController.startVideoRecording(
                    creativeLutConfig = look.config.takeIf { currentState.lutEnabled },
                    creativeRecipeParams = look.recipe,
                    orientationOffsetDegrees = orientationOffset
                )
            }
            return
        }

        // A press during the self-timer cancels it; starting a second countdown took two staggered photos.
        countdownJob?.takeIf { it.isActive }?.let { job ->
            job.cancel()
            cameraController.setCountdownValue(0)
            captureForCaller?.busy = false
            return
        }
        captureForCaller?.let { request ->
            if (request.busy) return
            request.busy = true
        }

        startupPrewarmJob?.takeIf { it.isActive }?.let { job ->
            PLog.d(TAG, "Canceling idle capture prewarm for shutter priority")
            job.cancel()
        }

        if (userPreferencesRepository.current.saveLocation) {
            val location = locationManager.getCurrentLocation()
            cameraController.setLocation(location?.latitude, location?.longitude)
        } else {
            cameraController.setLocation(null, null)
        }

        val timerSeconds = state.value.timerSeconds

        // 检查 VIP 权限
        val currentLut = getLutInfo(currentLutLook.value.id)
        if (currentLut?.isVip == true && !isPurchased.value) {
            showPaymentDialog = true
            return
        }

        if (smileThreshold > 0) {
            countdownJob = viewModelScope.launch { shootOnSmiles() }
        } else if (timerSeconds > 0) {
            // 延时拍摄：开始倒计时
            countdownJob = viewModelScope.launch {
                try {
                    for (i in timerSeconds downTo 1) {
                        cameraController.setCountdownValue(i)
                        selfTimerLampSecond(i)
                    }
                } finally {
                    cameraController.setSelfTimerLamp(false)
                }
                // 倒计时结束，拍照
                cameraController.setCountdownValue(0)
                submitPhotoCapture()
            }
        } else {
            submitPhotoCapture()
        }
    }

    /**
     * Smile shutter: a shot each time the main face's smile score reaches [smileThreshold], at most one a second and
     * each from a preview frame newer than the last shot, until a press cancels it, the tile is turned off or the mode
     * leaves photos. A smile held keeps shooting once a second.
     */
    private suspend fun shootOnSmiles() {
        smileWaiting = true
        try {
            var lastShotMs = 0L
            var staleUpTo = -1L
            cameraController.smileScore
                .takeWhile { smileThreshold > 0 && state.value.captureMode == CaptureMode.PHOTO }
                .filterNotNull()
                .collect { smile ->
                    val now = SystemClock.elapsedRealtime()
                    if (state.value.isCapturing) {
                        // Scores seen while a shot is taken are old by the time it ends.
                        staleUpTo = smile.frame
                    } else if (smile.score >= smileThreshold && smile.frame > staleUpTo && now - lastShotMs >= 1_000L) {
                        lastShotMs = now
                        staleUpTo = smile.frame
                        PLog.i(TAG, "smile shot: score=${smile.score} threshold=$smileThreshold frame=${smile.frame}")
                        smileFlashUntil = now + SMILE_FLASH_MS
                        smileShots.update { it + 1 }
                        submitPhotoCapture()
                    }
                }
        } finally {
            smileWaiting = false
        }
    }

    /**
     * One second of the self-timer. With a face in view of the back camera the flash LED blinks like a
     * camera's self-timer lamp: slowly, then fast for the last 2 s, and dark for the last 0.5 s so exposure
     * settles before the shot. The flash itself must be off.
     */
    private suspend fun selfTimerLampSecond(secondsLeft: Int) {
        val lamp = state.value.flashMode == 0 && cameraController.facesInView()
        if (!lamp) {
            cameraController.setSelfTimerLamp(false)
            delay(1000)
            return
        }
        val blinks = when (secondsLeft) { 1 -> 2; 2 -> 4; else -> 1 }
        val half = if (secondsLeft > 2) 500L else 125L
        repeat(blinks) {
            cameraController.setSelfTimerLamp(true); delay(half)
            cameraController.setSelfTimerLamp(false); delay(half)
        }
        if (secondsLeft == 1) delay(500)
    }

    /**
     * In Portrait the blur after the shot is centred on the face seen just before the press, unless the
     * user tapped a focus point of their own.
     */
    private fun snapshotCaptureState(): CameraState {
        val current = state.value
        val face = latestPortraitFace
        if (!current.isPortraitMode || face == null ||
            SystemClock.elapsedRealtime() - latestPortraitFaceAtMs > PORTRAIT_FACE_MAX_AGE_MS ||
            (current.focusPoint != null && current.focusPointSource == FocusPointSource.MANUAL)
        ) {
            return current
        }
        return current.copy(focusPoint = Pair(face.centerX, face.centerY))
    }

    /** Portrait shots record the Portrait lens effect; other shots keep the default style. */
    private fun portraitBokehStyle(state: CameraState, preferences: UserPreferences): String =
        if (state.isPortraitMode) preferences.portraitBokehStyle else preferences.defaultBokehStyle.persistedName

    fun setPortraitBokehStyle(style: BokehStyle) {
        userPreferencesRepository.updateAsync { portraitBokehStyle = style.persistedName }
    }

    /** Opens the Portrait guide; once opened, the pill that offers it no longer shows. */
    fun showPortraitHelp(atBlur: Boolean = false) {
        portraitGuideAtBlur = atBlur
        showPortraitIntro = true
        userPreferencesRepository.updateAsync { portraitIntroSeen = true }
    }

    /** Switches Portrait on or off; Portrait takes the blur strength of the default virtual aperture. */
    fun setPortraitMode(enabled: Boolean) {
        if (state.value.isPortraitMode == enabled) return
        cameraController.setPortraitMode(enabled)
        latestPortraitFace = null
        portraitFaceDown = null
        glSurfaceView?.setPortraitFaces(emptyList())
        if (enabled) {
            val current = state.value
            virtualApertureBeforePortrait = Pair(current.isVirtualApertureEnabled, current.virtualAperture)
            resetPortraitAperture()
            setVirtualApertureAuto(true)
        } else {
            virtualApertureBeforePortrait?.let { (wasEnabled, aperture) ->
                cameraController.setAperture(aperture)
                setVirtualApertureAuto(wasEnabled)
            }
            virtualApertureBeforePortrait = null
            showPortraitIntro = false
        }
    }

    /**
     * Switches Night on or off. Night stacks every shot, so like turning on multi-frame it switches off Live photo
     * and multiple exposure, which cannot stack.
     */
    fun setNightMode(enabled: Boolean) {
        if (state.value.isNightMode == enabled) return
        cameraController.setNightMode(enabled)
        if (enabled && (state.value.useLivePhoto || state.value.useMultipleExposure)) {
            if (state.value.useMultipleExposure) setUseMultipleExposure(false)
            if (state.value.useLivePhoto) setUseLivePhoto(false)
        }
    }

    fun setNightFast(fast: Boolean) {
        cameraController.setNightFast(fast)
        userPreferencesRepository.updateAsync { nightFast = fast }
    }

    /** 0 = Auto: the count is chosen with the shutter time at the press. */
    fun setNightFrameCount(frames: Int) {
        cameraController.setNightFrameCount(frames)
        // A frame count set by hand replaces a hold time.
        cameraController.setNightHoldMs(0)
        userPreferencesRepository.updateAsync { nightFrameCount = state.value.nightFrameCount; nightHoldMs = 0 }
    }

    /** Night hold time in ms, which sets the frame count at the press; 0 = Auto. */
    fun setNightHoldMs(holdMs: Int) {
        cameraController.setNightHoldMs(holdMs)
        cameraController.setNightFrameCount(0)
        userPreferencesRepository.updateAsync { nightHoldMs = state.value.nightHoldMs; nightFrameCount = 0 }
    }

    fun setPhotoHdrRatio(ratio: Float) {
        cameraController.setPhotoHdrRatio(ratio)
        userPreferencesRepository.updateAsync { photoHdrRatio = state.value.photoHdrRatio }
    }

    /** Depth blur needs the depth model; without it the choice is explained and offered for download. */
    fun setPortraitQuickBlur(quick: Boolean) {
        if (!quick && !DepthModelManager.isInstalled(getApplication())) {
            showPortraitHelp(atBlur = true)
            return
        }
        userPreferencesRepository.updateAsync { portraitQuickBlur = quick }
    }

    fun dismissPortraitIntro() {
        showPortraitIntro = false
    }

    /** The Pro guide is open; it opens from the pill in the picture or the mode name in quick settings. */
    var showProGuide by mutableStateOf(false)
        private set

    /** Opens the Pro guide; once opened, the pill that offers it no longer shows. */
    fun showProHelp() {
        showProGuide = true
        userPreferencesRepository.updateAsync { proGuideSeen = true }
    }

    fun dismissProGuide() {
        showProGuide = false
    }

    /** The camera basics guide is open; it opens from the pill in Photo mode or the mode name in quick settings. */
    var showBasicsGuide by mutableStateOf(false)
        private set

    /** Opens the camera basics guide; once opened, the pill that offers it no longer shows. */
    fun showBasicsHelp() {
        showBasicsGuide = true
        userPreferencesRepository.updateAsync { basicsGuideSeen = true }
    }

    fun dismissBasicsGuide() {
        showBasicsGuide = false
    }

    private fun snapshotCaptureSettings(): CaptureSettingsSnapshot {
        val look = currentLutLook.value
        val captureState = snapshotCaptureState()
        return CaptureSettingsSnapshot(
            state = captureState,
            preferences = userPreferencesRepository.current,
            lutId = look.id,
            frameId = currentFrameId,
            recipe = look.recipe,
            photoColorRecipeEdits = look.photoColorRecipeEdits(),
            cameraId = captureState.currentCameraId,
            sensorSizeGroup = captureState.getCurrentCameraInfo()?.sensorSizeGroup,
            sensorOrientation = cameraController.getSensorOrientation(),
            lensFacing = cameraController.getLensFacing(),
            deviceRotation = OrientationObserver.captureRotationDegrees.toInt(),
            blackBorderCrop = currentRawBlackBorderCrop(),
            multipleExposure = multipleExposureState.enabled && !captureState.ultraHighResolutionEnabled,
        )
    }

    /** True while the screen lights the face for a front camera shot. */
    var screenFlashLit by mutableStateOf(false)
        private set
    private var screenFlashJob: Job? = null

    private fun submitPhotoCapture() {
        if (!state.value.usesScreenFlash) return submitPhotoCaptureNow()
        if (state.value.isCapturing || screenFlashJob?.isActive == true) return
        screenFlashJob = viewModelScope.launch {
            screenFlashLit = true
            try {
                awaitExposureSettled()
                submitPhotoCaptureNow()
                // The frames of the shot, a stack too, are taken until the capture sequence ends.
                withTimeoutOrNull(2_000) { state.first { it.isCapturing } }
                withTimeoutOrNull(30_000) { state.first { !it.isCapturing } }
            } finally {
                screenFlashLit = false
            }
        }
    }

    /** Waits for auto exposure to adapt to the screen light: 0.6 s at least, then until it stops changing, 1.5 s at most. */
    private suspend fun awaitExposureSettled() {
        fun brightness() = state.value.iso.toDouble() * state.value.shutterSpeed
        delay(600)
        var last = brightness()
        var waited = 600L
        while (waited < 1_500) {
            delay(150)
            waited += 150
            val now = brightness()
            if (abs(now - last) <= 0.03 * last) break
            last = now
        }
    }

    private fun submitPhotoCaptureNow() {
        val settings = snapshotCaptureSettings()
        // At the press: onAccepted comes only after a bracket's side frames, when its merge may already run.
        // shortcut: a press the camera refuses holds renders up to 60 s; fine while refusals stay rare.
        RenderQueue.holdForShot(getApplication())
        cameraController.capture(
            cameraId = settings.cameraId,
            rawTuningConfiguration = settings.preferences.rawTuningConfiguration,
            photoCaptureOptions = settings.preferences.photoCaptureOptions,
        ) { id ->
            RenderQueue.shotAccepted(getApplication(), settings.photoId)
            settings.captureId = id
            pendingCaptureSettings[id] = settings
            if (captureForCaller != null) callerPhotoIds += settings.photoId
            if (settings.state.useRaw && settings.state.isRawSupported && settings.preferences.saveCameraJpeg &&
                !settings.multipleExposure
            ) {
                cameraJpegShots[id] = settings
            }
            capturePhotoThumbnails(settings)
            if (settings.state.isLivePhotoEnabled) {
                cameraController.setCapturingLivePhoto(true)
                livePhotoIndicatorJob?.cancel()
                livePhotoIndicatorJob = viewModelScope.launch {
                    delay(1500)
                    cameraController.setCapturingLivePhoto(false)
                }
            }
        }
    }

    /**
     * Saves a camera JPEG into the shot's photo stack; a failure is logged and never fails the shot.
     * Photo mode passes its frame already cropped, with its [rotation] and [mirrored]; a Pro shot's full
     * camera JPEG (no [rotation]) takes the shot's aspect crop, rotation and mirroring.
     */
    private suspend fun saveCameraJpeg(
        settings: CaptureSettingsSnapshot,
        jpeg: ByteArray,
        rotation: Int? = null,
        mirrored: Boolean = false,
    ) {
        try {
            settings.galleryRegistration.await()
            val context = getApplication<Application>()
            // The shot's date orders the stack (the JPEG sorts as its oldest version).
            val shot = GalleryManager.processingPhotos.value[settings.photoId]?.photo
                ?: GalleryMediaStore.getPhotoData(context, settings.photoId)
                ?: error("the shot is not in the gallery")
            val isProJpeg = rotation == null
            GalleryManager.saveCameraJpeg(
                context,
                jpeg,
                settings.photoId,
                shot.dateAdded - 1,
                rotation ?: shot.metadata?.rotation ?: 0,
                if (isProJpeg) shot.metadata?.isMirrored ?: false else mirrored,
                cropRatio = if (isProJpeg) shot.metadata?.ratio ?: settings.state.aspectRatio else null,
                quality = settings.preferences.photoQuality,
            )
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            PLog.e(TAG, "Cannot save the camera JPEG of ${settings.photoId}", e)
        }
    }

    /**
     * Photo mode stacks: when "Camera JPEG" is on, keeps the stack's reference frame, as the camera
     * delivered it, as the stack's "before" version, with the result's crop, rotation and mirroring.
     * Runs before the stack consumes the frame; a failure is logged and never fails the shot.
     */
    private suspend fun saveCameraFrameJpeg(
        settings: CaptureSettingsSnapshot,
        frame: SafeImage,
        rotation: Int,
        aspectRatio: AspectRatio?,
        mirrored: Boolean,
        colorSpace: android.graphics.ColorSpace.Named,
    ) {
        if (!settings.preferences.saveCameraJpeg) return
        try {
            val jpeg = withContext(Dispatchers.Default) {
                val crop = BitmapUtils.calculateProcessedRect(frame.width, frame.height, aspectRatio, null, 0)
                GalleryManager.encodeYuvFrameJpeg(
                    frame, crop, android.graphics.ColorSpace.get(colorSpace), settings.preferences.photoQuality,
                )
            }
            if (jpeg == null) {
                PLog.w(TAG, "No camera frame JPEG for ${settings.photoId}: format ${frame.format}")
                return
            }
            viewModelScope.launch { saveCameraJpeg(settings, jpeg, rotation, mirrored) }
        } catch (e: OutOfMemoryError) {
            // The stack itself matters more than its "before" copy.
            PLog.e(TAG, "No memory to encode the camera frame of ${settings.photoId}", e)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            PLog.e(TAG, "Cannot encode the camera frame of ${settings.photoId}", e)
        }
    }

    private fun publishCapturedThumbnail(settings: CaptureSettingsSnapshot) {
        if (!settings.captureCompleted) return
        _capturedThumbnail.update { current ->
            if (current != null && (current.captureId > settings.captureId ||
                    (current.captureId == settings.captureId && current.finalThumbnailLoaded))
            ) {
                current
            } else {
                CapturedThumbnail(
                    captureId = settings.captureId,
                    photoId = settings.photoId,
                    bitmap = settings.displayThumbnail.takeUnless {
                        settings.processingFinished && settings.savedPhotoId == null && !settings.multipleExposure
                    },
                    savedPhotoId = settings.savedPhotoId,
                    processingFinished = settings.processingFinished,
                )
            }
        }
    }

    private fun markCapturedThumbnailSaved(settings: CaptureSettingsSnapshot, photoId: String) {
        settings.savedPhotoId = photoId
        publishCapturedThumbnail(settings)
    }

    fun acknowledgeCapturedThumbnail(captureId: Long) {
        _capturedThumbnail.update { current ->
            if (current?.captureId == captureId) {
                current.copy(bitmap = null, finalThumbnailLoaded = true)
            } else current
        }
    }

    private suspend fun processCapturedPhoto(photo: CapturedPhoto, settings: CaptureSettingsSnapshot) {
        val backStack = photo.frames.size > 1 && photo.state.getCurrentCameraInfo()?.lensType != LensType.FRONT
        val stack = photo.frames.size > 1
        if (backStack) backStacksInFlight.update { it + 1 }
        if (stack) stacksInFlight.update { it + 1 }
        try {
            processCapturedFrames(photo, settings)
        } finally {
            if (backStack) backStacksInFlight.update { it - 1 }
            if (stack) stacksInFlight.update { it - 1 }
        }
    }

    private suspend fun processCapturedFrames(photo: CapturedPhoto, settings: CaptureSettingsSnapshot) {
        val first = photo.frames.first()
        // A stream shot's first frame is its oldest ring frame; the press frame's settings describe the photo and
        // pick the final denoise strength.
        val meta = photo.referenceTimestampNs?.let { ts ->
            photo.frames.firstOrNull { (it.frameMetadata?.sensorTimestampNs ?: it.image.timestamp) == ts }
        } ?: first
        val captureInfo = meta.captureInfo
        val characteristics = meta.characteristics
        val captureResult = meta.captureResult
        if (settings.multipleExposure) {
            handleMultipleExposureFrameCaptured(first.image, captureInfo, settings)
        } else if (photo.state.hdrBracketCapturing) {
            processHdrBracket(
                images = photo.frames.map { it.image },
                captureResults = photo.frames.map { it.captureResult },
                zeroEvFrameCount = photo.frames.size - 2,
                expectedFrameCount = photo.frames.size,
                referenceTimestampNs = photo.referenceTimestampNs,
                zslFramesBeforePress = photo.zslFramesBeforePress,
                captureInfo = captureInfo,
                characteristics = characteristics,
                captureResult = captureResult,
                settings = settings,
            )
        } else if (photo.state.isMultiFrameEnabled) {
            val burstPlanningStartedAtMs = SystemClock.elapsedRealtime()
            val chronologicalFrames = photo.frames.map {
                PendingRawStackFrame(
                    frame = rawStackFrame(it.image, it.captureResult, it.frameMetadata, it.characteristics, it.gyroWindow),
                    captureInfo = it.captureInfo,
                    characteristics = it.characteristics,
                    captureResult = it.captureResult,
                )
            }.sortedBy { it.frame.sensorTimestampNs }
            val rawMaxMode = if (captureInfo.isUltraHighResolutionRaw) MgcRawMaxMode.SABRE else photo.state.hdrPlusMergeMode
            val rawMaxHdrFusionEnabled = photo.state.isHdrPlusBracketExposureEnabled
            val exposurePlan = RawmaxExposurePlanner.plan(
                exposureProducts = chronologicalFrames.map { it.frame.exposureProduct },
                frameRoles = chronologicalFrames.map { it.frame.role },
                enableHdrFusion = rawMaxHdrFusionEnabled,
            )
            val normalFrames = exposurePlan.normalIndices.map(chronologicalFrames::get)
            val auxiliaryIndices = buildList {
                exposurePlan.shortIndex?.let(::add)
                addAll(exposurePlan.longIndices.toList())
            }
            val auxiliaryFrames = auxiliaryIndices.map(chronologicalFrames::get)
            exposurePlan.excludedIndices.forEach { excludedIndex ->
                chronologicalFrames[excludedIndex].frame.image.close()
            }
            val isRawStack = normalFrames.firstOrNull()?.frame?.image?.format
                ?.let(::isRawCaptureFormat) == true
            // Geometry is planned by the Radiance stacker's coarse temporal-flow graph.
            // Running a second exhaustive RAW proxy registration here blocks the
            // post-capture path on CPU and duplicates the GLES registration work.
            // YUV stacks merge onto their first frame, so move the steadiest one there; a stream shot's press frame
            // goes there instead, unless gyro shows one of the two frames just before it is clearly steadier.
            // When the planner dropped the press frame, the newest normal frame at or before it stands in.
            var pressFallback = false
            val pressIndex = photo.referenceTimestampNs?.let { ts ->
                normalFrames.indexOfFirst { it.frame.sensorTimestampNs == ts }.takeIf { it >= 0 }
                    ?: normalFrames.indexOfLast { it.frame.sensorTimestampNs <= ts }.takeIf { it >= 0 }
                        ?.also { pressFallback = true }
                    ?: 0.also { pressFallback = true }
            }
            val pressCandidates = pressIndex?.let { listOf(it, it - 1, it - 2).filter { i -> i >= 0 } }.orEmpty()
            val pressScores = pressCandidates.map { gyroShakeScore(normalFrames[it].frame.gyroWindow) }
            // A press frame without gyro coverage stays the reference.
            val pressReferenceIndex = pressCandidates.getOrNull(
                if (pressScores.firstOrNull() == null) 0
                else steadiestGyroScoreIndex(pressScores, GYRO_REFERENCE_MIN_GAIN, pressCandidates.size),
            )
            val gyroReferenceIndex = when {
                pressReferenceIndex != null -> pressReferenceIndex
                isRawStack -> 0
                else -> steadiestGyroReferenceIndex(normalFrames)
            }
            val orderedNormalFrames = if (gyroReferenceIndex > 0) {
                listOf(normalFrames[gyroReferenceIndex]) +
                    normalFrames.filterIndexed { index, _ -> index != gyroReferenceIndex }
            } else {
                normalFrames
            }
            val orderedFrames = orderedNormalFrames + auxiliaryFrames
            if (!isRawStack) {
                // Same order as the stacker's "YUV stack weight frame N" lines, so shake and lost weight line up.
                PLog.i(
                    TAG,
                    "YUV stack shake in merge order: score=" +
                        orderedFrames.joinToString { f ->
                            gyroShakeScore(f.frame.gyroWindow)?.let { "%.2e".format(it) } ?: "-"
                        },
                )
            }
            val referencePlanLog = when {
                pressReferenceIndex != null -> "${if (pressFallback) "press frame dropped, nearest earlier" else "press"}" +
                    "${if (pressReferenceIndex != pressIndex) "+gyro" else ""}, " +
                    "reference=$pressReferenceIndex (scores ${pressScores.joinToString("/") {
                        it?.let { s -> "%.2e".format(s) } ?: "-"
                    }}), "
                isRawStack -> "deferred_mgc_gles, reference=pending, "
                gyroReferenceIndex > 0 -> "gyro, reference=$gyroReferenceIndex, "
                else -> "chronological, reference=0, "
            }
            PLog.i(
                TAG,
                "RAW burst plan: referenceSource=$referencePlanLog" +
                    "accepted=${orderedFrames.size}, " +
                    "normal=${orderedNormalFrames.size}, " +
                    "short=${if (exposurePlan.shortIndex != null) 1 else 0}, " +
                    "long=${exposurePlan.longIndices.size}, " +
                    "exposureRejected=${exposurePlan.excludedIndices.joinToString()}, " +
                    "geometry=GLES_TEMPORAL_GRAPH, " +
                    "costMs=${SystemClock.elapsedRealtime() - burstPlanningStartedAtMs}",
            )
            val processingFrames = if (isRawStack) {
                orderedFrames
            } else {
                auxiliaryFrames.forEach { it.frame.image.close() }
                if (auxiliaryFrames.isNotEmpty()) {
                    PLog.i(
                        TAG,
                        "Excluded ${auxiliaryFrames.size} short/auxiliary frames from " +
                            "non-RAW multi-frame accumulation",
                    )
                }
                orderedNormalFrames
            }
            val framesToProcess = processingFrames.map { it.frame }
            val rawZslAnchor = photo.rawZslAnchorTimestampNs?.takeIf { isRawStack }?.let { timestampNs ->
                orderedNormalFrames.firstOrNull { it.frame.image.timestamp == timestampNs }
            }
            val firstNormalFrame = orderedNormalFrames.firstOrNull()
            val referenceCaptureInfo = rawZslAnchor?.captureInfo ?: firstNormalFrame?.captureInfo
                ?: captureInfo
            val referenceMetadataFrame = rawZslAnchor?.takeIf { it.captureResult != null }
                ?: firstNormalFrame?.takeIf { it.captureResult != null }
            processStacking(
                frames = framesToProcess,
                captureInfo = referenceCaptureInfo,
                characteristics = if (isRawStack) {
                    referenceMetadataFrame?.characteristics ?: characteristics
                } else {
                    characteristics
                },
                captureResult = referenceMetadataFrame?.captureResult ?: captureResult,
                rawMaxHdrFusionEnabled = rawMaxHdrFusionEnabled,
                rawMaxMode = rawMaxMode,
                zslFramesBeforePress = photo.zslFramesBeforePress,
                settings = settings,
            )
        } else {
            saveImage(first.image, captureInfo, characteristics, captureResult, settings)
        }
    }

    fun captureVideoFrame() {
        val currentState = state.value
        if (currentState.captureMode != CaptureMode.VIDEO || !currentState.videoRecordingState.isRecording) {
            return
        }

        if (userPreferencesRepository.current.saveLocation) {
            val location = locationManager.getCurrentLocation()
            cameraController.setLocation(location?.latitude, location?.longitude)
        } else {
            cameraController.setLocation(null, null)
        }

        val look = currentLutLook.value
        val captureState = state.value
        if (currentState.videoRecordingState.isPaused) {
            val glView = glSurfaceView ?: return
            val frameId = currentFrameId
            val mirror = cameraController.getLensFacing() == CameraCharacteristics.LENS_FACING_FRONT &&
                userPreferencesRepository.current.mirrorFrontCamera
            glView.captureRenderedPreviewFrame { bitmap ->
                contentRepository.recordLutCapture(look.id)
                viewModelScope.launch {
                    saveVideoSnapshot(bitmap, look, frameId, mirror, captureState)
                }.invokeOnCompletion { bitmap.recycle() }
            }
        } else {
            val accepted = cameraController.captureVideoFrame { snapshot ->
                viewModelScope.launch(Dispatchers.IO) {
                    val transform = Matrix().apply {
                        setScale(1f, -1f)
                        postRotate(snapshot.orientationDegrees.toFloat())
                    }
                    val source = snapshot.bitmap
                    val bitmap = Bitmap.createBitmap(source, 0, 0, source.width, source.height, transform, false)
                    if (bitmap !== source) source.recycle()
                    try {
                        saveVideoSnapshot(bitmap, CameraLutLook.None, null, snapshot.isMirrored, captureState)
                    } finally {
                        if (bitmap !== source) bitmap.recycle()
                    }
                }.invokeOnCompletion {
                    if (!snapshot.bitmap.isRecycled) snapshot.bitmap.recycle()
                }
            }
            if (!accepted) return
        }

        if (isShutterSoundEnabled) {
            shutterSoundPlayer.play()
        }
        if (isVibrationEnabled) {
            vibrationHelper.vibrate()
        }
    }

    /**
     * 开始连拍
     */
    fun startContinuousCapture() {
        if (state.value.isRawCaptureEnabled) return
        val settings = snapshotCaptureSettings()
        cameraController.startBurstCapture(settings.preferences.photoCaptureOptions) {
            burstImageCount = 0
            burstPhotoId = UUID.randomUUID().toString()
            burstSettings = settings
            capturePhotoThumbnails(settings)
            if (isShutterSoundEnabled) {
                shutterSoundPlayer.playBurst()
            }
        }
    }

    /**
     * 停止连拍
     */
    fun stopContinuousCapture() {
        if (state.value.isRawCaptureEnabled) return
        cameraController.stopBurstCapture()
        shutterSoundPlayer.stopBurst()
        viewModelScope.launch {
            _imageSavedEvent.emit(burstPhotoId)
        }
    }

    /**
     * 切换摄像头（前后置切换）
     */
    fun switchCamera() {
        heldPreviewFrame = null
        cameraController.switchCamera()
        reopenCamera(
            preserveVideoRecording = true
        )
        zoomRatioByMain = 1f
    }

    /**
     * 切换到指定的镜头类型
     */
    fun switchToLens(cameraId: String) {
        if (isVideoLensLocked()) return
        heldPreviewFrame = null
        val targetCamera = state.value.availableCameras.find { it.cameraId == cameraId }
        syncVendorCaptureSettingsToController()
        cameraController.switchToCameraId(cameraId)
        targetCamera?.let { camera ->
            setZoomRatioForCamera(camera.defaultVisibleZoomRatio(), camera.cameraId)
        }
        reopenCamera(
            preserveVideoRecording = true
        )
    }

    fun switchToLensAndSetZoomRatio(cameraId: String, ratio: Float) {
        if (isVideoLensLocked()) {
            setZoomRatio(ratio)
            return
        }
        syncVendorCaptureSettingsToController()
        cameraController.switchToCameraId(cameraId)
        setZoomRatioForCamera(ratio, cameraId)
        reopenCamera(
            preserveVideoRecording = true
        )
    }

    /**
     * 重新打开相机（切换摄像头后使用）
     */
    private fun reopenCamera(
        preserveVideoRecording: Boolean = false
    ) {
        val texture = currentSurfaceTexture
        if (texture == null) {
            cameraOpenInFlight = false
            return
        }
        requestCameraOpen(texture, preserveVideoRecording)
    }

    /**
     * 获取所有后置摄像头
     */
    fun getBackCameras(): List<CameraInfo> {
        return cameraController.getBackCameras()
    }

    /**
     * 设置曝光补偿
     */
    fun setExposureCompensation(value: Int) {
        updateUserCaptureSettings { setExposureCompensation(value) }
    }

    /**
     * 设置 ISO
     */
    fun setIso(value: Int) {
        updateUserCaptureSettings { setIso(value) }
    }

    /**
     * 设置快门速度
     */
    fun setShutterSpeed(value: Long) {
        updateUserCaptureSettings { setShutterSpeed(value) }
    }

    fun setPhysicalAperture(value: Float) {
        cameraController.setPhysicalAperture(value)
    }

    fun setPhysicalApertureAuto(enabled: Boolean) {
        cameraController.setPhysicalApertureAuto(enabled)
    }

    /**
     * 设置计算光圈 (等效虚化)
     */
    fun setAperture(value: Float) {
        cameraController.setAperture(value)
        glSurfaceView?.setPortraitAperture(value)
    }

    /** Portrait's starting aperture: the default virtual aperture, or f/2 while that is off. */
    fun resetPortraitAperture() {
        val aperture = userPreferencesRepository.current.defaultVirtualAperture
        setAperture(if (aperture > 0f) aperture else PORTRAIT_DEFAULT_APERTURE)
    }

    /**
     * 设置是否开启虚拟光圈 (等效虚化控制)
     */
    fun setVirtualApertureAuto(enabled: Boolean) {
        cameraController.setVirtualApertureEnabled(enabled)
    }

    fun setAutoFocus(auto: Boolean) {
        updateUserCaptureSettings { setAutoFocus(auto) }
    }

    fun setFocusDistance(distance: Float) {
        updateUserCaptureSettings {
            if (state.value.isAutoFocus) setAutoFocus(false)
            setFocusDistance(distance)
        }
    }

    fun setHyperfocalFocusEnabled(enabled: Boolean) {
        updateUserCaptureSettings { setHyperfocalFocusEnabled(enabled) }
    }

    private fun updateUserCaptureSettings(update: Camera2Controller.() -> Unit) {
        cameraController.updateUserCaptureSettings(update) { settings ->
            viewModelScope.launch {
                userPreferencesRepository.update {
                    if (retainCaptureSettings) customCaptureSettings = settings
                }
            }
        }
    }

    fun setRetainCaptureSettings(enabled: Boolean) {
        cameraController.setCaptureSettingsRetention(enabled) { settings ->
            // 开关与快照同一次写入；关闭时一并清除已保存的参数
            viewModelScope.launch {
                userPreferencesRepository.update {
                    retainCaptureSettings = enabled
                    customCaptureSettings = settings.takeIf { enabled }
                }
            }
        }
    }

    /**
     * 设置变焦倍数
     */
    fun setZoomRatio(ratio: Float) {
        zoomRatioByMain = ratio
        val cameraInfo = state.value.getCurrentCameraInfo()
        setCameraControllerZoomRatio(ratio, cameraInfo)
    }

    private fun setZoomRatioForCamera(ratio: Float, cameraId: String) {
        zoomRatioByMain = ratio
        val cameraInfo = state.value.availableCameras.find { it.cameraId == cameraId }
        setCameraControllerZoomRatio(ratio, cameraInfo)
    }

    private fun setCameraControllerZoomRatio(ratio: Float, cameraInfo: CameraInfo?) {
        val displayIntrinsicZoomRatio = cameraInfo?.displayIntrinsicZoomRatio?.takeIf { it > 0f } ?: 1.0f
        cameraController.setZoomRatio(ratio / displayIntrinsicZoomRatio)
    }

    private fun CameraInfo.defaultVisibleZoomRatio(): Float {
        return displayIntrinsicZoomRatio.takeIf { it > 0f }
            ?: intrinsicZoomRatio.takeIf { it > 0f }
            ?: 1f
    }

    private fun syncVendorCaptureSettingsToController() {
        val settings = userPreferencesRepository.current.vendorCaptureSettingsByLens
        if (cameraController.state.value.vendorCaptureSettingsByLens != settings) {
            cameraController.setVendorCaptureSettingsByLens(settings)
        }
        val customSettings = userPreferencesRepository.current.customVendorKeySettings
        if (cameraController.state.value.customVendorKeySettings != customSettings) {
            cameraController.setCustomVendorKeySettings(customSettings)
        }
    }

    /**
     * 设置画面比例
     */
    fun setAspectRatio(ratio: AspectRatio) {
        heldPreviewFrame = null
        viewModelScope.launch {
            applyCameraFeatureUpdate(
                CameraFeatureUpdate(aspectRatio = SettingValue(ratio))
            )
        }
    }

    /** False when [ratio] keeps the open session's stream sizes: then only the crop changes, with no restart. */
    fun aspectRatioChangeRestartsCamera(ratio: AspectRatio): Boolean =
        ratio != state.value.aspectRatio && cameraController.aspectRatioChangeNeedsReopen(ratio)

    fun setTopSheetAspectRatios(ratios: List<AspectRatio>) {
        val sanitizedRatios = AspectRatio.sanitizeTopSheetRatios(ratios)
        if (state.value.aspectRatio !in sanitizedRatios) {
            setAspectRatio(sanitizedRatios.first())
        }
        viewModelScope.launch {
            userPreferencesRepository.update { topSheetAspectRatios = sanitizedRatios }
        }
    }

    fun addCustomAspectRatio(widthRatio: Int, heightRatio: Int) {
        val ratio = AspectRatio.custom(widthRatio, heightRatio)
        val customRatios = AspectRatio.sanitizeCustomRatios(userPreferencesRepository.current.customAspectRatios + ratio)
        viewModelScope.launch {
            userPreferencesRepository.update { customAspectRatios = customRatios }
            val selectedRatios = AspectRatio.sanitizeTopSheetRatios(userPreferencesRepository.current.topSheetAspectRatios + ratio)
            userPreferencesRepository.update { topSheetAspectRatios = selectedRatios }
        }
    }

    fun deleteCustomAspectRatio(ratio: AspectRatio) {
        val customRatios = userPreferencesRepository.current.customAspectRatios.filterNot { it.name == ratio.name }
        val selectedRatios = userPreferencesRepository.current.topSheetAspectRatios.filterNot { it.name == ratio.name }
        if (state.value.aspectRatio.name == ratio.name) {
            setAspectRatio(AspectRatio.RATIO_4_3)
        }
        viewModelScope.launch {
            userPreferencesRepository.update { customAspectRatios = customRatios }
            userPreferencesRepository.update { topSheetAspectRatios = selectedRatios }
        }
    }

    fun setCaptureMode(mode: CaptureMode) {
        setShootingMode(mode, useRaw = null)
    }

    /**
     * Applies the base capture mode and its RAW output together before reopening the camera.
     */
    fun setShootingMode(mode: CaptureMode, useRaw: Boolean?, ultraHighResolution: Boolean = false) {
        val current = state.value
        if (!current.canSwitchShootingMode()) return
        if (ultraHighResolution && (mode != CaptureMode.PHOTO || !current.ultraHighResolutionSupported)) return
        shootingModeSwitchJob?.cancel()
        val standardRaw = useRaw.takeUnless { ultraHighResolution }
        val rawNeedsUpdate = standardRaw != null &&
            (current.useRaw != standardRaw || userPreferencesRepository.current.useRaw != standardRaw)
        if (current.captureMode == mode && current.ultraHighResolutionEnabled == ultraHighResolution && !rawNeedsUpdate) return
        heldPreviewFrame = null

        shootingModeSwitchJob = viewModelScope.launch {
            cameraLookMutex.withLock {
                applyCameraFeatureUpdate(
                    CameraFeatureUpdate(
                        captureMode = SettingValue(mode),
                        ultraHighResolution = ultraHighResolution,
                        useRaw = standardRaw?.let(::SettingValue),
                    )
                )
            }
        }
    }

    fun setVideoResolution(resolution: VideoResolutionPreset) {
        // 960 fps slow motion exists at 720p only: another resolution turns it off (the screen says so).
        if (state.value.slowMotion.enabled && resolution != VideoResolutionPreset.HD_720P) {
            cameraController.setSlowMotionEnabled(false, becauseOfResolution = true)
        }
        cameraController.setVideoResolution(resolution)
        val resolvedConfig = state.value.videoConfig
        reopenCamera()
        viewModelScope.launch {
            userPreferencesRepository.update {
                videoStabilizationMode = resolvedConfig.stabilizationMode
                videoResolution = resolvedConfig.resolution
                videoFps = resolvedConfig.fps
            }
        }
    }

    fun setVideoFps(fps: VideoFpsPreset) {
        cameraController.setVideoFps(fps)
        val resolvedConfig = state.value.videoConfig
        reopenCamera()
        viewModelScope.launch {
            userPreferencesRepository.update {
                videoStabilizationMode = resolvedConfig.stabilizationMode
                videoResolution = resolvedConfig.resolution
                videoFps = resolvedConfig.fps
            }
        }
    }

    fun setVideoAspectRatio(aspectRatio: VideoAspectRatio) {
        cameraController.setVideoAspectRatio(aspectRatio)
        reopenCamera()
        viewModelScope.launch {
            userPreferencesRepository.update { videoAspectRatio = aspectRatio }
        }
    }

    fun setVideoStabilizationMode(mode: com.hinnka.mycamera.video.VideoStabilizationMode) {
        if (state.value.videoRecordingState.isRecording || state.value.videoRecordingState.isProcessing) return
        val previousConfig = state.value.videoConfig
        cameraController.setVideoStabilizationMode(mode)
        val resolvedConfig = state.value.videoConfig
        if (state.value.captureMode == CaptureMode.VIDEO &&
            (previousConfig.resolution != resolvedConfig.resolution ||
                previousConfig.fps != resolvedConfig.fps ||
                cameraController.sonyRouteChanges(previousConfig, resolvedConfig))
        ) {
            reopenCamera()
        }
        viewModelScope.launch {
            userPreferencesRepository.update { videoStabilizationMode = mode }
        }
    }

    fun setPhotoPreviewStabilizationEnabled(enabled: Boolean) {
        cameraController.setPhotoPreviewStabilizationEnabled(enabled)
        val resolvedEnabled = state.value.photoPreviewStabilizationEnabled
        viewModelScope.launch {
            userPreferencesRepository.update { photoPreviewStabilizationEnabled = resolvedEnabled }
        }
    }

    fun setPhotoResolutionCapMp(megapixels: Int) {
        cameraController.setPhotoResolutionCapMp(megapixels)
        viewModelScope.launch {
            userPreferencesRepository.update { photoResolutionCapMp = megapixels }
        }
    }

    fun setFrontPhotoResolutionCapMp(megapixels: Int) {
        cameraController.setFrontPhotoResolutionCapMp(megapixels)
        viewModelScope.launch {
            userPreferencesRepository.update { frontPhotoResolutionCapMp = megapixels }
        }
    }

    fun setFrontAccurateColour(enabled: Boolean) {
        cameraController.setFrontAccurateColour(enabled)
        viewModelScope.launch {
            userPreferencesRepository.update { frontAccurateColour = enabled }
        }
    }

    fun setOppoSuperStabilizationEnabled(enabled: Boolean) {
        if (state.value.videoRecordingState.isRecording || state.value.videoRecordingState.isProcessing) return
        viewModelScope.launch {
            userPreferencesRepository.update { oppoSuperStabilizationEnabled = enabled }
        }
    }

    fun setVideoEnhancedStabilizationStrength(strength: Float) {
        cameraController.setVideoEnhancedStabilizationStrength(strength)
        viewModelScope.launch {
            userPreferencesRepository.update { videoEnhancedStabilizationStrength = strength }
        }
    }

    fun setVideoEnhancedStabilizationLookahead(lookahead: Int) {
        cameraController.setVideoEnhancedStabilizationLookahead(lookahead)
        viewModelScope.launch {
            userPreferencesRepository.update { videoEnhancedStabilizationLookahead = lookahead }
        }
    }

    fun setExternalLensStabilizationConfig(config: ExternalLensStabilizationConfig) {
        val normalized = config.normalized()
        cameraController.setExternalLensStabilizationConfig(normalized)
        viewModelScope.launch {
            userPreferencesRepository.update { externalLensStabilizationConfig = normalized }
        }
    }

    fun setVideoLogProfile(logProfile: VideoLogProfile) {
        cameraController.setVideoLogProfile(logProfile)
        reopenCamera()
        viewModelScope.launch {
            userPreferencesRepository.update { videoLogProfile = logProfile }
        }
        validateAndCancelNonMatchingVideoLut(logProfile)
    }

    fun setVideoLogLutMode(mode: VideoLogLutMode) {
        if (state.value.videoRecordingState.isRecording || state.value.videoRecordingState.isProcessing) return
        cameraController.setVideoLogLutMode(mode)
        viewModelScope.launch { userPreferencesRepository.update { videoLogLutMode = mode } }
    }

    /**
     * 验证并取消选择非匹配的视频 LUT
     * 如果当前处于视频模式且启用了 Log，若当前选中的 LUT 与 Log 格式不匹配，则取消该 LUT
     */
    private fun validateAndCancelNonMatchingVideoLut(logProfile: VideoLogProfile) {
        val look = currentLutLook.value
        val lutConfig = look.config ?: return
        if (logProfile != VideoLogProfile.OFF && !logProfile.matchesLut(lutConfig.curve, lutConfig.colorSpace)) {
            PLog.d(TAG, "Cancelling active LUT [${lutConfig.title}] because it does not match video log profile [${logProfile.name}] colorSpace/curve")
            if (look.id == lutLookSelection.value.lutId) applyLut(CameraLookSelection.None)
            else publishLutLook(CameraLutLook.None)
        }
    }

    fun setVideoBitrate(bitrate: VideoBitratePreset) {
        cameraController.setVideoBitrate(bitrate)
        reopenCamera()
        viewModelScope.launch {
            userPreferencesRepository.update { videoBitrate = bitrate }
        }
    }

    fun setVideoRecordingPath(recordingPath: VideoRecordingPath, treeUri: String? = null) {
        cameraController.setVideoRecordingPath(recordingPath, treeUri)
        viewModelScope.launch {
            userPreferencesRepository.update {
                videoRecordingPath = recordingPath
                videoRecordingTreeUri = treeUri.takeIf { recordingPath == VideoRecordingPath.EXTERNAL_TREE }
            }
        }
    }

    fun setPhotoSavePath(savePath: PhotoSavePath, treeUri: String? = null) {
        viewModelScope.launch {
            userPreferencesRepository.update {
                photoSavePath = savePath
                photoSaveTreeUri = treeUri.takeIf { savePath == PhotoSavePath.EXTERNAL_TREE }
            }
        }
    }

    /**
     * 点击对焦
     */
    fun focusOnPoint(x: Float, y: Float, viewWidth: Int, viewHeight: Int) {
        // Eye focus owns the AF regions while it is on, so taps focus as before.
        val eyeFocusOn = userPreferencesRepository.current.eyeFocusEnabled && isEyeFocusRuntimeAvailable
        cameraController.focusOnPoint(x, y, viewWidth, viewHeight, allowSubject = !eyeFocusOn)
    }

    val subjectOverlay get() = cameraController.subjectOverlay

    fun moveMeteringPoint(x: Float, y: Float, viewAspectRatio: Float) {
        cameraController.moveMeteringPoint(x, y, viewAspectRatio)
    }

    fun moveFocusPoint(x: Float, y: Float, viewAspectRatio: Float, finished: Boolean) {
        cameraController.moveFocusPoint(x, y, viewAspectRatio, finished)
    }

    fun mergeMeteringPoint() {
        cameraController.mergeMeteringPoint()
    }

    fun unlockFocus() {
        cameraController.unlockFocus()
    }

    // Camera key half press, like a camera's shutter button: focus once and hold it until the key is let go.
    private var shutterKeyFocusHeld = false
    private var shutterKeyOwnsFocusLock = false

    fun onShutterKeyHalfPress() {
        val s = state.value
        if (shutterKeyFocusHeld || !s.isPreviewActive || !s.isAutoFocus || s.isCapturing) return
        shutterKeyFocusHeld = true
        val point = s.focusPoint
        val subject = cameraController.subjectOverlay.value
        when {
            // The tracked object: the controller locks focus on it in setShutterKeyHold.
            subject.tracking -> {
                Log.i(SonySubjectKeys.LOG_TAG, "half-press: object")
                shutterKeyOwnsFocusLock = false
            }
            // A point the user tapped holds, as a camera's focus area does.
            point != null && s.focusPointSource == FocusPointSource.MANUAL -> {
                Log.i(SonySubjectKeys.LOG_TAG, "half-press: tap point")
                // As a camera's half-press does, try again where the last attempt missed.
                if (s.focusSuccess == false) cameraController.refocusTapPoint()
                shutterKeyOwnsFocusLock = false
            }
            point != null && s.focusPointSource == FocusPointSource.EYE -> {
                cameraController.focusOnNormalizedPoint(point.first, point.second, FocusPointSource.EYE, lockFocus = true)
                shutterKeyOwnsFocusLock = true
            }
            // The main face: locked in setShutterKeyHold, with no centre mark.
            subject.mainFace >= 0 -> {
                Log.i(SonySubjectKeys.LOG_TAG, "half-press: face")
                shutterKeyOwnsFocusLock = false
            }
            else -> {
                // A face found now, else the centre as before.
                cameraController.setShutterKeyHold(true)
                cameraController.halfPressFindFace()
                shutterKeyOwnsFocusLock = true
                return
            }
        }
        cameraController.setShutterKeyHold(true)
    }

    fun onShutterKeyHalfRelease() {
        if (!shutterKeyFocusHeld) return
        shutterKeyFocusHeld = false
        cameraController.setShutterKeyHold(false)
        if (shutterKeyOwnsFocusLock) {
            shutterKeyOwnsFocusLock = false
            unlockFocus()
        }
    }

    fun onShutterKeyFullPress() {
        if (!state.value.isPreviewActive) return
        // During a slow-motion recording the camera key fires the burst; the on-screen shutter stops the recording.
        if (state.value.slowMotion.active) cameraController.triggerSlowMotion() else capture()
    }

    fun triggerSlowMotion() = cameraController.triggerSlowMotion()

    /** Slow motion is 720p: switching it on switches the resolution to 720p first. */
    fun setSlowMotionEnabled(enabled: Boolean) {
        if (enabled && state.value.videoConfig.resolution != VideoResolutionPreset.HD_720P) {
            if (VideoResolutionPreset.HD_720P !in state.value.videoCapabilities.availableResolutions) return
            setVideoResolution(VideoResolutionPreset.HD_720P)
        }
        // slow motion records its ordinary part through the camera's own route
        if (enabled && state.value.videoConfig.fps in state.value.videoCapabilities.sonyRouteFps) {
            setVideoFps(VideoFpsPreset.FPS_30)
        }
        cameraController.setSlowMotionEnabled(enabled)
    }

    /** Flash for another app's photo: off or on, no torch. */
    fun setQuickFlash(on: Boolean) {
        cameraController.setFlashMode(if (on) 1 else 0)
    }

    fun toggleFlash() {
        // The screen has no torch: on the front camera Flash is just off or on.
        val front = state.value.getCurrentCameraInfo()?.lensType == LensType.FRONT
        cameraController.setFlashMode(
            when (state.value.flashMode) {
                0 -> 1
                1 -> if (front) 0 else 2
                else -> 0
            }
        )
    }

    /**
     * 设置曝光自动模式
     */
    fun setAutoExposure(enabled: Boolean) {
        updateUserCaptureSettings { setAutoExposure(enabled) }
    }

    /**
     * 设置 ISO 自动模式
     */
    fun setIsoAuto(enabled: Boolean) {
        updateUserCaptureSettings { setIsoAuto(enabled) }
    }

    /**
     * 设置快门自动模式
     */
    fun setShutterSpeedAuto(enabled: Boolean) {
        updateUserCaptureSettings { setShutterSpeedAuto(enabled) }
    }

    /**
     * 设置白平衡模式
     */
    fun setAwbMode(mode: Int) {
        updateUserCaptureSettings { setAwbMode(mode) }
    }

    /**
     * 设置白平衡色温
     */
    fun setAwbTemperature(kelvin: Int) {
        updateUserCaptureSettings { setAwbTemperature(kelvin) }
    }

    fun setMeteringMode(mode: MeteringMode) {
        cameraController.setMeteringMode(mode)
        viewModelScope.launch {
            userPreferencesRepository.update { meteringMode = mode }
        }
    }

    // ==================== 计费相关方法 ====================

    /**
     * 发起购买
     */
    fun purchase(activity: android.app.Activity) {
        billingManager.purchase(activity)
    }

    // ==================== 自定义导入相关方法 ====================

    /**
     * 获取自定义导入管理器
     */
    fun getCustomImportManager() = contentRepository.getCustomImportManager()

    /**
     * 刷新自定义内容（在导入新的LUT或边框后调用）
     * StateFlow 会自动通知订阅者更新
     */
    fun refreshCustomContent() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                // 重新初始化内容仓库
                // StateFlow 会自动更新 availableLutList 和 availableFrameList
                contentRepository.refreshCustomContent()
            }
            PLog.d(TAG, "Custom content refreshed via ContentRepository")
        }
    }

    /**
     * 复制 LUT
     */
    fun copyLut(lut: LutInfo, copyName: String) {
        viewModelScope.launch {
            val newLutId = withContext(Dispatchers.IO) {
                contentRepository.getCustomImportManager().copyLut(lut, copyName)
            }
            if (newLutId != null) {
                withContext(Dispatchers.IO) {
                    // 同时复制色彩配方
                    val params = contentRepository.lutManager.loadColorRecipeParams(lut.id)
                    contentRepository.lutManager.saveColorRecipeParams(newLutId, params)

                    // 更新排序顺序：放在原版下面
                    val currentOrder = userPreferencesRepository.userPreferences.first().filterOrder.toMutableList()
                    if (currentOrder.isEmpty()) {
                        // 如果当前没有排序，则从当前列表初始化并插入
                        val allIds = availableLutList.map { it.id }.toMutableList()
                        val index = allIds.indexOf(lut.id)
                        if (index != -1) {
                            allIds.add(index + 1, newLutId)
                        } else {
                            allIds.add(newLutId)
                        }
                        userPreferencesRepository.update { filterOrder = allIds }
                    } else {
                        val index = currentOrder.indexOf(lut.id)
                        if (index != -1) {
                            currentOrder.add(index + 1, newLutId)
                        } else {
                            currentOrder.add(newLutId)
                        }
                        userPreferencesRepository.update { filterOrder = currentOrder }
                    }

                    // 刷新列表
                    contentRepository.refreshCustomContent()
                }
            }
        }
    }

    /**
     * 获取滤镜排序顺序
     */

    /**
     * 获取边框排序顺序
     */

    /**
     * 获取分类排序顺序
     */

    private val _lutSelectorMode = MutableStateFlow(LutSelectorMode.Style)
    val lutSelectorMode: StateFlow<LutSelectorMode> = _lutSelectorMode.asStateFlow()
    private var lutSelectorModeSelectionGeneration = 0

    init {
        val initializationGeneration = lutSelectorModeSelectionGeneration
        viewModelScope.launch {
            val persistedMode = userPreferencesRepository.userPreferences.first().lutSelectorMode
            if (lutSelectorModeSelectionGeneration == initializationGeneration) {
                _lutSelectorMode.value = persistedMode
            }
        }
    }

    /**
     * 保存分类排序顺序
     */
    fun saveCategoryOrder(order: List<String>) =
        viewModelScope.launch {
            userPreferencesRepository.update { categoryOrder = order }
        }

    suspend fun retainLutCategories(categories: List<String>) {
        userPreferencesRepository.update {
            categoryOrder = (categoryOrder + categories).filter { it.isNotBlank() }.distinct()
        }
    }

    fun setLutSelectorMode(mode: LutSelectorMode) {
        if (_lutSelectorMode.value == mode) return
        lutSelectorModeSelectionGeneration++
        _lutSelectorMode.value = mode
        viewModelScope.launch {
            userPreferencesRepository.update { lutSelectorMode = mode }
        }
    }

    // ==================== LUT 相关方法 ====================

    /**
     * 设置当前 LUT
     */
    fun setLut(lutId: String?) {
        selectLut(lutId, videoSlot = null)
    }

    private fun canSelectLut(lutId: String): Boolean {
        val cameraState = state.value
        val profile = cameraState.videoConfig.logProfile
        if (cameraState.captureMode != CaptureMode.VIDEO || !profile.isEnabled || lutId == "none") return true
        val info = contentRepository.lutManager.getLutInfo(lutId) ?: return true
        return profile.matchesLut(info.inputCurve, info.inputColorSpace)
    }

    private var lutIntensitySaveJob: Job? = null

    fun updateLutIntensity(intensity: Float) {
        val look = currentLutLook.value
        val selection = lutLookSelection.value
        if (selection.presetRecipe != null || look.fromPreset || look.id == "none" || look.id != selection.lutId) return
        val updated = look.recipe.copy(lutIntensity = RecipeParam.LUT_INTENSITY.clamp(intensity))
        lutIntensitySaveJob?.cancel()
        lutIntensitySaveJob = viewModelScope.launch {
            delay(200)
            contentRepository.lutManager.saveColorRecipeParams(look.id, updated)
        }
    }

    fun setPhotoLut(lutId: String?) {
        selectLut(lutId, videoSlot = false)
    }

    fun setVideoLut(lutId: String?) {
        selectLut(lutId, videoSlot = true)
    }

    private fun selectLut(lutId: String?, videoSlot: Boolean?) {
        val selection = CameraLookSelection(CameraPreset.normalizeLutId(lutId) ?: "none")
        viewModelScope.launch {
            cameraLookMutex.withLock {
                val prefs = userPreferencesRepository.latest()
                val activeVideoSlot = state.value.captureMode == CaptureMode.VIDEO && prefs.separateVideoLutEnabled
                val useVideoSlot = videoSlot ?: activeVideoSlot
                if (useVideoSlot == activeVideoSlot) {
                    if (videoSlot == null && !canSelectLut(selection.lutId)) return@withLock
                    applyLut(selection)
                }
                userPreferencesRepository.update {
                    if (useVideoSlot) videoLutId = selection.lutId else this.lutId = selection.lutId
                }
                if (!useVideoSlot) PhotonLookContract.notifyLookChanged(getApplication<Application>())
            }
        }
    }

    fun setSeparateVideoLutEnabled(enabled: Boolean) {
        viewModelScope.launch {
            cameraLookMutex.withLock {
                val prefs = userPreferencesRepository.latest()
                if (prefs.separateVideoLutEnabled == enabled) return@withLock
                val initialVideoLutId = prefs.lutId ?: lutLookSelection.value.lutId
                userPreferencesRepository.update {
                    separateVideoLutEnabled = enabled
                    if (enabled && videoLutId == null) videoLutId = initialVideoLutId
                }
                if (state.value.captureMode == CaptureMode.VIDEO) {
                    resolveLookForMode(userPreferencesRepository.latest(), CaptureMode.VIDEO)?.let(::applyLut)
                }
            }
        }
    }

    // The sideways swipe on the picture steps through the favourites; with fewer than two, through every look.
    private val swipeLutList: List<LutInfo>
        get() = selectableLutList.let { all -> all.filter { it.isFavorite }.takeIf { it.size >= 2 } ?: all }
    private fun resolveLookForMode(preferences: UserPreferences, mode: CaptureMode): CameraLookSelection? {
        val lutManager = contentRepository.lutManager
        val photoLutId = preferences.lutId?.takeIf { it == "none" || lutManager.getLutInfo(it) != null }
        val videoLutId = preferences.videoLutId?.takeIf { it == "none" || lutManager.getLutInfo(it) != null }
        val lutId = resolveLutIdForCaptureMode(
            photoLutId = photoLutId,
            videoLutId = videoLutId,
            separateVideoLutEnabled = preferences.separateVideoLutEnabled,
            captureMode = mode,
            defaultLutId = lutManager.getAvailableLuts().firstOrNull { it.isDefault }?.id,
        ) ?: return null
        val presetRecipe = if (mode == CaptureMode.VIDEO && preferences.separateVideoLutEnabled && videoLutId != null) {
            preferences.videoPresetRecipe
        } else if (photoLutId != null) {
            preferences.photoPresetRecipe
        } else {
            null
        }
        return CameraLookSelection(lutId, presetRecipe)
    }

    private fun applyLut(request: CameraLookSelection): Job? {
        lutLoadJob?.cancel()
        val selection = request.takeIf { canSelectLut(it.lutId) } ?: CameraLookSelection.None
        val lutId = selection.lutId
        val presetRecipe = selection.presetRecipe
        _lutLookSelection.value = selection

        val currentState = state.value
        if (currentState.captureMode == CaptureMode.VIDEO && lutId != "none") {
            validateAndCancelNonMatchingVideoLut(currentState.videoConfig.logProfile)
            if (lutLookSelection.value.lutId != lutId) return null
        }
        val loadJob = viewModelScope.launch {
            val loadedLut = lutId.takeUnless { it == "none" }?.let { id ->
                withContext(Dispatchers.IO) { contentRepository.lutManager.loadLut(id) }
            }
            fun publishRecipe(recipe: ColorRecipeParams) {
                val activeState = state.value
                val profile = activeState.videoConfig.logProfile
                if (activeState.captureMode == CaptureMode.VIDEO && profile.isEnabled && loadedLut != null &&
                    !profile.matchesLut(loadedLut.curve, loadedLut.colorSpace)
                ) {
                    PLog.d(TAG, "Deselecting newly selected LUT [${loadedLut.title}] because it does not match video log profile [${profile.name}] colorSpace/curve")
                    applyLut(CameraLookSelection.None)
                    return
                }
                publishLutLook(CameraLutLook(lutId, loadedLut, recipe, presetRecipe != null))
            }
            if (presetRecipe != null) {
                publishRecipe(presetRecipe)
            } else {
                contentRepository.lutManager.getColorRecipeParams(lutId).collect(::publishRecipe)
            }
        }.also { lutLoadJob = it }
        // Only a preset load completes. The global recipe is observed until the selection changes.
        return loadJob.takeIf { presetRecipe != null }
    }

    private fun publishLutLook(look: CameraLutLook) {
        _currentLutLook.value = look
        cameraController.setLogLutActive(look.config?.curve?.isLog == true)
        cameraController.setLutEnabled(look.config != null)
    }

    /**
     * 预览下一个滤镜（不切换）
     */
    fun peekNextLut(): LutInfo? {
        val luts = swipeLutList
        if (luts.isEmpty()) return null
        val currentIndex = luts.indexOfFirst { it.id == lutLookSelection.value.lutId }
        val nextIndex = if (currentIndex == -1 || currentIndex == luts.size - 1) 0 else currentIndex + 1
        return luts[nextIndex]
    }

    /**
     * 预览上一个滤镜（不切换）
     */
    fun peekPreviousLut(): LutInfo? {
        val luts = swipeLutList
        if (luts.isEmpty()) return null
        val currentIndex = luts.indexOfFirst { it.id == lutLookSelection.value.lutId }
        val prevIndex = if (currentIndex <= 0) luts.size - 1 else currentIndex - 1
        return luts[prevIndex]
    }

    /**
     * 切换到下一个滤镜
     */
    fun switchToNextLut(): LutInfo? {
        val nextLut = peekNextLut() ?: return null
        setLut(nextLut.id)
        vibrationHelper.vibrate(VibrationHelper.LIGHT_TICK_MS)
        return nextLut
    }

    /**
     * 切换到上一个滤镜
     */
    fun switchToPreviousLut(): LutInfo? {
        val previousLut = peekPreviousLut() ?: return null
        setLut(previousLut.id)
        vibrationHelper.vibrate(VibrationHelper.LIGHT_TICK_MS)
        return previousLut
    }

    fun updateLut(reload: Boolean = false) {
        viewModelScope.launch {
            cameraLookMutex.withLock {
                val preferences = userPreferencesRepository.userPreferences.first()
                val look = resolveLookForMode(preferences, state.value.captureMode) ?: return@withLock
                if (reload || lutLookSelection.value != look) {
                    applyLut(look)
                }
            }
        }
    }

    fun setLocationTrackingForeground(foreground: Boolean) {
        locationTrackingForeground = foreground
        applyLocationTracking(userPreferencesRepository.current.saveLocation)
    }

    private fun applyLocationTracking(saveLocation: Boolean) {
        if (locationTrackingForeground && saveLocation) {
            locationManager.startUpdates()
        } else {
            locationManager.stopUpdates()
        }
    }

    fun setUseP3ColorSpace(enabled: Boolean) {
        cameraController.setUseP3ColorSpace(enabled)
        userPreferencesRepository.updateAsync { useP3ColorSpace = enabled }
        reopenCamera()
    }

    /**
     * 获取 LUT 信息
     */
    fun getLutInfo(id: String): LutInfo? {
        return contentRepository.lutManager.getLutInfo(id)
    }

    private fun capturePhotoThumbnails(settings: CaptureSettingsSnapshot) {
        val glView = glSurfaceView ?: run {
            previewThumbnail = null
            return
        }
        val rotation = capturePreviewThumbnailRotation()
        glView.capturePhotoPreviewFrames(
            onDisplayCaptured = { bitmap ->
                val thumbnail = rotatePreviewBitmapForCapture(bitmap, rotation)
                settings.displayThumbnail = thumbnail
                GalleryManager.updateProcessingThumbnail(settings.photoId, thumbnail)
                publishCapturedThumbnail(settings)
            },
            onOriginalCaptured = { bitmap ->
                val thumbnail = rotatePreviewBitmapForCapture(bitmap, rotation)
                settings.originalThumbnail = thumbnail
                previewThumbnail = thumbnail
                if (com.hinnka.mycamera.BuildConfig.DEBUG &&
                    com.hinnka.mycamera.utils.SystemPropertiesUtil.get("debug.lilac.previewcolour.keep")?.trim() == "on"
                ) {
                    // Pairs the plain viewfinder frame with the still's uncorrected.jpg (debug.lilac.castfix.keep).
                    val dir = File(getApplication<Application>().getExternalFilesDir(null), "previewcolour").apply { mkdirs() }
                    val copy = thumbnail.copy(Bitmap.Config.ARGB_8888, false)
                    viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching {
                            File(dir, "${settings.photoId}.png").outputStream().use {
                                copy.compress(Bitmap.CompressFormat.PNG, 100, it)
                            }
                        }.onFailure { PLog.w(TAG, "preview colour keep failed", it) }
                        copy.recycle()
                    }
                }
            },
        )
    }

    /**
     * 从相机捕获预览帧并生成所有 LUT 的预览图
     */
    fun clearLookThumbnails() {
        ++thumbnailGeneration
        previewThumbnail = null
        presetThumbnailInput = null
    }

    fun generateThumbnail(onGenerated: ((Bitmap?) -> Unit)? = null) {
        clearLookThumbnails()
        val generation = thumbnailGeneration
        val glView = glSurfaceView
        if (glView == null) {
            onGenerated?.invoke(null)
            return
        }
        val cameraState = state.value
        val prefs = userPreferencesRepository.current
        val professional = cameraState.isRawCaptureEnabled && !prefs.phantomMode
        val lensId = cameraState.currentCameraId
        val thumbnailRotation = capturePreviewThumbnailRotation()
        cameraController.captureEnginePreviewSource { cameraSource ->
            glView.captureOriginalPreviewFrame { bitmap, raw ->
                viewModelScope.launch {
                    if (generation != thumbnailGeneration) {
                        bitmap.recycle()
                        onGenerated?.invoke(null)
                        return@launch
                    }
                    val thumbnail = rotatePreviewBitmapForCapture(bitmap, thumbnailRotation)
                    previewThumbnail = thumbnail
                    presetThumbnailInput = com.hinnka.mycamera.lut.PresetThumbnailInput(
                        bitmap = thumbnail,
                        professional = professional,
                        camera = cameraSource,
                        lensId = lensId,
                        filmTunings = prefs.rawSpectralFilmTuningsByStock.toMap(),
                        tone = resolveCaptureRawToneMappingParameters(
                            prefs, lensId, cameraState.getCurrentCameraInfo()?.sensorSizeGroup,
                        ),
                        raw = raw,
                        displayRotation = thumbnailRotation,
                    )
                    onGenerated?.invoke(thumbnail)
                }
            }
        }
    }

    /**
     * Clockwise turn that stands faces in the viewfinder frame upright: the phone's rotation, for the back
     * and the front camera alike (on the XZ1 Compact the opposite turn lost the face on the front camera).
     */
    private fun previewFaceUprightRotation(): Int =
        Math.floorMod(OrientationObserver.captureRotationDegrees.toInt(), 360)

    /**
     * The preview frame has already been turned upright for the screen by the SurfaceTexture transform (front
     * mirroring included), so the phone's rotation stands it upright for both lenses, as for video and Live Photo.
     * Reversing it for the front camera turned landscape front thumbnails upside down.
     */
    private fun capturePreviewThumbnailRotation(): Float {
        val baseRotation = OrientationObserver.captureRotationDegrees.toInt()
        val currentCameraId = cameraController.getCurrentCameraId()
        val orientationOffset = userPreferences.value.cameraOrientationOffsets[currentCameraId] ?: 0
        return ((baseRotation + orientationOffset) % 360).toFloat()
    }

    private fun rotatePreviewBitmapForCapture(bitmap: Bitmap, rotationDegrees: Float): Bitmap {
        if (rotationDegrees == 0f) {
            return bitmap
        }
        val sourceWidth = bitmap.width
        val sourceHeight = bitmap.height
        val rotated = BitmapUtils.rotate(bitmap, rotationDegrees)
        PLog.d(
            TAG,
            "Preview bitmap rotated for capture: ${sourceWidth}x${sourceHeight}, rotation=$rotationDegrees"
        )
        return rotated
    }

    suspend fun applyCaptureLook(bitmap: Bitmap, metadata: MediaMetadata): Bitmap = withContext(Dispatchers.IO) {
        val lut = metadata.lutId?.let(contentRepository.lutManager::loadLut) ?: return@withContext bitmap
        contentRepository.imageProcessor.applyLut(
            bitmap = bitmap,
            lutConfig = lut,
            colorRecipeParams = metadata.colorRecipeParams
        )
    }

    /** The display preview already includes its look; only composite the captured photo's frame. */
    suspend fun renderCaptureAnimationFrame(bitmap: Bitmap, metadata: MediaMetadata): Bitmap =
        withContext(Dispatchers.IO) {
            val context = getApplication<Application>()
            val frameId = metadata.frameId ?: return@withContext bitmap
            val manager = contentRepository.frameManager
            val template = manager.loadTemplate(frameId) ?: return@withContext bitmap
            val frameMetadata = manager.resolveFrameLocation(
                template,
                metadata.copy(
                    customProperties = metadata.customProperties.ifEmpty {
                        manager.loadCustomProperties(frameId)
                    }
                )
            )
            // FrameRenderer holds mutable Canvas/Paint state; do not share it with photo export.
            FrameRenderer(context, contentRepository.lutManager).render(bitmap, template, frameMetadata)
        }

    fun handleHistogramUpdate(histogram: IntArray) {
        cameraController.updateHistogram(histogram)
    }

    fun handleMeteringUpdate(totalWeight: Double, weightedSumLuminance: Double) {
        cameraController.calculateAutoMetering(totalWeight, weightedSumLuminance)
    }

    fun handleHighlightPointUpdate(x: Float, y: Float) {
        cameraController.updateHighlightPoint(x, y)
    }

    fun handleEyeFocusInputUpdate(frame: EyeFocusPreviewFrame) {
        val cameraState = state.value
        val acceptsPortraitFace = cameraState.isPortraitMode &&
            cameraState.isPreviewActive &&
            !cameraState.isCapturing
        val acceptsEyeFocus = userPreferencesRepository.current.eyeFocusEnabled &&
            isEyeFocusRuntimeAvailable &&
            cameraState.isPreviewActive &&
            cameraState.isAutoFocus &&
            !cameraState.isHyperfocalFocusEnabled &&
            !cameraState.isCapturing &&
            (cameraState.focusPoint == null || cameraState.focusPointSource == FocusPointSource.EYE)
        val now = SystemClock.elapsedRealtime()
        val faceCheck = cameraController.faceCheckReason.value?.takeIf {
            cameraState.isPreviewActive && !cameraState.isCapturing &&
                (it == "tap" || it == "half" || now - lastFaceCheckMs >= faceCheckIntervalMs(it))
        }
        if (!acceptsEyeFocus && !acceptsPortraitFace && faceCheck == null) {
            frame.bitmap.recycle()
            val waiting = cameraController.faceCheckReason.value
            if (waiting == null) {
                completeEyeFocusInput()
                return
            }
            // Only a face check wants frames: the viewfinder stops reading them back until the next one is due.
            isEyeFocusBusy = true
            glSurfaceView?.setEyeFocusBusy(true)
            faceCheckWaitJob?.cancel()
            faceCheckWaitJob = viewModelScope.launch {
                delay(faceCheckIntervalMs(waiting) - (now - lastFaceCheckMs))
                completeEyeFocusInput()
            }
            return
        }
        if (faceCheck != null) {
            faceCheckSubmittedFor = faceCheck
            lastFaceCheckMs = now
        }

        if (
            !previewEyeFocusProcessor.processFrame(
                frame = frame,
                detectEyeTarget = acceptsEyeFocus,
                createFaceMask = false,
                trackPortraitFace = acceptsPortraitFace,
                uprightRotationDegrees = previewFaceUprightRotation(),
                reportFaces = faceCheck != null,
            )
        ) {
            frame.bitmap.recycle()
            completeEyeFocusInput()
        }
    }

    private fun handleEyeFocusTarget(target: PreviewEyeFocusProcessor.EyeTarget) {
        val cameraState = state.value
        if (
            !userPreferencesRepository.current.eyeFocusEnabled ||
            !isEyeFocusRuntimeAvailable ||
            !cameraState.isPreviewActive ||
            !cameraState.isAutoFocus ||
            cameraState.isHyperfocalFocusEnabled ||
            cameraState.isCapturing ||
            (cameraState.focusPoint != null && cameraState.focusPointSource == FocusPointSource.MANUAL)
        ) {
            return
        }

        cameraController.updateEyeFocusTarget(target.x, target.y, target.viewportAspectRatio)
        if (!cameraState.supportsPointAutoFocus) {
            return
        }

        val now = SystemClock.elapsedRealtime()
        val previousPoint = lastEyeFocusTriggerPoint
        val elapsed = now - lastEyeFocusTriggerElapsedMs
        val moved = previousPoint != null && hypot(
            target.x - previousPoint.first,
            target.y - previousPoint.second,
        ) >= EYE_FOCUS_MOVE_THRESHOLD
        val retryAfterFailure = cameraState.focusPointSource == FocusPointSource.EYE &&
            cameraState.focusSuccess == false && elapsed >= EYE_FOCUS_RETRY_INTERVAL_MS
        val periodicRefresh = previousPoint != null && elapsed >= EYE_FOCUS_REFRESH_INTERVAL_MS
        val shouldTrigger = previousPoint == null || moved || retryAfterFailure || periodicRefresh
        // While the camera key holds focus half pressed, the eye target does not refocus.
        if (shouldTrigger && !shutterKeyFocusHeld && !cameraState.isFocusing && elapsed >= EYE_FOCUS_MIN_TRIGGER_INTERVAL_MS) {
            lastEyeFocusTriggerPoint = Pair(target.x, target.y)
            lastEyeFocusTriggerElapsedMs = now
            cameraController.focusOnNormalizedPoint(
                normX = target.x,
                normY = target.y,
                source = FocusPointSource.EYE,
                previewViewAspectRatio = target.viewportAspectRatio,
            )
        }
    }

    private fun completeEyeFocusInput() {
        isEyeFocusBusy = false
        glSurfaceView?.setEyeFocusBusy(false)
    }

    private fun resetEyeFocusTracking(cancelCameraFocus: Boolean, reason: String) {
        lastEyeFocusTriggerPoint = null
        lastEyeFocusTriggerElapsedMs = 0L
        if (cancelCameraFocus) {
            cameraController.cancelEyeFocus(reason)
        }
    }

    fun setFrame(frameId: String?) {
        if (currentFrameId == frameId) return
        currentFrameId = frameId
        viewModelScope.launch {
            applyCameraFeatureUpdate(
                CameraFeatureUpdate(frameId = SettingValue(frameId))
            )
        }
    }

    /**
     * 获取边框的自定义属性
     */
    suspend fun getFrameCustomProperties(frameId: String): Map<String, String> {
        return contentRepository.frameManager.loadCustomProperties(frameId)
    }

    /**
     * 保存边框的自定义属性
     */
    suspend fun saveFrameCustomProperties(frameId: String, properties: Map<String, String>) {
        contentRepository.frameManager.saveCustomProperties(frameId, properties)
    }

    fun loadFrameEditorDraft(frameId: String?, imageFrame: Boolean = false): FrameEditorDraft {
        return contentRepository.frameManager.createEditorDraft(frameId, imageFrame)
    }

    suspend fun saveFrameEditorDraft(draft: FrameEditorDraft): String? = withContext(Dispatchers.IO) {
        val savedId = contentRepository.frameManager.saveEditorDraft(draft)
        if (savedId != null) {
            contentRepository.refreshCustomContent()
        }
        savedId
    }

    fun importFrameEditorImage(uri: Uri, frameIdHint: String? = null): String? {
        return contentRepository.frameManager.importEditorFrameImage(uri, frameIdHint)
    }

    fun readFrameEditorImageDesignSize(path: String) =
        contentRepository.frameRenderer.readImageFrameDesignSize(path)

    suspend fun renderFrameEditorPreview(draft: FrameEditorDraft, selectionColor: Int? = null): Bitmap =
        withContext(Dispatchers.Default) {
            val source = FramePreviewFactory.createPreviewBitmap(draft.layout.designSize)
            val template = draft.toTemplate(draft.editableFrameId ?: draft.sourceFrameId ?: "preview_frame")
            val metadata = FramePreviewFactory.createPreviewMetadata(source.width, source.height)
            val selectedId = draft.effectiveSelectedElementId
            val selectedElement = template.elements.getOrNull(draft.elements.indexOfFirst { it.draftId == selectedId })
                ?: template.elementsTop?.getOrNull(draft.elementsTop.orEmpty().indexOfFirst { it.draftId == selectedId })
            val selection = if (selectionColor != null && selectedElement != null) {
                FramePreviewSelection(selectedElement, selectionColor)
            } else null
            var rendered: Bitmap? = null
            try {
                contentRepository.frameRenderer.render(source, template, metadata, selection).also { rendered = it }
            } finally {
                if (rendered !== source) source.recycle()
            }
        }

    // ==================== 延时拍摄和网格线相关方法 ====================

    /** 拍照模式：YUV 多帧降噪。 */
    fun setUseJpgMax(enabled: Boolean) {
        viewModelScope.launch {
            applyCameraFeatureUpdate(
                CameraFeatureUpdate(useJpgMax = SettingValue(enabled))
            )
        }
    }

    fun setJpgMultiFrameDenoiseFrameCount(count: Int) {
        val normalizedCount = MultiFrameConfig.normalizeDenoiseFrameCount(count)
        cameraController.setJpgMultiFrameDenoiseFrameCount(normalizedCount)
        viewModelScope.launch {
            userPreferencesRepository.update { jpgMultiFrameDenoiseFrameCount = normalizedCount }
        }
    }

    /** Settings slider: choosing a count also switches multi-frame on; in Pro it is kept for Photo mode. */
    fun setJpgMultiFrameDenoiseFrameCountAndEnable(count: Int) {
        setJpgMultiFrameDenoiseFrameCount(count)
        viewModelScope.launch {
            val prefs = userPreferencesRepository.userPreferences.first()
            when {
                prefs.useJpgMax -> Unit
                // setUseJpgMax would leave Pro; the saved preference applies on return to Photo mode
                prefs.useRaw -> userPreferencesRepository.update { useJpgMax = true }
                else -> setUseJpgMax(true)
            }
        }
    }

    fun setJpgMultiFrameDenoiseOutputScale(scale: Float) {
        viewModelScope.launch {
            userPreferencesRepository.update { jpgMultiFrameDenoiseOutputScale = MultiFrameConfig.normalizeOutputScale(scale) }
        }
    }

    fun setHdrPlusMergeMode(mode: MgcRawMaxMode) {
        cameraController.setHdrPlusMergeMode(mode)
        viewModelScope.launch {
            userPreferencesRepository.update { hdrPlusMergeMode = mode }
        }
    }

    fun setHdrPlusFrameCount(count: Int) {
        val normalizedCount = MultiFrameConfig.normalizeHdrPlusFrameCount(
            count,
            bracketExposureEnabled = cameraController.state.value.hdrPlusBracketExposureEnabled,
        )
        viewModelScope.launch {
            userPreferencesRepository.update { hdrPlusFrameCount = normalizedCount }
        }
    }

    fun setMlAeMaxHdrRatio(ratio: Float) {
        viewModelScope.launch {
            userPreferencesRepository.update { mlAeMaxHdrRatio = RawSceneExposureMath.normalizeConfiguredMaxHdrRatio(ratio) }
        }
    }

    fun setHdrPlusBracketExposureEnabled(enabled: Boolean) {
        cameraController.setHdrPlusBracketExposureEnabled(enabled)
        viewModelScope.launch {
            userPreferencesRepository.update { hdrPlusBracketExposureEnabled = enabled }
        }
    }

    fun setHdrPlusLongFrameExposureEv(value: Float) {
        val normalized = MultiFrameConfig.normalizeLongFrameExposureEv(value)
        cameraController.setHdrPlusLongFrameExposureEv(normalized)
        viewModelScope.launch { userPreferencesRepository.update { hdrPlusLongFrameExposureEv = normalized } }
    }

    fun setHdrPlusShortFrameExposureEv(value: Float) {
        val normalized = MultiFrameConfig.normalizeShortFrameExposureEv(value)
        cameraController.setHdrPlusShortFrameExposureEv(normalized)
        viewModelScope.launch { userPreferencesRepository.update { hdrPlusShortFrameExposureEv = normalized } }
    }

    fun setRawMaxOutputScale(scale: Float) {
        userPreferencesRepository.updateAsync { rawMaxOutputScale = scale }
    }

    fun setRawOutputUpscaleMode(mode: RawOutputUpscaleMode) {
        userPreferencesRepository.updateAsync { rawOutputUpscaleMode = mode }
    }

    private fun shouldEnableLivePhoto(prefs: UserPreferences): Boolean {
        // RAWmax supports Live Photo. A saved JPGmax preference is inactive in RAW mode.
        val activeUseJpgMax = prefs.useJpgMax && !prefs.useRaw
        return prefs.useLivePhoto && !activeUseJpgMax && !prefs.useMultipleExposure &&
            prefs.captureMode == CaptureMode.PHOTO
    }

    /**
     * 设置是否启用 Live Photo
     */
    fun setUseLivePhoto(enabled: Boolean) {
        viewModelScope.launch {
            if (enabled) {
                applyCameraFeatureUpdate(
                    CameraFeatureUpdate(
                        useJpgMax = SettingValue(false),
                        useMultipleExposure = SettingValue(false),
                    )
                )
            }
            cameraController.setUseLivePhoto(enabled)
            userPreferencesRepository.update { useLivePhoto = enabled }
        }
    }

    /**
     * 切换延时拍摄档位（0s → 3s → 5s → 10s → 0s）
     */
    fun toggleTimer() {
        val currentTimer = state.value.timerSeconds
        val nextTimer = when (currentTimer) {
            0 -> 3
            3 -> 5
            5 -> 10
            10 -> 0
            else -> 0
        }
        cameraController.setTimerSeconds(nextTimer)
        // The self-timer and the smile shutter are never on together.
        if (nextTimer > 0 && smileThreshold > 0) {
            smileThreshold = 0
            countdownJob?.takeIf { smileWaiting }?.cancel()
        }
    }

    /** Steps the smile shutter: off, small, average, big smile, off. Turning it on turns the self-timer off. */
    fun toggleSmile() {
        smileThreshold = when (smileThreshold) {
            0 -> 40
            40 -> 55
            55 -> 70
            else -> 0
        }
        if (smileThreshold == 0) countdownJob?.takeIf { smileWaiting }?.cancel() else cameraController.setTimerSeconds(0)
    }

    val smileScore get() = cameraController.smileScore
    val sceneHints get() = cameraController.sceneHints

    /**
     * 切换网格线显示
     */
    fun toggleGrid() {
        userPreferencesRepository.updateAsync { showGrid = !state.value.showGrid }
    }

    fun setGridStyle(style: GridStyle) {
        userPreferencesRepository.updateAsync { gridStyle = style }
    }

    /**
     * 切换 RAW 格式拍摄
     */
    fun toggleRaw() {
        val nextValue = !userPreferencesRepository.current.useRaw
        setUseRaw(nextValue)
    }

    fun setUseRaw(useRaw: Boolean) {
        viewModelScope.launch {
            applyCameraFeatureUpdate(
                CameraFeatureUpdate(useRaw = SettingValue(useRaw))
            )
        }
    }

    fun setRawPreviewStream(stream: RawPreviewStream) {
        userPreferencesRepository.updateAsync { rawPreviewStream = stream }
    }

    fun setRawCaptureFormat(format: RawCaptureFormat) {
        userPreferencesRepository.updateAsync { rawCaptureFormat = format }
    }

    // ==================== 新增设置项方法 ====================

    fun setEyeFocusEnabled(enabled: Boolean) {
        if (enabled && isEyeFocusRuntimeAvailable) {
            previewEyeFocusProcessor.prewarm()
        } else if (!enabled) {
            previewEyeFocusProcessor.resetTracking()
            resetEyeFocusTracking(cancelCameraFocus = true, reason = "disabled")
        }
        userPreferencesRepository.updateAsync { eyeFocusEnabled = enabled }
    }

    /**
     * 复制边框并把副本插入到原边框后面。
     */
    fun copyFrame(frame: FrameInfo, copyName: String) {
        viewModelScope.launch {
            val newFrameId = withContext(Dispatchers.IO) {
                contentRepository.getCustomImportManager().copyFrame(frame, copyName)
            }
            if (newFrameId != null) {
                withContext(Dispatchers.IO) {
                    val currentOrder = userPreferencesRepository.userPreferences.first().frameOrder.toMutableList()
                    if (currentOrder.isEmpty()) {
                        val allIds = availableFrameList.map { it.id }.toMutableList()
                        val index = allIds.indexOf(frame.id)
                        if (index != -1) {
                            allIds.add(index + 1, newFrameId)
                        } else {
                            allIds.add(newFrameId)
                        }
                        userPreferencesRepository.update { frameOrder = allIds }
                    } else {
                        val index = currentOrder.indexOf(frame.id)
                        if (index != -1) {
                            currentOrder.add(index + 1, newFrameId)
                        } else {
                            currentOrder.add(newFrameId)
                        }
                        userPreferencesRepository.update { frameOrder = currentOrder }
                    }
                    contentRepository.refreshCustomContent()
                }
            }
        }
    }

    fun importCaptureSound(isBurst: Boolean, uri: Uri) {
        updateCaptureSound(R.string.settings_shutter_sound_import_failed) {
            captureSoundRepository.import(isBurst, uri)
        }
    }

    fun resetCaptureSound(isBurst: Boolean) {
        updateCaptureSound(R.string.settings_shutter_sound_save_failed) {
            captureSoundRepository.reset(isBurst)
        }
    }

    private fun updateCaptureSound(errorMessage: Int, operation: suspend () -> Unit) {
        if (_captureSoundImporting.value) return
        _captureSoundImporting.value = true
        viewModelScope.launch {
            try {
                operation()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PLog.e(TAG, "Cannot update capture sound", e)
                _captureSoundErrors.emit(errorMessage)
            } finally {
                _captureSoundImporting.value = false
            }
        }
    }

    /**
     * 处理音量键按下
     * @return 是否消费了该事件
     */
    fun handleVolumeKey(isUp: Boolean, repeatCount: Int = 0): Boolean {
        val action = userPreferencesRepository.current.volumeKeyAction
        // elsewhere (a video playing in the gallery, say) the keys keep their ordinary volume role
        if (action == VolumeKeyAction.NONE || !cameraScreenShown) return false
        if (action == VolumeKeyAction.ZOOM) {
            // a tap steps to the next zoom stop (on release); held, the camera screen zooms smoothly until let go
            if (repeatCount == 0 && volumeZoomHold == null && volumeZoomDirection == 0) {
                volumeZoomHold = viewModelScope.launch {
                    delay(VOLUME_ZOOM_HOLD_MS)
                    volumeZoomHold = null
                    volumeZoomDirection = if (isUp) -1 else 1
                }
                volumeZoomTapUp = !isUp // volume up zooms out, down zooms in
            }
            return true
        }

        val currentTime = System.currentTimeMillis()
        if (currentTime - lastVolumeKeyEventTime < VOLUME_KEY_DEBOUNCE_TIME) {
            return true // 还在冷却时间内，消费事件但不做处理
        }
        lastVolumeKeyEventTime = currentTime

        return when (action) {
            VolumeKeyAction.CAPTURE -> {
                capture()
                true
            }

            VolumeKeyAction.EXPOSURE_COMPENSATION -> {
                val currentEV = state.value.exposureCompensation
                val range = state.value.getExposureCompensationRange()
                if (range.lower == 0 && range.upper == 0) return true // 不支持曝光补偿

                if (isUp) {
                    if (currentEV < range.upper) {
                        setExposureCompensation(currentEV + 1)
                    }
                } else {
                    if (currentEV > range.lower) {
                        setExposureCompensation(currentEV - 1)
                    }
                }
                true
            }

            VolumeKeyAction.ZOOM -> true
        }
    }

    /**
     * 处理音量键变焦切换
     * 逻辑：切换到下一个/上一个 ZoomStop
     */
    private fun handleVolumeZoom(isUp: Boolean) {
        val currentState = state.value
        val availableCameras = currentState.availableCameras
        val currentCamera = currentState.getCurrentCameraInfo() ?: return

        // 1. 获取主摄
        val mainCamera = availableCameras.find {
            it.lensType == if (currentCamera.lensType == LensType.FRONT) LensType.FRONT else LensType.BACK_MAIN
        } ?: return

        // 2. 计算变焦档位 (逻辑同步自 ZoomCollar.kt)
        val lensZoomStops = calculateLensZoomStops(availableCameras, currentCamera)
        val zoomStops = allZoomStops(
            lensZoomStops,
            mainCamera,
            currentCamera,
            userPreferences.value.customFocalLengths,
            userPreferences.value.hiddenFocalLengths
        )

        if (zoomStops.isEmpty()) return

        // 3. 找到当前或者最近的档位索引
        val currentZoomRatio = zoomRatioByMain
        var currentIndex = zoomStops.indexOfFirst { abs(it - currentZoomRatio) < 0.05f }

        if (currentIndex == -1) {
            // 如果不在已知档位，找到最近的一个
            currentIndex = zoomStops.indices.minByOrNull { abs(zoomStops[it] - currentZoomRatio) } ?: 0
        }

        // 4. 计算下一个索引
        val nextIndex = if (isUp) {
            (currentIndex + 1).coerceAtMost(zoomStops.lastIndex)
        } else {
            (currentIndex - 1).coerceAtLeast(0)
        }

        // the camera screen animates the viewfinder and the collar there, as a tap on the collar does
        if (nextIndex != currentIndex) volumeZoomStep = VolumeZoomStep(zoomStops[nextIndex])
    }

    /**
     * 计算变焦档位
     */
    fun calculateLensZoomStops(
        cameras: List<CameraInfo>,
        currentCamera: CameraInfo?
    ): List<Float> {
        val stops = mutableListOf<Float>()

        val filter: (CameraInfo) -> Boolean = if (currentCamera?.lensType == LensType.FRONT) {
            { it.lensType == LensType.FRONT }
        } else {
            { it.lensType != LensType.FRONT && it.lensType != LensType.BACK_MACRO }
        }

        // 添加各个镜头的固有变焦比例
        cameras.filter(filter).forEach { camera ->
            val displayZoomRatio = camera.displayIntrinsicZoomRatio
            if (displayZoomRatio > 0) {
                // 避免添加极其接近的变焦倍率（例如 1.0 和 1.0006）
                if (stops.none { abs(it - displayZoomRatio) < 0.01f }) {
                    stops.add(displayZoomRatio)
                }
            }
        }
        return stops.sorted()
    }

    /**
     * 计算变焦档位
     */
    fun allZoomStops(
        lensZoomStops: List<Float>,
        mainCamera: CameraInfo?,
        currentCamera: CameraInfo?,
        customFocalLengths: List<Float> = emptyList(),
        hiddenFocalLengths: List<Float> = emptyList()
    ): List<Float> {
        val stops = mutableListOf<Float>()

        if (currentCamera?.lensType == LensType.FRONT) {
            stops.addAll(lensZoomStops)
            if (stops.none { abs(it - 2f) <= 0.1f }) {
                stops.add(2f)
            }
            customFocalLengths.forEach { value ->
                CustomFocalLengthValue.toZoomRatio(value, mainCamera, currentCamera)?.let { zoom ->
                    if (stops.none { abs(it - zoom) <= 0.01f }) {
                        stops.add(zoom)
                    }
                }
            }
            return stops.sorted()
        }

        mainCamera ?: return lensZoomStops.sorted()

        // 1. 添加并过滤原生镜头焦段
        if (mainCamera.focalLength35mmEquivalent > 0) {
            val filteredLensStops = lensZoomStops.filter { zoom ->
                val fl = zoom * mainCamera.focalLength35mmEquivalent
                hiddenFocalLengths.none { abs(it - fl) < 0.5f }
            }
            stops.addAll(filteredLensStops)
        } else {
            stops.addAll(lensZoomStops)
        }

        addDefaultMinimumZoomStop(stops, lensZoomStops, mainCamera, hiddenFocalLengths)

        // 2. 添加自定义焦段/倍率 (不参与隐藏过滤)
        customFocalLengths.forEach { value ->
            CustomFocalLengthValue.toZoomRatio(value, mainCamera, currentCamera)?.let { zoom ->
                if (stops.none { abs(it - zoom) <= 0.01f }) {
                    stops.add(zoom)
                }
            }
        }

        return stops.sorted()
    }

    private fun addDefaultMinimumZoomStop(
        stops: MutableList<Float>,
        lensZoomStops: List<Float>,
        mainCamera: CameraInfo,
        hiddenFocalLengths: List<Float> = emptyList()
    ) {
        val mainZoom = mainCamera.displayIntrinsicZoomRatio
        val hasSmallerLens = lensZoomStops.any { it < mainZoom - 0.01f }
        val minimumZoom = mainCamera.minZoom * mainZoom

        if (hasSmallerLens || minimumZoom >= mainZoom - 0.01f) return

        val isHidden = if (mainCamera.focalLength35mmEquivalent > 0) {
            val minimumFocalLength = minimumZoom * mainCamera.focalLength35mmEquivalent
            hiddenFocalLengths.any { abs(it - minimumFocalLength) < 0.5f }
        } else {
            false
        }

        if (!isHidden && stops.none { abs(it - minimumZoom) <= 0.01f }) {
            stops.add(minimumZoom)
        }
    }

    /**
     * 根据变焦倍率找到最佳镜头
     */
    fun findOptimalLens(
        targetZoom: Float,
        cameras: List<CameraInfo>,
        currentCameraId: String
    ): CameraInfo? {
        if (isVideoLensLocked()) {
            return cameras.firstOrNull { it.cameraId == currentCameraId }
        }
        val currentLensType = cameras.find { it.cameraId == currentCameraId }?.lensType
        val zoomableCameras =
            cameras.filter { if (currentLensType == LensType.FRONT) it.lensType == LensType.FRONT else (it.lensType != LensType.FRONT && it.lensType != LensType.BACK_MACRO) }
        if (zoomableCameras.isEmpty()) return null
        val candidates = zoomableCameras
            .filter { it.displayIntrinsicZoomRatio <= targetZoom + 0.01f }
        val bestZoom = candidates.maxOfOrNull { it.displayIntrinsicZoomRatio }
            ?: zoomableCameras.minOfOrNull { it.displayIntrinsicZoomRatio }
            ?: return null
        val tiedCandidates = candidates.filter { abs(it.displayIntrinsicZoomRatio - bestZoom) <= 0.01f }
            .ifEmpty { zoomableCameras.filter { abs(it.displayIntrinsicZoomRatio - bestZoom) <= 0.01f } }
        return tiedCandidates.firstOrNull { it.cameraId == currentCameraId }
            ?: tiedCandidates.firstOrNull()
    }

    fun isCurrentLensCustomZoomRatioStop(targetZoom: Float): Boolean {
        val currentState = state.value
        val currentCamera = currentState.getCurrentCameraInfo() ?: return false
        val mainCamera = currentState.availableCameras.find {
            it.lensType == if (currentCamera.lensType == LensType.FRONT) LensType.FRONT else LensType.BACK_MAIN
        } ?: return false
        return userPreferences.value.customFocalLengths.any { value ->
            CustomFocalLengthValue.isZoomRatio(value) &&
                    abs((CustomFocalLengthValue.toZoomRatio(value, mainCamera, currentCamera) ?: return@any false) - targetZoom) <= 0.01f
        }
    }

    fun isVideoLensLocked(): Boolean {
        val currentState = state.value
        return currentState.videoConfig.shouldLockLens(
            captureMode = currentState.captureMode,
            isRecording = currentState.videoRecordingState.isRecording
        )
    }

    fun addCustomFocalLength(focalLength: Float) {
        viewModelScope.launch {
            val prefs = userPreferencesRepository.userPreferences.first()
            val list = prefs.customFocalLengths.toMutableList()
            if (list.none { CustomFocalLengthValue.matches(it, focalLength) }) {
                list.add(focalLength)
                userPreferencesRepository.update { customFocalLengths = list.sortedBy { CustomFocalLengthValue.sortKey(it, state.value.getCurrentCameraInfo()) } }
            }
        }
    }

    fun removeCustomFocalLength(focalLength: Float) {
        viewModelScope.launch {
            val prefs = userPreferencesRepository.userPreferences.first()
            val list = prefs.customFocalLengths.toMutableList()
            list.removeAll { CustomFocalLengthValue.matches(it, focalLength) }
            userPreferencesRepository.update { customFocalLengths = list }

            // 如果删除了当前的默认焦段，重置为0
            if (CustomFocalLengthValue.matches(userPreferencesRepository.latest().defaultFocalLength, focalLength)) {
                userPreferencesRepository.update { defaultFocalLength = 0f }
            }
        }
    }

    fun toggleFocalLengthVisibility(focalLength: Float) {
        viewModelScope.launch {
            val prefs = userPreferencesRepository.userPreferences.first()
            val list = prefs.hiddenFocalLengths.toMutableList()
            val index = list.indexOfFirst { abs(it - focalLength) < 0.5f }
            if (index != -1) {
                list.removeAt(index)
            } else {
                list.add(focalLength)
                // 如果隐藏了当前的默认焦段，重置默认焦段为0
                if (abs(userPreferencesRepository.latest().defaultFocalLength - focalLength) < 0.5f) {
                    userPreferencesRepository.update { defaultFocalLength = 0f }
                }
            }
            userPreferencesRepository.update { hiddenFocalLengths = list }
        }
    }

    fun setRawProfile(rawProfile: RawProfile) {
        viewModelScope.launch {
            userPreferencesRepository.update {
                colorSpace = rawProfile.colorSpace
                logCurve = rawProfile.logCurve
                rawLuts = rawLuts + (rawProfile.logCurve.name to rawProfile.rawLut)
            }
        }
    }

    /**
     * 为指定颜色推荐最合适的 LUT 列表
     */
    suspend fun recommendLutsForColor(color: Int): List<LutInfo> = withContext(Dispatchers.IO) {
        contentRepository.lutManager.recommendLutsForColor(color)
    }

    fun setVendorCaptureSettings(lensId: String, settings: VendorCaptureSettings) {
        viewModelScope.launch {
            if (lensId.isBlank()) return@launch
            userPreferencesRepository.update {
                vendorCaptureSettingsByLens = vendorCaptureSettingsByLens.withSettings(lensId, settings)
            }
        }
    }

    fun upsertCustomVendorKey(key: CustomVendorKey) {
        viewModelScope.launch {
            userPreferencesRepository.update { customVendorKeySettings = customVendorKeySettings.upsert(key) }
        }
    }

    fun removeCustomVendorKey(id: String) {
        viewModelScope.launch {
            userPreferencesRepository.update { customVendorKeySettings = customVendorKeySettings.remove(id) }
        }
    }

    /**
     * 设置摄像头方向偏移
     * @param cameraId 摄像头 ID
     * @param offset 旋转偏移角度 (0, 90, 180, 270)
     */
    fun setCameraOrientationOffset(cameraId: String, offset: Int) {
        require(offset in listOf(0, 90, 180, 270)) { "Offset must be 0, 90, 180, or 270" }
        viewModelScope.launch {
            userPreferencesRepository.update {
                cameraOrientationOffsets = cameraOrientationOffsets + (cameraId to offset)
            }
        }
    }

    fun saveZoomDisplayMode(mode: ZoomDisplayMode) {
        viewModelScope.launch {
            userPreferencesRepository.update { zoomDisplayMode = mode.name }
        }
    }

    fun setCustomLensIds(value: String) {
        viewModelScope.launch {
            val lensIds = value.split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            userPreferencesRepository.update { customLensIds = lensIds }
            cameraController.refreshCameraList()
        }
    }

    fun setLensIdBlacklist(value: String) {
        viewModelScope.launch {
            val lensIds = value.split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            userPreferencesRepository.update { lensIdBlacklist = lensIds }
            cameraController.refreshCameraList()
        }
    }

    fun addIszLensConfig(
        baseCameraId: String,
        iszZoomRatio: Float,
        isMacro: Boolean,
        portraitRawBlackBorderCrop: RawBlackBorderCrop,
        rawDngMetadataCorrections: IszRawDngMetadataCorrections,
        settings: VendorCaptureSettings
    ) {
        viewModelScope.launch {
            val normalizedBaseCameraId = baseCameraId.trim()
            if (normalizedBaseCameraId.isEmpty() || !iszZoomRatio.isFinite() || iszZoomRatio < 1f) return@launch

            val baseCamera = state.value.availableCameras.firstOrNull {
                it.cameraId == normalizedBaseCameraId && !it.isVirtualIszLens
            } ?: return@launch
            val config = IszLensConfig(
                baseCameraId = normalizedBaseCameraId,
                iszZoomRatio = iszZoomRatio,
                isMacro = isMacro,
                rawBlackBorderCrop = IszLensConfig.portraitCropToSensor(
                    portraitCrop = portraitRawBlackBorderCrop,
                    sensorRotation = baseCamera.sensorOrientation,
                ),
                vendorCaptureProfileId = settings.toVirtualLensProfileId()
            )
            userPreferencesRepository.update {
                val assigned = config.withAssignedCameraId(iszLensConfigs, iszLensIdAliases)
                iszLensConfigs = iszLensConfigs.filterNot { it.legacyCameraId == assigned.legacyCameraId } + assigned
                iszLensIdAliases = iszLensIdAliases + (assigned.legacyCameraId to assigned.virtualCameraId)
                vendorCaptureSettingsByLens = vendorCaptureSettingsByLens.withSettings(assigned.virtualCameraId, settings)
                putRawDngMetadataCorrections(assigned.virtualCameraId, rawDngMetadataCorrections)
            }
            cameraController.refreshCameraList()
        }
    }

    fun removeIszLensConfig(config: IszLensConfig) {
        viewModelScope.launch {
            userPreferencesRepository.update {
                iszLensConfigs = iszLensConfigs.filterNot { it.virtualCameraId == config.virtualCameraId }
                vendorCaptureSettingsByLens = vendorCaptureSettingsByLens.withSettings(config.virtualCameraId, VendorCaptureSettings.Empty)
                removeRawDngMetadataCorrections(config.virtualCameraId)
            }
            cameraController.refreshCameraList()
        }
    }

    suspend fun discoverMainCameraIdOptions(): List<String> = withContext(Dispatchers.IO) {
        CameraDiscovery(getApplication()).discoverMainCameraIdOptions()
    }

    suspend fun discoverMacroCameraIdOptions(): List<String> = withContext(Dispatchers.IO) {
        CameraDiscovery(getApplication()).discoverMacroCameraIdOptions()
    }

    fun setPreferredMainCameraId(cameraId: String?) {
        viewModelScope.launch {
            userPreferencesRepository.update { preferredMainCameraId = cameraId }
            cameraController.refreshCameraList()
        }
    }

    fun setPreferredMacroCameraId(cameraId: String?) {
        viewModelScope.launch {
            userPreferencesRepository.update { preferredMacroCameraId = cameraId }
            cameraController.refreshCameraList()
        }
    }

    fun setLogicalCameraBindingWhitelist(value: String) {
        viewModelScope.launch {
            userPreferencesRepository.update { logicalCameraBindingWhitelist = value.split(",") }
            cameraController.refreshCameraList()
        }
    }

    /**
     * 首次打开 CameraDevice 前选择默认焦段，避免先打开主摄再切换。
     */
    private fun applyStartupDefaultFocalLength(focalLength: Float) {
        val currentState = state.value
        val availableCameras = currentState.availableCameras
        val currentCamera = currentState.getCurrentCameraInfo() ?: return

        // 找到主摄来计算变焦倍率
        val mainCamera = availableCameras.find {
            it.lensType == if (currentCamera.lensType == LensType.FRONT) LensType.FRONT else LensType.BACK_MAIN
        } ?: return

        val targetZoom = CustomFocalLengthValue.toZoomRatio(focalLength, mainCamera, currentCamera) ?: return

        if (CustomFocalLengthValue.isZoomRatio(focalLength)) {
            setZoomRatio(targetZoom)
            PLog.d(
                TAG,
                "Applied default focal length: ${CustomFocalLengthValue.displayText(focalLength)} " +
                        "on current lens ${currentCamera.cameraId} (zoom: $targetZoom)"
            )
            return
        }

        // 找到该变焦倍率下的最佳镜头
        val optimalLens = findOptimalLens(targetZoom, availableCameras, currentCamera.cameraId)
        if (optimalLens != null && optimalLens.cameraId != currentCamera.cameraId) {
            cameraController.switchToCameraId(optimalLens.cameraId)
            setZoomRatioForCamera(targetZoom, optimalLens.cameraId)
        } else {
            setZoomRatio(targetZoom)
        }
        PLog.d(TAG, "Applied default focal length: ${CustomFocalLengthValue.displayText(focalLength)} (zoom: $targetZoom)")
    }

    /**
     * 获取摄像头方向偏移
     * @param cameraId 摄像头 ID
     * @return 旋转偏移角度的 Flow
     */
    fun getCameraOrientationOffset(cameraId: String): Flow<Int> {
        return userPreferencesRepository.userPreferences.map { prefs ->
            prefs.cameraOrientationOffsets[cameraId] ?: 0
        }
    }

    fun isFrameOpticallyInverted(timestampNs: Long): Boolean =
        cameraController.isFrameOpticallyInverted(timestampNs)

    /**
     * 保存图片
     */
    private suspend fun saveImage(
        image: SafeImage,
        captureInfo: CaptureInfo,
        characteristics: CameraCharacteristics?,
        captureResult: CaptureResult?,
        settings: CaptureSettingsSnapshot,
    ) {
        try {
            PLog.d(TAG, "saveImage started - dimensions: ${image.width}x${image.height}, format: ${image.format}")
            val context = getApplication<Application>()

            // 保存当前配置信息
            val lutIdToSave = settings.lutId
            val aspectRatio = settings.state.aspectRatio
            val frameIdToSave = settings.frameId
            val shouldAutoSave = settings.preferences.autoSaveAfterCapture && captureForCaller == null
            val userPrefs: UserPreferences? = settings.preferences
            val isRawCapture = isRawCaptureFormat(image.format)
            val sharpeningValue = resolveCaptureSharpening(
                isRawCapture = isRawCapture,
                tuning = settings.rawTuningSettings,
                isUltraHighResolution = captureInfo.isUltraHighResolutionRaw,
            )
            val denoiseStrengths = resolveCaptureDenoiseStrengths(
                isRawCapture = isRawCapture,
                isMergedCapture = false,
                tuning = settings.rawTuningSettings,
                isUltraHighResolution = captureInfo.isUltraHighResolutionRaw,
            )
            val noiseReductionValue = denoiseStrengths.editableLuma
            val chromaNoiseReductionValue = denoiseStrengths.editableChroma
            val photoQualityValue = settings.preferences.photoQuality
            val droModeString = settings.preferences.droMode
            val droModeForProcessing =
                RawProcessingPreferences.DROMode.fromPersistedName(droModeString)
            val currentCameraId = settings.cameraId

            // 计算旋转角度
            val sensorOrientation = settings.sensorOrientation
            val lensFacing = settings.lensFacing
            val deviceRotation = settings.deviceRotation

            // 基础旋转角度计算
            val baseRotation = if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
                (sensorOrientation - deviceRotation + 360) % 360
            } else {
                (sensorOrientation + deviceRotation) % 360
            }

            // 获取用户配置的摄像头方向偏移
            val orientationOffset = settings.photoOrientationOffset(captureInfo)

            // 应用方向偏移
            val rotation = (baseRotation + orientationOffset) % 360

            val shouldMirror = lensFacing == CameraCharacteristics.LENS_FACING_FRONT &&
                    settings.preferences.mirrorFrontCamera

            val aperture = if (settings.state.isVirtualApertureEnabled) settings.state.virtualAperture else null
            val baselineTarget = if (isRawCapture) {
                BaselineColorCorrectionTarget.RAW
            } else {
                null
            }
            val rawToneMappingParameters = resolveCaptureRawToneMappingParameters(
                userPrefs, currentCameraId, settings.sensorSizeGroup,
            )
            val defaultHdrEffectEnabled = defaultHdrEffectEnabled(
                hasEmbeddedGainmap = false,
                userPrefs = userPrefs,
            )
            val baselineMetadata = resolveBaselineMetadata(baselineTarget, userPrefs)
            val effectiveRawAutoExposure = resolveEffectiveRawAutoExposure(userPrefs)
            val spectralFilmSettings = resolveRawSpectralFilmSettings(userPrefs)
            val captureExposureBias = settings.state.exposureBias
            val captureExposureCompensationEv = captureInfo.exposureCompensation ?: 0f
            val resolvedCharacteristics = characteristics ?: run {
                PLog.e(TAG, "Failed to save image: camera characteristics unavailable")
                return
            }
            val cfaCorrectionMode = captureInfo.ultraHighResolutionCfaMode
                ?: userPrefs?.rawCfaCorrectionModes?.get(currentCameraId)
                ?: RawCfaCorrection.MODE_DEFAULT

            // 创建统一的 PhotoMetadata，包含编辑配置和拍摄信息
            val metadata = MediaMetadata(
                lutId = lutIdToSave,
                frameId = frameIdToSave,
                colorRecipeParams = settings.recipe,
                photoColorRecipeEdits = settings.photoColorRecipeEdits,
                baselineTarget = baselineMetadata?.first,
                baselineLutId = baselineMetadata?.second,
                baselineColorRecipeParams = baselineMetadata?.third,
                sharpening = sharpeningValue,
                noiseReduction = noiseReductionValue,
                chromaNoiseReduction = chromaNoiseReductionValue,
                rawDenoiseValue = denoiseStrengths.bakedLuma,
                rawChromaDenoiseValue = denoiseStrengths.bakedChroma,
                captureNoiseReductionLevel = settings.state.nrLevel,
                rawDcpId = userPrefs?.rawDcpIdForLens(currentCameraId),
                rawHncsProfileId = userPrefs?.rawHncsProfileId,
                rawHncsRenderIntent = userPrefs?.rawHncsRenderIntent
                    ?: HncsRenderIntent.Standard,
                rawHncsFilmCurveMode = userPrefs?.rawHncsFilmCurveMode
                    ?: HncsFilmCurveMode.Standard,
                rawExposureCompensation = userPrefs?.rawExposureCompensation ?: 0f,
                rawAutoExposure = effectiveRawAutoExposure,
                customProperties = RawCaptureExposureCompensationMetadata.write(
                    rawProcessingMetadataProperties(userPrefs),
                    captureExposureCompensationEv,
                ),
                rawHighlightsAdjustment = userPrefs?.rawHighlightsAdjustment ?: 0f,
                rawShadowsAdjustment = userPrefs?.rawShadowsAdjustment ?: 0f,
                rawBlackPointCorrection = userPrefs?.rawBlackPointCorrection ?: 0f,
                rawWhitePointCorrection = userPrefs?.rawWhitePointCorrection ?: 0f,
                rawLensShadingCorrectionEnabled = userPreferencesRepository.latest().rawLensShadingCorrectionEnabled,
                rawBlackLevelMode = userPrefs?.rawBlackLevelModes?.get(currentCameraId) ?: "Default",
                rawCustomBlackLevel = userPrefs?.rawCustomBlackLevels?.get(currentCameraId) ?: 0f,
                rawWhiteLevelMode = userPrefs?.rawWhiteLevelModes?.get(currentCameraId)
                    ?: RawWhiteLevelCorrection.MODE_DEFAULT,
                rawCustomWhiteLevel = userPrefs?.rawCustomWhiteLevels?.get(currentCameraId) ?: 0f,
                rawCfaCorrectionMode = cfaCorrectionMode,
                cameraId = currentCameraId,
                rawBlackBorderCrop = settings.blackBorderCrop,
                rawRenderingEngine = resolveCaptureRawRenderingEngine(userPrefs),
                rawToneMappingParameters = rawToneMappingParameters,
                rawOutputUpscaleMode = settings.rawTuningSettings.rawOutputUpscaleMode,
                spectralFilmStock = spectralFilmSettings.stock,
                spectralFilmPrint = spectralFilmSettings.print,
                spectralFilmParameters = spectralFilmSettings.tuning.encodeParameters(),
                fotufilmDocument = resolveRawFotufilmDocument(userPrefs)?.toJson(),
                width = image.width,
                height = image.height,
                ratio = aspectRatio,
                rotation = rotation,
                deviceModel = DeviceUtil.model,
                brand = captureInfo.make,
                dateTaken = captureInfo.captureTime,
                latitude = captureInfo.latitude,
                longitude = captureInfo.longitude,
                altitude = captureInfo.altitude,
                iso = captureInfo.iso,
                shutterSpeed = captureInfo.formatExposureTime(),
                focalLength = captureInfo.formatFocalLength(),
                focalLength35mm = captureInfo.formatFocalLength35mm(),
                aperture = captureInfo.formatAperture(),
                exposureBias = captureExposureBias,
                droMode = droModeString,
                isMirrored = shouldMirror,
                colorSpace = captureInfo.colorSpace,
                computationalAperture = aperture,
                computationalBokehStyle = portraitBokehStyle(settings.state, settings.preferences),
                focusPointX = settings.state.focusPoint?.first,
                focusPointY = settings.state.focusPoint?.second,
                manualHdrEffectEnabled = defaultHdrEffectEnabled,
            )

            val livePhotoVideoDeferred = settings.livePhotoVideo
            val photoId =
                GalleryManager.preparePhoto(
                    context,
                    metadata,
                    captureResult,
                    settings.displayThumbnail,
                    settings.state.isLivePhotoEnabled,
                    1.0f,
                    includeCropRegionInOutputSize = shouldIncludeCropRegionInOutputSize(image.format),
                    photoId = settings.photoId,
                    createPhotoPlaceholder = !GalleryManager.rendersInQueue(image.format),
                )
            if (photoId == null) {
                PLog.e(TAG, "Failed to save image")
                return
            }

            withContext(Dispatchers.IO) {
                GalleryManager.saveVideo(context, photoId, livePhotoVideoDeferred)

                GalleryManager.savePhoto(
                    context,
                    photoId,
                    image,
                    settings.originalThumbnail,
                    rotation,
                    aspectRatio,
                    resolvedCharacteristics,
                    captureResult,
                    shouldAutoSave,
                    contentRepository.photoProcessor,
                    sharpeningValue,
                    noiseReductionValue,
                    chromaNoiseReductionValue,
                    photoQualityValue,
                    exposureBias = captureExposureBias,
                    captureExposureCompensationEv = captureExposureCompensationEv,
                    exportDngWithRawExport = settings.preferences.exportDngWithRawExport,
                    useDynamicWhiteLevel = captureInfo.useDynamicRawWhiteLevel,
                    rawNoiseProfileId = settings.rawTuningSettings.rawNoiseProfileId,
                    imagingTuningJson = if (isRawCapture) settings.rawTuningImaging.json else null,
                )
            }
            if (isRawCapture && GalleryManager.getPhotoFile(context, photoId).length() == 0L) return
            PLog.d(TAG, "Image saved: $photoId, LUT: $lutIdToSave, Frame: $frameIdToSave")
            markCapturedThumbnailSaved(settings, photoId)
            _imageSavedEvent.emit(photoId)
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to save image", e)
        } finally {
            image.close()
        }
    }

    private suspend fun saveVideoSnapshot(
        bitmap: Bitmap,
        look: CameraLutLook,
        frameId: String?,
        shouldMirror: Boolean,
        captureState: CameraState,
    ) {
        try {
            val context = getApplication<Application>()
            val shouldAutoSave = userPreferencesRepository.latest().autoSaveAfterCapture && captureForCaller == null
            val sharpeningValue = 0f
            val noiseReductionValue = 0f
            val chromaNoiseReductionValue = 0f
            val photoQualityValue = userPreferencesRepository.latest().photoQuality
            val userPrefs = userPreferencesRepository.userPreferences.firstOrNull()
            val currentCameraId = captureState.currentCameraId
            val effectiveRawAutoExposure = resolveEffectiveRawAutoExposure(userPrefs)
            val spectralFilmSettings = resolveRawSpectralFilmSettings(userPrefs)
            val captureInfo = cameraController.rebuildCaptureInfo(
                result = null,
                imageWidth = bitmap.width,
                imageHeight = bitmap.height,
                latitude = captureState.latitude,
                longitude = captureState.longitude,
                captureState = captureState,
            )
            val computationalAperture = if (captureState.isVirtualApertureEnabled) {
                captureState.virtualAperture
            } else {
                null
            }

            val metadata = MediaMetadata(
                lutId = look.id,
                frameId = frameId,
                colorRecipeParams = look.recipe,
                photoColorRecipeEdits = look.photoColorRecipeEdits(),
                sharpening = sharpeningValue,
                noiseReduction = noiseReductionValue,
                chromaNoiseReduction = chromaNoiseReductionValue,
                captureNoiseReductionLevel = captureState.nrLevel,
                rawDcpId = userPrefs?.rawDcpIdForLens(currentCameraId),
                rawHncsProfileId = userPrefs?.rawHncsProfileId,
                rawHncsRenderIntent = userPrefs?.rawHncsRenderIntent
                    ?: HncsRenderIntent.Standard,
                rawHncsFilmCurveMode = userPrefs?.rawHncsFilmCurveMode
                    ?: HncsFilmCurveMode.Standard,
                rawExposureCompensation = userPrefs?.rawExposureCompensation ?: 0f,
                rawAutoExposure = effectiveRawAutoExposure,
                customProperties = rawProcessingMetadataProperties(userPrefs),
                rawHighlightsAdjustment = userPrefs?.rawHighlightsAdjustment ?: 0f,
                rawShadowsAdjustment = userPrefs?.rawShadowsAdjustment ?: 0f,
                rawBlackPointCorrection = userPrefs?.rawBlackPointCorrection ?: 0f,
                rawWhitePointCorrection = userPrefs?.rawWhitePointCorrection ?: 0f,
                rawLensShadingCorrectionEnabled = userPreferencesRepository.latest().rawLensShadingCorrectionEnabled,
                rawBlackLevelMode = userPrefs?.rawBlackLevelModes?.get(currentCameraId) ?: "Default",
                rawCustomBlackLevel = userPrefs?.rawCustomBlackLevels?.get(currentCameraId) ?: 0f,
                rawWhiteLevelMode = userPrefs?.rawWhiteLevelModes?.get(currentCameraId)
                    ?: RawWhiteLevelCorrection.MODE_DEFAULT,
                rawCustomWhiteLevel = userPrefs?.rawCustomWhiteLevels?.get(currentCameraId) ?: 0f,
                rawCfaCorrectionMode = userPrefs?.rawCfaCorrectionModes?.get(currentCameraId) ?: RawCfaCorrection.MODE_DEFAULT,
                cameraId = currentCameraId,
                rawBlackBorderCrop = currentRawBlackBorderCrop(),
                rawRenderingEngine = resolveCaptureRawRenderingEngine(userPrefs),
                rawToneMappingParameters = resolveCaptureRawToneMappingParameters(
                    userPrefs, currentCameraId, captureState.getCurrentCameraInfo()?.sensorSizeGroup,
                ),
                spectralFilmStock = spectralFilmSettings.stock,
                spectralFilmPrint = spectralFilmSettings.print,
                spectralFilmParameters = spectralFilmSettings.tuning.encodeParameters(),
                fotufilmDocument = resolveRawFotufilmDocument(userPrefs)?.toJson(),
                width = bitmap.width,
                height = bitmap.height,
                rotation = 0,
                deviceModel = DeviceUtil.model,
                brand = captureInfo.make,
                dateTaken = captureInfo.captureTime,
                latitude = captureInfo.latitude,
                longitude = captureInfo.longitude,
                altitude = captureInfo.altitude,
                iso = captureInfo.iso,
                shutterSpeed = captureInfo.formatExposureTime(),
                focalLength = captureInfo.formatFocalLength(),
                focalLength35mm = captureInfo.formatFocalLength35mm(),
                aperture = captureInfo.formatAperture(),
                exposureBias = captureState.exposureBias,
                droMode = userPreferencesRepository.current.droMode,
                isMirrored = shouldMirror,
                colorSpace = captureInfo.colorSpace,
                computationalAperture = computationalAperture,
                computationalBokehStyle = portraitBokehStyle(captureState, userPreferencesRepository.current),
                focusPointX = captureState.focusPoint?.first,
                focusPointY = captureState.focusPoint?.second,
                captureMode = "video_snapshot"
            )

            val photoId = GalleryManager.preparePhoto(
                context,
                metadata,
                null,
                bitmap,
                false,
                1.0f,
                outputDimensionsFinal = true
            )
            if (photoId == null) {
                PLog.e(TAG, "Failed to prepare video snapshot")
                return
            }

            withContext(Dispatchers.IO) {
                GalleryManager.saveBitmapPhoto(
                    context,
                    photoId,
                    bitmap,
                    shouldAutoSave,
                    contentRepository.photoProcessor,
                    sharpeningValue,
                    noiseReductionValue,
                    chromaNoiseReductionValue,
                    photoQualityValue
                )
            }
            PLog.d(TAG, "Video snapshot saved: $photoId, ${bitmap.width}x${bitmap.height}")
            _imageSavedEvent.emit(photoId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to save video snapshot", e)
        }
    }

    /**
     * Index of the steadiest of the first [GYRO_REFERENCE_CANDIDATES] frames, scored by gyro
     * angular energy times exposure time (an upper bound on the squared angle swept during the
     * exposure). Frames without gyro coverage are left out; see [steadiestGyroScoreIndex].
     */
    private fun steadiestGyroReferenceIndex(frames: List<PendingRawStackFrame>): Int {
        // one spare candidate stands in when frame 0 has no gyro data (see steadiestGyroScoreIndex)
        val windows = frames.take(GYRO_REFERENCE_CANDIDATES + 1).map { it.frame.gyroWindow }
        val scores = windows.map(::gyroShakeScore)
        PLog.i(
            TAG,
            "YUV burst gyro: coverage=${windows.joinToString { "%.2f".format(it?.coverageRatio ?: 0f) }} " +
                "score=${scores.joinToString { it?.let { s -> "%.2e".format(s) } ?: "-" }}",
        )
        return steadiestGyroScoreIndex(scores, GYRO_REFERENCE_MIN_GAIN, GYRO_REFERENCE_CANDIDATES)
    }

    /** Gyro angular energy times exposure time: an upper bound on the squared angle swept while exposing. */
    private fun gyroShakeScore(window: GyroExposureWindow?): Float? =
        if (window == null || window.sampleCount < 2 || window.coverageRatio < GYRO_REFERENCE_MIN_COVERAGE) {
            null
        } else {
            window.angularEnergy * (window.endTimestampNs - window.startTimestampNs) / 1e9f
        }

    private fun rawStackFrame(
        image: SafeImage,
        captureResult: CaptureResult?,
        metadata: CapturedFrameMetadata?,
        characteristics: CameraCharacteristics?,
        gyroWindow: GyroExposureWindow? = metadata?.gyroWindow,
    ): RawStackFrame {
        return RawStackFrame(
            image = image,
            sensorTimestampNs = metadata?.sensorTimestampNs ?: image.timestamp,
            frameNumber = metadata?.frameNumber ?: -1L,
            exposureTimeNs = metadata?.exposureTimeNs
                ?: captureResult?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                ?: 0L,
            sensitivityIso = metadata?.sensitivityIso
                ?: captureResult?.get(CaptureResult.SENSOR_SENSITIVITY)
                ?: 0,
            minimumSensitivityIso = metadata?.minimumSensitivityIso ?: 0,
            maximumAnalogSensitivityIso = metadata?.maximumAnalogSensitivityIso ?: 0,
            exposureProduct = metadata?.exposureProduct
                ?: captureResult?.let(::captureExposureProduct)
                ?: 1.0,
            desiredExposureProduct = if (metadata != null) {
                metadata.desiredExposureProduct
            } else {
                captureResult?.let { RawExposureMath.requestedProductOrNull(it.request) }
            },
            focusDistanceDiopters = metadata?.focusDistanceDiopters
                ?: captureResult?.get(CaptureResult.LENS_FOCUS_DISTANCE)
                ?: Float.NaN,
            lensState = metadata?.lensState ?: captureResult?.get(CaptureResult.LENS_STATE),
            rollingShutterSkewNs = metadata?.rollingShutterSkewNs
                ?: captureResult?.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW),
            gyroWindow = gyroWindow,
            channelNoiseProfile = metadata?.channelNoiseProfile,
            dynamicBlackLevelByCfaPosition = metadata
                ?.dynamicBlackLevelByCfaPosition
                ?.copyOf()
                ?: captureResult
                    ?.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
                    ?.takeIf { it.size >= 4 }
                    ?.copyOf(4),
            role = when (
                metadata?.multiFrameCaptureRole
                    ?: (captureResult?.request?.operationTag as? MultiFrameCaptureRole)
            ) {
                MultiFrameCaptureRole.SHORT -> RawBurstFrameRole.HIGHLIGHT_SHORT
                MultiFrameCaptureRole.LONG -> RawBurstFrameRole.SHADOW_LONG
                else -> RawBurstFrameRole.NORMAL
            },
            fromRawZsl = metadata?.fromRawZsl == true,
            captureResult = captureResult,
            captureCharacteristics = characteristics,
        )
    }

    private suspend fun processStacking(
        frames: List<RawStackFrame>,
        captureInfo: CaptureInfo,
        characteristics: CameraCharacteristics?,
        captureResult: CaptureResult?,
        rawMaxHdrFusionEnabled: Boolean,
        rawMaxMode: MgcRawMaxMode,
        zslFramesBeforePress: Int,
        settings: CaptureSettingsSnapshot,
    ) {
        try {
            val images = frames.map { it.image }
            PLog.d(TAG, "processStacking started - image size ${images.size}")
            val context = getApplication<Application>()

            // 保存当前配置信息
            val lutIdToSave = settings.lutId
            val aspectRatio = settings.state.aspectRatio
            val frameIdToSave = settings.frameId
            val shouldAutoSave = settings.preferences.autoSaveAfterCapture && captureForCaller == null
            val isRawStack = images.firstOrNull()?.format?.let(::isRawCaptureFormat) == true
            val userPrefs: UserPreferences? = settings.preferences
            val sharpeningValue = resolveCaptureSharpening(
                isRawCapture = isRawStack,
                tuning = settings.rawTuningSettings,
                isUltraHighResolution = captureInfo.isUltraHighResolutionRaw,
            )
            val denoiseStrengths = resolveCaptureDenoiseStrengths(
                isRawCapture = isRawStack,
                isMergedCapture = true,
                tuning = settings.rawTuningSettings,
                isUltraHighResolution = captureInfo.isUltraHighResolutionRaw,
            )
            val noiseReductionValue = denoiseStrengths.editableLuma
            val chromaNoiseReductionValue = denoiseStrengths.editableChroma
            val photoQualityValue = settings.preferences.photoQuality
            val droModeString = settings.preferences.droMode
            val currentCameraId = settings.cameraId

            // 计算旋转角度
            val sensorOrientation = settings.sensorOrientation
            val lensFacing = settings.lensFacing
            val deviceRotation = settings.deviceRotation

            // 基础旋转角度计算
            val baseRotation = if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
                (sensorOrientation - deviceRotation + 360) % 360
            } else {
                (sensorOrientation + deviceRotation) % 360
            }

            val shouldMirror = lensFacing == CameraCharacteristics.LENS_FACING_FRONT &&
                    settings.preferences.mirrorFrontCamera

            // 获取用户配置的摄像头方向偏移
            val orientationOffset = settings.photoOrientationOffset(captureInfo)

            // 应用方向偏移
            val rotation = (baseRotation + orientationOffset) % 360

            val rawSpatialOutputMode = if (isRawStack) {
                rawMaxMode.outputMode
            } else {
                MgcSpatialOutputMode.BAYER
            }
            val rawMaxMergeMethod = if (isRawStack) {
                rawMaxMode.mergeMethod
            } else {
                MgcMergeMethod.SPATIAL_BAYER
            }
            val rawUpscaleMode = settings.rawTuningSettings.rawOutputUpscaleMode
            val superResScale = when {
                captureInfo.isUltraHighResolutionRaw -> 1f
                isRawStack && settings.preferences.useRawMax && rawSpatialOutputMode == MgcSpatialOutputMode.RGB ->
                    settings.rawTuningSettings.rawMaxOutputScale
                isRawStack -> 1f
                else -> MultiFrameConfig.normalizeOutputScale(
                    userPrefs?.jpgMultiFrameDenoiseOutputScale
                        ?: MultiFrameConfig.DEFAULT_SUPER_RESOLUTION_SCALE
                )
            }
            val useSuperRes = superResScale > MultiFrameConfig.MIN_OUTPUT_SCALE
            if (isRawStack) {
                PLog.i(
                    TAG,
                    "RAWmax mergeMode=${rawMaxMode.name} output layout=${rawSpatialOutputMode.name} " +
                        "upscaleMode=${rawUpscaleMode.name} outputScale=$superResScale " +
                        "superResolution=$useSuperRes",
                )
            }

            val aperture = if (settings.state.isVirtualApertureEnabled) settings.state.virtualAperture else null
            val baselineTarget = if (isRawStack) {
                BaselineColorCorrectionTarget.RAW
            } else {
                null
            }
            val rawToneMappingParameters = resolveCaptureRawToneMappingParameters(
                userPrefs, currentCameraId, settings.sensorSizeGroup,
            )
            val defaultHdrEffectEnabled = defaultHdrEffectEnabled(
                hasEmbeddedGainmap = false,
                userPrefs = userPrefs,
            )
            val baselineMetadata = resolveBaselineMetadata(baselineTarget, userPrefs)
            val effectiveRawAutoExposure = resolveEffectiveRawAutoExposure(userPrefs)
            val spectralFilmSettings = resolveRawSpectralFilmSettings(userPrefs)
            val captureExposureBias = settings.state.exposureBias
            val captureExposureCompensationEv = captureInfo.exposureCompensation ?: 0f
            val cfaCorrectionMode = captureInfo.ultraHighResolutionCfaMode
                ?: userPrefs?.rawCfaCorrectionModes?.get(currentCameraId)
                ?: RawCfaCorrection.MODE_DEFAULT

            // 创建统一的 PhotoMetadata，包含编辑配置和拍摄信息
            val metadata = MediaMetadata(
                lutId = lutIdToSave,
                frameId = frameIdToSave,
                colorRecipeParams = settings.recipe,
                photoColorRecipeEdits = settings.photoColorRecipeEdits,
                baselineTarget = baselineMetadata?.first,
                baselineLutId = baselineMetadata?.second,
                baselineColorRecipeParams = baselineMetadata?.third,
                sharpening = sharpeningValue,
                noiseReduction = noiseReductionValue,
                chromaNoiseReduction = chromaNoiseReductionValue,
                rawDenoiseValue = denoiseStrengths.bakedLuma,
                rawChromaDenoiseValue = denoiseStrengths.bakedChroma,
                captureNoiseReductionLevel = settings.state.nrLevel,
                rawDcpId = userPrefs?.rawDcpIdForLens(currentCameraId),
                rawHncsProfileId = userPrefs?.rawHncsProfileId,
                rawHncsRenderIntent = userPrefs?.rawHncsRenderIntent
                    ?: HncsRenderIntent.Standard,
                rawHncsFilmCurveMode = userPrefs?.rawHncsFilmCurveMode
                    ?: HncsFilmCurveMode.Standard,
                rawExposureCompensation = userPrefs?.rawExposureCompensation ?: 0f,
                rawAutoExposure = effectiveRawAutoExposure,
                customProperties = withZslFrames(
                    RawCaptureExposureCompensationMetadata.write(
                        rawProcessingMetadataProperties(userPrefs),
                        captureExposureCompensationEv,
                    ),
                    zslFramesBeforePress,
                ),
                rawHighlightsAdjustment = userPrefs?.rawHighlightsAdjustment ?: 0f,
                rawShadowsAdjustment = userPrefs?.rawShadowsAdjustment ?: 0f,
                rawBlackPointCorrection = userPrefs?.rawBlackPointCorrection ?: 0f,
                rawWhitePointCorrection = userPrefs?.rawWhitePointCorrection ?: 0f,
                rawLensShadingCorrectionEnabled = userPreferencesRepository.latest().rawLensShadingCorrectionEnabled,
                rawBlackLevelMode = userPrefs?.rawBlackLevelModes?.get(currentCameraId) ?: "Default",
                rawCustomBlackLevel = userPrefs?.rawCustomBlackLevels?.get(currentCameraId) ?: 0f,
                rawWhiteLevelMode = userPrefs?.rawWhiteLevelModes?.get(currentCameraId)
                    ?: RawWhiteLevelCorrection.MODE_DEFAULT,
                rawCustomWhiteLevel = userPrefs?.rawCustomWhiteLevels?.get(currentCameraId) ?: 0f,
                rawCfaCorrectionMode = cfaCorrectionMode,
                cameraId = currentCameraId,
                rawBlackBorderCrop = settings.blackBorderCrop,
                rawRenderingEngine = resolveCaptureRawRenderingEngine(userPrefs),
                rawToneMappingParameters = rawToneMappingParameters,
                rawOutputUpscaleMode = rawUpscaleMode,
                spectralFilmStock = spectralFilmSettings.stock,
                spectralFilmPrint = spectralFilmSettings.print,
                spectralFilmParameters = spectralFilmSettings.tuning.encodeParameters(),
                fotufilmDocument = resolveRawFotufilmDocument(userPrefs)?.toJson(),
                width = MultiFrameConfig.scaledRawOutputDimension(images[0].width, superResScale),
                height = MultiFrameConfig.scaledRawOutputDimension(images[0].height, superResScale),
                ratio = aspectRatio,
                rotation = rotation,
                deviceModel = DeviceUtil.model,
                brand = captureInfo.make,
                dateTaken = captureInfo.captureTime,
                latitude = captureInfo.latitude,
                longitude = captureInfo.longitude,
                altitude = captureInfo.altitude,
                iso = captureInfo.iso,
                shutterSpeed = captureInfo.formatExposureTime(),
                focalLength = captureInfo.formatFocalLength(),
                focalLength35mm = captureInfo.formatFocalLength35mm(),
                aperture = captureInfo.formatAperture(),
                exposureBias = captureExposureBias,
                droMode = droModeString,
                isMirrored = shouldMirror,
                colorSpace = captureInfo.colorSpace,
                computationalAperture = aperture,
                computationalBokehStyle = portraitBokehStyle(settings.state, settings.preferences),
                focusPointX = settings.state.focusPoint?.first,
                focusPointY = settings.state.focusPoint?.second,
                manualHdrEffectEnabled = defaultHdrEffectEnabled,
                captureMode = if (isRawStack) null else "jpg_max",
                multipleExposureFrameCount = frames.size,
            )

            val livePhotoVideoDeferred = settings.livePhotoVideo

            val photoId = GalleryManager.preparePhoto(
                context,
                metadata,
                captureResult,
                settings.displayThumbnail,
                settings.state.isLivePhotoEnabled,
                superResScale,
                includeCropRegionInOutputSize = images.firstOrNull()?.let {
                    shouldIncludeCropRegionInOutputSize(it.format)
                } ?: false,
                photoId = settings.photoId,
            )
            if (photoId == null) {
                PLog.e(TAG, "Failed to save burst image")
                _burstNotSavedEvent.tryEmit(Unit)
                return
            }
            // A one-frame stack is the camera's frame already.
            if (!isRawStack && images.size > 1) {
                saveCameraFrameJpeg(settings, images.first(), rotation, aspectRatio, shouldMirror, captureInfo.colorSpace)
            }

            withContext(Dispatchers.IO) {
                GalleryManager.saveVideo(context, photoId, livePhotoVideoDeferred)

                GalleryManager.saveStackedPhoto(
                    context,
                    photoId,
                    images,
                    rotation,
                    aspectRatio,
                    characteristics,
                    captureResult,
                    shouldAutoSave,
                    contentRepository.photoProcessor,
                    sharpeningValue,
                    noiseReductionValue,
                    chromaNoiseReductionValue,
                    photoQualityValue,
                    useSuperResolution = useSuperRes,
                    superResolutionScale = superResScale,
                    exposureBias = captureExposureBias,
                    captureExposureCompensationEv = captureExposureCompensationEv,
                    exportDngWithRawExport = settings.preferences.exportDngWithRawExport,
                    capturePreviewThumbnail = settings.originalThumbnail,
                    rawStackFrames = frames,
                    rawMaxHdrFusionEnabled = rawMaxHdrFusionEnabled,
                    rawMaxSpatialOutputMode = rawSpatialOutputMode,
                    rawMaxMergeMethod = rawMaxMergeMethod,
                    brightenGain = settings.state.nightBrightenGain,
                    useDynamicWhiteLevel = captureInfo.useDynamicRawWhiteLevel,
                    rawNoiseProfileId = settings.rawTuningSettings.rawNoiseProfileId,
                    imagingTuning = settings.rawTuningImaging.profile,
                    imagingTuningJson = settings.rawTuningImaging.json,
                )
            }
            // A failed RAW merge returns without writing an image; it must not count as saved.
            if (isRawStack && !withContext(Dispatchers.IO) { GalleryManager.hasSavedImage(context, photoId) }) {
                PLog.e(TAG, "Failed to save burst image")
                _burstNotSavedEvent.tryEmit(Unit)
                if (captureInfo.isUltraHighResolutionRaw) {
                    PLog.e(TAG, "Ultra-high-resolution RAW burst did not publish a JPEG: $photoId")
                    GalleryManager.deletePhotoOnly(context, photoId)
                    _ultraHighResolutionFailureEvent.emit(false)
                }
                return
            }
            PLog.d(TAG, "Image saved: $photoId, LUT: $lutIdToSave, Frame: $frameIdToSave")
            markCapturedThumbnailSaved(settings, photoId)
            _imageSavedEvent.emit(photoId)
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to save image", e)
            _burstNotSavedEvent.tryEmit(Unit)
        }
    }

    private suspend fun processHdrBracket(
        images: List<SafeImage>,
        captureResults: List<CaptureResult?>,
        zeroEvFrameCount: Int,
        expectedFrameCount: Int,
        referenceTimestampNs: Long?,
        zslFramesBeforePress: Int,
        captureInfo: CaptureInfo,
        characteristics: CameraCharacteristics?,
        captureResult: CaptureResult?,
        settings: CaptureSettingsSnapshot,
    ) {
        val orderedFrames = orderHdrBracketFramesByTimestamp(images, captureResults, referenceTimestampNs)
        val orderedImages = orderedFrames.images
        val orderedCaptureResults = orderedFrames.captureResults
        var imagesHandedToGallery = false
        try {
            if (orderedImages.size != expectedFrameCount) return
            val context = getApplication<Application>()
            val shouldAutoSave = settings.preferences.autoSaveAfterCapture && captureForCaller == null
            val sharpeningValue = 0f
            val noiseReductionValue = 0f
            val chromaNoiseReductionValue = 0f
            val photoQualityValue = settings.preferences.photoQuality
            val baseImage = orderedImages[HDR_BRACKET_ZERO_INDEX]
            val useSuperRes = false
            val superResScale = 1.0f
            val captureMode = "jpg_max"
            val metadataCaptureInfo = captureInfo
            val metadata = buildPhotoMetadata(
                width = (baseImage.width.toFloat() * superResScale).roundToInt(),
                height = (baseImage.height.toFloat() * superResScale).roundToInt(),
                captureInfo = metadataCaptureInfo,
                sharpeningValue = sharpeningValue,
                noiseReductionValue = noiseReductionValue,
                chromaNoiseReductionValue = chromaNoiseReductionValue,
                captureMode = captureMode,
                multipleExposureFrameCount = expectedFrameCount,
                zslFramesBeforePress = zslFramesBeforePress,
                settings = settings,
            )

            val photoId = GalleryManager.preparePhoto(
                context,
                metadata,
                null,
                settings.displayThumbnail,
                false,
                superResScale,
                includeCropRegionInOutputSize = false,
                photoId = settings.photoId,
            ) ?: return

            val aspectRatio = metadata.ratio ?: settings.state.aspectRatio
            val colorSpace = android.graphics.ColorSpace.get(metadataCaptureInfo.colorSpace)
            saveCameraFrameJpeg(
                settings,
                orderedImages[HDR_BRACKET_ZERO_INDEX],
                metadata.rotation,
                aspectRatio,
                metadata.isMirrored,
                metadataCaptureInfo.colorSpace,
            )
            imagesHandedToGallery = true
            withContext(Dispatchers.IO) {
                var fusedBitmap: Bitmap? = null
                try {
                    fusedBitmap = GalleryManager.composeHdrBracketPhoto(
                        images = orderedImages,
                        captureResults = orderedCaptureResults,
                        zeroEvFrameCount = zeroEvFrameCount,
                        rotation = metadata.rotation,
                        aspectRatio = aspectRatio,
                        shouldMirror = metadata.isMirrored,
                        useSuperResolution = useSuperRes,
                        colorSpace = colorSpace
                    )
                    // The merge is done: brackets and renders need not wait for the save.
                    RenderQueue.shotFreed(getApplication(), photoId)
                    val outputBitmap = fusedBitmap ?: return@withContext

                    GalleryManager.saveBitmapPhoto(
                        context,
                        photoId,
                        outputBitmap,
                        shouldAutoSave,
                        contentRepository.photoProcessor,
                        sharpeningValue,
                        noiseReductionValue,
                        chromaNoiseReductionValue,
                        photoQualityValue
                    )
                    PLog.d(TAG, "HDR bracket image saved: $photoId, characteristics=${characteristics != null}, result=${captureResult != null}")
                } catch (e: Exception) {
                    PLog.e(TAG, "Failed to process HDR bracket", e)
                } finally {
                    fusedBitmap?.takeIf { !it.isRecycled }?.recycle()
                }
            }
            PLog.d(TAG, "Image saved: $photoId, HDR mode: $captureMode")
            markCapturedThumbnailSaved(settings, photoId)
            _imageSavedEvent.emit(photoId)
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to process HDR bracket", e)
        } finally {
            if (!imagesHandedToGallery) {
                orderedImages.forEach { it.close() }
            }
        }
    }

    private fun orderHdrBracketFramesByTimestamp(
        images: List<SafeImage>,
        captureResults: List<CaptureResult?>,
        referenceTimestampNs: Long?,
    ): HdrBracketFrameOrder {
        val frames = images.mapIndexed { index, image ->
            val result = captureResults.getOrNull(index)
            HdrBracketFrame(
                image = image,
                captureResult = result,
                originalIndex = index,
                timestamp = result?.get(CaptureResult.SENSOR_TIMESTAMP) ?: image.timestamp
            )
        }
        val chronologicalFrames = frames.sortedWith(
            compareBy<HdrBracketFrame> { it.timestamp }
                .thenBy { it.originalIndex }
        )
        // Stream 0 EV frames precede the press; starting at the press frame makes it the reference and keeps the
        // long and short frames right after it, where they are without stream frames.
        val pressIndex = referenceTimestampNs
            ?.let { ts -> chronologicalFrames.indexOfFirst { it.timestamp == ts } }
            ?.takeIf { it > 0 } ?: 0
        val sortedFrames = chronologicalFrames.drop(pressIndex) + chronologicalFrames.take(pressIndex)
        val sortedOrder = sortedFrames.map { it.originalIndex }
        val originalOrder = frames.map { it.originalIndex }
        if (sortedOrder != originalOrder) {
            PLog.d(
                TAG,
                "HDR bracket frames reordered by timestamp: " +
                        sortedFrames.joinToString { "${it.originalIndex}:${it.timestamp}" }
            )
        }
        return HdrBracketFrameOrder(
            images = sortedFrames.map { it.image },
            captureResults = sortedFrames.map { it.captureResult }
        )
    }

    private fun captureExposureProduct(result: CaptureResult): Double? {
        return RawExposureMath.productOrNull(
            exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
            sensitivityIso = result.get(CaptureResult.SENSOR_SENSITIVITY),
        )
    }

    private suspend fun prepareBurst(context: Context, photoId: String, image: SafeImage, captureInfo: CaptureInfo, settings: CaptureSettingsSnapshot) {
        // 保存当前配置信息
        val lutIdToSave = settings.lutId
        val aspectRatio = settings.state.aspectRatio
        val frameIdToSave = settings.frameId
        val userPrefs: UserPreferences? = settings.preferences
        val isRawCapture = isRawCaptureFormat(image.format)
        val sharpeningValue = resolveCaptureSharpening(
            isRawCapture = isRawCapture,
            tuning = settings.rawTuningSettings,
        )
        val denoiseStrengths = resolveCaptureDenoiseStrengths(
            isRawCapture = isRawCapture,
            isMergedCapture = true,
            tuning = settings.rawTuningSettings,
        )
        val noiseReductionValue = denoiseStrengths.editableLuma
        val chromaNoiseReductionValue = denoiseStrengths.editableChroma
        val currentCameraId = settings.cameraId

        // 计算旋转角度
        val sensorOrientation = settings.sensorOrientation
        val lensFacing = settings.lensFacing
        val deviceRotation = settings.deviceRotation

        // 基础旋转角度计算
        val baseRotation = if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
            (sensorOrientation - deviceRotation + 360) % 360
        } else {
            (sensorOrientation + deviceRotation) % 360
        }

        // 获取用户配置的摄像头方向偏移
        val orientationOffset = settings.photoOrientationOffset(captureInfo)

        // 应用方向偏移
        val rotation = (baseRotation + orientationOffset) % 360

        val shouldMirror = lensFacing == CameraCharacteristics.LENS_FACING_FRONT &&
                settings.preferences.mirrorFrontCamera

        val aperture = if (settings.state.isVirtualApertureEnabled) settings.state.virtualAperture else null
        val baselineTarget = if (isRawCapture) {
            BaselineColorCorrectionTarget.RAW
        } else {
            null
        }
        val rawToneMappingParameters = resolveCaptureRawToneMappingParameters(
            userPrefs, currentCameraId, settings.sensorSizeGroup,
        )
        val defaultHdrEffectEnabled = defaultHdrEffectEnabled(
            hasEmbeddedGainmap = false,
            userPrefs = userPrefs,
        )
        val baselineMetadata = resolveBaselineMetadata(baselineTarget, userPrefs)
        val effectiveRawAutoExposure = resolveEffectiveRawAutoExposure(userPrefs)
        val spectralFilmSettings = resolveRawSpectralFilmSettings(userPrefs)

        // 创建统一的 PhotoMetadata，包含编辑配置和拍摄信息
        val metadata = MediaMetadata(
            lutId = lutIdToSave,
            frameId = frameIdToSave,
            colorRecipeParams = settings.recipe,
            photoColorRecipeEdits = settings.photoColorRecipeEdits,
            baselineTarget = baselineMetadata?.first,
            baselineLutId = baselineMetadata?.second,
            baselineColorRecipeParams = baselineMetadata?.third,
            sharpening = sharpeningValue,
            noiseReduction = noiseReductionValue,
            chromaNoiseReduction = chromaNoiseReductionValue,
            rawDenoiseValue = denoiseStrengths.bakedLuma,
            rawChromaDenoiseValue = denoiseStrengths.bakedChroma,
            captureNoiseReductionLevel = settings.state.nrLevel,
            rawDcpId = userPrefs?.rawDcpIdForLens(currentCameraId),
            rawHncsProfileId = userPrefs?.rawHncsProfileId,
            rawHncsRenderIntent = userPrefs?.rawHncsRenderIntent
                ?: HncsRenderIntent.Standard,
            rawHncsFilmCurveMode = userPrefs?.rawHncsFilmCurveMode
                ?: HncsFilmCurveMode.Standard,
            rawExposureCompensation = userPrefs?.rawExposureCompensation ?: 0f,
            rawAutoExposure = effectiveRawAutoExposure,
            customProperties = rawProcessingMetadataProperties(userPrefs),
            rawHighlightsAdjustment = userPrefs?.rawHighlightsAdjustment ?: 0f,
            rawShadowsAdjustment = userPrefs?.rawShadowsAdjustment ?: 0f,
            rawBlackPointCorrection = userPrefs?.rawBlackPointCorrection ?: 0f,
            rawWhitePointCorrection = userPrefs?.rawWhitePointCorrection ?: 0f,
            rawLensShadingCorrectionEnabled = userPreferencesRepository.latest().rawLensShadingCorrectionEnabled,
            rawBlackLevelMode = userPrefs?.rawBlackLevelModes?.get(currentCameraId) ?: "Default",
            rawCustomBlackLevel = userPrefs?.rawCustomBlackLevels?.get(currentCameraId) ?: 0f,
            rawWhiteLevelMode = userPrefs?.rawWhiteLevelModes?.get(currentCameraId)
                ?: RawWhiteLevelCorrection.MODE_DEFAULT,
            rawCustomWhiteLevel = userPrefs?.rawCustomWhiteLevels?.get(currentCameraId) ?: 0f,
            rawCfaCorrectionMode = userPrefs?.rawCfaCorrectionModes?.get(currentCameraId) ?: RawCfaCorrection.MODE_DEFAULT,
            cameraId = currentCameraId,
            rawBlackBorderCrop = settings.blackBorderCrop,
            rawRenderingEngine = resolveCaptureRawRenderingEngine(userPrefs),
            rawToneMappingParameters = rawToneMappingParameters,
            rawOutputUpscaleMode = settings.rawTuningSettings.rawOutputUpscaleMode,
            spectralFilmStock = spectralFilmSettings.stock,
            spectralFilmPrint = spectralFilmSettings.print,
            spectralFilmParameters = spectralFilmSettings.tuning.encodeParameters(),
            fotufilmDocument = resolveRawFotufilmDocument(userPrefs)?.toJson(),
            width = image.width,
            height = image.height,
            ratio = aspectRatio,
            rotation = rotation,
            deviceModel = DeviceUtil.model,
            brand = captureInfo.make,
            dateTaken = captureInfo.captureTime,
            latitude = captureInfo.latitude,
            longitude = captureInfo.longitude,
            altitude = captureInfo.altitude,
            iso = captureInfo.iso,
            shutterSpeed = captureInfo.formatExposureTime(),
            focalLength = captureInfo.formatFocalLength(),
            focalLength35mm = captureInfo.formatFocalLength35mm(),
            aperture = captureInfo.formatAperture(),
            isMirrored = shouldMirror,
            colorSpace = captureInfo.colorSpace,
            computationalAperture = aperture,
            computationalBokehStyle = portraitBokehStyle(settings.state, settings.preferences),
            focusPointX = settings.state.focusPoint?.first,
            focusPointY = settings.state.focusPoint?.second,
            manualHdrEffectEnabled = defaultHdrEffectEnabled
        )

        GalleryManager.preparePhoto(
            context,
            metadata,
            null,
            settings.displayThumbnail,
            false,
            1.0f,
            photoId = photoId
        )
    }

    fun getAvailableFocalLengths(): List<Float> {
        val currentState = state.value
        val availableCameras = currentState.availableCameras
        if (availableCameras.isEmpty()) return emptyList()

        val mainCamera = availableCameras.find {
            it.lensType == LensType.BACK_MAIN
        } ?: availableCameras.firstOrNull { it.lensFacing == CameraCharacteristics.LENS_FACING_BACK }
        ?: return emptyList()

        if (mainCamera.focalLength35mmEquivalent <= 0) return emptyList()

        val lensZoomStops = calculateLensZoomStops(availableCameras, mainCamera)
        val stops = lensZoomStops.toMutableList()
        addDefaultMinimumZoomStop(stops, lensZoomStops, mainCamera)

        return stops
            .map { it * mainCamera.focalLength35mmEquivalent }
            .distinctBy { it.roundToInt() }
            .sorted()
    }

    /**
     * 保存从外部选择的背景图
     */
    fun saveCustomBackgroundImage(uri: Uri) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                try {
                    val context = getApplication<Application>()
                    val inputStream = context.contentResolver.openInputStream(uri)
                    if (inputStream != null) {
                        val backgroundDir = File(context.filesDir, "backgrounds")
                        if (!backgroundDir.exists()) {
                            backgroundDir.mkdirs()
                        }
                        val fileName = "custom_bg_${System.currentTimeMillis()}.jpg"
                        val outputFile = File(backgroundDir, fileName)
                        inputStream.use { input ->
                            outputFile.outputStream().use { output ->
                                input.copyTo(output)
                            }
                        }
                        userPreferencesRepository.update { backgroundImage = outputFile.absolutePath }
                    }
                } catch (e: Exception) {
                    PLog.e(TAG, "Failed to save custom background image", e)
                }
            }
        }
    }

    fun setCaptureButtonColor(color: Int) {
        viewModelScope.launch {
            userPreferencesRepository.update {
                captureButtonColor = color
                captureButtonStyle = CaptureButtonStyle.COLOR
            }
        }
    }

    fun saveCustomCaptureButtonImage(uri: Uri) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val context = getApplication<Application>()
                val imageDirectory = File(context.filesDir, "capture_buttons")
                val outputFile = File(
                    imageDirectory,
                    "capture_button_${UUID.randomUUID()}.image"
                )
                try {
                    if (!imageDirectory.exists() && !imageDirectory.mkdirs()) {
                        throw IllegalStateException(
                            "Unable to create capture button image directory"
                        )
                    }
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        outputFile.outputStream().use(input::copyTo)
                    } ?: throw IllegalArgumentException("Unable to open selected image")

                    val previousPath = userPreferencesRepository.userPreferences
                        .first()
                        .captureButtonImagePath
                    userPreferencesRepository.update {
                        captureButtonImagePath = outputFile.absolutePath
                        captureButtonStyle = CaptureButtonStyle.IMAGE
                    }

                    runCatching {
                        previousPath
                            ?.let(::File)
                            ?.takeIf {
                                it != outputFile &&
                                    it.parentFile?.canonicalFile == imageDirectory.canonicalFile
                            }
                            ?.delete()
                    }.onFailure {
                        PLog.w(TAG, "Failed to remove previous capture button image", it)
                    }
                } catch (e: Exception) {
                    outputFile.delete()
                    PLog.e(TAG, "Failed to save custom capture button image", e)
                }
            }
        }
    }

    fun onShutterAnimationTriggered() {
        _canStartShutterAnimation.value = true
    }

    override fun onCleared() {
        super.onCleared()
        undoCallerSession()
        cameraController.onEnhancedStabilizationUnavailable = null
        cameraController.onVideoStoppedForHeat = null
        videoHeatJob?.cancel()
        cameraController.onRawPreviewFallback = null
        cameraReopenJob?.cancel()
        cameraErrorRecoveryJob?.cancel()
        previewEyeFocusProcessor.close()
        locationManager.stopUpdates()
        cameraController.release()
        contentRepository.lutManager.clearCache()
        contentRepository.frameManager.clearCache()
        shutterSoundPlayer.release()
        videoAudioInputManager.release()

        // Accepted photo jobs retain their own images until the process-wide queue finishes.
        burstImageCount = 0
        multipleExposureState.previewBitmap?.recycle()
        multipleExposureState.sessionId?.let { GalleryManager.clearMultipleExposureSession(getApplication(), it) }
    }

    /**
     * 设置当前 RAW 动态范围
     */
    fun setDroMode(mode: String) {
        viewModelScope.launch {
            applyCameraFeatureUpdate(
                CameraFeatureUpdate(droMode = SettingValue(mode))
            )
        }
    }

    fun togglePhantomMode() {
        val newMode = !userPreferencesRepository.current.phantomMode
        viewModelScope.launch {
            userPreferencesRepository.update { phantomMode = newMode }
        }
    }

    fun setDefaultVirtualAperture(aperture: Float) {
        applyDefaultVirtualAperture(aperture)
        userPreferencesRepository.updateAsync { defaultVirtualAperture = aperture }
    }

    private fun applyDefaultVirtualAperture(aperture: Float) {
        val enabled = aperture > 0f && DepthModelManager.isInstalled(getApplication())
        setVirtualApertureAuto(enabled)
        if (enabled) {
            setAperture(aperture)
        }
    }

    /**
     * 设置 Widget 主题
     */
    fun setWidgetTheme(theme: com.hinnka.mycamera.data.WidgetTheme) {
        viewModelScope.launch {
            userPreferencesRepository.update { widgetTheme = theme }
            // 通知 Widget 更新
            val intent = Intent(
                getApplication<Application>(),
                PhantomWidgetProvider::class.java
            ).apply {
                action = android.appwidget.AppWidgetManager.ACTION_APPWIDGET_UPDATE
                val ids = android.appwidget.AppWidgetManager.getInstance(getApplication())
                    .getAppWidgetIds(
                        android.content.ComponentName(
                            getApplication(),
                            PhantomWidgetProvider::class.java
                        )
                    )
                putExtra(android.appwidget.AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
            }
            getApplication<Application>().sendBroadcast(intent)
        }
    }

    /**
     * 获取 LUT 的 .cube 字符串内容
     */
    suspend fun getLutCubeString(lutId: String): String? = withContext(Dispatchers.IO) {
        val lutInfo = contentRepository.lutManager.getLutInfo(lutId) ?: return@withContext null
        val lutConfig = contentRepository.lutManager.loadLut(lutId) ?: return@withContext null

        val floatBuffer = lutConfig.toFloatBuffer()
        val floatArray = FloatArray(floatBuffer.capacity())
        floatBuffer.position(0)
        floatBuffer.get(floatArray)

        LutGenerator.exportToCubeString(floatArray, lutConfig.size, lutInfo.getName())
    }

    /**
     * 将 LUT（含色彩配方）导出为 .plut v4 字节数组
     * 若该 LUT 没有色彩配方则导出为标准 v3 格式
     */
    suspend fun exportLutToPlut(lutId: String): ByteArray? = withContext(Dispatchers.IO) {
        val lutConfig = contentRepository.lutManager.loadLut(lutId) ?: return@withContext null
        val recipe = contentRepository.lutManager.loadColorRecipeParams(lutId)
        val recipeJson = if (!recipe.isDefault()) recipe.toJson() else null

        val outputStream = java.io.ByteArrayOutputStream()
        LutConverter.exportToPlut(lutConfig, outputStream, recipeJson)
        outputStream.toByteArray()
    }

    /**
     * 导出原始无损 .cube 字节数组
     */
    suspend fun exportLutToCube(lutId: String): ByteArray? = withContext(Dispatchers.IO) {
        getLutCubeString(lutId)?.toByteArray(Charsets.UTF_8)
    }

    /**
     * 将 LUT 和色彩配方永久烘焙并导出为标准 .cube 字节数组
     */
    suspend fun exportBakedLutToCube(lutId: String): ByteArray? = withContext(Dispatchers.IO) {
        val lutConfig = contentRepository.lutManager.loadLut(lutId) ?: return@withContext null
        val recipe = contentRepository.lutManager.loadColorRecipeParams(lutId)

        try {
            val lutInfo = contentRepository.lutManager.getLutInfo(lutId)
            val name = lutInfo?.getName() ?: "BakedLUT"
            BakedLutExporter.exportBakedCube(getApplication(), lutConfig, recipe, name)
        } catch (e: Exception) {
            PLog.e("CameraViewModel", "Failed to bake LUT to cube", e)
            null
        }
    }

    /**
     * 将 LUT 和色彩配方永久烘焙并导出为 HALD CLUT .png 字节数组
     */
    suspend fun exportBakedLutToHaldPng(lutId: String): ByteArray? = withContext(Dispatchers.IO) {
        val lutConfig = contentRepository.lutManager.loadLut(lutId) ?: return@withContext null
        val recipe = contentRepository.lutManager.loadColorRecipeParams(lutId)

        try {
            BakedLutExporter.exportBakedHaldPng(getApplication(), lutConfig, recipe)
        } catch (e: Exception) {
            PLog.e("CameraViewModel", "Failed to bake LUT to HALD PNG", e)
            null
        }
    }

    suspend fun exportFrameToJson(frame: FrameInfo): ByteArray? = withContext(Dispatchers.IO) {
        contentRepository.getCustomImportManager().exportFrameJson(frame)
    }

    /**
     * 从导入的 .plut URI 中提取嵌入的色彩配方并保存到指定 LUT（仅 v4 文件含有配方）
     */
    suspend fun extractAndSaveColorRecipeFromPlut(lutId: String, uri: Uri) = withContext(Dispatchers.IO) {
        try {
            val recipeJson = getApplication<Application>().contentResolver
                .openInputStream(uri)?.use { LutConverter.extractRecipeJsonFromPlut(it) }
                ?: return@withContext
            val params = ColorRecipeParams.fromJson(recipeJson)
            contentRepository.lutManager.saveColorRecipeParams(lutId, params)
        } catch (e: Exception) {
            PLog.e("CameraViewModel", "Failed to extract recipe from plut", e)
        }
    }

}

private fun shouldIncludeCropRegionInOutputSize(imageFormat: Int): Boolean {
    return when (imageFormat) {
        ImageFormat.RAW_SENSOR,
        ImageFormat.RAW10,
        ImageFormat.RAW12 -> true

        else -> false
    }
}

/**
 * Index of the lowest gyro motion score among the first [candidates] frames that have one. While
 * the first frame has a score it stays the reference unless another frame's score is below
 * [minGain] times its own. Without one (the gyro can start after the first frame when the burst
 * follows the tap at once) the first frame gives its place to the next one and the steadiest
 * covered frame wins: the first frame carries the tap's shake, so it is a poor default anyway.
 * Returns 0 when no frame has a score.
 */
internal fun steadiestGyroScoreIndex(scores: List<Float?>, minGain: Float, candidates: Int): Int {
    if (scores.isEmpty()) return 0
    val considered = scores.take(if (scores[0] == null) candidates + 1 else candidates)
    val best = considered.indices.filter { considered[it] != null }.minByOrNull { considered[it]!! } ?: return 0
    val first = considered[0] ?: return best
    return if (considered[best]!! < first * minGain) best else 0
}
