package tool.door.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.LaunchedEffect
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tool.door.DoorConfig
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
import tool.door.map.MapArea
import tool.door.map.TilePlaces
import tool.door.map.TileStore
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
        /** Results are up, and OpenStreetMap's place search is still adding phone numbers and hours. */
        val filling: Boolean = false,
        val results: List<PlaceInfo>? = null,
        val selected: PlaceInfo? = null,
        val looking: Boolean = false,
        val photo: ImageBitmap? = null,
        val photoLoading: Boolean = false,
        val message: String? = null,
        /** Who the places came from, for the credit line. */
        val source: SourceKind = SourceKind.TRANSITOUS,
        /** The results are for an area of the map you picked, not around you. */
        val here: Boolean = false,
        /** The map the results go with, to tell when you've moved far enough to search again. */
        val searchedView: MapArea? = null,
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
    private var lookJob: Job? = null
    private var photoJob: Job? = null

    /** Where to search: the middle of the map if you've moved it, else where you are. */
    fun center(): LatLon? {
        val cam = mapState.camera
        if (!mapState.following && cam != null) return LatLon(WebMercator.lat(cam.y), WebMercator.lon(cam.x))
        return LocationFeed.fix.value?.pos ?: cam?.let { LatLon(WebMercator.lat(it.y), WebMercator.lon(it.x)) }
    }

    /** A search from the keyboard or a quick button: the map you're looking at if you've moved it, else around you. */
    fun search(text: String) {
        run(text, here = if (!mapState.following) mapState.area() else null)
    }

    /** "Search this area": the last search again, over the map as it is now. */
    fun searchHere() {
        val area = mapState.area() ?: return
        run(_state.value.query, here = area)
    }

    /** The map was moved by hand: remember what it showed, to tell when it's moved far enough to search again. */
    fun handTookOver() {
        val view = mapState.area() ?: return
        _state.update { if (it.results != null && it.searchedView == null) it.copy(searchedView = view) else it }
    }

    private fun run(text: String, here: MapArea?) {
        val query = text.trim()
        if (query.isEmpty()) return
        job?.cancel()
        lookJob?.cancel()
        val source = Sources.chosenKind()
        _state.value = UiState(query = query, searching = true, source = source, here = here != null, searchedView = here)
        job = viewModelScope.launch {
            val near = here?.center ?: center() ?: LocationFeed.lastKnown()
            if (near == null) {
                _state.update { it.copy(searching = false, message = "Waiting for your location. Try again in a moment.") }
                return@launch
            }
            // Around you, a set distance; on a map you've moved, as far as the map reaches.
            val reach = here?.radius?.coerceIn(MIN_AREA, MAX_AREA)
            // Places just past the map's edge still count, so a place on the border isn't missed.
            fun onMap(list: List<PlaceInfo>) = if (here == null) list else list.filter { here.contains(it.pos, pad = 0.1) }
            try {
                if (source == SourceKind.GOOGLE) {
                    // OpenStreetMap is asked about the same words near the same spot, so phone
                    // numbers and hours can be matched up here on the phone. It's often slow, so
                    // Google's places show first and the numbers and hours follow.
                    val osmReach = maxOf(2_000.0, reach ?: 0.0).toInt()
                    val osm = async { runCatching { Osm.search(query, near, radius = osmReach, limit = 80) }.getOrNull() }
                    show(onMap(Google.browse(query, near, area = here)), query, filling = true, here = here)
                    val extra = osm.await()
                    fill { list -> if (extra == null) list else list.map { Osm.extras(it, extra) } }
                } else {
                    // The map's own places answer at once; OpenStreetMap's place search then adds
                    // addresses, phone numbers and hours, and places a little farther out.
                    val osm = async { runCatching { Osm.search(query, near, radius = (reach ?: AROUND_YOU).toInt(), limit = RESULTS) } }
                    val tileReach = minOf(reach ?: DoorConfig.TILE_SEARCH_RADIUS, DoorConfig.TILE_SEARCH_MAX_RADIUS)
                    val local = runCatching {
                        val tiles = TileStore.gather(TilePlaces.keysAround(near, tileReach), DoorConfig.TILE_SEARCH_WAIT_MS)
                        withContext(Dispatchers.Default) { onMap(TilePlaces.find(query, near, tileReach, tiles, RESULTS)) }
                    }.getOrDefault(emptyList())
                    if (local.isNotEmpty()) show(local, query, filling = true, here = here)
                    val found = osm.await()
                    when {
                        local.isEmpty() -> show(onMap(found.getOrThrow()), query, filling = false, here = here)
                        else -> fill { list -> found.getOrNull()?.let { Osm.merge(list, onMap(it), near, RESULTS) } ?: list }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RouteException) {
                _state.update { it.copy(searching = false, filling = false, message = e.userMessage) }
            }
        }
    }

    private fun show(results: List<PlaceInfo>, query: String, filling: Boolean, here: MapArea?) {
        // Around you, the map moves to show the results; on an area you picked, it stays put.
        if (here == null) mapState.following = true
        _state.update {
            it.copy(
                searching = false,
                filling = filling && results.isNotEmpty(),
                results = results,
                message = if (results.isNotEmpty()) null else if (here != null) "Nothing found for “$query” in this area." else "Nothing found for “$query” nearby.",
            )
        }
    }

    /**
     * Updates the results in place once the slower lookup answers. Places already listed keep
     * their numbers, and an open place picks up its new phone number and hours.
     */
    private fun fill(change: (List<PlaceInfo>) -> List<PlaceInfo>) {
        _state.update { s ->
            val old = s.results ?: return@update s.copy(filling = false)
            val new = change(old)
            val i = s.selected?.let { sel -> old.indexOfFirst { same(it, sel) } } ?: -1
            s.copy(filling = false, results = new, selected = if (i >= 0) new.getOrNull(i) ?: s.selected else s.selected)
        }
    }

    /** A result pin was tapped. */
    fun pick(index: Int) {
        val place = _state.value.results?.getOrNull(index) ?: return
        lookJob?.cancel()
        _state.update { it.copy(looking = false) }
        select(place)
    }

    /** A tap on the map: the place drawn there, or on Google's map, whatever Google has there. */
    fun tap(pos: LatLon, poi: PlacedPoi?) {
        val source = Sources.chosenKind()
        if (source != SourceKind.GOOGLE && poi == null) return
        // With results up, a tap on empty map does nothing: it's almost always a pin just missed,
        // and whatever Google has nearest the miss is some other place.
        if (poi == null && !_state.value.results.isNullOrEmpty()) return
        lookJob?.cancel()
        _state.update { it.copy(looking = true, message = null, source = source) }
        lookJob = viewModelScope.launch {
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
                            Osm.extras(google, extra)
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

    fun select(place: PlaceInfo) {
        photoJob?.cancel()
        mapState.following = true
        _state.update { it.copy(selected = place, photo = null, photoLoading = place.photo != null, message = null) }
        val ref = place.photo ?: return
        photoJob = viewModelScope.launch {
            val image = Google.photo(ref)?.let(Photos::decode)
            _state.update { s -> if (s.selected?.let { same(it, place) } == true) s.copy(photo = image, photoLoading = false) else s }
        }
    }

    fun closePlace() {
        photoJob?.cancel()
        // Around you, back to all the results and you; on an area you picked, the map stays put.
        mapState.following = !_state.value.here
        _state.update { it.copy(selected = null, photo = null, photoLoading = false) }
    }

    fun clearResults() {
        job?.cancel()
        lookJob?.cancel()
        _state.update { UiState(source = it.source) }
    }

    private companion object {
        const val RESULTS = 30

        /** How far a search around you reaches (meters). */
        const val AROUND_YOU = 1_500.0

        /** "Search this area" reaches at least this far, even zoomed all the way in, and at most this far. */
        const val MIN_AREA = 200.0
        const val MAX_AREA = 5_000.0

        /** The same place, before and after its phone number and hours were filled in. */
        fun same(a: PlaceInfo, b: PlaceInfo) = a.name == b.name && a.pos == b.pos && a.source == b.source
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
                if (place != selected) add(Marker(place.pos, MarkerKind.PLACE, label = "${i + 1}", tag = i))
            }
            selected?.let { sel ->
                val i = results.indexOf(sel).takeIf { it >= 0 }
                add(Marker(sel.pos, MarkerKind.PLACE_SELECTED, label = i?.let { "${it + 1}" }, tag = i))
            }
            fix?.let { add(Marker(it.pos, MarkerKind.YOU, accuracy = it.accuracy)) }
        }
        val target = when {
            selected != null -> MapTarget(center = selected.pos)
            // Results for an area you picked leave the map where you put it; following again
            // (the crosshair) goes back to you.
            state.here -> MapTarget(center = you ?: fallback ?: results.firstOrNull()?.pos ?: LatLon(40.7128, -74.0060))
            results.isNotEmpty() && you != null -> MapTarget(center = you, fit = results.take(10).map { it.pos } + you)
            results.isNotEmpty() -> MapTarget(center = results.first().pos, fit = results.take(10).map { it.pos })
            else -> MapTarget(center = you ?: fallback ?: LatLon(40.7128, -74.0060))
        }
        val onTap = remember { { pos: LatLon, poi: PlacedPoi? -> viewModel.tap(pos, poi) } }
        val onPinTap = remember { { i: Int -> viewModel.pick(i) } }
        val mapState = viewModel.mapState
        val following = mapState.following
        LaunchedEffect(following) { if (!following) viewModel.handTookOver() }
        // Offer "Search this area" once the map has moved well away from what the results cover.
        val searchedView = state.searchedView
        val moved by remember(searchedView) {
            derivedStateOf {
                val view = mapState.area()
                !mapState.following && view != null && searchedView != null && view.differsFrom(searchedView)
            }
        }
        val offerHere = moved && state.results != null && selected == null && !state.searching && !state.looking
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
                onPinTap = onPinTap,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                val note = when {
                    state.searching -> "Searching…"
                    state.looking -> "Looking that up…"
                    else -> state.message
                }
                Column(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .fillMaxWidth()
                        .padding(0.5f.gridUnitsAsDp()),
                ) {
                    note?.let {
                        LightText(
                            text = it,
                            variant = LightTextVariant.Fine,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .background(LightThemeTokens.colors.background)
                                .padding(horizontal = 0.4f.gridUnitsAsDp(), vertical = 0.2f.gridUnitsAsDp()),
                        )
                    }
                    if (offerHere) {
                        Box(modifier = Modifier.fillMaxWidth().padding(top = 0.3f.gridUnitsAsDp()), contentAlignment = Alignment.Center) {
                            TextAction(
                                label = "Search this area",
                                onClick = { viewModel.searchHere() },
                                modifier = Modifier
                                    .background(LightThemeTokens.colors.background)
                                    .padding(horizontal = 0.8f.gridUnitsAsDp()),
                            )
                        }
                    }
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
            if (state.filling && place.phone == null && place.hours == null && place in state.results.orEmpty()) StatusText("Checking for hours and a phone number…")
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
