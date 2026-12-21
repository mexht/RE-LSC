# Reverse-engineering report — LSC Smart Connect 2.0.7

Date: 2026-12-19  
Target: **LSC Smart Connect** `com.lscsmartconnection.smart`, versionName `2.0.7`, versionCode `30`  
Goal: control LSC lightbar and lightbulb from Linux and Android **without an email account**.

> **AI-generated content notice:** substantial portions of the code, tests, and documentation in this project were generated or modified with an AI coding agent (**OpenCode**, using **DeepSeek V4.1 Flash**) under human direction, then tested on real hardware where described below. See `NOTICE.md` and the README for credits, licenses, and caveats.
>
> **Publication note:** personal identifiers (device IDs, LAN addresses, phone serial, local paths, and location details) have been redacted from this report. Extracted vendor constants (LSC APK app identity/signing material) are included for interoperability research and reproducibility; they are not author credentials.

---

## 1. Artifact and tooling

| Item | Value |
|---|---|
| APK source | APKPure XAPK `LSC Smart Connect 2.0.7` (base APK + `config.arm64_v8a.apk` split containing native libraries) |
| Base APK SHA-256 | `7034c232c69695c6817113164c0ebf381a7d682dda0ba95ec9f9763434fdd618` |
| Package / version | `com.lscsmartconnection.smart`, `2.0.7` (30), minSdk 24, targetSdk 36 |
| Signer | `CN=www.tuya.com, OU=www.tuya.com, O=tuya, L=Hangzhou, ST=ZheJiang, C=CN` |
| Signer cert SHA-256 | `282366b3fdb7558163b8fd7102da3f3ef48de9bc660693fb19c78bcf5d1a3b26` |
| Signer cert SHA-1 | `4b1d975daf0228dc7dbf56e71d56706c6e5de231` |
| Architecture | arm64-v8a (native libraries live in the split APK, not the base) |
| Framework | Tuya / ThingClips OEM app, SDK `7.7.0` (`Thing-UA=APP/Android/2.0.7/SDK/7.7.0`), appId `13009`, base `odm/v7.7.0` |

Tools used:

- `aapt2`, `apksigner`, `jadx 1.5.6` (full decompile: 52,693 classes, 12 DEX files, 888 MB source).
- Android 16 (API 36) `google_apis` x86_64 AVD with `adb root`, system CA injection, ARM native translation; mitmproxy 12.3.2 for live TLS capture.
- Ghidra headless (decompilation of `libthing_security.so`), plus direct `/proc/<pid>/mem` reads from the rooted emulator.
- Python 3.14, `cryptography` (AES-GCM), `tinytuya 1.22.0` for the local Tuya LAN protocol.

Runtime setup notes:

- Emulator ran base + `config.arm64_v8a` split (`adb install-multiple`).
- The app trusts the system CA store only (`network-security-config` has `<certificates src="system">`). Adding the mitmproxy CA to the Conscrypt APEX/system store and bind-mounting it into the zygote mount namespace allowed decrypted HTTP/2 capture.
- The app's local certificate pins in `assets/thing_domains_v1/pins` include expired entries (e.g. `eTime=1789011844` for `a1.tuyaeu.com`, already past on 2026-12-19). `ThingCertificatePinner.putCersListToCertificatePinner` drops a domain when any pin is expired, so no `CertificatePinner` was installed for the API host. No pinning bypass was needed.

---

## 2. App configuration extracted statically

`com.thingclips.sample.BuildConfig` (decompiled from `classes8.dex`):

```java
APPLICATION_ID       = "com.lscsmartconnection.smart"
VERSION_NAME         = "2.0.7"
VERSION_CODE         = 30
THING_SMART_APPKEY   = "ufhnhpkh9np8t3rs9qda"
THING_SMART_SECRET   = "4c93vt3cm87a4wdgwas8hgvnhcdtt8xy"
THING_SMART_TTID     = "lscsmartconnectionsmart"
```

`com.smart.app.ThingNGConfig` highlights: `appId = 13009`, `base_version = "odm/v7.7.0"`, `region = "International"`, `android_package_signs = "28:23:66:B3:FD:B7:55:81:63:B8:FD:71:02:DA:3F:3E:F4:8D:E9:BC:66:06:93:FB:19:C7:8B:CF:5D:1A:3B:26,…"`, `appEncryptKeyCvProdV2 = "dyxemkghc8tf87e734k5"` (image-encryption config; not the API signing key).

`SmartApplication.e()` initialises the network layer with the BuildConfig appKey/secret and TTID:

```java
ThingSmartNetWork.setNeutralDomainSwitch(true);
ThingSmartSdk.init(this);
...
str  = BuildConfig.THING_SMART_APPKEY;
str2 = BuildConfig.THING_SMART_SECRET;
AppInitializer.g(this, str, str2, apiConfigF, getString(R.string.f35326b), c(this), false);
```

### 2.1 Domain configuration (decrypted)

`assets/thing_domains_v1/regions` is Base64 text. Decoding it yields 32-byte AES key + Base64 ciphertext; `DomainHelper.parseDomainsConfig()` decrypts it with `AES/CTR/NoPadding` (IV = first 16 bytes). Decrypted regions:

| Region | Default | mobileApiUrl | Fusion | MQTT |
|---|---|---|---|---|
| **EU** | yes | `https://a1.tuyaeu.com` | `https://apigw-eu.iotbing.com` | `m1.tuyaeu.com` |
| AZ (US) | no | `https://a1-us.iotbing.com` | `https://apigw-us.iotbing.com` | `m1-us.iotbing.com` |
| IN | no | `https://a1-in.iotbing.com` | `apigw-in.iotbing.com` | `m1-in.iotbing.com` |
| RU | no | `https://a1.iot334.com` | — | — |

Live captures confirmed `a1-us.iotbing.com` (US login screen) and `a1.tuyaeu.com` (EU login screen).

---

## 3. Wire protocol

### 3.1 Request shape

Captured request (EU):

```http
POST https://a1.tuyaeu.com/api.json HTTP/1.1
User-Agent: Thing-UA=APP/Android/2.0.7/SDK/7.7.0
x-client-trace-id: <requestId>
Content-Type: application/x-www-form-urlencoded
Accept-Encoding: gzip
```

Form parameters (all strings):

```
a=<api>, v=<api version>, clientId=ufhnhpkh9np8t3rs9qda, os=Android, appVersion=2.0.7,
sdkVersion=7.7.0, deviceCoreVersion=7.7.0, ttid=sdk_international@ufhnhpkh9np8t3rs9qda,
et=3, cp=gzip, channel=oem, appRnVersion=6.11, nd=1, lang=en_US, timeZoneId=<timezone>,
deviceId=<42 hex>, chKey=8ab6879a, osSystem=16, platform=<Build.MODEL>, requestId=<uuid>,
time=<unix seconds>, bizData=<json string>, sign=<64 hex>, [sid=<session>], [postData=<base64>]
```

`bizData` from the capture: `{"brand":"google","customDomainSupport":"1","nd":"1","sdkInt":"36"}` (later requests also carry a `miniappVersion` map).

### 3.2 Signing

`ThingApiParams.getRequestBody()` builds the sorted map, calls `ThingApiSignManager.generateSignature()` and ultimately `com.thingclips.sdk.network.pqdbppq.bdpdqbp()` → native `ThingNetworkSecurity.doCommandNative(ctx, 1, str.getBytes(), null, mD)`.

Decompiled `ThingApiSignManager`:

- Sign only these allowlisted keys (sorted, non-empty):
  `a, v, lat, lon, lang, deviceId, appVersion, ttid, isH5, h5Token, os, clientId, postData, time, requestId, et, n4h5, sid, chKey, sp`
- Join as `key=value` with `||`.
- For `postData`, replace the value with the “diced MD5” of the **encrypted** base64 string:
  `m = md5hex(s)` → `m[8:16] + m[0:8] + m[24:32] + m[16:24]`.
- Signature = `hex(HMAC-SHA256(K, strToSign))`.

`K` was recovered by reversing `libthing_security.so` and reading process memory.

#### Native library findings (`libthing_security.so`, arm64, 209,848 bytes)

`JNI_OnLoad` registers 9 methods on `com.thingclips.smart.security.jni.SecureNativeApi`:

| Native VA | Java method |
|---|---|
| `0x14938` | `doCommandNative(Context, int, byte[], byte[], boolean)` |
| `0x15c58` | `encryptPostData` |
| `0x15dc8` | `getEncryptoKey(String, String)` |
| `0x16180` | `genKey` |
| `0x16530` | `computeDigest` |
| `0x16888` | `decryptResponseData` |
| `0x16a60` | `getChKey(Context, byte[])` |
| `0x14140` | `getConfig` |
| `0x16e68` | `testSign` |

`doCommandNative(command=0)` initialises global state from appSecret/appId. Reverse engineering and live memory reads showed:

- `DAT_13ab90` = package name `com.lscsmartconnection.smart` (from `PackageManager.getPackageName()` via `FUN_116f88`).
- `DAT_13ab48` = `SHA256(signing certificate DER)` hex, colon-separated:  
  `28:23:66:B3:FD:B7:55:81:63:B8:FD:71:02:DA:3F:3E:F4:8D:E9:BC:66:06:93:FB:19:C7:8B:CF:5D:1A:3B:26` (95 chars).
- `keys[0]` (embedded key recovered from the vector at `0x3ab30`):  
  `qmcy7pp5kafkdgq8cp3n45eqcrpwu5ng`
- Global signing key (std::string at `0x3ab60`, length 190, dump at `0x78d45aea3950`):

```
com.lscsmartconnection.smart_28:23:66:B3:FD:B7:55:81:63:B8:FD:71:02:DA:3F:3E:F4:8D:E9:BC:66:06:93:FB:19:C7:8B:CF:5D:1A:3B:26_qmcy7pp5kafkdgq8cp3n45eqcrpwu5ng_4c93vt3cm87a4wdgwas8hgvnhcdtt8xy
```

`chKey` = `8ab6879a` (returned by native `getChKey(context, appId)`; deterministic per app identity, verified constant across requests).

**Verified test vector** (request `smartlife.p.time.get`):

```
strToSign =
a=smartlife.p.time.get||appVersion=2.0.7||chKey=8ab6879a||clientId=ufhnhpkh9np8t3rs9qda||
deviceId=e5a1220d600330e3c923ab006a012fff03eae2b43ed8||et=3||lang=en_US||os=Android||
requestId=c856f029-3fae-478b-b287-aad69998a598||time=1797687306||
ttid=sdk_international@ufhnhpkh9np8t3rs9qda||v=1.0

HMAC-SHA256(K, strToSign) =
ff7364f18b176130f5e9a08949cc9d440b3746d2385ccce765164d4c5b15b14e   (matches capture exactly)
```

### 3.3 Per-request key and AES-GCM encryption

`ThingApiParams.getEncryptPostDataString()` calls `ThingNetworkSecurity.getEncryptoKey(requestId, ecode)` (native `getEncryptoKey`), then encrypts with `AesGcmUtil.encryptBytes2BytesAppendNonce()`.

Reverse of `getEncryptoKey` (native + verified by decrypting live traffic):

```text
msg      = K + ("_" + ecode if ecode else "")
digest   = HMAC-SHA256(key = requestId_utf8, msg = msg_utf8)
encKey   = digest.hex()[:16]            # 16 ASCII bytes, e.g. b"3cc1e81fead0251e"
```

Note the key/message order: the **requestId is the HMAC key**, and `K[+"_"+ecode]` is the HMAC message.

- `postData` = Base64( `nonce(12 bytes)` || `AES-128-GCM(key=encKey, nonce, plaintext=json.dumps(payload, compact), AAD=none)` ).
- Server response envelope: `{"t": <unix seconds>, "sign": "<md5 hex>", "result": "<base64>"}`.
- `result` = Base64( `nonce(12)` || `AES-GCM ciphertext+tag` ). Decrypt with `encKey`; if plaintext starts with gzip magic `1f 8b`, gunzip it.
- Response integrity: `sign == md5hex("result=" + result + "||t=" + t + "||" + encKey.decode("ascii"))` (verified on every decrypted response).
- `ecode`: user `ecode` from login/guest registration for session-required APIs; `None` for session-less APIs (token.get, guest.register, etc.).

Example (flow 6, `smartlife.p.time.get`):

```
requestId   c856f029-3fae-478b-b287-aad69998a598
encKey      b"3cc1e81fead0251e"
decrypted   {"result":{"time":1797687308,"validTime":1800},"t":1797687308,"success":true,"status":"ok"}
response sign verified with MD5(result=…||t=…||3cc1e81fead0251e)
```

### 3.4 API endpoints and payloads observed/verified

All API names below were exercised live against `https://a1.tuyaeu.com/api.json` using the reconstructed client (`tools/lsc_cloud_reference.py`).

| API (`a`) | Version | Payload | Result |
|---|---|---|---|
| `smartlife.m.user.username.token.get` | 2.0 | `{"countryCode":"<cc>","isUid":false,"username":"test@example.com"}` | success → `token`, RSA `publicKey` (decimal), `exponent: "65537"`, `pbKey` (base64 DER) |
| `smartlife.m.user.email.password.login` | 3.0 | `{"countryCode":"43","email":…,"ifencrypt":1,"options":"{\"group\": 1,\"mfaCode\": \"\"}","passwd":RSA_RAW(md5hex(pw)||int, 65537, modulus),"token":…}` | dummy password → `USER_PASSWD_WRONG` (validates request format) |
| **`smartlife.m.user.guest.register`** | **1.0** | **`{"countryCode":"<cc>","options":"{\"group\": 1}"}`** | **success; returns full user: `sid`, `ecode`, `uid`, `domain`, `nickname`, `userType: 8`, …** |
| `smartlife.m.location.list` (or `tuya.m.location.list`) | 1.0 | none | returns homes array (`[]` for fresh guest) |
| `m.life.home.space.add` | 1.0 | `{"name":"LSC Home","type":0,"rooms":["Default"],"geoName":"Home"}` | success → group/home IDs returned |
| `m.life.my.group.device.list` | 2.2 | `{"gid": <group id>}` | guest → `[]`; wrong gid → `PERMISSION_DENIED`; valid device list endpoint |
| `smartlife.m.device.dp.publish` | 1.0 | `{"devId": "<id>", "dps": "<dps JSON/string>"}` | valid endpoint (fake devId → `PERMISSION_DENIED`) |
| `smartlife.m.device.dp.get` / `thing.m.device.dp.get` | 1.0 | `{"devId": …}` | valid endpoint |
| `smartlife.m.language.update` | 2.0 | `{"codeAnonymization":true,"languageBucket":"…","ruleVer":1}` | success |
| `smartlife.m.pull.config.data.for.app` | 1.0 | app config query | success |
| `smartlife.m.miniprogram.kit.whitelist.query` | 1.0 | `{}` | success |

`thing.*` API names are rewritten in `ThingApiParams.checkAPIName()` to `smartlife.*`; `m.life.*` names are sent unchanged. Older `tuya.m.*` names (e.g. `tuya.m.location.list`) are still accepted by the server.

`ThingApiParams` signing/session rules: `sid` is placed in the request body for session-required APIs; sign allowlist includes `sid`. Encryption/decryption uses `ecode` only when session-required.

### 3.5 Password login (for completeness, not used by the final app)

`passwd` = hex of 256-byte RSA result of `md5(password).hexdigest()` with the token's modulus and exponent 65537 (textbook RSA, no padding). The helper in `tools/lsc_cloud_reference.py` implements this. The final RE-LSC workflow uses `guest.register` instead, so no user email/password exists anywhere in the app.

---

## 4. Account-free design

### 4.1 Android — RE-LSC Local (`com.relsc.light`)

Constraints from the user: no e-mail/account login in the RE-LSC app; must control LSC lightbar and lightbulb; install on a physical Android phone via adb.

Tuya firmware requires a one-time cloud handshake during pairing to assign each device's `localKey`; stock Wi-Fi devices do not hand out or derive it locally. Tuya's own apps use a guest/"Try Now" registration for account-free pairing. The final app uses this path through the Tuya consumer SDK:

- Forked from the open-source **[Tuyeasie](https://github.com/esauvisky/Tuyeasie)** Android app (MIT, v4.1.0, Copyright © 2026 emi), which already solved no-signup Tuya onboarding (guest registration, BLE and Wi-Fi hotspot activation, local key + DP schema extraction) by embedding the Tuya SDK (`com.thingclips.smart:thingsmart:7.11.0`) behind a package/signature-identity wrapper (`TuyaIdentityApplication` / `TuyaPackageManager`).
- Rebranded to **RE-LSC Local**, `applicationId com.relsc.light`, custom launcher icon, update checker disabled, upstream release checks removed.
- **Onboarding changed**: Wi-Fi step → Continue now saves the 2.4 GHz Wi-Fi, marks setup complete, and enters pairing directly. The “Do you already have a Tuya account?”, email/password, and Home Assistant onboarding prompts are skipped (unreachable). `TuyaActivationRepository.prepare()` creates a temporary guest account via the SDK (`touristRegisterAndLogin(countryCode)` → `smartlife.m.user.guest.register` semantics) when no account exists; no user identifier is requested or shown.
- **Light panel added** (`LightControl.kt`, shown on the device screen when the DP schema matches a light): power switch, mode chips, brightness slider, colour-temperature slider, colour presets, hue/saturation sliders and colour apply. Supports both current Tuya light DPs (20 `switch_led`, 21 `work_mode`, 22 `bright_value(_v2)`, 23 `temp_value(_v2)`, 24 `colour_data(_v2)`) and older lights (1/2/3/4/5). Reads/writes DPs via the SDK (`getDpList`, `publishDps`). Colour encoding is chosen from the live DP value/schema: 12-hex `hhhhssssvvvv` (confirmed on Monitor Strip), JSON v2 (0–1000) or JSON v1 (0–255).
- **Linux export added** (Devices tab → *Linux control (no account)* → *Export for Linux*): writes `relsc-export.json` to the app's external files directory (`/sdcard/Android/data/com.relsc.light/files/relsc-export.json`) containing `id, name, productId, category, localKey, mac, ip, version, productKey, uuid, dataPoints[]`.
- Existing Tuyeasie features (Home Assistant integration, cameras, backups, optional Tuya account upgrade) remain in the codebase but are not part of the no-account onboarding path.

Built release APK: `dist/RE-LSC-Local-2.0.7-re5.apk`, signed with a private release key (`CN=RE-LSC Local`; keystore and passwords are not included in the repository), installed on the test Android phone (package `com.relsc.light`, versionName `2.0.7-re5`). Building from source requires a Tuya SDK app identity supplied separately through `android/local.properties` or `TUYA_APP_KEY`/`TUYA_APP_SECRET` (see `android/local.properties.example`).

### 4.1.1 Presets (profiles) and randomizers

Added after live hardware verification, for both Linux CLI and Android app:

- **Preset model (shared, device-aware):** a named snapshot storing `power`, `mode`, normalised `colour {h 0–360, s 0–1000, v 0–1000}`, `brightness_pct`, `temperature_pct`, plus extra writable light DPs captured with `{id, code, value, productId}`. Volatile/stream DPs are excluded from snapshots (`countdown`, `music_data`, `dreamlightmic_music_data`). Semantic fields apply to any compatible light; raw DPs are matched by schema code (writable on target) or by DP ID only when the saved `productId` matches.
- **Snapshot / apply ordering:** `profile save` reads live status (CLI) or displayed DP values (app). Applying writes power → brightness → temperature → colour (or colour-value brightness fallback) → extra raw DPs → `work_mode` **last**. Live testing exposed why mode must be last: writing `colour_data` on Monitor Strip forcibly switches it to `mode=colour`, wiping a restored `scene` mode; reordering fixed it (`Scene Red` apply now stays `scene`). Older lights without a dedicated brightness DP dim via the colour HSV value component; presets with an explicit `brightness_pct` on a colour-only device use `v = pct×10` (hex12) / v2-format equivalent.
- **CLI commands:** `re-lsc profile save|define|apply|list|show|delete|export|import` plus `profile random [DEVICE] [-n NAME] [--preview]` and `profile apply-random [DEVICE]`; interactive shell commands `pl`, `ps`, `p`, `pr`, `pn`.
- **Random viable preset generator:** selects only controllable modes exposed by the device (colour if a colour DP exists; white if temperature/brightness DPs exist), otherwise random supported mode; stays on (`power=true` if switch DP exists); picks hue from a curated palette ±15° jitter, saturation 65–100 %, HSV value 30–95 %, brightness 20–100 %, temperature 10–100 % cool, and encodes via the target colour format on apply. It emits semantic fields only, so presets are portable.
- **Random apply:** filters saved presets to those with ≥1 compatible write for the target device, chooses uniformly at random, and avoids the immediate previous choice when another candidate exists (`config.meta.last_random_profile` in CLI).
- **Android implementation:** `LightPresets.kt` (SharedPreferences store, snapshot builder, write planner, random generator), `OnboardingViewModel.applyLightPreset()` (ordered `publishDps` sequence, then `refreshDataPoints`), Light card UI with preset chips, delete ×, save dialog, *Apply random saved preset*, and *Create & save random preset*. App version `2.0.7-re5` (versionCode 5). Preset storage on the phone is independent of the Linux CLI profile store.

Live CLI verification of the profile feature on Monitor Strip: saved `Scene Red` (raw=1: `lightpixel_number_set=88`), set blue + level 40 % and saved `Blue 40`, applied both back and forth, defined `Green 50` via options (`--bright 50` → v=500), created random presets with UI-visible values (`Random 1`: h=10 s=860 v=630; another preview h=223 s=710 v=430), applied random presets three times in a row (Blue 40 → Scene Red → Green 50, no repeats), verified export/import round-trip, define rejected `--temp` on Monitor Strip, and restored `Scene Red` (`on / scene / 000003e803e8`). Remaining test presets: `Scene Red`, `Blue 40`, `Green 50`.

### 4.2 Linux — `re-lsc` (local LAN control)

- `linux/re_lsc.py` imports the export bundle into `~/.config/re-lsc/config.json` (or via `re-lsc pull -s <serial>` which calls `adb pull`).
- Control uses Tuya's local protocol on TCP 6668 via `tinytuya.Device` with the device's `id`, `localKey`, LAN IP, and protocol version (`3.1/3.3/3.4/3.5`). If IP/version are missing from the export, the CLI listens for Tuya UDP broadcasts (ports 6666/6667/7000) and auto-tries protocol versions; manual override via `re-lsc set`.
- DP IDs/ranges are derived from the exported schema by code: switch (`switch_led`, `switch`, …), mode (`work_mode`/`mode`), brightness (`bright_value_v2`/`bright_value`/`bright`), temperature (`temp_value_v2`/`temp_value`/`temp`), colour (`colour_data_v2`/`colour_data`/`colour`). Brightness/temperature percentages map linearly onto the schema `min..max`; colour accepts `#RRGGBB`, `rgb:R,G,B`, `hue,sat[,val]`, or colour names and emits Tuya HSV JSON (`s,v` scaled to 1000 for `_v2`, 255 otherwise).
- No cloud call and no account are involved at runtime.

---

## 4.3 Wayland ambilight (KDE/KWin ScreenShot2 → LAN lightstrip)

Feature added after presets/randomizers, on request: real-time screen colour + brightness projected onto the lightstrip, stored as an **Ambilight** preset and loaded by default at PC startup.

**Environment probed:** KDE Plasma / KWin `6.8.4` on Wayland (`wayland-1`), PipeWire running, two outputs: **DP-3** (display 1, geometry 0,0, 2560×1440@144, KScreen priority 1 → primary) and HDMI-A-1 (1680×1050, priority 2, at 2560,190). Tools available: `kscreen-doctor -j`, `spectacle`, `gdbus`/`busctl`, system Python with `dbus-python`, `numpy 2.5.5`, PyGObject.

**Screen capture path:** KWin exposes `org.kde.KWin.ScreenShot2` at `/org/kde/KWin/ScreenShot2` (interface version 5). `CaptureScreen(name, options, pipe_fd)` returns a reply dict `{type:"raw", format:16, width:2560, height:1440, stride:10240, scale:1.0, screen:"DP-3"}` and writes raw pixels to the passed pipe. Format 16 = `QImage::Format_RGBX8888` (R,G,B,X bytes). Calling it through Python `dbus` with `UnixFd` takes ≈8–10 ms per 2560×1440 frame and shows no permission dialog (unlike a portal ScreenCast); `spectacle -b -n -f -o` was rejected as too slow (~0.5 s/frame). `linux/ambilight.py` wraps this, detects the primary output from `kscreen-doctor -j` (lowest priority among enabled+connected outputs), and can also capture `active` or an explicit output. `hide-caller-windows` is set, no cursor/decorations, logical resolution.

**Colour/brightness pipeline:** downsample frame to 64×36 samples; region weights (`edges`: outer 22 % border weight 1.0, centre 0.25; `full`: 1.0; `center`: centre 1.0, outside 0.05). Region-weighted luma → gamma (`0.7`) → brightness `min..max` (0–85 %). Brightness-weighted RGB average (weight `0.08 + luma`) → HSV, saturation ×1.25. Smoothing: RGB EMA α=0.35, luma EMA α=0.25 per frame at 10 fps. Encoded using the device's colour format (`hex12` on Monitor Strip) and written to DP 24.

**Tuya output path:** one persistent `tinytuya.Device` (protocol 3.5, TCP_NODELAY, 2 s timeout) with `set_value(24, payload, nowait=True)` + non-blocking `select`/`receive` drain to consume device frames (DP24 acks + DP61 pushes) without blocking; measured ≈10 ms per send after first handshake (first ≈180 ms). Only changed payloads are sent. On start: power on + `work_mode=colour` if needed; on clean exit: previous colour, mode and power restored (fresh one-shot connection). Single-instance lock/PID in `$XDG_RUNTIME_DIR`; `re-lsc ambilight --stop` sends SIGTERM and waits for clean stop/restore. Reconnects on send errors.

**Preset/startup integration:**

- Ambilight preset is stored in `config.profiles.Ambilight` with `kind:"ambilight"`, `device:{id,name}`, `savedFrom`, and settings `{screen:"primary", mode:"edges", fps:10.0, smoothing:0.35, brightness_smoothing:0.25, gamma:0.7, min_brightness_pct:0.0, max_brightness_pct:85.0, saturation:1.25, edge_percent:22.0, sample_cols:64, sample_rows:36}`.
- `config.startup.preset = "Ambilight"`; `profile list` marks it `★ startup default`; `profile startup [NAME]` shows/sets it; `profile apply Ambilight` runs the loop; static random-preset selection excludes `kind:"ambilight"`.
- XDG autostart entry `~/.config/autostart/re-lsc.desktop` runs the repository's `linux/relsc-startup.sh`, which waits 5 s (configurable via `RE_LSC_STARTUP_DELAY`), calls `re_lsc.py wake` to send an explicit power-on (`switch_led=true` on the startup device's power DP), then runs `re_lsc.py startup`. It logs to `~/.local/state/re-lsc/ambilight.log` and retries wake+startup up to 18 times at 5 s intervals if KWin/DBus/network/light are not ready.
- CLI: `re-lsc ambilight [device] [--preset NAME | --save-preset [NAME]] [options]`, `re-lsc wake`, `re-lsc startup`, `re-lsc autostart [status|install|remove]`, `re-lsc ambilight --stop`.

**Live verification (Monitor Strip, DP-3 primary):**

- Dry run: 20 frames in 2 s at 10 fps, capture 8–12 ms/frame; desktop frame produced `#495d68, h=201°, s=37%, bright=32.4% luma=0.252`.
- Live 5 s run: 46 frames processed, 10 changed payloads sent; first send 180.8 ms, subsequent ≈10.2 ms; payload e.g. `00c901720144` (h=201, s=370, v=324); previous state `002303200140` restored on exit and verified with `re-lsc status`.
- Saved preset `Ambilight` + startup default + autostart entry installed; `re-lsc ambilight --preset Ambilight --duration 3` restored state; `relsc-startup.sh` launched via `re-lsc startup` ran 12.7 s (121 frames, 31 sends, 0 errors), `re-lsc status` while running showed `h=201 s=373 v=324` (matching screen), and `re-lsc ambilight --stop` stopped it cleanly, restored `002303200140`, and exited the wrapper with rc 0.

**Memory optimization pass (after feature worked):** the first daemon build stayed at 119.9 MB RSS / 103.8 MB PSS (VmHWM 119.9 MB, `[heap]` 68.9 MB), mostly because each frame built a `chunks` list + 14.7 MB joined `bytes` object (+ a numpy view) and glibc retained the freed buffers, and because `import tinytuya` eagerly imported its Cloud module → `requests`/urllib3 (~23 MB RSS) even though only the LAN `Device` API is used. Fixes:

- `WaylandCapturer.capture()` now allocates a single reusable `np.empty(height*stride, uint8)` buffer, reads the KWin pipe straight into it with `os.readv(rfd, [memoryview])`, and returns zero-copy RGB views — eliminating all per-frame large allocations.
- `re_lsc._load_tinytuya()` temporarily hides optional `requests`/`colorama` while importing tinytuya (Cloud prints warnings that are suppressed), so the local Device API loads without the Cloud/requests stack; measured import baseline fell from ~65 MB to ~45 MB with dbus+numpy.
- Launchers (`re-lsc`, `linux/relsc-startup.sh`) export `MALLOC_ARENA_MAX=2`, `MALLOC_TRIM_THRESHOLD_=131072`, `MALLOC_MMAP_THRESHOLD_=131072` to keep glibc from retaining large frame allocations.
- Result after restart with the same Ambilight preset: **RSS ≈69.1 MB (VmHWM 69.1 MB), PSS ≈53.1 MB, Data ≈42.4 MB, Swap 0**, down from 119.9 MB RSS / 103.8 MB PSS (≈42 % lower RSS, ≈49 % lower PSS). Dry-run measured 67.6 MB RSS / 48.2 MB PSS. The 13-minute old-code test run (7,330 frames, 2,267 updates) had zero send errors; the optimized daemon was restarted and left running for the remainder of testing.

**Boot power-on fix (2026-12-21):** after a real PC boot the strip stayed off even though ambilight started on the second attempt; at boot the first connection attempt failed with Tuya error 904 while the strip was still coming up. The autostart wrapper now sends an explicit blocking `wake` power-on signal before starting the loop and retries it with startup. Verified live: with the strip off, `re-lsc wake` reported `power-on signal sent (DP 20; was off)` and the strip turned on; after turning it off again, `relsc-startup.sh` logged the same power-on signal, switched the strip on, and started ambilight with 0 errors.

**Limits:** KDE/KWin ScreenShot2 specific (this desktop); on GNOME/Sway/Hyprland a different capture backend (portal PipeWire or grim) would be required. `re-lsc profile apply Ambilight` was also verified live for 3.5 s (stopped via SIGTERM/timeout, state restored, then autostart daemon relaunched and left running). Single-zone colour only (DP 24); the Monitor Strip's per-pixel/paint/music DPs are not driven by ambilight. Edge/colour tuning is subjective; parameters are exposed in the preset. First frames after login may take a few seconds because of the wrapper delay/retries. Screen capture includes any window on the primary monitor (the capturing Python process has no window, so `hide-caller-windows` hides nothing relevant).

## 5. Verification and limits

### 5.1 Live hardware verification (after user paired + exported)

The user paired a device named **Monitor Strip** and exported the bundle from the Android phone. Identifiers are redacted for publication:

- device ID `<device-id>`, productId `<product-id>`, category `dd`
- LAN `<lan-ip>`, Tuya protocol `3.5`, localKey (16 chars) from the app export (not reproduced)
- 11 DPs: `24 colour_data` (string, current value `000003e803e8`), `46 light_length=110`, `47 light_pixel=88`, `26 countdown`, `27 music_data`, `61 paint_colour_data`, `51 dreamlight_scene_mode`, `52 dreamlightmic_music_data`, `20 switch_led`, `53 lightpixel_number_set=88`, `21 work_mode` (`["white","colour","scene","music"]`). No brightness or colour-temperature DP is exposed by this firmware.

Live LAN tests via `./re-lsc` (tinytuya 3.5):

| Command | Observed result |
|---|---|
| `status` | `Power: on`, `Mode: scene`, `Colour: h=0° s=1000/1000 v=1000/1000 (000003e803e8)` + extra DPs |
| `color "Monitor Strip" blue` | mode changed to `colour`, DP 24 became `00f003e803e8` (h=240, s=1000, v=1000); readback confirmed |
| `off` / `on` | DP 20 toggled and read back `off` / `on` |
| `bright "Monitor Strip" 40` (no brightness DP) | fallback scaled HSV V: mode `colour`, DP 24 = `000003e80190` (v=400/1000); readback confirmed |
| `raw ... --code work_mode scene` | mode changed back to `scene` |
| restore | mode `scene`, colour `000003e803e8`, power `on` — original state restored |

This exposed an encoding detail: **Monitor Strip's `colour_data` DP uses Tuya's 12-hex-digit `hhhhssssvvvv` value, not a JSON string** (schema property `{"maxlen":255,"type":"string"}`). Both the Linux CLI and the Android Light panel were updated to detect/emit hex12, JSON v2 (0–1000) or JSON v1 (0–255) from the live DP value and schema; APK rebuilt as `2.0.7-re5` (versionCode 5) and reinstalled over the earlier builds on the test phone, preserving app data and pairing. A lightbulb was not present in the export at test time.

### 5.2 Other verification

Verified on 2026-12-19:

- APK identity/signature and split contents.
- `ThingApiSignManager` algorithm and native `K` (signature test vector matched capture).
- AES-GCM key derivation/decryption/response MD5 on captured US flows (time, whitelist, language update, config pull) and both captured EU login flows, including encrypted `postData` and signature verification.
- Live guest registration with the LSC `clientId`/`K` over EU endpoint: user returned with `sid`, `ecode`, EU domain.
- Live home creation, home listing, device listing and DP publish/get endpoint checks.
- Password-login flow with dummy address: token request accepted, login rejected with `USER_PASSWD_WRONG`.
- RE-LSC Local debug and release builds compile; release installed and launched on the test Android phone; emulator run showed Wi-Fi onboarding → automatic guest setup → Pair scanning screen with no email/account/Home Assistant prompt.
- On the test phone, the modified app's Wi-Fi guest onboarding paired an LSC lightstrip and exported its bundle; the Linux CLI then controlled it over the LAN (section 5.1). Presets/randomizers, ambilight, and startup autostart were exercised live from the CLI.

Not verified / limitations:

- A lightbulb was not available during testing, and no other LSC models/firmware revisions were tested. Other Tuya light schemas are handled dynamically from the exported DP schema, and raw DP access/export is available for unknown models, but those paths remain untested on hardware here.
- The Android preset/randomizer UI was compiled and installed on the test phone as part of `2.0.7-re5`, but was not manually exercised end-to-end through the phone UI in this session; the Linux CLI equivalents were exercised live.
- Wayland ambilight capture was verified only on KDE Plasma 6 / KWin 6.8.4 (`org.kde.KWin.ScreenShot2`). GNOME/Sway/Hyprland would need a different capture backend.
- Bluetooth-only LSC devices cannot be controlled by the Linux CLI (LAN/Wi-Fi only). They can be paired/controlled in the Android app if supported by the Tuya SDK path; Linux BLE control would require a separate BLE client.

Operational caveats:

- Re-pairing a device rotates its `localKey`; export and import again.
- Keep `~/.config/re-lsc/config.json` and the phone's app data private — local keys are device LAN credentials.
- Tuya SDK app credentials are not committed to the source tree. Building from source requires `appKey`/`appSecret` in `android/local.properties` or `TUYA_APP_KEY`/`TUYA_APP_SECRET`; the prebuilt APK in `dist/` embeds the identity it was built with. If Tuya disables that guest app identity, supply your own identity (and adjust the identity wrapper as needed) or pair with an existing account via the app's optional Settings path.

---

## 6. Key files

| Path | Purpose |
|---|---|
| `linux/re_lsc.py` | Linux CLI source |
| `re-lsc` | CLI wrapper using `.venv` |
| `android/app/src/main/java/com/emi/tuyeasie/ui/LightControl.kt` | Light control panel |
| `android/app/src/main/java/com/emi/tuyeasie/ui/OnboardingViewModel.kt` | Guest onboarding shortcut (no email prompt) |
| `android/app/src/main/java/com/emi/tuyeasie/ui/MyDevicesViewModel.kt` | Export-for-Linux implementation |
| `android/app/src/main/java/com/emi/tuyeasie/ui/DevicesScreen.kt` | Export card in Devices tab |
| `linux/ambilight.py` | KWin ScreenShot2 capture + ambilight analysis |
| `linux/relsc-startup.sh` | XDG autostart wrapper for `re-lsc startup` |
| `tools/lsc_cloud_reference.py` | Reverse-engineered cloud protocol reference client |
| `dist/RE-LSC-Local-2.0.7-re5.apk` | Built release APK (installed on test Android phone) |
| `LICENSE`, `LICENSES/` | Project MIT license and third-party license texts |
| `NOTICE.md` | Credits, third-party notices, and AI-generated code disclosure |
| `android/LICENSE` | Upstream Tuyeasie MIT license (retained) |
