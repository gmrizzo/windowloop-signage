# WindowLoop – setup guide

This guide turns an Android TV / Google TV into a dedicated signage display. It was developed on a Google TV
with **Android 14** and a **MediaTek** SoC (Full-HD panel, 32-bit userspace, ~1 GB RAM). Steps marked
**(vendor specific)** depend on the TV's firmware and may need adjusting on other models.

> **Read first.** The setup disables the Google TV home screen and changes system settings. Everything is
> reversible (see [Rollback](#rollback)), and a factory reset restores the original state. Test on a device you
> can physically reach.

## Vendor-specific features

> **Your TV may differ.** Everything below was observed on **one** Google TV model with Homwee/Changhong
> firmware on a MediaTek SoC. Other brands, models or firmware versions can use different package names,
> settings keys, menu paths and values, or lack a feature entirely. Check on your own device (e.g.
> `adb shell settings list global`, `adb shell pm list packages`) before applying vendor-specific steps.

| Feature | Depends on | Observed on the reference TV |
|---|---|---|
| Power schedule (`./kiosk.py timer`) | vendor TV service and its settings keys | MediaTek `com.mediatek.tv.service`, keys `tv_timer_power_*` in `Settings.Global` ([step 9](#9-power-control-and-schedule)) |
| Power on after a power cut | vendor factory menu | Homwee factory app, *Design Mode → Power on* ([step 10](#10-optional-tweaks)) |
| Video in portrait mode | whether the SoC's video overlay can rotate | it can't: WindowLoop uses a TextureView ([step 6](#6-display-settings-and-portrait-mode)) |
| D-pad rotated with the display | remote's input profile ("orientation aware") | yes: WindowLoop remaps for its own menu ([step 6](#6-display-settings-and-portrait-mode)) |
| Auto power-off after inactivity | vendor power menu | in the vendor's power settings, not in Android settings ([step 6](#6-display-settings-and-portrait-mode)) |
| Supported codecs / resolutions | SoC decoder | H.264/HEVC 8-bit up to 1080p; no 4K, no Dolby Vision ([step 8](#8-videos-formats-and-the-prepare-workflow)) |
| Bootloader chime | firmware | not switchable ([step 10](#10-optional-tweaks)) |

The generic parts (player, sync, HTTP API, home-app setup, Doze/Low Power Standby, device admin) only rely on
standard Android APIs and should work on any Android TV with Android 11 or newer; the Google TV launcher
steps apply to Google TV devices.

Contents:

0. [Vendor-specific features](#vendor-specific-features)
1. [Prepare your computer](#1-prepare-your-computer)
2. [Build the player](#2-build-the-player)
3. [Connect adb](#3-connect-adb)
4. [Install the player and make it the home app](#4-install-the-player-and-make-it-the-home-app)
5. [Provision token and permissions](#5-provision-token-and-permissions)
6. [Display settings and portrait mode](#6-display-settings-and-portrait-mode)
7. [Configure the control script and the video source](#7-configure-the-control-script-and-the-video-source)
8. [Videos: formats and the prepare workflow](#8-videos-formats-and-the-prepare-workflow)
9. [Power control and schedule](#9-power-control-and-schedule)
10. [Optional tweaks](#10-optional-tweaks)
11. [Remote sites and VPN](#11-remote-sites-and-vpn)
12. [HTTP API](#12-http-api)
13. [Troubleshooting and lessons learned](#13-troubleshooting-and-lessons-learned)
14. [Rollback](#rollback)

---

## 1. Prepare your computer

macOS commands are shown; Linux works the same with your package manager.

```bash
brew install --cask android-platform-tools      # adb
brew install ffmpeg                             # video conversion for "prepare"
# To build the player: a JDK 17+ and the Android SDK (platform 35), e.g. via Android Studio or:
brew install --cask android-commandlinetools
sdkmanager "platforms;android-35" "build-tools;35.0.0"
```

Python 3 (standard library only) runs `kiosk.py`.

## 2. Build the player

```bash
cd kiosk-player
echo "sdk.dir=/path/to/android/sdk" > local.properties     # if ANDROID_HOME is not set
./gradlew assembleRelease
# -> app/build/outputs/apk/release/app-release.apk
```

**Signing.** Without further configuration the release APK is signed with the debug key, which is fine for a
first test. For a permanent installation create your own keystore and reference it in
`kiosk-player/keystore.properties` (git-ignored; template: `keystore.properties.example`).
**Keep that keystore**: Android only installs updates signed with the same key. Losing it means uninstalling
the app and redoing the provisioning in step 5.

The build needs network access to Google Maven and Maven Central (Android Gradle Plugin, Media3, smbj). If an
outgoing firewall blocks the JDK or the Gradle wrapper download, allow them or use a locally installed Gradle.

## 3. Connect adb

On the TV: *Settings → System → About → Android TV OS build*: press OK seven times to unlock the developer
options. Then *Settings → System → Developer options → Wireless debugging*: enable it, choose *Pair device
with pairing code* and pair once:

```bash
adb pair <TV-IP>:<PAIRING-PORT> <CODE>
adb connect <TV-IP>:<PORT>          # the port changes after every reboot of the TV
export ANDROID_SERIAL=<TV-IP>:<PORT>
```

Some TVs also accept classic `adb connect <TV-IP>:5555` while a debugging session is active.

## 4. Install the player and make it the home app

WindowLoop must be the **HOME app**. Many TVs don't really power off but suspend to RAM: on power-on there is no
`BOOT_COMPLETED`, so "start on boot" apps don't trigger, but Android always starts the home app.

```bash
adb install -r kiosk-player/app/build/outputs/apk/release/app-release.apk
```

On **Google TV** the built-in launcher ignores `set-home-activity`. Disable it, **but first** disable the setup
wizard's recovery activity, which otherwise takes over the home role and crashes in a restart loop:

```bash
adb shell pm disable-user --user 0 com.google.android.tungsten.setupwraith    # FIRST
adb shell pm disable-user --user 0 com.google.android.apps.tv.launcherx
adb shell cmd package set-home-activity local.kiosk.launcher/.HomeActivity
adb shell cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME
# -> local.kiosk.launcher/.HomeActivity
```

Press Home: WindowLoop shows "Keine Quelle konfiguriert" ("no source configured") until step 7.

## 5. Provision token and permissions

All of these are one-time adb commands. They survive app updates (`adb install -r`) and reboots, and are
lost when the app is uninstalled.

```bash
TOKEN=$(LC_ALL=C tr -dc 'A-Za-z0-9' </dev/urandom | head -c 32)
echo "KIOSK_TOKEN=$TOKEN"            # put it into kiosk.env (step 7)

# API token (the receiver only accepts senders holding android.permission.DUMP, i.e. the adb shell)
adb shell am broadcast -n local.kiosk.launcher/.ProvisionReceiver --es api_token "$TOKEN"

# Power schedule: write the TV's timer settings (Settings.Global)
adb shell pm grant local.kiosk.launcher android.permission.WRITE_SECURE_SETTINGS
# Remote "off": device admin with the single policy force-lock (DevicePolicyManager.lockNow)
adb shell dpm set-active-admin --user 0 local.kiosk.launcher/.AdminReceiver
# Remote "on": allow waking the screen (Android 14 app-op for ACQUIRE_CAUSES_WAKEUP)
adb shell appops set local.kiosk.launcher TURN_SCREEN_ON allow
# Keep the HTTP API reachable while the TV is in standby
adb shell dumpsys deviceidle whitelist +local.kiosk.launcher
adb shell settings put global low_power_standby_enabled 0
```

Why the last two are needed: in standby, Android's *Low Power Standby* and Doze cut network access for apps
after about five minutes, so `./kiosk.py ein` would no longer reach the TV. The price is a somewhat higher
standby consumption (Wi-Fi stays connected, display off). Wake-on-WLAN magic packets did not wake the tested
TV from deep standby.

**Before uninstalling the app** it has to give up the device-admin role, otherwise Android refuses:
`curl -X POST -H "Authorization: Bearer $KIOSK_TOKEN" http://<TV-IP>:8080/power/admin-remove`

## 6. Display settings and portrait mode

```bash
# no screensaver / ambient mode, no screen timeout
adb shell settings put secure screensaver_enabled 0
adb shell settings put secure screensaver_activate_on_sleep 0
adb shell settings put secure screensaver_activate_on_dock 0
adb shell settings put system screen_off_timeout 2147483647
```

Also check the TV menu for an **automatic power-off after inactivity** (EU energy regulations, often 4 hours)
and disable it there. On the tested TV it lives in the vendor's power settings, not in Android settings.

**Portrait mounting:** rotate the whole UI. Use rotation `1` or `3` depending on which way the TV is mounted:

```bash
adb shell wm fixed-to-user-rotation enabled
adb shell wm user-rotation lock 1        # or 3 if the picture is upside down
```

Notes:

- WindowLoop renders video through a **TextureView**. With the usual SurfaceView the video goes to a hardware
  overlay plane that, on MediaTek TV SoCs, **cannot rotate**: the picture shows up unrotated and stretched.
  Screenshots (`adb shell screencap`) are composed differently and look correct, so only trust your eyes.
- Android rotates the D-pad keys together with the display (the remote's input profile is "orientation
  aware"). WindowLoop reverses that for its own menu (`dpad_fix`, on by default). In the Android settings the
  arrows stay rotated; for longer maintenance there, temporarily use `wm user-rotation lock 0`.

## 7. Configure the control script and the video source

```bash
cp kiosk.env.example kiosk.env && cp nas.env.example nas.env && chmod 600 kiosk.env nas.env
```

- `kiosk.env`: TV address, port (8080) and the token from step 5
- `nas.env`: SMB host, share, user and password; `NAS_SOURCE_PATH` (originals, empty = share root) and
  `NAS_PATH` (converted videos, default `kiosk`; the TV plays only this folder)

```bash
./kiosk.py status        # API reachable?
./kiosk.py prepare       # converts originals -> share/kiosk/, sets the TV's source, syncs
./kiosk.py test-nas      # optional: lets the TV list the share without changing anything
```

The TV only syncs when told to (`prepare`, `reload`, `sync` or the menu). An automatic interval can be enabled
with `./kiosk.py set sync_interval_h 6`; `0` (default) means manual only.

## 8. Videos: formats and the prepare workflow

Put originals into the share (any sub folder except the output folder), then run `./kiosk.py prepare`:

- every new or changed original is converted to **1080×1920, H.264 High, 8-bit SDR, 30 fps, without audio**
  (HDR/HLG is detected and converted to SDR, rotation metadata is applied, landscape videos are centered with
  black bars)
- results go to `kiosk/` on the share; `kiosk/.kiosk-prepare.json` remembers what was converted
- deleting an original removes its converted file; then the TV syncs and restarts the playlist from the start
- `--no-reload` only converts, `--force` converts everything again

Why convert at all:

- Typical TV SoCs decode H.264/HEVC **up to 1080p 8-bit**. 4K and Dolby Vision / HEVC 10-bit (what current
  phones record by default) fail with `NO_EXCEEDS_CAPABILITIES`. WindowLoop checks every file with Android's
  codec list before playing and skips unplayable ones (`./kiosk.py status` shows them with the reason).
- Transitions are **gapless only between videos of the same format**. A change of resolution forces the decoder
  to reconfigure (measured ~0.3 s of black).

Sync details: downloads go to `.part` files and are renamed when complete; if the source reports **zero**
videos, nothing is deleted (protects against an unmounted share); free space is checked first (300 MB reserve);
files, deletions and the manifest are `fsync`ed, so a power cut right after a sync doesn't roll the cache back.

## 9. Power control and schedule

```bash
./kiosk.py aus                   # standby now (like the power key)
./kiosk.py ein                   # on now (works from standby, see step 5)
./kiosk.py timer                 # show the TV's on/off schedule
./kiosk.py timer 10:00 22:00     # daily on at 10:00, off at 22:00 (--einmal = once)
./kiosk.py timer --aus           # disable both timers
```

**(vendor specific)** The schedule uses the TV's own timer. On the tested MediaTek firmware it is stored in
`Settings.Global`:

| Key | Meaning |
|---|---|
| `tv_timer_power_on_timer_values` / `tv_timer_power_off_timer_values` | `HH:MM` |
| `tv_timer_power_on_time_type_entry_values` / `…_off_…` | `0` off, `1` daily, `2` once |

`com.mediatek.tv.service` observes these keys and applies changes immediately: it schedules the power-off as an
alarm (`mtk.intent.power.off`) and powers the TV on at the on-time. That broadcast itself requires a
`signature|privileged` permission, which is why the remote "off" uses `lockNow()` instead. On other vendors
look for similar keys with `adb shell settings list global | grep -i timer`.

## 10. Optional tweaks

**Power on after a power cut (vendor specific).** By default many TVs return to standby when power comes back.
On firmwares with the Homwee/Changhong factory app the factory menu (`adb shell am start -n
com.homwee.factory/.FactoryActivity`) has *Design Mode → Power on*: `twice` (standby), `memory` (last state),
`once` (always on). Navigate carefully: the factory menu also contains panel parameters and a factory reset
right next to harmless entries. Close it with `adb shell cmd activity stack remove <taskId>`.
**This may be different on your TV:** other firmwares use another factory app (or a secret key sequence in the
picture menu), other menu paths and other value names, and some offer the option in the normal power settings.
Only change settings whose meaning you know.

**Debloating.** Disabling unused system apps frees RAM (on a ~1 GB device the player was otherwise killed in
standby). Candidates that were disabled without side effects for signage use (`pm disable-user --user 0 …`):
telemetry and feedback (`com.google.android.feedback`, `com.android.tv.feedbackconsent`), Assistant
(`com.google.android.katniss`), Chromecast (`com.google.android.apps.mediashell`), streaming apps, screensaver
(`com.google.android.apps.tv.dreamx`, `com.android.dreams.basic`), Play Store (`com.android.vending`, stops
background updates). Don't touch Google Play services (`com.google.android.gms`, `com.google.android.gsf`) or the
vendor's TV services, which also run the power timer. Keep a list of what you disabled; `pm enable` restores it.

**Sound.** The boot chime played by the bootloader is part of the firmware and is not affected by Android's
volume. A short beep with a pop-up "find my remote" comes from the remote's *find* function, not from the TV.

## 11. Remote sites and VPN

- The TV can reach the SMB share through a site-to-site VPN. The two sites' LANs must not use the same subnet.
- The SMB server must accept TCP 445 from the TV's subnet.
- Change `KIOSK_HOST` in `kiosk.env` when the TV moves, then `./kiosk.py test-nas` and `./kiosk.py status`.

## 12. HTTP API

All requests need `Authorization: Bearer <KIOSK_TOKEN>`; responses are JSON.

| Request | Effect |
|---|---|
| `GET /status` | player, sync state, cached videos, configuration (without password), power, log |
| `POST /reload` | sync, then restart the playlist from the first video |
| `POST /sync` | sync; playlist reloads only on changes |
| `POST /test` | body like `/config`: list the source without saving anything |
| `POST /config` | `nas_host`, `nas_share`, `nas_path`, `nas_user`, `nas_pass`, `nas_domain`, `local_source`, `sync_interval_h`, `shuffle`, `dpad_fix` |
| `GET /power` | screen on/off, schedule, available permissions |
| `POST /power` | `on_time`/`off_time` (`HH:MM`), `on_mode`/`off_mode` (`off`/`daily`/`once`) |
| `POST /power/on` / `POST /power/off` | wake / standby |
| `POST /power/admin-remove` | give up the device-admin role (before uninstalling) |

`local_source` (`file:///…`) plays from a folder on the TV instead of SMB; it needs
`adb shell pm grant local.kiosk.launcher android.permission.READ_MEDIA_VIDEO`.

## 13. Troubleshooting and lessons learned

| Symptom | Cause / fix |
|---|---|
| Video stretched and not rotated in portrait, screenshots look fine | hardware video plane can't rotate; WindowLoop uses a TextureView |
| After standby the screen stays black (seen with Kodi) | a suspended app instance froze; WindowLoop releases the player in `onStop` and rebuilds it on wake |
| `./kiosk.py ein` unreachable after ~5 min of standby | Doze / Low Power Standby, see step 5 |
| Old videos are back after a power cut | fixed: syncs are `fsync`ed (before, unflushed writes were lost) |
| A file is skipped | `./kiosk.py status` shows "NICHT ABSPIELBAR" (not playable) with the codec; run `prepare` |
| After maintenance an app stays in front | press Home; Android shows the next app in the task stack before the home app |
| Remote arrows rotated in Android settings | expected, see step 6 |
| Changing timers has no effect | check the keys on your firmware (`settings list global`), see step 9 |

Why not Kodi: it was the first approach. Kodi 21 no longer runs `autoexec.py`, cannot play video gaplessly
(black frame and audio re-initialisation at every file change), froze after waking from standby, and streaming
over a VPN on every loop wastes bandwidth. WindowLoop replaced it.

## Rollback

```bash
curl -X POST -H "Authorization: Bearer $KIOSK_TOKEN" http://<TV-IP>:8080/power/admin-remove
# Order matters: the launcher FIRST. With setupwraith enabled but no Google TV launcher,
# its RecoveryActivity takes the home role and crashes in a loop.
adb shell pm enable com.google.android.apps.tv.launcherx
adb shell pm enable com.google.android.tungsten.setupwraith
adb uninstall local.kiosk.launcher
adb shell settings put global low_power_standby_enabled 1
adb shell wm user-rotation free; adb shell wm fixed-to-user-rotation default
adb shell settings put secure screensaver_enabled 1
adb shell settings put system screen_off_timeout 600000
# re-enable debloated apps with: adb shell pm enable <package>
```

A factory reset restores everything except values stored by the vendor's factory menu.
