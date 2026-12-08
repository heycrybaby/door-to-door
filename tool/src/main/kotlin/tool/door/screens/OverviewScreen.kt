package tool.door.screens

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import java.time.ZoneId
import tool.door.api.Itinerary
import tool.door.api.Leg
import tool.door.api.SourceKind
import tool.door.store.DoorStore
import tool.door.store.Place
import tool.door.text.Words
import tool.door.trip.Engine
import tool.door.trip.Instructions
import tool.door.trip.TripScene
import tool.door.trip.TripSession
import tool.door.ui.DoorFrame
import tool.door.ui.DoorScreen
import tool.door.ui.DoorViewModel
import tool.door.ui.TwoLineRow
import tool.door.ui.WheelScroll
import tool.door.ui.barText
import tool.door.ui.map.LiveMap
import tool.door.ui.map.MapState
import tool.door.ui.modeIcon

class OverviewViewModel : DoorViewModel<Back>()

/** One route, leg by leg, on a map of the whole trip. START begins guidance. */
class OverviewScreen(
    activity: SealedLightActivity,
    private val itinerary: Itinerary,
    private val destination: Place,
    private val origin: Place?,
) : DoorScreen<Back, OverviewViewModel>(activity) {

    override val viewModelClass: Class<OverviewViewModel> get() = OverviewViewModel::class.java

    override fun createViewModel() = OverviewViewModel()

    private fun start() {
        TripSession.start(itinerary, destination, origin)
        goBack(Back.ToTrip)
    }

    @Composable
    override fun Content() {
        val zone = ZoneId.systemDefault()
        val scene = remember(itinerary) { TripScene.overview(Engine(itinerary)) }
        val mapState = remember { MapState(initialZoom = 14.0) }
        val scroll = rememberScrollState()
        WheelScroll(viewModel.wheel, scroll)
        val transfers = when (itinerary.transfers) {
            0 -> if (itinerary.transitLegs.isEmpty()) "walk" else "no transfers"
            1 -> "1 transfer"
            else -> "${itinerary.transfers} transfers"
        }

        DoorFrame(
            center = LightTopBarCenter.TwoLineDetail(
                "ARRIVE ${Words.clock(itinerary.end, zone)}",
                "${Words.duration(itinerary.seconds)} · $transfers",
            ),
            onBack = { goBack() },
            bottomBar = listOf(barText("START") { start() }),
            padBody = false,
        ) {
            LiveMap(
                target = scene.target,
                routes = scene.routes,
                markers = scene.markers,
                state = mapState,
                google = itinerary.source == SourceKind.GOOGLE,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(10f.gridUnitsAsDp()),
            )
            LightScrollView(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(start = 1f.gridUnitsAsDp(), top = 0.5f.gridUnitsAsDp()),
                scrollState = scroll,
            ) {
                LegRows(itinerary, destination.name, zone)
                val alerts = itinerary.alertCount
                if (alerts > 0) {
                    TwoLineRow(
                        title = if (alerts == 1) "1 service alert" else "$alerts service alerts",
                        subtitle = itinerary.legs.flatMap { it.allAlerts }.firstOrNull()?.header,
                        icon = LightIcons.EMERGENCY,
                        onClick = { navigateTo({ AlertsScreen(it, itinerary) }) },
                    )
                }
            }
        }
    }
}

/** Each leg as a row: what to do, when, and for how long. */
@Composable
fun LegRows(itinerary: Itinerary, destinationName: String, zone: ZoneId, current: Int = -1) {
    val legs = itinerary.legs
    val metric = DoorStore.settings.value.metric
    legs.forEachIndexed { i, leg ->
        if (!leg.isTransit && leg.seconds < 60 && i != legs.lastIndex && i != 0) return@forEachIndexed
        TwoLineRow(
            title = Words.legTitle(leg, destinationName, legs.getOrNull(i - 1), legs.getOrNull(i + 1)),
            subtitle = legDetail(leg, legs.getOrNull(i - 1), legs.getOrNull(i + 1), zone, metric),
            icon = modeIcon(leg.mode),
            onClick = null,
            highlighted = i == current,
            dimmed = current >= 0 && i < current,
        )
    }
}

/** "6:10 · 5 min · 0.2 mi" for a walk; "6:15 · 7 stops · off at Fulton St · Live" for a ride. */
fun legDetail(leg: Leg, previous: Leg?, next: Leg?, zone: ZoneId, metric: Boolean): String {
    val at = Words.clock(leg.departs, zone)
    if (!leg.isTransit) {
        val parts = mutableListOf(at, Words.duration(leg.seconds))
        leg.distance?.takeIf { it > 0 }?.let { parts += Words.distance(it, metric) }
        if (previous?.isTransit == true && next?.isTransit == true &&
            Instructions.stationName(previous.to.name) == Instructions.stationName(next.from.name)
        ) {
            parts += "same station"
        }
        return parts.joinToString(" · ")
    }
    if (leg.cancelled) return "$at · Cancelled"
    val parts = mutableListOf(at, Words.stops(leg.rideStops), "off at ${Words.shortStop(leg.to.name)}")
    if (leg.from.liveDeparture || leg.realTime) {
        val scheduled = leg.from.scheduledDeparture ?: leg.scheduledStart
        val late = java.time.Duration.between(scheduled, leg.departs).seconds
        parts += if (late >= 60 || late <= -60) "Live, ${Words.delay(late).lowercase()}" else "Live"
    }
    return parts.joinToString(" · ")
}
