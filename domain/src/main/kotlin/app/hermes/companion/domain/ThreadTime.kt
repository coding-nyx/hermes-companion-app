package app.hermes.companion.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * One time format for every list and the chat header, like a messaging app:
 * today `14:05` (the locale's clock), the last week `Mon`, this year `Nov 24`, older `Nov 24, 2025`.
 * Never an ISO date. Pure function of (then, now, zone, locale).
 */
object ThreadTime {
    fun relative(
        epochMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ): String {
        if (epochMs <= 0L) return ""
        val then = Instant.ofEpochMilli(epochMs).atZone(zone)
        val today = LocalDate.ofInstant(Instant.ofEpochMilli(nowMs), zone)
        val days = today.toEpochDay() - then.toLocalDate().toEpochDay()
        return when {
            days <= 0L -> DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).format(then)
            days < 7L -> DateTimeFormatter.ofPattern("EEE", locale).format(then)
            then.year == today.year -> DateTimeFormatter.ofPattern("MMM d", locale).format(then)
            else -> DateTimeFormatter.ofPattern("MMM d, yyyy", locale).format(then)
        }
    }

    /** Group label for a time-sorted list: `Today` · `Yesterday` · `This week` · `Earlier`. */
    fun dayGroup(epochMs: Long, nowMs: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String {
        if (epochMs <= 0L) return "Earlier"
        val then = LocalDate.ofInstant(Instant.ofEpochMilli(epochMs), zone)
        val today = LocalDate.ofInstant(Instant.ofEpochMilli(nowMs), zone)
        val days = today.toEpochDay() - then.toEpochDay()
        return when {
            days <= 0L -> "Today"
            days == 1L -> "Yesterday"
            days < 7L -> "This week"
            else -> "Earlier"
        }
    }
}
