package com.horizonlock.cam.sensor

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import kotlin.math.atan2

/**
 * Horizon sensor: absolute roll from the rotation vector (or gravity) fused with
 * direct high-rate gyroscope integration in device axes. The lens sign maps the
 * world-up vector to the camera image (back = +1, front unmirrored = -1), so the
 * roll works for both cameras and any sensor orientation.
 */
class HorizonSensor(private val sensorManager: SensorManager) : SensorEventListener {

    private val rotationMatrix = FloatArray(9)
    private val lock = Any()

    private var sensorThread: HandlerThread? = null
    private var gyroRegistered = false
    private var rotRegistered = false
    private var rotSensorType: Int = Sensor.TYPE_GAME_ROTATION_VECTOR

    // Smoothed world-up vector in device coordinates.
    private var upX = 0f
    private var upY = 1f
    private var upZ = 0f
    private var hasOrientation = false

    // Roll state: raw roll before zero calibration, radians.
    private var rollRawRad = 0f
    private var hasRoll = false
    private var zeroOffsetRad = 0f
    private var lensSign = 1f // +1 back camera, -1 front camera (unmirrored)
    private var reinitRoll = true
    private var lastGyroTimeNs = 0L

    private val bufferSize = 512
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
        val gyro = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        val rv = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        val gravity = if (rv == null) sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY) else null
        if (gyro == null && rv == null && gravity == null) return

        val thread = HandlerThread("HorizonSensor").apply { start() }
        sensorThread = thread
        val handler = Handler(thread.looper)

        synchronized(lock) {
            sampleCount = 0
            writeIndex = 0
            hasOrientation = false
            hasRoll = false
            reinitRoll = true
            lastGyroTimeNs = 0L
            rollRawRad = 0f
            for (i in 0 until bufferSize) {
                bufTimeNs[i] = 0L
                bufRollRad[i] = 0f
            }
        }

        gyroRegistered = false
        if (gyro != null) {
            // 0 us = fastest rate. Needs HIGH_SAMPLING_RATE_SENSORS above 200 Hz.
            gyroRegistered = runCatching {
                sensorManager.registerListener(this, gyro, 0, handler)
            }.getOrDefault(false)
            if (!gyroRegistered) {
                gyroRegistered = runCatching {
                    sensorManager.registerListener(this, gyro, SAMPLE_PERIOD_US, handler)
                }.getOrDefault(false)
            }
        }

        rotRegistered = false
        if (rv != null) {
            rotSensorType = rv.type
            rotRegistered = runCatching {
                sensorManager.registerListener(this, rv, SAMPLE_PERIOD_US, handler)
            }.getOrDefault(false)
        } else if (gravity != null) {
            rotSensorType = Sensor.TYPE_GRAVITY
            rotRegistered = runCatching {
                sensorManager.registerListener(this, gravity, SAMPLE_PERIOD_US, handler)
            }.getOrDefault(false)
        }

        isActive = gyroRegistered || rotRegistered
        if (!isActive) {
            thread.quitSafely()
            sensorThread = null
        }
    }

    fun stop() {
        if (!isActive) return
        runCatching { sensorManager.unregisterListener(this) }
        gyroRegistered = false
        rotRegistered = false
        isActive = false
        sensorThread?.quitSafely()
        sensorThread = null
    }

    /** Call after switching lens. Front preview is unmirrored, so its roll is inverted. */
    fun setFrontCamera(front: Boolean) {
        val newSign = if (front) -1f else 1f
        synchronized(lock) {
            if (lensSign != newSign) {
                lensSign = newSign
                reinitRoll = true
            }
        }
    }

    /** Zero the horizon at the current phone attitude. */
    fun calibrateZero() {
        synchronized(lock) {
            zeroOffsetRad = rollRawRad
        }
    }

    fun getZeroOffsetRad(): Float = synchronized(lock) { zeroOffsetRad }

    fun setZeroOffsetRad(rad: Float) {
        synchronized(lock) {
            zeroOffsetRad = rad
            updateLatestLocked()
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        when {
            event.sensor.type == Sensor.TYPE_GYROSCOPE -> handleGyro(event)
            event.sensor.type == Sensor.TYPE_GRAVITY -> handleGravity(event)
            event.values.size >= 3 -> handleRotationVector(event)
        }
    }

    private fun handleGyro(event: SensorEvent) {
        if (event.values.size < 3) return
        val wx = event.values[0]
        val wy = event.values[1]
        val wz = event.values[2]
        val now = event.timestamp
        synchronized(lock) {
            if (hasOrientation && lastGyroTimeNs != 0L) {
                val dt = ((now - lastGyroTimeNs) * 1e-9f).coerceIn(0f, 0.05f)
                if (dt > 0f) {
                    val r2 = upX * upX + upY * upY
                    if (r2 > 0.01f) {
                        val uz = upZ
                        val dRoll = lensSign * (wz - uz * (wy * upY + wx * upX) / r2)
                        rollRawRad = normalize(rollRawRad + dRoll * dt)
                        hasRoll = true
                        if (!reinitRoll) addSampleLocked(now, rollRawRad)
                    }
                }
            }
            lastGyroTimeNs = now
            updateLatestLocked()
        }
    }

    private fun handleRotationVector(event: SensorEvent) {
        if (event.values.size < 3) return
        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
        // World up in device coordinates = third row of the rotation matrix
        // (the matrix maps device -> world, so world up is R^T * (0, 0, 1)).
        val wx = rotationMatrix[6]
        val wy = rotationMatrix[7]
        val wz = rotationMatrix[8]
        handleUpVector(wx, wy, wz, event.timestamp)
    }

    private fun handleGravity(event: SensorEvent) {
        if (event.values.size < 3) return
        // Gravity sensor points up (same sign as the accelerometer at rest).
        handleUpVector(event.values[0], event.values[1], event.values[2], event.timestamp)
    }

    private fun handleUpVector(wx: Float, wy: Float, wz: Float, timestampNs: Long) {
        val a = alpha.coerceIn(0.02f, 1f)
        synchronized(lock) {
            if (!hasOrientation) {
                upX = wx
                upY = wy
                upZ = wz
                hasOrientation = true
            } else {
                val upAlpha = if (gyroRegistered) a.coerceAtMost(0.3f) else a
                upX += upAlpha * (wx - upX)
                upY += upAlpha * (wy - upY)
                upZ += upAlpha * (wz - upZ)
            }

            val rollAbs = atan2(lensSign * upX, upY)
            if (!hasRoll || reinitRoll) {
                rollRawRad = normalize(rollAbs)
                hasRoll = true
                if (reinitRoll) {
                    sampleCount = 0
                    writeIndex = 0
                    lastGyroTimeNs = 0L
                    reinitRoll = false
                }
                addSampleLocked(timestampNs, rollRawRad)
            } else if (gyroRegistered) {
                // Complementary correction of gyro integration toward the absolute roll.
                val err = wrapDelta(rollAbs - rollRawRad)
                val beta = (0.02f + 0.25f * a).coerceIn(0.01f, 0.5f)
                rollRawRad = normalize(rollRawRad + beta * err)
                if (rotSensorType == Sensor.TYPE_GRAVITY) addSampleLocked(timestampNs, rollRawRad)
            } else {
                rollRawRad = normalize(rollAbs)
                addSampleLocked(timestampNs, rollRawRad)
            }
            updateLatestLocked()
        }
    }

    private fun addSampleLocked(timestampNs: Long, rollRad: Float) {
        if (sampleCount > 0) {
            val lastIdx = (writeIndex - 1 + bufferSize) % bufferSize
            if (timestampNs <= bufTimeNs[lastIdx]) {
                if (timestampNs >= bufTimeNs[lastIdx]) bufRollRad[lastIdx] = rollRad
                return
            }
        }
        bufTimeNs[writeIndex] = timestampNs
        bufRollRad[writeIndex] = rollRad
        writeIndex = (writeIndex + 1) % bufferSize
        if (sampleCount < bufferSize) sampleCount++
    }

    private fun updateLatestLocked() {
        latestRollDeg = Math.toDegrees(normalize(rollRawRad - zeroOffsetRad).toDouble()).toFloat()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /**
     * Returns the roll angle (radians, positive = counter-clockwise in the
     * image) for the camera frame captured at [frameTimestampNs].
     */
    fun getRollForTime(frameTimestampNs: Long): Float {
        if (frameTimestampNs <= 0L) {
            return Math.toRadians(latestRollDeg.toDouble()).toFloat()
        }
        val target = frameTimestampNs - latencyOffsetNs
        synchronized(lock) {
            if (sampleCount == 0) return Math.toRadians(latestRollDeg.toDouble()).toFloat()
            var idx = (writeIndex - 1 + bufferSize) % bufferSize
            var newerT = bufTimeNs[idx]
            var newerRoll = bufRollRad[idx]
            if (target >= newerT) {
                return normalize(newerRoll - zeroOffsetRad)
            }
            var oldestRoll = newerRoll
            for (i in 1 until sampleCount) {
                idx = (idx - 1 + bufferSize) % bufferSize
                val t = bufTimeNs[idx]
                val r = bufRollRad[idx]
                if (t <= target) {
                    val span = (newerT - t).toFloat()
                    val f = if (span <= 0f) 1f else (target - t).toFloat() / span
                    val interpolated = r + wrapDelta(newerRoll - r) * f
                    return normalize(interpolated - zeroOffsetRad)
                }
                newerT = t
                newerRoll = r
                oldestRoll = r
            }
            return normalize(oldestRoll - zeroOffsetRad)
        }
    }

    private fun wrapDelta(d: Float): Float {
        val twoPi = (2.0 * Math.PI).toFloat()
        var x = d
        while (x > Math.PI) x -= twoPi
        while (x < -Math.PI) x += twoPi
        return x
    }

    private fun normalize(angle: Float): Float = wrapDelta(angle)

    companion object {
        // 100 Hz sampling (10 ms period).
        private const val SAMPLE_PERIOD_US = 10_000
    }
}
