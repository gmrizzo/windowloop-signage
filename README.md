# WindowLoop

**Digital signage for Android TV / Google TV.** Turns an ordinary smart TV into a shop-window display that
plays a folder of videos in a seamless, muted, endless loop, starts by itself after power loss, timer or
standby, and can be managed remotely from a laptop.

WindowLoop consists of two parts:

- **The player** (`kiosk-player/`): a small Android app that replaces the TV's home screen. It plays the
  videos from a local cache with Media3/ExoPlayer and exposes a token-protected HTTP API.
- **The control script** (`kiosk.py`): a Python 3 CLI (standard library only) that converts new videos into a
  TV-friendly format, uploads them to an SMB share, tells the TV to sync, and switches the TV on and off.

## Features

- **Seamless endless loop:** gapless transitions between videos of the same format, natural sort order
  (`01_…`, `02_…`, `10_…`), optional shuffle
- **Silent by design:** the audio track is never decoded; the TV itself is kept muted at volume 0
- **Portrait mode:** works with a TV mounted upright (rendering through a `TextureView`, D-pad remapping for
  the on-screen menu)
- **Robust:** runs as the HOME app, so it comes back after boot, wake-up and when somebody presses Home;
  watchdog restarts stalled playback and skips files the hardware can't decode
- **Offline-first:** videos are mirrored from an SMB share into local storage on demand only; network or VPN
  outages never interrupt playback; syncs are flushed to disk and survive a power cut
- **Video preparation:** `./kiosk.py prepare` converts originals (e.g. 4K or Dolby Vision/HDR phone footage)
  to 1080×1920 H.264 SDR without audio and keeps the converted folder in sync with the originals
- **Remote power control:** `./kiosk.py ein` / `aus` (on / standby) and the TV's daily on/off schedule
  (`./kiosk.py timer 10:00 22:00`), all over HTTP, no adb needed after setup
- **Maintenance menu:** press any key on the remote to get status, sync now, Android settings

## How it works

```
Power on / timer / wake-up ─► Android starts HOME ─► WindowLoop (HomeActivity)
                                                      • plays local cache, gapless, REPEAT_ALL, no audio
                                                      • watchdog: errors / stalls -> restart, skip bad files
                                                      • sync on demand: SMB share -> app storage (smbj)
                                                      • HTTP API :8080 (bearer token)  ◄── kiosk.py on your laptop

Laptop: originals on the share ─► kiosk.py prepare (ffmpeg) ─► share/kiosk/ ─► TV syncs ─► plays
```

## Requirements

- An **Android TV / Google TV** with Android 11 or newer (developed and tested on a Google TV with
  **Android 14** and a **MediaTek** SoC). Some features (power schedule, power-on after a power cut, codec
  limits) are vendor specific and **may work differently on your TV**, see
  [docs/setup.md](docs/setup.md#vendor-specific-features).
- **adb** with network debugging for the one-time setup
- To build the player: **JDK 17+** and the **Android SDK** (platform 35); Gradle comes with the wrapper
- On the control machine: **Python 3**, **ffmpeg**, and an **SMB share** reachable from both the control
  machine and the TV (macOS: `mount_smbfs` is used, or a share already mounted in Finder)

## Quick start

```bash
# 1. Build the player (see docs/setup.md for signing)
cd kiosk-player && ./gradlew assembleRelease && cd ..

# 2. Install it on the TV and make it the home app (full list of steps in docs/setup.md)
adb install -r kiosk-player/app/build/outputs/apk/release/app-release.apk

# 3. Configure the control script
cp kiosk.env.example kiosk.env && cp nas.env.example nas.env && chmod 600 kiosk.env nas.env
#    ...fill in TV address, API token, SMB share and credentials

# 4. Daily use
./kiosk.py prepare        # convert new originals and update the TV
./kiosk.py status         # what is playing, sync state, power schedule
./kiosk.py aus | ein      # standby / on
./kiosk.py timer 10:00 22:00
```

**The full step-by-step guide is in [docs/setup.md](docs/setup.md)**, including what each setting does and
how to undo everything.

## Repository layout

| Path | Contents |
|---|---|
| `kiosk-player/` | Android app (Gradle project, Java, Media3, smbj) |
| `kiosk.py` | control CLI (Python 3, standard library only) |
| `kiosk.env.example`, `nas.env.example` | templates for the (git-ignored) credential files |
| `docs/setup.md` | installation, configuration, troubleshooting, rollback |

## Security notes

- The HTTP API is plain HTTP inside your LAN, protected by a random bearer token. Do not expose port 8080 to
  the internet; use a VPN for remote sites.
- `kiosk.env`, `nas.env`, `keystore.properties` and keystores are git-ignored. Keep them private.
- Turn off **wireless debugging** on the TV once the setup is done.

## Status

Built for a single shop-window installation and used in production there. On-screen texts, CLI output and
code comments are currently **German**. Contributions (translations, other vendors' power APIs) are welcome.

## License

[MIT](LICENSE). Third-party libraries: [AndroidX Media3](https://github.com/androidx/media) (Apache-2.0),
[smbj](https://github.com/hierynomus/smbj) (Apache-2.0) and its dependencies.
