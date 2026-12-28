package com.turmaps.navigator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

class TrackGeometryTest {

    // Простой трек: три точки на одной широте, длинные сегменты ~1113 м на 0.01°.
    private val track = listOf(
        GpxPoint(0.0, 0.0),
        GpxPoint(0.0, 0.01),
        GpxPoint(0.0, 0.02),
    )

    @Test
    fun totalLengthMatchesSumOfSegments() {
        val geo = TrackGeometry(track)
        val seg = TrackGeometry.haversine(track[0], track[1])
        assertEquals(seg * 2, geo.totalLength, 1.0)
    }

    @Test
    fun pointAtStartAndEnd() {
        val geo = TrackGeometry(track)
        val start = geo.pointAt(0.0)
        assertEquals(0.0, start.lat, 1e-9)
        assertEquals(0.0, start.lon, 1e-9)

        val end = geo.pointAt(geo.totalLength)
        assertEquals(0.0, end.lat, 1e-9)
        assertEquals(0.02, end.lon, 1e-9)
    }

    @Test
    fun pointAtMidpointOfFirstSegment() {
        val geo = TrackGeometry(track)
        val seg = TrackGeometry.haversine(track[0], track[1])
        val mid = geo.pointAt(seg / 2)
        assertEquals(0.0, mid.lat, 1e-9)
        assertEquals(0.005, mid.lon, 1e-5)
    }

    @Test
    fun pointAtClampsOutOfRange() {
        val geo = TrackGeometry(track)
        assertEquals(0.0, geo.pointAt(-100.0).lon, 1e-9)
        assertEquals(0.02, geo.pointAt(geo.totalLength + 100.0).lon, 1e-9)
    }

    @Test
    fun pointAtSinglePointTrack() {
        val geo = TrackGeometry(listOf(GpxPoint(45.0, 35.0)))
        assertEquals(0.0, geo.totalLength, 1e-9)
        val p = geo.pointAt(50.0)
        assertEquals(45.0, p.lat, 1e-9)
        assertEquals(35.0, p.lon, 1e-9)
    }

    @Test
    fun nearestOnTrackProjectsToSegment() {
        val geo = TrackGeometry(track)
        // Точка прямо над серединой первого сегмента.
        val result = geo.nearestOnTrack(GpxPoint(0.0001, 0.005))
        assertEquals(0.0, result.pos.lat, 1e-5)
        assertEquals(0.005, result.pos.lon, 1e-5)
        val seg = TrackGeometry.haversine(track[0], track[1])
        assertEquals(seg / 2, result.distanceAlong, 1.0)
    }

    @Test
    fun nearestOnTrackAtVertex() {
        val geo = TrackGeometry(track)
        val result = geo.nearestOnTrack(GpxPoint(0.0, 0.01))
        assertEquals(0.01, result.pos.lon, 1e-6)
        val seg = TrackGeometry.haversine(track[0], track[1])
        assertEquals(seg, result.distanceAlong, 1.0)
    }

    @Test
    fun nearestOnTrackEmptyTrackReturnsInput() {
        val geo = TrackGeometry(emptyList())
        val result = geo.nearestOnTrack(GpxPoint(1.0, 2.0))
        assertEquals(1.0, result.pos.lat, 1e-9)
        assertEquals(2.0, result.pos.lon, 1e-9)
    }

    @Test
    fun constants() {
        assertEquals(0.70, TrackGeometry.STEP_METERS, 1e-9)
        // 29" колесо: π × 0.7366 ≈ 2.314 -> используем 2.31
        val expected = PI * 0.7366
        assertEquals(expected, TrackGeometry.WHEEL_CIRCUMFERENCE_METERS, 0.01)
    }

    @Test
    fun haversineIsSymmetric() {
        val a = GpxPoint(44.95, 34.10)
        val b = GpxPoint(44.96, 34.11)
        assertEquals(TrackGeometry.haversine(a, b), TrackGeometry.haversine(b, a), 1e-6)
        assertTrue(TrackGeometry.haversine(a, b) > 0.0)
    }
}
