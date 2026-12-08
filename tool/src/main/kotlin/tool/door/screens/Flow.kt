package tool.door.screens

import java.time.Instant
import tool.door.store.Place

/**
 * What a screen hands back when it closes. LightOS screens stack; starting a trip unwinds the
 * planning screens back to Home, which then opens the trip, so Back from the trip goes Home.
 */
sealed interface Back {
    /** A trip just started: keep closing screens until Home, which opens it. */
    data object ToTrip : Back

    /** A starting point was picked; null means "your location". */
    data class Picked(val place: Place?) : Back
}

/** Why the search screen is open, which decides what picking a place does. */
enum class SearchPurpose(val title: String, val prompt: String) {
    DESTINATION("Where to?", "Search for a place, an address or a station."),
    ORIGIN("Start from", "Search for where the trip starts."),
    SET_HOME("Set home", "Search for your home address."),
    SET_WORK("Set work", "Search for your work address."),
}

/** When to travel. */
enum class TimeMode(val label: String) {
    NOW("Leave now"),
    DEPART("Depart at"),
    ARRIVE("Arrive by"),
}

data class TimeChoice(val mode: TimeMode, val time: Instant?) {
    companion object {
        val NOW = TimeChoice(TimeMode.NOW, null)
    }
}
