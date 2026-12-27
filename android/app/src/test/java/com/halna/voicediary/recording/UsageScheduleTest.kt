package com.halna.voicediary.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UsageScheduleTest {
    private val schedule = UsageSchedule(0L)

    @Test fun continuousUseHasNoNighttimeGap() {
        assertEquals(600_000L, schedule.poll(0L, true))
        for (minute in 1..1440) {
            val remaining = ((10 - minute % 10) % 10) * 60_000L
            assertEquals(remaining, schedule.poll(minute * 60_000L, true))
        }
    }

    @Test fun shortScreenOffKeepsTheOriginalDeadline() {
        assertNull(schedule.poll(300_000L, false))
        assertEquals(250L, schedule.poll(599_750L, true))
        assertEquals(0L, schedule.poll(600_000L, true))
    }

    @Test fun notificationWakeDoesNotConsumeAnOverdueCheck() {
        assertNull(schedule.poll(640_000L, interactive = true, locked = true))
        assertNull(schedule.poll(650_000L, interactive = false, locked = true))
        assertNull(schedule.poll(700_000L, interactive = true, locked = true))
        assertEquals(0L, schedule.poll(710_000L, interactive = true, locked = false))
        assertEquals(600_000L, schedule.poll(710_000L, interactive = true, locked = false))
    }

    @Test fun longScreenOffNeverReplaysMissedIntervals() {
        assertNull(schedule.poll(600_000L, false))
        assertNull(schedule.poll(36_000_000L, false))
        assertEquals(0L, schedule.poll(36_000_000L, true))
        assertEquals(600_000L, schedule.poll(36_000_000L, true))
    }
}
