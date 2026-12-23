"""Devices page: manage configured lights, edit LAN IP/version, LAN scan, JSON import & ADB pull."""
from __future__ import annotations

from typing import Any

import re_lsc

from .. import backend
from ..qt_compat import QtCore, QtWidgets, Signal
from ..widgets import SectionCard, make_scroll_page, theme_icon


class EditDeviceDialog(QtWidgets.QDialog):
    """Edit cached name, IP address, and Tuya protocol version (`re-lsc set`)."""

    def __init__(self, dev: dict[str, Any], parent: QtWidgets.QWidget | None = None) -> None:
        super().__init__(parent)
        self.setWindowTitle(f"Edit Device — {dev['name']}")
        self.setMinimumWidth(380)
        lay = QtWidgets.QVBoxLayout(self)

        form = QtWidgets.QFormLayout()
        form.setSpacing(8)
        self.name_edit = QtWidgets.QLineEdit(str(dev.get("name", "")))
        self.ip_edit = QtWidgets.QLineEdit(str(dev.get("ip") or ""))
        self.ip_edit.setPlaceholderText("e.g. 192.168.1.50 (blank = auto-discover)")
        self.ver_combo = QtWidgets.QComboBox()
        self.ver_combo.addItem("Auto-detect", "")
        for ver in ("3.5", "3.4", "3.3", "3.1"):
            self.ver_combo.addItem(f"Tuya {ver}", ver)
        cur_ver = str(dev.get("version") or "")
        for i in range(self.ver_combo.count()):
            if self.ver_combo.itemData(i) == cur_ver:
                self.ver_combo.setCurrentIndex(i)
                break

        form.addRow("Device ID:", QtWidgets.QLabel(str(dev["id"])))
        form.addRow("Name:", self.name_edit)
        form.addRow("LAN IP:", self.ip_edit)
        form.addRow("Protocol:", self.ver_combo)
        lay.addLayout(form)

        buttons = QtWidgets.QDialogButtonBox(
            QtWidgets.QDialogButtonBox.StandardButton.Save | QtWidgets.QDialogButtonBox.StandardButton.Cancel
        )
        buttons.accepted.connect(self.accept)
        buttons.rejected.connect(self.reject)
        lay.addWidget(buttons)


class DevicesPage(QtWidgets.QWidget):
    """Device onboarding (JSON import / ADB pull), LAN discovery, and device configuration."""

    notify = Signal(str, bool)
    devices_changed = Signal()

    def __init__(self, runner: backend.TaskRunner, parent: QtWidgets.QWidget | None = None) -> None:
        super().__init__(parent)
        self._runner = runner
        self._devices: list[dict[str, Any]] = []
        self._scan_results: list[tuple[str, dict[str, Any]]] = []
        self._busy = False

        outer = QtWidgets.QVBoxLayout(self)
        outer.setContentsMargins(0, 0, 0, 0)

        content = QtWidgets.QWidget()
        root = QtWidgets.QVBoxLayout(content)
        root.setContentsMargins(20, 18, 20, 20)
        root.setSpacing(14)

        title = QtWidgets.QLabel("Devices")
        title.setObjectName("PageTitle")
        root.addWidget(title)

        # Configured devices table
        dev_card = SectionCard(
            "Configured Lights",
            "Stored locally in ~/.config/re-lsc/config.json (mode 0600). All control runs over your LAN.",
        )
        dl = dev_card.body_layout()
        self.dev_table = QtWidgets.QTableWidget(0, 5)
        self.dev_table.setHorizontalHeaderLabels(["Name", "Device ID", "LAN IP", "Protocol", "Capabilities"])
        self.dev_table.horizontalHeader().setStretchLastSection(True)
        self.dev_table.setSelectionBehavior(QtWidgets.QAbstractItemView.SelectionBehavior.SelectRows)
        self.dev_table.setSelectionMode(QtWidgets.QAbstractItemView.SelectionMode.SingleSelection)
        self.dev_table.setEditTriggers(QtWidgets.QAbstractItemView.EditTrigger.NoEditTriggers)
        self.dev_table.setMinimumHeight(140)
        self.dev_table.itemDoubleClicked.connect(lambda _i: self._on_edit_device())
        dl.addWidget(self.dev_table)

        dev_btns = QtWidgets.QHBoxLayout()
        self.edit_btn = QtWidgets.QPushButton(theme_icon("document-edit"), "Edit IP / Version / Name…")
        self.edit_btn.clicked.connect(self._on_edit_device)
        dev_btns.addWidget(self.edit_btn)
        dev_btns.addStretch(1)
        self.cfg_path_label = QtWidgets.QLabel(str(backend.config_path()))
        self.cfg_path_label.setObjectName("MutedLabel")
        dev_btns.addWidget(self.cfg_path_label)
        dl.addLayout(dev_btns)
        root.addWidget(dev_card)

        # Import & ADB Pull card
        imp_card = SectionCard(
            "Import from RE-LSC Android App",
            "In RE-LSC Local → Devices → Export for Linux, then import the JSON file or pull directly over USB ADB.",
        )
        il = imp_card.body_layout()

        json_row = QtWidgets.QHBoxLayout()
        self.import_btn = QtWidgets.QPushButton(theme_icon("document-import", "document-open"), "Import relsc-export.json…")
        self.import_btn.clicked.connect(self._on_import_json)
        json_row.addWidget(self.import_btn)
        json_row.addStretch(1)
        il.addLayout(json_row)

        adb_row = QtWidgets.QHBoxLayout()
        adb_row.setSpacing(8)
        self.adb_combo = QtWidgets.QComboBox()
        self.adb_combo.setMinimumWidth(210)
        self.adb_refresh_btn = QtWidgets.QPushButton(theme_icon("view-refresh"), "")
        self.adb_refresh_btn.setToolTip("Refresh connected ADB phones")
        self.adb_refresh_btn.clicked.connect(self.refresh_adb_devices)
        self.adb_remote_edit = QtWidgets.QLineEdit(re_lsc.ANDROID_EXPORT_PATH)
        self.adb_remote_edit.setToolTip("Export path on Android phone")
        self.adb_pull_btn = QtWidgets.QPushButton(theme_icon("phone", "download"), "ADB Pull + Import")
        self.adb_pull_btn.clicked.connect(self._on_adb_pull)
        adb_row.addWidget(self.adb_combo)
        adb_row.addWidget(self.adb_refresh_btn)
        adb_row.addWidget(self.adb_remote_edit, 1)
        adb_row.addWidget(self.adb_pull_btn)
        il.addLayout(adb_row)
        root.addWidget(imp_card)

        # LAN scan card
        scan_card = SectionCard(
            "LAN Broadcast Discovery",
            "Listen for Tuya UDP broadcasts (ports 6666/6667/7000) to find device IP addresses and protocol versions.",
        )
        scl = scan_card.body_layout()
        scan_bar = QtWidgets.QHBoxLayout()
        scan_bar.setSpacing(8)
        scan_bar.addWidget(QtWidgets.QLabel("Listen duration:"))
        self.scan_wait_spin = QtWidgets.QSpinBox()
        self.scan_wait_spin.setRange(2, 30)
        self.scan_wait_spin.setValue(8)
        self.scan_wait_spin.setSuffix(" s")
        self.scan_btn = QtWidgets.QPushButton(theme_icon("network-wired", "edit-find"), "Scan LAN")
        self.scan_btn.clicked.connect(self._on_scan_lan)
        self.apply_scan_btn = QtWidgets.QPushButton("Apply IP/Version to Matching Device")
        self.apply_scan_btn.setEnabled(False)
        self.apply_scan_btn.clicked.connect(self._on_apply_scan_hit)
        scan_bar.addWidget(self.scan_wait_spin)
        scan_bar.addWidget(self.scan_btn)
        scan_bar.addStretch(1)
        scan_bar.addWidget(self.apply_scan_btn)
        scl.addLayout(scan_bar)

        self.scan_table = QtWidgets.QTableWidget(0, 4)
        self.scan_table.setHorizontalHeaderLabels(["IP Address", "Device ID", "Protocol", "Product Key"])
        self.scan_table.horizontalHeader().setStretchLastSection(True)
        self.scan_table.setSelectionBehavior(QtWidgets.QAbstractItemView.SelectionBehavior.SelectRows)
        self.scan_table.setSelectionMode(QtWidgets.QAbstractItemView.SelectionMode.SingleSelection)
        self.scan_table.setEditTriggers(QtWidgets.QAbstractItemView.EditTrigger.NoEditTriggers)
        self.scan_table.setMaximumHeight(160)
        self.scan_table.itemSelectionChanged.connect(
            lambda: self.apply_scan_btn.setEnabled(self.scan_table.currentRow() >= 0)
        )
        scl.addWidget(self.scan_table)
        root.addWidget(scan_card)

        root.addStretch(1)
        outer.addWidget(make_scroll_page(content))
        self.adb_combo.addItem("(Auto — click refresh to list phones)", None)

    def reload_devices(self) -> None:
        self._devices = backend.list_devices()
        self.cfg_path_label.setText(str(backend.config_path()))
        self.dev_table.setRowCount(len(self._devices))
        for row, dev in enumerate(self._devices):
            vals = (
                dev.get("name", ""),
                dev.get("id", ""),
                dev.get("ip") or "auto",
                f"Tuya {dev['version']}" if dev.get("version") else "auto",
                re_lsc.describe_kind(dev),
            )
            for col, text in enumerate(vals):
                self.dev_table.setItem(row, col, QtWidgets.QTableWidgetItem(str(text)))
        self.dev_table.resizeColumnsToContents()
        self.edit_btn.setEnabled(bool(self._devices))

    def refresh_adb_devices(self) -> None:
        self.adb_refresh_btn.setEnabled(False)

        def _done(found: list[tuple[str, str]]) -> None:
            self.adb_combo.clear()
            if not found:
                self.adb_combo.addItem("(Default / auto ADB device)", None)
            else:
                self.adb_combo.addItem("(Auto — single connected phone)", None)
                for serial, label in found:
                    self.adb_combo.addItem(label, serial)

        self._runner.submit(
            backend.list_adb_devices,
            on_done=_done,
            on_finally=lambda: self.adb_refresh_btn.setEnabled(True),
        )

    def _on_edit_device(self) -> None:
        row = self.dev_table.currentRow()
        if row < 0 and self._devices:
            row = 0
        if row < 0 or row >= len(self._devices):
            return
        dev = self._devices[row]
        dlg = EditDeviceDialog(dev, self)
        if dlg.exec() != QtWidgets.QDialog.DialogCode.Accepted:
            return
        try:
            updated = backend.update_device_settings(
                dev["id"],
                name=dlg.name_edit.text().strip() or dev["name"],
                ip=dlg.ip_edit.text().strip(),
                version=dlg.ver_combo.currentData() or "",
            )
            self.reload_devices()
            self.devices_changed.emit()
            self.notify.emit(f"Updated {updated['name']}.", False)
        except Exception as exc:
            self.notify.emit(str(exc), True)

    def _on_import_json(self) -> None:
        path, _ = QtWidgets.QFileDialog.getOpenFileName(
            self, "Import RE-LSC Export", str(backend.repo_root()), "JSON Files (*.json);;All Files (*)"
        )
        if not path:
            return
        try:
            devs = backend.import_devices_file(path)
            self.reload_devices()
            self.devices_changed.emit()
            self.notify.emit(f"Imported {len(devs)} device(s).", False)
        except Exception as exc:
            self.notify.emit(str(exc), True)

    def _on_adb_pull(self) -> None:
        if self._busy:
            return
        serial = self.adb_combo.currentData()
        remote = self.adb_remote_edit.text().strip() or re_lsc.ANDROID_EXPORT_PATH
        self._busy = True
        self.adb_pull_btn.setEnabled(False)
        self._runner.submit(
            lambda: backend.pull_devices_adb(serial=serial, remote=remote),
            on_done=lambda devs: (
                self.reload_devices(),
                self.devices_changed.emit(),
                self.notify.emit(f"Pulled and imported {len(devs)} device(s) via ADB.", False),
            ),
            on_error=lambda err: self.notify.emit(err, True),
            on_finally=lambda: (setattr(self, "_busy", False), self.adb_pull_btn.setEnabled(True)),
        )

    def _on_scan_lan(self) -> None:
        if self._busy:
            return
        wait = self.scan_wait_spin.value()
        self._busy = True
        self.scan_btn.setEnabled(False)
        self.scan_btn.setText(f"Scanning ({wait}s)…")

        def _done(found: dict[str, dict[str, Any]]) -> None:
            self._scan_results = sorted(found.items())
            self.scan_table.setRowCount(len(self._scan_results))
            for row, (ip, info) in enumerate(self._scan_results):
                dev_id = str(info.get("gwId") or info.get("id") or "")
                ver = str(info.get("version") or "")
                pkey = str(info.get("productKey") or "")
                for col, text in enumerate((ip, dev_id, ver, pkey)):
                    self.scan_table.setItem(row, col, QtWidgets.QTableWidgetItem(text))
            self.scan_table.resizeColumnsToContents()
            msg = f"Found {len(self._scan_results)} Tuya LAN device(s)." if self._scan_results else "No Tuya LAN broadcasts heard."
            self.notify.emit(msg, False)

        def _finally() -> None:
            self._busy = False
            self.scan_btn.setEnabled(True)
            self.scan_btn.setText("Scan LAN")

        self._runner.submit(
            lambda: backend.scan_lan(wait),
            on_done=_done,
            on_error=lambda err: self.notify.emit(err, True),
            on_finally=_finally,
        )

    def _on_apply_scan_hit(self) -> None:
        row = self.scan_table.currentRow()
        if row < 0 or row >= len(self._scan_results):
            return
        ip, info = self._scan_results[row]
        hit_ids = {str(info.get(k, "")).lower() for k in ("gwId", "id", "devId", "uuid") if info.get(k)}
        match = next((d for d in self._devices if d["id"].lower() in hit_ids), None)
        if not match:
            self.notify.emit("That discovered device ID is not in your imported RE-LSC config yet.", True)
            return
        ver = str(info.get("version") or "") or None
        try:
            backend.update_device_settings(match["id"], ip=ip, version=ver)
            self.reload_devices()
            self.devices_changed.emit()
            self.notify.emit(f"Applied {ip} (Tuya {ver or 'auto'}) to {match['name']}.", False)
        except Exception as exc:
            self.notify.emit(str(exc), True)
