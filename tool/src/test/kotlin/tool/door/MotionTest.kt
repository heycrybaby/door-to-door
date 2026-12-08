package tool.door

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import tool.door.api.LatLon
import tool.door.api.Step
import tool.door.trip.Fix
import tool.door.trip.Instructions
import tool.door.trip.Motion

class MotionTest {
    private val t0 = Instant.parse("2026-12-08T15:00:00Z")

    /** [metersNorth] north of a Brooklyn corner, [seconds] after t0. */
    private fun fix(metersNorth: Double, seconds: Long, accuracy: Double = 8.0) =
        Fix(LatLon(40.7060 + metersNorth / 111_195.0, -73.9230), accuracy, t0.plusSeconds(seconds))

    @Test
    fun walkingNorthGivesSpeedAndCourse() {
        val m = Motion()
        for (s in 0L..4L) m.add(fix(s * 1.4, s))
        val r = m.reading()
        assertTrue(r.moving)
        assertTrue(kotlin.math.abs(r.speed - 1.4) < 0.05, "speed ${r.speed}")
        assertNotNull(r.course)
        val course = r.course!!
        assertTrue(course < 2.0 || course > 358.0, "course $course")
    }

    @Test
    fun standingStillKeepsTheLastDirection() {
        val m = Motion()
        for (s in 0L..4L) m.add(fix(s * 1.4, s))
        val course = m.reading().course
        // Then stop, with GPS wobbling a couple of meters.
        for (s in 5L..14L) m.add(fix(5.6 + if (s % 2 == 0L) 1.5 else -1.5, s))
        val r = m.reading()
        assertTrue(!r.moving, "speed ${r.speed}")
        assertEquals(course, r.course)
        assertNull(r.freshCourse(t0.plusSeconds(30)))
    }

    @Test
    fun wobbleAloneNeverGivesADirection() {
        val m = Motion()
        for (s in 0L..10L) m.add(fix(if (s % 2 == 0L) 2.0 else -2.0, s, accuracy = 12.0))
        assertNull(m.reading().course)
    }

    @Test
    fun firstInstructionNamesTheStreetAhead() {
        val a = LatLon(40.7172, -73.9580)
        val b = LatLon(40.7178, -73.9571)
        val start = Step(direction = "DEPART", street = "N 7th St", distance = 95.0, path = listOf(a, b), fromLevel = null, toLevel = null)
        val next = Step(direction = "RIGHT", street = "Bedford Ave", distance = 60.0, path = listOf(b, a), fromLevel = null, toLevel = null)
        assertEquals("Head northeast on N 7th St toward Bedford Ave", Instructions.forStep(start, next).text)
        assertEquals("Head northeast on N 7th St", Instructions.forStep(start).text)
    }
}
