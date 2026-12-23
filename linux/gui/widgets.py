"""Lightweight KDE Plasma-aligned custom widgets (toggle switch, cards, HSV picker, segmented switch)."""
from __future__ import annotations

import colorsys
from typing import Iterable

from .qt_compat import QtCore, QtGui, QtWidgets, Signal


def _recolor_if_monochrome(icon: QtGui.QIcon) -> QtGui.QIcon:
    """Ensure monochrome symbolic icons match the active palette text colour in both Light and Dark mode."""
    app = QtWidgets.QApplication.instance()
    if app is None or icon.isNull():
        return icon
    pm = icon.pixmap(QtCore.QSize(24, 24))
    if pm.isNull():
        return icon
    img = pm.toImage()
    opaque = 0
    saturated = 0
    luma_sum = 0.0
    for y in range(img.height()):
        for x in range(img.width()):
            c = img.pixelColor(x, y)
            if c.alpha() > 40:
                opaque += 1
                chroma = max(c.red(), c.green(), c.blue()) - min(c.red(), c.green(), c.blue())
                if chroma > 28:
                    saturated += 1
                luma_sum += c.lightness()
    if opaque == 0 or (saturated / opaque) > 0.08:
        return icon

    pal = app.palette()
    is_dark_ui = pal.color(QtGui.QPalette.ColorRole.Window).lightness() < 128
    avg_luma = luma_sum / opaque
    # Only recolor when contrast against the active theme polarity would be poor.
    if is_dark_ui and avg_luma >= 170:
        return icon
    if not is_dark_ui and avg_luma <= 90:
        return icon

    tinted = QtGui.QPixmap(pm.size())
    tinted.setDevicePixelRatio(pm.devicePixelRatio())
    tinted.fill(QtCore.Qt.GlobalColor.transparent)
    painter = QtGui.QPainter(tinted)
    painter.drawPixmap(0, 0, pm)
    painter.setCompositionMode(QtGui.QPainter.CompositionMode.CompositionMode_SourceIn)
    painter.fillRect(tinted.rect(), pal.color(QtGui.QPalette.ColorRole.WindowText))
    painter.end()
    return QtGui.QIcon(tinted)


def theme_icon(*names: str) -> QtGui.QIcon:
    """Return the first available icon from the active KDE/Breeze icon theme."""
    for name in names:
        icon = QtGui.QIcon.fromTheme(name)
        if not icon.isNull():
            return _recolor_if_monochrome(icon)
    return QtGui.QIcon()


class ToggleSwitch(QtWidgets.QAbstractButton):
    """Native-feeling KDE Plasma / Kirigami pill toggle switch using the active QPalette."""

    def __init__(self, checked: bool = False, parent: QtWidgets.QWidget | None = None) -> None:
        super().__init__(parent)
        self.setCheckable(True)
        self.setChecked(checked)
        self.setCursor(QtCore.Qt.CursorShape.PointingHandCursor)
        self.setSizePolicy(QtWidgets.QSizePolicy.Policy.Fixed, QtWidgets.QSizePolicy.Policy.Fixed)
        self.setFocusPolicy(QtCore.Qt.FocusPolicy.StrongFocus)

    def sizeHint(self) -> QtCore.QSize:
        return QtCore.QSize(42, 22)

    def minimumSizeHint(self) -> QtCore.QSize:
        return self.sizeHint()

    def paintEvent(self, _event: QtGui.QPaintEvent) -> None:
        painter = QtGui.QPainter(self)
        painter.setRenderHint(QtGui.QPainter.RenderHint.Antialiasing)

        rect = self.rect().adjusted(1, 1, -1, -1)
        radius = rect.height() / 2.0
        pal = self.palette()
        enabled = self.isEnabled()
        checked = self.isChecked()

        if checked:
            track = pal.color(QtGui.QPalette.ColorRole.Highlight)
            if not enabled:
                track.setAlpha(110)
            border = track
        else:
            track = pal.color(QtGui.QPalette.ColorRole.Button)
            border = pal.color(QtGui.QPalette.ColorRole.Mid)
            if not enabled:
                track.setAlpha(130)
                border.setAlpha(130)

        painter.setPen(QtGui.QPen(border, 1.2))
        painter.setBrush(track)
        painter.drawRoundedRect(QtCore.QRectF(rect), radius, radius)

        knob_d = rect.height() - 4
        knob_y = rect.top() + 2
        knob_x = (rect.right() - knob_d - 2) if checked else (rect.left() + 2)
        knob_rect = QtCore.QRectF(knob_x, knob_y, knob_d, knob_d)

        knob_color = QtGui.QColor("#ffffff") if checked else pal.color(QtGui.QPalette.ColorRole.WindowText)
        if not checked:
            knob_color.setAlpha(190 if enabled else 90)
        elif not enabled:
            knob_color.setAlpha(180)
        painter.setPen(QtCore.Qt.PenStyle.NoPen)
        painter.setBrush(knob_color)
        painter.drawEllipse(knob_rect)

        if self.hasFocus():
            focus_pen = QtGui.QPen(pal.color(QtGui.QPalette.ColorRole.Highlight), 1.4, QtCore.Qt.PenStyle.DotLine)
            painter.setPen(focus_pen)
            painter.setBrush(QtCore.Qt.BrushStyle.NoBrush)
            painter.drawRoundedRect(QtCore.QRectF(self.rect()).adjusted(0.5, 0.5, -0.5, -0.5), radius + 1, radius + 1)

        painter.end()


class SectionCard(QtWidgets.QFrame):
    """Clean Breeze card container with subtle border and consistent padding."""

    def __init__(
        self,
        title: str | None = None,
        subtitle: str | None = None,
        parent: QtWidgets.QWidget | None = None,
    ) -> None:
        super().__init__(parent)
        self.setObjectName("SectionCard")
        self.setFrameShape(QtWidgets.QFrame.Shape.NoFrame)

        self._layout = QtWidgets.QVBoxLayout(self)
        self._layout.setContentsMargins(16, 14, 16, 14)
        self._layout.setSpacing(10)

        if title:
            hdr = QtWidgets.QVBoxLayout()
            hdr.setSpacing(2)
            self.title_label = QtWidgets.QLabel(title)
            self.title_label.setObjectName("SectionTitle")
            hdr.addWidget(self.title_label)
            if subtitle:
                self.subtitle_label = QtWidgets.QLabel(subtitle)
                self.subtitle_label.setObjectName("MutedLabel")
                self.subtitle_label.setWordWrap(True)
                hdr.addWidget(self.subtitle_label)
            else:
                self.subtitle_label = None
            self._layout.addLayout(hdr)
        else:
            self.title_label = None
            self.subtitle_label = None

    def body_layout(self) -> QtWidgets.QVBoxLayout:
        return self._layout


class SettingRow(QtWidgets.QWidget):
    """KDE System Settings-style horizontal row: label + muted description on left, control on right."""

    def __init__(
        self,
        title: str,
        description: str,
        control: QtWidgets.QWidget,
        parent: QtWidgets.QWidget | None = None,
    ) -> None:
        super().__init__(parent)
        layout = QtWidgets.QHBoxLayout(self)
        layout.setContentsMargins(0, 4, 0, 4)
        layout.setSpacing(14)

        left = QtWidgets.QVBoxLayout()
        left.setSpacing(2)
        self.title_label = QtWidgets.QLabel(title)
        self.desc_label = QtWidgets.QLabel(description)
        self.desc_label.setObjectName("MutedLabel")
        self.desc_label.setWordWrap(True)
        left.addWidget(self.title_label)
        left.addWidget(self.desc_label)

        layout.addLayout(left, 1)
        layout.addWidget(control, 0, QtCore.Qt.AlignmentFlag.AlignVCenter)


class SegmentedSwitch(QtWidgets.QWidget):
    """Compact multi-option toggle bar (used for System/Light/Dark and sampling modes)."""

    value_changed = Signal(str)

    def __init__(self, options: Iterable[tuple[str, str]], parent: QtWidgets.QWidget | None = None) -> None:
        super().__init__(parent)
        self._group = QtWidgets.QButtonGroup(self)
        self._group.setExclusive(True)
        self._buttons: dict[str, QtWidgets.QPushButton] = {}

        layout = QtWidgets.QHBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.setSpacing(4)

        for value, label in options:
            btn = QtWidgets.QPushButton(label)
            btn.setObjectName("ModeChip")
            btn.setCheckable(True)
            btn.setCursor(QtCore.Qt.CursorShape.PointingHandCursor)
            self._group.addButton(btn)
            self._buttons[value] = btn
            btn.clicked.connect(lambda _checked, v=value: self.value_changed.emit(v))
            layout.addWidget(btn)

    def set_value(self, value: str, *, emit: bool = False) -> None:
        btn = self._buttons.get(value)
        if btn is not None:
            btn.setChecked(True)
            if emit:
                self.value_changed.emit(value)

    def value(self) -> str:
        for val, btn in self._buttons.items():
            if btn.isChecked():
                return val
        return next(iter(self._buttons), "")


class HueBar(QtWidgets.QWidget):
    """Horizontal rainbow hue bar (0..360 deg)."""

    hue_changed = Signal(float)
    hue_committed = Signal(float)

    def __init__(self, parent: QtWidgets.QWidget | None = None) -> None:
        super().__init__(parent)
        self._hue = 210.0
        self.setMinimumHeight(22)
        self.setMaximumHeight(24)
        self.setCursor(QtCore.Qt.CursorShape.PointingHandCursor)

    def hue(self) -> float:
        return self._hue

    def set_hue(self, hue: float) -> None:
        self._hue = max(0.0, min(360.0, float(hue)))
        self.update()

    def _hue_at(self, x: float) -> float:
        w = max(1.0, float(self.width() - 18))
        frac = max(0.0, min(1.0, (x - 9.0) / w))
        return frac * 360.0

    def mousePressEvent(self, event: QtGui.QMouseEvent) -> None:
        if event.button() == QtCore.Qt.MouseButton.LeftButton:
            self._hue = self._hue_at(event.position().x())
            self.update()
            self.hue_changed.emit(self._hue)

    def mouseMoveEvent(self, event: QtGui.QMouseEvent) -> None:
        if event.buttons() & QtCore.Qt.MouseButton.LeftButton:
            self._hue = self._hue_at(event.position().x())
            self.update()
            self.hue_changed.emit(self._hue)

    def mouseReleaseEvent(self, event: QtGui.QMouseEvent) -> None:
        if event.button() == QtCore.Qt.MouseButton.LeftButton:
            self._hue = self._hue_at(event.position().x())
            self.update()
            self.hue_committed.emit(self._hue)

    def paintEvent(self, _event: QtGui.QPaintEvent) -> None:
        painter = QtGui.QPainter(self)
        painter.setRenderHint(QtGui.QPainter.RenderHint.Antialiasing)
        rect = QtCore.QRectF(9, 5, max(10, self.width() - 18), self.height() - 10)

        grad = QtGui.QLinearGradient(rect.left(), 0, rect.right(), 0)
        for idx, stop in enumerate((0.0, 1 / 6, 2 / 6, 3 / 6, 4 / 6, 5 / 6, 1.0)):
            c = QtGui.QColor.fromHsvF(min(0.9999, stop), 1.0, 1.0)
            grad.setColorAt(stop, c)
        painter.setPen(QtCore.Qt.PenStyle.NoPen)
        painter.setBrush(grad)
        painter.drawRoundedRect(rect, rect.height() / 2.0, rect.height() / 2.0)

        cx = rect.left() + (self._hue / 360.0) * rect.width()
        cy = rect.center().y()
        painter.setPen(QtGui.QPen(QtGui.QColor("#ffffff"), 2.2))
        painter.setBrush(QtGui.QColor.fromHsvF(min(0.9999, self._hue / 360.0), 1.0, 1.0))
        painter.drawEllipse(QtCore.QPointF(cx, cy), 7.0, 7.0)
        painter.setPen(QtGui.QPen(QtGui.QColor(0, 0, 0, 140), 1.0))
        painter.setBrush(QtCore.Qt.BrushStyle.NoBrush)
        painter.drawEllipse(QtCore.QPointF(cx, cy), 7.8, 7.8)
        painter.end()


class ColorPad(QtWidgets.QWidget):
    """Lightweight 2D Saturation (X) × Value (Y) pad for the current Hue."""

    sv_changed = Signal(float, float)      # s (0..1), v (0..1)
    sv_committed = Signal(float, float)

    def __init__(self, parent: QtWidgets.QWidget | None = None) -> None:
        super().__init__(parent)
        self._hue = 210.0
        self._sat = 1.0
        self._val = 1.0
        self.setMinimumHeight(130)
        self.setMaximumHeight(165)
        self.setCursor(QtCore.Qt.CursorShape.CrossCursor)

    def set_hsv(self, h: float, s: float, v: float) -> None:
        self._hue = max(0.0, min(360.0, float(h)))
        self._sat = max(0.0, min(1.0, float(s)))
        self._val = max(0.0, min(1.0, float(v)))
        self.update()

    def _sv_at(self, pos: QtCore.QPointF) -> tuple[float, float]:
        pad = 8.0
        w = max(1.0, float(self.width()) - pad * 2.0)
        h = max(1.0, float(self.height()) - pad * 2.0)
        s = max(0.0, min(1.0, (pos.x() - pad) / w))
        v = max(0.0, min(1.0, 1.0 - (pos.y() - pad) / h))
        return s, v

    def mousePressEvent(self, event: QtGui.QMouseEvent) -> None:
        if event.button() == QtCore.Qt.MouseButton.LeftButton:
            self._sat, self._val = self._sv_at(event.position())
            self.update()
            self.sv_changed.emit(self._sat, self._val)

    def mouseMoveEvent(self, event: QtGui.QMouseEvent) -> None:
        if event.buttons() & QtCore.Qt.MouseButton.LeftButton:
            self._sat, self._val = self._sv_at(event.position())
            self.update()
            self.sv_changed.emit(self._sat, self._val)

    def mouseReleaseEvent(self, event: QtGui.QMouseEvent) -> None:
        if event.button() == QtCore.Qt.MouseButton.LeftButton:
            self._sat, self._val = self._sv_at(event.position())
            self.update()
            self.sv_committed.emit(self._sat, self._val)

    def paintEvent(self, _event: QtGui.QPaintEvent) -> None:
        painter = QtGui.QPainter(self)
        painter.setRenderHint(QtGui.QPainter.RenderHint.Antialiasing)
        pad = 8.0
        rect = QtCore.QRectF(pad, pad, max(10.0, self.width() - pad * 2.0), max(10.0, self.height() - pad * 2.0))

        path = QtGui.QPainterPath()
        path.addRoundedRect(rect, 7.0, 7.0)
        painter.setClipPath(path)

        pure = QtGui.QColor.fromHsvF(min(0.9999, self._hue / 360.0), 1.0, 1.0)
        sat_grad = QtGui.QLinearGradient(rect.left(), 0, rect.right(), 0)
        sat_grad.setColorAt(0.0, QtGui.QColor("#ffffff"))
        sat_grad.setColorAt(1.0, pure)
        painter.fillRect(rect, sat_grad)

        val_grad = QtGui.QLinearGradient(0, rect.top(), 0, rect.bottom())
        val_grad.setColorAt(0.0, QtGui.QColor(0, 0, 0, 0))
        val_grad.setColorAt(1.0, QtGui.QColor(0, 0, 0, 255))
        painter.fillRect(rect, val_grad)

        painter.setClipping(False)
        painter.setPen(QtGui.QPen(self.palette().color(QtGui.QPalette.ColorRole.Mid), 1.0))
        painter.setBrush(QtCore.Qt.BrushStyle.NoBrush)
        painter.drawRoundedRect(rect, 7.0, 7.0)

        cx = rect.left() + self._sat * rect.width()
        cy = rect.top() + (1.0 - self._val) * rect.height()
        r, g, b = colorsys.hsv_to_rgb(self._hue / 360.0, self._sat, self._val)
        dot_color = QtGui.QColor(int(r * 255), int(g * 255), int(b * 255))
        painter.setPen(QtGui.QPen(QtGui.QColor("#ffffff"), 2.2))
        painter.setBrush(dot_color)
        painter.drawEllipse(QtCore.QPointF(cx, cy), 6.5, 6.5)
        painter.setPen(QtGui.QPen(QtGui.QColor(0, 0, 0, 150), 1.0))
        painter.setBrush(QtCore.Qt.BrushStyle.NoBrush)
        painter.drawEllipse(QtCore.QPointF(cx, cy), 7.5, 7.5)
        painter.end()


QUICK_SWATCHES: list[tuple[str, str]] = [
    ("Warm", "#ffb46b"),
    ("Daylight", "#fff3e0"),
    ("Cool", "#cfe3ff"),
    ("Red", "#ff2a2a"),
    ("Orange", "#ff8c00"),
    ("Yellow", "#ffe600"),
    ("Lime", "#9cff00"),
    ("Green", "#00d95a"),
    ("Cyan", "#00e5ff"),
    ("Blue", "#1f7aff"),
    ("Violet", "#8a2be2"),
    ("Magenta", "#ff2fb2"),
]


class ColorSwatchGrid(QtWidgets.QWidget):
    """Compact row/grid of clickable colour swatches."""

    color_picked = Signal(str)  # #rrggbb

    def __init__(self, parent: QtWidgets.QWidget | None = None) -> None:
        super().__init__(parent)
        grid = QtWidgets.QGridLayout(self)
        grid.setContentsMargins(0, 0, 0, 0)
        grid.setSpacing(6)
        cols = 6
        for idx, (label, hex_color) in enumerate(QUICK_SWATCHES):
            btn = QtWidgets.QPushButton()
            btn.setToolTip(f"{label} ({hex_color})")
            btn.setFixedSize(28, 22)
            btn.setCursor(QtCore.Qt.CursorShape.PointingHandCursor)
            btn.setStyleSheet(
                f"QPushButton {{ background-color: {hex_color}; border: 1px solid rgba(128,128,128,0.45); border-radius: 5px; }}"
                f"QPushButton:hover {{ border: 2px solid #3daee9; }}"
            )
            btn.clicked.connect(lambda _c, hx=hex_color: self.color_picked.emit(hx))
            grid.addWidget(btn, idx // cols, idx % cols)


def make_scroll_page(content: QtWidgets.QWidget) -> QtWidgets.QScrollArea:
    """Wrap a page content widget in a clean, frameless QScrollArea preserving native Breeze scrollbars."""
    content.setAutoFillBackground(False)
    scroll = QtWidgets.QScrollArea()
    scroll.setWidgetResizable(True)
    scroll.setFrameShape(QtWidgets.QFrame.Shape.NoFrame)
    scroll.viewport().setAutoFillBackground(False)
    scroll.setHorizontalScrollBarPolicy(QtCore.Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
    scroll.setWidget(content)
    return scroll
