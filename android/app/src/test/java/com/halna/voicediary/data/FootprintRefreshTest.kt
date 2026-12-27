package com.halna.voicediary.data

import com.halna.voicediary.recording.LocationCollector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FootprintRefreshTest {
    @Test fun manualRefreshRejectsStaleAndFutureFixes() {
        assertTrue(LocationCollector.recentFix(40_000L, 100_000L))
        assertFalse(LocationCollector.recentFix(39_999L, 100_000L))
        assertFalse(LocationCollector.recentFix(100_001L, 100_000L))
    }

    @Test fun locationOnlyResponseDoesNotReplaceLocalHealth() {
        val before = LifeOverview(health = LifeHealth(steps = 3200))
        val remote = LifeOverview(
            stays = listOf(PlaceStay(placeName = "公园")),
            placeTotals = listOf(PlaceTotal(placeName = "公园", totalMinutes = 15)),
            health = LifeHealth(steps = 15)
        )
        val after = before.withFootprints(remote)
        assertSame(before.health, after.health)
        assertEquals(remote.stays, after.stays)
        assertEquals(remote.placeTotals, after.placeTotals)
    }
}
