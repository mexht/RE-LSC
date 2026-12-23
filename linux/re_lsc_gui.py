#!/usr/bin/env python3
"""Entry point for the RE-LSC KDE Plasma 6 GUI."""
from __future__ import annotations

import argparse
import signal
import sys
from pathlib import Path

LINUX_DIR = Path(__file__).resolve().parent
if str(LINUX_DIR) not in sys.path:
    sys.path.insert(0, str(LINUX_DIR))

from gui import backend  # noqa: E402
from gui.main_window import MainWindow  # noqa: E402
from gui.qt_compat import QtCore, QtGui, QtWidgets  # noqa: E402
from gui.theme import VALID_THEMES, ThemeManager  # noqa: E402

PAGE_INDEX = {
    "light": 0,
    "presets": 1,
    "ambilight": 2,
    "devices": 3,
    "settings": 4,
}


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        prog="re-lsc-gui",
        description="Lightweight native KDE Plasma GUI for RE-LSC local LAN light control.",
    )
    p.add_argument(
        "--theme",
        choices=list(VALID_THEMES),
        help="override initial theme mode (system, light, dark)",
    )
    p.add_argument(
        "--page",
        choices=list(PAGE_INDEX),
        default="light",
        help="initial page to open (default: light)",
    )
    return p


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)

    app = QtWidgets.QApplication([sys.argv[0]])
    app.setApplicationName("RE-LSC")
    app.setApplicationDisplayName("RE-LSC")
    app.setOrganizationName("re-lsc")
    if hasattr(app, "setDesktopFileName"):
        app.setDesktopFileName("re-lsc-gui")

    svg = backend.icon_path()
    if svg.is_file():
        app.setWindowIcon(QtGui.QIcon(str(svg)))

    prefs = backend.load_gui_prefs()
    initial_theme = args.theme or str(prefs.get("theme", "system"))
    theme_manager = ThemeManager(app, initial_mode=initial_theme)

    window = MainWindow(theme_manager)
    if args.page in PAGE_INDEX:
        window.nav_list.setCurrentRow(PAGE_INDEX[args.page])
    window.show()

    # Allow Ctrl+C from a terminal to quit cleanly.
    try:
        signal.signal(signal.SIGINT, lambda *_: app.quit())
    except (ValueError, OSError):
        pass
    pulse = QtCore.QTimer()
    pulse.setInterval(400)
    pulse.timeout.connect(lambda: None)
    pulse.start()

    return int(app.exec())


if __name__ == "__main__":
    sys.exit(main())
