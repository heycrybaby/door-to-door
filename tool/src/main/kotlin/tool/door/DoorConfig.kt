package tool.door

/** Every tunable number in one place. Distances are meters, times are seconds unless named otherwise. */
object DoorConfig {
    const val APP_NAME = "DoorToDoor"
    const val VERSION = "0.3.10"

    /**
     * Where the people running Transitous and the OSM US map tiles can reach whoever runs this copy.
     * Both services ask every app to say who it is.
     */
    const val CONTACT_URL = "https://github.com/heycrybaby/door-to-door"
    const val USER_AGENT = "$APP_NAME/$VERSION (Light Phone III tool; +$CONTACT_URL)"

    // Routes and live times: Transitous, a free community-run service (MOTIS 2 API).
    const val TRANSITOUS_BASE = "https://api.transitous.org"
    const val TRANSITOUS_CREDIT = "Routes and live times: Transitous · transitous.org/sources"

    // Map: OpenStreetMap US vector tiles in the OpenMapTiles schema, zoom 0 to 14.
    const val TILE_URL = "https://tiles.openstreetmap.us/vector/openmaptiles/{z}/{x}/{y}.mvt"
    const val TILE_MAX_ZOOM = 14
    const val MAP_CREDIT = "Tiles by OSM US · © OpenStreetMap · © OpenMapTiles"

    // How often things refresh while the trip screen is on.
    const val LIVE_POLL_SECONDS = 30L
    const val LOCATION_POLL_MS = 1_000L
    const val LOCATION_LEASE_RENEW_SECONDS = 25L
    const val TICK_MS = 1_000L

    // Walking guidance.
    const val GOOD_ACCURACY = 50.0
    const val FRESH_FIX_SECONDS = 30L
    const val ARRIVE_STOP = 60.0
    const val ARRIVE_DESTINATION = 30.0
    const val OFF_ROUTE = 45.0
    const val OFF_ROUTE_FIXES = 3

    /** Readings in a row walking back along the route before "turn around". */
    const val WRONG_WAY_FIXES = 2

    /** How far ahead the pointer may be drawn between GPS readings, at your walking speed. */
    const val PREDICT_MAX_SECONDS = 7.0

    /** The walking map's lean, like Google's navigation view. */
    const val MAP_TILT_DEGREES = 30f

    /** Plans made from your last known spot are redone if GPS finds you farther away than this. */
    const val REPLAN_DISTANCE = 150.0

    /** A first rough position is shown, with its circle, if it's at least this good. */
    const val ROUGH_ACCURACY = 300.0
    const val MISSED_DISTANCE = 150.0
    const val MISSED_GRACE_SECONDS = 30L
    const val TURN_CUE_DISTANCE = 30.0
    const val DEFAULT_WALK_SPEED = 1.25

    // Getting on: the ride is the first train to leave once you're on the platform.
    /** From the street to the platform. */
    const val STATION_ENTRY_SECONDS = 40L
    /** GPS last seen this close to the station, then gone quiet: you've gone down into it. */
    const val STATION_ENTRY_RADIUS = 120.0
    const val STATION_ENTRY_QUIET_SECONDS = 20L
    /** Before you've been seen leaving, that last fix must be this much nearer the station than the start. */
    const val NEARER_THE_STATION = 30.0

    // Telling a trip that's under way from one that was started and never taken.
    /**
     * Two positions in a row at least this good and this far from the start (and three times
     * their error) mean you've set off. Indoors GPS can wander a block or so without you moving.
     */
    const val SET_OFF_ACCURACY = 100.0
    const val SET_OFF_DISTANCE = 200.0
    /** First sight of you this far off the walk you were on, once you should be past it: you went with the screen off. */
    const val CATCH_UP_DISTANCE = 250.0
    /** With no departures known, the next train is guessed to come this long after the last. */
    const val NEXT_TRAIN_GUESS_SECONDS = 240L
    /** "Not on it" is offered this long after your train leaves; "On it" this long after one leaves. */
    const val NOT_ON_IT_SECONDS = 180L
    const val ON_IT_SECONDS = 180L

    // On board: the subway's own live feed (CBTC and track circuits) places the train.
    const val TRAIN_POLL_SECONDS = 15L
    const val TRAIN_FEED_CACHE_SECONDS = 10L
    /** Older than this, the feed reading isn't used and the timetable takes over. */
    const val TRAIN_FEED_FRESH_SECONDS = 75L
    /** The shortest time between two stops the train is assumed to take. */
    const val MIN_HOP_SECONDS = 30L
    /** GPS on board is only believed when it's this good, this recent, and on the line. */
    const val RIDE_GPS_ACCURACY = 30.0
    const val RIDE_GPS_SECONDS = 10L
    const val RIDE_GPS_OFF_LINE = 60.0

    // The wake-up alert before your stop.
    const val WAKE_LEAD_SECONDS = 90L
    const val WAKE_MIN_AHEAD_SECONDS = 45L
    const val WAKE_RESCHEDULE_SECONDS = 30L

    // Transitous asks apps to go easy on route searches.
    const val MIN_SECONDS_BETWEEN_AUTO_REROUTES = 90L
    const val MAX_PLANS_PER_DAY = 60

    /** After Transitous says "too many requests", ask nothing for this long. */
    const val BUSY_PAUSE_SECONDS = 120L

    // Google, on the rider's own key. Daily caps keep a month inside Google's free amounts:
    // 10,000 route requests, 5,000 place searches and 100,000 map tiles.
    const val GOOGLE_ROUTES_PER_DAY = 300
    const val GOOGLE_SEARCHES_PER_DAY = 100
    const val GOOGLE_TILES_PER_DAY = 3_000
    const val GOOGLE_PHOTOS_PER_DAY = 30

    /** Courtesy cap on OpenStreetMap place lookups (searches and taps on the map). */
    const val OSM_LOOKUPS_PER_DAY = 300

    /** Searches first look through the map's own places this far around (meters), for instant results. */
    const val TILE_SEARCH_RADIUS = 800.0

    /** A search over a wide map looks through the map's own places only this far from its middle. */
    const val TILE_SEARCH_MAX_RADIUS = 1_200.0

    /** How long a search waits for the map tiles under it before showing what it has. */
    const val TILE_SEARCH_WAIT_MS = 2_500L

    /** How far from a result pin (dp) a tap still picks it. Pins are about 22 dp across. */
    const val PIN_REACH_DP = 44f

    /** Google has no live train feed here: re-ask about the next ride at most this often. */
    const val GOOGLE_REFRESH_SECONDS = 90L

    const val GOOGLE_CREDIT = "Routes and places: Google Maps"

    const val RECENT_PLACES = 6
}
