package maya.data.location

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import maya.domain.location.CompassSensorProvider
import maya.domain.model.CompassAccuracy
import maya.domain.model.CompassHeading
import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceResult
import maya.domain.model.TelemetryValidators

/**
 * Hardware compass provider backed by Android [SensorManager].
 * Prefers `TYPE_ROTATION_VECTOR`, falls back to `TYPE_ACCELEROMETER` + `TYPE_MAGNETIC_FIELD`,
 * and emits [GuidanceError.SensorUnavailable] cleanly when compass sensors are absent.
 */
class AndroidCompassSensorProvider(
    context: Context
) : CompassSensorProvider {

    private val sensorManager: SensorManager? =
        context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    /**
     * Streams normalized compass headings while collected and unregisters hardware listeners
     * automatically when collection stops.
     *
     * Hardware/UI-verified on Pixel 8 Pro.
     */
    override fun observeHeading(): Flow<GuidanceResult<CompassHeading>> = callbackFlow {
        val manager = sensorManager
        if (manager == null) {
            trySend(GuidanceResult.Failure(GuidanceError.SensorUnavailable("SensorManager")))
            close()
            return@callbackFlow
        }

        val rotationVector = manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        val accelerometer = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val magnetometer = manager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
        val canUseFallback = accelerometer != null && magnetometer != null

        if (rotationVector == null && !canUseFallback) {
            trySend(GuidanceResult.Failure(GuidanceError.SensorUnavailable("Compass")))
            close()
            return@callbackFlow
        }

        val listener = CompassEventListener { heading ->
            trySend(GuidanceResult.Success(heading))
        }

        if (rotationVector != null) {
            manager.registerListener(listener, rotationVector, SensorManager.SENSOR_DELAY_UI)
        } else {
            manager.registerListener(listener, accelerometer, SensorManager.SENSOR_DELAY_UI)
            manager.registerListener(listener, magnetometer, SensorManager.SENSOR_DELAY_UI)
        }

        awaitClose {
            manager.unregisterListener(listener)
        }
    }

    /**
     * Translates rotation-vector or accelerometer+magnetometer events into normalized azimuths.
     *
     * Hardware/UI-verified on Pixel 8 Pro.
     */
    private class CompassEventListener(
        private val onHeading: (CompassHeading) -> Unit
    ) : SensorEventListener {

        private val rotationMatrix = FloatArray(ROTATION_MATRIX_SIZE)
        private val orientationAngles = FloatArray(ORIENTATION_SIZE)
        private var lastAccel: FloatArray? = null
        private var lastMagnet: FloatArray? = null
        private var currentAccuracy: CompassAccuracy = CompassAccuracy.MEDIUM

        override fun onSensorChanged(event: SensorEvent) {
            val azimuthRad = when (event.sensor.type) {
                Sensor.TYPE_ROTATION_VECTOR -> {
                    SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                    SensorManager.getOrientation(rotationMatrix, orientationAngles)
                    orientationAngles[0]
                }
                Sensor.TYPE_ACCELEROMETER -> {
                    lastAccel = event.values.copyOf()
                    computeFallbackAzimuth()
                }
                Sensor.TYPE_MAGNETIC_FIELD -> {
                    lastMagnet = event.values.copyOf()
                    computeFallbackAzimuth()
                }
                else -> null
            } ?: return

            val degrees = Math.toDegrees(azimuthRad.toDouble()).toFloat()
            val normalized = TelemetryValidators.normalizeAzimuth(degrees) ?: return
            val pitchDeg = Math.toDegrees(orientationAngles[1].toDouble()).toFloat()
            val rollDeg = Math.toDegrees(orientationAngles[2].toDouble()).toFloat()
            onHeading(
                CompassHeading(
                    azimuthDegrees = normalized,
                    accuracy = currentAccuracy,
                    pitchDegrees = if (pitchDeg.isFinite()) pitchDeg else 0f,
                    rollDegrees = if (rollDeg.isFinite()) rollDeg else 0f
                )
            )
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
            currentAccuracy = when (accuracy) {
                SensorManager.SENSOR_STATUS_ACCURACY_HIGH -> CompassAccuracy.HIGH
                SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM -> CompassAccuracy.MEDIUM
                SensorManager.SENSOR_STATUS_ACCURACY_LOW -> CompassAccuracy.LOW
                else -> CompassAccuracy.UNRELIABLE
            }
        }

        private fun computeFallbackAzimuth(): Float? {
            val accel = lastAccel
            val magnet = lastMagnet
            return if (
                accel != null &&
                magnet != null &&
                SensorManager.getRotationMatrix(rotationMatrix, null, accel, magnet)
            ) {
                SensorManager.getOrientation(rotationMatrix, orientationAngles)
                orientationAngles[0]
            } else {
                null
            }
        }
    }

    private companion object {
        const val ROTATION_MATRIX_SIZE = 9
        const val ORIENTATION_SIZE = 3
    }
}
