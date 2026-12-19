#!/usr/bin/env python3
"""Wayland (KDE/KWin ScreenShot2) screen capture + ambilight colour/brightness analysis.

Used by `re-lsc ambilight`: captures the primary monitor through KWin's DBus ScreenShot2 API
(no portal dialog, no external screenshot tool), averages the frame into a single colour +
brightness pair, and lets re_lsc.py stream it to a Tuya light over the LAN.
"""
from __future__ import annotations

import colorsys
import json
import os
import re
import subprocess
import time
from dataclasses import asdict, dataclass
from typing import Any

try:
    import numpy as np
except ImportError:  # pragma: no cover
    np = None  # type: ignore[assignment]


class AmbilightError(RuntimeError):
    """User-facing capture/analysis error."""


@dataclass
class AmbilightConfig:
    screen: str = "primary"          # "primary", "active", or a KWin output name such as "DP-3"
    mode: str = "edges"              # "edges" (outer border weighted), "full" (whole screen), "center"
    fps: float = 10.0                # target update rate
    smoothing: float = 0.35          # colour EMA factor per frame (0.02 slow … 1 instant)
    brightness_smoothing: float = 0.25
    gamma: float = 0.7               # luma -> brightness curve; lower = brighter dark scenes
    min_brightness_pct: float = 0.0  # light level for a black screen
    max_brightness_pct: float = 85.0 # light level for a fully white screen
    saturation: float = 1.25         # saturation boost applied to the averaged colour
    edge_percent: float = 22.0       # width of the weighted border in "edges" mode
    sample_cols: int = 64
    sample_rows: int = 36

    def normalised(self) -> "AmbilightConfig":
        cfg = AmbilightConfig(**asdict(self))
        cfg.mode = str(cfg.mode).lower().strip()
        if cfg.mode not in ("edges", "full", "center"):
            raise AmbilightError("ambilight mode must be 'edges', 'full' or 'center'")
        cfg.fps = max(0.5, min(60.0, float(cfg.fps)))
        cfg.smoothing = max(0.02, min(1.0, float(cfg.smoothing)))
        cfg.brightness_smoothing = max(0.02, min(1.0, float(cfg.brightness_smoothing)))
        cfg.gamma = max(0.2, min(2.0, float(cfg.gamma)))
        cfg.min_brightness_pct = max(0.0, min(100.0, float(cfg.min_brightness_pct)))
        cfg.max_brightness_pct = max(cfg.min_brightness_pct, min(100.0, float(cfg.max_brightness_pct)))
        cfg.saturation = max(0.2, min(3.0, float(cfg.saturation)))
        cfg.edge_percent = max(5.0, min(45.0, float(cfg.edge_percent)))
        cfg.sample_cols = max(8, min(256, int(cfg.sample_cols)))
        cfg.sample_rows = max(8, min(256, int(cfg.sample_rows)))
        cfg.screen = str(cfg.screen or "primary")
        return cfg

    def to_preset_fields(self) -> dict[str, Any]:
        return asdict(self)

    @classmethod
    def from_preset(cls, data: dict[str, Any], base: "AmbilightConfig | None" = None) -> "AmbilightConfig":
        cfg = asdict(base) if base is not None else asdict(cls())
        for key in cfg:
            if key in data and data[key] is not None:
                try:
                    if key in ("sample_cols", "sample_rows"):
                        cfg[key] = int(data[key])
                    elif key in ("screen", "mode"):
                        cfg[key] = str(data[key])
                    else:
                        cfg[key] = float(data[key])
                except (TypeError, ValueError):
                    pass
        return cls(**cfg).normalised()


@dataclass
class AmbilightColor:
    h_deg: float
    s_norm: float
    v_norm: float
    brightness_pct: float
    rgb: tuple[float, float, float]
    luma: float
    target_rgb: tuple[float, float, float]
    target_luma: float

    def hex_rgb(self) -> str:
        r, g, b = (int(round(max(0.0, min(1.0, c)) * 255)) for c in self.rgb)
        return f"#{r:02x}{g:02x}{b:02x}"


@dataclass
class Frame:
    rgb: Any
    width: int
    height: int
    format: int
    scale: float
    screen: str
    capture_ms: float
    nbytes: int


# ----------------------------------------------------------------------------------------------------------------------
# Primary output selection
# ----------------------------------------------------------------------------------------------------------------------
def _parse_kscreen_text_primary() -> str | None:
    try:
        out = subprocess.run(["kscreen-doctor", "-o"], capture_output=True, text=True, timeout=5)
    except Exception:
        return None
    if out.returncode != 0:
        return None
    outputs: list[tuple[int, bool, bool, str]] = []
    current: dict[str, Any] | None = None
    header = re.compile(r"^Output:\s*\d+\s+(\S+)", re.MULTILINE)
    # Strip ANSI colours before parsing.
    text = re.sub(r"\x1b\[[0-9;]*m", "", out.stdout)
    for line in text.splitlines():
        m = header.match(line.strip())
        if m:
            if current:
                outputs.append(current)  # type: ignore[arg-type]
            current = {"name": m.group(1), "priority": 999, "enabled": False, "connected": False}
            continue
        if current is None:
            continue
        s = line.strip()
        if s == "enabled":
            current["enabled"] = True
        elif s == "connected":
            current["connected"] = True
        pm = re.match(r"priority\s+(\d+)", s)
        if pm:
            current["priority"] = int(pm.group(1))
    if current:
        outputs.append(current)  # type: ignore[arg-type]
    usable = sorted((o for o in outputs if o["enabled"] and o["connected"]), key=lambda o: (o["priority"], o["name"]))
    return usable[0]["name"] if usable else None


def detect_primary_screen() -> str:
    """Return the KWin output name marked primary (lowest KScreen priority, enabled + connected)."""
    try:
        out = subprocess.run(["kscreen-doctor", "-j"], capture_output=True, text=True, timeout=5)
        if out.returncode == 0:
            data = json.loads(out.stdout)
            outputs = [
                o for o in data.get("outputs", [])
                if o.get("enabled") and o.get("connected") and o.get("name")
            ]
            outputs.sort(key=lambda o: (int(o.get("priority", 999)), str(o.get("name", ""))))
            if outputs:
                return str(outputs[0]["name"])
    except Exception:
        pass
    name = _parse_kscreen_text_primary()
    if name:
        return name
    raise AmbilightError("Could not determine the primary Wayland output. Pass --screen <output> (see `kscreen-doctor -o`).")


# ----------------------------------------------------------------------------------------------------------------------
# KWin ScreenShot2 DBus capture (raw frame over a pipe, no dialog)
# ----------------------------------------------------------------------------------------------------------------------
class WaylandCapturer:
    """Captures a KWin output into RGB uint8 pixels via org.kde.KWin.ScreenShot2."""

    def __init__(self, screen: str = "primary"):
        if np is None:
            raise AmbilightError("numpy is required for ambilight. Install python-numpy or use the project's .venv.")
        try:
            import dbus
            import dbus.types
        except ImportError as exc:  # pragma: no cover
            raise AmbilightError("python-dbus is required for Wayland capture (KWin ScreenShot2).") from exc
        self._dbus = dbus
        self._types = dbus.types
        self.requested_screen = str(screen or "primary")
        if self.requested_screen == "primary":
            self.screen = detect_primary_screen()
        elif self.requested_screen == "active":
            self.screen = "active"
        else:
            self.screen = self.requested_screen
        try:
            bus = dbus.SessionBus()
            obj = bus.get_object("org.kde.KWin", "/org/kde/KWin/ScreenShot2")
            self._iface = dbus.Interface(obj, "org.kde.KWin.ScreenShot2")
        except Exception as exc:
            raise AmbilightError(f"Cannot connect to KWin ScreenShot2 DBus interface: {exc}") from exc
        self._opts = dbus.types.Dictionary(
            {
                "include-cursor": False,
                "include-shadow": False,
                "include-decoration": False,
                "native-resolution": False,
                "hide-caller-windows": True,
            },
            signature="sv",
        )
        # One reusable frame buffer: avoids allocating and copying a fresh ~15 MB bytes object every frame.
        self._buffer: Any = None
        self._buffer_view: memoryview | None = None

    def capture(self) -> Frame:
        rfd, wfd = os.pipe()
        t0 = time.perf_counter()
        try:
            try:
                if self.screen == "active":
                    reply = self._iface.CaptureActiveScreen(
                        self._opts, self._types.UnixFd(wfd), timeout=8
                    )
                else:
                    reply = self._iface.CaptureScreen(
                        self.screen, self._opts, self._types.UnixFd(wfd), timeout=8
                    )
            finally:
                os.close(wfd)
            try:
                needed = int(reply["height"]) * int(reply["stride"])
            except Exception as exc:
                raise AmbilightError(f"Unexpected ScreenShot2 reply: {reply!r}") from exc
            if needed <= 0 or needed > 512 * 1024 * 1024:
                raise AmbilightError(f"Unexpected ScreenShot2 frame size: {needed} bytes")
            if self._buffer is None or self._buffer.size < needed:
                # Keep exactly one large buffer (usually 14.7 MB for 2560x1440) for the lifetime of the daemon.
                self._buffer = np.empty(needed, dtype=np.uint8)
                self._buffer_view = memoryview(self._buffer)
            view = self._buffer_view
            assert view is not None
            pos = 0
            while pos < needed:
                n = os.readv(rfd, [view[pos:needed]])
                if n <= 0:
                    break
                pos += n
            if pos != needed:
                raise AmbilightError(f"Short ScreenShot2 frame: got {pos} bytes, expected {needed}")
        except Exception as exc:
            raise AmbilightError(f"KWin ScreenShot2 capture failed for '{self.screen}': {exc}") from exc
        finally:
            try:
                os.close(rfd)
            except OSError:
                pass
        capture_ms = (time.perf_counter() - t0) * 1000.0
        return _frame_from_buffer(self._buffer, reply, capture_ms, self.screen)

    def close(self) -> None:
        pass


def _frame_from_buffer(buffer: Any, reply: dict[str, Any], capture_ms: float, screen: str) -> Frame:
    try:
        width = int(reply["width"])
        height = int(reply["height"])
        stride = int(reply["stride"])
        qformat = int(reply["format"])
        scale = float(reply.get("scale", 1.0))
        actual_screen = str(reply.get("screen", screen))
    except Exception as exc:
        raise AmbilightError(f"Unexpected ScreenShot2 reply: {reply!r}") from exc
    needed = height * stride
    if int(buffer.size) < needed:
        raise AmbilightError(f"Short ScreenShot2 frame: buffer holds {int(buffer.size)} bytes, expected {needed}")
    raw = buffer[:needed]
    rows = raw.reshape(height, stride)
    if qformat in (16, 17):  # RGBX8888 / RGBA8888: R,G,B,X memory order on little-endian
        pixels = rows[:, : width * 4].reshape(height, width, 4)
        rgb = pixels[..., :3]
    elif qformat in (4, 5, 6):  # RGB32 / ARGB32 / ARGB32_Premultiplied: B,G,R,X on little-endian
        pixels = rows[:, : width * 4].reshape(height, width, 4)
        rgb = pixels[..., [2, 1, 0]]
    elif qformat == 13:  # RGB888 packed
        rgb = rows[:, : width * 3].reshape(height, width, 3)
    elif qformat == 29:  # BGR888 packed
        rgb = rows[:, : width * 3].reshape(height, width, 3)[..., ::-1]
    else:
        raise AmbilightError(
            f"Unsupported QImage format {qformat} from KWin ScreenShot2 (supported: RGBX8888/RGBA8888/RGB32/RGB888/BGR888)."
        )
    return Frame(
        rgb=rgb,
        width=width,
        height=height,
        format=qformat,
        scale=scale,
        screen=actual_screen,
        capture_ms=capture_ms,
        nbytes=needed,
    )


# ----------------------------------------------------------------------------------------------------------------------
# Frame -> ambilight colour + brightness
# ----------------------------------------------------------------------------------------------------------------------
class FrameAnalyzer:
    """Turns captured frames into a smoothed single-zone ambilight colour and brightness level.

    Colour: weighted RGB average that favours bright/edge (or full/center) pixels; smoothing is done in RGB to
    avoid hue wrap-around jumps. Brightness: perceived luma of the weighted frame mapped through gamma and
    min/max brightness limits. Both are returned in Tuya's HSV ranges (h 0-360, s/v 0-1 for encode_colour()).
    """

    def __init__(self, cfg: AmbilightConfig):
        if np is None:
            raise AmbilightError("numpy is required for ambilight analysis.")
        self.cfg = cfg.normalised()
        self._shape: tuple[int, int] | None = None
        self._rows: Any = None
        self._cols: Any = None
        self._weights: Any = None
        self._state_rgb: Any = None
        self._state_luma: float | None = None
        self.frames = 0

    def reset(self) -> None:
        self._shape = None
        self._state_rgb = None
        self._state_luma = None

    def _ensure_grid(self, height: int, width: int) -> None:
        if self._shape == (height, width):
            return
        self._shape = (height, width)
        nr, nc = self.cfg.sample_rows, self.cfg.sample_cols
        rows = np.linspace(0, height - 1, num=min(nr, height), dtype=np.int32)
        cols = np.linspace(0, width - 1, num=min(nc, width), dtype=np.int32)
        self._rows, self._cols = rows, cols
        gy = rows.astype(np.float32) / float(max(1, height - 1))
        gx = cols.astype(np.float32) / float(max(1, width - 1))
        yy, xx = np.meshgrid(gy, gx, indexing="ij")
        if self.cfg.mode == "full":
            weights = np.ones((len(rows), len(cols)), dtype=np.float32)
        elif self.cfg.mode == "center":
            inner = (xx >= 0.2) & (xx <= 0.8) & (yy >= 0.2) & (yy <= 0.8)
            weights = np.where(inner, 1.0, 0.05).astype(np.float32)
        else:  # edges
            e = self.cfg.edge_percent / 100.0
            border = (xx <= e) | (xx >= 1.0 - e) | (yy <= e) | (yy >= 1.0 - e)
            weights = np.where(border, 1.0, 0.25).astype(np.float32)
        self._weights = weights

    def process(self, rgb: Any) -> AmbilightColor:
        height, width = int(rgb.shape[0]), int(rgb.shape[1])
        self._ensure_grid(height, width)
        pix = rgb[self._rows[:, None], self._cols[None, :], :].astype(np.float32)
        pix *= 1.0 / 255.0
        r, g, b = pix[..., 0], pix[..., 1], pix[..., 2]
        luma = 0.2126 * r + 0.7152 * g + 0.0722 * b
        w_region = self._weights
        w_sum = float(w_region.sum())
        luma_avg = float((luma * w_region).sum() / w_sum)
        w_color = w_region * (0.08 + luma)
        csum = float(w_color.sum())
        target_rgb = np.array(
            [
                float((r * w_color).sum() / csum),
                float((g * w_color).sum() / csum),
                float((b * w_color).sum() / csum),
            ],
            dtype=np.float32,
        )
        target_rgb = np.clip(target_rgb, 0.0, 1.0)

        if self._state_rgb is None or self._state_luma is None:
            self._state_rgb = target_rgb.copy()
            self._state_luma = luma_avg
        else:
            ac = self.cfg.smoothing
            ab = self.cfg.brightness_smoothing
            self._state_rgb += ac * (target_rgb - self._state_rgb)
            self._state_luma += ab * (luma_avg - self._state_luma)

        sr, sg, sb = (float(max(0.0, min(1.0, float(x)))) for x in self._state_rgb)
        h, s, _ = colorsys.rgb_to_hsv(sr, sg, sb)
        sat_out = max(0.0, min(1.0, s * self.cfg.saturation))
        luma_out = max(0.0, min(1.0, float(self._state_luma)))
        if luma_out <= 1e-5:
            brightness_pct = 0.0
        else:
            brightness_pct = self.cfg.min_brightness_pct + (
                self.cfg.max_brightness_pct - self.cfg.min_brightness_pct
            ) * (luma_out ** self.cfg.gamma)
        brightness_pct = max(0.0, min(100.0, brightness_pct))
        self.frames += 1
        return AmbilightColor(
            h_deg=h * 360.0,
            s_norm=sat_out,
            v_norm=brightness_pct / 100.0,
            brightness_pct=brightness_pct,
            rgb=(sr, sg, sb),
            luma=luma_out,
            target_rgb=(float(target_rgb[0]), float(target_rgb[1]), float(target_rgb[2])),
            target_luma=luma_avg,
        )
