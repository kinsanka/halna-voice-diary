package com.halna.voicediary.recording

/** Monotonic time only. Screen-off pauses the timer without losing the next deadline. */
internal class UsageSchedule(startMs: Long) {
    private val intervalMs = 10 * 60 * 1000L
    private var nextDue = startMs + intervalMs

    // null suspends checks, zero allows one sync, positive values are the remaining delay.
    fun poll(nowMs: Long, interactive: Boolean, locked: Boolean = false): Long? {
        if (!interactive || locked) return null
        if (nowMs < nextDue) return nextDue - nowMs
        nextDue = nowMs + intervalMs
        return 0L
    }
}
