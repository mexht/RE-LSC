#!/usr/bin/env python3
"""re-lsc — local, account-free control for LSC Smart Connect (Tuya) lights.

Pair devices once in the RE-LSC Android app (it creates a free guest session, no email), export the
"Linux control" JSON bundle from the app's Devices tab, pull it with adb, and import it here:

    adb pull /sdcard/Android/data/com.relsc.light/files/relsc-export.json
    ./re-lsc import relsc-export.json
    ./re-lsc list
    ./re-lsc on lightbar
    ./re-lsc bright lightbar 60
    ./re-lsc temp lightbar 30
    ./re-lsc color lightbar '#ff8800'

After importing, all control happens directly over the LAN using Tuya's local protocol (TCP 6668).
No account, email, cloud session, or internet connection is needed.
"""
from __future__ import annotations

import argparse
import colorsys
import contextlib
import io
import fcntl
import json
import os
import random
import re
import select
import shutil
import signal
import subprocess
import sys
import time
from pathlib import Path
from typing import Any

def _load_tinytuya():
    """Import only tinytuya's local-LAN half.

    tinytuya's package __init__ imports its Cloud module, which pulls in the whole `requests` stack
    (~25 MB RSS) even though the daemon never talks to the cloud. Temporarily hiding the optional
    `requests`/`colorama` modules makes Cloud skip them; the local Device API is unaffected.
    """
    blocked: dict[str, Any] = {}
    missing = object()
    for name in ("requests", "colorama"):
        if name not in sys.modules:
            blocked[name] = missing
            sys.modules[name] = None  # type: ignore[assignment]
    try:
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            import tinytuya as _tinytuya  # type: ignore
        return _tinytuya
    except ImportError:  # pragma: no cover
        return None
    finally:
        for name, previous in blocked.items():
            if previous is missing:
                sys.modules.pop(name, None)
            else:
                sys.modules[name] = previous  # type: ignore[assignment]


tinytuya = _load_tinytuya()

# Behave like a normal Unix filter when piped into head/less.
try:
    signal.signal(signal.SIGPIPE, signal.SIG_DFL)
except (AttributeError, OSError):
    pass

APP_NAME = "re-lsc"
FORMAT = "relsc-export"
CONFIG_ENV = "RE_LSC_CONFIG"
DEFAULT_CONFIG = Path(os.environ.get("XDG_CONFIG_HOME", str(Path.home() / ".config"))) / APP_NAME / "config.json"

NAMED_COLORS = {
    "red": "#ff0000",
    "green": "#00ff00",
    "blue": "#0000ff",
    "white": "#ffffff",
    "warm": "#ffb46b",
    "warmwhite": "#ffd6a5",
    "cool": "#cfe3ff",
    "coolwhite": "#e6f0ff",
    "orange": "#ff8c00",
    "yellow": "#ffff00",
    "purple": "#8000ff",
    "violet": "#8a2be2",
    "pink": "#ff69b4",
    "magenta": "#ff00ff",
    "cyan": "#00ffff",
    "turquoise": "#40e0d0",
    "lime": "#bfff00",
    "teal": "#008080",
}


# ----------------------------------------------------------------------------------------------------------------------
# Persistent device store (imported from the RE-LSC Android app)
# ----------------------------------------------------------------------------------------------------------------------
def config_path() -> Path:
    override = os.environ.get(CONFIG_ENV)
    return Path(override).expanduser() if override else DEFAULT_CONFIG


def empty_config() -> dict[str, Any]:
    return {"format": FORMAT, "version": 1, "devices": []}


def load_config() -> dict[str, Any]:
    path = config_path()
    if not path.exists():
        return empty_config()
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except Exception as exc:
        raise SystemExit(f"Cannot read {path}: {exc}")
    if not isinstance(data, dict) or not isinstance(data.get("devices"), list):
        raise SystemExit(f"{path} is not a valid {APP_NAME} config file")
    return data


def save_config(data: dict[str, Any]) -> None:
    path = config_path()
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    os.replace(tmp, path)
    try:
        os.chmod(path, 0o600)
    except OSError:
        pass


def normalise_device(raw: dict[str, Any]) -> dict[str, Any]:
    dev_id = str(raw.get("id") or raw.get("devId") or raw.get("deviceId") or "").strip()
    local_key = str(raw.get("localKey") or raw.get("local_key") or raw.get("key") or "").strip()
    if not dev_id:
        raise ValueError("device has no id/devId")
    if len(local_key) != 16:
        raise ValueError(f"device {dev_id} has no 16-character localKey (got {len(local_key)})")
    points = []
    for p in raw.get("dataPoints") or raw.get("schema") or []:
        if not isinstance(p, dict):
            continue
        points.append(
            {
                "id": str(p.get("id", "")),
                "code": str(p.get("code", "")),
                "name": str(p.get("name", "")),
                "mode": str(p.get("mode", "")),
                "type": str(p.get("type", "")),
                "schemaType": str(p.get("schemaType", "")),
                "property": str(p.get("property") or p.get("propertyJson") or ""),
            }
        )
    version = raw.get("version")
    if version is not None:
        version = str(version).strip() or None
    return {
        "id": dev_id,
        "name": str(raw.get("name") or dev_id),
        "productId": raw.get("productId") or raw.get("productKey") or "",
        "category": raw.get("category") or "",
        "localKey": local_key,
        "mac": raw.get("mac") or "",
        "ip": raw.get("ip") or None,
        "version": version,
        "productKey": raw.get("productKey") or "",
        "uuid": raw.get("uuid") or "",
        "dataPoints": points,
    }


def cmd_import(args: argparse.Namespace) -> int:
    path = Path(args.file).expanduser()
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except Exception as exc:
        print(f"Cannot read {path}: {exc}", file=sys.stderr)
        return 1
    if isinstance(raw, list):
        incoming, account = raw, None
    elif isinstance(raw, dict) and raw.get("format") == FORMAT:
        incoming, account = raw.get("devices") or [], raw.get("account")
    elif isinstance(raw, dict) and raw.get("devices"):
        incoming, account = raw.get("devices") or [], raw.get("account")
    else:
        print("This is not a relsc-export file (export it from the RE-LSC app's Devices tab).", file=sys.stderr)
        return 1

    config = load_config()
    try:
        devices = [normalise_device(d) for d in incoming if isinstance(d, dict)]
    except ValueError as exc:
        print(f"Invalid export: {exc}", file=sys.stderr)
        return 1
    if not devices:
        print("The export contains no paired devices yet.")
        return 1

    existing = {d["id"]: d for d in config.get("devices", []) if isinstance(d, dict)}
    for dev in devices:
        old = existing.get(dev["id"], {})
        # Keep previously discovered LAN details when the app export does not have them.
        for key in ("ip", "version", "productKey", "uuid"):
            if not dev.get(key) and old.get(key):
                dev[key] = old[key]
        existing[dev["id"]] = dev
    config["format"] = FORMAT
    config["version"] = 1
    config["devices"] = list(existing.values())
    config["exportedAt"] = raw.get("exportedAt") if isinstance(raw, dict) else None
    if account:
        config["account"] = account
    save_config(config)
    print(f"Imported {len(devices)} device(s) into {config_path()}.")
    for dev in devices:
        kind = describe_kind(dev)
        print(f"  - {dev['name']} [{dev['id']}] {kind}")
    return 0


ANDROID_EXPORT_PATH = "/sdcard/Android/data/com.relsc.light/files/relsc-export.json"


def cmd_pull(args: argparse.Namespace) -> int:
    """Pull the export bundle from a USB-connected phone with adb and import it."""
    adb = os.environ.get("ADB") or shutil.which("adb")
    if not adb:
        print("adb was not found in PATH. Pull the file manually and run `re-lsc import`.", file=sys.stderr)
        return 1
    dest = config_path().parent / "relsc-export.json"
    dest.parent.mkdir(parents=True, exist_ok=True)
    cmd = [adb]
    if args.serial:
        cmd += ["-s", args.serial]
    cmd += ["pull", args.remote or ANDROID_EXPORT_PATH, str(dest)]
    print("Running: " + " ".join(cmd))
    proc = subprocess.run(cmd, text=True, capture_output=True)
    if proc.returncode != 0:
        detail = (proc.stderr or proc.stdout or "").strip()
        print(f"adb pull failed: {detail}", file=sys.stderr)
        if "more than one device" in detail:
            print("Pick the phone with: re-lsc pull --serial <adb-serial>", file=sys.stderr)
        return 1
    return cmd_import(argparse.Namespace(file=str(dest)))

# ----------------------------------------------------------------------------------------------------------------------
# DP schema / light understanding
# ----------------------------------------------------------------------------------------------------------------------
def property_json(point: dict[str, Any]) -> dict[str, Any]:
    text = point.get("property") or ""
    if not text:
        return {}
    try:
        value = json.loads(text)
        return value if isinstance(value, dict) else {}
    except Exception:
        return {}


def find_dps(dev: dict[str, Any]) -> dict[str, Any]:
    points = dev.get("dataPoints") or []
    by_code = {p.get("code"): p for p in points}

    def pick(*codes: str) -> dict[str, Any] | None:
        for code in codes:
            if code in by_code:
                return by_code[code]
        return None

    switch = pick("switch_led", "switch", "switch_1") or next(
        (p for p in points if str(p.get("code", "")).startswith("switch") and p.get("schemaType") == "bool"), None
    )
    bright = pick("bright_value_v2", "bright_value", "bright")
    temp = pick("temp_value_v2", "temp_value", "temp")
    colour = pick("colour_data_v2", "colour_data", "colour")
    mode = pick("work_mode", "mode")

    def rng(point: dict[str, Any] | None, default: tuple[int, int]) -> tuple[int, int]:
        if not point:
            return default
        prop = property_json(point)
        try:
            lo = int(prop.get("min", default[0]))
            hi = int(prop.get("max", default[1]))
        except Exception:
            return default
        return (lo, hi) if lo < hi else default

    modes: list[str] = []
    if mode:
        try:
            modes = [str(x) for x in (property_json(mode).get("range") or [])]
        except Exception:
            modes = []
        if not modes:
            modes = ["white", "colour"]
    return {
        "switch": switch,
        "bright": bright,
        "temp": temp,
        "colour": colour,
        "mode": mode,
        "bright_range": rng(bright, (10, 1000)),
        "temp_range": rng(temp, (0, 1000)),
        "modes": modes,
        "colour_v2": bool(colour and str(colour.get("code", "")).endswith("_v2")),
    }


def infer_colour_format(point: dict[str, Any] | None, current: Any = None) -> str:
    """Return 'hex12' (hhhhssssvvvv), 'json_v2' (h 0-360, s/v 0-1000) or 'json_v1' (s/v 0-255).

    Tuya lights use two encodings for the colour DP:
      * 12 hex digits, e.g. 00f003e803e8 = hue 240, sat 1000, val 1000 (confirmed on LSC Monitor Strip)
      * a JSON string like {"h":240,"s":1000,"v":1000} or {"h":240,"s":255,"v":255}
    The live value is the strongest evidence; otherwise the schema's property "type" decides.
    """
    if point is None:
        return "hex12"
    if current is not None:
        text = str(current).strip().lower()
        if re.fullmatch(r"[0-9a-f]{12}", text):
            return "hex12"
        if text.startswith("{"):
            try:
                obj = json.loads(text)
                # Scale is inferred from values if possible.
                s_val = obj.get("s")
                if isinstance(s_val, (int, float)) and s_val > 255:
                    return "json_v2"
                return "json_v2" if str(point.get("code", "")).endswith("_v2") else "json_v1"
            except Exception:
                pass
    prop = property_json(point)
    ptype = str(prop.get("type", "")).lower()
    if ptype == "json":
        return "json_v2" if str(point.get("code", "")).endswith("_v2") else "json_v1"
    if ptype == "string" or "maxlen" in prop:
        return "hex12"
    return "json_v2" if str(point.get("code", "")).endswith("_v2") else "hex12"


def describe_colour(value: Any, fmt: str) -> str:
    text = str(value).strip()
    try:
        if fmt == "hex12" and re.fullmatch(r"[0-9a-fA-F]{12}", text):
            h = int(text[0:4], 16)
            s = int(text[4:8], 16)
            v = int(text[8:12], 16)
            return f"h={h}° s={s}/1000 v={v}/1000 ({text})"
        if text.startswith("{"):
            obj = json.loads(text)
            return f"h={obj.get('h')}° s={obj.get('s')} v={obj.get('v')} ({text})"
    except Exception:
        pass
    return text


def describe_kind(dev: dict[str, Any]) -> str:
    d = find_dps(dev)
    bits = []
    if d["switch"]:
        bits.append("power")
    if d["bright"]:
        bits.append("brightness")
    if d["temp"]:
        bits.append("temperature")
    if d["colour"]:
        bits.append("colour")
    if d["mode"]:
        bits.append("modes=" + "/".join(d["modes"]))
    if not bits:
        return f"generic device ({len(dev.get('dataPoints') or [])} data points)"
    return "light: " + ", ".join(bits)


def scale_to_raw(percent: float, lo: int, hi: int) -> int:
    pct = max(0.0, min(100.0, float(percent)))
    return int(round(lo + (hi - lo) * pct / 100.0))


def raw_to_percent(raw: Any, lo: int, hi: int) -> int | None:
    try:
        return int(round((float(raw) - lo) * 100.0 / (hi - lo)))
    except Exception:
        return None


def color_spec_to_unit(value: str) -> tuple[float, float, float]:
    """Parse a user colour into HSV unit values (hue 0-360, sat 0-1, val 0-1).

    Accepts #RRGGBB, rgb:R,G,B, hue,sat[,val%], hsv:h,s[,v%], or a colour name.
    """
    text = value.strip().lower()
    text = NAMED_COLORS.get(text, text)
    hue = 0.0
    sat = 1.0
    val = 1.0
    if text.startswith("#"):
        hexv = text[1:]
        if len(hexv) == 3:
            hexv = "".join(c * 2 for c in hexv)
        if len(hexv) != 6 or not re.fullmatch(r"[0-9a-f]{6}", hexv):
            raise ValueError("colour must look like #RRGGBB, rgb:R,G,B, or hue,sat (0-360, 0-100)")
        r, g, b = (int(hexv[i : i + 2], 16) / 255.0 for i in (0, 2, 4))
        hue, sat, val = colorsys.rgb_to_hsv(r, g, b)
        hue *= 360.0
    elif text.startswith("rgb:"):
        parts = [p.strip() for p in text[4:].split(",")]
        if len(parts) != 3:
            raise ValueError("rgb: needs three values, e.g. rgb:255,136,0")
        try:
            r, g, b = (max(0.0, min(255.0, float(p))) / 255.0 for p in parts)
        except ValueError:
            raise ValueError("rgb: values must be numbers 0-255")
        hue, sat, val = colorsys.rgb_to_hsv(r, g, b)
        hue *= 360.0
    else:
        body = text[4:] if text.startswith("hsv:") else text
        parts = [p.strip() for p in body.split(",")]
        if len(parts) not in (2, 3):
            raise ValueError("colour must look like #RRGGBB, rgb:R,G,B, or hue,sat (0-360, 0-100)")
        try:
            hue = max(0.0, min(360.0, float(parts[0])))
            sat = max(0.0, min(100.0, float(parts[1]))) / 100.0
            if len(parts) == 3:
                val = max(0.0, min(100.0, float(parts[2]))) / 100.0
        except ValueError:
            raise ValueError("colour values must be numbers: hue 0-360, saturation 0-100, optional value 0-100")
    return max(0.0, min(360.0, hue)), sat, val


def encode_colour(h: float, s: float, v: float, fmt: str) -> str:
    """Encode HSV (h 0-360, s 0-1 or 0-1000, v 0-1 or 0-1000) in the target DP format."""
    # Callers may pass normalized 0..1 or Tuya 0..1000; auto-detect values > 1.0001.
    if s > 1.0001 or v > 1.0001:
        s_norm = max(0.0, min(1000.0, s)) / 1000.0
        v_norm = max(0.0, min(1000.0, v)) / 1000.0
    else:
        s_norm = max(0.0, min(1.0, s))
        v_norm = max(0.0, min(1.0, v))
    h_int = int(round(max(0.0, min(360.0, h))))
    if fmt == "hex12":
        return "%04x%04x%04x" % (h_int, int(round(s_norm * 1000)), int(round(v_norm * 1000)))
    if fmt == "json_v2":
        return json.dumps({"h": h_int, "s": int(round(s_norm * 1000)), "v": int(round(v_norm * 1000))}, separators=(",", ":"))
    return json.dumps({"h": h_int, "s": int(round(s_norm * 255)), "v": int(round(v_norm * 255))}, separators=(",", ":"))


def parse_color(value: str, fmt: str) -> str:
    """Accepts #RRGGBB, rgb:R,G,B, hue,sat[,val%], hsv:h,s[,v%], or a colour name.

    fmt: 'hex12' -> hhhhssssvvvv (0-360, 0-1000, 0-1000)
         'json_v2' -> {"h":h,"s":0-1000,"v":0-1000}
         'json_v1' -> {"h":h,"s":0-255,"v":0-255}
    """
    hue, sat, val = color_spec_to_unit(value)
    return encode_colour(hue, sat, val, fmt)


def decode_colour(value: Any, fmt: str) -> tuple[int, int, int] | None:
    """Decode a device colour DP value into normalized Tuya HSV (h 0-360, s 0-1000, v 0-1000)."""
    text = str(value).strip()
    try:
        if fmt == "hex12" and re.fullmatch(r"[0-9a-fA-F]{12}", text):
            return (int(text[0:4], 16), int(text[4:8], 16), int(text[8:12], 16))
        if text.startswith("{"):
            obj = json.loads(text)
            if not isinstance(obj, dict):
                return None
            h = int(round(float(obj.get("h", 0)))) % 361
            if fmt == "json_v2":
                s = int(round(float(obj.get("s", 0))))
                v = int(round(float(obj.get("v", 0))))
            else:
                s = int(round(float(obj.get("s", 0)) * 1000.0 / 255.0))
                v = int(round(float(obj.get("v", 0)) * 1000.0 / 255.0))
            return (max(0, min(360, h)), max(0, min(1000, s)), max(0, min(1000, v)))
    except Exception:
        return None
    return None

def scale_colour_value(current: Any, percent: float, fmt: str) -> str:
    """Scale only the HSV value/brightness component of a colour DP while keeping hue and saturation."""
    pct = max(0.0, min(100.0, float(percent)))
    text = str(current).strip() if current is not None else ""
    if fmt == "hex12":
        if re.fullmatch(r"[0-9a-fA-F]{12}", text):
            h = int(text[0:4], 16)
            s = int(text[4:8], 16)
        else:
            h, s = 0, 1000
        v = int(round(pct * 10))
        return "%04x%04x%04x" % (h, s, v)
    vmax = 1000 if fmt == "json_v2" else 255
    h, s = 0, vmax
    try:
        obj = json.loads(text) if text.startswith("{") else None
        if isinstance(obj, dict):
            h = max(0, min(360, int(obj.get("h", 0))))
            s = max(0, min(vmax, int(obj.get("s", vmax))))
    except Exception:
        pass
    return json.dumps({"h": h, "s": s, "v": int(round(pct * vmax / 100.0))}, separators=(",", ":"))


def parse_raw_value(text: str) -> Any:
    try:
        return json.loads(text)
    except Exception:
        return text


# ----------------------------------------------------------------------------------------------------------------------
# Device selection, LAN discovery and local Tuya protocol
# ----------------------------------------------------------------------------------------------------------------------
def find_device(config: dict[str, Any], selector: str | None) -> dict[str, Any]:
    devices = config.get("devices") or []
    if not devices:
        raise SystemExit("No devices configured. Export from the RE-LSC app and run: re-lsc import relsc-export.json")
    if selector is None:
        if len(devices) == 1:
            return devices[0]
        raise SystemExit("Choose a device (see `re-lsc list`).")
    if selector.isdigit() and 0 < int(selector) <= len(devices):
        return devices[int(selector) - 1]
    sel = selector.strip().lower()
    matches = [d for d in devices if d["id"].lower() == sel or d["name"].lower() == sel or d["id"].lower().startswith(sel)]
    if not matches:
        matches = [d for d in devices if sel in d["name"].lower()]
    if len(matches) == 1:
        return matches[0]
    if not matches:
        raise SystemExit(f"No device matches '{selector}'. Run `re-lsc list`.")
    names = ", ".join(f"{d['name']} ({d['id']})" for d in matches)
    raise SystemExit(f"'{selector}' is ambiguous: {names}")


def lan_scan(wait: int = 18) -> dict[str, dict[str, Any]]:
    if tinytuya is None:
        raise SystemExit("tinytuya is not installed. Run: pip install -r linux/requirements.txt")
    try:
        found = tinytuya.deviceScan(verbose=False, maxretry=max(1, wait // 2), poll=False)
    except Exception as exc:
        raise SystemExit(f"LAN scan failed: {exc}")
    return found if isinstance(found, dict) else {}


def update_device_lan(config: dict[str, Any], dev: dict[str, Any], ip: str | None = None, version: str | None = None) -> None:
    changed = False
    if ip and dev.get("ip") != ip:
        dev["ip"] = ip
        changed = True
    if version and dev.get("version") != version:
        dev["version"] = version
        changed = True
    if changed:
        for i, item in enumerate(config.get("devices") or []):
            if item.get("id") == dev["id"]:
                config["devices"][i] = dev
                break
        save_config(config)


def discover_for(config: dict[str, Any], dev: dict[str, Any], wait: int = 18) -> None:
    """Fill missing IP / protocol version from Tuya UDP broadcasts, caching the answer in config."""
    if dev.get("ip") and dev.get("version"):
        return
    print(f"Locating {dev['name']} on the LAN (UDP 6666/6667/7000, up to {wait}s)…", file=sys.stderr)
    found = lan_scan(wait)
    hit = None
    for ip, info in found.items():
        ids = {str(info.get(k, "")).lower() for k in ("gwId", "id", "devId", "uuid")}
        if dev["id"].lower() in ids:
            hit = (ip, info)
            break
    if hit:
        ip, info = hit
        version = info.get("version")
        if version is not None:
            version = str(version)
        update_device_lan(config, dev, ip=dev.get("ip") or ip, version=dev.get("version") or version)
        return
    if not dev.get("ip"):
        raise SystemExit(
            f"Could not find {dev['name']} ({dev['id']}) in Tuya LAN broadcasts.\n"
            f"Make sure it is powered, on the same LAN, and broadcasting; or set its address manually:\n"
            f"  re-lsc set '{dev['id']}' --ip <device-ip> --version 3.4   # 3.1, 3.3, 3.4 or 3.5"
        )


def make_device(dev: dict[str, Any], version: str) -> Any:
    if tinytuya is None:
        raise SystemExit("tinytuya is not installed. Run: pip install -r linux/requirements.txt")
    return tinytuya.Device(
        dev_id=dev["id"],
        address=dev["ip"],
        local_key=dev["localKey"],
        version=float(version),
        connection_timeout=4,
        connection_retry_limit=2,
        connection_retry_delay=1,
    )


def call_status(dev: dict[str, Any], version: str) -> dict[str, Any]:
    d = make_device(dev, version)
    result = d.status()
    if not isinstance(result, dict) or "dps" not in result:
        raise RuntimeError(f"device did not return data points: {result}")
    return result


def resolve_and_connect(config: dict[str, Any], dev: dict[str, Any]) -> tuple[Any, dict[str, Any], str]:
    """Returns (tinytuya.Device, status_result, version) trying cached or guessed protocol versions."""
    discover_for(config, dev)
    versions: list[str] = []
    if dev.get("version"):
        versions.append(str(dev["version"]))
    for candidate in ("3.4", "3.3", "3.5", "3.1"):
        if candidate not in versions:
            versions.append(candidate)
    last_error: Exception | None = None
    for version in versions:
        try:
            result = call_status(dev, version)
            if dev.get("version") != version:
                update_device_lan(config, dev, version=version)
            return make_device(dev, version), result, version
        except Exception as exc:  # try the next protocol version
            last_error = exc
    raise SystemExit(
        f"Could not talk to {dev['name']} at {dev.get('ip')} (tried protocols {', '.join(versions)}).\n"
        f"Last error: {last_error}\n"
        f"If the device was re-paired, its local key changed: re-export from the RE-LSC app.\n"
        f"Otherwise verify IP/protocol with: re-lsc scan   and   re-lsc set '{dev['id']}' --ip <ip> --version <ver>"
    )


def push_dp(tty: Any, dp_id: str, value: Any) -> None:
    result = tty.set_value(dp_id, value)
    if isinstance(result, dict) and result.get("Error"):
        raise SystemExit(f"Device rejected DP {dp_id}: {result.get('Error')} {result.get('Err', '')}".strip())
    time.sleep(0.12)


# ----------------------------------------------------------------------------------------------------------------------
# Friendly decoding
# ----------------------------------------------------------------------------------------------------------------------
def decode_status(dev: dict[str, Any], dps: dict[str, Any]) -> list[str]:
    schema = find_dps(dev)
    by_id = {p["id"]: p for p in dev.get("dataPoints") or []}

    def val(point: dict[str, Any] | None) -> Any:
        return None if not point else dps.get(str(point.get("id")))

    lines: list[str] = []
    sw = val(schema["switch"])
    if schema["switch"] and sw is not None:
        lines.append(f"Power: {'on' if bool(sw) else 'off'}")
    mode = val(schema["mode"])
    if schema["mode"] and mode is not None:
        lines.append(f"Mode: {mode}")
    bright = val(schema["bright"])
    if schema["bright"] and bright is not None:
        pct = raw_to_percent(bright, *schema["bright_range"])
        lines.append(f"Brightness: {bright} ({pct}%)")
    temp = val(schema["temp"])
    if schema["temp"] and temp is not None:
        pct = raw_to_percent(temp, *schema["temp_range"])
        lines.append(f"Colour temperature: {temp} ({pct}% cool)")
    colour = val(schema["colour"])
    if schema["colour"] and colour is not None:
        fmt = infer_colour_format(schema["colour"], colour)
        lines.append(f"Colour: {describe_colour(colour, fmt)}")
    known = {str(p.get("id")) for p in (schema["switch"], schema["mode"], schema["bright"], schema["temp"], schema["colour"]) if p}
    extra = {k: v for k, v in dps.items() if str(k) not in known}
    if extra:
        described = []
        for k, v in extra.items():
            p = by_id.get(str(k))
            label = f"{p.get('code') or p.get('name') or ('dp' + str(k))}={v}" if p else f"dp{k}={v}"
            described.append(label)
        lines.append("Other: " + ", ".join(described))
    return lines


def print_status(dev: dict[str, Any], result: dict[str, Any], version: str, as_json: bool = False) -> None:
    if as_json:
        print(json.dumps({"device": {"id": dev["id"], "name": dev["name"], "ip": dev.get("ip"), "version": version}, "status": result}, indent=2))
        return
    print(f"{dev['name']} ({dev['id']}) at {dev.get('ip')} · Tuya {version}")
    for line in decode_status(dev, result.get("dps") or {}):
        print("  " + line)


# ----------------------------------------------------------------------------------------------------------------------
# Commands
# ----------------------------------------------------------------------------------------------------------------------
def cmd_list(args: argparse.Namespace) -> int:
    config = load_config()
    devices = config.get("devices") or []
    if not devices:
        print("No devices yet. In the RE-LSC app: pair your light, open Devices → Export for Linux, pull the JSON and import it here.")
        return 0
    if args.json:
        print(json.dumps(devices, indent=2))
        return 0
    for i, dev in enumerate(devices, 1):
        extra = " · ".join(x for x in (dev.get("ip"), ("Tuya " + dev["version"]) if dev.get("version") else None) if x)
        print(f"{i}. {dev['name']}")
        print(f"   id: {dev['id']}  |  {describe_kind(dev)}")
        if extra:
            print(f"   LAN: {extra}")
    print(f"\nConfig: {config_path()}")
    return 0


def cmd_scan(args: argparse.Namespace) -> int:
    found = lan_scan(args.wait)
    if not found:
        print(f"No Tuya LAN broadcasts heard in {args.wait}s. (Devices may be offline, on another VLAN, or use only BLE.)")
        return 0
    for ip, info in sorted(found.items()):
        print(f"{ip:15}  id={info.get('gwId') or info.get('id')}  version={info.get('version')}  product={info.get('productKey', '')}")
    return 0


def cmd_set(args: argparse.Namespace) -> int:
    config = load_config()
    dev = find_device(config, args.device)
    if args.ip is None and args.version is None and args.name is None:
        print("Nothing to change: pass --ip, --version and/or --name.")
        return 0
    if args.version and args.version not in ("3.1", "3.3", "3.4", "3.5"):
        print("Protocol version must be one of 3.1, 3.3, 3.4, 3.5.", file=sys.stderr)
        return 1
    if args.ip:
        dev["ip"] = args.ip
    if args.version:
        dev["version"] = args.version
    if args.name:
        dev["name"] = args.name
    for i, item in enumerate(config["devices"]):
        if item["id"] == dev["id"]:
            config["devices"][i] = dev
    save_config(config)
    print(f"Updated {dev['name']} ({dev['id']}): ip={dev.get('ip')} version={dev.get('version')}")
    return 0


def cmd_status(args: argparse.Namespace) -> int:
    config = load_config()
    dev = find_device(config, args.device)
    tty, result, version = resolve_and_connect(config, dev)
    print_status(dev, result, version, args.json)
    return 0


def cmd_power(args: argparse.Namespace, on: bool) -> int:
    config = load_config()
    dev = find_device(config, args.device)
    tty, result, version = resolve_and_connect(config, dev)
    schema = find_dps(dev)
    dp = schema["switch"]
    if not dp:
        raise SystemExit(f"{dev['name']} has no known power data point. Use `re-lsc raw` with its schema DPs.")
    push_dp(tty, dp["id"], on)
    print(f"{dev['name']}: power {'on' if on else 'off'} (DP {dp['id']})")
    return 0


def cmd_toggle(args: argparse.Namespace) -> int:
    config = load_config()
    dev = find_device(config, args.device)
    tty, result, version = resolve_and_connect(config, dev)
    schema = find_dps(dev)
    dp = schema["switch"]
    if not dp:
        raise SystemExit(f"{dev['name']} has no known power data point.")
    current = bool((result.get("dps") or {}).get(str(dp["id"])))
    push_dp(tty, dp["id"], not current)
    print(f"{dev['name']}: power {'on' if not current else 'off'}")
    return 0


# ----------------------------------------------------------------------------------------------------------------------
# Profiles / presets (shared, device-aware snapshots)
# ----------------------------------------------------------------------------------------------------------------------
PROFILE_RAW_SKIP_CODES = {"countdown", "music_data", "dreamlightmic_music_data"}
PROFILE_RAW_SKIP_IDS = {"26", "27", "52"}


def _profiles(config: dict[str, Any]) -> dict[str, Any]:
    profiles = config.get("profiles")
    if not isinstance(profiles, dict):
        profiles = {}
        config["profiles"] = profiles
    return profiles


def _profile_lookup(config: dict[str, Any], name: str) -> tuple[str, dict[str, Any]]:
    profiles = _profiles(config)
    if name in profiles and isinstance(profiles[name], dict):
        return name, profiles[name]
    matches = [key for key in profiles if key.lower() == name.lower() and isinstance(profiles[key], dict)]
    if len(matches) == 1:
        return matches[0], profiles[matches[0]]
    raise SystemExit(f"No profile named '{name}'. Run `re-lsc profile list`.")


def _clamp_pct(value: float) -> int:
    return int(round(max(0.0, min(100.0, float(value)))))


def _optional_device(config: dict[str, Any], selector: str | None) -> dict[str, Any] | None:
    devices = config.get("devices") or []
    if selector:
        return find_device(config, selector)
    return devices[0] if len(devices) == 1 else None


def _decode_colour_from_status(schema: dict[str, Any], dps: dict[str, Any]) -> dict[str, int] | None:
    point = schema.get("colour")
    if not point:
        return None
    raw = dps.get(str(point["id"]))
    if raw is None:
        return None
    fmt = infer_colour_format(point, raw)
    decoded = decode_colour(raw, fmt)
    if decoded is None:
        return None
    h, s, v = decoded
    return {"h": int(h), "s": int(s), "v": int(v)}


def snapshot_profile(dev: dict[str, Any], result: dict[str, Any], name: str) -> dict[str, Any]:
    """Capture a full light-state snapshot: power, mode, colour, brightness, temperature and extra light DPs."""
    schema = find_dps(dev)
    dps = result.get("dps") or {}
    profile: dict[str, Any] = {
        "name": name,
        "updatedAt": int(time.time()),
        "savedFrom": {"id": dev["id"], "name": dev["name"], "productId": dev.get("productId") or ""},
    }
    sw = schema.get("switch")
    if sw and str(sw["id"]) in dps:
        profile["power"] = bool(dps[str(sw["id"])])
    mode = schema.get("mode")
    if mode and str(mode["id"]) in dps:
        profile["mode"] = str(dps[str(mode["id"])])
    colour = _decode_colour_from_status(schema, dps)
    if colour:
        profile["colour"] = colour
    bright = schema.get("bright")
    if bright and str(bright["id"]) in dps:
        pct = raw_to_percent(dps[str(bright["id"])], *schema["bright_range"])
        if pct is not None:
            profile["brightness_pct"] = _clamp_pct(pct)
    temp = schema.get("temp")
    if temp and str(temp["id"]) in dps:
        pct = raw_to_percent(dps[str(temp["id"])], *schema["temp_range"])
        if pct is not None:
            profile["temperature_pct"] = _clamp_pct(pct)

    core_ids = {str(p["id"]) for p in (sw, mode, bright, temp, schema.get("colour")) if p}
    raw_entries: list[dict[str, Any]] = []
    for point in dev.get("dataPoints") or []:
        pid = str(point.get("id", ""))
        code = str(point.get("code", ""))
        if pid in core_ids or pid in PROFILE_RAW_SKIP_IDS or code in PROFILE_RAW_SKIP_CODES:
            continue
        if point.get("mode") not in ("rw", "wr"):
            continue
        if pid not in dps:
            continue
        raw_entries.append({"id": pid, "code": code, "value": dps[pid], "productId": dev.get("productId") or ""})
    if raw_entries:
        profile["raw"] = raw_entries
    return profile


def profile_summary(profile: dict[str, Any]) -> str:
    if profile.get("kind") == "ambilight":
        dev_name = (profile.get("device") or {}).get("name") or (profile.get("savedFrom") or {}).get("name") or "?"
        return (
            f"ambilight(device={dev_name}, screen={profile.get('screen', 'primary')}, "
            f"mode={profile.get('mode', 'edges')}, {profile.get('fps', 10)} fps, "
            f"brightness={profile.get('min_brightness_pct', 0)}-{profile.get('max_brightness_pct', 85)}%, "
            f"gamma={profile.get('gamma', 0.7)}, smoothing={profile.get('smoothing', 0.35)})"
        )
    parts: list[str] = []
    if "power" in profile:
        parts.append("power=" + ("on" if profile["power"] else "off"))
    if profile.get("mode") is not None:
        parts.append("mode=" + str(profile["mode"]))
    colour = profile.get("colour")
    if isinstance(colour, dict):
        parts.append("colour=h{} s{} v{}".format(colour.get("h"), colour.get("s"), colour.get("v")))
    if profile.get("brightness_pct") is not None:
        parts.append(f"bright={profile['brightness_pct']}%")
    if profile.get("temperature_pct") is not None:
        parts.append(f"temp={profile['temperature_pct']}%")
    if profile.get("raw"):
        parts.append(f"raw={len(profile['raw'])}")
    return ", ".join(parts) if parts else "(empty)"


def _print_profiles(profiles: dict[str, Any], startup: str | None = None) -> None:
    if not profiles:
        print("No profiles saved yet. Save the current light state with: re-lsc profile save <name> [device]")
        return
    for name in sorted(profiles, key=str.lower):
        profile = profiles[name]
        if not isinstance(profile, dict):
            continue
        origin = (profile.get("savedFrom") or {}).get("name") or "—"
        stamp = profile.get("updatedAt")
        stamp_text = time.strftime("%Y-%m-%d %H:%M", time.localtime(stamp)) if isinstance(stamp, (int, float)) else "—"
        marker = "  ★ startup default" if startup and name.lower() == str(startup).lower() else ""
        print(f"{name}  [{origin}, {stamp_text}]{marker}")
        print(f"   {profile_summary(profile)}")


def _raw_entries_from_specs(dev: dict[str, Any], specs: list[str] | None) -> list[dict[str, Any]]:
    if not specs:
        return []
    points = dev.get("dataPoints") or []
    entries: list[dict[str, Any]] = []
    for spec in specs:
        if "=" not in spec:
            raise SystemExit(f"--raw expects DP=VALUE or CODE=VALUE, got '{spec}'")
        key, raw_value = spec.split("=", 1)
        key = key.strip()
        point = next((p for p in points if str(p.get("id")) == key), None)
        if point is None:
            point = next((p for p in points if p.get("code") == key), None)
        if point is None:
            raise SystemExit(f"{dev['name']} has no data point '{key}'")
        if point.get("mode") not in ("rw", "wr"):
            raise SystemExit(f"data point {point.get('code') or point.get('id')} on {dev['name']} is read-only")
        value = parse_raw_value(raw_value)
        if point.get("schemaType") == "string" and isinstance(value, (dict, list)):
            value = json.dumps(value, separators=(",", ":"))
        entries.append({"id": str(point["id"]), "code": str(point.get("code", "")), "value": value, "productId": dev.get("productId") or ""})
    return entries


def apply_profile(dev: dict[str, Any], profile: dict[str, Any], tty: Any, result: dict[str, Any]) -> tuple[list[str], list[str]]:
    """Apply a profile to an online device. Returns (applied descriptions, skipped notes)."""
    schema = find_dps(dev)
    dps = result.get("dps") or {}
    applied: list[str] = []
    notes: list[str] = []

    has_colour = isinstance(profile.get("colour"), dict)
    brightness_pct = profile.get("brightness_pct")
    temp_pct = profile.get("temperature_pct")

    # Desired work mode: explicit, or derived from colour/temperature fields.
    want_mode = profile.get("mode")
    if want_mode is None:
        if has_colour and "colour" in schema["modes"]:
            want_mode = "colour"
        elif temp_pct is not None and "white" in schema["modes"]:
            want_mode = "white"

    if "power" in profile:
        sw = schema.get("switch")
        if sw:
            on = bool(profile["power"])
            push_dp(tty, sw["id"], on)
            applied.append("power=" + ("on" if on else "off"))
        else:
            notes.append("power skipped (no power DP)")

    if brightness_pct is not None:
        pct = _clamp_pct(float(brightness_pct))
        if schema.get("bright"):
            raw = scale_to_raw(pct, *schema["bright_range"])
            push_dp(tty, schema["bright"]["id"], raw)
            applied.append(f"brightness={pct}%")
        elif schema.get("colour") and not has_colour:
            # Colour-only light: dim its current HSV value.
            cdp = schema["colour"]
            current = dps.get(str(cdp["id"]))
            fmt = infer_colour_format(cdp, current)
            payload = scale_colour_value(current, pct, fmt)
            push_dp(tty, cdp["id"], payload)
            applied.append(f"level={pct}% (colour value)")
        elif not schema.get("colour"):
            notes.append("brightness skipped (no brightness or colour DP)")

    if temp_pct is not None:
        pct = _clamp_pct(float(temp_pct))
        if schema.get("temp"):
            raw = scale_to_raw(pct, *schema["temp_range"])
            push_dp(tty, schema["temp"]["id"], raw)
            applied.append(f"temperature={pct}% cool")
        else:
            notes.append("temperature skipped (no colour-temperature DP)")

    if has_colour:
        colour = profile["colour"]
        cdp = schema.get("colour")
        if cdp:
            current = dps.get(str(cdp["id"]))
            fmt = infer_colour_format(cdp, current)
            h = max(0, min(360, int(colour.get("h", 0))))
            s = max(0, min(1000, int(colour.get("s", 1000))))
            v = max(0, min(1000, int(colour.get("v", 1000))))
            # If a colour-only device gets an explicit brightness setting, dim via HSV V.
            if brightness_pct is not None and schema.get("bright") is None:
                v = _clamp_pct(float(brightness_pct)) * 10
            payload = encode_colour(h, s, v, fmt)
            push_dp(tty, cdp["id"], payload)
            applied.append(f"colour(h={h}° s={s} v={v})")
        else:
            notes.append("colour skipped (no colour DP)")

    # Extra raw light DPs are applied last and only where the target device has a compatible writable DP.
    points = dev.get("dataPoints") or []
    for entry in profile.get("raw") or []:
        if not isinstance(entry, dict):
            continue
        code = str(entry.get("code", ""))
        pid = str(entry.get("id", ""))
        target = None
        if code:
            target = next((p for p in points if p.get("code") == code and p.get("mode") in ("rw", "wr")), None)
        if target is None and pid:
            candidate = next((p for p in points if str(p.get("id")) == pid), None)
            same_model = not entry.get("productId") or entry.get("productId") == dev.get("productId")
            if candidate and candidate.get("mode") in ("rw", "wr") and same_model:
                target = candidate
        if target is None:
            notes.append(f"raw {code or ('dp' + pid)} skipped (not on this device)")
            continue
        value = entry.get("value")
        if target.get("schemaType") == "string" and isinstance(value, (dict, list)):
            value = json.dumps(value, separators=(",", ":"))
        push_dp(tty, str(target["id"]), value)
        applied.append(f"{target.get('code') or ('dp' + str(target['id']))}={value!r}")

    # work_mode is applied last: writing colour_data switches most lights into colour mode, so a saved
    # scene/music/white mode would otherwise be lost immediately after being applied.
    if want_mode is not None:
        mode_dp = schema.get("mode")
        if mode_dp:
            if want_mode in schema["modes"]:
                push_dp(tty, mode_dp["id"], want_mode)
                applied.append(f"mode={want_mode}")
            else:
                notes.append(f"mode '{want_mode}' skipped (device modes: {', '.join(schema['modes'])})")
        else:
            notes.append(f"mode '{want_mode}' skipped (no mode DP)")
    return applied, notes


def cmd_profile_save(args: argparse.Namespace) -> int:
    config = load_config()
    dev = find_device(config, args.device)
    tty, result, version = resolve_and_connect(config, dev)
    profile = snapshot_profile(dev, result, args.name)
    profiles = _profiles(config)
    existed = args.name in profiles
    profiles[args.name] = profile
    save_config(config)
    print(f"{'Updated' if existed else 'Saved'} profile '{args.name}' from {dev['name']}: {profile_summary(profile)}")
    return 0


def cmd_profile_define(args: argparse.Namespace) -> int:
    config = load_config()
    dev = _optional_device(config, args.device)
    if args.raw and dev is None:
        raise SystemExit("--raw DPs are device-specific: pass a device name/ID when defining a profile with --raw.")
    profile: dict[str, Any] = {"name": args.name, "updatedAt": int(time.time())}
    if dev is not None:
        profile["savedFrom"] = {"id": dev["id"], "name": dev["name"], "productId": dev.get("productId") or ""}
    schema = find_dps(dev) if dev is not None else None

    if args.power is not None:
        profile["power"] = args.power == "on"
    if args.mode is not None:
        if schema is not None:
            if not schema.get("mode"):
                raise SystemExit(f"{dev['name']} has no work_mode DP.")
            if args.mode not in schema["modes"]:
                raise SystemExit(f"{dev['name']} supports modes {', '.join(schema['modes'])}, not '{args.mode}'.")
        profile["mode"] = args.mode
    if args.color is not None:
        try:
            h, sat, val = color_spec_to_unit(" ".join(args.color))
        except ValueError as exc:
            raise SystemExit(str(exc))
        if schema is not None and not schema.get("colour"):
            raise SystemExit(f"{dev['name']} has no colour DP.")
        profile["colour"] = {"h": int(round(h)), "s": int(round(sat * 1000)), "v": int(round(val * 1000))}
    if args.bright is not None:
        if schema is not None and not (schema.get("bright") or schema.get("colour")):
            raise SystemExit(f"{dev['name']} has no brightness or colour DP.")
        profile["brightness_pct"] = _clamp_pct(args.bright)
    if args.temp is not None:
        if schema is not None and not schema.get("temp"):
            raise SystemExit(f"{dev['name']} has no colour-temperature DP.")
        profile["temperature_pct"] = _clamp_pct(args.temp)
    raw_entries = _raw_entries_from_specs(dev, args.raw) if args.raw else []
    if raw_entries:
        profile["raw"] = raw_entries
    if not any(key in profile for key in ("power", "mode", "colour", "brightness_pct", "temperature_pct", "raw")):
        raise SystemExit("Nothing to save. Pass at least one of --power, --mode, --color, --bright, --temp, --raw.")
    profiles = _profiles(config)
    existed = args.name in profiles
    profiles[args.name] = profile
    save_config(config)
    print(f"{'Updated' if existed else 'Saved'} profile '{args.name}': {profile_summary(profile)}")
    return 0


def _apply_profile_live(config: dict[str, Any], dev: dict[str, Any], name: str, profile: dict[str, Any]) -> int:
    tty, result, version = resolve_and_connect(config, dev)
    applied, notes = apply_profile(dev, profile, tty, result)
    if not applied:
        raise SystemExit(f"Profile '{name}' has nothing applicable for {dev['name']}.\n  " + "\n  ".join(notes))
    time.sleep(0.4)
    after = tty.status()
    print(f"Applied profile '{name}' to {dev['name']}: " + ", ".join(applied))
    for note in notes:
        print("  note: " + note)
    if isinstance(after, dict) and "dps" in after:
        for line in decode_status(dev, after.get("dps") or {}):
            print("  " + line)
    return 0


def cmd_profile_apply(args: argparse.Namespace) -> int:
    config = load_config()
    name, profile = _profile_lookup(config, args.name)
    if profile.get("kind") == "ambilight":
        dev = _device_for_profile(config, profile, args.device)
        return _run_ambilight_profile(config, dev, profile, verbose=False)
    dev = find_device(config, args.device)
    return _apply_profile_live(config, dev, name, profile)


RANDOM_BASE_HUES = [0, 20, 40, 120, 180, 210, 240, 280, 320]


def generate_random_profile(dev: dict[str, Any], name: str) -> dict[str, Any]:
    """Create a random preset that is valid for this device's schema and DP value formats."""
    schema = find_dps(dev)
    rng = random.SystemRandom()
    modes = list(schema.get("modes") or [])
    has_colour = schema.get("colour") is not None
    has_bright = schema.get("bright") is not None
    has_temp = schema.get("temp") is not None

    controllable: list[str] = []
    if has_colour and ("colour" in modes or not modes):
        controllable.append("colour")
    if (has_temp or has_bright) and ("white" in modes or not modes):
        controllable.append("white")

    if controllable:
        want_mode: str | None = rng.choice(controllable)
    elif has_colour:
        want_mode = "colour" if ("colour" in modes or not modes) else None
    elif modes:
        want_mode = rng.choice(modes)
    else:
        want_mode = None

    profile: dict[str, Any] = {
        "name": name,
        "updatedAt": int(time.time()),
        "savedFrom": {"id": dev["id"], "name": dev["name"], "productId": dev.get("productId") or ""},
    }
    if schema.get("switch"):
        profile["power"] = True

    def add_colour() -> None:
        base = rng.choice(RANDOM_BASE_HUES)
        hue = (base + rng.randint(-15, 15)) % 360
        sat = rng.randint(65, 100) * 10
        level = rng.randint(30, 95) * 10
        profile["colour"] = {"h": hue, "s": sat, "v": level}
        if has_bright:
            profile["brightness_pct"] = rng.randint(20, 100)

    if want_mode == "colour" and has_colour:
        add_colour()
    elif want_mode == "white" and (has_temp or has_bright):
        if has_temp:
            profile["temperature_pct"] = rng.randint(10, 100)
        if has_bright:
            profile["brightness_pct"] = rng.randint(20, 100)
    elif has_colour:
        # No colour mode in schema/mode list, but a colour DP exists.
        add_colour()
        want_mode = None
    elif has_temp or has_bright:
        if has_temp:
            profile["temperature_pct"] = rng.randint(10, 100)
        if has_bright:
            profile["brightness_pct"] = rng.randint(20, 100)
    # else: only power / work_mode are controllable; random mode alone is still a viable preset.

    if want_mode is not None and want_mode in modes:
        profile["mode"] = want_mode
    if not any(key in profile for key in ("power", "mode", "colour", "brightness_pct", "temperature_pct")):
        raise SystemExit(f"{dev['name']} exposes no controllable light fields for a random preset.")
    return profile


def profile_is_applicable(dev: dict[str, Any], profile: dict[str, Any]) -> bool:
    if profile.get("kind") == "ambilight":
        return False  # dynamic screen-reactive preset, not a static colour snapshot
    schema = find_dps(dev)
    modes = schema.get("modes") or []
    if "power" in profile and schema.get("switch"):
        return True
    if profile.get("mode") in modes and schema.get("mode"):
        return True
    if isinstance(profile.get("colour"), dict) and schema.get("colour"):
        return True
    if profile.get("brightness_pct") is not None and (schema.get("bright") or schema.get("colour")):
        return True
    if profile.get("temperature_pct") is not None and schema.get("temp"):
        return True
    points = dev.get("dataPoints") or []
    for entry in profile.get("raw") or []:
        if not isinstance(entry, dict):
            continue
        code = str(entry.get("code", ""))
        if code and any(p.get("code") == code and p.get("mode") in ("rw", "wr") for p in points):
            return True
        same_model = not entry.get("productId") or entry.get("productId") == dev.get("productId")
        if same_model and entry.get("id") and any(str(p.get("id")) == str(entry.get("id")) and p.get("mode") in ("rw", "wr") for p in points):
            return True
    return False


def _next_random_name(profiles: dict[str, Any]) -> str:
    existing = {str(key).lower() for key in profiles}
    n = 1
    while f"random {n}" in existing:
        n += 1
    return f"Random {n}"


def cmd_profile_random(args: argparse.Namespace) -> int:
    config = load_config()
    dev = find_device(config, args.device)
    profiles = _profiles(config)
    name = (args.name or "").strip() or _next_random_name(profiles)
    profile = generate_random_profile(dev, name)
    if args.preview:
        print(json.dumps(profile, indent=2, ensure_ascii=False))
        return 0
    existed = name in profiles
    profiles[name] = profile
    save_config(config)
    print(f"{'Updated' if existed else 'Created'} random profile '{name}' for {dev['name']}: {profile_summary(profile)}")
    return 0


def cmd_profile_apply_random(args: argparse.Namespace) -> int:
    config = load_config()
    dev = find_device(config, args.device or getattr(args, "device_opt", None))
    profiles = _profiles(config)
    candidates = [name for name, profile in profiles.items() if isinstance(profile, dict) and profile_is_applicable(dev, profile)]
    if not candidates:
        raise SystemExit("No saved preset is applicable to this device. Create one with: re-lsc profile save <name> / re-lsc profile random")
    meta = config.get("meta") if isinstance(config.get("meta"), dict) else {}
    last = meta.get("last_random_profile")
    rng = random.SystemRandom()
    if len(candidates) > 1 and last in candidates:
        # Avoid applying the same randomly picked preset twice in a row.
        candidates.remove(last)
    chosen = rng.choice(sorted(candidates))
    rc = _apply_profile_live(config, dev, chosen, profiles[chosen])
    meta["last_random_profile"] = chosen
    config["meta"] = meta
    save_config(config)
    return rc


def cmd_profile_list(args: argparse.Namespace) -> int:
    config = load_config()
    profiles = _profiles(config)
    if args.json:
        print(json.dumps(profiles, indent=2, ensure_ascii=False))
        return 0
    startup = (config.get("startup") or {}).get("preset")
    _print_profiles(profiles, startup)
    return 0


def cmd_profile_show(args: argparse.Namespace) -> int:
    config = load_config()
    name, profile = _profile_lookup(config, args.name)
    print(json.dumps(profile, indent=2, ensure_ascii=False))
    return 0


def cmd_profile_delete(args: argparse.Namespace) -> int:
    config = load_config()
    name, _ = _profile_lookup(config, args.name)
    del _profiles(config)[name]
    was_startup = False
    startup = config.get("startup") if isinstance(config.get("startup"), dict) else {}
    if str(startup.get("preset", "")).lower() == name.lower():
        startup.pop("preset", None)
        config["startup"] = startup
        was_startup = True
    save_config(config)
    print(f"Deleted profile '{name}'.")
    if was_startup:
        print("  It was the startup default; set another one with: re-lsc profile startup <name>")
    return 0


def cmd_profile_export(args: argparse.Namespace) -> int:
    config = load_config()
    path = Path(args.file).expanduser()
    payload = {"format": "relsc-profiles", "version": 1, "exportedAt": int(time.time()), "profiles": _profiles(config)}
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(payload, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"Exported {len(_profiles(config))} profile(s) to {path}")
    return 0


def cmd_profile_import(args: argparse.Namespace) -> int:
    config = load_config()
    path = Path(args.file).expanduser()
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except Exception as exc:
        raise SystemExit(f"Cannot read {path}: {exc}")
    if isinstance(raw, dict) and isinstance(raw.get("profiles"), dict):
        incoming = raw["profiles"]
    elif isinstance(raw, dict) and all(isinstance(v, dict) for v in raw.values()):
        incoming = raw
    else:
        raise SystemExit(f"{path} is not a relsc-profiles export")
    incoming = {str(k): v for k, v in incoming.items() if isinstance(v, dict)}
    if not incoming:
        print("No profiles found in file.")
        return 0
    profiles = _profiles(config)
    updated = sum(1 for k in incoming if k in profiles)
    profiles.update(incoming)
    save_config(config)
    print(f"Imported {len(incoming)} profile(s) ({updated} overwritten): {', '.join(sorted(incoming, key=str.lower))}")
    return 0


def cmd_bright(args: argparse.Namespace) -> int:
    config = load_config()
    dev = find_device(config, args.device)
    tty, result, version = resolve_and_connect(config, dev)
    schema = find_dps(dev)
    dp = schema["bright"]
    pct = max(0, min(100, args.percent))
    if dp:
        raw = scale_to_raw(pct, *schema["bright_range"])
        push_dp(tty, dp["id"], raw)
        print(f"{dev['name']}: brightness {pct}% → DP {dp['id']}={raw}")
        return 0
    # Colour-only lights (e.g. Monitor Strip) have no brightness DP; scale the colour value (HSV V) instead.
    cdp = schema["colour"]
    if not cdp:
        raise SystemExit(f"{dev['name']} has no known brightness or colour data point.")
    current = (result.get("dps") or {}).get(str(cdp["id"]))
    fmt = infer_colour_format(cdp, current)
    payload = scale_colour_value(current, pct, fmt)
    if schema["mode"] and "colour" in schema["modes"]:
        push_dp(tty, schema["mode"]["id"], "colour")
    push_dp(tty, cdp["id"], payload)
    print(f"{dev['name']}: no brightness DP; colour-mode level {pct}% → mode=colour, DP {cdp['id']}={payload}")
    return 0


def cmd_temp(args: argparse.Namespace) -> int:
    config = load_config()
    dev = find_device(config, args.device)
    tty, result, version = resolve_and_connect(config, dev)
    schema = find_dps(dev)
    dp = schema["temp"]
    if not dp:
        raise SystemExit(f"{dev['name']} has no known colour-temperature data point.")
    if schema["mode"] and "white" in schema["modes"]:
        push_dp(tty, schema["mode"]["id"], "white")
    raw = scale_to_raw(args.percent, *schema["temp_range"])
    push_dp(tty, dp["id"], raw)
    print(f"{dev['name']}: colour temperature {max(0, min(100, args.percent))}% cool → DP {dp['id']}={raw} (0=warm, 100=cool)")
    return 0


def cmd_color(args: argparse.Namespace) -> int:
    config = load_config()
    dev = find_device(config, args.device)
    tty, result, version = resolve_and_connect(config, dev)
    schema = find_dps(dev)
    dp = schema["colour"]
    if not dp:
        raise SystemExit(f"{dev['name']} has no known colour data point.")
    current_colour = (result.get("dps") or {}).get(str(dp["id"]))
    fmt = infer_colour_format(dp, current_colour)
    try:
        payload = parse_color(args.color, fmt)
    except ValueError as exc:
        raise SystemExit(str(exc))
    if schema["mode"] and "colour" in schema["modes"]:
        push_dp(tty, schema["mode"]["id"], "colour")
    push_dp(tty, dp["id"], payload)
    print(f"{dev['name']}: colour → DP {dp['id']}={payload}")
    return 0


def cmd_raw(args: argparse.Namespace) -> int:
    config = load_config()
    dev = find_device(config, args.device)
    rest = list(args.rest)
    if args.code:
        if len(rest) != 1:
            raise SystemExit("usage: re-lsc raw DEVICE --code CODE VALUE")
        dp_id, raw_value = None, rest[0]
        match = next((p for p in dev.get("dataPoints") or [] if p.get("code") == args.code), None)
        if not match:
            raise SystemExit(f"{dev['name']} has no data point with code '{args.code}'")
        dp_id = match["id"]
        point = match
    else:
        if len(rest) != 2:
            raise SystemExit("usage: re-lsc raw DEVICE DP VALUE   (or: re-lsc raw DEVICE --code CODE VALUE)")
        dp_id, raw_value = rest
        point = next((p for p in dev.get("dataPoints") or [] if p.get("id") == str(dp_id)), None)
    value = parse_raw_value(raw_value)
    # Tuya "string" DPs whose property type is json (colour_data, scene_data) take a JSON *string*, not an object.
    if point and point.get("schemaType") == "string" and isinstance(value, (dict, list)):
        value = json.dumps(value, separators=(",", ":"))
    tty, result, version = resolve_and_connect(config, dev)
    push_dp(tty, str(dp_id), value)
    print(f"{dev['name']}: DP {dp_id} ← {value!r}")
    return 0


# ----------------------------------------------------------------------------------------------------------------------
# Wayland ambilight (KDE/KWin ScreenShot2 -> LAN lightstrip) and startup loading
# ----------------------------------------------------------------------------------------------------------------------
AUTOSTART_FILE = Path(os.environ.get("XDG_CONFIG_HOME", str(Path.home() / ".config"))) / "autostart" / "re-lsc.desktop"
AMBI_RUNTIME_DIR = Path(os.environ.get("XDG_RUNTIME_DIR", "/tmp"))
AMBI_LOCK_FILE = AMBI_RUNTIME_DIR / "re-lsc-ambilight.lock"
AMBI_PID_FILE = AMBI_RUNTIME_DIR / "re-lsc-ambilight.pid"
AMBI_KEYS = (
    "screen", "mode", "fps", "smoothing", "brightness_smoothing", "gamma",
    "min_brightness_pct", "max_brightness_pct", "saturation", "edge_percent",
    "sample_cols", "sample_rows",
)


def _load_ambilight_module():
    try:
        import ambilight  # noqa: F401  (linux/ambilight.py next to this file)
        return ambilight
    except ImportError as exc:
        raise SystemExit(
            "Ambilight dependencies are missing (need python-dbus and numpy for Wayland capture). "
            f"Use the project's .venv via ./re-lsc. Details: {exc}"
        )


def autostart_installed() -> bool:
    return AUTOSTART_FILE.exists()


def install_autostart() -> Path:
    wrapper = Path(__file__).resolve().with_name("relsc-startup.sh")
    if not wrapper.exists():
        raise SystemExit(f"Autostart wrapper missing: {wrapper}")
    try:
        os.chmod(wrapper, 0o755)
    except OSError:
        pass
    AUTOSTART_FILE.parent.mkdir(parents=True, exist_ok=True)
    content = (
        "[Desktop Entry]\n"
        "Type=Application\n"
        "Name=RE-LSC Startup\n"
        "Comment=Load the RE-LSC startup preset (Ambilight screen-reactive lightstrip)\n"
        f"Exec={wrapper}\n"
        "Terminal=false\n"
        "NoDisplay=true\n"
        "X-GNOME-Autostart-enabled=true\n"
        "X-KDE-autostart-after=panel\n"
    )
    AUTOSTART_FILE.write_text(content, encoding="utf-8")
    return AUTOSTART_FILE


def remove_autostart() -> bool:
    try:
        AUTOSTART_FILE.unlink()
        return True
    except FileNotFoundError:
        return False


def cmd_autostart(args: argparse.Namespace) -> int:
    action = args.action or "status"
    if action == "install":
        path = install_autostart()
        startup_name = (load_config().get("startup") or {}).get("preset") or "(none)"
        print(f"Installed XDG autostart entry: {path}")
        print(f"At login it runs `re-lsc startup` (current startup preset: {startup_name}).")
        return 0
    if action == "remove":
        removed = remove_autostart()
        print("Removed XDG autostart entry." if removed else "No XDG autostart entry was installed.")
        return 0
    config = load_config()
    startup_name = (config.get("startup") or {}).get("preset")
    print(f"Autostart: {'installed' if autostart_installed() else 'not installed'} ({AUTOSTART_FILE})")
    print(f"Startup preset: {startup_name or '(none)'}")
    profiles = _profiles(config)
    if startup_name and isinstance(profiles.get(startup_name), dict):
        print(f"  {profile_summary(profiles[startup_name])}")
    print(f"Running now: {'yes' if _ambilight_pid() else 'no'} (pid file {AMBI_PID_FILE})")
    return 0


def _ambilight_pid() -> int | None:
    try:
        pid = int(AMBI_PID_FILE.read_text(encoding="utf-8").strip())
        os.kill(pid, 0)
        return pid
    except Exception:
        return None


def _acquire_ambilight_lock() -> int:
    AMBI_RUNTIME_DIR.mkdir(parents=True, exist_ok=True)
    fd = os.open(str(AMBI_LOCK_FILE), os.O_CREAT | os.O_RDWR, 0o600)
    try:
        fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError:
        os.close(fd)
        pid = _ambilight_pid()
        raise SystemExit("Ambilight is already running" + (f" (pid {pid})" if pid else "") + ". Stop it with: re-lsc ambilight --stop")
    os.ftruncate(fd, 0)
    os.write(fd, str(os.getpid()).encode("ascii"))
    try:
        AMBI_PID_FILE.write_text(str(os.getpid()), encoding="utf-8")
    except OSError:
        pass
    return fd


def _release_ambilight_lock(fd: int) -> None:
    try:
        if AMBI_PID_FILE.exists() and AMBI_PID_FILE.read_text(encoding="utf-8").strip() == str(os.getpid()):
            AMBI_PID_FILE.unlink()
    except OSError:
        pass
    try:
        fcntl.flock(fd, fcntl.LOCK_UN)
    except OSError:
        pass
    try:
        os.close(fd)
    except OSError:
        pass


def _stop_ambilight() -> int:
    pid = _ambilight_pid()
    if not pid:
        try:
            AMBI_PID_FILE.unlink()
        except OSError:
            pass
        print("Ambilight is not running.")
        return 0
    print(f"Stopping ambilight (pid {pid})…")
    try:
        os.kill(pid, signal.SIGTERM)
    except OSError as exc:
        print(f"Could not signal pid {pid}: {exc}")
        return 1
    deadline = time.monotonic() + 7.0
    while time.monotonic() < deadline:
        if _ambilight_pid() != pid:
            print("Ambilight stopped.")
            return 0
        time.sleep(0.1)
    print(f"Ambilight (pid {pid}) did not stop within 7s.")
    return 1


def _device_for_profile(config: dict[str, Any], profile: dict[str, Any] | None, override: str | None = None) -> dict[str, Any]:
    if override:
        return find_device(config, override)
    if profile:
        info = profile.get("device") or profile.get("savedFrom") or {}
        for selector in (info.get("id"), info.get("name")):
            if selector:
                try:
                    return find_device(config, str(selector))
                except SystemExit:
                    pass
    return find_device(config, None)


def _persistent_device(dev: dict[str, Any], version: str) -> Any:
    if tinytuya is None:
        raise SystemExit("tinytuya is not installed. Run: pip install -r linux/requirements.txt")
    tty = tinytuya.Device(
        dev_id=dev["id"],
        address=dev["ip"],
        local_key=dev["localKey"],
        version=float(version),
        connection_timeout=4,
        connection_retry_limit=2,
        connection_retry_delay=1,
        persist=True,
    )
    tty.set_socketPersistent(True)
    tty.set_socketNODELAY(True)
    tty.set_socketTimeout(2)
    tty.set_socketRetryLimit(2)
    tty.set_socketRetryDelay(1)
    return tty


def _drain_socket(tty: Any, budget: float = 0.04) -> tuple[int, str | None]:
    """Consume any pending frames without blocking, so a persistent Tuya connection does not build a backlog."""
    drained = 0
    end = time.monotonic() + max(0.0, budget)
    while time.monotonic() < end:
        sock = getattr(tty, "socket", None)
        if sock is None:
            break
        try:
            ready, _, _ = select.select([sock], [], [], 0)
        except Exception:
            break
        if not ready:
            break
        try:
            msg = tty.receive()
        except Exception as exc:
            return drained, str(exc)
        if isinstance(msg, dict) and msg.get("Error"):
            return drained, f"{msg.get('Error')} {msg.get('Err', '')}".strip()
        drained += 1
    return drained, None


def _ambilight_fmt(config: dict[str, Any], dev: dict[str, Any], args: argparse.Namespace) -> Any:
    """Resolve an AmbilightConfig from built-in defaults, an optional preset, and explicit CLI overrides."""
    ambi = _load_ambilight_module()
    base = ambi.AmbilightConfig.from_preset({})
    profiles = _profiles(config)
    base_profile: dict[str, Any] | None = None
    base_name: str | None = None
    if args.preset:
        base_name, base_profile = _profile_lookup(config, args.preset)
        if base_profile.get("kind") != "ambilight":
            raise SystemExit(f"Preset '{base_name}' is not an ambilight preset (kind=ambilight).")
    elif args.save_preset is not None:
        candidate = (args.save_preset or "Ambilight").strip() or "Ambilight"
        existing = profiles.get(candidate)
        if isinstance(existing, dict) and existing.get("kind") == "ambilight":
            base_name, base_profile = candidate, existing
    else:
        startup = (config.get("startup") or {}).get("preset")
        existing = profiles.get(startup) if startup else None
        if isinstance(existing, dict) and existing.get("kind") == "ambilight":
            base_name, base_profile = str(startup), existing
    if base_profile:
        base = ambi.AmbilightConfig.from_preset(base_profile)
    overrides = {key: getattr(args, key) for key in AMBI_KEYS if getattr(args, key, None) is not None}
    cfg = ambi.AmbilightConfig.from_preset(overrides, base=base).normalised() if overrides else base.normalised()
    return cfg, base_profile, base_name


def _run_ambilight_profile(
    config: dict[str, Any],
    dev: dict[str, Any],
    profile: dict[str, Any],
    *,
    name: str | None = None,
    duration: float | None = None,
    dry_run: bool = False,
    verbose: bool = False,
    no_restore: bool = False,
) -> int:
    ambi = _load_ambilight_module()
    cfg = ambi.AmbilightConfig.from_preset(profile).normalised()
    return run_ambilight(dev, config, cfg, name=name or profile.get("name"), duration=duration, dry_run=dry_run, verbose=verbose, no_restore=no_restore)


def run_ambilight(
    dev: dict[str, Any],
    config: dict[str, Any],
    cfg: Any,
    *,
    name: str | None = None,
    duration: float | None = None,
    dry_run: bool = False,
    verbose: bool = False,
    no_restore: bool = False,
) -> int:
    ambi = _load_ambilight_module()
    cfg = cfg.normalised()
    schema = find_dps(dev)
    colour_dp = schema.get("colour")
    if not colour_dp:
        raise SystemExit(f"{dev['name']} has no colour DP; ambilight needs an RGB-capable light.")

    lock_fd: int | None = None
    if not dry_run:
        lock_fd = _acquire_ambilight_lock()

    stop_flag = {"stop": False}

    def _handle_signal(signum, frame):  # noqa: ANN001
        stop_flag["stop"] = True

    old_handlers: dict[int, Any] = {}
    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            old_handlers[sig] = signal.signal(sig, _handle_signal)
        except (ValueError, OSError):
            pass

    capturer = None
    tty = None
    version: str | None = None
    fmt = "hex12"
    original: dict[str, Any] = {"power": None, "mode": None, "colour": None}
    sw = schema.get("switch")
    md = schema.get("mode")

    start = time.monotonic()
    last_color = None
    last_frame = None
    last_payload: str | None = None
    frames = sent = skipped = send_errors = 0
    cap_ms_sum = 0.0
    send_ms_sum = 0.0
    last_error_log = 0.0
    last_heartbeat = start
    next_frame = start
    analyzer = ambi.FrameAnalyzer(cfg)

    try:
        if not dry_run:
            tty, result0, version = resolve_and_connect(config, dev)
            try:
                tty.close()
            except Exception:
                pass
            dps0 = result0.get("dps") or {}
            original = {
                "power": dps0.get(str(sw["id"])) if sw else None,
                "mode": dps0.get(str(md["id"])) if md else None,
                "colour": dps0.get(str(colour_dp["id"])),
            }
            fmt = infer_colour_format(colour_dp, original.get("colour"))
            tty = _persistent_device(dev, version)
            # Switch the strip to colour mode and power it on before the first frame.
            if sw and original.get("power") is False:
                try:
                    tty.set_value(str(sw["id"]), True, nowait=True)
                    time.sleep(0.05)
                    _drain_socket(tty, 0.05)
                    print(f"{dev['name']}: power-on signal sent (DP {sw['id']})", flush=True)
                except Exception as exc:
                    print(f"Warning: could not turn light on: {exc}", flush=True)
            if md and "colour" in schema.get("modes", []) and str(original.get("mode")) != "colour":
                try:
                    tty.set_value(str(md["id"]), "colour", nowait=True)
                    time.sleep(0.05)
                    _drain_socket(tty, 0.05)
                except Exception as exc:
                    print(f"Warning: could not set colour mode: {exc}", flush=True)

        capturer = ambi.WaylandCapturer(cfg.screen)
        mode_label = "DRY RUN (no light writes)" if dry_run else f"{dev['name']} ({dev['id']}) at {dev.get('ip')} · Tuya {version}"
        print(f"Ambilight{' preset ' + repr(name) if name else ''} → {mode_label}", flush=True)
        print(
            f"Screen: {capturer.screen} (requested {cfg.screen}) · sampling={cfg.mode} · target={cfg.fps:g} fps · "
            f"format={fmt if not dry_run else 'n/a'} · smoothing={cfg.smoothing:g}/{cfg.brightness_smoothing:g} · "
            f"gamma={cfg.gamma:g} · brightness={cfg.min_brightness_pct:g}-{cfg.max_brightness_pct:g}% · "
            f"saturation×{cfg.saturation:g}",
            flush=True,
        )
        if no_restore:
            print("Previous light state will NOT be restored on exit.", flush=True)

        while not stop_flag["stop"]:
            now = time.monotonic()
            if duration is not None and now - start >= duration:
                break
            if now < next_frame:
                time.sleep(min(next_frame - now, 0.05))
                continue
            interval = 1.0 / cfg.fps

            try:
                frame = capturer.capture()
            except Exception as exc:
                now = time.monotonic()
                if now - last_error_log > 5.0:
                    print(f"[{now - start:7.1f}s] screen capture error: {exc}", flush=True)
                    last_error_log = now
                time.sleep(min(0.4, interval))
                next_frame = time.monotonic() + interval
                continue

            frames += 1
            cap_ms_sum += frame.capture_ms
            color = analyzer.process(frame.rgb)
            payload = encode_colour(color.h_deg, color.s_norm, color.v_norm, fmt)
            last_color = color
            last_frame = frame

            if dry_run:
                if verbose:
                    print(
                        f"[{time.monotonic() - start:7.2f}s] screen={frame.screen} avg={color.hex_rgb()} "
                        f"h={color.h_deg:5.1f}° s={color.s_norm * 100:5.1f}% bright={color.brightness_pct:5.1f}% "
                        f"luma={color.luma:.3f} capture={frame.capture_ms:.1f}ms",
                        flush=True,
                    )
            elif payload != last_payload:
                try:
                    t0 = time.perf_counter()
                    rsp = tty.set_value(str(colour_dp["id"]), payload, nowait=True)
                    send_ms = (time.perf_counter() - t0) * 1000.0
                    if isinstance(rsp, dict) and rsp.get("Error"):
                        raise RuntimeError(f"{rsp.get('Error')} {rsp.get('Err', '')}".strip())
                    _, drain_err = _drain_socket(tty, 0.03)
                    if drain_err:
                        raise RuntimeError(drain_err)
                    sent += 1
                    send_ms_sum += send_ms
                    last_payload = payload
                    if verbose:
                        print(
                            f"[{time.monotonic() - start:7.2f}s] screen={frame.screen} avg={color.hex_rgb()} "
                            f"h={color.h_deg:5.1f}° s={color.s_norm * 100:5.1f}% bright={color.brightness_pct:5.1f}% "
                            f"luma={color.luma:.3f} → dp{colour_dp['id']}={payload} capture={frame.capture_ms:.1f}ms "
                            f"send={send_ms:.1f}ms sent={sent}",
                            flush=True,
                        )
                except Exception as exc:
                    send_errors += 1
                    now = time.monotonic()
                    print(f"[{now - start:7.1f}s] light send error: {exc} — reconnecting…", flush=True)
                    try:
                        tty.close()
                    except Exception:
                        pass
                    try:
                        time.sleep(1.5)
                        retry_tty, _, retry_version = resolve_and_connect(config, dev)
                        try:
                            retry_tty.close()
                        except Exception:
                            pass
                        version = retry_version
                        tty = _persistent_device(dev, version)
                        if md and "colour" in schema.get("modes", []):
                            tty.set_value(str(md["id"]), "colour", nowait=True)
                            time.sleep(0.05)
                            _drain_socket(tty, 0.05)
                        last_payload = None
                        print("  light connection restored.", flush=True)
                    except BaseException as retry_exc:
                        if isinstance(retry_exc, (KeyboardInterrupt, SystemExit)) and not isinstance(retry_exc, SystemExit):
                            raise
                        print(f"  reconnect failed: {retry_exc}", flush=True)
            else:
                skipped += 1

            now2 = time.monotonic()
            if not verbose and now2 - last_heartbeat >= 60.0:
                last_heartbeat = now2
                if last_color is not None:
                    print(
                        f"[{now2 - start:7.1f}s] heartbeat: frames={frames} sent={sent} avg={last_color.hex_rgb()} "
                        f"bright={last_color.brightness_pct:.0f}%",
                        flush=True,
                    )
            next_frame += interval
            if next_frame < now2:
                next_frame = now2 + 0.002

    finally:
        try:
            if capturer is not None:
                capturer.close()
        except Exception:
            pass
        if not dry_run and tty is not None:
            try:
                tty.close()
            except Exception:
                pass
            if not no_restore and version and any(v is not None for v in original.values()):
                try:
                    rdev = make_device(dev, version)
                    if original.get("colour") is not None:
                        rdev.set_value(str(colour_dp["id"]), original["colour"])
                    if md and original.get("mode") is not None:
                        rdev.set_value(str(md["id"]), original["mode"])
                    if sw and original.get("power") is not None:
                        rdev.set_value(str(sw["id"]), bool(original["power"]))
                    rdev.close()
                    print(
                        f"Restored previous light state (colour={original.get('colour')}, "
                        f"mode={original.get('mode')}, power={original.get('power')}).",
                        flush=True,
                    )
                except Exception as exc:
                    print(f"Could not restore previous light state: {exc}", flush=True)
        elapsed = max(0.0001, time.monotonic() - start)
        if last_color is not None:
            print(
                f"Ambilight stopped after {elapsed:.1f}s: frames={frames} sent={sent} skipped={skipped} "
                f"errors={send_errors} avg_capture={cap_ms_sum / max(1, frames):.1f}ms "
                f"avg_send={send_ms_sum / max(1, sent):.1f}ms final={last_color.hex_rgb()} "
                f"h={last_color.h_deg:.0f}° s={last_color.s_norm * 100:.0f}% bright={last_color.brightness_pct:.0f}%",
                flush=True,
            )
        else:
            print(f"Ambilight stopped after {elapsed:.1f}s: no frames processed", flush=True)
        for sig, handler in old_handlers.items():
            try:
                signal.signal(sig, handler)
            except Exception:
                pass
        if lock_fd is not None:
            _release_ambilight_lock(lock_fd)
    return 0


def cmd_ambilight(args: argparse.Namespace) -> int:
    if getattr(args, "stop", False):
        return _stop_ambilight()
    config = load_config()
    cfg, base_profile, base_name = _ambilight_fmt(config, dev=None, args=args)  # type: ignore[arg-type]
    dev = _device_for_profile(config, base_profile, args.device)
    if args.save_preset is not None:
        name = (args.save_preset or "Ambilight").strip() or "Ambilight"
        profiles = _profiles(config)
        profile = {
            "name": name,
            "kind": "ambilight",
            "updatedAt": int(time.time()),
            "savedFrom": {"id": dev["id"], "name": dev["name"], "productId": dev.get("productId") or ""},
            "device": {"id": dev["id"], "name": dev["name"]},
            **cfg.to_preset_fields(),
        }
        profiles[name] = profile
        config["profiles"] = profiles
        startup = config.get("startup") if isinstance(config.get("startup"), dict) else {}
        startup["preset"] = name
        config["startup"] = startup
        save_config(config)
        path = install_autostart()
        print(f"Saved ambilight preset '{name}': {profile_summary(profile)}")
        print(f"Startup default: {name}")
        print(f"XDG autostart installed: {path}")
        print(f"Run now: ./re-lsc startup    (or: ./re-lsc ambilight --preset '{name}')")
        return 0
    return run_ambilight(
        dev,
        config,
        cfg,
        name=base_name,
        duration=args.duration,
        dry_run=args.dry_run,
        verbose=args.verbose,
        no_restore=args.no_restore,
    )


def _startup_target(config: dict[str, Any], args: argparse.Namespace) -> tuple[str, dict[str, Any], dict[str, Any]]:
    startup = config.get("startup") if isinstance(config.get("startup"), dict) else {}
    name = getattr(args, "preset", None) or startup.get("preset")
    if not name:
        raise SystemExit(
            "No startup preset configured. Create an ambilight preset with:\n"
            "  ./re-lsc ambilight --save-preset Ambilight"
        )
    name, profile = _profile_lookup(config, str(name))
    dev = _device_for_profile(config, profile, getattr(args, "device", None))
    return name, profile, dev


def cmd_wake(args: argparse.Namespace) -> int:
    config = load_config()
    _name, _profile, dev = _startup_target(config, args)
    schema = find_dps(dev)
    dp = schema.get("switch")
    if not dp:
        print(f"{dev['name']}: no power data point; wake signal skipped.", flush=True)
        return 0
    tty, result, _version = resolve_and_connect(config, dev)
    was_on = bool((result.get("dps") or {}).get(str(dp["id"])))
    push_dp(tty, dp["id"], True)
    print(
        f"{dev['name']}: power-on signal sent (DP {dp['id']}; was {'on' if was_on else 'off'})",
        flush=True,
    )
    return 0


def cmd_startup(args: argparse.Namespace) -> int:
    config = load_config()
    name, profile, dev = _startup_target(config, args)
    if profile.get("kind") == "ambilight":
        return _run_ambilight_profile(config, dev, profile, name=name, verbose=getattr(args, "verbose", False))
    print(f"Applying startup preset '{name}' to {dev['name']}…", flush=True)
    return _apply_profile_live(config, dev, name, profile)


def cmd_profile_startup(args: argparse.Namespace) -> int:
    config = load_config()
    profiles = _profiles(config)
    startup = config.get("startup") if isinstance(config.get("startup"), dict) else {}
    if not args.name:
        current = startup.get("preset")
        print(f"Startup preset: {current or '(none)'}")
        if current and isinstance(profiles.get(current), dict):
            print(f"  {profile_summary(profiles[current])}")
        print(f"Autostart: {'installed' if autostart_installed() else 'not installed'} ({AUTOSTART_FILE})")
        return 0
    name, profile = _profile_lookup(config, args.name)
    startup["preset"] = name
    config["startup"] = startup
    save_config(config)
    path = install_autostart()
    print(f"Startup preset set to '{name}': {profile_summary(profile)}")
    print(f"XDG autostart installed: {path}")
    return 0


def interactive_loop(dev: dict[str, Any], config: dict[str, Any]) -> None:
    print(f"Interactive control for {dev['name']} ({dev['id']}). Type ? for help, q to quit.")
    cached: tuple[Any, dict[str, Any], str] | None = None

    def connect() -> tuple[Any, dict[str, Any], str]:
        nonlocal cached
        if cached is None:
            cached = resolve_and_connect(config, dev)
        return cached

    def show() -> bool:
        nonlocal cached
        try:
            tty, result, version = connect()
            result = tty.status()
            if not isinstance(result, dict) or "dps" not in result:
                raise RuntimeError(str(result))
            cached = (tty, result, version)
            print()
            print(f"{dev['name']} at {dev.get('ip')} · Tuya {version}")
            for line in decode_status(dev, result.get("dps") or {}):
                print("  " + line)
            return True
        except SystemExit as exc:
            print(exc, file=sys.stderr)
        except Exception as exc:
            print(f"Connection failed: {exc}", file=sys.stderr)
            cached = None
        return False

    show()
    while True:
        try:
            line = input("re-lsc> ").strip()
        except (EOFError, KeyboardInterrupt):
            print()
            return
        if not line:
            continue
        if line in ("q", "quit", "exit"):
            return
        if line in ("?", "help"):
            print("  s | status      refresh state\n  on | off | t    power\n  b <0-100>       brightness (colour-only lights dim via HSV level)\n  k <0-100>       colour temperature (0 warm, 100 cool)\n  c <colour>      #RRGGBB, rgb:R,G,B, hue,sat[,val%]\n  r <dp> <value>  raw data point\n  pl              list profiles\n  ps <name>       save current state as a profile\n  p <name>        apply a profile\n  pr              apply a random compatible saved profile\n  pn [name]       create + save a random viable preset\n  q               quit")
            continue
        parts = line.split(None, 2)
        op = parts[0].lower()
        if op in ("pl", "profiles", "profile-list"):
            _print_profiles(_profiles(config), (config.get('startup') or {}).get('preset'))
            continue
        if op in ("ps", "profile-save"):
            profile_name = line.split(None, 1)[1].strip() if len(parts) >= 2 else ""
            if not profile_name:
                print("usage: ps <name>", file=sys.stderr)
                continue
            try:
                tty, _, version = connect()
                fresh = tty.status()
                if not isinstance(fresh, dict) or "dps" not in fresh:
                    raise RuntimeError(str(fresh))
                snap = snapshot_profile(dev, fresh, profile_name)
                existed = profile_name in _profiles(config)
                _profiles(config)[profile_name] = snap
                save_config(config)
                cached = (tty, fresh, version)
                print(f"{'Updated' if existed else 'Saved'} profile '{profile_name}': {profile_summary(snap)}")
            except SystemExit as exc:
                print(exc, file=sys.stderr)
            except Exception as exc:
                print(f"Failed: {exc}", file=sys.stderr)
                cached = None
            continue
        if op in ("pr", "shuffle"):
            try:
                profiles = _profiles(config)
                candidates = [nm for nm, pr in profiles.items() if isinstance(pr, dict) and profile_is_applicable(dev, pr)]
                if not candidates:
                    raise SystemExit("No saved profile is applicable to this device.")
                meta = config.get("meta") if isinstance(config.get("meta"), dict) else {}
                last = meta.get("last_random_profile")
                if len(candidates) > 1 and last in candidates:
                    candidates.remove(last)
                chosen = random.SystemRandom().choice(sorted(candidates))
                tty, _, version = connect()
                fresh = tty.status()
                if not isinstance(fresh, dict) or "dps" not in fresh:
                    raise RuntimeError(str(fresh))
                applied, notes = apply_profile(dev, profiles[chosen], tty, fresh)
                if not applied:
                    raise SystemExit(f"Random profile '{chosen}' is not applicable: " + "; ".join(notes))
                time.sleep(0.4)
                after = tty.status()
                cached = (tty, after, version)
                meta["last_random_profile"] = chosen
                config["meta"] = meta
                save_config(config)
                print(f"Randomly applied profile '{chosen}': " + ", ".join(applied))
                for note in notes:
                    print("  note: " + note)
                for line2 in decode_status(dev, after.get("dps") or {}):
                    print("  " + line2)
            except SystemExit as exc:
                print(exc, file=sys.stderr)
            except Exception as exc:
                print(f"Failed: {exc}", file=sys.stderr)
                cached = None
            continue
        if op in ("pn", "random-new"):
            rand_name = line.split(None, 1)[1].strip() if len(parts) >= 2 else ""
            try:
                profiles = _profiles(config)
                if not rand_name:
                    rand_name = _next_random_name(profiles)
                prof = generate_random_profile(dev, rand_name)
                existed = rand_name in profiles
                profiles[rand_name] = prof
                save_config(config)
                print(f"{'Updated' if existed else 'Created'} random profile '{rand_name}': {profile_summary(prof)}")
            except SystemExit as exc:
                print(exc, file=sys.stderr)
            continue
        if op in ("p", "apply", "profile"):
            profile_name = line.split(None, 1)[1].strip() if len(parts) >= 2 else ""
            if not profile_name:
                print("usage: p <profile-name>", file=sys.stderr)
                continue
            try:
                tty, _, version = connect()
                fresh = tty.status()
                if not isinstance(fresh, dict) or "dps" not in fresh:
                    raise RuntimeError(str(fresh))
                _, prof = _profile_lookup(config, profile_name)
                applied, notes = apply_profile(dev, prof, tty, fresh)
                if not applied:
                    raise SystemExit(f"Profile '{profile_name}' has nothing applicable for {dev['name']}. " + "; ".join(notes))
                time.sleep(0.4)
                after = tty.status()
                cached = (tty, after, version)
                print(f"Applied profile '{profile_name}': " + ", ".join(applied))
                for note in notes:
                    print("  note: " + note)
                for line2 in decode_status(dev, after.get("dps") or {}):
                    print("  " + line2)
            except SystemExit as exc:
                print(exc, file=sys.stderr)
            except Exception as exc:
                print(f"Failed: {exc}", file=sys.stderr)
                cached = None
            continue
        try:
            tty, result, version = connect()
            schema = find_dps(dev)
            parts = line.split(None, 2)
            op = parts[0].lower()
            if op in ("s", "status"):
                cached = None
                show()
                continue
            if op in ("on", "off"):
                dp = schema["switch"]
                if not dp:
                    raise SystemExit("no power DP")
                push_dp(tty, dp["id"], op == "on")
            elif op in ("t", "toggle"):
                dp = schema["switch"]
                if not dp:
                    raise SystemExit("no power DP")
                current = bool((result.get("dps") or {}).get(str(dp["id"])))
                push_dp(tty, dp["id"], not current)
            elif op in ("b", "bright", "brightness"):
                if len(parts) < 2:
                    raise SystemExit("usage: b <0-100>")
                dp = schema["bright"]
                if dp:
                    push_dp(tty, dp["id"], scale_to_raw(float(parts[1]), *schema["bright_range"]))
                elif schema["colour"]:
                    cdp = schema["colour"]
                    current = (result.get("dps") or {}).get(str(cdp["id"]))
                    payload = scale_colour_value(current, float(parts[1]), infer_colour_format(cdp, current))
                    if schema["mode"] and "colour" in schema["modes"]:
                        push_dp(tty, schema["mode"]["id"], "colour")
                    push_dp(tty, cdp["id"], payload)
                else:
                    raise SystemExit("no brightness or colour DP")
            elif op in ("k", "temp", "ct"):
                dp = schema["temp"]
                if not dp:
                    raise SystemExit("no colour-temperature DP")
                if len(parts) < 2:
                    raise SystemExit("usage: k <0-100>")
                if schema["mode"] and "white" in schema["modes"]:
                    push_dp(tty, schema["mode"]["id"], "white")
                push_dp(tty, dp["id"], scale_to_raw(float(parts[1]), *schema["temp_range"]))
            elif op in ("c", "color", "colour"):
                dp = schema["colour"]
                if not dp:
                    raise SystemExit("no colour DP")
                if len(parts) < 2:
                    raise SystemExit("usage: c <#RRGGBB | rgb:R,G,B | hue,sat>")
                current_colour = (result.get("dps") or {}).get(str(dp["id"]))
                payload = parse_color(" ".join(parts[1:]), infer_colour_format(dp, current_colour))
                if schema["mode"] and "colour" in schema["modes"]:
                    push_dp(tty, schema["mode"]["id"], "colour")
                push_dp(tty, dp["id"], payload)
            elif op in ("r", "raw"):
                if len(parts) < 3:
                    raise SystemExit("usage: r <dp> <value>")
                push_dp(tty, parts[1], parse_raw_value(parts[2]))
            else:
                print("Unknown command. Type ? for help.")
                continue
            time.sleep(0.35)
            cached = (tty, tty.status(), version)
            for line2 in decode_status(dev, cached[1].get("dps") or {}):
                print("  " + line2)
        except SystemExit as exc:
            print(exc, file=sys.stderr)
        except Exception as exc:
            print(f"Failed: {exc}", file=sys.stderr)
            cached = None


def cmd_gui(args: argparse.Namespace) -> int:
    gui_entry = Path(__file__).resolve().with_name("re_lsc_gui.py")
    if not gui_entry.is_file():
        raise SystemExit(f"GUI entrypoint missing: {gui_entry}")
    cmd = [sys.executable, str(gui_entry)]
    if getattr(args, "theme", None):
        cmd += ["--theme", args.theme]
    if getattr(args, "page", None):
        cmd += ["--page", args.page]
    os.execv(sys.executable, cmd)


def cmd_ui(args: argparse.Namespace) -> int:
    config = load_config()
    devices = config.get("devices") or []
    if not devices:
        raise SystemExit("No devices configured. Export from the RE-LSC app and run `re-lsc import relsc-export.json`.")
    if args.device:
        dev = find_device(config, args.device)
    elif len(devices) == 1:
        dev = devices[0]
    else:
        for i, d in enumerate(devices, 1):
            print(f"{i}. {d['name']}  [{d['id']}]  {describe_kind(d)}")
        choice = input("Select device number: ").strip()
        if not choice.isdigit() or not (1 <= int(choice) <= len(devices)):
            raise SystemExit("Invalid selection.")
        dev = devices[int(choice) - 1]
    interactive_loop(dev, config)
    return 0


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        prog="re-lsc",
        description="Account-free local control for LSC Smart Connect (Tuya) lightbars and bulbs.",
        epilog="Typical flow: pair in the RE-LSC Android app → Devices → Export for Linux → adb pull → re-lsc import.",
    )
    sub = p.add_subparsers(dest="command", required=True)

    sp = sub.add_parser("import", help="import devices from the RE-LSC Android app export")
    sp.add_argument("file")
    sp.set_defaults(func=cmd_import)

    sp = sub.add_parser("list", aliases=["devices", "ls"], help="list configured devices")
    sp.add_argument("--json", action="store_true")
    sp.set_defaults(func=cmd_list)

    sp = sub.add_parser("pull", aliases=["adb-import"], help="adb pull the export from a USB-connected RE-LSC phone and import it")
    sp.add_argument("--serial", "-s", help="adb device serial (needed when more than one device is connected)")
    sp.add_argument("--remote", help=f"path on the phone (default {ANDROID_EXPORT_PATH})")
    sp.set_defaults(func=cmd_pull)

    sp = sub.add_parser("scan", help="listen for Tuya LAN broadcasts")
    sp.add_argument("--wait", type=int, default=12, help="seconds to listen (default 12)")
    sp.set_defaults(func=cmd_scan)

    sp = sub.add_parser("set", help="set a device's cached LAN IP / protocol version / name")
    sp.add_argument("device")
    sp.add_argument("--ip")
    sp.add_argument("--version", help="Tuya LAN protocol: 3.1, 3.3, 3.4 or 3.5")
    sp.add_argument("--name")
    sp.set_defaults(func=cmd_set)

    sp = sub.add_parser("status", help="read and decode the current light state")
    sp.add_argument("device", nargs="?")
    sp.add_argument("--json", action="store_true")
    sp.set_defaults(func=cmd_status)

    sp = sub.add_parser("on", help="turn a light on")
    sp.add_argument("device")
    sp.set_defaults(func=lambda a: cmd_power(a, True))
    sp = sub.add_parser("off", help="turn a light off")
    sp.add_argument("device")
    sp.set_defaults(func=lambda a: cmd_power(a, False))
    sp = sub.add_parser("toggle", help="toggle power")
    sp.add_argument("device")
    sp.set_defaults(func=cmd_toggle)

    sp = sub.add_parser("brightness", aliases=["bright", "b"], help="set brightness 0-100%%")
    sp.add_argument("device")
    sp.add_argument("percent", type=float)
    sp.set_defaults(func=cmd_bright)

    sp = sub.add_parser("temp", aliases=["ct", "temperature"], help="set colour temperature 0 (warm) to 100 (cool)")
    sp.add_argument("device")
    sp.add_argument("percent", type=float)
    sp.set_defaults(func=cmd_temp)

    sp = sub.add_parser("color", aliases=["colour", "c"], help="set colour: #RRGGBB, rgb:R,G,B, hue,sat, or a colour name")
    sp.add_argument("device")
    sp.add_argument("color", nargs="+")
    sp.set_defaults(func=lambda a: cmd_color(argparse.Namespace(device=a.device, color=" ".join(a.color))))

    sp = sub.add_parser("raw", help="write an arbitrary data point (ID or --code)")
    sp.add_argument("device")
    sp.add_argument("rest", nargs="+", metavar="DP VALUE | VALUE --code CODE", help="DP ID and value, or value with --code")
    sp.add_argument("--code", help="use a schema code (e.g. switch_led) instead of a numeric DP ID")
    sp.set_defaults(func=cmd_raw)

    sp = sub.add_parser("profile", aliases=["profiles", "preset", "presets"], help="save, inspect and apply custom light presets")
    prof = sp.add_subparsers(dest="profile_cmd", required=True)

    pp = prof.add_parser("save", help="snapshot the current live light state as a named profile")
    pp.add_argument("name")
    pp.add_argument("device", nargs="?")
    pp.set_defaults(func=cmd_profile_save)

    pp = prof.add_parser("define", aliases=["create", "add"], help="define a profile from explicit options (does not touch the light)")
    pp.add_argument("name")
    pp.add_argument("device", nargs="?", help="optional device used to validate fields / resolve raw DP codes")
    pp.add_argument("--power", choices=["on", "off"])
    pp.add_argument("--mode", help="work_mode, e.g. white / colour / scene")
    pp.add_argument("--color", "--colour", dest="color", nargs="+", help="#RRGGBB, rgb:R,G,B, hue,sat[,val%%] or colour name")
    pp.add_argument("--bright", type=float, help="brightness 0-100%%")
    pp.add_argument("--temp", type=float, help="colour temperature 0 (warm) to 100 (cool)")
    pp.add_argument("--raw", action="append", metavar="DP=VALUE", help="extra writable data point by ID or code (repeatable)")
    pp.set_defaults(func=cmd_profile_define)

    pp = prof.add_parser("apply", aliases=["load", "use"], help="apply a saved profile to a light")
    pp.add_argument("name")
    pp.add_argument("device", nargs="?")
    pp.set_defaults(func=cmd_profile_apply)

    pp = prof.add_parser("random", aliases=["new-random", "random-new"], help="create and save a random preset that is valid for a device")
    pp.add_argument("device", nargs="?", help="target device (optional with a single device)")
    pp.add_argument("-n", "--name", help="preset name (default: next free 'Random N')")
    pp.add_argument("--preview", action="store_true", help="print the generated preset without saving it")
    pp.set_defaults(func=cmd_profile_random)

    pp = prof.add_parser("apply-random", aliases=["random-apply", "shuffle"], help="apply one of the saved presets at random (only presets compatible with the target light)")
    pp.add_argument("device", nargs="?", help="target device (optional with a single device)")
    pp.add_argument("-d", "--device", dest="device_opt", help="target device (alternative to the positional device)")
    pp.set_defaults(func=cmd_profile_apply_random)

    pp = prof.add_parser("list", aliases=["ls"], help="list saved profiles")
    pp.add_argument("--json", action="store_true")
    pp.set_defaults(func=cmd_profile_list)

    pp = prof.add_parser("show", help="show one profile in JSON")
    pp.add_argument("name")
    pp.set_defaults(func=cmd_profile_show)

    pp = prof.add_parser("delete", aliases=["rm"], help="delete a saved profile")
    pp.add_argument("name")
    pp.set_defaults(func=cmd_profile_delete)

    pp = prof.add_parser("startup", help="show or set the preset loaded at PC startup (installs XDG autostart)")
    pp.add_argument("name", nargs="?", help="profile name to load at startup; omit to show the current default")
    pp.set_defaults(func=cmd_profile_startup)

    pp = prof.add_parser("export", help="write all profiles to a portable JSON file")
    pp.add_argument("file")
    pp.set_defaults(func=cmd_profile_export)

    pp = prof.add_parser("import", help="merge profiles from a JSON file")
    pp.add_argument("file")
    pp.set_defaults(func=cmd_profile_import)

    sp = sub.add_parser("ambilight", aliases=["ambi"], help="real-time screen-reactive ambilight for Wayland (KDE/KWin → LAN lightstrip)")
    sp.add_argument("device", nargs="?", help="target light (optional with one device; defaults to the startup preset's device)")
    sp.add_argument("--preset", help="run a saved ambilight preset")
    sp.add_argument("--save-preset", nargs="?", const="Ambilight", metavar="NAME", help="save options as an ambilight preset (default name: Ambilight), set it as startup default, install XDG autostart and exit")
    sp.add_argument("--screen", help="KWin output: primary (default), active, or output name such as DP-3")
    sp.add_argument("--mode", choices=["edges", "full", "center"], help="screen sampling: edges (default), full, center")
    sp.add_argument("--fps", type=float, help="target updates per second (default 10)")
    sp.add_argument("--smoothing", type=float, help="colour smoothing 0.02..1 (default 0.35; higher = faster)")
    sp.add_argument("--brightness-smoothing", dest="brightness_smoothing", type=float, help="brightness smoothing 0.02..1 (default 0.25)")
    sp.add_argument("--gamma", type=float, help="luminance→brightness gamma (default 0.7; lower = brighter dark scenes)")
    sp.add_argument("--min-brightness", dest="min_brightness_pct", type=float, help="light brightness %% for a black screen (default 0)")
    sp.add_argument("--max-brightness", dest="max_brightness_pct", type=float, help="light brightness %% for a white screen (default 85)")
    sp.add_argument("--saturation", type=float, help="saturation multiplier (default 1.25)")
    sp.add_argument("--edge-percent", dest="edge_percent", type=float, help="weighted border width for --mode edges (default 22)")
    sp.add_argument("--sample-cols", dest="sample_cols", type=int, help=argparse.SUPPRESS)
    sp.add_argument("--sample-rows", dest="sample_rows", type=int, help=argparse.SUPPRESS)
    sp.add_argument("--duration", type=float, help="stop after N seconds (default: run until stopped)")
    sp.add_argument("--dry-run", action="store_true", help="capture and compute colours without writing to the light")
    sp.add_argument("--verbose", action="store_true", help="print every frame/update")
    sp.add_argument("--no-restore", action="store_true", help="do not restore the previous light state when ambilight exits")
    sp.add_argument("--stop", action="store_true", help="stop the running ambilight process")
    sp.set_defaults(func=cmd_ambilight)

    sp = sub.add_parser("wake", help="send a power-on signal to the device configured for PC startup (used by XDG autostart)")
    sp.add_argument("device", nargs="?", help="override the target device")
    sp.add_argument("--preset", help="override the startup preset name")
    sp.set_defaults(func=cmd_wake)

    sp = sub.add_parser("startup", help="run the preset configured for PC startup (used by XDG autostart)")
    sp.add_argument("device", nargs="?", help="override the target device")
    sp.add_argument("--preset", help="override the startup preset name")
    sp.add_argument("--verbose", action="store_true", help="verbose ambilight logging")
    sp.set_defaults(func=cmd_startup)

    sp = sub.add_parser("autostart", help="manage the XDG autostart entry that runs `re-lsc startup` at login")
    sp.add_argument("action", nargs="?", choices=["status", "install", "remove"], default="status")
    sp.set_defaults(func=cmd_autostart)

    sp = sub.add_parser("ui", aliases=["interactive", "shell"], help="interactive remote-control prompt for one light")
    sp.add_argument("device", nargs="?")
    sp.set_defaults(func=cmd_ui)

    sp = sub.add_parser("gui", help="launch the lightweight KDE Plasma desktop GUI")
    sp.add_argument("--theme", choices=["system", "light", "dark"], help="override initial theme mode")
    sp.add_argument("--page", choices=["light", "presets", "ambilight", "devices", "settings"], default="light", help="initial page")
    sp.set_defaults(func=cmd_gui)

    return p


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        return int(args.func(args) or 0)
    except KeyboardInterrupt:
        print("\nInterrupted.", file=sys.stderr)
        return 130


if __name__ == "__main__":
    sys.exit(main())
