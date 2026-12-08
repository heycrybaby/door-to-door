package tool.door.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightBottomBarItem
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIconConfiguration
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarButton
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.flow.SharedFlow
import tool.door.api.Mode
import tool.door.trip.Turn

/*
 * Door to Door's building blocks, made from Light's own UI kit (LightText, LightTopBar,
 * LightBottomBar, grid units, the Directions icons) so the tool reads like the rest of LightOS.
 */

/** Height of one list row, in Light grid units (27 across the screen). */
const val ROW_UNITS = 5f

@Composable
fun DoorTheme(content: @Composable () -> Unit) {
    val colors by LightThemeController.colors.collectAsState()
    LightTheme(colors = colors) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(LightThemeTokens.colors.background),
        ) {
            content()
        }
    }
}

/** Top bar, a padded body, and an optional bottom bar, like every LightOS tool screen. */
@Composable
fun DoorFrame(
    title: String? = null,
    onBack: (() -> Unit)? = null,
    center: LightTopBarCenter? = title?.let { LightTopBarCenter.Text(it) },
    rightButton: LightTopBarButton? = null,
    bottomBar: List<LightBottomBarItem?>? = null,
    padBody: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    DoorTheme {
        Column(modifier = Modifier.fillMaxSize()) {
            LightTopBar(
                leftButton = onBack?.let { back ->
                    LightBarButton.LightIcon(LightIcons.BACK, onClick = back, contentDescription = "Back")
                },
                center = center,
                rightButton = rightButton,
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = if (padBody) 1f.gridUnitsAsDp() else 0f.gridUnitsAsDp()),
                content = content,
            )
            if (bottomBar != null) {
                LightBottomBar(items = bottomBar)
            }
        }
    }
}

/** A place, route or setting: name on top, detail underneath. Fixed height. */
@Composable
fun TwoLineRow(
    title: String,
    subtitle: String?,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    icon: LightIconConfiguration? = null,
    highlighted: Boolean = false,
    dimmed: Boolean = false,
    subtitleContent: (@Composable () -> Unit)? = null,
) {
    val clickable = if (onClick != null) Modifier.lightClickable(onClick = onClick) else Modifier
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(ROW_UNITS.gridUnitsAsDp())
            .then(clickable),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(1f.gridUnitsAsDp()),
    ) {
        if (icon != null) LightIcon(icon, size = 1.6f, contentDescription = null)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
            LightText(
                text = title,
                variant = LightTextVariant.Copy,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                underline = highlighted,
                lighten = dimmed,
            )
            when {
                subtitleContent != null -> subtitleContent()
                !subtitle.isNullOrBlank() -> LightText(
                    text = subtitle,
                    variant = LightTextVariant.Fine,
                    lighten = true,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** A large menu line, like the LightOS tools list. Underlined when it's the one chosen. */
@Composable
fun BigItem(label: String, onClick: (() -> Unit)?, dimmed: Boolean = false, selected: Boolean = false) {
    val clickable = if (onClick != null) Modifier.lightClickable(onClick = onClick) else Modifier
    LightText(
        text = label,
        variant = LightTextVariant.Heading,
        lighten = dimmed,
        underline = selected,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .fillMaxWidth()
            .then(clickable)
            .padding(vertical = 0.5f.gridUnitsAsDp()),
    )
}

/** An uppercase text button. Grey when it can't be used, underlined when it's switched on. */
@Composable
fun TextAction(
    label: String,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    variant: LightTextVariant = LightTextVariant.Detail,
) {
    val clickable = if (onClick != null) Modifier.lightClickable(onClick = onClick) else Modifier
    LightText(
        text = label.uppercase(),
        variant = variant,
        underline = selected,
        lighten = onClick == null,
        maxLines = 1,
        modifier = modifier
            .then(clickable)
            .padding(vertical = 0.6f.gridUnitsAsDp()),
    )
}

@Composable
fun ActionRow(content: @Composable RowScope.() -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(1.5f.gridUnitsAsDp()),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    LightText(
        text = text.uppercase(),
        variant = LightTextVariant.Detail,
        lighten = true,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.padding(top = 0.75f.gridUnitsAsDp(), bottom = 0.25f.gridUnitsAsDp()),
    )
}

@Composable
fun StatusText(text: String, modifier: Modifier = Modifier, maxLines: Int = 2) {
    LightText(
        text = text,
        variant = LightTextVariant.Fine,
        lighten = true,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.padding(vertical = 0.4f.gridUnitsAsDp()),
    )
}

/** Empty states and errors: a sentence, and the one thing to do about it. */
@Composable
fun MessageBlock(message: String, actionLabel: String? = null, onAction: (() -> Unit)? = null) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 1f.gridUnitsAsDp()),
    ) {
        LightText(text = message, variant = LightTextVariant.Copy, lighten = true)
        if (actionLabel != null && onAction != null) {
            TextAction(
                label = actionLabel,
                onClick = onAction,
                modifier = Modifier.padding(top = 0.5f.gridUnitsAsDp()),
            )
        }
    }
}

/** Scrolls [state] when the LP3's scroll wheel turns. */
@Composable
fun WheelScroll(wheel: SharedFlow<Int>, state: ScrollableState) {
    val stepDp = 2.5f.gridUnitsAsDp()
    val stepPx = with(LocalDensity.current) { stepDp.toPx() }
    LaunchedEffect(wheel, state, stepPx) {
        wheel.collect { steps -> state.scrollBy(steps * stepPx) }
    }
}

/** The route in one line of icons: walk 5 › L › G › walk 6. */
@Composable
fun ModeChips(chips: List<Pair<Mode, String>>, trailing: String? = null) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(0.3f.gridUnitsAsDp()),
    ) {
        chips.forEachIndexed { i, (mode, label) ->
            if (i > 0) LightText(text = "›", variant = LightTextVariant.Fine, lighten = true)
            LightIcon(modeIcon(mode), size = 1.2f, contentDescription = mode.label)
            LightText(
                text = label,
                variant = LightTextVariant.Fine,
                lighten = mode == Mode.WALK,
                maxLines = 1,
            )
        }
        if (trailing != null) {
            LightText(
                text = trailing,
                variant = LightTextVariant.Detail,
                maxLines = 1,
                modifier = Modifier.padding(start = 0.5f.gridUnitsAsDp()),
            )
        }
    }
}

fun modeIcon(mode: Mode): LightIconConfiguration = when (mode) {
    Mode.WALK, Mode.BIKE, Mode.CAR -> LightIcons.DIRECTIONS_PEDESTRIAN
    Mode.SUBWAY -> LightIcons.DIRECTIONS_SUBWAY
    Mode.BUS -> LightIcons.DIRECTIONS_BUS
    Mode.RAIL, Mode.TRAM, Mode.TRANSIT -> LightIcons.DIRECTIONS_TRAIN
    Mode.FERRY -> LightIcons.DIRECTIONS_FERRY
}

fun turnIcon(turn: Turn): LightIconConfiguration = when (turn) {
    Turn.LEFT, Turn.SHARP_LEFT -> LightIcons.DIRECTIONS_LEFT
    Turn.RIGHT, Turn.SHARP_RIGHT -> LightIcons.DIRECTIONS_RIGHT
    Turn.SLIGHT_LEFT -> LightIcons.DIRECTIONS_SLIGHT_LEFT
    Turn.SLIGHT_RIGHT -> LightIcons.DIRECTIONS_SLIGHT_RIGHT
    Turn.UTURN_LEFT -> LightIcons.DIRECTIONS_U_TURN_LEFT
    Turn.UTURN_RIGHT -> LightIcons.DIRECTIONS_U_TURN_RIGHT
    Turn.ROUNDABOUT -> LightIcons.DIRECTIONS_ROUNDABOUT
    Turn.ARRIVE -> LightIcons.DIRECTIONS_ARRIVAL
    Turn.ENTER_STATION -> LightIcons.DIRECTIONS_SUBWAY
    Turn.BUS_STOP -> LightIcons.DIRECTIONS_BUS
    Turn.DEPART, Turn.STRAIGHT, Turn.STAIRS, Turn.ELEVATOR -> LightIcons.DIRECTIONS_STRAIGHT
}

/** null when [enabled] is false, so text actions grey out. */
fun action(enabled: Boolean, block: () -> Unit): (() -> Unit)? = if (enabled) block else null

/** A word in the bottom bar, grey and inert when it can't be used. */
fun barText(label: String, enabled: Boolean = true, onClick: () -> Unit): LightBarButton =
    LightBarButton.Text(label, enabled = enabled, onClick = onClick)
