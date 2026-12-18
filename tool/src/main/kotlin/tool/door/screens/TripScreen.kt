package tool.door.screens

import android.Manifest
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightVibrationUsage
import com.thelightphone.sdk.LightVibrationWaveform
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.VibrationAmplitude
import com.thelightphone.sdk.rememberPermissionRequestLauncher
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightFullscreenModal
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIconConfiguration
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import java.time.Duration
import java.time.ZoneId
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import tool.door.DoorConfig
import tool.door.DoorAlerts
import tool.door.api.SourceKind
import tool.door.location.LocationFeed
import tool.door.map.TileStore
import tool.door.store.DoorStore
import tool.door.store.Settings
import tool.door.text.Words
import tool.door.trip.Cue
import tool.door.trip.Engine
import tool.door.trip.Phase
import tool.door.trip.RideView
import tool.door.trip.TripScene
import tool.door.trip.TripSession
import tool.door.trip.TripState
import tool.door.trip.Views
import tool.door.trip.WaitView
import tool.door.trip.WalkView
import tool.door.ui.DoorTheme
import tool.door.ui.DoorViewModel
import tool.door.ui.DoorScreen
import tool.door.ui.SectionLabel
import tool.door.ui.TwoLineRow
import tool.door.ui.WheelScroll
import tool.door.ui.barText
import tool.door.ui.map.LiveMap
import tool.door.ui.map.MapState
import tool.door.ui.modeIcon
import tool.door.ui.turnIcon

class TripViewModel : DoorViewModel<Unit>() {
    val trip = TripSession.state
    val settings = DoorStore.settings

    /** The map, or the same guidance as a list (handy underground, where the map can only guess). */
    private val _showList = MutableStateFlow(false)
    val showList: StateFlow<Boolean> = _showList.asStateFlow()

    /** END asks once more before it throws the trip away. */
    private val _confirmEnd = MutableStateFlow(false)
    val confirmEnd: StateFlow<Boolean> = _confirmEnd.asStateFlow()
    private var confirmJob: Job? = null

    val mapState = MapState(initialZoom = 17.0)

    /** The map keeps its last direction when there's nothing to turn it by. */
    var lastBearing = 0.0

    /** Each permission is asked for once per visit, so a "no" doesn't nag. */
    var askedLocation = false
    var askedNotifications = false

    /** Counts returns to this screen (from LightOS's permission prompt, too). */
    private val _shown = MutableStateFlow(0)
    val shown: StateFlow<Int> = _shown.asStateFlow()

    override val usesWheelClick: Boolean = true

    init {
        viewModelScope.launch { wheelClick.collect { toggleList() } }
    }

    fun toggleList() {
        _showList.value = !_showList.value
    }

    fun onShown() {
        _shown.value++
    }

    /** True when the trip should end now. */
    fun end(): Boolean {
        if (_confirmEnd.value) return true
        _confirmEnd.value = true
        confirmJob?.cancel()
        confirmJob = viewModelScope.launch {
            delay(3_000)
            _confirmEnd.value = false
        }
        return false
    }
}

/**
 * The trip, live: a sat-nav map that turns with you on foot and follows your train underground,
 * the next instruction, live times, a buzz at each turn and before your stop.
 */
class TripScreen(activity: SealedLightActivity) : DoorScreen<Unit, TripViewModel>(activity) {
    override val viewModelClass: Class<TripViewModel> get() = TripViewModel::class.java

    override fun createViewModel() = TripViewModel()

    override fun willShow() {
        super.willShow()
        TripSession.notifications = lightContext.notifications
        TripSession.follow()
        viewModel.onShown()
    }

    override fun willHide() {
        TripSession.stopFollowing()
    }

    override fun onAppPause() {
        super.onAppPause()
        // Screen off or another tool: stop GPS and polling. The wake-up alert stays scheduled.
        TripSession.stopFollowing()
    }

    private fun buzz(cue: Cue) {
        val on = VibrationAmplitude(255)
        val off = VibrationAmplitude(0)
        val (durations, amplitudes) = when (cue) {
            Cue.TURN -> listOf(120, 120, 120) to listOf(on, off, on)
            Cue.NEXT_STOP -> listOf(400, 150, 400, 150, 400) to listOf(on, off, on, off, on)
            Cue.ARRIVED -> listOf(150, 100, 150, 100, 400) to listOf(on, off, on, off, on)
            Cue.REROUTED -> listOf(200) to listOf(on)
            Cue.MISSED -> listOf(600, 200, 600) to listOf(on, off, on)
        }
        runCatching {
            lightActivity.vibrator.vibrate(
                LightVibrationWaveform(durations.map { it.milliseconds }, amplitudes),
                LightVibrationUsage.Alarm,
            )
        }
    }

    @Composable
    override fun Content() {
        val state by viewModel.trip.collectAsState()
        val settings by viewModel.settings.collectAsState()
        val alert by DoorAlerts.received.collectAsState()
        val showList by viewModel.showList.collectAsState()
        val confirmEnd by viewModel.confirmEnd.collectAsState()
        val shown by viewModel.shown.collectAsState()
        val locationStatus by LocationFeed.status.collectAsState()
        val tileTrouble by TileStore.trouble.collectAsState()
        val locationLauncher = rememberPermissionRequestLauncher(Manifest.permission.ACCESS_FINE_LOCATION)
        val notificationLauncher = rememberPermissionRequestLauncher(Manifest.permission.POST_NOTIFICATIONS)
        val notifications = lightContext.notifications

        LaunchedEffect(Unit) {
            TripSession.cues.collect { cue -> if (DoorStore.settings.value.vibrate) buzz(cue) }
        }
        // Location first, then notifications for the wake-up alert, one prompt at a time.
        LaunchedEffect(shown, locationStatus, locationLauncher, notificationLauncher) {
            delay(400)
            if (locationStatus == LocationFeed.Status.NO_PERMISSION) {
                if (!viewModel.askedLocation && locationLauncher != null) {
                    viewModel.askedLocation = true
                    locationLauncher.launch()
                }
                return@LaunchedEffect
            }
            if (DoorStore.settings.value.wakeBeforeStop && !viewModel.askedNotifications &&
                notificationLauncher != null && !notifications.canPostNotifications()
            ) {
                viewModel.askedNotifications = true
                notificationLauncher.launch()
            }
        }

        val s = state
        val engine = TripSession.engine()
        if (s == null || engine == null) {
            // The trip ended (END, DONE, or it expired): back to Home.
            LaunchedEffect(Unit) { goBack() }
            DoorTheme {}
            return
        }

        val phase = engine.phase(s.progress, s.now)
        LaunchedEffect(phase) {
            viewModel.mapState.zoom = TripScene.zoomFor(phase)
            viewModel.mapState.following = true
        }
        val zone = ZoneId.systemDefault()
        val walk = if (phase == Phase.WALK) Views.walk(engine, s.progress, s.now, s.fix, s.destination.name) else null
        val wait = if (phase == Phase.WAIT) Views.wait(engine, s.progress, s.departures) else null
        val ride = if (phase == Phase.RIDE) Views.ride(engine, s.progress, s.now, s.train) else null
        // Google's map comes as pictures with the names painted in, so to turn it the tool asks for
        // it without names and draws its own, upright. If those can't load, it's north up again.
        val google = s.itinerary.source == SourceKind.GOOGLE
        val scene = TripScene.build(s, engine, settings.northUp || (google && tileTrouble), viewModel.lastBearing)
        SideEffect { viewModel.lastBearing = scene.target.bearing }
        val scroll = rememberScrollState()
        if (showList) WheelScroll(viewModel.wheel, scroll)

        DoorTheme {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (settings.keepScreenOn && phase != Phase.ARRIVED) Modifier.keepScreenOn() else Modifier),
            ) {
                LightTopBar(
                    leftButton = LightBarButton.LightIcon(LightIcons.BACK, onClick = { goBack() }, contentDescription = "Back"),
                    center = LightTopBarCenter.TwoLineDetail(arriveLine(s, walk, zone), statusLine(s, phase)),
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp())) {
                        when (phase) {
                            Phase.WALK -> walk?.let { WalkPanel(it, settings) }
                            Phase.WAIT -> wait?.let { WaitPanel(it, s, zone) }
                            Phase.RIDE -> ride?.let { RidePanel(it, zone) }
                            Phase.ARRIVED -> ArrivedPanel(s, zone)
                        }
                    }
                    if (showList) {
                        LightScrollView(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(start = 1f.gridUnitsAsDp()),
                            scrollState = scroll,
                        ) {
                            DetailList(s, engine, phase, wait, ride, settings, zone)
                        }
                    } else {
                        LiveMap(
                            target = scene.target,
                            routes = scene.routes,
                            markers = scene.markers,
                            state = viewModel.mapState,
                            google = google,
                            ownNames = google && !settings.northUp,
                            wheel = viewModel.wheel,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                        ) {
                            noticeFor(s, locationStatus, walk, ride, settings.wakeBeforeStop && notifications.canPostNotifications())?.let { notice ->
                                LightText(
                                    text = notice,
                                    variant = LightTextVariant.Fine,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .align(Alignment.TopStart)
                                        .padding(0.5f.gridUnitsAsDp())
                                        .background(LightThemeTokens.colors.background)
                                        .padding(horizontal = 0.4f.gridUnitsAsDp(), vertical = 0.2f.gridUnitsAsDp()),
                                )
                            }
                        }
                    }
                    footer(s, phase, walk, wait, ride, settings, zone)?.let { line ->
                        LightText(
                            text = line,
                            variant = LightTextVariant.Fine,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.4f.gridUnitsAsDp()),
                        )
                    }
                }
                val end = barText(if (confirmEnd) "END?" else "END") {
                    if (viewModel.end()) TripSession.end()
                }
                val toggle = barText(if (showList) "MAP" else "LIST") { viewModel.toggleList() }
                // Just after a train leaves: say whether you're on it, since the tool can't see that.
                val boarding = s.itinerary.legs.getOrNull(s.progress.legIndex)
                val justDeparted = phase == Phase.RIDE && boarding != null &&
                    Duration.between(boarding.departs, s.now).seconds < DoorConfig.NOT_ON_IT_SECONDS
                val justLeft = if (phase == Phase.WAIT) TripSession.justLeft(s) else null
                LightBottomBar(
                    items = when (phase) {
                        Phase.ARRIVED -> listOf(barText("DONE") { TripSession.end() })
                        Phase.WAIT -> listOf(
                            end,
                            toggle,
                            if (justLeft != null) {
                                barText("ON IT") { TripSession.onIt() }
                            } else {
                                barText("MISSED", enabled = !s.rerouting) { TripSession.missedIt() }
                            },
                        )
                        else -> listOf(
                            end,
                            toggle,
                            when {
                                justDeparted -> barText("NOT ON IT") { TripSession.notOnIt() }
                                // No GPS to see you go: say so, and the timetable runs from then.
                                walk?.waiting == true -> barText("ON MY WAY") { TripSession.onMyWay() }
                                else -> barText("REROUTE", enabled = !s.rerouting) { TripSession.reroute() }
                            },
                        )
                    },
                )
            }
            alert?.let { shownAlert ->
                LightFullscreenModal(
                    message = listOf(shownAlert.title, shownAlert.text).filter { it.isNotBlank() }.joinToString("\n"),
                    onClose = { DoorAlerts.dismiss() },
                )
            }
        }
    }

    private fun arriveLine(s: TripState, walk: WalkView?, zone: ZoneId): String {
        // On the last walk the arrival moves with you; before that the timetable sets it.
        val eta = if (walk != null && walk.isFinal) s.now.plusSeconds(walk.remainingSeconds) else s.itinerary.end
        return "ARRIVE ${Words.clock(eta, zone)}"
    }

    private fun statusLine(s: TripState, phase: Phase): String {
        if (s.rerouting) return "Finding a new route…"
        if (phase == Phase.ARRIVED) return "Arrived"
        val last = s.itinerary.transitLegs.lastOrNull() ?: return "Walking"
        val scheduled = last.to.scheduledArrival ?: last.scheduledEnd
        val live = last.to.liveArrival || last.realTime
        val late = Duration.between(scheduled, last.arrives).seconds
        return when {
            live -> Words.delay(late)
            s.itinerary.source == SourceKind.GOOGLE -> "Times from Google"
            else -> "Scheduled times"
        }
    }

    private fun noticeFor(
        s: TripState,
        location: LocationFeed.Status,
        walk: WalkView?,
        ride: RideView?,
        wakes: Boolean,
    ): String? {
        s.notice?.let { return it }
        val waiting = walk?.waiting == true
        return when {
            location == LocationFeed.Status.NO_PERMISSION ->
                if (waiting) "Location is off: tap ON MY WAY as you leave." else "Location is off: following the timetable."
            location == LocationFeed.Status.UNAVAILABLE ->
                if (waiting) "No GPS from LightOS: tap ON MY WAY as you leave." else "LightOS isn't sharing GPS with this tool: following the timetable."
            walk?.offRoute == true -> "Off the route."
            // The plan had you at the stop by now, but nothing shows you've gone.
            waiting && walk?.overdue == true -> "No sign you've left yet."
            walk?.estimated == true && location == LocationFeed.Status.SEARCHING -> "Looking for GPS…"
            s.liveTrouble -> "No connection: times may be out of date."
            // Riding: say it's safe to put the phone away.
            ride != null && wakes && ride.stopsLeft > 1 -> "Your screen wakes before ${Words.shortStop(ride.leg.to.name)}"
            else -> null
        }
    }

    /**
     * The instruction strip above the map, kept to two lines so the map gets most of the screen:
     * a big icon, the headline, and one line of detail.
     */
    @Composable
    private fun Panel(icon: LightIconConfiguration, headline: String, detail: String?) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(1f.gridUnitsAsDp()),
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 0.25f.gridUnitsAsDp(), bottom = 0.25f.gridUnitsAsDp()),
        ) {
            LightIcon(icon, size = 2.8f, contentDescription = null)
            Column(modifier = Modifier.weight(1f)) {
                LightText(text = headline, variant = LightTextVariant.Heading, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!detail.isNullOrBlank()) {
                    LightText(text = detail, variant = LightTextVariant.Fine, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }

    @Composable
    private fun WalkPanel(v: WalkView, settings: Settings) {
        val distance = v.distanceToManeuver
        Panel(
            icon = turnIcon(v.maneuver.turn),
            // Without GPS there's no honest distance to the turn: say how long the walk is instead.
            headline = if (distance != null) Words.distance(distance, settings.metric) else "${Words.duration(v.remainingSeconds)} walk",
            detail = v.maneuver.text,
        )
    }

    @Composable
    private fun WaitPanel(v: WaitView, s: TripState, zone: ZoneId) {
        val live = when {
            v.leg.cancelled -> "cancelled"
            !v.live -> "scheduled"
            v.delaySeconds >= 60 -> "live, ${Words.delay(v.delaySeconds).lowercase()}"
            else -> "live"
        }
        val track = v.leg.from.track?.let { " · track $it" } ?: ""
        Panel(
            icon = modeIcon(v.leg.mode),
            headline = Words.countdown(s.now, v.departs).let { c ->
                if (c == "now") "${Words.line(v.leg)} due now" else "${Words.line(v.leg)} in $c"
            },
            detail = "${Words.lineToward(v.leg)} · ${Words.clock(v.departs, zone)} ($live)$track",
        )
    }

    @Composable
    private fun RidePanel(v: RideView, zone: ZoneId) {
        val stop = Words.shortStop(v.leg.to.name)
        if (v.estimated) {
            // Google counts the stops but doesn't name them: the count goes by the clock.
            Panel(
                icon = modeIcon(v.leg.mode),
                headline = if (v.stopsLeft <= 1) "Get off soon: $stop" else "About ${Words.stops(v.stopsLeft)} to $stop",
                detail = "Arrives ${Words.clock(v.arrives, zone)}",
            )
            return
        }
        val where = when {
            v.stopsLeft <= 1 -> "Get off at the next stop"
            v.atStop != null -> "At ${Words.shortStop(v.atStop.name)}"
            v.lastLeft != null -> "Just left ${Words.shortStop(v.lastLeft.name)} · next ${Words.shortStop(v.nextStop.name)}"
            else -> "Next: ${Words.shortStop(v.nextStop.name)}"
        }
        Panel(
            icon = modeIcon(v.leg.mode),
            headline = if (v.stopsLeft <= 1) "Next stop: $stop" else "${Words.stops(v.stopsLeft)} to $stop",
            detail = where,
        )
    }

    @Composable
    private fun ArrivedPanel(s: TripState, zone: ZoneId) {
        val at = s.itinerary.end.coerceAtMost(s.now)
        val took = Duration.between(s.startedAt, at).seconds.coerceAtLeast(60)
        Panel(
            icon = LightIcons.DIRECTIONS_ARRIVAL,
            headline = "You're here",
            detail = "${s.destination.name} · ${Words.clock(at, zone)} · ${Words.duration(took)} door to door",
        )
    }

    /** One line under the map: what comes after this part. */
    private fun footer(
        s: TripState,
        phase: Phase,
        walk: WalkView?,
        wait: WaitView?,
        ride: RideView?,
        settings: Settings,
        zone: ZoneId,
    ): String? {
        val i = s.progress.legIndex
        val then = Words.after(s.itinerary, i, s.destination.name, zone)
        return when (phase) {
            Phase.WALK -> {
                val v = walk ?: return null
                val c = v.connection
                if (c != null) {
                    // Round the spare time down and the shortfall up: better to hurry for nothing.
                    val catchIt = when {
                        !c.departs.isAfter(s.now) -> "gone"
                        c.slackSeconds >= 60 -> "${c.slackSeconds / 60} min to spare"
                        c.slackSeconds >= 0 -> "just in time"
                        else -> "hurry, ${(-c.slackSeconds + 59) / 60} min short"
                    }
                    val live = if (c.live) "" else " (scheduled)"
                    "${Words.lineToward(c.leg)} · ${Words.clock(c.departs, zone)}$live · $catchIt"
                } else {
                    "${v.targetName} · ${Words.distance(v.remainingMeters, settings.metric)} · ${Words.duration(v.remainingSeconds)}"
                }
            }
            Phase.WAIT -> {
                val v = wait ?: return null
                val more = v.following.joinToString(", ") { Words.countdown(s.now, it) }
                if (more.isNotEmpty()) {
                    "Next ${Words.line(v.leg)} in $more · ride ${Words.stops(v.rideStops)} to ${Words.shortStop(v.leg.to.name)}"
                } else {
                    "Ride ${Words.stops(v.rideStops)} to ${Words.shortStop(v.leg.to.name)}" + (then?.let { " · ${it.replaceFirstChar { c -> c.lowercase() }}" } ?: "")
                }
            }
            Phase.RIDE -> {
                val v = ride ?: return null
                then ?: "Arrives ${Words.clock(v.arrives, zone)}"
            }
            Phase.ARRIVED -> null
        }
    }

    /** The list view: every turn or stop left in this part, then the rest of the trip. */
    @Composable
    private fun DetailList(
        s: TripState,
        engine: Engine,
        phase: Phase,
        wait: WaitView?,
        ride: RideView?,
        settings: Settings,
        zone: ZoneId,
    ) {
        when (phase) {
            Phase.WALK -> {
                SectionLabel("Directions")
                Views.walkSteps(engine, s.progress, s.now, s.fix, s.destination.name).forEach { (m, distance) ->
                    TwoLineRow(
                        title = m.text,
                        subtitle = distance?.let { Words.distance(it, settings.metric) },
                        icon = turnIcon(m.turn),
                        onClick = null,
                    )
                }
            }
            Phase.WAIT -> wait?.let { v ->
                SectionLabel("Stops")
                v.leg.callingAt.drop(1).forEach { stop ->
                    TwoLineRow(
                        title = Words.shortStop(stop.name),
                        subtitle = (stop.arrival ?: stop.scheduledArrival)?.let { Words.clock(it, zone) },
                        onClick = null,
                        highlighted = stop === v.leg.to,
                    )
                }
            }
            Phase.RIDE -> ride?.let { v ->
                SectionLabel("Stops")
                v.upcoming.forEach { stop ->
                    val last = stop === v.upcoming.last()
                    TwoLineRow(
                        title = Words.shortStop(stop.name),
                        subtitle = listOfNotNull(
                            (stop.arrival ?: stop.scheduledArrival)?.let { Words.clock(it, zone) },
                            if (last) "GET OFF" else null,
                        ).joinToString(" · "),
                        onClick = null,
                        highlighted = last,
                    )
                }
            }
            Phase.ARRIVED -> Unit
        }
        SectionLabel("Whole trip")
        LegRows(s.itinerary, s.destination.name, zone, current = s.progress.legIndex)
        Spacer(modifier = Modifier.height(1f.gridUnitsAsDp()))
    }
}
