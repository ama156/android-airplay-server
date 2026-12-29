# Changes in AirPlay Fast

Based on [android-airplay-server](https://github.com/jqssun/android-airplay-server) 0.0.36. Newest first. Each version has a tag of the same name.

## fast7

**Why:** there was no sound on the SM-T515, although the sender was sending it.

- Android reported a wrong audio device id moments after every start. AAudio took that for a device change and disconnected, and the app reopened it about 16 times a second without a sound. It was seen after the tablet's audio service had crashed and restarted.
- After three such disconnects in a row, the app now uses OpenSL ES, which does not disconnect on device changes. Checked on the tablet: sound returned within a second and played without gaps.

## fast6

**Why:** mirroring over USB crashed about 5 seconds after connecting, and an audio crash was found in the same logs.

- Crash fixed: the search for the sender's remote control port (from pull request 108) failed with "Network is unreachable" on a device without a default route, such as a tablet with Wi-Fi off, and nothing caught the error. It now asks on each network interface by name, and a failure no longer ends the app.
- Crash fixed: when the audio device was lost, a closed audio stream could be freed while Oboe's error thread still used it. Closed streams are now kept for a while first. This depends on timing and could not be reproduced on demand.
- New Mac helper in `tools/usb-link`: carries the stream over the USB cable. macOS has no driver for RNDIS, the USB tethering mode of many older Android devices, so mirroring over USB did not work with them. In a test, replies took about 1 ms, and nothing was lost.

## fast5

**Why:** fast4 made the delay grow without end.

- Frames are now timed when they arrive, so the delay no longer builds up. In a simulation it stays at about 85 ms, where fast4 passed 400 ms within two minutes.
- Smoothing is off by default, as the **Smooth video** setting under Developer options. It has not been tested on a tablet since the fix.

## fast4

**Do not use this version: the picture falls further and further behind. Fixed in fast5.**

**Why it was made:** Wi-Fi delivered frames unevenly, which showed as stutter.

- Frames are held briefly so that they appear at an even pace.

**What went wrong:** frames were timed after they had already waited their turn, so each delay was added to the next one.

## fast3

**Why:** the Wi-Fi jam also happened with the high-performance mode of fast2.

- The app no longer changes Wi-Fi power saving at all, as in the original app. A session of about 15 minutes then ran without a jam. The cause of the jam is still unknown, so it may return.

## fast2

**Why:** mirroring froze after a while on a Galaxy Tab A (SM-T515). The tablet still showed "connected", but its Wi-Fi passed no data.

- The app now tells the two cases apart: it checks whether the router answers, and says whether this device's Wi-Fi has jammed or the sender has gone quiet.
- The low-latency Wi-Fi mode added in fast1 was replaced by the high-performance mode, as a possible cause. It was never proven to be the cause.
- Clearer message when the server cannot start.

## fast1

First version, based on 0.0.36. Goal: less delay when mirroring, and fewer dropped sessions.

**Merged pull requests from the original project** (their authors keep the credit in the history)

- 68: AirPlay Video falls back to other decoders, then to H.264
- 75: ignore stale HLS properties; restore the background receiver after the process dies
- 81: avoid multi-second audio stalls after seeks
- 103: keep AirPlay Video URLs out of the logs
- 108: find the sender's remote control port when Android's own lookup fails
- 120: long HLS language codes no longer crash the receiver
- 121: correct PINs are no longer refused at random
- 123: do not ask for a frame rate the decoder cannot handle
- 124: option to draw mirrored video straight to the screen
- 125: verify the OpenSSL download
- 76: only the persistent surface was taken from it

**Changed, and why**

- Frames are shown as soon as they are decoded. Before, a frame waited for the next one to arrive, so the last change on a still screen came late.
- Frame callbacks no longer run on the UI thread, where they waited behind drawing.
- Direct video output and low-latency audio are on by default, to skip extra copies and buffers.
- The automatic resolution fits what the decoder can sustain, so weak devices are not overloaded.
- Streams that end on network errors are cleaned up. Before, a broken stream could block the next one or stop the server.
- A sender that vanishes is disconnected after about 30 seconds, so that a new one can connect.
- A busy decoder slows the sender down instead of dropping frames, and a failed decoder is restarted.
- A log on disk explains crashes and disconnects, because they could not be diagnosed before.
- Fixes for issues 110, 118 and 119 of the original project.
