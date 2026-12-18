package tool.door.store

import java.io.File
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import tool.door.DoorConfig
import tool.door.api.Itinerary
import tool.door.api.LatLon
import tool.door.api.PlaceMatch
import tool.door.api.GoogleParse
import tool.door.api.Parse
import tool.door.api.SourceKind
import tool.door.api.bool
import tool.door.api.num
import tool.door.api.obj
import tool.door.api.objects
import tool.door.api.parseJsonObject
import tool.door.api.str
import tool.door.api.arr
import tool.door.api.long
import tool.door.api.int
import tool.door.trip.Progress

/** A place the rider picked: a search result, Home, Work or a recent destination. */
data class Place(val name: String, val detail: String, val pos: LatLon, val stopId: String? = null) {
    /** What to send Transitous: the stop itself when it is one, else the coordinates. */
    fun query(): String = stopId ?: pos.query()

    /** Google plans between places on the map; only Transitous knows its own stop codes. */
    fun queryFor(source: SourceKind): String = if (source == SourceKind.TRANSITOUS) query() else pos.query()

    companion object {
        fun from(m: PlaceMatch) = Place(m.name, m.detail, m.pos, if (m.type == "STOP") m.id else null)
    }
}

enum class WalkSpeed(val label: String, val metersPerSecond: Double) {
    SLOW("Slow", 1.0),
    NORMAL("Normal", 1.25),
    FAST("Fast", 1.5),
}

data class Settings(
    val walkSpeed: WalkSpeed = WalkSpeed.NORMAL,
    val stepFree: Boolean = false,
    val wakeBeforeStop: Boolean = true,
    val vibrate: Boolean = true,
    val metric: Boolean = false,
    /** Keep north at the top instead of turning the map with you. */
    val northUp: Boolean = false,
    val dark: Boolean = true,
    /** Keep the screen lit while the trip screen shows, like a sat-nav. */
    val keepScreenOn: Boolean = true,
    /** Neon pink result pins, for when BrightControl shows Door to Door in color. */
    val colorAccents: Boolean = false,
    /** Who plans routes and draws the map: Transitous with OpenStreetMap, or Google. */
    val source: SourceKind = SourceKind.TRANSITOUS,
    /** The rider's own Google Maps Platform key. Stays in the tool's folder on the phone. */
    val googleKey: String = "",
)

/** The trip in progress, as saved between launches. */
data class SavedTrip(
    val itinerary: Itinerary,
    val destination: Place,
    val origin: Place?,
    val progress: Progress,
    val startedAt: Instant,
)

/**
 * Everything the tool keeps on the phone, as small JSON files in its own folder: places,
 * settings and the trip in progress. Nothing leaves the phone except the searches themselves.
 */
object DoorStore {
    private var dir: File? = null

    private val _settings = MutableStateFlow(Settings())
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    private val _home = MutableStateFlow<Place?>(null)
    val home: StateFlow<Place?> = _home.asStateFlow()

    private val _work = MutableStateFlow<Place?>(null)
    val work: StateFlow<Place?> = _work.asStateFlow()

    private val _recents = MutableStateFlow<List<Place>>(emptyList())
    val recents: StateFlow<List<Place>> = _recents.asStateFlow()

    /** Loads once per process; the files are small. */
    @Synchronized
    fun init(filesDir: File) {
        if (dir != null) return
        val d = File(filesDir, "door")
        d.mkdirs()
        dir = d
        Quota.init(d)
        read("places.json")?.let { o ->
            _home.value = o.obj("home")?.let(::place)
            _work.value = o.obj("work")?.let(::place)
            _recents.value = o.arr("recents")?.objects()?.mapNotNull(::place).orEmpty()
        }
        read("settings.json")?.let { o ->
            _settings.value = Settings(
                walkSpeed = WalkSpeed.entries.firstOrNull { it.name == o.str("walkSpeed") } ?: WalkSpeed.NORMAL,
                stepFree = o.bool("stepFree") ?: false,
                wakeBeforeStop = o.bool("wakeBeforeStop") ?: true,
                vibrate = o.bool("vibrate") ?: true,
                metric = o.bool("metric") ?: false,
                northUp = o.bool("northUp") ?: false,
                dark = o.bool("dark") ?: true,
                keepScreenOn = o.bool("keepScreenOn") ?: true,
                colorAccents = o.bool("colorAccents") ?: false,
                source = SourceKind.entries.firstOrNull { it.name == o.str("source") } ?: SourceKind.TRANSITOUS,
                googleKey = o.str("googleKey").orEmpty(),
            )
        }
    }

    fun updateSettings(change: (Settings) -> Settings) {
        val s = change(_settings.value)
        _settings.value = s
        write("settings.json", buildJsonObject {
            put("walkSpeed", s.walkSpeed.name)
            put("stepFree", s.stepFree)
            put("wakeBeforeStop", s.wakeBeforeStop)
            put("vibrate", s.vibrate)
            put("metric", s.metric)
            put("northUp", s.northUp)
            put("dark", s.dark)
            put("keepScreenOn", s.keepScreenOn)
            put("colorAccents", s.colorAccents)
            put("source", s.source.name)
            put("googleKey", s.googleKey)
        })
    }

    fun setHome(place: Place?) {
        _home.value = place
        savePlaces()
    }

    fun setWork(place: Place?) {
        _work.value = place
        savePlaces()
    }

    fun addRecent(place: Place) {
        val rest = _recents.value.filterNot { it.name == place.name && sameSpot(it.pos, place.pos) }
        _recents.value = (listOf(place) + rest).take(DoorConfig.RECENT_PLACES)
        savePlaces()
    }

    fun clearRecents() {
        _recents.value = emptyList()
        savePlaces()
    }

    fun saveTrip(trip: SavedTrip?) {
        if (trip == null) {
            dir?.let { File(it, "trip.json").delete() }
            return
        }
        val itinerary = parseJsonObject(trip.itinerary.raw) ?: return
        write("trip.json", buildJsonObject {
            put("itinerary", itinerary)
            put("destination", placeJson(trip.destination))
            trip.origin?.let { put("origin", placeJson(it)) }
            put("legIndex", trip.progress.legIndex)
            trip.progress.leftAt?.let { put("leftAt", it.toEpochMilli()) }
            put("startedAt", trip.startedAt.toEpochMilli())
        })
    }

    fun loadTrip(): SavedTrip? {
        val o = read("trip.json") ?: return null
        val saved = o.obj("itinerary") ?: return null
        val itinerary = (if (saved.bool("google") == true) GoogleParse.saved(saved) else Parse.itinerary(saved)) ?: return null
        val destination = o.obj("destination")?.let(::place) ?: return null
        return SavedTrip(
            itinerary = itinerary,
            destination = destination,
            origin = o.obj("origin")?.let(::place),
            progress = Progress(
                legIndex = (o.int("legIndex") ?: 0).coerceIn(0, itinerary.legs.size),
                leftAt = o.long("leftAt")?.let(Instant::ofEpochMilli),
            ),
            startedAt = Instant.ofEpochMilli(o.long("startedAt") ?: 0L),
        )
    }

    private fun savePlaces() {
        write("places.json", buildJsonObject {
            _home.value?.let { put("home", placeJson(it)) }
            _work.value?.let { put("work", placeJson(it)) }
            put("recents", buildJsonArray { _recents.value.forEach { add(placeJson(it)) } })
        })
    }

    private fun placeJson(p: Place): JsonObject = buildJsonObject {
        put("name", p.name)
        put("detail", p.detail)
        put("lat", p.pos.lat)
        put("lon", p.pos.lon)
        p.stopId?.let { put("stopId", it) }
    }

    private fun place(o: JsonObject): Place? {
        val name = o.str("name") ?: return null
        val lat = o.num("lat") ?: return null
        val lon = o.num("lon") ?: return null
        return Place(name, o.str("detail").orEmpty(), LatLon(lat, lon), o.str("stopId"))
    }

    private fun sameSpot(a: LatLon, b: LatLon) =
        kotlin.math.abs(a.lat - b.lat) < 0.0003 && kotlin.math.abs(a.lon - b.lon) < 0.0003

    private fun read(name: String): JsonObject? {
        val file = dir?.let { File(it, name) } ?: return null
        if (!file.exists()) return null
        return try {
            parseJsonObject(file.readText())
        } catch (e: IOException) {
            null
        }
    }

    private fun write(name: String, json: JsonObject) {
        val d = dir ?: return
        try {
            val tmp = File(d, "$name.tmp")
            tmp.writeText(json.toString())
            val target = File(d, name)
            if (!tmp.renameTo(target)) {
                target.delete()
                tmp.renameTo(target)
            }
        } catch (e: IOException) {
            // Settings still apply for this session.
        }
    }
}
