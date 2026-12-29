# AirPlay Fast: build, install and test

A modified build of [android-airplay-server](https://github.com/jqssun/android-airplay-server) (GPLv3).
It installs next to the official app, as "AirPlay Fast".

## 1. Build the APK

1. Install Android Studio, open it once and let the setup wizard finish.
2. Open **Settings > Languages & Frameworks > Android SDK**.
   - **SDK Platforms**: tick Android API 37.0.
   - **SDK Tools**: tick **Show Package Details**, then tick NDK `27.0.12077973` and CMake `3.22.1`.
   - Click **Apply**.
3. Choose **File > Open** and pick this folder (`airplay-fast`). Wait for the sync to finish.
   If it offers to upgrade the Gradle plugin, decline.
4. In the Terminal panel at the bottom, run:

   ```bash
   JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew assembleRelease
   ```

The APK is `app/build/outputs/apk/release/app-release.apk`. The first build also compiles OpenSSL and
FFmpeg, so it is much slower than later ones. Use the release build: debug builds run slower.

## 2. Install on a Samsung tablet

**By file**

1. Copy the APK to the tablet, for example with Google Drive.
2. Tap it in **My Files** and allow installing unknown apps when asked.
3. If Samsung blocks it, turn off **Settings > Security and privacy > Auto Blocker**, install, then
   turn it back on. Older tablets do not have this setting.

**By USB**

1. On the tablet, open **Settings > About tablet > Software information** and tap **Build number** 7 times.
2. Turn on **Settings > Developer options > USB debugging**, connect the cable and accept the prompt.
3. On the Mac, run:

   ```bash
   ~/Library/Android/sdk/platform-tools/adb install -r app/build/outputs/apk/release/app-release.apk
   ```

## 3. Test

1. Stop the server in the official app first. Both use port 7000, so only one can run.
2. Put the tablet and the iPhone or Mac on the same 5 GHz Wi-Fi.
3. Open AirPlay Fast and allow the permissions it asks for.
4. In its settings, turn on **Developer options**, then **Show debug overlay** below it.
5. On the iPhone, open Control Center > **Screen Mirroring** and pick the tablet.

| Test | What should happen |
| --- | --- |
| Open a menu on the iPhone, then stop touching it | The last change appears at once and does not stay stuck |
| Scroll a long page | Follows your finger more closely than the official app |
| Leave fullscreen and return with the iPhone still | The picture stays |
| Go to the home screen and return | The picture returns; before Android 14 it may stay black until the iPhone screen changes |
| Play a video for five minutes | Sound and picture stay in step, no crackling |

In the overlay, `Decode: 12.0 ms (direct)` is the decoder's own delay and how the picture reaches the
screen. `GPU` means the direct route was off or not available. `Drops` should stay at 0.

## 4. If something is wrong

**Direct video output** and **Low latency** are under **Developer options** in the app's settings.

| Problem | Change in settings |
| --- | --- |
| Black picture or wrong colors | Turn off **Direct video output** |
| Crackling sound | Turn off **Low latency** |
| Stutter, or Decode above about 30 ms | Set **Resolution** to Custom, 1280 by 800, then try **Maximum FPS** 30 |
| Still stutters | Set **H.265 (HEVC)** to Off |

## 5. After a crash or disconnect

1. Open the app again, go to **Logs** and tap the export (share) button. Send the file to yourself.
2. The file covers earlier runs too, and is kept while the app's screen is closed. Look near the time it happened:

| Line in the log | Meaning |
| --- | --- |
| `sender ended the session (TEARDOWN)` | Normal: the iPhone or Mac stopped it |
| `RAOP connection closed by the sender` without a TEARDOWN | The sender dropped the connection |
| `RAOP connection lost`, `Video connection lost` | Network problem |
| `Nothing heard from the sender for 7 s` | The connection has stalled; Wi-Fi signal and speed follow on the same line |
| `Disconnecting: nothing heard from the sender for 30 s` | The app cleaned up a dead session so that a new one can connect |
| `"nohold" feature: switch to new connection` | Another device took over |
| `Video problem: ...` | The decoder failed, and what the app did about it |
| `Session 60 s: ...` | Written every 30 s: decode time, drops, waits, Wi-Fi, memory, heat |
| `Main thread stuck` | The app froze; the lines below show where |
| `PREVIOUS RUN: ...` | How the last run crashed or was stopped |

The file contains your device names and local network addresses. Video links are left out.

If the server keeps being stopped in the background, open **Settings > Apps > AirPlay Fast > Battery** on the
tablet and choose **Unrestricted** (called "Optimize battery usage" on older versions).

## Mirror from a Mac over the USB cable

For devices whose USB tethering uses RNDIS, which macOS has no driver for. Needs USB debugging, adb and
Apple's command line tools. The Mac's own internet connection is not changed.

1. In the app's settings, set **Discoverable over** to **USB only** and restart the server.
2. Connect and unlock the tablet, then run this on the Mac and leave the window open:

   ```bash
   tools/usb-link/start.command
   ```

3. When it says the USB link is up, pick the tablet from **Screen Mirroring**.

It asks for the Mac password because it adds a network interface. Ctrl-C or unplugging the cable removes it.

## Galaxy Tab A 10.1 (SM-T515)

Start with everything on its default. If it stutters, set **Resolution** to Custom, 1728 by 1080, then
1280 by 800, then set **Maximum FPS** to 30. On Android 11 the picture can stay black after you leave the
app and come back, until something changes on the iPhone screen.

If the picture freezes and the app says this device's Wi-Fi has stopped passing data, turn the tablet's
Wi-Fi off and on. The tablet still shows "connected" when this happens.

## What changed

Version by version, with reasons: [CHANGELOG-FAST.md](CHANGELOG-FAST.md).

Merged pull requests: 68, 75, 81, 103, 108, 120, 121, 123, 124, 125, and the persistent surface from 76.

Added:

- Frames are shown when they are decoded, not when the next one arrives.
- Frame callbacks no longer wait for the UI thread.
- Direct video output is on by default and falls back to the GPU.
- **Smooth video** (Developer options, off by default) holds each frame up to 80 ms so that uneven Wi-Fi shows
  less.
- Android's own Wi-Fi power saving is left alone, as in the original app.
- Low-latency audio is on by default.
- The automatic resolution fits what the decoder can sustain.
- The log file is written in the background.
- Fixes for issues 118 (remote buttons) and 119 (crash on invalid requests).
- A broken video stream no longer blocks the next one, and network errors no longer stop the server.
- A sender that vanishes is noticed and disconnected after about 30 seconds.
- A busy decoder makes the sender slow down instead of dropping frames, and a failed one is restarted.
- Fix for issue 110 (crash when leaving the app on devices without picture-in-picture).
- A log that explains crashes and disconnects.
