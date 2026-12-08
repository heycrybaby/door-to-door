package tool.door.screens

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.gridUnitsAsDp
import tool.door.api.Itinerary
import tool.door.text.Words
import tool.door.ui.DoorFrame
import tool.door.ui.DoorScreen
import tool.door.ui.DoorViewModel
import tool.door.ui.SectionLabel
import tool.door.ui.WheelScroll

class AlertsViewModel : DoorViewModel<Unit>()

/** The agencies' service alerts for the lines on this route, in full. */
class AlertsScreen(activity: SealedLightActivity, private val itinerary: Itinerary) :
    DoorScreen<Unit, AlertsViewModel>(activity) {

    override val viewModelClass: Class<AlertsViewModel> get() = AlertsViewModel::class.java

    override fun createViewModel() = AlertsViewModel()

    @Composable
    override fun Content() {
        val scroll = rememberScrollState()
        WheelScroll(viewModel.wheel, scroll)
        DoorFrame(title = "Service alerts", onBack = { goBack() }) {
            LightScrollView(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                scrollState = scroll,
            ) {
                val seen = HashSet<String>()
                itinerary.legs.forEach { leg ->
                    val alerts = leg.allAlerts.filter { seen.add(it.header + it.description) }
                    if (alerts.isEmpty()) return@forEach
                    SectionLabel(if (leg.isTransit) Words.line(leg) else "Stations on the way")
                    alerts.forEach { alert ->
                        LightText(text = alert.header, variant = LightTextVariant.Copy)
                        if (alert.description.isNotBlank() && alert.description != alert.header) {
                            LightText(
                                text = alert.description,
                                variant = LightTextVariant.Fine,
                                lighten = true,
                                modifier = Modifier.padding(top = 0.25f.gridUnitsAsDp(), bottom = 0.75f.gridUnitsAsDp()),
                            )
                        }
                    }
                }
                if (seen.isEmpty()) {
                    LightText(text = "No alerts for this route.", variant = LightTextVariant.Copy, lighten = true)
                }
            }
        }
    }
}
