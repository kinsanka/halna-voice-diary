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
}
