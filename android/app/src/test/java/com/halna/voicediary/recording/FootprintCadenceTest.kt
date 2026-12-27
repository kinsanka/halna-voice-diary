package com.halna.voicediary.recording

import org.junit.Assert.*
import org.junit.Test

class FootprintCadenceTest {
    private val cadence = FootprintCadence()
    private fun sample(minute: Int, distance: Float = 0f, uncertainty: Float = 20f, speed: Float = 0f) =
        cadence.sample(minute * 60_000L, distance, uncertainty, speed)

    @Test fun stationaryTransitionsAndJitter() {
        assertTrue(cadence.due(0))
        assertTrue(sample(0))
        assertEquals(5, cadence.mode.minutes)
        assertFalse(cadence.due(1_000L))
        assertTrue(cadence.due(299_500L))
        assertFalse(sample(5, 35f))
        assertEquals(30, cadence.mode.minutes)
        assertFalse(sample(35, 130f, 180f))
        assertEquals(30, cadence.mode.minutes)
        assertFalse(sample(65))
        assertEquals(60, cadence.mode.minutes)
        assertFalse(cadence.due(95 * 60_000L))
        assertTrue(cadence.due(125 * 60_000L))
    }

    @Test fun cumulativeTravelAndSpeedResetTheAnchor() {
        sample(0)
        assertFalse(sample(5, 60f))
        assertTrue(sample(35, 110f))
        assertEquals(5, cadence.mode.minutes)
        sample(40)
        assertTrue(sample(70, speed = 2f))
        assertEquals(5, cadence.mode.minutes)
    }

    @Test fun significantMovementResumesFiveMinuteModeWithoutDuplicates() {
        sample(0)
        sample(5)
        sample(65)
        cadence.movement()
        assertEquals(5, cadence.mode.minutes)
        assertFalse(cadence.due(66 * 60_000L))
        assertTrue(cadence.due(70 * 60_000L))
        assertTrue(sample(70))
        sample(75)
        assertEquals(30, cadence.mode.minutes)
    }
}
