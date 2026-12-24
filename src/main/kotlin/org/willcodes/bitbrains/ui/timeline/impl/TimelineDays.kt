package org.willcodes.bitbrains.ui.timeline.impl

import com.intellij.util.text.DateFormatUtil
import org.jetbrains.annotations.Nls
import org.willcodes.bitbrains.ui.timeline.UiTimelineBundle
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Groups timeline entries by the day they happened in the IDE's time zone: a header starts each day, named "Today",
 * "Yesterday" or the date in the IDE's date format.
 */
internal object TimelineDays {
    private const val NOON = 12

    /** The day [instant] falls on in [zone]. */
    fun dayOf(instant: Instant, zone: ZoneId): LocalDate = instant.atZone(zone).toLocalDate()

    /** The header of [day] seen on [today]. */
    @Nls
    fun label(day: LocalDate, today: LocalDate): String = when (day) {
        today -> UiTimelineBundle.message("day.today")
        today.minusDays(1) -> UiTimelineBundle.message("day.yesterday")
        // The date format works in the JVM's zone: noon there is on [day] whatever [zone] is.
        else -> DateFormatUtil.formatDate(day.atTime(NOON, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
    }

    /**
     * For entries at [dates], in the order shown, the header shown above each: the day's label above the first entry
     * of each day (an entry on another day than the one before it), null above the others.
     */
    fun headers(dates: List<Instant>, zone: ZoneId, today: LocalDate): List<String?> {
        var previous: LocalDate? = null
        return dates.map { date ->
            val day = dayOf(date, zone)
            if (day == previous) null else label(day, today).also { previous = day }
        }
    }

    /** How long from [now] until the next day starts in [zone]. */
    fun untilNextDay(now: Instant, zone: ZoneId): Duration {
        val next = dayOf(now, zone).plusDays(1).atStartOfDay(zone).toInstant()
        return Duration.between(now, next)
    }
}
