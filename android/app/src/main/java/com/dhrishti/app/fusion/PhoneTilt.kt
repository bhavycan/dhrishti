package com.dhrishti.app.fusion

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import com.dhrishti.app.Log

/**
 * The phone camera's tilt from the phone's own gravity sensor, for the camera-only
 * distance ([GroundDistance]). Independent of the chest unit's MPU6050.
 *
 * Uses the fused gravity sensor if the phone has one, else the accelerometer through a
 * low-pass filter (walking shakes it more). Readings older than [STALE_MS] are unknown.
 */
class PhoneTilt(context: Context) : SensorEventListener {

    private val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager?
    private val gravitySensor = manager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
    private val sensor = gravitySensor ?: manager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val lowPass = gravitySensor == null

    private val g = FloatArray(3)
    private var haveReading = false
    @Volatile private var pitch: Double? = null
    @Volatile private var atMs = 0L

    fun start() {
        val s = sensor ?: run {
            Log.w("Phone tilt: no gravity sensor or accelerometer, no camera-only distance")
            return
        }
        haveReading = false
        pitch = null
        manager?.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
        Log.i("Phone tilt from ${if (lowPass) "accelerometer (low-pass)" else "gravity sensor"}")
    }

    fun stop() {
        manager?.unregisterListener(this)
        pitch = null
    }

    /** Camera tilt below horizontal in degrees; null if unknown, stale or not upright portrait. */
    fun pitchDownDeg(nowMs: Long): Double? = pitch?.takeIf { nowMs - atMs <= STALE_MS }

    override fun onSensorChanged(event: SensorEvent) {
        val v = event.values
        if (lowPass && haveReading) {
            for (i in 0..2) g[i] += LOW_PASS_ALPHA * (v[i] - g[i])
        } else {
            for (i in 0..2) g[i] = v[i]
        }
        haveReading = true
        pitch = PhoneTiltMath.pitchDownDeg(g[0], g[1], g[2])
        atMs = SystemClock.elapsedRealtime()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        const val STALE_MS = 500L
        private const val LOW_PASS_ALPHA = 0.1f
    }
}
