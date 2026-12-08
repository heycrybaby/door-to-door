package tool.door.screens

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.gridUnitsAsDp
import tool.door.DoorConfig
import tool.door.api.Google
import tool.door.api.SourceKind
import tool.door.api.Transitous
import com.thelightphone.sdk.textentry.LightTextEditResult
import tool.door.location.LocationFeed
import tool.door.store.Quota
import tool.door.ui.map.GoogleTiles
import tool.door.store.DoorStore
import tool.door.store.WalkSpeed
import tool.door.ui.Door
import tool.door.ui.DoorFrame
import tool.door.ui.DoorScreen
import tool.door.ui.DoorViewModel
import tool.door.ui.SectionLabel
import tool.door.ui.TwoLineRow
import tool.door.ui.WheelScroll

class SettingsViewModel : DoorViewModel<Unit>() {
    val settings = DoorStore.settings
    val home = DoorStore.home
    val work = DoorStore.work
    val recents = DoorStore.recents
}

class SettingsScreen(activity: SealedLightActivity) : DoorScreen<Unit, SettingsViewModel>(activity) {
    override val viewModelClass: Class<SettingsViewModel> get() = SettingsViewModel::class.java

    override fun createViewModel() = SettingsViewModel()

    private fun onOff(on: Boolean) = if (on) "On" else "Off"

    /** Types the Google key in once; switching to Google after a first key. */
    private fun enterKey(thenUseGoogle: Boolean) {
        editText(
            title = "Google API key",
            text = DoorStore.settings.value.googleKey,
            singleLine = true,
            autoCapitalize = false,
            submitLabel = "SAVE",
        ) { result ->
            if (result is LightTextEditResult.Submitted) {
                val key = result.text.trim().filterNot { it.isWhitespace() }
                DoorStore.updateSettings {
                    it.copy(
                        googleKey = key,
                        source = if (thenUseGoogle && key.isNotEmpty()) SourceKind.GOOGLE else if (key.isEmpty()) SourceKind.TRANSITOUS else it.source,
                    )
                }
            }
        }
    }

    private fun masked(key: String): String = when {
        key.isBlank() -> "Not set"
        key.length < 12 -> "Set"
        else -> key.take(4) + "…" + key.takeLast(4)
    }

    @Composable
    override fun Content() {
        val settings by viewModel.settings.collectAsState()
        val home by viewModel.home.collectAsState()
        val work by viewModel.work.collectAsState()
        val recents by viewModel.recents.collectAsState()
        val scroll = rememberScrollState()
        WheelScroll(viewModel.wheel, scroll)

        DoorFrame(title = "Settings", onBack = { goBack() }) {
            LightScrollView(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                scrollState = scroll,
            ) {
                SectionLabel("Places")
                TwoLineRow(
                    title = "Home",
                    subtitle = home?.name ?: "Not set",
                    onClick = { navigateTo({ SearchScreen(it, SearchPurpose.SET_HOME) }) },
                )
                TwoLineRow(
                    title = "Work",
                    subtitle = work?.name ?: "Not set",
                    onClick = { navigateTo({ SearchScreen(it, SearchPurpose.SET_WORK) }) },
                )
                TwoLineRow(
                    title = "Clear recent places",
                    subtitle = if (recents.isEmpty()) "None" else "${recents.size} saved",
                    onClick = if (recents.isEmpty()) null else ({ DoorStore.clearRecents() }),
                    dimmed = recents.isEmpty(),
                )

                SectionLabel("Routes")
                TwoLineRow(
                    title = "Routes, places and map",
                    subtitle = if (settings.source == SourceKind.GOOGLE && settings.googleKey.isNotBlank()) {
                        "Google Maps, on your key"
                    } else {
                        "Transitous and OpenStreetMap"
                    },
                    onClick = {
                        when {
                            settings.source == SourceKind.GOOGLE ->
                                DoorStore.updateSettings { it.copy(source = SourceKind.TRANSITOUS) }
                            settings.googleKey.isBlank() -> enterKey(thenUseGoogle = true)
                            else -> DoorStore.updateSettings { it.copy(source = SourceKind.GOOGLE) }
                        }
                    },
                )
                TwoLineRow(
                    title = "Google API key",
                    subtitle = masked(settings.googleKey).let { shown ->
                        val key = settings.googleKey
                        if (key.isNotBlank() && !(key.startsWith("AIza") && key.length == 39)) {
                            "$shown · that doesn't look like a Google key"
                        } else {
                            shown
                        }
                    },
                    onClick = { enterKey(thenUseGoogle = settings.googleKey.isBlank()) },
                )
                if (settings.googleKey.isNotBlank()) {
                    LightText(
                        text = "Google today: ${Quota.used(Google.ROUTES)} of ${DoorConfig.GOOGLE_ROUTES_PER_DAY} route searches, " +
                            "${Quota.used(Google.SEARCHES)} of ${DoorConfig.GOOGLE_SEARCHES_PER_DAY} place searches, " +
                            "${Quota.used(GoogleTiles.TILES)} of ${DoorConfig.GOOGLE_TILES_PER_DAY} map tiles, " +
                            "${Quota.used(Google.PHOTOS)} of ${DoorConfig.GOOGLE_PHOTOS_PER_DAY} photos",
                        variant = LightTextVariant.Fine,
                        lighten = true,
                        modifier = Modifier.padding(bottom = 0.75f.gridUnitsAsDp()),
                    )
                }
                TwoLineRow(
                    title = "Walking speed",
                    subtitle = settings.walkSpeed.label,
                    onClick = {
                        DoorStore.updateSettings {
                            it.copy(walkSpeed = WalkSpeed.entries[(it.walkSpeed.ordinal + 1) % WalkSpeed.entries.size])
                        }
                    },
                )
                TwoLineRow(
                    title = "Step-free routes",
                    subtitle = when {
                        !settings.stepFree -> "Off"
                        settings.source == SourceKind.GOOGLE -> "On, with Transitous only: Google can't do this"
                        else -> "On: elevators and ramps only"
                    },
                    onClick = { DoorStore.updateSettings { it.copy(stepFree = !it.stepFree) } },
                )

                SectionLabel("During a trip")
                TwoLineRow(
                    title = "Wake me before my stop",
                    subtitle = onOff(settings.wakeBeforeStop),
                    onClick = { DoorStore.updateSettings { it.copy(wakeBeforeStop = !it.wakeBeforeStop) } },
                )
                TwoLineRow(
                    title = "Buzz at turns and stops",
                    subtitle = onOff(settings.vibrate),
                    onClick = { DoorStore.updateSettings { it.copy(vibrate = !it.vibrate) } },
                )
                TwoLineRow(
                    title = "Keep the screen on",
                    subtitle = onOff(settings.keepScreenOn),
                    onClick = { DoorStore.updateSettings { it.copy(keepScreenOn = !it.keepScreenOn) } },
                )
                // LightOS keeps tools grey; BrightControl can show this one in color. Nothing here
                // can tell whether it does, so this switch says so.
                TwoLineRow(
                    title = "Color accents",
                    subtitle = if (settings.colorAccents) "On: pink search results. Set Door to Door to Color in BrightControl" else "Off",
                    onClick = { DoorStore.updateSettings { it.copy(colorAccents = !it.colorAccents) } },
                )
                TwoLineRow(
                    title = "Map",
                    subtitle = when {
                        settings.northUp -> "North up"
                        settings.source == SourceKind.GOOGLE -> "Turns with you; Google's map stays north up"
                        else -> "Turns with you"
                    },
                    onClick = { DoorStore.updateSettings { it.copy(northUp = !it.northUp) } },
                )

                SectionLabel("Display")
                TwoLineRow(
                    title = "Distances",
                    subtitle = if (settings.metric) "Meters" else "Feet and miles",
                    onClick = { DoorStore.updateSettings { it.copy(metric = !it.metric) } },
                )
                TwoLineRow(
                    title = "Theme",
                    subtitle = if (settings.dark) "Dark" else "Light",
                    onClick = {
                        DoorStore.updateSettings { it.copy(dark = !it.dark) }
                        Door.applyTheme(DoorStore.settings.value.dark)
                    },
                )

                SectionLabel("About")
                LightText(
                    text = "Door to Door ${DoorConfig.VERSION}",
                    variant = LightTextVariant.Fine,
                    lighten = true,
                )
                LocationFeed.typicalGapSeconds?.let { gap ->
                    LightText(
                        text = "GPS on this phone: a new position about every ${"%.1f".format(java.util.Locale.US, gap)} s",
                        variant = LightTextVariant.Fine,
                        lighten = true,
                    )
                }
                LightText(
                    text = "Transitous route searches left today: ${Transitous.plansLeftToday} of ${DoorConfig.MAX_PLANS_PER_DAY}",
                    variant = LightTextVariant.Fine,
                    lighten = true,
                )
                LightText(
                    text = "${DoorConfig.TRANSITOUS_CREDIT}\n${DoorConfig.MAP_CREDIT}\nTransitous and the OSM US tiles are free, community-run services: please use them lightly.\n" +
                        "With Google switched on, routes, places and the map come from Google Maps, billed to your key past Google's free monthly amounts.",
                    variant = LightTextVariant.Fine,
                    lighten = true,
                    modifier = Modifier.padding(top = 0.5f.gridUnitsAsDp(), bottom = 1f.gridUnitsAsDp()),
                )
            }
        }
    }
}
