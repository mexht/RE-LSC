"""Light control page: power, modes, brightness/level, colour temperature, HSV colour & raw DPs."""
from __future__ import annotations

import colorsys
from typing import Any

import re_lsc

from .. import backend
from ..qt_compat import QtCore, QtGui, QtWidgets, Signal
from ..widgets import (
    ColorPad,
    ColorSwatchGrid,
    HueBar,
    SectionCard,
    ToggleSwitch,
    make_scroll_page,
    theme_icon,
)


class LightPage(QtWidgets.QWidget):
    """Primary light control surface for the selected LSC/Tuya device."""

    notify = Signal(str, bool)  # (message, is_error)
    profiles_changed = Signal()
    device_selected = Signal(str)

    def __init__(self, runner: backend.TaskRunner, parent: QtWidgets.QWidget | None = None) -> None:
        super().__init__(parent)
        self._runner = runner
        self._devices: list[dict[str, Any]] = []
        self._current_dev: dict[str, Any] | None = None
        self._last_dps: dict[str, Any] = {}
        self._busy = False
        self._syncing_ui = False
        self._hue = 210.0
        self._sat = 1.0
        self._val = 1.0

        outer = QtWidgets.QVBoxLayout(self)
        outer.setContentsMargins(0, 0, 0, 0)

        content = QtWidgets.QWidget()
        self._root = QtWidgets.QVBoxLayout(content)
        self._root.setContentsMargins(20, 18, 20, 20)
        self._root.setSpacing(14)

        # Header row
        header = QtWidgets.QHBoxLayout()
        header.setSpacing(10)
        title = QtWidgets.QLabel("Light Control")
        title.setObjectName("PageTitle")
        header.addWidget(title)
        header.addStretch(1)

        self.device_combo = QtWidgets.QComboBox()
        self.device_combo.setMinimumWidth(190)
        self.device_combo.currentIndexChanged.connect(self._on_device_changed)
        header.addWidget(self.device_combo)

        self.refresh_btn = QtWidgets.QPushButton(theme_icon("view-refresh"), "Refresh")
        self.refresh_btn.clicked.connect(self.refresh_status)
        header.addWidget(self.refresh_btn)

        self.wake_btn = QtWidgets.QPushButton(theme_icon("system-reboot", "media-playback-start"), "Wake")
        self.wake_btn.setToolTip("Send an explicit power-on signal to this light")
        self.wake_btn.clicked.connect(self._on_wake)
        header.addWidget(self.wake_btn)
        self._root.addLayout(header)

        # Empty-state banner when no devices are configured
        self.empty_card = SectionCard(
            "No lights configured yet",
            "Pair your light in the RE-LSC Android app, export relsc-export.json, then open the Devices page to pull via ADB or import the JSON file.",
        )
        self._root.addWidget(self.empty_card)

        # Controls container (hidden when no device)
        self.controls_box = QtWidgets.QWidget()
        ctrl = QtWidgets.QVBoxLayout(self.controls_box)
        ctrl.setContentsMargins(0, 0, 0, 0)
        ctrl.setSpacing(14)

        # Power & device info card
        self.power_card = SectionCard()
        power_row = QtWidgets.QHBoxLayout()
        power_row.setSpacing(12)
        info_col = QtWidgets.QVBoxLayout()
        info_col.setSpacing(2)
        self.device_title = QtWidgets.QLabel("—")
        self.device_title.setObjectName("SectionTitle")
        self.device_meta = QtWidgets.QLabel("Not queried yet — click Refresh to read live state")
        self.device_meta.setObjectName("MutedLabel")
        self.device_meta.setWordWrap(True)
        info_col.addWidget(self.device_title)
        info_col.addWidget(self.device_meta)
        power_row.addLayout(info_col, 1)

        self.power_state_label = QtWidgets.QLabel("—")
        self.power_state_label.setObjectName("MutedLabel")
        power_row.addWidget(self.power_state_label)

        self.power_switch = ToggleSwitch(False)
        self.power_switch.setToolTip("Toggle light power")
        self.power_switch.clicked.connect(self._on_power_toggled)
        power_row.addWidget(self.power_switch)
        self.power_card.body_layout().addLayout(power_row)

        # Quick preset actions strip inside header card
        quick_row = QtWidgets.QHBoxLayout()
        quick_row.setSpacing(8)
        self.save_preset_btn = QtWidgets.QPushButton(theme_icon("document-save"), "Save State as Preset…")
        self.save_preset_btn.clicked.connect(self._on_save_preset)
        self.shuffle_btn = QtWidgets.QPushButton(theme_icon("media-playlist-shuffle", "roll"), "Apply Random Preset")
        self.shuffle_btn.clicked.connect(self._on_apply_random)
        quick_row.addWidget(self.save_preset_btn)
        quick_row.addWidget(self.shuffle_btn)
        quick_row.addStretch(1)
        self.power_card.body_layout().addLayout(quick_row)
        ctrl.addWidget(self.power_card)

        # Work mode card
        self.mode_card = SectionCard("Mode")
        self.mode_layout = QtWidgets.QHBoxLayout()
        self.mode_layout.setSpacing(6)
        self.mode_buttons: dict[str, QtWidgets.QPushButton] = {}
        self.mode_card.body_layout().addLayout(self.mode_layout)
        ctrl.addWidget(self.mode_card)

        # Brightness & Temperature card
        self.levels_card = SectionCard("Levels")
        levels_lay = self.levels_card.body_layout()

        self.bright_container = QtWidgets.QWidget()
        bl = QtWidgets.QVBoxLayout(self.bright_container)
        bl.setContentsMargins(0, 0, 0, 0)
        bl.setSpacing(4)
        bh = QtWidgets.QHBoxLayout()
        self.bright_title = QtWidgets.QLabel("Brightness")
        self.bright_val_label = QtWidgets.QLabel("100%")
        self.bright_val_label.setObjectName("MutedLabel")
        bh.addWidget(self.bright_title)
        bh.addStretch(1)
        bh.addWidget(self.bright_val_label)
        bl.addLayout(bh)
        self.bright_slider = QtWidgets.QSlider(QtCore.Qt.Orientation.Horizontal)
        self.bright_slider.setRange(0, 100)
        self.bright_slider.setValue(100)
        self.bright_slider.valueChanged.connect(lambda v: self.bright_val_label.setText(f"{v}%"))
        self.bright_slider.sliderReleased.connect(self._on_bright_committed)
        bl.addWidget(self.bright_slider)
        levels_lay.addWidget(self.bright_container)

        self.temp_container = QtWidgets.QWidget()
        tl = QtWidgets.QVBoxLayout(self.temp_container)
        tl.setContentsMargins(0, 0, 0, 0)
        tl.setSpacing(4)
        th = QtWidgets.QHBoxLayout()
        th.addWidget(QtWidgets.QLabel("Colour Temperature"))
        th.addStretch(1)
        self.temp_val_label = QtWidgets.QLabel("50% cool")
        self.temp_val_label.setObjectName("MutedLabel")
        th.addWidget(self.temp_val_label)
        tl.addLayout(th)
        self.temp_slider = QtWidgets.QSlider(QtCore.Qt.Orientation.Horizontal)
        self.temp_slider.setRange(0, 100)
        self.temp_slider.setValue(50)
        self.temp_slider.valueChanged.connect(lambda v: self.temp_val_label.setText(f"{v}% cool"))
        self.temp_slider.sliderReleased.connect(self._on_temp_committed)
        tl.addWidget(self.temp_slider)
        th_hint = QtWidgets.QHBoxLayout()
        warm_lbl = QtWidgets.QLabel("Warm")
        warm_lbl.setObjectName("MutedLabel")
        cool_lbl = QtWidgets.QLabel("Cool")
        cool_lbl.setObjectName("MutedLabel")
        th_hint.addWidget(warm_lbl)
        th_hint.addStretch(1)
        th_hint.addWidget(cool_lbl)
        tl.addLayout(th_hint)
        levels_lay.addWidget(self.temp_container)
        ctrl.addWidget(self.levels_card)

        # Colour card
        self.color_card = SectionCard("Colour")
        cl = self.color_card.body_layout()

        self.color_pad = ColorPad()
        self.color_pad.sv_changed.connect(self._on_sv_preview)
        self.color_pad.sv_committed.connect(self._on_sv_commit)
        cl.addWidget(self.color_pad)

        self.hue_bar = HueBar()
        self.hue_bar.hue_changed.connect(self._on_hue_preview)
        self.hue_bar.hue_committed.connect(self._on_hue_commit)
        cl.addWidget(self.hue_bar)

        spec_row = QtWidgets.QHBoxLayout()
        spec_row.setSpacing(8)
        self.color_preview = QtWidgets.QFrame()
        self.color_preview.setFixedSize(28, 28)
        spec_row.addWidget(self.color_preview)

        self.color_input = QtWidgets.QLineEdit()
        self.color_input.setPlaceholderText("#RRGGBB, rgb:255,136,0, hue,sat[,val%], or colour name")
        self.color_input.returnPressed.connect(self._on_color_text_apply)
        spec_row.addWidget(self.color_input, 1)

        self.color_apply_btn = QtWidgets.QPushButton("Apply")
        self.color_apply_btn.clicked.connect(self._on_color_text_apply)
        spec_row.addWidget(self.color_apply_btn)

        self.color_dialog_btn = QtWidgets.QPushButton(theme_icon("color-picker", "preferences-desktop-color"), "Picker…")
        self.color_dialog_btn.clicked.connect(self._on_open_color_dialog)
        spec_row.addWidget(self.color_dialog_btn)
        cl.addLayout(spec_row)

        self.hsv_readout = QtWidgets.QLabel("h=210°  s=100%  v=100%")
        self.hsv_readout.setObjectName("MutedLabel")
        cl.addWidget(self.hsv_readout)

        self.swatches = ColorSwatchGrid()
        self.swatches.color_picked.connect(self._on_swatch_picked)
        cl.addWidget(self.swatches)
        ctrl.addWidget(self.color_card)

        # Collapsible Raw Data Points card
        self.raw_card = SectionCard("Raw Data Points", "Inspect and write any Tuya DP by ID or schema code.")
        rl = self.raw_card.body_layout()

        self.raw_toggle_btn = QtWidgets.QPushButton("Show Data Points")
        self.raw_toggle_btn.setCheckable(True)
        self.raw_toggle_btn.toggled.connect(self._on_raw_toggled)
        rl.addWidget(self.raw_toggle_btn, 0, QtCore.Qt.AlignmentFlag.AlignLeft)

        self.raw_body = QtWidgets.QWidget()
        self.raw_body.setVisible(False)
        rbl = QtWidgets.QVBoxLayout(self.raw_body)
        rbl.setContentsMargins(0, 4, 0, 0)
        rbl.setSpacing(8)

        self.dp_table = QtWidgets.QTableWidget(0, 6)
        self.dp_table.setHorizontalHeaderLabels(["ID", "Code", "Name", "Mode", "Type", "Live Value"])
        self.dp_table.horizontalHeader().setStretchLastSection(True)
        self.dp_table.setSelectionBehavior(QtWidgets.QAbstractItemView.SelectionBehavior.SelectRows)
        self.dp_table.setEditTriggers(QtWidgets.QAbstractItemView.EditTrigger.NoEditTriggers)
        self.dp_table.setMaximumHeight(220)
        self.dp_table.itemClicked.connect(self._on_dp_row_clicked)
        rbl.addWidget(self.dp_table)

        raw_send = QtWidgets.QHBoxLayout()
        raw_send.setSpacing(8)
        self.raw_key_combo = QtWidgets.QComboBox()
        self.raw_key_combo.setEditable(True)
        self.raw_key_combo.setMinimumWidth(180)
        self.raw_key_combo.setToolTip("Pick a writable DP or type a numeric DP ID / schema code")
        self.raw_val_edit = QtWidgets.QLineEdit()
        self.raw_val_edit.setPlaceholderText("JSON or string value (e.g. true, 88, scene)")
        self.raw_val_edit.returnPressed.connect(self._on_raw_send)
        self.raw_send_btn = QtWidgets.QPushButton("Write DP")
        self.raw_send_btn.clicked.connect(self._on_raw_send)
        raw_send.addWidget(self.raw_key_combo)
        raw_send.addWidget(self.raw_val_edit, 1)
        raw_send.addWidget(self.raw_send_btn)
        rbl.addLayout(raw_send)
        rl.addWidget(self.raw_body)
        ctrl.addWidget(self.raw_card)

        self._root.addWidget(self.controls_box)
        self._root.addStretch(1)

        outer.addWidget(make_scroll_page(content))
        self._update_color_preview()

    # --------------------------------------------------------------------------------------------------
    # Device loading & UI sync
    # --------------------------------------------------------------------------------------------------
    def reload_devices(self, preferred_id: str | None = None) -> None:
        self._devices = backend.list_devices()
        prev_id = preferred_id or (self._current_dev["id"] if self._current_dev else None)

        self._syncing_ui = True
        self.device_combo.clear()
        for dev in self._devices:
            self.device_combo.addItem(dev["name"], dev["id"])
        self._syncing_ui = False

        has_devs = bool(self._devices)
        self.empty_card.setVisible(not has_devs)
        self.controls_box.setVisible(has_devs)
        self.refresh_btn.setEnabled(has_devs)
        self.wake_btn.setEnabled(has_devs)

        if not has_devs:
            self._current_dev = None
            return

        target_idx = 0
        if prev_id:
            for idx, dev in enumerate(self._devices):
                if dev["id"] == prev_id:
                    target_idx = idx
                    break
        self.device_combo.setCurrentIndex(target_idx)
        self._select_device(self._devices[target_idx])

    def current_device_id(self) -> str | None:
        return self._current_dev["id"] if self._current_dev else None

    def _on_device_changed(self, index: int) -> None:
        if self._syncing_ui or index < 0 or index >= len(self._devices):
            return
        self._select_device(self._devices[index])

    def _select_device(self, dev: dict[str, Any]) -> None:
        self._current_dev = dev
        self._last_dps = {}
        self.device_selected.emit(dev["id"])

        schema = re_lsc.find_dps(dev)
        lan_bits = [x for x in (dev.get("ip"), f"Tuya {dev['version']}" if dev.get("version") else None) if x]
        lan_text = " · ".join(lan_bits) if lan_bits else "LAN IP auto-discovered on connect"
        self.device_title.setText(dev["name"])
        self.device_meta.setText(f"{lan_text}  ·  {re_lsc.describe_kind(dev)}")

        self.power_switch.setEnabled(schema["switch"] is not None)
        self.power_state_label.setText("Unknown" if schema["switch"] else "No power DP")

        # Rebuild mode chips dynamically
        while self.mode_layout.count():
            item = self.mode_layout.takeAt(0)
            if item.widget():
                item.widget().deleteLater()
        self.mode_buttons.clear()
        modes = schema.get("modes") or []
        self.mode_card.setVisible(bool(schema.get("mode") and modes))
        for m in modes:
            btn = QtWidgets.QPushButton(m.capitalize())
            btn.setObjectName("ModeChip")
            btn.setCheckable(True)
            btn.setCursor(QtCore.Qt.CursorShape.PointingHandCursor)
            btn.clicked.connect(lambda _c, mode_name=m: self._on_mode_clicked(mode_name))
            self.mode_buttons[m] = btn
            self.mode_layout.addWidget(btn)
        self.mode_layout.addStretch(1)

        has_bright = schema.get("bright") is not None
        has_colour = schema.get("colour") is not None
        has_temp = schema.get("temp") is not None

        self.bright_container.setVisible(has_bright or has_colour)
        self.bright_title.setText("Brightness" if has_bright else "Colour Level (HSV value)")
        self.temp_container.setVisible(has_temp)
        self.levels_card.setVisible(has_bright or has_colour or has_temp)
        self.color_card.setVisible(has_colour)

        self._populate_raw_table(dev, {})

    def apply_status_payload(self, payload: dict[str, Any]) -> None:
        dev = payload.get("device") or self._current_dev
        if not dev or (self._current_dev and dev["id"] != self._current_dev["id"]):
            return
        self._current_dev = dev
        dps = payload.get("dps") or {}
        schema = payload.get("schema") or re_lsc.find_dps(dev)
        version = payload.get("version") or dev.get("version")
        self._last_dps = dps

        self._syncing_ui = True
        try:
            lan_bits = [x for x in (dev.get("ip"), f"Tuya {version}" if version else None) if x]
            self.device_meta.setText(f"{' · '.join(lan_bits)}  ·  {re_lsc.describe_kind(dev)}")

            sw = schema.get("switch")
            if sw and str(sw["id"]) in dps:
                is_on = bool(dps[str(sw["id"])])
                self.power_switch.setChecked(is_on)
                self.power_state_label.setText("On" if is_on else "Off")

            md = schema.get("mode")
            if md and str(md["id"]) in dps:
                cur_mode = str(dps[str(md["id"])])
                for m, btn in self.mode_buttons.items():
                    btn.setChecked(m == cur_mode)

            br = schema.get("bright")
            if br and str(br["id"]) in dps:
                pct = re_lsc.raw_to_percent(dps[str(br["id"])], *schema["bright_range"])
                if pct is not None:
                    self.bright_slider.setValue(max(0, min(100, pct)))

            tp = schema.get("temp")
            if tp and str(tp["id"]) in dps:
                pct = re_lsc.raw_to_percent(dps[str(tp["id"])], *schema["temp_range"])
                if pct is not None:
                    self.temp_slider.setValue(max(0, min(100, pct)))

            cdp = schema.get("colour")
            if cdp and str(cdp["id"]) in dps:
                raw_col = dps[str(cdp["id"])]
                fmt = re_lsc.infer_colour_format(cdp, raw_col)
                decoded = re_lsc.decode_colour(raw_col, fmt)
                if decoded:
                    h, s, v = decoded
                    self._hue = float(h)
                    self._sat = s / 1000.0
                    self._val = v / 1000.0
                    self.hue_bar.set_hue(self._hue)
                    self.color_pad.set_hsv(self._hue, self._sat, self._val)
                    self._update_color_preview()
                    if not br:
                        self.bright_slider.setValue(int(round(self._val * 100)))

            self._populate_raw_table(dev, dps)
        finally:
            self._syncing_ui = False

    def _populate_raw_table(self, dev: dict[str, Any], dps: dict[str, Any]) -> None:
        points = dev.get("dataPoints") or []
        self.dp_table.setRowCount(len(points))
        self.raw_key_combo.clear()
        for row, pt in enumerate(points):
            pid = str(pt.get("id", ""))
            code = str(pt.get("code", ""))
            name = str(pt.get("name", ""))
            mode = str(pt.get("mode", ""))
            stype = str(pt.get("schemaType") or pt.get("type") or "")
            val = dps.get(pid, "—")
            for col, text in enumerate((pid, code, name, mode, stype, str(val))):
                self.dp_table.setItem(row, col, QtWidgets.QTableWidgetItem(text))
            if mode in ("rw", "wr"):
                label = f"{code} (dp {pid})" if code else f"dp {pid}"
                self.raw_key_combo.addItem(label, (pid, code))
        self.dp_table.resizeColumnsToContents()

    def _on_raw_toggled(self, checked: bool) -> None:
        self.raw_body.setVisible(checked)
        self.raw_toggle_btn.setText("Hide Data Points" if checked else "Show Data Points")

    def _on_dp_row_clicked(self, item: QtWidgets.QTableWidgetItem) -> None:
        row = item.row()
        pid_item = self.dp_table.item(row, 0)
        code_item = self.dp_table.item(row, 1)
        val_item = self.dp_table.item(row, 5)
        if not pid_item:
            return
        pid = pid_item.text()
        code = code_item.text() if code_item else ""
        for idx in range(self.raw_key_combo.count()):
            data = self.raw_key_combo.itemData(idx)
            if data and (data[0] == pid or (code and data[1] == code)):
                self.raw_key_combo.setCurrentIndex(idx)
                break
        if val_item and val_item.text() != "—":
            self.raw_val_edit.setText(val_item.text())

    # --------------------------------------------------------------------------------------------------
    # Interactive colour helpers
    # --------------------------------------------------------------------------------------------------
    def _update_color_preview(self) -> None:
        r, g, b = colorsys.hsv_to_rgb(self._hue / 360.0, self._sat, self._val)
        hx = f"#{int(round(r * 255)):02x}{int(round(g * 255)):02x}{int(round(b * 255)):02x}"
        self.color_preview.setStyleSheet(
            f"background-color: {hx}; border: 1px solid rgba(128,128,128,0.5); border-radius: 6px;"
        )
        if not self.color_input.hasFocus():
            self.color_input.setText(hx)
        self.hsv_readout.setText(
            f"h={self._hue:.0f}°  s={self._sat * 100:.0f}%  v={self._val * 100:.0f}%  ({hx})"
        )

    def _on_hue_preview(self, hue: float) -> None:
        self._hue = hue
        self.color_pad.set_hsv(self._hue, self._sat, self._val)
        self._update_color_preview()

    def _on_sv_preview(self, sat: float, val: float) -> None:
        self._sat = sat
        self._val = val
        self._update_color_preview()

    def _on_hue_commit(self, hue: float) -> None:
        self._hue = hue
        self.color_pad.set_hsv(self._hue, self._sat, self._val)
        self._update_color_preview()
        self._send_hsv()

    def _on_sv_commit(self, sat: float, val: float) -> None:
        self._sat = sat
        self._val = val
        self._update_color_preview()
        self._send_hsv()

    # --------------------------------------------------------------------------------------------------
    # Backend commands (non-blocking)
    # --------------------------------------------------------------------------------------------------
    def _set_busy(self, busy: bool) -> None:
        self._busy = busy
        self.refresh_btn.setEnabled(not busy and self._current_dev is not None)
        self.wake_btn.setEnabled(not busy and self._current_dev is not None)

    def _run_device_op(self, fn: Any, success_msg: str | None = None) -> None:
        if self._current_dev is None or self._busy:
            return
        self._set_busy(True)

        def _done(res: Any) -> None:
            if isinstance(res, dict) and "dps" in res:
                self.apply_status_payload(res)
            if success_msg:
                self.notify.emit(success_msg, False)

        self._runner.submit(
            fn,
            on_done=_done,
            on_error=lambda err: self.notify.emit(err, True),
            on_finally=lambda: self._set_busy(False),
        )

    def refresh_status(self) -> None:
        dev_id = self.current_device_id()
        if not dev_id:
            return
        self._run_device_op(lambda: backend.read_device_status(dev_id), "Device status refreshed.")

    def _on_wake(self) -> None:
        dev_id = self.current_device_id()
        if not dev_id or self._busy:
            return
        self._set_busy(True)
        self._runner.submit(
            lambda: backend.wake_device(dev_id),
            on_done=lambda msg: (self.notify.emit(str(msg), False), self.refresh_status()),
            on_error=lambda err: self.notify.emit(err, True),
            on_finally=lambda: self._set_busy(False),
        )

    def _on_power_toggled(self, checked: bool) -> None:
        dev_id = self.current_device_id()
        if not dev_id or self._syncing_ui:
            return
        self._run_device_op(
            lambda: backend.set_power(dev_id, checked),
            f"Power turned {'on' if checked else 'off'}.",
        )

    def _on_mode_clicked(self, mode_name: str) -> None:
        dev_id = self.current_device_id()
        if not dev_id or self._syncing_ui:
            return
        self._run_device_op(
            lambda: backend.set_mode(dev_id, mode_name),
            f"Mode set to {mode_name}.",
        )

    def _on_bright_committed(self) -> None:
        dev_id = self.current_device_id()
        if not dev_id or self._syncing_ui:
            return
        pct = self.bright_slider.value()
        self._run_device_op(
            lambda: backend.set_brightness(dev_id, pct),
            f"Level set to {pct}%.",
        )

    def _on_temp_committed(self) -> None:
        dev_id = self.current_device_id()
        if not dev_id or self._syncing_ui:
            return
        pct = self.temp_slider.value()
        self._run_device_op(
            lambda: backend.set_temperature(dev_id, pct),
            f"Colour temperature set to {pct}% cool.",
        )

    def _send_hsv(self) -> None:
        dev_id = self.current_device_id()
        if not dev_id or self._syncing_ui:
            return
        h, s, v = self._hue, self._sat, self._val
        self._run_device_op(
            lambda: backend.set_colour_hsv(dev_id, h, s, v),
            "Colour updated.",
        )

    def _on_swatch_picked(self, hex_color: str) -> None:
        try:
            h, s, v = re_lsc.color_spec_to_unit(hex_color)
        except ValueError:
            return
        self._hue, self._sat, self._val = h, s, v
        self.hue_bar.set_hue(h)
        self.color_pad.set_hsv(h, s, v)
        self._update_color_preview()
        self._send_hsv()

    def _on_color_text_apply(self) -> None:
        dev_id = self.current_device_id()
        spec = self.color_input.text().strip()
        if not dev_id or not spec:
            return
        try:
            h, s, v = re_lsc.color_spec_to_unit(spec)
        except ValueError as exc:
            self.notify.emit(str(exc), True)
            return
        self._hue, self._sat, self._val = h, s, v
        self.hue_bar.set_hue(h)
        self.color_pad.set_hsv(h, s, v)
        self._update_color_preview()
        self._send_hsv()

    def _on_open_color_dialog(self) -> None:
        r, g, b = colorsys.hsv_to_rgb(self._hue / 360.0, self._sat, self._val)
        initial = QtGui.QColor(int(round(r * 255)), int(round(g * 255)), int(round(b * 255)))
        chosen = QtWidgets.QColorDialog.getColor(initial, self, "Choose Light Colour")
        if chosen.isValid():
            self._on_swatch_picked(chosen.name())

    def _on_raw_send(self) -> None:
        dev_id = self.current_device_id()
        if not dev_id:
            return
        raw_val = self.raw_val_edit.text().strip()
        if not raw_val:
            self.notify.emit("Enter a value to write to the data point.", True)
            return
        idx = self.raw_key_combo.currentIndex()
        data = self.raw_key_combo.itemData(idx)
        text = self.raw_key_combo.currentText().strip()
        if data and self.raw_key_combo.itemText(idx) == text:
            dp_id, code = data
            key = code or dp_id
            by_code = bool(code)
        else:
            key = text
            by_code = not key.isdigit()
        if not key:
            self.notify.emit("Specify a DP ID or schema code.", True)
            return
        self._run_device_op(
            lambda: backend.set_raw_dp(dev_id, key, raw_val, by_code=by_code),
            f"Wrote {key} = {raw_val}.",
        )

    def _on_save_preset(self) -> None:
        dev_id = self.current_device_id()
        if not dev_id or self._busy:
            return
        name, ok = QtWidgets.QInputDialog.getText(self, "Save Preset", "Preset name:")
        if not ok or not name.strip():
            return
        clean = name.strip()
        self._set_busy(True)
        self._runner.submit(
            lambda: backend.save_live_profile(clean, dev_id),
            on_done=lambda _p: (self.profiles_changed.emit(), self.notify.emit(f"Saved preset '{clean}'.", False)),
            on_error=lambda err: self.notify.emit(err, True),
            on_finally=lambda: self._set_busy(False),
        )

    def _on_apply_random(self) -> None:
        dev_id = self.current_device_id()
        if not dev_id or self._busy:
            return
        self._set_busy(True)

        def _done(res: dict[str, Any]) -> None:
            if "dps" in res:
                self.apply_status_payload(res)
            self.notify.emit(f"Applied random preset '{res.get('name', '?')}'.", False)

        self._runner.submit(
            lambda: backend.apply_random_saved_profile(dev_id),
            on_done=_done,
            on_error=lambda err: self.notify.emit(err, True),
            on_finally=lambda: self._set_busy(False),
        )
