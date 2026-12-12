package com.airplay.tv.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** V-10: noisy measured FPS must map to a stable nominal cadence with hysteresis. */
class NominalFrameRateTest {

    @Test
    fun noisySixtyFpsStreamStaysAtSixty() {
        val nominal = NominalFrameRate()
        val samples = doubleArrayOf(18.0, 38.0, 81.0, 59.0, 55.0, 64.0, 60.0, 59.8, 60.2, 61.0)
        for (sample in samples) nominal.update(sample)
        assertEquals(60, nominal.current)
    }

    @Test
    fun outOfRangeSpikeDoesNotChangeTheCurrentRate() {
        val nominal = NominalFrameRate()
        assertEquals(60, nominal.update(60.1))
        assertEquals(60, nominal.update(81.0))
        assertEquals(60, nominal.update(18.0))
        assertEquals(60, nominal.update(59.5))
    }

    @Test
    fun realCadenceChangeIsAccepted() {
        val nominal = NominalFrameRate()
        assertEquals(60, nominal.update(60.0))
        assertEquals(30, nominal.update(30.2))
        assertEquals(24, nominal.update(23.98))
    }

    @Test
    fun resetForgetsTheRate() {
        val nominal = NominalFrameRate()
        nominal.update(60.0)
        nominal.reset()
        assertEquals(0, nominal.update(12.0))
        assertEquals(0, nominal.current)
    }
}
