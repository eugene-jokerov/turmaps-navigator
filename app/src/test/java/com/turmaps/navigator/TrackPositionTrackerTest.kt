package com.turmaps.navigator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackPositionTrackerTest {

    private val track = listOf(
        GpxPoint(0.0, 0.0),
        GpxPoint(0.0, 0.01),
        GpxPoint(0.0, 0.02),
    )

    private fun segmentLen() = TrackGeometry.haversine(track[0], track[1])

    @Test
    fun startResetsToBeginningAndRuns() {
        val t = TrackPositionTracker(track)
        t.addDistance(10.0) // should be ignored while IDLE
        assertEquals(0.0, t.distance, 1e-9)
        t.start()
        assertEquals(TrackPositionTracker.State.RUNNING, t.state)
        assertEquals(0.0, t.distance, 1e-9)
    }

    @Test
    fun addDistanceOnlyWhileRunning() {
        val t = TrackPositionTracker(track)
        t.start()
        t.addDistance(TrackGeometry.STEP_METERS)
        assertEquals(TrackGeometry.STEP_METERS, t.distance, 1e-9)
        t.pause()
        t.addDistance(TrackGeometry.STEP_METERS)
        assertEquals(TrackGeometry.STEP_METERS, t.distance, 1e-9)
        t.resume()
        t.addDistance(TrackGeometry.STEP_METERS)
        assertEquals(2 * TrackGeometry.STEP_METERS, t.distance, 1e-9)
    }

    @Test
    fun distanceClampsToTrackLength() {
        val t = TrackPositionTracker(track)
        t.start()
        t.addDistance(t.geometry.totalLength * 2)
        assertEquals(t.geometry.totalLength, t.distance, 1e-6)
        val pos = t.currentPosition
        assertEquals(0.02, pos.lon, 1e-6)
    }

    @Test
    fun moveToProjectsOntoTrack() {
        val t = TrackPositionTracker(track)
        t.start()
        t.moveTo(GpxPoint(0.0001, 0.005))
        assertEquals(segmentLen() / 2, t.distance, 1.0)
    }

    @Test
    fun moveToDoesNotChangeState() {
        val t = TrackPositionTracker(track)
        t.start()
        t.pause()
        t.moveTo(GpxPoint(0.0, 0.01))
        assertEquals(TrackPositionTracker.State.PAUSED, t.state)
        t.resume()
        t.addDistance(TrackGeometry.STEP_METERS)
        assertTrue(t.distance > segmentLen())
    }

    @Test
    fun stopResetsToBeginningAndIdle() {
        val t = TrackPositionTracker(track)
        t.start()
        t.addDistance(100.0)
        t.stop()
        assertEquals(0.0, t.distance, 1e-9)
        assertEquals(TrackPositionTracker.State.IDLE, t.state)
    }

    @Test
    fun restorePreservesDistanceAndState() {
        val t = TrackPositionTracker(track)
        t.restore(50.0, TrackPositionTracker.State.PAUSED)
        assertEquals(50.0, t.distance, 1e-9)
        assertEquals(TrackPositionTracker.State.PAUSED, t.state)
    }

    @Test
    fun restoreClampsOutOfRange() {
        val t = TrackPositionTracker(track)
        t.restore(t.geometry.totalLength + 500.0, TrackPositionTracker.State.RUNNING)
        assertEquals(t.geometry.totalLength, t.distance, 1e-6)
    }

    @Test
    fun sensorDistanceNotClampedByTrackLength() {
        val t = TrackPositionTracker(track)
        t.start()
        val total = t.geometry.totalLength
        t.addDistance(total * 2)
        assertEquals(total, t.distance, 1e-6)
        assertEquals(total * 2, t.sensorDistance, 1e-6)
    }

    @Test
    fun moveToDoesNotChangeSensorDistance() {
        val t = TrackPositionTracker(track)
        t.start()
        t.addDistance(20.0)
        t.moveTo(GpxPoint(0.0, 0.01))
        assertEquals(20.0, t.sensorDistance, 1e-9)
    }

    @Test
    fun moveToWhileRunningContinuesFromNewPoint() {
        val t = TrackPositionTracker(track)
        t.start()
        t.addDistance(10.0)
        val target = segmentLen() + 5.0
        t.moveToDistance(target, t.sensorDistance)
        assertEquals(target, t.distance, 1e-6)
        assertEquals(10.0, t.sensorDistance, 1e-9)
        // Движение продолжается из новой точки.
        t.addDistance(7.0)
        assertEquals(target + 7.0, t.distance, 1e-6)
        assertEquals(17.0, t.sensorDistance, 1e-9)
        assertEquals(TrackPositionTracker.State.RUNNING, t.state)
    }

    @Test
    fun moveToDistanceClampsAndIgnoresInvalid() {
        val t = TrackPositionTracker(track)
        t.start()
        t.moveToDistance(1e9, 0.0)
        assertEquals(t.geometry.totalLength, t.distance, 1e-6)
        val before = t.distance
        t.moveToDistance(Double.NaN, Double.NaN)
        assertEquals(before, t.distance, 1e-9)
        t.moveToDistance(-5.0, 0.0)
        assertEquals(before, t.distance, 1e-9)
    }

    @Test
    fun restoreSensorDistanceAndResetOnStop() {
        val t = TrackPositionTracker(track)
        t.restore(50.0, TrackPositionTracker.State.PAUSED, 70.0)
        assertEquals(50.0, t.distance, 1e-9)
        assertEquals(70.0, t.sensorDistance, 1e-9)
        t.stop()
        assertEquals(0.0, t.sensorDistance, 1e-9)
        t.restore(50.0, TrackPositionTracker.State.PAUSED)
        assertEquals(50.0, t.sensorDistance, 1e-9)
    }
}
