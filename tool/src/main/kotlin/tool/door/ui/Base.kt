package tool.door.ui

import android.view.KeyEvent
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightThemeController
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import tool.door.map.TileStore
import tool.door.location.LocationFeed
import tool.door.ui.map.GoogleTiles
import tool.door.store.DoorStore
import tool.door.trip.TripSession

/** LP3 hardware keys that reach a tool. Same values as light-keyboard's LightDeviceKeys. */
object Lp3Keys {
    /** Scroll wheel, one event per detent (KEYCODE_WHEEL_CCW). */
    const val WHEEL_UP = 317

    /** KEYCODE_WHEEL_CW */
    const val WHEEL_DOWN = 318

    /** Pressing the wheel. */
    const val WHEEL_CLICK = 319
}

/** One-time setup shared by every screen, whichever comes up first. */
object Door {
    private var ready = false

    fun ensureInit(filesDir: java.io.File) {
        if (ready) return
        ready = true
        DoorStore.init(filesDir)
        TileStore.init(filesDir)
        GoogleTiles.init(filesDir)
        LocationFeed.init(filesDir)
        applyTheme(DoorStore.settings.value.dark)
        TripSession.restore()
    }

    fun applyTheme(dark: Boolean) {
        if (dark) LightThemeController.setDarkTheme() else LightThemeController.setLightTheme()
    }
}

/** Every Door to Door screen. Keeps the activity handle, which vibration needs. */
abstract class DoorScreen<R, VM : LightViewModel<R>>(protected val lightActivity: SealedLightActivity) :
    LightScreen<R, VM>(lightActivity) {

    init {
        Door.ensureInit(lightContext.filesDir)
    }

    // GPS warms up whenever the tool is open. Screens that override these call super.
    override fun willShow() {
        LocationFeed.warm()
    }

    override fun onAppPause() {
        LocationFeed.cool()
    }
}

/**
 * Base view model. The scroll wheel scrolls lists, or zooms the map where there is one; a key a
 * screen uses is consumed on both its down and up events so LightOS doesn't also act on it.
 */
abstract class DoorViewModel<R> : LightViewModel<R>() {
    private val _wheel = MutableSharedFlow<Int>(extraBufferCapacity = 64)

    /** +1 per wheel detent down, -1 per detent up. */
    val wheel: SharedFlow<Int> = _wheel.asSharedFlow()

    private val _wheelClick = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val wheelClick: SharedFlow<Unit> = _wheelClick.asSharedFlow()

    /** Screens that do something with a wheel press say so. */
    protected open val usesWheelClick: Boolean = false

    private val consumed = mutableSetOf<Int>()

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val handled = when (keyCode) {
            Lp3Keys.WHEEL_UP -> _wheel.tryEmit(-1).let { true }
            Lp3Keys.WHEEL_DOWN -> _wheel.tryEmit(1).let { true }
            Lp3Keys.WHEEL_CLICK -> if (usesWheelClick) {
                if (event.repeatCount == 0) _wheelClick.tryEmit(Unit)
                true
            } else {
                false
            }
            else -> false
        }
        if (handled) consumed.add(keyCode) else consumed.remove(keyCode)
        return handled
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean = consumed.remove(keyCode)
}
