package com.turmaps.navigator

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.PI

/**
 * Геометрия линии трека: длина сегментов, поиск точки на заданном расстоянии
 * вдоль трека (для движения указателя) и ближайшей точки трека (для
 * перетаскивания указателя).
 *
 * Чистая логика без Android-зависимостей, чтобы тестироваться на JVM.
 */
class TrackGeometry(points: List<GpxPoint>) {

    private val points: List<GpxPoint> = points
    /** Накопленная длина от начала трека до i-й точки: cumulative[0] == 0. */
    private val cumulative: DoubleArray
    val totalLength: Double

    init {
        val n = this.points.size
        cumulative = DoubleArray(n)
        var acc = 0.0
        for (i in 1 until n) {
            acc += haversine(this.points[i - 1], this.points[i])
            cumulative[i] = acc
        }
        totalLength = acc
    }

    /**
     * Точка на треке на расстоянии [distance] от начала.
     * Расстояние ограничивается диапазоном [0, totalLength].
     */
    fun pointAt(distance: Double): GeoPos {
        if (points.isEmpty()) return GeoPos(0.0, 0.0)
        if (points.size == 1 || totalLength <= 0.0) {
            return points[0].let { GeoPos(it.lat, it.lon) }
        }
        val d = distance.coerceIn(0.0, totalLength)
        // Бинарный поиск сегмента, содержащего d.
        var lo = 0
        var hi = cumulative.size - 1
        while (lo < hi - 1) {
            val mid = (lo + hi) ushr 1
            if (cumulative[mid] <= d) lo = mid else hi = mid
        }
        val segStart = cumulative[lo]
        val segLen = cumulative[lo + 1] - segStart
        val t = if (segLen <= 0.0) 0.0 else (d - segStart) / segLen
        val a = points[lo]
        val b = points[lo + 1]
        return GeoPos(
            lat = a.lat + (b.lat - a.lat) * t,
            lon = a.lon + (b.lon - a.lon) * t,
        )
    }

    /**
     * Ближайшая точка на треке к [point]. Возвращает проекцию на ближайший
     * сегмент и расстояние вдоль трека до этой проекции.
     */
    fun nearestOnTrack(point: GpxPoint): NearestResult {
        if (points.isEmpty()) return NearestResult(GeoPos(point.lat, point.lon), 0.0)
        if (points.size == 1) {
            return NearestResult(GeoPos(points[0].lat, points[0].lon), 0.0)
        }

        // Локальная равнопрямоугольная проекция относительно точки,
        // чтобы корректно проецировать на сегменты в метрах.
        var bestDist = Double.MAX_VALUE
        var bestPos = GeoPos(point.lat, point.lon)
        var bestAlong = 0.0

        for (i in 0 until points.size - 1) {
            val a = points[i]
            val b = points[i + 1]
            val ax = 0.0
            val ay = 0.0
            val bx = (b.lon - a.lon) * cos(Math.toRadians(point.lat)) * METERS_PER_DEGREE_LAT
            val by = (b.lat - a.lat) * METERS_PER_DEGREE_LAT
            val px = (point.lon - a.lon) * cos(Math.toRadians(point.lat)) * METERS_PER_DEGREE_LAT
            val py = (point.lat - a.lat) * METERS_PER_DEGREE_LAT

            val dx = bx - ax
            val dy = by - ay
            val len2 = dx * dx + dy * dy
            val t = if (len2 <= 0.0) 0.0 else ((px - ax) * dx + (py - ay) * dy) / len2
            val tc = t.coerceIn(0.0, 1.0)
            val projX = ax + dx * tc
            val projY = ay + dy * tc
            val ex = projX - px
            val ey = projY - py
            val dist = sqrt(ex * ex + ey * ey)
            if (dist < bestDist) {
                bestDist = dist
                val segLen = cumulative[i + 1] - cumulative[i]
                bestAlong = cumulative[i] + segLen * tc
                bestPos = GeoPos(
                    lat = a.lat + (b.lat - a.lat) * tc,
                    lon = a.lon + (b.lon - a.lon) * tc,
                )
            }
        }
        return NearestResult(bestPos, bestAlong)
    }

    /** Проекция точки на трек: позиция и расстояние вдоль трека. */
    data class NearestResult(val pos: GeoPos, val distanceAlong: Double)

    companion object {
        private const val METERS_PER_DEGREE_LAT = 111_320.0
        private const val EARTH_RADIUS_METERS = 6_371_000.0

        /** Длина шага для сенсора шагомера (м). */
        const val STEP_METERS = 0.70

        /** Длина окружности колеса 29 дюймов: π × 0.7366 м ≈ 2.31 м. */
        const val WHEEL_CIRCUMFERENCE_METERS = 2.31

        /** Длина дуги большого круга между двумя точками (метры, haversine). */
        fun haversine(a: GpxPoint, b: GpxPoint): Double {
            val lat1 = Math.toRadians(a.lat)
            val lat2 = Math.toRadians(b.lat)
            val dLat = Math.toRadians(b.lat - a.lat)
            val dLon = Math.toRadians(b.lon - a.lon)
            val sinLat = kotlin.math.sin(dLat / 2)
            val sinLon = kotlin.math.sin(dLon / 2)
            val h = sinLat * sinLat + kotlin.math.cos(lat1) * kotlin.math.cos(lat2) * sinLon * sinLon
            return 2 * EARTH_RADIUS_METERS * asin(min(1.0, sqrt(h)))
        }
    }
}

/** Позиция на карте (широта, долгота). Отдельный тип, не завязанный на OSMDroid. */
data class GeoPos(val lat: Double, val lon: Double)
