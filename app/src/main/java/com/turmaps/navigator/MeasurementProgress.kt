package com.turmaps.navigator

/**
 * Состояние измерения по треку, сохраняемое между Activity и фоновым
 * [MeasurementService], и между запусками процесса (SharedPreferences).
 *
 * Формат — четыре строки: позиция на треке, расстояние по датчикам,
 * режим, источник. Строка с расстоянием по датчикам необязательна для
 * совместимости со старыми сохранениями. Чистая логика, тестируется на JVM.
 */
data class MeasurementProgress(
    /** Позиция на треке (метры от начала, ограничена длиной трека). */
    val distance: Double = 0.0,
    /** Режим: IDLE / RUNNING / PAUSED. */
    val state: TrackPositionTracker.State = TrackPositionTracker.State.IDLE,
    /** Тип выбранного источника расстояния. */
    val source: SensorSource = SensorSource.STEP,
    /** Пройденное по датчикам расстояние (метры, без ограничения треком). */
    val sensorDistance: Double = 0.0,
) {
    fun toJson(): String = buildString {
        append(distance)
        append('\n')
        append(state.name)
        append('\n')
        append(source.name)
        append('\n')
        append(sensorDistance)
    }

    companion object {
        fun fromJson(raw: String?): MeasurementProgress {
            if (raw.isNullOrBlank()) return MeasurementProgress()
            val parts = raw.split('\n')
            if (parts.size != 3 && parts.size != 4) return MeasurementProgress()
            val distance = parts[0].toDoubleOrNull()
                ?.takeIf { it.isFinite() && it >= 0.0 }
                ?: return MeasurementProgress()
            val state = runCatching { TrackPositionTracker.State.valueOf(parts[1]) }.getOrNull()
                ?: return MeasurementProgress()
            val source = runCatching { SensorSource.valueOf(parts[2]) }.getOrNull()
                ?: return MeasurementProgress()
            val sensorDistance = if (parts.size == 4) {
                parts[3].toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: distance
            } else {
                distance
            }
            return MeasurementProgress(
                distance = distance,
                state = state,
                source = source,
                sensorDistance = sensorDistance,
            )
        }
    }
}
