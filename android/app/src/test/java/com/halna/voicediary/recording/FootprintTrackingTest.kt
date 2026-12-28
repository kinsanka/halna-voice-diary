package com.halna.voicediary.recording

import org.junit.Assert.*
import org.junit.Test

class FootprintTrackingTest {
    @Test fun coldStartOnlyRestoresSavedChoice() {
        val cold = FootprintTracking()
        assertFalse(cold.needsRestart(false))
        assertTrue(cold.needsRestart(true))
        assertFalse(FootprintTracking(true, "正在启动").needsRestart(true))
    }

    @Test fun interruptionRetainsChoiceUntilExplicitStop() {
        val paused = FootprintTracking.interrupted(true, "等待定位")
        assertTrue(paused.enabled)
        assertTrue(paused.needsRestart(true))
        assertFalse(paused.needsRestart(false))
        assertFalse(FootprintTracking.interrupted(false, "等待定位").enabled)
    }
}
