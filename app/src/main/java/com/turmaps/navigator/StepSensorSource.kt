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
 * каждый шаг). Если аппаратного шагомера на устройстве нет вообще —
 * считает шаги по акселерометру ([AccelerometerStepDetector], менее точно).
 * Каждый шаг = [stepLengthMeters] метров.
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
    private val accelerometer: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    /** Есть ли источник шагов: аппаратный счётчик/детектор или акселерометр. */
    val available: Boolean
        get() = stepCounter != null || stepDetector != null || accelerometer != null

    /** Fallback-детектор шагов по акселерометру (используется, если нет аппаратного). */
    private val accelerometerDetector = AccelerometerStepDetector()

    /** Активный сценарий этого запуска: аппаратный шагомер или акселерометр. */
    private var usingAccelerometer: Boolean = false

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
                Sensor.TYPE_ACCELEROMETER -> {
                    val v = event.values
                    if (v == null || v.size < 3) return
                    // timestamp события сенсора — монотонное время (нс);
                    // переводим в мс, чтобы перевод часов не ломал детектор.
                    val stepped = accelerometerDetector.onSample(
                        x = v[0],
                        y = v[1],
                        z = v[2],
                        timestampMs = event.timestamp / 1_000_000L,
                    )
                    if (stepped) onDistance(stepLengthMeters)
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
        val sensor = stepCounter ?: stepDetector ?: accelerometer ?: return
        usingAccelerometer = (stepCounter == null && stepDetector == null)
        started = true
        previousCounter = null
        if (usingAccelerometer) accelerometerDetector.reset()
        val rate = if (usingAccelerometer) {
            // Для выделения шагов нужна частота повыше.
            SensorManager.SENSOR_DELAY_GAME
        } else {
            SensorManager.SENSOR_DELAY_NORMAL
        }
        sensorManager.registerListener(listener, sensor, rate)
    }

    override fun stop() {
        if (!started) return
        started = false
        sensorManager.unregisterListener(listener)
        previousCounter = null
        if (usingAccelerometer) accelerometerDetector.reset()
    }

    fun isStarted(): Boolean = started

    /** true, если сейчас используется расчёт по акселерометру (нет аппаратного шагомера). */
    fun isUsingAccelerometer(): Boolean = usingAccelerometer

    companion object {
        /** Требуется ли запрос разрешения ACTIVITY_RECOGNITION (Android 10+, API 29). */
        fun needsPermission(): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

        /**
         * Есть ли на устройстве аппаратный шагомер (счётчик или детектор).
         * Разрешение ACTIVITY_RECOGNITION нужно только для него; для fallback
         * по акселерометру разрешение не требуется.
         */
        fun hasHardwareStepSensor(context: Context): Boolean {
            val sm = context.applicationContext
                .getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return false
            return sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) != null ||
                sm.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) != null
        }
    }
}
