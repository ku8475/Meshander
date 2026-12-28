# Changelog

## 0.5.2-beta.2

**Two-tag ground trial only.** Bloodhound 0.5.2 Beta 2 is the BH-07B Android bench build. The APK is debug-signed and uses the separate package `com.bloodhound.app.bh07b`, version `0.5.2-bh07b-bench` (13), so it installs side-by-side alongside Beta 1 (`com.bloodhound.app.bh04c`).

- Adds BH-07 recovery export (single- and multi-tag GPX 1.1 save/share, offline QR handoff, coordinate copy) with BH-07A revalidation and QR superseding protections.
- Fixes the BH-07B delayed-wake timing gap in `FlightsDisplayMapper` so display, Monitor counts, QR state, and GPX save/share recheck freshness against the calibrated clock and configured window even before a delayed deadline callback runs.
- Verified offline on JDK 25 / SDK 37 / Gradle 9.8.0: 373/373 unit tests across 52 suites (zero exclusions).

**Before testing** keep BH-06 as the baseline ground trial and keep both tags on the ground. Physical tablet, phone camera QR scanning (including dense QR), save-picker expiry across sleep/wake, 120 s / 30 s settings, offline Quick Share, and ATAK GPX import remain unverified until ground tested.

Download `Bloodhound-BH07B-bench.apk`. Its SHA-256 is `26572dcd5504b3a4566db038d66cc44e5afdd83b44926a25949b342f9f1e1361`.

## 0.5.2-beta.1

**Two-tag ground trial only.** Bloodhound 0.5.2 Beta 1 is the BH-04C Android bench build. The APK is debug-signed and uses the separate package `com.bloodhound.app.bh04c`, version `0.5.2-bench` (13).

- Stage a reviewed group of tag IDs, confirm departures and track open flights on H01.
- Use Monitor to see which tags have fresh local GPS, which went silent and which are outside the saved boundary.
- Check H02 reception independently. H02 has no flight list transfer or recorder takeover in this build.

**Before testing** read the [ground check and build instructions](https://github.com/ku8475/Meshander/blob/v0.5.2-beta.1/README.md). Keep both tags on the ground. Physical reception, warning visibility over OsmAnd, restart recovery and 90-tag operation remain unverified. Full recovery without a usable checkpoint has taken 16–20 seconds in desktop tests.

Download `Bloodhound-BH04C-bench.apk`. Its SHA-256 is `f58c5fcbfcebe4dc8f2a8e4a15964a37f5ffd06f3fba7cd0d1d17170b04f5312`.

## 0.4.3

Progressive predictive-cone narrowing and automatic breadcrumb tracks for all tags.

### New

- **Automatic breadcrumb trails (ON by default).** Draws coloured breadcrumb tracks in OsmAnd for every tag as soon as it has 2+ positions. Toggle anytime in **Settings → Trails → Show all tag trails automatically**. Individual trails can still be hidden or reset from the Team list or OsmAnd point menu.
- **Progressive cone narrowing.** Search cone now tightens as outside-fix confidence grows: **1 fix (telemetry): `±35°` → 2 fixes: `±25°` → 3+ steady fixes: `±15°`** (still widens up to `±60°` on turns, slow flight, or speed changes).

## 0.4.2

Live 2m30s tracker count and channel utilization (ChUtil %) directly in OsmAnd's map HUD.

### New

- **Combined OsmAnd HUD widget (`Meshander team`).** Shows how many tracker tags have been heard or sent a GPS update within the last **2 min 30 s** out of all known tags (e.g. `28/30`), with live channel utilization underneath (e.g. `Ch 18%`).
- **Optional dedicated ChUtil widget (`Meshander ChUtil`).** Shows channel busy `%` and your own `Tx %` airtime, tapping opens Meshander.
- **30-second local telemetry polling.** Refreshes `ChUtil %` and `Tx %` from your base station over BLE every 30 s (zero LoRa airtime).

## 0.4.1

Simpler boundary setup from OsmAnd, telemetry speed/track fusion for the predictive cone, and Fast connect for radios that stall in Stage 2 (50%).

### New

- **Share boundaries straight from OsmAnd.** Tap any spot on the OsmAnd map → **Share → Meshander geofence** to create a Circle or Square boundary with a size slider. Or draw a polygon in OsmAnd **Plan a route**, save it, and share the `.gpx` straight to **Meshander geofence**.
- **In-app Circle / Square builder.** **Settings → Geofence & flight tracking → Circle / Square** now lets you pick **My phone GPS** or **Base radio** in one tap, choose **Circle** or **Square**, and drag a size slider (`100 m`–`5 km`) with preset chips (`250m`, `500m`, `1k`, `2k`). Manual coordinates are tucked behind a toggle.
- **Telemetry speed & track fusion.** Extracts `ground_speed` and `ground_track` from Meshtastic `Position` packets and fuses them with 2–3-point GPS-timestamp math so the predictive search cone works smoothly even when `TIMESTAMP` isn't enabled on every tag, or right from the very first outside fix with telemetry. Shows speed & heading on OsmAnd point details and expanded node cards.
- **Fast connect (skip NodeDB).** Checkbox on the connection screen to bypass Stage 2 NodeDB downloads when a large public mesh NodeDB stalls the handshake at `Stage2 (50%)`. Live tag positions continue arriving normally.

## 0.4.0

**Meshander** — fork of [MeshAnd](https://github.com/mategogiberidze/MeshAnd) adding Geofence Breach Alerts, RC Predictive Time-of-Flight (ToF) Search Fans in OsmAnd, and a custom Blue Steel launcher icon.

### New

- **Rebranded as Meshander** (`com.meshander.app`, can be installed alongside upstream MeshAnd) with a custom Blue Steel launcher icon.
- **Geofence breach alerts.** Load a custom `.gpx` polygon boundary or configure a circular geofence right in **Settings → Geofence & flight tracking** (pre-filled with your radio's current position). Pushes the boundary to OsmAnd as a persistent GPX overlay and fires a high-priority sound + vibration alert after passing anti-jitter hysteresis (2 consecutive outside fixes or configurable buffer margin).
- **Flight endurance tracking (ToF).** Per-tag endurance budget (default 10 min) with automatic launch detection from GPS `fixTime` ground speed (default 12 m/s) plus manual **Launch** / **Reset timer** buttons per tag on the Nodes and Team screens.
- **Predictive search fan in OsmAnd.** After 2–3 outside fixes, computes a dead-reckoning search cone (70/30 weighted bearing & speed on 3 points, dynamic half-angle, `< 20 m` jitter-floor circle fallback) capped by remaining endurance plus glide buffer. Renders perimeter, concentric ToF bands, advancing **NOW** arc (`±15%` cushion), and centerline `<wpt>` labels every 30 seconds, freezing when remaining endurance reaches `0:00`.

### Installing

- Download and install **Meshander-0.4.0.apk** on Android 7 or newer.
- In OsmAnd, open **Menu → Plugins** and enable **Meshander**.

## 0.3.0

Chat, phone GPS for your radio, and radio details.

### New

- **Use phone GPS for your radio.** If your radio's GPS is stuck (indoors, in a car, or broken),
  MeshAnd can give it your phone's location instead. Tap **Use phone GPS** on the Radio page, or
  switch it on in **Settings → Phone GPS**. Your radio shares the position with the team on its
  usual schedule, so it uses no extra airtime. It's off until you switch it on, and MeshAnd asks
  for location permission at that point.
- **Chat.** Read and send text messages from MeshAnd: on the **Chat** tab, every channel on your
  radio has its own conversation, and direct messages to one person get theirs. Tap **Message** on
  someone in the Nodes page or the Team list to write to them directly. You see when your message
  was delivered (direct) or relayed by a neighbour (channel), and get a notification for new
  messages. Messages are saved on the phone. A message can be up to 233 bytes: about 230 Latin
  letters, or about 77 Georgian letters.
- **Radio details.** The Radio page shows a "This radio" card with your radio's battery (percent
  and voltage, or "Plugged in"), how busy the channel is, your own airtime, how long it has been
  running, its hardware, firmware, role and LoRa region/preset. Battery and airtime refresh every
  couple of minutes.

### Changed

- MeshAnd now uses version 0.2.0 of the Meshtastic SDK (the library that talks to your radio).
  Nothing changes in how you use the app.

### Updating

- Install the new APK over 0.2.0. Your radio pairing, settings, trails and pins are kept.
- MeshAnd still mostly listens. It sends a chat message or a pin only when you tap **Send**, and
  your phone's position only to your own radio, and only while **Phone GPS** is switched on.
- MeshAnd asks for location permission only when you switch on Phone GPS.

## 0.2.0

Trails, shared pins, a GPS check, and a new look.

### New

- **Trails.** Tap a teammate on the OsmAnd map and choose **Trail** to see where they've been over
  the last 30 minutes to 6 hours, drawn in their colour. The track is named after them, a marker
  shows where and when it started, and you can reset it at any time.
- **Shared pins.** Show your team a place: tap it in OsmAnd, then **Share → MeshAnd pin**. Only
  the coordinates go out (plus a short description if you tick the box), as a tiny text message:
  `meshand: 41.75002,44.77124`. Teammates with MeshAnd get a notification and a map pin in your
  colour, with Navigate. Everyone else can read it in the Meshtastic app.
- **Is my GPS working?** MeshAnd shows when your radio last got a new GPS position and how many
  satellites it sees, and warns you when the position gets old.
- **How old is that position?** Teammates on the map and in the team list show when their
  position was taken, and "GPS not updating" when their radio keeps re-sending an old one.
- **Update check.** When you open MeshAnd it asks GitHub whether a newer version exists and
  offers the download. You can turn this off in Settings.
- **Trails and pins survive restarts.** They're saved on the phone; **Settings → Clear saved
  data** removes them.

### Improved

- **New logo and a redesigned app.** Four pages (Radio, Nodes, Pins, Settings) instead of one
  long screen, a search box for long node lists, and easier-to-read text outdoors.
- **Light or dark theme**, or follow the phone (Settings → Appearance).
- **Team list in OsmAnd** has the same new look, with separate Team and Pins pages, distance
  badges, and one-tap Trail and Alert switches.
- **Pins show the real time** as well as how long ago ("14:05 (5 min ago)").
- **Your own radio is hidden on the OsmAnd map** by default. Switch it back on in Settings if you
  need it.

### Updating

- Install the new APK over 0.1.0. Your radio pairing and settings are kept.
- If you installed MeshAnd from Android Studio, uninstall it first: those builds use a
  different signing key.
- MeshAnd now has the Internet permission. It is used **only** for the update check.
- Sending a pin is the only time MeshAnd transmits anything to the mesh, and only when you tap
  **Send pin**.

## 0.1.0

First public release.

- Connects to a Meshtastic radio over Bluetooth with the official Meshtastic SDK. The Meshtastic
  app isn't needed.
- Puts every teammate on the OsmAnd map as a coloured point that updates live.
- "Meshtastic team" list inside OsmAnd (map widget and menu item), nearest first, with Show on
  map and Navigate.
- Only shows people heard in the last 24 hours.
- Optional alerts when a teammate hasn't been heard for a while.
- Stays connected in the background, reconnects by itself, and remembers your radio.
