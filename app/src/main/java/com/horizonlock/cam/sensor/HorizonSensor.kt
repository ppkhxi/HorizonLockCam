package com.horizonlock.cam.sensor

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.atan2

/**
 * Reads the gyro-based rotation vector at high rate, smooths the gravity
 * direction on the unit sphere (no 180 degree wrap glitches), and keeps a
 * ring buffer of roll samples so the renderer can ask for the roll angle at
 * the exact timestamp of a camera frame (compensating ISP latency).
 */
class HorizonSensor(private val sensorManager: SensorManager) : SensorEventListener {

    private val rotationMatrix = FloatArray(9)
    private val lock = Any()

    // Smoothed world-up vector expressed in device coordinates.
    private var upX = 0f
    private var upY = 1f
    private var upZ = 0f
    private var hasOrientation = false

    private val bufferSize = 120
    private val bufTimeNs = LongArray(bufferSize)
    private val bufRollRad = FloatArray(bufferSize)
    private var writeIndex = 0
    private var sampleCount = 0

    /** Low-pass factor 0..1. Higher = faster response, less smoothing. */
    @Volatile
    var alpha: Float = 0.25f

    /** Extra delay (ns) subtracted from the frame timestamp to compensate camera latency. */
    @Volatile
    var latencyOffsetNs: Long = 35_000_000L

    /** True = lock to full 360 degrees, false = clamp rotation to +/-45 degrees. */
    @Volatile
    var full360Lock: Boolean = true

    /** Latest smoothed roll in degrees, for the HUD. */
    @Volatile
    var latestRollDeg: Float = 0f
        private set

    @Volatile
    var isActive: Boolean = false
        private set

    fun start() {
        if (isActive) return
        val sensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: return
        synchronized(lock) {
            sampleCount = 0
            writeIndex = 0
            hasOrientation = false
            for (i in 0 until bufferSize) {
                bufTimeNs[i] = 0L
                bufRollRad[i] = 0f
            }
        }
        isActive = sensorManager.registerListener(this, sensor, SAMPLE_PERIOD_US)
    }

    fun stop() {
        if (!isActive) return
        sensorManager.unregisterListener(this)
        isActive = false
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.values.size < 3) return
        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)

        // World up direction in device coordinates = third row of R (device -> world).
        val wx = rotationMatrix[2]
        val wy = rotationMatrix[5]
        val wz = rotationMatrix[8]

        val a = alpha.coerceIn(0.02f, 1f)
        if (!hasOrientation) {
            upX = wx
            upY = wy
            upZ = wz
            hasOrientation = true
        } else {
            upX += a * (wx - upX)
            upY += a * (wy - upY)
            upZ += a * (wz - upZ)
        }

        // Angle of world-up around the camera axis (0 when the phone stands upright).
        val roll = atan2(upX.toDouble(), upY.toDouble()).toFloat()
        latestRollDeg = Math.toDegrees(roll.toDouble()).toFloat()

        synchronized(lock) {
            bufTimeNs[writeIndex] = event.timestamp
            bufRollRad[writeIndex] = roll
            writeIndex = (writeIndex + 1) % bufferSize
            if (sampleCount < bufferSize) sampleCount++
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /**
     * Returns the roll angle (radians, positive = counter-clockwise in the
     * image) for the camera frame captured at [frameTimestampNs].
     */
    fun getRollForTime(frameTimestampNs: Long): Float {
        if (frameTimestampNs <= 0L) return Math.toRadians(latestRollDeg.toDouble()).toFloat()
        val target = frameTimestampNs - latencyOffsetNs
        synchronized(lock) {
            if (sampleCount == 0) return 0f
            var idx = (writeIndex - 1 + bufferSize) % bufferSize
            var newerT = bufTimeNs[idx]
            var newerRoll = bufRollRad[idx]
            if (target >= newerT) return newerRoll

            var oldestRoll = newerRoll
            for (i in 1 until sampleCount) {
                idx = (idx - 1 + bufferSize) % bufferSize
                val t = bufTimeNs[idx]
                val r = bufRollRad[idx]
                if (t <= target) {
                    val span = (newerT - t).toFloat()
                    val f = if (span <= 0f) 1f else (target - t).toFloat() / span
                    return r + wrapDelta(newerRoll - r) * f
                }
                newerT = t
                newerRoll = r
                oldestRoll = r
            }
            return oldestRoll
        }
    }

    private fun wrapDelta(d: Float): Float {
        val twoPi = (2.0 * Math.PI).toFloat()
        var x = d
        while (x > Math.PI) x -= twoPi
        while (x < -Math.PI) x += twoPi
        return x
    }

    companion object {
        // 100 Hz sampling (10 ms period).
        private const val SAMPLE_PERIOD_US = 10_000
    }
}
