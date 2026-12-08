package tool.door.api

import tool.door.store.DoorStore

/** Somewhere that can find places and plan trips: Transitous, or Google with the rider's key. */
interface RouteSource {
    val kind: SourceKind

    /** Route searches still allowed today (the tool's own cap, to stay polite and free). */
    val plansLeftToday: Int

    suspend fun geocode(text: String, near: LatLon?, limit: Int = 10): List<PlaceMatch>

    suspend fun plan(request: PlanRequest): PlanResult
}

object Sources {
    fun of(kind: SourceKind): RouteSource = when (kind) {
        SourceKind.TRANSITOUS -> Transitous
        SourceKind.GOOGLE -> Google
    }

    /** What the rider picked in Settings. Google only counts once a key is in. */
    fun chosen(): RouteSource = of(chosenKind())

    fun chosenKind(): SourceKind {
        val s = DoorStore.settings.value
        return if (s.source == SourceKind.GOOGLE && s.googleKey.isNotBlank()) SourceKind.GOOGLE else SourceKind.TRANSITOUS
    }

    /** "Transitous" or "Google", for buttons and credits. */
    fun label(kind: SourceKind): String = when (kind) {
        SourceKind.TRANSITOUS -> "Transitous"
        SourceKind.GOOGLE -> "Google"
    }
}
