package com.halna.voicediary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RefreshPolicyTest {
    private val policy = RefreshPolicy()

    @Test fun openingAndAutoRecordingShareOneRefresh() {
        assertTrue(policy.shouldCollect(0L, false))
        assertEquals("uploaded", policy.complete(800L, true, true, true))
        assertFalse(policy.shouldCollect(1000L, false))
        assertFalse(policy.shouldCollect(60799L, false))
        assertTrue(policy.shouldCollect(60800L, false))
    }

    @Test fun manualAndPermissionChangesCanRetry() {
        assertEquals("unavailable", policy.complete(1L, false, false, false))
        assertTrue(policy.shouldCollect(2L, true))
    }

    @Test fun partialReadIsNotReportedAsComplete() {
        assertEquals("partial", policy.complete(1L, true, false, false))
        assertEquals("partial", policy.complete(2L, false, true, true))
    }
}
