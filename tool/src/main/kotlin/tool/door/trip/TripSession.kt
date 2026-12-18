package tool.door.trip

import com.thelightphone.sdk.LightNotifications
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import tool.door.DoorAlerts
import tool.door.DoorConfig
import tool.door.api.Departure
import tool.door.api.Leg
import tool.door.api.MtaSubway
import tool.door.api.Itinerary
import tool.door.api.PlanRequest
import tool.door.api.PlanResult
import tool.door.api.Google
import tool.door.api.SourceKind
import tool.door.api.Sources
import tool.door.api.Transitous
import tool.door.api.RouteException
import tool.door.geo.Geo
import tool.door.location.LocationFeed
import tool.door.store.DoorStore
import tool.door.store.Place
import tool.door.store.SavedTrip
import tool.door.text.Words

/** Something worth a buzz. */
enum class Cue { TURN, NEXT_STOP, ARRIVED, REROUTED, MISSED }

/** Everything the trip screen shows, in one snapshot. */
data class TripState(
    val itinerary: Itinerary,
    val destination: Place,
    val origin: Place?,
    val startedAt: Instant,
    val progress: Progress,
    val now: Instant,
    val fix: Fix?,
    /** Live departures at the stop of the next ride, for "next G in 10 min". */
    val departures: List<Departure> = emptyList(),
    val rerouting: Boolean = false,
    /** A short message, e.g. "New route found", shown for a few seconds. */
    val notice: String? = null,
    val noticeAt: Instant? = null,
    /** The last live update failed; times shown may be old. */
    val liveTrouble: Boolean = false,
    val lastLiveUpdate: Instant? = null,
    /** Speed and direction from your recent positions: the stand-in for a compass. */
    val motion: MotionReading? = null,
    /** On the NYC subway: the train you're on, from the subway's own live feed. */
    val train: TrainLive? = null,
)

/**
 * The trip in progress. Lives for the whole process so it outlasts screens. While the trip screen
 * is showing ([follow]) it reads GPS, ticks every second and refreshes live times; when the
 * screen goes away it stops all of that and leaves only the wake-up alert scheduled.
 */
object TripSession {
    const val WAKE_ALERT_ID = "door-next-stop"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow<TripState?>(null)
    val state: StateFlow<TripState?> = _state.asStateFlow()

    private val _cues = MutableSharedFlow<Cue>(extraBufferCapacity = 8)
    val cues: SharedFlow<Cue> = _cues.asSharedFlow()

    private var engine: Engine? = null
    private var generation = 0
    private var following: Job? = null
    private var restored = false
    private var lastAutoReroute: Instant? = null
    private var wakeAt: Instant? = null
    private var wakeLeg = -1
    private var cuedTurn: String? = null
    private val motion = Motion()
    private var wrongWayFixes = 0
    private var wrongWayWarnedAt: Instant? = null
    private var cuedStopLeg = -1
    /** Trains not to follow: let go by, or not stopping where you get off. */
    private val skipped = HashSet<String>()

    /** Set by the trip screen; scheduling alerts needs it. */
    var notifications: LightNotifications? = null

    fun engine(): Engine? = engine

    /** Picks up a trip saved before the tool was closed, unless it ended hours ago. */
    fun restore() {
        if (restored) return
        restored = true
        val saved = DoorStore.loadTrip() ?: return
        if (saved.itinerary.end.isBefore(Instant.now().minus(Duration.ofHours(2)))) {
            DoorStore.saveTrip(null)
            return
        }
        install(saved.itinerary, saved.destination, saved.origin, saved.progress, saved.startedAt)
    }

    fun start(itinerary: Itinerary, destination: Place, origin: Place?) {
        cancelWake()
        install(itinerary, destination, origin, atStart(itinerary), Instant.now())
        DoorStore.addRecent(destination)
        persist()
        step(null)
    }

    /** A trip that starts at a stop starts on its platform. */
    private fun atStart(itinerary: Itinerary): Progress =
        Progress(readyAt = Instant.now().takeIf { itinerary.legs.firstOrNull()?.isTransit == true })

    private fun install(itinerary: Itinerary, destination: Place, origin: Place?, progress: Progress, startedAt: Instant) {
        generation++
        skipped.clear()
        // A new route has its own stops: the next step schedules its wake-up alert afresh.
        cancelWake()
        lastGoogleRefresh = null
        engine = Engine(itinerary)
        cuedTurn = null
        motion.reset()
        wrongWayFixes = 0
        wrongWayWarnedAt = null
        cuedStopLeg = -1
        _state.value = TripState(
            itinerary = itinerary,
            destination = destination,
            origin = origin,
            startedAt = startedAt,
            progress = progress,
            now = Instant.now(),
            fix = LocationFeed.fix.value,
        )
    }

    fun end() {
        cancelWake()
        DoorAlerts.dismiss()
        generation++
        engine = null
        _state.value = null
        DoorStore.saveTrip(null)
    }

    /** The trip screen is on: follow GPS, the clock and live times. */
    fun follow() {
        if (following?.isActive == true) {
            // Back from the permission prompt, perhaps: start GPS if it couldn't before.
            LocationFeed.retry()
            return
        }
        LocationFeed.acquire()
        following = scope.launch {
            launch { LocationFeed.fix.collect { if (it != null) step(it) } }
            launch {
                while (isActive) {
                    step(null)
                    delay(DoorConfig.TICK_MS)
                }
            }
            launch {
                while (isActive) {
                    refreshLive()
                    delay(DoorConfig.LIVE_POLL_SECONDS * 1000)
                }
            }
            launch {
                while (isActive) {
                    refreshTrain()
                    delay(DoorConfig.TRAIN_POLL_SECONDS * 1000)
                }
            }
        }
    }

    /** The trip screen went away: stop polling. The wake-up alert stays. */
    fun stopFollowing() {
        val job = following ?: return
        job.cancel()
        following = null
        LocationFeed.release()
    }

    private fun step(newFix: Fix?) {
        val s = _state.value ?: return
        val e = engine ?: return
        val now = Instant.now()
        val fix = newFix ?: s.fix
        val (progress, events) = e.advance(s.progress, now, fix)
        val notice = s.notice.takeIf { s.noticeAt != null && Duration.between(s.noticeAt, now).seconds < 8 }
        val moved = newFix?.let { e.usable(it, now) }?.let { motion.add(it) }
        val next = s.copy(
            progress = progress,
            now = now,
            fix = fix,
            notice = notice,
            noticeAt = if (notice == null) null else s.noticeAt,
            motion = motion.reading(),
            train = s.train.takeIf { progress.legIndex == s.progress.legIndex },
        )
        _state.value = next
        // Seen leaving: keep that through a restart, or the trip would wait for a sign again.
        if (progress.leftAt != s.progress.leftAt && progress.legIndex == s.progress.legIndex) persist()
        if (progress.legIndex != s.progress.legIndex) {
            persist()
            scope.launch { refreshLive() }
            // Off the train (or past it): LightOS can stop bringing the tool back for that stop.
            if (DoorAlerts.received.value != null) DoorAlerts.dismiss()
        }
        for (event in events) {
            when (event) {
                TripEvent.OffRoute -> autoReroute("Off the route. Finding a new one…")
                is TripEvent.MissedConnection -> {
                    _cues.tryEmit(Cue.MISSED)
                    val leg = next.itinerary.legs.getOrNull(event.transitLegIndex)
                    autoReroute(if (leg != null) "You'll miss the ${Words.line(leg)}. Finding another way…" else "Finding another way…")
                }
                TripEvent.Arrived -> {
                    _cues.tryEmit(Cue.ARRIVED)
                    cancelWake()
                }
                is TripEvent.LegStarted -> Unit
            }
        }
        cue(next, e)
        if (moved != null && events.isEmpty()) checkDirection(next, e)
        updateWake(next)
    }

    /**
     * Without a compass, the first sign of facing the wrong way is walking the wrong way. A few
     * readings in a row heading back along the route get a buzz and "turn around", at most every
     * 30 seconds.
     */
    private fun checkDirection(s: TripState, e: Engine) {
        if (e.phase(s.progress, s.now) != Phase.WALK || !s.progress.onRoute) {
            wrongWayFixes = 0
            return
        }
        val m = s.motion ?: return
        val course = m.freshCourse(s.now)
        if (!m.moving || course == null) return
        val route = e.route(s.progress.legIndex)
        val along = s.progress.walkAlong
        if (route.length - along < 25.0) return
        val ahead = route.bearingAt(along) ?: return
        val off = kotlin.math.abs(Geo.turn(ahead, course))
        if (off > 120.0) wrongWayFixes++ else if (off < 60.0) wrongWayFixes = 0
        val quiet = wrongWayWarnedAt?.let { Duration.between(it, s.now).seconds < 30 } ?: false
        if (wrongWayFixes >= DoorConfig.WRONG_WAY_FIXES && !quiet) {
            wrongWayFixes = 0
            wrongWayWarnedAt = s.now
            _state.value = _state.value?.copy(notice = "Wrong way: turn around.", noticeAt = s.now)
            _cues.tryEmit(Cue.TURN)
        }
    }

    private fun cue(s: TripState, e: Engine) {
        when (e.phase(s.progress, s.now)) {
            Phase.WALK -> {
                val walk = Views.walk(e, s.progress, s.now, s.fix, s.destination.name) ?: return
                val d = walk.distanceToManeuver ?: return
                if (walk.estimated || d > DoorConfig.TURN_CUE_DISTANCE || walk.maneuver.turn == Turn.DEPART) return
                val key = "${walk.legIndex}:${(walk.along + d).toLong() / 10}"
                if (key != cuedTurn) {
                    cuedTurn = key
                    _cues.tryEmit(Cue.TURN)
                }
            }
            Phase.RIDE -> {
                val ride = Views.ride(e, s.progress, s.now, s.train) ?: return
                if (ride.stopsLeft == 1 && cuedStopLeg != s.progress.legIndex) {
                    cuedStopLeg = s.progress.legIndex
                    _cues.tryEmit(Cue.NEXT_STOP)
                }
            }
            else -> Unit
        }
    }

    /**
     * Keeps one alert scheduled for just before the stop the rider gets off at: the current ride,
     * or the next one while still walking, so it fires even if the screen goes off on the way.
     */
    private fun updateWake(s: TripState) {
        val n = notifications ?: return
        if (!DoorStore.settings.value.wakeBeforeStop) {
            if (wakeLeg != -1) cancelWake()
            return
        }
        val legs = s.itinerary.legs
        val i = (s.progress.legIndex until legs.size).firstOrNull { legs[it].isTransit }
        if (i == null) {
            if (wakeLeg != -1) cancelWake()
            return
        }
        val leg = legs[i]
        val trigger = maxOf(leg.arrives.minusSeconds(DoorConfig.WAKE_LEAD_SECONDS), leg.departs.plusSeconds(20))
        if (!trigger.isAfter(s.now.plusSeconds(10))) return
        val previous = wakeAt
        // This ride's alert already went off: one wake-up per stop, even if the train runs late.
        if (wakeLeg == i && previous != null && !previous.isAfter(s.now)) return
        if (wakeLeg == i && previous != null &&
            kotlin.math.abs(Duration.between(previous, trigger).seconds) < DoorConfig.WAKE_RESCHEDULE_SECONDS
        ) return
        val zone = ZoneId.systemDefault()
        val then = Words.after(s.itinerary, i, s.destination.name, zone) ?: "That's your stop."
        runCatching {
            n.schedule(WAKE_ALERT_ID, trigger.toEpochMilli(), "Next stop: ${leg.to.name}", "Get off there. $then")
        }.onSuccess {
            wakeAt = trigger
            wakeLeg = i
        }
    }

    private fun cancelWake() {
        notifications?.let { n -> runCatching { n.cancel(WAKE_ALERT_ID) } }
        wakeAt = null
        wakeLeg = -1
    }

    private fun autoReroute(reason: String) {
        val now = Instant.now()
        val last = lastAutoReroute
        if (last != null && Duration.between(last, now).seconds < DoorConfig.MIN_SECONDS_BETWEEN_AUTO_REROUTES) return
        val source = _state.value?.itinerary?.source ?: SourceKind.TRANSITOUS
        if (Sources.of(source).plansLeftToday <= 5) return
        lastAutoReroute = now
        reroute(reason)
    }

    /** "I missed it": plan again from the stop the rider is waiting at. */
    fun missedIt() = reroute("Finding the next way there…")

    /** ON MY WAY: the tool couldn't see the rider leave, so the timetable runs from now. */
    fun onMyWay() {
        val s = _state.value ?: return
        if (s.progress.leftAt != null) return
        val now = Instant.now()
        _state.value = s.copy(
            progress = s.progress.copy(leftAt = now),
            notice = "OK, going by the timetable from now.",
            noticeAt = now,
        )
        persist()
        step(null)
    }

    /** Plans again from wherever the rider is now, keeping the destination. */
    fun reroute(reason: String = "Finding a new route…") {
        val s = _state.value ?: return
        val e = engine ?: return
        if (s.rerouting) return
        val legs = s.itinerary.legs
        val i = s.progress.legIndex
        val leg = legs.getOrNull(i) ?: return
        var time: Instant? = null
        // The trip stays with the source that planned it; Google only takes places on the map.
        val source = s.itinerary.source
        val google = source == SourceKind.GOOGLE
        val from: String = when (e.phase(s.progress, s.now)) {
            Phase.WALK -> {
                val gps = e.usable(s.fix, s.now)
                val along = Views.walk(e, s.progress, s.now, s.fix, s.destination.name)?.along ?: 0.0
                (gps?.pos ?: e.route(i).pointAt(along)).query()
            }
            Phase.WAIT -> leg.from.stopId?.takeIf { !google } ?: leg.from.pos.query()
            Phase.RIDE -> {
                val ride = Views.ride(e, s.progress, s.now, s.train) ?: return
                time = ride.nextStop.arrival ?: ride.nextStop.scheduledArrival
                ride.nextStop.stopId?.takeIf { !google } ?: ride.nextStop.pos.query()
            }
            Phase.ARRIVED -> return
        }
        val settings = DoorStore.settings.value
        val gen = generation
        _state.value = s.copy(rerouting = true, notice = reason, noticeAt = Instant.now())
        scope.launch {
            try {
                val result = Sources.of(source).plan(
                    PlanRequest(
                        from = from,
                        to = s.destination.queryFor(source),
                        time = time,
                        walkingSpeed = settings.walkSpeed.metersPerSecond,
                        stepFree = settings.stepFree,
                    ),
                )
                if (gen != generation) return@launch
                val best = best(result) ?: throw RouteException(RouteException.Kind.NoRoute)
                // Already on the way: the new plan starts from here, now. Never seen leaving: it
                // waits for a sign, like the plan it replaces.
                val latest = _state.value?.progress ?: s.progress
                val moving = engine?.waitingToLeave(latest) == false
                install(best, s.destination, s.origin, atStart(best).copy(leftAt = Instant.now().takeIf { moving }), s.startedAt)
                _state.value = _state.value?.copy(notice = "New route found.", noticeAt = Instant.now())
                persist()
                _cues.tryEmit(Cue.REROUTED)
                refreshLive()
            } catch (ex: RouteException) {
                if (gen == generation) {
                    _state.value = _state.value?.copy(rerouting = false, notice = ex.userMessage, noticeAt = Instant.now())
                }
            }
        }
    }

    /** Of the routes found, the one that gets there first, then the one with fewer changes. */
    fun best(result: PlanResult): Itinerary? =
        (result.itineraries + listOfNotNull(result.walkOnly))
            .filter { !it.start.isBefore(Instant.now().minusSeconds(120)) }
            .minWithOrNull(compareBy<Itinerary> { it.end }.thenBy { it.transfers })

    /** When Google was last asked about the next ride. */
    private var lastGoogleRefresh: Instant? = null

    private suspend fun refreshLive() {
        val s = _state.value ?: return
        if (s.itinerary.source == SourceKind.GOOGLE) {
            refreshGoogle(s)
            return
        }
        val gen = generation
        val legs = s.itinerary.legs
        val i = s.progress.legIndex
        val target = (i until legs.size).firstOrNull { legs[it].isTransit } ?: return
        val leg = legs[target]
        val minutesAway = Duration.between(s.now, leg.departs).toMinutes()
        if (target != i && minutesAway > 45) return
        val phase = engine?.phase(s.progress, s.now)
        // On board with the subway's own feed, that's fresher than Transitous's copy of it.
        val followingTrain = target == i && phase == Phase.RIDE && TrainTracker.usable(s.train, leg, s.now) != null
        var trouble = false
        var itinerary = s.itinerary
        if (!followingTrain) {
            leg.tripId?.let { tripId ->
                try {
                    Transitous.trip(tripId)?.let { run ->
                        itinerary = LiveMerge.replaceLeg(itinerary, target, LiveMerge.apply(leg, run))
                    }
                } catch (ex: RouteException) {
                    trouble = true
                }
            }
        }
        var departures = s.departures
        val stopId = leg.from.stopId
        val ready = s.progress.readyAt.takeIf { target == i }
        if (stopId != null && (target == i || minutesAway <= 20)) {
            // From just before you got to the platform, so a train leaving right then is on the board.
            val from = ready?.minusSeconds(60)?.takeIf { it.isBefore(s.now) }
            departures = try {
                remember(Transitous.departures(stopId, from), s.departures, s.now)
            } catch (ex: RouteException) {
                trouble = true
                departures
            }
        }
        // Which train you'll be on: the first of the line's to leave after you reached the platform.
        if (ready != null && phase == Phase.WAIT) {
            board(itinerary.legs[target], departures, ready, s.now)?.let { moved ->
                itinerary = LiveMerge.replaceLeg(itinerary, target, moved)
            }
        }
        val current = _state.value ?: return
        if (gen != generation) return
        // While this was fetching, the subway feed or "on it" may have changed the ride: keep theirs.
        val sameRide = current.itinerary.legs.getOrNull(target)?.let { Boarding.keyOf(it) == Boarding.keyOf(leg) } == true
        val updated = if (itinerary === s.itinerary || !sameRide) current.itinerary else itinerary
        engine = Engine(updated)
        _state.value = current.copy(
            itinerary = updated,
            departures = departures,
            liveTrouble = trouble,
            lastLiveUpdate = if (trouble) current.lastLiveUpdate else Instant.now(),
        )
    }

    /** Keeps trains that just left on the board for a few minutes, for "on it". */
    private fun remember(fresh: List<Departure>, old: List<Departure>, now: Instant): List<Departure> {
        val keys = fresh.map(Boarding::keyOf).toSet()
        val recent = old.filter { d ->
            val t = d.time ?: return@filter false
            Boarding.keyOf(d) !in keys && t.isBefore(now) && t.isAfter(now.minusSeconds(DoorConfig.ON_IT_SECONDS + 60))
        }
        return (recent + fresh).sortedBy { it.time }
    }

    /**
     * The ride moved onto the train you'll actually take, or null if it's already on it. Checks
     * that train stops where you get off; one that doesn't is skipped.
     */
    private suspend fun board(leg: Leg, departures: List<Departure>, ready: Instant, now: Instant): Leg? {
        repeat(3) {
            val pick = Boarding.pick(leg, departures, ready, skipped) ?: return guessNext(leg, ready, now)
            if (Boarding.keyOf(pick) == Boarding.keyOf(leg)) return null
            val id = pick.tripId ?: return Boarding.retime(leg, pick)
            val run = try {
                Transitous.trip(id)
            } catch (ex: RouteException) {
                null
            } ?: return Boarding.retime(leg, pick)
            LiveMerge.retarget(leg, run, id)?.let { return it }
            skipped += Boarding.keyOf(pick)
        }
        return null
    }

    /** No train known after you got there: guess one comes soon, so you're not shown as on board. */
    private fun guessNext(leg: Leg, ready: Instant, now: Instant): Leg? {
        if (!Boarding.leftWithoutYou(leg, ready)) return null
        return Boarding.retimeTo(leg, maxOf(ready, now).plusSeconds(DoorConfig.NEXT_TRAIN_GUESS_SECONDS))
    }

    /**
     * On board the NYC subway: where the train is, from the subway's own feed (CBTC on the L and
     * the 7, track circuits elsewhere). Its predictions go onto the ride's stops too.
     */
    private suspend fun refreshTrain() {
        val s = _state.value ?: return
        val e = engine ?: return
        val i = s.progress.legIndex
        val leg = s.itinerary.legs.getOrNull(i) ?: return
        if (e.phase(s.progress, s.now) != Phase.RIDE || !MtaSubway.covers(leg)) return
        val gen = generation
        val train = try {
            MtaSubway.trainFor(leg)
        } catch (ex: RouteException) {
            null
        } ?: return
        val current = _state.value ?: return
        if (gen != generation || current.progress.legIndex != i) return
        val now = Instant.now()
        val ride = current.itinerary.legs[i]
        if (ride.tripId != leg.tripId) return
        val first = current.train == null
        val live = TrainTracker.observe(current.train?.takeIf { it.tripId == ride.tripId }, train, ride, now)
        val itinerary = LiveMerge.replaceLeg(current.itinerary, i, LiveMerge.applyTrain(ride, live))
        engine = Engine(itinerary)
        _state.value = current.copy(
            itinerary = itinerary,
            train = live,
            notice = if (first) "Following your train live." else current.notice,
            noticeAt = if (first) now else current.noticeAt,
        )
    }

    /** The train that just left went without you: wait for the next one. */
    fun notOnIt() {
        val s = _state.value ?: return
        val e = engine ?: return
        if (e.phase(s.progress, s.now) != Phase.RIDE) return
        val i = s.progress.legIndex
        val leg = s.itinerary.legs[i]
        val now = Instant.now()
        skipped += Boarding.keyOf(leg)
        val next = Boarding.pick(leg, s.departures, now, skipped)
        val moved = next?.let { Boarding.retime(leg, it) }
            ?: Boarding.retimeTo(leg, now.plusSeconds(DoorConfig.NEXT_TRAIN_GUESS_SECONDS))
        val itinerary = LiveMerge.replaceLeg(s.itinerary, i, moved)
        engine = Engine(itinerary)
        _state.value = s.copy(
            itinerary = itinerary,
            progress = s.progress.copy(readyAt = now),
            train = null,
            notice = "OK, waiting for the next ${Words.line(leg)}.",
            noticeAt = now,
        )
        cuedStopLeg = -1
        persist()
        scope.launch { refreshLive() }
    }

    /** A train of the line that left in the last few minutes, which you might be on. */
    fun justLeft(s: TripState, now: Instant = s.now): Departure? {
        val leg = s.itinerary.legs.getOrNull(s.progress.legIndex)?.takeIf { it.isTransit } ?: return null
        return s.departures
            .filter { d ->
                val t = d.time ?: return@filter false
                Boarding.sameService(leg, d) && Boarding.keyOf(d) != Boarding.keyOf(leg) &&
                    !t.isAfter(now) && t.isAfter(now.minusSeconds(DoorConfig.ON_IT_SECONDS))
            }
            .maxByOrNull { it.time!! }
    }

    /** You got on the train that just left: follow that one. */
    fun onIt() {
        val s = _state.value ?: return
        val e = engine ?: return
        if (e.phase(s.progress, s.now) != Phase.WAIT) return
        val i = s.progress.legIndex
        val leg = s.itinerary.legs[i]
        val now = Instant.now()
        val train = justLeft(s, now) ?: return
        val itinerary = LiveMerge.replaceLeg(s.itinerary, i, Boarding.retime(leg, train))
        engine = Engine(itinerary)
        _state.value = s.copy(
            itinerary = itinerary,
            progress = s.progress.copy(readyAt = train.time?.minusSeconds(1)),
            train = null,
            notice = "OK, you're on the ${Words.clock(train.time!!, java.time.ZoneId.systemDefault())}.",
            noticeAt = now,
        )
        persist()
        scope.launch {
            refreshLive()
            refreshTrain()
        }
    }

    /**
     * Google has no live feed for one train, so while the rider walks to the stop or waits there,
     * the tool asks Google about the same ride every [DoorConfig.GOOGLE_REFRESH_SECONDS] and
     * takes the new times and the next trains from the answer. On board there's nothing to ask.
     */
    private suspend fun refreshGoogle(s: TripState) {
        val legs = s.itinerary.legs
        val i = s.progress.legIndex
        val target = (i until legs.size).firstOrNull { legs[it].isTransit } ?: return
        val leg = legs[target]
        val ready = s.progress.readyAt.takeIf { target == i }
        val waiting = s.now.isBefore(leg.departs) || Boarding.leftWithoutYou(leg, ready)
        if (!waiting) return
        if (Duration.between(s.now, leg.departs).toMinutes() > 15) return
        val last = lastGoogleRefresh
        if (last != null && Duration.between(last, Instant.now()).seconds < DoorConfig.GOOGLE_REFRESH_SECONDS) return
        if (Google.plansLeftToday <= 5) return
        lastGoogleRefresh = Instant.now()
        val gen = generation
        val refreshed = try {
            Google.refresh(leg, s.destination.pos)
        } catch (ex: RouteException) {
            if (gen == generation) _state.value = _state.value?.copy(liveTrouble = ex.kind == RouteException.Kind.Offline)
            return
        }
        val current = _state.value ?: return
        if (gen != generation) return
        if (refreshed == null) {
            _state.value = current.copy(liveTrouble = false, lastLiveUpdate = Instant.now())
            return
        }
        // Google's next train, or a later one if you got to the stop after it left.
        val next = ready?.let { r ->
            val asDeparture = Departure(
                stop = refreshed.leg.from, mode = refreshed.leg.mode, time = refreshed.leg.departs,
                scheduledTime = refreshed.leg.from.scheduledDeparture, live = refreshed.leg.realTime,
                headsign = refreshed.leg.headsign, lineName = refreshed.leg.lineName, tripId = null,
                routeId = refreshed.leg.routeId, directionId = refreshed.leg.directionId, cancelled = refreshed.leg.cancelled,
            )
            Boarding.pick(refreshed.leg, listOf(asDeparture) + refreshed.following, r, skipped)
        }
        val boarded = if (next != null && next.time != refreshed.leg.departs) Boarding.retime(refreshed.leg, next) else refreshed.leg
        val itinerary = LiveMerge.replaceLeg(current.itinerary, target, boarded)
        engine = Engine(itinerary)
        _state.value = current.copy(
            itinerary = itinerary,
            departures = refreshed.following,
            liveTrouble = false,
            lastLiveUpdate = Instant.now(),
        )
    }

    private fun persist() {
        val s = _state.value ?: return
        DoorStore.saveTrip(SavedTrip(s.itinerary, s.destination, s.origin, s.progress, s.startedAt))
    }
}
