[🇷🇺 Русский](README.md) | [🇬🇧 English](README_EN.md)

# LocalDex

Run Samsung DeX **entirely on your phone** — no dock, no cable, no computer, no root.

![The DeX desktop running on-device](docs/images/dex-on-device.jpg)

LocalDex creates a hidden second display on your phone, lets Samsung run the DeX desktop on it, and shows it fullscreen with full mouse-style interaction.

> **This is a fork of [sam1am/localdex](https://github.com/sam1am/localdex)** with a long list of improvements — see [Changes compared to the original](#changes-compared-to-the-original-sam1amlocaldex).

## Screenshots

| | | |
|---|---|---|
| ![Main screen](screenshots/main.png) | ![Settings](screenshots/settings.png) | ![FPS list](screenshots/fps_dropdown.png) |
| ![First launch](screenshots/first_launch.png) | ![DeX running](screenshots/dex_running.png) | |

## Features

- **Russian and English UI** — language switcher in the app header
- **Kabosu-styled interface**: gray palette, translucent pane cards, live animated backdrop, dark theme
- **Flexible settings** — every value is an editable dropdown with presets plus manual input:
  - Resolution and DPI: "Auto" (resolved from the device) or exact values
  - **FPS**: "Auto" (the phone's display refresh rate), "No limit", 30–240 or a custom number
  - **Bitrate**: "Auto", "No limit", 1–1000 Mbps or a custom number
  - **Video codec**: Auto (H265 → H264 → AV1 with automatic fallback), H264, H265, AV1
  - **Orientation**: Auto / Portrait / Landscape — with an explicit choice the phone rotates itself
  - **Audio output**: "On the phone" (audio stays as usual) or "Via the stream" (the server captures the device's audio and plays it on the viewing device — useful for remote mode and computer viewing)
- **Remote device**: connect to another phone over Wi-Fi; DeX and Mirror modes
- Every setting is saved instantly and survives a language switch

## Requirements

- Samsung device on **One UI 8 or later** (desktop on virtual displays)
- Android 11+ (wireless debugging)
- A Wi-Fi network (wireless debugging needs an active Wi-Fi connection; no data leaves the device — the connection is phone-to-itself)

## Setup

1. Grab the APK from the [releases page](https://github.com/xlarzov/localdex/releases/latest) or build it yourself (see [Building](#building)):
   - `localdex-v1.0.0-arm64-v8a.apk` — **most modern Samsung devices** (64-bit ARM)
   - `localdex-v1.0.0-armeabi-v7a.apk` — older 32-bit devices
   - `localdex-v1.0.0.apk` — universal (all architectures)
2. Enable **Developer options** (Settings → About phone → Software information → tap *Build number* 7 times).
3. Open LocalDex and follow the checklist:
   - Allow notifications (used to enter the pairing code).
   - Tap **Start Pairing** — LocalDex opens Developer options; go to **Wireless debugging → Pair device with pairing code**, then type the 6-digit code into the LocalDex notification's reply field.
4. Back in LocalDex: pick your settings and tap **Start DeX**.

Pairing is one-time. After the first successful connection LocalDex grants itself `WRITE_SECURE_SETTINGS` (over its own ADB shell) so it can switch wireless debugging back on automatically after a reboot or network change.

## Usage

- **Input is a virtual mouse**: one finger = click and drag (drag window handles to move windows), two fingers = scroll wheel. **Back** (gesture or key) is forwarded to DeX.
- Leave the viewer with Home; the session keeps running. Return (or stop) via the **LocalDex notification** — the notification's *Stop* action always ends the session.
- If the display does not come up within 5 seconds the session restarts automatically — no more long "stuck" connections.

## Viewing DeX from a computer

The virtual display is a normal Android display, so a computer with adb access to the phone can open and interact with the *same* DeX desktop with plain scrcpy:

```sh
scrcpy --display-id=<N>
```

The display id `N` is shown on the LocalDex main screen and in the notification while a session is running.

## Changes compared to the original (sam1am/localdex)

### Localization and UI
- Full Russian localization + RU/EN language switcher (persisted)
- New Kabosu-styled UI: gray palette, translucent pane cards, live animated backdrop (floating expressive shapes), pulsing status dot
- Dark theme (values-night)
- New app icon (phone → DeX desktop window), updated adaptive icon + monochrome for themed icons
- Toggle buttons with text autosizing — labels never truncate (Landscape, H264, etc.)
- Smooth locale switching (cross-fade instead of a black flash)
- ADB status moved to the bottom (semi-transparent text + a "Refresh status" button that highlights only when disconnected)
- The "Start DeX" button sits right under the app title
- Input errors clear as soon as the field is edited
- Removed the ✕ button from the viewer (stopping is done via the notification only)

### Settings
- Every value is an editable dropdown with presets and manual input: resolution, DPI, FPS, bitrate
- FPS: "Auto" = the phone's display refresh rate (dumpsys display), "No limit" = no scrcpy cap
- Bitrate: "Auto" = smart 100 Mbps cap, "No limit" = 500 Mbps
- Video codec: Auto / H265 / H264 / AV1 (the original shipped H264 only)
- Orientation: Auto (follows the device's actual position) / Portrait / Landscape — with an explicit choice the phone is rotated forcibly and restored on stop
- Fields persist instantly (on every text change and in onPause) — a locale switch never loses a selection
- Fixed mixed-script "Авто/auto" handling — normalized in any locale

### Connection and reliability
- Remote device: connect to another phone over Wi-Fi (IP + ADB port), pairing dialog, DeX/Mirror modes
- Codec fallback chain: H265 → H264 → AV1 — the session restarts with another codec automatically when the phone does not support it
- Audio output choice: on the phone or via the stream (audio is captured and decoded on the viewing device; an audio failure never affects video)
- Anti-stuck: if the display does not open within 5 seconds the session restarts itself (up to 2 times) instead of waiting out a minute-long retry loop
- Fixed auto-orientation: local via WindowManager, remote via dumpsys input (no shell pipes — `exec:` does not support them)
- Auto resolution/DPI read the device's Override values with a proper fallback

### Responsiveness and smoothness
- `requestUnbufferedDispatch` — touches are forwarded the moment the panel reports them (120–240 Hz), not batched to vsync
- `KEY_LOW_LATENCY` on MediaCodec — the decoder does not buffer frames deep in its pipeline
- Frames are rendered at the next vsync instead of by encoder PTS (removes jitter)
- Zero per-frame allocations (reusable buffer) and zero per-event allocations — fewer GC pauses
- URGENT_DISPLAY thread priority for I/O threads, batched control messages

### Code cleanup
- Removed unused strings, a color, the ACCESS_NETWORK_STATE permission, the constraintlayout dependency, duplicated listeners and dead code

## Windowed apps

Apps open as floating windows with a **drag handle** at the top: drag the handle to move, drag edges to resize, tap the handle for minimize / maximize / split-screen. Known quirk: the **split-screen** option in the handle menu moves the app to the phone's main screen, not to the DeX display.

## How it works

The interesting parts — the on-device ADB connection, the bundled scrcpy server and custom client, and the one-line trick that brings resizable windows back on One UI 8.5+ — are covered in the [technical breakdown](docs/TECHNICAL.md). Built on [libadb-android](https://github.com/MuntashirAkon/libadb-android) (ADB layer ported from [anyapk](https://github.com/sam1am/anyapk)) and [scrcpy](https://github.com/Genymobile/scrcpy).

## Building

```sh
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

If the install is blocked with `INSTALL_FAILED_VERIFICATION_FAILURE`:

```sh
adb shell settings put global verifier_verify_adb_installs 0
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell settings put global verifier_verify_adb_installs 1
```

## Notes & limitations

- Wireless debugging turns itself off on reboot; LocalDex re-enables it automatically once it holds `WRITE_SECURE_SETTINGS` (see Setup), otherwise flip it on manually in Developer options.
- With audio set to "On the phone" audio is not routed through the session; "Via the stream" adds a low-latency AAC audio stream.
- One session at a time.
