package tool.door.screens

import android.Manifest
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.rememberPermissionRequestLauncher
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tool.door.DoorConfig
import tool.door.geo.Geo
import tool.door.api.Itinerary
import tool.door.api.PlanRequest
import tool.door.api.SourceKind
import tool.door.api.Sources
import tool.door.api.RouteException
import tool.door.location.LocationFeed
import tool.door.store.DoorStore
import tool.door.store.Place
import tool.door.text.Words
import tool.door.ui.ActionRow
import tool.door.ui.DoorFrame
import tool.door.ui.DoorScreen
import tool.door.ui.DoorViewModel
import tool.door.ui.MessageBlock
import tool.door.ui.ModeChips
import tool.door.ui.StatusText
import tool.door.ui.TextAction
import tool.door.ui.TwoLineRow
import tool.door.ui.WheelScroll
import tool.door.ui.action
import tool.door.ui.barText

class OptionsViewModel(val destination: Place) : DoorViewModel<Back>() {
    enum class Status { LOCATING, PLANNING, READY, NEEDS_LOCATION, NO_FIX, FAILED }

    data class UiState(
        /** null: plan from where the phone is. */
        val origin: Place? = null,
        val time: TimeChoice = TimeChoice.NOW,
        val status: Status = Status.LOCATING,
        val itineraries: List<Itinerary> = emptyList(),
        val walkOnly: Itinerary? = null,
        val earlierCursor: String? = null,
        val laterCursor: String? = null,
        val loadingMore: Boolean = false,
        val error: String? = null,
        /** Where "your location" was when the routes were found. */
        val from: Place? = null,
        /** Who planned the routes shown. */
        val source: SourceKind = SourceKind.TRANSITOUS,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var job: Job? = null

    init {
        plan()
    }

    fun setOrigin(place: Place?) {
        _state.update { it.copy(origin = place) }
        plan()
    }

    fun setTime(choice: TimeChoice) {
        _state.update { it.copy(time = choice) }
        plan()
    }

    /** Back from the permission prompt: try again if that's what was missing. */
    fun recheck() {
        if (_state.value.status == Status.NEEDS_LOCATION) plan()
    }

    /** Plans the same trip with the other source, for comparing the two. */
    fun switchSource() {
        val next = if (_state.value.source == SourceKind.GOOGLE) SourceKind.TRANSITOUS else SourceKind.GOOGLE
        DoorStore.updateSettings { it.copy(source = next) }
        plan()
    }

    fun plan() {
        job?.cancel()
        val s = _state.value
        val source = Sources.chosen()
        _state.value = s.copy(
            source = source.kind,
            status = if (s.origin == null) Status.LOCATING else Status.PLANNING,
            itineraries = emptyList(),
            walkOnly = null,
            earlierCursor = null,
            laterCursor = null,
            loadingMore = false,
            error = null,
        )
        job = viewModelScope.launch {
            var guessed = false
            val from = s.origin ?: run {
                if (!LocationFeed.hasPermission()) {
                    _state.update { it.copy(status = Status.NEEDS_LOCATION) }
                    return@launch
                }
                val fresh = LocationFeed.recent()
                if (fresh != null) {
                    Place("Your location", "", fresh.pos)
                } else {
                    // GPS is still searching: plan from where you last were, and check it below.
                    val guess = LocationFeed.lastKnown()
                    if (guess != null) {
                        guessed = true
                        Place("Your location", "", guess)
                    } else {
                        val fix = LocationFeed.current(waitMs = 45_000)
                        if (fix == null) {
                            _state.update { it.copy(status = Status.NO_FIX) }
                            return@launch
                        }
                        Place("Your location", "", fix.pos)
                    }
                }
            }
            _state.update { it.copy(status = Status.PLANNING, from = from) }
            try {
                val result = source.plan(request(from, cursor = null, source.kind))
                _state.update {
                    it.copy(
                        status = Status.READY,
                        itineraries = result.itineraries,
                        walkOnly = result.walkOnly,
                        earlierCursor = result.earlierCursor,
                        laterCursor = result.laterCursor,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RouteException) {
                _state.update { it.copy(status = Status.FAILED, error = e.userMessage) }
            }
            if (guessed) {
                // Once GPS answers, plan again if you've moved away from where you last were.
                val real = LocationFeed.current(maxAgeSeconds = 60, waitMs = 90_000) ?: return@launch
                if (Geo.distance(real.pos, from.pos) > DoorConfig.REPLAN_DISTANCE) plan()
            }
        }
    }

    /** Earlier or later departures, added to the list. */
    fun more(later: Boolean) {
        val s = _state.value
        val from = s.from ?: return
        val cursor = (if (later) s.laterCursor else s.earlierCursor) ?: return
        if (s.loadingMore || s.status != Status.READY) return
        _state.update { it.copy(loadingMore = true) }
        job = viewModelScope.launch {
            try {
                val result = Sources.of(s.source).plan(request(from, cursor, s.source))
                _state.update { st ->
                    val merged = (st.itineraries + result.itineraries)
                        .distinctBy { route -> route.legs.joinToString("|") { "${it.mode}${it.lineName}${it.start}" } }
                        .sortedBy { it.start }
                    st.copy(
                        itineraries = merged,
                        earlierCursor = if (later) st.earlierCursor else result.earlierCursor,
                        laterCursor = if (later) result.laterCursor else st.laterCursor,
                        loadingMore = false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RouteException) {
                _state.update { it.copy(loadingMore = false, error = e.userMessage) }
            }
        }
    }

    private fun request(from: Place, cursor: String?, source: SourceKind): PlanRequest {
        val settings = DoorStore.settings.value
        val time = _state.value.time
        return PlanRequest(
            from = from.queryFor(source),
            to = destination.queryFor(source),
            time = time.time,
            arriveBy = time.mode == TimeMode.ARRIVE,
            cursor = cursor,
            walkingSpeed = settings.walkSpeed.metersPerSecond,
            stepFree = settings.stepFree,
        )
    }
}

/** The ways to get there, soonest first, with live times where the agency publishes them. */
class OptionsScreen(activity: SealedLightActivity, private val destination: Place) :
    DoorScreen<Back, OptionsViewModel>(activity) {

    override val viewModelClass: Class<OptionsViewModel> get() = OptionsViewModel::class.java

    override fun createViewModel() = OptionsViewModel(destination)

    override fun willShow() {
        super.willShow()
        viewModel.recheck()
    }

    private fun chooseOrigin() {
        navigateTo({ SearchScreen(it, SearchPurpose.ORIGIN) }) { back ->
            when (back) {
                is Back.Picked -> viewModel.setOrigin(back.place)
                Back.ToTrip -> goBack(Back.ToTrip)
            }
        }
    }

    private fun chooseTime() {
        navigateTo<TimeChoice>({ TimeScreen(it, viewModel.state.value.time) }) { viewModel.setTime(it) }
    }

    private fun open(itinerary: Itinerary) {
        val origin = viewModel.state.value.origin
        navigateTo({ OverviewScreen(it, itinerary, destination, origin) }) { back ->
            if (back == Back.ToTrip) goBack(Back.ToTrip)
        }
    }

    @Composable
    override fun Content() {
        val state by viewModel.state.collectAsState()
        val settings by DoorStore.settings.collectAsState()
        val hasGoogleKey = settings.googleKey.isNotBlank()
        val scroll = rememberScrollState()
        WheelScroll(viewModel.wheel, scroll)
        val locationLauncher = rememberPermissionRequestLauncher(Manifest.permission.ACCESS_FINE_LOCATION)
        val zone = ZoneId.systemDefault()
        val now = Instant.now()
        val ready = state.status == OptionsViewModel.Status.READY

        DoorFrame(
            center = LightTopBarCenter.TwoLineDetail("TO", destination.name),
            onBack = { goBack() },
            bottomBar = listOf(
                barText("EARLIER", enabled = ready && state.earlierCursor != null && !state.loadingMore) {
                    viewModel.more(later = false)
                },
                barText("LATER", enabled = ready && state.laterCursor != null && !state.loadingMore) {
                    viewModel.more(later = true)
                },
            ),
        ) {
            ActionRow {
                TextAction(
                    label = state.origin?.let { "From ${it.name}" } ?: "From your location",
                    onClick = ::chooseOrigin,
                    selected = true,
                    modifier = Modifier.weight(1f, fill = false),
                )
                TextAction(label = timeLabel(state.time, zone), onClick = ::chooseTime, selected = true)
            }
            LightScrollView(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                scrollState = scroll,
            ) {
                when (state.status) {
                    OptionsViewModel.Status.LOCATING -> StatusText("Finding where you are…")
                    OptionsViewModel.Status.PLANNING -> StatusText("Finding routes…")
                    OptionsViewModel.Status.NEEDS_LOCATION ->
                        MessageBlock("Door to Door needs your location to plan from where you are.", "Allow location") {
                            locationLauncher?.launch()
                        }
                    OptionsViewModel.Status.NO_FIX ->
                        MessageBlock("Couldn't get a GPS fix. Step outside and try again, or pick where you're starting.", "Try again") {
                            viewModel.plan()
                        }
                    OptionsViewModel.Status.FAILED ->
                        MessageBlock(state.error ?: "Couldn't find a route.", "Try again") { viewModel.plan() }
                    OptionsViewModel.Status.READY -> {
                        state.itineraries.forEach { route ->
                            val gone = route.start.isBefore(now.minusSeconds(60))
                            TwoLineRow(
                                title = "${Words.clock(route.start, zone)} – ${Words.clock(route.end, zone)} · ${Words.duration(route.seconds)}",
                                subtitle = null,
                                onClick = { open(route) },
                                dimmed = gone,
                                subtitleContent = {
                                    ModeChips(Words.routeChips(route), trailing = if (route.hasLiveData) "LIVE" else null)
                                },
                            )
                        }
                        state.walkOnly?.let { walk ->
                            TwoLineRow(
                                title = "Walk · ${Words.duration(walk.seconds)}",
                                subtitle = Words.distance(walk.legs.sumOf { it.distance ?: 0.0 }, DoorStore.settings.value.metric),
                                onClick = { open(walk) },
                            )
                        }
                        if (state.itineraries.isEmpty() && state.walkOnly == null) {
                            MessageBlock("No routes at that time.", "Try again") { viewModel.plan() }
                        }
                        if (state.loadingMore) StatusText("Finding more…")
                        state.error?.let { StatusText(it) }
                    }
                }
                if (state.status == OptionsViewModel.Status.NO_FIX || state.status == OptionsViewModel.Status.NEEDS_LOCATION) {
                    TextAction(label = "Start from somewhere else", onClick = ::chooseOrigin)
                }
                // A/B: the same trip planned by the other source, one tap away.
                val other = if (state.source == SourceKind.GOOGLE) SourceKind.TRANSITOUS else SourceKind.GOOGLE
                if (other == SourceKind.TRANSITOUS || hasGoogleKey) {
                    TextAction(
                        label = "Compare with ${Sources.label(other)}",
                        onClick = action(state.status != OptionsViewModel.Status.PLANNING) { viewModel.switchSource() },
                        modifier = Modifier.padding(top = 0.5f.gridUnitsAsDp()),
                    )
                }
                Row(
                    modifier = Modifier.padding(top = 1f.gridUnitsAsDp(), bottom = 0.5f.gridUnitsAsDp()),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LightText(
                        text = if (state.source == SourceKind.GOOGLE) {
                            DoorConfig.GOOGLE_CREDIT
                        } else {
                            DoorConfig.TRANSITOUS_CREDIT + " · © OpenStreetMap contributors"
                        },
                        variant = LightTextVariant.Superfine,
                        lighten = true,
                    )
                }
            }
        }
    }

    private fun timeLabel(choice: TimeChoice, zone: ZoneId): String {
        val t = choice.time ?: return "Leave now"
        return "${choice.mode.label} ${Words.dayAndTime(t, zone)}"
    }
}
