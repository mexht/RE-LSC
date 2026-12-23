"""Presets & Profiles page: save, define, edit, randomize, shuffle, startup default, import/export."""
from __future__ import annotations

import colorsys
import json
import time
from typing import Any

import re_lsc

from .. import backend
from ..qt_compat import QtCore, QtGui, QtWidgets, Signal
from ..widgets import SectionCard, make_scroll_page, theme_icon


class DefinePresetDialog(QtWidgets.QDialog):
    """Dialog to create or edit a static light preset (matches `re-lsc profile define`)."""

    def __init__(
        self,
        devices: list[dict[str, Any]],
        existing: dict[str, Any] | None = None,
        parent: QtWidgets.QWidget | None = None,
    ) -> None:
        super().__init__(parent)
        self.setWindowTitle("Edit Preset" if existing else "New Preset")
        self.setMinimumWidth(460)
        self._devices = devices

        layout = QtWidgets.QVBoxLayout(self)
        layout.setSpacing(10)

        form = QtWidgets.QFormLayout()
        form.setSpacing(8)

        self.name_edit = QtWidgets.QLineEdit(str(existing.get("name", "")) if existing else "")
        self.name_edit.setPlaceholderText("e.g. Movie Night, Reading, Warm White")
        form.addRow("Name:", self.name_edit)

        self.dev_combo = QtWidgets.QComboBox()
        self.dev_combo.addItem("(Any compatible device)", None)
        saved_dev_id = (existing.get("savedFrom") or {}).get("id") if existing else None
        for dev in devices:
            self.dev_combo.addItem(dev["name"], dev["id"])
            if saved_dev_id and dev["id"] == saved_dev_id:
                self.dev_combo.setCurrentIndex(self.dev_combo.count() - 1)
        form.addRow("Target device:", self.dev_combo)

        self.power_combo = QtWidgets.QComboBox()
        self.power_combo.addItem("Unchanged", None)
        self.power_combo.addItem("On", True)
        self.power_combo.addItem("Off", False)
        if existing and "power" in existing:
            self.power_combo.setCurrentIndex(1 if existing["power"] else 2)
        form.addRow("Power:", self.power_combo)

        self.mode_edit = QtWidgets.QComboBox()
        self.mode_edit.setEditable(True)
        for m in ("", "colour", "white", "scene", "music"):
            self.mode_edit.addItem(m)
        if existing and existing.get("mode"):
            self.mode_edit.setCurrentText(str(existing["mode"]))
        form.addRow("Work mode:", self.mode_edit)

        # Colour row
        col_row = QtWidgets.QHBoxLayout()
        self.use_color = QtWidgets.QCheckBox("Set colour")
        self.color_edit = QtWidgets.QLineEdit("#3daee9")
        self.color_pick_btn = QtWidgets.QPushButton("Pick…")
        self.color_pick_btn.clicked.connect(self._pick_color)
        col_row.addWidget(self.use_color)
        col_row.addWidget(self.color_edit, 1)
        col_row.addWidget(self.color_pick_btn)
        if existing and isinstance(existing.get("colour"), dict):
            c = existing["colour"]
            r, g, b = colorsys.hsv_to_rgb(
                float(c.get("h", 0)) / 360.0,
                float(c.get("s", 1000)) / 1000.0,
                float(c.get("v", 1000)) / 1000.0,
            )
            self.use_color.setChecked(True)
            self.color_edit.setText(f"#{int(round(r * 255)):02x}{int(round(g * 255)):02x}{int(round(b * 255)):02x}")
        form.addRow("Colour:", col_row)

        # Brightness row
        br_row = QtWidgets.QHBoxLayout()
        self.use_bright = QtWidgets.QCheckBox("Set brightness")
        self.bright_spin = QtWidgets.QSpinBox()
        self.bright_spin.setRange(0, 100)
        self.bright_spin.setSuffix("%")
        self.bright_spin.setValue(75)
        br_row.addWidget(self.use_bright)
        br_row.addWidget(self.bright_spin)
        br_row.addStretch(1)
        if existing and existing.get("brightness_pct") is not None:
            self.use_bright.setChecked(True)
            self.bright_spin.setValue(int(existing["brightness_pct"]))
        form.addRow("Brightness:", br_row)

        # Temperature row
        tp_row = QtWidgets.QHBoxLayout()
        self.use_temp = QtWidgets.QCheckBox("Set colour temp")
        self.temp_spin = QtWidgets.QSpinBox()
        self.temp_spin.setRange(0, 100)
        self.temp_spin.setSuffix("% cool")
        self.temp_spin.setValue(30)
        tp_row.addWidget(self.use_temp)
        tp_row.addWidget(self.temp_spin)
        tp_row.addStretch(1)
        if existing and existing.get("temperature_pct") is not None:
            self.use_temp.setChecked(True)
            self.temp_spin.setValue(int(existing["temperature_pct"]))
        form.addRow("Temperature:", tp_row)

        self.raw_edit = QtWidgets.QPlainTextEdit()
        self.raw_edit.setPlaceholderText("Optional extra raw DPs, one per line:\nlightpixel_number_set=88\n53=88")
        self.raw_edit.setMaximumHeight(80)
        if existing and existing.get("raw"):
            lines = []
            for entry in existing["raw"]:
                if isinstance(entry, dict):
                    key = entry.get("code") or entry.get("id")
                    val = entry.get("value")
                    val_str = json.dumps(val) if not isinstance(val, str) else val
                    lines.append(f"{key}={val_str}")
            self.raw_edit.setPlainText("\n".join(lines))
        form.addRow("Extra raw DPs:", self.raw_edit)

        layout.addLayout(form)

        buttons = QtWidgets.QDialogButtonBox(
            QtWidgets.QDialogButtonBox.StandardButton.Save | QtWidgets.QDialogButtonBox.StandardButton.Cancel
        )
        buttons.accepted.connect(self.accept)
        buttons.rejected.connect(self.reject)
        layout.addWidget(buttons)

    def _pick_color(self) -> None:
        current = QtGui.QColor(self.color_edit.text().strip())
        chosen = QtWidgets.QColorDialog.getColor(current if current.isValid() else QtGui.QColor("#3daee9"), self)
        if chosen.isValid():
            self.use_color.setChecked(True)
            self.color_edit.setText(chosen.name())

    def to_kwargs(self) -> dict[str, Any]:
        colour_hsv = None
        if self.use_color.isChecked():
            h, s, v = re_lsc.color_spec_to_unit(self.color_edit.text().strip())
            colour_hsv = (int(round(h)), int(round(s * 1000)), int(round(v * 1000)))
        raw_lines = [ln.strip() for ln in self.raw_edit.toPlainText().splitlines() if ln.strip()]
        return {
            "name": self.name_edit.text().strip(),
            "device_id": self.dev_combo.currentData(),
            "power": self.power_combo.currentData(),
            "mode": self.mode_edit.currentText().strip() or None,
            "colour_hsv": colour_hsv,
            "brightness_pct": self.bright_spin.value() if self.use_bright.isChecked() else None,
            "temperature_pct": self.temp_spin.value() if self.use_temp.isChecked() else None,
            "raw_specs": raw_lines or None,
        }


class PresetsPage(QtWidgets.QWidget):
    """Manage saved static and ambilight presets, randomizer, startup default, import/export."""

    notify = Signal(str, bool)
    profiles_changed = Signal()
    ambilight_state_changed = Signal()
    status_updated = Signal(dict)

    def __init__(self, runner: backend.TaskRunner, parent: QtWidgets.QWidget | None = None) -> None:
        super().__init__(parent)
        self._runner = runner
        self._devices: list[dict[str, Any]] = []
        self._profiles: dict[str, dict[str, Any]] = {}
        self._startup_name: str | None = None
        self._busy = False

        outer = QtWidgets.QVBoxLayout(self)
        outer.setContentsMargins(0, 0, 0, 0)

        content = QtWidgets.QWidget()
        root = QtWidgets.QVBoxLayout(content)
        root.setContentsMargins(20, 18, 20, 20)
        root.setSpacing(14)

        # Header
        header = QtWidgets.QHBoxLayout()
        title = QtWidgets.QLabel("Presets")
        title.setObjectName("PageTitle")
        header.addWidget(title)
        header.addStretch(1)
        header.addWidget(QtWidgets.QLabel("Target:"))
        self.device_combo = QtWidgets.QComboBox()
        self.device_combo.setMinimumWidth(180)
        header.addWidget(self.device_combo)
        root.addLayout(header)

        # Create / Randomize / Transfer toolbar card
        actions_card = SectionCard()
        top_actions = QtWidgets.QHBoxLayout()
        top_actions.setSpacing(8)
        self.save_live_btn = QtWidgets.QPushButton(theme_icon("document-save"), "Save Live State…")
        self.save_live_btn.clicked.connect(self._on_save_live)
        self.new_btn = QtWidgets.QPushButton(theme_icon("list-add"), "Define Preset…")
        self.new_btn.clicked.connect(self._on_define_new)
        self.random_new_btn = QtWidgets.QPushButton(theme_icon("roll", "view-refresh"), "Random Preset")
        self.random_new_btn.clicked.connect(self._on_create_random)
        self.shuffle_btn = QtWidgets.QPushButton(theme_icon("media-playlist-shuffle"), "Apply Random")
        self.shuffle_btn.clicked.connect(self._on_apply_random)
        top_actions.addWidget(self.save_live_btn)
        top_actions.addWidget(self.new_btn)
        top_actions.addWidget(self.random_new_btn)
        top_actions.addWidget(self.shuffle_btn)
        top_actions.addStretch(1)
        actions_card.body_layout().addLayout(top_actions)

        io_row = QtWidgets.QHBoxLayout()
        io_row.setSpacing(8)
        self.import_btn = QtWidgets.QPushButton(theme_icon("document-import", "document-open"), "Import JSON…")
        self.import_btn.clicked.connect(self._on_import)
        self.export_btn = QtWidgets.QPushButton(theme_icon("document-export", "document-save-as"), "Export JSON…")
        self.export_btn.clicked.connect(self._on_export)
        io_row.addWidget(self.import_btn)
        io_row.addWidget(self.export_btn)
        io_row.addStretch(1)
        actions_card.body_layout().addLayout(io_row)
        root.addWidget(actions_card)

        # Saved presets list card
        list_card = SectionCard("Saved Presets", "Double-click a preset to apply it immediately.")
        ll = list_card.body_layout()

        self.preset_list = QtWidgets.QListWidget()
        self.preset_list.setMinimumHeight(240)
        self.preset_list.setIconSize(QtCore.QSize(18, 18))
        self.preset_list.setAlternatingRowColors(True)
        self.preset_list.setWordWrap(True)
        self.preset_list.setHorizontalScrollBarPolicy(QtCore.Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        self.preset_list.itemSelectionChanged.connect(self._update_selection_buttons)
        self.preset_list.itemDoubleClicked.connect(lambda _item: self._on_apply_selected())
        ll.addWidget(self.preset_list)

        self.detail_label = QtWidgets.QLabel("Select a preset to inspect or apply.")
        self.detail_label.setObjectName("MutedLabel")
        self.detail_label.setWordWrap(True)
        ll.addWidget(self.detail_label)

        sel_row = QtWidgets.QHBoxLayout()
        sel_row.setSpacing(8)
        self.apply_btn = QtWidgets.QPushButton(theme_icon("dialog-ok-apply", "media-playback-start"), "Apply")
        self.apply_btn.clicked.connect(self._on_apply_selected)
        self.edit_btn = QtWidgets.QPushButton(theme_icon("document-edit"), "Edit…")
        self.edit_btn.clicked.connect(self._on_edit_selected)
        self.startup_btn = QtWidgets.QPushButton(theme_icon("rating", "emblem-favorite"), "Set as Startup")
        self.startup_btn.clicked.connect(self._on_toggle_startup)
        self.json_btn = QtWidgets.QPushButton(theme_icon("code-context", "document-preview"), "JSON")
        self.json_btn.clicked.connect(self._on_show_json)
        self.delete_btn = QtWidgets.QPushButton(theme_icon("edit-delete"), "Delete")
        self.delete_btn.clicked.connect(self._on_delete_selected)

        for btn in (self.apply_btn, self.edit_btn, self.startup_btn, self.json_btn, self.delete_btn):
            sel_row.addWidget(btn)
        sel_row.addStretch(1)
        ll.addLayout(sel_row)
        root.addWidget(list_card)
        root.addStretch(1)

        outer.addWidget(make_scroll_page(content))
        self._update_selection_buttons()

    # --------------------------------------------------------------------------------------------------
    # Data refresh
    # --------------------------------------------------------------------------------------------------
    def reload_all(self, preferred_device_id: str | None = None) -> None:
        self._devices = backend.list_devices()
        prev_dev = preferred_device_id or self.device_combo.currentData()
        self.device_combo.clear()
        for dev in self._devices:
            self.device_combo.addItem(dev["name"], dev["id"])
        if prev_dev:
            for i in range(self.device_combo.count()):
                if self.device_combo.itemData(i) == prev_dev:
                    self.device_combo.setCurrentIndex(i)
                    break

        has_dev = bool(self._devices)
        self.save_live_btn.setEnabled(has_dev)
        self.random_new_btn.setEnabled(has_dev)
        self.shuffle_btn.setEnabled(has_dev)

        selected_before = self._selected_name()
        self._profiles, self._startup_name = backend.list_profiles()
        self.preset_list.clear()

        for name in sorted(self._profiles, key=str.lower):
            profile = self._profiles[name]
            is_startup = bool(self._startup_name and name.lower() == self._startup_name.lower())
            star = "  ★ startup" if is_startup else ""
            summary = re_lsc.profile_summary(profile)
            item = QtWidgets.QListWidgetItem(f"{name}{star}\n{summary}")
            item.setData(QtCore.Qt.ItemDataRole.UserRole, name)
            item.setIcon(self._swatch_icon(profile))
            self.preset_list.addItem(item)
            if selected_before and name == selected_before:
                self.preset_list.setCurrentItem(item)

        self._update_selection_buttons()

    def _swatch_icon(self, profile: dict[str, Any]) -> QtGui.QIcon:
        pm = QtGui.QPixmap(16, 16)
        pm.fill(QtCore.Qt.GlobalColor.transparent)
        painter = QtGui.QPainter(pm)
        painter.setRenderHint(QtGui.QPainter.RenderHint.Antialiasing)
        if profile.get("kind") == "ambilight":
            grad = QtGui.QLinearGradient(0, 0, 16, 16)
            grad.setColorAt(0.0, QtGui.QColor("#3daee9"))
            grad.setColorAt(0.5, QtGui.QColor("#2ecc71"))
            grad.setColorAt(1.0, QtGui.QColor("#f39c12"))
            painter.setBrush(grad)
        elif isinstance(profile.get("colour"), dict):
            c = profile["colour"]
            r, g, b = colorsys.hsv_to_rgb(
                float(c.get("h", 0)) / 360.0,
                float(c.get("s", 1000)) / 1000.0,
                max(0.25, float(c.get("v", 1000)) / 1000.0),
            )
            painter.setBrush(QtGui.QColor(int(r * 255), int(g * 255), int(b * 255)))
        elif profile.get("power") is False:
            painter.setBrush(QtGui.QColor("#555a60"))
        else:
            painter.setBrush(QtGui.QColor("#ffd6a5"))
        painter.setPen(QtGui.QPen(QtGui.QColor(128, 128, 128, 140), 1.0))
        painter.drawEllipse(1, 1, 14, 14)
        painter.end()
        return QtGui.QIcon(pm)

    def _selected_name(self) -> str | None:
        item = self.preset_list.currentItem()
        return item.data(QtCore.Qt.ItemDataRole.UserRole) if item else None

    def _update_selection_buttons(self) -> None:
        name = self._selected_name()
        has_sel = name is not None and name in self._profiles
        self.apply_btn.setEnabled(has_sel and not self._busy and bool(self._devices))
        self.json_btn.setEnabled(has_sel)
        self.delete_btn.setEnabled(has_sel and not self._busy)
        self.startup_btn.setEnabled(has_sel and not self._busy)

        if has_sel and name:
            profile = self._profiles[name]
            is_ambi = profile.get("kind") == "ambilight"
            self.edit_btn.setEnabled(not is_ambi and not self._busy)
            is_startup = bool(self._startup_name and name.lower() == self._startup_name.lower())
            self.startup_btn.setText("Clear Startup" if is_startup else "Set as Startup")
            origin = (profile.get("savedFrom") or {}).get("name") or "—"
            stamp = profile.get("updatedAt")
            ts = time.strftime("%Y-%m-%d %H:%M", time.localtime(stamp)) if isinstance(stamp, (int, float)) else "—"
            self.detail_label.setText(f"{name}  ·  origin: {origin}  ·  updated: {ts}")
        else:
            self.edit_btn.setEnabled(False)
            self.startup_btn.setText("Set as Startup")
            self.detail_label.setText(
                "No presets saved yet." if not self._profiles else "Select a preset to apply, inspect, or delete."
            )

    # --------------------------------------------------------------------------------------------------
    # Actions
    # --------------------------------------------------------------------------------------------------
    def _set_busy(self, busy: bool) -> None:
        self._busy = busy
        self._update_selection_buttons()

    def _on_apply_selected(self) -> None:
        name = self._selected_name()
        dev_id = self.device_combo.currentData()
        if not name or self._busy:
            return
        self._set_busy(True)

        def _done(res: dict[str, Any]) -> None:
            if res.get("kind") == "ambilight":
                self.ambilight_state_changed.emit()
                self.notify.emit(f"Started ambilight preset '{name}' (pid {res.get('pid')}).", False)
            else:
                self.status_updated.emit(res)
                self.notify.emit(f"Applied preset '{name}' to {res['device']['name']}.", False)

        self._runner.submit(
            lambda: backend.apply_saved_profile(name, dev_id),
            on_done=_done,
            on_error=lambda err: self.notify.emit(err, True),
            on_finally=lambda: self._set_busy(False),
        )

    def _on_save_live(self) -> None:
        dev_id = self.device_combo.currentData()
        if not dev_id or self._busy:
            return
        name, ok = QtWidgets.QInputDialog.getText(self, "Save Live State", "Preset name:")
        if not ok or not name.strip():
            return
        clean = name.strip()
        self._set_busy(True)
        self._runner.submit(
            lambda: backend.save_live_profile(clean, dev_id),
            on_done=lambda _p: (self.reload_all(), self.profiles_changed.emit(), self.notify.emit(f"Saved preset '{clean}'.", False)),
            on_error=lambda err: self.notify.emit(err, True),
            on_finally=lambda: self._set_busy(False),
        )

    def _on_define_new(self) -> None:
        dlg = DefinePresetDialog(self._devices, None, self)
        if dlg.exec() != QtWidgets.QDialog.DialogCode.Accepted:
            return
        try:
            kwargs = dlg.to_kwargs()
            prof = backend.save_defined_profile(**kwargs)
            self.reload_all()
            self.profiles_changed.emit()
            self.notify.emit(f"Saved preset '{prof['name']}'.", False)
        except Exception as exc:
            self.notify.emit(str(exc), True)

    def _on_edit_selected(self) -> None:
        name = self._selected_name()
        if not name or name not in self._profiles:
            return
        existing = self._profiles[name]
        if existing.get("kind") == "ambilight":
            self.notify.emit("Edit ambilight presets from the Ambilight page.", False)
            return
        dlg = DefinePresetDialog(self._devices, existing, self)
        if dlg.exec() != QtWidgets.QDialog.DialogCode.Accepted:
            return
        try:
            kwargs = dlg.to_kwargs()
            prof = backend.save_defined_profile(**kwargs)
            if prof["name"] != name:
                backend.delete_profile(name)
            self.reload_all()
            self.profiles_changed.emit()
            self.notify.emit(f"Updated preset '{prof['name']}'.", False)
        except Exception as exc:
            self.notify.emit(str(exc), True)

    def _on_create_random(self) -> None:
        dev_id = self.device_combo.currentData()
        if not dev_id:
            return
        try:
            preview = backend.create_random_profile(dev_id, preview=True)
        except Exception as exc:
            self.notify.emit(str(exc), True)
            return
        name, ok = QtWidgets.QInputDialog.getText(
            self,
            "Save Random Preset",
            f"Generated: {re_lsc.profile_summary(preview)}\n\nPreset name:",
            text=preview["name"],
        )
        if not ok or not name.strip():
            return
        clean = name.strip()
        preview["name"] = clean
        config = backend.load_config()
        re_lsc._profiles(config)[clean] = preview
        backend.save_config(config)
        self.reload_all()
        self.profiles_changed.emit()
        self.notify.emit(f"Created random preset '{clean}'.", False)

    def _on_apply_random(self) -> None:
        dev_id = self.device_combo.currentData()
        if not dev_id or self._busy:
            return
        self._set_busy(True)
        self._runner.submit(
            lambda: backend.apply_random_saved_profile(dev_id),
            on_done=lambda res: (
                self.status_updated.emit(res),
                self.notify.emit(f"Applied random preset '{res.get('name', '?')}'.", False),
            ),
            on_error=lambda err: self.notify.emit(err, True),
            on_finally=lambda: self._set_busy(False),
        )

    def _on_toggle_startup(self) -> None:
        name = self._selected_name()
        if not name:
            return
        is_startup = bool(self._startup_name and name.lower() == self._startup_name.lower())
        try:
            backend.set_startup_preset(None if is_startup else name)
            self.reload_all()
            self.profiles_changed.emit()
            msg = "Cleared startup preset." if is_startup else f"Set '{name}' as startup preset."
            self.notify.emit(msg, False)
        except Exception as exc:
            self.notify.emit(str(exc), True)

    def _on_show_json(self) -> None:
        name = self._selected_name()
        if not name or name not in self._profiles:
            return
        dlg = QtWidgets.QDialog(self)
        dlg.setWindowTitle(f"Preset JSON — {name}")
        dlg.resize(500, 380)
        lay = QtWidgets.QVBoxLayout(dlg)
        view = QtWidgets.QPlainTextEdit(json.dumps(self._profiles[name], indent=2, ensure_ascii=False))
        view.setReadOnly(True)
        lay.addWidget(view)
        btn = QtWidgets.QDialogButtonBox(QtWidgets.QDialogButtonBox.StandardButton.Close)
        btn.rejected.connect(dlg.close)
        lay.addWidget(btn)
        dlg.exec()

    def _on_delete_selected(self) -> None:
        name = self._selected_name()
        if not name:
            return
        ans = QtWidgets.QMessageBox.question(
            self,
            "Delete Preset",
            f"Delete saved preset '{name}'?",
            QtWidgets.QMessageBox.StandardButton.Yes | QtWidgets.QMessageBox.StandardButton.No,
        )
        if ans != QtWidgets.QMessageBox.StandardButton.Yes:
            return
        try:
            was_startup = backend.delete_profile(name)
            self.reload_all()
            self.profiles_changed.emit()
            extra = " (was startup default)" if was_startup else ""
            self.notify.emit(f"Deleted preset '{name}'{extra}.", False)
        except Exception as exc:
            self.notify.emit(str(exc), True)

    def _on_import(self) -> None:
        path, _ = QtWidgets.QFileDialog.getOpenFileName(
            self, "Import Profiles JSON", str(backend.config_path().parent), "JSON Files (*.json);;All Files (*)"
        )
        if not path:
            return
        try:
            count, updated = backend.import_profiles_file(path)
            self.reload_all()
            self.profiles_changed.emit()
            self.notify.emit(f"Imported {count} preset(s) ({updated} overwritten).", False)
        except Exception as exc:
            self.notify.emit(str(exc), True)

    def _on_export(self) -> None:
        path, _ = QtWidgets.QFileDialog.getSaveFileName(
            self, "Export Profiles JSON", str(backend.config_path().parent / "relsc-profiles.json"), "JSON Files (*.json)"
        )
        if not path:
            return
        try:
            count = backend.export_profiles_file(path)
            self.notify.emit(f"Exported {count} preset(s) to {path}.", False)
        except Exception as exc:
            self.notify.emit(str(exc), True)
