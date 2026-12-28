# Bloodhound Private | Android bench build

**[Download Bloodhound Private for Android](https://github.com/ku8475/Meshander/raw/refs/heads/bloodhound/private-only/Bloodhound-Private-bench.apk)** · Debug-signed ground-test APK · Android 7 or newer

SHA-256 `b86207788829b98cb551d4d3dbd1f6dabc62a58198427eba16337acffd1e5722`

This branch adds private-network filtering to the [Beta 2 recovery build](https://github.com/ku8475/Meshander/tree/v0.5.2-beta.2). It is a separate ground-test app, `com.bloodhound.app.privateonly.bench`, version `0.5.2-private-bench` (14). It starts with empty local data. Keep previous apps closed so only this client connects to the Pocket and updates OsmAnd.

## Connect to the private network

1. Configure the tags and both Pockets with the same modem settings, primary channel **BLOODHOUND** at index **0** and the same randomly generated **32-byte private key**. The LoRa frequency slot is a different setting. Keep the key and channel QR private.
2. Pair your own Pocket in Android Bluetooth settings before scanning in Bloodhound Private. Scan shows paired Meshtastic receivers only. Check the Bluetooth address against the physical label before connecting.
3. The first qualifying Pocket sets the network fingerprint on that tablet. Another Pocket must report the same private channel and key. A mismatched, missing or masked key blocks the connection. Check configuration and reconnect. The app saves a fingerprint, never the raw key. Keep both tablets on the same network. If changing keys intentionally, archive any needed history before clearing this isolated app's data.
4. Wait for a new, decoded private broadcast from each tag. At a 60-second interval, allow time for a GPS fix and the next broadcast. The ID can appear before the name. Only use actual node IDs to identify tags.

The receiver's cached peer list is ignored. Incoming positions, node info, telemetry and channel text must pass the same check before reaching tracking, chat, pins, alerts or exports. Direct messages, MQTT traffic, public or secondary channel packets and uncertain reconnect buffers are excluded. Previously accepted private positions and open flight records remain available offline. The local Pocket is shown separately.

This is a channel membership filter. It relies on the paired receiver reporting the correct configuration and decoded channel. Anyone with the shared key can participate. It does not authenticate individual aircraft.

## Verify isolation on the ground

Use a private tag and a second controlled radio on a public secondary channel with the same modem and frequency slot. Give the second radio a similar display name. Verify the private ID appears and the public ID never appears in the node list, Flights, team, notifications, pins, chat, OsmAnd or exports. Repeat after restarting the app and reconnecting a Pocket with mixed node history. Verify the private tag still updates, and that a public-only Pocket or a different private key cannot start a session. Do not send sensitive information during testing.

## Run a ground check

1. Prepare offline OsmAnd maps, a saved test boundary and a common time reference. Allow warning notifications. Turn off Wi-Fi and mobile data. Keep Bluetooth on. Connect only one client to each Pocket V3 and verify the node ID and paired address.
2. In Flights, set up H01 as the recorder. If using a second tablet, choose H02 Observer with its own receiver. H02 can verify reception, but has no flight list transfer or takeover in this build.
3. On H01 save an expected count of two. Select the two exact tag IDs in Departures, review and confirm staging. Check for two staged and zero open. Confirm launch as a test entry with both tags on the ground. Check for two open and wait for new fixes.
4. With OsmAnd in front, silence one tag. Its last fix stays fresh through 120 seconds. Check whether the operator can identify the stale tag within five seconds after that threshold. Repeat with a valid outside point, timing from local receipt. Report actual visibility separately from notification posting.
5. Check Bluetooth loss, screen wake and restart. Verify that both open IDs and their last measurements survive. Reconcile the list, land and retrieve both tags.

**Limitations.** The five-second target, tablet rendering, GPS timestamps, radio coverage and 90-tag operation still need hardware validation. Desktop tests have shown delays of roughly 16â€“20 seconds when a usable recovery checkpoint is missing. Keep a separate written list. Stop if a warning is missed or the roster is inconsistent.

## Build from this branch

Use JDK 25, Android SDK 37 and the included Gradle 9.8.0 wrapper. Set `ANDROID_HOME` to your SDK. A first build needs the SDK, Gradle and dependencies available locally or via a network.

```sh
git clone --branch bloodhound/private-only --single-branch https://github.com/ku8475/Meshander.git
cd Meshander
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

On Windows use `.\gradlew.bat`. Add `--offline` when dependencies are cached. The debug APK is in `app/build/outputs/apk/debug/`. Your local debug certificate will differ from the distributed APK. Do not commit signing keys or local SDK settings.

Bloodhound builds on [Meshander](https://github.com/ku8475/Meshander/tree/main) and [MeshAnd](https://github.com/mategogiberidze/MeshAnd). See the [previous Meshander guide](https://github.com/ku8475/Meshander/blob/3e6d6ab31c80b518faa8abd3b2456ccd0f1a5498/README.md) for historical background and [OsmAnd library notes](app/libs/README.md) for the vendored client. Distributed under the [GNU GPL v3](LICENSE).
