package com.hinnka.mycamera.utils

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import com.hinnka.mycamera.R

/**
 * Shows camera states on the phone's notification LED. A silent notification carries LineageOS's
 * forced-light extras, which set the LED's colour and blink timing and show it even with the screen
 * on; other ROMs ignore the extras. The hardware blinks on its own, so a rhythm costs one post.
 * Brightness comes from the colour: the light HAL scales each channel, so a darker colour is a
 * dimmer LED. One LED serves every notification and the newest light wins. A breathing light is
 * a steady light re-posted at stepped brightness, as the hardware only blinks evenly.
 *
 * Each process keeps its own instance with its own notification [id].
 */
class NotificationLed(context: Context, private val id: Int) {

    /** What the user can turn the light on or off for, in Settings. */
    enum class Feature(val label: Int, val defaultOn: Boolean = true) {
        RECORDING(R.string.notification_led_recording),
        SLOW_MOTION(R.string.notification_led_slow_motion),
        HEAT(R.string.notification_led_heat),
        STORAGE(R.string.notification_led_storage),
        SELF_TIMER(R.string.notification_led_self_timer),
        SMILE(R.string.notification_led_smile),
        HOLD_STILL(R.string.notification_led_hold_still),
        // Named apart from the old default-on PROCESSING, so a saved choice for that reads as unset, not flipped.
        BACKGROUND_PROCESSING(R.string.notification_led_processing, defaultOn = false),
        RENDER_FAILED(R.string.notification_led_render_failed),
        GALLERY_PROCESSING(R.string.notification_led_gallery_processing, defaultOn = false),
    }

    /** In priority order: the first active light is the one shown. */
    enum class Light(val color: Int, val onMs: Int, val offMs: Int, val feature: Feature, val breathes: Boolean = false) {
        OVERHEATING(AMBER, 250, 250, Feature.HEAT),
        STORAGE_LOW(AMBER, 500, 1500, Feature.STORAGE),
        SLOW_MOTION_BURST(MAGENTA, 125, 125, Feature.SLOW_MOTION),
        SLOW_MOTION_ARMED(MAGENTA, 1, 0, Feature.SLOW_MOTION),
        RECORDING(RED, 500, 1500, Feature.RECORDING),
        RECORDING_PAUSED(0xFF300000.toInt(), 1, 0, Feature.RECORDING),
        TIMER(ORANGE, 500, 500, Feature.SELF_TIMER),
        TIMER_LAST_SECONDS(ORANGE, 125, 125, Feature.SELF_TIMER),
        /** One bright flash, then dark: the hardware blink starts with its on phase and the meter is re-posted before the next. */
        SMILE_SHOT(WHITE, 400, 10_000, Feature.SMILE),
        HOLD_STILL(WHITE, 1, 0, Feature.HOLD_STILL),
        /** Its brightness follows the smile meter: the `meter` of [show]. */
        SMILE_METER(GREEN, 1, 0, Feature.SMILE),
        PROCESSING(LILAC, 1, 0, Feature.BACKGROUND_PROCESSING, breathes = true),
        /** The same light while the gallery or a photo is on screen. */
        PROCESSING_IN_GALLERY(LILAC, 1, 0, Feature.GALLERY_PROCESSING, breathes = true),
    }

    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(NotificationManager::class.java)
    private var shown: Pair<Light, Int>? = null
    // Callers and the breath ticks all run on the main thread.
    private val handler = Handler(Looper.getMainLooper())
    private var breathStep = 0
    private val breath = object : Runnable {
        override fun run() {
            val light = shown?.first ?: return
            post(light, dim(light.color, breathLevel(breathStep++)))
            handler.postDelayed(this, BREATH_TICK_MS)
        }
    }

    /**
     * Shows the highest-priority light of [active] the user has not turned off, or turns the LED off.
     * [meter] (0 to 1) sets the smile meter light's brightness.
     */
    fun show(active: Collection<Light>, meter: Float = 1f) {
        val off = disabledFeatures(appContext)
        show(active.filter { it.feature !in off }.minByOrNull { it.ordinal }, meter)
    }

    fun show(light: Light?, meter: Float = 1f) {
        if (light != null && light.feature in disabledFeatures(appContext)) return show(null)
        val color = light?.let { if (it == Light.SMILE_METER) dim(it.color, meter) else it.color }
        val next = light?.let { it to color!! }
        if (next == shown) return
        shown = next
        handler.removeCallbacks(breath)
        if (light == null || color == null) {
            manager.cancel(id)
            return
        }
        if (light.breathes) {
            breathStep = 0
            breath.run()
        } else {
            post(light, color)
        }
    }

    private fun post(light: Light, color: Int) {
        ensureChannel(appContext)
        val builder = Notification.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(appContext.getString(R.string.notification_led_channel))
            .setOngoing(true)
        builder.addExtras(forcedLight(color, light.onMs, light.offMs))
        manager.notify(id, builder.build())
    }

    companion object {
        private const val CHANNEL_ID = "camera_light"
        const val RED = 0xFFFF0000.toInt()
        const val AMBER = 0xFFFF8000.toInt()
        const val ORANGE = 0xFFFF4000.toInt()
        const val MAGENTA = 0xFFFF00FF.toInt()
        const val WHITE = 0xFFFFFFFF.toInt()
        const val BLUE = 0xFF0000FF.toInt()
        const val GREEN = 0xFF00FF00.toInt()
        /** The app's name colour, red and blue only: any green turns the LED whitish. */
        const val LILAC = 0xFF9000FF.toInt()

        /**
         * One breath is [BREATH_STEPS] ticks: 6 s at 4 posts a second. Android drops an app's posts above
         * about 5 a second, including the render queue's progress notice, so smaller steps come from a
         * slower breath rather than faster ticks.
         */
        private const val BREATH_TICK_MS = 250L
        private const val BREATH_STEPS = 24

        /** Dim to full and back; squared, as the eye sees small steps at the dark end. */
        private fun breathLevel(step: Int): Float {
            val wave = (1 - kotlin.math.cos(2 * Math.PI * (step % BREATH_STEPS) / BREATH_STEPS).toFloat()) / 2
            return 0.05f + 0.95f * wave * wave
        }

        /** The light HAL scales each channel linearly, so a darker colour is a dimmer LED. */
        private fun dim(color: Int, brightness: Float): Int {
            val f = brightness.coerceIn(0f, 1f)
            fun ch(shift: Int) = ((color shr shift and 0xFF) * f).toInt() shl shift
            return (0xFF shl 24) or ch(16) or ch(8) or ch(0)
        }

        /** LED notification ids: one per process, so the camera and the render queue never replace each other. */
        const val CAMERA_ID = 12050
        const val QUEUE_ID = 12051

        /** The channel must have lights on, or Android gives its notifications none, forced or not. */
        private fun ensureChannel(context: Context) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, context.getString(R.string.notification_led_channel), NotificationManager.IMPORTANCE_LOW
                ).apply {
                    setSound(null, null)
                    enableVibration(false)
                    enableLights(true)
                    lightColor = RED
                }
            )
        }

        // A file, not the DataStore settings: the render queue's process reads it too.
        private fun disabledFile(context: Context) = java.io.File(context.filesDir, "notification_led_off")

        /** Features whose light is off. The file lists the features set unlike their [Feature.defaultOn]. */
        fun disabledFeatures(context: Context): Set<Feature> {
            val flipped = runCatching { disabledFile(context).readLines() }.getOrDefault(emptyList()).toSet()
            return Feature.entries.filter { (it.name in flipped) == it.defaultOn }.toSet()
        }

        fun setDisabledFeatures(context: Context, off: Set<Feature>) {
            disabledFile(context).writeText(Feature.entries.filter { (it in off) == it.defaultOn }.joinToString("\n") { it.name })
        }

        /** LineageOS's forced light; on 1 ms and off 0 ms is steady. */
        fun forcedLight(color: Int, onMs: Int, offMs: Int) = Bundle().apply {
            putBoolean("lineage.forceShowLights", true)
            putInt("lineage.forceColor", color)
            putInt("lineage.forceLightOnMs", onMs)
            putInt("lineage.forceLightOffMs", offMs)
        }

        /** The app's main process is in front with the screen on: the user can see the app itself. */
        fun appInView(context: Context): Boolean {
            if (!context.getSystemService(PowerManager::class.java).isInteractive) return false
            return context.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty().any {
                it.processName == context.packageName &&
                    it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
            }
        }
    }
}
