package tool.door

import com.thelightphone.sdk.EntryPoint
import com.thelightphone.sdk.LightAlert
import com.thelightphone.sdk.LightEntryPoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The wake-up alert that LightOS just delivered, until the rider deals with it. */
object DoorAlerts {
    private val _received = MutableStateFlow<LightAlert?>(null)
    val received: StateFlow<LightAlert?> = _received.asStateFlow()

    fun receive(alert: LightAlert) {
        _received.value = alert
    }

    /** Ends the alert so LightOS stops bringing the tool back when the screen turns off. */
    fun dismiss() {
        _received.value?.dismiss()
        _received.value = null
    }
}

@EntryPoint
object DoorEntryPoint : LightEntryPoint {
    override suspend fun onAlert(alert: LightAlert): Boolean {
        DoorAlerts.receive(alert)
        // Delivered once is enough: a reboot shouldn't wake the screen for a stop long passed.
        return true
    }
}
