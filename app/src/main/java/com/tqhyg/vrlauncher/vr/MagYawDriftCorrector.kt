package com.tqhyg.vrlauncher.vr

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.opengl.Matrix
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Magnetometer-assisted slow yaw drift corrector for Google Cardboard 6-DoF IMU tracking.
 *
 * Cardboard's built-in HeadTracker fuses only gyroscope + accelerometer (no magnetometer),
 * which can gradually drift horizontally when gyro bias shifts. This helper reads Android's
 * fused TYPE_ROTATION_VECTOR (gyro + accel + magnetometer) plus raw TYPE_MAGNETIC_FIELD
 * magnitude health checks, and applies a very gentle complementary yaw correction (~max 3.4 deg/s)
 * only when the magnetic field is clean and the user isn't looking near zenith/nadir.
 */
class MagYawDriftCorrector(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val rotVectorSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val magSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)

    private var registered = false

    @Volatile
    private var latestMagYawRad: Float = 0f

    @Volatile
    private var hasMagYaw: Boolean = false

    @Volatile
    private var magFieldHealthy: Boolean = true

    @Volatile
    private var rotAccuracyHealthy: Boolean = true

    @Volatile
    private var pitchSafeForAzimuth: Boolean = true

    @Volatile
    private var resetRequested: Boolean = true

    private var anchorInitialized: Boolean = false
    private var magToCardboardOffsetRad: Float = 0f
    private var yawCorrectionRad: Float = 0f

    private val sensorRotMat = FloatArray(16)

    fun start() {
        if (registered) return
        val sm = sensorManager ?: return
        rotVectorSensor?.let {
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        magSensor?.let {
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
        registered = true
    }

    fun stop() {
        if (!registered) return
        sensorManager?.unregisterListener(this)
        registered = false
    }

    /** Re-anchor magnetometer reference immediately after a user recenter or mode switch. */
    fun reset() {
        resetRequested = true
    }

    /**
     * Updates the slow yaw drift correction using the current Cardboard headViewMat (head-from-world)
     * and applies the horizontal yaw correction in-place to headViewMat.
     */
    fun applyToHeadViewMatrix(headViewMat: FloatArray, dtSec: Float) {
        if (resetRequested) {
            resetRequested = false
            anchorInitialized = false
            yawCorrectionRad = 0f
        }

        if (!hasMagYaw) return

        // Extract camera forward vector in world space from headViewMat (negated 3rd row of column-major matrix)
        val fwdX = -headViewMat[2]
        val fwdZ = -headViewMat[10]
        val horizLen = hypot(fwdX.toDouble(), fwdZ.toDouble()).toFloat()
        if (horizLen < 0.35f) {
            // Looking steeply up/down: keep current correction without updating
            applyYawCorrection(headViewMat, yawCorrectionRad)
            return
        }

        // Right-handed OpenGL yaw (CCW looking down +Y: turning left increases yaw)
        val cardboardYaw = atan2(-fwdX, -fwdZ)
        val magYaw = latestMagYawRad
        val healthy = magFieldHealthy && rotAccuracyHealthy && pitchSafeForAzimuth

        if (!anchorInitialized) {
            if (healthy) {
                magToCardboardOffsetRad = wrapAngleRad(cardboardYaw - magYaw)
                yawCorrectionRad = 0f
                anchorInitialized = true
            }
            return
        }

        if (healthy) {
            val expectedYaw = wrapAngleRad(magYaw + magToCardboardOffsetRad)
            val correctedYaw = wrapAngleRad(cardboardYaw + yawCorrectionRad)
            val yawError = wrapAngleRad(expectedYaw - correctedYaw)

            if (abs(yawError) < MAX_TRUSTED_ERROR_RAD) {
                // Gentle complementary correction: completely cancels slow gyro drift (0.1~1 deg/s)
                // without ever introducing magnetic jitter or visible snapping.
                val rawStep = yawError * (DRIFT_GAIN * dtSec).coerceIn(0f, 0.15f)
                val maxStep = MAX_CORRECTION_RATE_RAD_PER_SEC * dtSec
                val clampedStep = rawStep.coerceIn(-maxStep, maxStep)
                yawCorrectionRad = wrapAngleRad(yawCorrectionRad + clampedStep)
            } else {
                // Large sudden magnetic disturbance (>35 deg): do NOT jump the VR view;
                // gently re-anchor offset so view stays rock-solid.
                val reanchorStep = (-yawError * (0.15f * dtSec).coerceIn(0f, 0.05f))
                magToCardboardOffsetRad = wrapAngleRad(magToCardboardOffsetRad + reanchorStep)
            }
        }

        applyYawCorrection(headViewMat, yawCorrectionRad)
    }

    private fun applyYawCorrection(headViewMat: FloatArray, correctionRad: Float) {
        if (abs(correctionRad) < 1e-5f) return
        val deg = (-correctionRad * (180.0 / PI)).toFloat()
        Matrix.rotateM(headViewMat, 0, deg, 0f, 1f, 0f)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        val ev = event ?: return
        when (ev.sensor.type) {
            Sensor.TYPE_MAGNETIC_FIELD -> {
                val mx = ev.values[0]
                val my = ev.values[1]
                val mz = ev.values[2]
                val magMicroTesla = sqrt(mx * mx + my * my + mz * mz)
                // Normal Earth magnetic field is ~25-65 uT; reject strong local ferromagnetic interference
                magFieldHealthy = magMicroTesla in 18f..80f && ev.accuracy != SensorManager.SENSOR_STATUS_UNRELIABLE
            }
            Sensor.TYPE_ROTATION_VECTOR -> {
                rotAccuracyHealthy = ev.accuracy != SensorManager.SENSOR_STATUS_UNRELIABLE
                SensorManager.getRotationMatrixFromVector(sensorRotMat, ev.values)
                // Viewer forward gaze = device -Z in ENU world frame = (-R[2], -R[6], -R[10])
                val east = -sensorRotMat[2]
                val north = -sensorRotMat[6]
                val horiz = hypot(east.toDouble(), north.toDouble()).toFloat()
                pitchSafeForAzimuth = horiz > 0.35f
                if (pitchSafeForAzimuth) {
                    // CCW from North (turning left increases azimuth, matching OpenGL +Y yaw)
                    latestMagYawRad = atan2(-east, north)
                    hasMagYaw = true
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        if (sensor?.type == Sensor.TYPE_MAGNETIC_FIELD) {
            if (accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE) {
                magFieldHealthy = false
            }
        } else if (sensor?.type == Sensor.TYPE_ROTATION_VECTOR) {
            rotAccuracyHealthy = accuracy != SensorManager.SENSOR_STATUS_UNRELIABLE
        }
    }

    private fun wrapAngleRad(angle: Float): Float {
        var a = angle
        val twoPi = (2.0 * PI).toFloat()
        val pi = PI.toFloat()
        while (a > pi) a -= twoPi
        while (a < -pi) a += twoPi
        return a
    }

    companion object {
        private const val DRIFT_GAIN = 0.28f
        private const val MAX_CORRECTION_RATE_RAD_PER_SEC = 0.06f // ~3.4 deg/s max
        private const val MAX_TRUSTED_ERROR_RAD = 0.61f           // ~35 deg magnetic disturbance guard
    }
}
