package com.halna.voicediary.recording

import java.time.LocalTime
import org.junit.Assert.assertEquals
import org.junit.Test

class UsageScheduleTest {
    private fun wait(time: String, remaining: Long = 0) =
        UsageSchedule.delayMs(LocalTime.parse(time), remaining)

    @Test fun quietHoursAreHalfOpen() {
        assertEquals(0L, wait("00:29:59"))
        assertEquals(7 * 3600_000L, wait("00:30"))
        assertEquals(1L, wait("07:29:59.999"))
        assertEquals(0L, wait("07:30"))
    }

    @Test fun nextCheckCanCrossMidnightOrEnterQuietHours() {
        assertEquals(600_000L, wait("23:55", 600_000))
        assertEquals(430 * 60_000L, wait("00:20", 600_000))
        assertEquals(600_000L, wait("07:25", 600_000))
    }

    @Test fun resumePreservesCadenceWithoutReplayingMissedChecks() {
        assertEquals(0L, wait("12:00", -3600_000))
        assertEquals(250L, wait("12:00", 250))
        assertEquals(30 * 60_000L, wait("07:00", -1))
    }
}
