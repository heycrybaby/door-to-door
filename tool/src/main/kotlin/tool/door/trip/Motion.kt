package tool.door.trip

import java.time.Duration
import java.time.Instant
import tool.door.geo.Geo

/** How you're moving, from your last few positions: there's no compass, so this stands in. */
data class MotionReading(
    /** Meters per second over the last few seconds. */
    val speed: Double,
    /** Which way you're going, in compass degrees; kept from your last movement while you stand still. */
    val course: Double?,
    val courseAt: Instant?,
) {
    val moving: Boolean get() = speed >= MOVING_SPEED

    /** [course] if it was measured in the last few seconds. */
    fun freshCourse(now: Instant): Double? =
        course?.takeIf { courseAt != null && Duration.between(courseAt, now).seconds <= 12 }

    companion object {
        const val MOVING_SPEED = 0.6
    }
}

/**
 * Keeps the last few seconds of positions and works out speed and direction. Direction needs a
 * few meters of real movement, so GPS wobble while you stand still doesn't spin the pointer.
 */
class Motion {
    private val recent = ArrayDeque<Fix>()
    private var reading = MotionReading(0.0, null, null)

    fun reset() {
        recent.clear()
        reading = MotionReading(0.0, null, null)
    }

    fun add(fix: Fix): MotionReading {
        if (recent.lastOrNull()?.time?.let { !fix.time.isAfter(it) } == true) return reading
        recent.addLast(fix)
        while (recent.size > 2 && Duration.between(recent.first().time, fix.time).toMillis() > WINDOW_MS) recent.removeFirst()
        val first = recent.first()
        val seconds = Duration.between(first.time, fix.time).toMillis() / 1000.0
        if (seconds < 1.5) return reading
        val distance = Geo.distance(first.pos, fix.pos)
        val speed = distance / seconds
        val enough = distance >= maxOf(MIN_METERS, fix.accuracy * 0.5)
        reading = if (speed >= MotionReading.MOVING_SPEED && enough) {
            MotionReading(speed, Geo.bearing(first.pos, fix.pos), fix.time)
        } else {
            MotionReading(if (enough) speed else 0.0, reading.course, reading.courseAt)
        }
        return reading
    }

    fun reading(): MotionReading = reading

    private companion object {
        const val WINDOW_MS = 6_000L
        const val MIN_METERS = 5.0
    }
}
