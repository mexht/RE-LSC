"""Ambilight page: KDE/KWin Wayland screen-reactive control, tuning, dry-run preview & logs."""
from __future__ import annotations

from typing import Any

import re_lsc

from .. import backend
from ..qt_compat import QtCore, QtWidgets, Signal
from ..widgets import SectionCard, SegmentedSwitch, make_scroll_page, theme_icon


class AmbilightPage(QtWidgets.QWidget):
    """Controls and tunes the detached KDE/KWin ScreenShot2 ambilight daemon."""

    notify = Signal(str, bool)
    profiles_changed = Signal()
    ambilight_state_changed = Signal()

    def __init__(self, runner: backend.TaskRunner, parent: QtWidgets.QWidget | None = None) -> None:
        super().__init__(parent)
        self._runner = runner
        self._devices: list[dict[str, Any]] = []
        self._ambi_presets: dict[str, dict[str, Any]] = {}
        self._busy = False

        outer = QtWidgets.QVBoxLayout(self)
        outer.setContentsMargins(0, 0, 0, 0)

        content = QtWidgets.QWidget()
        root = QtWidgets.QVBoxLayout(content)
        root.setContentsMargins(20, 18, 20, 20)
        root.setSpacing(14)

        # Header
        header = QtWidgets.QHBoxLayout()
        title = QtWidgets.QLabel("Ambilight")
        title.setObjectName("PageTitle")
        header.addWidget(title)
        header.addStretch(1)
        self.log_btn = QtWidgets.QPushButton(theme_icon("text-x-log", "document-preview"), "View Log")
        self.log_btn.clicked.connect(self._on_view_log)
        header.addWidget(self.log_btn)
        root.addLayout(header)

        # Daemon status & start/stop card
        status_card = SectionCard(
            "KWin Wayland Screen Sync",
            "Captures your monitor via KWin ScreenShot2 DBus and streams colour over LAN in a lightweight background process.",
        )
        sl = status_card.body_layout()
        status_row = QtWidgets.QHBoxLayout()
        status_row.setSpacing(10)

        self.status_label = QtWidgets.QLabel("Stopped")
        self.status_label.setObjectName("MutedLabel")
        status_row.addWidget(self.status_label, 1)

        self.dry_run_btn = QtWidgets.QPushButton(theme_icon("view-preview", "camera-photo"), "Test Capture")
        self.dry_run_btn.setToolTip("Capture a quick sample via KWin ScreenShot2 without changing the light")
        self.dry_run_btn.clicked.connect(self._on_dry_run)
        status_row.addWidget(self.dry_run_btn)

        self.start_btn = QtWidgets.QPushButton(theme_icon("media-playback-start"), "Start Ambilight")
        self.start_btn.clicked.connect(self._on_start)
        status_row.addWidget(self.start_btn)

        self.stop_btn = QtWidgets.QPushButton(theme_icon("media-playback-stop"), "Stop")
        self.stop_btn.clicked.connect(self._on_stop)
        status_row.addWidget(self.stop_btn)
        sl.addLayout(status_row)

        # Dry-run result preview bar (hidden until used)
        self.preview_row = QtWidgets.QWidget()
        self.preview_row.setVisible(False)
        pr = QtWidgets.QHBoxLayout(self.preview_row)
        pr.setContentsMargins(0, 4, 0, 0)
        pr.setSpacing(10)
        self.preview_swatch = QtWidgets.QFrame()
        self.preview_swatch.setFixedSize(26, 26)
        self.preview_text = QtWidgets.QLabel("")
        self.preview_text.setObjectName("MutedLabel")
        self.preview_text.setWordWrap(True)
        pr.addWidget(self.preview_swatch)
        pr.addWidget(self.preview_text, 1)
        sl.addWidget(self.preview_row)
        root.addWidget(status_card)

        # Target & Display card
        target_card = SectionCard("Target & Display")
        tf = QtWidgets.QFormLayout()
        tf.setSpacing(8)

        preset_row = QtWidgets.QHBoxLayout()
        self.preset_combo = QtWidgets.QComboBox()
        self.preset_combo.setMinimumWidth(200)
        self.load_preset_btn = QtWidgets.QPushButton("Load")
        self.load_preset_btn.clicked.connect(self._on_load_selected_preset)
        preset_row.addWidget(self.preset_combo, 1)
        preset_row.addWidget(self.load_preset_btn)
        tf.addRow("Saved preset:", preset_row)

        self.device_combo = QtWidgets.QComboBox()
        tf.addRow("Light device:", self.device_combo)

        screen_row = QtWidgets.QHBoxLayout()
        self.screen_combo = QtWidgets.QComboBox()
        self.screen_combo.setEditable(True)
        self.refresh_screens_btn = QtWidgets.QPushButton(theme_icon("view-refresh"), "")
        self.refresh_screens_btn.setToolTip("Re-detect KWin outputs via kscreen-doctor")
        self.refresh_screens_btn.clicked.connect(self.refresh_screens)
        screen_row.addWidget(self.screen_combo, 1)
        screen_row.addWidget(self.refresh_screens_btn)
        tf.addRow("Monitor / output:", screen_row)

        self.mode_switch = SegmentedSwitch([("edges", "Edges"), ("full", "Full Screen"), ("center", "Center")])
        self.mode_switch.set_value("edges")
        self.mode_switch.value_changed.connect(self._on_mode_changed)
        tf.addRow("Sampling region:", self.mode_switch)

        target_card.body_layout().addLayout(tf)
        root.addWidget(target_card)

        # Tuning card
        tune_card = SectionCard("Tuning")
        grid = QtWidgets.QGridLayout()
        grid.setHorizontalSpacing(14)
        grid.setVerticalSpacing(8)

        self.fps_spin = QtWidgets.QDoubleSpinBox()
        self.fps_spin.setRange(0.5, 60.0)
        self.fps_spin.setSingleStep(1.0)
        self.fps_spin.setDecimals(1)
        self.fps_spin.setSuffix(" fps")
        self.fps_spin.setValue(10.0)

        self.edge_spin = QtWidgets.QDoubleSpinBox()
        self.edge_spin.setRange(5.0, 45.0)
        self.edge_spin.setSingleStep(1.0)
        self.edge_spin.setDecimals(0)
        self.edge_spin.setSuffix("%")
        self.edge_spin.setValue(22.0)

        self.smooth_spin = QtWidgets.QDoubleSpinBox()
        self.smooth_spin.setRange(0.02, 1.0)
        self.smooth_spin.setSingleStep(0.05)
        self.smooth_spin.setDecimals(2)
        self.smooth_spin.setValue(0.35)

        self.bsmooth_spin = QtWidgets.QDoubleSpinBox()
        self.bsmooth_spin.setRange(0.02, 1.0)
        self.bsmooth_spin.setSingleStep(0.05)
        self.bsmooth_spin.setDecimals(2)
        self.bsmooth_spin.setValue(0.25)

        self.gamma_spin = QtWidgets.QDoubleSpinBox()
        self.gamma_spin.setRange(0.2, 2.0)
        self.gamma_spin.setSingleStep(0.05)
        self.gamma_spin.setDecimals(2)
        self.gamma_spin.setValue(0.70)

        self.sat_spin = QtWidgets.QDoubleSpinBox()
        self.sat_spin.setRange(0.2, 3.0)
        self.sat_spin.setSingleStep(0.05)
        self.sat_spin.setDecimals(2)
        self.sat_spin.setSuffix("×")
        self.sat_spin.setValue(1.25)

        self.min_bright_spin = QtWidgets.QDoubleSpinBox()
        self.min_bright_spin.setRange(0.0, 100.0)
        self.min_bright_spin.setSingleStep(5.0)
        self.min_bright_spin.setDecimals(0)
        self.min_bright_spin.setSuffix("%")
        self.min_bright_spin.setValue(0.0)

        self.max_bright_spin = QtWidgets.QDoubleSpinBox()
        self.max_bright_spin.setRange(0.0, 100.0)
        self.max_bright_spin.setSingleStep(5.0)
        self.max_bright_spin.setDecimals(0)
        self.max_bright_spin.setSuffix("%")
        self.max_bright_spin.setValue(85.0)

        self.cols_spin = QtWidgets.QSpinBox()
        self.cols_spin.setRange(8, 256)
        self.cols_spin.setValue(64)

        self.rows_spin = QtWidgets.QSpinBox()
        self.rows_spin.setRange(8, 256)
        self.rows_spin.setValue(36)

        grid.addWidget(QtWidgets.QLabel("Update rate:"), 0, 0)
        grid.addWidget(self.fps_spin, 0, 1)
        grid.addWidget(QtWidgets.QLabel("Edge width:"), 0, 2)
        grid.addWidget(self.edge_spin, 0, 3)

        grid.addWidget(QtWidgets.QLabel("Colour smoothing:"), 1, 0)
        grid.addWidget(self.smooth_spin, 1, 1)
        grid.addWidget(QtWidgets.QLabel("Brightness smoothing:"), 1, 2)
        grid.addWidget(self.bsmooth_spin, 1, 3)

        grid.addWidget(QtWidgets.QLabel("Gamma:"), 2, 0)
        grid.addWidget(self.gamma_spin, 2, 1)
        grid.addWidget(QtWidgets.QLabel("Saturation boost:"), 2, 2)
        grid.addWidget(self.sat_spin, 2, 3)

        grid.addWidget(QtWidgets.QLabel("Min brightness:"), 3, 0)
        grid.addWidget(self.min_bright_spin, 3, 1)
        grid.addWidget(QtWidgets.QLabel("Max brightness:"), 3, 2)
        grid.addWidget(self.max_bright_spin, 3, 3)

        grid.addWidget(QtWidgets.QLabel("Sample grid (W×H):"), 4, 0)
        grid_wh = QtWidgets.QHBoxLayout()
        grid_wh.addWidget(self.cols_spin)
        grid_wh.addWidget(QtWidgets.QLabel("×"))
        grid_wh.addWidget(self.rows_spin)
        grid.addLayout(grid_wh, 4, 1)

        self.restore_check = QtWidgets.QCheckBox("Restore previous light state on stop")
        self.restore_check.setChecked(True)
        grid.addWidget(self.restore_check, 4, 2, 1, 2)

        tune_card.body_layout().addLayout(grid)
        root.addWidget(tune_card)

        # Save preset card
        save_card = SectionCard(
            "Save Ambilight Preset",
            "Save these tuning values as a reusable preset. Enable login autostart from the Settings page.",
        )
        sv = save_card.body_layout()
        save_row = QtWidgets.QHBoxLayout()
        save_row.setSpacing(8)
        self.save_name_edit = QtWidgets.QLineEdit("Ambilight")
        self.save_name_edit.setPlaceholderText("Preset name")
        self.set_startup_check = QtWidgets.QCheckBox("Set as startup preset")
        self.set_startup_check.setChecked(True)
        self.save_preset_btn = QtWidgets.QPushButton(theme_icon("document-save"), "Save Preset")
        self.save_preset_btn.clicked.connect(self._on_save_preset)
        save_row.addWidget(self.save_name_edit, 1)
        save_row.addWidget(self.set_startup_check)
        save_row.addWidget(self.save_preset_btn)
        sv.addLayout(save_row)
        root.addWidget(save_card)

        root.addStretch(1)
        outer.addWidget(make_scroll_page(content))

        self.screen_combo.addItem("Primary monitor (auto)", "primary")
        self.screen_combo.addItem("Active monitor (follows focus)", "active")
        self._screens_loaded = False
        self.refresh_running_state()

    # --------------------------------------------------------------------------------------------------
    # Data & State
    # --------------------------------------------------------------------------------------------------
    def reload_all(self) -> None:
        all_devs = backend.list_devices()
        # Ambilight needs a colour-capable light, but list all if schema is missing.
        rgb_devs = [d for d in all_devs if re_lsc.find_dps(d).get("colour") is not None] or all_devs
        prev_dev = self.device_combo.currentData()
        self._devices = rgb_devs
        self.device_combo.clear()
        for dev in rgb_devs:
            self.device_combo.addItem(dev["name"], dev["id"])
        if prev_dev:
            for i in range(self.device_combo.count()):
                if self.device_combo.itemData(i) == prev_dev:
                    self.device_combo.setCurrentIndex(i)
                    break

        profiles, startup = backend.list_profiles()
        self._ambi_presets = {k: v for k, v in profiles.items() if v.get("kind") == "ambilight"}
        self.preset_combo.clear()
        for name in sorted(self._ambi_presets, key=str.lower):
            label = f"{name} ★" if startup and name.lower() == startup.lower() else name
            self.preset_combo.addItem(label, name)
        has_presets = bool(self._ambi_presets)
        self.load_preset_btn.setEnabled(has_presets)

        # Auto-load startup ambilight preset once if present and name field still default.
        if startup and startup in self._ambi_presets:
            self._apply_preset_to_form(self._ambi_presets[startup], startup)

        has_dev = bool(self._devices)
        self.start_btn.setEnabled(has_dev and not self._busy)
        self.save_preset_btn.setEnabled(has_dev)
        self.refresh_running_state()

    def refresh_screens(self) -> None:
        current = self.current_screen_value() or "primary"
        self.refresh_screens_btn.setEnabled(False)

        def _done(outputs: list[tuple[str, str]]) -> None:
            self._screens_loaded = True
            self.screen_combo.clear()
            for val, label in outputs:
                self.screen_combo.addItem(label, val)
            self._set_screen_value(current)

        self._runner.submit(
            backend.list_kwin_outputs,
            on_done=_done,
            on_finally=lambda: self.refresh_screens_btn.setEnabled(True),
        )

    def _set_screen_value(self, value: str) -> None:
        for i in range(self.screen_combo.count()):
            if self.screen_combo.itemData(i) == value:
                self.screen_combo.setCurrentIndex(i)
                return
        self.screen_combo.setCurrentText(value)

    def current_screen_value(self) -> str:
        idx = self.screen_combo.currentIndex()
        if idx >= 0 and self.screen_combo.itemText(idx) == self.screen_combo.currentText():
            data = self.screen_combo.itemData(idx)
            if data:
                return str(data)
        return self.screen_combo.currentText().strip() or "primary"

    def refresh_running_state(self) -> bool:
        pid = backend.get_ambilight_pid()
        running = pid is not None
        if running:
            self.status_label.setObjectName("StatusSuccess")
            self.status_label.setText(f"Running (PID {pid})")
        else:
            self.status_label.setObjectName("MutedLabel")
            self.status_label.setText("Stopped")
        self.status_label.style().unpolish(self.status_label)
        self.status_label.style().polish(self.status_label)
        self.stop_btn.setEnabled(running and not self._busy)
        self.start_btn.setText("Restart Ambilight" if running else "Start Ambilight")
        self.start_btn.setEnabled(bool(self._devices) and not self._busy)
        return running

    def collect_options(self) -> dict[str, Any]:
        min_b = self.min_bright_spin.value()
        max_b = max(min_b, self.max_bright_spin.value())
        return {
            "screen": self.current_screen_value(),
            "mode": self.mode_switch.value() or "edges",
            "fps": self.fps_spin.value(),
            "smoothing": self.smooth_spin.value(),
            "brightness_smoothing": self.bsmooth_spin.value(),
            "gamma": self.gamma_spin.value(),
            "min_brightness_pct": min_b,
            "max_brightness_pct": max_b,
            "saturation": self.sat_spin.value(),
            "edge_percent": self.edge_spin.value(),
            "sample_cols": self.cols_spin.value(),
            "sample_rows": self.rows_spin.value(),
        }

    def _apply_preset_to_form(self, preset: dict[str, Any], name: str) -> None:
        self.save_name_edit.setText(name)
        dev_id = (preset.get("device") or preset.get("savedFrom") or {}).get("id")
        if dev_id:
            for i in range(self.device_combo.count()):
                if self.device_combo.itemData(i) == dev_id:
                    self.device_combo.setCurrentIndex(i)
                    break
        self._set_screen_value(str(preset.get("screen", "primary")))
        self.mode_switch.set_value(str(preset.get("mode", "edges")))
        self._on_mode_changed(self.mode_switch.value())
        self.fps_spin.setValue(float(preset.get("fps", 10.0)))
        self.smooth_spin.setValue(float(preset.get("smoothing", 0.35)))
        self.bsmooth_spin.setValue(float(preset.get("brightness_smoothing", 0.25)))
        self.gamma_spin.setValue(float(preset.get("gamma", 0.7)))
        self.min_bright_spin.setValue(float(preset.get("min_brightness_pct", 0.0)))
        self.max_bright_spin.setValue(float(preset.get("max_brightness_pct", 85.0)))
        self.sat_spin.setValue(float(preset.get("saturation", 1.25)))
        self.edge_spin.setValue(float(preset.get("edge_percent", 22.0)))
        self.cols_spin.setValue(int(preset.get("sample_cols", 64)))
        self.rows_spin.setValue(int(preset.get("sample_rows", 36)))

    def _on_mode_changed(self, mode: str) -> None:
        self.edge_spin.setEnabled(mode == "edges")

    def _on_load_selected_preset(self) -> None:
        name = self.preset_combo.currentData()
        if name and name in self._ambi_presets:
            self._apply_preset_to_form(self._ambi_presets[name], name)
            self.notify.emit(f"Loaded ambilight preset '{name}'.", False)

    # --------------------------------------------------------------------------------------------------
    # Actions
    # --------------------------------------------------------------------------------------------------
    def _set_busy(self, busy: bool) -> None:
        self._busy = busy
        self.dry_run_btn.setEnabled(not busy)
        self.refresh_running_state()

    def _on_start(self) -> None:
        dev_id = self.device_combo.currentData()
        if not dev_id or self._busy:
            return
        opts = self.collect_options()
        no_restore = not self.restore_check.isChecked()
        self._set_busy(True)

        def _done(pid: int) -> None:
            self.refresh_running_state()
            self.ambilight_state_changed.emit()
            self.notify.emit(f"Ambilight started (PID {pid}).", False)

        self._runner.submit(
            lambda: backend.start_ambilight_daemon(device_id=dev_id, options=opts, no_restore=no_restore),
            on_done=_done,
            on_error=lambda err: (self.refresh_running_state(), self.notify.emit(err, True)),
            on_finally=lambda: self._set_busy(False),
        )

    def _on_stop(self) -> None:
        if self._busy:
            return
        self._set_busy(True)
        self._runner.submit(
            backend.stop_ambilight_daemon,
            on_done=lambda stopped: (
                self.refresh_running_state(),
                self.ambilight_state_changed.emit(),
                self.notify.emit("Ambilight stopped." if stopped else "Ambilight was not running.", False),
            ),
            on_error=lambda err: self.notify.emit(err, True),
            on_finally=lambda: self._set_busy(False),
        )

    def _on_dry_run(self) -> None:
        if self._busy:
            return
        opts = self.collect_options()
        self._set_busy(True)

        def _done(res: dict[str, Any]) -> None:
            self.preview_row.setVisible(True)
            self.preview_swatch.setStyleSheet(
                f"background-color: {res['hex']}; border: 1px solid rgba(128,128,128,0.5); border-radius: 5px;"
            )
            self.preview_text.setText(
                f"Screen {res['screen']} ({res['width']}×{res['height']})  ·  "
                f"avg {res['hex']}  h={res['h']}°  s={res['s_pct']}%  bright={res['brightness_pct']}%  "
                f"luma={res['luma']}  ·  capture {res['avg_capture_ms']} ms"
            )
            self.notify.emit("Dry-run KWin capture succeeded.", False)

        self._runner.submit(
            lambda: backend.dry_run_ambilight_sample(opts),
            on_done=_done,
            on_error=lambda err: self.notify.emit(err, True),
            on_finally=lambda: self._set_busy(False),
        )

    def _on_save_preset(self) -> None:
        dev_id = self.device_combo.currentData()
        if not dev_id:
            self.notify.emit("Configure a light device first.", True)
            return
        name = self.save_name_edit.text().strip() or "Ambilight"
        opts = self.collect_options()
        as_startup = self.set_startup_check.isChecked()
        try:
            backend.save_ambilight_preset(name, dev_id, opts, set_as_startup=as_startup)
            self.reload_all()
            self.profiles_changed.emit()
            suffix = " and set as startup default" if as_startup else ""
            self.notify.emit(f"Saved ambilight preset '{name}'{suffix}.", False)
        except Exception as exc:
            self.notify.emit(str(exc), True)

    def _on_view_log(self) -> None:
        dlg = QtWidgets.QDialog(self)
        dlg.setWindowTitle(f"Ambilight Log — {backend.ambilight_log_path()}")
        dlg.resize(640, 420)
        lay = QtWidgets.QVBoxLayout(dlg)
        text = QtWidgets.QPlainTextEdit(backend.read_ambilight_log())
        text.setReadOnly(True)
        lay.addWidget(text)
        btn_row = QtWidgets.QHBoxLayout()
        refresh = QtWidgets.QPushButton(theme_icon("view-refresh"), "Refresh")
        refresh.clicked.connect(lambda: text.setPlainText(backend.read_ambilight_log()))
        close = QtWidgets.QPushButton("Close")
        close.clicked.connect(dlg.close)
        btn_row.addWidget(refresh)
        btn_row.addStretch(1)
        btn_row.addWidget(close)
        lay.addLayout(btn_row)
        dlg.exec()
