package com.halna.voicediary.recording

import androidx.health.connect.client.records.HeartRateRecord
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Test

class HealthDataCollectorTest {
    @Test fun excludesFuturePreviousDayAndInvalidRatesBeforeChoosingTimestamp() {
        val now = Instant.parse("2025-01-02T07:15:00+08:00")
        val start = Instant.parse("2025-01-02T00:00:00+08:00")
        val valid = HeartRateRecord.Sample(now.minusSeconds(300), 70)
        val samples = sequenceOf(
            HeartRateRecord.Sample(start.minusSeconds(1), 75), valid,
            HeartRateRecord.Sample(now, 250), HeartRateRecord.Sample(now.plusSeconds(1), 83)
        )
        assertEquals(listOf(valid), HealthDataCollector.validSamples(samples, start, now))
    }

    @Test fun downsampleHeartRateSamplesPreservesPeaksAndBoundsCount() {
        val base = Instant.parse("2025-01-02T08:00:00+08:00")
        val raw = (0 until 200).map { i ->
            val bpm = when (i) {
                45 -> 142L
                120 -> 52L
                else -> 75L
            }
            HeartRateRecord.Sample(base.plusSeconds(i * 60L), bpm)
        }
        val sampled = HealthDataCollector.downsampleHeartRateSamples(raw, maxPoints = 60)
        assert(sampled.size <= 60)
        assert(sampled.any { it.bpm == 142 })
        assert(sampled.any { it.bpm == 52 })
        assertEquals(75, sampled.last().bpm)
    }
}
