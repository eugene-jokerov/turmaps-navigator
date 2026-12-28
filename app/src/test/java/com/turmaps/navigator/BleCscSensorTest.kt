package com.turmaps.navigator

import org.junit.Assert.assertEquals
import org.junit.Test

class BleCscSensorTest {

    @Test
    fun parsesWheelRevolutionDelta() {
        val delta = BleCscSensor.parseWheelRevolutionsDelta(
            flags = 1,
            previousRevolutions = 10,
            revolutions = 13,
        )
        assertEquals(3, delta)
    }

    @Test
    fun ignoresWithoutWheelFlag() {
        val delta = BleCscSensor.parseWheelRevolutionsDelta(
            flags = 0,
            previousRevolutions = 10,
            revolutions = 13,
        )
        assertEquals(0, delta)
    }

    @Test
    fun ignoresFirstMeasurement() {
        val delta = BleCscSensor.parseWheelRevolutionsDelta(
            flags = 1,
            previousRevolutions = null,
            revolutions = 13,
        )
        assertEquals(0, delta)
    }

    @Test
    fun ignoresCounterReset() {
        val delta = BleCscSensor.parseWheelRevolutionsDelta(
            flags = 1,
            previousRevolutions = 100,
            revolutions = 5,
        )
        assertEquals(0, delta)
    }

    @Test
    fun convertsRevolutionsToMeters() {
        val delta = BleCscSensor.parseWheelRevolutionsDelta(1, 0, 2)
        assertEquals(2 * TrackGeometry.WHEEL_CIRCUMFERENCE_METERS, delta.toDouble() * TrackGeometry.WHEEL_CIRCUMFERENCE_METERS, 1e-9)
    }
}
