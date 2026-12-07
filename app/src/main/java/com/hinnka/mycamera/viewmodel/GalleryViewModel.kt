package com.hinnka.mycamera.viewmodel

import com.hinnka.mycamera.lut.ColorMatchReferenceStore
import com.hinnka.mycamera.lut.PhotoColorMatch
import android.app.Application
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.util.LruCache
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.core.content.FileProvider
import androidx.core.graphics.scale
import androidx.core.net.toUri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.hinnka.mycamera.data.ContentRepository
import com.hinnka.mycamera.gallery.DetailTileCache
import com.hinnka.mycamera.gallery.DetailTileSource
import com.hinnka.mycamera.frame.FrameInfo
import com.hinnka.mycamera.gallery.GalleryManager
import com.hinnka.mycamera.gallery.GalleryRawSource
import com.hinnka.mycamera.gallery.GalleryEditLook
import com.hinnka.mycamera.gallery.ProcessingPhoto
import com.hinnka.mycamera.gallery.MediaData
import com.hinnka.mycamera.gallery.AestheticScoreRepository
import com.hinnka.mycamera.gallery.MediaMetadata
import com.hinnka.mycamera.gallery.PhotoStacks
import com.hinnka.mycamera.R
import android.widget.Toast
import com.hinnka.mycamera.gallery.MediaType
import com.hinnka.mycamera.gallery.PhotoColorRecipeEdits
import com.hinnka.mycamera.gallery.PostEditGeometry
import com.hinnka.mycamera.gallery.RawHdrSidecarStore
import com.hinnka.mycamera.gallery.changedRecipeFields
import com.hinnka.mycamera.gallery.copyRecipeFields
import com.hinnka.mycamera.gallery.supportsRawHdrSidecar
import com.hinnka.mycamera.hdr.HdrGainmapStrength
import com.hinnka.mycamera.hdr.UnifiedGainmapProducer
import com.hinnka.mycamera.hdr.UltraHdrWriter
import com.hinnka.mycamera.lut.BaselineColorCorrectionTarget
import com.hinnka.mycamera.lut.LivePreviewGeometry
import com.hinnka.mycamera.lut.sortLutsByUserOrder
import com.hinnka.mycamera.lut.LutInfo
import com.hinnka.mycamera.lut.LutConfig
import com.hinnka.mycamera.lut.PhotoTransformation
import com.hinnka.mycamera.lut.VideoExportOption
import com.hinnka.mycamera.lut.exportVideoWithEffects
import com.hinnka.mycamera.video.SlowedCopy
import com.hinnka.mycamera.video.VideoColorMetadata
import com.hinnka.mycamera.video.VideoLogProfile
import com.hinnka.mycamera.lut.getVideoExportOptions as resolveVideoExportOptions
import com.hinnka.mycamera.lut.isVideoTransformerExportSupported
import com.hinnka.mycamera.camera.AspectRatio
import com.hinnka.mycamera.ml.DepthModel
import com.hinnka.mycamera.model.CameraPreset
import com.hinnka.mycamera.model.ColorRecipeParams
import com.hinnka.mycamera.model.RecipeParam
import com.hinnka.mycamera.model.toEffectParams
import com.hinnka.mycamera.model.withoutIndependentEffects
import com.hinnka.mycamera.processor.DenoiseStrength
import com.hinnka.mycamera.processor.BokehStyle
import com.hinnka.mycamera.processor.PortraitBlurMetadata
import com.hinnka.mycamera.processor.DepthBokehProcessor
import com.hinnka.mycamera.ml.RelativeDepthMap
import com.hinnka.mycamera.ml.DepthModelManager
import com.hinnka.mycamera.ml.RelativeDepthMapFile
import com.hinnka.mycamera.ml.SubjectMask
import com.hinnka.mycamera.processor.BokehStage
import com.hinnka.mycamera.raw.RawDemosaicProcessor
import com.hinnka.mycamera.raw.DcpInfo
import com.hinnka.mycamera.raw.HncsFilmCurveMode
import com.hinnka.mycamera.raw.HncsRenderIntent
import com.hinnka.mycamera.raw.HncsProfileManager
import com.hinnka.mycamera.raw.RawCfaCorrection
import com.hinnka.mycamera.raw.RawAdaptiveExposureMode
import com.hinnka.mycamera.raw.RawMgcTuningSnr
import com.hinnka.mycamera.raw.RawRenderingEngine
import com.hinnka.mycamera.raw.RawProfileToneMapMode
import com.hinnka.mycamera.raw.RawProcessingPreferences
import com.hinnka.mycamera.raw.RawSharpeningDefaults
import com.hinnka.mycamera.raw.RawToneMappingParameters
import com.hinnka.mycamera.raw.RawWhiteLevelCorrection
import com.hinnka.mycamera.raw.SpectralFilmSelection
import com.hinnka.mycamera.raw.SpectralFilmTuning
import com.hinnka.mycamera.raw.fotufilm.FotufilmDocument
import com.hinnka.mycamera.raw.fotufilm.FotufilmDocumentStorage
import com.hinnka.mycamera.ui.gallery.CropAspectOption
import com.hinnka.mycamera.ui.gallery.calculateInitialCropRect
import com.hinnka.mycamera.utils.PLog
import com.hinnka.mycamera.utils.StartupGate
import com.hinnka.mycamera.utils.StartupTrace
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 相册 Tab
 */
enum class GalleryTab {
    PHOTON, SYSTEM
}

enum class GalleryBatchOperation {
    PASTE_SETTINGS,
    EXPORT,
    ADD_TO_LILAC
}

data class GalleryBatchOperationProgress(
    val operation: GalleryBatchOperation,
    val completed: Int,
    val total: Int
)

data class GalleryScrollTarget(
    val tab: GalleryTab,
    val photoId: String
)

private data class CopiedEditSettings(
    val metadata: MediaMetadata,
    val normalizedCropRect: RectF?
)

private data class BokehModelChange(
    val photoId: String,
    val model: DepthModel,
    val onFailure: () -> Unit,
)

/**
 * 相册 ViewModel
 * 管理照片列表、选择状态和各种操作
 */
class GalleryViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        /** The long edge of the editor's in-memory copy for AI denoise, the blur and noise reduction. */
        const val EDIT_CHAIN_EDGE = 2048
        /** How long the editor waits after the last touch before starting heavy work (a blur, a develop). */
        const val EDITOR_IDLE_MS = 1000L
        /** Long edge the content and reference are decoded at before the 256 x 256 resize. */
        private const val AI_COLOR_MATCH_MAX_EDGE = 2048

        private const val TAG = "GalleryViewModel"
        private const val FULL_QUALITY_PREVIEW_MAX_EDGE = 4096
        private const val HDR_DETAIL_MAX_BITMAP_BYTES = 80L * 1024L * 1024L
        // Input, intermediate and output bitmaps, readback buffers, and GPU render targets.
        private const val SDR_DETAIL_WORKING_BYTES_PER_PIXEL = 32
        private const val RAW_SIDECAR_DETAIL_WORKING_BYTES_PER_PIXEL = 40
        private const val DNG_HDR_DETAIL_WORKING_BYTES_PER_PIXEL = 64
        /** 画幅匹配的相对容差，吸收裁切取整与拉直带来的像素误差。 */
        private const val ASPECT_RATIO_MATCH_TOLERANCE = 0.01f
    }


    // 内容仓库（单例，与 CameraViewModel 共享）
    private val contentRepository = ContentRepository.getInstance(application)

    private val repository = contentRepository.galleryRepository
    private val detailGainmapProducer = UnifiedGainmapProducer()
    private val detailTileCache = DetailTileCache(application)

    // 用户偏好设置仓库
    private val userPreferencesRepository = contentRepository.userPreferencesRepository



    // 计费管理器
    private val billingManager = com.hinnka.mycamera.billing.BillingManagerImpl(application)
    val isPurchased = billingManager.isPurchased

    // 付费弹窗状态
    var showPaymentDialog by mutableStateOf(false)

    // 水印编辑弹窗状态
    var showWatermarkSheet by mutableStateOf(false)

    // 当前选中的 Tab
    var selectedTab by mutableStateOf(GalleryTab.PHOTON)
        private set

    // 照片列表
    private val _photos = MutableStateFlow<List<MediaData>>(emptyList())
    val photos = _photos.asStateFlow()
    private val _processingPhotos = MutableStateFlow<Map<String, ProcessingPhoto>>(
        GalleryManager.processingPhotos.value
    )
    val processingPhotos = _processingPhotos.asStateFlow()
    private val _systemPhotos = MutableStateFlow<List<MediaData>>(emptyList())
    val systemPhotos = _systemPhotos.asStateFlow()
    val currentPhotos = combine(photos, systemPhotos, snapshotFlow { selectedTab }) { p, s, tab ->
        if (tab == GalleryTab.PHOTON) {
            p
        } else {
            // Optimize lookup by creating a map of sourceUri to PhotoData
            val photonMap = mutableMapOf<String, MediaData>()
            p.forEach { photo ->
                photo.sourceUri?.toString()?.let { photonMap[it] = photo }
                photo.metadata?.sourceUri?.let { photonMap[it] = photo }
                photo.sourceUri?.lastPathSegment?.let { photonMap[it] = photo }
                photo.metadata?.sourceUri?.toUri()?.lastPathSegment?.let { photonMap[it] = photo }
            }

            s.map { systemPhoto ->
                val photonPhoto = listOfNotNull(
                    systemPhoto.uri.toString(),
                    systemPhoto.sourceUri?.toString(),
                    systemPhoto.uri.lastPathSegment,
                    systemPhoto.sourceUri?.lastPathSegment
                ).firstNotNullOfOrNull { key -> photonMap[key] }
                photonPhoto?.let {
                    systemPhoto.copy(
                        relatedPhoto = it
                    )
                } ?: systemPhoto
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private var systemOffset = 0
    private var photonOffset = 0
    var hasMoreSystemPhotos by mutableStateOf(true)
        private set
    var hasMorePhotonPhotos by mutableStateOf(true)
        private set

    private val _isLoading = MutableStateFlow(false)
    val isLoading = _isLoading.asStateFlow()

    private val _isInitialized = MutableStateFlow(false)
    val isInitialized = _isInitialized.asStateFlow()

    private val _isSystemLoadingMore = MutableStateFlow(false)
    val isSystemLoadingMore: StateFlow<Boolean> = _isSystemLoadingMore.asStateFlow()
    private val _isPhotonLoadingMore = MutableStateFlow(false)
    val isPhotonLoadingMore: StateFlow<Boolean> = _isPhotonLoadingMore.asStateFlow()

    // 权限状态
    var hasGalleryPermission by mutableStateOf(false)
        private set

    // 分享状态
    private val _isSharing = MutableStateFlow(false)
    val isSharing: StateFlow<Boolean> = _isSharing.asStateFlow()

    // 导出状态（照片批量导出）
    private val _isExporting = MutableStateFlow(false)
    val isExporting: StateFlow<Boolean> = _isExporting.asStateFlow()
    var exportProgress by mutableStateOf(0 to 0)
        private set

    private val _isPastingSettings = MutableStateFlow(false)
    val isPastingSettings: StateFlow<Boolean> = _isPastingSettings.asStateFlow()
    var pasteSettingsProgress by mutableStateOf(0 to 0)
        private set

    private val _batchOperationProgress =
        MutableStateFlow<GalleryBatchOperationProgress?>(null)
    val batchOperationProgress: StateFlow<GalleryBatchOperationProgress?> =
        _batchOperationProgress.asStateFlow()

    private var copiedEditSettings: CopiedEditSettings? = null
    private val _hasCopiedEditSettings = MutableStateFlow(false)
    val hasCopiedEditSettings: StateFlow<Boolean> = _hasCopiedEditSettings.asStateFlow()

    // 视频导出状态
    var isVideoExporting by mutableStateOf(false)
        private set
    var videoExportProgress by mutableStateOf(0)
        private set

    // 多选模式
    var isSelectionMode by mutableStateOf(false)
        private set

    // 选中的照片
    val selectedPhotos = mutableStateListOf<MediaData>()

    // 当前查看的照片索引
    var currentPhotoIndex by mutableStateOf(0)
        private set

    var galleryScrollTarget by mutableStateOf<GalleryScrollTarget?>(null)
        private set

    fun requestGalleryScrollToPhoto(photoId: String?) {
        prepareEditJob?.cancel()
        galleryScrollTarget = photoId?.let { GalleryScrollTarget(selectedTab, it) }
        PLog.d(TAG, "Gallery return target: $galleryScrollTarget")
    }

    fun consumeGalleryScrollTarget(target: GalleryScrollTarget) {
        if (galleryScrollTarget == target) {
            galleryScrollTarget = null
        }
    }

    // 编辑状态
    var isEditing by mutableStateOf(false)
        private set
    var preparingEditPhotoId by mutableStateOf<String?>(null)
        private set
    private var prepareEditJob: Job? = null

    // The picture on screen as the viewer opens the editor, or as the editor goes back: the next screen shows it at
    // once, by reference, while it renders its own, so the move between them has a picture from the first frame.
    var editHandoff: Bitmap? = null
    fun takeEditHandoff(): Bitmap? = editHandoff.also { editHandoff = null }
    // The camera thumbnail's decoded picture and its photo: the viewer opened from it starts with this.
    var cameraThumbnail: Pair<String, Bitmap>? = null

    // LUT 编辑状态
    private val _editLook = MutableStateFlow(GalleryEditLook())
    internal val editLook = _editLook.asStateFlow()
    private var editLutLoadJob: Job? = null

    var editSyncAdjustmentsToLut by mutableStateOf(false)
        private set

    private var editLutRecipeSyncJob: Job? = null
    private val pendingEditLutRecipeSync = mutableMapOf<String, ColorRecipeParams>()
    private val editLutRecipeSyncMutex = Mutex()

    var editApplyEffectsToVideo = MutableStateFlow(false)
        private set

    fun setApplyEffectsToVideo(apply: Boolean) {
        editApplyEffectsToVideo.value = apply
    }

    // The editor screen reads the look in these parts; editLook holds it.
    val editLutId: StateFlow<String?> =
        editLook.map { it.lutId }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    /** The look's own recipe, before this photo's adjustments. */
    val editLutRecipeParams: StateFlow<ColorRecipeParams> =
        editLook.map { it.edits.base }.stateIn(viewModelScope, SharingStarted.Eagerly, ColorRecipeParams.DEFAULT)
    /** The recipe the preview and Save use: the look's with this photo's adjustments. */
    val editPhotoRecipeParams: StateFlow<ColorRecipeParams?> =
        editLook.map<GalleryEditLook, ColorRecipeParams?> { it.recipe }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    var editLutConfig: LutConfig? by mutableStateOf(null)
        private set

    init {
        viewModelScope.launch { editLook.collect { editLutConfig = it.lutConfig } }
    }
    var editVideoSourceProfile: VideoLogProfile? by mutableStateOf(null)
        private set
    var editVideoProfileDetected by mutableStateOf(false)
        private set
    private var editVideoProfileOverride: VideoLogProfile? = null

    val selectableEditLuts: List<LutInfo>
        get() = availableLuts.filter {
            it.id == "none" ||
                (editVideoSourceProfile ?: VideoLogProfile.OFF).matchesLut(it.inputCurve, it.inputColorSpace)
        }

    fun selectEditVideoSourceProfile(profile: VideoLogProfile) {
        if (editVideoProfileDetected || getCurrentPhoto()?.isVideo != true) return
        editVideoProfileOverride = profile
        editVideoSourceProfile = profile
        clearIncompatibleVideoLut()
    }

    private fun clearIncompatibleVideoLut() {
        val profile = editVideoSourceProfile ?: return
        val selected = availableLuts.firstOrNull { it.id == editLook.value.lutId } ?: return
        if (!profile.matchesLut(selected.inputCurve, selected.inputColorSpace)) {
            PLog.d(TAG, "Clearing LUT ${selected.id}: input does not match source $profile")
            setEditLut(null)
        }
    }

    // 系统相册删除
    var systemDeletePendingIntent by mutableStateOf<android.app.PendingIntent?>(null)
        private set
    private var pendingDeleteSystemPhoto: MediaData? = null

    // 当前照片的元数据
    var currentMediaMetadata: MediaMetadata? by mutableStateOf(null)
        private set

    private var currentPhotoMetadataId: String? = null

    // 当前照片的平均亮度（调试用）
    val currentBrightness = SnapshotStateMap<String, Float>()

    // 照片刷新密钥，用于强制 UI 重新加载图片
    val photoRefreshKeys = SnapshotStateMap<String, Long>()
    private val preparedPhotoThumbnailRefreshKeys = SnapshotStateMap<String, Long>()
    private enum class RawPhotoState { WRITING_DNG, DNG_AVAILABLE, RAW_LIKE }

    private var rawPhotoStates by mutableStateOf<Map<String, RawPhotoState>>(emptyMap())
    private val rawPhotoStatesMutex = Mutex()

    // 正在刷新的照片 ID 集合
    val refreshingPhotos = mutableStateListOf<String>()

    // 编辑预览底图内存缓存（避免滑块每次变动重复从磁盘解码 JPEG）
    private val previewSourceBitmapCache = LruCache<String, Bitmap>(2)

    // 预览图 LRU 缓存，按 Bitmap 字节数计算大小
    private val previewBitmapCache = object : LruCache<String, Bitmap>(
        // 限制缓存大小为可用内存的 1/8
        (Runtime.getRuntime().maxMemory() / 8).toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return value.allocationByteCount
        }
    }

    private val detailBitmapCache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 12).toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return value.allocationByteCount
        }
    }

    private val gridThumbnailCache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 16).toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return value.allocationByteCount
        }
    }
    private val gridThumbnailSemaphore = Semaphore(4)

    // 可用的 LUT 列表
    var availableLuts: List<LutInfo> by mutableStateOf(emptyList())
        private set

    var availableDcps: List<DcpInfo> by mutableStateOf(emptyList())
        private set

    // 边框编辑状态
    var editFrameId = MutableStateFlow<String?>(null)
        private set

    // 可用的边框列表
    var availableFrames: List<FrameInfo> by mutableStateOf(emptyList())
        private set

    // 细节处理编辑状态 (Sharpening, Noise Reduction, Chroma Noise Reduction)
    var editSharpening = MutableStateFlow(0f)
        private set
    var editNoiseReduction = MutableStateFlow(0f)
        private set

    /** 编辑中 JPG 降噪基底对应的强度：进入编辑时取已保存的值，之后由松手确认，编辑预览只读取这一组。 */
    private val photonDenoiseEditStrengths = java.util.concurrent.ConcurrentHashMap<String, Pair<Float, Float>>()
    var editChromaNoiseReduction = MutableStateFlow(0f)
        private set
    var editRawExposureCompensation = MutableStateFlow(0f)
        private set
    var editRawHighlightsAdjustment = MutableStateFlow(0f)
        private set
    var editRawShadowsAdjustment = MutableStateFlow(0f)
        private set
    var editRawBlackPointCorrection = MutableStateFlow(0f)
        private set
    var editRawWhitePointCorrection = MutableStateFlow(0f)
        private set
    var editRawLensShadingCorrectionEnabled = MutableStateFlow(true)
        private set
    var editRawDROMode = MutableStateFlow("OFF")
        private set
    var editRawBlackLevelMode = MutableStateFlow(RawCfaCorrection.MODE_DEFAULT)
        private set
    var editRawCustomBlackLevel = MutableStateFlow(0f)
        private set
    var editRawWhiteLevelMode = MutableStateFlow(RawWhiteLevelCorrection.MODE_DEFAULT)
        private set
    var editRawCustomWhiteLevel = MutableStateFlow(0f)
        private set
    var editRawCfaCorrectionMode = MutableStateFlow(RawCfaCorrection.MODE_DEFAULT)
        private set
    var editRawDcpId = MutableStateFlow<String?>(null)
        private set
    var editRawEmbeddedDngProfileId = MutableStateFlow<String?>(null)
        private set
    var editRawHncsProfileId = MutableStateFlow<String?>(HncsProfileManager.DEFAULT_PROFILE_ID)
        private set
    var editRawHncsRenderIntent = MutableStateFlow(HncsRenderIntent.Standard)
        private set
    var editRawHncsFilmCurveMode = MutableStateFlow(HncsFilmCurveMode.Standard)
        private set
    var editRawBaselineLutId = MutableStateFlow<String?>(null)
        private set
    var editRawRenderingEngine = MutableStateFlow(RawRenderingEngine.AdobeCurve)
        private set
    var editRawToneMappingParameters = MutableStateFlow(RawToneMappingParameters.DEFAULT)
        private set
    var editRawSpectralFilmStock = MutableStateFlow<String?>(null)
        private set
    var editRawSpectralFilmPrint = MutableStateFlow<String?>(null)
        private set
    var editRawSpectralFilmTuning = MutableStateFlow(SpectralFilmTuning.DEFAULT)
        private set
    val editRawFotufilmDocument = MutableStateFlow<FotufilmDocument?>(null)

    @OptIn(ExperimentalCoroutinesApi::class)
    var editRawBaselineRecipeParams = editRawBaselineLutId.flatMapLatest { id ->
        if (id == null) {
            flowOf(ColorRecipeParams.DEFAULT)
        } else {
            contentRepository.lutManager.getColorRecipeParams(
                id,
                BaselineColorCorrectionTarget.RAW
            )
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = ColorRecipeParams.DEFAULT
    )

    // Computational Bokeh editing state
    var editComputationalAperture = MutableStateFlow<Float?>(null)
        private set
    var editBokehStyle = MutableStateFlow(userPreferencesRepository.current.defaultBokehStyle)
        private set
    var editDepthModel = MutableStateFlow(DepthModel.DEPTH_ANYTHING_V3)
        private set
    var editFocusPointX = MutableStateFlow<Float?>(null)
        private set
    var editFocusPointY = MutableStateFlow<Float?>(null)
        private set

    // 裁剪编辑状态
    var editCropRect = MutableStateFlow<RectF?>(null)
        private set
    var editCropAspectOption = MutableStateFlow<CropAspectOption>(CropAspectOption.Free)
        private set
    var editRotationDegrees = MutableStateFlow(0)
        private set
    var editStraightenDegrees = MutableStateFlow(0f)
        private set
    var editMirrorHorizontal = MutableStateFlow(false)
        private set

    private val _editAiDenoiseEnabled = MutableStateFlow(false)
    val editAiDenoiseEnabled = _editAiDenoiseEnabled.asStateFlow()

    /** Whether the photo being edited has a saved AI denoised base. */
    private var aiDenoiseApplied = false

    private val _isAiDenoising = MutableStateFlow(false)
    val isAiDenoising = _isAiDenoising.asStateFlow()

    private val _aiDenoiseProgress = MutableStateFlow(0f)
    val aiDenoiseProgress = _aiDenoiseProgress.asStateFlow()

    private var bokehJob: Job? = null
    private var pendingBokehModelChange: BokehModelChange? = null
    private var isSavingEditMetadata = false

    private val _isBokehProcessing = MutableStateFlow(false)
    val isBokehProcessing = _isBokehProcessing.asStateFlow()

    fun requireEditPurchase(): Boolean {
        if (isPurchased.value) return true
        showPaymentDialog = true
        return false
    }

    fun setComputationalAperture(value: Float?) {
        if (isSavingEditMetadata) return
        if (value != null && value > 0f && !requireEditPurchase()) return
        editComputationalAperture.value = value
        updateBokehPhoto()
    }

    fun setBokehStyle(value: BokehStyle) {
        if (isSavingEditMetadata || !requireEditPurchase()) return
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            userPreferencesRepository.update { defaultBokehStyle = value }
        }
        if (editBokehStyle.value == value) return
        editBokehStyle.value = value
        updateBokehPhoto()
    }

    fun setDepthModel(model: DepthModel, onFailure: () -> Unit = {}) {
        if (isSavingEditMetadata || !requireEditPurchase()) return
        val photo = getCurrentPhoto() ?: return
        // While editing, the edit chain renders the blur with the chosen model; Save renders it in full.
        if (deferEditWrites) {
            editDepthModel.value = model
            return
        }
        pendingBokehModelChange = BokehModelChange((photo.relatedPhoto ?: photo).id, model, onFailure)
        updateBokehPhoto()
    }

    fun setFocusPoint(x: Float, y: Float) {
        if (isSavingEditMetadata) return
        val (sourceX, sourceY) = displayPointToSource(x, y)
        editFocusPointX.value = sourceX
        editFocusPointY.value = sourceY
        updateBokehPhoto()
    }

    /**
     * Maps a point on the photo as the editor shows it (cropped, straightened, turned and mirrored, without a
     * frame) to the original image the blur works on, both as fractions of width and height.
     */
    fun displayPointToSource(x: Float, y: Float): Pair<Float, Float> {
        val cropRect = editCropRect.value
        val croppedX = cropRect?.let { it.left + x * it.width() } ?: x
        val croppedY = cropRect?.let { it.top + y * it.height() } ?: y
        val preStraightenPoint = resolveCurrentEditBaseDimensions()?.let { (baseWidth, baseHeight) ->
            val (straightenSourceWidth, straightenSourceHeight) = PostEditGeometry.rotatedDimensions(
                baseWidth,
                baseHeight,
                editRotationDegrees.value
            )
            PostEditGeometry.mapStraightenedPointToSource(
                x = croppedX,
                y = croppedY,
                width = straightenSourceWidth,
                height = straightenSourceHeight,
                straightenDegrees = editStraightenDegrees.value
            )
        } ?: (croppedX to croppedY)
        return PostEditGeometry.mapEditedPointToSource(
            x = preStraightenPoint.first,
            y = preStraightenPoint.second,
            rotationDegrees = editRotationDegrees.value,
            mirrorHorizontal = editMirrorHorizontal.value
        )
    }

    /**
     * Where the focus point lies on the photo as the editor shows it (cropped, straightened, turned and
     * mirrored, without a frame), as fractions of its width and height: the inverse of [setFocusPoint].
     * A photo without a point of its own is focused at its centre. Null when the point is outside the crop.
     */
    fun focusPointOnPhoto(): Pair<Float, Float>? {
        val (editedX, editedY) = PostEditGeometry.mapSourcePointToEdited(
            x = editFocusPointX.value ?: 0.5f,
            y = editFocusPointY.value ?: 0.5f,
            rotationDegrees = editRotationDegrees.value,
            mirrorHorizontal = editMirrorHorizontal.value
        )
        val (straightX, straightY) = resolveCurrentEditBaseDimensions()?.let { (baseWidth, baseHeight) ->
            val (width, height) = PostEditGeometry.rotatedDimensions(baseWidth, baseHeight, editRotationDegrees.value)
            PostEditGeometry.mapSourcePointToStraightened(editedX, editedY, width, height, editStraightenDegrees.value)
        } ?: (editedX to editedY)
        val crop = editCropRect.value
        val x = crop?.let { (straightX - it.left) / it.width() } ?: straightX
        val y = crop?.let { (straightY - it.top) / it.height() } ?: straightY
        return if (x in 0f..1f && y in 0f..1f) x to y else null
    }

    /** Puts back a focus point exactly as stored (Face: the point saved with the shot) and re-renders. */
    fun restoreFocusPoint(x: Float?, y: Float?) {
        if (editFocusPointX.value == x && editFocusPointY.value == y) return
        editFocusPointX.value = x
        editFocusPointY.value = y
        updateBokehPhoto()
    }

    /** What the blur render is doing now, and how long that took last time (null before the first time). */
    data class BlurProgress(val stage: BokehStage, val expectedMs: Long?)

    val blurProgress = MutableStateFlow<BlurProgress?>(null)
    private val blurStageMs = java.util.concurrent.ConcurrentHashMap<BokehStage, Long>()
    @Volatile private var blurStageStartedAt = 0L

    private fun onBlurStage(stage: BokehStage?) {
        val now = SystemClock.elapsedRealtime()
        blurProgress.value?.let { blurStageMs[it.stage] = now - blurStageStartedAt }
        blurStageStartedAt = now
        blurProgress.value = stage?.let { BlurProgress(it, blurStageMs[it]) }
    }

    /** The subject cut-out and depth map of the photo being edited, from its last blur render. */
    data class BlurMaps(val photoId: String, val mask: SubjectMask, val depth: RelativeDepthMap?)

    val blurMaps = MutableStateFlow<BlurMaps?>(null)
    private var blurMapsJob: Job? = null

    /**
     * Finds the subject cut-out (and reads a saved depth map) for the editor's cheap blur preview, once per
     * photo, when Portrait opens; a blur render would otherwise be the first to find them. One short GPU job,
     * under the editor's GPU lock.
     */
    fun prepareBlurMaps(photo: MediaData) {
        if (blurMaps.value?.photoId == photo.id || blurMapsJob?.isActive == true) return
        blurMapsJob = viewModelScope.launch(Dispatchers.IO) {
            val context = getApplication<Application>()
            val model = editDepthModel.value
            val depth = GalleryManager.getFloatDepthFile(context, photo.id, model).takeIf { it.exists() }?.let { file ->
                runCatching { RelativeDepthMapFile.read(file, model.modelId) }.getOrNull()
            }
            val bitmap = GalleryManager.loadOriginalBitmap(context, photo.id, 1600) ?: return@launch
            val mask = try {
                editorGpu.light {
                    DepthBokehProcessor.previewSubjectMask(context, bitmap, depth)
                }
            } finally {
                bitmap.recycle()
            } ?: return@launch
            if (blurMaps.value?.photoId != photo.id) blurMaps.value = BlurMaps(photo.id, mask, depth)
        }
    }

    /** The photo's own Quick (true) or Depth (false) blur; null follows the camera's setting. */
    val editPortraitQuick = MutableStateFlow<Boolean?>(null)

    /** The photo's own depth of field, −10 (shallow) to 10 (deep); null is the automatic one. */
    val editDepthOfField = MutableStateFlow<Int?>(null)

    fun setDepthOfField(value: Int?) {
        val v = value?.takeIf { it != 0 }
        if (editDepthOfField.value == v) return
        editDepthOfField.value = v
        updateBokehPhoto()
    }

    fun setPortraitQuick(quick: Boolean?) {
        if (editPortraitQuick.value == quick) return
        editPortraitQuick.value = quick
        updateBokehPhoto()
    }

    /**
     * Discarding the edit: the blur file is written as the settings change, so put the Portrait settings
     * back as they were when the editor opened and render that once more.
     */
    fun restorePortraitOnDiscard() {
        val open = editOpenState
        val focus = open["focus"] as? Pair<*, *>
        val changed = editComputationalAperture.value != open["aperture"] ||
            editBokehStyle.value != open["bokeh"] ||
            (editFocusPointX.value to editFocusPointY.value) != focus ||
            editPortraitQuick.value != open["depth"] ||
            editDepthOfField.value != open["depthOfField"] ||
            editDepthModel.value != open["depthModel"]
        if (!changed) return
        editComputationalAperture.value = open["aperture"] as? Float
        (open["bokeh"] as? BokehStyle)?.let { editBokehStyle.value = it }
        editFocusPointX.value = focus?.first as? Float
        editFocusPointY.value = focus?.second as? Float
        editPortraitQuick.value = open["depth"] as? Boolean
        editDepthOfField.value = open["depthOfField"] as? Int
        (open["depthModel"] as? DepthModel)?.let { editDepthModel.value = it }
        updateBokehPhoto()
    }

    /**
     * Light › RAW's Reset: its values back as they were when the editor opened. The caller saves them and
     * re-renders once.
     */
    fun restoreRawGroupToOpen() {
        val open = editOpenState
        (open["rawLensShading"] as? Boolean)?.let { editRawLensShadingCorrectionEnabled.value = it }
        (open["rawDro"] as? String)?.let { editRawDROMode.value = it }
        (open["rawBlackLevel"] as? Pair<*, *>)?.let { (mode, custom) ->
            (mode as? String)?.let { editRawBlackLevelMode.value = it }
            (custom as? Float)?.let { editRawCustomBlackLevel.value = it }
        }
        (open["rawWhiteLevel"] as? Pair<*, *>)?.let { (mode, custom) ->
            (mode as? String)?.let { editRawWhiteLevelMode.value = it }
            (custom as? Float)?.let { editRawCustomWhiteLevel.value = it }
        }
        (open["rawCfa"] as? String)?.let { editRawCfaCorrectionMode.value = it }
        editRawDcpId.value = open["rawDcp"] as? String
        editRawEmbeddedDngProfileId.value = open["rawEmbeddedProfile"] as? String
        (open["rawHncs"] as? List<*>)?.let { hncs ->
            editRawHncsProfileId.value = hncs.getOrNull(0) as? String
            (hncs.getOrNull(1) as? HncsRenderIntent)?.let { editRawHncsRenderIntent.value = it }
            (hncs.getOrNull(2) as? HncsFilmCurveMode)?.let { editRawHncsFilmCurveMode.value = it }
        }
        editRawBaselineLutId.value = open["rawBaseLook"] as? String
        (open["rawEngine"] as? RawRenderingEngine)?.let { editRawRenderingEngine.value = it }
        (open["rawToneMapping"] as? RawToneMappingParameters)?.let { editRawToneMappingParameters.value = it }
        (open["rawSpectralFilm"] as? List<*>)?.let { film ->
            editRawSpectralFilmStock.value = film.getOrNull(0) as? String
            editRawSpectralFilmPrint.value = film.getOrNull(1) as? String
            (film.getOrNull(2) as? SpectralFilmTuning)?.let { editRawSpectralFilmTuning.value = it }
        }
        editRawFotufilmDocument.value = open["rawFotufilm"] as? FotufilmDocument
    }

    private suspend fun updatePhotoMetadata(
        photoId: String,
        transform: (MediaMetadata) -> MediaMetadata
    ): MediaMetadata? {
        val context = getApplication<Application>()
        val current = GalleryManager.loadMetadata(context, photoId)
            ?: _photos.value.firstOrNull { it.id == photoId }?.metadata
            ?: MediaMetadata()
        val updated = transform(current)
        if (!GalleryManager.saveMetadata(context, photoId, updated)) return null
        withContext(Dispatchers.Main) {
            if (currentPhotoMetadataId == photoId) {
                currentMediaMetadata = updated
            }
            _photos.value = _photos.value.map { p ->
                if (p.id == photoId) p.copy(metadata = updated) else p
            }
            if (_latestPhoto.value?.id == photoId) {
                _latestPhoto.value = _latestPhoto.value?.copy(metadata = updated)
            }
        }
        return updated
    }

    /**
     * A blur whose GPU render has started is never cancelled: that work cannot be stopped, so a cancelled
     * render kept the GPU busy while the next one started. Changes made meanwhile ask for one more render
     * with the newest settings once it has finished. Before the render starts (loading, subject
     * detection) the blur is simply replaced by the newest settings.
     */
    private var bokehRerunRequested = false

    /**
     * The editor's GPU work runs one job at a time: the blur render and the preview render each use their own
     * GL context, and the Adreno 540 faults ("gpu fault", then every later render fails) when a blur starts
     * while a preview is still rendering.
     */
    private val editorGpu = EditorGpuLock()

    /** When the user last touched the photo or a ruler, and whether a finger is down: heavy work waits for a pause. */
    @Volatile private var interacting = false
    @Volatile private var lastInteractionAt = 0L

    fun noteEditorInteraction(active: Boolean) {
        interacting = active
        lastInteractionAt = android.os.SystemClock.uptimeMillis()
    }

    /** Waits until no finger has been on the photo or a ruler for [EDITOR_IDLE_MS], before a heavy job starts. */
    suspend fun awaitEditorPause() {
        try {
            while (interacting || android.os.SystemClock.uptimeMillis() - lastInteractionAt < EDITOR_IDLE_MS) {
                _waitingForPause.value = true
                delay(100)
            }
        } finally {
            _waitingForPause.value = false
        }
    }
    private val _waitingForPause = MutableStateFlow(false)
    /** Heavy work is held back until the user pauses (shown under the edge icons). */
    val waitingForPause = _waitingForPause.asStateFlow()
    @Volatile private var bokehRenderStarted = false

    private fun updateBokehPhoto() {
        // While editing, the blur renders small in memory (updateEditChain); Save renders it in full.
        if (deferEditWrites) return
        val running = bokehJob?.takeIf { it.isActive }
        if (running != null && bokehRenderStarted) {
            bokehRerunRequested = true
            _isBokehProcessing.value = true
            return
        }
        running?.cancel()
        startBokehRender()
    }

    /** [metadata] with the editor's Quick or Depth choice and depth of field, as Save writes them. */
    private fun withPortraitBlurEdits(metadata: MediaMetadata): MediaMetadata =
        metadata.copy(customProperties = metadata.customProperties.toMutableMap().apply {
            remove(PortraitBlurMetadata.QUICK_KEY)
            editPortraitQuick.value?.let { put(PortraitBlurMetadata.QUICK_KEY, it.toString()) }
            remove(PortraitBlurMetadata.DEPTH_OF_FIELD_KEY)
            editDepthOfField.value?.let { put(PortraitBlurMetadata.DEPTH_OF_FIELD_KEY, it.toString()) }
        })

    private fun startBokehRender() {
        val photoData = getCurrentPhoto()?.let { it.relatedPhoto ?: it }
        val aperture = editComputationalAperture.value ?: 0f
        val style = editBokehStyle.value
        val modelChange = pendingBokehModelChange?.takeIf { it.photoId == photoData?.id }
        pendingBokehModelChange = modelChange
        val depthModel = modelChange?.model ?: editDepthModel.value
        val focusPointX = editFocusPointX.value
        val focusPointY = editFocusPointY.value
        _isBokehProcessing.value = photoData != null && aperture > 0f
        bokehRerunRequested = false
        bokehRenderStarted = false
        if (photoData == null) return

        val requestedAt = SystemClock.elapsedRealtime()
        if (aperture > 0f) {
            PLog.d(TAG, "Bokeh edit requested: model=$depthModel photo=${photoData.id} aperture=$aperture")
        }
        // Publish the selected model only after its rendition is available to the preview.
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val ready = aperture <= 0f || withContext(Dispatchers.IO) {
                    val context = getApplication<Application>()
                    val metadata = GalleryManager.loadMetadata(context, photoData.id) ?: photoData.metadata ?: MediaMetadata()
                    val requested = withPortraitBlurEdits(metadata.copy(
                        computationalAperture = aperture,
                        computationalBokehStyle = style.persistedName,
                        computationalDepthModel = depthModel.persistedName,
                        focusPointX = focusPointX,
                        focusPointY = focusPointY,
                    )).keepLegacyBokehCache(metadata)
                    val cacheHit = GalleryManager.getCachedBokehFile(
                        context, photoData.id, requested, includeEdit = true, requireCurrentRender = true,
                    ) != null
                    PLog.d(TAG, "Bokeh edit cache lookup: model=$depthModel photo=${photoData.id} hit=$cacheHit")
                    cacheHit || renderEditBokeh(context, photoData, requested)
                }
                ensureActive()
                val current = getCurrentPhoto()?.let { it.relatedPhoto ?: it }
                if (!isEditing || current?.id != photoData.id) return@launch
                if (!ready) {
                    modelChange?.onFailure?.invoke()
                    return@launch
                }
                invalidatePreviewCache(photoData.id)
                val previousRefresh = photoRefreshKeys[photoData.id] ?: 0L
                photoRefreshKeys[photoData.id] = maxOf(System.currentTimeMillis(), previousRefresh + 1)
                editDepthModel.value = depthModel
                if (aperture > 0f) {
                    PLog.d(TAG, "Bokeh edit ready: model=$depthModel photo=${photoData.id} " +
                        "total=${SystemClock.elapsedRealtime() - requestedAt}ms")
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                PLog.e(TAG, "Failed to refresh bokeh for ${photoData.id}", error)
                val current = getCurrentPhoto()?.let { it.relatedPhoto ?: it }
                if (isEditing && current?.id == photoData.id) modelChange?.onFailure?.invoke()
            } finally {
                onBlurStage(null)
                val thisJob = coroutineContext[Job]
                withContext(NonCancellable + Dispatchers.Main) {
                    // A blur replaced before its render started leaves the state to its replacement.
                    if (bokehJob !== thisJob) return@withContext
                    pendingBokehModelChange = null
                    if (bokehRerunRequested) {
                        bokehRerunRequested = false
                        startBokehRender()
                    } else {
                        _isBokehProcessing.value = false
                    }
                }
            }
        }
        bokehJob = job
        job.start()
    }

    /** Renders the editor's blur of [photoData] at full size into its edit bokeh file, which Save publishes. */
    private suspend fun renderEditBokeh(context: Context, photoData: MediaData, requested: MediaMetadata): Boolean {
        val bitmap = if (requested.hasAiDenoisedBase) {
            GalleryManager.loadBitmap(context, Uri.fromFile(GalleryManager.getAiDenoiseFile(context, photoData.id)))
        } else {
            GalleryManager.loadOriginalBitmap(context, photoData.id)
        }
            ?: GalleryManager.loadBitmap(context, photoData.uri) ?: return false
        try {
            currentCoroutineContext().ensureActive()
            return editorGpu.heavy {
                val bokeh = contentRepository.depthBokehProcessor.applyHighQualityBokeh(
                    context,
                    photoData.id,
                    bitmap,
                    requested.focusPointX,
                    requested.focusPointY,
                    requested.computationalAperture ?: 0f,
                    BokehStyle.fromPersistedName(requested.computationalBokehStyle),
                    depthModel = requested.bokehDepthModel,
                    quickBlur = PortraitBlurMetadata.quickBlur(requested),
                    focalWidthScale = PortraitBlurMetadata.focalWidthScale(PortraitBlurMetadata.depthOfField(requested)),
                    onStage = ::onBlurStage,
                    onMaps = { mask, depth ->
                        // A Quick render brings no depth map: keep the one a Depth render left.
                        val previous = blurMaps.value?.takeIf { it.photoId == photoData.id }
                        blurMaps.value = BlurMaps(photoData.id, mask, depth ?: previous?.depth)
                    },
                    onRenderStart = { bokehRenderStarted = true },
                )
                if (bokeh === bitmap) return@heavy false
                try {
                    GalleryManager.saveBokehPhoto(context, photoData.id, bokeh, requested, forEdit = true)
                } finally {
                    bokeh.recycle()
                }
                true
            }
        } finally {
            bitmap.recycle()
        }
    }

    private suspend fun refreshBokehRendition(
        context: Context,
        photoId: String,
        metadata: MediaMetadata,
        fallbackUri: Uri? = null,
        forEdit: Boolean = false,
    ): Boolean {
        if ((metadata.computationalAperture ?: 0f) <= 0f) {
            GalleryManager.deleteBokehFiles(context, photoId)
            return true
        }
        val decodeStartedAt = SystemClock.elapsedRealtime()
        val denoised = if (metadata.hasAiDenoisedBase) {
            GalleryManager.loadBitmap(context, Uri.fromFile(GalleryManager.getAiDenoiseFile(context, photoId)))
        } else null
        val bitmap = denoised ?: GalleryManager.loadOriginalBitmap(context, photoId)
            ?: fallbackUri?.let { GalleryManager.loadBitmap(context, it) } ?: return false
        return try {
            currentCoroutineContext().ensureActive()
            if (forEdit) {
                PLog.d(TAG, "Bokeh edit input decoded: model=${metadata.bokehDepthModel} photo=$photoId " +
                    "size=${bitmap.width}x${bitmap.height} decode=${SystemClock.elapsedRealtime() - decodeStartedAt}ms")
            }
            GalleryManager.generateBokehPhoto(context, photoId, metadata, bitmap, forEdit)
        } finally {
            bitmap.recycle()
        }
    }

    private suspend fun refreshPastedBokeh(
        context: Context,
        photoId: String,
        metadata: MediaMetadata,
        bokehChanged: Boolean,
    ) {
        val missingBokeh = (metadata.computationalAperture ?: 0f) > 0f &&
            GalleryManager.getCachedBokehFile(context, photoId, metadata, requireCurrentRender = true) == null
        if (bokehChanged || missingBokeh) refreshBokehRendition(context, photoId, metadata)
    }

    private fun MediaMetadata.keepLegacyBokehCache(saved: MediaMetadata): MediaMetadata =
        if (saved.computationalDepthModel == null && hasSameBokehSettings(saved)) {
            copy(computationalDepthModel = null)
        } else this

    fun setAiDenoiseEnabled(enabled: Boolean) {
        _editAiDenoiseEnabled.value = enabled
    }

    /** The editor's HD preview: full size while editing instead of small copies; remembered for every photo. */
    fun setEditorHdPreview(on: Boolean) = userPreferencesRepository.updateAsync { editorHdPreview = on }

    /**
     * While the editor is open, AI denoise, the Portrait blur and JPEG noise reduction run on a copy of at most
     * [EDIT_CHAIN_EDGE] px in memory, in the order they stack (photo or RAW preview, AI denoise, blur, noise
     * reduction); each step is kept until something before it changes. Null while the photo's own files show the
     * edit, that is when none of them changed. Save runs them in full ([commitEditChain]).
     */
    val editChainBase = MutableStateFlow<Bitmap?>(null)
    /** The RAW settings [editChainBase] was developed with (null: as the editor opened). */
    var editChainRawState: Map<String, Any?>? = null
        private set
    private val _blurPending = MutableStateFlow(false)
    /** A blur is asked for and waiting for a pause or rendering: the screen shows the cheap blur meanwhile. */
    val blurPending = _blurPending.asStateFlow()
    private val _editChainBusy = MutableStateFlow(false)
    val editChainBusy = _editChainBusy.asStateFlow()
    private var editChainJob: Job? = null
    private val editChainSteps = HashMap<String, Pair<Any, Bitmap>>()

    /** The blur settings the chain's [editChainBase] was made with (null: no blur). */
    @Volatile var editChainBlurKey: List<Any?>? = null
        private set

    /** The blur settings as the editor opened, and as they are now (null: no blur). */
    fun openBlurKey(): List<Any?>? {
        val open = editOpenState
        val aperture = (open["aperture"] as? Float)?.takeIf { it > 0f } ?: return null
        val focus = open["focus"] as? Pair<*, *>
        return listOf(
            aperture, focus?.first, focus?.second, open["bokeh"], open["depth"], open["depthOfField"], open["depthModel"],
        )
    }

    fun currentBlurKey(): List<Any?>? {
        val aperture = editComputationalAperture.value?.takeIf { it > 0f } ?: return null
        return listOf(
            aperture, editFocusPointX.value, editFocusPointY.value, editBokehStyle.value, editPortraitQuick.value,
            editDepthOfField.value, editDepthModel.value,
        )
    }

    private fun noiseKey(isRaw: Boolean, luma: Float?, chroma: Float?): Pair<Float, Float>? {
        if (isRaw) return null
        val l = DenoiseStrength.clamp(luma ?: 0f)
        val c = DenoiseStrength.clamp(chroma ?: 0f)
        return (l to c).takeIf { l > 0f || c > 0f }
    }

    /**
     * Rebuilds the screen's base when [rawPreview] (the RAW's quick develop, or null), AI denoise, the blur or the
     * released JPEG noise reduction strengths change.
     */
    fun updateEditChain(
        photo: MediaData,
        rawPreview: Bitmap?,
        noiseReduction: Float,
        chromaNoiseReduction: Float,
        fullSize: Boolean = false,
        rawState: Map<String, Any?>? = null,
    ) {
        editChainJob?.cancel()
        val open = editOpenState
        val isRaw = isRawInGallery(photo.id)
        val ai = editAiDenoiseEnabled.value
        val aiOpen = open["aiDenoise"] as? Boolean ?: false
        val blur = currentBlurKey()
        val blurOpen = openBlurKey()
        val noise = noiseKey(isRaw, noiseReduction, chromaNoiseReduction)
        val noiseOpen = noiseKey(isRaw, open["noiseReduction"] as? Float, open["chromaNoiseReduction"] as? Float)
        if (rawPreview == null && ai == aiOpen && blur == blurOpen && noise == noiseOpen) {
            editChainBase.value = null
            _editChainBusy.value = false
            return
        }
        _editChainBusy.value = true
        editChainJob = viewModelScope.launch(Dispatchers.IO) {
            val chainJob = coroutineContext[Job]
            val context = getApplication<Application>()
            val iso = (currentMediaMetadata ?: photo.metadata)?.iso
            suspend fun step(name: String, key: Any, make: suspend () -> Bitmap?): Bitmap? {
                editChainSteps[name]?.takeIf { it.first == key }?.let { return it.second }
                val made = make() ?: return null
                ensureActive()
                editChainSteps[name] = key to made
                return made
            }
            // The HD preview works at full size.
            val edge = if (fullSize) Int.MAX_VALUE else EDIT_CHAIN_EDGE
            fun small(b: Bitmap): Bitmap {
                val scale = edge.toFloat() / maxOf(b.width, b.height)
                return if (scale >= 1f) b
                else Bitmap.createScaledBitmap(b, (b.width * scale).roundToInt(), (b.height * scale).roundToInt(), true)
            }
            // A step still as the photo opened, after nothing changed before it, comes from the photo's own file.
            val unchangedSoFar = rawPreview == null
            try {
                var key: Any = listOf(rawPreview ?: "photo", edge)
                var bitmap = step("source", key) {
                    rawPreview?.let(::small) ?: GalleryManager.loadOriginalBitmap(context, photo.id, edge.takeIf { !fullSize })
                } ?: return@launch
                if (ai) {
                    val fromFile = unchangedSoFar && aiOpen
                    key = listOf(key, "ai")
                    val input = bitmap
                    bitmap = step("ai", key) {
                        if (fromFile) {
                            GalleryManager.loadBitmap(context, Uri.fromFile(GalleryManager.getAiDenoiseFile(context, photo.id)), edge.takeIf { !fullSize })
                        } else {
                            awaitEditorPause()
                            _isAiDenoising.value = true
                            _aiDenoiseProgress.value = 0f
                            try {
                                // The GPU is taken per tile (about 1.6 s each), so the screen's preview renders get
                                // in between instead of waiting the whole run; runBlocking keeps the thread-bound
                                // model on this thread. A newer chain stops this one between tiles.
                                com.hinnka.mycamera.ml.AiDenoiser.denoise(
                                    context, input,
                                    onProgress = { chainJob?.ensureActive(); _aiDenoiseProgress.value = it },
                                    gpuTurn = { turn -> runBlocking { editorGpu.heavy { turn() } } },
                                )
                            } finally {
                                _isAiDenoising.value = false
                            }
                        }
                    } ?: return@launch
                }
                if (blur != null) {
                    val fromFile = unchangedSoFar && ai == aiOpen && blur == blurOpen
                    key = listOf(key, blur)
                    val input = bitmap
                    bitmap = step("blur", key) {
                        if (fromFile) {
                            val saved = currentMediaMetadata ?: photo.metadata ?: MediaMetadata()
                            GalleryManager.getCachedBokehFile(context, photo.id, saved)?.let { file ->
                                GalleryManager.loadBitmap(context, Uri.fromFile(file), edge.takeIf { !fullSize })
                            }
                        } else {
                            _blurPending.value = true
                            try {
                                awaitEditorPause()
                                _isBokehProcessing.value = true
                                editorGpu.heavy {
                                    contentRepository.depthBokehProcessor.applyHighQualityBokeh(
                                        context, photo.id, input,
                                        editFocusPointX.value, editFocusPointY.value, blur[0] as Float, editBokehStyle.value,
                                        depthModel = editDepthModel.value,
                                        quickBlur = editPortraitQuick.value,
                                        focalWidthScale = PortraitBlurMetadata.focalWidthScale(editDepthOfField.value),
                                        onStage = ::onBlurStage,
                                        onMaps = { mask, depth ->
                                            val previous = blurMaps.value?.takeIf { it.photoId == photo.id }
                                            blurMaps.value = BlurMaps(photo.id, mask, depth ?: previous?.depth)
                                        },
                                        onRenderStart = {},
                                        photoLongEdge = (currentMediaMetadata ?: photo.metadata)
                                            ?.let { maxOf(it.width, it.height) }?.takeIf { it > 0 }
                                            ?: maxOf(photo.width, photo.height).takeIf { it > 0 },
                                        // A newer blur (another aperture, focus...) stops this one between bands.
                                        isCancelled = { chainJob?.isCancelled == true },
                                    )
                                }
                            } finally {
                                onBlurStage(null)
                                _isBokehProcessing.value = false
                                _blurPending.value = false
                            }
                        }
                    } ?: return@launch
                }
                if (noise != null) {
                    key = listOf(key, noise)
                    val input = bitmap
                    bitmap = step("noise", key) {
                        awaitEditorPause()
                        _isPhotonDenoising.value = true
                        try {
                            editorGpu.heavy {
                                contentRepository.photoProcessor.denoiseBitmap(input, noise.first, noise.second, iso)
                            }
                        } finally {
                            _isPhotonDenoising.value = false
                        }
                    } ?: return@launch
                }
                ensureActive()
                editChainBlurKey = blur
                editChainRawState = rawState
                editChainBase.value = bitmap
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PLog.e(TAG, "Edit preview chain failed", e)
            } finally {
                if (editChainJob === coroutineContext[Job]) _editChainBusy.value = false
            }
        }
    }

    /**
     * Save: AI denoise, the blur and JPEG noise reduction at full size, writing their files, for whatever changed
     * since the editor opened or sits after a change ([sourceChanged]: the RAW was developed again). Then [onDone].
     */
    fun commitEditChain(photo: MediaData, sourceChanged: Boolean, onDone: (Boolean) -> Unit) {
        val previewJob = editChainJob
        previewJob?.cancel()
        val open = editOpenState
        val isRaw = isRawInGallery(photo.id)
        val ai = editAiDenoiseEnabled.value
        val aiOpen = open["aiDenoise"] as? Boolean ?: false
        val aiChanged = ai != aiOpen || (ai && sourceChanged)
        val blurChanged = currentBlurKey() != openBlurKey() || sourceChanged || aiChanged
        val noise = noiseKey(isRaw, editNoiseReduction.value, editChromaNoiseReduction.value)
        val noiseOpen = noiseKey(isRaw, open["noiseReduction"] as? Float, open["chromaNoiseReduction"] as? Float)
        val noiseChanged = noise != null && (noise != noiseOpen || blurChanged)
        deferEditWrites = false
        viewModelScope.launch {
            // A preview step still on the GPU finishes first: it can't stop halfway.
            previewJob?.join()
            suspend fun await(run: ((Boolean) -> Unit) -> Unit): Boolean =
                kotlinx.coroutines.suspendCancellableCoroutine { c -> run { ok -> if (c.isActive) c.resume(ok) {} } }
            val ok = when {
                aiChanged && ai -> await { done -> applyAiDenoise(photo, done) }
                aiChanged -> await { done -> resetAiDenoise(photo, done) }
                else -> true
            }
            if (!ok) {
                deferEditWrites = true
                onDone(false)
                return@launch
            }
            // AI denoise starts the blur itself when it ends; otherwise a changed blur starts here.
            if (blurChanged && !aiChanged) updateBokehPhoto()
            while (bokehJob?.isActive == true) bokehJob?.join()
            if (noiseChanged) {
                refreshPhotonDenoiseBase(photo)
                photonDenoiseBaseJob?.join()
            }
            onDone(true)
        }
    }

    /** Puts the switch back to whether a denoised base is saved (after a cancel or failure). */
    fun revertAiDenoiseEnabled() {
        _editAiDenoiseEnabled.value = aiDenoiseApplied
    }

    fun applyAiDenoise(photo: MediaData, onComplete: (Boolean) -> Unit) {
        if (_isAiDenoising.value) return
        if (!requireEditPurchase()) {
            revertAiDenoiseEnabled()
            return
        }
        _isAiDenoising.value = true
        _aiDenoiseProgress.value = 0f

        viewModelScope.launch(Dispatchers.IO) {
            val context = getApplication<Application>()
            try {
                // Color noise is reduced before AI denoise (FFDNet keeps large color blotches);
                // luma noise reduction, if any, runs on the AI output (see buildPhotonDenoiseBase).
                val inputMetadata = GalleryManager.loadMetadata(context, photo.id)
                    ?: currentMediaMetadata ?: photo.metadata ?: MediaMetadata()
                val bitmap = contentRepository.photoProcessor.renderAiDenoiseInput(
                    context, photo.id, inputMetadata, editChromaNoiseReduction.value
                ) { GalleryManager.loadBitmap(context, photo.uri) }
                if (bitmap == null) {
                    _isAiDenoising.value = false
                    withContext(Dispatchers.Main) { onComplete(false) }
                    return@launch
                }

                // Runs on this IO thread without suspending: the GPU model is thread-bound. One editor GPU job
                // at a time.
                val denoised = try {
                    editorGpu.heavy {
                        com.hinnka.mycamera.ml.AiDenoiser.denoise(context, bitmap, onProgress = { p ->
                            _aiDenoiseProgress.value = p
                        })
                    }
                } finally {
                    bitmap.recycle()
                }

                val file = GalleryManager.getAiDenoiseFile(context, photo.id)
                FileOutputStream(file).use { outputStream ->
                    denoised.compress(Bitmap.CompressFormat.JPEG, 95, outputStream)
                }
                
                // Update metadata to mark that we have an AI denoised base
                val updatedMetadata = GalleryManager.updateMetadata(context, photo.id) { current ->
                    current.copy(
                        hasAiDenoisedBase = true,
                        aiDenoiseStrength = 1.0f
                    )
                } ?: run {
                    _isAiDenoising.value = false
                    withContext(Dispatchers.Main) { onComplete(false) }
                    return@launch
                }
                currentMediaMetadata = updatedMetadata
                
                val updatedPhotos = _photos.value.map { p ->
                    if (p.id == photo.id) p.copy(metadata = updatedMetadata) else p
                }
                _photos.value = updatedPhotos
                if (_latestPhoto.value?.id == photo.id) {
                    _latestPhoto.value = _latestPhoto.value?.copy(metadata = updatedMetadata)
                }
                
                buildPhotonDenoiseBase(context, photo.id, updatedMetadata)
                photoRefreshKeys[photo.id] = System.currentTimeMillis()
                invalidatePreviewCache(photo.id)
                
                // Clear and rebuild HDR cache so the user sees the new denoised image in HDR view
                GalleryManager.deleteDetailHdrFile(context, photo.id)
                GalleryManager.queueDetailHdrCacheBuild(
                    context = context,
                    photoId = photo.id,
                    metadata = updatedMetadata,
                    sharpening = updatedMetadata.sharpening ?: 0f,
                    noiseReduction = updatedMetadata.noiseReduction ?: 0f,
                    chromaNoiseReduction = updatedMetadata.chromaNoiseReduction ?: 0f
                )
                GalleryManager.updateThumbnail(
                    context = context,
                    photoId = photo.id,
                    photoProcessor = contentRepository.photoProcessor,
                    metadata = updatedMetadata
                )

                _isAiDenoising.value = false
                aiDenoiseApplied = true
                withContext(Dispatchers.Main) {
                    // The blur now starts from the denoised photo, with the settings being edited.
                    updateBokehPhoto()
                    onComplete(true)
                }
            } catch (e: Exception) {
                PLog.e(TAG, "Failed to apply AI denoise", e)
                _isAiDenoising.value = false
                withContext(Dispatchers.Main) { onComplete(false) }
            }
        }
    }

    fun resetAiDenoise(photo: MediaData, onComplete: (Boolean) -> Unit = {}) {
        if (_isAiDenoising.value) return
        _isAiDenoising.value = true

        viewModelScope.launch(Dispatchers.IO) {
            val context = getApplication<Application>()
            try {
                GalleryManager.getAiDenoiseFile(context, photo.id).takeIf { it.exists() }?.delete()
                val updatedMetadata = updatePhotoMetadata(photo.id) {
                    it.copy(hasAiDenoisedBase = false, aiDenoiseStrength = 0.0f)
                } ?: run {
                    _isAiDenoising.value = false
                    withContext(Dispatchers.Main) { onComplete(false) }
                    return@launch
                }

                // The blur starts again from the original photo, with the settings being edited.
                withContext(Dispatchers.Main) { updateBokehPhoto() }

                if (!isRawInGallery(photo.id)) buildPhotonDenoiseBase(context, photo.id, updatedMetadata)
                GalleryManager.deleteDetailHdrFile(context, photo.id)
                if (updatedMetadata.manualHdrEffectEnabled) {
                    GalleryManager.queueDetailHdrCacheBuild(
                        context = context,
                        photoId = photo.id,
                        metadata = updatedMetadata,
                        sharpening = updatedMetadata.sharpening ?: 0f,
                        noiseReduction = updatedMetadata.noiseReduction ?: 0f,
                        chromaNoiseReduction = updatedMetadata.chromaNoiseReduction ?: 0f
                    )
                }
                GalleryManager.updateThumbnail(
                    context = context,
                    photoId = photo.id,
                    photoProcessor = contentRepository.photoProcessor,
                    metadata = updatedMetadata
                )
                invalidatePreviewCache(photo.id)
                photoRefreshKeys[photo.id] = System.currentTimeMillis()
                _isAiDenoising.value = false
                aiDenoiseApplied = false
                withContext(Dispatchers.Main) { onComplete(true) }
            } catch (e: Exception) {
                PLog.e(TAG, "Failed to reset AI denoise", e)
                _isAiDenoising.value = false
                withContext(Dispatchers.Main) { onComplete(false) }
            }
        }
    }

    // 最新照片（用于相机界面显示入口）
    private val _latestPhoto = MutableStateFlow<MediaData?>(null)
    val latestPhoto: StateFlow<MediaData?> = _latestPhoto.asStateFlow()

    // 待删除的照片（用于 Activity Result 回调）
    var pendingDeletePhoto: MediaData? by mutableStateOf(null)
        private set

    // 删除请求的 PendingIntent（用于启动系统删除对话框）
    var deletePendingIntent: android.app.PendingIntent? by mutableStateOf(null)
        private set

    // 批量删除相关状态
    private var pendingDeletePhotos: List<MediaData> = emptyList()
    var batchDeletePendingIntent: android.app.PendingIntent? by mutableStateOf(null)
        private set

    init {
        // 检查系统相册权限
        StartupTrace.measure("GalleryViewModel.checkGalleryPermission") {
            checkGalleryPermission()
        }

        refreshLatestPhoto()
        viewModelScope.launch {
            GalleryManager.processingPhotos.collect { pending ->
                val finishedIds = _processingPhotos.value.keys - pending.keys
                val displayReadyIds = pending.filter { (id, photo) ->
                    photo.isDisplayReady && _processingPhotos.value[id]?.isDisplayReady != true
                }.keys
                (finishedIds + displayReadyIds).forEach { id ->
                    invalidatePreviewCache(id)
                    photoRefreshKeys[id] = System.currentTimeMillis()
                    if (currentPhotoMetadataId == id) currentPhotoMetadataId = null
                }
                mergeProcessingPhotos()
                if (finishedIds.isNotEmpty()) {
                    loadPhotos()
                    currentPhotos.first { selectedTab != GalleryTab.PHOTON || it == _photos.value }
                }
                // Keep the preview visible until the same ID has its final file and metadata.
                _processingPhotos.update { (it - finishedIds) + GalleryManager.processingPhotos.value }
                if (finishedIds.isNotEmpty() || displayReadyIds.isNotEmpty()) loadCurrentPhotoMetadata()
            }
        }
        viewModelScope.launch {
            StartupGate.await()
            loadPhotos()
        }

        viewModelScope.launch {
            GalleryManager.detailHdrReadyEvents.collect { photoId ->
                invalidatePreviewCache(photoId)
                photoRefreshKeys[photoId] = System.currentTimeMillis()
                PLog.d(TAG, "detail HDR ready, refreshed photo: $photoId")
            }
        }

        viewModelScope.launch {
            GalleryManager.photoLibraryChangedEvents.collect {
                PLog.d(TAG, "photo library changed, reload photon photos")
                loadPhotos()
            }
        }

        viewModelScope.launch {
            GalleryManager.photoThumbnailUpdatedEvents.collect { photoId ->
                invalidateGridThumbnailCache(photoId)
                photoRefreshKeys[photoId] = System.currentTimeMillis()
                PLog.d(TAG, "thumbnail updated, refreshed photo thumbnail: $photoId")
            }
        }

        viewModelScope.launch {
            GalleryManager.preparedPhotoThumbnailEvents.collect { photoId ->
                preparedPhotoThumbnailRefreshKeys[photoId] = System.currentTimeMillis()
                PLog.d(TAG, "prepared thumbnail ready for camera entry: $photoId")
            }
        }

        viewModelScope.launch {
            GalleryManager.photoMetadataUpdatedEvents.collect { update ->
                applyPhotoMetadataUpdateToMemory(update.photoId, update.metadata)
            }
        }

        // 订阅 ContentRepository 的 StateFlow，结合用户自定义排序
        viewModelScope.launch {
            contentRepository.availableLuts.combine(
                userPreferencesRepository.userPreferences.map { it.filterOrder }
            ) { luts, order ->
                sortLutsByUserOrder(luts, order)
            }.collect { sortedLuts ->
                availableLuts = sortedLuts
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
                availableFrames = sortedFrames
            }
        }

        viewModelScope.launch {
            contentRepository.availableDcps.collect { dcps ->
                availableDcps = dcps.sortedBy { it.getName() }
            }
        }

        StartupTrace.mark("GalleryViewModel.init end")
    }

    /**
     * 加载当前选中的 Tab 内容
     */
    suspend fun loadCurrentTabData() {
        when (selectedTab) {
            GalleryTab.SYSTEM -> loadSystemPhotos(reset = true)
            GalleryTab.PHOTON -> loadPhotos(reset = true)
        }
    }

    suspend fun loadCurrentTabMore() {
        // 当前相册列表使用全量加载，底部触发不再追加分页数据。
        hasMoreSystemPhotos = false
        hasMorePhotonPhotos = false
    }

    /**
     * 切换 Tab
     */
    suspend fun selectTab(tab: GalleryTab) {
        if (selectedTab != tab) {
            galleryScrollTarget = null
            selectedTab = tab
            loadCurrentTabData()
        }
    }

    /**
     * 检查并更新权限状态
     */
    fun checkGalleryPermission() {
        val context = getApplication<Application>()
        hasGalleryPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES) == android.content.pm.PackageManager.PERMISSION_GRANTED &&
                context.checkSelfPermission(android.Manifest.permission.READ_MEDIA_VIDEO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } else {
            context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (hasGalleryPermission && selectedTab == GalleryTab.SYSTEM && _systemPhotos.value.isEmpty()) {
            viewModelScope.launch {
                loadSystemPhotos(reset = true)
            }
        }
    }

    /**
     * 加载系统照片
     */
    suspend fun loadSystemPhotos(reset: Boolean = false) {
        if (!hasGalleryPermission || !reset) return
        loadSystemPhotosInternal()
    }

    private suspend fun loadSystemPhotosInternal() {
        try {
            if (_systemPhotos.value.isEmpty()) {
                _isLoading.value = true
            }
            systemOffset = 0
            hasMoreSystemPhotos = false

            val newPhotos = repository.getAllSystemPhotos()
            // Known before the tiles bind: the grid reads them only on bind.
            updateRawPhotoStates(newPhotos)
            _systemPhotos.value = newPhotos
            systemOffset = newPhotos.size
            hasMoreSystemPhotos = false
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            PLog.e(TAG, "Failed to load system photos", e)
        } finally {
            _isLoading.value = false
            _isSystemLoadingMore.value = false
        }
    }

    /**
     * 加载照片列表
     */
    suspend fun loadPhotos(reset: Boolean = true) {
        if (!reset) return
        loadPhotosInternal()
    }

    private suspend fun loadPhotosInternal() {
        try {
            if (_photos.value.isEmpty()) _isLoading.value = true
            photonOffset = 0
            hasMorePhotonPhotos = false

            val newList = repository.getPhotosSync()
            val currentMap = _photos.value.associateBy { it.id }

            // 保留运行时状态和已加载的复杂 metadata，同时刷新列表基础信息。
            val mergedList = newList.map { fresh ->
                currentMap[fresh.id]?.let { existing ->
                    existing.copy(
                        uri = fresh.uri,
                        thumbnailUri = fresh.thumbnailUri,
                        displayName = fresh.displayName,
                        dateAdded = fresh.dateAdded,
                        size = fresh.size,
                        width = fresh.width,
                        height = fresh.height,
                        mediaType = fresh.mediaType,
                        mimeType = fresh.mimeType,
                        durationMs = fresh.durationMs,
                        sourceUri = fresh.sourceUri,
                        isMotionPhoto = fresh.isMotionPhoto,
                        isBurstPhoto = fresh.isBurstPhoto,
                        metadata = fresh.metadata ?: existing.metadata,
                        relatedPhoto = fresh.relatedPhoto
                    )
                } ?: fresh
            }
            val currentId = getCurrentPhoto()?.id
            updateRawPhotoStates(mergedList)
            _photos.value = mergedList
            mergeProcessingPhotos(currentId)
            photonOffset = mergedList.size
            hasMorePhotonPhotos = false
            _latestPhoto.value = _photos.value.firstOrNull()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            PLog.e(TAG, "Failed to load photos", e)
        } finally {
            _isLoading.value = false
            _isPhotonLoadingMore.value = false
        }
    }

    private fun mergeProcessingPhotos(currentId: String? = getCurrentPhoto()?.id) {
        _processingPhotos.update { it + GalleryManager.processingPhotos.value }
        _photos.value = (_photos.value.associateBy { it.id } +
            GalleryManager.processingPhotos.value.mapValues { it.value.photo })
            .values.sortedByDescending { it.dateAdded }
        _latestPhoto.value = _photos.value.firstOrNull()
        if (selectedTab == GalleryTab.PHOTON && currentId != null) {
            _photos.value.indexOfFirst { it.id == currentId }.takeIf { it >= 0 }?.let {
                currentPhotoIndex = it
            }
        }
    }

    private fun removePhotonPhotosFromState(photoIds: Set<String>) {
        if (photoIds.isEmpty()) return
        _photos.update { current -> current.filterNot { it.id in photoIds } }
        selectedPhotos.removeAll { it.id in photoIds }
        rawPhotoStates = rawPhotoStates - photoIds
        photoIds.forEach(::invalidateGridThumbnailCache)
        _latestPhoto.value = _photos.value.firstOrNull()
        if (currentPhotoIndex >= _photos.value.size) {
            currentPhotoIndex = (_photos.value.size - 1).coerceAtLeast(0)
        }
    }

    private fun removeSystemPhotosFromState(photoIds: Set<String>) {
        if (photoIds.isEmpty()) return
        _systemPhotos.update { current -> current.filterNot { it.id in photoIds } }
        selectedPhotos.removeAll { it.id in photoIds }
        if (currentPhotoIndex >= currentPhotos.value.size) {
            currentPhotoIndex = (currentPhotos.value.size - 1).coerceAtLeast(0)
        }
    }

    /** Both tabs share the map (ids differ), so the grid's RAW tag follows the viewer's rule without a read on bind. */
    private suspend fun updateRawPhotoStates(photos: List<MediaData>) {
        val context = getApplication<Application>()
        rawPhotoStatesMutex.withLock {
            val states = withContext(Dispatchers.IO) {
                buildMap {
                    photos.forEach { photo ->
                        if (!photo.isImage) return@forEach
                        when {
                            GalleryManager.getDngFile(context, photo.id).isFile -> put(photo.id, RawPhotoState.DNG_AVAILABLE)
                            GalleryManager.isDeferredRawDngPending(photo.id) -> put(photo.id, RawPhotoState.WRITING_DNG)
                            isRawMedia(photo) -> put(photo.id, RawPhotoState.RAW_LIKE)
                        }
                    }
                }
            }
            rawPhotoStates = rawPhotoStates - photos.map { it.id }.toSet() + states
        }
    }

    fun isRawInGallery(photoId: String): Boolean {
        return photoId in rawPhotoStates
    }

    fun getPreparedPhotoThumbnailRefreshKey(photoId: String): Long {
        return preparedPhotoThumbnailRefreshKeys[photoId] ?: 0L
    }

    /** On-device aesthetic scores by [aestheticScoreKey], computed from the grid thumbnails. */
    val aestheticScores: StateFlow<Map<String, Float>> = AestheticScoreRepository.observe(application)

    fun aestheticScoreKey(photo: MediaData): String = AestheticScoreRepository.keyOf(photo)

    /** Queues [photo] for background scoring; already-current scores are not recomputed. */
    fun requestAestheticScore(photo: MediaData) {
        AestheticScoreRepository.request(getApplication(), photo) { getGridThumbnailBitmap(photo) }
    }

    fun cancelAestheticScore(photo: MediaData) = AestheticScoreRepository.cancel(photo)

    /** The current score of [photo], computed ahead of queued photos when needed; null on failure. */
    suspend fun scoreAesthetic(photo: MediaData): Float? =
        AestheticScoreRepository.score(getApplication(), photo) { getGridThumbnailBitmap(photo) }

    suspend fun getGridThumbnailBitmap(photo: MediaData): Bitmap? {
        val refreshKey = photoRefreshKeys[photo.id] ?: 0L
        val cacheKey = "${photo.id}_${photo.thumbnailUri}_$refreshKey"
        gridThumbnailCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return it }

        return gridThumbnailSemaphore.withPermit {
            gridThumbnailCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return@withPermit it }

            withContext(Dispatchers.IO) {
                loadThumbnail(photo)
            }?.also { bitmap ->
                gridThumbnailCache.put(cacheKey, bitmap)
            }
        }
    }

    /**
     * 刷新最新照片
     */
    fun refreshLatestPhoto() {
        viewModelScope.launch {
            val photo = repository.getLatestPhoto()
            photo?.let { latest ->
                _latestPhoto.value = latest
                _photos.update { current ->
                    if (current.none { existing -> existing.id == latest.id }) {
                        listOf(latest) + current
                    } else {
                        current.map { existing -> if (existing.id == latest.id) latest else existing }
                    }
                }
                if (!isEditing && currentPhotoMetadataId == latest.id && latest.metadata != null) {
                    applyMetadataToEditState(latest.metadata)
                }
            }
            if (!_isInitialized.value) {
                _isInitialized.value = true
                StartupTrace.mark("GalleryViewModel.isInitialized set to true")
            }
        }
    }

    private fun applyPhotoMetadataUpdateToMemory(photoId: String, metadata: MediaMetadata) {
        _photos.update { current ->
            current.map { photo ->
                if (photo.id == photoId) photo.withMetadataSnapshot(metadata) else photo
            }
        }
        _latestPhoto.update { latest ->
            if (latest?.id == photoId) latest.withMetadataSnapshot(metadata) else latest
        }

        val isCurrentPhoto = getCurrentPhoto()?.id == photoId
        if (!isCurrentPhoto) return

        val previousMetadata = currentMediaMetadata
        val canRefreshRawDevelopState = rawDevelopEditStateMatches(previousMetadata)
        currentPhotoMetadataId = photoId
        currentMediaMetadata = metadata

        if (!isEditing) {
            applyMetadataToEditState(metadata)
        } else if (canRefreshRawDevelopState) {
            applyRawDevelopMetadataToEditState(metadata)
        }
    }

    private fun rawDevelopEditStateMatches(metadata: MediaMetadata?): Boolean {
        if (metadata == null) return false
        return editRawExposureCompensation.value == (metadata.rawExposureCompensation ?: 0f) &&
            editRawHighlightsAdjustment.value == (metadata.rawHighlightsAdjustment ?: 0f) &&
            editRawShadowsAdjustment.value == (metadata.rawShadowsAdjustment ?: 0f) &&
            editRawLensShadingCorrectionEnabled.value == resolveRawLensShadingCorrectionForEdit(metadata) &&
            editRawToneMappingParameters.value == metadata.rawToneMappingParameters
    }

    private fun resolveRawLensShadingCorrectionForEdit(metadata: MediaMetadata?): Boolean {
        return metadata?.rawLensShadingCorrectionEnabled
            ?: if (metadata?.isImported == true) true else userPreferencesRepository.current.rawLensShadingCorrectionEnabled
    }

    /**
     * 导入从系统相册分享的照片
     */
    fun importSharedImage(uri: Uri, onSuccess: (String) -> Unit = {}) {
        viewModelScope.launch {
            val context = getApplication<Application>()
            val photoId = GalleryManager.importPhoto(context, uri, null)
            if (photoId != null) {
                loadPhotos()
                selectedTab = GalleryTab.PHOTON
                setCurrentPhotoById(photoId)
                onSuccess(photoId)
            }
        }
    }

    /**
     * 批量导入从系统相册分享的照片
     */
    fun importSharedImages(uris: List<Uri>) {
        viewModelScope.launch {
            val context = getApplication<Application>()
            var lastPhotoId: String? = null
            uris.forEach { uri ->
                val id = GalleryManager.importPhoto(context, uri, null)
                if (id != null) lastPhotoId = id
            }
            if (lastPhotoId != null) {
                loadPhotos()
                selectedTab = GalleryTab.PHOTON
                setCurrentPhotoById(lastPhotoId)
            }
        }
    }

    fun openExternalGalleryContent(
        uri: Uri,
        onSuccess: (GalleryTab, String) -> Unit,
        onFallback: () -> Unit = {}
    ) {
        viewModelScope.launch {
            val context = getApplication<Application>()
            PLog.d(TAG, "Open external gallery content: $uri")

            loadPhotos(reset = true)
            findPhotonPhotoBySourceUri(uri)?.let { existing ->
                selectedTab = GalleryTab.PHOTON
                setCurrentPhotoById(existing.id)
                onSuccess(GalleryTab.PHOTON, existing.id)
                return@launch
            }

            val systemMedia = repository.getSystemMediaByUri(uri)
            if (systemMedia != null) {
                selectedTab = GalleryTab.SYSTEM
                upsertSystemMedia(systemMedia)
                setCurrentSystemPhotoById(systemMedia.id)
                onSuccess(GalleryTab.SYSTEM, systemMedia.id)

                if (hasGalleryPermission && _systemPhotos.value.size <= 1) {
                    loadSystemPhotos(reset = true)
                    setCurrentSystemPhotoById(systemMedia.id)
                }
                return@launch
            }

            val importedPhotoId = GalleryManager.importPhoto(context, uri, null)
            if (importedPhotoId != null) {
                loadPhotos(reset = true)
                selectedTab = GalleryTab.PHOTON
                setCurrentPhotoById(importedPhotoId)
                onSuccess(GalleryTab.PHOTON, importedPhotoId)
            } else {
                PLog.w(TAG, "Unable to open or import external gallery content: $uri")
                onFallback()
            }
        }
    }

    private fun upsertSystemMedia(media: MediaData) {
        _systemPhotos.update { current ->
            val existing = current.firstOrNull { it.id == media.id }
            val updatedMedia = if (existing != null) {
                media.copy(
                    metadata = media.metadata ?: existing.metadata,
                    relatedPhoto = existing.relatedPhoto
                )
            } else {
                media
            }
            (listOf(updatedMedia) + current.filterNot { it.id == media.id })
                .sortedByDescending { it.dateAdded }
        }
    }

    private fun linkSystemPhotoToPhoton(systemPhotoId: String, photonPhoto: MediaData) {
        _systemPhotos.update { current ->
            current.map { systemPhoto ->
                if (systemPhoto.id == systemPhotoId) {
                    systemPhoto.copy(relatedPhoto = photonPhoto)
                } else {
                    systemPhoto
                }
            }
        }
    }

    private fun setCurrentSystemPhotoById(id: String) {
        val index = _systemPhotos.value.indexOfFirst { it.id == id }
        if (index != -1) {
            currentPhotoIndex = index
        }
    }

    private fun findPhotonPhotoBySourceUri(uri: Uri): MediaData? {
        val uriString = uri.toString()
        return _photos.value.firstOrNull { photo ->
            photo.sourceUri?.toString() == uriString ||
                photo.metadata?.sourceUri == uriString ||
                photo.metadata?.exportedUris?.contains(uriString) == true
        }
    }

    private fun loadSystemPhotoMetadataForEdit(photo: MediaData): MediaMetadata {
        val context = getApplication<Application>()
        return photo.relatedPhoto?.metadata
            ?: photo.metadata
            ?: runBlocking {
                withContext(Dispatchers.IO) {
                    val uriMetadata = MediaMetadata.fromUri(context, photo.uri)
                    uriMetadata.copy(
                        sourceUri = photo.uri.toString(),
                        mediaType = photo.mediaType,
                        width = photo.width.takeIf { it > 0 } ?: uriMetadata.width,
                        height = photo.height.takeIf { it > 0 } ?: uriMetadata.height,
                        mimeType = photo.mimeType ?: uriMetadata.mimeType,
                        durationMs = photo.durationMs
                    )
                }
            }.also { metadata ->
                photo.metadata = metadata
                _systemPhotos.update { current ->
                    current.map { if (it.id == photo.id) it.withMetadataSnapshot(metadata) else it }
                }
            }
    }

    /**
     * 加载当前照片的元数据
     */
    fun loadCurrentPhotoMetadata() {
        val photo = getCurrentPhoto() ?: return
        processingPhotos.value[photo.id]?.let { pending ->
            applyMetadataToEditState(pending.photo.metadata)
            // The complete metadata will be loaded after processing finishes.
            currentPhotoMetadataId = null
            return
        }

        // Photon 列表只携带轻量 metadata；只有 currentMediaMetadata 才代表详情所需完整 metadata 已加载。
        if (!isEditing && currentPhotoMetadataId == photo.id && currentMediaMetadata != null) {
            return
        }

        if (selectedTab == GalleryTab.SYSTEM) {
            photo.relatedPhoto?.metadata?.let { m ->
                currentPhotoMetadataId = photo.id
                applyMetadataToEditState(m)
                return
            }
            photo.metadata?.let { m ->
                currentPhotoMetadataId = photo.id
                applyMetadataToEditState(m)
                return
            }
        }

        viewModelScope.launch {
            val context = getApplication<Application>()

            // 在 IO 线程加载元数据
            val metadata = withContext(Dispatchers.IO) {
                if (selectedTab == GalleryTab.SYSTEM) {
                    MediaMetadata.fromUri(context, photo.uri)
                } else {
                    GalleryManager.loadMetadata(context, photo.id)
                }
            }

            // 在主线程更新状态
            applyMetadataToEditState(metadata)

            // 缓存到列表，避免下次滑动到这张图时重复加载
            if (metadata != null) {
                if (selectedTab == GalleryTab.SYSTEM) {
                    _systemPhotos.update { current ->
                        current.map { if (it.id == photo.id) it.withMetadataSnapshot(metadata) else it }
                    }
                } else {
                    _photos.update { current ->
                        current.map { if (it.id == photo.id) it.withMetadataSnapshot(metadata) else it }
                    }
                }
            }
        }
    }

    private fun MediaData.withMetadataSnapshot(metadata: MediaMetadata): MediaData {
        val resolvedWidth = metadata.width.takeIf { it > 0 } ?: width
        val resolvedHeight = metadata.height.takeIf { it > 0 } ?: height
        return copy(
            width = resolvedWidth,
            height = resolvedHeight,
            metadata = metadata
        )
    }

    private fun MediaData.isRawLikeMedia(): Boolean =
        isImage && GalleryRawSource.isImportable(displayName, mimeType)

    private fun restoreCropEditState(photo: MediaData?, metadata: MediaMetadata?) {
        if (metadata == null) {
            editCropRect.value = null
            editCropAspectOption.value = CropAspectOption.Original
            return
        }

        val baseWidth = metadata.width.takeIf { it > 0 } ?: photo?.width ?: 0
        val baseHeight = metadata.height.takeIf { it > 0 } ?: photo?.height ?: 0
        val (cw, ch) = PostEditGeometry.editedDimensions(
            baseWidth,
            baseHeight,
            metadata.postRotationDegrees,
            metadata.postStraightenDegrees
        )
        if (metadata.postCropRegion != null && cw > 0 && ch > 0) {
            val cropRect = RectF(
                metadata.postCropRegion.left.toFloat() / cw,
                metadata.postCropRegion.top.toFloat() / ch,
                metadata.postCropRegion.right.toFloat() / cw,
                metadata.postCropRegion.bottom.toFloat() / ch
            )
            editCropRect.value = normalizeEditCropRect(cropRect).also { normalized ->
                if (normalized != cropRect) {
                    PLog.w(TAG, "Normalized invalid crop edit state for ${photo?.id}: $cropRect -> $normalized")
                }
            }

            val (rw, rh) = PostEditGeometry.rotatedDimensions(baseWidth, baseHeight, metadata.postRotationDegrees)
            editCropAspectOption.value = cropOptionFor(editCropRect.value, cw, ch, rw.toFloat() / rh.coerceAtLeast(1))
        } else {
            editCropRect.value = null
            editCropAspectOption.value = CropAspectOption.Original
        }
    }

    private fun applyMetadataToEditState(metadata: MediaMetadata?) {
        val photo = getCurrentPhoto()
        currentPhotoMetadataId = photo?.id
        currentMediaMetadata = metadata
        metadata?.let { m ->
            editFrameId.value = m.frameId
            editSharpening.value = m.sharpening ?: 0f
            editNoiseReduction.value = DenoiseStrength.clamp(m.noiseReduction)
            editChromaNoiseReduction.value = DenoiseStrength.clamp(m.chromaNoiseReduction)
            photo?.let {
                photonDenoiseEditStrengths[it.id] = editNoiseReduction.value to editChromaNoiseReduction.value
            }
            editRawExposureCompensation.value = m.rawExposureCompensation ?: 0f
            editRawHighlightsAdjustment.value = m.rawHighlightsAdjustment ?: 0f
            editRawShadowsAdjustment.value = m.rawShadowsAdjustment ?: 0f
            editRawBlackPointCorrection.value = m.rawBlackPointCorrection ?: 0f
            editRawWhitePointCorrection.value = m.rawWhitePointCorrection ?: 0f
            editRawLensShadingCorrectionEnabled.value = resolveRawLensShadingCorrectionForEdit(m)
            editRawBlackLevelMode.value = m.rawBlackLevelMode ?: RawCfaCorrection.MODE_DEFAULT
            editRawCustomBlackLevel.value = m.rawCustomBlackLevel ?: 0f
            editRawWhiteLevelMode.value = m.rawWhiteLevelMode ?: RawWhiteLevelCorrection.MODE_DEFAULT
            editRawCustomWhiteLevel.value = m.rawCustomWhiteLevel ?: 0f
            editRawCfaCorrectionMode.value = m.rawCfaCorrectionMode ?: RawCfaCorrection.MODE_DEFAULT
            editRawDcpId.value = m.rawDcpId
            editRawEmbeddedDngProfileId.value = m.rawEmbeddedDngProfileId
            editRawHncsProfileId.value = HncsProfileManager.DEFAULT_PROFILE_ID
            editRawHncsRenderIntent.value = HncsRenderIntent.Standard
            editRawHncsFilmCurveMode.value = m.rawHncsFilmCurveMode
            editRawRenderingEngine.value = m.rawRenderingEngine
            editRawToneMappingParameters.value = m.rawToneMappingParameters
            editRawSpectralFilmStock.value = m.spectralFilmStock ?: "kodak_portra_400"
            editRawSpectralFilmPrint.value = m.spectralFilmPrint ?: "kodak_portra_endura"
            editRawSpectralFilmTuning.value = m.decodeSpectralFilmTuning()
            editRawFotufilmDocument.value = resolveEditFotufilmDocument(m)
            editRotationDegrees.value = PostEditGeometry.normalizeRotation(m.postRotationDegrees)
            editStraightenDegrees.value =
                PostEditGeometry.normalizeStraightenDegrees(m.postStraightenDegrees)
            editMirrorHorizontal.value = m.postMirrorHorizontal
            aiDenoiseApplied = m.hasAiDenoisedBase
            _editAiDenoiseEnabled.value = aiDenoiseApplied
            restoreCropEditState(photo, m)

        } ?: run {
            editRotationDegrees.value = 0
            editStraightenDegrees.value = 0f
            editMirrorHorizontal.value = false
            aiDenoiseApplied = false
            _editAiDenoiseEnabled.value = false
            restoreCropEditState(photo, null)
        }
    }

    fun loadThumbnail(photo: MediaData): Bitmap? {
        val context = getApplication<Application>()
        return try {
            if (photo.isRawLikeMedia()) {
                return GalleryManager.loadBitmap(context, photo.thumbnailUri, maxEdge = 512, preserveHdr = false)
            }
            if (photo.thumbnailUri.scheme == "content") {
                context.contentResolver.loadThumbnail(photo.thumbnailUri, android.util.Size(512, 512), null)
            } else {
                val inputStream = context.contentResolver.openInputStream(photo.thumbnailUri)
                val options = BitmapFactory.Options().apply {
                    // PhotonCamera thumbnails are 512x512, no need to downsample much, but safe is better
                    inJustDecodeBounds = true
                    BitmapFactory.decodeStream(inputStream, null, this)
                    inputStream?.close()

                    inSampleSize = 1
                    if (outWidth > 1024 || outHeight > 1024) {
                        inSampleSize = 2
                    }
                    inJustDecodeBounds = false
                }
                val inputStream2 = context.contentResolver.openInputStream(photo.thumbnailUri)
                val bitmap = BitmapFactory.decodeStream(inputStream2, null, options)
                inputStream2?.close()
                bitmap
            }
        } catch (e: Exception) {
            PLog.w(TAG, "Failed to load thumbnail for ${photo.id}", e)
            null
        }
    }

    /**
     * 进入多选模式
     */
    fun enterSelectionMode() {
        isSelectionMode = true
        selectedPhotos.clear()
    }

    /**
     * 退出多选模式
     */
    fun exitSelectionMode() {
        isSelectionMode = false
        selectedPhotos.clear()
    }

    /**
     * 切换照片选中状态
     */
    fun togglePhotoSelection(photo: MediaData) {
        if (selectedPhotos.contains(photo)) {
            selectedPhotos.remove(photo)
        } else {
            selectedPhotos.add(photo)
        }

        // 如果没有选中的照片，退出多选模式
        if (selectedPhotos.isEmpty()) {
            exitSelectionMode()
        }
    }

    /**
     * 按日期分组全选/取消全选，排除正在处理的照片。
     */
    fun togglePhotoGroupSelection(photos: List<MediaData>) {
        if (!isSelectionMode || _isExporting.value || _isPastingSettings.value) return
        val selectable = photos.filterNot { it.id in processingPhotos.value }
        if (selectable.isEmpty()) return

        val selectedIds = selectedPhotos.mapTo(mutableSetOf()) { it.id }
        if (selectable.all { it.id in selectedIds }) {
            val groupIds = selectable.mapTo(mutableSetOf()) { it.id }
            selectedPhotos.removeAll { it.id in groupIds }
        } else {
            selectedPhotos.addAll(selectable.filterNot { it.id in selectedIds })
        }
        if (selectedPhotos.isEmpty()) {
            exitSelectionMode()
        }
    }

    /**
     * 全选/取消全选
     */
    fun toggleSelectAll() {
        // The grid shows one tile per photo stack; selecting all selects those tiles.
        val selectable = PhotoStacks.of(_photos.value).tiles.filterNot { it.id in processingPhotos.value }
        if (selectedPhotos.size == selectable.size) {
            selectedPhotos.clear()
        } else {
            selectedPhotos.clear()
            selectedPhotos.addAll(selectable)
        }
    }

    /** Protected from deletion; on the system tab, through the Lilac photo the item came from. */
    fun isProtected(photo: MediaData): Boolean = PhotoStacks.isProtected((photo.relatedPhoto ?: photo).metadata)

    /**
     * Sets [key] to [value] (null removes it) on every version of [photo]'s stack, so the rating and protection
     * hold whichever version shows; on the system tab, on the Lilac photo the item came from.
     */
    fun setStackProperty(photo: MediaData, key: String, value: String?) {
        val target = photo.relatedPhoto ?: photo
        val versions = PhotoStacks.of(_photos.value).versionsOf(target)
        viewModelScope.launch(Dispatchers.IO) {
            versions.forEach { version ->
                GalleryManager.updateMetadata(getApplication(), version.id) {
                    it.copy(customProperties = if (value == null) it.customProperties - key else it.customProperties + (key to value))
                }
            }
        }
    }

    /**
     * 设置当前查看的照片索引
     */
    fun setCurrentPhoto(index: Int) {
        val count = if (selectedTab == GalleryTab.PHOTON) _photos.value.size else currentPhotos.value.size
        currentPhotoIndex = index.coerceIn(0, (count - 1).coerceAtLeast(0))
        loadCurrentPhotoMetadata()
    }

    /**
     * 根据 ID 设置当前查看的照片
     */
    fun setCurrentPhotoById(id: String) {
        if (id in GalleryManager.processingPhotos.value) {
            selectedTab = GalleryTab.PHOTON
            _processingPhotos.value = _processingPhotos.value + GalleryManager.processingPhotos.value
            mergeProcessingPhotos()
            currentPhotoIndex = _photos.value.indexOfFirst { it.id == id }
            return
        }
        val index = currentPhotos.value.indexOfFirst { it.id == id }
        if (index != -1) {
            setCurrentPhoto(index)
        } else {
            // 如果 combine 后的列表还没更新，尝试从原始列表中查找
            val photoIndex = _photos.value.indexOfFirst { it.id == id }
            if (photoIndex != -1) {
                setCurrentPhoto(photoIndex)
            }
        }
    }

    /**
     * 获取当前照片
     */
    fun getCurrentPhoto(): MediaData? {
        return (if (selectedTab == GalleryTab.PHOTON) _photos.value else currentPhotos.value)
            .getOrNull(currentPhotoIndex)
    }

    /**
     * 获取删除系统相册照片的请求 PendingIntent（用于 Android 11+）
     *
     * @return PendingIntent 如果有导出的照片需要删除，返回 PendingIntent；否则返回 null
     */
    private suspend fun getDeleteRequest(photo: MediaData): android.app.PendingIntent? {
        val context = getApplication<Application>()
        return withContext(Dispatchers.IO) {
            GalleryManager.awaitDeferredRawDng(photo.id)
            val metadata = GalleryManager.loadMetadata(context, photo.id) ?: photo.metadata
            GalleryManager.createDeleteRequest(context, photo.id, metadata)
        }
    }

    /**
     * 请求删除照片
     *
     * 这个方法会：
     * 1. 如果 deleteExported == false，直接删除应用内部照片，不触发系统删除对话框
     * 2. 如果 deleteExported == true 且在 Android 11+ 上，检查是否有导出的照片需要删除
     * 3. 如果有导出的照片，设置 deletePendingIntent 和 pendingDeletePhoto，UI 层需要监听这些状态并启动删除确认对话框
     * 4. 如果没有导出的照片，或者在 Android 10 及以下，直接删除照片
     */
    fun requestDeletePhoto(photo: MediaData, deleteExported: Boolean = true) {
        if (isProtected(photo)) {
            Toast.makeText(getApplication(), R.string.viewer_protected_refused, Toast.LENGTH_SHORT).show()
            return
        }
        if (selectedTab == GalleryTab.SYSTEM) {
            viewModelScope.launch {
                // ContentProvider / MediaStore 请求可能跨进程阻塞，不在主线程创建。
                val pendingIntent = withContext(Dispatchers.IO) {
                    GalleryManager.createSystemDeleteRequest(getApplication(), photo.uri)
                }
                if (pendingIntent != null) {
                    pendingDeleteSystemPhoto = photo
                    systemDeletePendingIntent = pendingIntent
                    PLog.d(TAG, "Set system delete pending intent for photo ${photo.id}")
                }
            }
            return
        }

        if (!deleteExported) {
            // 不删除系统相册照片，直接删除应用内部照片
            deletePhotoOnlyInternal(photo)
            return
        }

        viewModelScope.launch {
            // Android 11+: 在 IO 线程筛选 URI 并创建系统删除请求。
            val pendingIntent = getDeleteRequest(photo)

            if (pendingIntent != null) {
                // 有导出的照片，需要用户确认
                pendingDeletePhoto = photo
                deletePendingIntent = pendingIntent
                PLog.d(TAG, "Set delete pending intent for photo ${photo.id}")
            } else {
                // 没有需要系统确认的 MediaStore 项，直接删除 SAF 导出文件和应用内照片
                deletePhotoOnlyInternal(photo, deleteExportedDocuments = true)
            }
        }
    }

    /**
     * 仅删除应用内部照片（不删除系统相册）
     */
    private fun deletePhotoOnlyInternal(
        photo: MediaData,
        deleteExportedDocuments: Boolean = false
    ) {
        viewModelScope.launch {
            val context = getApplication<Application>()
            val success = withContext(Dispatchers.IO) {
                if (deleteExportedDocuments) {
                    GalleryManager.deleteExportedDocumentUris(context, photo.id)
                }
                GalleryManager.deletePhotoOnly(context, photo.id)
            }
            if (success) {
                removePhotonPhotosFromState(setOf(photo.id))
                loadPhotosInternal()
                // 如果删除的是当前照片，调整索引
                if (photo == getCurrentPhoto() && currentPhotoIndex >= _photos.value.size) {
                    currentPhotoIndex = (_photos.value.size - 1).coerceAtLeast(0)
                }
                PLog.d(TAG, "Photo deleted (app only): ${photo.id}")
            } else {
                PLog.e(TAG, "Failed to delete photo: ${photo.id}")
            }
        }
    }

    /**
     * 清除删除请求状态
     */
    fun clearDeleteRequest() {
        pendingDeletePhoto = null
        deletePendingIntent = null
        pendingDeleteSystemPhoto = null
        systemDeletePendingIntent = null
    }

    /**
     * 清除批量删除请求状态
     */
    fun clearBatchDeleteRequest() {
        pendingDeletePhotos = emptyList()
        batchDeletePendingIntent = null
    }

    /**
     * 仅删除应用内部的照片（在用户确认删除系统相册照片后调用）
     */
    fun deletePhotoAfterConfirmation(onComplete: (Boolean) -> Unit = {}) {
        val photo = pendingDeletePhoto ?: return
        viewModelScope.launch {
            val context = getApplication<Application>()
            val success = withContext(Dispatchers.IO) {
                GalleryManager.deleteExportedDocumentUris(context, photo.id)
                GalleryManager.deletePhotoOnly(context, photo.id)
            }
            if (success) {
                removePhotonPhotosFromState(setOf(photo.id))
                loadPhotosInternal()

                // 如果删除的是当前照片，调整索引
                if (photo == getCurrentPhoto() && currentPhotoIndex >= _photos.value.size) {
                    currentPhotoIndex = (_photos.value.size - 1).coerceAtLeast(0)
                }

                PLog.d(TAG, "Photo deleted after confirmation: ${photo.id}")
            }
            clearDeleteRequest()
            onComplete(success)
        }
    }

    /**
     * 系统相册照片删除确认后的回调
     */
    fun deleteSystemPhotoAfterConfirmation(onComplete: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            pendingDeleteSystemPhoto?.let {
                offerTrashUndo(listOf(it))
                removeSystemPhotosFromState(setOf(it.id))
            }
            // 系统照片已经被 MediaStore 删除，我们只需要刷新列表
            loadSystemPhotosInternal()

            // 调整索引
            if (currentPhotoIndex >= currentPhotos.value.size) {
                currentPhotoIndex = (currentPhotos.value.size - 1).coerceAtLeast(0)
            }

            clearDeleteRequest()
            onComplete(true)
        }
    }

    /**
     * 设为连拍主图
     */
    fun setMainBurstPhoto(photo: MediaData, burstFile: File, onComplete: (Boolean) -> Unit) {
        viewModelScope.launch {
            val context = getApplication<Application>()
            val success = GalleryManager.setMainBurstPhoto(context, photo.id, burstFile)
            if (success) {
                photoRefreshKeys[photo.id] = System.currentTimeMillis()
                loadPhotos()
            }
            withContext(Dispatchers.Main) {
                onComplete(success)
            }
        }
    }

    /** [requested] without its protected items, saying how many were kept. */
    fun unprotected(requested: List<MediaData>): List<MediaData> {
        val toDelete = requested.filterNot(::isProtected)
        (requested.size - toDelete.size).takeIf { it > 0 }?.let { kept ->
            val app = getApplication<Application>()
            Toast.makeText(app, app.resources.getQuantityString(R.plurals.delete_protected_kept, kept, kept), Toast.LENGTH_SHORT).show()
        }
        return toDelete
    }

    /**
     * 批量删除选中的照片
     *
     * @param deleteExported 是否同时删除系统相册中的导出图片
     * - true: Android 11+ 会使用 MediaStore.createDeleteRequest 弹出系统确认对话框
     * - false: 只删除应用内部照片，不删除系统相册
     */
    fun deleteSelectedPhotos(deleteExported: Boolean = true, requested: List<MediaData> = selectedPhotos.toList()) {
        val toDelete = unprotected(requested)
        if (toDelete.isEmpty()) return

        if (selectedTab == GalleryTab.SYSTEM) {
            // 系统相册批量删除
            viewModelScope.launch {
                val context = getApplication<Application>()
                val uris = toDelete.mapNotNull { photo ->
                    val uri = photo.uri
                    if (uri.scheme == "content") uri else {
                        PLog.w(TAG, "Ignoring non-content URI in system delete: $uri")
                        null
                    }
                }

                if (uris.isEmpty()) {
                    exitSelectionMode()
                    return@launch
                }

                try {
                    // The system trash: one system dialog, and the items stay recoverable there.
                    val pendingIntent = MediaStore.createTrashRequest(
                        context.contentResolver,
                        uris,
                        true
                    )
                    pendingDeletePhotos = toDelete
                    batchDeletePendingIntent = pendingIntent
                    PLog.d(
                        TAG,
                        "Set system batch delete pending intent for ${toDelete.size} photos"
                    )
                } catch (e: Exception) {
                    PLog.e(TAG, "Failed to create system batch delete request", e)
                }
            }
            return
        }

        if (!deleteExported) {
            // 不删除系统相册照片，直接删除应用内部照片
            deleteBatchPhotosOnlyInternal(toDelete)
            return
        }

        // Android 11+: 收集所有导出的 URIs
        viewModelScope.launch {
            val context = getApplication<Application>()
            val allExportedUris = mutableListOf<Uri>()

            withContext(Dispatchers.IO) {
                toDelete.forEach { photo ->
                    GalleryManager.awaitDeferredRawDng(photo.id)
                    val metadata = GalleryManager.loadMetadata(context, photo.id)
                    metadata?.exportedUris?.forEach { uriString ->
                        try {
                            allExportedUris.add(uriString.toUri())
                        } catch (e: Exception) {
                            PLog.e(TAG, "Invalid URI: $uriString", e)
                        }
                    }
                    val sourceUri = metadata?.sourceUri
                    val shouldDeleteSourceUri = metadata != null &&
                        !metadata.isImported &&
                        !sourceUri.isNullOrBlank() &&
                        metadata.mediaType == MediaType.VIDEO
                    if (shouldDeleteSourceUri) {
                        try {
                            allExportedUris.add(sourceUri.toUri())
                        } catch (e: Exception) {
                            PLog.e(TAG, "Invalid sourceUri: $sourceUri", e)
                        }
                    }
                }
            }

            if (allExportedUris.isNotEmpty()) {
                // MediaStore 导出项需要系统确认；SAF 文档会在最终删除时直接处理
                val pendingIntent = withContext(Dispatchers.IO) {
                    GalleryManager.createDeleteRequest(context, allExportedUris)
                }
                if (pendingIntent != null) {
                    pendingDeletePhotos = toDelete
                    batchDeletePendingIntent = pendingIntent
                    PLog.d(TAG, "Set batch delete pending intent for ${toDelete.size} photos")
                } else {
                    // 没有需要系统确认的 MediaStore 项，直接删除应用内照片
                    deleteBatchPhotosOnlyInternal(toDelete, deleteExportedDocuments = true)
                }
            } else {
                // 没有导出的照片，直接删除应用内照片
                deleteBatchPhotosOnlyInternal(toDelete)
            }
        }
    }

    /**
     * 仅删除应用内部照片（批量，不删除系统相册）
     */
    private fun deleteBatchPhotosOnlyInternal(
        photos: List<MediaData>,
        deleteExportedDocuments: Boolean = false,
        // False for a delete that ran after its Undo window: a selection started since then stays.
        exitSelection: Boolean = true,
        onDone: () -> Unit = {},
    ) {
        viewModelScope.launch {
            val context = getApplication<Application>()
            var deletedCount = 0
            val deletedIds = mutableSetOf<String>()

            withContext(Dispatchers.IO) {
                photos.forEach { photo ->
                    if (deleteExportedDocuments) {
                        GalleryManager.deleteExportedDocumentUris(context, photo.id)
                    }
                    val success = GalleryManager.deletePhotoOnly(context, photo.id)
                    if (success) {
                        deletedCount++
                        deletedIds.add(photo.id)
                    }
                }
            }

            if (exitSelection) exitSelectionMode()
            removePhotonPhotosFromState(deletedIds)
            loadPhotosInternal()
            PLog.d(TAG, "Batch deleted $deletedCount photos (app only)")
            onDone()
        }
    }

    /**
     * A viewer delete shown as done while Undo is offered: the [photos] go, or, with a [burstFrame], only that
     * frame of the burst photo in [photos]. Nothing is deleted before [commitPendingDelete]; if the app dies
     * first, the files stay.
     */
    class PendingDelete(val photos: List<MediaData>, val burstFrame: File?, val message: String, val trashed: Boolean = false) {
        /** Lilac's records behind system items in the trash (a captured video's), kept until Undo is over. */
        val trashedRecords: List<MediaData> get() = if (trashed) photos.mapNotNull { it.relatedPhoto }.filter { it.isVideo } else emptyList()
        /** What the lists leave out meanwhile; trashed system items are already gone from them. */
        val hiddenIds: Set<String> get() = (if (trashed) trashedRecords else photos).map { it.id }.toSet()
    }

    var pendingDelete by mutableStateOf<PendingDelete?>(null)
        private set
    /** What the viewer leaves out while its delete waits for Undo or runs. */
    var hiddenPhotoIds by mutableStateOf(emptySet<String>())
        private set
    var hiddenBurstFrames by mutableStateOf(emptySet<File>())
        private set
    private var pendingDeleteJob: Job? = null

    /** Deletes app-owned [photos] (or one [burstFrame]) after a 5 s Undo window; an earlier pending delete goes now. */
    fun deleteWithUndo(photos: List<MediaData>, burstFrame: File?, message: String, trashed: Boolean = false) {
        commitPendingDelete()
        val pending = PendingDelete(photos, burstFrame, message, trashed)
        if (burstFrame != null) hiddenBurstFrames += burstFrame else hiddenPhotoIds += pending.hiddenIds
        pendingDelete = pending
        pendingDeleteJob = viewModelScope.launch {
            delay(5_000)
            commitPendingDelete()
        }
    }

    fun undoPendingDelete(): PendingDelete? {
        val pending = pendingDelete ?: return null
        pendingDeleteJob?.cancel()
        pendingDeleteJob = null
        pendingDelete = null
        when {
            pending.trashed -> requestTrashRestore(pending)
            pending.burstFrame != null -> hiddenBurstFrames -= pending.burstFrame
            else -> hiddenPhotoIds -= pending.hiddenIds
        }
        return pending
    }

    /** After system items went to the trash: the same Undo, which asks the system to restore them. */
    private fun offerTrashUndo(photos: List<MediaData>) {
        val app = getApplication<Application>()
        deleteWithUndo(photos, null, app.resources.getQuantityString(R.plurals.gallery_trashed_count, photos.size, photos.size), trashed = true)
    }

    /** The system's restore-from-trash dialog for an Undo; the UI launches it and reports to [finishTrashRestore]. */
    var trashRestoreIntent by mutableStateOf<android.app.PendingIntent?>(null)
        private set
    private var trashRestore: PendingDelete? = null

    private fun requestTrashRestore(pending: PendingDelete) {
        viewModelScope.launch {
            val uris = pending.photos.map { it.uri }.filter { it.scheme == "content" }
            val intent = withContext(Dispatchers.IO) {
                runCatching { MediaStore.createTrashRequest(getApplication<Application>().contentResolver, uris, false) }
                    .onFailure { PLog.e(TAG, "Failed to create trash restore request", it) }.getOrNull()
            }
            trashRestore = pending
            // Without a dialog to ask, the items stay in the trash.
            if (intent != null) trashRestoreIntent = intent else finishTrashRestore(false)
        }
    }

    /** The restore dialog's answer: back in the list, or still in the trash, and then Lilac's records go as before. */
    fun finishTrashRestore(restored: Boolean, onDone: (restored: MediaData?) -> Unit = {}) {
        val pending = trashRestore ?: return
        trashRestore = null
        trashRestoreIntent = null
        if (restored) {
            hiddenPhotoIds -= pending.hiddenIds
            viewModelScope.launch {
                loadSystemPhotosInternal()
                onDone(pending.photos.firstOrNull())
            }
        } else {
            Toast.makeText(getApplication(), R.string.gallery_trash_restore_cancelled, Toast.LENGTH_SHORT).show()
            deleteTrashedRecords(pending)
            onDone(null)
        }
    }

    private fun deleteTrashedRecords(pending: PendingDelete) {
        val ids = pending.hiddenIds
        deleteBatchPhotosOnlyInternal(pending.trashedRecords, exitSelection = false) { hiddenPhotoIds -= ids }
    }

    /** Runs the pending delete now: its Undo window ended, or the viewer closed or went to the background. */
    fun commitPendingDelete() {
        val pending = pendingDelete ?: return
        pendingDelete = null
        pendingDeleteJob?.cancel()
        pendingDeleteJob = null
        val frame = pending.burstFrame
        if (frame != null) {
            viewModelScope.launch {
                withContext(Dispatchers.IO) { frame.delete() }
                hiddenBurstFrames -= frame
            }
        } else if (pending.trashed) {
            deleteTrashedRecords(pending)
        } else {
            val ids = pending.photos.map { it.id }.toSet()
            // Hidden until gone from the list, so a deleted item never shows again for a moment.
            deleteBatchPhotosOnlyInternal(pending.photos, exitSelection = false) { hiddenPhotoIds -= ids }
        }
    }

    /**
     * 批量删除确认后的回调（在用户确认删除系统相册照片后调用）
     */
    fun deleteBatchPhotosAfterConfirmation(onComplete: (Int) -> Unit = {}) {
        val photos = pendingDeletePhotos
        if (photos.isEmpty()) return

        viewModelScope.launch {
            if (selectedTab == GalleryTab.SYSTEM) {
                offerTrashUndo(photos)
                removeSystemPhotosFromState(photos.map { it.id }.toSet())
                // 系统相册刷新
                loadSystemPhotosInternal()
            } else {
                // 原有的内部照片删除逻辑
                val context = getApplication<Application>()
                var deletedCount = 0
                val deletedIds = mutableSetOf<String>()

                withContext(Dispatchers.IO) {
                    photos.forEach { photo ->
                        GalleryManager.deleteExportedDocumentUris(context, photo.id)
                        val success = GalleryManager.deletePhotoOnly(context, photo.id)
                        if (success) {
                            deletedCount++
                            deletedIds.add(photo.id)
                        }
                    }
                }
                removePhotonPhotosFromState(deletedIds)
                loadPhotosInternal()
                PLog.d(TAG, "Batch deleted $deletedCount internal photos after confirmation")
            }

            exitSelectionMode()
            clearBatchDeleteRequest()
            onComplete(photos.size)
        }
    }

    /**
     * 获取 Motion Photo 视频文件
     */
    fun getMotionPhotoVideo(photo: MediaData): File? {
        val context = getApplication<Application>()
        val videoFile = GalleryManager.getVideoFile(context, photo.id)
        return if (videoFile.exists()) videoFile else null
    }

    private val videoRates = java.util.concurrent.ConcurrentHashMap<String, SlowedCopy.Rate>()

    /** The video's capture rate and length, read once per item. */
    suspend fun videoRate(photo: MediaData): SlowedCopy.Rate = withContext(Dispatchers.IO) {
        videoRates.getOrPut(photo.id) { SlowedCopy.readRate(getApplication(), videoUri(photo)) }
    }

    private fun videoUri(photo: MediaData): Uri = photo.sourceUri ?: photo.metadata?.sourceUri?.toUri() ?: photo.uri

    /** A pending "Slowed or Full speed" question for high-frame-rate videos being shared or exported. */
    class HighFrameRateChoice(
        val forExport: Boolean,
        val captureFps: Int,
        /** Length at full speed when one clip is asked about, otherwise null. */
        val durationMs: Long?,
        val onPick: (slowed: Boolean) -> Unit,
    )

    var highFrameRateChoice by mutableStateOf<HighFrameRateChoice?>(null)

    /** Asks Slowed or Full speed when any of [photos] is a high-frame-rate video; false when there is nothing to ask. */
    private suspend fun askHighFrameRate(
        photos: List<MediaData>,
        forExport: Boolean,
        onPick: (slowed: Boolean) -> Unit,
    ): Boolean {
        val rates = photos.filter { it.isVideo }.map { videoRate(it) }.filter { it.isHighFrameRate }
        if (rates.isEmpty()) return false
        highFrameRateChoice = HighFrameRateChoice(
            forExport = forExport,
            captureFps = rates.maxOf { it.captureFps }.roundToInt(),
            durationMs = rates.singleOrNull()?.durationMs?.takeIf { photos.size == 1 && it > 0 },
            onPick = onPick,
        )
        return true
    }

    /**
     * 分享照片
     * [slowed]: for a high-frame-rate video, true sends a 4x slower copy without sound; null asks first.
     */
    fun sharePhoto(photo: MediaData, slowed: Boolean? = null) {
        viewModelScope.launch {
            if (slowed == null && askHighFrameRate(listOf(photo), forExport = false) { sharePhoto(photo, it) }) return@launch
            _isSharing.value = true
            try {
                val context = getApplication<Application>()
                val shareRequest = prepareShareRequest(photo, slowed == true)
                if (shareRequest != null) {
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = shareRequest.mimeType
                        putExtra(Intent.EXTRA_STREAM, shareRequest.uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(
                        Intent.createChooser(shareIntent, null).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                }
            } finally {
                _isSharing.value = false
            }
        }
    }

    /**
     * 批量分享选中的照片
     */
    fun shareSelectedPhotos() {
        val photosToShare = selectedPhotos.toList()
        if (photosToShare.isEmpty()) return
        shareMany(photosToShare, null)
    }

    private fun shareMany(photosToShare: List<MediaData>, slowed: Boolean?) {
        viewModelScope.launch {
            if (slowed == null && askHighFrameRate(photosToShare, forExport = false) { shareMany(photosToShare, it) }) {
                return@launch
            }
            _isSharing.value = true
            try {
                val context = getApplication<Application>()
                val requests = photosToShare.mapNotNull { prepareShareRequest(it, slowed == true) }
                if (requests.isNotEmpty()) {
                    val uris = ArrayList(requests.map { it.uri })
                    val mimeType = if (requests.any { it.mimeType.startsWith("video/") }) {
                        "*/*"
                    } else {
                        "image/jpeg"
                    }

                    val shareIntent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                        type = mimeType
                        putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val chooser = Intent.createChooser(shareIntent, null).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(chooser)
                }
            } finally {
                _isSharing.value = false
            }
        }
    }

    private fun applyRawDevelopMetadataToEditState(metadata: MediaMetadata) {
        editRawExposureCompensation.value = metadata.rawExposureCompensation ?: 0f
        editRawHighlightsAdjustment.value = metadata.rawHighlightsAdjustment ?: 0f
        editRawShadowsAdjustment.value = metadata.rawShadowsAdjustment ?: 0f
        editRawLensShadingCorrectionEnabled.value = resolveRawLensShadingCorrectionForEdit(metadata)
        editRawToneMappingParameters.value = metadata.rawToneMappingParameters
    }

    data class DetailZoomSnapshot(
        val photoId: String,
        val userZoom: Float,
        val focusNormalizedX: Float,
        val focusNormalizedY: Float,
    )

    private var detailZoomSnapshot: DetailZoomSnapshot? = null
    private var pendingEditInitialZoom: DetailZoomSnapshot? = null

    fun updateDetailZoomSnapshot(
        photoId: String,
        userZoom: Float,
        focusNormalizedX: Float,
        focusNormalizedY: Float,
    ) {
        detailZoomSnapshot = if (userZoom > 1.01f) {
            DetailZoomSnapshot(
                photoId = photoId,
                userZoom = userZoom,
                focusNormalizedX = focusNormalizedX.coerceIn(0f, 1f),
                focusNormalizedY = focusNormalizedY.coerceIn(0f, 1f),
            )
        } else {
            detailZoomSnapshot?.takeUnless { it.photoId == photoId }
        }
    }

    fun clearDetailZoomSnapshot(photoId: String) {
        if (detailZoomSnapshot?.photoId == photoId) {
            detailZoomSnapshot = null
        }
    }

    fun consumePendingEditInitialZoom(photoId: String): DetailZoomSnapshot? {
        val pending = pendingEditInitialZoom
        pendingEditInitialZoom = null
        return pending?.takeIf { it.photoId == photoId }
    }

    /**
     * 进入编辑模式
     */
    fun enterEditMode() {
        val targetPhoto = getCurrentPhoto() ?: return
        deferEditWrites = true
        rawEditsPending = false
        val editPhotoId = (targetPhoto.relatedPhoto ?: targetPhoto).id
        pendingEditInitialZoom = detailZoomSnapshot?.takeIf {
            it.photoId == editPhotoId || it.photoId == targetPhoto.id
        }?.copy(photoId = editPhotoId)
        editVideoSourceProfile = null
        editVideoProfileDetected = false
        editVideoProfileOverride = null

        if (currentMediaMetadata == null || currentPhotoMetadataId != targetPhoto.id) {
            val context = getApplication<Application>()
            val metadata = if (selectedTab == GalleryTab.PHOTON) {
                runBlocking {
                    withContext(Dispatchers.IO) {
                        GalleryManager.loadMetadata(context, targetPhoto.id)
                    }
                }
            } else {
                loadSystemPhotoMetadataForEdit(targetPhoto)
            }
            applyMetadataToEditState(metadata)
        }

        isEditing = true
        if (selectedTab == GalleryTab.PHOTON) {
            viewModelScope.launch { GalleryManager.removeInterruptedBokehSaves(getApplication(), targetPhoto.id) }
        }
        appliedPresetId = null
        editSyncAdjustmentsToLut = false
        publishEditLook(restoreEditLook(currentMediaMetadata), loadConfig = true)
        val defaultSharpening = if (isRawMedia(targetPhoto) && currentMediaMetadata?.hasAiDenoisedBase != true) {
            RawSharpeningDefaults.DEFAULT_STRENGTH
        } else {
            0f
        }
        val preferredBokehStyle = userPreferencesRepository.current.defaultBokehStyle
        // 从当前元数据恢复编辑状态
        currentMediaMetadata?.let { metadata ->
            editFrameId.value = metadata.frameId
            editApplyEffectsToVideo.value = metadata.applyEffectsToVideo
            
            if (!targetPhoto.isVideo) {
                editRawDcpId.value = metadata.rawDcpId
                editRawEmbeddedDngProfileId.value = metadata.rawEmbeddedDngProfileId
                editRawHncsProfileId.value = HncsProfileManager.DEFAULT_PROFILE_ID
                editRawHncsRenderIntent.value = HncsRenderIntent.Standard
                editRawHncsFilmCurveMode.value = metadata.rawHncsFilmCurveMode
                editRawBaselineLutId.value = metadata.baselineLutId
                editRawRenderingEngine.value = metadata.rawRenderingEngine
                editRawToneMappingParameters.value = metadata.rawToneMappingParameters
                editRawSpectralFilmStock.value = metadata.spectralFilmStock ?: "kodak_portra_400"
                editRawSpectralFilmPrint.value = metadata.spectralFilmPrint ?: "kodak_portra_endura"
                editRawSpectralFilmTuning.value = metadata.decodeSpectralFilmTuning()
                editRawFotufilmDocument.value = resolveEditFotufilmDocument(metadata)
                editRotationDegrees.value =
                    PostEditGeometry.normalizeRotation(metadata.postRotationDegrees)
                editStraightenDegrees.value =
                    PostEditGeometry.normalizeStraightenDegrees(metadata.postStraightenDegrees)
                editMirrorHorizontal.value = metadata.postMirrorHorizontal
                restoreCropEditState(targetPhoto, metadata)
                editSharpening.value = metadata.sharpening ?: defaultSharpening
                editNoiseReduction.value = DenoiseStrength.clamp(
                    metadata.noiseReduction
                )
                editChromaNoiseReduction.value = DenoiseStrength.clamp(
                    metadata.chromaNoiseReduction
                )
                editRawExposureCompensation.value = metadata.rawExposureCompensation ?: 0f
                editRawHighlightsAdjustment.value = metadata.rawHighlightsAdjustment ?: 0f
                editRawShadowsAdjustment.value = metadata.rawShadowsAdjustment ?: 0f
                editRawBlackPointCorrection.value = metadata.rawBlackPointCorrection ?: 0f
                editRawWhitePointCorrection.value = metadata.rawWhitePointCorrection ?: 0f
                editRawLensShadingCorrectionEnabled.value = resolveRawLensShadingCorrectionForEdit(metadata)
                editRawBlackLevelMode.value = metadata.rawBlackLevelMode ?: RawCfaCorrection.MODE_DEFAULT
                editRawCustomBlackLevel.value = metadata.rawCustomBlackLevel ?: 0f
                editRawWhiteLevelMode.value = metadata.rawWhiteLevelMode ?: RawWhiteLevelCorrection.MODE_DEFAULT
                editRawCustomWhiteLevel.value = metadata.rawCustomWhiteLevel ?: 0f
                editRawCfaCorrectionMode.value = metadata.rawCfaCorrectionMode ?: RawCfaCorrection.MODE_DEFAULT
                editRawDROMode.value = RawProcessingPreferences.DROMode.fromPersistedName(metadata.droMode).name
                editComputationalAperture.value = metadata.computationalAperture
                // A photo that never had a blur offers the Natural lens look first.
                editBokehStyle.value = if (metadata.computationalAperture == null) {
                    BokehStyle.NATURAL
                } else {
                    BokehStyle.fromPersistedName(metadata.computationalBokehStyle)
                }
                editDepthModel.value = metadata.bokehDepthModel
                editPortraitQuick.value = PortraitBlurMetadata.quickBlur(metadata)
                editDepthOfField.value = PortraitBlurMetadata.depthOfField(metadata)?.takeIf { it != 0 }
                editFocusPointX.value = metadata.focusPointX
                editFocusPointY.value = metadata.focusPointY
            }
        } ?: run {
            editFrameId.value = null
            editApplyEffectsToVideo.value = false
            
            if (!targetPhoto.isVideo) {
                editSharpening.value = defaultSharpening
                editNoiseReduction.value = 0f
                editChromaNoiseReduction.value = 0f
                editRawExposureCompensation.value = 0f
                editRawHighlightsAdjustment.value = 0f
                editRawShadowsAdjustment.value = 0f
                editRawBlackPointCorrection.value = 0f
                editRawWhitePointCorrection.value = 0f
                editRawLensShadingCorrectionEnabled.value = userPreferencesRepository.current.rawLensShadingCorrectionEnabled
                editRawBlackLevelMode.value = RawCfaCorrection.MODE_DEFAULT
                editRawCustomBlackLevel.value = 0f
                editRawWhiteLevelMode.value = RawWhiteLevelCorrection.MODE_DEFAULT
                editRawCustomWhiteLevel.value = 0f
                editRawCfaCorrectionMode.value = RawCfaCorrection.MODE_DEFAULT
                editRawDROMode.value = "OFF"
                editRawDcpId.value = null
                editRawEmbeddedDngProfileId.value = null
                editRawHncsProfileId.value = HncsProfileManager.DEFAULT_PROFILE_ID
                editRawHncsRenderIntent.value = HncsRenderIntent.Standard
                editRawHncsFilmCurveMode.value = HncsFilmCurveMode.Standard
                editRawBaselineLutId.value = null
                editRawRenderingEngine.value = RawRenderingEngine.AdobeCurve
                editRawToneMappingParameters.value = RawToneMappingParameters.DEFAULT
                editRawSpectralFilmStock.value = "kodak_portra_400"
                editRawSpectralFilmPrint.value = "kodak_portra_endura"
                editRawSpectralFilmTuning.value = SpectralFilmTuning.DEFAULT
                editRawFotufilmDocument.value = null
                editRotationDegrees.value = 0
                editStraightenDegrees.value = 0f
                editMirrorHorizontal.value = false
                editComputationalAperture.value = null
                editBokehStyle.value = BokehStyle.NATURAL
                editDepthModel.value = DepthModel.DEPTH_ANYTHING_V3
                editPortraitQuick.value = null
                editDepthOfField.value = null
                editFocusPointX.value = null
                editFocusPointY.value = null
                restoreCropEditState(targetPhoto, null)
            }
        }

        editOpenState = editStateSnapshot()
        resetEditHistory()

        // Resolve the source from the file before exposing the video effect to the player.
        val manualProfile = VideoColorMetadata.manualProfile(currentMediaMetadata?.customProperties)
        if (targetPhoto.isVideo) {
            viewModelScope.launch {
                val detectedProfile = withContext(Dispatchers.IO) {
                    VideoColorMetadata.readProfile(getApplication(), targetPhoto.sourceUri ?: targetPhoto.uri)
                }
                if (!isEditing || getCurrentPhoto()?.id != targetPhoto.id) return@launch
                editVideoProfileDetected = detectedProfile != null
                editVideoProfileOverride = manualProfile.takeIf { detectedProfile == null }
                editVideoSourceProfile = detectedProfile ?: manualProfile ?: VideoLogProfile.OFF
                clearIncompatibleVideoLut()
            }
        }
    }

    // The edit state as the editor opened, to tell which settings the user has changed since.
    private var editOpenState: Map<String, Any?> = emptyMap()

    // Keys name the settings the editor shows: each recipe value is "recipe.<RecipeParam>", the look intensity
    // "lutIntensity", the curves and the colour grading one key each.
    private fun editStateSnapshot(): Map<String, Any?> {
        val recipe: ColorRecipeParams? = editLook.value.recipe
        val recipeValues = RecipeParam.entries
            .filter { it != RecipeParam.LUT_INTENSITY }
            .associate { "recipe.${it.name}" to recipe?.let(it::getValue) }
        return recipeValues + mapOf(
            "look" to CameraPreset.normalizeLutId(editLook.value.lutId),
            "lutIntensity" to recipe?.lutIntensity,
            "recipe.curves" to recipe?.let {
                listOf(it.masterCurvePoints, it.redCurvePoints, it.greenCurvePoints, it.blueCurvePoints).map { a -> a?.toList() }
            },
            "recipe.grading" to recipe?.let {
                listOf(
                    it.gradingShadowHue, it.gradingShadowAmount, it.gradingShadowLuminance,
                    it.gradingMidtoneHue, it.gradingMidtoneAmount, it.gradingMidtoneLuminance,
                    it.gradingHighlightHue, it.gradingHighlightAmount, it.gradingHighlightLuminance,
                    it.gradingBalance, it.gradingBlending,
                )
            },
            "frame" to editFrameId.value,
            "applyEffectsToVideo" to editApplyEffectsToVideo.value,
            "sharpening" to editSharpening.value,
            "noiseReduction" to editNoiseReduction.value,
            "chromaNoiseReduction" to editChromaNoiseReduction.value,
            "aiDenoise" to editAiDenoiseEnabled.value,
            "rawExposure" to editRawExposureCompensation.value,
            "rawHighlights" to editRawHighlightsAdjustment.value,
            "rawShadows" to editRawShadowsAdjustment.value,
            "rawBlackPoint" to editRawBlackPointCorrection.value,
            "rawWhitePoint" to editRawWhitePointCorrection.value,
            "rawLensShading" to editRawLensShadingCorrectionEnabled.value,
            "rawDro" to editRawDROMode.value,
            "rawBlackLevel" to (editRawBlackLevelMode.value to editRawCustomBlackLevel.value),
            "rawWhiteLevel" to (editRawWhiteLevelMode.value to editRawCustomWhiteLevel.value),
            "rawCfa" to editRawCfaCorrectionMode.value,
            "rawDcp" to editRawDcpId.value,
            "rawEmbeddedProfile" to editRawEmbeddedDngProfileId.value,
            "rawHncs" to listOf(editRawHncsProfileId.value, editRawHncsRenderIntent.value, editRawHncsFilmCurveMode.value),
            "rawBaseLook" to editRawBaselineLutId.value,
            "rawEngine" to editRawRenderingEngine.value,
            "rawToneMapping" to editRawToneMappingParameters.value,
            "rawSpectralFilm" to listOf(
                editRawSpectralFilmStock.value, editRawSpectralFilmPrint.value, editRawSpectralFilmTuning.value,
            ),
            "rawFotufilm" to editRawFotufilmDocument.value,
            "aperture" to editComputationalAperture.value,
            "bokeh" to editBokehStyle.value,
            "depth" to editPortraitQuick.value,
            "depthOfField" to editDepthOfField.value,
            "depthModel" to editDepthModel.value,
            "focus" to (editFocusPointX.value to editFocusPointY.value),
            // Rounded, and the whole photo as no crop, so turning four times or straightening and back is no change.
            "crop" to editCropRect.value?.let { r ->
                fun round(v: Float) = (v * 10_000f).roundToInt() / 10_000f
                RectF(round(r.left), round(r.top), round(r.right), round(r.bottom))
                    .takeUnless { it.left <= 0f && it.top <= 0f && it.right >= 1f && it.bottom >= 1f }
            },
            "cropRatio" to editCropAspectOption.value.shapeKey,
            "rotation" to editRotationDegrees.value,
            "straighten" to editStraightenDegrees.value,
            "mirror" to editMirrorHorizontal.value,
        )
    }

    // Undo and redo: the edit state after each finished change, the first entry as the editor opened. Each entry
    // keeps the flows' own values (the snapshot map is rounded and per recipe value, so it only tells steps apart)
    // and the applied preset.
    private class EditStep(
        val key: Map<String, Any?>,
        val values: List<Any?>,
        val presetId: String?,
        val presetState: Map<String, Any?>,
    )

    private val editHistory = ArrayList<EditStep>()
    var editHistoryIndex by mutableIntStateOf(0)
        private set
    var editHistoryLast by mutableIntStateOf(0)
        private set

    // Every flow a step puts back; editStateSnapshot reads the same ones.
    private val editHistoryFlows: List<MutableStateFlow<*>>
        get() = listOf(
            _editLook, editFrameId, editApplyEffectsToVideo, editSharpening, editNoiseReduction,
            editChromaNoiseReduction, _editAiDenoiseEnabled, editRawExposureCompensation,
            editRawHighlightsAdjustment, editRawShadowsAdjustment, editRawBlackPointCorrection,
            editRawWhitePointCorrection, editRawLensShadingCorrectionEnabled, editRawDROMode, editRawBlackLevelMode,
            editRawCustomBlackLevel, editRawWhiteLevelMode, editRawCustomWhiteLevel, editRawCfaCorrectionMode,
            editRawDcpId, editRawEmbeddedDngProfileId, editRawHncsProfileId, editRawHncsRenderIntent,
            editRawHncsFilmCurveMode, editRawBaselineLutId, editRawRenderingEngine, editRawToneMappingParameters,
            editRawSpectralFilmStock, editRawSpectralFilmPrint, editRawSpectralFilmTuning, editRawFotufilmDocument,
            editComputationalAperture, editBokehStyle, editFocusPointX, editFocusPointY, editCropRect,
            editCropAspectOption, editRotationDegrees, editStraightenDegrees, editMirrorHorizontal, editPortraitQuick,
            editDepthOfField, editDepthModel,
        )

    // RectF and the recipe's curve arrays are mutable: a step keeps its own copies.
    private fun copyEditValue(v: Any?): Any? = when (v) {
        is RectF -> RectF(v)
        is ColorRecipeParams -> v.deepCopy()
        is GalleryEditLook -> v.copy(recipe = v.recipe.deepCopy(), edits = v.edits.copy(base = v.edits.base.deepCopy()))
        else -> v
    }

    private fun captureEditStep(key: Map<String, Any?> = editStateSnapshot()) = EditStep(
        key, editHistoryFlows.map { copyEditValue(it.value) }, appliedPresetId, appliedPresetState,
    )

    private fun resetEditHistory() {
        editHistory.clear()
        if (isEditing) editHistory.add(captureEditStep())
        editHistoryIndex = 0
        editHistoryLast = 0
    }

    /** Adds the current edit state as an undo step, unless it is the step already shown. */
    fun recordEditStep() {
        if (!isEditing || editHistory.isEmpty()) return
        val key = editStateSnapshot()
        if (key == editHistory[editHistoryIndex].key) return
        while (editHistory.lastIndex > editHistoryIndex) editHistory.removeAt(editHistory.lastIndex)
        editHistory.add(captureEditStep(key))
        // shortcut: the oldest steps drop past 100 (a few KB each); make it a setting if anyone runs out.
        if (editHistory.size > 100) editHistory.removeAt(0)
        editHistoryIndex = editHistory.lastIndex
        editHistoryLast = editHistory.lastIndex
    }

    /** The settings that Undo ([back]) or Redo would change, by snapshot key; null when there is no such step. */
    fun editHistoryStepKeys(back: Boolean): Set<String>? {
        val from = editHistory.getOrNull(editHistoryIndex) ?: return null
        val to = editHistory.getOrNull(editHistoryIndex + if (back) -1 else 1) ?: return null
        return from.key.keys.filterTo(LinkedHashSet()) { from.key[it] != to.key[it] }
    }

    /** Undo ([back]) or Redo: puts the edit state of the step before or after back. */
    fun stepEditHistory(back: Boolean) {
        val index = editHistoryIndex + if (back) -1 else 1
        val step = editHistory.getOrNull(index) ?: return
        // The index moves first, so the restored state reads as the current step and records nothing.
        editHistoryIndex = index
        editLutLoadJob?.cancel()
        editHistoryFlows.zip(step.values).forEach { (flow, v) ->
            @Suppress("UNCHECKED_CAST")
            (flow as MutableStateFlow<Any?>).value = copyEditValue(v)
        }
        appliedPresetId = step.presetId
        appliedPresetState = step.presetState
        // A step recorded while its LUT was still loading has no LUT for the preview yet.
        _editLook.value.takeIf { it.lutId != null && it.lutConfig == null }
            ?.let { publishEditLook(it.copy(isLutConfigLoading = false), loadConfig = true) }
    }

    /** The whole edit state, by the keys of [editStateSnapshot]; equal maps mean the photo renders the same. */
    fun editStateKey(): Map<String, Any?> = editStateSnapshot()

    /** The RAW develop's part of the edit state, now or when the editor opened. */
    fun editRawState(open: Boolean = false): Map<String, Any?> =
        (if (open) editOpenState else editStateSnapshot()).filterKeys { it.startsWith("raw") }

    /** A setting's value when the editor opened, by its [editStateSnapshot] key: where its reset returns to. */
    fun editOpenValue(key: String): Any? = editOpenState[key]

    /** The settings changed since the editor opened, by the keys of [editStateSnapshot]. */
    fun editChangedKeys(): Set<String> {
        val now = editStateSnapshot()
        return now.keys.filterTo(HashSet()) { now[it] != editOpenState[it] }
    }

    fun prepareCurrentPhotoForEdit(
        index: Int,
        onReady: () -> Unit,
        onFailure: () -> Unit = {}
    ) {
        prepareEditJob?.cancel()
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                setCurrentPhoto(index)
                val requestedPhoto = getCurrentPhoto()
                if (requestedPhoto == null || requestedPhoto.id in processingPhotos.value) {
                    onFailure()
                    return@launch
                }

                preparingEditPhotoId = requestedPhoto.id
                val requestedTab = selectedTab
                val sourceId = requestedPhoto.relatedPhoto?.id ?: requestedPhoto.id
                if (GalleryManager.isDeferredRawDngPending(sourceId)) {
                    GalleryManager.awaitDeferredRawDng(sourceId)
                    val dngAvailable = withContext(Dispatchers.IO) {
                        GalleryManager.getDngFile(getApplication(), sourceId).isFile
                    }
                    if (!dngAvailable) {
                        onFailure()
                        return@launch
                    }
                }
                if (selectedTab != requestedTab || getCurrentPhoto()?.id != requestedPhoto.id) return@launch
                val prepared = preparePhotoForEdit(requestedPhoto)
                if (prepared) {
                    enterEditMode()
                    onReady()
                } else {
                    onFailure()
                }
            } finally {
                if (prepareEditJob === coroutineContext[Job]) {
                    prepareEditJob = null
                    preparingEditPhotoId = null
                }
            }
        }
        prepareEditJob = job
        job.start()
    }

    private suspend fun preparePhotoForEdit(photo: MediaData): Boolean {
        if (selectedTab != GalleryTab.SYSTEM || !photo.isRawLikeMedia()) return true

        val context = getApplication<Application>()
        loadPhotos(reset = true)
        val importedPhotoId = photo.relatedPhoto?.id
            ?: findPhotonPhotoBySourceUri(photo.uri)?.id
            ?: GalleryManager.importPhoto(context, photo.uri, null)

        if (importedPhotoId == null) {
            PLog.w(TAG, "Unable to import system RAW for editing: ${photo.uri}")
            return false
        }

        loadPhotos(reset = true)
        val importedPhoto = _photos.value.firstOrNull { it.id == importedPhotoId }
        if (importedPhoto != null) {
            linkSystemPhotoToPhoton(photo.id, importedPhoto)
        }
        GalleryManager.loadMetadata(context, importedPhotoId)?.let { metadata ->
            applyPhotoMetadataUpdateToMemory(importedPhotoId, metadata)
            applyMetadataToEditState(metadata)
            _photos.value.firstOrNull { it.id == importedPhotoId }?.let { updatedPhoto ->
                linkSystemPhotoToPhoton(photo.id, updatedPhoto)
            }
        }
        return true
    }

    /**
     * 退出编辑模式
     */
    fun exitEditMode() {
        pendingEditInitialZoom = null
        val editingPhotoId = getCurrentPhoto()?.let { it.relatedPhoto ?: it }?.id
        val canceledBokehJob = bokehJob
        bokehJob = null
        pendingBokehModelChange = null
        canceledBokehJob?.cancel()
        _isBokehProcessing.value = false
        viewModelScope.launch {
            flushPendingEditLutRecipeSync()
            canceledBokehJob?.join()
            if (editingPhotoId != null && !isEditing) {
                withContext(Dispatchers.IO) {
                    GalleryManager.deleteEditBokehFile(getApplication(), editingPhotoId)
                }
            }
        }
        isEditing = false
        resetEditHistory()
        deferEditWrites = false
        rawEditsPending = false
        editChainJob?.cancel()
        editChainSteps.clear()
        editChainBase.value = null
        _editChainBusy.value = false
        // The RAW kept in memory for quick previews is only for this edit.
        viewModelScope.launch { RawDemosaicProcessor.getInstance().clearPreviewDecodes() }
        editVideoSourceProfile = null
        editVideoProfileDetected = false
        editVideoProfileOverride = null
        editSyncAdjustmentsToLut = false
        editLutLoadJob?.cancel()
        _editLook.value = GalleryEditLook()
        editFrameId.value = null
        editApplyEffectsToVideo.value = false
        editCropRect.value = null
        editCropAspectOption.value = CropAspectOption.Original
        editRotationDegrees.value = 0
        editStraightenDegrees.value = 0f
        editMirrorHorizontal.value = false
        editRawExposureCompensation.value = 0f
        editRawHighlightsAdjustment.value = 0f
        editRawShadowsAdjustment.value = 0f
        editRawBlackPointCorrection.value = 0f
        editRawWhitePointCorrection.value = 0f
        editRawLensShadingCorrectionEnabled.value = true
        editRawBlackLevelMode.value = RawCfaCorrection.MODE_DEFAULT
        editRawCustomBlackLevel.value = 0f
        editRawWhiteLevelMode.value = RawWhiteLevelCorrection.MODE_DEFAULT
        editRawCustomWhiteLevel.value = 0f
        editRawCfaCorrectionMode.value = RawCfaCorrection.MODE_DEFAULT
        editRawDROMode.value = "OFF"
        editRawDcpId.value = null
        editRawEmbeddedDngProfileId.value = null
        editRawHncsProfileId.value = HncsProfileManager.DEFAULT_PROFILE_ID
        editRawHncsRenderIntent.value = HncsRenderIntent.Standard
        editRawHncsFilmCurveMode.value = HncsFilmCurveMode.Standard
        editRawBaselineLutId.value = null
        editRawRenderingEngine.value = RawRenderingEngine.AdobeCurve
        editRawToneMappingParameters.value = RawToneMappingParameters.DEFAULT
        editRawSpectralFilmStock.value = null
        editRawSpectralFilmPrint.value = null
        editRawSpectralFilmTuning.value = SpectralFilmTuning.DEFAULT
        editRawFotufilmDocument.value = null
    }

    fun setSyncAdjustmentsToLut(enabled: Boolean) {
        val lutId = editLook.value.lutId
        editSyncAdjustmentsToLut = enabled && lutId != null && !PhotoColorMatch.isId(lutId)
    }

    private fun loadEditLutRecipe(lutId: String?): ColorRecipeParams =
        lutId?.let { id ->
            pendingEditLutRecipeSync[id] ?: runBlocking(Dispatchers.IO) {
                contentRepository.lutManager.loadColorRecipeParams(id)
            }
        } ?: ColorRecipeParams.DEFAULT

    private fun restoreEditLook(metadata: MediaMetadata?): GalleryEditLook {
        val lutId = CameraPreset.normalizeLutId(metadata?.lutId)
        val recipe = metadata?.colorRecipeParams?.deepCopy() ?: loadEditLutRecipe(lutId)
        val edits = PhotoColorRecipeEdits.fromJson(metadata?.photoColorRecipeEdits)
            ?: if (lutId == null) {
                PhotoColorRecipeEdits.withoutLut(recipe)
            } else {
                // 旧照片只记录合成结果。保留拍摄时的外观，后续只跟踪明确的照片调节。
                PhotoColorRecipeEdits(base = recipe)
            }
        return GalleryEditLook(lutId = lutId, recipe = recipe, edits = edits)
    }

    private fun publishEditLook(look: GalleryEditLook, loadConfig: Boolean) {
        editLutLoadJob?.cancel()
        val id = look.lutId
        if (id == null || !loadConfig) {
            _editLook.value = look
            return
        }
        _editLook.value = look.copy(isLutConfigLoading = true)
        editLutLoadJob = viewModelScope.launch {
            val config = withContext(Dispatchers.IO) {
                contentRepository.lutManager.loadLut(id)
            }
            _editLook.update { it.copy(lutConfig = config, isLutConfigLoading = false) }
        }
    }

    fun updatePhotoRecipeParams(update: (ColorRecipeParams) -> ColorRecipeParams) {
        val recipe = editLook.value.recipe
        updatePhotoRecipeParams(recipe, update(recipe))
    }

    fun updatePhotoRecipeParams(displayed: ColorRecipeParams, params: ColorRecipeParams) {
        val changedFields = params.changedRecipeFields(displayed)
        if (changedFields.isEmpty()) return
        val look = editLook.value
        val recipe = look.recipe.copyRecipeFields(params, changedFields)
        val lutId = look.lutId
        if (!editSyncAdjustmentsToLut || lutId == null) {
            _editLook.value = look.withPhotoRecipe(recipe, changedFields)
            return
        }

        val lutRecipe = loadEditLutRecipe(lutId).copyRecipeFields(recipe, changedFields)
        _editLook.value = look.withSyncedRecipe(recipe, changedFields)
        pendingEditLutRecipeSync[lutId] = lutRecipe
        editLutRecipeSyncJob?.cancel()
        editLutRecipeSyncJob = viewModelScope.launch {
            delay(250)
            editLutRecipeSyncJob = null
            flushPendingEditLutRecipeSync()
        }
    }

    fun resetPhotoRecipeParams() {
        _editLook.update { it.resetPhotoRecipe() }
    }

    private suspend fun flushPendingEditLutRecipeSync() {
        editLutRecipeSyncJob?.cancel()
        editLutRecipeSyncJob = null
        editLutRecipeSyncMutex.withLock {
            // 按 LUT 保留尚未落盘的调节，快速切换不会覆盖前一个 LUT 的待保存配方。
            val pending = pendingEditLutRecipeSync.toMap()
            for ((lutId, params) in pending) {
                contentRepository.lutManager.saveColorRecipeParams(lutId, params)
                if (pendingEditLutRecipeSync[lutId] === params) {
                    pendingEditLutRecipeSync.remove(lutId)
                }
            }
        }
    }

    /** The photo's own adjustments; the look's saved recipe changes only with [saveRecipeIntoLook]. */
    fun setPhotoRecipeParams(params: ColorRecipeParams) {
        updatePhotoRecipeParams(editLook.value.recipe, params)
    }

    /**
     * Writes the photo's current adjustments into its look, so the look (on every photo and in the camera) has
     * them from now on. One action; nothing follows later edits. False when there is no look.
     */
    suspend fun saveRecipeIntoLook(): Boolean {
        val look = editLook.value
        val lutId = look.lutId ?: return false
        val recipe = look.recipe.deepCopy()
        flushPendingEditLutRecipeSync()
        contentRepository.lutManager.saveColorRecipeParams(lutId, recipe)
        // The photo now matches its look: none of its adjustments are its own any more.
        _editLook.update { if (it.lutId == lutId) it.copy(edits = PhotoColorRecipeEdits(recipe.deepCopy())) else it }
        return true
    }

    /** The camera preset applied to this photo in this edit, if any (photos don't record their preset). */
    var appliedPresetId by mutableStateOf<String?>(null)
        private set
    private var appliedPresetState: Map<String, Any?> = emptyMap()

    /** Applies a camera preset's look, colour recipe and effects, and frame to the photo being edited. */
    fun applyPresetToEdit(preset: CameraPreset) {
        setEditLut(preset.lutId)
        setPhotoRecipeParams(preset.effects.applyTo(preset.colorRecipe))
        setEditFrame(preset.frameId)
        appliedPresetId = preset.id
        appliedPresetState = editStateSnapshot()
    }

    /** Whether the look, its intensity, the recipe or the frame changed since the preset was applied. */
    fun appliedPresetChanged(): Boolean {
        val now = editStateSnapshot()
        return now.keys.any { key ->
            (key == "look" || key == "lutIntensity" || key == "frame" || key.startsWith("recipe.")) &&
                now[key] != appliedPresetState[key]
        }
    }

    /**
     * 设置 LUT
     */
    private val _isAiColorMatching = MutableStateFlow(false)
    val isAiColorMatching = _isAiColorMatching.asStateFlow()

    /**
     * Matches the photo's colors to the reference of [source] with
     * [com.hinnka.mycamera.ml.AiColorMatcher] and selects the result as this photo's filter. A newly
     * picked image is first saved as a [ColorMatchReferenceStore] record so it can be reused. The
     * LUT belongs to the photo only ([PhotoColorMatch]); it is stored in the photo's directory,
     * with the id of the reference record it was made from, not in the filter library.
     */
    fun applyAiColorMatch(photo: MediaData, source: ColorMatchReferenceStore.Source, onComplete: (Boolean) -> Unit) {
        if (_isAiColorMatching.value || !requireEditPurchase()) return
        _isAiColorMatching.value = true
        viewModelScope.launch {
            val lutId = withContext(Dispatchers.IO) {
                val context = getApplication<Application>()
                var content: Bitmap? = null
                var reference: Bitmap? = null
                try {
                    content = GalleryManager.loadOriginalBitmap(context, photo.id, AI_COLOR_MATCH_MAX_EDGE)
                        ?: GalleryManager.loadBitmap(context, photo.uri, AI_COLOR_MATCH_MAX_EDGE)
                        ?: error("Failed to load photo ${photo.id}")
                    val record = when (source) {
                        is ColorMatchReferenceStore.Source.NewImage ->
                            ColorMatchReferenceStore.add(context, source.uri)
                                ?: error("Failed to save reference image")
                        is ColorMatchReferenceStore.Source.Saved -> source.reference
                    }
                    reference = GalleryManager.loadBitmap(context, Uri.fromFile(record.file), AI_COLOR_MATCH_MAX_EDGE)
                        ?: error("Failed to load reference image ${record.id}")
                    val cube = com.hinnka.mycamera.ml.AiColorMatcher.createCube(context, content, reference, "AI color match")
                    val version = System.currentTimeMillis()
                    val file = GalleryManager.getAiColorMatchFile(context, photo.id, version)
                    val converted = FileOutputStream(file).use { output ->
                        com.hinnka.mycamera.lut.LutConverter.convertCubeToplut(cube.byteInputStream(), output)
                    }
                    check(converted) { "Failed to convert AI color match LUT" }
                    GalleryManager.getAiColorMatchReferenceFile(context, photo.id, version).writeText(record.id)
                    // Keep the match the saved metadata still refers to until the edit is saved.
                    val savedVersion = PhotoColorMatch.parse(GalleryManager.loadMetadata(context, photo.id)?.lutId)
                        ?.takeIf { it.photoId == photo.id }?.version
                    GalleryManager.deleteAiColorMatchFiles(context, photo.id, setOfNotNull(version, savedVersion))
                    PhotoColorMatch.lutId(photo.id, version)
                } catch (e: Exception) {
                    PLog.e(TAG, "AI color match failed", e)
                    null
                } finally {
                    content?.recycle()
                    reference?.recycle()
                }
            }
            _isAiColorMatching.value = false
            if (lutId != null) setEditLut(lutId)
            onComplete(lutId != null)
        }
    }

    /** Id of the reference record the AI color match [lutId] was made from, if known. */
    suspend fun aiColorMatchReferenceId(lutId: String?): String? {
        val ref = PhotoColorMatch.parse(lutId) ?: return null
        return withContext(Dispatchers.IO) {
            val file = GalleryManager.getAiColorMatchReferenceFile(getApplication(), ref.photoId, ref.version)
            file.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
        }
    }

    fun deleteColorMatchReference(id: String) {
        viewModelScope.launch {
            ColorMatchReferenceStore.delete(getApplication(), id)
        }
    }

    fun setEditLut(selectedId: String?) {
        // The built-in "none" look is stored as no look.
        val lutId = CameraPreset.normalizeLutId(selectedId)
        val look = editLook.value
        val isVideo = getCurrentPhoto()?.isVideo == true
        if (look.lutId == lutId) return
        if (lutId != null && isVideo &&
            (editVideoSourceProfile == null || selectableEditLuts.none { it.id == lutId })
        ) return
        editSyncAdjustmentsToLut = false
        // The editor's preview applies the look's LUT itself, for photos too.
        publishEditLook(look.switchLut(lutId, loadEditLutRecipe(lutId)), loadConfig = true)
    }

    /**
     * 预览下一个滤镜（不切换）
     */
    // The sideways swipe on the photo steps through the favourites; with fewer than two, through every look.
    private val swipeLutList: List<LutInfo>
        get() = selectableEditLuts.let { all -> all.filter { it.isFavorite }.takeIf { it.size >= 2 } ?: all }

    fun peekNextLut(): LutInfo? {
        val availableLuts = swipeLutList
        if (availableLuts.isEmpty()) return null
        val currentLut = editLook.value.lutId ?: "none"
        val currentIndex = availableLuts.indexOfFirst { it.id == currentLut }
        val nextIndex = (currentIndex + 1) % availableLuts.size
        return availableLuts[nextIndex]
    }

    /**
     * 预览上一个滤镜（不切换）
     */
    fun peekPreviousLut(): LutInfo? {
        val availableLuts = swipeLutList
        if (availableLuts.isEmpty()) return null
        val currentLut = editLook.value.lutId ?: "none"
        val currentIndex = availableLuts.indexOfFirst { it.id == currentLut }
        val prevIndex = if (currentIndex <= 0) availableLuts.size - 1 else currentIndex - 1
        return availableLuts[prevIndex]
    }

    fun switchToNextLut(): LutInfo? {
        val nextLut = peekNextLut() ?: return null
        setEditLut(nextLut.id)
        return nextLut
    }

    fun switchToPreviousLut(): LutInfo? {
        val previousLut = peekPreviousLut() ?: return null
        setEditLut(previousLut.id)
        return previousLut
    }


    /**
     * 设置边框
     */
    fun setEditFrame(frameId: String?) {
        editFrameId.value = frameId
    }

    suspend fun getEditCustomProperties(frameId: String): Map<String, String> {
        return contentRepository.frameManager.loadCustomProperties(frameId)
    }

    /**
     * 保存当前边框的自定义属性到持久化存储
     */
    fun saveEditCustomProperties(properties: Map<String, String>) {
        currentMediaMetadata = currentMediaMetadata?.let { current ->
            current.copy(
                customProperties = RawMgcTuningSnr.preserveCaptureProperties(current.customProperties, properties),
            )
        }
        viewModelScope.launch {
            editFrameId.value?.let {
                contentRepository.frameManager.saveCustomProperties(
                    it,
                    RawMgcTuningSnr.preserveCaptureProperties(emptyMap(), properties),
                )
            }
        }
    }

    /**
     * 复制当前编辑页中实际生效的后期设置。RAW 开发参数刻意不进入剪贴板，
     * 避免粘贴后改变目标照片的 RAW 开发结果并触发重新刷新。
     *
     * 色彩配方保存为当前有效值，而不是继续引用 LUT 的默认值，确保复制后即使 LUT
     * 的全局配方发生变化，粘贴结果仍与复制时看到的画面一致。
     */
    fun copyCurrentEditSettings(customProperties: Map<String, String>) {
        val normalizedCrop = editCropRect.value?.let(::RectF)
        val sourceIsRaw = getCurrentPhoto()?.let(::isRawMedia) == true
        val look = editLook.value
        val lutId = PhotoColorMatch.transferable(look.lutId)
        copiedEditSettings = CopiedEditSettings(
            metadata = MediaMetadata(
                lutId = lutId,
                colorRecipeParams = look.recipe.deepCopy(),
                photoColorRecipeEdits = look.copiedRecipeEdits(lutId),
                sharpening = editSharpening.value.takeUnless { sourceIsRaw },
                noiseReduction = editNoiseReduction.value.takeUnless { sourceIsRaw },
                chromaNoiseReduction =
                    editChromaNoiseReduction.value.takeUnless { sourceIsRaw },
                frameId = editFrameId.value,
                customProperties = customProperties - VideoColorMetadata.OVERRIDE_KEY,
                computationalAperture = editComputationalAperture.value,
                computationalBokehStyle = editBokehStyle.value.persistedName,
                computationalDepthModel = editDepthModel.value.persistedName,
                focusPointX = editFocusPointX.value,
                focusPointY = editFocusPointY.value,
                postRotationDegrees = editRotationDegrees.value,
                postStraightenDegrees = editStraightenDegrees.value,
                postMirrorHorizontal = editMirrorHorizontal.value,
                applyEffectsToVideo = editApplyEffectsToVideo.value
            ),
            normalizedCropRect = normalizedCrop
        )
        _hasCopiedEditSettings.value = true
    }

    /**
     * 以 [base] 为底，用当前编辑页实际生效的设置生成预设。
     *
     * 照片携带的 LUT、色彩配方、独立效果与边框总是覆盖底稿；照片裁切后的画幅
     * 命中内置画幅时一并写入。RAW 开发参数仅在源照片为 RAW 时覆盖，非 RAW
     * 照片没有这些参数，保留底稿值。
     */
    fun createPresetFromCurrentEdit(base: CameraPreset): CameraPreset {
        val sourcePhoto = getCurrentPhoto()?.let { it.relatedPhoto ?: it }
        val sourceIsRaw = sourcePhoto?.let(::isRawMedia) == true
        val look = editLook.value
        val effectiveRecipe = look.recipe
        val lookPreset = base.copy(
            lutId = PhotoColorMatch.transferable(look.lutId),
            colorRecipe = effectiveRecipe.withoutIndependentEffects(),
            effects = effectiveRecipe.toEffectParams(),
            frameId = editFrameId.value,
            aspectRatio = sourcePhoto?.let(::resolveEditedAspectRatio)?.name ?: base.aspectRatio,
        )
        if (!sourceIsRaw) return lookPreset

        val toneMapping = editRawToneMappingParameters.value
        return lookPreset.copy(
            rawDcpId = editRawDcpId.value,
            rawDcpIdsByLens = emptyMap(),
            rawHncsProfileId = editRawHncsProfileId.value,
            rawHncsRenderIntent = editRawHncsRenderIntent.value.assetValue,
            rawHncsFilmCurveMode = editRawHncsFilmCurveMode.value.persistedValue,
            rawRenderingEngine = editRawRenderingEngine.value.name,
            rawMaxSharpening = editSharpening.value,
            rawMaxNoiseReduction = editNoiseReduction.value,
            rawMaxChromaNoiseReduction = editChromaNoiseReduction.value,
            rawExposureCompensation = editRawExposureCompensation.value,
            rawHighlightsAdjustment = editRawHighlightsAdjustment.value,
            rawShadowsAdjustment = editRawShadowsAdjustment.value,
            rawBlackPointCorrection = editRawBlackPointCorrection.value,
            rawWhitePointCorrection = editRawWhitePointCorrection.value,
            rawOppoMasterToneMap = toneMapping.useOppoMasterToneMap,
            rawLumixPhotoStyle = toneMapping.lumixPhotoStyle.assetName,
            rawCanonPictureStyle = toneMapping.canonPictureStyle.persistedValue,
            rawCanonExposureCompensationEv = toneMapping.canonExposureCompensationEv,
            rawLumixColorMatchingEnabled = toneMapping.lumixColorMatchingEnabled,
            rawHncsColorMatchingEnabled = toneMapping.hncsColorMatchingEnabled,
            rawCanonUseR5ColorMatrix = toneMapping.canonUseR5ColorMatrix,
            rawLeicaUseM9ColorMatrix = toneMapping.leicaUseM9ColorMatrix,
            rawAgxBlackRelativeExposure = toneMapping.agxBlackRelativeExposure,
            rawAgxWhiteRelativeExposure = toneMapping.agxWhiteRelativeExposure,
            rawAgxToe = toneMapping.agxToe,
            rawAgxShoulder = toneMapping.agxShoulder,
            rawFilmicBlackRelativeExposure = toneMapping.filmicBlackRelativeExposure,
            rawFilmicWhiteRelativeExposure = toneMapping.filmicWhiteRelativeExposure,
            rawSpectralFilmStock = editRawSpectralFilmStock.value,
            rawSpectralFilmPrint = editRawSpectralFilmPrint.value,
            rawFotufilmDocument = FotufilmDocumentStorage.encode(editRawFotufilmDocument.value),
            rawDROMode = editRawDROMode.value,
            rawBaselineLutId = editRawBaselineLutId.value,
        )
    }

    /**
     * The ratio choice a crop of [rect] matches on a turned and straightened [width] x [height] photo: Original
     * when it has the photo's own shape ([sourceAspect]), a built-in ratio in either orientation, else Free.
     */
    private fun cropOptionFor(rect: RectF?, width: Int, height: Int, sourceAspect: Float): CropAspectOption {
        if (rect == null || width <= 0 || height <= 0 || rect.height() <= 0f) return CropAspectOption.Original
        val shape = rect.width() * width / (rect.height() * height)
        fun close(target: Float) = kotlin.math.abs(shape - target) / target < ASPECT_RATIO_MATCH_TOLERANCE
        if (close(sourceAspect)) return CropAspectOption.Original
        for (r in AspectRatio.entries) {
            if (close(r.widthRatio.toFloat() / r.heightRatio)) return CropAspectOption.FromAspectRatio(r)
            if (close(r.heightRatio.toFloat() / r.widthRatio)) {
                return CropAspectOption.Custom(r.heightRatio.toFloat(), r.widthRatio.toFloat())
            }
        }
        return CropAspectOption.Free
    }

    /** 按旋转、拉直与裁切后的成片长短边比匹配内置画幅，与方向无关；不命中时返回 null。 */
    private fun resolveEditedAspectRatio(photo: MediaData): AspectRatio? {
        val metadata = photo.metadata
        val baseWidth = metadata?.width?.takeIf { it > 0 } ?: photo.width
        val baseHeight = metadata?.height?.takeIf { it > 0 } ?: photo.height
        val (editedWidth, editedHeight) = PostEditGeometry.editedDimensions(
            baseWidth,
            baseHeight,
            editRotationDegrees.value,
            editStraightenDegrees.value
        )
        if (editedWidth <= 0 || editedHeight <= 0) return null
        val crop = editCropRect.value
        val width = editedWidth * (crop?.width() ?: 1f)
        val height = editedHeight * (crop?.height() ?: 1f)
        if (width <= 0f || height <= 0f) return null
        val ratio = maxOf(width, height) / minOf(width, height)
        return AspectRatio.entries.firstOrNull { candidate ->
            val candidateRatio = maxOf(candidate.widthRatio, candidate.heightRatio).toFloat() /
                minOf(candidate.widthRatio, candidate.heightRatio)
            kotlin.math.abs(ratio - candidateRatio) / candidateRatio < ASPECT_RATIO_MATCH_TOLERANCE
        }
    }

    /**
     * 从详情页复制照片已经保存的后期设置。
     */
    fun copyPhotoSettings(
        photo: MediaData,
        onComplete: (Boolean) -> Unit = {}
    ) {
        viewModelScope.launch {
            try {
                val context = getApplication<Application>()
                val sourcePhoto = photo.relatedPhoto ?: photo
                val sourceIsRaw = isRawMedia(photo)
                val metadata = withContext(Dispatchers.IO) {
                    GalleryManager.loadMetadata(context, sourcePhoto.id)
                        ?: sourcePhoto.metadata
                        ?: photo.metadata
                        ?: if (selectedTab == GalleryTab.SYSTEM) {
                            MediaMetadata.fromUri(context, photo.uri)
                        } else {
                            null
                        }
                } ?: run {
                    onComplete(false)
                    return@launch
                }
                val look = restoreEditLook(metadata)
                val lutId = PhotoColorMatch.transferable(look.lutId)
                val hasRecipe = metadata.colorRecipeParams != null || look.lutId != null
                val baseWidth = metadata.width.takeIf { it > 0 } ?: sourcePhoto.width
                val baseHeight = metadata.height.takeIf { it > 0 } ?: sourcePhoto.height
                val (cropWidth, cropHeight) = PostEditGeometry.editedDimensions(
                    baseWidth,
                    baseHeight,
                    metadata.postRotationDegrees,
                    metadata.postStraightenDegrees
                )
                val normalizedCrop = metadata.postCropRegion
                    ?.takeIf { cropWidth > 0 && cropHeight > 0 }
                    ?.let { crop ->
                        RectF(
                            crop.left.toFloat() / cropWidth,
                            crop.top.toFloat() / cropHeight,
                            crop.right.toFloat() / cropWidth,
                            crop.bottom.toFloat() / cropHeight
                        )
                    }

                copiedEditSettings = CopiedEditSettings(
                    metadata = MediaMetadata(
                        lutId = lutId,
                        colorRecipeParams = look.recipe.deepCopy().takeIf { hasRecipe },
                        photoColorRecipeEdits = if (hasRecipe) look.copiedRecipeEdits(lutId) else null,
                        sharpening = metadata.sharpening.takeUnless { sourceIsRaw },
                        noiseReduction = metadata.noiseReduction.takeUnless { sourceIsRaw },
                        chromaNoiseReduction =
                            metadata.chromaNoiseReduction.takeUnless { sourceIsRaw },
                        frameId = metadata.frameId,
                        customProperties = metadata.customProperties - VideoColorMetadata.OVERRIDE_KEY,
                        computationalAperture = metadata.computationalAperture,
                        computationalBokehStyle = metadata.computationalBokehStyle,
                        computationalDepthModel = metadata.computationalDepthModel,
                        focusPointX = metadata.focusPointX,
                        focusPointY = metadata.focusPointY,
                        postRotationDegrees = metadata.postRotationDegrees,
                        postStraightenDegrees = metadata.postStraightenDegrees,
                        postMirrorHorizontal = metadata.postMirrorHorizontal,
                        applyEffectsToVideo = metadata.applyEffectsToVideo
                    ),
                    normalizedCropRect = normalizedCrop
                )
                _hasCopiedEditSettings.value = true
                onComplete(true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PLog.e(TAG, "Failed to copy settings from photo ${photo.id}", e)
                onComplete(false)
            }
        }
    }

    /**
     * 将已复制设置放入当前编辑态；返回边框自定义属性供编辑页同步本地预览状态。
     */
    fun pasteCopiedEditSettingsToCurrentEdit(): Map<String, String>? {
        if (isSavingEditMetadata) return null
        val copied = copiedEditSettings ?: return null
        val settings = copied.metadata
        val canPasteBokeh = isPurchased.value

        viewModelScope.launch {
            flushPendingEditLutRecipeSync()
        }
        editSyncAdjustmentsToLut = false

        publishEditLook(restoreEditLook(settings), loadConfig = true)
        editFrameId.value = settings.frameId
        val targetIsRaw = getCurrentPhoto()?.let(::isRawMedia) == true
        if (!targetIsRaw) {
            settings.sharpening?.let { editSharpening.value = it }
            settings.noiseReduction?.let {
                editNoiseReduction.value = DenoiseStrength.clamp(it)
            }
            settings.chromaNoiseReduction?.let {
                editChromaNoiseReduction.value = DenoiseStrength.clamp(it)
            }
        }
        if (canPasteBokeh) {
            editComputationalAperture.value = settings.computationalAperture
            editBokehStyle.value = BokehStyle.fromPersistedName(settings.computationalBokehStyle)
            editFocusPointX.value = settings.focusPointX
            editFocusPointY.value = settings.focusPointY
        }
        editRotationDegrees.value =
            PostEditGeometry.normalizeRotation(settings.postRotationDegrees)
        editStraightenDegrees.value =
            PostEditGeometry.normalizeStraightenDegrees(settings.postStraightenDegrees)
        editMirrorHorizontal.value = settings.postMirrorHorizontal
        editCropRect.value = copied.normalizedCropRect?.let(::RectF)
        editCropAspectOption.value = resolveCurrentEditBaseDimensions()?.let { (bw, bh) ->
            val (cw, ch) = PostEditGeometry.editedDimensions(bw, bh, editRotationDegrees.value, editStraightenDegrees.value)
            val (rw, rh) = PostEditGeometry.rotatedDimensions(bw, bh, editRotationDegrees.value)
            cropOptionFor(editCropRect.value, cw, ch, rw.toFloat() / rh.coerceAtLeast(1))
        } ?: CropAspectOption.Original
        editApplyEffectsToVideo.value = settings.applyEffectsToVideo
        val targetMetadata = currentMediaMetadata ?: MediaMetadata()
        val properties = PhotoStacks.keepStackOf(
            targetMetadata.customProperties,
            RawMgcTuningSnr.preserveCaptureProperties(
                original = targetMetadata.customProperties,
                edited = settings.customProperties,
            ),
        )
        currentMediaMetadata = targetMetadata.copy(customProperties = properties)

        clearIncompatibleVideoLut()
        if (canPasteBokeh) setDepthModel(settings.bokehDepthModel)
        return properties
    }

    private fun ColorRecipeParams.deepCopy(): ColorRecipeParams {
        return copy(
            masterCurvePoints = masterCurvePoints?.copyOf(),
            redCurvePoints = redCurvePoints?.copyOf(),
            greenCurvePoints = greenCurvePoints?.copyOf(),
            blueCurvePoints = blueCurvePoints?.copyOf()
        )
    }

    private fun GalleryEditLook.copiedRecipeEdits(transferableLutId: String?): String =
        (if (transferableLutId == lutId) edits else PhotoColorRecipeEdits.withoutLut(recipe)).toJson()

    /**
     * 设置锐化强度
     */
    fun setSharpening(value: Float) {
        editSharpening.value = value
    }

    /**
     * 设置降噪强度
     */
    fun setNoiseReduction(value: Float) {
        editNoiseReduction.value = DenoiseStrength.clamp(value)
    }

    /**
     * 设置减少杂色强度
     */
    fun setChromaNoiseReduction(value: Float) {
        if (hasAppliedAiDenoise() && !requireEditPurchase()) return
        editChromaNoiseReduction.value = DenoiseStrength.clamp(value)
    }

    private suspend fun loadRawBaselineRecipeParams(lutId: String?): ColorRecipeParams? {
        return lutId?.let {
            contentRepository.lutManager.loadColorRecipeParams(
                it,
                BaselineColorCorrectionTarget.RAW
            )
        }
    }

    /**
     * The editor's RAW settings as they are now, to apply onto a photo's metadata: for writing them, or for the
     * quick preview develop that writes nothing. [baselineRecipeParams] is the base look's recipe, when known.
     */
    private fun rawEditApplier(): (MediaMetadata, ColorRecipeParams?) -> MediaMetadata {
        val sharpening = editSharpening.value
        val noiseReduction = editNoiseReduction.value
        val chromaNoiseReduction = editChromaNoiseReduction.value
        val exposure = editRawExposureCompensation.value
        val highlights = editRawHighlightsAdjustment.value
        val shadows = editRawShadowsAdjustment.value
        val blackPoint = editRawBlackPointCorrection.value
        val whitePoint = editRawWhitePointCorrection.value
        val lensShadingCorrectionEnabled = editRawLensShadingCorrectionEnabled.value
        val droMode = editRawDROMode.value
        val blackLevelMode = editRawBlackLevelMode.value
        val customBlackLevel = editRawCustomBlackLevel.value
        val whiteLevelMode = editRawWhiteLevelMode.value
        val customWhiteLevel = editRawCustomWhiteLevel.value
        val cfaCorrectionMode = editRawCfaCorrectionMode.value
        val dcpId = editRawDcpId.value
        val embeddedDngProfileId = editRawEmbeddedDngProfileId.value
        val hncsProfileId = editRawHncsProfileId.value
        val hncsRenderIntent = editRawHncsRenderIntent.value
        val hncsFilmCurveMode = editRawHncsFilmCurveMode.value
        val baselineLutId = editRawBaselineLutId.value
        val rawColorEngine = editRawRenderingEngine.value
        val rawToneMappingParameters = editRawToneMappingParameters.value.normalized()
        val spectralFilmStock = editRawSpectralFilmStock.value
        val spectralFilmPrint = editRawSpectralFilmPrint.value
        val spectralFilmTuning = editRawSpectralFilmTuning.value
        val fotufilmDocument = editRawFotufilmDocument.value

        return { current, baselineRecipeParams ->
            current.copy(
                sharpening = sharpening,
                noiseReduction = noiseReduction,
                chromaNoiseReduction = chromaNoiseReduction,
                rawExposureCompensation = exposure,
                rawAutoExposure = false,
                rawHighlightsAdjustment = highlights,
                rawShadowsAdjustment = shadows,
                rawBlackPointCorrection = blackPoint,
                rawWhitePointCorrection = whitePoint,
                rawLensShadingCorrectionEnabled = lensShadingCorrectionEnabled,
                rawBlackLevelMode = blackLevelMode,
                rawCustomBlackLevel = customBlackLevel,
                rawWhiteLevelMode = whiteLevelMode,
                rawCustomWhiteLevel = customWhiteLevel,
                rawCfaCorrectionMode = cfaCorrectionMode,
                droMode = droMode,
                rawDcpId = dcpId,
                rawEmbeddedDngProfileId = embeddedDngProfileId,
                rawHncsProfileId = hncsProfileId,
                rawHncsRenderIntent = hncsRenderIntent,
                rawHncsFilmCurveMode = hncsFilmCurveMode,
                baselineTarget = baselineLutId?.let { BaselineColorCorrectionTarget.RAW },
                baselineLutId = baselineLutId,
                baselineColorRecipeParams = baselineRecipeParams,
                rawRenderingEngine = rawColorEngine,
                rawToneMappingParameters = rawToneMappingParameters,
                spectralFilmStock = spectralFilmStock,
                spectralFilmPrint = spectralFilmPrint,
                spectralFilmParameters = spectralFilmTuning.encodeParameters(),
                fotufilmDocument = FotufilmDocumentStorage.encode(fotufilmDocument)
            )
        }
    }

    /** While the editor is open, RAW changes only develop a quick preview; Save writes them ([writeRawEdits]). */
    var deferEditWrites = false
    var rawEditsPending by mutableStateOf(false)
        private set

    /** The photo's metadata with the editor's RAW settings, unsaved: what the quick preview develops. */
    fun editRawPreviewMetadata(mediaData: MediaData): MediaMetadata =
        rawEditApplier()(mediaData.metadata ?: currentMediaMetadata ?: MediaMetadata(), null)

    /** Writes the editor's RAW settings to the photo (on Save, or before a forced re-render). */
    fun writeRawEdits(mediaData: MediaData, onComplete: ((Boolean) -> Unit)? = null) {
        rawEditsPending = false
        writeRawEditMetadata(mediaData, onComplete)
    }

    private fun persistRawEditMetadata(
        mediaData: MediaData,
        onComplete: ((Boolean) -> Unit)? = null,
    ) {
        if (deferEditWrites) {
            rawEditsPending = true
            onComplete?.invoke(true)
            return
        }
        writeRawEditMetadata(mediaData, onComplete)
    }

    private fun writeRawEditMetadata(
        mediaData: MediaData,
        onComplete: ((Boolean) -> Unit)? = null,
    ) {
        val apply = rawEditApplier()
        val baselineLutId = editRawBaselineLutId.value
        val droMode = editRawDROMode.value
        val noiseReduction = editNoiseReduction.value
        val chromaNoiseReduction = editChromaNoiseReduction.value
        val rawToneMappingParameters = editRawToneMappingParameters.value.normalized()
        viewModelScope.launch {
            val context = getApplication<Application>()
            val baselineRecipeParams = loadRawBaselineRecipeParams(baselineLutId)
            PLog.d(
                TAG,
                "persist RAW edit metadata: ${mediaData.id}, dro=$droMode, noise=$noiseReduction, " +
                    "chromaNoise=$chromaNoiseReduction, " +
                    "profileToneMap=${rawToneMappingParameters.profileToneMapMode}"
            )
            val updated = GalleryManager.updateMetadata(context, mediaData.id) { current -> apply(current, baselineRecipeParams) }
            withContext(Dispatchers.Main) {
                if (updated != null) {
                    withContext(Dispatchers.IO) {
                        GalleryManager.patchDngCorrections(context, mediaData.id, updated)
                    }
                    invalidatePreviewCache(mediaData.id)
                    GalleryManager.deleteDetailHdrFile(context, mediaData.id)
                    if (currentPhotoMetadataId == mediaData.id || currentMediaMetadata != null) {
                        currentMediaMetadata = updated
                        currentPhotoMetadataId = mediaData.id
                    }
                    mediaData.metadata = updated
                    _photos.value = _photos.value.map { photo ->
                        if (photo.id == mediaData.id) photo.copy(metadata = updated) else photo
                    }
                    if (_latestPhoto.value?.id == mediaData.id) {
                        _latestPhoto.value = _latestPhoto.value?.copy(metadata = updated)
                    }
                }
                onComplete?.invoke(updated != null)
            }
        }
    }

    fun persistCurrentRawEditMetadata(mediaData: MediaData, onComplete: ((Boolean) -> Unit)? = null) {
        persistRawEditMetadata(mediaData, onComplete)
    }

    fun saveRawToneMappingParameters(
        mediaData: MediaData,
        value: RawToneMappingParameters,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        val updated = value.normalized()
        editRawToneMappingParameters.value = updated
        persistRawEditMetadata(
            mediaData = mediaData,
            onComplete = onComplete,
        )
    }

    fun selectRawAdaptiveExposureModeForEdit(mode: RawAdaptiveExposureMode) {
        editRawToneMappingParameters.value = editRawToneMappingParameters.value
            .withAdaptiveExposureMode(mode)
    }

    /** Selects one embedded DNG profile; the caller commits the combined edit state. */
    fun selectRawEmbeddedDngProfileForEdit(profileId: String, hasProfileGainTableMap: Boolean) {
        editRawDcpId.value = null
        editRawEmbeddedDngProfileId.value = profileId
        var updatedToneMapping = editRawToneMappingParameters.value
            .withProfileToneMapMode(RawProfileToneMapMode.Profile)
        if (hasProfileGainTableMap) {
            updatedToneMapping = updatedToneMapping.withAdaptiveExposureMode(RawAdaptiveExposureMode.OFF)
        }
        editRawToneMappingParameters.value = updatedToneMapping
    }

    // The RAW render's tone values. They only set the edit state, so a ruler can move through many values
    // without writing the photo's file each time; the editor saves and re-renders once, when the finger lifts
    // (persistCurrentRawEditMetadata).
    fun setRawExposureCompensation(value: Float) {
        editRawExposureCompensation.value = value
    }

    fun setRawHighlightsAdjustment(value: Float) {
        editRawHighlightsAdjustment.value = value
    }

    fun setRawShadowsAdjustment(value: Float) {
        editRawShadowsAdjustment.value = value
    }

    fun setRawBlackPointCorrection(value: Float) {
        editRawBlackPointCorrection.value = value
    }

    fun setRawWhitePointCorrection(value: Float) {
        editRawWhitePointCorrection.value = value
    }

    fun saveRawDROModeValue(mediaData: MediaData, mode: String, onComplete: ((Boolean) -> Unit)? = null) {
        val resolvedMode = RawProcessingPreferences.DROMode.fromPersistedName(mode)
        editRawDROMode.value = resolvedMode.name
        persistRawEditMetadata(mediaData, onComplete)
    }

    fun saveRawLensShadingCorrectionEnabled(
        mediaData: MediaData,
        enabled: Boolean,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        editRawLensShadingCorrectionEnabled.value = enabled
        persistRawEditMetadata(mediaData, onComplete)
    }

    fun saveRawBlackLevelMode(mediaData: MediaData, mode: String, onComplete: ((Boolean) -> Unit)? = null) {
        editRawBlackLevelMode.value = mode
        persistRawEditMetadata(mediaData, onComplete)
    }

    fun saveRawCustomBlackLevel(mediaData: MediaData, value: Float, onComplete: ((Boolean) -> Unit)? = null) {
        editRawCustomBlackLevel.value = value
        persistRawEditMetadata(mediaData, onComplete)
    }

    fun saveRawWhiteLevelMode(mediaData: MediaData, mode: String, onComplete: ((Boolean) -> Unit)? = null) {
        editRawWhiteLevelMode.value = mode
        persistRawEditMetadata(mediaData, onComplete)
    }

    fun saveRawCustomWhiteLevel(mediaData: MediaData, value: Float, onComplete: ((Boolean) -> Unit)? = null) {
        editRawCustomWhiteLevel.value = value
        persistRawEditMetadata(mediaData, onComplete)
    }

    fun saveRawCfaCorrectionMode(mediaData: MediaData, mode: String, onComplete: ((Boolean) -> Unit)? = null) {
        editRawCfaCorrectionMode.value = mode
        persistRawEditMetadata(mediaData, onComplete)
    }

    fun saveRawDcpSelection(mediaData: MediaData, dcpId: String?, onComplete: ((Boolean) -> Unit)? = null) {
        editRawDcpId.value = dcpId
        if (dcpId != null) {
            editRawEmbeddedDngProfileId.value = null
            editRawToneMappingParameters.value = editRawToneMappingParameters.value
                .withProfileToneMapMode(RawProfileToneMapMode.Profile)
        }
        persistRawEditMetadata(mediaData, onComplete)
    }

    fun saveRawHncsFilmCurveMode(
        mediaData: MediaData,
        mode: HncsFilmCurveMode,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        editRawHncsFilmCurveMode.value = mode
        persistRawEditMetadata(mediaData, onComplete)
    }

    fun saveRawBaselineLutSelection(mediaData: MediaData, lutId: String?, onComplete: ((Boolean) -> Unit)? = null) {
        editRawBaselineLutId.value = lutId
        persistRawEditMetadata(mediaData, onComplete)
    }

    fun saveRawColorEngine(mediaData: MediaData, engine: RawRenderingEngine, onComplete: ((Boolean) -> Unit)? = null) {
        editRawRenderingEngine.value = engine
        if (engine == RawRenderingEngine.Spektrafilm) {
            if (editRawSpectralFilmStock.value == null) {
                editRawSpectralFilmStock.value = "kodak_portra_400"
            }
            if (editRawSpectralFilmPrint.value == null) {
                editRawSpectralFilmPrint.value = "kodak_portra_endura"
            }
        }
        if (engine == RawRenderingEngine.Fotufilm && editRawFotufilmDocument.value == null) {
            editRawFotufilmDocument.value = FotufilmDocumentStorage.defaultDocument()
        }
        persistRawEditMetadata(mediaData, onComplete)
    }

    fun saveRawFotufilmDocument(
        mediaData: MediaData,
        document: FotufilmDocument?,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        editRawFotufilmDocument.value = document
        persistRawEditMetadata(mediaData, onComplete)
    }

    /**
     * The photo's stored Fotufilm document, else the default film when it renders with Fotufilm
     * (as the Spektrafilm edit state falls back to a default stock).
     */
    private fun resolveEditFotufilmDocument(metadata: MediaMetadata): FotufilmDocument? {
        return FotufilmDocumentStorage.decode(metadata.fotufilmDocument, "photo metadata")
            ?: if (metadata.rawRenderingEngine == RawRenderingEngine.Fotufilm) {
                FotufilmDocumentStorage.defaultDocument()
            } else {
                null
            }
    }

    fun saveRawSpectralFilmPrint(mediaData: MediaData, print: String?, onComplete: ((Boolean) -> Unit)? = null) {
        editRawSpectralFilmPrint.value = print
        persistRawEditMetadata(mediaData, onComplete)
    }

    fun saveRawSpectralFilmSelection(
        mediaData: MediaData,
        selection: SpectralFilmSelection?,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        editRawSpectralFilmStock.value = selection?.id
        editRawSpectralFilmTuning.value = selection?.tuning?.normalized() ?: SpectralFilmTuning.DEFAULT
        persistRawEditMetadata(mediaData, onComplete)
    }

    suspend fun importRawDcp(uri: Uri): DcpInfo? {
        val importedId = withContext(Dispatchers.IO) {
            contentRepository.getCustomImportManager().importDcp(uri)
        } ?: return null
        contentRepository.refreshCustomContent()
        return contentRepository.getAvailableDcps().firstOrNull { it.id == importedId }?.also {
            editRawDcpId.value = it.id
            editRawEmbeddedDngProfileId.value = null
        }
    }

    suspend fun importRawDcps(uris: List<Uri>): List<DcpInfo> {
        if (uris.isEmpty()) return emptyList()
        val importedIds = withContext(Dispatchers.IO) {
            uris.mapNotNull { uri ->
                contentRepository.getCustomImportManager().importDcp(uri)
            }
        }
        if (importedIds.isEmpty()) return emptyList()

        contentRepository.refreshCustomContent()
        val dcpById = contentRepository.getAvailableDcps().associateBy { it.id }
        val importedDcps = importedIds.mapNotNull { dcpById[it] }
        importedDcps.lastOrNull()?.let {
            editRawDcpId.value = it.id
            editRawEmbeddedDngProfileId.value = null
        }
        return importedDcps
    }

    fun deleteRawDcp(mediaData: MediaData, dcpId: String, onComplete: (Boolean) -> Unit) {
        viewModelScope.launch {
            val success = withContext(Dispatchers.IO) {
                contentRepository.getCustomImportManager().deleteCustomDcp(dcpId)
            }
            if (success) {
                if (editRawDcpId.value == dcpId) {
                    editRawDcpId.value = null
                    persistRawEditMetadata(mediaData)
                }
                contentRepository.refreshCustomContent()
            }
            onComplete(success)
        }
    }

    /**
     * 设置裁剪矩形（归一化坐标 0-1）
     */
    fun setCropRect(rect: RectF?) {
        editCropRect.value = normalizeEditCropRect(rect)
    }

    /**
     * 设置裁剪比例选项。
     *
     * 系统相册中的 RAW 会先导入为 Photon 副本再进入编辑，外层系统条目的尺寸/方向
     * 可能与实际编辑预览不同，因此裁剪框必须使用实际编辑源的元数据坐标系。
     */
    fun setCropAspectOption(option: CropAspectOption) {
        editCropAspectOption.value = option
        val photo = getCurrentPhoto()?.let { it.relatedPhoto ?: it } ?: return
        val baseWidth = photo.metadata?.width?.takeIf { it > 0 }
            ?: currentMediaMetadata?.width?.takeIf { it > 0 }
            ?: photo.width
        val baseHeight = photo.metadata?.height?.takeIf { it > 0 }
            ?: currentMediaMetadata?.height?.takeIf { it > 0 }
            ?: photo.height
        val (straightenSourceWidth, straightenSourceHeight) = PostEditGeometry.rotatedDimensions(
            baseWidth,
            baseHeight,
            editRotationDegrees.value
        )
        val (w, h) = PostEditGeometry.straightenedDimensions(
            straightenSourceWidth,
            straightenSourceHeight,
            editStraightenDegrees.value
        )
        if (w > 0 && h > 0) {
            val selectedPixelAspect = when (option) {
                CropAspectOption.Free -> null
                CropAspectOption.Original ->
                    straightenSourceWidth.toFloat() / straightenSourceHeight
                else -> option.getAspectRatioValue(
                    straightenSourceWidth,
                    straightenSourceHeight
                )
            }
            val cropBounds = selectedPixelAspect?.let { aspect ->
                PostEditGeometry.straightenSafeCropRectForAspect(
                    width = straightenSourceWidth,
                    height = straightenSourceHeight,
                    straightenDegrees = editStraightenDegrees.value,
                    pixelAspect = aspect
                )
            } ?: PostEditGeometry.straightenSafeCropRect(
                straightenSourceWidth,
                straightenSourceHeight,
                editStraightenDegrees.value
            )
            editCropRect.value = calculateInitialCropRect(
                imageWidth = w,
                imageHeight = h,
                aspectOption = option,
                cropBounds = cropBounds,
                originalAspectRatio = straightenSourceWidth.toFloat() / straightenSourceHeight
            )
        }
    }

    fun setStraightenDegrees(degrees: Float) {
        val normalized = PostEditGeometry.normalizeStraightenDegrees(degrees)
        val previous = editStraightenDegrees.value
        if (normalized == previous) return

        resolveCurrentEditBaseDimensions()?.let { (baseWidth, baseHeight) ->
            val (sourceWidth, sourceHeight) = PostEditGeometry.rotatedDimensions(
                baseWidth,
                baseHeight,
                editRotationDegrees.value
            )
            editCropRect.value = PostEditGeometry.remapCropRectForStraighten(
                rect = editCropRect.value,
                width = sourceWidth,
                height = sourceHeight,
                oldDegrees = previous,
                newDegrees = normalized
            )
        }
        editStraightenDegrees.value = normalized
    }

    fun rotateEditClockwise() {
        editCropRect.value = editCropRect.value?.let {
            PostEditGeometry.rotateNormalizedRect(it, 90)
        }
        editCropAspectOption.value = when (val option = editCropAspectOption.value) {
            is CropAspectOption.FromAspectRatio -> CropAspectOption.Custom(
                option.heightRatio,
                option.widthRatio
            )
            is CropAspectOption.Custom -> CropAspectOption.Custom(
                option.heightRatio,
                option.widthRatio
            )
            else -> option
        }
        editRotationDegrees.value = PostEditGeometry.rotationAfterClockwiseTurn(
            rotationDegrees = editRotationDegrees.value,
            mirrorHorizontal = editMirrorHorizontal.value
        )
    }

    fun toggleEditHorizontalMirror() {
        editCropRect.value = editCropRect.value?.let {
            PostEditGeometry.mirrorNormalizedRectHorizontally(it)
        }
        editStraightenDegrees.value = -editStraightenDegrees.value
        editMirrorHorizontal.value = !editMirrorHorizontal.value
    }

    /**
     * 重置裁剪
     */
    fun resetCrop() {
        editCropRect.value = null
        editCropAspectOption.value = CropAspectOption.Free
        editStraightenDegrees.value = 0f
    }

    private fun resolveCurrentEditBaseDimensions(): Pair<Int, Int>? {
        val photo = getCurrentPhoto()?.let { it.relatedPhoto ?: it } ?: return null
        val width = photo.metadata?.width?.takeIf { it > 0 }
            ?: currentMediaMetadata?.width?.takeIf { it > 0 }
            ?: photo.width.takeIf { it > 0 }
            ?: return null
        val height = photo.metadata?.height?.takeIf { it > 0 }
            ?: currentMediaMetadata?.height?.takeIf { it > 0 }
            ?: photo.height.takeIf { it > 0 }
            ?: return null
        return width to height
    }

    private fun normalizeEditCropRect(rect: RectF?, minSize: Float = 0.01f): RectF? {
        rect ?: return null

        val rawLeft = kotlin.math.min(rect.left.safeCropValue(0f), rect.right.safeCropValue(1f))
        val rawTop = kotlin.math.min(rect.top.safeCropValue(0f), rect.bottom.safeCropValue(1f))
        val rawRight = kotlin.math.max(rect.left.safeCropValue(0f), rect.right.safeCropValue(1f))
        val rawBottom = kotlin.math.max(rect.top.safeCropValue(0f), rect.bottom.safeCropValue(1f))

        var left = rawLeft.coerceIn(0f, 1f)
        var top = rawTop.coerceIn(0f, 1f)
        var right = rawRight.coerceIn(0f, 1f)
        var bottom = rawBottom.coerceIn(0f, 1f)

        val safeMinSize = minSize.coerceIn(0f, 1f)
        if (right - left < safeMinSize) {
            val centerX = ((left + right) / 2f).coerceIn(0f, 1f)
            left = (centerX - safeMinSize / 2f).coerceIn(0f, 1f - safeMinSize)
            right = left + safeMinSize
        }
        if (bottom - top < safeMinSize) {
            val centerY = ((top + bottom) / 2f).coerceIn(0f, 1f)
            top = (centerY - safeMinSize / 2f).coerceIn(0f, 1f - safeMinSize)
            bottom = top + safeMinSize
        }

        return RectF(left, top, right, bottom)
    }

    private fun Float.safeCropValue(fallback: Float): Float {
        return if (isFinite()) this else fallback
    }


    fun isRaw(photoId: String): Boolean {
        val context = getApplication<Application>()
        val sourceId = if (selectedTab == GalleryTab.SYSTEM) {
            currentPhotos.value.firstOrNull { it.id == photoId }?.relatedPhoto?.id ?: photoId
        } else {
            photoId
        }
        return rawPhotoStates[sourceId] == RawPhotoState.DNG_AVAILABLE ||
            GalleryManager.getDngFile(context, sourceId).isFile
    }

    fun isRawMedia(photo: MediaData): Boolean {
        val context = getApplication<Application>()
        if (isRawInGallery(photo.id) || isRawCapture(context, photo.id)) return true
        photo.relatedPhoto?.let { relatedPhoto ->
            if (isRawInGallery(relatedPhoto.id) || isRawCapture(context, relatedPhoto.id)) return true
            if (relatedPhoto.isRawLikeMedia()) return true
        }
        return photo.isRawLikeMedia()
    }

    /**
     * 获取指定照片的缩略图转换器（LUT + 边框）
     */
    fun getPhotoTransformation(photo: MediaData): PhotoTransformation? {
        if (photo.isVideo) return null
        val metadata = photo.metadata ?: return null

        // 缩略图不跑锐化/降噪，避免小图在 GL bitmap 后处理后出现异常纯色输出。

        return PhotoTransformation(
            context = getApplication<Application>(),
            metadata = metadata,
            photoProcessor = contentRepository.photoProcessor,
        )
    }

    /**
     * 生成预览缓存 key
     */
    private fun previewCacheKey(
        mediaData: MediaData,
        metadata: MediaMetadata,
        showOrigin: Boolean,
        maxEdge: Int = FULL_QUALITY_PREVIEW_MAX_EDGE
    ): String {
        val photoId = mediaData.id
        val metadataHash = metadata.hashCode()
        val refreshKey = photoRefreshKeys[photoId] ?: 0L
        return if (showOrigin) {
            "${photoId}_${refreshKey}"
        } else if (maxEdge < FULL_QUALITY_PREVIEW_MAX_EDGE) {
            "${photoId}_${metadataHash}_${refreshKey}_${maxEdge}"
        } else {
            "${photoId}_${metadataHash}_${refreshKey}"
        }
    }

    private fun detailCacheKey(
        mediaData: MediaData,
        metadata: MediaMetadata,
        showOrigin: Boolean,
        maxEdge: Int = FULL_QUALITY_PREVIEW_MAX_EDGE,
    ): String {
        return "detail_${previewCacheKey(mediaData, metadata, showOrigin, maxEdge)}_edge_$maxEdge"
    }

    private fun shouldUseHdrDetail(metadata: MediaMetadata): Boolean {
        return metadata.manualHdrEffectEnabled
    }

    /**
     * 清除指定照片的预览缓存
     */
    /** 非 RAW 照片降噪基底的源图：与预览底图同序（虚化 > AI 降噪 > 原图）。 */
    private fun photonDenoiseSource(
        context: Context,
        photoId: String,
        metadata: MediaMetadata,
        includeEdit: Boolean = false,
    ): File? {
        val bokehFile = GalleryManager.getCachedBokehFile(context, photoId, metadata, includeEdit)
        return when {
            bokehFile != null -> bokehFile
            metadata.hasAiDenoisedBase -> GalleryManager.getAiDenoiseFile(context, photoId).takeIf { it.exists() }
            else -> GalleryManager.getOriginalImageFile(context, photoId)
        }
    }

    private suspend fun <T> withPreviewDenoiseBase(
        context: Context,
        photo: MediaData,
        metadata: MediaMetadata,
        isRaw: Boolean,
        strengths: Pair<Float, Float>?,
        includeEdit: Boolean = false,
        load: suspend (File) -> T,
    ): T? {
        if (strengths == null || isRaw && !metadata.hasAiDenoisedBase) return null
        val source = photonDenoiseSource(context, photo.id, metadata, includeEdit) ?: return null
        return contentRepository.photoProcessor.withPhotonDenoiseBase(
            context, photo.id, source, strengths.first,
            if (metadata.hasAiDenoisedBase) 0f else strengths.second,
            metadata.iso, load,
        )
    }

    private fun previewInputUris(
        context: Context,
        photo: MediaData,
        metadata: MediaMetadata,
        showOrigin: Boolean,
        includeEdit: Boolean = false,
    ): List<Uri> = buildList {
        val bokeh = if (showOrigin) null else GalleryManager.getCachedBokehFile(context, photo.id, metadata, includeEdit)
        when {
            bokeh != null -> add(Uri.fromFile(bokeh))
            !showOrigin && metadata.hasAiDenoisedBase -> add(Uri.fromFile(GalleryManager.getAiDenoiseFile(context, photo.id)))
            else -> {
                GalleryManager.getOriginalImageFile(context, photo.id)?.let { original ->
                    add(Uri.fromFile(original))
                    val jpeg = GalleryManager.getPhotoFile(context, photo.id)
                    if (original != jpeg && jpeg.length() > 0L) add(Uri.fromFile(jpeg))
                }
            }
        }
        val external = photo.sourceUri ?: metadata.sourceUri?.toUri()
            ?: photo.uri.takeIf { selectedTab == GalleryTab.SYSTEM && it.scheme == "content" }
        if (external != null) add(external)
    }

    private fun isRawCapture(context: Context, photoId: String): Boolean =
        GalleryManager.processingPhotos.value[photoId]?.isRawSource == true ||
            GalleryManager.isDeferredRawDngPending(photoId) ||
            GalleryManager.getDngFile(context, photoId).isFile

    private suspend fun <T : Any> loadPreviewInput(
        context: Context,
        photo: MediaData,
        metadata: MediaMetadata,
        showOrigin: Boolean,
        isRaw: Boolean,
        denoise: Pair<Float, Float>?,
        includeEdit: Boolean = false,
        load: suspend (Uri) -> T?,
    ): T? {
        if (!showOrigin) {
            withPreviewDenoiseBase(context, photo, metadata, isRaw, denoise, includeEdit) { load(Uri.fromFile(it)) }
                ?.let { return it }
        }
        for (uri in previewInputUris(context, photo, metadata, showOrigin, includeEdit)) {
            load(uri)?.let { return it }
        }
        return null
    }

    private var photonDenoiseBaseJob: Job? = null
    private val _isPhotonDenoising = MutableStateFlow(false)
    val isPhotonDenoising = _isPhotonDenoising.asStateFlow()

    /**
     * 按当前编辑强度生成非 RAW 照片的降噪基底，并确认为编辑预览使用的强度。JPG 降噪的唯一
     * 入口：只在编辑页降噪滑块松手时调用。RAW 照片的降噪在 RAW 开发中烘焙，不走这里。
     */
    fun refreshPhotonDenoiseBase(photo: MediaData) {
        if (photo.isVideo) return
        val savedMetadata = currentMediaMetadata ?: photo.metadata ?: MediaMetadata()
        val metadataNow = savedMetadata.copy(
            computationalAperture = editComputationalAperture.value,
            computationalBokehStyle = editBokehStyle.value.persistedName,
            computationalDepthModel = editDepthModel.value.persistedName,
            focusPointX = editFocusPointX.value,
            focusPointY = editFocusPointY.value,
        ).keepLegacyBokehCache(savedMetadata)
        // RAW denoise is baked in RAW development, except on an AI denoised base (a bitmap).
        if (isRawInGallery(photo.id) && !metadataNow.hasAiDenoisedBase) return
        photonDenoiseBaseJob?.cancel()
        // LAZY 启动保证 photonDenoiseBaseJob 已赋值，被新任务取消的旧任务不会清掉新任务的处理中状态
        val job = viewModelScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val context = getApplication<Application>()
            try {
                val (built, strengthsChanged) = buildPhotonDenoiseBase(
                    context, photo.id, metadataNow, includeEdit = true, onBuild = { _isPhotonDenoising.value = true }
                ) ?: return@launch
                if (built || strengthsChanged) {
                    invalidatePreviewCache(photo.id)
                    photoRefreshKeys[photo.id] = System.currentTimeMillis()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PLog.e(TAG, "Failed to build Photon denoise base", e)
            } finally {
                if (photonDenoiseBaseJob === coroutineContext[Job]) _isPhotonDenoising.value = false
            }
        }
        photonDenoiseBaseJob = job
        job.start()
    }

    /**
     * Builds the Photon denoise base of [photoId]'s current base image at the edit strengths and
     * records those strengths for the edit preview. With an AI denoised base only luma noise
     * reduction runs here: color noise was reduced before AI denoise. Returns (built, strengths
     * changed), or null when there is no source.
     */
    private suspend fun buildPhotonDenoiseBase(
        context: Context,
        photoId: String,
        metadata: MediaMetadata,
        includeEdit: Boolean = false,
        onBuild: () -> Unit = {},
    ): Pair<Boolean, Boolean>? {
        val noiseReduction = editNoiseReduction.value
        val chromaNoiseReduction = editChromaNoiseReduction.value
        val source = photonDenoiseSource(context, photoId, metadata, includeEdit) ?: return null
        val built = editorGpu.heavy {
            contentRepository.photoProcessor.updatePhotonDenoiseBase(
                context, photoId, source, noiseReduction,
                if (metadata.hasAiDenoisedBase) 0f else chromaNoiseReduction,
                sensorIso = metadata.iso,
                onBuild = onBuild,
            )
        }
        val strengths = noiseReduction to chromaNoiseReduction
        return built to (photonDenoiseEditStrengths.put(photoId, strengths) != strengths)
    }

    /** True when the photo being edited has an AI denoised base. */
    fun hasAppliedAiDenoise(): Boolean = aiDenoiseApplied

    fun invalidatePreviewCache(photoId: String) {
        val sourceSnapshot = previewSourceBitmapCache.snapshot()
        sourceSnapshot.keys.filter { it.startsWith("${photoId}_") }.forEach {
            previewSourceBitmapCache.remove(it)
        }
        val snapshot = previewBitmapCache.snapshot()
        snapshot.keys.filter { it.startsWith("${photoId}_") }.forEach {
            previewBitmapCache.remove(it)
        }
        val detailSnapshot = detailBitmapCache.snapshot()
        detailSnapshot.keys.filter { it.contains("detail_${photoId}_") }.forEach {
            detailBitmapCache.remove(it)
        }
        invalidateGridThumbnailCache(photoId)
    }

    /**
     * Waits for an empty prepared-photo placeholder to be replaced by its final internal image.
     * External and already-materialized media are not watched here.
     */
    suspend fun awaitPreparedPhotoReady(photo: MediaData): Boolean {
        val localPath = photo.uri.takeIf { it.scheme == "file" }?.path ?: return false
        val context = getApplication<Application>()
        val placeholderFile = GalleryManager.getPhotoFile(context, photo.id)
        if (File(localPath).absolutePath != placeholderFile.absolutePath) return false
        return GalleryManager.awaitInternalPhotoReady(context, photo.id)
    }

    fun getInternalPhotoSize(photoId: String): Long {
        val context = getApplication<Application>()
        return GalleryManager.getOriginalImageFile(context, photoId)?.length() ?: 0L
    }

    /** Drops every cached preview, HDR detail and grid bitmap; screens reload what they show. */
    fun dropBitmapCaches() {
        previewBitmapCache.evictAll()
        detailBitmapCache.evictAll()
        gridThumbnailCache.evictAll()
    }

    private fun invalidateGridThumbnailCache(photoId: String) {
        val snapshot = gridThumbnailCache.snapshot()
        snapshot.keys.filter { it.startsWith("${photoId}_") }.forEach {
            gridThumbnailCache.remove(it)
        }
    }

    /**
     * 获取应用 LUT 和边框后的预览 Bitmap
     */
    suspend fun getPreviewBitmap(
        photo: MediaData,
        useGlobalEdit: Boolean = false,
        showOrigin: Boolean = false,
        bitmap: Bitmap? = null,
        ignoreCrop: Boolean = false,
        ignoreStraighten: Boolean = false,
        ignoreTurn: Boolean = false,
        ignoreFrame: Boolean = false,
        ignoreDenoise: Boolean = false,
        recipeParamsOverride: ColorRecipeParams? = null,
        maxEdge: Int = FULL_QUALITY_PREVIEW_MAX_EDGE,
        ignoreBokeh: Boolean = false,
        // Names a passed [bitmap]'s source, so different sources for one photo do not share a cache entry.
        cacheTag: String? = null,
    ): Bitmap? {
        if (photo.isVideo) return null
        return withContext(Dispatchers.IO) {
            try {
                val context = getApplication<Application>()
                val isSystemExternal = selectedTab == GalleryTab.SYSTEM && photo.uri.scheme == "content"

                var finalMetadata: MediaMetadata
                var finalS = 0f
                var finalNR = 0f
                var finalCNR = 0f

                val metadata =
                    photo.metadata
                        ?: photo.relatedPhoto?.metadata
                        ?: GalleryManager.loadMetadata(context, photo.id)
                        ?: MediaMetadata()

                if (useGlobalEdit) {
                    val look = editLook.value
                    val spectralFilmTuning = editRawSpectralFilmTuning.value
                    val savedMetadata = currentMediaMetadata ?: metadata
                    finalMetadata = savedMetadata.copy(
                        lutId = look.lutId,
                        frameId = editFrameId.value,
                        colorRecipeParams = recipeParamsOverride ?: look.recipe,
                        sharpening = editSharpening.value,
                        noiseReduction = editNoiseReduction.value,
                        chromaNoiseReduction = editChromaNoiseReduction.value,
                        rawExposureCompensation = editRawExposureCompensation.value,
                        rawAutoExposure = false,
                        rawHighlightsAdjustment = editRawHighlightsAdjustment.value,
                        rawShadowsAdjustment = editRawShadowsAdjustment.value,
                        rawBlackPointCorrection = editRawBlackPointCorrection.value,
                        rawWhitePointCorrection = editRawWhitePointCorrection.value,
                        rawLensShadingCorrectionEnabled = editRawLensShadingCorrectionEnabled.value,
                        rawBlackLevelMode = editRawBlackLevelMode.value,
                        rawCustomBlackLevel = editRawCustomBlackLevel.value,
                        rawWhiteLevelMode = editRawWhiteLevelMode.value,
                        rawCustomWhiteLevel = editRawCustomWhiteLevel.value,
                        rawCfaCorrectionMode = editRawCfaCorrectionMode.value,
                        rawDcpId = editRawDcpId.value,
                        rawEmbeddedDngProfileId = editRawEmbeddedDngProfileId.value,
                        rawHncsProfileId = editRawHncsProfileId.value,
                        rawHncsRenderIntent = editRawHncsRenderIntent.value,
                        rawHncsFilmCurveMode = editRawHncsFilmCurveMode.value,
                        baselineTarget = editRawBaselineLutId.value?.let { BaselineColorCorrectionTarget.RAW },
                        baselineLutId = editRawBaselineLutId.value,
                        baselineColorRecipeParams = editRawBaselineLutId.value?.let {
                            editRawBaselineRecipeParams.value
                        },
                        rawRenderingEngine = editRawRenderingEngine.value,
                        rawToneMappingParameters = editRawToneMappingParameters.value.normalized(),
                        spectralFilmStock = editRawSpectralFilmStock.value,
                        spectralFilmPrint = editRawSpectralFilmPrint.value,
                        spectralFilmParameters = spectralFilmTuning.encodeParameters(),
                        fotufilmDocument = FotufilmDocumentStorage.encode(editRawFotufilmDocument.value),
                        computationalAperture = editComputationalAperture.value,
                        computationalBokehStyle = editBokehStyle.value.persistedName,
                        computationalDepthModel = editDepthModel.value.persistedName,
                        focusPointX = editFocusPointX.value,
                        focusPointY = editFocusPointY.value,
                        postCropRegion = editCropRect.value?.let { rectF ->
                            val baseWidth = photo.metadata?.width ?: photo.width
                            val baseHeight = photo.metadata?.height ?: photo.height
                            val (cw, ch) = PostEditGeometry.editedDimensions(
                                baseWidth,
                                baseHeight,
                                editRotationDegrees.value,
                                editStraightenDegrees.value
                            )
                            android.graphics.Rect(
                                (rectF.left * cw).roundToInt(),
                                (rectF.top * ch).roundToInt(),
                                (rectF.right * cw).roundToInt(),
                                (rectF.bottom * ch).roundToInt()
                            )
                        },
                        postRotationDegrees = editRotationDegrees.value,
                        postStraightenDegrees = editStraightenDegrees.value,
                        postMirrorHorizontal = editMirrorHorizontal.value
                    ).keepLegacyBokehCache(savedMetadata)
                    
                    if (ignoreCrop) {
                        finalMetadata = finalMetadata.copy(postCropRegion = null)
                    }
                    if (ignoreStraighten) {
                        finalMetadata = finalMetadata.copy(postStraightenDegrees = 0f)
                    }
                    if (ignoreTurn) {
                        finalMetadata = finalMetadata.copy(postRotationDegrees = 0, postMirrorHorizontal = false)
                    }
                    finalS = editSharpening.value
                    finalNR = editNoiseReduction.value
                    finalCNR = editChromaNoiseReduction.value
                } else {
                    finalMetadata = metadata

                    if (!ignoreDenoise) {
                        finalS = finalMetadata.sharpening ?: 0f
                        finalNR = finalMetadata.noiseReduction ?: 0f
                        finalCNR = finalMetadata.chromaNoiseReduction ?: 0f
                    }
                        
                    if (ignoreCrop) {
                        finalMetadata = finalMetadata.copy(postCropRegion = null)
                    }
                    if (ignoreStraighten) {
                        finalMetadata = finalMetadata.copy(postStraightenDegrees = 0f)
                    }
                    if (ignoreTurn) {
                        finalMetadata = finalMetadata.copy(postRotationDegrees = 0, postMirrorHorizontal = false)
                    }
                }

                if (ignoreFrame) {
                    finalMetadata = finalMetadata.copy(frameId = null)
                }

                // 使用多级缓存优化性能
                val tagSuffix = cacheTag?.let { "_$it" }.orEmpty()
                val previewCacheKey = previewCacheKey(photo, finalMetadata, showOrigin, maxEdge) +
                    (if (ignoreBokeh) "_nobokeh" else "") + tagSuffix

                val cached = previewBitmapCache.get(previewCacheKey)
                if (cached != null && !cached.isRecycled) {
                    return@withContext cached
                }

                val timeBokehPreview = useGlobalEdit && !showOrigin && (finalMetadata.computationalAperture ?: 0f) > 0f
                val inputStartedAt = SystemClock.elapsedRealtime()
                val isRawPhoto = isRawCapture(context, photo.id)
                val preserveExternalHdr = isSystemExternal && showOrigin && !useGlobalEdit
                // 编辑中使用最后一次松手时确认的降噪基底，详情页使用已保存的强度。
                val denoise = if (useGlobalEdit) photonDenoiseEditStrengths[photo.id] else finalNR to finalCNR
                // Without an aperture no blurred rendition is picked, as input or as the denoise source.
                val inputMetadata = if (ignoreBokeh) finalMetadata.copy(computationalAperture = null) else finalMetadata
                val sourceCacheKey = buildPreviewSourceCacheKey(
                    photoId = photo.id,
                    refreshKey = photoRefreshKeys[photo.id] ?: 0L,
                    metadata = inputMetadata,
                    showOrigin = showOrigin,
                    maxEdge = maxEdge,
                    denoise = denoise,
                    includeEdit = useGlobalEdit,
                )
                val cachedSource = if (bitmap == null) {
                    previewSourceBitmapCache.get(sourceCacheKey)?.takeUnless { it.isRecycled }
                } else {
                    null
                }
                val currentBitmap = bitmap ?: cachedSource ?: loadPreviewInput(
                    context, photo, inputMetadata, showOrigin, isRawPhoto, denoise, includeEdit = useGlobalEdit,
                ) { uri ->
                    GalleryManager.loadBitmap(context, uri, maxEdge, preserveExternalHdr)
                }?.also { decoded ->
                    if (!decoded.isRecycled) {
                        previewSourceBitmapCache.put(sourceCacheKey, decoded)
                    }
                } ?: return@withContext null

                // 只在全分辨率路径下缓存原始底图（避免低分辨率污染 origin 缓存）
                if (showOrigin && maxEdge >= FULL_QUALITY_PREVIEW_MAX_EDGE) {
                    previewBitmapCache.put(previewCacheKey(photo, finalMetadata, true) + tagSuffix, currentBitmap)
                }

                if (showOrigin) {
                    currentBitmap
                } else {
                    val processingStartedAt = SystemClock.elapsedRealtime()
                    val applyBitmapSharpening = !isRawPhoto
                    val previewMetadata = if (applyBitmapSharpening) {
                        finalMetadata
                    } else {
                        finalMetadata.copy(sharpening = 0f)
                    }
                    val previewSharpening = if (applyBitmapSharpening) finalS else 0f

                    // 预览生成
                    val result = contentRepository.photoProcessor.processBitmap(
                        context, photo.id, currentBitmap, previewMetadata,
                        previewSharpening,
                        false
                    )
                    // 仅全分辨率路径写入渲染结果缓存，避免高频滑块中间帧冲爆 LRU
                    if (maxEdge >= FULL_QUALITY_PREVIEW_MAX_EDGE) {
                        currentBrightness[photo.id] = estimateAverageBrightness(result)
                        previewBitmapCache.put(previewCacheKey, result)
                    }

                    if (timeBokehPreview) {
                        PLog.d(TAG, "Bokeh edit display bitmap: model=${finalMetadata.bokehDepthModel} photo=${photo.id} " +
                            "maxEdge=$maxEdge input=${processingStartedAt - inputStartedAt}ms " +
                            "processing=${SystemClock.elapsedRealtime() - processingStartedAt}ms")
                    }
                    result
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PLog.e(TAG, "Failed to create preview", e)
                null
            }
        }
    }

    private fun buildPreviewSourceCacheKey(
        photoId: String,
        refreshKey: Long,
        metadata: MediaMetadata,
        showOrigin: Boolean,
        maxEdge: Int,
        denoise: Pair<Float, Float>?,
        includeEdit: Boolean,
    ): String {
        return "${photoId}_${refreshKey}_${showOrigin}_${maxEdge}_${includeEdit}_" +
            "${metadata.computationalAperture}_${metadata.computationalBokehStyle}_" +
            "${metadata.bokehDepthModel}_${metadata.focusPointX}_${metadata.focusPointY}_" +
            "${metadata.hasAiDenoisedBase}_${denoise?.first}_${denoise?.second}"
    }

    private fun buildLiveEditMetadata(photo: MediaData): MediaMetadata {
        val look = editLook.value
        val savedMetadata = currentMediaMetadata ?: photo.metadata ?: MediaMetadata()
        return savedMetadata.copy(
            lutId = look.lutId,
            colorRecipeParams = look.recipe,
            baselineTarget = editRawBaselineLutId.value?.let { BaselineColorCorrectionTarget.RAW },
            baselineLutId = editRawBaselineLutId.value,
            baselineColorRecipeParams = editRawBaselineLutId.value?.let { editRawBaselineRecipeParams.value },
            computationalAperture = editComputationalAperture.value,
            computationalBokehStyle = editBokehStyle.value.persistedName,
            computationalDepthModel = editDepthModel.value.persistedName,
            focusPointX = editFocusPointX.value,
            focusPointY = editFocusPointY.value,
        ).keepLegacyBokehCache(savedMetadata)
    }

    /**
     * 准备并上传编辑页实时预览底图到常驻 GPU 纹理，相同基底直接命中显存。
     */
    internal suspend fun prepareLivePreviewSource(
        photo: MediaData,
        maxEdge: Int = 1440,
    ): String? = withContext(Dispatchers.IO) {
        if (photo.isVideo) return@withContext null
        val context = getApplication<Application>()
        val isRawPhoto = isRawCapture(context, photo.id)
        val finalMetadata = buildLiveEditMetadata(photo)
        val denoise = photonDenoiseEditStrengths[photo.id]
        val sourceKey = buildPreviewSourceCacheKey(
            photoId = photo.id,
            refreshKey = photoRefreshKeys[photo.id] ?: 0L,
            metadata = finalMetadata,
            showOrigin = false,
            maxEdge = maxEdge,
            denoise = denoise,
            includeEdit = true,
        )
        val sourceBitmap = previewSourceBitmapCache.get(sourceKey)?.takeUnless { it.isRecycled }
            ?: loadPreviewInput(
                context = context,
                photo = photo,
                metadata = finalMetadata,
                showOrigin = false,
                isRaw = isRawPhoto,
                denoise = denoise,
                includeEdit = true,
            ) { uri ->
                GalleryManager.loadBitmap(context, uri, maxEdge, preserveHdr = false)
            }?.also { decoded ->
                if (!decoded.isRecycled) {
                    previewSourceBitmapCache.put(sourceKey, decoded)
                }
            }
            ?: return@withContext null

        val uploaded = contentRepository.photoProcessor.uploadLivePreviewSource(sourceKey, sourceBitmap)
        if (uploaded) sourceKey else null
    }

    /**
     * 执行一帧 60fps 编辑页 GPU 直出渲染（零回读、零 Bitmap 分配）。
     */
    internal suspend fun renderLivePreviewFrame(
        photo: MediaData,
        surfaceTexture: SurfaceTexture,
        surfaceWidth: Int,
        surfaceHeight: Int,
        sourceKey: String,
        geometry: LivePreviewGeometry,
        showOrigin: Boolean,
    ): Boolean {
        val metadata = buildLiveEditMetadata(photo)
        val colorCorrection = contentRepository.photoProcessor.resolveColorCorrection(metadata)
        return contentRepository.photoProcessor.renderLivePreviewToSurface(
            surfaceTexture = surfaceTexture,
            surfaceWidth = surfaceWidth,
            surfaceHeight = surfaceHeight,
            sourceKey = sourceKey,
            baselineLayer = colorCorrection.baselineLayer,
            creativeLayer = colorCorrection.creativeLayer,
            geometry = geometry,
            showOrigin = showOrigin,
        )
    }

    internal fun detachLivePreviewSurfaceAsync(
        surfaceTexture: SurfaceTexture,
        releaseAfterDetach: Boolean = false,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                contentRepository.photoProcessor.detachLivePreviewSurface(surfaceTexture)
            } finally {
                if (releaseAfterDetach) {
                    runCatching { surfaceTexture.release() }
                }
            }
        }
    }

    internal fun releaseLivePreviewResourcesAsync() {
        viewModelScope.launch(Dispatchers.IO) {
            contentRepository.photoProcessor.releaseLivePreviewResources()
        }
    }

    internal suspend fun getDetailTileSource(
        photo: MediaData,
        showOrigin: Boolean,
        allowRender: Boolean,
    ): DetailTileSource? = withContext(Dispatchers.IO) {
        if (photo.isVideo) return@withContext null
        val context = getApplication<Application>()
        val refreshKey = photoRefreshKeys[photo.id] ?: 0L

        try {
            val metadata = photo.metadata ?: photo.relatedPhoto?.metadata
                ?: GalleryManager.loadMetadata(context, photo.id) ?: MediaMetadata()
            if (showOrigin) {
                val originals = previewInputUris(context, photo, metadata, showOrigin = true)
                return@withContext originals.firstOrNull()?.let {
                    DetailTileSource(it, metadata.hasEmbeddedGainmap, originals.drop(1))
                }
            }

            val isRaw = isRawCapture(context, photo.id)
            val wantsHdr = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                metadata.manualHdrEffectEnabled
            if (wantsHdr) {
                if (GalleryManager.isHdrWorkInFlight(photo.id)) return@withContext null
                val hdr = GalleryManager.getDetailHdrTileFile(context, photo.id, metadata)
                if (hdr != null) return@withContext DetailTileSource(Uri.fromFile(hdr), isHdr = true)
                // The RAW preview may already be displaying its gainmap. Keep that rendition
                // until the corresponding full-size HDR source is available.
                if (isRaw) {
                    val generation = GalleryManager.detailHdrTileGeneration(context, photo.id, metadata)
                        ?: return@withContext null
                    val key = detailTileKey(photo, metadata, generation)
                    return@withContext detailTileCache.getOrRender(key, true, allowRender, isCurrent = {
                        (photoRefreshKeys[photo.id] ?: 0L) == refreshKey &&
                            GalleryManager.detailHdrTileGeneration(context, photo.id, metadata) == generation &&
                            detailTileKey(photo, metadata, generation) == key
                    }) { output ->
                        val processor = contentRepository.photoProcessor
                        val budget = detailRenderBudget(context)
                        val textureLimit = processor.detailTileTextureLimit()
                        try {
                            GalleryManager.writeRawHdrDetailTileFile(context, photo.id, metadata, output) { w, h, dng ->
                                val bytesPerPixel = if (dng) DNG_HDR_DETAIL_WORKING_BYTES_PER_PIXEL
                                    else RAW_SIDECAR_DETAIL_WORKING_BYTES_PER_PIXEL
                                canRenderDetail(w, h, textureLimit, budget, bytesPerPixel)
                            }
                        } finally {
                            processor.releaseDetailTileRenderBuffers()
                        }
                    }
                }
            }

            val inputs = previewInputUris(context, photo, metadata, showOrigin = false)
            val denoise = (metadata.noiseReduction ?: 0f) to (metadata.chromaNoiseReduction ?: 0f)
            val denoised = withPreviewDenoiseBase(context, photo, metadata, isRaw, denoise) { it }
            if (!wantsHdr && !metadata.hasEmbeddedGainmap && !hasDetailComposition(metadata)) {
                val sources = listOfNotNull(denoised?.let(Uri::fromFile)) + inputs
                return@withContext sources.firstOrNull()?.let { DetailTileSource(it, false, sources.drop(1)) }
            }
            if (inputs.isEmpty() && denoised == null) return@withContext null

            val generation = detailSourceGeneration(context, photo, inputs, denoised)
            val key = detailTileKey(photo, metadata, generation)
            detailTileCache.getOrRender(key, false, allowRender, isCurrent = {
                (photoRefreshKeys[photo.id] ?: 0L) == refreshKey &&
                    detailTileKey(photo, metadata, detailSourceGeneration(
                        context, photo, previewInputUris(context, photo, metadata, false),
                        withPreviewDenoiseBase(context, photo, metadata, isRaw, denoise) { it },
                    )) == key
            }) { output ->
                writeSdrDetailTileFile(context, photo, metadata, isRaw, denoise, output)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: OutOfMemoryError) {
            PLog.w(TAG, "Full-resolution preview allocations failed for ${photo.id}", error)
            null
        } catch (error: Exception) {
            PLog.w(TAG, "Full-resolution preview unavailable for ${photo.id}", error)
            null
        }
    }

    private suspend fun writeSdrDetailTileFile(
        context: Context,
        photo: MediaData,
        metadata: MediaMetadata,
        isRaw: Boolean,
        denoise: Pair<Float, Float>,
        output: File,
    ): Boolean {
        val processor = contentRepository.photoProcessor
        val budget = detailRenderBudget(context)
        val textureLimit = processor.detailTileTextureLimit()
        val input = loadPreviewInput(context, photo, metadata, false, isRaw, denoise) { uri ->
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            try {
                context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            } catch (error: IOException) {
                PLog.w(TAG, "Cannot read detail preview dimensions: $uri", error)
            }
            if (options.outWidth <= 0 || options.outHeight <= 0) return@loadPreviewInput null
            check(canRenderDetail(options.outWidth, options.outHeight, textureLimit, budget, SDR_DETAIL_WORKING_BYTES_PER_PIXEL)) {
                "Detail render exceeds resource budget for ${options.outWidth}x${options.outHeight}"
            }
            GalleryManager.loadBitmap(context, uri)
        } ?: return false

        var rendered: Bitmap? = null
        try {
            if (maxOf(input.width, input.height) <= FULL_QUALITY_PREVIEW_MAX_EDGE) return false
            val bitmap = processor.processBitmap(
                context, photo.id, input, if (isRaw) metadata.copy(sharpening = 0f) else metadata,
                sharpening = if (isRaw) 0f else metadata.sharpening ?: 0f,
                forDetailTiles = true,
            )
            rendered = bitmap
            currentCoroutineContext().ensureActive()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && bitmap.hasGainmap()) {
                bitmap.gainmap = null
            }
            return FileOutputStream(output).use { UltraHdrWriter.writeJpeg(UltraHdrWriter.Request(bitmap, it, 96)) }
        } finally {
            rendered?.takeIf { it !== input }?.recycle()
            input.recycle()
            processor.releaseDetailTileRenderBuffers()
        }
    }

    private fun detailSourceGeneration(context: Context, photo: MediaData, inputs: List<Uri>, denoised: File?): String {
        // The denoise file's mtime is its LRU access time. Its name already identifies
        // the original content and noise parameters.
        val denoiseStamp = denoised?.let { "${it.name}:${it.length()}" }
        return "$denoiseStamp|" + inputs.joinToString("|") { detailInputGeneration(context, it, photo) }
    }

    private fun hasDetailComposition(metadata: MediaMetadata): Boolean =
        metadata.lutId != null || metadata.colorRecipeParams?.isDefault() == false ||
            metadata.baselineTarget == BaselineColorCorrectionTarget.RAW &&
            (metadata.baselineLutId != null || metadata.baselineColorRecipeParams?.isDefault() == false) ||
            metadata.frameId != null || metadata.postCropRegion != null || metadata.postMirrorHorizontal ||
            PostEditGeometry.normalizeRotation(metadata.postRotationDegrees) != 0 ||
            PostEditGeometry.normalizeStraightenDegrees(metadata.postStraightenDegrees) != 0f

    private suspend fun detailTileKey(photo: MediaData, metadata: MediaMetadata, generation: String): String =
        buildString {
            append(photo.id).append('|').append(generation).append('|')
            append(metadata.copy(exportedUris = emptyList(), customProperties = metadata.customProperties.toSortedMap()))
            val lutManager = contentRepository.lutManager
            for (lut in listOfNotNull(metadata.lutId, metadata.baselineLutId)) {
                val info = lutManager.getLutInfo(lut)
                append('|').append(info?.fileName)
                if (info != null && !info.isBuiltIn) append(RawHdrSidecarStore.originalGeneration(File(info.fileName)))
            }
            if (metadata.colorRecipeParams == null) metadata.lutId?.let {
                append('|').append(lutManager.loadColorRecipeParams(it))
            }
            if (metadata.baselineColorRecipeParams == null) metadata.baselineLutId?.let {
                append('|').append(lutManager.loadColorRecipeParams(it, metadata.baselineTarget))
            }
            metadata.frameId?.let { id ->
                val frameManager = contentRepository.frameManager
                val info = frameManager.getFrameInfo(id)
                append('|').append(info?.path)
                if (info != null && !info.isBuiltIn) append(RawHdrSidecarStore.originalGeneration(File(info.path)))
                if (metadata.customProperties.isEmpty()) append('|').append(frameManager.loadCustomProperties(id).toSortedMap())
            }
        }

    private fun detailInputGeneration(context: Context, uri: Uri, photo: MediaData): String {
        val generation = if (uri.scheme == "file") {
            uri.path?.let { RawHdrSidecarStore.originalGeneration(File(it)) }
        } else {
            runCatching {
                val columns = arrayOf(MediaStore.MediaColumns.GENERATION_MODIFIED, MediaStore.MediaColumns.SIZE)
                context.contentResolver.query(uri, columns, null, null, null)?.use {
                    if (it.moveToFirst()) "${it.getLong(0)}:${it.getLong(1)}" else null
                }
            }.getOrNull() ?: "${photo.dateAdded}:${photo.size}:${photoRefreshKeys[photo.id] ?: 0L}"
        }
        return "$uri:$generation"
    }

    private fun detailRenderBudget(context: Context): Long {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return 0L
        val memory = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        return (memory.availMem - memory.threshold).coerceAtLeast(0L)
    }

    private fun canRenderDetail(width: Int, height: Int, textureLimit: Int, budget: Long, bytesPerPixel: Int): Boolean =
        width in 1..textureLimit && height in 1..textureLimit &&
            width.toLong() * height <= budget / bytesPerPixel

    suspend fun getDetailBitmap(
        photo: MediaData,
        maxEdge: Int = FULL_QUALITY_PREVIEW_MAX_EDGE,
    ): Bitmap? {
        if (photo.isVideo) return null
        return withContext(Dispatchers.IO) {
            try {
                val context = getApplication<Application>()
                val metadata =
                    photo.metadata
                        ?: photo.relatedPhoto?.metadata
                        ?: GalleryManager.loadMetadata(context, photo.id)
                        ?: MediaMetadata()

                val detailCacheKey = detailCacheKey(photo, metadata, false, maxEdge)
                val shouldUseHdrDetail = shouldUseHdrDetail(metadata)

                // HDR detail must be derived from the original render path, not bokeh.jpg,
                // otherwise SDR bokeh cache would override HDR-capable sources.

                if (!shouldUseHdrDetail) {
                    return@withContext null
                }

                if (GalleryManager.isHdrWorkInFlight(photo.id)) {
                    PLog.d(TAG, "getDetailBitmap: HDR work in flight for ${photo.id}, using preview fallback")
                    return@withContext null
                }

                if (supportsRawHdrSidecar(metadata)) {
                    val generation = GalleryManager.rawHdrDetailGeneration(context, photo.id, metadata)
                    if (generation != null) {
                        val rawCacheKey = "${detailCacheKey}_raw_$generation"
                        val cachedRaw = detailBitmapCache.get(rawCacheKey)
                        if (cachedRaw != null && !cachedRaw.isRecycled) return@withContext cachedRaw

                        val rawDetail = GalleryManager.buildRawHdrDetailBitmap(
                            context, photo.id, metadata, maxEdge, HDR_DETAIL_MAX_BITMAP_BYTES,
                        )
                        if (rawDetail != null) {
                            val stillCurrent = GalleryManager.rawHdrDetailGeneration(context, photo.id, metadata) == generation &&
                                detailCacheKey(photo, metadata, false, maxEdge) == detailCacheKey &&
                                !GalleryManager.isHdrWorkInFlight(photo.id)
                            if (!stillCurrent) {
                                rawDetail.recycle()
                                return@withContext null
                            }
                            detailBitmapCache.put(rawCacheKey, rawDetail)
                            return@withContext rawDetail
                        }
                    }
                }

                val cachedDetail = detailBitmapCache.get(detailCacheKey)
                if (cachedDetail != null && !cachedDetail.isRecycled) {
                    PLog.d(TAG, "getDetailBitmap: hit detail cache for ${photo.id}")
                    return@withContext cachedDetail
                }

                val detailFile = GalleryManager.getDetailHdrFile(context, photo.id)
                if (detailFile.exists()) {
                    val diskCached = GalleryManager.loadBitmap(
                        context = context,
                        uri = Uri.fromFile(detailFile),
                        maxEdge = maxEdge,
                        preserveHdr = true,
                        maxByteCount = HDR_DETAIL_MAX_BITMAP_BYTES,
                    )
                    if (diskCached != null) {
                        val hasGainmap = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                            diskCached.hasGainmap()
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !hasGainmap) {
                            PLog.e(
                                TAG,
                                "Scaled HDR detail lost gainmap: photo=${photo.id} " +
                                    "size=${diskCached.width}x${diskCached.height} " +
                                    "config=${diskCached.config} bytes=${diskCached.byteCount}"
                            )
                            diskCached.recycle()
                        } else {
                            detailBitmapCache.put(detailCacheKey, diskCached)
                            PLog.d(
                                TAG,
                                "getDetailBitmap: loaded scaled HDR detail for ${photo.id}, " +
                                    "size=${diskCached.width}x${diskCached.height} " +
                                    "config=${diskCached.config} bytes=${diskCached.byteCount} " +
                                    "hasGainmap=$hasGainmap maxEdge=$maxEdge"
                            )
                            return@withContext diskCached
                        }
                    }
                }

                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return@withContext null
                val dngFile = GalleryManager.getDngFile(context, photo.id)
                val dngGeneration = RawHdrSidecarStore.originalGeneration(dngFile) ?: return@withContext null
                val rawFallbackKey = "${detailCacheKey}_dng_$dngGeneration"
                val cachedRawFallback = detailBitmapCache.get(rawFallbackKey)
                if (cachedRawFallback != null && !cachedRawFallback.isRecycled) return@withContext cachedRawFallback

                val rawFallback = GalleryManager.buildRawHdrDetailBitmap(
                    context, photo.id, metadata, maxEdge, HDR_DETAIL_MAX_BITMAP_BYTES,
                    renderDngFallback = true,
                ) ?: return@withContext null
                val stillCurrent = RawHdrSidecarStore.originalGeneration(dngFile) == dngGeneration &&
                    detailCacheKey(photo, metadata, false, maxEdge) == detailCacheKey &&
                    !GalleryManager.isHdrWorkInFlight(photo.id)
                if (!stillCurrent) {
                    rawFallback.recycle()
                    return@withContext null
                }
                detailBitmapCache.put(rawFallbackKey, rawFallback)
                rawFallback
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PLog.e(TAG, "Failed to create detail bitmap", e)
                null
            }
        }
    }

    fun shouldPrioritizeDetailBitmap(photo: MediaData): Boolean {
        val context = getApplication<Application>()
        val metadata =
            photo.metadata
                ?: photo.relatedPhoto?.metadata
                ?: MediaMetadata()
        if (!shouldUseHdrDetail(metadata)) {
            return false
        }
        val detailCacheKey = detailCacheKey(photo, metadata, false)
        val cachedDetail = detailBitmapCache.get(detailCacheKey)
        if (cachedDetail != null && !cachedDetail.isRecycled) {
            return true
        }
        if (GalleryManager.rawHdrDetailGeneration(context, photo.id, metadata) != null) {
            return true
        }
        if (GalleryManager.getDetailHdrFile(context, photo.id).exists()) {
            return true
        }
        return metadata.hasEmbeddedGainmap
    }

    /**
     * 保存编辑（只更新元数据，不修改原图）
     */
    fun saveEditMetadata(photo: MediaData, onComplete: (Boolean) -> Unit = {}) {
        if (isSavingEditMetadata) return
        val look = editLook.value
        // 检查 VIP 权限
        val currentLut = availableLuts.find { it.id == look.lutId }
        if (currentLut?.isVip == true && !isPurchased.value) {
            showPaymentDialog = true
            onComplete(false)
            return
        }

        isSavingEditMetadata = true
        viewModelScope.launch {
            try {
                flushPendingEditLutRecipeSync()
                // The blur file is part of what is saved: let a render still running finish first.
                while (bokehJob?.isActive == true) bokehJob?.join()
                val context = getApplication<Application>()
                val wasSystemPhoto = selectedTab == GalleryTab.SYSTEM

                val targetPhotoId = if (wasSystemPhoto) {
                    photo.relatedPhoto?.id ?: run {
                        val importedId = GalleryManager.importPhoto(
                            context,
                            photo.uri,
                            look.lutId
                        )
                        if (importedId != null) {
                            photo.metadata = GalleryManager.loadMetadata(context, importedId)
                            currentMediaMetadata = photo.metadata
                        }
                        importedId
                    }
                } else {
                    photo.id
                }

                if (targetPhotoId == null) {
                    onComplete(false)
                    return@launch
                }

                val targetMetadata = GalleryManager.loadMetadata(context, targetPhotoId)
                    ?: photo.relatedPhoto?.metadata
                    ?: currentMediaMetadata
                    ?: photo.metadata
                val rawBaselineLutId = editRawBaselineLutId.value
                val rawBaselineRecipeParams = loadRawBaselineRecipeParams(rawBaselineLutId)
                val baseWidth = targetMetadata?.width?.takeIf { it > 0 }
                    ?: photo.relatedPhoto?.width?.takeIf { it > 0 }
                    ?: photo.width
                val baseHeight = targetMetadata?.height?.takeIf { it > 0 }
                    ?: photo.relatedPhoto?.height?.takeIf { it > 0 }
                    ?: photo.height
                val (w, h) = PostEditGeometry.editedDimensions(
                    baseWidth,
                    baseHeight,
                    editRotationDegrees.value,
                    editStraightenDegrees.value
                )
                val finalCropRegion = editCropRect.value?.let { rectF ->
                    android.graphics.Rect(
                        (rectF.left * w).roundToInt(),
                        (rectF.top * h).roundToInt(),
                        (rectF.right * w).roundToInt(),
                        (rectF.bottom * h).roundToInt()
                    )
                }
                
                val spectralFilmTuning = editRawSpectralFilmTuning.value
                val success = GalleryManager.updateMetadata(context, targetPhotoId) { current ->
                    current.copy(
                        lutId = look.lutId,
                        frameId = editFrameId.value,
                        customProperties = RawMgcTuningSnr.preserveCaptureProperties(
                            original = current.customProperties,
                            edited = (currentMediaMetadata?.customProperties
                                ?: targetMetadata?.customProperties.orEmpty()).toMutableMap().apply {
                                if (photo.isVideo) {
                                    remove(VideoColorMetadata.OVERRIDE_KEY)
                                    editVideoProfileOverride?.let { put(VideoColorMetadata.OVERRIDE_KEY, it.name) }
                                }
                                remove(PortraitBlurMetadata.QUICK_KEY)
                                editPortraitQuick.value?.let { put(PortraitBlurMetadata.QUICK_KEY, it.toString()) }
                                remove(PortraitBlurMetadata.DEPTH_OF_FIELD_KEY)
                                editDepthOfField.value?.let { put(PortraitBlurMetadata.DEPTH_OF_FIELD_KEY, it.toString()) }
                            },
                        ),
                        colorRecipeParams = look.recipe,
                        photoColorRecipeEdits = look.edits.toJson(),
                        sharpening = editSharpening.value,
                        noiseReduction = editNoiseReduction.value,
                        chromaNoiseReduction = editChromaNoiseReduction.value,
                        rawExposureCompensation = editRawExposureCompensation.value,
                        rawAutoExposure = false,
                        rawHighlightsAdjustment = editRawHighlightsAdjustment.value,
                        rawShadowsAdjustment = editRawShadowsAdjustment.value,
                        rawBlackPointCorrection = editRawBlackPointCorrection.value,
                        rawWhitePointCorrection = editRawWhitePointCorrection.value,
                        rawLensShadingCorrectionEnabled = editRawLensShadingCorrectionEnabled.value,
                        rawBlackLevelMode = editRawBlackLevelMode.value,
                        rawCustomBlackLevel = editRawCustomBlackLevel.value,
                        rawWhiteLevelMode = editRawWhiteLevelMode.value,
                        rawCustomWhiteLevel = editRawCustomWhiteLevel.value,
                        rawCfaCorrectionMode = editRawCfaCorrectionMode.value,
                        rawDcpId = editRawDcpId.value,
                        rawEmbeddedDngProfileId = editRawEmbeddedDngProfileId.value,
                        rawHncsProfileId = editRawHncsProfileId.value,
                        rawHncsRenderIntent = editRawHncsRenderIntent.value,
                        rawHncsFilmCurveMode = editRawHncsFilmCurveMode.value,
                        baselineTarget = rawBaselineLutId?.let { BaselineColorCorrectionTarget.RAW },
                        baselineLutId = rawBaselineLutId,
                        baselineColorRecipeParams = rawBaselineRecipeParams,
                        rawRenderingEngine = editRawRenderingEngine.value,
                        rawToneMappingParameters = editRawToneMappingParameters.value.normalized(),
                        spectralFilmStock = editRawSpectralFilmStock.value,
                        spectralFilmPrint = editRawSpectralFilmPrint.value,
                        spectralFilmParameters = spectralFilmTuning.encodeParameters(),
                        fotufilmDocument = FotufilmDocumentStorage.encode(editRawFotufilmDocument.value),
                        computationalAperture = editComputationalAperture.value,
                        computationalBokehStyle = editBokehStyle.value.persistedName,
                        computationalDepthModel = current.computationalDepthModel
                            ?.takeIf { current.bokehDepthModel == editDepthModel.value }
                            ?: editDepthModel.value.persistedName,
                        focusPointX = editFocusPointX.value,
                        focusPointY = editFocusPointY.value,
                        postCropRegion = finalCropRegion,
                        postRotationDegrees = editRotationDegrees.value,
                        postStraightenDegrees = editStraightenDegrees.value,
                        postMirrorHorizontal = editMirrorHorizontal.value,
                        applyEffectsToVideo = editApplyEffectsToVideo.value
                    ).keepLegacyBokehCache(current)
                }

                if (success != null) {
                    withContext(Dispatchers.IO) {
                        GalleryManager.patchDngCorrections(context, targetPhotoId, success)
                        if ((success.computationalAperture ?: 0f) <= 0f) {
                            GalleryManager.deleteBokehFiles(context, targetPhotoId)
                        } else if (!GalleryManager.publishEditBokehFile(context, targetPhotoId, success) &&
                            (targetMetadata?.hasSameBokehSettings(success) != true ||
                                GalleryManager.getCachedBokehFile(context, targetPhotoId, success) == null)
                        ) {
                            refreshBokehRendition(context, targetPhotoId, success, photo.uri)
                        }
                    }
                    currentMediaMetadata = success
                    photo.metadata = success
                    photo.relatedPhoto?.metadata = success

                    // 系统相册项保存后保留 SYSTEM tab，通过 relatedPhoto 展示导入副本的编辑结果。
                    if (wasSystemPhoto) {
                        loadPhotos(reset = true)
                        applyPhotoMetadataUpdateToMemory(targetPhotoId, success)
                        _photos.value.firstOrNull { it.id == targetPhotoId }?.let { updatedPhoto ->
                            linkSystemPhotoToPhoton(photo.id, updatedPhoto)
                        }
                    } else {
                        // 更新 photos 列表中对应照片的 metadata，触发 UI 刷新
                        val updatedPhotos = _photos.value.map { p ->
                            if (p.id == targetPhotoId) {
                                p.copy(metadata = success)
                            } else {
                                p
                            }
                        }
                        _photos.value = updatedPhotos
                    }

                    // 同步更新 latestPhoto
                    if (_latestPhoto.value?.id == targetPhotoId) {
                        _latestPhoto.value = _latestPhoto.value?.copy(metadata = success)
                    }

                    exitEditMode()
                    invalidatePreviewCache(targetPhotoId)
                    GalleryManager.deleteDetailHdrFile(context, targetPhotoId)
                    GalleryManager.queueDetailHdrCacheBuild(
                        context = context,
                        photoId = targetPhotoId,
                        metadata = success,
                        sharpening = success.sharpening ?: 0f,
                        noiseReduction = success.noiseReduction ?: 0f,
                        chromaNoiseReduction = success.chromaNoiseReduction ?: 0f
                    )
                    GalleryManager.updateThumbnail(
                        context = context,
                        photoId = targetPhotoId,
                        photoProcessor = contentRepository.photoProcessor,
                        metadata = success
                    )
                    photoRefreshKeys[targetPhotoId] = System.currentTimeMillis()
                }
                onComplete(success != null)
            } catch (e: Exception) {
                PLog.e(TAG, "Failed to save metadata", e)
                onComplete(false)
            } finally {
                isSavingEditMetadata = false
            }
        }
    }

    /**
     * 刷新 RAW 照片的预览图
     */
    fun refreshRawPreview(
        photo: MediaData,
        forceRegeneratePhotonPgtm: Boolean = false,
        refreshLegacyExposure: Boolean = false,
        onComplete: (Boolean) -> Unit = {},
    ) {
        if (refreshingPhotos.contains(photo.id)) return

        viewModelScope.launch {
            refreshingPhotos.add(photo.id)
            try {
                val context = getApplication<Application>()
                val result = GalleryManager.refreshRawPreview(
                    context = context,
                    photoId = photo.id,
                    forceRegeneratePhotonPgtm = forceRegeneratePhotonPgtm,
                    refreshLegacyExposure = refreshLegacyExposure,
                )
                if (result != null) {
                    val updatedMetadata = updatePhotoMetadata(photo.id) { it }
                    updatedMetadata?.let { applyRawDevelopMetadataToEditState(it) }
                    // 更新刷新密钥以强制 UI 重新加载
                    photoRefreshKeys[photo.id] = System.currentTimeMillis()
                    invalidatePreviewCache(photo.id)

                    // 触发列表更新
                    val updatedPhotos = _photos.value.map { p ->
                        if (p.id == photo.id) {
                            p.copy()
                        } else {
                            p
                        }
                    }
                    _photos.value = updatedPhotos
                    onComplete(true)
                } else {
                    onComplete(false)
                }
            } finally {
                refreshingPhotos.remove(photo.id)
            }
        }
    }

    /**
     * 导出照片到公共目录（带 LUT 烘焙）
     */
    fun exportPhoto(
        photo: MediaData,
        bitmap: Bitmap? = null,
        suffix: String? = null,
        onComplete: (Boolean) -> Unit = {}
    ) {
        if (photo.isVideo) {
            onComplete(false)
            return
        }
        viewModelScope.launch {
            var photoId = photo.id
            if (selectedTab == GalleryTab.SYSTEM) {
                photoId = photo.relatedPhoto?.id ?: photoId
            }
            GalleryManager.awaitDeferredRawDng(photoId)
            val metadata = GalleryManager.loadMetadata(getApplication(), photoId) ?: photo.metadata
            ?: MediaMetadata()
            val context = getApplication<Application>()
            val success = GalleryManager.exportPhoto(
                context, photoId, bitmap, contentRepository.photoProcessor, metadata,
                null, 0f, 0f, userPreferencesRepository.latest().photoQuality, suffix
            )
            if (success) {
                exitEditMode()
                loadPhotos()
            }
            onComplete(success)
        }
    }

    /**
     * 导出视频：使用 Media3 Transformer 将 LUT / 色彩配方效果烘焙到视频文件并保存到系统相册。
     * 导出不修改原始视频，结果保存在 Movies/LilacCamera/ 目录。
     */
    suspend fun getVideoExportOptions(photo: MediaData): List<VideoExportOption> {
        if (!photo.isVideo) return emptyList()
        val inputUri = photo.sourceUri ?: photo.uri
        return withContext(Dispatchers.IO) {
            resolveVideoExportOptions(
                context = getApplication<Application>(),
                inputUri = inputUri,
                fallbackWidth = photo.width,
                fallbackHeight = photo.height,
            )
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun exportVideo(
        photo: MediaData,
        exportOption: VideoExportOption,
        /** For a high-frame-rate video: true exports it 4x slower without sound; null asks first. */
        slowed: Boolean? = null,
        onComplete: (success: Boolean, exportedUri: android.net.Uri?) -> Unit = { _, _ -> }
    ) {
        if (!photo.isVideo) {
            onComplete(false, null)
            return
        }
        if (!exportOption.isSelectable) {
            PLog.w(TAG, "exportVideo skipped: selected option is not available: $exportOption")
            onComplete(false, null)
            return
        }
        if (!isVideoTransformerExportSupported()) {
            PLog.w(TAG, "exportVideo skipped: Media3 Transformer video export requires Android 12/API 31")
            onComplete(false, null)
            return
        }
        if (isVideoExporting) return

        viewModelScope.launch {
            if (slowed == null && askHighFrameRate(listOf(photo), forExport = true) {
                    exportVideo(photo, exportOption, it, onComplete)
                }
            ) return@launch
            isVideoExporting = true
            videoExportProgress = 0
            try {
                val context = getApplication<android.app.Application>()

                // 获取最新元数据（包含 lutId 和 colorRecipeParams）
                val metadata = GalleryManager.loadMetadata(context, photo.id) ?: photo.metadata

                // 加载 LUT 配置
                val lutId = metadata?.lutId
                val lutConfig = lutId?.let {
                    contentRepository.lutManager.loadLut(it)
                }

                // 获取色彩配方
                val recipeParams = metadata?.colorRecipeParams

                // 视频输入 URI：优先使用 sourceUri（PhotonCamera 录制的视频），否则使用 uri
                val inputUri = photo.sourceUri ?: photo.uri

                // 生成输出文件名（基于原始文件名加 _edit 后缀）
                val baseName = photo.displayName
                    .substringBeforeLast(".")
                    .ifBlank { "LilacCamera_video" }
                val lutSuffix = lutId?.let {
                    contentRepository.lutManager.getLutInfo(it)?.getName() ?: ""
                }?.let { if (it.isNotEmpty()) ".$it" else "" } ?: ""
                val slowedNow = slowed == true && videoRate(photo).isHighFrameRate
                val outputName = "${baseName}${lutSuffix}_edit" + if (slowedNow) "_slowed" else ""

                val resultUri = exportVideoWithEffects(
                    context = context,
                    inputUri = inputUri,
                    lutConfig = lutConfig,
                    recipeParams = recipeParams,
                    exportOption = exportOption,
                    outputDisplayName = outputName,
                    slowed = slowedNow,
                    sourceLogProfileOverride = VideoColorMetadata.manualProfile(metadata?.customProperties),
                    onProgress = { progress ->
                        videoExportProgress = progress
                    }
                )

                // 记录导出 URI 到元数据并更新 UI 状态
                if (resultUri != null) {
                    updatePhotoMetadata(photo.id) { current ->
                        current.copy(exportedUris = current.exportedUris + resultUri.toString())
                    }
                    photoRefreshKeys[photo.id] = System.currentTimeMillis()
                }

                onComplete(resultUri != null, resultUri)
            } catch (e: Exception) {
                PLog.e(TAG, "exportVideo failed", e)
                onComplete(false, null)
            } finally {
                isVideoExporting = false
                videoExportProgress = 0
            }
        }
    }

    fun exportDng(
        photo: MediaData,
        onComplete: (Boolean) -> Unit = {}
    ) {
        if (photo.isVideo) {
            onComplete(false)
            return
        }
        viewModelScope.launch {
            var photoId = photo.id
            if (selectedTab == GalleryTab.SYSTEM) {
                photoId = photo.relatedPhoto?.id ?: photoId
            }
            val context = getApplication<Application>()
            GalleryManager.awaitDeferredRawDng(photoId)
            val dngFile = GalleryManager.getDngFile(context, photoId)
            val metadata = GalleryManager.loadMetadata(context, photoId) ?: photo.metadata ?: MediaMetadata()
            val success = GalleryManager.exportDng(context, photoId, dngFile, metadata)
            if (success) {
                loadPhotos()
            }
            onComplete(success)
        }
    }

    private fun applyCopiedEditSettings(
        current: MediaMetadata,
        copied: CopiedEditSettings,
        copyDetailProcessing: Boolean
    ): MediaMetadata {
        val settings = copied.metadata
        val canPasteBokeh = isPurchased.value
        val (cropWidth, cropHeight) = PostEditGeometry.editedDimensions(
            current.width,
            current.height,
            settings.postRotationDegrees,
            settings.postStraightenDegrees
        )
        val cropRegion = copied.normalizedCropRect
            ?.takeIf { cropWidth > 0 && cropHeight > 0 }
            ?.let { rect ->
                android.graphics.Rect(
                    (rect.left * cropWidth).roundToInt(),
                    (rect.top * cropHeight).roundToInt(),
                    (rect.right * cropWidth).roundToInt(),
                    (rect.bottom * cropHeight).roundToInt()
                )
            }

        return current.copy(
            lutId = settings.lutId,
            frameId = settings.frameId,
            customProperties = PhotoStacks.keepStackOf(
                current.customProperties,
                RawMgcTuningSnr.preserveCaptureProperties(
                    original = current.customProperties,
                    edited = (settings.customProperties - VideoColorMetadata.OVERRIDE_KEY) +
                        current.customProperties.filterKeys { it == VideoColorMetadata.OVERRIDE_KEY },
                ),
            ),
            colorRecipeParams = settings.colorRecipeParams?.deepCopy(),
            photoColorRecipeEdits = settings.photoColorRecipeEdits,
            sharpening = if (copyDetailProcessing && settings.sharpening != null) {
                settings.sharpening
            } else {
                current.sharpening
            },
            noiseReduction =
                if (copyDetailProcessing && settings.noiseReduction != null) {
                    settings.noiseReduction
                } else {
                    current.noiseReduction
                },
            chromaNoiseReduction =
                if (copyDetailProcessing && settings.chromaNoiseReduction != null) {
                    settings.chromaNoiseReduction
                } else {
                    current.chromaNoiseReduction
                },
            computationalAperture = if (canPasteBokeh) settings.computationalAperture else current.computationalAperture,
            computationalBokehStyle = if (canPasteBokeh) settings.computationalBokehStyle else current.computationalBokehStyle,
            computationalDepthModel = if (canPasteBokeh) {
                settings.computationalDepthModel ?: settings.bokehDepthModel.persistedName
            } else current.computationalDepthModel,
            focusPointX = if (canPasteBokeh) settings.focusPointX else current.focusPointX,
            focusPointY = if (canPasteBokeh) settings.focusPointY else current.focusPointY,
            postCropRegion = cropRegion,
            postRotationDegrees =
                PostEditGeometry.normalizeRotation(settings.postRotationDegrees),
            postStraightenDegrees =
                PostEditGeometry.normalizeStraightenDegrees(settings.postStraightenDegrees),
            postMirrorHorizontal = settings.postMirrorHorizontal,
            applyEffectsToVideo = settings.applyEffectsToVideo
        ).keepLegacyBokehCache(current)
    }

    /**
     * 从详情页将剪贴板设置直接保存到当前照片，不进入编辑模式。
     */
    fun pasteCopiedSettingsToPhoto(
        photo: MediaData,
        onComplete: (Boolean) -> Unit = {}
    ) {
        val copied = copiedEditSettings ?: run {
            onComplete(false)
            return
        }
        val selectedTabSnapshot = selectedTab

        viewModelScope.launch {
            try {
                val context = getApplication<Application>()
                val result = withContext(Dispatchers.IO) {
                    val targetPhotoId = if (selectedTabSnapshot == GalleryTab.SYSTEM) {
                        photo.relatedPhoto?.id
                            ?: findPhotonPhotoBySourceUri(photo.uri)?.id
                            ?: GalleryManager.importPhoto(context, photo.uri, null)
                    } else {
                        photo.id
                    } ?: return@withContext null

                    val targetIsRaw = isRawCapture(context, targetPhotoId)
                    val fallbackMetadata = photo.relatedPhoto?.metadata
                        ?: photo.metadata
                        ?: MediaMetadata(
                            mediaType = photo.mediaType,
                            width = photo.width,
                            height = photo.height
                        )
                    var bokehChanged = false
                    val updated = GalleryManager.updateMetadata(
                        context,
                        targetPhotoId
                    ) { latest ->
                        val metadataWithResolvedSize =
                            if (latest.width > 0 && latest.height > 0) {
                                latest
                            } else {
                                latest.copy(
                                    width = fallbackMetadata.width,
                                    height = fallbackMetadata.height
                                )
                            }
                        applyCopiedEditSettings(
                            current = metadataWithResolvedSize,
                            copied = copied,
                            copyDetailProcessing = !targetIsRaw
                        ).also { bokehChanged = !latest.hasSameBokehSettings(it) }
                    } ?: return@withContext null

                    refreshPastedBokeh(context, targetPhotoId, updated, bokehChanged)
                    invalidatePreviewCache(targetPhotoId)
                    GalleryManager.deleteDetailHdrFile(context, targetPhotoId)
                    GalleryManager.queueDetailHdrCacheBuild(
                        context = context,
                        photoId = targetPhotoId,
                        metadata = updated,
                        sharpening = updated.sharpening ?: 0f,
                        noiseReduction = updated.noiseReduction ?: 0f,
                        chromaNoiseReduction = updated.chromaNoiseReduction ?: 0f
                    )
                    GalleryManager.updateThumbnail(
                        context = context,
                        photoId = targetPhotoId,
                        photoProcessor = contentRepository.photoProcessor,
                        metadata = updated
                    )
                    targetPhotoId to updated
                }

                if (result == null) {
                    onComplete(false)
                    return@launch
                }
                val (targetPhotoId, updated) = result
                currentMediaMetadata = updated
                currentPhotoMetadataId = photo.id
                photo.relatedPhoto?.metadata = updated
                if (selectedTabSnapshot == GalleryTab.PHOTON) {
                    photo.metadata = updated
                }
                applyPhotoMetadataUpdateToMemory(targetPhotoId, updated)
                if (selectedTabSnapshot == GalleryTab.SYSTEM) {
                    loadPhotos(reset = true)
                    _photos.value.firstOrNull { it.id == targetPhotoId }?.let {
                        linkSystemPhotoToPhoton(photo.id, it)
                    }
                }
                photoRefreshKeys[targetPhotoId] = System.currentTimeMillis()
                onComplete(true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PLog.e(TAG, "Failed to paste settings to photo ${photo.id}", e)
                onComplete(false)
            }
        }
    }

    /**
     * 将剪贴板中的设置批量应用到选中的照片。系统相册照片会先建立 Photon 副本，
     * 使粘贴保持非破坏性，并与单张编辑保存使用同一份元数据链路。
     */
    fun pasteCopiedSettingsToSelectedPhotos(
        onComplete: (successCount: Int, total: Int) -> Unit = { _, _ -> }
    ) {
        if (_isExporting.value || _isPastingSettings.value) return
        val copied = copiedEditSettings ?: run {
            onComplete(0, 0)
            return
        }
        val selectedSnapshot = selectedPhotos.filter { it.isImage }
        if (selectedSnapshot.isEmpty()) {
            onComplete(0, 0)
            return
        }
        val selectedTabSnapshot = selectedTab

        viewModelScope.launch {
            _isPastingSettings.value = true
            val total = selectedSnapshot.size
            pasteSettingsProgress = 0 to total
            _batchOperationProgress.value = GalleryBatchOperationProgress(
                operation = GalleryBatchOperation.PASTE_SETTINGS,
                completed = 0,
                total = total
            )
            var successCount = 0

            try {
                val context = getApplication<Application>()
                withContext(Dispatchers.IO) {
                    selectedSnapshot.forEachIndexed { index, photo ->
                        var refreshedPhotoId: String? = null
                        try {
                            val targetPhotoId = if (selectedTabSnapshot == GalleryTab.SYSTEM) {
                                photo.relatedPhoto?.id
                                    ?: findPhotonPhotoBySourceUri(photo.uri)?.id
                                    ?: GalleryManager.importPhoto(context, photo.uri, null)
                            } else {
                                photo.id
                            }
                            if (targetPhotoId != null) {
                                val targetIsRaw = isRawCapture(context, targetPhotoId)
                                val current = GalleryManager.loadMetadata(context, targetPhotoId)
                                    ?: photo.relatedPhoto?.metadata
                                    ?: photo.metadata
                                    ?: MediaMetadata(
                                        width = photo.width,
                                        height = photo.height,
                                        mediaType = photo.mediaType
                                    )
                                var bokehChanged = false
                                val updated = GalleryManager.updateMetadata(
                                    context,
                                    targetPhotoId
                                ) { latest ->
                                    val metadataWithResolvedSize =
                                        if (latest.width > 0 && latest.height > 0) {
                                            latest
                                        } else {
                                            latest.copy(
                                                width = current.width,
                                                height = current.height
                                            )
                                        }
                                    applyCopiedEditSettings(
                                        metadataWithResolvedSize,
                                        copied,
                                        copyDetailProcessing = !targetIsRaw
                                    ).also { bokehChanged = !latest.hasSameBokehSettings(it) }
                                }
                                if (updated != null) {
                                    refreshPastedBokeh(context, targetPhotoId, updated, bokehChanged)
                                    invalidatePreviewCache(targetPhotoId)
                                    GalleryManager.deleteDetailHdrFile(context, targetPhotoId)
                                    GalleryManager.queueDetailHdrCacheBuild(
                                        context = context,
                                        photoId = targetPhotoId,
                                        metadata = updated,
                                        sharpening = updated.sharpening ?: 0f,
                                        noiseReduction = updated.noiseReduction ?: 0f,
                                        chromaNoiseReduction =
                                            updated.chromaNoiseReduction ?: 0f
                                    )
                                    GalleryManager.updateThumbnail(
                                        context = context,
                                        photoId = targetPhotoId,
                                        photoProcessor = contentRepository.photoProcessor,
                                        metadata = updated
                                    )
                                    refreshedPhotoId = targetPhotoId
                                    successCount += 1
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            PLog.e(
                                TAG,
                                "Failed to paste settings to selected photo ${photo.id}",
                                e
                            )
                        } finally {
                            withContext(Dispatchers.Main) {
                                val completed = index + 1
                                pasteSettingsProgress = completed to total
                                _batchOperationProgress.value =
                                    GalleryBatchOperationProgress(
                                        operation =
                                            GalleryBatchOperation.PASTE_SETTINGS,
                                        completed = completed,
                                        total = total
                                    )
                                refreshedPhotoId?.let { photoId ->
                                    photoRefreshKeys[photoId] = System.currentTimeMillis()
                                }
                            }
                        }
                    }
                }

                exitSelectionMode()
                loadPhotos(reset = true)
                onComplete(successCount, total)
            } finally {
                _isPastingSettings.value = false
                pasteSettingsProgress = 0 to 0
                _batchOperationProgress.value = null
            }
        }
    }

    /**
     * 批量导出选中的照片
     */
    fun exportSelectedPhotos(onComplete: (Int) -> Unit = {}) {
        if (_isExporting.value || _isPastingSettings.value) return
        val selectedSnapshot = selectedPhotos.toList()
        if (selectedSnapshot.isEmpty()) return
        val toExport = selectedSnapshot.filter { it.isImage }
        if (toExport.isEmpty()) {
            onComplete(0)
            return
        }
        val selectedTabSnapshot = selectedTab

        viewModelScope.launch {
            _isExporting.value = true
            val total = toExport.size
            exportProgress = 0 to total
            _batchOperationProgress.value = GalleryBatchOperationProgress(
                operation = GalleryBatchOperation.EXPORT,
                completed = 0,
                total = total
            )
            var successCount = 0
            
            try {
                val context = getApplication<Application>()
                val quality = userPreferencesRepository.latest().photoQuality
                
                withContext(Dispatchers.IO) {
                    toExport.forEachIndexed { index, photo ->
                        try {
                            val photoId = if (selectedTabSnapshot == GalleryTab.SYSTEM) {
                                photo.relatedPhoto?.id
                            } else {
                                photo.id
                            }
                            if (photoId != null) {
                                GalleryManager.awaitDeferredRawDng(photoId)
                                val metadata = GalleryManager.loadMetadata(context, photoId)
                                    ?: photo.relatedPhoto?.metadata
                                    ?: photo.metadata
                                    ?: MediaMetadata()
                                val exported = GalleryManager.exportPhoto(
                                    context = context,
                                    id = photoId,
                                    photoProcessor = contentRepository.photoProcessor,
                                    metadata = metadata,
                                    sharpeningValue = null,
                                    noiseReductionValue = 0f,
                                    chromaNoiseReductionValue = 0f,
                                    photoQuality = quality,
                                )
                                if (exported) {
                                    successCount += 1
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            PLog.e(
                                TAG,
                                "Failed to export selected photo ${photo.id}",
                                e
                            )
                        } finally {
                            withContext(Dispatchers.Main) {
                                val completed = index + 1
                                exportProgress = completed to total
                                _batchOperationProgress.value =
                                    GalleryBatchOperationProgress(
                                        operation = GalleryBatchOperation.EXPORT,
                                        completed = completed,
                                        total = total
                                    )
                            }
                        }
                    }
                }
                
                exitSelectionMode()
                loadPhotos()
                onComplete(successCount)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PLog.e(TAG, "Failed to batch export photos", e)
                onComplete(0)
            } finally {
                _isExporting.value = false
                exportProgress = 0 to 0
                _batchOperationProgress.value = null
            }
        }
    }

    private data class ShareRequest(val uri: Uri, val mimeType: String)

    private suspend fun prepareShareRequest(photo: MediaData, slowed: Boolean = false): ShareRequest? = withContext(Dispatchers.IO) {
        try {
            val context = getApplication<Application>()
            if (photo.isVideo) {
                val shareUri = videoUri(photo)
                if (slowed && videoRate(photo).isHighFrameRate) {
                    // Overwritten by the next share of this video, like the photo copies below
                    val slowedFile = File(File(context.cacheDir, "shared").apply { mkdirs() }, "share_${photo.id}_slowed.mp4")
                    if (!SlowedCopy.write(context, shareUri, slowedFile)) return@withContext null
                    return@withContext ShareRequest(
                        uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", slowedFile),
                        mimeType = "video/mp4"
                    )
                }
                return@withContext ShareRequest(
                    uri = shareUri,
                    mimeType = photo.mimeType ?: photo.metadata?.mimeType ?: "video/*"
                )
            }
            GalleryManager.awaitDeferredRawDng(photo.id)
            val metadata =
                photo.metadata ?: GalleryManager.loadMetadata(context, photo.id) ?: MediaMetadata()

            // 处理照片：跟随用户设置
            val processedBitmap = contentRepository.photoProcessor.process(
                context, photo.id, metadata,
                0f, 0f, 0f
            ) ?: return@withContext null

            // 保存到缓存目录
            val sharedDir = File(context.cacheDir, "shared")
            if (!sharedDir.exists()) sharedDir.mkdirs()

            val sharedFile = File(sharedDir, "share_${photo.id}.jpg")
            FileOutputStream(sharedFile).use { out ->
                // 使用用户设置的照片质量
                processedBitmap.compress(
                    Bitmap.CompressFormat.JPEG,
                    userPreferencesRepository.latest().photoQuality,
                    out
                )
            }

            processedBitmap.recycle()

            ShareRequest(
                uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    sharedFile
                ),
                mimeType = "image/jpeg"
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to prepare shared photo", e)
            null
        }
    }

    /**
     * 批量导入照片
     */
    fun importPhotos(uris: List<Uri>, videoUris: List<Uri?>? = null, onImportFinished: (List<String>) -> Unit = {}) {
        if (uris.isEmpty()) return

        viewModelScope.launch {
            _isLoading.value = true
            try {
                val context = getApplication<Application>()
                val importedIds = mutableListOf<String>()

                withContext(Dispatchers.IO) {
                    uris.forEachIndexed { index, uri ->
                        val videoUri = videoUris?.getOrNull(index)
                        val photoId = GalleryManager.importPhoto(context, uri, null, null, videoUri = videoUri)
                        if (photoId != null) {
                            importedIds.add(photoId)
                        }
                    }
                }

                if (importedIds.isNotEmpty()) {
                    if (importedIds.size == 1 && selectedTab != GalleryTab.PHOTON) {
                        selectTab(GalleryTab.PHOTON)
                    } else {
                        loadPhotos()
                    }
                }
                onImportFinished(importedIds)
                PLog.d(TAG, "Imported ${importedIds.size} of ${uris.size} photos")
            } catch (e: Exception) {
                PLog.e(TAG, "Failed to import photos", e)
            } finally {
                _isLoading.value = false
            }
        }
    }

    /** A system item already has a Lilac copy: the one linked to it, or one made from or exported to its file. */
    fun isInLilac(photo: MediaData): Boolean = photo.relatedPhoto != null || findPhotonPhotoBySourceUri(photo.uri) != null

    /**
     * Copies the selected system items that have no Lilac copy yet into Lilac's library, then leaves selection.
     * Reports how many were added and how many already had a copy.
     */
    fun addSelectedToLilac(onComplete: (added: Int, alreadyIn: Int) -> Unit) {
        if (_isExporting.value || _isPastingSettings.value || _batchOperationProgress.value != null) return
        val selectedSnapshot = selectedPhotos.toList()
        val toAdd = selectedSnapshot.filterNot(::isInLilac)
        val alreadyIn = selectedSnapshot.size - toAdd.size
        if (toAdd.isEmpty()) return onComplete(0, alreadyIn)
        _batchOperationProgress.value = GalleryBatchOperationProgress(GalleryBatchOperation.ADD_TO_LILAC, 0, toAdd.size)
        viewModelScope.launch {
            var added = 0
            try {
                val context = getApplication<Application>()
                toAdd.forEachIndexed { index, photo ->
                    try {
                        if (GalleryManager.importPhoto(context, photo.uri, null) != null) added++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        PLog.e(TAG, "Failed to add ${photo.uri} to Lilac", e)
                    }
                    _batchOperationProgress.value = GalleryBatchOperationProgress(GalleryBatchOperation.ADD_TO_LILAC, index + 1, toAdd.size)
                }
                exitSelectionMode()
                // The System tab links each item to its new copy by source URI once Lilac's list is reloaded.
                loadPhotos(reset = true)
                onComplete(added, alreadyIn)
            } finally {
                _batchOperationProgress.value = null
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        AestheticScoreRepository.cancelAll()
        contentRepository.lutManager.clearCache()
    }

    /**
     * 发起购买
     */
    fun purchase(activity: android.app.Activity) {
        billingManager.purchase(activity)
    }

    /**
     * 获取自定义导入管理器
     */
    fun getCustomImportManager() = contentRepository.getCustomImportManager()

    /**
     * 估计 Bitmap 的平均亮度（调试用）
     */
    private fun estimateAverageBrightness(bitmap: Bitmap): Float {
        return try {
            // 缩小尺寸以快速计算
            val scaledBitmap = bitmap.scale(64, 64, false)
            val pixels = IntArray(64 * 64)
            scaledBitmap.getPixels(pixels, 0, 64, 0, 0, 64, 64)

            var totalLuma = 0f
            for (pixel in pixels) {
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                totalLuma += (0.2126f * r + 0.7152f * g + 0.0722f * b)
            }
            scaledBitmap.recycle()
            totalLuma / (64 * 64) / 255f
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to estimate brightness", e)
            0f
        }
    }

    fun canToggleManualHdrEnhance(photo: MediaData): Boolean {
        if (photo.isVideo) return false
        val metadata = photo.metadata ?: photo.relatedPhoto?.metadata ?: return false
        return metadata.hasEmbeddedGainmap ||
            GalleryManager.getDngFile(getApplication(), photo.id).exists() ||
            GalleryManager.getHighQualityPhotoFile(getApplication(), photo.id).exists() ||
            GalleryManager.getPhotoFile(getApplication(), photo.id).exists()
    }

    fun isManualHdrEnhanceEnabled(photo: MediaData): Boolean {
        if (photo.isVideo) return false
        val metadata = photo.metadata ?: photo.relatedPhoto?.metadata ?: return false
        return metadata.manualHdrEffectEnabled
    }

    fun getManualHdrStrength(photo: MediaData): Float {
        val metadata = photo.metadata ?: photo.relatedPhoto?.metadata
        return HdrGainmapStrength.coerce(metadata?.hdrEffectStrength)
    }

    fun toggleManualHdrEnhance(photo: MediaData, onComplete: (Boolean) -> Unit = {}) {
        if (!canToggleManualHdrEnhance(photo)) {
            onComplete(false)
            return
        }
        viewModelScope.launch {
            try {
                val context = getApplication<Application>()
                val updatedMetadata = updatePhotoMetadata(photo.id) {
                    it.copy(manualHdrEffectEnabled = !it.manualHdrEffectEnabled)
                }
                if (updatedMetadata != null) {
                    invalidatePreviewCache(photo.id)
                    if (updatedMetadata.manualHdrEffectEnabled) {
                        GalleryManager.queueDetailHdrCacheBuild(
                            context = context,
                            photoId = photo.id,
                            metadata = updatedMetadata,
                            sharpening = updatedMetadata.sharpening ?: 0f,
                            noiseReduction = updatedMetadata.noiseReduction ?: 0f,
                            chromaNoiseReduction = updatedMetadata.chromaNoiseReduction ?: 0f
                        )
                    } else {
                        GalleryManager.deleteDetailHdrFile(context, photo.id)
                    }
                    photoRefreshKeys[photo.id] = System.currentTimeMillis()
                }
                onComplete(updatedMetadata != null)
            } catch (e: Exception) {
                PLog.e(TAG, "Failed to toggle manual HDR enhance", e)
                onComplete(false)
            }
        }
    }

    fun setManualHdrStrength(
        photo: MediaData,
        strength: Float,
        onComplete: (Boolean) -> Unit = {}
    ) {
        if (!canToggleManualHdrEnhance(photo)) {
            onComplete(false)
            return
        }
        viewModelScope.launch {
            try {
                val context = getApplication<Application>()
                val updatedMetadata = updatePhotoMetadata(photo.id) {
                    it.copy(
                        manualHdrEffectEnabled = true,
                        hdrEffectStrength = HdrGainmapStrength.coerce(strength)
                    )
                }
                if (updatedMetadata != null) {
                    invalidatePreviewCache(photo.id)
                    GalleryManager.deleteDetailHdrFile(context, photo.id)
                    GalleryManager.queueDetailHdrCacheBuild(
                        context = context,
                        photoId = photo.id,
                        metadata = updatedMetadata,
                        sharpening = updatedMetadata.sharpening ?: 0f,
                        noiseReduction = updatedMetadata.noiseReduction ?: 0f,
                        chromaNoiseReduction = updatedMetadata.chromaNoiseReduction ?: 0f
                    )
                    photoRefreshKeys[photo.id] = System.currentTimeMillis()
                }
                onComplete(updatedMetadata != null)
            } catch (e: Exception) {
                PLog.e(TAG, "Failed to update manual HDR strength", e)
                onComplete(false)
            }
        }
    }
}
