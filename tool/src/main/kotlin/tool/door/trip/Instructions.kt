package tool.door.trip

import tool.door.api.Leg
import tool.door.api.Mode
import tool.door.api.Step
import tool.door.geo.Geo

/** What the rider does next, and which Light Directions icon shows it. */
enum class Turn {
    DEPART, STRAIGHT, LEFT, RIGHT, SLIGHT_LEFT, SLIGHT_RIGHT, SHARP_LEFT, SHARP_RIGHT,
    UTURN_LEFT, UTURN_RIGHT, ROUNDABOUT, STAIRS, ELEVATOR, ENTER_STATION, BUS_STOP, ARRIVE,
}

data class Maneuver(val turn: Turn, val text: String)

/** Turns MOTIS step instructions into short, plain sentences. */
object Instructions {
    /** [next] lets the first instruction name the street ahead: with no compass, "toward" orients you. */
    fun forStep(step: Step, next: Step? = null): Maneuver {
        step.text?.let { own ->
            // Sources that write their own sentences (Google) keep them; the icon still comes
            // from the direction.
            val text = own.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
            if (!text.isNullOrBlank()) return Maneuver(turnFor(step.direction), text)
        }
        val street = step.street.takeIf { it.isNotBlank() && !it.equals("unnamed", ignoreCase = true) }
        fun onto(verb: String, turn: Turn) = Maneuver(turn, if (street != null) "$verb onto $street" else verb)
        return when (step.direction) {
            "DEPART" -> {
                val heading = step.path.takeIf { it.size >= 2 }?.let { Geo.compass(Geo.bearing(it.first(), it.last())) }
                val toward = next?.street?.takeIf {
                    it.isNotBlank() && !it.equals("unnamed", ignoreCase = true) && !it.equals(street, ignoreCase = true)
                }
                val text = when {
                    heading != null && street != null -> "Head $heading on $street"
                    heading != null -> "Head $heading"
                    street != null -> "Start on $street"
                    else -> "Start walking"
                }
                Maneuver(Turn.DEPART, if (toward != null) "$text toward $toward" else text)
            }
            "LEFT" -> onto("Turn left", Turn.LEFT)
            "RIGHT" -> onto("Turn right", Turn.RIGHT)
            "SLIGHTLY_LEFT" -> onto("Bear left", Turn.SLIGHT_LEFT)
            "SLIGHTLY_RIGHT" -> onto("Bear right", Turn.SLIGHT_RIGHT)
            "HARD_LEFT" -> onto("Turn sharp left", Turn.SHARP_LEFT)
            "HARD_RIGHT" -> onto("Turn sharp right", Turn.SHARP_RIGHT)
            "UTURN_LEFT" -> onto("Make a U-turn", Turn.UTURN_LEFT)
            "UTURN_RIGHT" -> onto("Make a U-turn", Turn.UTURN_RIGHT)
            "CIRCLE_CLOCKWISE", "CIRCLE_COUNTERCLOCKWISE" ->
                Maneuver(Turn.ROUNDABOUT, if (street != null) "Go around and exit onto $street" else "Go around the circle")
            "STAIRS" -> Maneuver(Turn.STAIRS, "Take the stairs" + upOrDown(step))
            "ELEVATOR" -> Maneuver(Turn.ELEVATOR, "Take the elevator" + upOrDown(step))
            else -> Maneuver(Turn.STRAIGHT, if (street != null) "Continue on $street" else "Continue straight")
        }
    }

    private fun turnFor(direction: String): Turn = when (direction) {
        "DEPART" -> Turn.DEPART
        "LEFT" -> Turn.LEFT
        "RIGHT" -> Turn.RIGHT
        "SLIGHTLY_LEFT" -> Turn.SLIGHT_LEFT
        "SLIGHTLY_RIGHT" -> Turn.SLIGHT_RIGHT
        "HARD_LEFT" -> Turn.SHARP_LEFT
        "HARD_RIGHT" -> Turn.SHARP_RIGHT
        "UTURN_LEFT" -> Turn.UTURN_LEFT
        "UTURN_RIGHT" -> Turn.UTURN_RIGHT
        "CIRCLE_CLOCKWISE", "CIRCLE_COUNTERCLOCKWISE" -> Turn.ROUNDABOUT
        "STAIRS" -> Turn.STAIRS
        "ELEVATOR" -> Turn.ELEVATOR
        else -> Turn.STRAIGHT
    }

    private fun upOrDown(step: Step): String {
        val from = step.fromLevel ?: return ""
        val to = step.toLevel ?: return ""
        return when {
            to > from -> " up"
            to < from -> " down"
            else -> ""
        }
    }

    /**
     * How a walking leg ends: at the door, into a station, at a bus stop, or through a
     * transfer. [previous] and [next] are the legs around it.
     */
    fun arrival(leg: Leg, previous: Leg?, next: Leg?, destinationName: String): Maneuver {
        if (next == null) return Maneuver(Turn.ARRIVE, "Arrive at $destinationName")
        val line = next.lineName
        if (!next.isTransit) return Maneuver(Turn.ARRIVE, "Arrive at ${placeName(leg.to.name, destinationName)}")
        return when {
            previous?.isTransit == true && line != null -> Maneuver(
                if (next.mode == Mode.BUS) Turn.BUS_STOP else Turn.ENTER_STATION,
                "Follow signs to the $line",
            )
            next.mode == Mode.BUS || next.mode == Mode.TRAM -> Maneuver(
                Turn.BUS_STOP,
                if (line != null) "Wait for the $line at ${leg.to.name}" else "Wait at ${leg.to.name}",
            )
            next.mode == Mode.FERRY -> Maneuver(Turn.ENTER_STATION, "Go to the ferry at ${leg.to.name}")
            else -> Maneuver(Turn.ENTER_STATION, "Enter ${stationName(leg.to.name)}")
        }
    }

    /** "Bedford Av station", without doubling "station" when the name has it. */
    fun stationName(name: String): String =
        if (name.contains("station", ignoreCase = true) || name.contains("terminal", ignoreCase = true)) name else "$name station"

    /** MOTIS names coordinate places START and END; show something a person would say. */
    fun placeName(name: String, fallback: String): String =
        if (name.isBlank() || name == "START" || name == "END") fallback else name
}
