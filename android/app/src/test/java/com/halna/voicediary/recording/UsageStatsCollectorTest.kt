package com.halna.voicediary.recording

import android.app.usage.UsageEvents
import org.junit.Assert.assertEquals
import org.junit.Test

class UsageStatsCollectorTest {

    @Test
    fun splashActivityStoppedDoesNotDropMainActivitySession() {
        val dayStart = 1_700_000_000_000L
        val events = listOf(
            // SplashActivity opens for 2s
            UsageStatsCollector.RawUsageEvent("com.ss.android.ugc.aweme", "SplashActivity", UsageEvents.Event.ACTIVITY_RESUMED, dayStart + 1_000L),
            UsageStatsCollector.RawUsageEvent("com.ss.android.ugc.aweme", "SplashActivity", UsageEvents.Event.ACTIVITY_PAUSED, dayStart + 3_000L),
            // MainActivity resumes at +3.1s
            UsageStatsCollector.RawUsageEvent("com.ss.android.ugc.aweme", "MainActivity", UsageEvents.Event.ACTIVITY_RESUMED, dayStart + 3_100L),
            // SplashActivity fires delayed ACTIVITY_STOPPED at +3.6s (previously wiped out MainActivity!)
            UsageStatsCollector.RawUsageEvent("com.ss.android.ugc.aweme", "SplashActivity", UsageEvents.Event.ACTIVITY_STOPPED, dayStart + 3_600L),
            // User stays in MainActivity for 40 minutes
            UsageStatsCollector.RawUsageEvent("com.ss.android.ugc.aweme", "MainActivity", UsageEvents.Event.ACTIVITY_PAUSED, dayStart + 3_100L + 40 * 60_000L)
        )
        val out = UsageStatsCollector.aggregateEvents(
            events = events.asSequence().constrainOnce(),
            startOfDayMs = dayStart,
            nowMs = dayStart + 50 * 60_000L,
            recentCutoffMs = dayStart + 20 * 60_000L
        )
        assertEquals(1, out.size)
        assertEquals("com.ss.android.ugc.aweme", out[0].packageName)
        // 2s splash + 40m main = 2,402,000 ms
        assertEquals(2_000L + 40 * 60_000L, out[0].totalMs)
    }

    @Test
    fun midnightCrossoverClampsToStartOfDay() {
        val dayStart = 1_700_000_000_000L
        val events = listOf(
            UsageStatsCollector.RawUsageEvent("com.tencent.mm", "LauncherUI", UsageEvents.Event.ACTIVITY_RESUMED, dayStart - 15 * 60_000L),
            UsageStatsCollector.RawUsageEvent("com.tencent.mm", "LauncherUI", UsageEvents.Event.SCREEN_NON_INTERACTIVE, dayStart + 10 * 60_000L)
        )
        val out = UsageStatsCollector.aggregateEvents(
            events = events.asSequence().constrainOnce(),
            startOfDayMs = dayStart,
            nowMs = dayStart + 20 * 60_000L,
            recentCutoffMs = dayStart
        )
        assertEquals(1, out.size)
        assertEquals(10 * 60_000L, out[0].totalMs)
    }

    @Test fun lockFlushesAllAppsButDoesNotCountTimeBehindKeyguard() {
        val events = sequenceOf(
            UsageStatsCollector.RawUsageEvent("a", "A", UsageEvents.Event.ACTIVITY_RESUMED, 100L),
            UsageStatsCollector.RawUsageEvent("b", "B", UsageEvents.Event.ACTIVITY_RESUMED, 150L),
            UsageStatsCollector.RawUsageEvent("system", "", UsageEvents.Event.KEYGUARD_SHOWN, 300L),
            UsageStatsCollector.RawUsageEvent("a", "A", UsageEvents.Event.ACTIVITY_PAUSED, 600L)
        )
        val result = UsageStatsCollector.aggregateEvents(events, 0L, 800L, 200L).associateBy { it.packageName }
        assertEquals(200L, result.getValue("a").totalMs)
        assertEquals(150L, result.getValue("b").totalMs)
        assertEquals(100L, result.getValue("a").recentMs)
    }
}
