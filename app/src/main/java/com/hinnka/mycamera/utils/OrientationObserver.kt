package com.hinnka.mycamera.utils

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.OrientationEventListener
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.abs

object OrientationObserver {
    private const val TAG = "OrientationObserver"
    // About 30° from flat: tilted further, the angle is reliable. (7.5 ignored turns of a phone held up to 40° from flat.)
    private const val FLAT_AXIS_THRESHOLD = 8.5f

    private var sensorManager: SensorManager? = null
    private var orientationListener: OrientationEventListener? = null
    private var gravityListener: SensorEventListener? = null
    private var isNearFlat by mutableStateOf(false)
    // The listener reports only when the angle changes, so an angle that arrived while flat is applied on leaving flat.
    private var lastOrientation = OrientationEventListener.ORIENTATION_UNKNOWN

    // 存储是否为横屏模式
    var isLandscape by mutableStateOf(false)
        private set

    // 存储旋转角度，用于UI旋转
    var rotationDegrees by mutableStateOf(0f)
        private set

    // 是否启用 App 内界面元素的自适应旋转（Modifier.autoRotate），由用户设置控制
    var uiAutoRotateEnabled by mutableStateOf(true)
        private set

    // Set on screens whose window turns with the system rotation; their content must not also be spun by hand.
    var systemRotates by mutableStateOf(false)

    // 界面元素自适应旋转使用的角度；关闭自动旋转时固定为竖屏
    val uiRotationDegrees: Float
        get() = if (uiAutoRotateEnabled && !systemRotates) rotationDegrees else 0f

    // 界面元素自适应旋转使用的横屏状态；关闭自动旋转时固定为竖屏
    val isUiLandscape: Boolean
        get() = uiAutoRotateEnabled && !systemRotates && isLandscape

    // 未经过平放阈值过滤的连续设备姿态传感器角，用于 PhysicalButton 材质高光。
    // 消费方负责将传感器的顺时针角度转换到自己的屏幕坐标系。
    var continuousOrientationDegrees by mutableFloatStateOf(0f)
        private set

    // 存储拍摄方向，包含反向竖屏，用于照片保存/处理和录像方向元数据
    var captureRotationDegrees by mutableStateOf(0f)
        private set

    fun updateUiAutoRotateEnabled(enabled: Boolean) {
        if (uiAutoRotateEnabled != enabled) {
            uiAutoRotateEnabled = enabled
            PLog.d(TAG, "UI auto rotate enabled=$enabled")
        }
    }

    // 更新方向，只在横竖屏切换时才更新状态
    fun updateOrientation(orientation: Int) {
        if (orientation == OrientationEventListener.ORIENTATION_UNKNOWN) {
            return
        }

        lastOrientation = orientation
        continuousOrientationDegrees = orientation.toFloat()

        if (isNearFlat) {
            return
        }

        // Each orientation is taken only within 30° of it; in the gaps between, the current one stays, so the UI turns
        // only at a clearly upright or sideways hold and does not flip back and forth near 45°.
        // 右侧朝上（手机顺时针旋转90°）
        when (orientation) {
            in 60..120 -> {
                captureRotationDegrees = 90f
                if (!isLandscape || rotationDegrees != 90f) {
                    isLandscape = true
                    rotationDegrees = 90f
                    PLog.d(TAG, "Orientation locked to landscape-right, orientation=$orientation")
                }
            }
            // 左侧朝上（手机逆时针旋转90°）
            in 240..300 -> {
                captureRotationDegrees = 270f
                if (!isLandscape || rotationDegrees != 270f) {
                    isLandscape = true
                    rotationDegrees = 270f
                    PLog.d(TAG, "Orientation locked to landscape-left, orientation=$orientation")
                }
            }
            // 反向竖屏
            in 150..210 -> {
                captureRotationDegrees = 180f
                if (isLandscape || rotationDegrees != 0f) {
                    isLandscape = false
                    rotationDegrees = 0f
                    PLog.d(TAG, "Orientation locked to reverse-portrait, orientation=$orientation")
                }
            }
            // 竖屏
            in 0..30, in 330..359 -> {
                captureRotationDegrees = 0f
                if (isLandscape || rotationDegrees != 0f) {
                    isLandscape = false
                    rotationDegrees = 0f
                    PLog.d(TAG, "Orientation locked to portrait, orientation=$orientation")
                }
            }
        }
    }

    fun observe(context: Context) {
        if (orientationListener != null) {
            return
        }

        sensorManager = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager

        gravityListener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent?) {
                val values = event?.values ?: return
                val nearFlat = abs(values[2]) > FLAT_AXIS_THRESHOLD
                if (nearFlat != isNearFlat) {
                    isNearFlat = nearFlat
                    if (!nearFlat) updateOrientation(lastOrientation)
//                    PLog.d(
//                        TAG,
//                        "Flat state changed: isNearFlat=$isNearFlat, x=${values[0]}, y=${values[1]}, z=${values[2]}"
//                    )
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }

        sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)?.let { gravitySensor ->
            sensorManager?.registerListener(
                gravityListener,
                gravitySensor,
                SensorManager.SENSOR_DELAY_UI
            )
        }

        // The default rate samples every 200 ms, which the turn waits on before its animation even starts.
        orientationListener = object : OrientationEventListener(context.applicationContext, SensorManager.SENSOR_DELAY_UI) {
            override fun onOrientationChanged(orientation: Int) {
                updateOrientation(orientation)
            }
        }
        orientationListener?.enable()
    }
}
