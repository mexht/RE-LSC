"""KDE Plasma 6 Light/Dark system detection and Breeze-aligned theme controller.

Supports three modes:
  * "system" — detects KDE Plasma / Qt color scheme and listens for live changes
  * "light"  — clean KDE Breeze Light palette
  * "dark"   — clean KDE Breeze Dark palette
"""
from __future__ import annotations

import configparser
import os
from pathlib import Path
from typing import Literal

from .qt_compat import QtCore, QtGui, QtWidgets, Signal

ThemeMode = Literal["system", "light", "dark"]
ResolvedScheme = Literal["light", "dark"]

VALID_THEMES: tuple[ThemeMode, ...] = ("system", "light", "dark")


def _xdg_config_home() -> Path:
    return Path(os.environ.get("XDG_CONFIG_HOME", str(Path.home() / ".config"))).expanduser()


def _detect_kdeglobals_scheme() -> ResolvedScheme | None:
    """Read ~/.config/kdeglobals to infer whether Plasma's active scheme is light or dark."""
    kdeglobals = _xdg_config_home() / "kdeglobals"
    if not kdeglobals.is_file():
        return None
    parser = configparser.RawConfigParser(strict=False)
    try:
        parser.read(kdeglobals, encoding="utf-8")
    except Exception:
        return None

    # First check explicit window background RGB (most accurate for any KDE color scheme).
    for section in ("Colors:Window", "Colors:View"):
        if parser.has_option(section, "BackgroundNormal"):
            raw = parser.get(section, "BackgroundNormal").strip()
            parts = [p.strip() for p in raw.split(",")]
            if len(parts) >= 3:
                try:
                    r, g, b = (int(parts[0]), int(parts[1]), int(parts[2]))
                    luma = 0.2126 * r + 0.7152 * g + 0.0722 * b
                    return "dark" if luma < 128.0 else "light"
                except ValueError:
                    pass

    # Fallback: check [General] ColorScheme name.
    if parser.has_option("General", "ColorScheme"):
        name = parser.get("General", "ColorScheme").strip().lower()
        if "dark" in name or "night" in name or "noir" in name:
            return "dark"
        if "light" in name or "classic" in name:
            return "light"
    return None


def detect_system_scheme(app: QtWidgets.QApplication | None = None, reference_palette: QtGui.QPalette | None = None) -> ResolvedScheme:
    """Detect whether the desktop environment is currently using a dark or light theme."""
    # 1. Qt 6.5+ native colorScheme hint (Wayland XDG Desktop Portal / KDE Platform Theme).
    try:
        hints = QtGui.QGuiApplication.styleHints()
        cs = hints.colorScheme()
        if cs == QtCore.Qt.ColorScheme.Dark:
            return "dark"
        if cs == QtCore.Qt.ColorScheme.Light:
            return "light"
    except Exception:
        pass

    # 2. KDE Plasma kdeglobals file (fast, reliable even when Qt platform theme is unset).
    kde_guess = _detect_kdeglobals_scheme()
    if kde_guess is not None:
        return kde_guess

    # 3. Fallback: inspect the system palette window lightness.
    pal = reference_palette or (app.palette() if app is not None else QtGui.QPalette())
    return "dark" if pal.color(QtGui.QPalette.ColorRole.Window).lightness() < 128 else "light"


def build_breeze_palette(scheme: ResolvedScheme) -> QtGui.QPalette:
    """Construct an authentic KDE Plasma Breeze Light or Breeze Dark QPalette."""
    pal = QtGui.QPalette()
    if scheme == "dark":
        window = QtGui.QColor("#232629")
        base = QtGui.QColor("#1b1e20")
        alt_base = QtGui.QColor("#232629")
        button = QtGui.QColor("#31363b")
        text = QtGui.QColor("#eff0f1")
        bright_text = QtGui.QColor("#ffffff")
        muted = QtGui.QColor("#a1a9b1")
        mid = QtGui.QColor("#3d4349")
        dark = QtGui.QColor("#181a1d")
        highlight = QtGui.QColor("#3daee9")
        highlight_text = QtGui.QColor("#eff0f1")
        link = QtGui.QColor("#2980b9")
        tooltip_bg = QtGui.QColor("#31363b")
        disabled_text = QtGui.QColor("#6c747c")
        disabled_btn = QtGui.QColor("#292d31")
    else:
        window = QtGui.QColor("#eff0f1")
        base = QtGui.QColor("#fcfcfc")
        alt_base = QtGui.QColor("#f5f6f7")
        button = QtGui.QColor("#eff0f1")
        text = QtGui.QColor("#232629")
        bright_text = QtGui.QColor("#ffffff")
        muted = QtGui.QColor("#646a70")
        mid = QtGui.QColor("#c7ccd1")
        dark = QtGui.QColor("#9ea5ac")
        highlight = QtGui.QColor("#3daee9")
        highlight_text = QtGui.QColor("#ffffff")
        link = QtGui.QColor("#2980b9")
        tooltip_bg = QtGui.QColor("#fcfcfc")
        disabled_text = QtGui.QColor("#9ca3aa")
        disabled_btn = QtGui.QColor("#e5e7e9")

    CG = QtGui.QPalette.ColorGroup
    CR = QtGui.QPalette.ColorRole

    for group in (CG.Active, CG.Inactive):
        pal.setColor(group, CR.Window, window)
        pal.setColor(group, CR.WindowText, text)
        pal.setColor(group, CR.Base, base)
        pal.setColor(group, CR.AlternateBase, alt_base)
        pal.setColor(group, CR.ToolTipBase, tooltip_bg)
        pal.setColor(group, CR.ToolTipText, text)
        pal.setColor(group, CR.PlaceholderText, muted)
        pal.setColor(group, CR.Text, text)
        pal.setColor(group, CR.Button, button)
        pal.setColor(group, CR.ButtonText, text)
        pal.setColor(group, CR.BrightText, bright_text)
        pal.setColor(group, CR.Highlight, highlight)
        pal.setColor(group, CR.HighlightedText, highlight_text)
        pal.setColor(group, CR.Link, link)
        pal.setColor(group, CR.Mid, mid)
        pal.setColor(group, CR.Dark, dark)
        if hasattr(CR, "Accent"):
            pal.setColor(group, CR.Accent, highlight)

    pal.setColor(CG.Disabled, CR.Window, window)
    pal.setColor(CG.Disabled, CR.WindowText, disabled_text)
    pal.setColor(CG.Disabled, CR.Base, base)
    pal.setColor(CG.Disabled, CR.AlternateBase, alt_base)
    pal.setColor(CG.Disabled, CR.Text, disabled_text)
    pal.setColor(CG.Disabled, CR.Button, disabled_btn)
    pal.setColor(CG.Disabled, CR.ButtonText, disabled_text)
    pal.setColor(CG.Disabled, CR.Highlight, mid)
    pal.setColor(CG.Disabled, CR.HighlightedText, disabled_text)
    return pal


def _blend(a: QtGui.QColor, b: QtGui.QColor, t: float) -> str:
    r = int(round(a.red() + (b.red() - a.red()) * t))
    g = int(round(a.green() + (b.green() - a.green()) * t))
    bl = int(round(a.blue() + (b.blue() - a.blue()) * t))
    return f"#{r:02x}{g:02x}{bl:02x}"


def build_stylesheet(palette: QtGui.QPalette, scheme: ResolvedScheme) -> str:
    """Minimal, native-feeling Plasma QSS that complements Breeze without fighting native controls."""
    window = palette.color(QtGui.QPalette.ColorRole.Window)
    base = palette.color(QtGui.QPalette.ColorRole.Base)
    text = palette.color(QtGui.QPalette.ColorRole.WindowText)
    accent = palette.color(QtGui.QPalette.ColorRole.Highlight)
    accent_text = palette.color(QtGui.QPalette.ColorRole.HighlightedText)

    if scheme == "dark":
        sidebar_bg = _blend(window, base, 0.45)
        card_bg = _blend(window, base, 0.30)
        border = _blend(window, text, 0.14)
        muted = _blend(text, window, 0.36)
        hover_bg = _blend(window, text, 0.08)
        selected_bg = f"rgba({accent.red()}, {accent.green()}, {accent.blue()}, 48)"
        chip_bg = _blend(window, text, 0.07)
        danger = "#da4453"
        success = "#27ae60"
    else:
        sidebar_bg = _blend(window, base, 0.35)
        card_bg = base.name()
        border = _blend(window, text, 0.15)
        muted = _blend(text, window, 0.42)
        hover_bg = _blend(window, text, 0.06)
        selected_bg = f"rgba({accent.red()}, {accent.green()}, {accent.blue()}, 34)"
        chip_bg = _blend(window, text, 0.05)
        danger = "#c0392b"
        success = "#1e8449"

    return f"""
QWidget#Sidebar {{
    background-color: {sidebar_bg};
    border-right: 1px solid {border};
}}
QListWidget#NavList {{
    background: transparent;
    border: none;
    outline: none;
    padding: 4px 6px;
}}
QListWidget#NavList::item {{
    padding: 8px 12px;
    margin: 2px 0;
    border-radius: 6px;
    color: {text.name()};
}}
QListWidget#NavList::item:hover {{
    background-color: {hover_bg};
}}
QListWidget#NavList::item:selected {{
    background-color: {selected_bg};
    color: {text.name()};
    font-weight: 600;
}}
QFrame#SectionCard {{
    background-color: {card_bg};
    border: 1px solid {border};
    border-radius: 8px;
}}
QLabel#PageTitle {{
    font-size: 18px;
    font-weight: 600;
}}
QLabel#SectionTitle {{
    font-size: 13px;
    font-weight: 600;
}}
QLabel#MutedLabel {{
    color: {muted};
}}
QLabel#StatusSuccess {{
    color: {success};
    font-weight: 600;
}}
QLabel#StatusDanger {{
    color: {danger};
    font-weight: 600;
}}
QFrame#ToastBanner {{
    background-color: {card_bg};
    border: 1px solid {border};
    border-radius: 6px;
}}
QPushButton#ModeChip {{
    background-color: {chip_bg};
    border: 1px solid {border};
    border-radius: 6px;
    padding: 6px 14px;
}}
QPushButton#ModeChip:hover {{
    background-color: {hover_bg};
}}
QPushButton#ModeChip:checked {{
    background-color: {accent.name()};
    color: {accent_text.name()};
    border: 1px solid {accent.name()};
    font-weight: 600;
}}
QPushButton#ThemePill {{
    background-color: {chip_bg};
    border: 1px solid {border};
    border-radius: 6px;
    padding: 5px 10px;
    text-align: left;
}}
QPushButton#ThemePill:hover {{
    background-color: {hover_bg};
}}
"""


class ThemeManager(QtCore.QObject):
    """Manages System / Light / Dark theming and notifies widgets when the active scheme changes."""

    theme_changed = Signal(str, str)  # (mode: system|light|dark, resolved: light|dark)

    def __init__(self, app: QtWidgets.QApplication, initial_mode: str = "system") -> None:
        super().__init__(app)
        self._app = app
        self._mode: ThemeMode = initial_mode if initial_mode in VALID_THEMES else "system"  # type: ignore[assignment]
        self._system_palette = QtGui.QPalette(app.palette())
        self._system_icon_theme = QtGui.QIcon.themeName()
        self._applying = False
        self._resolved: ResolvedScheme = detect_system_scheme(app, self._system_palette)

        # Prefer KDE's native Breeze widget style if available.
        available = {k.lower(): k for k in QtWidgets.QStyleFactory.keys()}
        self._style_name = app.style().objectName() or "Qt"
        if "breeze" in available and self._style_name.lower() != "breeze":
            app.setStyle(available["breeze"])
            self._style_name = available["breeze"]
            self._system_palette = QtGui.QPalette(app.palette())
            self._resolved = detect_system_scheme(app, self._system_palette)

        # Watch live Plasma / Qt color scheme changes.
        try:
            hints = QtGui.QGuiApplication.styleHints()
            if hasattr(hints, "colorSchemeChanged"):
                hints.colorSchemeChanged.connect(self._on_system_scheme_changed)
        except Exception:
            pass
        app.installEventFilter(self)

        self.apply(self._mode)

    @property
    def style_name(self) -> str:
        return self._style_name

    @property
    def mode(self) -> ThemeMode:
        return self._mode

    @property
    def resolved(self) -> ResolvedScheme:
        return self._resolved

    def system_scheme(self) -> ResolvedScheme:
        return detect_system_scheme(self._app, self._system_palette)

    def cycle_mode(self) -> ThemeMode:
        order: tuple[ThemeMode, ...] = ("system", "light", "dark")
        nxt = order[(order.index(self._mode) + 1) % len(order)]
        self.apply(nxt)
        return nxt

    def apply(self, mode: str) -> None:
        normalized: ThemeMode = mode if mode in VALID_THEMES else "system"  # type: ignore[assignment]
        self._mode = normalized
        self._applying = True
        try:
            hints = QtGui.QGuiApplication.styleHints()
            if normalized == "system":
                if hasattr(hints, "unsetColorScheme"):
                    try:
                        hints.unsetColorScheme()
                    except Exception:
                        pass
                resolved = detect_system_scheme(self._app, self._system_palette)
                # Use the native system palette if its polarity matches the detected scheme
                # (preserving custom KDE schemes like Breeze/Nord/Emerald); otherwise apply Breeze.
                sys_is_dark = self._system_palette.color(QtGui.QPalette.ColorRole.Window).lightness() < 128
                if (resolved == "dark") == sys_is_dark:
                    palette = QtGui.QPalette(self._system_palette)
                else:
                    palette = build_breeze_palette(resolved)
            else:
                resolved = normalized
                if hasattr(hints, "setColorScheme"):
                    try:
                        hints.setColorScheme(
                            QtCore.Qt.ColorScheme.Dark if resolved == "dark" else QtCore.Qt.ColorScheme.Light
                        )
                    except Exception:
                        pass
                palette = build_breeze_palette(resolved)

            self._resolved = resolved
            self._apply_icon_theme(normalized, resolved)
            self._app.setPalette(palette)
            self._app.setStyleSheet(build_stylesheet(palette, resolved))
        finally:
            self._applying = False
        self.theme_changed.emit(self._mode, self._resolved)

    def _apply_icon_theme(self, mode: ThemeMode, resolved: ResolvedScheme) -> None:
        """Keep monochrome KDE Breeze icons legible when switching between Light and Dark."""
        if mode == "system" and self._system_icon_theme:
            QtGui.QIcon.setThemeName(self._system_icon_theme)
            return
        want = "breeze-dark" if resolved == "dark" else "breeze"
        if Path(f"/usr/share/icons/{want}").is_dir():
            QtGui.QIcon.setThemeName(want)

    def _on_system_scheme_changed(self, _scheme: object = None) -> None:
        if self._applying:
            return
        if self._mode == "system":
            self._system_palette = QtGui.QPalette(self._app.style().standardPalette())
            self.apply("system")
        else:
            # Notify listeners so labels like "System (currently Dark)" refresh.
            self.theme_changed.emit(self._mode, self._resolved)

    def eventFilter(self, obj: QtCore.QObject, event: QtCore.QEvent) -> bool:
        if (
            obj is self._app
            and not self._applying
            and event.type() == QtCore.QEvent.Type.ApplicationPaletteChange
        ):
            self._system_palette = QtGui.QPalette(self._app.palette())
            if self._mode == "system":
                QtCore.QTimer.singleShot(0, lambda: self.apply("system"))
        return False
