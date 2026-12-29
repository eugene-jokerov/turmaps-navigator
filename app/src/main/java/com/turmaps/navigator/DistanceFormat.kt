package com.turmaps.navigator

import java.util.Locale

/**
 * Форматирование пройденного расстояния для показа пользователю.
 * Чистая логика, тестируется на JVM.
 */
object DistanceFormat {

    /** До 1000 м — в метрах с точностью до метра, дальше — в километрах. */
    fun format(meters: Double): String {
        val safe = if (meters.isFinite() && meters > 0.0) meters else 0.0
        return if (safe < 1000.0) {
            String.format(Locale.US, "%.0f м", safe)
        } else {
            String.format(Locale.US, "%.2f км", safe / 1000.0)
        }
    }
}
