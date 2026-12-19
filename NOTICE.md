# Notices, credits, and AI disclosure

## AI-generated code notice

Substantial portions of this repository were generated or modified with an AI coding agent: **OpenCode**, using **DeepSeek V4.1 Flash**, under human direction. This includes the Linux CLI (`linux/re_lsc.py`, `linux/ambilight.py`, `linux/relsc-startup.sh`, `re-lsc`), the preset/randomizer and light-panel modifications in `android/`, the reverse-engineering report and README, and helper scripts. Features described as verified were exercised on real hardware as recorded in `REPORT.md`.

AI-generated code can contain errors, omissions, or insecure patterns. Review the code and its security implications before relying on it. The software and documentation are provided **"as is", without warranty of any kind**.

## Project license

Except where third-party terms apply, original code and documentation in this repository are released under the MIT License:

- `LICENSE` — MIT License, Copyright (c) 2026 RE-LSC contributors.
- `android/` is a modified fork of Tuyeasie and retains the upstream MIT notice in `android/LICENSE` (Copyright (c) 2026 emi; copy in `LICENSES/Tuyeasie-MIT.txt`).
- Third-party dependencies remain under their own licenses; full license texts are in `LICENSES/`.

## Upstream source and attribution

### Tuyeasie (Android fork base)

- **Project:** Tuyeasie v4.1.0 — local-first Tuya onboarding for Home Assistant.
- **Source:** <https://github.com/esauvisky/Tuyeasie>
- **License:** MIT License — Copyright (c) 2026 emi.
- **License files:** `android/LICENSE`, `LICENSES/Tuyeasie-MIT.txt` (unchanged upstream notice).
- **Relation:** `android/` is a modified fork of Tuyeasie, rebranded as **RE-LSC Local** (`com.relsc.light`), originally created to pair LSC Smart Connect devices without an app account and add Linux/ambilight control.
- **Modifications in this fork:**
  - Rebrand to **RE-LSC Local** with package ID `com.relsc.light`, launcher icon, and app label.
  - Onboarding skips email/Tuya-account/Home Assistant prompts and proceeds directly with automatic Tuya guest registration and BLE/Wi-Fi hotspot pairing.
  - Added the Light card controls (`LightControl.kt`) including Tuya hex12/JSON v2/JSON v1 colour handling and colour-only brightness fallback.
  - Added shared, device-aware presets and random preset creation/apply (`LightPresets.kt` and UI on the Light card).
  - Added **Export for Linux** (`relsc-export.json`) to the Devices screen.
  - Disabled upstream self-update checks and pointed the dormant updater endpoint back at upstream Tuyeasie.
  - Removed hard-coded Tuya app credentials from the source tree; build-time credentials and release signing are supplied locally via `android/local.properties` / `android/keystore.properties` (examples provided) or environment variables.
- **Note on Tuya components:** Tuyeasie and this fork integrate the proprietary Tuya/ThingClips Smart SDK and include Tuya security wrapper/algorithm files. Those components are governed by Tuya's terms, not the MIT license of this project. The bundled `dist/` APK contains them; review Tuya's terms before redistributing the APK.

## Runtime and build dependencies

| Component | Use | License / attribution | License text |
|---|---|---|---|
| [tinytuya](https://github.com/jasonacox/tinytuya) 1.22.0 | Tuya local LAN protocol in `linux/re_lsc.py` | MIT, Copyright (c) 2024 Jason Cox | `LICENSES/tinytuya-MIT.txt` |
| [NumPy](https://numpy.org/) 2.5.5 | Ambilight frame analysis | BSD-3-Clause, Copyright (c) 2005-2025 NumPy Developers (bundled components carry additional permissive licenses: 0BSD, MIT, Zlib, CC0-1.0) | `LICENSES/numpy-BSD-3-Clause.txt` |
| [dbus-python](https://gitlab.freedesktop.org/dbus/dbus-python) 1.5.1 (system) | KWin ScreenShot2 DBus calls | Package metadata: MIT AND (GPL-2.0-or-later OR AFL-2.1) | system package |
| [cryptography](https://github.com/pyca/cryptography) (system / tinytuya dependency) | AES-GCM in the reference client and Tuya transport dependencies | Apache-2.0 OR BSD-3-Clause | system package |
| [requests](https://requests.readthedocs.io/) (system) | HTTP in `tools/lsc_cloud_reference.py` (the Linux daemon intentionally skips it) | Apache-2.0 | system package |
| KDE KWin `org.kde.KWin.ScreenShot2` | Wayland screen capture API | No KDE code is vendored; KDE/KWin are works of the KDE community | API documentation only |
| AndroidX / Jetpack Compose / Material, Kotlin, OkHttp, Coil, fastjson, libphonenumber | Android app dependencies | Apache-2.0 or their respective licenses | `LICENSES/Apache-2.0.txt` (Apache-2.0); see Gradle coordinates for others |
| Tuya / ThingClips Smart SDK (`com.thingclips.smart:thingsmart:7.11.0`) and bundled Tuya security libraries | Device pairing/cloud handshake in the Android app | Proprietary Tuya terms (not MIT) | see Tuya SDK terms |

## Reverse-engineering and trademark notice

This is an independent interoperability project and is not affiliated with, sponsored by, or endorsed by LSC/Lidl, Tuya, or the Tuyeasie author.

- **LSC Smart Connect** (`com.lscsmartconnection.smart`) is a third-party app; its names, trademarks, and code belong to their respective owners. No official LSC app code or assets are redistributed here.
- `REPORT.md` and `tools/lsc_cloud_reference.py` document the wire protocol and include vendor constants extracted from the public LSC APK for research, interoperability, and reproducibility. They are not credentials of this project's author. Use them only in compliance with applicable law and the terms that apply to you.
- Device IDs, local keys, LAN addresses, phone serials, and other personal data from the author's devices are redacted from this repository. Exported device bundles (`relsc-export.json`, `~/.config/re-lsc/config.json`) contain live device credentials — keep them private.

## AI disclosure summary

| Area | AI involvement |
|---|---|
| `linux/re_lsc.py`, `linux/ambilight.py`, `linux/relsc-startup.sh`, `re-lsc` | Generated/modified with AI assistance under human direction; live-tested |
| Android fork changes (`LightControl.kt`, `LightPresets.kt`, onboarding/export changes, UI, build config) | Generated/modified with AI assistance under human direction; compiled and installed during development |
| `tools/lsc_cloud_reference.py`, `REPORT.md`, `README.md`, `NOTICE.md` | Written/edited with AI assistance under human direction |
| Upstream Tuyeasie code in `android/` | Human-authored upstream work, MIT licensed; see above |
