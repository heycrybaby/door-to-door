package tool.door.screens

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.gridUnitsAsDp
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tool.door.text.Words
import tool.door.ui.ActionRow
import tool.door.ui.BigItem
import tool.door.ui.DoorFrame
import tool.door.ui.DoorScreen
import tool.door.ui.DoorViewModel
import tool.door.ui.StatusText
import tool.door.ui.TextAction
import tool.door.ui.barText

class TimeViewModel(initial: TimeChoice) : DoorViewModel<TimeChoice>() {
    private val _mode = MutableStateFlow(initial.mode)
    val mode: StateFlow<TimeMode> = _mode.asStateFlow()

    private val _time = MutableStateFlow(initial.time ?: soon())
    val time: StateFlow<Instant> = _time.asStateFlow()

    fun setMode(mode: TimeMode) {
        _mode.value = mode
    }

    /** Moves the time by [minutes], never into the past. */
    fun shift(minutes: Long) {
        val moved = _time.value.plus(minutes, ChronoUnit.MINUTES)
        _time.value = if (moved.isBefore(Instant.now())) soon() else moved
    }

    fun choice(): TimeChoice = if (_mode.value == TimeMode.NOW) TimeChoice.NOW else TimeChoice(_mode.value, _time.value)

    /** A quarter hour from now, on a five-minute mark. */
    private fun soon(): Instant {
        val t = Instant.now().plus(15, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MINUTES)
        val minute = t.atZone(ZoneId.systemDefault()).minute
        return t.plus(((5 - minute % 5) % 5).toLong(), ChronoUnit.MINUTES)
    }
}

/** Leave now, depart at, or arrive by. The wheel moves the time five minutes a click. */
class TimeScreen(activity: SealedLightActivity, private val initial: TimeChoice) :
    DoorScreen<TimeChoice, TimeViewModel>(activity) {

    override val viewModelClass: Class<TimeViewModel> get() = TimeViewModel::class.java

    override fun createViewModel() = TimeViewModel(initial)

    @Composable
    override fun Content() {
        val mode by viewModel.mode.collectAsState()
        val time by viewModel.time.collectAsState()
        val zone = ZoneId.systemDefault()
        LaunchedEffect(Unit) {
            viewModel.wheel.collect { steps -> if (viewModel.mode.value != TimeMode.NOW) viewModel.shift(steps * 5L) }
        }

        DoorFrame(
            title = "When",
            onBack = { goBack() },
            bottomBar = listOf(barText("DONE") { goBack(viewModel.choice()) }),
        ) {
            TimeMode.entries.forEach { m ->
                BigItem(
                    label = m.label,
                    onClick = { viewModel.setMode(m) },
                    dimmed = m != mode,
                    selected = m == mode,
                )
            }
            if (mode != TimeMode.NOW) {
                LightText(
                    text = Words.dayAndTime(time, zone),
                    variant = LightTextVariant.Subtitle,
                    modifier = Modifier.padding(top = 1f.gridUnitsAsDp()),
                )
                ActionRow {
                    TextAction("− 15 min", onClick = { viewModel.shift(-15) })
                    TextAction("+ 15 min", onClick = { viewModel.shift(15) })
                    TextAction("+ 1 day", onClick = { viewModel.shift(24 * 60) })
                }
                StatusText("Turn the wheel to move 5 minutes at a time.")
            }
        }
    }
}
