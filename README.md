# Watch Talkie

A standalone, watch-to-watch push-to-talk prototype for Wear OS, targeting the Samsung Galaxy Watch 6. It has no phone companion, QR pairing, signaling server, cloud service, STUN server, TURN relay, or Internet audio path.

## Direct connection options

- **Wi-Fi Direct:** The preferred transport. Android discovers nearby Wi-Fi P2P devices, forms a local group, and opens a TCP socket between the watches. No Wi-Fi router or Internet connection is required. The group link is protected by the Wi-Fi Direct connection security.
- **Bluetooth Classic RFCOMM:** The fallback transport. The app makes the watch discoverable, scans for the other watch, and opens a secure RFCOMM socket. The watches may need to be paired in Wear OS Bluetooth settings first. This depends on the watch firmware exposing classic Bluetooth discovery and RFCOMM to third-party apps.

The app checks whether the watch firmware reports Wi-Fi Direct support. Android's Wi-Fi Direct APIs are optional at the hardware/firmware level; the existence of the Android API does not prove that a specific watch enables it. Android also requires Location services to be enabled for Wi-Fi Direct peer discovery and peer-list requests, even though the app does not collect or store location. The Galaxy Watch 6 hardware has Wi-Fi and Bluetooth, but this project has not yet been tested on physical watches to confirm Wi-Fi Direct or watch-to-watch RFCOMM support.

## Audio and push-to-talk

Audio uses 16 kHz mono capture, IMA ADPCM compression, and 20 ms frames over the selected local socket. The protocol is half-duplex: a watch requests the talk channel, receives a grant, sends voice frames, and sends a release when the button is lifted. Simultaneous requests use a deterministic device-ID tie-breaker. Audio packets stay on the direct Wi-Fi Direct or Bluetooth connection.

Received voice plays on Android's call stream, which has its own volume separate from media. During a session the app raises the call stream to its maximum (and restores it afterwards) and routes audio to the built-in speaker. Use the **−** and **+** buttons beside the talk button, or turn the bezel on a Galaxy Watch Classic, to set the in-app volume from 0 to 10. Levels above 5 add software gain with a soft limiter. On the discovery screen the bezel scrolls the list.

Bluetooth uses secure RFCOMM sockets. Wi-Fi Direct relies on the link's Wi-Fi Direct security. There is no additional application-level end-to-end encryption layer. Do not use this prototype for sensitive conversations until the security and connection behavior have been reviewed on-device.

## Requirements

- Android Studio with Android SDK Platform 35.
- JDK 17. Android Studio's bundled JDK is suitable.
- Two Wear OS watches with a microphone, speaker or Bluetooth headset, and compatible local wireless support.
- Microphone permission and the nearby-device permissions for the chosen transport.

No Node.js installation or server deployment is needed. The manifest declares Android's `INTERNET` permission because Wi-Fi Direct uses standard Java sockets; the app connects only to the local peer address and does not open Internet hosts or send audio over the Internet.

## Build

1. Open the project root (`WatchTalkie`) in Android Studio.
2. Allow Gradle sync to complete. The wrapper uses Gradle 8.11.1 and downloads it on first use.
3. Install Android SDK Platform 35 and Android SDK Build-Tools through **Tools → SDK Manager** if Android Studio requests them.
4. Select the `watch-app` module and use **Build → Build APK(s)**.

You can also build from a terminal at the project root:

```powershell
.\gradlew.bat :watch-app:assembleDebug
```

On macOS or Linux:

```bash
./gradlew :watch-app:assembleDebug
```

The debug APK should be created at `watch-app/build/outputs/apk/debug/watch-app-debug.apk`.

## Install on both Galaxy Watch 6 devices

Repeat these steps on each watch:

1. Open **Settings → About watch → Software information** and tap **Build number** seven times to enable Developer options.
2. Enable **ADB debugging** and **Wireless debugging** in Developer options.
3. Pair the watch with Android SDK Platform Tools:

   ```bash
   adb pair WATCH_IP:PAIRING_PORT
   adb connect WATCH_IP:ADB_PORT
   ```

4. Install the APK:

   ```bash
   adb install -r watch-app/build/outputs/apk/debug/watch-app-debug.apk
   ```

5. Open Watch Talkie and grant microphone and nearby-device permissions when requested.

## Connect over Wi-Fi Direct

1. Open Watch Talkie on both watches.
2. Enable **Location** in each watch's system settings. Android requires Location services for Wi-Fi Direct peer discovery, but the app does not read or store location.
3. Tap **Find with Wi-Fi Direct** on both watches.
4. Wait for the other watch to appear under **Nearby watches**.
5. Tap the other watch on one device. The watches should form a Wi-Fi Direct group and open the local audio socket.
6. When the link is up, the watch switches to the talk screen. Press and hold the round **Hold to talk** button to speak and release to stop. The button turns red while you transmit and blue while the other watch is talking.

The app does not assume that Wi-Fi Direct is available just because the watch has Wi-Fi. If Android reports `P2P_UNSUPPORTED`, the app displays that Wi-Fi Direct is unavailable and you can try Bluetooth.

## Connect over Bluetooth

1. If the watches are not paired, open Bluetooth settings on both watches and pair them if the system allows it.
2. Open Watch Talkie on both watches.
3. Tap **Find with Bluetooth**. Accept the system prompt to make each watch discoverable.
4. Wait for the other watch to appear under **Nearby watches**.
5. Tap the other watch on one device. The app opens a secure RFCOMM connection.
6. When the talk screen appears, hold the talk button to speak.

Bluetooth discoverability is temporary. The system may not offer watch-to-watch pairing or third-party RFCOMM on every Wear OS firmware. In that case, use Wi-Fi Direct if the watch supports it.

## Auto-connect to a trusted watch

Tap the ☆ next to a watch in the **Nearby watches** list to make it your trusted watch (one at a time). It then appears in a card at the top of the screen.

- When the app opens, it starts looking for the trusted watch and connects without a tap, as long as the needed permissions are already granted. Tap the card to start it by hand, or ✕ to forget the watch.
- If the link drops on its own, the app keeps trying to reconnect. Auto-connect gives up after two minutes to save battery; tap the card to try again.
- Over Bluetooth the app dials the saved address directly, so neither watch has to be made discoverable again. The other watch only needs the app's radio running (for example, by trusting this watch too).
- Wi-Fi Direct addresses can be re-randomized by the system, so a watch with the same name on the same transport also counts as the trusted one.

When the other watch starts talking, your watch vibrates once, even with the screen off.

## Disconnect

Tap **End** on the talk screen, **Stop radio** at the bottom of the discovery screen, or the action in the ongoing Watch Talkie notification. The app closes the socket and removes its Wi-Fi Direct group or Bluetooth listener.

## Known limitations and required device testing

- This is a local, one-to-one prototype. It does not support group channels, contacts, call history, or Internet-range communication.
- Wi-Fi Direct and Bluetooth Classic availability depends on Samsung's Wear OS firmware and device policy. Runtime detection and status messages are included, but the final capability check requires two physical Galaxy Watch 6 devices.
- Bluetooth pairing and secure RFCOMM behavior must be tested on the actual watches. Some Wear OS builds only expose Bluetooth accessory pairing.
- The audio codec, speaker routing, mic gain, half-duplex arbitration, screen-off behavior, and battery use still need physical-device testing.
- A microphone foreground service and partial wake lock are used for an active connection. This supports screen-off operation but increases battery use.
- The app currently uses a simple local device-ID tie-breaker for simultaneous talk requests. It is not an authentication mechanism.

## Project layout

- `watch-app/`: standalone Wear OS app, local peer discovery, Bluetooth/Wi-Fi Direct socket transports, microphone/speaker streaming, and push-to-talk controls.
- No companion-phone module or server module is required.
