package com.turmaps.navigator

import kotlin.math.sqrt

/**
 * Детектор шагов по данным акселерометра (fallback, когда на устройстве нет
 * аппаратного шагомера TYPE_STEP_COUNTER / TYPE_STEP_DETECTOR).
 *
 * Алгоритм: выделяем из модуля ускорения динамическую составляющую
 * (вычитаем плавно меняющуюся силу тяжести), ищем пики выше порога с
 * гистерезисом и ограничиваем частоту шагов минимальным интервалом.
 *
 * Чистая логика без Android-зависимостей — тестируется на JVM.
 */
class AccelerometerStepDetector(
    /** Порог динамического ускорения (м/с²), выше которого считаем пик шагом. */
    private val peakThreshold: Double = DEFAULT_PEAK_THRESHOLD,
    /** Минимальный интервал между шагами (мс) — защита от дребезга. */
    private val minStepIntervalMs: Long = DEFAULT_MIN_STEP_INTERVAL_MS,
    /** Постоянная времени фильтра силы тяжести (мс). */
    private val gravityTimeConstantMs: Double = DEFAULT_GRAVITY_TIME_CONSTANT_MS,
) {

    private var gravity: Double = 0.0
    private var initialized: Boolean = false
    private var armed: Boolean = true
    private var lastStepTimeMs: Long = Long.MIN_VALUE / 2
    private var lastTimeMs: Long = 0L

    /** Сбрасывает фильтр (вызывать при старте/паузе/возобновлении). */
    fun reset() {
        gravity = 0.0
        initialized = false
        armed = true
        lastStepTimeMs = Long.MIN_VALUE / 2
        lastTimeMs = 0L
    }

    /**
     * Обрабатывает отсчёт акселерометра.
     *
     * @param x,y,z сырые значения акселерометра (м/с²)
     * @param timestampMs время события в миллисекундах (монотонное)
     * @return true, если обнаружен шаг
     */
    fun onSample(x: Float, y: Float, z: Float, timestampMs: Long): Boolean {
        val magnitude = sqrt(
            (x * x + y * y + z * z).toDouble(),
        )
        if (magnitude.isNaN()) return false

        if (!initialized) {
            gravity = magnitude
            initialized = true
            lastTimeMs = timestampMs
            return false
        }

        // Низкочастотный фильтр для оценки силы тяжести (плавно следит за
        // средним ускорением). Коэффициент зависит от dt, ограниченного
        // сверху, чтобы выбросы времени не ломали фильтр.
        val dt = (timestampMs - lastTimeMs).coerceIn(1L, 200L).toDouble()
        val alpha = 1.0 / (1.0 + gravityTimeConstantMs / dt)
        gravity += alpha * (magnitude - gravity)
        lastTimeMs = timestampMs

        val dynamic = magnitude - gravity

        var stepped = false
        if (armed && dynamic > peakThreshold && timestampMs - lastStepTimeMs >= minStepIntervalMs) {
            // Пик выше порога → шаг; взводим повторное срабатывание только
            // после того, как сигнал опустится ниже «нуля» (гистерезис).
            stepped = true
            armed = false
            lastStepTimeMs = timestampMs
        } else if (!armed && dynamic < 0.0) {
            armed = true
        }

        return stepped
    }

    companion object {
        /** Типовой порог (м/с²) для пешего шага при телефоне в кармане/руке. */
        const val DEFAULT_PEAK_THRESHOLD = 1.2
        /** Не чаще ~4 шагов/с. */
        const val DEFAULT_MIN_STEP_INTERVAL_MS = 250L
        const val DEFAULT_GRAVITY_TIME_CONSTANT_MS = 500.0
    }
}
