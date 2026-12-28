package com.turmaps.navigator

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class AccelerometerStepDetectorTest {

    /** Синтетический шаг: синусоидальная добавка к силе тяжести ~9.8. */
    private fun feedWalk(
        detector: AccelerometerStepDetector,
        steps: Int,
        periodMs: Int = 600,
        amplitude: Float = 2.5f,
    ): Int {
        var now = 0L
        var count = 0
        // 50 Гц, каждый шаг — пол-периода? Возьмём один «толчок» за шаг.
        val samplesPerStep = 30 // 30 * 20мс = 600мс
        for (s in 0 until steps) {
            for (i in 0 until samplesPerStep) {
                val phase = (i.toDouble() / samplesPerStep) * Math.PI * 2
                val dynamic = (sin(phase) * amplitude).toFloat()
                val z = 9.8f + dynamic
                if (detector.onSample(0f, 0f, z, now)) count++
                now += 20
            }
        }
        return count
    }

    @Test
    fun detectsStandingStillAsNoSteps() {
        val detector = AccelerometerStepDetector()
        var count = 0
        var now = 0L
        repeat(300) {
            if (detector.onSample(0f, 0f, 9.8f, now)) count++
            now += 20
        }
        assertTrue("Ожидали 0 шагов в покое, получили $count", count == 0)
    }

    @Test
    fun detectsWalkingSteps() {
        val detector = AccelerometerStepDetector()
        val count = feedWalk(detector, steps = 10)
        assertTrue("Ожидали >= 8 шагов, получили $count", count >= 8)
    }

    @Test
    fun doesNotDetectTooClosePeaks() {
        val detector = AccelerometerStepDetector()
        // Два резких пика подряд с интервалом 50 мс — второй не должен считаться.
        var count = 0
        if (detector.onSample(0f, 0f, 9.8f, 0)) count++
        if (detector.onSample(0f, 0f, 15f, 100)) count++ // пик → шаг
        if (detector.onSample(0f, 0f, 9.8f, 150)) count++
        if (detector.onSample(0f, 0f, 15f, 200)) count++ // слишком рано (100 мс)
        assertTrue("Ожидали 1 шаг, получили $count", count == 1)
    }

    @Test
    fun resetClearsState() {
        val detector = AccelerometerStepDetector()
        feedWalk(detector, steps = 3)
        detector.reset()
        // После сброса первое событие задаёт базу, шага не даёт.
        assertFalse(detector.onSample(0f, 0f, 9.8f, 0))
    }
}
