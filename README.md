# Door to Door — live transit directions for the Light Phone III

Door to Door is a LightOS tool for the Light Phone III, built on Light's official SDK
([lightphone/light-sdk](https://github.com/lightphone/light-sdk) v0.4.2). Pick where you're going and
it takes you there: walking turn by turn on a live map that turns with you, the next train or bus
with live times, a count of stops on board, and a buzz that wakes the screen just before your stop.
It uses Light's own UI kit (LightText, LightTopBar, LightBottomBar, the 27-unit grid, the LightOS
Directions icons), so it looks like the built-in tools.

Routes, search and the map come from free community services (Transitous and OpenStreetMap) by
default. A switch in Settings swaps all three for Google Maps on your own API key, so you can compare
the two on the same trips.

This repository is Light's SDK scaffold with the `tool/` module replaced by Door to Door. Light's
original README is kept as `LIGHT_SDK_README.md`.

## What it does

| Screen | What's on it |
| --- | --- |
| Home | The trip in progress, if there is one. Where to?, Home, Work, recent places. |
| Search | Places, addresses and stations, found near you. |
| Route options | Each way there with times, lines and a LIVE tag where the agency publishes live times. EARLIER and LATER, a different start point, leave at or arrive by a time. "Compare with Google" (or Transitous) plans the same trip with the other source. |
| Overview | A map of the whole route, each leg with its time, stops and live delay, service alerts. START. |
| Trip | The live map and one instruction above it. On foot: the next turn and how far. On the platform: when the train comes and the ones after it. On board: stops left, the stop just passed and the next. The map follows you; LIST shows every turn or stop instead. |
| Map | Browse around you with shops, cafés and other places on the map. Tap one for its kind, address, distance, hours and phone number (call it with one tap), then GO. Search by kind ("coffee", "pharmacy", "restaurants") or name. Search results show as solid numbered pins that match the list. On Google, one photo per place you open (LightOS shows tools in black and white, so it appears in grey). |
| Settings | Home and Work, where routes come from (Transitous or Google) and your Google key, walking speed, step-free routes, wake-up alert, buzzing, keeping the screen on, map direction, units, theme. |

During a trip:

- **The map** is drawn by the tool itself from OpenStreetMap vector tiles, in LightOS greys. On foot
  it turns so the way you're going is up and sits you low on the screen so you see ahead; the route
  ahead is bold, the part you've walked is dotted. Drag to look around, use the scroll wheel to zoom,
  and tap the crosshair to follow again.
- **Getting on**: the ride follows the train you actually take, not the one the plan picked. Once
  you reach the stop (or GPS goes quiet as you go down into the station), it's the first of the
  line's trains to leave after you could be on the platform. If you let that one go, NOT ON IT
  (for a few minutes after it leaves) moves you to the next; if you squeezed onto one the tool
  thought you'd missed, ON IT says so.
- **On board the NYC subway** the map follows your train from the subway's own live feed, which
  comes from the signal system (CBTC on the L and the 7, track circuits elsewhere): which station
  it's standing at, or which it's heading for and when it pulled out. Between stations it moves
  toward the predicted arrival and waits short of the platform if the train is held. Elsewhere, or
  if the feed is out of reach, the live arrival times at each stop place it. Above ground a sharp,
  fresh GPS fix on the line wins.
- **Off the route or late** for a connection, it plans again from where you are (at most every 90
  seconds). REROUTE does it on demand; on the platform it's MISSED, which plans from that stop.
- **Setting off**: the trip waits for you to leave. It moves on once GPS sees you clearly away from
  the start (two positions in a row, so GPS wandering indoors doesn't count) or reaching your stop.
  Until then, a trip you start and don't take stays on its first walk instead of ending in "You've
  arrived". With no GPS to see you go, ON MY WAY tells it you've left, and the timetable runs from
  then: leave late, and the ride becomes the next train. If the first sign of you is far along the
  route (you went with the screen off), it catches up with the plan.
- **The wake-up alert** goes off about 90 seconds before your stop. LightOS wakes the screen and
  brings the trip forward, so you can put the phone away on the train. It's scheduled as soon as
  the trip starts, so it works even if the screen goes off on the walk to the station.
- **Buzzes**: two short at a turn, three long before your stop, one when a new route is found.
- **The scroll wheel** zooms the map, or scrolls the list. Pressing it switches between them.

## Where the data comes from

- **Routes, live times and service alerts: [Transitous](https://transitous.org)**, a free,
  community-run routing service (MOTIS 2) that gathers public transit feeds worldwide. In New York
  that includes the MTA subway, buses, LIRR and Metro-North with their live feeds; elsewhere it
  depends on what each agency publishes ([sources](https://transitous.org/sources)).
- **Where your subway train is: the [MTA's GTFS-realtime feeds](https://api.mta.info)**, fetched
  straight from the MTA every 15 seconds while you're on board with the trip screen on. Free and
  keyless; only the feed for your line is fetched.
- **Map: [OpenStreetMap US](https://tiles.openstreetmap.us) vector tiles** (OpenMapTiles schema).
  Map data © OpenStreetMap contributors.

Both are free for non-commercial use, ask apps to say who they are and to go easy on them. The tool
sends a User-Agent with your contact address, caps itself at 60 route searches a day, refreshes live
times every 30 seconds only while the trip screen is on, caches map tiles for a day (up to 40 MB),
and backs off when a server says it's busy. Keep it non-commercial, and keep the credits on screen.

## Google Maps instead (optional)

Settings → **Routes, places and map** switches between Transitous with OpenStreetMap (the default)
and Google Maps Platform on your own API key:

- **Routes:** Routes API, transit (`computeRoutes`).
- **Search:** Places API (New), Text Search.
- **Map:** Map Tiles API, 2D roadmap tiles styled in the same LightOS greys.

Google's terms only allow its routes and places on a Google map, so the map always matches where the
trip came from: a Google trip draws Google's map with "Google Maps" and Google's data credit on it,
and a Transitous trip draws OpenStreetMap.

### Setting up the key

1. In the [Google Cloud console](https://console.cloud.google.com), make a project and link a
   billing account. Google refuses these APIs without one, even inside the free amounts.
2. Enable **Routes API**, **Places API (New)** and **Map Tiles API**.
3. Create an API key. Under API restrictions choose **Restrict key** and tick only those three.
   Leave application restrictions on None: the phone has no fixed address to lock it to.
4. Optional but sensible: Billing → Budgets & alerts, a small budget with email alerts.
5. On the phone: Door to Door → Settings → Routes, places and map. It asks for the key; type it in.

The key is stored only in the tool's own settings on the phone. It is never in this repository, and
it is sent only to Google.

### Staying inside the free amounts

The tool counts its Google calls and stops for the day at **300 route searches, 100 place
searches and 3,000 map tiles**. A month of that stays under Google's free monthly amounts for each
of the three. Those amounts are per billing account, so other use on the same account counts too.
Settings shows today's counts. Tiles are fetched only while on screen, kept only as long as Google's
cache headers allow (up to 30 MB), and the live refresh below is skipped when route searches run low.

### Places on the Map screen

- **Transitous mode:** places come from OpenStreetMap: the map tiles show them, and tapping one or
  searching asks OpenStreetMap's public Overpass API, sending only a position and the words you
  typed. Capped at 300 lookups a day out of courtesy. Searches answer first from the places in the
  map tiles around you (within 800 m, found on the phone), then Overpass fills in addresses, phone
  numbers and hours and adds places a little farther out, without renumbering what's listed.
- **Google mode:** the dots on Google's map are OpenStreetMap's (Google's own pins are hidden and its tiles leave many places out); tapping one asks Google about that spot. Places come from Google (Text Search and Nearby Search, basic fields plus
  photos, so the Pro tier), counted against the 100 daily place searches. Opening a place fetches
  one photo, in color, capped at 30 a day to stay inside Google's free photo allowance. Ratings,
  reviews and Google's phone numbers are left out: they're in Google's pricier tier.
- **Phone numbers and hours on Google places** come from OpenStreetMap, matched on the phone by
  name and distance. Only the spot you tapped, or the search words and area, go to OpenStreetMap;
  nothing from Google is sent there or stored. They're labeled as OpenStreetMap's. Google's results
  show as soon as Google answers; the phone numbers and hours appear when OpenStreetMap does.
- **Search this area:** move or zoom the map and a SEARCH THIS AREA button shows over it; tap it to
  run the same search over just what's on screen (Google is asked only for places inside the map;
  OpenStreetMap as far as the map reaches, up to 5 km). A search typed, or a quick button tapped,
  after you've moved the map also searches the map rather than around you. Results for an area stay
  where you put the map; the crosshair takes you back to yourself.
- **Picking a result:** a tap within about 44 dp of a numbered pin picks the nearest pin. While
  results are up, a tap on empty map does nothing, so a near-miss never opens a neighbor.

### Color accents (optional)

LightOS shows tools in black and white and only lifts that for its own camera and photos. If you
use BrightControl (github.com/gi-os/BrightControl) and set Door to Door
(`io.github.heycrybaby.doortodoor`) to Color in its per-app list, turn on Settings → Color accents:
search results on the Map screen become neon pink pins, and Google place photos show in color.
Door to Door can't tell whether color is on, so the switch is how you tell it.

### What's different with Google

- **Stops on board are counted, not named.** Google says how many stops a ride makes but not which,
  so the ride screen shows "About 3 stops to Lorimer St" from the clock, and underground the train's
  place on the line is estimated from the timetable.
- **Live times:** Google folds live data into its times where it has it, but doesn't say when. From
  15 minutes before your train leaves, the tool asks Google again every 90 seconds for that line from
  that stop, and shows the new time and the next few trains.
- **The trip map turns with you** like the Transitous one. Google's street names are painted into
  its pictures and would turn on their side, so on a trip the tool asks Google for its map without
  any words and draws its own upright street names from OpenStreetMap ("Names © OpenStreetMap" in
  the credit). If OpenStreetMap's tiles stop loading, Google's own names come back and the map goes
  north up until they load again. With North up on, it's Google's map with Google's names.
- **No service alerts and no step-free routing** from Google. Step-free stays a Transitous feature.

## Setup

You need a computer and your Light Phone with developer mode turned on in the
[Light dashboard](https://dashboard.thelightphone.com) (Settings → Account → Developer Account).

### 1. Name the tool and say who you are

- In `tool/lighttool.toml`, change `io.github.heycrybaby.doortodoor` to a package name you own. It
  can't change once the tool is registered with Light.
- In `tool/src/main/kotlin/tool/door/DoorConfig.kt`, change `CONTACT_URL` to your repository's
  address. It goes out with every request so the people running Transitous and the tiles can reach
  you if something goes wrong.

### 2. Build and install

**Through Light (signed APK):** push this repo to a public GitHub repository. In the Light dashboard
go to Developer Account → Manage Custom Tools → Submit New Tool, then press "submit build" with a
git ref. Light's server builds and signs it and gives you an APK. Install it through the Tool
Manager (`docs/sideloading`).

**Locally:** open the repo in Android Studio (JDK 17), then:

```sh
./gradlew :tool:assembleDebug
# install over Wi-Fi through the Tool Manager's developer upload (docs/sideloading):
./gradlew :tool:uploadTool -Pdevice.ip=<phone ip> -Pdevice.token=<your 64-char hex key>
```

A local build is signed with the SDK's development key, so upload that key's fingerprint under
Developer Keys in the Tool Manager first, as `docs/sideloading` explains. For the LightOS emulator,
use the emulator `serverPackage` line in `lighttool.toml` and build with
`-DlightSdk.allowAltServerPackage=true` (`docs/system_app`).

### 3. First trip

Open Door to Door, tap Where to?, search, pick a route, START. The first time it asks LightOS for
your location and for notifications (the wake-up alert needs them). Set Home and Work in Settings
to plan those with one tap.

## Privacy

- Your searches and the start and end of each trip go to Transitous; map tile requests go to
  OpenStreetMap US. With Google switched on, they go to Google instead, under your key and Google's
  privacy policy. On board the NYC subway the tool also downloads the MTA's feed for your line,
  which sends nothing about you or your trip. Nothing else leaves the phone: no accounts, ads or
  analytics.
- Home, Work, recent places, settings and the trip in progress are small JSON files in the tool's
  own folder on the phone. Settings → Clear recent places empties the list.
- Permissions: `INTERNET`, `ACCESS_FINE_LOCATION` and `ACCESS_COARSE_LOCATION` (where you are),
  `VIBRATE` (buzzes), `POST_NOTIFICATIONS` and the `alerts` capability (the wake-up alert).

## Limits

- Guidance needs the trip screen showing. It keeps the screen on by default (Settings); if you turn
  the screen off, GPS and live updates stop until you turn it back on, and only the wake-up alert
  keeps running.
- No GPS underground: on the NYC subway the train's position comes from the MTA's feed, which says
  which station a train is at or heading for, not exactly where in the tunnel it is; elsewhere it's
  an estimate from live times. With no signal at all, neither updates, and the map says so.
- The tool can't see whether you got on a train: it assumes the first one after you reach the
  platform. NOT ON IT and ON IT correct it.
- Indoors with no GPS, it can't tell sitting still from setting off, so it waits on the first walk
  until it sees you go or you tap ON MY WAY.
- Transitous is run by volunteers, without uptime guarantees. If it's down, the tool can't plan.
- 60 route searches a day (including automatic reroutes), out of courtesy to Transitous.
- Map tiles stop at zoom 14 and are scaled up closer in, so very small paths may be missing.
- Walking directions come from OpenStreetMap through Transitous, so they're as good as the local
  map data. Step-free routing uses Transitous's wheelchair profile.
- With Google: the daily caps above, and the differences listed under "What's different with Google".

## Status

Version 0.3.10: a trip you start but don't take waits for you instead of saying you've arrived, with ON MY WAY for when GPS can't see you leave. 0.3.9: crisp map text and pin numbers. 0.3.8: Search this area on the Map screen. 0.3.7: Map searches show results right away, and taps pick the pin you meant. 0.3.6: Google trip maps turn with you, with upright street names. 0.3.5: the ride follows the train you actually get on, and on the NYC subway the map
follows that train from the MTA's own live feed. 0.3.4: Color accents, a Map screen to browse and search places, tap one for details and go; the walking map leans back on Google trips too, tuned for GPS that updates every few seconds, faster first location, a walking map that leans back like a navigation view, a smoother position pointer, direction from your movement and "turn around" warnings, on top of 0.2.0's Google option. Everything has been type-checked against the SDK, Compose
and Ktor signatures, the routing, guidance, map, tile and Google parsing code is unit-tested (74
tests, including every vector-tile test case from mapbox/mvt-fixtures and Google responses shaped
as Google documents them), and it passes the SDK's build-time rules. It has not yet been built with
Gradle or run on a Light Phone, and the Google code hasn't talked to Google yet, so expect a round of
fixes on first install.

## Code map

```
tool/
  lighttool.toml                    id, label, version, permissions, alerts capability
  src/main/kotlin/tool/door/
    DoorConfig.kt                   service addresses, credits, timings, thresholds
    DoorEntryPoint.kt               receives the wake-up alert from LightOS
    api/                            Transitous and Google clients (Ktor), JSON parsing, polyline
                                    decoding, the source switch, the MTA subway feed (GTFS-realtime)
    geo/                            distances, bearings, projecting onto a route
    trip/                           the trip engine (where you are, what's next, missed connections),
                                    which train you board, following it from the subway feed,
                                    live-time merging, turn instructions, the map scene, TripSession
    map/                            vector tile decoding, styling, tile cache, the map painter
    location/                       GPS through LightOS's location service
    store/                          places, settings, the saved trip and daily Google counts
    text/                           how times, distances and lines are worded
    ui/                             components on Light's UI kit, the live map composable and
                                    Google's map tiles, keys
    screens/                        Home (the @InitialScreen), Search, Options, Time, Overview,
                                    Trip, Alerts, Settings
  src/test/kotlin/tool/door/        unit tests
```

Unit tests: `./gradlew :tool:testDebugUnitTest`.

## Tool Library

Door to Door follows Light's Tool Guidelines: one clear purpose, no feeds, no ads, no tracking, open
source, built with the SDK and its UI kit. Whether it's accepted into the public Tool Library is up
to Light. Building and sideloading it for yourself doesn't depend on that.

## Licences

- Light SDK: MIT, © The Light Phone (see `LICENSE`).
- Map data © OpenStreetMap contributors (ODbL); tiles by OpenStreetMap US; schema © OpenMapTiles.
- Route data through Transitous comes from each transit agency's open feeds, under their licences.
- Google Maps content is used under the Google Maps Platform Terms of Service, on your own key.
