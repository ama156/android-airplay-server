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

## What changed

Merged pull requests: 68, 75, 81, 103, 108, 120, 121, 123, 124, 125, and the persistent surface from 76.

Added:

- Frames are shown when they are decoded, not when the next one arrives.
- Frame callbacks no longer wait for the UI thread.
- Direct video output is on by default and falls back to the GPU.
- Wi-Fi power saving is off while a sender is connected.
- Low-latency audio is on by default.
- The automatic resolution fits what the decoder can sustain.
- The log file is written in the background.
- Fixes for issues 118 (remote buttons) and 119 (crash on invalid requests).
