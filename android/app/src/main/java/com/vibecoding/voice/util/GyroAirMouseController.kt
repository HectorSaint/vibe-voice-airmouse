package com.vibecoding.voice.util

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs

/**
 * Hardware Gyroscope Air-Mouse controller (100Hz SENSOR_DELAY_GAME) with sub-pixel remainder
 * accumulation and instant start/stop clutch lifecycle (zero idle battery drain).
 */
class GyroAirMouseController(
    context: Context,
    private val onCursorDelta: (dx: Float, dy: Float, normTiltX: Float, normTiltY: Float) -> Unit
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val gyroSensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private var active = false
    private var lastTimestampNs = 0L
    private var remX = 0f
    private var remY = 0f

    val isHardwareAvailable: Boolean get() = gyroSensor != null

    fun setActive(enable: Boolean) {
        if (enable == active) return
        val sm = sensorManager ?: return
        val sensor = gyroSensor ?: return
        if (enable) {
            lastTimestampNs = 0L
            remX = 0f
            remY = 0f
            active = sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        } else {
            active = false
            sm.unregisterListener(this)
            onCursorDelta(0f, 0f, 0f, 0f)
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!active || event == null || event.sensor.type != Sensor.TYPE_GYROSCOPE) return
        val nowNs = event.timestamp
        if (lastTimestampNs == 0L) {
            lastTimestampNs = nowNs
            return
        }
        val dtSec = (nowNs - lastTimestampNs) / 1_000_000_000f
        lastTimestampNs = nowNs

        val omegaX = event.values[0] // pitch
        val omegaZ = event.values[2] // yaw

        val (rawDx, rawDy) = PointerAcceleration.gyroToCursorDelta(omegaX, omegaZ, dtSec)
        remX += rawDx
        remY += rawDy

        val sendX = if (abs(remX) >= 0.45f) remX else 0f
        val sendY = if (abs(remY) >= 0.45f) remY else 0f
        if (sendX != 0f) remX = 0f
        if (sendY != 0f) remY = 0f

        val visualX = (-omegaZ / 2.2f).coerceIn(-1f, 1f)
        val visualY = (-omegaX / 2.2f).coerceIn(-1f, 1f)
        if (sendX != 0f || sendY != 0f || abs(visualX) > 0.02f || abs(visualY) > 0.02f) {
            onCursorDelta(sendX, sendY, visualX, visualY)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
