# Bloodhound 0.5.2 Beta 1

[Download the BH-04C bench APK and verify its checksum](https://github.com/ku8475/Meshander/releases/tag/v0.5.2-beta.1) · [Changelog](CHANGELOG.md) · [License](LICENSE)

This Android pre-release is for a **two-tag ground trial**. It tracks tags by their radio IDs. No aircraft assignment, server, Windows laptop or internet connection is required during the trial. The reviewed APK is debug-signed and installs as `com.bloodhound.app.bh04c`, version `0.5.2-bench` (13). Keep existing app data. Stop on a package or signing conflict.

## Run a ground check

1. Prepare offline OsmAnd maps, a saved test boundary and a common time reference. Allow warning notifications. Turn off Wi-Fi and mobile data. Keep Bluetooth on. Connect only one client to each Pocket V3 and verify the node ID and paired address.
2. In Flights, set up H01 as the recorder. If using a second tablet, choose H02 Observer with its own receiver. H02 can verify reception, but has no flight list transfer or takeover in this build.
3. On H01 save an expected count of two. Select the two exact tag IDs in Departures, review and confirm staging. Check for two staged and zero open. Confirm launch as a test entry with both tags on the ground. Check for two open and wait for new fixes.
4. With OsmAnd in front, silence one tag. Its last fix stays fresh through 120 seconds. Check whether the operator can identify the stale tag within five seconds after that threshold. Repeat with a valid outside point, timing from local receipt. Report actual visibility separately from notification posting.
5. Check Bluetooth loss, screen wake and restart. Verify that both open IDs and their last measurements survive. Reconcile the list, land and retrieve both tags.

**Limitations.** The five-second target, tablet rendering, GPS timestamps, radio coverage and 90-tag operation still need hardware validation. Desktop tests have shown delays of roughly 16–20 seconds when a usable recovery checkpoint is missing. Keep a separate written list. Stop if a warning is missed or the roster is inconsistent.

## Build from this tag

Use JDK 25, Android SDK 37 and the included Gradle 9.8.0 wrapper. Set `ANDROID_HOME` to your SDK. A first build needs the SDK, Gradle and dependencies available locally or via a network.

```sh
git clone --branch v0.5.2-beta.1 --single-branch https://github.com/ku8475/Meshander.git
cd Meshander
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

On Windows use `.\gradlew.bat`. Add `--offline` when dependencies are cached. The debug APK is in `app/build/outputs/apk/debug/`. Your local debug certificate will differ from the distributed APK. Do not commit signing keys or local SDK settings.

Bloodhound builds on [Meshander](https://github.com/ku8475/Meshander/tree/main) and [MeshAnd](https://github.com/mategogiberidze/MeshAnd). See the [previous Meshander guide](https://github.com/ku8475/Meshander/blob/3e6d6ab31c80b518faa8abd3b2456ccd0f1a5498/README.md) for historical background and [OsmAnd library notes](app/libs/README.md) for the vendored client. Distributed under the [GNU GPL v3](LICENSE).
