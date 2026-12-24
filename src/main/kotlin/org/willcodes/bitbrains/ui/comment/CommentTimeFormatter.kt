package org.willcodes.bitbrains.ui.comment

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * Times as comment views show them: relative to now ("5 minutes ago", "yesterday") with the absolute date and time
 * for the tooltip. Times in the future, as clock differences produce, read as "just now". Uses [clock]'s time zone.
 */
internal class CommentTimeFormatter(
    private val clock: Clock = Clock.systemDefaultZone(),
    private val locale: Locale = Locale.getDefault(),
) {
    private val absoluteFormat = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withLocale(locale).withZone(clock.zone)
    private val dateFormat = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale).withZone(clock.zone)

    /** [time] relative to now; a week or more ago reads as the date. */
    fun relative(time: Instant): String {
        val elapsed = Duration.between(time, clock.instant())
        return when {
            elapsed < Duration.ofMinutes(1) -> UiCommentBundle.message("time.just.now")
            elapsed < Duration.ofHours(1) -> UiCommentBundle.message("time.minutes.ago", elapsed.toMinutes())
            elapsed < Duration.ofDays(1) -> UiCommentBundle.message("time.hours.ago", elapsed.toHours())
            elapsed < Duration.ofDays(2) -> UiCommentBundle.message("time.yesterday")
            elapsed < Duration.ofDays(7) -> UiCommentBundle.message("time.days.ago", elapsed.toDays())
            else -> UiCommentBundle.message("time.on.date", dateFormat.format(time))
        }
    }

    /** [time] as a full date and time. */
    fun absolute(time: Instant): String = absoluteFormat.format(time)
}
