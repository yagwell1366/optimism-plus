package com.ayaf.personalassistant.memory

import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

class QuietHoursTest {
    private fun delay(time: String) = quietDelay(ZonedDateTime.parse(time), true)
    @Test fun respectsLocalBoundaries() {
        assertEquals(0L, delay("2026-01-10T22:59:59+06:00"))
        assertEquals(8 * 3600000L, delay("2026-01-10T23:00:00+06:00"))
        assertEquals(1000L, delay("2026-01-11T06:59:59+06:00"))
        assertEquals(0L, delay("2026-01-11T07:00:00+06:00"))
        assertEquals(0L, quietDelay(ZonedDateTime.parse("2026-01-11T03:00:00+06:00"), false))
    }

    @Test fun providerBackoffIsBounded() {
        assertEquals(listOf(300, 600, 1200, 2400, 4800, 7200, 7200), (0..6).map(::failureDelaySeconds))
    }

    @Test fun morningTracksDaylightSavingChanges() {
        assertEquals(7 * 3600000L, delay("2026-03-07T23:00:00-05:00[America/New_York]"))
        assertEquals(9 * 3600000L, delay("2026-10-31T23:00:00-04:00[America/New_York]"))
    }
}
