package com.turmaps.navigator

/**
 * Состояние измерения по треку, сохраняемое между Activity и фоновым
 * [MeasurementService], и между запусками процесса (SharedPreferences).
 *
 * Формат — три строки: расстояние, режим, источник. Чистая логика,
 * тестируется на JVM без Android-зависимостей.
 */
data class MeasurementProgress(
    /** Пройденное расстояние от начала трека (метры). */
    val distance: Double = 0.0,
    /** Режим: IDLE / RUNNING / PAUSED. */
    val state: TrackPositionTracker.State = TrackPositionTracker.State.IDLE,
    /** Тип выбранного источника расстояния. */
    val source: SensorSource = SensorSource.STEP,
) {
    fun toJson(): String = buildString {
        append(distance)
        append('\n')
        append(state.name)
        append('\n')
        append(source.name)
    }

    companion object {
        fun fromJson(raw: String?): MeasurementProgress {
            if (raw.isNullOrBlank()) return MeasurementProgress()
            val parts = raw.split('\n')
            if (parts.size != 3) return MeasurementProgress()
            val distance = parts[0].toDoubleOrNull()
                ?.takeIf { it.isFinite() && it >= 0.0 }
                ?: return MeasurementProgress()
            val state = runCatching { TrackPositionTracker.State.valueOf(parts[1]) }.getOrNull()
                ?: return MeasurementProgress()
            val source = runCatching { SensorSource.valueOf(parts[2]) }.getOrNull()
                ?: return MeasurementProgress()
            return MeasurementProgress(distance = distance, state = state, source = source)
        }
    }
}
