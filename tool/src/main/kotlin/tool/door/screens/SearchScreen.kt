package tool.door.screens

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.textentry.LightTextEditResult
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightTopBarCenter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tool.door.api.LatLon
import tool.door.api.SourceKind
import tool.door.api.Sources
import tool.door.api.RouteException
import tool.door.location.LocationFeed
import tool.door.store.DoorStore
import tool.door.store.Place
import tool.door.ui.DoorFrame
import tool.door.ui.DoorScreen
import tool.door.ui.DoorViewModel
import tool.door.ui.MessageBlock
import tool.door.ui.SectionLabel
import tool.door.ui.StatusText
import tool.door.ui.TwoLineRow
import tool.door.ui.WheelScroll

class SearchViewModel(val purpose: SearchPurpose) : DoorViewModel<Back>() {
    data class UiState(
        val query: String = "",
        val loading: Boolean = false,
        val results: List<Place>? = null,
        val error: String? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    val home = DoorStore.home
    val work = DoorStore.work
    val recents = DoorStore.recents

    /** The keyboard opens by itself once, when the screen first shows. */
    var keyboardShown = false

    /** Who answered the last search, for the credit under the results. */
    var searchedWith: SourceKind = SourceKind.TRANSITOUS
        private set

    /** Results lean toward here: the last GPS fix, else the phone's default location. */
    private var near: LatLon? = LocationFeed.fix.value?.pos
    private var job: Job? = null

    init {
        if (near == null) {
            viewModelScope.launch { near = runCatching { LocationFeed.defaultLocation() }.getOrNull() }
        }
    }

    fun search(text: String) {
        val query = text.trim()
        if (query.isEmpty()) return
        job?.cancel()
        _state.value = UiState(query = query, loading = true)
        val source = Sources.chosen()
        searchedWith = source.kind
        job = viewModelScope.launch {
            try {
                val matches = source.geocode(query, near)
                _state.update { it.copy(loading = false, results = matches.map(Place::from)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RouteException) {
                _state.update { it.copy(loading = false, error = e.userMessage) }
            }
        }
    }
}

/** Finds a place by name, address or station, for one of the [SearchPurpose]s. */
class SearchScreen(activity: SealedLightActivity, private val purpose: SearchPurpose) :
    DoorScreen<Back, SearchViewModel>(activity) {

    override val viewModelClass: Class<SearchViewModel> get() = SearchViewModel::class.java

    override fun createViewModel() = SearchViewModel(purpose)

    private fun openKeyboard(leaveIfCancelled: Boolean) {
        editText(
            title = purpose.title,
            text = viewModel.state.value.query,
            singleLine = true,
            autoCapitalize = true,
            submitLabel = "SEARCH",
        ) { result ->
            when (result) {
                is LightTextEditResult.Submitted -> viewModel.search(result.text)
                LightTextEditResult.Cancelled ->
                    if (leaveIfCancelled && viewModel.state.value.query.isEmpty() && !hasShortcuts()) goBack()
                is LightTextEditResult.BottomBarItem -> Unit
            }
        }
    }

    private fun hasShortcuts(): Boolean = when (purpose) {
        SearchPurpose.DESTINATION -> viewModel.recents.value.isNotEmpty() ||
            viewModel.home.value != null || viewModel.work.value != null
        SearchPurpose.ORIGIN -> true
        SearchPurpose.SET_HOME -> viewModel.home.value != null
        SearchPurpose.SET_WORK -> viewModel.work.value != null
    }

    private fun pick(place: Place?) {
        when (purpose) {
            SearchPurpose.DESTINATION -> if (place != null) {
                navigateTo({ OptionsScreen(it, place) }) { back -> if (back == Back.ToTrip) goBack(Back.ToTrip) }
            }
            SearchPurpose.ORIGIN -> goBack(Back.Picked(place))
            SearchPurpose.SET_HOME -> {
                DoorStore.setHome(place)
                goBack()
            }
            SearchPurpose.SET_WORK -> {
                DoorStore.setWork(place)
                goBack()
            }
        }
    }

    @Composable
    override fun Content() {
        val state by viewModel.state.collectAsState()
        val home by viewModel.home.collectAsState()
        val work by viewModel.work.collectAsState()
        val recents by viewModel.recents.collectAsState()
        val scroll = rememberScrollState()
        WheelScroll(viewModel.wheel, scroll)
        LaunchedEffect(Unit) {
            if (!viewModel.keyboardShown) {
                viewModel.keyboardShown = true
                openKeyboard(leaveIfCancelled = true)
            }
        }
        val results = state.results
        val error = state.error

        DoorFrame(
            center = LightTopBarCenter.Text(
                text = if (state.query.isEmpty()) purpose.title else "“${state.query}”",
                onClick = { openKeyboard(leaveIfCancelled = false) },
            ),
            onBack = { goBack() },
            rightButton = LightBarButton.LightIcon(
                LightIcons.SEARCH,
                onClick = { openKeyboard(leaveIfCancelled = false) },
                contentDescription = "Search",
            ),
        ) {
            LightScrollView(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                scrollState = scroll,
            ) {
                when {
                    state.loading -> StatusText("Searching…")
                    error != null -> MessageBlock(error, "Try again") { viewModel.search(state.query) }
                    results != null && results.isEmpty() ->
                        MessageBlock("Nothing found for “${state.query}”.", "Search again") {
                            openKeyboard(leaveIfCancelled = false)
                        }
                    results != null -> {
                        results.forEach { place ->
                            TwoLineRow(title = place.name, subtitle = place.detail, onClick = { pick(place) })
                        }
                        if (viewModel.searchedWith == SourceKind.GOOGLE) StatusText("Results from Google Maps")
                    }
                    else -> Shortcuts(home, work, recents)
                }
            }
        }
    }

    /** Before searching: the quick picks that fit why the search is open. */
    @Composable
    private fun Shortcuts(home: Place?, work: Place?, recents: List<Place>) {
        when (purpose) {
            SearchPurpose.ORIGIN -> {
                TwoLineRow(title = "Your location", subtitle = "Where the phone is now", onClick = { pick(null) })
                home?.let { TwoLineRow(title = "Home", subtitle = it.name, onClick = { pick(it) }) }
                work?.let { TwoLineRow(title = "Work", subtitle = it.name, onClick = { pick(it) }) }
            }
            SearchPurpose.DESTINATION -> {
                home?.let { TwoLineRow(title = "Home", subtitle = it.name, onClick = { pick(it) }) }
                work?.let { TwoLineRow(title = "Work", subtitle = it.name, onClick = { pick(it) }) }
            }
            SearchPurpose.SET_HOME -> home?.let {
                TwoLineRow(title = "Remove home", subtitle = it.name, onClick = { pick(null) })
            }
            SearchPurpose.SET_WORK -> work?.let {
                TwoLineRow(title = "Remove work", subtitle = it.name, onClick = { pick(null) })
            }
        }
        if (purpose == SearchPurpose.DESTINATION || purpose == SearchPurpose.ORIGIN) {
            if (recents.isNotEmpty()) {
                SectionLabel("Recent")
                recents.forEach { place -> TwoLineRow(title = place.name, subtitle = place.detail, onClick = { pick(place) }) }
            }
        }
        MessageBlock(purpose.prompt, "Search") { openKeyboard(leaveIfCancelled = false) }
    }
}
