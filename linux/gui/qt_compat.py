"""Minimal Qt6 compatibility layer preferring PyQt6 (lower RSS) with PySide6 fallback."""
from __future__ import annotations

try:
    from PyQt6 import QtCore, QtGui, QtWidgets
    from PyQt6.QtCore import pyqtSignal as Signal
    from PyQt6.QtCore import pyqtSlot as Slot

    QT_BINDING = "PyQt6"
except ImportError:
    try:
        from PySide6 import QtCore, QtGui, QtWidgets  # type: ignore[no-redef]
        from PySide6.QtCore import Signal, Slot  # type: ignore[no-redef]

        QT_BINDING = "PySide6"
    except ImportError as exc:  # pragma: no cover
        raise SystemExit(
            "Qt6 Python bindings are required for the RE-LSC GUI.\n"
            "Install `python-pyqt6` (preferred on Arch/KDE) or `python-pyside6` (or `pip install PyQt6`).\n"
            f"Details: {exc}"
        ) from exc

__all__ = ["QtCore", "QtGui", "QtWidgets", "Signal", "Slot", "QT_BINDING"]
