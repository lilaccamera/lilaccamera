package com.hinnka.mycamera

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.Intent
import com.hinnka.mycamera.camera.Camera2Controller
import com.hinnka.mycamera.data.ContentRepository
import com.hinnka.mycamera.gallery.GalleryManager
import com.hinnka.mycamera.phantom.PhantomService
import com.hinnka.mycamera.phantom.PhantomShortcutActivity
import com.hinnka.mycamera.raw.RawColorCalibrationPolicy
import com.hinnka.mycamera.raw.RawSceneExposureEstimator
import com.hinnka.mycamera.screencapture.PhantomPipPreviewCoordinator
import com.hinnka.mycamera.update.AppUpdateManager
import com.hinnka.mycamera.utils.BuglyHelper
import com.hinnka.mycamera.utils.DeviceUtil
import com.hinnka.mycamera.utils.PLog
import com.hinnka.mycamera.utils.RenderProcess
import com.hinnka.mycamera.utils.StartupGate
import com.hinnka.mycamera.utils.StartupTrace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MyCameraApplication : Application() {
    private val applicationScope = MainScope()

    override fun onCreate() {
        super.onCreate()
        StartupTrace.mark("Application.onCreate start")
        instance = this
        if (RenderProcess.isQueue) {
            // The queue only reads and writes job files and binds :render; no GPU, settings or gallery here.
            PLog.i(TAG, "Queue process: skipped app startup work")
            return
        }
        if (RenderProcess.isCurrent) {
            // The render needs only the LUT, DCP and noise profile lists. Everything below writes shared
            // state (gallery recovery) or serves the UI. RawColorCalibrationPolicy.mode comes from the
            // render job, set by the render service before it renders.
            ContentRepository.getInstance(this).initialize()
            PLog.i(TAG, "Render process: skipped app startup work")
            return
        }
        applicationScope.launch(Dispatchers.Default) {
            StartupGate.await()
            RawSceneExposureEstimator.warmUp(this@MyCameraApplication)
        }
        StartupTrace.measure("BuglyHelper.init") {
            BuglyHelper.init(this)
        }
        val contentRepository = ContentRepository.getInstance(this)
        StartupTrace.measure("ContentRepository.initialize") {
            contentRepository.initialize()
        }
        phantomService = StartupTrace.measure("PhantomService()") {
            PhantomService(this)
        }
        recoverPrivateGalleryIndex()
//        AppUpdateManager.startSilentUpdate(this)

        val userPreferencesRepository = contentRepository.userPreferencesRepository
        applicationScope.launch {
            // Capture, DNG writing and DNG reading all read the policy's mode directly.
            userPreferencesRepository.userPreferences.map { it.rawColorCalibrationMode }
                .distinctUntilChanged()
                .collect { RawColorCalibrationPolicy.mode = it }
        }
        applicationScope.launch {
            StartupTrace.measure("Application.first userPreferences load") {
                userPreferencesRepository.userPreferences.first()
            }
            userPreferencesRepository.userPreferences.map { it.phantomMode }.distinctUntilChanged()
                .collect { phantomMode ->
                    StartupTrace.mark("Application.phantomMode collected", "phantomMode=$phantomMode")
                    if (phantomMode && DeviceUtil.canShowPhantom) {
                        phantomService.start()
                    } else {
                        PhantomPipPreviewCoordinator.requestStop(this@MyCameraApplication)
                        phantomService.stop()
                    }
                    updateShortcuts(phantomMode)
                    updateWidgets(this@MyCameraApplication)
                }
        }
        StartupTrace.mark("Application.onCreate end")
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        Camera2Controller.onTrimMemory(level)
    }

    private fun recoverPrivateGalleryIndex() {
        applicationScope.launch {
            StartupGate.await()
            try {
                val result = GalleryManager.recoverPrivatePhotoDirectoryToDatabase(this@MyCameraApplication)
                PLog.d(
                    TAG,
                    "Private gallery recovery: scanned=${result.scannedCount}, " +
                        "restored=${result.restoredCount}, existing=${result.skippedExistingCount}, " +
                        "unsupported=${result.skippedUnsupportedCount}, failed=${result.failedCount}"
                )
            } catch (e: Exception) {
                PLog.e(TAG, "Private gallery recovery failed", e)
            }
        }
    }

    private fun updateShortcuts(isActive: Boolean) {
        val shortcutManager = getSystemService(android.content.pm.ShortcutManager::class.java)
        val phantomShortcut = android.content.pm.ShortcutInfo.Builder(this, "phantom_toggle")
            .setShortLabel(getString(if (isActive) R.string.close_ghost_mode else R.string.ghost_mode))
            .setIcon(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_camera))
            .setIntent(Intent(this, PhantomShortcutActivity::class.java).apply {
                action = Intent.ACTION_VIEW
            })
            .build()
        val lutShortcut = android.content.pm.ShortcutInfo.Builder(this, "lut_manage")
            .setShortLabel(getString(R.string.filter_management_title))
            .setIcon(android.graphics.drawable.Icon.createWithResource(this, R.drawable.auto_awesome_color))
            .setIntent(Intent(this, MainActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                putExtra("route", Routes.filterManagement())
            })
            .build()
        // Dynamic shortcuts outlive app updates, so a hidden phantom shortcut must be replaced too.
        shortcutManager.dynamicShortcuts =
            if (DeviceUtil.canShowPhantom) listOf(phantomShortcut, lutShortcut) else listOf(lutShortcut)
    }

    companion object {
        private const val TAG = "MyCameraApplication"

        lateinit var instance: MyCameraApplication

        @SuppressLint("StaticFieldLeak")
        lateinit var phantomService: PhantomService

        fun updateWidgets(context: Context) {
            val appWidgetManager = android.appwidget.AppWidgetManager.getInstance(context)
            val componentName =
                android.content.ComponentName(context, com.hinnka.mycamera.phantom.PhantomWidgetProvider::class.java)
            val appWidgetIds = appWidgetManager.getAppWidgetIds(componentName)
            if (appWidgetIds.isNotEmpty()) {
                val intent = Intent(context, com.hinnka.mycamera.phantom.PhantomWidgetProvider::class.java).apply {
                    action = android.appwidget.AppWidgetManager.ACTION_APPWIDGET_UPDATE
                    putExtra(android.appwidget.AppWidgetManager.EXTRA_APPWIDGET_IDS, appWidgetIds)
                }
                context.sendBroadcast(intent)
            }
        }
    }
}
