package com.hinnka.mycamera

import android.app.Activity
import com.hinnka.mycamera.ui.prefs.rememberUserPreferencesRepository
import com.hinnka.mycamera.ui.prefs.preferenceValue
import com.hinnka.mycamera.data.ContentRepository
import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.animation.EnterExitState
import com.hinnka.mycamera.ui.gallery.PhotoMorphProxy
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine
import androidx.navigation.NavController
import androidx.navigation.NavType
import androidx.navigation.NavBackStackEntry
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.hinnka.mycamera.camera.AspectRatio
import com.hinnka.mycamera.data.CustomImportManager
import com.hinnka.mycamera.gallery.GalleryManager
import com.hinnka.mycamera.lut.creator.LutCreatorScreen
import com.hinnka.mycamera.lut.creator.LutCreatorViewModel
import com.hinnka.mycamera.render.RenderQueue
import com.hinnka.mycamera.screencapture.ScreenCaptureRenderConfigStore
import com.hinnka.mycamera.ui.camera.CameraScreen
import com.hinnka.mycamera.ui.camera.CaptureForCaller
import com.hinnka.mycamera.ui.camera.CaptureForCallerFlow
import com.hinnka.mycamera.ui.camera.LocalCaptureForCaller
import com.hinnka.mycamera.ui.camera.LocalPhoneLocked
import android.provider.MediaStore
import com.hinnka.mycamera.data.FilmData
import com.hinnka.mycamera.ui.camera.ColorWalkScreen
import com.hinnka.mycamera.ui.camera.FilmDetailScreen
import com.hinnka.mycamera.ui.camera.FilmLibraryScreen
import com.hinnka.mycamera.ui.camera.ToolboxScreen
import com.hinnka.mycamera.ui.camera.PuzzleScreen
import com.hinnka.mycamera.ui.gallery.GalleryDetailScreen
import com.hinnka.mycamera.ui.gallery.GalleryScreen
import com.hinnka.mycamera.ui.gallery.GalleryEditScreen
import com.hinnka.mycamera.ui.gallery.LocalPhotoMorph
import com.hinnka.mycamera.ui.gallery.PHOTO_MORPH_MS
import com.hinnka.mycamera.ui.gallery.PhotoMorph
import com.hinnka.mycamera.ui.gallery.PhotoMorphEasing
import com.hinnka.mycamera.ui.gallery.RenderQueueScreen
import com.hinnka.mycamera.ui.settings.FilterManagementScreen
import com.hinnka.mycamera.ui.settings.FrameEditorScreen
import com.hinnka.mycamera.ui.settings.FrameManagementScreen
import com.hinnka.mycamera.ui.settings.PhantomPipCropScreen
import com.hinnka.mycamera.ui.settings.SettingsScreen
import com.hinnka.mycamera.ui.settings.SettingsTarget
import com.hinnka.mycamera.ui.settings.PresetEditorScreen
import com.hinnka.mycamera.ui.settings.PresetManagementScreen
import com.hinnka.mycamera.ui.theme.PhotonCameraTheme
import com.hinnka.mycamera.update.AppUpdateManager
import com.hinnka.mycamera.utils.BuglyHelper
import com.hinnka.mycamera.utils.DeviceUtil
import com.hinnka.mycamera.utils.OrientationObserver
import com.hinnka.mycamera.utils.PLog
import com.hinnka.mycamera.utils.StartupGate
import com.hinnka.mycamera.utils.StartupTrace
import com.hinnka.mycamera.video.CaptureMode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import com.hinnka.mycamera.viewmodel.CameraViewModel
import com.hinnka.mycamera.viewmodel.GalleryTab
import com.hinnka.mycamera.viewmodel.GalleryViewModel
import java.util.Locale

/**
 * 路由常量
 */
object Routes {
    const val CAMERA = "camera"
    const val GALLERY = "gallery"
    const val PHOTO_DETAIL = "photo_detail/{tab}/{index}?photoId={photoId}"
    const val PHOTO_EDIT = "photo_edit"
    const val SETTINGS = "settings?target={target}"
    const val FILTER_MANAGEMENT = "filter_management?locateLutId={locateLutId}&videoLut={videoLut}"
    const val FRAME_MANAGEMENT = "frame_management"
    const val FRAME_EDITOR = "frame_editor?frameId={frameId}&imageFrame={imageFrame}"
    const val LUT_CREATOR = "lut_creator"
    const val LUT_SYNTHESIS = "lut_synthesis"
    const val TOOLBOX = "toolbox"
    const val PUZZLE = "puzzle"
    const val PRESET_EDITOR = "preset_editor?presetId={presetId}"
    const val PRESET_MANAGEMENT = "preset_management"
    const val RENDER_QUEUE = "render_queue"

    fun presetEditor(presetId: String? = null): String {
        return if (presetId != null) "preset_editor?presetId=$presetId" else "preset_editor"
    }
    const val PHANTOM_PIP_CROP = "phantom_pip_crop"
    const val COLOR_WALK = "color_walk"
    const val FILM_LIBRARY = "film_library"
    const val FILM_DETAIL = "film_detail/{filmId}"

    fun filmDetail(filmId: String) = "film_detail/$filmId"

    fun photoDetail(tab: GalleryTab = GalleryTab.PHOTON, index: Int = 0, photoId: String? = null) =
        "photo_detail/$tab/$index" + (if (photoId != null) "?photoId=$photoId" else "")

    fun settings(target: SettingsTarget? = null): String =
        if (target == null) "settings" else "settings?target=${target.name}"

    fun filterManagement(locateLutId: String? = null, videoLut: Boolean = false): String {
        val arguments = buildList {
            locateLutId?.let { add("locateLutId=$it") }
            if (videoLut) add("videoLut=true")
        }
        return "filter_management" + arguments.takeIf { it.isNotEmpty() }
            ?.joinToString(prefix = "?", separator = "&")
            .orEmpty()
    }

    fun frameEditor(frameId: String? = null, imageFrame: Boolean = false): String {
        return buildString {
            append("frame_editor?imageFrame=$imageFrame")
            if (frameId != null) {
                append("&frameId=$frameId")
            }
        }
    }
}

private val ZIP_IMPORT_MIME_TYPES = setOf(
    "application/zip",
    "application/x-zip-compressed"
)

private val CUBE_IMPORT_MIME_TYPES = setOf(
    "application/cube",
    "application/x-cube",
    "application/vnd.adobe.cube",
    "application/vnd.iridas.cube"
)

private const val CAMERA_REVIEW_ACTION = "com.android.camera.action.REVIEW"
private const val PROVIDER_REVIEW_ACTION = "android.provider.action.REVIEW"
private const val PROVIDER_REVIEW_SECURE_ACTION = "android.provider.action.REVIEW_SECURE"
private const val PHOTOS_SECURE_REVIEW_ACTION = "com.google.android.apps.photos.action.SECURE_REVIEW"
private const val PHOTOS_MARS_REVIEW_ACTION = "com.google.android.apps.photos.mars.api.ACTION_REVIEW"
private const val PHOTOS_MARS_REVIEW_SECURE_ACTION = "com.google.android.apps.photos.mars.api.ACTION_REVIEW_SECURE"
private const val MEDIASTORE_AUTHORITY = "media"

private val EXTERNAL_GALLERY_REVIEW_ACTIONS = setOf(
    CAMERA_REVIEW_ACTION,
    PROVIDER_REVIEW_ACTION,
    PROVIDER_REVIEW_SECURE_ACTION,
    PHOTOS_SECURE_REVIEW_ACTION,
    PHOTOS_MARS_REVIEW_ACTION,
    PHOTOS_MARS_REVIEW_SECURE_ACTION
)

/** Another app's "take a photo" or "record a video" request. Its own activity because results need the standard launch mode. */
class CaptureActivity : MainActivity()

open class MainActivity : AppCompatActivity() {

    private val cameraViewModel: CameraViewModel by viewModels()
    private val userPreferencesRepository by lazy {
        ContentRepository.getInstance(this).userPreferencesRepository
    }
    private val galleryViewModel: GalleryViewModel by viewModels()

    private val permissions =
        arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)

    // Notifications are asked on the same screen but are optional: the render queue works without them.
    private val requestedPermissions =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions + Manifest.permission.POST_NOTIFICATIONS
        } else {
            permissions
        }

    private var hasPermissions by mutableStateOf(false)

    private val keyguard by lazy { getSystemService(android.app.KeyguardManager::class.java) }
    // The camera is showing over the lock screen. Everything but the camera screen asks for the unlock.
    private var phoneLocked by mutableStateOf(false)

    /** A launch while the phone is locked (camera key, power button) shows the camera without the unlock. */
    private fun showOverLockScreen() {
        phoneLocked = keyguard.isKeyguardLocked
        if (phoneLocked) setShowWhenLocked(true)
    }

    private fun unlockPhone(onResult: (Boolean) -> Unit) {
        keyguard.requestDismissKeyguard(this, object : android.app.KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() {
                phoneLocked = false
                onResult(true)
            }
            override fun onDismissCancelled() = onResult(false)
            override fun onDismissError() = onResult(false)
        })
    }
    private var pendingRoute by mutableStateOf<String?>(null)
    private var pendingLutImportUris by mutableStateOf<List<Uri>>(emptyList())
    private var externalGalleryReviewReturnToCaller by mutableStateOf(false)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        hasPermissions = permissions.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun applyPreferredWindowColorMode(useHdrScreenMode: Boolean, useP3ColorSpace: Boolean) {
        val configuration = resources.configuration
        when {
            useHdrScreenMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !DeviceUtil.isHarmonyOS && configuration.isScreenHdr -> {
                window.colorMode = ActivityInfo.COLOR_MODE_HDR
            }
            useP3ColorSpace && configuration.isScreenWideColorGamut -> {
                window.colorMode = ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT
            }
            else -> {
                window.colorMode = ActivityInfo.COLOR_MODE_DEFAULT
            }
        }
    }

    private fun applyWindowScreenBrightness(brightness: Float?) {
        val updatedAttributes = window.attributes.apply {
            screenBrightness = brightness?.coerceIn(0f, 1f)
                ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        window.attributes = updatedAttributes
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        super.onCreate(savedInstanceState)
        StartupTrace.mark("MainActivity.onCreate start")
        showOverLockScreen()
        val asked = intent?.action
        // The secure request comes from the lock screen; it is answered like a photo request, still locked.
        if (asked == MediaStore.ACTION_IMAGE_CAPTURE || asked == MediaStore.ACTION_IMAGE_CAPTURE_SECURE ||
            asked == MediaStore.ACTION_VIDEO_CAPTURE) {
            val video = asked == MediaStore.ACTION_VIDEO_CAPTURE
            // Saved before anything reads the settings, so the camera opens in the asked mode at once instead
            // of opening in the last-used one and reopening (about 1 s). The settings write takes milliseconds.
            // A photo for another app is the stacked photo with no look, so the viewfinder shows none either.
            runBlocking {
                userPreferencesRepository.update { beginCallerCapture(video) }
                userPreferencesRepository.flow { it.captureMode to it.useRaw }
                    .first { (mode, raw) -> mode == (if (video) CaptureMode.VIDEO else CaptureMode.PHOTO) && (video || !raw) }
            }
            cameraViewModel.captureForCaller = CaptureForCaller(close = ::finish, video = video)
        } else {
            // A process killed while the capture screen for another app was open never put the user's settings
            // back; do it before anything reads them. Reads the settings that startup reads anyway.
            runBlocking {
                if (userPreferencesRepository.latest().hasSettingsBeforeCaller) {
                    userPreferencesRepository.update { endCallerCapture() }
                    userPreferencesRepository.flow { it.hasSettingsBeforeCaller }.first { !it }
                }
            }
        }

        // 启用全屏模式
        StartupTrace.measure("MainActivity.enableEdgeToEdge") {
            enableEdgeToEdge(
                statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
                navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
            )
        }
        hideSystemUI()
        StartupTrace.mark("MainActivity.hideSystemUI applied")
        
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    userPreferencesRepository.flow { it.useHdrScreenMode },
                    userPreferencesRepository.flow { it.useP3ColorSpace }
                ) { useHdrScreen, useP3 ->
                    useHdrScreen to useP3
                }.collect { (useHdrScreen, useP3) ->
                    applyPreferredWindowColorMode(useHdrScreen, useP3)
                    StartupTrace.mark("MainActivity.applyPreferredWindowColorMode applied: useHdrScreen=$useHdrScreen, useP3=$useP3")
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                userPreferencesRepository.flow { it.windowScreenBrightness }.collect { brightness ->
                    applyWindowScreenBrightness(brightness)
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                userPreferencesRepository.flow { it.autoRotateEnabled }.collect { enabled ->
                    OrientationObserver.updateUiAutoRotateEnabled(enabled)
                }
            }
        }

        OrientationObserver.observe(this)
        StartupTrace.mark("MainActivity.OrientationObserver.observe applied")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            GalleryManager.hdrSdrRatio = display?.hdrSdrRatio ?: 0f
        }
        PLog.d("MainActivity", "hdrSdrRatio=${GalleryManager.hdrSdrRatio}")

        // 检查权限
        hasPermissions = permissions.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
        StartupTrace.mark("MainActivity.permissions checked", "hasPermissions=$hasPermissions")

        handleIntent(intent)
        // A restored activity keeps the screen it was on.
        if (savedInstanceState == null && GalleryLauncher.launched(intent)) pendingRoute = Routes.GALLERY
        StartupTrace.mark("MainActivity.intent handled", "pendingRoute=$pendingRoute")

        lifecycleScope.launch {
            FilmData.init(this@MainActivity)
        }

        // Opening another screen or the permission screen: no viewfinder to wait for.
        if (pendingRoute != null || !hasPermissions) StartupGate.open()
        // Cold start into the camera: open it while the UI is still being built. A restored activity
        // may come back to another screen, so it keeps the usual start from the camera screen.
        if (pendingRoute == null && hasPermissions && savedInstanceState == null) {
            cameraViewModel.startCameraEarly()
        }

        // The gallery loads in the background; only the camera settings must be ready.
        splashScreen.setKeepOnScreenCondition { !cameraViewModel.isInitialized.value }


        StartupTrace.mark("MainActivity.setContent start")
        setContent {
            StartupComposeReadyEffect()
            val currentLutLook by cameraViewModel.currentLutLook.collectAsState()
            val phantomPipCrop by preferenceValue { it.phantomPipCrop }
            ScreenCaptureRenderConfigStore.save(
                creativeLutConfig = currentLutLook.config,
                creativeColorRecipeParams = currentLutLook.recipe,
                crop = phantomPipCrop
            )

            PhotonCameraTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = Color.Black
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        val cameraInitialized by cameraViewModel.isInitialized.collectAsState()

                        LaunchedEffect(cameraInitialized) {
                            if (cameraInitialized) {
                                cameraViewModel.onShutterAnimationTriggered()
                            }
                        }

                        val captureForCaller = cameraViewModel.captureForCaller
                        if (hasPermissions) CompositionLocalProvider(
                            LocalCaptureForCaller provides captureForCaller,
                            LocalPhoneLocked provides phoneLocked,
                        ) {
                            NavigationHost(
                                unlockPhone = ::unlockPhone,
                                cameraViewModel = cameraViewModel,
                                galleryViewModel = galleryViewModel,
                                pendingRoute = pendingRoute,
                                onRouteHandled = { pendingRoute = null },
                                pendingLutImportUris = pendingLutImportUris,
                                onLutImportHandled = { pendingLutImportUris = emptyList() },
                                externalGalleryReviewReturnToCaller = externalGalleryReviewReturnToCaller,
                                onExternalGalleryReviewBack = {
                                    externalGalleryReviewReturnToCaller = false
                                    finish()
                                }
                            )
                            captureForCaller?.let { CaptureForCallerFlow(cameraViewModel, it) }
                        } else {
                            PermissionScreen(
                                onRequestPermission = {
                                    RenderQueue.markNotificationPermissionAsked(this@MainActivity)
                                    permissionLauncher.launch(requestedPermissions)
                                }
                            )
                        }

                        AppUpdateInstallPrompt()
                    }
                }
            }
        }
        StartupTrace.mark("MainActivity.setContent end")
        window.decorView.post {
            StartupTrace.mark("MainActivity.decorView.post")
            reportFullyDrawn()
            StartupTrace.reportFullyDrawn("MainActivity.reportFullyDrawn")
        }
    }

    override fun onStart() {
        super.onStart()
        // Visible here, so the queue may start its foreground service.
        RenderQueue.start(this)
        cameraViewModel.setAppInView(true)
    }

    override fun onResume() {
        super.onResume()
        phoneLocked = keyguard.isKeyguardLocked
    }

    override fun onStop() {
        super.onStop()
        // Only a launch while locked shows over the lock screen; a camera left open does not come back over it.
        setShowWhenLocked(false)
        cameraViewModel.setAppInView(false)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // Two-stage camera key: half press (FOCUS) focuses and holds, full press (CAMERA) shoots.
        if (keyCode == KeyEvent.KEYCODE_FOCUS) {
            if (event?.repeatCount == 0) cameraViewModel.onShutterKeyHalfPress()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_CAMERA) {
            if (event?.repeatCount == 0) cameraViewModel.onShutterKeyFullPress()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == 767 || keyCode == 781) {
            if (cameraViewModel.handleVolumeKey(keyCode == KeyEvent.KEYCODE_VOLUME_UP, event?.repeatCount ?: 0)) {
                return true
            }
        }
        PLog.d("MainAct", "onKeyDown: $keyCode")
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_FOCUS) {
            cameraViewModel.onShutterKeyHalfRelease()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_CAMERA) return true
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == 767 || keyCode == 781) &&
            cameraViewModel.handleVolumeKeyUp()
        ) return true
        return super.onKeyUp(keyCode, event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        showOverLockScreen()
        handleIntent(intent)
        if (GalleryLauncher.launched(intent)) pendingRoute = Routes.GALLERY
    }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        val lutImportUris = getExternalLutImportUris(intent)
        if (lutImportUris.isNotEmpty()) {
            PLog.d("MainActivity", "External LUT import intent: action=${intent.action}, type=${intent.type}, count=${lutImportUris.size}")
            pendingLutImportUris = lutImportUris
            pendingRoute = Routes.filterManagement()
        } else if (intent.action == Intent.ACTION_SEND && intent.type?.startsWith("image/") == true) {
            val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            }
            if (uri != null) {
                galleryViewModel.importSharedImage(uri) { photoId ->
                    pendingRoute = Routes.photoDetail(photoId = photoId)
                }
            }
        } else if (intent.action == Intent.ACTION_SEND_MULTIPLE && intent.type?.startsWith("image/") == true) {
            val uris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
            }
            if (!uris.isNullOrEmpty()) {
                galleryViewModel.importSharedImages(uris)
                pendingRoute = Routes.GALLERY
            }
        } else if (isExternalGalleryLaunchIntent(intent)) {
            handleExternalGalleryLaunchIntent(intent)
        } else {
            externalGalleryReviewReturnToCaller = false
        }
        intent.getStringExtra("route")?.let {
            pendingRoute = it
        }
        intent.getBooleanExtra("show_ghost_permissions", false).let {
            cameraViewModel.showGhostPermissions = it
        }
    }

    private fun handleExternalGalleryLaunchIntent(intent: Intent) {
        val data = intent.data
        externalGalleryReviewReturnToCaller = intent.action in EXTERNAL_GALLERY_REVIEW_ACTIONS
        pendingRoute = Routes.GALLERY
        PLog.d(
            "MainActivity",
            "External gallery launch intent: action=${intent.action}, type=${intent.type}, data=$data, returnToCaller=$externalGalleryReviewReturnToCaller; opening gallery while resolving content"
        )
        if (data == null) {
            return
        }

        galleryViewModel.openExternalGalleryContent(
            uri = data,
            onSuccess = { tab, photoId ->
                val route = Routes.photoDetail(tab = tab, photoId = photoId)
                PLog.d("MainActivity", "External gallery content resolved: tab=$tab, photoId=$photoId, route=$route")
                pendingRoute = route
            },
            onFallback = {
                PLog.w("MainActivity", "External gallery content unavailable; remaining in gallery: data=$data")
            }
        )
    }

    private fun getExternalLutImportUris(intent: Intent): List<Uri> {
        return when (intent.action) {
            Intent.ACTION_VIEW -> {
                listOfNotNull(intent.data)
                    .filter { shouldHandleExternalLutImportUri(it, intent.type) }
            }
            Intent.ACTION_SEND -> {
                listOfNotNull(getStreamUri(intent))
                    .filter { shouldHandleExternalLutImportUri(it, intent.type) }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                getStreamUris(intent)
                    .filter { shouldHandleExternalLutImportUri(it, intent.type) }
            }
            else -> emptyList()
        }
    }

    private fun isExternalGalleryLaunchIntent(intent: Intent): Boolean {
        val action = intent.action ?: return false
        return when {
            action == Intent.ACTION_PICK && intent.type?.startsWith("image/") == true -> true
            action == Intent.ACTION_VIEW && isMediaStoreImageViewIntent(intent) -> true
            action in EXTERNAL_GALLERY_REVIEW_ACTIONS -> true
            else -> false
        }
    }

    private fun isMediaStoreImageViewIntent(intent: Intent): Boolean {
        val data = intent.data ?: return false
        val normalizedMimeType = intent.type
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase(Locale.US)
        return data.scheme == "content" &&
                data.authority == MEDIASTORE_AUTHORITY &&
                (normalizedMimeType == null || normalizedMimeType.startsWith("image/"))
    }

    private fun shouldHandleExternalLutImportUri(uri: Uri, mimeType: String?): Boolean {
        val fileName = CustomImportManager.resolveDisplayFileName(this, uri)
        if (CustomImportManager.isExternalLutImportFileName(fileName)) {
            return true
        }

        val normalizedMimeType = mimeType
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase(Locale.US)

        return when {
            normalizedMimeType == null -> false
            normalizedMimeType in ZIP_IMPORT_MIME_TYPES -> true
            normalizedMimeType in CUBE_IMPORT_MIME_TYPES -> true
            normalizedMimeType == "text/plain" -> CustomImportManager.isCubeImportFileName(fileName)
            normalizedMimeType == "application/octet-stream" -> CustomImportManager.isExternalLutImportFileName(fileName)
            else -> false
        }
    }

    private fun getStreamUri(intent: Intent): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        }
    }

    private fun getStreamUris(intent: Intent): List<Uri> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)?.filterNotNull().orEmpty()
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
        }
    }

    private fun hideSystemUI() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).let { controller ->
            controller.hide(WindowInsetsCompat.Type.statusBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}

@Composable
private fun StartupComposeReadyEffect() {
    LaunchedEffect(Unit) {
        StartupTrace.mark("MainActivity.first composition")
    }
}

@Composable
private fun AppUpdateInstallPrompt() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var readyApk by remember { mutableStateOf<java.io.File?>(null) }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            AppUpdateManager.readyApk.collect { apkFile ->
                readyApk = apkFile
            }
        }
    }

    val apkFile = readyApk ?: return
    AlertDialog(
        onDismissRequest = {
            AppUpdateManager.consumeReadyApk(apkFile)
            readyApk = null
        },
        title = {
            Text(
                text = stringResource(R.string.update_ready_title),
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Text(
                text = stringResource(R.string.update_ready_message),
                style = MaterialTheme.typography.bodyMedium
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val installStarted = AppUpdateManager.startInstall(context, apkFile)
                    if (installStarted) {
                        AppUpdateManager.consumeReadyApk(apkFile)
                        readyApk = null
                    } else {
                        android.widget.Toast.makeText(
                            context,
                            R.string.update_install_permission_hint,
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                }
            ) {
                Text(stringResource(R.string.update_install_now))
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    AppUpdateManager.consumeReadyApk(apkFile)
                    readyApk = null
                }
            ) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun NavigationHost(
    cameraViewModel: CameraViewModel,
    galleryViewModel: GalleryViewModel,
    pendingRoute: String? = null,
    onRouteHandled: () -> Unit = {},
    pendingLutImportUris: List<Uri> = emptyList(),
    onLutImportHandled: () -> Unit = {},
    externalGalleryReviewReturnToCaller: Boolean = false,
    onExternalGalleryReviewBack: () -> Unit = {},
    unlockPhone: ((Boolean) -> Unit) -> Unit = {}
) {
    val context = LocalContext.current
    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route
    LaunchedEffect(currentRoute) {
        cameraViewModel.setViewingPhotos(currentRoute == Routes.GALLERY || currentRoute == Routes.PHOTO_DETAIL)
    }
    val backStacksInFlight by CameraViewModel.backStacksInFlight.collectAsState()
    var showStackMemoryWarning by remember { mutableStateOf(false) }
    val warnBeforeCamera = backStacksInFlight > 0 && !externalGalleryReviewReturnToCaller &&
        navController.previousBackStackEntry?.destination?.route == Routes.CAMERA
    val handleGalleryBack: () -> Unit = {
        if (externalGalleryReviewReturnToCaller) {
            onExternalGalleryReviewBack()
        } else if (warnBeforeCamera) {
            showStackMemoryWarning = true
        } else {
            navController.popBackStack()
        }
    }
    if (showStackMemoryWarning) {
        AlertDialog(
            onDismissRequest = { showStackMemoryWarning = false },
            title = { Text(stringResource(R.string.stack_memory_warning_title)) },
            text = { Text(stringResource(R.string.stack_memory_warning_body)) },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = { showStackMemoryWarning = false }) {
                        Text(stringResource(R.string.stack_memory_warning_stay))
                    }
                    TextButton(onClick = {
                        showStackMemoryWarning = false
                        (context as? Activity)?.moveTaskToBack(true)
                    }) {
                        Text(stringResource(R.string.stack_memory_warning_home))
                    }
                    TextButton(onClick = {
                        showStackMemoryWarning = false
                        // The viewer opened from the grid asks this too, a step further from the camera.
                        if (!navController.popBackStack(Routes.CAMERA, inclusive = false)) navController.popBackStack()
                    }) {
                        Text(
                            stringResource(R.string.stack_memory_warning_camera),
                            color = Color.White.copy(alpha = 0.6f)
                        )
                    }
                }
            },
        )
    }
    val returnToGallery: () -> Unit = {
        if (!navController.popBackStack(Routes.GALLERY, inclusive = false)) {
            navController.navigate(Routes.GALLERY) {
                popUpTo(Routes.CAMERA)
                launchSingleTop = true
            }
        }
    }

    androidx.compose.runtime.LaunchedEffect(pendingRoute) {
        pendingRoute?.let {
            // The grid opens once, above the camera, whichever screen was showing.
            if (it == Routes.GALLERY) returnToGallery() else navController.navigate(it)
            onRouteHandled()
        }
    }
    BackHandler(
        enabled = externalGalleryReviewReturnToCaller &&
            currentRoute == Routes.GALLERY
    ) {
        onExternalGalleryReviewBack()
    }
    // The latest navigation went between the viewer and the editor or the camera: the picture moves from one to the other.
    var photoMorph by remember { mutableStateOf(false) }
    // The camera opens ahead of its screen on the way back from the viewer, but not while stacks still need the
    // memory (the camera may then ask first) nor when the viewer returns to another app.
    val warmUpCamera = { if (backStacksInFlight == 0 && !externalGalleryReviewReturnToCaller) cameraViewModel.warmUpCamera() }
    DisposableEffect(navController) {
        var lastRoute: String? = null
        val listener = NavController.OnDestinationChangedListener { _, destination, _ ->
            BuglyHelper.setUserScene(context, destination.route.hashCode())
            photoMorph = photoMorphs(lastRoute, destination.route)
            // A picture handed to the next screen only serves a move; elsewhere it would just hold memory.
            if (!photoMorph) galleryViewModel.editHandoff = null
            lastRoute = destination.route
            // The gallery and viewer turn with the system rotation (and its lock); every other screen stays portrait.
            val systemRotates = destination.route == Routes.GALLERY || destination.route == Routes.PHOTO_DETAIL
            OrientationObserver.systemRotates = systemRotates
            (context as? Activity)?.requestedOrientation =
                if (systemRotates) ActivityInfo.SCREEN_ORIENTATION_USER else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        navController.addOnDestinationChangedListener(listener)
        onDispose { navController.removeOnDestinationChangedListener(listener) }
    }
    cameraViewModel.cameraScreenShown = currentRoute == null || currentRoute == Routes.CAMERA
    // Started on the gallery (its launcher icon or another app's request): the camera under it stays shut until
    // the user goes back to it, rather than opening for the moment before the grid shows.
    var holdCamera by remember { mutableStateOf(pendingRoute == Routes.GALLERY) }
    var leftCamera by remember { mutableStateOf(false) }
    LaunchedEffect(currentRoute) {
        if (currentRoute != null && currentRoute != Routes.CAMERA) leftCamera = true
        else if (currentRoute == Routes.CAMERA && leftCamera) holdCamera = false
    }
    val containerSize = LocalWindowInfo.current.containerSize
    // Shorter over longer side, so a turned phone window does not count as a wide one.
    cameraViewModel.isExpanded =
        (minOf(containerSize.width, containerSize.height) * 1f / maxOf(containerSize.width, containerSize.height)) >
            AspectRatio.RATIO_4_3.getValue(false)

    // Over the lock screen only the camera is open: any other screen asks for the unlock first, stays
    // covered until it is given, and goes back to the camera if it is not.
    val coveredForLock = LocalPhoneLocked.current && currentRoute != null && currentRoute != Routes.CAMERA
    LaunchedEffect(coveredForLock) {
        if (coveredForLock) unlockPhone { unlocked ->
            if (!unlocked) navController.popBackStack(Routes.CAMERA, inclusive = false)
        }
    }
    // Between the viewer and the editor the screens only fade: the picture moving between them carries the motion.
    val morphFade = tween<Float>(PHOTO_MORPH_MS, easing = PhotoMorphEasing)
    fun AnimatedContentTransitionScope<NavBackStackEntry>.morphs() =
        photoMorphs(initialState.destination.route, targetState.destination.route)
    SharedTransitionLayout(modifier = Modifier.fillMaxSize()) {
        NavHost(
            navController = navController,
            startDestination = Routes.CAMERA,
            enterTransition = {
                if (morphs()) fadeIn(morphFade) else slideInHorizontally(initialOffsetX = { it }) + fadeIn()
            },
            exitTransition = {
                if (morphs()) fadeOut(morphFade) else slideOutHorizontally(targetOffsetX = { -it }) + fadeOut()
            },
            popEnterTransition = {
                if (morphs()) fadeIn(morphFade) else slideInHorizontally(initialOffsetX = { -it }) + fadeIn()
            },
            popExitTransition = {
                if (morphs()) fadeOut(morphFade) else slideOutHorizontally(targetOffsetX = { it }) + fadeOut()
            }
        ) {
            composable(Routes.CAMERA) {
                // Back from a turned gallery the window is still landscape for a moment; the camera waits for portrait
                // rather than opening at the wrong size. Split screen and large screens keep any window shape.
                val configuration = LocalConfiguration.current
                if (holdCamera || configuration.orientation != Configuration.ORIENTATION_PORTRAIT &&
                    (LocalContext.current as? Activity)?.isInMultiWindowMode != true &&
                    configuration.smallestScreenWidthDp < 600
                ) {
                    Box(Modifier.fillMaxSize().background(Color.Black))
                    return@composable
                }
                // The thumbnail opens what it shows: the photo still processing, else the newest item a pending
                // delete has not hidden, and the grid only when there is nothing to show.
                val openThumbnail: () -> Unit = {
                    val openId = cameraViewModel.capturedThumbnail.value
                        ?.takeUnless { it.finalThumbnailLoaded }
                        ?.let { captured ->
                            captured.savedPhotoId ?: captured.photoId.takeIf {
                                it in GalleryManager.processingPhotos.value ||
                                    it in galleryViewModel.processingPhotos.value
                            }
                        }
                        ?: galleryViewModel.photos.value.firstOrNull { it.id !in galleryViewModel.hiddenPhotoIds }?.id
                    if (openId != null) {
                        galleryViewModel.setCurrentPhotoById(openId)
                        // The viewer starts with the thumbnail's picture, so the move has one from its first frame.
                        galleryViewModel.editHandoff = galleryViewModel.cameraThumbnail?.takeIf { it.first == openId }?.second
                        navController.navigate(Routes.photoDetail(photoId = openId))
                    } else {
                        navController.navigate(Routes.GALLERY)
                    }
                }
                if (cameraViewModel.isExpanded) {
                    Row {
                        CameraScreen(
                            viewModel = cameraViewModel,
                            galleryViewModel = galleryViewModel,
                            onGalleryClick = openThumbnail,
                            onSettingsClick = {
                                navController.navigate(Routes.settings())
                            },
                            onOpenSettingsAt = { navController.navigate(Routes.settings(it)) },
                            onFilterManagementClick = { lutId ->
                                navController.navigate(
                                    Routes.filterManagement(
                                        locateLutId = lutId,
                                        videoLut = cameraViewModel.state.value.captureMode ==
                                            CaptureMode.VIDEO &&
                                            cameraViewModel.userPreferences.value.separateVideoLutEnabled
                                    )
                                )
                            },
                            onFrameManagementClick = {
                                navController.navigate(Routes.FRAME_MANAGEMENT)
                            },
                            onToolboxClick = {
                                navController.navigate(Routes.TOOLBOX)
                            },
                            onPresetEditClick = { id ->
                                navController.navigate(Routes.presetEditor(id))
                            },
                            onPresetManagementClick = {
                                navController.navigate(Routes.PRESET_MANAGEMENT)
                            },
                            modifier = Modifier.weight(1f)
                        )
                        GalleryDetailScreen(
                            viewModel = galleryViewModel,
                            isExpanded = true,
                            onEdit = {
                                navController.navigate(Routes.PHOTO_EDIT)
                            },
                            onOpenRenderQueue = {
                                navController.navigate(Routes.RENDER_QUEUE)
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                } else {
                  val cameraScreen = this
                  Box(Modifier.fillMaxSize()) {
                    CameraScreen(
                        viewModel = cameraViewModel,
                        galleryViewModel = galleryViewModel,
                        onGalleryClick = openThumbnail,
                        onSettingsClick = {
                            navController.navigate(Routes.settings())
                        },
                        onOpenSettingsAt = { navController.navigate(Routes.settings(it)) },
                        onFilterManagementClick = { lutId ->
                            navController.navigate(
                                Routes.filterManagement(
                                    locateLutId = lutId,
                                    videoLut = cameraViewModel.state.value.captureMode ==
                                        CaptureMode.VIDEO &&
                                        cameraViewModel.userPreferences.value.separateVideoLutEnabled
                                )
                            )
                        },
                        onFrameManagementClick = {
                            navController.navigate(Routes.FRAME_MANAGEMENT)
                        },
                        onToolboxClick = {
                            navController.navigate(Routes.TOOLBOX)
                        },
                        onPresetEditClick = { id ->
                            navController.navigate(Routes.presetEditor(id))
                        },
                        onPresetManagementClick = {
                            navController.navigate(Routes.PRESET_MANAGEMENT)
                        },
                    )
                    CompositionLocalProvider(
                        LocalPhotoMorph provides PhotoMorph(this@SharedTransitionLayout, cameraScreen, photoMorph)
                    ) {
                        ThumbnailPhotoMorph(cameraViewModel, galleryViewModel)
                    }
                  }
                }
            }

            composable(Routes.GALLERY) {
                BackHandler(enabled = warnBeforeCamera) { showStackMemoryWarning = true }
                GalleryScreen(
                    viewModel = galleryViewModel,
                    onBack = handleGalleryBack,
                    onPhotoClick = { tab, index ->
                        navController.navigate(Routes.photoDetail(tab, index))
                    },
                    onNavigateToEdit = { photoId ->
                        if (photoId != null) {
                            navController.navigate(Routes.photoDetail(galleryViewModel.selectedTab, 0, photoId))
                        }
                        navController.navigate(Routes.PHOTO_EDIT)
                    },
                    onRenderQueueClick = {
                        navController.navigate(Routes.RENDER_QUEUE)
                    }
                )
            }

            composable(Routes.RENDER_QUEUE) {
                RenderQueueScreen(
                    viewModel = galleryViewModel,
                    onBack = {
                        navController.popBackStack()
                    }
                )
            }

            composable(
                route = Routes.PHOTO_DETAIL,
                arguments = listOf(
                    navArgument("tab") { type = NavType.StringType },
                    navArgument("index") { type = NavType.IntType },
                    navArgument("photoId") {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    }
                )
            ) { backStackEntry ->
                val index = backStackEntry.arguments?.getInt("index") ?: 0
                val tab = backStackEntry.arguments?.getString("tab") ?: GalleryTab.PHOTON.name
                val photoId = backStackEntry.arguments?.getString("photoId")
                BackHandler(enabled = warnBeforeCamera) { showStackMemoryWarning = true }
                CompositionLocalProvider(LocalPhotoMorph provides PhotoMorph(this@SharedTransitionLayout, this, photoMorph)) {
                    GalleryDetailScreen(
                        viewModel = galleryViewModel,
                        initialIndex = index,
                        selectedTab = GalleryTab.valueOf(tab),
                        photoId = photoId,
                        onBack = {
                            if (externalGalleryReviewReturnToCaller ||
                                navController.previousBackStackEntry?.destination?.route != Routes.GALLERY
                            ) {
                                galleryViewModel.requestGalleryScrollToPhoto(null)
                            }
                            if (navController.previousBackStackEntry?.destination?.route == Routes.CAMERA) warmUpCamera()
                            handleGalleryBack()
                        },
                        onGoToGallery = returnToGallery,
                        onGoToCamera = {
                            galleryViewModel.requestGalleryScrollToPhoto(null)
                            when {
                                externalGalleryReviewReturnToCaller -> onExternalGalleryReviewBack()
                                backStacksInFlight > 0 -> showStackMemoryWarning = true
                                else -> {
                                    warmUpCamera()
                                    if (!navController.popBackStack(Routes.CAMERA, inclusive = false)) navController.popBackStack()
                                }
                            }
                        },
                        cameraFrame = cameraViewModel.heldPreviewFrame,
                        onCameraWarmUp = { on -> if (!on) cameraViewModel.abandonCameraWarmUp() else warmUpCamera() },
                        onEdit = {
                            navController.navigate(Routes.PHOTO_EDIT)
                        },
                        onOpenRenderQueue = {
                            navController.navigate(Routes.RENDER_QUEUE)
                        }
                    )
                }
            }

            composable(Routes.PHOTO_EDIT) {
                CompositionLocalProvider(LocalPhotoMorph provides PhotoMorph(this@SharedTransitionLayout, this, photoMorph)) {
                    GalleryEditScreen(
                        viewModel = galleryViewModel,
                        cameraViewModel = cameraViewModel,
                        onBack = {
                            navController.popBackStack()
                        },
                        onOpenFrameEditor = { frameId ->
                            navController.navigate(Routes.frameEditor(frameId = frameId))
                        },
                        onFilterManagementClick = { lutId ->
                            navController.navigate(Routes.filterManagement(lutId))
                        },
                        onCreatePresetClick = {
                            navController.navigate(Routes.presetEditor(null))
                        }
                    )
                }
            }

            composable(
                route = Routes.SETTINGS,
                arguments = listOf(
                    navArgument("target") {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    }
                )
            ) { backStackEntry ->
                SettingsScreen(
                    viewModel = cameraViewModel,
                    openedAt = backStackEntry.arguments?.getString("target")
                        ?.let { name -> SettingsTarget.entries.firstOrNull { it.name == name } },
                    onBack = {
                        navController.popBackStack()
                    },
                    onFilterManagementClick = {
                        navController.navigate(Routes.filterManagement())
                    },
                    onVideoFilterManagementClick = {
                        navController.navigate(Routes.filterManagement(videoLut = true))
                    },
                    onFrameManagementClick = {
                        navController.navigate(Routes.FRAME_MANAGEMENT)
                    },
                    onPhantomPipCropClick = {
                        navController.navigate(Routes.PHANTOM_PIP_CROP)
                    },
                    onPresetManagementClick = {
                        navController.navigate(Routes.PRESET_MANAGEMENT)
                    }
                )
            }

            composable(
                route = Routes.PRESET_EDITOR,
                arguments = listOf(
                    navArgument("presetId") {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    }
                )
            ) { backStackEntry ->
                val presetId = backStackEntry.arguments?.getString("presetId")
                PresetEditorScreen(
                    viewModel = cameraViewModel,
                    presetId = presetId,
                    onBack = {
                        navController.popBackStack()
                    }
                )
            }

            composable(Routes.PRESET_MANAGEMENT) {
                PresetManagementScreen(
                    viewModel = cameraViewModel,
                    onBack = {
                        navController.popBackStack()
                    },
                    onPresetEditClick = { id ->
                        navController.navigate(Routes.presetEditor(id))
                    }
                )
            }

            composable(Routes.PHANTOM_PIP_CROP) {
                val crop by preferenceValue { it.phantomPipCrop }
                val preferencesRepository = rememberUserPreferencesRepository()
                PhantomPipCropScreen(
                    initialCrop = crop,
                    onBack = { navController.popBackStack() },
                    onSave = {
                        preferencesRepository.updateAsync { phantomPipCrop = it }
                        navController.popBackStack()
                    }
                )
            }

            composable(
                route = Routes.FILTER_MANAGEMENT,
                arguments = listOf(
                    navArgument("locateLutId") {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                    navArgument("videoLut") {
                        type = NavType.BoolType
                        defaultValue = false
                    }
                )
            ) { backStackEntry ->
                val locateLutId = backStackEntry.arguments?.getString("locateLutId")
                val videoLut = backStackEntry.arguments?.getBoolean("videoLut") ?: false
                FilterManagementScreen(
                    viewModel = cameraViewModel,
                    onBack = {
                        navController.popBackStack()
                    },
                    pendingLutImportUris = pendingLutImportUris,
                    onLutImportHandled = onLutImportHandled,
                    locateLutId = locateLutId,
                    manageVideoLut = videoLut
                )
            }

            composable(Routes.LUT_CREATOR) {
                val lutCreatorViewModel: LutCreatorViewModel = androidx.lifecycle.viewmodel.compose.viewModel()
                LutCreatorScreen(
                    viewModel = lutCreatorViewModel,
                    onNavigateBack = { navController.popBackStack() },
                    onSuccess = { lutId ->
                        cameraViewModel.refreshCustomContent()
                        navController.popBackStack()
                    }
                )
            }

            composable(Routes.LUT_SYNTHESIS) {
                com.hinnka.mycamera.lut.synthesis.LutSynthesisScreen(
                    onNavigateBack = {
                        cameraViewModel.refreshCustomContent()
                        navController.popBackStack()
                    }
                )
            }

            composable(Routes.TOOLBOX) {
                val showLutCreator by preferenceValue { it.showLutCreator }
                ToolboxScreen(
                    onBack = { navController.popBackStack() },
                    onLutCreatorClick = { navController.navigate(Routes.LUT_CREATOR) },
                    onLutSynthesisClick = { navController.navigate(Routes.LUT_SYNTHESIS) },
                    onColorWalkClick = { navController.navigate(Routes.COLOR_WALK) },
                    onFilmLibraryClick = { navController.navigate(Routes.FILM_LIBRARY) },
                    onPuzzleClick = { navController.navigate(Routes.PUZZLE) },
                    showLutCreator = showLutCreator
                )
            }

            composable(Routes.PUZZLE) {
                PuzzleScreen(
                    onBack = { navController.popBackStack() }
                )
            }

            composable(Routes.FILM_LIBRARY) {
                FilmLibraryScreen(
                    onBack = { navController.popBackStack() },
                    onFilmClick = { film ->
                        navController.navigate(Routes.filmDetail(film.id ?: ""))
                    }
                )
            }

            composable(
                route = Routes.FILM_DETAIL,
                arguments = listOf(navArgument("filmId") { type = NavType.StringType })
            ) { backStackEntry ->
                val filmId = backStackEntry.arguments?.getString("filmId") ?: ""
                val film = FilmData.getFilmById(filmId)
                if (film != null) {
                    FilmDetailScreen(
                        film = film,
                        onBack = { navController.popBackStack() }
                    )
                }
            }

            composable(Routes.COLOR_WALK) {
                ColorWalkScreen(
                    viewModel = cameraViewModel,
                    onBack = { navController.popBackStack() }
                )
            }

            composable(Routes.FRAME_MANAGEMENT) {
                FrameManagementScreen(
                    viewModel = cameraViewModel,
                    onBack = {
                        navController.popBackStack()
                    },
                    onCreateFrameClick = {
                        navController.navigate(Routes.frameEditor())
                    },
                    onEditFrameStyle = { frameId ->
                        navController.navigate(Routes.frameEditor(frameId = frameId))
                    }
                )
            }

            composable(
                route = Routes.FRAME_EDITOR,
                arguments = listOf(
                    navArgument("frameId") {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                    navArgument("imageFrame") {
                        type = NavType.BoolType
                        defaultValue = false
                    }
                )
            ) { backStackEntry ->
                FrameEditorScreen(
                    viewModel = cameraViewModel,
                    frameId = backStackEntry.arguments?.getString("frameId"),
                    imageFrame = backStackEntry.arguments?.getBoolean("imageFrame") ?: false,
                    onBack = { navController.popBackStack() },
                    onSaved = { savedId ->
                        // Opened from the photo editor, the saved frame (a copy of a built-in one) is the photo's.
                        if (navController.previousBackStackEntry?.destination?.route == Routes.PHOTO_EDIT) {
                            galleryViewModel.setEditFrame(savedId)
                        } else {
                            cameraViewModel.setFrame(savedId)
                        }
                        navController.popBackStack()
                    }
                )
            }
        }
        if (coveredForLock) Box(Modifier.fillMaxSize().background(Color.Black))
    }
}

@Composable
fun PermissionScreen(
    onRequestPermission: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .navigationBarsPadding(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(24.dp)
        ) {
            Text(
                text = stringResource(R.string.camera_permission_required),
                color = Color.White,
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center
            )

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Text(
                    text = stringResource(R.string.notification_permission_reason),
                    color = Color.White.copy(alpha = 0.7f),
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 32.dp)
                )
            }

            Button(
                onClick = onRequestPermission,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFFFF6B35)
                )
            ) {
                Text(text = stringResource(R.string.grant_permission))
            }
        }
    }
}

/** The routes between which the picture moves rather than the screens sliding. */
private fun photoMorphs(from: String?, to: String?): Boolean = setOf(from, to).let {
    it == setOf(Routes.PHOTO_DETAIL, Routes.PHOTO_EDIT) || it == setOf(Routes.CAMERA, Routes.PHOTO_DETAIL)
}

/**
 * The camera's end of the move to and from the viewer: the picture at the thumbnail's photo. Coming back it is the
 * viewer's picture, handed over as it was left. Not with the controls turned: the thumbnail is turned too, so the
 * screens just fade.
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun BoxScope.ThumbnailPhotoMorph(cameraViewModel: CameraViewModel, galleryViewModel: GalleryViewModel) {
    val morph = LocalPhotoMorph.current ?: return
    val bounds = cameraViewModel.thumbnailBoundsInRoot
    if (!morph.running || bounds == null || OrientationObserver.uiRotationDegrees != 0f) return
    val entering = morph.screen.transition.targetState == EnterExitState.Visible
    val picture = remember {
        (if (entering) galleryViewModel.takeEditHandoff() else null) ?: galleryViewModel.cameraThumbnail?.second
    } ?: return
    PhotoMorphProxy(picture, bounds)
}

/** The optional "Lilac Gallery" launcher icon: an alias of [MainActivity] that opens on the gallery grid. */
object GalleryLauncher {
    // Relative to the manifest's namespace, which is MainActivity's package, not to the (suffixed) application id.
    private val className = MainActivity::class.java.name.substringBeforeLast('.') + ".GalleryLauncher"

    fun launched(intent: Intent?): Boolean = intent?.component?.className == className

    fun isEnabled(context: Context): Boolean =
        context.packageManager.getComponentEnabledSetting(ComponentName(context, className)) ==
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    fun setEnabled(context: Context, enabled: Boolean) {
        context.packageManager.setComponentEnabledSetting(
            ComponentName(context, className),
            if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP,
        )
    }
}
