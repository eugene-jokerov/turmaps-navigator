package com.turmaps.navigator

import org.junit.Assert.assertEquals
import org.junit.Test

class MeasurementProgressTest {

    @Test
    fun roundTrip() {
        val original = MeasurementProgress(
            distance = 1234.5,
            state = TrackPositionTracker.State.RUNNING,
            source = SensorSource.BLE,
            sensorDistance = 1500.0,
        )
        assertEquals(original, MeasurementProgress.fromJson(original.toJson()))
    }

    @Test
    fun oldThreeLineFormatUsesDistanceAsSensorDistance() {
        val p = MeasurementProgress.fromJson("120.0\nPAUSED\nSTEP")
        assertEquals(120.0, p.distance, 1e-9)
        assertEquals(120.0, p.sensorDistance, 1e-9)
    }

    @Test
    fun defaultForEmptyOrBroken() {
        assertEquals(MeasurementProgress(), MeasurementProgress.fromJson(null))
        assertEquals(MeasurementProgress(), MeasurementProgress.fromJson("not json"))
        assertEquals(
            MeasurementProgress(),
            MeasurementProgress.fromJson("0.0\n???\nSTEP"),
        )
        assertEquals(
            MeasurementProgress(),
            MeasurementProgress.fromJson("0.0\nPAUSED\n???"),
        )
    }

    @Test
    fun negativeDistanceClampedToZero() {
        val p = MeasurementProgress.fromJson("-5\nPAUSED\nSTEP")
        assertEquals(MeasurementProgress(), p)
    }
}
