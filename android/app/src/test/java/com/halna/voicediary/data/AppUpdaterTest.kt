package com.halna.voicediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    @Test
    fun invalidReleasesCannotReportUpToDate() {
        for (tag in listOf("", "v", "unknown", "v1..3")) {
            assertTrue(runCatching { AppUpdater.checkedVersion(tag) }.isFailure)
        }
        for (installed in listOf("1.3.30", "1.3.31", "1.3.32")) {
            assertTrue(AppUpdater.isNewerVersion(AppUpdater.checkedVersion("v1.3.33"), installed))
        }
    }

    @Test
    fun normalizesVersionTags() {
        assertEquals("1.3.2", AppUpdater.normalizeVersion("v1.3.2"))
        assertEquals("2.0.1", AppUpdater.normalizeVersion("V2.0.1-rc1"))
        assertEquals("1.4.0", AppUpdater.normalizeVersion(" 1.4.0+14 "))
    }

    @Test
    fun comparesSemanticVersionsProperly() {
        assertTrue(AppUpdater.isNewerVersion("v1.3.3", "1.3.2"))
        assertTrue(AppUpdater.isNewerVersion("1.4.0", "1.3.9"))
        assertTrue(AppUpdater.isNewerVersion("v2.0.0", "1.9.9"))
        assertTrue(AppUpdater.isNewerVersion("1.3.2.1", "1.3.2"))
        assertFalse(AppUpdater.isNewerVersion("v1.3.2", "1.3.2"))
        assertFalse(AppUpdater.isNewerVersion("v1.3.1", "1.3.2"))
        assertFalse(AppUpdater.isNewerVersion("1.2.9", "1.3.0"))
    }
}
