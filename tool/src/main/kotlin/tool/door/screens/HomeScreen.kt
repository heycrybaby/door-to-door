package tool.door.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import com.thelightphone.sdk.InitialScreen
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import java.time.ZoneId
import tool.door.DoorAlerts
import tool.door.store.DoorStore
import tool.door.store.Place
import tool.door.text.Words
import tool.door.trip.TripSession
import tool.door.ui.BigItem
import tool.door.ui.DoorFrame
import tool.door.ui.DoorScreen
import tool.door.ui.DoorViewModel
import tool.door.ui.SectionLabel
import tool.door.ui.TwoLineRow
import tool.door.ui.WheelScroll

class HomeViewModel : DoorViewModel<Unit>() {
    val trip = TripSession.state
    val home = DoorStore.home
    val work = DoorStore.work
    val recents = DoorStore.recents

    /** A trip saved from last time opens by itself once, when the tool starts. */
    var checkedForTrip = false
}

@InitialScreen
class HomeScreen(activity: SealedLightActivity) : DoorScreen<Unit, HomeViewModel>(activity) {
    override val viewModelClass: Class<HomeViewModel> get() = HomeViewModel::class.java

    override fun createViewModel() = HomeViewModel()

    private fun openTrip() = navigateTo(::TripScreen)

    private fun onBack(back: Back) {
        if (back == Back.ToTrip) openTrip()
    }

    private fun planTo(place: Place) = navigateTo({ OptionsScreen(it, place) }, ::onBack)

    private fun search(purpose: SearchPurpose) = navigateTo({ SearchScreen(it, purpose) }, ::onBack)

    @Composable
    override fun Content() {
        val trip by viewModel.trip.collectAsState()
        val home by viewModel.home.collectAsState()
        val work by viewModel.work.collectAsState()
        val recents by viewModel.recents.collectAsState()
        val alert by DoorAlerts.received.collectAsState()
        val scroll = rememberScrollState()
        WheelScroll(viewModel.wheel, scroll)

        LaunchedEffect(Unit) {
            if (!viewModel.checkedForTrip) {
                viewModel.checkedForTrip = true
                if (TripSession.state.value != null) openTrip()
            }
        }
        // The wake-up alert brought the tool forward: show the trip, or drop an alert for a trip
        // that has already ended.
        LaunchedEffect(alert) {
            if (alert == null) return@LaunchedEffect
            if (TripSession.state.value != null) openTrip() else DoorAlerts.dismiss()
        }

        DoorFrame(
            title = "Door to Door",
            rightButton = LightBarButton.LightIcon(
                LightIcons.SETTINGS,
                onClick = { navigateTo(::SettingsScreen) },
                contentDescription = "Settings",
            ),
        ) {
            LightScrollView(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                scrollState = scroll,
            ) {
                trip?.let { t ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .lightClickable { openTrip() }
                            .padding(top = 0.25f.gridUnitsAsDp(), bottom = 0.75f.gridUnitsAsDp()),
                    ) {
                        LightText(
                            text = "TRIP IN PROGRESS · ARRIVE ${Words.clock(t.itinerary.end, ZoneId.systemDefault())}",
                            variant = LightTextVariant.Detail,
                            lighten = true,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        LightText(
                            text = t.destination.name,
                            variant = LightTextVariant.Copy,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                BigItem("Where to?", onClick = { search(SearchPurpose.DESTINATION) })
                BigItem("Map", onClick = { navigateTo(::MapScreen, ::onBack) })
                BigItem("Home", onClick = {
                    val place = home
                    if (place != null) planTo(place) else search(SearchPurpose.SET_HOME)
                })
                BigItem("Work", onClick = {
                    val place = work
                    if (place != null) planTo(place) else search(SearchPurpose.SET_WORK)
                })
                if (recents.isNotEmpty()) {
                    SectionLabel("Recent")
                    recents.forEach { place ->
                        TwoLineRow(title = place.name, subtitle = place.detail, onClick = { planTo(place) })
                    }
                }
            }
        }
    }
}
