# RE-LSC — account-free LSC Smart Connect control (Android + Linux)

> **AI-generated code notice:** substantial portions of the code, tests, and documentation in this repository were generated or modified with an AI coding agent (**OpenCode**, using **DeepSeek V4.1 Flash**) under human direction, then tested on real hardware where described in `REPORT.md`. AI output can contain mistakes — review the code before relying on it. See [NOTICE.md](NOTICE.md) for credits, licenses, and the full disclosure.

This project reverse-engineers the **LSC Smart Connect 2.0.7** Android app (`com.lscsmartconnection.smart`) and provides an account-free replacement workflow for LSC/Tuya lightbars and bulbs:

- **RE-LSC Local** — Android app (`com.relsc.light`), a modified MIT-licensed fork of [Tuyeasie](https://github.com/esauvisky/Tuyeasie), that pairs LSC/Tuya lights with an automatic **guest** Tuya session. **No email, password, or account sign-up is needed.** It has a Light panel (power, brightness, colour temperature, colour presets/hue/saturation, presets/randomizers) and exports a bundle for Linux.
- **`re-lsc`** — Linux CLI and optional lightweight **KDE Plasma GUI** (`./re-lsc-gui` / `./re-lsc gui`) that control the same lights **entirely over your LAN** (Tuya local protocol, TCP 6668) using the exported device IDs, local keys, and DP schema. It supports presets/randomizers and an optional KDE/KWin Wayland **ambilight** mode. At control time it uses **no account and no cloud connection**.
- **`REPORT.md`** — full reverse-engineering notes (keys, signing, encryption, API endpoints, guest onboarding, verification).
- **`NOTICE.md`** and `LICENSES/` — credits and third-party license texts.

The prebuilt APK is at `dist/RE-LSC-Local-2.0.7-re5.apk` (SHA-256 in `dist/SHA256SUMS`; signed with a private release key that is not included in this repository; see [Rebuild the Android app](#rebuild-the-android-app)).

---

## Quick start

### 1. Pair your lights in RE-LSC Local (no email/account)

On your Android phone, open **RE-LSC Local**.

1. **Connect to Home Wi-Fi** — pick your **2.4 GHz** Wi-Fi network and enter its password, then **Continue**.  
   The app immediately creates a temporary Tuya *guest* session in the background. There is no login, e-mail, password, or Home Assistant step.
2. Put the **lightbar** (or bulb) into pairing mode (usually power-cycle / hold the button until it blinks; a hotspot named `SmartLife-XXXX` or BLE advertisement appears).
3. On the **Pair** tab tap **SCAN** and follow the prompts. If the app asks for Nearby devices/Location/Bluetooth permissions, allow them (they were pre-granted over adb, but Android may ask again after updates).
4. Repeat for each additional light.

> The official LSC Smart Connect app does not need to be installed. If a light was previously paired to another account/app, remove/factory-reset it first. Do not use the official LSC app to re-pair afterwards — re-pairing rotates the device's local key.

### 2. Export the Linux control bundle from the phone

In **RE-LSC Local** → **Devices** tab → **Linux control (no account)** → **Export for Linux**.

The app writes:

```
/sdcard/Android/data/com.relsc.light/files/relsc-export.json
```

The bundle contains, for every paired device: device ID, **localKey**, LAN IP/protocol version (when already discovered), and the full DP schema.

### 3. Import on Linux

Run the commands below from the repository root (examples assume the checkout directory is `re-lsc`). For a fresh checkout, create the Python environment first:

```bash
python3 -m venv --system-site-packages .venv
.venv/bin/pip install -r linux/requirements.txt
# Wayland ambilight also needs the system python-dbus and numpy packages, e.g. python3-dbus on KDE.
```

With the phone connected via adb (omit `-s <serial>` when only one device is connected):

```bash
cd re-lsc
./re-lsc pull -s <serial>
./re-lsc list
```

Or pull manually / import an existing file:

```bash
adb -s <serial> pull /sdcard/Android/data/com.relsc.light/files/relsc-export.json /tmp/relsc-export.json
./re-lsc import /tmp/relsc-export.json
```

`pull`/`import` stores the bundle in `~/.config/re-lsc/config.json` (mode `0600`). **Keep this file private:** it contains device IDs and local keys, which are the devices' LAN credentials. Re-export and re-import whenever you add a device or re-pair one.

### 4. Control the lights from Linux

```bash
cd re-lsc

./re-lsc list                       # devices and detected light capabilities
./re-lsc status "Monitor Strip"     # decoded power/mode/colour + raw DPs
./re-lsc on "Monitor Strip"
./re-lsc off "Monitor Strip"
./re-lsc toggle "Monitor Strip"
./re-lsc bright "Monitor Strip" 60    # colour-only fallback: dims via HSV value
./re-lsc color "Monitor Strip" blue # #RRGGBB, rgb:255,136,0, hue,sat[,value%], or a colour name
./re-lsc color "Monitor Strip" '#ff8800'
./re-lsc raw "Monitor Strip" --code work_mode scene
./re-lsc raw "Monitor Strip" --code switch_led true
./re-lsc ui "Monitor Strip"         # interactive prompt
```

`DEVICE` can be a name, device ID, any unique ID prefix, or its number in `re-lsc list`.  
If only one device is configured, `status` can omit it. The examples use a device named `Monitor Strip`; replace it with your own device's name or ID.

### Presets / profiles (CLI + Android)

Save the light exactly as you like it, then re-apply that state from Linux or the phone. Profiles are **shared, device-aware snapshots**: power, mode, colour (normalised HSV), brightness, colour temperature and extra writable light DPs. Applying a profile uses only the fields the target light supports; extra raw DPs are matched by schema code (or by DP ID only on the same product). `work_mode` is applied last so saved scene/music modes are not overwritten by the colour write.

**Linux CLI**

```bash
./re-lsc profile save "Movie Night" "Monitor Strip"     # snapshot the live light state
./re-lsc profile list                                    # show all saved presets
./re-lsc profile show "Movie Night"                      # full JSON snapshot
./re-lsc profile apply "Movie Night" "Monitor Strip"     # restore it (aliases: load, use)

./re-lsc profile define "Reading" "Monitor Strip" \
    --power on --mode colour --color '#ffcc88' --bright 35
./re-lsc profile define "Warm White" --mode white --temp 20 --bright 70   # for bulbs with temp/bright DPs
./re-lsc profile define "Party" "Monitor Strip" --raw lightpixel_number_set=88 --color cyan

./re-lsc profile random "Monitor Strip"                  # create + save a random viable preset ("Random N")
./re-lsc profile random "Monitor Strip" -n "Neon"        # same, with a custom name
./re-lsc profile random "Monitor Strip" --preview        # print the random preset without saving
./re-lsc profile apply-random "Monitor Strip"            # apply a random compatible saved preset

./re-lsc profile delete "Neon"
./re-lsc profile export ~/relsc-profiles.json            # portable profile file
./re-lsc profile import ~/bulb-profiles.json             # merge profiles from another machine
```

- Device can be omitted whenever only one light is configured.
- `profile define --raw DP=VALUE` accepts either a DP ID or a schema code and validates it against the device.
- `profile random` only chooses modes/ranges the device actually exposes (for Monitor Strip: colour mode with a valid 12-hex payload; for a white+colour bulb: either random white temperature/brightness or random hue/saturation/level/brightness). It sets power on if a power DP exists.
- `profile apply-random` skips saved presets that are not compatible with the target light and avoids repeating the last random choice when another compatible preset exists.
- In the interactive `./re-lsc ui "Monitor Strip"` shell: `pl` lists profiles, `ps <name>` snapshots the live state, `p <name>` applies, `pr` applies a random compatible profile, `pn [name]` creates a random preset, `?` shows all commands.
- Example presets created during live hardware testing: **Scene Red** (`on / scene / 000003e803e8` + raw DP 53=88), **Blue 40** (blue, level 400/1000), **Green 50** (green, level 500/1000).

**Android (RE-LSC Local 2.0.7-re5 and later)**

On a device screen, the **Light** card now has a **Presets** section:

- Tap any preset chip to apply it; tap its **×** to delete it.
- **Save current state as preset** — snapshots the displayed power/mode/colour/brightness/temperature and extra light DPs under a name you choose (same name overwrites after confirmation on the button).
- **Apply random saved preset** — picks one of your saved presets that is compatible with the open light and applies it.
- **Create & save random preset** — generates a random viable preset for the open light (auto-named `Random 1`, `Random 2`, …), saves it, and adds it to the chips.

Presets are stored in the app (`reslc_light_presets` SharedPreferences), shared across all paired lights, and use the same snapshot/device-aware semantics and mode-last ordering as the CLI. The Android preset store is separate from the Linux CLI's `~/.config/re-lsc/config.json`; use the CLI `profile export/import` for moving CLI presets between machines.

**LAN discovery / overrides**

```bash
./re-lsc scan                                   # listen for Tuya UDP broadcasts (6666/6667/7000)
./re-lsc status lightbar                        # auto-discovers IP/version if missing
./re-lsc set lightbar --ip 192.168.1.50 --version 3.4
```

The Linux machine and lights must be on the same LAN/VLAN and TCP port 6668 must be reachable. If UDP broadcast is blocked, set the IP manually. Supported local protocol versions: `3.1`, `3.3`, `3.4`, `3.5` (auto-tried if unknown).

### KDE Plasma GUI (`re-lsc-gui`)

For desktop use on KDE Plasma 6, launch the lightweight native Qt6/Breeze GUI:

```bash
./re-lsc-gui        # or: ./re-lsc gui
```

- **Low footprint:** built with native Qt6 Widgets (`PyQt6` preferred, `PySide6` fallback) using Plasma's Breeze style — no Electron/Chromium, no cloud services, no background GUI daemon. Closing the window exits the GUI completely; Ambilight runs independently in its existing detached daemon process.
- **Full feature coverage:**
  - **Light:** device selector, live refresh, power switch, wake, work modes, brightness / colour-level slider, colour temperature, interactive HSV pad + hue bar + swatches + hex/picker, and a collapsible Raw Data Points inspector & writer.
  - **Presets:** save live state, define/edit presets (including raw DPs), create & apply random presets, set/clear startup default, inspect JSON, import/export.
  - **Ambilight:** start/stop daemon, KWin output auto-detection (`kscreen-doctor`), sampling region (`edges`/`full`/`center`), all tuning parameters, dry-run capture preview, preset save/load, and log viewer.
  - **Devices:** edit name/IP/protocol version, import `relsc-export.json`, ADB pull from a connected phone, and Tuya UDP LAN broadcast scan.
  - **Settings:**
    - **Autostart handler** switch (`~/.config/autostart/re-lsc.desktop` → `linux/relsc-startup.sh`) + startup preset selector, Wake, and Run Startup Now.
    - **Autostart GUI at login** switch (`~/.config/autostart/re-lsc-gui.desktop`) — **off by default**.
    - **Color mode** switch (**System** / **Light** / **Dark**) with live KDE Plasma light/dark auto-detection (plus a quick theme cycle button in the sidebar footer).
    - Optional KDE Application Launcher menu entry toggle and live memory footprint readout.

### Ambilight for KDE/KWin Wayland (optional startup preset)

`re-lsc ambilight` captures the **primary monitor** through KWin's `org.kde.KWin.ScreenShot2` DBus API (raw frames over a pipe, no portal dialog, no external screenshot tool), averages colour and brightness, and streams the result to the lightstrip over the LAN.

**Example configuration (verified on KDE Plasma 6 / KWin 6.8.4 Wayland)**

- Preset: **Ambilight** — targets a configured lightstrip (in the test setup, a Tuya 3.5 strip named `Monitor Strip`); `screen=primary` (resolved at runtime, e.g. **DP-3**, 2560×1440@144), `mode=edges`, `10 fps`, `brightness 0–85%`, `gamma=0.7`, `saturation ×1.25`, smoothing `0.35` colour / `0.25` brightness.
- Startup default: `config.startup.preset = "Ambilight"` (shown as `★ startup default` in `re-lsc profile list`).
- XDG autostart installed: `~/.config/autostart/re-lsc.desktop` → `linux/relsc-startup.sh` → waits 5 s for KWin/DBus/network, sends an explicit power-on (`re-lsc wake`) to the startup device, then runs `re-lsc startup`; retries wake+startup up to 18 times at 5 s intervals if the session/light is still coming up. A strip that was off at boot is powered on automatically. Log: `~/.local/state/re-lsc/ambilight.log`.

```bash
./re-lsc profile startup                         # show startup preset + autostart/running status
./re-lsc autostart status                        # same autostart information

./re-lsc ambilight --preset Ambilight            # run the saved preset in the foreground
./re-lsc wake                                    # send a power-on signal to the startup device (used by autostart)
./re-lsc startup                                 # what the PC runs at login (foreground; Ctrl+C stops)
./re-lsc ambilight --stop                        # stop the background/autostart instance cleanly
./re-lsc ambilight --dry-run --verbose --duration 3   # preview capture/stats without touching the light
```

**Create / change the preset**

```bash
# Save current options as "Ambilight", make it the startup default, install/update XDG autostart, exit:
./re-lsc ambilight "Monitor Strip" --save-preset Ambilight

# Example variants (options override the saved preset; saving updates it):
./re-lsc ambilight --save-preset Ambilight --mode full --fps 12 --smoothing 0.45
./re-lsc ambilight --save-preset Ambilight --mode edges --max-brightness 75 --gamma 0.65 --saturation 1.3
./re-lsc ambilight --save-preset Ambilight --screen DP-3
```

Options: `--mode edges|full|center`, `--fps`, `--smoothing`, `--brightness-smoothing`, `--gamma`, `--min-brightness`, `--max-brightness`, `--saturation`, `--edge-percent`, `--screen primary|active|<output>`, `--duration SEC`, `--dry-run`, `--verbose`, `--no-restore`, `--save-preset [NAME]`, `--preset NAME`, `--stop`.

How it works:

- **Capture:** KWin `ScreenShot2.CaptureScreen` for the primary output (lowest KScreen priority among enabled+connected outputs; currently `DP-3`). Frames arrive as raw `RGBX8888`; capture costs ≈8–10 ms, colour analysis ≈0.2 ms.
- **Colour & brightness:** the frame is downsampled to 64×36 samples. `edges` weights the outer 22 % border ×1.0 and the centre ×0.25; `full` weights everything equally; `center` weights the middle. Hue/saturation come from a brightness-weighted RGB average (bright pixels contribute more, avoiding muddy averages), with a saturation multiplier. Brightness comes from perceived luma (`0.2126R + 0.7152G + 0.0722B`) mapped through gamma to `min_brightness_pct..max_brightness_pct`. Smoothed over time in RGB + luma to avoid flicker.
- **Output:** encoded into the light's colour DP format (the tested LSC strip uses 12-hex `hhhhssssvvvv`), written to DP 24 over one persistent Tuya 3.5 connection with `nowait` sends plus non-blocking socket drain (≈10 ms per update after the first handshake), only when the payload changes. On start it ensures `work_mode=colour` and power on; on clean exit (`--stop`, Ctrl+C, `--duration`) it restores the previous colour/mode/power unless `--no-restore` is passed.
- **Boot power-on:** `relsc-startup.sh` calls `re-lsc wake` before each startup attempt. `wake` resolves the startup preset's device and writes a blocking, acknowledged `switch_led=true` to its power DP (if the device has one); the log reports whether it was previously on or off. This also retries cleanly while the strip's Wi-Fi is still booting after the PC starts.
- `profile list` marks the startup preset; `profile apply Ambilight` also runs the ambilight loop; random-preset apply/apply-random skip dynamic ambilight presets.
- **Memory footprint:** the daemon reuses one preallocated frame buffer and streams KWin's pipe directly into it with `os.readv` (no per-frame ~15 MB bytes copies), sets glibc `MALLOC_ARENA_MAX=2` / `MALLOC_TRIM_THRESHOLD_` / `MALLOC_MMAP_THRESHOLD_` in the launchers, and imports tinytuya's local-LAN half without its optional Cloud/`requests`/`colorama` stack. Measured steady RSS dropped from **≈120 MB to ≈69 MB** (PSS ≈104 MB → ≈53 MB) with zero swap; the high-water mark is stable over thousands of frames.

**Device compatibility notes (from live testing)**

Live hardware testing was done on a Tuya 3.5 LSC lightstrip (category `dd`; device ID and LAN address redacted). Its schema has power (`switch_led`), mode (`work_mode`: white/colour/scene/music), colour (`colour_data`, 12-hex format `hhhhssssvvvv`), music/paint/scene DPs and segment settings, but **no dedicated brightness or colour-temperature DP**. `bright` therefore falls back to changing the colour-mode HSV value (V) while keeping hue/saturation; `temp` is not available on this model. Live-tested over the LAN: `status`, `on`, `off`, `color ... blue`, `bright ... 40` (colour level 400/1000), `raw ... --code work_mode scene`, and restoration to the original `on / scene / 000003e803e8` state. The Android Light panel was updated the same way (hex12 colour + a Level slider for colour-only lights) and installed as `2.0.7-re5`. A lightbulb was not tested at the time of writing; pair it and re-export to add it — white/temperature/brightness DPs are handled when exposed by the device.

**Troubleshooting**

| Symptom | Fix |
|---|---|
| `Could not find ... in Tuya LAN broadcasts` | Device offline / other VLAN / UDP broadcast blocked → `re-lsc set <id> --ip <ip> --version <ver>` |
| `Could not talk ... Last error: ...` | Wrong IP or protocol version, or local key rotated → `re-lsc scan`, `re-lsc set`, or re-export from RE-LSC after re-pairing |
| No Light card in the app for a device | The device schema is not a recognized light layout; use **Data points** on the device screen to inspect/control its DPs directly |
| Linux CLI sees a device but doesn't recognize light controls | Export was made before the app discovered its schema; open the device once in the app, re-export, re-import |

---

## What was reverse-engineered (short version)

Target: **LSC Smart Connect 2.0.7** (`com.lscsmartconnection.smart`, versionCode 30, SHA-256 `7034…fdd618`), a Tuya/ThingClips OEM app (SDK 7.7.0, appId 13009) signed by Tuya.

- Extracted app identity from `com.thingclips.sample.BuildConfig` (vendor constants from the public APK, included for interoperability research and reproducibility; they are not author credentials):
  - clientId/appKey `ufhnhpkh9np8t3rs9qda`
  - appSecret `4c93vt3cm87a4wdgwas8hgvnhcdtt8xy`
  - TTID `sdk_international@ufhnhpkh9np8t3rs9qda`
- Decrypted `assets/thing_domains_v1/regions` (AES-CTR) → EU endpoint `https://a1.tuyaeu.com/api.json`, US `https://a1-us.iotbing.com/api.json`.
- Decompiled the APK (JADX), captured live requests in a rooted Android emulator with mitmproxy, and reversed `libthing_security.so` (Ghidra) + process memory to reconstruct the signing and encryption keys:
  - signing key `K = packageName_certSHA1_colon_embeddedKey_appSecret` (190 chars)
  - request signature = `HMAC-SHA256(K, canonical_sorted_params)`
  - per-request AES-128-GCM key = first 16 chars of `hex(HMAC-SHA256(key=requestId, msg=K[+"_"+ecode]))`
  - `postData` and response `result` are base64(12-byte nonce + AES-GCM ciphertext/tag); responses carry `sign = md5hex("result=…||t=…||"+key)` and may be gzip-compressed inside the encryption.
- Reimplemented the mobile API end-to-end in `tools/lsc_cloud_reference.py`; verified live: password login (dummy credentials rejected as expected), **account-free guest registration** (`smartlife.m.user.guest.register`), home creation, device listing, and DP publish endpoint validity.
- Account-free control path:
  - The Android app creates a **guest Tuya session** automatically (no email), pairs devices through the Tuya SDK (BLE / Wi-Fi hotspot onboarding), and exposes a Light control panel.
  - The Linux CLI bypasses the cloud entirely after pairing and talks to each device using Tuya's local AES protocol via `tinytuya`, using the exported `localKey` + DP schema.

Detailed protocol, keys, test vectors and limitations: **[REPORT.md](REPORT.md)**.

---

## Layout

```
.
├── re-lsc                      # Linux CLI wrapper (uses ./.venv)
├── re-lsc-gui                  # KDE Plasma GUI wrapper (uses ./.venv or system python3)
├── linux/re_lsc.py             # CLI source (tinytuya local control, profiles, ambilight runtime, startup)
├── linux/re_lsc_gui.py         # KDE Plasma GUI entry point
├── linux/gui/                  # Native Qt6/Breeze GUI modules (theme, backend, widgets, pages)
├── linux/assets/re-lsc.svg     # Application icon
├── linux/ambilight.py          # KWin ScreenShot2 capture + frame analysis
├── linux/relsc-startup.sh      # XDG autostart wrapper (wake power-on + startup, waits/retries, logs)
├── linux/requirements.txt
├── dist/RE-LSC-Local-2.0.7-re5.apk
├── dist/SHA256SUMS
├── android/                    # RE-LSC Local app source (fork of Tuyeasie, MIT; see android/LICENSE)
│   ├── app/src/main/java/com/emi/tuyeasie/ui/LightControl.kt   # added light panel + preset UI
│   ├── app/src/main/java/com/emi/tuyeasie/ui/LightPresets.kt   # preset store, snapshot/apply planning, random generator
│   ├── app/src/main/java/com/emi/tuyeasie/ui/MyDevicesViewModel.kt  # Linux export
│   ├── local.properties.example
│   └── keystore.properties.example
├── tools/lsc_cloud_reference.py  # proof-of-concept cloud protocol client
├── LICENSES/                   # third-party license texts
├── LICENSE                     # MIT license for this project's additions
├── NOTICE.md                   # credits, third-party notices, AI disclosure
├── REPORT.md
└── README.md
```

Local-only files such as `.venv/`, `android/local.properties`, `android/keystore.properties`, keystores, build outputs, and exported device bundles are git-ignored and must not be committed.

## Rebuild the Android app

Prerequisites: JDK 17+ (JDK 21 was used during development), Android SDK with platform 35, and a valid Tuya SDK app identity for guest onboarding.

```bash
cd android
cp local.properties.example local.properties   # set sdk.dir, appKey, appSecret
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk
export ANDROID_HOME="$HOME/Android/Sdk" ANDROID_SDK_ROOT="$HOME/Android/Sdk"
./gradlew assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

- **Tuya app identity:** `appKey`/`appSecret` are required and are not committed. Put them in `android/local.properties` or export `TUYA_APP_KEY` and `TUYA_APP_SECRET`; the build stops with a clear error if they are missing. Use a Tuya SDK identity you are authorized to use.
- **Signing:** Release signing is optional and configured with your own key. Copy `android/keystore.properties.example` to `android/keystore.properties` (git-ignored), or point `RE_LSC_KEYSTORE_PROPERTIES` at a properties file outside the repository. Never commit keystores or passwords. Without a signing config Gradle produces an unsigned release APK (`app-release-unsigned.apk`) that must be signed before installation; signed builds produce `app-release.apk`.
- The prebuilt `dist/RE-LSC-Local-2.0.7-re5.apk` was signed with the maintainer's private release key (not in the repository) and embeds the Tuya guest app identity it was built with. Rebuild with your own key and identity for your own releases.

## Credits, licenses, and AI disclosure

**AI-generated code notice:** substantial portions of this repository — including the Linux CLI, ambilight implementation, preset/randomizer features, Android modifications, tests, and documentation — were generated or modified with an AI coding agent (**OpenCode**, using **DeepSeek V4.1 Flash**) under human direction, and verified on real hardware where described in `REPORT.md`. Review the code and security implications before use; the software is provided "as is", without warranty. This notice is repeated in [NOTICE.md](NOTICE.md).

- **Project license:** original code and documentation in this repository are released under the MIT License (see `LICENSE`). The `android/` directory is a modified fork of **Tuyeasie** and retains the upstream MIT notice in `android/LICENSE` (`LICENSES/Tuyeasie-MIT.txt`).
- **Tuyeasie** — [esauvisky/Tuyeasie](https://github.com/esauvisky/Tuyeasie) v4.1.0, MIT, Copyright © 2026 emi. Modifications in this fork: rebrand to **RE-LSC Local**, package `com.relsc.light`, onboarding skips email/Tuya-account/Home Assistant and goes straight to the guest session, upstream self-update checks disabled, added `LightControl.kt` (power/brightness/temperature/colour, hex12/JSON colour formats), added `LightPresets.kt` + UI (presets and randomizers), added the **Export for Linux** JSON bundle, new icon, and external release signing configuration.
- **tinytuya** — [jasonacox/tinytuya](https://github.com/jasonacox/tinytuya) (MIT, Copyright © 2024 Jason Cox), used by `linux/re_lsc.py` for the Tuya LAN protocol. License text: `LICENSES/tinytuya-MIT.txt`.
- **NumPy** — BSD-3-Clause, Copyright © 2005–2025 NumPy Developers, used by the ambilight analyzer. License text: `LICENSES/numpy-BSD-3-Clause.txt`.
- **dbus-python** and **KDE KWin ScreenShot2** — Wayland capture uses the system `python-dbus` bindings and KWin's DBus `org.kde.KWin.ScreenShot2` API; no KDE code is vendored. KDE and KWin are works/trademarks of the KDE community.
- **Android libraries and Tuya SDK** — AndroidX/Compose/Material, Kotlin, OkHttp, Coil, fastjson, libphonenumber and other Gradle dependencies are distributed under their respective licenses (predominantly Apache-2.0; see `LICENSES/Apache-2.0.txt`). The Tuya/ThingClips SDK (`com.thingclips.smart:thingsmart`) and bundled Tuya security libraries/binaries remain subject to Tuya's terms and are not relicensed by this project's MIT license; the prebuilt APK includes them.
- **LSC Smart Connect** — this is an independent interoperability project, not affiliated with or endorsed by LSC/Lidl or Tuya. Reverse-engineering notes and vendor protocol constants in `REPORT.md` / `tools/lsc_cloud_reference.py` are included for research and reproducibility; no official LSC app code or assets are redistributed. All trademarks belong to their respective owners.
- Full third-party notices and license texts: `NOTICE.md` and `LICENSES/`.

## Known limits

- **Verified live on a Tuya 3.5 LSC lightstrip over the LAN:** state read, power on/off, colour change, mode change, presets/randomizers, ambilight, and state restore. The app's Wi-Fi guest onboarding and export worked on the test Android phone.
- A **lightbulb** was not tested at the time of writing; pair it in the app and export again. If its schema exposes brightness/colour temperature, the same Light panel and `./re-lsc bright` / `temp` commands apply.
- The Linux CLI controls **LAN/Wi-Fi Tuya devices** (IPv4, TCP 6668). Bluetooth-only lights are not controlled by `re-lsc`; pair/control them in the Android app (Linux BLE control would need a separate BLE client).
- Ambilight capture currently uses **KWin ScreenShot2** (KDE Plasma 6 Wayland, verified on KWin 6.8.4). GNOME/Sway/Hyprland would need a different capture backend. The project `.venv` uses `--system-site-packages` so it can import the distro's `dbus` and `numpy` packages alongside `tinytuya`.
- To enable ambilight at login, run `./re-lsc ambilight "<device>" --save-preset Ambilight` (saves the preset, sets it as startup default, installs XDG autostart, and exits). Autostart sends an explicit power-on (`re-lsc wake`) before starting the loop, so a lightstrip that was off at PC boot turns on automatically. Use `./re-lsc startup` in the foreground, `./re-lsc ambilight --stop` to stop a running instance cleanly, or `./re-lsc autostart remove` to disable automatic startup. Stop ambilight before manually applying static presets if you want the colour to stay fixed.
- **Privacy and secrets:** `~/.config/re-lsc/config.json`, exported `relsc-export.json` bundles, and the phone's app data contain device IDs and local keys — treat them as credentials and never commit them. Re-pairing a device rotates its local key. Build credentials (`appKey`/`appSecret`) and signing keystores are intentionally not included in this repository.
- The prebuilt APK is signed with the maintainer's private key and is not reproducible without it; for your own releases, build and sign with your own key. No warranty — use at your own risk.
