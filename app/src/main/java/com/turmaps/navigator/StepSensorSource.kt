package com.turmaps.navigator

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build

/**
 * Шагомер на сенсорах Android.
 *
 * Использует [Sensor.TYPE_STEP_COUNTER] (суммарные шаги с загрузки; разница
 * между замерами), а если его нет — [Sensor.TYPE_STEP_DETECTOR] (событие на
 * каждый шаг). Каждый шаг = [TrackGeometry.STEP_METERS] метров.
 */
class StepSensorSource(
    context: Context,
    private val stepLengthMeters: Double = TrackGeometry.STEP_METERS,
    private val onDistance: (Double) -> Unit,
) : DistanceSensor {

    private val sensorManager =
        context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    private val stepCounter: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
    private val stepDetector: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)

    /** Наличие хотя бы одного датчика шагов. */
    val available: Boolean
        get() = stepCounter != null || stepDetector != null

    private var started = false
    private var previousCounter: Float? = null

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            when (event.sensor.type) {
                Sensor.TYPE_STEP_COUNTER -> {
                    val total = event.values[0]
                    val previous = previousCounter
                    previousCounter = total
                    // Первое событие задаёт базу. После сброса счётчика (перезагрузка)
                    // уменьшение значения считаем новым базом без учёта разницы.
                    if (previous != null) {
                        val delta = total - previous
                        if (delta > 0f) {
                            onDistance(delta.toDouble() * stepLengthMeters)
                        }
                    }
                }
                Sensor.TYPE_STEP_DETECTOR -> {
                    onDistance(stepLengthMeters)
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    /**
     * Запускает прослушивание сенсора. Для TYPE_STEP_COUNTER первое событие
     * только задаёт базу, поэтому при начале измерения нужно подождать немного.
     */
    override fun start() {
        if (started) return
        val sensor = stepCounter ?: stepDetector ?: return
        started = true
        previousCounter = null
        sensorManager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
    }

    override fun stop() {
        if (!started) return
        started = false
        sensorManager.unregisterListener(listener)
        previousCounter = null
    }

    fun isStarted(): Boolean = started

    companion object {
        /** Требуется ли запрос разрешения ACTIVITY_RECOGNITION (Android 10+, API 29). */
        fun needsPermission(): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
    }
}
