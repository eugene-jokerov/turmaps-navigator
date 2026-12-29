package com.turmaps.navigator

import org.junit.Assert.assertEquals
import org.junit.Test

class DistanceFormatTest {
    @Test
    fun formatsMetersBelowKilometer() {
        assertEquals("0 м", DistanceFormat.format(0.0))
        assertEquals("42 м", DistanceFormat.format(42.4))
        assertEquals("999 м", DistanceFormat.format(999.4))
    }

    @Test
    fun formatsKilometersFromThousandMeters() {
        assertEquals("1.00 км", DistanceFormat.format(1000.0))
        assertEquals("1.25 км", DistanceFormat.format(1250.0))
    }

    @Test
    fun handlesInvalidValues() {
        assertEquals("0 м", DistanceFormat.format(-5.0))
        assertEquals("0 м", DistanceFormat.format(Double.NaN))
    }
}
