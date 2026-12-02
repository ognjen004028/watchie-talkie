# Watch Talkie

A standalone, watch-to-watch push-to-talk prototype for Wear OS, targeting the Samsung Galaxy Watch 6. It has no phone companion, QR pairing, signaling server, cloud service, STUN server, TURN relay, or Internet audio path.

## How the watches connect

The watches talk over **Bluetooth Classic RFCOMM**: one watch dials the other's Bluetooth address and they open a secure RFCOMM socket. No router, phone or Internet connection is involved.

Earlier versions also offered Wi-Fi Direct. The Galaxy Watch 6 firmware does not expose Wi-Fi Direct to apps (it reports no `android.hardware.wifi.direct` feature), so that path never worked on these watches and has been removed, along with the Internet and Wi-Fi permissions it needed.

The RFCOMM sockets are encrypted by Bluetooth pairing. There is no additional application-level end-to-end encryption layer. Do not use this prototype for sensitive conversations until the security and connection behavior have been reviewed on-device.

## Audio and push-to-talk

Audio uses 16 kHz mono capture, IMA ADPCM compression, and 20 ms frames over the Bluetooth socket. The protocol is half-duplex: a watch requests the talk channel, receives a grant, sends voice frames, and sends a release when the button is lifted. Simultaneous requests use a deterministic device-ID tie-breaker.

Received voice plays on Android's call stream, which has its own volume separate from media. During a session the app raises the call stream to its maximum (and restores it afterwards) and routes audio to the built-in speaker. Use the **−** and **+** buttons beside the talk button, or turn the bezel on a Galaxy Watch Classic, to set the in-app volume from 0 to 10. Levels above 5 add software gain with a soft limiter. On the discovery screen the bezel scrolls the list.

When the other watch starts talking, your watch vibrates once, even with the screen off.

## Morse

Swipe right to left on the talk screen to open the Morse screen; swipe back (or press the back key) to return. Morse goes over the same Bluetooth link and works while the talk channel is idle.

- **Free mode** (default): one round key. The other watch vibrates for as long as you hold it.
- **Dot and dash buttons**: tap **•** for a short mark (120 ms) or **−** for a long one (360 ms).

The other watch plays incoming Morse as vibration by default, whatever screen it is on. Turn on **Beep** (the speaker icon on the Morse screen, or in Settings) to also hear an 800 Hz tone, for incoming Morse and as a sidetone for your own keying. **Vibrate** can be turned off in Settings.

Both watches decode the marks into letters: the top line shows what the other watch sends, the bottom line what you send, with the letter in progress in dots and dashes after the text. A letter ends after a short pause and a longer pause adds a space. In free mode the decoder adapts to your speed (a dash is roughly three times as long as a dot); with the buttons, pause about a second between letters. Letters, digits and common punctuation are recognized; anything else shows as `?`. The ✕ clears both lines.

## Settings

Tap the gear (at the bottom of the discovery screen, or beside **End** on the talk screen) to open **Settings**:

- **Speaker volume**: the same 0–10 level as on the talk screen.
- **Mic gain**: 0–10, where 5 sends your voice unchanged, lower levels soften it and higher levels boost it (up to 3.2×, with the same soft limiter). Raise it if the other watch hears you too quietly.

- **Morse input**: free mode or dot and dash buttons.
- **Morse vibrate** (on by default) and **Morse beep** (off by default): how this watch plays incoming Morse.

Tap the volume or mic card to highlight it, then turn the bezel to adjust it; tap it again to let the bezel scroll the screen. Changes are saved at once and apply to a call in progress.

## Requirements

- Android Studio with Android SDK Platform 35.
- JDK 17 or 21. Android Studio's bundled JDK is suitable.
- Two Wear OS watches with a microphone, a speaker or Bluetooth headset, and Bluetooth.
- Microphone and Nearby devices (Bluetooth) permissions.

No Node.js installation, server deployment or Internet permission is needed.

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

## Connect

1. Open Watch Talkie on both watches.
2. Tap **Find watches**. Watches already paired in Bluetooth settings appear at once, marked **Paired**; the app also scans for others. Only devices that identify as wearables are listed, so phones, earbuds and other gadgets stay out of the list.
3. Tap the other watch on one device. The app opens a secure RFCOMM connection.
4. When the link is up, the watch switches to the talk screen. Press and hold the round **Hold to talk** button to speak and release to stop. The button turns red while you transmit and blue while the other watch is talking.

To pair a watch for the first time, tap **Make visible** on it (accept the system prompt), then **Find watches** on the other one, and tap it in the list. The system asks both watches to confirm pairing.

## Auto-connect to a trusted watch

Tap the ☆ next to a watch in the **Nearby watches** list, or the ☆ to the left of **End** on the talk screen while connected, to make it your trusted watch (one at a time). It then appears in a card at the top of the discovery screen.

- When the app opens, it starts looking for the trusted watch and connects without a tap, as long as the needed permissions are already granted. Tap the card to start it by hand, or ✕ to forget the watch.
- If the link drops on its own, the app keeps trying to reconnect. Auto-connect gives up after two minutes to save battery; tap the card to try again.
- The app dials the saved Bluetooth address directly, so neither watch has to be made discoverable again. The other watch only needs the app's radio running (for example, by trusting this watch too).

## Disconnect

**End** on the talk screen and **Stop radio** on the discovery screen do the same thing, as does the **Disconnect** action in the ongoing notification: close the link, stop scanning and listening, and stop the background service and its notification so the radio no longer uses battery. Auto-connect also stops until the app is opened again or the trusted card is tapped. The other watch sees the link drop and, if it trusts this watch, keeps trying to reconnect for two minutes.

## Known limitations and required device testing

- This is a local, one-to-one prototype. It does not support group channels, contacts, call history, or Internet-range communication.
- Bluetooth Classic range is roughly 10 m indoors and depends on walls and body position.
- The audio codec, speaker routing, mic gain, half-duplex arbitration, screen-off behavior, and battery use still need more physical-device testing.
- A connected-device and microphone foreground service keeps the link up with the screen off. To save battery the watch is otherwise allowed to sleep: incoming Bluetooth data wakes it, the app stays awake only a few seconds after link traffic, and the watches ping each other every 30 seconds. The audio stays in call mode for the whole connection, so the first words of a transmission are not clipped.
- Wireless debugging keeps the watch's Wi-Fi awake and costs noticeable battery; turn it off in Developer options when you are not installing builds.
- The app currently uses a simple local device-ID tie-breaker for simultaneous talk requests. It is not an authentication mechanism.

## Project layout

- `watch-app/`: standalone Wear OS app with Bluetooth peer discovery, the RFCOMM transport, microphone and speaker streaming, push-to-talk controls and settings.
- No companion-phone module or server module is required.
