package tool.door.text

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong
import tool.door.api.Itinerary
import tool.door.api.Leg
import tool.door.api.Mode
import tool.door.trip.Instructions

/** How times, distances and legs read on screen. Pure, so it can be tested. */
object Words {
    private val CLOCK = DateTimeFormatter.ofPattern("h:mm", Locale.US)
    private val CLOCK_AMPM = DateTimeFormatter.ofPattern("h:mm a", Locale.US)

    /** "6:42". */
    fun clock(t: Instant, zone: ZoneId): String = CLOCK.format(t.atZone(zone))

    /** "6:42 pm". */
    fun clockAmPm(t: Instant, zone: ZoneId): String = CLOCK_AMPM.format(t.atZone(zone)).lowercase(Locale.US)

    private val DAY = DateTimeFormatter.ofPattern("EEE MMM d", Locale.US)

    /** "6:30 pm", "tomorrow 6:30 pm", "Mon Dec 8 6:30 pm". */
    fun dayAndTime(t: Instant, zone: ZoneId, today: LocalDate = LocalDate.now(zone)): String {
        val date = t.atZone(zone).toLocalDate()
        val clock = clockAmPm(t, zone)
        return when (date) {
            today -> clock
            today.plusDays(1) -> "tomorrow $clock"
            else -> "${DAY.format(date)} $clock"
        }
    }

    /** Whole minutes from [now] until [t], rounding to the nearest minute, never negative. */
    fun minutesUntil(now: Instant, t: Instant): Long =
        (Duration.between(now, t).seconds / 60.0).roundToLong().coerceAtLeast(0)

    /** "now", "1 min", "12 min". */
    fun countdown(now: Instant, t: Instant): String {
        val s = Duration.between(now, t).seconds
        if (s < 30) return "now"
        val m = minutesUntil(now, t)
        return if (m < 1) "1 min" else "$m min"
    }

    /** "32 min", "1 hr", "1 hr 5 min". */
    fun duration(seconds: Long): String {
        val m = ((seconds + 30) / 60).coerceAtLeast(1)
        if (m < 60) return "$m min"
        val h = m / 60
        val rest = m % 60
        return if (rest == 0L) "$h hr" else "$h hr $rest min"
    }

    /** "250 ft", "0.3 mi", "1.2 mi"; or "80 m", "1.4 km". */
    fun distance(meters: Double, metric: Boolean): String {
        if (metric) {
            return if (meters < 950) "${roundTo(meters, if (meters < 100) 5 else 10)} m"
            else String.format(Locale.US, "%.1f km", meters / 1000)
        }
        val feet = meters * 3.28084
        return when {
            feet < 1000 -> "${roundTo(feet, if (feet < 100) 10 else 50)} ft"
            else -> String.format(Locale.US, "%.1f mi", meters / 1609.344)
        }
    }

    private fun roundTo(v: Double, step: Int): Long = (((v / step).roundToLong()) * step).coerceAtLeast(step.toLong())

    /** "On time", "2 min late", "1 min early". */
    fun delay(seconds: Long): String {
        val m = (abs(seconds) / 60.0).roundToLong()
        return when {
            m == 0L -> "On time"
            seconds > 0 -> "$m min late"
            else -> "$m min early"
        }
    }

    /** "L", "B62 bus", "Ferry": what a rider calls the vehicle. */
    fun line(leg: Leg): String {
        val name = leg.lineName
        return when {
            name == null -> leg.mode.label
            leg.mode == Mode.BUS && !name.contains("bus", ignoreCase = true) && name.length <= 6 -> "$name bus"
            leg.mode == Mode.FERRY && !name.contains("ferry", ignoreCase = true) -> "$name ferry"
            else -> name
        }
    }

    /** "L to Canarsie". */
    fun lineToward(leg: Leg): String {
        val toward = leg.toward
        return if (toward != null) "${line(leg)} to ${shortStop(toward)}" else line(leg)
    }

    /** Drops the noise some feeds put in headsigns ("Canarsie - Rockaway Pkwy" stays whole). */
    fun shortStop(name: String): String = name.trim().removeSuffix(" Station").removeSuffix(" station")

    /** "1 stop", "7 stops". */
    fun stops(n: Int): String = if (n == 1) "1 stop" else "$n stops"

    /** "Walk 5 min", or the line and its direction, for one leg in a summary. */
    fun legTitle(leg: Leg, destinationName: String, previous: Leg?, next: Leg?): String = when {
        leg.isTransit -> lineToward(leg)
        next == null -> "Walk to $destinationName"
        previous?.isTransit == true && next.isTransit -> "Transfer to the ${line(next)}"
        else -> "Walk to ${Instructions.placeName(leg.to.name, destinationName)}"
    }

    /** What happens after leg [index]: "Then walk 6 min to BAM", "Then the G to Church Av at 6:22". */
    fun after(itinerary: Itinerary, index: Int, destinationName: String, zone: ZoneId): String? {
        val legs = itinerary.legs
        val next = legs.getOrNull(index + 1) ?: return null
        if (next.isTransit) {
            val stay = if (next.interline) "Stay on: it becomes the " else "Then the "
            return "$stay${lineToward(next)} at ${clock(next.departs, zone)}"
        }
        val after = legs.getOrNull(index + 2)
        return when {
            after == null -> "Then walk ${duration(next.seconds)} to $destinationName"
            after.isTransit -> "Then the ${lineToward(after)} at ${clock(after.departs, zone)}"
            else -> "Then walk ${duration(next.seconds)}"
        }
    }

    /** Compact route for the options list: "Walk 5 · L · G · Walk 6". */
    fun routeChips(itinerary: Itinerary): List<Pair<Mode, String>> = itinerary.legs.mapNotNull { leg ->
        when {
            leg.isTransit -> leg.mode to (leg.lineName ?: leg.mode.label)
            leg.seconds < 60 -> null
            else -> Mode.WALK to ((leg.seconds + 30) / 60).toString()
        }
    }
}
