package com.hinnka.mycamera.utils

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Bundle
import android.os.PowerManager
import com.hinnka.mycamera.R

/**
 * Shows camera states on the phone's notification LED. A silent notification carries LineageOS's
 * forced-light extras, which set the LED's colour and blink timing and show it even with the screen
 * on; other ROMs ignore the extras. The hardware blinks on its own, so a rhythm costs one post.
 * Brightness comes from the colour: the light HAL scales each channel, so a darker colour is a
 * dimmer LED. One LED serves every notification and the newest light wins.
 *
 * Each process keeps its own instance with its own notification [id].
 */
class NotificationLed(context: Context, private val id: Int) {

    /** In priority order: the first active light is the one shown. */
    enum class Light(val color: Int, val onMs: Int, val offMs: Int) {
        OVERHEATING(AMBER, 250, 250),
        STORAGE_LOW(AMBER, 500, 1500),
        SLOW_MOTION_BURST(MAGENTA, 125, 125),
        SLOW_MOTION_ARMED(MAGENTA, 1, 0),
        RECORDING(RED, 500, 1500),
        RECORDING_PAUSED(0xFF300000.toInt(), 1, 0),
        TIMER(ORANGE, 500, 500),
        TIMER_LAST_SECONDS(ORANGE, 125, 125),
        HOLD_STILL(WHITE, 1, 0),
        PROCESSING(BLUE, 200, 2800),
    }

    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(NotificationManager::class.java)
    private var shown: Light? = null

    /** Shows the highest-priority light of [active], or turns the LED off when none is. */
    fun show(active: Collection<Light>) = show(active.minByOrNull { it.ordinal })

    fun show(light: Light?) {
        if (light == shown) return
        shown = light
        if (light == null) {
            manager.cancel(id)
            return
        }
        ensureChannel(appContext)
        val builder = Notification.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(appContext.getString(R.string.notification_led_channel))
            .setOngoing(true)
        builder.addExtras(forcedLight(light.color, light.onMs, light.offMs))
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
