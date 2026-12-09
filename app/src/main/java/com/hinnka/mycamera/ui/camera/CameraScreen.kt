package com.hinnka.mycamera.ui.camera

import androidx.activity.compose.BackHandler
import com.hinnka.mycamera.ml.DepthModelManager
import com.hinnka.mycamera.ml.DepthModelDownloadState
import com.hinnka.mycamera.ui.prefs.rememberUserPreferencesRepository
import com.hinnka.mycamera.data.UserPreferences
import com.hinnka.mycamera.data.ZoomControl
import com.hinnka.mycamera.ui.prefs.rememberPreference
import com.hinnka.mycamera.ui.prefs.preferenceValue
import android.hardware.camera2.CaptureRequest
import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.paint
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.hinnka.mycamera.ui.gallery.HeldFrameDim
import com.hinnka.mycamera.ui.gallery.PHOTO_MORPH_MS
import com.hinnka.mycamera.ui.gallery.PhotoMorphEasing
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import coil.compose.AsyncImage
import com.hinnka.mycamera.ui.theme.AccentColor
import com.hinnka.mycamera.MyCameraApplication
import com.hinnka.mycamera.R
import com.hinnka.mycamera.processor.BokehStyle
import com.hinnka.mycamera.camera.AspectRatio
import com.hinnka.mycamera.camera.CameraState
import com.hinnka.mycamera.camera.DeviceQuirks
import com.hinnka.mycamera.camera.MultiFrameConfig
import com.hinnka.mycamera.camera.FocusPointSource
import com.hinnka.mycamera.camera.LensType
import com.hinnka.mycamera.camera.MeteringMode
import com.hinnka.mycamera.camera.PhotoCaptureProgress
import com.hinnka.mycamera.data.CaptureButtonStyle
import com.hinnka.mycamera.data.DevelopAnimationStyle
import com.hinnka.mycamera.model.CameraPreset
import com.hinnka.mycamera.model.ColorRecipeParams
import com.hinnka.mycamera.raw.SpectralFilmSelection
import com.hinnka.mycamera.render.RenderQueue
import com.hinnka.mycamera.gallery.GalleryManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.hinnka.mycamera.ui.components.*
import com.hinnka.mycamera.utils.OrientationObserver
import com.hinnka.mycamera.utils.PLog
import com.hinnka.mycamera.utils.StartupGate
import com.hinnka.mycamera.utils.VibrationHelper
import com.hinnka.mycamera.viewmodel.CameraViewModel
import com.hinnka.mycamera.viewmodel.GalleryViewModel
import com.hinnka.mycamera.slowmotion.BurstPhase
import com.hinnka.mycamera.video.CaptureMode
import com.hinnka.mycamera.video.VideoAspectRatio
import com.hinnka.mycamera.video.VideoFpsPreset
import com.hinnka.mycamera.video.VideoLogProfile
import com.hinnka.mycamera.video.VideoResolutionPreset
import com.hinnka.mycamera.video.VideoStabilizationMode
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import java.io.File
import kotlin.math.*
import com.hinnka.mycamera.ui.icons.AppIcons
import com.hinnka.mycamera.ui.components.EdgeRingStyle
import com.hinnka.mycamera.ui.components.ThumbnailCorner
import com.hinnka.mycamera.ui.components.ThumbnailEdgeRing
import com.hinnka.mycamera.ui.settings.SettingsTarget
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.foundation.Canvas

/**
 * 主相机界面
 */
enum class ActivePanel {
    NONE,
    SETTINGS,
    FILTERS,
    EDIT,
    PRESETS
}

internal enum class CameraShootingMode {
    NIGHT,
    PORTRAIT,
    PROFESSIONAL,
    PHOTO,
    VIDEO
}

private const val PreviewTransitionRevealDurationMillis = 130
private const val HeldFrameRevealTimeoutMillis = 2_500L
private const val PreviewMorphDurationMillis = 280
private val ShortPictureTopLineGap = 13.dp
// XPAN's own controls come and go with the same fade as the camera screen returning from the viewer.
private val XpanPartsFade = tween<Float>(PHOTO_MORPH_MS, easing = PhotoMorphEasing)
private val XpanPartsMove = tween<androidx.compose.ui.unit.Dp>(PHOTO_MORPH_MS, easing = PhotoMorphEasing)

// Where the XPAN side bars were last laid out, so they can fade out in place after XPAN is left.
private class XpanSideLayout(val cardHeight: Dp, val sideControlsHeight: Dp, val sideWidth: Dp)
// The picture card's size and place, kept so a ratio slide can start from what is shown.
private class CardLayout(val width: Dp, val height: Dp, val top: Dp)
private const val ControlsArrivalDurationMillis = 200
private val ControlsArrivalEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

// The controls rise and fade in once per app start, not again after the gallery or a mode switch.
private var controlsArrivalPlayed = false
// Whether the manual values show, per shooting mode, for this app run: Pro opens with them, the others
// without, and a swipe that hides or shows them is remembered until the app restarts.
private val manualControlsShownByMode = mutableMapOf<CameraShootingMode, Boolean>()
private const val ZoomStopAnimationCompletionThreshold = 0.001f
/** Volume-key zoom speed: 1x to 4x in two seconds. */
private const val VOLUME_ZOOM_DOUBLINGS_PER_SECOND = 1f
private const val RawCaptureTapDebounceMillis = 1000L
private const val DefaultShutterSpeedNs = 1_000_000_000f / 60f
private const val DefaultIso = 100f
private const val DefaultAwbTemperature = 5000f
private const val DefaultFocusDistance = 0f
private val XpanViewfinderInnerBorder = 4.dp
private val XpanSideControlReservedWidth = 56.dp
private const val ManualValuesIdleMs = 5_000L

private fun formatVirtualApertureFStop(aperture: Float): String {
    val rounded = aperture.roundToInt()
    return if (aperture == rounded.toFloat()) rounded.toString() else aperture.toString()
}

/**
 * The picture starts below a display cutout only. The status bar is hidden and shows transiently on a
 * swipe; following its inset would make the picture jump while it shows.
 */
@Composable
private fun cameraTopCutoutInset(): Dp = with(LocalDensity.current) {
    WindowInsets.displayCutout.getTop(this).toDp()
}

private fun Bitmap.copyForCaptureAnimation(): Bitmap? {
    if (isRecycled) return null
    val copyConfig = if (config == Bitmap.Config.HARDWARE) {
        Bitmap.Config.ARGB_8888
    } else {
        config ?: Bitmap.Config.ARGB_8888
    }
    return copy(copyConfig, false) ?: copy(Bitmap.Config.ARGB_8888, false)
}

private fun Bitmap.recycleIfAlive() {
    if (!isRecycled) {
        recycle()
    }
}

@Composable
private fun PanelDismissPreviewOverlay(
    bounds: Rect?,
    parentBounds: Rect?,
    dimBackground: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bounds = bounds ?: return
    if (bounds.width <= 0f || bounds.height <= 0f) return

    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val density = LocalDensity.current
    val parentLeft = parentBounds?.left ?: 0f
    val parentTop = parentBounds?.top ?: 0f
    val width = with(density) { bounds.width.toDp() }
    val height = with(density) { bounds.height.toDp() }

    Box(
        modifier = modifier
            .offset {
                IntOffset(
                    x = (bounds.left - parentLeft).roundToInt(),
                    y = (bounds.top - parentTop).roundToInt()
                )
            }
            .size(width = width, height = height)
            .then(
                if (dimBackground) {
                    Modifier.background(Color.Black.copy(alpha = 0.6f))
                } else {
                    Modifier
                }
            )
            .pointerInput(Unit) {
                detectTapGestures {
                    currentOnDismiss()
                }
            }
    )
}

/** The camera is showing over the lock screen: only the camera itself is open until the phone is unlocked. */
val LocalPhoneLocked = compositionLocalOf { false }

@Composable
fun CameraScreen(
    viewModel: CameraViewModel,
    galleryViewModel: GalleryViewModel,
    onGalleryClick: () -> Unit,
    onSettingsClick: () -> Unit,
    onOpenSettingsAt: (SettingsTarget) -> Unit = {},
    onFilterManagementClick: (String?) -> Unit,
    onFrameManagementClick: () -> Unit,
    onToolboxClick: () -> Unit,
    onPresetEditClick: (String?) -> Unit,
    onPresetManagementClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val preferencesRepository = rememberUserPreferencesRepository()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by viewModel.state.collectAsState()
    val isCameraInitialized by viewModel.isInitialized.collectAsState()
    val forCaller = LocalCaptureForCaller.current
    val controlsArrival = remember { Animatable(if (controlsArrivalPlayed) 1f else 0f) }
    LaunchedEffect(isCameraInitialized) {
        if (!isCameraInitialized || controlsArrivalPlayed) return@LaunchedEffect
        controlsArrivalPlayed = true
        controlsArrival.animateTo(1f, tween(ControlsArrivalDurationMillis, easing = ControlsArrivalEasing))
    }
    val galleryPhotos by galleryViewModel.photos.collectAsState()
    // The newest item, photo or video, that a pending delete has not hidden.
    val newestPhoto = galleryPhotos.firstOrNull { it.id !in galleryViewModel.hiddenPhotoIds }
    // A capture's preview waits for its own saved photo to load; once that photo is deleted it never will, so let
    // the preview go and show the newest item instead.
    LaunchedEffect(newestPhoto?.id) {
        val captured = viewModel.capturedThumbnail.value ?: return@LaunchedEffect
        val savedId = captured.savedPhotoId ?: return@LaunchedEffect
        if (galleryPhotos.none { it.id == savedId } || savedId in galleryViewModel.hiddenPhotoIds) {
            viewModel.acknowledgeCapturedThumbnail(captured.captureId)
        }
    }
    // Over the lock screen the thumbnail shows only what was taken since; older photos need the unlock.
    var shotSinceLaunch by remember { mutableStateOf(false) }
    val latestPhoto = newestPhoto.takeIf { !LocalPhoneLocked.current || shotSinceLaunch }
    val showLevelIndicator by preferenceValue { it.showLevelIndicator }
    val focusPeakingEnabled by preferenceValue { it.focusPeakingEnabled }
    val portraitQuickBlur by preferenceValue { it.portraitQuickBlur }
    val zoomControlChoice by preferenceValue { it.zoomControl }
    val portraitIntroSeen by preferenceValue { it.portraitIntroSeen }
    val portraitDepthReminderSeen by preferenceValue { it.portraitDepthReminderSeen }
    val proGuideSeen by preferenceValue { it.proGuideSeen }
    val basicsGuideSeen by preferenceValue { it.basicsGuideSeen }
    val portraitBokehStyle by preferenceValue { BokehStyle.fromPersistedName(it.portraitBokehStyle) }
    val eyeFocusEnabled by preferenceValue { it.eyeFocusEnabled }
    val keepScreenOn by preferenceValue { it.keepScreenOn }
    val lookSelection by viewModel.lutLookSelection.collectAsState()
    val currentLutId = lookSelection.lutId
    val currentLutLook by viewModel.currentLutLook.collectAsState()
    val lutSwipeState = rememberLutSwipeState()
    val currentRecipeParams = currentLutLook.recipe
    val activePresetId by preferenceValue { it.activePresetId }
    val activePresetModified by viewModel.isActivePresetModified.collectAsState()
    val customPresets by preferenceValue { it.customPresets }
    val currentBaselineRecipeParams by viewModel.currentBaselineRecipeParams.collectAsState()
    val categoryOrder by preferenceValue { it.categoryOrder }
    val useRaw by preferenceValue { it.useRaw }
    val useJpgMax by preferenceValue { it.useJpgMax }
    val jpgMultiFrameCount by preferenceValue { it.jpgMultiFrameDenoiseFrameCount }
    val multipleExposureCount by preferenceValue { it.multipleExposureCount }
    val hdrPlusFrameCount by preferenceValue { it.hdrPlusFrameCount }
    val mlAeMaxHdrRatio by preferenceValue { it.mlAeMaxHdrRatio }
    val useMultipleExposure by preferenceValue { it.useMultipleExposure }
    val useRawMax by preferenceValue { it.useRawMax }
    val ultraHdrEnabled by preferenceValue { it.ultraHdrGainMapEnabled }
    val useLivePhoto by preferenceValue { it.useLivePhoto }
    val enableDevelopAnimation by preferenceValue { it.enableDevelopAnimation }
    var showHistogram by rememberPreference(UserPreferences::showHistogram)
    var saveCameraJpeg by rememberPreference(UserPreferences::saveCameraJpeg)
    var videoTorchEnabled by rememberPreference(UserPreferences::videoTorchEnabled)
    var videoAudioInputId by rememberPreference(UserPreferences::videoAudioInputId)
    val developAnimationStyle by preferenceValue { it.developAnimationStyle }
    val phantomMode by preferenceValue { it.phantomMode }
    val topSheetAspectRatios by preferenceValue { it.topSheetAspectRatios }
    val videoCodec by preferenceValue { it.videoCodec }
    val videoAudioInputOptions by viewModel.videoAudioInputOptions.collectAsState()
    val phantomPipPreview by preferenceValue { it.phantomPipPreview }
    val rawDcpId by preferenceValue { it.rawDcpId }
    val rawDcpIdsByLens by preferenceValue { it.rawDcpIdsByLens }
    val rawHncsFilmCurveMode by preferenceValue { it.rawHncsFilmCurveMode }
    val rawExposureCompensation by preferenceValue { it.rawExposureCompensation }
    val rawColorEngine by preferenceValue { it.rawRenderingEngine }
    val rawToneMappingParameters by preferenceValue { it.rawToneMappingParameters }
    val rawSpectralFilmStock by preferenceValue { it.rawSpectralFilmStock }
    val rawSpectralFilmSelection by viewModel.rawSpectralFilmSelection.collectAsState()
    val rawSpectralFilmPrint by preferenceValue { it.rawSpectralFilmPrint }
    val rawFotufilmDocument by viewModel.rawFotufilmDocument.collectAsState()
    val multipleExposureState = viewModel.multipleExposureState
    val canStartShutterAnimation by viewModel.canStartShutterAnimation.collectAsState()
    val previewFrameRendered by viewModel.previewFrameRendered.collectAsState()
    val currentCaptureModeForEffects by rememberUpdatedState(state.captureMode)
    var previewRecipeParamsOverride by remember(currentLutId, activePresetId) {
        mutableStateOf<ColorRecipeParams?>(null)
    }
    var pendingCaptureAnimationBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var captureAnimationJob by remember { mutableStateOf<Job?>(null) }
    var cameraScreenBounds by remember { mutableStateOf<Rect?>(null) }
    var previewBounds by remember { mutableStateOf<Rect?>(null) }
    var viewfinderAreaBounds by remember { mutableStateOf<Rect?>(null) }
    // Photo: the preview surface fills the camera screen and keeps that size; the picture is cut out of it.
    var previewSurfaceBounds by remember { mutableStateOf<Rect?>(null) }
    var captureButtonBounds by remember { mutableStateOf<Rect?>(null) }
    val noteLine = remember { NoteLineState() }
    LaunchedEffect(state.slowMotion.resolutionNotice) { if (state.slowMotion.resolutionNotice > 0) noteLine.say(R.string.slow_motion_720_only) }
    LaunchedEffect(state.slowMotion.rateNotice) { if (state.slowMotion.rateNotice > 0) noteLine.say(R.string.video_rate_back_to_30) }
    val noteContext = LocalContext.current
    LaunchedEffect(state.stabiliseNotice) {
        val n = state.stabiliseNotice ?: return@LaunchedEffect
        val was = videoStabilizationModeLabel(noteContext, n.was)
        val now = videoStabilizationModeLabel(noteContext, n.now)
        noteLine.say(
            if (n.failed) noteContext.getString(R.string.video_stabilise_failed, was, now)
            else noteContext.getString(
                R.string.video_stabilise_not_here, was,
                if (n.resolution == VideoResolutionPreset.UHD_2160P) "4K" else n.resolution.displayName, n.fps, now,
            )
        )
    }
    // The shutter shows a cross while it waits for smiles; the note says why.
    LaunchedEffect(viewModel.smileWaiting) { if (viewModel.smileWaiting) noteLine.say(R.string.smile_waiting) }
    // Multiple exposure shots counted from the shutter press, so the actions, the count and the shutter ring answer
    // at once instead of when each frame is saved.
    var exposuresPressed by remember { mutableIntStateOf(0) }
    var exposuresSavedBefore by remember { mutableIntStateOf(0) }
    LaunchedEffect(multipleExposureState.capturedCount) {
        val saved = multipleExposureState.capturedCount
        // Undo, Discard and a finished picture lower the saved count; the presses follow it down.
        if (saved < exposuresSavedBefore) exposuresPressed = saved
        exposuresSavedBefore = saved
    }
    LaunchedEffect(exposuresPressed, multipleExposureState.capturedCount) {
        // A press whose shot never arrives (refused or failed) stops counting after 5 s.
        if (exposuresPressed > multipleExposureState.capturedCount) {
            delay(5000)
            exposuresPressed = multipleExposureState.capturedCount
        }
    }
    val exposureCount = maxOf(multipleExposureState.capturedCount, exposuresPressed)
    val snapshotFlash = remember { Animatable(0f) }
    var parameterBarTop by remember { mutableStateOf<Float?>(null) }
    var parameterRulerBounds by remember { mutableStateOf<Rect?>(null) }
    var galleryThumbnailBounds by remember { mutableStateOf<Rect?>(null) }
    var captureAnimationSnapshot by remember { mutableStateOf<CaptureAnimationSnapshot?>(null) }
    var previewTransitionActive by remember { mutableStateOf(true) }
    var previewTransitionRevealing by remember { mutableStateOf(false) }
    // A switch that only changes the pipeline (Photo <-> Pro) shows no cover; the controls change over the viewfinder.
    var previewTransitionCovered by remember { mutableStateOf(true) }
    // Back from the viewer: the frame held on the way there shows dimmed until the camera's first frame.
    val returnFrame = remember {
        viewModel.heldPreviewFrame.also {
            com.hinnka.mycamera.utils.PLog.i(com.hinnka.mycamera.viewmodel.THUMB_MOTION, "camera screen composed, held frame=${it != null}")
        }
    }
    val returnFrameImage = remember { returnFrame?.bitmap?.asImageBitmap() }
    // The frame being left, kept (cropped to the new viewfinder) under the cover until the live view lands.
    var previewTransitionFrame by remember { mutableStateOf(returnFrameImage) }
    var previewTransitionToken by remember { mutableIntStateOf(0) }
    var previewTransitionAwaitingResume by remember { mutableStateOf(false) }
    var previewTransitionSawPause by remember { mutableStateOf(false) }
    var hasPlayedInitialPreviewTransition by remember { mutableStateOf(false) }
    var rawCaptureTapLocked by remember { mutableStateOf(false) }
    var zoomStopAnimationJob by remember { mutableStateOf<Job?>(null) }
    val lensSwitchTransition = remember(viewModel, scope) { LensSwitchTransitionState(scope, viewModel) }

    DisposableEffect(lensSwitchTransition) {
        onDispose { lensSwitchTransition.cancel() }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        lensSwitchTransition.cancel()
        viewModel.setLocationTrackingForeground(false)
    }

    fun discardTransientLookEdits() {
        previewRecipeParamsOverride = null
    }

    LaunchedEffect(currentRecipeParams) {
        if (previewRecipeParamsOverride?.isSameAs(currentRecipeParams) == true) {
            previewRecipeParamsOverride = null
        }
    }

    // Surface may become ready while persisted camera settings are still being restored.
    // Retain the exact instance and open only after initialization has completed.
    var previewSurfaceTexture by remember { mutableStateOf<SurfaceTexture?>(null) }
    var isCameraPrepared by remember { mutableStateOf(false) }

    LaunchedEffect(isCameraInitialized) {
        isCameraPrepared = isCameraInitialized && viewModel.prepareCamera()
    }
    // prepareCamera opens the camera ahead of the preview; don't leave it open if this screen
    // goes away before the preview surface arrived.
    DisposableEffect(viewModel) {
        onDispose {
            viewModel.closeCameraWithoutPreview()
            viewModel.onPreviewViewGone()
        }
    }

    LaunchedEffect(
        isCameraInitialized,
        isCameraPrepared,
        previewSurfaceTexture,
    ) {
        val surfaceTexture = previewSurfaceTexture ?: return@LaunchedEffect
        if (!isCameraInitialized || !isCameraPrepared) return@LaunchedEffect
        viewModel.openCamera(surfaceTexture)
    }

    // UI State
    var activePanel by remember { mutableStateOf(ActivePanel.NONE) }
    var selectedParameter by remember { mutableStateOf(CameraParameter.EXPOSURE_COMPENSATION) }
    var showParameterRuler by remember(state.captureMode, state.useRaw) { mutableStateOf(false) }
    // The mode dial's state lives here so the manual values can give way while its list is open.
    val modeLine = remember {
        ModeLineState(
            when {
                state.captureMode == CaptureMode.VIDEO -> CameraShootingMode.VIDEO
                state.useRaw && state.isRawSupported -> CameraShootingMode.PROFESSIONAL
                state.isNightMode -> CameraShootingMode.NIGHT
                state.isPortraitMode -> CameraShootingMode.PORTRAIT
                else -> CameraShootingMode.PHOTO
            },
            state.isRawSupported
        )
    }
    // Before anything below reads the dial's mode, so no frame pairs the new camera with the old slot layout.
    modeLine.proAvailable = state.isRawSupported
    // Vertical swipes on the picture: up shows the manual values on its bottom edge, down drops the
    // everyday quick settings onto its top edge. Each swipe first closes what the other one opened.
    // Keyed by the mode chosen on the dial, not the one the camera reports: the camera only reports the
    // new mode once it has reloaded, which would bring the old mode's values back for a moment.
    val manualControlsMode = modeLine.shownMode
    var manualControlsShown by remember(manualControlsMode) {
        mutableStateOf(
            manualControlsShownByMode[manualControlsMode] ?: (manualControlsMode == CameraShootingMode.PROFESSIONAL)
        )
    }
    LaunchedEffect(manualControlsMode, manualControlsShown) {
        manualControlsShownByMode[manualControlsMode] = manualControlsShown
    }
    // A sideways drag on a value shows its ruler while dragging and for a moment after.
    val rulerScrub = remember { RulerScrub() }
    var scrubRulerShown by remember { mutableStateOf(false) }
    LaunchedEffect(rulerScrub.active) {
        if (rulerScrub.active) scrubRulerShown = true else {
            delay(700)
            scrubRulerShown = false
        }
    }
    var lastValueTap by remember { mutableStateOf<Pair<CameraParameter, Long>?>(null) }
    // Outside Pro the manual values close again a few seconds after their last touch; the values set by
    // hand stay on the picture's edge. Pro keeps them open: there they are the main controls.
    var manualValuesTouch by remember { mutableIntStateOf(0) }
    LaunchedEffect(manualControlsShown, manualControlsMode, manualValuesTouch, rulerScrub.active) {
        if (manualControlsShown && manualControlsMode != CameraShootingMode.PROFESSIONAL && !rulerScrub.active) {
            delay(ManualValuesIdleMs)
            manualControlsShown = false
            showParameterRuler = false
        }
    }
    var everydayRowShown by remember { mutableStateOf(false) }
    // A value set by hand (EV, ISO, shutter, focus, white balance) stays visible while the panel is closed,
    // as a compact line of just those values, so a shot is never taken with a fixed value nobody can see.
    val anyManualValue = state.exposureCompensation != 0 || !state.isIsoAuto || !state.isShutterSpeedAuto ||
        !state.isAutoFocus || state.awbMode != CaptureRequest.CONTROL_AWB_MODE_AUTO ||
        showsPortraitAperture(state) || showsNightFrames(state)
    // The light sensor runs while Photo or Night is open: for the low-light offer and the top-edge reading.
    val photoOrNight = state.captureMode == CaptureMode.PHOTO && !(state.useRaw && state.isRawSupported) &&
        !state.isPortraitMode
    val ambientLux = rememberAmbientLux(enabled = photoOrNight)
    val lowLightOffer = rememberLowLightOffer(ambientLux, state.currentCameraId)
    // Automatic flash for another app's photo: the light sensor arms it in the light where Night is
    // offered and disarms it above that, never in the middle of a shot.
    if (forCaller != null) LaunchedEffect(forCaller.autoFlash, forCaller.busy, ambientLux) {
        val lux = ambientLux
        if (!forCaller.autoFlash || forCaller.busy || lux == null) return@LaunchedEffect
        if (lux < OfferBelowLux && state.flashMode != 1) viewModel.setQuickFlash(true)
        else if (lux > WithdrawAboveLux && state.flashMode != 0) viewModel.setQuickFlash(false)
    }
    val isXpan = state.aspectRatio == AspectRatio.XPAN
    val xpanSideLayoutHolder = remember { arrayOfNulls<XpanSideLayout>(1) }
    // The zoom control XPAN hides fades out and back in rather than vanishing.
    val zoomControlShown by animateFloatAsState(if (isXpan) 0f else 1f, XpanPartsFade, label = "zoomControlShown")
    // XPAN has no zoom control; its footer keeps the collar's spacing.
    val zoomControl = if (isXpan) ZoomControl.COLLAR else zoomControlChoice
    val burstCapturingCount = viewModel.burstImageCount

    var isGhostPermissionFlowActive by remember { mutableStateOf(false) }
    val activity = remember(context) { context.findActivity() }

    val ghostLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
        onResult = { _ ->
            // Results are handled via the ON_RESUME lifecycle effect to avoid self-reference issues
        }
    )

    // The RAW render queue's progress notification; the queue works without it.
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = { _ -> }
    )

    val dcpImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
        onResult = { uris ->
            if (uris.isNotEmpty()) {
                viewModel.importRawDcps(uris) { _, _ -> }
            }
        }
    )

    // 当打开滤镜面板时，生成预览图
    LaunchedEffect(activePanel) {
        if (activePanel == ActivePanel.FILTERS) {
            viewModel.generateThumbnail()
        }
    }

    LaunchedEffect(state.useRaw, state.captureMode) {
        if (!state.useRaw || state.captureMode != CaptureMode.PHOTO) {
            rawCaptureTapLocked = false
        }
    }

    // 从后台返回时检查并恢复相机，刷新最新照片
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.checkAndRecoverCamera()
        viewModel.setLocationTrackingForeground(true)
        galleryViewModel.refreshLatestPhoto()

        // Handle automated ghost mode permission sequence
        if (isGhostPermissionFlowActive) {
            val hasOverlay = Settings.canDrawOverlays(context)
            val hasFiles = Environment.isExternalStorageManager()

            if (hasOverlay && !hasFiles) {
                // Overlay granted, now request files
                ghostLauncher.launch(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        ("package:${context.packageName}").toUri()
                    )
                )
            } else if (hasOverlay) {
                // All permissions granted
                isGhostPermissionFlowActive = false
                if (!phantomMode) {
                    viewModel.togglePhantomMode()
                }
            } else {
                // If overlay is still missing after returning, user might have cancelled
                // We stop the automatic flow to avoid getting stuck
                isGhostPermissionFlowActive = false
            }
        }

        viewModel.updateLut()
    }

    DisposableEffect(Unit) {
        onDispose {
            pendingCaptureAnimationBitmap?.recycleIfAlive()
            pendingCaptureAnimationBitmap = null
            captureAnimationJob?.cancel()
        }
    }

    LaunchedEffect(enableDevelopAnimation, state.captureMode) {
        if (!enableDevelopAnimation || state.captureMode != CaptureMode.PHOTO) {
            pendingCaptureAnimationBitmap?.recycleIfAlive()
            pendingCaptureAnimationBitmap = null
            captureAnimationJob?.cancel()
            captureAnimationSnapshot = null
        }
    }

    val currentRecordingForNotes by rememberUpdatedState(state.videoRecordingState.isRecording)
    // 监听照片保存完成事件，立即刷新缩略图
    LaunchedEffect(Unit) {
        viewModel.imageSavedEvent.collect {
            // While recording, the only photos saved are Snapshot's.
            if (currentRecordingForNotes) noteLine.say(R.string.video_snapshot_saved)
            shotSinceLaunch = true
            galleryViewModel.refreshLatestPhoto()
            MyCameraApplication.updateWidgets(context)
        }
    }

    LaunchedEffect(Unit) {
        viewModel.burstNotSavedEvent.collect { noteLine.say(R.string.camera_shot_not_saved) }
    }

    // 显影在拍摄请求完成时开始，不等待图像处理或保存。
    LaunchedEffect(Unit) {
        viewModel.captureCompletedEvent.collect { metadata ->
            if (!enableDevelopAnimation || currentCaptureModeForEffects != CaptureMode.PHOTO) {
                pendingCaptureAnimationBitmap?.recycleIfAlive()
                pendingCaptureAnimationBitmap = null
                captureAnimationSnapshot = null
                return@collect
            }
            val rootOffset = cameraScreenBounds?.topLeft ?: androidx.compose.ui.geometry.Offset.Zero
            val sourceBounds = previewBounds?.translate(-rootOffset)
            val targetBounds = galleryThumbnailBounds?.translate(-rootOffset)
            val animationStyle = developAnimationStyle

            fun startCaptureAnimation(bitmap: Bitmap) {
                if (sourceBounds == null || targetBounds == null || !scope.isActive ||
                    !enableDevelopAnimation || currentCaptureModeForEffects != CaptureMode.PHOTO
                ) {
                    bitmap.recycleIfAlive()
                    return
                }
                captureAnimationJob?.cancel()
                captureAnimationJob = scope.launch {
                    var processedBitmap: Bitmap? = null
                    try {
                        processedBitmap = if (animationStyle == DevelopAnimationStyle.INSTANT_PRINT) {
                            viewModel.renderCaptureAnimationFrame(bitmap, metadata)
                        } else {
                            viewModel.applyCaptureLook(bitmap, metadata)
                        }
                        processedBitmap.copyForCaptureAnimation()?.let {
                            captureAnimationSnapshot = CaptureAnimationSnapshot(
                                bitmap = it.asImageBitmap(),
                                sourceBounds = sourceBounds,
                                targetBounds = targetBounds,
                                style = animationStyle
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        com.hinnka.mycamera.utils.PLog.e("CaptureAnimation", "Failed to prepare capture animation", e)
                    } finally {
                        processedBitmap?.recycleIfAlive()
                        if (processedBitmap !== bitmap) bitmap.recycleIfAlive()
                    }
                }
            }

            pendingCaptureAnimationBitmap?.let(::startCaptureAnimation)
                ?: viewModel.glSurfaceView?.capturePreviewFrame(::startCaptureAnimation)
            pendingCaptureAnimationBitmap = null
        }
    }

    val previewSize = state.currentPreviewSize
    val previewAspectRatio = state.getPreviewAspectRatio()
    // Black at start-up, the held frame at a switch; it fades out when the first live frame is drawn.
    val previewTransitionCoverAlpha = animateFloatAsState(
        targetValue = if (previewTransitionActive && previewTransitionCovered && !previewTransitionRevealing) 1f else 0f,
        animationSpec = if (previewTransitionActive && previewTransitionRevealing) {
            tween(durationMillis = PreviewTransitionRevealDurationMillis, easing = LinearEasing)
        } else {
            snap()
        },
        label = "previewTransitionCoverAlpha"
    )
    // The held frame moves from the old picture rectangle to the new one while the camera restarts.
    // Drawn in a Compose layer above the preview: the preview surface itself changes size only once.
    val previewMorphProgress = remember { Animatable(1f) }
    var previewMorphFrom by remember { mutableStateOf(returnFrame?.bounds) }
    var previewMorphTo by remember { mutableStateOf(returnFrame?.bounds) }
    LaunchedEffect(previewBounds) {
        val target = previewBounds ?: return@LaunchedEffect
        val shown = previewMorphTo
        if (previewTransitionFrame == null || shown == null || shown == target) {
            previewMorphFrom = target
            previewMorphTo = target
            return@LaunchedEffect
        }
        previewMorphFrom = androidx.compose.ui.geometry.lerp(previewMorphFrom ?: shown, shown, previewMorphProgress.value)
        previewMorphTo = target
        previewMorphProgress.snapTo(0f)
        previewMorphProgress.animateTo(1f, tween(PreviewMorphDurationMillis, easing = FastOutSlowInEasing))
    }

    fun cancelZoomStopAnimation() {
        zoomStopAnimationJob?.cancel()
        zoomStopAnimationJob = null
    }

    fun animateCurrentLensToZoomStop(targetZoom: Float) {
        cancelZoomStopAnimation()
        val startZoom = viewModel.zoomRatioByMain
        if (abs(startZoom - targetZoom) <= ZoomStopAnimationCompletionThreshold) {
            viewModel.setZoomRatio(targetZoom)
            return
        }
        zoomStopAnimationJob = scope.launch {
            val progress = Animatable(0f)
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = resolveZoomStopAnimationDurationMillis(startZoom, targetZoom),
                    easing = FastOutSlowInEasing
                )
            ) {
                viewModel.setZoomRatio(
                    interpolateZoomRatio(
                        startZoom = startZoom,
                        targetZoom = targetZoom,
                        progress = value
                    )
                )
            }
            viewModel.setZoomRatio(targetZoom)
        }
    }

    LaunchedEffect(previewTransitionActive) {
        if (!previewTransitionActive) previewTransitionFrame = null
    }

    // A ratio change that keeps the camera stream (Photo): the picture card slides from what is shown to the new
    // layout while the live picture follows it.
    val ratioSlideProgress = remember { Animatable(1f) }
    var ratioSlideFrom by remember { mutableStateOf<CardLayout?>(null) }
    val shownCardLayout = remember { arrayOfNulls<CardLayout>(1) }
    fun slideAspectRatio(onSwitch: () -> Unit) {
        val from = shownCardLayout[0]
        if (state.captureMode != CaptureMode.PHOTO || from == null) {
            onSwitch()
            return
        }
        ratioSlideFrom = from
        scope.launch {
            ratioSlideProgress.snapTo(0f)
            onSwitch()
            // Same move as a camera restart's held frame, so every ratio change feels alike.
            ratioSlideProgress.animateTo(1f, tween(PreviewMorphDurationMillis, easing = FastOutSlowInEasing))
            ratioSlideFrom = null
        }
    }

    fun runPreviewTransition(covered: Boolean = true, restartsCamera: Boolean = true, onSwitch: () -> Unit) {
        cancelZoomStopAnimation()
        lensSwitchTransition.cancel()
        if (!restartsCamera) {
            slideAspectRatio(onSwitch)
            return
        }
        fun closeCover() {
            previewTransitionCovered = covered
            previewTransitionActive = true
            previewTransitionRevealing = false
            previewTransitionToken += 1
            previewTransitionAwaitingResume = true
            previewTransitionSawPause = false
        }
        if (!covered) closeCover()
        scope.launch {
            if (covered) {
                // A switch while the previous one's held frame still covers a restarting camera (16:9, then XPAN
                // before 16:9 has drawn): the view has nothing new to copy yet, so that frame stays and moves on.
                val stillHolding = previewTransitionActive && !previewTransitionRevealing && previewTransitionFrame != null
                if (!stillHolding) {
                    // Copy the last frame before the camera stops; it is held over the picture until the new one arrives.
                    previewTransitionFrame = viewModel.glSurfaceView?.captureLastFrame()?.asImageBitmap()
                    previewMorphFrom = previewBounds
                    previewMorphTo = previewBounds
                    previewMorphProgress.snapTo(1f)
                }
                closeCover()
                // The cover's opacity follows a frame or more later: switch only once it is on screen, or the new
                // layout shows uncovered first.
                withTimeoutOrNull(200L) {
                    snapshotFlow { previewTransitionCoverAlpha.value }.first { it >= 1f }
                    withFrameNanos { }
                    withFrameNanos { }
                }
            }
            onSwitch()
        }
    }

    fun switchToLensWithPreviewTransition(cameraId: String) {
        lensSwitchTransition.cancelPendingSwitch()
        if (cameraId == state.getCurrentCameraInfo()?.cameraId) return
        val targetCamera = state.availableCameras.firstOrNull { it.cameraId == cameraId } ?: return
        val targetZoom = targetCamera.displayIntrinsicZoomRatio.takeIf { it > 0f }
            ?: targetCamera.intrinsicZoomRatio.takeIf { it > 0f }
            ?: 1f
        if (viewModel.isVideoLensLocked()) {
            animateCurrentLensToZoomStop(targetZoom)
            return
        }
        cancelZoomStopAnimation()
        lensSwitchTransition.switchLens(cameraId, targetZoom) { viewModel.switchToLens(cameraId) }
    }

    fun setZoomWithPreviewTransition(targetZoom: Float) {
        lensSwitchTransition.cancelPendingSwitch()
        cancelZoomStopAnimation()
        if (viewModel.isVideoLensLocked()) {
            viewModel.setZoomRatio(targetZoom)
            return
        }
        if (viewModel.isCurrentLensCustomZoomRatioStop(targetZoom)) {
            viewModel.setZoomRatio(targetZoom)
            return
        }
        val currentCamera = state.getCurrentCameraInfo()
        val currentCameraId = currentCamera?.cameraId ?: "0"
        val camera = viewModel.findOptimalLens(
            targetZoom,
            state.availableCameras,
            currentCameraId
        )
        if (camera != null && camera.cameraId != currentCamera?.cameraId) {
            lensSwitchTransition.switchLens(camera.cameraId, targetZoom) {
                viewModel.switchToLensAndSetZoomRatio(camera.cameraId, targetZoom)
            }
        } else {
            viewModel.setZoomRatio(targetZoom)
        }
    }

    // A held volume key zooms like a drag on the zoom collar: smoothly, within the collar's range, until let go.
    LaunchedEffect(viewModel.volumeZoomDirection) {
        val direction = viewModel.volumeZoomDirection
        if (direction == 0) return@LaunchedEffect
        var last = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            val seconds = (now - last) / 1e9f
            last = now
            val current = viewModel.zoomRatioByMain
            val next = (current * 2f.pow(direction * seconds * VOLUME_ZOOM_DOUBLINGS_PER_SECOND))
                .coerceIn(viewModel.globalMinZoom, minOf(COLLAR_MAX_ZOOM, viewModel.globalMaxZoom))
            if (next != current) setZoomWithPreviewTransition(next)
        }
    }

    fun animateZoomStopWithPreviewTransition(targetZoom: Float) {
        lensSwitchTransition.cancelPendingSwitch()
        cancelZoomStopAnimation()
        if (viewModel.isVideoLensLocked() ||
            viewModel.isCurrentLensCustomZoomRatioStop(targetZoom)
        ) {
            animateCurrentLensToZoomStop(targetZoom)
            return
        }
        val currentCamera = state.getCurrentCameraInfo()
        val currentCameraId = currentCamera?.cameraId ?: "0"
        val camera = viewModel.findOptimalLens(
            targetZoom,
            state.availableCameras,
            currentCameraId
        )
        if (camera != null && camera.cameraId != currentCamera?.cameraId) {
            lensSwitchTransition.switchLens(camera.cameraId, targetZoom) {
                viewModel.switchToLensAndSetZoomRatio(camera.cameraId, targetZoom)
            }
        } else {
            animateCurrentLensToZoomStop(targetZoom)
        }
    }

    LaunchedEffect(viewModel.volumeZoomStep) {
        viewModel.volumeZoomStep?.let { animateZoomStopWithPreviewTransition(it.targetZoom) }
    }

    var showProUnavailableDialog by remember { mutableStateOf(false) }

    fun switchCameraWithPreviewTransition() {
        runPreviewTransition { viewModel.switchCamera() }
    }

    fun setShootingModeWithPreviewTransition(mode: CameraShootingMode) {
        if (mode == CameraShootingMode.PROFESSIONAL && !state.isRawSupported) {
            showProUnavailableDialog = true
            return
        }
        if (
            mode == CameraShootingMode.PROFESSIONAL &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            RenderQueue.shouldAskNotificationPermission(context)
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val targetCaptureMode = when (mode) {
            CameraShootingMode.PROFESSIONAL,
            CameraShootingMode.NIGHT,
            CameraShootingMode.PORTRAIT,
            CameraShootingMode.PHOTO -> CaptureMode.PHOTO
            CameraShootingMode.VIDEO -> CaptureMode.VIDEO
        }
        val targetUseRaw = when (mode) {
            CameraShootingMode.PROFESSIONAL -> true
            CameraShootingMode.NIGHT,
            CameraShootingMode.PORTRAIT,
            CameraShootingMode.PHOTO -> false
            CameraShootingMode.VIDEO -> null
        }
        val targetPortrait = mode == CameraShootingMode.PORTRAIT
        val targetNight = mode == CameraShootingMode.NIGHT
        if (
            targetCaptureMode == state.captureMode &&
            (targetUseRaw == null || targetUseRaw == state.useRaw)
        ) {
            // Photo, Portrait and Night share the camera setup, so only their flags change.
            viewModel.setPortraitMode(targetPortrait)
            viewModel.setNightMode(targetNight)
            return
        }

        runPreviewTransition(covered = targetCaptureMode != state.captureMode) {
            if (targetCaptureMode == CaptureMode.VIDEO && state.aspectRatio == AspectRatio.XPAN) {
                viewModel.setAspectRatio(AspectRatio.RATIO_4_3)
            }
            viewModel.setShootingMode(targetCaptureMode, targetUseRaw)
            viewModel.setPortraitMode(targetPortrait)
            viewModel.setNightMode(targetNight)
        }
    }

    // A mode chosen on the dial while the camera is still loading the last one waits for that load to finish,
    // so a session is never torn down mid-configuration; only the latest choice is kept. The dial itself
    // stays free meanwhile.
    var queuedShootingMode by remember { mutableStateOf<CameraShootingMode?>(null) }
    val modeSwitchReady = !previewTransitionActive && !lensSwitchTransition.isActive
    LaunchedEffect(modeSwitchReady, queuedShootingMode) {
        val mode = queuedShootingMode ?: return@LaunchedEffect
        if (modeSwitchReady) {
            queuedShootingMode = null
            setShootingModeWithPreviewTransition(mode)
        }
    }

    fun selectShootingMode(mode: CameraShootingMode) {
        if (modeSwitchReady) {
            queuedShootingMode = null
            setShootingModeWithPreviewTransition(mode)
        } else {
            queuedShootingMode = mode
        }
    }

    // Another app gets what it asked for at once: plain Photo mode (never Pro's queued render), or Video.
    LaunchedEffect(forCaller, isCameraInitialized) {
        val inPlace = if (forCaller?.video == true) {
            state.captureMode == CaptureMode.VIDEO
        } else {
            state.captureMode == CaptureMode.PHOTO && !state.useRaw && !state.isNightMode && !state.isPortraitMode
        }
        if (forCaller != null && isCameraInitialized && !inPlace) {
            selectShootingMode(if (forCaller.video) CameraShootingMode.VIDEO else CameraShootingMode.PHOTO)
        }
    }

    fun presetTargetAspectRatio(preset: CameraPreset?): AspectRatio {
        return try {
            AspectRatio.valueOf(preset?.aspectRatio ?: AspectRatio.RATIO_4_3.name)
        } catch (_: Exception) {
            AspectRatio.RATIO_4_3
        }
    }

    fun presetRequiresPreviewTransition(preset: CameraPreset?): Boolean {
        if (state.captureMode == CaptureMode.VIDEO) return false
        return viewModel.aspectRatioChangeRestartsCamera(presetTargetAspectRatio(preset))
    }

    // A new viewfinder size or mode rebuilds the preview view, which stays black until it draws its first frame
    // (its GL setup can finish well after the camera's first frame); the cover waits for that frame too.
    val previewViewKey = Triple(previewSize.width, previewSize.height, state.captureMode)
    var lastPreviewViewKey by remember { mutableStateOf(previewViewKey) }
    LaunchedEffect(previewViewKey) {
        if (previewViewKey != lastPreviewViewKey) {
            lastPreviewViewKey = previewViewKey
            viewModel.onPreviewViewGone()
        }
    }

    val previewShowingFrames = state.isPreviewActive && state.previewFirstFrameTimestampNs != null
    LaunchedEffect(previewTransitionToken, previewShowingFrames, previewTransitionAwaitingResume, previewFrameRendered) {
        if (!previewTransitionAwaitingResume) return@LaunchedEffect

        if (!previewShowingFrames) {
            previewTransitionSawPause = true
            return@LaunchedEffect
        }

        if (previewTransitionSawPause && previewFrameRendered) {
            // Reveal on the restarted camera's first frame, not a fixed 80 ms after it starts.
            previewTransitionRevealing = true
            delay(PreviewTransitionRevealDurationMillis.toLong())
            previewTransitionActive = false
            previewTransitionAwaitingResume = false
            previewTransitionSawPause = false
        }
    }

    val shouldKeepScreenOn = keepScreenOn || state.videoRecordingState.isRecording

    DisposableEffect(activity, shouldKeepScreenOn) {
        if (shouldKeepScreenOn) {
            activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        onDispose {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // Front flash: the screen is the light, so it runs at full backlight while the flash is on, and goes back after.
    DisposableEffect(activity, state.usesScreenFlash) {
        val window = activity?.window
        if (state.usesScreenFlash && window != null) {
            val before = window.attributes.screenBrightness
            window.attributes = window.attributes.apply { screenBrightness = 1f }
            onDispose { window.attributes = window.attributes.apply { screenBrightness = before } }
        } else {
            onDispose { }
        }
    }

    LaunchedEffect(previewTransitionToken) {
        if (previewTransitionToken == 0) return@LaunchedEffect
        delay(700)
        // A rebuilt preview view gets more time to draw before the cover lifts anyway.
        withTimeoutOrNull(HeldFrameRevealTimeoutMillis) { snapshotFlow { previewFrameRendered }.first { it } }
        if (previewTransitionAwaitingResume) {
            previewTransitionRevealing = true
            delay(PreviewTransitionRevealDurationMillis.toLong())
            previewTransitionActive = false
            previewTransitionAwaitingResume = false
            previewTransitionSawPause = false
        }
    }

    // Fallback for a camera that never delivers: the held frame fades anyway instead of hanging over the screen.
    var heldFrameTimedOut by remember { mutableStateOf(false) }
    if (returnFrame != null) {
        LaunchedEffect(Unit) {
            delay(HeldFrameRevealTimeoutMillis)
            heldFrameTimedOut = true
        }
    }

    LaunchedEffect(previewFrameRendered) {
        // Deferred start-up work (gallery list, warm-ups) waits for the first camera frame.
        if (previewFrameRendered) StartupGate.open()
    }

    LaunchedEffect(
        state.isPreviewActive,
        previewFrameRendered,
        state.captureMode,
        hasPlayedInitialPreviewTransition,
        canStartShutterAnimation,
        heldFrameTimedOut
    ) {
        val canRevealInitialPreview =
            canStartShutterAnimation ||
                state.captureMode == CaptureMode.VIDEO
        // Open on the camera's first frame: the black splash and this cover read as one closed shutter.
        if (hasPlayedInitialPreviewTransition) return@LaunchedEffect
        if (!heldFrameTimedOut &&
            (!state.isPreviewActive || !previewFrameRendered || !canRevealInitialPreview)
        ) return@LaunchedEffect
        if (returnFrame != null) {
            com.hinnka.mycamera.utils.PLog.i(
                com.hinnka.mycamera.viewmodel.THUMB_MOTION,
                "reveal started by ${if (previewFrameRendered) "first frame" else "timeout"}"
            )
        }
        previewTransitionActive = true
        previewTransitionRevealing = true
        delay(PreviewTransitionRevealDurationMillis.toLong())
        previewTransitionActive = false
        hasPlayedInitialPreviewTransition = true
        viewModel.heldPreviewFrame = null
    }

    var showGhostPermissionDialog by remember { mutableStateOf(false) }

    LaunchedEffect(viewModel.showGhostPermissions) {
        if (viewModel.showGhostPermissions) {
            showGhostPermissionDialog = true
            viewModel.showGhostPermissions = false
        }
    }

    if (viewModel.showPaymentDialog) {
        PaymentDialog(
            onDismiss = { viewModel.showPaymentDialog = false },
            onPurchase = {
                if (activity != null) {
                    viewModel.purchase(activity)
                }
                viewModel.showPaymentDialog = false
            }
        )
    }

    if (viewModel.showEnhancedStabilizationUnavailableDialog) {
        AlertDialog(
            onDismissRequest = viewModel::dismissEnhancedStabilizationUnavailableDialog,
            title = {
                Text(
                    text = stringResource(R.string.eis_plus_unavailable_title),
                    style = MaterialTheme.typography.titleLarge,
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.eis_plus_unavailable_message),
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = viewModel::dismissEnhancedStabilizationUnavailableDialog) {
                    Text(stringResource(R.string.close))
                }
            },
        )
    }

    if (viewModel.showVideoHeatStopDialog) {
        VideoHeatStopDialog(
            stopped = viewModel.videoHeatStop,
            phoneNow = viewModel.videoHeatPhone,
            coolFromC = viewModel.videoHeatCoolFromC,
            onBackToCamera = viewModel::dismissVideoHeatStopDialog,
        )
    }

    if (showProUnavailableDialog) {
        ProModeUnavailableDialog(
            isFrontCamera = state.getCurrentCameraInfo()?.lensFacing ==
                android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT,
            onDismiss = { showProUnavailableDialog = false },
        )
    }

    if (showGhostPermissionDialog) {
        AlertDialog(
            onDismissRequest = { showGhostPermissionDialog = false },
            title = {
                Text(
                    text = stringResource(R.string.ghost_mode_dialog_title),
                    style = MaterialTheme.typography.titleLarge
                )
            },
            text = {
                Column {
                    Text(
                        text = stringResource(R.string.ghost_mode_dialog_description),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = stringResource(R.string.ghost_mode_permissions_required),
                        style = MaterialTheme.typography.titleSmall
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.ghost_mode_overlay_permission),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.ghost_mode_file_permission),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showGhostPermissionDialog = false
                        isGhostPermissionFlowActive = true
                        if (!Settings.canDrawOverlays(context)) {
                            ghostLauncher.launch(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    ("package:${context.packageName}").toUri()
                                )
                            )
                        } else if (!Environment.isExternalStorageManager()) {
                            ghostLauncher.launch(
                                Intent(
                                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                    ("package:${context.packageName}").toUri()
                                )
                            )
                        } else {
                            isGhostPermissionFlowActive = false
                            viewModel.togglePhantomMode()
                        }
                    }
                ) {
                    Text(stringResource(R.string.ghost_mode_dialog_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showGhostPermissionDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .onGloballyPositioned { coordinates ->
                cameraScreenBounds = coordinates.boundsInRoot()
            }
    ) {

        val backgroundPainter = rememberBackgroundPainter(viewModel)

        val isVideoMode = state.captureMode == CaptureMode.VIDEO
        val isPhotoStyleMode = state.captureMode != CaptureMode.VIDEO
        val setParameterAuto: (CameraParameter) -> Unit = { parameter ->
            when (parameter) {
                CameraParameter.EXPOSURE_COMPENSATION -> viewModel.setExposureCompensation(0)
                CameraParameter.SHUTTER_SPEED -> viewModel.setShutterSpeedAuto(true)
                CameraParameter.ISO -> viewModel.setIsoAuto(true)
                CameraParameter.FOCUS -> viewModel.setAutoFocus(true)
                CameraParameter.WHITE_BALANCE ->
                    viewModel.setAwbMode(android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_AUTO)
                CameraParameter.APERTURE -> viewModel.resetPortraitAperture()
                CameraParameter.FRAMES -> viewModel.setNightFrameCount(0)
            }
        }
        // A tap toggles the value's ruler at once; a second tap on it within 320 ms puts it back to auto.
        val onParameterClick: (CameraParameter) -> Unit = { parameter ->
            manualValuesTouch++
            val now = android.os.SystemClock.uptimeMillis()
            val last = lastValueTap
            if (last != null && last.first == parameter && now - last.second < 320L) {
                lastValueTap = null
                setParameterAuto(parameter)
            } else {
                lastValueTap = parameter to now
                val wasSelected = selectedParameter == parameter
                selectedParameter = parameter
                showParameterRuler = !wasSelected || !showParameterRuler
            }
        }
        val rulerShown = showParameterRuler || scrubRulerShown
        LaunchedEffect(showParameterRuler) {
            if (!showParameterRuler) {
                parameterRulerBounds = null
            }
        }
        // The everyday row gives way to any panel and to a recording.
        LaunchedEffect(activePanel, state.videoRecordingState.isRecording) {
            if (activePanel != ActivePanel.NONE || state.videoRecordingState.isRecording) everydayRowShown = false
        }
        // XPAN keeps its manual values on the side bar, so there a swipe only moves the everyday row.
        val onPictureSwipe by rememberUpdatedState<(Boolean) -> Unit> { up ->
            if (forCaller != null) {
                // No settings sheets or manual values for another app's photo.
            } else if (up) {
                if (everydayRowShown) everydayRowShown = false else if (!isXpan) manualControlsShown = true
            } else if (manualControlsShown && !isXpan) {
                manualControlsShown = false
                showParameterRuler = false
            } else {
                everydayRowShown = true
            }
        }

        val density = LocalDensity.current
        val width = with(density) { constraints.maxWidth.toDp() }
        val height = with(density) { constraints.maxHeight.toDp() }
        val topInset = cameraTopCutoutInset()
        val navigationBarHeight = with(density) {
            WindowInsets.navigationBars.getBottom(this).toDp()
        }
        val contentHeight = (height - navigationBarHeight).coerceAtLeast(0.dp)
        val viewfinderFramePadding = if (isXpan) XpanViewfinderInnerBorder * 2 else 0.dp
        val sideControlSpace = if (isXpan) XpanSideControlReservedWidth else 0.dp
        val maxCardWidth = (width - sideControlSpace * 2)
            .coerceAtLeast(viewfinderFramePadding)
        // XPAN runs the full height, from the top inset to the bottom edge, between its side bars.
        val maxCardHeight = if (isXpan) {
            (contentHeight - topInset).coerceAtLeast(viewfinderFramePadding)
        } else {
            contentHeight
        }
        val maxViewfinderContentWidth = (maxCardWidth - viewfinderFramePadding)
            .coerceAtLeast(0.dp)
        val maxViewfinderContentHeight = (maxCardHeight - viewfinderFramePadding)
            .coerceAtLeast(0.dp)
        val viewfinderContentWidth = minOf(
            maxViewfinderContentWidth,
            maxViewfinderContentHeight * previewAspectRatio
        )
        val targetCardWidth = viewfinderContentWidth + viewfinderFramePadding
        val targetCardHeight = viewfinderContentWidth / previewAspectRatio + viewfinderFramePadding
        fun viewfinderTopFor(pictureHeight: Dp, balance: Boolean): Dp =
            if (contentHeight - pictureHeight >= topInset) {
                // Balance small previews between the top edge and the collapsed controls. Reserving the
                // controls first prevents the downward shift from pushing parameters back into the image.
                topInset + if (balance) {
                    ((contentHeight - topInset - pictureHeight -
                        CameraControlsLayoutDefaults.collapsedControlsHeight(zoomControl)) / 2).coerceAtLeast(0.dp)
                } else {
                    0.dp
                }
            } else {
                ((contentHeight - pictureHeight) / 2).coerceAtLeast(0.dp)
            }
        // The top line, the swipe-down row, the manual values and the guide pills stay where a 4:3 picture's
        // edges would put them, so they don't move when the aspect ratio changes.
        val overlayCardHeight = minOf(width * 4f / 3f, contentHeight)
        val overlayTop = viewfinderTopFor(overlayCardHeight, balance = true)
        val overlayBottom = overlayTop + overlayCardHeight
        // A picture shorter than 4:3 (1:1) starts below the top line instead of under it, with the line in the middle
        // of the blank band above it (13 dp either side), while it still clears the controls.
        val targetViewfinderTop = viewfinderTopFor(targetCardHeight, balance = !isXpan).let { balanced ->
            if (isXpan || targetCardHeight >= overlayCardHeight) {
                balanced
            } else {
                val lowest = contentHeight - CameraControlsLayoutDefaults.collapsedControlsHeight(zoomControl) - targetCardHeight
                maxOf(balanced, minOf(overlayTop + TopEdgeLineHeight + ShortPictureTopLineGap * 2, lowest))
            }
        }
        // During a ratio slide the card moves from the layout shown when it started; everything below follows it.
        val slideFrom = ratioSlideFrom
        val slide = ratioSlideProgress.value
        val cardWidth = slideFrom?.let { lerp(it.width, targetCardWidth, slide) } ?: targetCardWidth
        val cardHeight = slideFrom?.let { lerp(it.height, targetCardHeight, slide) } ?: targetCardHeight
        val viewfinderTop = slideFrom?.let { lerp(it.top, targetViewfinderTop, slide) } ?: targetViewfinderTop
        shownCardLayout[0] = CardLayout(cardWidth, cardHeight, viewfinderTop)
        val xpanSideWidth = ((width - cardWidth) / 2).coerceAtLeast(0.dp)
        // A side strip's full XPAN width: this layout's in XPAN, the starting layout's while a slide leaves XPAN.
        val xpanFullSideWidth = if (isXpan) {
            ((width - targetCardWidth) / 2).coerceAtLeast(0.dp)
        } else {
            slideFrom?.let { ((width - it.width) / 2).coerceAtLeast(0.dp) } ?: 0.dp
        }
        // The picture reaches up under the thumbwheel or pill (16:9, full screen): the wheel is drawn see-through.
        val zoomOverPicture = viewfinderTop + cardHeight > contentHeight -
            (CameraControlsLayoutDefaults.bottomPadding(zoomControl) +
                (CameraControlsLayoutDefaults.ModeZoneHeight + CameraControlsLayoutDefaults.CaptureButtonSize) / 2 +
                CameraControlsLayoutDefaults.zoomClearance(zoomControl))

        val parameterRuler = @Composable { rulerModifier: Modifier ->
            val whiteBalanceCurrentValue = if (
                state.awbMode == android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_AUTO
            ) {
                state.actualAwbTemperature?.toFloat() ?: state.awbTemperature.toFloat()
            } else {
                state.awbTemperature.toFloat()
            }
            ParameterRuler(
                parameter = selectedParameter,
                currentValue = when (selectedParameter) {
                    CameraParameter.EXPOSURE_COMPENSATION -> state.exposureCompensation * state.getExposureCompensationStep()
                    CameraParameter.SHUTTER_SPEED -> state.shutterSpeed.toFloat()
                    CameraParameter.ISO -> state.iso.toFloat()
                    CameraParameter.FOCUS -> state.focusDistance
                    CameraParameter.WHITE_BALANCE -> whiteBalanceCurrentValue
                    CameraParameter.APERTURE -> state.virtualAperture
                    CameraParameter.FRAMES -> state.nightFrames.toFloat()
                },
                minValue = when (selectedParameter) {
                    CameraParameter.EXPOSURE_COMPENSATION -> state.getExposureCompensationRange().lower * state.getExposureCompensationStep()
                    CameraParameter.SHUTTER_SPEED -> state.getManualShutterSpeedRange().lower.toFloat()
                    CameraParameter.ISO -> state.getIsoRange().lower.toFloat()
                    CameraParameter.FOCUS -> 0f
                    CameraParameter.WHITE_BALANCE -> state.awbTemperatureMin.toFloat()
                    CameraParameter.APERTURE -> PortraitApertureStops.first()
                    CameraParameter.FRAMES -> NightFramesMin.toFloat()
                },
                maxValue = when (selectedParameter) {
                    CameraParameter.EXPOSURE_COMPENSATION -> state.getExposureCompensationRange().upper * state.getExposureCompensationStep()
                    CameraParameter.SHUTTER_SPEED -> state.getManualShutterSpeedRange().upper.toFloat()
                    CameraParameter.ISO -> state.getIsoRange().upper.toFloat()
                    CameraParameter.FOCUS -> state.minimumFocusDistance
                    CameraParameter.WHITE_BALANCE -> state.awbTemperatureMax.toFloat()
                    CameraParameter.APERTURE -> PortraitApertureStops.last()
                    CameraParameter.FRAMES -> NightFramesMax.toFloat()
                },
                isAdjustable = when (selectedParameter) {
                    CameraParameter.APERTURE, CameraParameter.FRAMES -> true
                    CameraParameter.EXPOSURE_COMPENSATION -> state.isAutoExposure
                    CameraParameter.SHUTTER_SPEED, CameraParameter.ISO -> state.isManualSensorSupported
                    CameraParameter.FOCUS -> state.minimumFocusDistance > 0f
                    CameraParameter.WHITE_BALANCE -> state.canAdjustWhiteBalance
                },
                isAutoMode = when (selectedParameter) {
                    CameraParameter.SHUTTER_SPEED -> state.isShutterSpeedAuto
                    CameraParameter.ISO -> state.isIsoAuto
                    CameraParameter.FOCUS -> state.isAutoFocus
                    CameraParameter.WHITE_BALANCE ->
                        state.awbMode == android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_AUTO
                    CameraParameter.FRAMES -> state.nightFrameCount == 0
                    CameraParameter.EXPOSURE_COMPENSATION, CameraParameter.APERTURE -> false
                },
                showAutoButton = when (selectedParameter) {
                    CameraParameter.SHUTTER_SPEED, CameraParameter.ISO, CameraParameter.WHITE_BALANCE, CameraParameter.FOCUS,
                    CameraParameter.FRAMES -> true
                    else -> false
                },
                isAutoModeToggleEnabled = when (selectedParameter) {
                    CameraParameter.WHITE_BALANCE -> state.canAdjustWhiteBalance
                    CameraParameter.FOCUS -> state.minimumFocusDistance > 0f
                    else -> true
                },
                valueStep = state.getExposureCompensationStep(),
                showHyperfocalButton = selectedParameter == CameraParameter.FOCUS && state.minimumFocusDistance > 0f,
                hyperfocalEnabled = state.isHyperfocalFocusEnabled,
                onSetAuto = { setParameterAuto(selectedParameter) },
                scrub = rulerScrub,
                onHyperfocalToggle = { enabled ->
                    viewModel.setHyperfocalFocusEnabled(enabled)
                },
                onValueChange = { value ->
                    manualValuesTouch++
                    when (selectedParameter) {
                        CameraParameter.EXPOSURE_COMPENSATION -> viewModel.setExposureCompensation((value / state.getExposureCompensationStep()).roundToInt())
                        CameraParameter.SHUTTER_SPEED -> viewModel.setShutterSpeed(value.toLong())
                        CameraParameter.ISO -> viewModel.setIso(value.toInt())
                        CameraParameter.FOCUS -> viewModel.setFocusDistance(value)
                        CameraParameter.WHITE_BALANCE -> viewModel.setAwbTemperature(value.toInt())
                        CameraParameter.APERTURE -> viewModel.setAperture(value)
                        CameraParameter.FRAMES -> viewModel.setNightFrameCount(value.roundToInt())
                    }
                },
                onAutoModeToggle = {
                    when (selectedParameter) {
                        CameraParameter.SHUTTER_SPEED -> viewModel.setShutterSpeedAuto(!state.isShutterSpeedAuto)
                        CameraParameter.ISO -> viewModel.setIsoAuto(!state.isIsoAuto)
                        CameraParameter.WHITE_BALANCE -> {
                            if (state.canAdjustWhiteBalance) {
                                if (state.awbMode == android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_AUTO) {
                                    viewModel.setAwbMode(android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_OFF)
                                } else {
                                    viewModel.setAwbMode(android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_AUTO)
                                }
                            }
                        }

                        CameraParameter.FOCUS -> viewModel.setAutoFocus(!state.isAutoFocus)
                        // Leaving Auto keeps the count it shows.
                        CameraParameter.FRAMES ->
                            viewModel.setNightFrameCount(if (state.nightFrameCount == 0) state.nightFrames else 0)
                        else -> {}
                    }
                },
                modifier = rulerModifier,
            )
        }

        val parameterBar = @Composable {
                activeParameter: CameraParameter?,
                onParameterClick: (CameraParameter) -> Unit ->
            CameraParameterBar(
                state = state,
                selectedParameter = activeParameter,
                onParameterClick = onParameterClick,
                scrub = rulerScrub,
                onScrubStart = { parameter -> selectedParameter = parameter }
            )
        }

        val viewfinder = @Composable {
            Card(
                modifier = Modifier
                    .width(cardWidth)
                    .height(cardHeight),
                shape = RoundedCornerShape(if (isXpan) XpanViewfinderInnerBorder else 0.dp),
                colors = CardDefaults.cardColors(containerColor = Color.Black)
            ) {
                Box(
                    modifier = Modifier
                        .padding(if (isXpan) XpanViewfinderInnerBorder else 0.dp)
                        .fillMaxSize()
                        .background(Color.Black)
                        .onGloballyPositioned { coordinates ->
                            previewBounds = coordinates.boundsInRoot()
                            viewModel.previewBoundsInRoot = previewBounds
                        }
                        .pointerInput(state.availableCameras) {
                            val switchThreshold = max(size.width * 0.25f, 96.dp.toPx())
                            val flingVelocity = 900.dp.toPx()
                            val minFlingDistance = 48.dp.toPx()
                            val touchSlop = viewConfiguration.touchSlop
                            val longPressTimeout = viewConfiguration.longPressTimeoutMillis
                            awaitEachGesture {
                                var gestureStartedInPreviewControl: Boolean? = null
                                var childConsumedDrag = false
                                // 横向滑动切换 LUT：先越过 touch slop 并确认以横向为主才进入拖动，
                                // 竖向/斜向手势与点按不会触发。
                                var swipeStart: Offset? = null
                                var swipeDownTime = 0L
                                var swipeDecided = false
                                var swipeTracking = false
                                var verticalTracking = false
                                val velocityTracker = VelocityTracker()
                                fun cancelSwipe() {
                                    if (swipeTracking) lutSwipeState.cancel()
                                    swipeTracking = false
                                    verticalTracking = false
                                    swipeDecided = true
                                }
                                while (true) {
                                    val event = awaitPointerEvent()
                                    if (gestureStartedInPreviewControl == null) {
                                        val firstPressedChange =
                                            event.changes.firstOrNull { it.pressed }
                                        val currentPreviewBounds = previewBounds
                                        gestureStartedInPreviewControl =
                                            if (firstPressedChange != null && currentPreviewBounds != null) {
                                                val positionInRoot =
                                                    currentPreviewBounds.topLeft + firstPressedChange.position
                                                // The footer's top: the Looks and Q buttons, above the shutter.
                                                val footerTop = captureButtonBounds?.let { it.top - 53.dp.toPx() }
                                                parameterRulerBounds?.contains(positionInRoot) == true ||
                                                    // Quick settings open: a tap still closes them and focuses.
                                                    activePanel != ActivePanel.NONE ||
                                                    (footerTop != null && positionInRoot.y > footerTop)
                                            } else {
                                                false
                                            }
                                    }
                                    if (gestureStartedInPreviewControl == true) {
                                        if (event.changes.all { !it.pressed }) {
                                            viewModel.isZooming = false
                                            break
                                        }
                                        continue
                                    }
                                    if (event.changes.size >= 2) {
                                        // Pinch to zoom
                                        childConsumedDrag = true
                                        cancelSwipe()
                                        viewModel.isZooming = true
                                        val zoom = event.calculateZoom()
                                        if (zoom != 1f) {
                                            val nextZoom =
                                                (viewModel.zoomRatioByMain * zoom).coerceIn(
                                                    viewModel.globalMinZoom,
                                                    viewModel.globalMaxZoom
                                                )
                                            setZoomWithPreviewTransition(nextZoom)
                                        }
                                        event.changes.forEach { it.consume() }
                                    } else if (event.changes.size == 1) {
                                        // Single finger -> horizontal drag for LUT switch
                                        val change = event.changes[0]
                                        if (change.isConsumed && change.position != change.previousPosition) {
                                            childConsumedDrag = true
                                            cancelSwipe()
                                        }
                                        if (change.pressed && !childConsumedDrag) {
                                            val start = swipeStart ?: change.position.also {
                                                swipeStart = it
                                                swipeDownTime = change.uptimeMillis
                                                velocityTracker.resetTracking()
                                            }
                                            velocityTracker.addPosition(change.uptimeMillis, change.position)
                                            val dx = change.position.x - start.x
                                            val dy = change.position.y - start.y
                                            if (!swipeDecided && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                                                swipeDecided = true
                                                val previousLut = viewModel.peekPreviousLut()
                                                val nextLut = viewModel.peekNextLut()
                                                val horizontal = abs(dx) > abs(dy) * 1.5f
                                                // 按住超过长按时长后才移动属于长按锁焦，不再作为滑动切换
                                                val afterLongPress =
                                                    change.uptimeMillis - swipeDownTime >= longPressTimeout
                                                if (
                                                    horizontal &&
                                                    !afterLongPress &&
                                                    forCaller == null &&
                                                    nextLut != null &&
                                                    // The look stays fixed during a recording.
                                                    !state.videoRecordingState.isRecording &&
                                                    nextLut.id != currentLutId
                                                ) {
                                                    swipeTracking = true
                                                    lutSwipeState.begin(
                                                        width = size.width,
                                                        threshold = switchThreshold,
                                                        previousName = previousLut?.getName(),
                                                        nextName = nextLut.getName(),
                                                    )
                                                } else if (
                                                    abs(dy) > abs(dx) * 1.5f &&
                                                    !afterLongPress &&
                                                    !state.videoRecordingState.isRecording &&
                                                    !viewModel.showPortraitIntro &&
                                                    !viewModel.showProGuide &&
                                                    !viewModel.showBasicsGuide
                                                ) {
                                                    verticalTracking = true
                                                }
                                            }
                                            if (verticalTracking) {
                                                // Taken by the swipe: no tap focus or long-press lock at its end.
                                                change.consume()
                                            }
                                            if (swipeTracking) {
                                                // 消费事件，使预览上的点按对焦 / 长按锁焦随之取消
                                                change.consume()
                                                lutSwipeState.drag(sign(dx) * max(abs(dx) - touchSlop, 0f))
                                            }
                                        } else if (!change.pressed && verticalTracking) {
                                            change.consume()
                                            verticalTracking = false
                                            val dy = change.position.y - (swipeStart?.y ?: change.position.y)
                                            if (abs(dy) >= 40.dp.toPx()) onPictureSwipe(dy < 0)
                                        } else if (!change.pressed && swipeTracking) {
                                            change.consume()
                                            val direction = lutSwipeState.release(
                                                velocityX = velocityTracker.calculateVelocity().x,
                                                flingVelocity = flingVelocity,
                                                minFlingDistance = minFlingDistance,
                                            )
                                            swipeTracking = false
                                            val selectedLut = when {
                                                direction > 0 -> viewModel.switchToPreviousLut()
                                                direction < 0 -> viewModel.switchToNextLut()
                                                else -> null
                                            }
                                            if (selectedLut != null) {
                                                lutSwipeState.commit(direction, selectedLut.getName())
                                            } else {
                                                lutSwipeState.cancel()
                                            }
                                        }
                                    }

                                    if (event.changes.all { !it.pressed }) {
                                        cancelSwipe()
                                        viewModel.isZooming = false
                                        break
                                    }
                                }
                            }
                        },
                ) {
                    val currentCameraId = state.currentCameraId
                    val subjectOverlay by viewModel.subjectOverlay.collectAsState()
                    val smileScore by viewModel.smileScore.collectAsState()
                    val smileShots by viewModel.smileShotCount.collectAsState()
                    val faceCheckReason by viewModel.faceCheckReason.collectAsState()
                    val calibrationOffset by viewModel.getCameraOrientationOffset(currentCameraId)
                        .collectAsState(initial = 0)
                    val eyeFocusActive = eyeFocusEnabled &&
                        viewModel.isEyeFocusRuntimeAvailable &&
                        state.isAutoFocus &&
                        !state.isHyperfocalFocusEnabled &&
                        (state.focusPoint == null || state.focusPointSource == FocusPointSource.EYE)
                    val portraitMaskActive = state.captureMode == CaptureMode.PHOTO &&
                        state.useRaw &&
                        state.isRawSupported

                    // 相机准备完成后再创建 Surface，首次只打开最终选中的镜头。
                    val surfaceBounds = previewSurfaceBounds.takeIf { state.captureMode == CaptureMode.PHOTO }
                    if (isCameraPrepared && (surfaceBounds != null || state.captureMode != CaptureMode.PHOTO)) {
                        // Its own method: the screen body has outgrown one dex method's registers.
                        SeparateComposition {
                            CameraPreviewGL(
                                aspectRatio = previewAspectRatio,
                                previewSize = previewSize,
                                captureSize = state.currentCaptureSize,
                                captureMode = state.captureMode,
                                sensorOrientation = state.getCurrentCameraInfo()?.sensorOrientation
                                    ?: 0,
                                lensFacing = if (state.getCurrentCameraInfo()?.lensFacing == android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT) 0 else 1,
                                calibrationOffset = calibrationOffset,
                                frameOpticalInversionResolver = viewModel::isFrameOpticallyInverted,
                                baselineLut = viewModel.currentBaselineLutConfig,
                                currentLut = currentLutLook.config,
                                enginePreviewSettings = viewModel.currentEnginePreviewSettings,
                                baselineColorRecipeParams = currentBaselineRecipeParams,
                                colorRecipeParams = previewRecipeParamsOverride ?: currentRecipeParams,
                                focusPoint = state.focusPoint,
                                meteringPoint = state.meteringPoint,
                                // Only Spot metering's circle can be pulled off the focus frame.
                                canMoveMeteringPoint = state.supportsPointMetering && state.meteringMode == MeteringMode.SPOT &&
                                    !state.isCapturing && activePanel == ActivePanel.NONE,
                                meteringCircleMode = if (state.supportsPointMetering) state.meteringMode else MeteringMode.SYSTEM_DEFAULT,
                                onMeteringPointMove = viewModel::moveMeteringPoint,
                                onFocusPointMove = viewModel::moveFocusPoint,
                                onMeteringPointMerge = viewModel::mergeMeteringPoint,
                                focusPointSource = state.focusPointSource,
                                isFocusLocked = state.isFocusLocked,
                                isFocusing = state.isFocusing,
                                focusSuccess = state.focusSuccess,
                                fixedFocus = !state.supportsPointAutoFocus,
                                focusHeld = state.shutterKeyHeld,
                                onFocusIdle = viewModel::unlockFocus,
                                subjectOverlay = subjectOverlay,
                                smileScore = smileScore?.score,
                                smileThreshold = viewModel.smileThreshold,
                                smileShots = smileShots,
                                previewMeteringPoint = state.previewMeteringPoint,
                                previewMeteringMode = state.previewMeteringMode,
                                previewMeteringUsesEye = state.previewMeteringUsesEye,
                                onSurfaceTextureReady = { surfaceTexture ->
                                    if (previewSurfaceTexture == null) com.hinnka.mycamera.utils.PLog.i(com.hinnka.mycamera.viewmodel.THUMB_MOTION, "preview surface attached")
                                    previewSurfaceTexture = surfaceTexture
                                },
                                onSurfaceDestroyed = { surfaceTexture ->
                                    if (previewSurfaceTexture === surfaceTexture) {
                                        previewSurfaceTexture = null
                                    }
                                    viewModel.closeCamera(surfaceTexture)
                                },
                                onTap = { x, y, w, h ->
                                    // Quick settings, the everyday row and an open ruler close and the tap still focuses;
                                    // the manual values stay (only a swipe down hides them). Other panels only close.
                                    lowLightOffer.dismiss()
                                    everydayRowShown = false
                                    showParameterRuler = false
                                    scrubRulerShown = false
                                    if (activePanel == ActivePanel.SETTINGS) activePanel = ActivePanel.NONE
                                    if (activePanel != ActivePanel.NONE) {
                                        activePanel = ActivePanel.NONE
                                    } else {
                                        viewModel.focusOnPoint(x, y, w, h)
                                    }
                                },
                                // No focus lock on the picture, as on a Sony camera: the camera key's half-press holds
                                // focus and exposure, and manual values are the lasting lock.
                                onLongPress = { _, _, _, _ ->
                                    if (activePanel != ActivePanel.NONE) activePanel = ActivePanel.NONE
                                },
                                onHistogramUpdated = { viewModel.handleHistogramUpdate(it) },
                                onMeteringUpdated = { w, l -> viewModel.handleMeteringUpdate(w, l) },
                                onHighlightPointUpdated = { hx, hy ->
                                    viewModel.handleHighlightPointUpdate(
                                        hx,
                                        hy
                                    )
                                },
                                onEyeFocusInputAvailable = if (eyeFocusActive || portraitMaskActive || state.isPortraitMode || faceCheckReason != null) {
                                    viewModel::handleEyeFocusInputUpdate
                                } else {
                                    null
                                },
                                onFirstPreviewFrame = viewModel::onFirstPreviewFrame,
                                onGLSurfaceViewReady = {
                                    viewModel.glSurfaceView = it
                                },
                                livePhotoRecorder = viewModel.livePhotoRecorder,
                                videoLogProfile = state.videoConfig.logProfile,
                                isEyeFocusBusy = viewModel.isEyeFocusBusy,
                                isAutoFocus = state.isAutoFocus,
                                focusPeakingEnabled = focusPeakingEnabled && !state.isHyperfocalFocusEnabled,
                                stabilizationCoordinator = viewModel.realtimeStabilizationCoordinator,
                                stabilizationInputSize = if (
                                    state.captureMode == CaptureMode.VIDEO &&
                                    state.videoConfig.stabilizationMode ==
                                        VideoStabilizationMode.ENHANCED
                                ) {
                                    state.videoCapabilities
                                        .enhancedStabilizationInputSizesByResolution[
                                            state.videoConfig.resolution
                                        ] ?: previewSize
                                } else {
                                    previewSize
                                },
                                photoPreviewStabilizationEnabled =
                                    state.photoPreviewStabilizationEnabled,
                                videoPreviewStabilizationEnabled =
                                    state.videoConfig.stabilizationMode ==
                                        VideoStabilizationMode.ENHANCED,
                                videoPreviewStabilizationStrength =
                                    state.videoConfig.enhancedStabilizationStrength,
                                videoPreviewStabilizationLookahead =
                                    state.videoConfig.enhancedStabilizationLookahead,
                                surfaceBounds = surfaceBounds,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }

                    // Black at start-up until the camera's first frame, then a quick fade-in. Later switches
                    // are never covered: the held frame above moves to the new picture and fades out.
                    // Not under a held frame: fading both would dip through black instead of crossing to the live view.
                    if (!hasPlayedInitialPreviewTransition && returnFrame == null) {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .graphicsLayer { alpha = previewTransitionCoverAlpha.value }
                                .background(Color.Black)
                        )
                    }

                    LensSwitchTransitionOverlay(lensSwitchTransition, Modifier.fillMaxSize())

                    // While the camera is off to cool down, show black instead of the last frozen frame.
                    if (viewModel.showVideoHeatStopDialog) {
                        Box(Modifier.fillMaxSize().background(Color.Black))
                    }

                    // Portrait shows its aperture with the manual values instead.
                    val showVirtualApertureIndicator =
                        state.captureMode != CaptureMode.VIDEO &&
                            state.isVirtualApertureEnabled && !state.isPortraitMode
                    if (showVirtualApertureIndicator) {
                        Column(
                            modifier = Modifier
                                .padding(
                                    top = TopEdgeLineHeight + 8.dp,
                                    end = 12.dp
                                )
                                .align(Alignment.TopEnd),
                            horizontalAlignment = Alignment.End,
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            if (showVirtualApertureIndicator) {
                                Surface(
                                    color = Color.Black.copy(alpha = 0.2f),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text(
                                        text = stringResource(
                                            R.string.virtual_aperture_viewfinder_hint,
                                            formatVirtualApertureFStop(state.virtualAperture)
                                        ),
                                        color = Color.White,
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Medium,
                                        style = TextStyle(shadow = ViewfinderTextShadow),
                                        modifier = Modifier.padding(
                                            horizontal = 6.dp,
                                            vertical = 3.dp
                                        )
                                    )
                                }
                            }
                        }
                    }

                    Box(
                        modifier = Modifier.fillMaxSize()
                    ) {
                        multipleExposureState.previewBitmap?.let { previewBitmap ->
                            Image(
                                bitmap = previewBitmap.asImageBitmap(),
                                contentDescription = null,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .autoRotate(matchParentSize = true),
                                alpha = 0.45f,
                                contentScale = ContentScale.Crop
                            )
                        }

                        // 网格线覆盖
                        if (state.showGrid) {
                            GridOverlay(
                                aspectRatio = previewAspectRatio,
                                style = state.gridStyle,
                                modifier = Modifier.fillMaxSize()
                            )
                        }

                        // 水平仪覆盖
                        if (showLevelIndicator) {
                            LevelIndicatorOverlay(
                                aspectRatio = previewAspectRatio,
                                modifier = Modifier.fillMaxSize()
                            )
                        }

                        // 倒计时覆盖
                        if (state.countdownValue > 0) {
                            CountdownOverlay(
                                countdownValue = state.countdownValue,
                                modifier = Modifier.fillMaxSize()
                            )
                        }

                        if (state.burstCapturing && burstCapturingCount > 0) {
                            BurstCaptureOverlay(
                                count = burstCapturingCount,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(top = TopEdgeLineHeight)
                            )
                        }


                    }

                    androidx.compose.animation.AnimatedVisibility(
                        visible = isXpan,
                        modifier = Modifier.fillMaxSize(),
                        enter = fadeIn(XpanPartsFade),
                        exit = fadeOut(XpanPartsFade)
                    ) {
                        CornerOverlay(
                            modifier = Modifier.fillMaxSize(),
                            radius = XpanViewfinderInnerBorder,
                            color = Color.Black
                        )
                    }

                    LutSwipeIndicator(state = lutSwipeState)
                }
            }

            if (isXpan) {
                // Center both side bars in the space above the capture controls, which
                // overlap the lower part of the XPAN viewfinder.
                val sideControlsBottom = minOf(
                    viewfinderTop + cardHeight,
                    contentHeight - CameraControlsLayoutDefaults.CaptureAreaHeight -
                        CameraControlsLayoutDefaults.CaptureClearance
                )
                xpanSideLayoutHolder[0] = XpanSideLayout(
                    cardHeight,
                    (sideControlsBottom - viewfinderTop).coerceIn(0.dp, cardHeight),
                    xpanFullSideWidth,
                )
            }
            val shownXpanSideWidth = xpanSideWidth
            AnimatedVisibility(visible = isXpan, enter = fadeIn(XpanPartsFade), exit = fadeOut(XpanPartsFade)) {
                val xpanSides = xpanSideLayoutHolder[0] ?: return@AnimatedVisibility
                val cardHeight = xpanSides.cardHeight
                val sideControlsHeight = xpanSides.sideControlsHeight
                val xpanSideWidth = xpanSides.sideWidth
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(cardHeight)
                        .padding(bottom = cardHeight - sideControlsHeight),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .width(xpanSideWidth)
                            // Rides the picture's edge in and out of the screen during a ratio slide.
                            .graphicsLayer { translationX = -(xpanSideWidth - shownXpanSideWidth).toPx() },
                        contentAlignment = Alignment.Center
                    ) {
                        ZoomControlBarVerticel(
                            viewModel = viewModel,
                            zoomRatio = viewModel.zoomRatioByMain,
                            availableCameras = state.availableCameras,
                            currentCameraId = state.getCurrentCameraInfo()?.cameraId ?: "0",
                            onZoomChange = { setZoomWithPreviewTransition(it) },
                            onZoomStopClick = { animateZoomStopWithPreviewTransition(it) },
                            onLensSwitch = { lensId -> switchToLensWithPreviewTransition(lensId) },
                            onFilterClick = {
                                activePanel =
                                    if (activePanel == ActivePanel.FILTERS) ActivePanel.NONE else ActivePanel.FILTERS
                            },
                        )
                    }
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .width(xpanSideWidth)
                            .graphicsLayer { translationX = (xpanSideWidth - shownXpanSideWidth).toPx() },
                        contentAlignment = Alignment.Center
                    ) {
                        CameraParameterBarVerticel(
                            state = state,
                            selectedParameter = selectedParameter.takeIf {
                                showParameterRuler
                            },
                            onParameterClick = onParameterClick,
                        )
                    }
                }
            }
        }


        // Front flash: the footer turns white to start lighting the face while the picture is still framed.
        // It follows the mode chosen on the dial, not the camera's report, which comes up to a second later:
        // switching from Video to Photo shows the white footer at once, not the plain one in between.
        val dialIsVideo = modeLine.mode == CameraShootingMode.VIDEO.dialIndex(modeLine.proAvailable)
        val footerWhite by animateFloatAsState(
            targetValue = if (state.flashMode == 1 && !dialIsVideo &&
                state.getCurrentCameraInfo()?.lensType == LensType.FRONT) 1f else 0f,
            animationSpec = tween(220),
            label = "footerWhite"
        )
        val controls = @Composable { modifier: Modifier ->
          CompositionLocalProvider(LocalLightFooter provides (footerWhite > 0.5f)) {
            Controls(
                state = state,
                viewModel = viewModel,
                galleryViewModel = galleryViewModel,
                latestPhoto = latestPhoto,
                useMultipleExposure = useMultipleExposure,
                multipleExposureState = multipleExposureState,
                exposureCount = exposureCount,
                onGalleryThumbnailBoundsChanged = { bounds ->
                    galleryThumbnailBounds = bounds
                    viewModel.thumbnailBoundsInRoot = bounds
                },
                onCaptureButtonBoundsChanged = { bounds ->
                    captureButtonBounds = bounds
                },
                onSwitchCameraClick = ::switchCameraWithPreviewTransition,
                onCaptureModeSelected = ::selectShootingMode,
                noteLine = noteLine,
                onSnapshot = {
                    scope.launch {
                        snapshotFlash.snapTo(0.7f)
                        snapshotFlash.animateTo(0f, tween(250))
                    }
                },
                previewPending = !previewTransitionRevealing &&
                    (!hasPlayedInitialPreviewTransition || previewTransitionAwaitingResume),
                onCaptureTap = {
                    lowLightOffer.dismiss()
                    val shouldDebounceRawCapture =
                        state.useRaw && state.captureMode == CaptureMode.PHOTO
                    if (shouldDebounceRawCapture) {
                        if (rawCaptureTapLocked) {
                            return@Controls
                        }
                        rawCaptureTapLocked = true
                        scope.launch {
                            delay(RawCaptureTapDebounceMillis)
                            rawCaptureTapLocked = false
                        }
                    }

                    if (enableDevelopAnimation && state.captureMode == CaptureMode.PHOTO) {
                        viewModel.glSurfaceView?.capturePreviewFrame(maxLongEdge = 1440) { bitmap ->
                            if (scope.isActive && enableDevelopAnimation &&
                                currentCaptureModeForEffects == CaptureMode.PHOTO
                            ) {
                                pendingCaptureAnimationBitmap?.recycleIfAlive()
                                pendingCaptureAnimationBitmap = bitmap
                            } else {
                                bitmap.recycleIfAlive()
                            }
                        }
                    }
                    if (useMultipleExposure && state.captureMode == CaptureMode.PHOTO) {
                        exposuresPressed = minOf(exposureCount + 1, multipleExposureState.targetCount)
                    }
                    viewModel.capture()
                },
                onGalleryClick = {
                    // A split screen keeps the camera running beside the viewer, so nothing to hold there.
                    if (!viewModel.isExpanded) viewModel.holdPreviewFrame()
                    onGalleryClick()
                },
                isXpan = isXpan,
                onLooksClick = {
                    activePanel = if (activePanel == ActivePanel.FILTERS) ActivePanel.NONE else ActivePanel.FILTERS
                },
                modeLine = modeLine,
                onQuickSettingsClick = {
                    activePanel = if (activePanel == ActivePanel.SETTINGS) ActivePanel.NONE else ActivePanel.SETTINGS
                },
                onSettingsClick = {
                    activePanel = ActivePanel.NONE
                    onSettingsClick()
                },
                zoomCollar = if ((!isXpan || zoomControlShown > 0f) && activePanel == ActivePanel.NONE) {
                    { fold ->
                        // The user's own control while it fades out: XPAN itself always uses the collar.
                        if (zoomControlChoice == ZoomControl.COLLAR) ZoomCollar(
                            viewModel = viewModel,
                            zoomRatio = viewModel.zoomRatioByMain,
                            availableCameras = state.availableCameras,
                            currentCameraId = state.getCurrentCameraInfo()?.cameraId ?: "0",
                            enabled = state.getCurrentCameraInfo() != null,
                            onZoom = { setZoomWithPreviewTransition(it) },
                            onStop = { animateZoomStopWithPreviewTransition(it) },
                            fold = fold,
                            modifier = Modifier.graphicsLayer { alpha = zoomControlShown }
                        ) else ZoomDial(
                            kind = zoomControlChoice,
                            overPicture = zoomOverPicture,
                            viewModel = viewModel,
                            zoomRatio = viewModel.zoomRatioByMain,
                            availableCameras = state.availableCameras,
                            currentCameraId = state.getCurrentCameraInfo()?.cameraId ?: "0",
                            enabled = state.getCurrentCameraInfo() != null,
                            onZoom = { setZoomWithPreviewTransition(it) },
                            onReading = { noteLine.say(it, icon = AppIcons.ZoomInLine, holdMs = 1000L) },
                            fold = fold,
                            modifier = Modifier.graphicsLayer { alpha = zoomControlShown }
                        )
                    }
                } else {
                    null
                },
                zoomControl = zoomControl,
                // Moves with the side strips while a slide enters or leaves XPAN.
                sideControlInset = if (xpanFullSideWidth > 0.dp) {
                    lerp(
                        CameraControlsLayoutDefaults.SideMargin,
                        // A slide that starts mid-slide can begin with strips narrower than a button.
                        ((xpanFullSideWidth - CameraControlsLayoutDefaults.SideButtonSize) / 2).coerceAtLeast(0.dp),
                        (xpanSideWidth / xpanFullSideWidth).coerceIn(0f, 1f)
                    )
                } else {
                    null
                },
                modifier = modifier
            )
          }
        }

        val quickSheetCover by animateFloatAsState(
            targetValue = if (activePanel == ActivePanel.SETTINGS || activePanel == ActivePanel.FILTERS) 1f else 0f,
            animationSpec = tween(160),
            label = "quickSheetCover"
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .paint(backgroundPainter, contentScale = ContentScale.Crop)
                .navigationBarsPadding()
                .onGloballyPositioned { previewSurfaceBounds = it.boundsInRoot() },
        ) {
            // The viewfinder is always the bottom layer. Its selected aspect ratio is fitted
            // to the full available area before camera controls are overlaid.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(cardHeight)
                    .align(Alignment.TopCenter)
                    .offset(y = viewfinderTop)
                    .onGloballyPositioned { coordinates ->
                        viewfinderAreaBounds = coordinates.boundsInRoot()
                    },
                contentAlignment = Alignment.Center
            ) {
                viewfinder()
            }

            previewTransitionFrame?.let { frame ->
                var layerOrigin by remember { mutableStateOf(Offset.Zero) }
                Canvas(
                    Modifier
                        .fillMaxSize()
                        .onGloballyPositioned { layerOrigin = it.positionInRoot() }
                ) {
                    val cover = previewTransitionCoverAlpha.value
                    val from = previewMorphFrom
                    val to = previewMorphTo
                    if (cover <= 0f || from == null || to == null) return@Canvas
                    val rect = androidx.compose.ui.geometry.lerp(from, to, previewMorphProgress.value).translate(-layerOrigin)
                    // Fades on the new camera's first frame, even while it is still moving.
                    drawCenterCropped(frame, rect, alpha = cover)
                    if (frame === returnFrameImage) drawRect(Color.Black, rect.topLeft, rect.size, alpha = HeldFrameDim * cover)
                }
            }

            // A picture reaching below the top of the shutter gets a soft scrim under the footer controls.
            // It only ever fades: while a held frame moves from or to a picture under the shutter, it stays
            // until that move has finished, and comes up as soon as the new picture will reach there, so it is
            // never added over a picture or taken away from one.
            val shutterTopAboveBottom = CameraControlsLayoutDefaults.bottomPadding(zoomControl) +
                (CameraControlsLayoutDefaults.ModeZoneHeight + CameraControlsLayoutDefaults.CaptureButtonSize) / 2
            val liveUnderShutter = viewfinderTop + cardHeight > contentHeight - shutterTopAboveBottom
            val heldFrameUnderShutter by remember {
                derivedStateOf {
                    val top = captureButtonBounds?.top ?: return@derivedStateOf false
                    val from = previewMorphFrom
                    val to = previewMorphTo
                    // The move, not the held frame's fade: the frame may fade out before it has arrived.
                    if (previewTransitionFrame == null || previewMorphProgress.value >= 1f || from == null || to == null) {
                        false
                    } else {
                        from.bottom > top || to.bottom > top
                    }
                }
            }
            val footerScrim by animateFloatAsState(
                targetValue = if ((liveUnderShutter || heldFrameUnderShutter) && footerWhite < 0.5f) 1f else 0f,
                animationSpec = tween(220),
                label = "footerScrim"
            )
            if (footerWhite > 0f) {
                // Everything under the picture; when the picture reaches the shutter, the shutter's zone over it.
                val whiteHeight = maxOf(contentHeight - (viewfinderTop + cardHeight), CameraControlsLayoutDefaults.captureAreaHeight(zoomControl))
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(whiteHeight)
                        .graphicsLayer { alpha = footerWhite * (1f - quickSheetCover) }
                        .background(Color.White)
                )
            }
            if (footerScrim > 0f) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(140.dp)
                        .graphicsLayer { alpha = footerScrim }
                        .background(
                            Brush.verticalGradient(0f to Color.Transparent, 0.45f to Color.Black.copy(alpha = 0.45f))
                        )
                )
            }

            // Active settings and the histogram on the picture's top edge, while quick settings are closed.
            // While recording the time sits in a pill at the centre, the marks to its left and the space left,
            // when it runs low, to its right; the heat gauge is a second line under it when the phone is hot. A tap opens quick settings, unless recording.
            // From the first shot's press until it is discarded, Done is tapped or the last shot is pressed; the row
            // leaves at once then, without waiting for the picture to be put together and saved.
            val multipleExposureActionsShown = useMultipleExposure && state.captureMode == CaptureMode.PHOTO &&
                exposureCount >= 1 && !multipleExposureState.isProcessing &&
                exposureCount < multipleExposureState.targetCount
            val topEdgeMarks = buildList {
                if (isVideoMode) {
                    if (state.videoConfig.torchEnabled && state.videoCapabilities.supportsTorch && !state.slowMotion.enabled) {
                        add(TopEdgeMark(Badge(AppIcons.BulbLine)))
                    }
                    if (state.videoConfig.logProfile != VideoLogProfile.OFF) add(TopEdgeMark(Badge(text = "LOG")))
                    if (state.slowMotion.enabled && !state.videoRecordingState.isRecording && !state.videoRecordingState.isProcessing) add(TopEdgeMark(Badge(AppIcons.GaugeLine, sub = stringResource(R.string.quick_on).uppercase())))
                } else {
                    if (useLivePhoto) add(TopEdgeMark(Badge(AppIcons.LivePhotoLine)))
                    if (state.timerSeconds > 0) add(TopEdgeMark(Badge(AppIcons.StopwatchLine, sub = "${state.timerSeconds}s")))
                    smileSizeLetter(viewModel.smileThreshold)?.let { add(TopEdgeMark(Badge(AppIcons.MoodSmileLine, sub = it))) }
                    // The front camera has no LED: only its screen flash shows, whatever else the flash mode says.
                    if (state.usesScreenFlash || (state.flashMode != 0 && state.videoCapabilities.supportsTorch)) {
                        add(TopEdgeMark(if (state.flashMode == 2) Badge(AppIcons.BulbLine) else Badge(AppIcons.BoltLine, sub = stringResource(R.string.quick_on).uppercase())))
                    }
                    if (useMultipleExposure) {
                        add(TopEdgeMark(Badge(AppIcons.MultiExposureLine, sub = "$exposureCount/${multipleExposureState.targetCount}")))
                    }
                    // Frames don't show on the live picture, so a mark says one will be added.
                    if (viewModel.currentFrameId != null) add(TopEdgeMark(Badge(AppIcons.FrameLine)))
                    // Exposure held by a half-pressed camera key, like a camera's AE lock mark.
                    if (state.exposureHeld) add(TopEdgeMark(Badge(text = "AE-L")))
                    ambientLux?.takeIf { it < LuxMarkBelow }?.let { lux ->
                        // A reading, not a setting: white.
                        add(TopEdgeMark(Badge(AppIcons.SunLowLine, text = stringResource(R.string.night_lux_mark, lux.roundToInt())), Color.White))
                    }
                }
            }
            val topEdgeHistogram = state.histogram.takeIf { isPhotoStyleMode && showHistogram }
            val recordingLine = isVideoMode && state.videoRecordingState.isRecording
            val recordingSecondsLeft = rememberRecordingSecondsLeft(recordingLine, state.videoConfig)
            val storageLow = recordingSecondsLeft?.let { it < SPACE_LOW_SECONDS } == true
            LaunchedEffect(storageLow) { viewModel.setRecordingStorageLow(storageLow) }
            AnimatedVisibility(
                visible = activePanel != ActivePanel.SETTINGS && activePanel != ActivePanel.FILTERS &&
                    !everydayRowShown && (recordingLine || topEdgeMarks.isNotEmpty() || topEdgeHistogram != null),
                enter = fadeIn(tween(150)),
                exit = fadeOut(tween(150)),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = overlayTop)
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    TopEdgeLine(
                        marks = topEdgeMarks,
                        histogram = topEdgeHistogram,
                        onClick = {
                            if (recordingLine) noteLine.say(R.string.video_locked_while_recording)
                            else if (forCaller == null) everydayRowShown = true
                        },
                        center = if (recordingLine) {
                            {
                                RecordingPill(
                                    elapsedMs = state.videoRecordingState.elapsedMs,
                                    isPaused = state.videoRecordingState.isPaused,
                                    isHot = state.videoRecordingState.isHot,
                                    heatGauge = state.videoRecordingState.heatGauge
                                )
                            }
                        } else null,
                        trailing = recordingSecondsLeft?.takeIf { recordingLine && it < 20 * 60 }?.let { left ->
                            { SpaceLeftMark(left) }
                        }
                    )
                    if (recordingLine && state.videoRecordingState.isHot) {
                        HeatGauge(state.videoRecordingState.heatGauge, barWidth = 64.dp)
                    }
                }
            }
            // The camera's scene and condition hints: the right end of the same line, whenever it could show.
            val sceneHints by viewModel.sceneHints.collectAsState()
            AnimatedVisibility(
                visible = activePanel != ActivePanel.SETTINGS && activePanel != ActivePanel.FILTERS &&
                    !everydayRowShown && !recordingLine && sceneHints.isNotEmpty(),
                enter = fadeIn(tween(150)),
                exit = fadeOut(tween(150)),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = overlayTop, end = 16.dp)
                    .height(TopEdgeLineHeight)
            ) {
                SceneHintIcons(sceneHints, Modifier.wrapContentHeight(Alignment.CenterVertically))
            }

            // Portrait offers its guide in a pill centred just above the picture's bottom, the manual
            // values and the shutter, until the guide has been opened once. After that the same pill
            // reminds once, while the depth model is missing, and opens the guide at its download.
            val depthModelState by DepthModelManager.observe(context).collectAsState()
            val depthModelMissing = depthModelState is DepthModelDownloadState.Missing ||
                depthModelState is DepthModelDownloadState.Failed
            val showDepthReminder = portraitIntroSeen && !portraitDepthReminderSeen && depthModelMissing
            // Guide pills sit 8 dp above the highest of a 4:3 picture's bottom, the manual values and the shutter.
            val cameraScreenTop = cameraScreenBounds?.top ?: 0f
            val guidePillBottom = listOfNotNull(
                with(LocalDensity.current) { overlayBottom.toPx() } + cameraScreenTop,
                parameterBarTop.takeIf { multipleExposureActionsShown || !isXpan && (manualControlsShown || anyManualValue) },
                captureButtonBounds?.top,
            ).minOrNull()?.let { it - cameraScreenTop }
            // The pill fades while a manual value's ruler is open over it, and comes back when it closes.
            val guidePillAlpha by animateFloatAsState(if (rulerShown) 0f else 1f, tween(160), label = "guidePillAlpha")
            val guidePillPlacement = Modifier
                .align(Alignment.TopCenter)
                .layout { measurable, constraints ->
                    val placeable = measurable.measure(constraints)
                    layout(placeable.width, placeable.height) {
                        // Left unplaced once faded, so it takes no taps.
                        if (guidePillAlpha > 0f) {
                            placeable.place(0, ((guidePillBottom ?: 0f) - 8.dp.toPx()).roundToInt() - placeable.height)
                        }
                    }
                }
                .graphicsLayer { alpha = guidePillAlpha }
            if (
                state.isPortraitMode && state.captureMode == CaptureMode.PHOTO &&
                (!portraitIntroSeen || showDepthReminder) &&
                activePanel == ActivePanel.NONE && !noteLine.shown && !viewModel.showPortraitIntro
            ) {
                if (guidePillBottom != null) {
                    ModeGuidePill(
                        icon = if (showDepthReminder) AppIcons.DownloadLine else AppIcons.InfoLine,
                        text = stringResource(if (showDepthReminder) R.string.portrait_depth_pill else R.string.portrait_guide_pill),
                        onClick = {
                            if (showDepthReminder) {
                                preferencesRepository.updateAsync { this.portraitDepthReminderSeen = true }
                                viewModel.showPortraitHelp(atBlur = true)
                            } else {
                                viewModel.showPortraitHelp()
                            }
                        },
                        modifier = guidePillPlacement
                    )
                }
            }
            // Pro offers its guide the same way, until it has been opened once.
            val proMode = state.captureMode == CaptureMode.PHOTO && state.useRaw && state.isRawSupported &&
                !state.isPortraitMode
            if (
                proMode && !proGuideSeen && guidePillBottom != null &&
                activePanel == ActivePanel.NONE && !noteLine.shown && !viewModel.showProGuide
            ) {
                ModeGuidePill(
                    icon = AppIcons.InfoLine,
                    text = stringResource(R.string.pro_guide_pill),
                    onClick = { viewModel.showProHelp() },
                    modifier = guidePillPlacement
                )
            }
            // In low light Photo mode offers Night in the same place; a tap rolls the dial there.
            val photoMode = state.captureMode == CaptureMode.PHOTO && !proMode && !state.isPortraitMode &&
                !state.isNightMode && forCaller == null
            val offerNight = photoMode && lowLightOffer.offered && !lowLightOffer.dismissed &&
                modeLine.shownMode == CameraShootingMode.PHOTO && !modeLine.lift.isRunning && modeLine.lift.value == 0f
            if (
                offerNight && guidePillBottom != null &&
                activePanel == ActivePanel.NONE && !noteLine.shown && !viewModel.showBasicsGuide
            ) {
                ModeGuidePill(
                    icon = AppIcons.MoonStars,
                    text = stringResource(R.string.night_low_light_pill),
                    onClick = {
                        lowLightOffer.dismiss()
                        modeLine.rollTo(CameraShootingMode.NIGHT)
                    },
                    modifier = guidePillPlacement
                )
            }
            // Slow motion caps the exposure at 1/960 s: say so when the scene gives too little light for that.
            if (
                state.captureMode == CaptureMode.VIDEO && state.slowMotion.enabled && state.slowMotion.dark &&
                guidePillBottom != null && activePanel == ActivePanel.NONE && !noteLine.shown
            ) {
                ModeGuidePill(
                    icon = AppIcons.CandleLine,
                    text = stringResource(R.string.slow_motion_dark_pill),
                    onClick = {},
                    modifier = guidePillPlacement
                )
            }
            // While the burst is read out the viewfinder stands still: count the frames that have arrived, then check them off.
            val burst = state.slowMotion
            AnimatedVisibility(
                visible = state.captureMode == CaptureMode.VIDEO && burst.burstPhase != BurstPhase.NONE,
                enter = fadeIn(tween(150)),
                exit = fadeOut(tween(300)),
                modifier = Modifier.align(Alignment.Center)
            ) {
                Row(
                    modifier = Modifier
                        .autoRotate()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(start = 12.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (burst.burstPhase == BurstPhase.CAPTURING) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = Color.White)
                    } else {
                        Icon(AppIcons.CheckLine, contentDescription = null, tint = ModeAmber, modifier = Modifier.size(20.dp))
                    }
                    Text(
                        "${burst.burstFrames} / ${burst.burstTotal}",
                        color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium,
                        style = TextStyle(shadow = ViewfinderTextShadow)
                    )
                }
            }
            // Photo mode offers the camera basics the same way, on every launch until opened once.
            if (
                photoMode && !offerNight && !basicsGuideSeen && guidePillBottom != null &&
                activePanel == ActivePanel.NONE && !noteLine.shown && !viewModel.showBasicsGuide
            ) {
                ModeGuidePill(
                    icon = AppIcons.InfoLine,
                    text = stringResource(R.string.basics_guide_pill),
                    onClick = { viewModel.showBasicsHelp() },
                    modifier = guidePillPlacement
                )
            }

            CameraBottomControlsLayout(
                viewfinderBottom = overlayBottom,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        // The footer gives way under the quick settings sheet so it doesn't show through.
                        alpha = controlsArrival.value * (1f - quickSheetCover)
                        translationY = (1f - controlsArrival.value) * 16.dp.toPx()
                    },
                parameterRuler = {
                    AnimatedVisibility(
                        visible = rulerShown,
                        // Gives way with the footer while the mode list is open.
                        modifier = Modifier.graphicsLayer { alpha = 1f - modeLine.side },
                        enter = expandVertically(
                            animationSpec = tween(220, easing = FastOutSlowInEasing),
                            expandFrom = Alignment.Bottom
                        ) + fadeIn(tween(160)),
                        exit = shrinkVertically(
                            animationSpec = tween(180, easing = FastOutSlowInEasing),
                            shrinkTowards = Alignment.Bottom
                        ) + fadeOut(tween(120))
                    ) {
                        parameterRuler(
                            Modifier
                                .then(if (isXpan) Modifier.width(viewfinderContentWidth) else Modifier)
                                .onGloballyPositioned { coordinates ->
                                    // Only while it shows: during its exit animation it keeps reporting its
                                    // full rectangle, which would leave swipes there ignored after it has gone.
                                    parameterRulerBounds = coordinates.boundsInRoot().takeIf { rulerShown }
                                }
                        )
                    }
                },
                parameterBar = {
                  // A multiple exposure's actions sit above the manual values, so Done stays in reach when they open.
                  Column(
                      modifier = Modifier
                          .onGloballyPositioned { parameterBarTop = it.boundsInRoot().top }
                          // Gives way with the footer while the mode list is open.
                          .graphicsLayer { alpha = 1f - modeLine.side },
                      horizontalAlignment = Alignment.CenterHorizontally
                  ) {
                    AnimatedVisibility(
                        visible = multipleExposureActionsShown,
                        enter = fadeIn(tween(180)) + slideInVertically(tween(260)) { it / 5 },
                        exit = fadeOut(tween(150))
                    ) {
                        MultipleExposureActions(
                            state = multipleExposureState,
                            onDiscard = {
                                exposuresPressed = 0
                                viewModel.cancelMultipleExposureSession()
                            },
                            onUndo = { viewModel.undoLastMultipleExposureFrame() },
                            onFinish = { viewModel.finishMultipleExposureSession() },
                            onFinishTooEarly = { noteLine.say(R.string.multiple_exposure_needs_two) }
                        )
                    }
                    if (!isXpan) {
                        // Swipes that start on the values themselves work too: down closes, up opens.
                        Box(
                            Modifier
                                .pointerInput(Unit) {
                                    var dragged = 0f
                                    detectVerticalDragGestures(
                                        onDragStart = { dragged = 0f },
                                        onDragEnd = {
                                            if (abs(dragged) >= 40.dp.toPx()) onPictureSwipe(dragged < 0)
                                        },
                                        onVerticalDrag = { change, amount ->
                                            dragged += amount
                                            change.consume()
                                        }
                                    )
                                }
                        ) {
                            androidx.compose.animation.AnimatedVisibility(
                                visible = manualControlsShown,
                                enter = fadeIn(tween(180)) + slideInVertically(tween(180)) { it / 3 },
                                exit = fadeOut(tween(150)) + slideOutVertically(tween(150)) { it / 3 }
                            ) {
                                parameterBar(selectedParameter.takeIf { rulerShown }, onParameterClick)
                            }
                            // Closed: only the values set by hand; a tap opens the panel at that value.
                            androidx.compose.animation.AnimatedVisibility(
                                visible = !manualControlsShown && anyManualValue,
                                enter = fadeIn(tween(180)),
                                exit = fadeOut(tween(120)),
                                modifier = Modifier.align(Alignment.Center)
                            ) {
                                ManualValuesLine(
                                    state = state,
                                    onValueClick = { parameter ->
                                        manualControlsShown = true
                                        selectedParameter = parameter
                                        showParameterRuler = true
                                    }
                                )
                            }
                        }
                    }
                  }
                },
                captureControls = {
                    controls(Modifier.fillMaxWidth())
                }
            )

            // Notes use the mode guides' pill, 8 dp above the zoom collar (or the manual values when they show),
            // whatever the picture's shape, so a note sits in the same place in every mode and while recording.
            val noteBottom = listOfNotNull(
                captureButtonBounds?.top?.let { it - with(LocalDensity.current) { CameraControlsLayoutDefaults.zoomClearance(zoomControl).toPx() } },
                parameterBarTop.takeIf { multipleExposureActionsShown || !isXpan && (manualControlsShown || anyManualValue) },
            ).minOrNull()?.let { it - (cameraScreenBounds?.top ?: 0f) }
            if (noteBottom != null) {
                NoteLine(
                    state = noteLine,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .layout { measurable, constraints ->
                            val placeable = measurable.measure(constraints)
                            layout(placeable.width, placeable.height) {
                                placeable.place(0, (noteBottom - 8.dp.toPx()).roundToInt() - placeable.height)
                            }
                        }
                )
            }
            // Another app's photo: the wait is named where the guides sit, on the picture.
            if (forCaller != null && guidePillBottom != null) {
                val progress = state.photoCaptureProgress
                // 0 = pressed, no frame yet; 1 = frames arriving; 2 = every frame is in.
                var stage by remember { mutableIntStateOf(0) }
                val vibration = remember(context) { VibrationHelper(context) }
                LaunchedEffect(forCaller.busy) { if (!forCaller.busy) stage = 0 }
                LaunchedEffect(progress?.captureId, progress?.lastFrameArrived) {
                    val framesIn = if (progress == null) stage == 1 else progress.lastFrameArrived
                    if (framesIn && stage < 2) {
                        stage = 2
                        // A light tick: the phone may move again.
                        vibration.vibrate(VibrationHelper.LIGHT_TICK_MS)
                    } else if (progress != null && !framesIn) {
                        stage = 1
                    }
                }
                val frames = state.activeMultiFrameCount
                val wait = when {
                    !forCaller.busy || state.countdownValue > 0 -> null
                    // From the press, so the note never names the processing before the frames are taken.
                    stage < 2 -> if (frames > 1) stringResource(R.string.capture_hold_still_frames, frames) else null
                    frames > 1 -> stringResource(R.string.capture_processing_frames, frames)
                    else -> stringResource(R.string.capture_processing)
                }
                if (wait != null) ModeGuidePill(icon = AppIcons.InfoLine, text = wait, onClick = {}, modifier = guidePillPlacement)
            }

            // A short white flash over the picture when Snapshot takes a photo while recording.
            if (snapshotFlash.value > 0f) previewBounds?.let { bounds ->
                val origin = cameraScreenBounds?.topLeft ?: Offset.Zero
                val density = LocalDensity.current
                Box(
                    Modifier
                        .offset { IntOffset((bounds.left - origin.x).roundToInt(), (bounds.top - origin.y).roundToInt()) }
                        .size(with(density) { bounds.width.toDp() }, with(density) { bounds.height.toDp() })
                        .graphicsLayer { alpha = snapshotFlash.value }
                        .background(Color.White)
                )
            }

            // Front flash: the whole screen goes white while the shot is taken.
            val screenFlash by animateFloatAsState(
                targetValue = if (viewModel.screenFlashLit) 1f else 0f,
                animationSpec = tween(if (viewModel.screenFlashLit) 150 else 200),
                label = "screenFlash"
            )
            if (screenFlash > 0f) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .graphicsLayer { alpha = screenFlash }
                        .background(Color.White)
                )
            }
        }
        val panelDismissBounds = if (isXpan) {
            viewfinderAreaBounds ?: previewBounds
        } else {
            previewBounds
        }

        if (activePanel != ActivePanel.NONE && activePanel != ActivePanel.SETTINGS) {
            PanelDismissPreviewOverlay(
                // A tap on the picture closes the open panel; quick settings leave the picture undimmed.
                bounds = panelDismissBounds,
                parentBounds = cameraScreenBounds,
                dimBackground = false,
                onDismiss = { activePanel = ActivePanel.NONE }
            )
        }

        // Quick settings: a sheet from the bottom, opened by Q.
        // Back closes it instead of leaving the camera.
        BackHandler(enabled = activePanel == ActivePanel.SETTINGS) { activePanel = ActivePanel.NONE }
        // Its own method: the screen body has outgrown one dex method's registers.
        SeparateComposition {
            CameraTopSheet(
                visible = activePanel == ActivePanel.SETTINGS,
                captureMode = state.captureMode,
                flashMode = state.flashMode,
                onFlashToggle = { viewModel.toggleFlash() },
                timerSeconds = state.timerSeconds,
                onTimerToggle = { viewModel.toggleTimer() },
                smileThreshold = viewModel.smileThreshold,
                onSmileToggle = { viewModel.toggleSmile() },
                useLivePhoto = useLivePhoto,
                onLivePhotoToggle = { viewModel.setUseLivePhoto(!state.useLivePhoto) },
                aspectRatio = state.aspectRatio,
                topSheetAspectRatios = topSheetAspectRatios,
                aspectRatioChangeRestartsCamera = viewModel::aspectRatioChangeRestartsCamera,
                onAspectRatioChange = {
                    if (it != state.aspectRatio) {
                        runPreviewTransition(restartsCamera = viewModel.aspectRatioChangeRestartsCamera(it)) {
                            viewModel.setAspectRatio(it)
                        }
                    }
                },
                videoConfig = state.videoConfig,
                videoCapabilities = state.videoCapabilities,
                onVideoResolutionClick = { cycleVideoResolution(state)?.let(viewModel::setVideoResolution) },
                onVideoFpsClick = { cycleVideoFps(state)?.let(viewModel::setVideoFps) },
                onVideoTorchToggle = { videoTorchEnabled = !state.videoConfig.torchEnabled },
                onVideoStabilizationModeChange = viewModel::setVideoStabilizationMode,
                slowMotionAvailable = state.slowMotion.available && !state.videoRecordingState.isRecording,
                slowMotionEnabled = state.slowMotion.enabled,
                onSlowMotionToggle = { viewModel.setSlowMotionEnabled(!state.slowMotion.enabled) },
                showHistogram = showHistogram,
                onHistogramChange = { showHistogram = it },
                videoAspectRatio = state.videoConfig.aspectRatio,
                onVideoAspectRatioChange = { runPreviewTransition { viewModel.setVideoAspectRatio(it) } },
                videoLogProfile = state.videoConfig.logProfile,
                availableVideoLogProfiles = state.videoCapabilities.availableLogProfiles,
                onVideoLogProfileChange = { viewModel.setVideoLogProfile(it) },
                videoBitrate = state.videoConfig.bitrate,
                onVideoBitrateChange = { viewModel.setVideoBitrate(it) },
                videoCodec = videoCodec,
                onVideoCodecChange = { preferencesRepository.updateAsync { this.videoCodec = it } },
                videoAudioInputId = state.videoConfig.audioInputId,
                videoAudioInputOptions = videoAudioInputOptions,
                onVideoAudioInputChange = { videoAudioInputId = it },
                useRaw = useRaw && state.isRawSupported,
                isRawSupported = state.isRawSupported,
                rawDcpId = rawDcpId,
                rawDcpIdsByLens = rawDcpIdsByLens,
                rawDcpLensOptions = rawDcpLensOptions(state.availableCameras),
                availableDcps = viewModel.availableDcps,
                rawHncsFilmCurveMode = rawHncsFilmCurveMode,
                rawExposureCompensation = rawExposureCompensation,
                rawRenderingEngine = rawColorEngine,
                rawToneMappingParameters = rawToneMappingParameters,
                rawSpectralFilmSelection = rawSpectralFilmSelection ?: SpectralFilmSelection(rawSpectralFilmStock ?: "kodak_portra_400"),
                rawSpectralFilmPrint = rawSpectralFilmPrint ?: "kodak_portra_endura",
                ultraHdrEnabled = ultraHdrEnabled,
                onUltraHdrToggle = { preferencesRepository.updateAsync { this.ultraHdrGainMapEnabled = it } },
                isFrontCamera = state.getCurrentCameraInfo()?.lensType == LensType.FRONT,
                photoResolutionCapMp = state.photoResolutionCapMp,
                frontPhotoResolutionCapMp = state.frontPhotoResolutionCapMp,
                photoResolutionAdjustable = state.photoResolutionAdjustable,
                onPhotoResolutionCapChange = viewModel::setPhotoResolutionCapMp,
                onFrontPhotoResolutionCapChange = viewModel::setFrontPhotoResolutionCapMp,
                frontAccurateColour = state.frontAccurateColour,
                onFrontAccurateColourChange = viewModel::setFrontAccurateColour,
                saveCameraJpeg = saveCameraJpeg,
                onSaveCameraJpegChange = { saveCameraJpeg = it },
                photoHdrRatio = state.photoHdrRatio,
                onPhotoHdrRatioChange = viewModel::setPhotoHdrRatio,
                nightHoldMs = state.nightHoldMs,
                onNightHoldMsChange = viewModel::setNightHoldMs,
                bracketBlockedBySize = state.bracketBlockedBySize,
                isPortraitMode = state.isPortraitMode,
                isNightMode = state.isNightMode,
                portraitQuickBlur = portraitQuickBlur,
                onPortraitQuickBlurChange = viewModel::setPortraitQuickBlur,
                portraitBokehStyle = portraitBokehStyle,
                onPortraitBokehStyleChange = viewModel::setPortraitBokehStyle,
                onPortraitHelp = viewModel::showPortraitHelp,
                onProHelp = viewModel::showProHelp,
                onBasicsHelp = viewModel::showBasicsHelp,
                onOpenSettingsAt = onOpenSettingsAt,
                multiFrameCount = jpgMultiFrameCount,
                onMultiFrameCountChange = { viewModel.setJpgMultiFrameDenoiseFrameCountAndEnable(it) },
                hdrPlusFrameCount = hdrPlusFrameCount,
                hdrPlusMinFrames = if (state.hdrPlusBracketExposureEnabled) MultiFrameConfig.MIN_HDR_PLUS_BRACKET_FRAME_COUNT
                else MultiFrameConfig.MIN_HDR_PLUS_FRAME_COUNT,
                onHdrPlusFrameCountChange = { viewModel.setHdrPlusFrameCount(it) },
                hdrRatioLimit = mlAeMaxHdrRatio,
                onHdrRatioLimitChange = { viewModel.setMlAeMaxHdrRatio(it) },
                onRawDcpChange = { viewModel.setRawDcpId(it) },
                onRawDcpIdsByLensChange = { viewModel.setRawDcpIdsByLens(it) },
                onRawHncsFilmCurveModeChange = { viewModel.setRawHncsFilmCurveMode(it) },
                onImportRawDcp = { dcpImportLauncher.launch(arrayOf("*/*")) },
                onDeleteRawDcp = { dcp ->
                    viewModel.deleteRawDcp(dcp.id) { success ->
                        android.widget.Toast.makeText(
                            context,
                            if (success) R.string.raw_dcp_delete_success else R.string.raw_dcp_delete_failed,
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                },
                onRawColorEngineChange = { viewModel.setRawColorEngine(it) },
                onRawToneMappingParametersChange = { preferencesRepository.updateAsync { this.rawToneMappingParameters = it } },
                onRawSpectralFilmSelectionChange = { viewModel.setRawSpectralFilmSelection(it) },
                onRawSpectralFilmPrintChange = { viewModel.setRawSpectralFilmPrint(it) },
                rawFotufilmDocument = rawFotufilmDocument,
                onRawFotufilmDocumentChange = { viewModel.setRawFotufilmDocument(it) },
                meteringMode = state.meteringMode,
                onMeteringModeChange = { viewModel.setMeteringMode(it) },
                lensChoices = remember(state.availableCameras, state.getCurrentCameraInfo()?.lensType) {
                    quickLensChoices(state.availableCameras, state.getCurrentCameraInfo())
                },
                currentCameraId = state.getCurrentCameraInfo()?.cameraId,
                onLensSelect = { switchToLensWithPreviewTransition(it) },
                onFilterManageClick = {
                    activePanel = ActivePanel.NONE
                    onFilterManagementClick(null)
                },
                onFrameManageClick = {
                    activePanel = ActivePanel.NONE
                    onFrameManagementClick()
                },
                onPresetManageClick = {
                    activePanel = ActivePanel.NONE
                    onPresetManagementClick()
                },
                onToolboxClick = {
                    activePanel = ActivePanel.NONE
                    onToolboxClick()
                },
                onMoreSettingsClick = {
                    activePanel = ActivePanel.NONE
                    onSettingsClick()
                },
                useJpgMax = useJpgMax,
                onJpgMaxToggle = {
                    viewModel.setUseJpgMax(it)
                },
                useMultipleExposure = useMultipleExposure,
                onMultipleExposureToggle = { viewModel.setUseMultipleExposure(it) },
                multipleExposureCount = multipleExposureCount,
                onMultipleExposureCountChange = { preferencesRepository.updateAsync { this.multipleExposureCount = it } },
                onDismiss = { activePanel = ActivePanel.NONE },
                everydayRowOnTop = everydayRowShown && activePanel == ActivePanel.NONE,
                everydayRowOnTopModifier = Modifier.align(Alignment.TopCenter).padding(top = overlayTop),
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }

        if (viewModel.showPortraitIntro) {
            PortraitGuide(
                startStep = if (viewModel.portraitGuideAtBlur) PortraitGuideBlurStep else 0,
                quickBlur = portraitQuickBlur,
                onUseDepth = { viewModel.setPortraitQuickBlur(false) },
                onDismiss = viewModel::dismissPortraitIntro,
            )
        }

        if (viewModel.showProGuide) {
            ProGuide(onDismiss = viewModel::dismissProGuide)
        }

        if (viewModel.showBasicsGuide) {
            BasicsGuide(onDismiss = viewModel::dismissBasicsGuide)
        }

        // FILM: the look strip and its sheet, from the bottom like quick settings. Back closes it.
        BackHandler(enabled = activePanel == ActivePanel.FILTERS) { activePanel = ActivePanel.NONE }
        val allPresets by viewModel.allPresets.collectAsState()
        val defaultPresetName = stringResource(R.string.preset_new_preset_default)
        FilmPanel(
            visible = activePanel == ActivePanel.FILTERS,
            luts = viewModel.selectableLutList,
            currentLutId = currentLutId,
            thumbnail = viewModel.previewThumbnail,
            categoryOrder = categoryOrder,
            onLutSelected = { viewModel.setLut(it) },
            onEditClick = { activePanel = ActivePanel.EDIT },
            onLutManageClick = { lutId ->
                activePanel = ActivePanel.NONE
                onFilterManagementClick(lutId)
            },
            intensity = (previewRecipeParamsOverride ?: currentRecipeParams).lutIntensity,
            onIntensityChange = { intensity ->
                // The picture follows at once; the saved recipe catches up after a short pause.
                previewRecipeParamsOverride = (previewRecipeParamsOverride ?: currentRecipeParams).copy(lutIntensity = intensity)
                viewModel.updateLutIntensity(intensity)
            },
            frames = viewModel.availableFrameList,
            currentFrameId = viewModel.currentFrameId,
            onFrameSelected = viewModel::setFrame,
            onFrameManageClick = {
                activePanel = ActivePanel.NONE
                onFrameManagementClick()
            },
            presets = allPresets,
            activePresetId = activePresetId,
            activePresetModified = activePresetModified,
            onPresetSelected = { preset ->
                discardTransientLookEdits()
                if (presetRequiresPreviewTransition(preset)) {
                    runPreviewTransition { viewModel.applyPreset(preset) }
                } else {
                    slideAspectRatio { viewModel.applyPreset(preset) }
                }
            },
            onNewPresetClick = {
                viewModel.prepareCurrentSettingsPresetDraft(defaultPresetName)
                onPresetEditClick(null)
            },
            onResetPresetClick = {
                discardTransientLookEdits()
                val preset = allPresets.firstOrNull { it.id == activePresetId }
                if (presetRequiresPreviewTransition(preset)) {
                    runPreviewTransition { viewModel.resetActivePreset() }
                } else {
                    slideAspectRatio { viewModel.resetActivePreset() }
                }
            },
            onUpdatePresetClick = viewModel::saveCurrentSettingsToActivePreset,
            onPresetManageClick = {
                activePanel = ActivePanel.NONE
                onPresetManagementClick()
            },
            isVideoLog = isVideoMode && state.videoConfig.logProfile.isEnabled,
            logLutMode = state.videoConfig.logLutMode,
            logLutModeEnabled = !state.videoRecordingState.isRecording && !state.videoRecordingState.isProcessing,
            onLogLutModeChange = viewModel::setVideoLogLutMode,
            onDismiss = { activePanel = ActivePanel.NONE },
            modifier = Modifier.align(Alignment.BottomCenter)
        )

        if (activePanel == ActivePanel.EDIT) {
            LutEditBottomSheet(
                lutId = currentLutId,
                initialParams = previewRecipeParamsOverride ?: currentRecipeParams,
                onParamsPreviewChange = { previewRecipeParamsOverride = it },
                showEffects = true,
                onDismiss = {
                    previewRecipeParamsOverride = null
                    activePanel = ActivePanel.FILTERS
                }
            )
        }

        captureAnimationSnapshot?.let { snapshot ->
            CaptureAnimationOverlay(
                snapshot = snapshot,
                modifier = Modifier.fillMaxSize(),
                onFinished = {
                    if (captureAnimationSnapshot?.id == snapshot.id) {
                        captureAnimationSnapshot = null
                    }
                }
            )
        }

    }
}

/**
 * Discard, Undo and Done for a multiple exposure, in three equal slots on the picture's bottom edge, far apart so
 * Discard is hard to hit by mistake. With two or more shots Discard asks once ("Discard 2?" for 2 s); Done stays
 * dimmed until two shots, and a tap then says why.
 */
@Composable
private fun MultipleExposureActions(
    state: com.hinnka.mycamera.viewmodel.MultipleExposureSessionState,
    onDiscard: () -> Unit,
    onUndo: () -> Unit,
    onFinish: () -> Unit,
    onFinishTooEarly: () -> Unit,
    modifier: Modifier = Modifier
) {
    var discardArmed by remember { mutableStateOf(false) }
    LaunchedEffect(discardArmed, state.capturedCount) {
        if (discardArmed) {
            delay(2000)
            discardArmed = false
        }
    }
    val busy = state.isProcessing
    Row(modifier.fillMaxWidth().height(40.dp)) {
        MultipleExposureAction(
            icon = AppIcons.CloseLine,
            text = if (discardArmed) {
                stringResource(R.string.multiple_exposure_discard_confirm, state.capturedCount)
            } else {
                stringResource(R.string.multiple_exposure_discard)
            },
            dimmed = busy,
            onClick = {
                if (busy) return@MultipleExposureAction
                if (state.capturedCount >= 2 && !discardArmed) {
                    discardArmed = true
                } else {
                    discardArmed = false
                    onDiscard()
                }
            }
        )
        MultipleExposureAction(
            icon = AppIcons.UndoLine,
            text = stringResource(R.string.multiple_exposure_undo),
            dimmed = busy,
            onClick = { if (!busy) onUndo() }
        )
        MultipleExposureAction(
            icon = AppIcons.CheckLine,
            text = stringResource(R.string.multiple_exposure_done),
            dimmed = !state.canFinish,
            onClick = {
                when {
                    state.canFinish -> onFinish()
                    !busy -> onFinishTooEarly()
                }
            }
        )
    }
}

@Composable
private fun RowScope.MultipleExposureAction(icon: ImageVector, text: String, dimmed: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Row(
        modifier = Modifier
            .weight(1f)
            .fillMaxHeight()
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .graphicsLayer {
                val scale = if (pressed) 0.92f else 1f
                scaleX = scale
                scaleY = scale
                alpha = if (dimmed) 0.4f else 1f
            },
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ShadowedLineIcon(icon, 18.dp)
        Text(
            text,
            style = TextStyle(shadow = ViewfinderTextShadow, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = Color.White),
            maxLines = 1
        )
    }
}

@Composable
private fun Controls(
    state: CameraState,
    viewModel: CameraViewModel,
    galleryViewModel: GalleryViewModel,
    latestPhoto: com.hinnka.mycamera.gallery.MediaData?,
    useMultipleExposure: Boolean,
    multipleExposureState: com.hinnka.mycamera.viewmodel.MultipleExposureSessionState,
    // Multiple exposure shots so far, counted from the shutter press.
    exposureCount: Int,
    onGalleryThumbnailBoundsChanged: (Rect) -> Unit,
    onCaptureButtonBoundsChanged: (Rect) -> Unit,
    onSwitchCameraClick: () -> Unit,
    onCaptureModeSelected: (CameraShootingMode) -> Unit,
    noteLine: NoteLineState,
    onSnapshot: () -> Unit,
    // The camera is not showing live frames yet or again: the shutter shows its busy look, as when it cannot shoot.
    previewPending: Boolean,
    onCaptureTap: () -> Unit,
    onGalleryClick: () -> Unit,
    // XPAN keeps its filter button on the side bar and has no Looks button or collar.
    isXpan: Boolean,
    onLooksClick: () -> Unit,
    onQuickSettingsClick: () -> Unit,
    onSettingsClick: () -> Unit,
    modeLine: ModeLineState,
    zoomCollar: (@Composable (fold: () -> Float) -> Unit)?,
    zoomControl: ZoomControl,
    sideControlInset: Dp?,
    modifier: Modifier = Modifier.fillMaxSize()
) {
    val captureButtonStyle by preferenceValue { it.captureButtonStyle }
    val captureButtonColor by preferenceValue { it.captureButtonColor }
    val captureButtonImagePath by preferenceValue { it.captureButtonImagePath }
    val captureProcessingState by viewModel.captureProcessingState.collectAsState()
    val capturedThumbnail by viewModel.capturedThumbnail.collectAsState()
    // Same rule as the lilac refusal in Camera2Controller.reservePhotoCapture.
    val forCaller = LocalCaptureForCaller.current
    val captureBusy = state.captureBusy || forCaller?.busy == true

    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = CameraControlsLayoutDefaults.bottomPadding(zoomControl)),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            val shootingMode = when {
                state.captureMode == CaptureMode.VIDEO -> CameraShootingMode.VIDEO
                state.useRaw && state.isRawSupported -> CameraShootingMode.PROFESSIONAL
                state.isNightMode -> CameraShootingMode.NIGHT
                state.isPortraitMode -> CameraShootingMode.PORTRAIT
                else -> CameraShootingMode.PHOTO
            }
            val line = modeLine
            val zoomRise by animateDpAsState(
                if (isXpan) 0.dp else CameraControlsLayoutDefaults.zoomRise(zoomControl), XpanPartsMove, label = "zoomRise"
            )
            Spacer(Modifier.height(zoomRise))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(CameraControlsLayoutDefaults.ModeZoneHeight),
                contentAlignment = Alignment.Center
            ) {
                // First, so the side controls drawn above it keep their own touches.
                ModeLine(
                    state = line,
                    selected = shootingMode,
                    proAvailable = state.isRawSupported,
                    // Free while a mode loads: a further choice waits for that load (see selectShootingMode).
                    enabled = forCaller == null && !state.videoRecordingState.isRecording &&
                        !state.videoRecordingState.isProcessing,
                    marks = forCaller == null,
                    recording = state.videoRecordingState.isRecording,
                    videoProcessing = state.videoRecordingState.isProcessing,
                    onSelect = onCaptureModeSelected,
                    say = noteLine::say,
                    modifier = Modifier.matchParentSize(),
                    collar = zoomCollar?.let { collar -> @Composable { collar { line.fold } } },
                    collarRing = zoomControl == ZoomControl.COLLAR,
                    bottomPadding = CameraControlsLayoutDefaults.bottomPadding(zoomControl)
                ) { shutterModifier ->
                    // The face follows the mode under the shutter while the dial turns.
                    CaptureButton(
                        captureMode = if (line.shownMode == CameraShootingMode.VIDEO) CaptureMode.VIDEO else CaptureMode.PHOTO,
                        isProfessionalMode = line.shownMode == CameraShootingMode.PROFESSIONAL,
                        isPortraitMode = line.shownMode == CameraShootingMode.PORTRAIT,
                        isNightMode = line.shownMode == CameraShootingMode.NIGHT,
                        isCapturing = state.isCapturing,
                        isCaptureBusy = captureBusy,
                        // Waiting for smiles: a press stops it, as during the self-timer.
                        isCountdownActive = state.countdownValue > 0 || viewModel.smileWaiting,
                        photoCaptureProgress = state.photoCaptureProgress,
                        isBurstCapturing = state.burstCapturing,
                        isVideoRecording = state.videoRecordingState.isRecording,
                        isVideoProcessing = state.videoRecordingState.isProcessing,
                        isPaused = state.videoRecordingState.isPaused,
                        allowLongPress = state.captureMode == CaptureMode.PHOTO &&
                            !useMultipleExposure && forCaller == null,
                        multipleExposureEnabled = useMultipleExposure && state.captureMode == CaptureMode.PHOTO,
                        // Moves at each press; empty again once the picture is saved or discarded.
                        multipleExposureProgress = exposureCount.toFloat() /
                            multipleExposureState.targetCount.coerceAtLeast(1).toFloat(),
                        customStyle = captureButtonStyle,
                        customColor = captureButtonColor,
                        customImagePath = captureButtonImagePath,
                        previewPending = previewPending,
                        // The XPAN picture runs behind the shutter.
                        seeThrough = isXpan,
                        onTap = onCaptureTap,
                        onLongPressStart = { viewModel.startContinuousCapture() },
                        onLongPressEnd = { viewModel.stopContinuousCapture() },
                        modifier = Modifier
                            .onGloballyPositioned { coordinates ->
                                onCaptureButtonBoundsChanged(coordinates.boundsInRoot())
                            }
                            .then(shutterModifier),
                    )
                }

                val thumbnailPhotoInset = CameraControlsLayoutDefaults.LineWidth + CameraControlsLayoutDefaults.LineGap
                val thumbnailPhotoInsetPx = with(LocalDensity.current) { thumbnailPhotoInset.toPx() }
                val recording = state.videoRecordingState.isRecording
                // For another app, Close takes the thumbnail's place.
                if (forCaller != null && !recording) FramedFooterButton(
                    onClick = forCaller.close,
                    icon = AppIcons.CloseLine,
                    contentDescription = stringResource(R.string.close),
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .padding(start = sideControlInset ?: CameraControlsLayoutDefaults.SideMargin)
                )
                // While recording, Pause takes the thumbnail's place and Snapshot the switch's.
                else if (forCaller == null && !recording) Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .padding(start = sideControlInset ?: CameraControlsLayoutDefaults.SideMargin)
                        .onGloballyPositioned { coordinates ->
                            // The capture fly-in lands on the photo, inside the frame.
                            onGalleryThumbnailBoundsChanged(coordinates.boundsInRoot().deflate(thumbnailPhotoInsetPx))
                        }
                        // After the bounds above, so making room for the mode list does not move the fly-in target.
                        .graphicsLayer { makeRoom(line.side, -1f) }
                        .autoRotate()
                ) {
                    GalleryThumbnail(
                        latestPhoto = latestPhoto,
                        viewModel = galleryViewModel,
                        capturedThumbnail = capturedThumbnail,
                        onCapturedThumbnailLoaded = viewModel::acknowledgeCapturedThumbnail,
                        photoInset = thumbnailPhotoInset,
                        onClick = onGalleryClick
                    )
                    val queueStatus by RenderQueue.status.collectAsState()
                    val queuePending by RenderQueue.pendingPhotoIds.collectAsState()
                    val unfinishedPhotos by GalleryManager.processingPhotos.collectAsState()
                    val appContext = LocalContext.current.applicationContext
                    val queuePaused = remember(queueStatus, queuePending) { RenderQueue.isPaused(appContext) }
                    // Photos in the camera (Photo mode stacking, a Pro shot until its DNG) and in the RAW queue, each
                    // once; the capture count also covers a shot whose frames are still arriving, before it registers.
                    val unfinishedCount = maxOf(unfinishedPhotos.size, captureProcessingState.pendingCount)
                    val rawRendering = queueStatus.running && queueStatus.currentPhotoId != null && !queueStatus.waitingForMemory
                    val thumbnailProcessing = when {
                        captureProcessingState.pendingCount > 0 || rawRendering -> ThumbnailProcessing.RUNNING
                        unfinishedCount == 0 -> null
                        queuePaused -> ThumbnailProcessing.PAUSED
                        else -> ThumbnailProcessing.WAITING
                    }
                    key(capturedThumbnail?.captureId) {
                        GalleryProcessingOverlay(
                            processing = thumbnailProcessing,
                            unfinishedCount = unfinishedCount,
                            struggling = queueStatus.memoryKills >= RenderQueue.MEMORY_HINT_KILLS,
                            completedCount = captureProcessingState.completedCount,
                            modifier = Modifier.matchParentSize()
                        )
                    }
                }

                if (recording && state.slowMotion.active) {
                    // A slow-motion recording has no pause and no snapshot: the burst trigger takes the right-hand place.
                    val sm = state.slowMotion
                    FramedFooterButton(
                        onClick = { viewModel.triggerSlowMotion() },
                        icon = AppIcons.BoltLine,
                        contentDescription = stringResource(R.string.slow_motion_trigger),
                        enabled = sm.canTrigger,
                        tint = ModeAmber,
                        badge = if (sm.maxBursts > 1) "${sm.bursts}/${sm.maxBursts}" else null,
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = sideControlInset ?: CameraControlsLayoutDefaults.SideMargin)
                    )
                } else if (recording) {
                    FramedFooterButton(
                        onClick = {
                            if (state.videoRecordingState.isPaused) {
                                viewModel.resumeVideoRecording()
                            } else {
                                viewModel.pauseVideoRecording()
                            }
                        },
                        icon = if (state.videoRecordingState.isPaused) AppIcons.PlayLine else AppIcons.PauseLine,
                        contentDescription = stringResource(
                            if (state.videoRecordingState.isPaused) R.string.render_queue_resume else R.string.render_queue_pause
                        ),
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .padding(start = sideControlInset ?: CameraControlsLayoutDefaults.SideMargin)
                    )
                    // No snapshots into the gallery while another app waits for its video.
                    if (forCaller == null) FramedFooterButton(
                        onClick = {
                            viewModel.captureVideoFrame()
                            onSnapshot()
                        },
                        icon = AppIcons.CameraLine,
                        contentDescription = stringResource(R.string.take_photo),
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = sideControlInset ?: CameraControlsLayoutDefaults.SideMargin)
                    )
                } else {
                    val switchSpin = remember { Animatable(0f) }
                    val spinScope = rememberCoroutineScope()
                    val switchContext = LocalContext.current
                    val vibration = remember(switchContext) { VibrationHelper(switchContext) }
                    val switchShape = RoundedCornerShape(ThumbnailCorner)
                    PhysicalButton(
                        onClick = {
                            // Taps during the spin are ignored, so one spin is one switch.
                            if (!state.videoRecordingState.isProcessing && !switchSpin.isRunning) {
                                onSwitchCameraClick()
                                spinScope.launch {
                                    switchSpin.animateTo(switchSpin.value + 180f, tween(560, easing = BackEasing))
                                    vibration.vibrate(VibrationHelper.LIGHT_TICK_MS)
                                }
                            }
                        },
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = sideControlInset ?: CameraControlsLayoutDefaults.SideMargin)
                            .graphicsLayer { makeRoom(line.side, 1f) }
                            .size(CameraControlsLayoutDefaults.SideButtonSize)
                            .autoRotate()
                            .border(CameraControlsLayoutDefaults.LineWidth, CameraControlsLayoutDefaults.LineColor.onFooter(), switchShape),
                        shape = switchShape,
                        backgroundColor = Color.Transparent
                    ) {
                        Icon(
                            imageVector = AppIcons.TurningArrows,
                            contentDescription = stringResource(R.string.switch_camera),
                            tint = CameraControlsLayoutDefaults.LineColor.onFooter().copy(
                                alpha = if (state.videoRecordingState.isProcessing) 0.35f else 1f
                            ),
                            modifier = Modifier
                                .size(26.dp)
                                .graphicsLayer { rotationZ = switchSpin.value }
                        )
                    }
                }

                // Quick settings mirror Looks on the left column; not while recording, as the settings can't change then.
                // For another app, flash is the one setting, in Quick settings' place.
                if (forCaller != null && !forCaller.video) {
                    val flashOn = state.flashMode == 1
                    PhysicalButton(
                        // Automatic, then on, then off.
                        onClick = {
                            when {
                                forCaller.autoFlash -> {
                                    forCaller.autoFlash = false
                                    viewModel.setQuickFlash(true)
                                }
                                flashOn -> viewModel.setQuickFlash(false)
                                else -> forCaller.autoFlash = true
                            }
                        },
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .padding(start = sideControlInset ?: CameraControlsLayoutDefaults.SideMargin)
                            .offset(y = -CameraControlsLayoutDefaults.looksRise(zoomControl))
                            .size(CameraControlsLayoutDefaults.SideButtonSize)
                            .autoRotate(),
                        shape = RoundedCornerShape(ThumbnailCorner),
                        backgroundColor = Color.Transparent
                    ) {
                        Icon(
                            imageVector = if (flashOn) AppIcons.BoltLine else AppIcons.BoltOffLine,
                            contentDescription = stringResource(R.string.flash) + " " + stringResource(
                                when {
                                    forCaller.autoFlash -> R.string.capture_flash_auto
                                    flashOn -> R.string.quick_on
                                    else -> R.string.quick_off
                                }
                            ),
                            tint = if (flashOn) ModeAmber else CameraControlsLayoutDefaults.LineColor.onFooter(),
                            modifier = Modifier.size(24.dp)
                        )
                        // Automatic: the bolt shows what the next shot will do, the A that the light decides.
                        if (forCaller.autoFlash) Text(
                            "A",
                            color = if (flashOn) ModeAmber else CameraControlsLayoutDefaults.LineColor.onFooter(),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = 6.dp)
                        )
                    }
                }
                if (forCaller == null && !state.videoRecordingState.isRecording && !state.videoRecordingState.isProcessing) {
                    val qContext = LocalContext.current
                    val qVibration = remember(qContext) { VibrationHelper(qContext) }
                    PhysicalButton(
                        onClick = onQuickSettingsClick,
                        onLongClick = {
                            qVibration.vibrate(VibrationHelper.LIGHT_TICK_MS)
                            onSettingsClick()
                        },
                        onLongClickLabel = stringResource(R.string.quick_settings_long_press),
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .padding(start = sideControlInset ?: CameraControlsLayoutDefaults.SideMargin)
                            .offset(y = -CameraControlsLayoutDefaults.looksRise(zoomControl))
                            .size(CameraControlsLayoutDefaults.SideButtonSize)
                            .graphicsLayer {
                                translationY = -10.dp.toPx() * line.side
                                alpha = 1f - line.side
                            }
                            .autoRotate(),
                        shape = RoundedCornerShape(ThumbnailCorner),
                        backgroundColor = Color.Transparent
                    ) {
                        Icon(
                            imageVector = AppIcons.Sliders,
                            contentDescription = stringResource(R.string.quick_settings),
                            tint = CameraControlsLayoutDefaults.LineColor.onFooter(),
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }

                // Looks can't change during a recording. In Night the button is Night's Fast / Accurate switch;
                // its icon springs over as the dial reaches Night (looks stay on the sideways swipe).
                val nightSwitch = line.shownMode == CameraShootingMode.NIGHT
                if (!isXpan && !recording && forCaller == null) {
                    PhysicalButton(
                        onClick = {
                            if (nightSwitch) {
                                val fast = !state.nightFast
                                viewModel.setNightFast(fast)
                                val front = state.getCurrentCameraInfo()?.lensType == LensType.FRONT
                                noteLine.say(
                                    when {
                                        fast && front -> R.string.night_note_fast_front
                                        fast -> R.string.night_note_fast
                                        front -> R.string.night_note_accurate_front
                                        else -> R.string.night_note_accurate
                                    }
                                )
                            } else {
                                onLooksClick()
                            }
                        },
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = CameraControlsLayoutDefaults.SideMargin)
                            // Level with the zoom collar's knob.
                            .offset(y = -CameraControlsLayoutDefaults.looksRise(zoomControl))
                            .size(CameraControlsLayoutDefaults.SideButtonSize)
                            .graphicsLayer {
                                translationY = -10.dp.toPx() * line.side
                                alpha = 1f - line.side
                            }
                            .autoRotate(),
                        shape = RoundedCornerShape(ThumbnailCorner),
                        backgroundColor = Color.Transparent
                    ) {
                        val face = when {
                            !nightSwitch -> LooksButtonFace.LOOKS
                            state.nightFast -> LooksButtonFace.FAST
                            else -> LooksButtonFace.ACCURATE
                        }
                        AnimatedContent(
                            targetState = face,
                            transitionSpec = {
                                (fadeIn(tween(160)) + scaleIn(LooksSwapSpring, initialScale = 0.6f)) togetherWith
                                    (fadeOut(tween(160)) + scaleOut(tween(160), targetScale = 0.6f))
                            },
                            label = "looks button face"
                        ) { shown ->
                            Icon(
                                imageVector = when (shown) {
                                    LooksButtonFace.LOOKS -> AppIcons.Film
                                    LooksButtonFace.ACCURATE -> AppIcons.MoonStars
                                    LooksButtonFace.FAST -> AppIcons.RunLine
                                },
                                contentDescription = stringResource(
                                    if (shown == LooksButtonFace.LOOKS) R.string.filters_panel else R.string.night_switch
                                ),
                                tint = if (shown == LooksButtonFace.FAST) ModeAmber else CameraControlsLayoutDefaults.LineColor.onFooter(),
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

// The zoom collar's knob centre above the shutter centre: halfway through the 48 to 74 dp band.

private enum class LooksButtonFace { LOOKS, ACCURATE, FAST }

// A little overshoot, like the prototype's cubic-bezier(.3, 1.35, .5, 1) over 0.26 s.
private val LooksSwapSpring = spring<Float>(dampingRatio = 0.55f, stiffness = Spring.StiffnessMediumLow)

/** While the mode list opens, a side control slides 44 dp outward, shrinks a little and fades. */
private fun GraphicsLayerScope.makeRoom(side: Float, direction: Float) {
    translationX = direction * 44.dp.toPx() * side
    scaleX = 1f - 0.12f * side
    scaleY = scaleX
    alpha = 1f - side
}

/** Fills [rect] with [image], cropped around its centre to the rectangle's shape. */
private fun DrawScope.drawCenterCropped(image: ImageBitmap, rect: Rect, alpha: Float = 1f) {
    if (rect.width <= 0f || rect.height <= 0f) return
    val scale = maxOf(rect.width / image.width, rect.height / image.height)
    val srcWidth = (rect.width / scale).roundToInt().coerceIn(1, image.width)
    val srcHeight = (rect.height / scale).roundToInt().coerceIn(1, image.height)
    drawImage(
        image = image,
        srcOffset = IntOffset((image.width - srcWidth) / 2, (image.height - srcHeight) / 2),
        srcSize = IntSize(srcWidth, srcHeight),
        dstOffset = IntOffset(rect.left.roundToInt(), rect.top.roundToInt()),
        dstSize = IntSize(rect.width.roundToInt(), rect.height.roundToInt()),
        alpha = alpha
    )
}

/** A footer button in the switch's 48 dp frame: a 2 dp outline, then a line icon. */
@Composable
internal fun FramedFooterButton(
    onClick: () -> Unit,
    icon: ImageVector,
    contentDescription: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color = CameraControlsLayoutDefaults.LineColor.onFooter(),
    badge: String? = null
) {
    val shape = RoundedCornerShape(ThumbnailCorner)
    PhysicalButton(
        onClick = { if (enabled) onClick() },
        modifier = modifier
            .size(CameraControlsLayoutDefaults.SideButtonSize)
            .autoRotate()
            .border(CameraControlsLayoutDefaults.LineWidth, CameraControlsLayoutDefaults.LineColor.onFooter(), shape),
        shape = shape,
        backgroundColor = Color.Transparent
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = contentDescription, tint = tint.copy(alpha = if (enabled) 1f else 0.35f), modifier = Modifier.size(24.dp))
            // A counter in the corner, for buttons that can be used several times in a recording.
            if (badge != null) Text(
                badge, color = tint, fontSize = 11.sp, fontWeight = FontWeight.Medium,
                modifier = Modifier.align(Alignment.BottomEnd).offset(x = 14.dp, y = 14.dp)
            )
        }
    }
}

// Back easing (c = 1.9): swings about 12 % past the target and settles.
internal val BackEasing = Easing { t -> val u = t - 1f; 1f + 2.9f * u * u * u + 1.9f * u * u }

/** Shared breathing for the waiting shutter ring and thumbnail edge; both start when waiting starts, so they stay in step. */
@Composable
private fun rememberRawBusyPulse(): Float =
    rememberInfiniteTransition(label = "rawBusyPulse").animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 1200), RepeatMode.Reverse),
        label = "rawBusyPulse"
    ).value

/**
 * What the camera thumbnail's edge says about unfinished photos, the same in every mode: something is
 * processing now (Photo mode at once, Pro after its hold), photos wait their turn, or the RAW queue is paused.
 */
private enum class ThumbnailProcessing { RUNNING, WAITING, PAUSED }

/** Keeps render progress independent of the shutter and the optional photo fly-in animation. */
@Composable
private fun GalleryProcessingOverlay(
    processing: ThumbnailProcessing?,
    unfinishedCount: Int,
    struggling: Boolean,
    completedCount: Long,
    modifier: Modifier = Modifier
) {
    val completionAlpha = remember { Animatable(0f) }
    var lastAcknowledgedCompletion by remember { mutableLongStateOf(completedCount) }
    var hadUnfinished by remember { mutableStateOf(unfinishedCount > 0) }
    val thumbnailShape = RoundedCornerShape(ThumbnailCorner)

    LaunchedEffect(unfinishedCount, completedCount) {
        if (unfinishedCount > 0) {
            hadUnfinished = true
            completionAlpha.snapTo(0f)
        } else if (hadUnfinished || completedCount != lastAcknowledgedCompletion) {
            // The last unfinished photo, Photo mode or RAW, is done.
            hadUnfinished = false
            lastAcknowledgedCompletion = completedCount
            // A neutral highlight acknowledges completion without implying success on failure.
            completionAlpha.snapTo(0f)
            completionAlpha.animateTo(0.75f, tween(durationMillis = 120))
            completionAlpha.animateTo(0f, tween(durationMillis = 700))
        }
    }

    // Amber once Android keeps stopping a RAW render; the gallery's chip and queue screen say what to do.
    val tint = if (struggling) Color(0xFFFFB300) else Color.White
    val description = processing?.let {
        stringResource(
            when (it) {
                ThumbnailProcessing.RUNNING -> R.string.thumbnail_processing_running
                ThumbnailProcessing.WAITING -> R.string.thumbnail_processing_waiting
                ThumbnailProcessing.PAUSED -> R.string.thumbnail_processing_paused
            },
            unfinishedCount.coerceAtLeast(1),
        )
    }
    Box(
        modifier = modifier.then(
            if (description != null) Modifier.semantics { contentDescription = description } else Modifier
        ),
        contentAlignment = Alignment.Center
    ) {
        // Idle frame line; the processing states below draw their edge in its place.
        if (processing == null) {
            Box(Modifier.matchParentSize().border(CameraControlsLayoutDefaults.LineWidth, CameraControlsLayoutDefaults.LineColor.onFooter(), thumbnailShape))
        }
        if (processing == ThumbnailProcessing.PAUSED) {
            // The one state that needs the user (Resume), so the only one that covers the photo.
            Box(Modifier.matchParentSize().clip(thumbnailShape).background(Color.Black.copy(alpha = 0.35f)))
            Canvas(Modifier.size(16.dp)) {
                val bar = size.width * 0.3f
                val corner = CornerRadius(bar / 2)
                drawRoundRect(Color.White, topLeft = Offset(size.width * 0.12f, 0f), size = androidx.compose.ui.geometry.Size(bar, size.height), cornerRadius = corner)
                drawRoundRect(Color.White, topLeft = Offset(size.width * 0.88f - bar, 0f), size = androidx.compose.ui.geometry.Size(bar, size.height), cornerRadius = corner)
            }
        }
        if (processing != null) {
            ThumbnailEdgeRing(
                style = if (processing == ThumbnailProcessing.RUNNING) EdgeRingStyle.RUNNING else EdgeRingStyle.DOTTED,
                color = tint,
                modifier = Modifier.matchParentSize()
            )
        }
        // One count for all unfinished photos, Photo mode and RAW together; a single one shows by the edge alone.
        if (unfinishedCount >= 2) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = 6.dp, y = (-6).dp)
                    // At least as wide as tall: a round badge for one digit, a pill beyond.
                    .defaultMinSize(minWidth = 16.dp, minHeight = 16.dp)
                    .background(Color.White, CircleShape)
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = unfinishedCount.toString(),
                    color = Color(0xFF2C2C2A),
                    fontSize = 10.sp,
                    lineHeight = 10.sp,
                    style = TextStyle(platformStyle = androidx.compose.ui.text.PlatformTextStyle(includeFontPadding = false)),
                )
            }
        }
        // Done: the same edge line flashes once and fades, so finishing reads as the end of the running arc.
        if (completionAlpha.value > 0f) {
            ThumbnailEdgeRing(
                style = EdgeRingStyle.SOLID,
                color = Color.White,
                alpha = { completionAlpha.value },
                modifier = Modifier.matchParentSize()
            )
        }
    }
}


/**
 * 拍照按钮
 */
@Composable
fun CaptureButton(
    captureMode: CaptureMode,
    isProfessionalMode: Boolean,
    isPortraitMode: Boolean = false,
    isNightMode: Boolean = false,
    isCapturing: Boolean,
    isCaptureBusy: Boolean = false,
    isCountdownActive: Boolean = false,
    photoCaptureProgress: PhotoCaptureProgress?,
    isBurstCapturing: Boolean,
    isVideoRecording: Boolean,
    isVideoProcessing: Boolean,
    isPaused: Boolean,
    allowLongPress: Boolean,
    multipleExposureEnabled: Boolean,
    multipleExposureProgress: Float,
    customStyle: CaptureButtonStyle,
    customColor: Int,
    customImagePath: String?,
    previewPending: Boolean = false,
    // Over a picture that runs behind the shutter: no dark disc, and a see-through face inside the full ring.
    seeThrough: Boolean = false,
    onTap: () -> Unit,
    onLongPressStart: () -> Unit,
    onLongPressEnd: () -> Unit,
    modifier: Modifier = Modifier
) {
    val progressColor = AccentColor
    val showMultipleExposureProgress = captureMode == CaptureMode.PHOTO && multipleExposureEnabled
    val showCaptureProgress = captureMode == CaptureMode.PHOTO && isCapturing
    val showVideoProcessingProgress = captureMode == CaptureMode.VIDEO && isVideoProcessing
    // While a shot would be refused (Pro: RAW still saving; Photo: buffers full): grey centre and a breathing
    // white ring (capture uses a spinning accent ring); a small pop and a light tick when it is usable again.
    // Every ring takes the place of the outline, at its width, one at a time.
    val showBusy = (captureMode == CaptureMode.PHOTO && isCaptureBusy && !isCapturing) || previewPending
    // During the self-timer a press cancels it, so the centre shows a cross instead of a second shot.
    val showCancelTimer = captureMode == CaptureMode.PHOTO && isCountdownActive && !isCapturing
    val showActivityProgress = showCaptureProgress || showVideoProcessingProgress
    val infiniteTransition = rememberInfiniteTransition(label = "infinite transition")
    var isPressed by remember { mutableStateOf(false) }
    val customImage = remember(customImagePath) {
        customImagePath
            ?.let(::File)
            ?.takeIf(File::isFile)
    }

    val scale by animateFloatAsState(
        targetValue = if (isPressed || isCapturing || isVideoRecording || isVideoProcessing) 0.95f else 1f,
        animationSpec = spring(dampingRatio = 0.5f),
        label = "captureScale"
    )
    // Opaque neutral grey on top of the centre: a dark tint over the yellow would read as muddy olive.
    // Not while the camera reopens after a mode switch: the face keeps the new mode's colour and the ring breathes.
    val busyTint by animateFloatAsState(
        targetValue = if ((showBusy && !previewPending) || showCancelTimer) 1f else 0f,
        animationSpec = tween(250),
        label = "captureBusyTint"
    )
    val context = LocalContext.current
    val vibration = remember(context) { VibrationHelper(context) }
    val readyPop = remember { Animatable(1f) }
    var wasBusy by remember { mutableStateOf(false) }
    // Tick only for someone who pressed while the shutter was busy: after every mode switch it would
    // mostly point out how long the switch took. The pop still shows readiness.
    var pressedWhileBusy by remember { mutableStateOf(false) }
    val currentShowBusy by rememberUpdatedState(showBusy)
    LaunchedEffect(showBusy) {
        if (wasBusy && !showBusy) {
            if (pressedWhileBusy) {
                // A short pulse: the XZ1 Compact's vibrator has no strength control, plays VirtualKey as a
                // 50 ms buzz and gives no feelable tick for TICK effects.
                vibration.vibrate(VibrationHelper.LIGHT_TICK_MS)
            }
            pressedWhileBusy = false
            readyPop.animateTo(1.04f, tween(110))
            readyPop.animateTo(1f, spring(dampingRatio = 0.6f))
        }
        wasBusy = showBusy
    }

    val pulseAlpha by infiniteTransition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200),
            repeatMode = RepeatMode.Reverse
        ),
        label = "videoPulse"
    )

    val rotation by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(1500)),
        label = "captureProgressRotation"
    )

    val animatedMultipleExposureProgress by animateFloatAsState(
        targetValue = multipleExposureProgress.coerceIn(0f, 1f),
        animationSpec = tween(400, easing = FastOutSlowInEasing),
        label = "multipleExposureProgress"
    )

    val captureProgress = rememberPhotoCaptureProgress(
        photoCaptureProgress.takeIf { isCapturing && captureMode == CaptureMode.PHOTO }
    )

    val currentDisabled by rememberUpdatedState(
        isCapturing ||
            isVideoProcessing ||
            (captureMode == CaptureMode.VIDEO && isVideoRecording)
    )

    PhysicalButton(
        modifier = modifier
            .size(CameraControlsLayoutDefaults.CaptureButtonSize)
            .scale(scale * readyPop.value)
            .pointerInput(allowLongPress) {
                var isLongPressStarted = false
                detectTapGestures(
                    onTap = {
                        if (!isCapturing && !isVideoProcessing) {
                            onTap()
                        }
                    },
                    onLongPress = if (allowLongPress) {
                        {
                            if (!currentDisabled) {
                                isLongPressStarted = true
                                onLongPressStart()
                            }
                        }
                    } else null,
                    onPress = {
                        isPressed = true
                        isLongPressStarted = false
                        if (currentShowBusy) pressedWhileBusy = true
                        try {
                            // A swipe on the mode dial took the press: no ready tick for it later.
                            if (!tryAwaitRelease()) pressedWhileBusy = false
                        } finally {
                            isPressed = false
                            if (isLongPressStarted) {
                                onLongPressEnd()
                            }
                        }
                    }
                )
            },
        shape = CircleShape,
        backgroundColor = if (seeThrough) Color.Transparent else PhysicalButtonDefaults.BackgroundColor,
        contentAlignment = Alignment.Center
    ) {
        val ringColor = when {
            captureMode == CaptureMode.VIDEO && isVideoProcessing ->
                Color.White.copy(alpha = 0.5f)
            captureMode == CaptureMode.VIDEO && isVideoRecording -> {
                if (isPaused) Color.White.copy(alpha = 0.8f)
                else Color.Red.copy(alpha = pulseAlpha)
            }
            else -> CameraControlsLayoutDefaults.LineColor.onFooter()
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .border(
                    width = CameraControlsLayoutDefaults.LineWidth,
                    color = ringColor,
                    shape = CircleShape
                )
        )

        // Center shutter surface
        val centerPadding by animateDpAsState(
            targetValue = when {
                captureMode == CaptureMode.VIDEO && isVideoRecording -> 21.dp
                else -> CameraControlsLayoutDefaults.LineWidth + CameraControlsLayoutDefaults.LineGap
            },
            animationSpec = spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessLow),
            label = "centerPadding"
        )
        val centerCorner by animateDpAsState(
            targetValue = if (captureMode == CaptureMode.VIDEO && isVideoRecording) 8.dp else 36.dp,
            label = "centerCorner"
        )
        val defaultCenterBackground = when {
            captureMode == CaptureMode.VIDEO -> {
                Modifier.background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color(0xFFFF6668),
                            Color(0xFFE4383C)
                        )
                    )
                )
            }
            isProfessionalMode -> Modifier.background(AccentColor)
            else -> {
                Modifier.background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color.White,
                            Color(0xFFD7D7D7)
                        )
                    )
                )
            }
        }
        val useCustomAppearance = captureMode != CaptureMode.VIDEO
        val centerBackgroundModifier = when {
            useCustomAppearance && customStyle == CaptureButtonStyle.COLOR ->
                Modifier.background(Color(customColor))
            else -> defaultCenterBackground
        }

        Box(
            modifier = Modifier
                .padding(centerPadding)
                .fillMaxSize()
                .graphicsLayer { if (seeThrough) alpha = SeeThroughFaceAlpha }
                .clip(RoundedCornerShape(centerCorner))
                .then(centerBackgroundModifier)
        ) {
            if (
                useCustomAppearance &&
                customStyle == CaptureButtonStyle.IMAGE &&
                customImage != null
            ) {
                AsyncImage(
                    model = customImage,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .autoRotate(matchParentSize = true)
                )
            }
            if (busyTint > 0f) {
                Box(Modifier.fillMaxSize().background(Color(0xFF3C3C3C).copy(alpha = busyTint)))
            }
        }
        if ((isPortraitMode || isNightMode) && !showCancelTimer) {
            // The mode dial's Portrait or Night mark, in the ring's grey, tells the mode apart from Photo.
            Icon(
                if (isNightMode) AppIcons.MoonStars else AppIcons.User,
                contentDescription = null,
                tint = CameraControlsLayoutDefaults.LineColor.onFooter(),
                modifier = Modifier.align(Alignment.Center).size(36.dp)
            )
        }
        if (showCancelTimer) {
            Icon(
                AppIcons.CloseLine,
                contentDescription = stringResource(R.string.capture_cancel_timer),
                tint = Color.White,
                modifier = Modifier.align(Alignment.Center).size(28.dp)
            )
        }
        // A multiple exposure keeps its count ring through every shot; capture and busy rings would blank it.
        if (showBusy && !showActivityProgress && !showMultipleExposureProgress) {
            CaptureProgressRing(
                color = Color.White.copy(alpha = rememberRawBusyPulse()).onFooter(),
                startAngle = -90f,
                sweepAngle = 360f,
                modifier = Modifier.progressSemantics()
            )
        }
        if (showMultipleExposureProgress) {
            CaptureProgressRing(
                color = progressColor,
                startAngle = -90f,
                sweepAngle = 360f * animatedMultipleExposureProgress
            )
        }
        if (showActivityProgress && !showMultipleExposureProgress) {
            val isIndeterminate = isBurstCapturing || showVideoProcessingProgress
            CaptureProgressRing(
                color = progressColor,
                startAngle = if (isIndeterminate) rotation - 90f else -90f,
                sweepAngle = if (isIndeterminate) 90f else 360f * captureProgress.value,
                modifier = if (isIndeterminate) Modifier.progressSemantics()
                    else Modifier.progressSemantics(captureProgress.value)
            )
        }
    }
}

// The shutter face over a picture: enough to read as the shutter and show its mode colour and busy grey.
private const val SeeThroughFaceAlpha = 0.3f

@Composable
private fun rememberPhotoCaptureProgress(progress: PhotoCaptureProgress?): State<Float> {
    // Keyed on the shot, not the estimate: the ring keeps one position and speed per shot, and each new estimate
    // only steers its speed, so it never stops, jumps or runs backwards.
    val fraction = remember(progress?.captureId) { mutableFloatStateOf(0f) }
    val latest = rememberUpdatedState(progress)
    LaunchedEffect(progress?.captureId) {
        if (progress == null) return@LaunchedEffect
        var lastFrameNs = 0L
        var speed = -1f // ring fractions per second; set from the first estimate
        while (isActive && fraction.floatValue < 1f) {
            withFrameNanos { frameNs ->
                val estimate = latest.value ?: return@withFrameNanos
                val dtS = if (lastFrameNs == 0L) 0f else (frameNs - lastFrameNs) / 1e9f
                lastFrameNs = frameNs
                val needed: Float
                if (estimate.lastFrameArrived) {
                    // close promptly from wherever the ring is
                    needed = (1f - fraction.floatValue) / CaptureRingCloseS
                    speed = maxOf(speed, needed)
                } else {
                    // Aims to fill as the last frame arrives; if that comes later than estimated, the ring waits
                    // just short of full instead of closing early.
                    val remainingS = maxOf(
                        (estimate.estimatedEndElapsedNs - SystemClock.elapsedRealtimeNanos()) / 1e9f,
                        CaptureRingCloseS * 2f,
                    )
                    needed = (1f - fraction.floatValue) / remainingS
                    speed = if (speed < 0f) needed else speed + (needed - speed) * (1f - exp(-dtS / CaptureRingSpeedSmoothingS))
                }
                val limit = if (estimate.lastFrameArrived) 1f else CaptureRingOpenUntilArrival
                fraction.floatValue = minOf(limit, fraction.floatValue + speed * dtS)
            }
        }
    }
    return fraction
}

// Tuned in a simulation of 3 and 13 frame bursts with lilac's 0.27 to 0.36 s RAW frame spacing: the ring never
// drops below about 0.6 of its average speed and fills within 0.1 s of the last frame ending.
private const val CaptureRingSpeedSmoothingS = 0.4f
// The ring closes over about this long once the last frame has arrived.
private const val CaptureRingCloseS = 0.12f
// Until the last frame arrives the ring stays just short of full.
private const val CaptureRingOpenUntilArrival = 0.99f

private fun cycleVideoResolution(state: CameraState): VideoResolutionPreset? {
    return nextOption(state.videoConfig.resolution, state.videoCapabilities.availableResolutions)
}

private fun cycleVideoFps(state: CameraState): VideoFpsPreset? {
    return nextOption(state.videoConfig.fps, state.videoCapabilities.availableFps)
}

private fun cycleVideoAspectRatio(state: CameraState): VideoAspectRatio? {
    return nextOption(state.videoConfig.aspectRatio, state.videoCapabilities.availableAspectRatios)
}

private fun cycleVideoLogProfile(state: CameraState): VideoLogProfile? {
    return nextOption(state.videoConfig.logProfile, state.videoCapabilities.availableLogProfiles)
}

private fun <T> nextOption(current: T, options: List<T>): T? {
    if (options.isEmpty()) return null
    val currentIndex = options.indexOf(current)
    return if (currentIndex == -1) {
        options.firstOrNull()
    } else {
        options[(currentIndex + 1) % options.size]
    }
}

/** The clockwise angle the turning camera UI is drawn at, animated: 0 in portrait, -90 or 90 in landscape. */
@Composable
fun animatedUiRotation(): State<Float> {
    val rotationDegrees = OrientationObserver.uiRotationDegrees
    val targetDegrees = if (rotationDegrees != 0f) rotationDegrees - 180 else 0f
    return animateFloatAsState(
        targetValue = targetDegrees,
        animationSpec = tween(durationMillis = 300),
        label = "rotationAnimation"
    )
}

fun Modifier.autoRotate(
    dx: Dp = 0.dp,
    dy: Dp = 0.dp,
    matchParentSize: Boolean = false
): Modifier = composed {
    val animatedDegrees by animatedUiRotation()

    layout { measurable, constraints ->
        val rad = Math.toRadians(animatedDegrees.toDouble())
        val cos = abs(cos(rad))
        val sin = abs(sin(rad))

        // 核心优化：匹配父布局大小时，如果旋转接近 90 度，交换约束，
        // 从而让子组件（如 AsyncImage）按旋转后的方向进行测量，实现“铺满”效果。
        val modifiedConstraints = if (matchParentSize && sin > 0.5f) {
            Constraints(
                minWidth = constraints.minHeight,
                maxWidth = constraints.maxHeight,
                minHeight = constraints.minWidth,
                maxHeight = constraints.maxWidth
            )
        } else {
            constraints
        }

        val placeable = measurable.measure(modifiedConstraints)
        val width = placeable.width
        val height = placeable.height

        if (matchParentSize) {
            val visualWidth = width * cos + height * sin
            val visualHeight = width * sin + height * cos

            val containerWidth = constraints.maxWidth.toFloat()
            val containerHeight = constraints.maxHeight.toFloat()

            // 计算缩放：确保即使在动画中，内容也能刚好填满或不超出边界
            val scale = min(
                if (visualWidth > 0) containerWidth / visualWidth else 1.0,
                if (visualHeight > 0) containerHeight / visualHeight else 1.0
            ).toFloat().coerceAtMost(1.0f)

            layout(constraints.maxWidth, constraints.maxHeight) {
                placeable.placeRelativeWithLayer(
                    (constraints.maxWidth - width) / 2,
                    (constraints.maxHeight - height) / 2
                ) {
                    rotationZ = animatedDegrees
                    scaleX = scale
                    scaleY = scale
                }
            }
        } else {
            val newWidth = (placeable.width * cos + placeable.height * sin).toInt()
            val newHeight = (placeable.width * sin + placeable.height * cos).toInt()

            val nDx = dx.toPx() * sin
            val nDy = dy.toPx() * sin

            layout(newWidth, newHeight) {
                placeable.placeRelativeWithLayer(
                    x = (newWidth - placeable.width) / 2 + nDx.toInt(),
                    y = (newHeight - placeable.height) / 2 + nDy.toInt()
                ) {
                    rotationZ = animatedDegrees
                }
            }
        }
    }
}

@Composable
private fun CornerOverlay(
    modifier: Modifier = Modifier,
    radius: Dp,
    color: Color = Color.Black
) {
    Canvas(modifier = modifier) {
        val frame = Path().apply {
            addRect(Rect(0f, 0f, size.width, size.height))
        }
        val roundedContent = Path().apply {
            addRoundRect(
                RoundRect(
                    left = 0f,
                    top = 0f,
                    right = size.width,
                    bottom = size.height,
                    cornerRadius = CornerRadius(radius.toPx(), radius.toPx())
                )
            )
        }
        frame.op(frame, roundedContent, PathOperation.Difference)
        drawPath(frame, color)
    }
}


private fun Context.findActivity(): Activity? {
    var context = this
    while (context is ContextWrapper) {
        if (context is Activity) return context
        context = context.baseContext
    }
    return null
}

/** Explains a tap on the greyed Pro button; on the lilac back camera it names where RAW comes from, so users of other ROMs can find it. */
@Composable
private fun ProModeUnavailableDialog(isFrontCamera: Boolean, onDismiss: () -> Unit) {
    val context = LocalContext.current
    // The shim only serves the back camera; the front camera never has RAW, so it gets the plain message.
    val showShimInfo = DeviceQuirks.isLilac && !isFrontCamera
    val paragraphs = when {
        isFrontCamera -> listOf(R.string.pro_unavailable_needs_raw_front, R.string.pro_unavailable_use_back_camera)
        showShimInfo -> listOf(R.string.pro_unavailable_needs_raw_system, R.string.pro_unavailable_lilac_shim, R.string.pro_unavailable_photo_mode)
        else -> listOf(R.string.pro_unavailable_needs_raw_camera, R.string.pro_unavailable_photo_mode)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.pro_unavailable_title),
                style = MaterialTheme.typography.titleLarge,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                paragraphs.forEach {
                    Text(text = stringResource(it), style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.close))
            }
        },
        dismissButton = if (showShimInfo) {
            {
                TextButton(onClick = {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, LILAC_ROM_THREAD_URL.toUri()))
                    }.onFailure { PLog.w("CameraScreen", "No app to open $LILAC_ROM_THREAD_URL", it) }
                }) {
                    Text(stringResource(R.string.pro_unavailable_open_xda))
                }
            }
        } else null,
    )
}

private const val LILAC_ROM_THREAD_URL =
    "https://xdaforums.com/t/rom-a16-lineageos-23-2-unofficial-lilac-stable.4797464/"


/** Compiles [content] as a separate composable lambda, so it gets a method of its own. */
@Composable
private fun SeparateComposition(content: @Composable () -> Unit) = content()