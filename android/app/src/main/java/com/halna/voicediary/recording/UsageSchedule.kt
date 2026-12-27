package com.halna.voicediary.recording

import java.time.Duration
import java.time.LocalTime

internal object UsageSchedule {
    const val INTERVAL_MS = 10 * 60 * 1000L
    private val quietStart = LocalTime.of(0, 30)
    private val quietEnd = LocalTime.of(7, 30)

    // Check the time at the next due instant, including when it crosses midnight.
    fun delayMs(now: LocalTime, remainingMs: Long): Long {
        val wait = remainingMs.coerceAtLeast(0)
        val due = now.plusNanos(wait * 1_000_000)
        return if (due >= quietStart && due < quietEnd) {
            wait + Duration.between(due, quietEnd).toMillis().coerceAtLeast(1)
        } else wait
    }
}
