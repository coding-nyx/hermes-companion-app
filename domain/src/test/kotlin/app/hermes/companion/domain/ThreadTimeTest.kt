package app.hermes.companion.domain

import java.time.ZoneOffset
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ThreadTimeTest {
    private val zone = ZoneOffset.UTC
    // 2026-09-08T12:00:00Z, a Tuesday
    private val now = 1_788_868_800_000L
    private val minute = 60_000L
    private val hour = 60 * minute
    private val day = 24 * hour

    @Test
    fun relativeReadsLikeAMessagingApp() {
        val uk = Locale.UK
        assertEquals("", ThreadTime.relative(0L, now, zone, uk))
        assertEquals("11:55", ThreadTime.relative(now - 5 * minute, now, zone, uk))
        assertEquals("09:00", ThreadTime.relative(now - 3 * hour, now, zone, uk))
        // A clock slightly ahead is still today.
        assertEquals("12:00", ThreadTime.relative(now + 5_000, now, zone, uk))
        assertEquals("Mon", ThreadTime.relative(now - day, now, zone, uk))
        assertEquals("Sun", ThreadTime.relative(now - 2 * day, now, zone, uk))
        assertEquals("Aug 25", ThreadTime.relative(now - 14 * day, now, zone, Locale.US))
        assertEquals("Sep 8, 2025", ThreadTime.relative(now - 365 * day, now, zone, Locale.US))
    }

    @Test
    fun todayFollowsTheLocaleClock() {
        assertEquals("9:00 AM", ThreadTime.relative(now - 3 * hour, now, zone, Locale.US).replace(' ', ' '))
    }

    @Test
    fun neverAnIsoDate() {
        listOf(0L, day, 30 * day, 400 * day, 4_000 * day).forEach { ago ->
            assertFalse(Regex("\\d{4}-\\d{2}-\\d{2}").containsMatchIn(ThreadTime.relative(now - ago, now, zone, Locale.US)))
        }
    }

    @Test
    fun dayGroups() {
        assertEquals("Earlier", ThreadTime.dayGroup(0L, now, zone))
        assertEquals("Today", ThreadTime.dayGroup(now - hour, now, zone))
        assertEquals("Today", ThreadTime.dayGroup(now + hour, now, zone))
        assertEquals("Yesterday", ThreadTime.dayGroup(now - day, now, zone))
        assertEquals("This week", ThreadTime.dayGroup(now - 5 * day, now, zone))
        assertEquals("Earlier", ThreadTime.dayGroup(now - 14 * day, now, zone))
        assertEquals("Earlier", ThreadTime.dayGroup(now - 400 * day, now, zone))
    }
}
