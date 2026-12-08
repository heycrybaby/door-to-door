package tool.door.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.callRemoteServiceMethod
import com.thelightphone.sdk.shared.LightServiceMethod
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.textentry.LightTextEditResult
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.gridUnitsAsDp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tool.door.api.Google
import tool.door.api.LatLon
import tool.door.api.Osm
import tool.door.api.PlaceInfo
import tool.door.api.RouteException
import tool.door.api.SourceKind
import tool.door.api.Sources
import tool.door.geo.Geo
import tool.door.location.LocationFeed
import tool.door.map.MapTarget
import tool.door.map.Marker
import tool.door.map.MarkerKind
import tool.door.map.PlacedPoi
import tool.door.map.WebMercator
import tool.door.store.DoorStore
import tool.door.store.Place
import tool.door.text.Words
import tool.door.ui.ActionRow
import tool.door.ui.DoorFrame
import tool.door.ui.DoorScreen
import tool.door.ui.DoorViewModel
import tool.door.ui.StatusText
import tool.door.ui.TextAction
import tool.door.ui.TwoLineRow
import tool.door.ui.WheelScroll
import tool.door.ui.map.LiveMap
import tool.door.ui.map.MapState
import tool.door.ui.map.Photos

class MapViewModel : DoorViewModel<Back>() {
    data class UiState(
        val query: String = "",
        val searching: Boolean = false,
        val results: List<PlaceInfo>? = null,
        val selected: PlaceInfo? = null,
        val looking: Boolean = false,
        val photo: ImageBitmap? = null,
        val photoLoading: Boolean = false,
        val message: String? = null,
        /** Who the places came from, for the credit line. */
        val source: SourceKind = SourceKind.TRANSITOUS,
    )

    private val _state = MutableStateFlow(UiState(source = Sources.chosenKind()))
    val state: StateFlow<UiState> = _state.asStateFlow()
    val settings = DoorStore.settings
    // Close enough to read shop names, far enough to see a few blocks.
    val mapState = MapState(initialZoom = 16.5)

    /** Where to look before GPS answers: your last known spot, or LightOS's default place. */
    private val _fallback = MutableStateFlow<LatLon?>(null)
    val fallback: StateFlow<LatLon?> = _fallback.asStateFlow()

    init {
        viewModelScope.launch { _fallback.value = runCatching { LocationFeed.lastKnown(maxAgeMinutes = 24 * 60) }.getOrNull() }
    }

    fun call(phone: String) {
        viewModelScope.launch {
            runCatching { callRemoteServiceMethod(LightServiceMethod.OpenDialer, LightServiceMethod.OpenDialer.Request(phone)) }
        }
    }

    private var job: Job? = null
    private var photoJob: Job? = null

    /** Where to search: the middle of the map if you've moved it, else where you are. */
    fun center(): LatLon? {
        val cam = mapState.camera
        if (!mapState.following && cam != null) return LatLon(WebMercator.lat(cam.y), WebMercator.lon(cam.x))
        return LocationFeed.fix.value?.pos ?: cam?.let { LatLon(WebMercator.lat(it.y), WebMercator.lon(it.x)) }
    }

    fun search(text: String) {
        val query = text.trim()
        if (query.isEmpty()) return
        job?.cancel()
        val source = Sources.chosenKind()
        _state.value = UiState(query = query, searching = true, source = source)
        job = viewModelScope.launch {
            val near = center() ?: LocationFeed.lastKnown()
            if (near == null) {
                _state.update { it.copy(searching = false, message = "Waiting for your location. Try again in a moment.") }
                return@launch
            }
            try {
                val results = if (source == SourceKind.GOOGLE) {
                    // OpenStreetMap is asked about the same words near the same spot, so phone
                    // numbers and hours can be matched up here on the phone.
                    val osm = async { runCatching { Osm.search(query, near, radius = 2_000, limit = 80) }.getOrDefault(emptyList()) }
                    val google = Google.browse(query, near)
                    val extra = osm.await()
                    google.map { withExtras(it, extra) }
                } else {
                    Osm.search(query, near)
                }
                mapState.following = true
                _state.update { it.copy(searching = false, results = results, message = if (results.isEmpty()) "Nothing found for “$query” nearby." else null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RouteException) {
                _state.update { it.copy(searching = false, message = e.userMessage) }
            }
        }
    }

    /** A tap on the map: the place drawn there, or on Google's map, whatever Google has there. */
    fun tap(pos: LatLon, poi: PlacedPoi?) {
        val source = Sources.chosenKind()
        if (source != SourceKind.GOOGLE && poi == null) return
        job?.cancel()
        _state.update { it.copy(looking = true, message = null, source = source) }
        job = viewModelScope.launch {
            try {
                // What OpenStreetMap knows about the dot you tapped, if you tapped one.
                suspend fun osmPlace(p: PlacedPoi): PlaceInfo {
                    val nearby = runCatching { Osm.around(p.pos, radius = 60) }.getOrDefault(emptyList())
                    return Osm.match(p.name, p.pos, nearby)
                        ?: PlaceInfo(name = p.name, kind = p.kind.replace('_', ' ').replaceFirstChar { it.uppercase() }, address = null, pos = p.pos, source = SourceKind.TRANSITOUS)
                }
                val place = if (source == SourceKind.GOOGLE) {
                    val google = Google.nearby(poi?.pos ?: pos)
                    // The dots come from OpenStreetMap: if Google's nearest place isn't the one
                    // on the dot, show the dot's own place rather than a neighbor.
                    val same = google != null && (poi == null || Osm.match(poi.name, poi.pos, listOf(google)) != null)
                    when {
                        google != null && same -> {
                            // Only the spot you tapped goes to OpenStreetMap.
                            val extra = runCatching { Osm.around(poi?.pos ?: pos, radius = 80) }.getOrDefault(emptyList())
                            withExtras(google, extra)
                        }
                        poi != null -> osmPlace(poi)
                        else -> {
                            _state.update { it.copy(looking = false, message = "Nothing listed right there. Tap a dot, or try a search.") }
                            return@launch
                        }
                    }
                } else {
                    osmPlace(poi ?: return@launch)
                }
                _state.update { it.copy(looking = false) }
                select(place)
            } catch (e: CancellationException) {
                throw e
            } catch (e: RouteException) {
                _state.update { it.copy(looking = false, message = e.userMessage) }
            }
        }
    }

    private fun withExtras(google: PlaceInfo, osm: List<PlaceInfo>): PlaceInfo {
        val match = Osm.match(google.name, google.pos, osm) ?: return google
        if (match.phone == null && match.hours == null) return google
        return google.copy(phone = match.phone, hours = match.hours, extraFrom = SourceKind.TRANSITOUS)
    }

    fun select(place: PlaceInfo) {
        photoJob?.cancel()
        mapState.following = true
        _state.update { it.copy(selected = place, photo = null, photoLoading = place.photo != null, message = null) }
        val ref = place.photo ?: return
        photoJob = viewModelScope.launch {
            val image = Google.photo(ref)?.let(Photos::decode)
            _state.update { if (it.selected == place) it.copy(photo = image, photoLoading = false) else it }
        }
    }

    fun closePlace() {
        photoJob?.cancel()
        mapState.following = true
        _state.update { it.copy(selected = null, photo = null, photoLoading = false) }
    }

    fun clearResults() {
        job?.cancel()
        _state.update { UiState(source = it.source) }
    }
}

/**
 * Browse the map around you: shops, cafés and other places, a tap for details and Go, and search
 * by kind ("coffee", "pharmacy") or name. On Google, Google's places and one photo; elsewhere
 * OpenStreetMap's, which often have phone numbers and hours.
 */
class MapScreen(activity: SealedLightActivity) : DoorScreen<Back, MapViewModel>(activity) {
    private companion object {
        /** Quick searches under the map: label, then what's searched. */
        val QUICK = listOf("Coffee" to "coffee", "Food" to "restaurants", "Bars" to "bars", "Grocery" to "grocery")
    }

    override val viewModelClass: Class<MapViewModel> get() = MapViewModel::class.java

    override fun createViewModel() = MapViewModel()

    private fun openKeyboard() {
        editText(
            title = "Search nearby",
            text = viewModel.state.value.query,
            singleLine = true,
            autoCapitalize = false,
            submitLabel = "SEARCH",
        ) { result ->
            if (result is LightTextEditResult.Submitted) viewModel.search(result.text)
        }
    }

    private fun go(place: PlaceInfo) {
        val detail = listOfNotNull(place.kind, place.address).joinToString(" · ")
        val to = Place(place.name, detail, place.pos)
        navigateTo({ OptionsScreen(it, to) }) { back -> if (back == Back.ToTrip) goBack(Back.ToTrip) }
    }

    @Composable
    override fun Content() {
        val state by viewModel.state.collectAsState()
        val settings by viewModel.settings.collectAsState()
        val fix by LocationFeed.fix.collectAsState()
        val fallback by viewModel.fallback.collectAsState()
        // The map follows the places source: Google's places only ever go on Google's map.
        val google = settings.source == SourceKind.GOOGLE && settings.googleKey.isNotBlank()
        val you = fix?.pos
        val selected = state.selected
        val results = state.results.orEmpty()

        val markers = buildList {
            results.forEachIndexed { i, place ->
                if (place != selected) add(Marker(place.pos, MarkerKind.PLACE, label = "${i + 1}"))
            }
            selected?.let { sel ->
                val n = results.indexOf(sel).takeIf { it >= 0 }?.let { "${it + 1}" }
                add(Marker(sel.pos, MarkerKind.PLACE_SELECTED, label = n))
            }
            fix?.let { add(Marker(it.pos, MarkerKind.YOU, accuracy = it.accuracy)) }
        }
        val target = when {
            selected != null -> MapTarget(center = selected.pos)
            results.isNotEmpty() && you != null -> MapTarget(center = you, fit = results.take(10).map { it.pos } + you)
            results.isNotEmpty() -> MapTarget(center = results.first().pos, fit = results.take(10).map { it.pos })
            else -> MapTarget(center = you ?: fallback ?: LatLon(40.7128, -74.0060))
        }
        val onTap = remember { { pos: LatLon, poi: PlacedPoi? -> viewModel.tap(pos, poi) } }
        val listScroll = rememberScrollState()
        if (results.isNotEmpty() && selected == null) WheelScroll(viewModel.wheel, listScroll)

        DoorFrame(
            title = if (state.query.isEmpty()) "Map" else "“${state.query}”",
            onBack = { if (selected != null) viewModel.closePlace() else if (state.results != null) viewModel.clearResults() else goBack() },
            rightButton = LightBarButton.LightIcon(LightIcons.SEARCH, onClick = { openKeyboard() }, contentDescription = "Search nearby"),
            padBody = false,
        ) {
            LiveMap(
                target = target,
                routes = emptyList(),
                markers = markers,
                state = viewModel.mapState,
                google = google,
                wheel = if (results.isNotEmpty() && selected == null) null else viewModel.wheel,
                showPlaces = true,
                accents = settings.colorAccents,
                onTap = onTap,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                val note = when {
                    state.searching -> "Searching…"
                    state.looking -> "Looking that up…"
                    else -> state.message
                }
                note?.let {
                    LightText(
                        text = it,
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
            when {
                selected != null -> PlacePanel(selected, state, you, settings.metric)
                results.isNotEmpty() -> LightScrollView(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp)
                        .padding(horizontal = 1f.gridUnitsAsDp()),
                    scrollState = listScroll,
                ) {
                    results.forEachIndexed { i, place ->
                        val away = you?.let { Words.distance(Geo.distance(it, place.pos), settings.metric) }
                        TwoLineRow(
                            title = "${i + 1}  ${place.name}",
                            subtitle = listOfNotNull(place.kind, away).joinToString(" · "),
                            onClick = { viewModel.select(place) },
                        )
                    }
                    StatusText(if (state.source == SourceKind.GOOGLE) "Places: Google Maps" else "Places: © OpenStreetMap")
                }
                else -> Column(modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp())) {
                    // One tap finds the usual things nearby, so there's always something to pick.
                    ActionRow {
                        QUICK.forEach { (label, query) -> TextAction(label, onClick = { viewModel.search(query) }) }
                    }
                    StatusText(
                        "Or tap a place on the map.",
                        maxLines = 1,
                    )
                }
            }
        }
    }

    @Composable
    private fun PlacePanel(place: PlaceInfo, state: MapViewModel.UiState, you: LatLon?, metric: Boolean) {
        val scroll = rememberScrollState()
        WheelScroll(viewModel.wheel, scroll)
        LightScrollView(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 300.dp)
                .padding(horizontal = 1f.gridUnitsAsDp()),
            scrollState = scroll,
        ) {
            state.photo?.let { photo ->
                Image(
                    bitmap = photo,
                    contentDescription = "Photo of ${place.name}",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(120.dp)
                        .padding(top = 0.4f.gridUnitsAsDp()),
                )
                place.photo?.author?.let { LightText(text = "Photo: $it · Google Maps", variant = LightTextVariant.Micro, lighten = true, maxLines = 1) }
            }
            if (state.photoLoading) StatusText("Loading photo…")
            LightText(text = place.name, variant = LightTextVariant.Copy, maxLines = 2, overflow = TextOverflow.Ellipsis)
            listOfNotNull(place.kind, place.address).joinToString(" · ").takeIf { it.isNotEmpty() }?.let {
                LightText(text = it, variant = LightTextVariant.Fine, lighten = true, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            you?.let {
                val meters = Geo.distance(it, place.pos)
                val minutes = maxOf(1L, Math.round(meters * 1.3 / DoorStore.settings.value.walkSpeed.metersPerSecond / 60.0))
                LightText(text = "${Words.distance(meters, metric)} · about $minutes min walk", variant = LightTextVariant.Fine, maxLines = 1)
            }
            place.hours?.let { LightText(text = "Hours: $it", variant = LightTextVariant.Fine, maxLines = 3, overflow = TextOverflow.Ellipsis) }
            ActionRow {
                TextAction("Go", onClick = { go(place) })
                place.phone?.let { phone -> TextAction("Call $phone", onClick = { viewModel.call(phone) }) }
                TextAction("Close", onClick = { viewModel.closePlace() })
            }
            val credit = when {
                place.source == SourceKind.GOOGLE && place.extraFrom != null -> "Place: Google Maps · Phone and hours: © OpenStreetMap"
                place.source == SourceKind.GOOGLE -> "Place: Google Maps"
                else -> "Place: © OpenStreetMap"
            }
            LightText(text = credit, variant = LightTextVariant.Micro, lighten = true, maxLines = 2)
        }
    }
}
