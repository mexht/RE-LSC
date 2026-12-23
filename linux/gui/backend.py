"""Service layer connecting the KDE Plasma GUI to linux/re_lsc.py and linux/ambilight.py.

All LAN / ADB / scan / capture work runs cleanly in background worker threads so the UI stays
snappy, and ambilight runs in its own detached `re_lsc.py` process so closing the GUI leaves zero
GUI memory footprint behind.
"""
from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path
from typing import Any, Callable

# Ensure `linux/` is importable so `re_lsc` and `ambilight` resolve cleanly.
LINUX_DIR = Path(__file__).resolve().parent.parent
REPO_DIR = LINUX_DIR.parent
if str(LINUX_DIR) not in sys.path:
    sys.path.insert(0, str(LINUX_DIR))

import re_lsc  # noqa: E402

from .qt_compat import QtCore, Signal

GUI_AUTOSTART_NAME = "re-lsc-gui.desktop"
HANDLER_AUTOSTART_NAME = "re-lsc.desktop"
DESKTOP_APP_NAME = "re-lsc-gui.desktop"


class BackendError(RuntimeError):
    """User-facing error returned from a backend operation."""


def _xdg_config_home() -> Path:
    return Path(os.environ.get("XDG_CONFIG_HOME", str(Path.home() / ".config"))).expanduser()


def _xdg_data_home() -> Path:
    return Path(os.environ.get("XDG_DATA_HOME", str(Path.home() / ".local/share"))).expanduser()


def _xdg_state_home() -> Path:
    return Path(os.environ.get("XDG_STATE_HOME", str(Path.home() / ".local/state"))).expanduser()


def repo_root() -> Path:
    return REPO_DIR


def icon_path() -> Path:
    return LINUX_DIR / "assets" / "re-lsc.svg"


def gui_launcher_path() -> Path:
    return REPO_DIR / "re-lsc-gui"


def cli_launcher_path() -> Path:
    return REPO_DIR / "re-lsc"


def python_executable() -> str:
    venv_py = REPO_DIR / ".venv" / "bin" / "python"
    if venv_py.is_file() and os.access(venv_py, os.X_OK):
        return str(venv_py)
    return sys.executable


def config_path() -> Path:
    override = os.environ.get(re_lsc.CONFIG_ENV)
    if override:
        return Path(override).expanduser()
    return _xdg_config_home() / re_lsc.APP_NAME / "config.json"


def gui_prefs_path() -> Path:
    return config_path().parent / "gui.json"


def handler_autostart_path() -> Path:
    return _xdg_config_home() / "autostart" / HANDLER_AUTOSTART_NAME


def gui_autostart_path() -> Path:
    return _xdg_config_home() / "autostart" / GUI_AUTOSTART_NAME


def app_menu_desktop_path() -> Path:
    return _xdg_data_home() / "applications" / DESKTOP_APP_NAME


def ambilight_log_path() -> Path:
    return _xdg_state_home() / re_lsc.APP_NAME / "ambilight.log"


def _sync_relsc_paths() -> None:
    """Keep re_lsc module-level paths synced with current XDG environment (important for tests)."""
    re_lsc.DEFAULT_CONFIG = _xdg_config_home() / re_lsc.APP_NAME / "config.json"
    re_lsc.AUTOSTART_FILE = handler_autostart_path()


def _call_cli_safe(fn: Callable[..., Any], *args: Any, **kwargs: Any) -> Any:
    _sync_relsc_paths()
    try:
        return fn(*args, **kwargs)
    except SystemExit as exc:
        msg = str(exc.code) if exc.code not in (None, 0) else "Operation failed"
        raise BackendError(msg) from exc
    except BackendError:
        raise
    except Exception as exc:
        raise BackendError(str(exc)) from exc


# ----------------------------------------------------------------------------------------------------------------------
# GUI preferences (theme, last selected device — kept separate from config.json credentials)
# ----------------------------------------------------------------------------------------------------------------------
def load_gui_prefs() -> dict[str, Any]:
    path = gui_prefs_path()
    if not path.is_file():
        return {"theme": "system"}
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
        if isinstance(data, dict):
            data.setdefault("theme", "system")
            return data
    except Exception:
        pass
    return {"theme": "system"}


def save_gui_prefs(prefs: dict[str, Any]) -> None:
    path = gui_prefs_path()
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(".json.tmp")
    tmp.write_text(json.dumps(prefs, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    os.replace(tmp, path)


# ----------------------------------------------------------------------------------------------------------------------
# Autostart switches (handler vs GUI — GUI is NEVER enabled by default)
# ----------------------------------------------------------------------------------------------------------------------
def is_handler_autostart_enabled() -> bool:
    return handler_autostart_path().is_file()


def set_handler_autostart(enabled: bool) -> Path | None:
    _sync_relsc_paths()
    if enabled:
        return _call_cli_safe(re_lsc.install_autostart)
    re_lsc.remove_autostart()
    return None


def is_gui_autostart_enabled() -> bool:
    return gui_autostart_path().is_file()


def set_gui_autostart(enabled: bool) -> Path | None:
    path = gui_autostart_path()
    if enabled:
        launcher = gui_launcher_path()
        if not launcher.exists():
            raise BackendError(f"GUI launcher missing: {launcher}")
        try:
            os.chmod(launcher, 0o755)
        except OSError:
            pass
        path.parent.mkdir(parents=True, exist_ok=True)
        content = (
            "[Desktop Entry]\n"
            "Type=Application\n"
            "Name=RE-LSC\n"
            "Comment=Account-free local control for LSC Smart Connect (Tuya) lights\n"
            f"Exec={launcher}\n"
            f"Icon={icon_path()}\n"
            "Terminal=false\n"
            "Categories=Utility;HardwareSettings;Qt;KDE;\n"
            "X-GNOME-Autostart-enabled=true\n"
            "X-KDE-autostart-after=panel\n"
        )
        path.write_text(content, encoding="utf-8")
        return path
    try:
        path.unlink()
    except FileNotFoundError:
        pass
    return None


def is_app_menu_installed() -> bool:
    return app_menu_desktop_path().is_file()


def set_app_menu_installed(installed: bool) -> Path | None:
    path = app_menu_desktop_path()
    if installed:
        launcher = gui_launcher_path()
        path.parent.mkdir(parents=True, exist_ok=True)
        content = (
            "[Desktop Entry]\n"
            "Type=Application\n"
            "Name=RE-LSC\n"
            "GenericName=Smart Light Controller\n"
            "Comment=Local LAN control, presets and KDE Wayland ambilight for LSC/Tuya lights\n"
            f"Exec={launcher}\n"
            f"Icon={icon_path()}\n"
            "Terminal=false\n"
            "Categories=Utility;HardwareSettings;Qt;KDE;\n"
            "Keywords=light;lsc;tuya;ambilight;rgb;led;kde;plasma;\n"
            "StartupWMClass=re-lsc-gui\n"
        )
        path.write_text(content, encoding="utf-8")
        return path
    try:
        path.unlink()
    except FileNotFoundError:
        pass
    return None


# ----------------------------------------------------------------------------------------------------------------------
# Config & Device operations
# ----------------------------------------------------------------------------------------------------------------------
def load_config() -> dict[str, Any]:
    return _call_cli_safe(re_lsc.load_config)


def save_config(data: dict[str, Any]) -> None:
    _call_cli_safe(re_lsc.save_config, data)


def list_devices() -> list[dict[str, Any]]:
    return list(load_config().get("devices") or [])


def get_device(device_id: str) -> dict[str, Any]:
    config = load_config()
    return _call_cli_safe(re_lsc.find_device, config, device_id)


def update_device_settings(
    device_id: str,
    *,
    name: str | None = None,
    ip: str | None = None,
    version: str | None = None,
) -> dict[str, Any]:
    config = load_config()
    dev = _call_cli_safe(re_lsc.find_device, config, device_id)
    if version and version not in ("3.1", "3.3", "3.4", "3.5"):
        raise BackendError("Protocol version must be one of 3.1, 3.3, 3.4, or 3.5.")
    if name is not None and name.strip():
        dev["name"] = name.strip()
    if ip is not None:
        dev["ip"] = ip.strip() or None
    if version is not None:
        dev["version"] = version.strip() or None
    for i, item in enumerate(config.get("devices") or []):
        if item.get("id") == dev["id"]:
            config["devices"][i] = dev
            break
    save_config(config)
    return dev


def import_devices_file(path: str) -> list[dict[str, Any]]:
    import argparse

    _sync_relsc_paths()
    src = Path(path).expanduser()
    try:
        raw = json.loads(src.read_text(encoding="utf-8"))
    except Exception as exc:
        raise BackendError(f"Cannot read {src}: {exc}") from exc
    if isinstance(raw, list):
        incoming, account = raw, None
    elif isinstance(raw, dict) and (raw.get("format") == re_lsc.FORMAT or raw.get("devices")):
        incoming, account = raw.get("devices") or [], raw.get("account")
    else:
        raise BackendError("This is not a relsc-export file (export it from the RE-LSC app's Devices tab).")
    try:
        devices = [re_lsc.normalise_device(d) for d in incoming if isinstance(d, dict)]
    except ValueError as exc:
        raise BackendError(f"Invalid export: {exc}") from exc
    if not devices:
        raise BackendError("The export contains no paired devices yet.")

    config = load_config()
    existing = {d["id"]: d for d in config.get("devices", []) if isinstance(d, dict)}
    for dev in devices:
        old = existing.get(dev["id"], {})
        for key in ("ip", "version", "productKey", "uuid"):
            if not dev.get(key) and old.get(key):
                dev[key] = old[key]
        existing[dev["id"]] = dev
    config["format"] = re_lsc.FORMAT
    config["version"] = 1
    config["devices"] = list(existing.values())
    config["exportedAt"] = raw.get("exportedAt") if isinstance(raw, dict) else None
    if account:
        config["account"] = account
    save_config(config)
    _ = argparse  # silence unused if refactored
    return devices


def list_adb_devices() -> list[tuple[str, str]]:
    adb = os.environ.get("ADB") or shutil.which("adb")
    if not adb:
        return []
    try:
        proc = subprocess.run([adb, "devices", "-l"], text=True, capture_output=True, timeout=5)
    except Exception:
        return []
    if proc.returncode != 0:
        return []
    found: list[tuple[str, str]] = []
    for line in proc.stdout.splitlines()[1:]:
        line = line.strip()
        if not line:
            continue
        parts = line.split()
        if len(parts) >= 2:
            serial = parts[0]
            state = parts[1]
            model = ""
            for token in parts[2:]:
                if token.startswith("model:"):
                    model = token.split(":", 1)[1]
                    break
            label = f"{serial} ({model}, {state})" if model else f"{serial} ({state})"
            found.append((serial, label))
    return found


def pull_devices_adb(serial: str | None = None, remote: str | None = None) -> list[dict[str, Any]]:
    adb = os.environ.get("ADB") or shutil.which("adb")
    if not adb:
        raise BackendError("adb was not found in PATH. Pull relsc-export.json manually and use Import JSON.")
    dest = config_path().parent / "relsc-export.json"
    dest.parent.mkdir(parents=True, exist_ok=True)
    cmd = [adb]
    if serial:
        cmd += ["-s", serial]
    cmd += ["pull", remote or re_lsc.ANDROID_EXPORT_PATH, str(dest)]
    try:
        proc = subprocess.run(cmd, text=True, capture_output=True, timeout=20)
    except Exception as exc:
        raise BackendError(f"adb pull failed: {exc}") from exc
    if proc.returncode != 0:
        detail = (proc.stderr or proc.stdout or "").strip()
        raise BackendError(f"adb pull failed: {detail or 'unknown error'}")
    return import_devices_file(str(dest))


def scan_lan(wait: int = 8) -> dict[str, dict[str, Any]]:
    return _call_cli_safe(re_lsc.lan_scan, wait)


# ----------------------------------------------------------------------------------------------------------------------
# Live light control (LAN)
# ----------------------------------------------------------------------------------------------------------------------
def read_device_status(device_id: str) -> dict[str, Any]:
    config = load_config()
    dev = _call_cli_safe(re_lsc.find_device, config, device_id)
    tty, result, version = _call_cli_safe(re_lsc.resolve_and_connect, config, dev)
    try:
        tty.close()
    except Exception:
        pass
    return {
        "device": dev,
        "version": version,
        "result": result,
        "dps": result.get("dps") or {},
        "schema": re_lsc.find_dps(dev),
        "lines": re_lsc.decode_status(dev, result.get("dps") or {}),
    }


def _connect_push_and_read(device_id: str, action: Callable[[dict[str, Any], dict[str, Any], Any, dict[str, Any]], None]) -> dict[str, Any]:
    config = load_config()
    dev = _call_cli_safe(re_lsc.find_device, config, device_id)
    tty, result, version = _call_cli_safe(re_lsc.resolve_and_connect, config, dev)
    try:
        schema = re_lsc.find_dps(dev)
        action(dev, schema, tty, result)
        time.sleep(0.25)
        after = tty.status()
        if not isinstance(after, dict) or "dps" not in after:
            after = result
        return {
            "device": dev,
            "version": version,
            "result": after,
            "dps": after.get("dps") or {},
            "schema": schema,
            "lines": re_lsc.decode_status(dev, after.get("dps") or {}),
        }
    finally:
        try:
            tty.close()
        except Exception:
            pass


def set_power(device_id: str, on: bool) -> dict[str, Any]:
    def _do(dev: dict[str, Any], schema: dict[str, Any], tty: Any, _res: dict[str, Any]) -> None:
        dp = schema.get("switch")
        if not dp:
            raise BackendError(f"{dev['name']} has no power data point.")
        _call_cli_safe(re_lsc.push_dp, tty, dp["id"], bool(on))

    return _connect_push_and_read(device_id, _do)


def wake_device(device_id: str | None = None, preset: str | None = None) -> str:
    config = load_config()
    if device_id:
        dev = _call_cli_safe(re_lsc.find_device, config, device_id)
    else:
        import argparse

        _name, _prof, dev = _call_cli_safe(
            re_lsc._startup_target, config, argparse.Namespace(device=None, preset=preset)
        )
    schema = re_lsc.find_dps(dev)
    dp = schema.get("switch")
    if not dp:
        return f"{dev['name']}: no power data point; wake skipped."
    tty, result, _version = _call_cli_safe(re_lsc.resolve_and_connect, config, dev)
    try:
        was_on = bool((result.get("dps") or {}).get(str(dp["id"])))
        _call_cli_safe(re_lsc.push_dp, tty, dp["id"], True)
        return f"{dev['name']}: power-on sent (was {'on' if was_on else 'off'})"
    finally:
        try:
            tty.close()
        except Exception:
            pass


def set_mode(device_id: str, mode_value: str) -> dict[str, Any]:
    def _do(dev: dict[str, Any], schema: dict[str, Any], tty: Any, _res: dict[str, Any]) -> None:
        dp = schema.get("mode")
        if not dp:
            raise BackendError(f"{dev['name']} has no work_mode data point.")
        _call_cli_safe(re_lsc.push_dp, tty, dp["id"], mode_value)

    return _connect_push_and_read(device_id, _do)


def set_brightness(device_id: str, percent: float) -> dict[str, Any]:
    pct = max(0.0, min(100.0, float(percent)))

    def _do(dev: dict[str, Any], schema: dict[str, Any], tty: Any, res: dict[str, Any]) -> None:
        dp = schema.get("bright")
        if dp:
            raw = re_lsc.scale_to_raw(pct, *schema["bright_range"])
            _call_cli_safe(re_lsc.push_dp, tty, dp["id"], raw)
            return
        cdp = schema.get("colour")
        if not cdp:
            raise BackendError(f"{dev['name']} has no brightness or colour data point.")
        current = (res.get("dps") or {}).get(str(cdp["id"]))
        fmt = re_lsc.infer_colour_format(cdp, current)
        payload = re_lsc.scale_colour_value(current, pct, fmt)
        if schema.get("mode") and "colour" in schema["modes"]:
            _call_cli_safe(re_lsc.push_dp, tty, schema["mode"]["id"], "colour")
        _call_cli_safe(re_lsc.push_dp, tty, cdp["id"], payload)

    return _connect_push_and_read(device_id, _do)


def set_temperature(device_id: str, percent: float) -> dict[str, Any]:
    pct = max(0.0, min(100.0, float(percent)))

    def _do(dev: dict[str, Any], schema: dict[str, Any], tty: Any, _res: dict[str, Any]) -> None:
        dp = schema.get("temp")
        if not dp:
            raise BackendError(f"{dev['name']} has no colour-temperature data point.")
        if schema.get("mode") and "white" in schema["modes"]:
            _call_cli_safe(re_lsc.push_dp, tty, schema["mode"]["id"], "white")
        raw = re_lsc.scale_to_raw(pct, *schema["temp_range"])
        _call_cli_safe(re_lsc.push_dp, tty, dp["id"], raw)

    return _connect_push_and_read(device_id, _do)


def set_colour_hsv(device_id: str, h: float, s_unit: float, v_unit: float) -> dict[str, Any]:
    def _do(dev: dict[str, Any], schema: dict[str, Any], tty: Any, res: dict[str, Any]) -> None:
        dp = schema.get("colour")
        if not dp:
            raise BackendError(f"{dev['name']} has no colour data point.")
        current = (res.get("dps") or {}).get(str(dp["id"]))
        fmt = re_lsc.infer_colour_format(dp, current)
        payload = re_lsc.encode_colour(h, s_unit, v_unit, fmt)
        if schema.get("mode") and "colour" in schema["modes"]:
            _call_cli_safe(re_lsc.push_dp, tty, schema["mode"]["id"], "colour")
        _call_cli_safe(re_lsc.push_dp, tty, dp["id"], payload)

    return _connect_push_and_read(device_id, _do)


def set_colour_spec(device_id: str, spec: str) -> dict[str, Any]:
    try:
        h, s, v = re_lsc.color_spec_to_unit(spec)
    except ValueError as exc:
        raise BackendError(str(exc)) from exc
    return set_colour_hsv(device_id, h, s, v)


def set_raw_dp(device_id: str, dp_id_or_code: str, raw_value: Any, *, by_code: bool = False) -> dict[str, Any]:
    def _do(dev: dict[str, Any], _schema: dict[str, Any], tty: Any, _res: dict[str, Any]) -> None:
        points = dev.get("dataPoints") or []
        if by_code:
            point = next((p for p in points if p.get("code") == dp_id_or_code), None)
            if not point:
                raise BackendError(f"{dev['name']} has no data point with code '{dp_id_or_code}'.")
            dp_id = str(point["id"])
        else:
            dp_id = str(dp_id_or_code)
            point = next((p for p in points if str(p.get("id")) == dp_id), None)
        value = re_lsc.parse_raw_value(raw_value) if isinstance(raw_value, str) else raw_value
        if point and point.get("schemaType") == "string" and isinstance(value, (dict, list)):
            value = json.dumps(value, separators=(",", ":"))
        _call_cli_safe(re_lsc.push_dp, tty, dp_id, value)

    return _connect_push_and_read(device_id, _do)


# ----------------------------------------------------------------------------------------------------------------------
# Profiles / Presets
# ----------------------------------------------------------------------------------------------------------------------
def list_profiles() -> tuple[dict[str, dict[str, Any]], str | None]:
    config = load_config()
    profiles = {
        k: v for k, v in (config.get("profiles") or {}).items() if isinstance(v, dict)
    }
    startup = (config.get("startup") or {}).get("preset")
    return profiles, str(startup) if startup else None


def save_live_profile(name: str, device_id: str) -> dict[str, Any]:
    clean = name.strip()
    if not clean:
        raise BackendError("Preset name cannot be empty.")
    config = load_config()
    dev = _call_cli_safe(re_lsc.find_device, config, device_id)
    tty, result, _version = _call_cli_safe(re_lsc.resolve_and_connect, config, dev)
    try:
        profile = re_lsc.snapshot_profile(dev, result, clean)
    finally:
        try:
            tty.close()
        except Exception:
            pass
    re_lsc._profiles(config)[clean] = profile
    save_config(config)
    return profile


def save_defined_profile(
    name: str,
    *,
    device_id: str | None = None,
    power: bool | None = None,
    mode: str | None = None,
    colour_hsv: tuple[int, int, int] | None = None,
    brightness_pct: int | None = None,
    temperature_pct: int | None = None,
    raw_specs: list[str] | None = None,
) -> dict[str, Any]:
    clean = name.strip()
    if not clean:
        raise BackendError("Preset name cannot be empty.")
    config = load_config()
    dev = _call_cli_safe(re_lsc._optional_device, config, device_id)
    if raw_specs and dev is None:
        raise BackendError("Select a target device when defining extra raw data points.")
    schema = re_lsc.find_dps(dev) if dev is not None else None
    profile: dict[str, Any] = {"name": clean, "updatedAt": int(time.time())}
    if dev is not None:
        profile["savedFrom"] = {"id": dev["id"], "name": dev["name"], "productId": dev.get("productId") or ""}
    if power is not None:
        profile["power"] = bool(power)
    if mode:
        if schema is not None and schema.get("modes") and mode not in schema["modes"]:
            raise BackendError(f"{dev['name']} supports modes {', '.join(schema['modes'])}, not '{mode}'.")
        profile["mode"] = mode
    if colour_hsv is not None:
        if schema is not None and not schema.get("colour"):
            raise BackendError(f"{dev['name']} has no colour data point.")
        h, s, v = colour_hsv
        profile["colour"] = {"h": max(0, min(360, int(h))), "s": max(0, min(1000, int(s))), "v": max(0, min(1000, int(v)))}
    if brightness_pct is not None:
        if schema is not None and not (schema.get("bright") or schema.get("colour")):
            raise BackendError(f"{dev['name']} has no brightness or colour data point.")
        profile["brightness_pct"] = re_lsc._clamp_pct(brightness_pct)
    if temperature_pct is not None:
        if schema is not None and not schema.get("temp"):
            raise BackendError(f"{dev['name']} has no colour-temperature data point.")
        profile["temperature_pct"] = re_lsc._clamp_pct(temperature_pct)
    if raw_specs and dev is not None:
        entries = _call_cli_safe(re_lsc._raw_entries_from_specs, dev, raw_specs)
        if entries:
            profile["raw"] = entries
    if not any(k in profile for k in ("power", "mode", "colour", "brightness_pct", "temperature_pct", "raw")):
        raise BackendError("Include at least one field (power, mode, colour, brightness, temperature, or raw DP).")
    re_lsc._profiles(config)[clean] = profile
    save_config(config)
    return profile


def create_random_profile(device_id: str, name: str | None = None, *, preview: bool = False) -> dict[str, Any]:
    config = load_config()
    dev = _call_cli_safe(re_lsc.find_device, config, device_id)
    profiles = re_lsc._profiles(config)
    chosen = (name or "").strip() or re_lsc._next_random_name(profiles)
    profile = _call_cli_safe(re_lsc.generate_random_profile, dev, chosen)
    if not preview:
        profiles[chosen] = profile
        save_config(config)
    return profile


def apply_saved_profile(name: str, device_id: str | None = None) -> dict[str, Any]:
    config = load_config()
    actual_name, profile = _call_cli_safe(re_lsc._profile_lookup, config, name)
    if profile.get("kind") == "ambilight":
        dev = _call_cli_safe(re_lsc._device_for_profile, config, profile, device_id)
        pid = start_ambilight_daemon(device_id=dev["id"], preset=actual_name)
        return {"kind": "ambilight", "name": actual_name, "device": dev, "pid": pid}

    dev = _call_cli_safe(re_lsc.find_device, config, device_id)
    tty, result, version = _call_cli_safe(re_lsc.resolve_and_connect, config, dev)
    try:
        applied, notes = _call_cli_safe(re_lsc.apply_profile, dev, profile, tty, result)
        if not applied:
            raise BackendError(f"Profile '{actual_name}' has nothing applicable for {dev['name']}.")
        time.sleep(0.3)
        after = tty.status()
        if not isinstance(after, dict) or "dps" not in after:
            after = result
        return {
            "kind": "static",
            "name": actual_name,
            "device": dev,
            "version": version,
            "applied": applied,
            "notes": notes,
            "dps": after.get("dps") or {},
            "schema": re_lsc.find_dps(dev),
            "lines": re_lsc.decode_status(dev, after.get("dps") or {}),
        }
    finally:
        try:
            tty.close()
        except Exception:
            pass


def apply_random_saved_profile(device_id: str) -> dict[str, Any]:
    import random

    config = load_config()
    dev = _call_cli_safe(re_lsc.find_device, config, device_id)
    profiles = re_lsc._profiles(config)
    candidates = [
        nm for nm, pr in profiles.items()
        if isinstance(pr, dict) and re_lsc.profile_is_applicable(dev, pr)
    ]
    if not candidates:
        raise BackendError("No saved preset is compatible with this device yet.")
    meta = config.get("meta") if isinstance(config.get("meta"), dict) else {}
    last = meta.get("last_random_profile")
    if len(candidates) > 1 and last in candidates:
        candidates.remove(last)
    chosen = random.SystemRandom().choice(sorted(candidates))
    res = apply_saved_profile(chosen, dev["id"])
    config = load_config()
    meta = config.get("meta") if isinstance(config.get("meta"), dict) else {}
    meta["last_random_profile"] = chosen
    config["meta"] = meta
    save_config(config)
    return res


def delete_profile(name: str) -> bool:
    config = load_config()
    actual_name, _ = _call_cli_safe(re_lsc._profile_lookup, config, name)
    del re_lsc._profiles(config)[actual_name]
    was_startup = False
    startup = config.get("startup") if isinstance(config.get("startup"), dict) else {}
    if str(startup.get("preset", "")).lower() == actual_name.lower():
        startup.pop("preset", None)
        config["startup"] = startup
        was_startup = True
    save_config(config)
    return was_startup


def set_startup_preset(name: str | None) -> str | None:
    config = load_config()
    startup = config.get("startup") if isinstance(config.get("startup"), dict) else {}
    if not name:
        startup.pop("preset", None)
        config["startup"] = startup
        save_config(config)
        return None
    actual_name, _ = _call_cli_safe(re_lsc._profile_lookup, config, name)
    startup["preset"] = actual_name
    config["startup"] = startup
    save_config(config)
    return actual_name


def export_profiles_file(path: str) -> int:
    config = load_config()
    profiles = re_lsc._profiles(config)
    dst = Path(path).expanduser()
    payload = {"format": "relsc-profiles", "version": 1, "exportedAt": int(time.time()), "profiles": profiles}
    dst.parent.mkdir(parents=True, exist_ok=True)
    dst.write_text(json.dumps(payload, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    return len(profiles)


def import_profiles_file(path: str) -> tuple[int, int]:
    config = load_config()
    src = Path(path).expanduser()
    try:
        raw = json.loads(src.read_text(encoding="utf-8"))
    except Exception as exc:
        raise BackendError(f"Cannot read {src}: {exc}") from exc
    if isinstance(raw, dict) and isinstance(raw.get("profiles"), dict):
        incoming = raw["profiles"]
    elif isinstance(raw, dict) and all(isinstance(v, dict) for v in raw.values()):
        incoming = raw
    else:
        raise BackendError(f"{src} is not a relsc-profiles file.")
    incoming = {str(k): v for k, v in incoming.items() if isinstance(v, dict)}
    profiles = re_lsc._profiles(config)
    updated = sum(1 for k in incoming if k in profiles)
    profiles.update(incoming)
    save_config(config)
    return len(incoming), updated


# ----------------------------------------------------------------------------------------------------------------------
# Ambilight controls (detached process, KWin screen discovery, dry-run preview)
# ----------------------------------------------------------------------------------------------------------------------
def get_ambilight_pid() -> int | None:
    return re_lsc._ambilight_pid()


def list_kwin_outputs() -> list[tuple[str, str]]:
    """Return selectable KWin screen entries as (value, display_label)."""
    items: list[tuple[str, str]] = [
        ("primary", "Primary monitor (auto)"),
        ("active", "Active monitor (follows focus)"),
    ]
    detected: list[tuple[int, str, str]] = []
    try:
        proc = subprocess.run(["kscreen-doctor", "-j"], capture_output=True, text=True, timeout=4)
        if proc.returncode == 0:
            data = json.loads(proc.stdout)
            for out in data.get("outputs", []):
                if out.get("enabled") and out.get("connected") and out.get("name"):
                    name = str(out["name"])
                    prio = int(out.get("priority", 999))
                    size = out.get("size") or {}
                    w, h = size.get("width"), size.get("height")
                    detail = f"{w}×{h}" if w and h else ""
                    suffix = f" ({detail}, primary)" if prio == 1 and detail else (" (primary)" if prio == 1 else (f" ({detail})" if detail else ""))
                    detected.append((prio, name, f"{name}{suffix}"))
    except Exception:
        pass
    if not detected:
        try:
            proc = subprocess.run(["kscreen-doctor", "-o"], capture_output=True, text=True, timeout=4)
            if proc.returncode == 0:
                clean = re.sub(r"\x1b\[[0-9;]*m", "", proc.stdout)
                for m in re.finditer(r"^Output:\s*\d+\s+(\S+)", clean, re.MULTILINE):
                    detected.append((99, m.group(1), m.group(1)))
        except Exception:
            pass
    detected.sort(key=lambda x: (x[0], x[1]))
    seen = {"primary", "active"}
    for _, name, label in detected:
        if name not in seen:
            seen.add(name)
            items.append((name, label))
    return items


def normalise_ambilight_options(options: dict[str, Any]) -> dict[str, Any]:
    """Normalise ambilight options without importing numpy (keeps GUI RSS lean)."""
    mode = str(options.get("mode", "edges")).lower().strip()
    if mode not in ("edges", "full", "center"):
        raise BackendError("Ambilight mode must be 'edges', 'full', or 'center'.")
    min_b = max(0.0, min(100.0, float(options.get("min_brightness_pct", 0.0))))
    max_b = max(min_b, min(100.0, float(options.get("max_brightness_pct", 85.0))))
    return {
        "screen": str(options.get("screen") or "primary"),
        "mode": mode,
        "fps": max(0.5, min(60.0, float(options.get("fps", 10.0)))),
        "smoothing": max(0.02, min(1.0, float(options.get("smoothing", 0.35)))),
        "brightness_smoothing": max(0.02, min(1.0, float(options.get("brightness_smoothing", 0.25)))),
        "gamma": max(0.2, min(2.0, float(options.get("gamma", 0.7)))),
        "min_brightness_pct": min_b,
        "max_brightness_pct": max_b,
        "saturation": max(0.2, min(3.0, float(options.get("saturation", 1.25)))),
        "edge_percent": max(5.0, min(45.0, float(options.get("edge_percent", 22.0)))),
        "sample_cols": max(8, min(256, int(options.get("sample_cols", 64)))),
        "sample_rows": max(8, min(256, int(options.get("sample_rows", 36)))),
    }


def save_ambilight_preset(
    name: str,
    device_id: str,
    options: dict[str, Any],
    *,
    set_as_startup: bool = False,
) -> dict[str, Any]:
    clean = (name or "Ambilight").strip() or "Ambilight"
    config = load_config()
    dev = _call_cli_safe(re_lsc.find_device, config, device_id)
    fields = normalise_ambilight_options(options)
    profile = {
        "name": clean,
        "kind": "ambilight",
        "updatedAt": int(time.time()),
        "savedFrom": {"id": dev["id"], "name": dev["name"], "productId": dev.get("productId") or ""},
        "device": {"id": dev["id"], "name": dev["name"]},
        **fields,
    }
    re_lsc._profiles(config)[clean] = profile
    if set_as_startup:
        startup = config.get("startup") if isinstance(config.get("startup"), dict) else {}
        startup["preset"] = clean
        config["startup"] = startup
    save_config(config)
    return profile


def _spawn_env() -> dict[str, str]:
    env = os.environ.copy()
    env.setdefault("MALLOC_ARENA_MAX", "2")
    env.setdefault("MALLOC_TRIM_THRESHOLD_", "131072")
    env.setdefault("MALLOC_MMAP_THRESHOLD_", "131072")
    return env


def start_ambilight_daemon(
    *,
    device_id: str | None = None,
    preset: str | None = None,
    options: dict[str, Any] | None = None,
    no_restore: bool = False,
) -> int:
    if get_ambilight_pid():
        stop_ambilight_daemon()
    cmd = [python_executable(), str(LINUX_DIR / "re_lsc.py"), "ambilight"]
    if device_id:
        cmd.append(device_id)
    if preset:
        cmd += ["--preset", preset]
    if options:
        flag_map = {
            "screen": "--screen",
            "mode": "--mode",
            "fps": "--fps",
            "smoothing": "--smoothing",
            "brightness_smoothing": "--brightness-smoothing",
            "gamma": "--gamma",
            "min_brightness_pct": "--min-brightness",
            "max_brightness_pct": "--max-brightness",
            "saturation": "--saturation",
            "edge_percent": "--edge-percent",
            "sample_cols": "--sample-cols",
            "sample_rows": "--sample-rows",
        }
        for key, flag in flag_map.items():
            if key in options and options[key] is not None:
                cmd += [flag, str(options[key])]
    if no_restore:
        cmd.append("--no-restore")

    log_file = ambilight_log_path()
    log_file.parent.mkdir(parents=True, exist_ok=True)
    with open(log_file, "a", encoding="utf-8") as lf:
        lf.write(f"\n--- {time.strftime('%Y-%m-%d %H:%M:%S')} GUI started ambilight ---\n")
        lf.flush()
        proc = subprocess.Popen(
            cmd,
            cwd=str(REPO_DIR),
            env=_spawn_env(),
            stdin=subprocess.DEVNULL,
            stdout=lf,
            stderr=lf,
            start_new_session=True,
        )
    # Wait briefly to confirm it didn't exit immediately with an error.
    for _ in range(15):
        if proc.poll() is not None:
            tail = read_ambilight_log(max_lines=12).strip()
            raise BackendError(f"Ambilight exited immediately (code {proc.returncode}).\n{tail}")
        if get_ambilight_pid() is not None:
            return proc.pid
        time.sleep(0.1)
    return proc.pid


def stop_ambilight_daemon() -> bool:
    pid = get_ambilight_pid()
    if not pid:
        return False
    rc = re_lsc._stop_ambilight()
    if rc != 0:
        raise BackendError(f"Ambilight (pid {pid}) did not stop cleanly.")
    return True


def run_startup_now() -> str:
    config = load_config()
    startup_name = (config.get("startup") or {}).get("preset")
    if not startup_name:
        raise BackendError("No startup preset is configured.")
    actual_name, profile = _call_cli_safe(re_lsc._profile_lookup, config, str(startup_name))
    dev = _call_cli_safe(re_lsc._device_for_profile, config, profile, None)
    # Mirror relsc-startup.sh: wake first, then run startup preset.
    try:
        wake_device(dev["id"])
    except Exception:
        pass
    res = apply_saved_profile(actual_name, dev["id"])
    if res.get("kind") == "ambilight":
        return f"Started startup preset '{actual_name}' (pid {res['pid']})"
    return f"Applied startup preset '{actual_name}' to {dev['name']}"


def dry_run_ambilight_sample(options: dict[str, Any], frames: int = 4) -> dict[str, Any]:
    """Capture a short KWin ScreenShot2 sample without touching any light."""
    ambi = _call_cli_safe(re_lsc._load_ambilight_module)
    try:
        cfg = ambi.AmbilightConfig.from_preset(options).normalised()
        capturer = ambi.WaylandCapturer(cfg.screen)
    except Exception as exc:
        raise BackendError(str(exc)) from exc
    analyzer = ambi.FrameAnalyzer(cfg)
    last_color = None
    last_frame = None
    cap_ms = 0.0
    try:
        for _ in range(max(1, frames)):
            frame = capturer.capture()
            color = analyzer.process(frame.rgb)
            last_color = color
            last_frame = frame
            cap_ms += frame.capture_ms
            time.sleep(0.05)
    except Exception as exc:
        raise BackendError(str(exc)) from exc
    finally:
        capturer.close()
    assert last_color is not None and last_frame is not None
    return {
        "screen": last_frame.screen,
        "width": last_frame.width,
        "height": last_frame.height,
        "hex": last_color.hex_rgb(),
        "h": round(last_color.h_deg, 1),
        "s_pct": round(last_color.s_norm * 100.0, 1),
        "brightness_pct": round(last_color.brightness_pct, 1),
        "luma": round(last_color.luma, 3),
        "avg_capture_ms": round(cap_ms / max(1, frames), 1),
    }


def read_ambilight_log(max_lines: int = 120) -> str:
    path = ambilight_log_path()
    if not path.is_file():
        return "(No ambilight log file yet.)"
    try:
        lines = path.read_text(encoding="utf-8", errors="replace").splitlines()
        return "\n".join(lines[-max_lines:]) if lines else "(Log is empty.)"
    except Exception as exc:
        return f"(Cannot read log: {exc})"


def process_memory_mb() -> tuple[float, float]:
    """Return (VmRSS_MB, RssAnon_MB) for this GUI process from /proc/self/status."""
    rss = anon = 0.0
    try:
        for line in Path("/proc/self/status").read_text(encoding="ascii", errors="ignore").splitlines():
            if line.startswith("VmRSS:"):
                rss = float(line.split()[1]) / 1024.0
            elif line.startswith("RssAnon:"):
                anon = float(line.split()[1]) / 1024.0
    except Exception:
        pass
    return round(rss, 1), round(anon, 1)


# ----------------------------------------------------------------------------------------------------------------------
# Lightweight Qt background task runner
# ----------------------------------------------------------------------------------------------------------------------
class _WorkerSignals(QtCore.QObject):
    finished = Signal(object)
    failed = Signal(str)


class _FunctionTask(QtCore.QRunnable):
    def __init__(self, fn: Callable[[], Any]) -> None:
        super().__init__()
        self._fn = fn
        self.signals = _WorkerSignals()
        self.setAutoDelete(True)

    def run(self) -> None:
        try:
            result = self._fn()
        except BackendError as exc:
            try:
                self.signals.failed.emit(str(exc))
            except RuntimeError:
                pass
        except Exception as exc:
            try:
                self.signals.failed.emit(str(exc))
            except RuntimeError:
                pass
        else:
            try:
                self.signals.finished.emit(result)
            except RuntimeError:
                pass


class TaskRunner(QtCore.QObject):
    """Runs blocking LAN/ADB/scan calls on a small bounded QThreadPool (max 2 threads)."""

    def __init__(self, parent: QtCore.QObject | None = None) -> None:
        super().__init__(parent)
        self._pool = QtCore.QThreadPool(self)
        self._pool.setMaxThreadCount(2)
        self._active: set[_FunctionTask] = set()

    def submit(
        self,
        fn: Callable[[], Any],
        *,
        on_done: Callable[[Any], None] | None = None,
        on_error: Callable[[str], None] | None = None,
        on_finally: Callable[[], None] | None = None,
    ) -> None:
        task = _FunctionTask(fn)
        self._active.add(task)

        def _handle_done(res: Any) -> None:
            self._active.discard(task)
            if on_done is not None:
                on_done(res)
            if on_finally is not None:
                on_finally()

        def _handle_err(msg: str) -> None:
            self._active.discard(task)
            if on_error is not None:
                on_error(msg)
            if on_finally is not None:
                on_finally()

        task.signals.finished.connect(_handle_done)
        task.signals.failed.connect(_handle_err)
        self._pool.start(task)
