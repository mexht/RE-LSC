"""Settings page: Autostart handler switch, GUI autostart switch (off by default), Theme switch & footprint."""
from __future__ import annotations

from .. import backend
from ..qt_compat import QT_BINDING, QtWidgets, Signal
from ..theme import ThemeManager
from ..widgets import SectionCard, SegmentedSwitch, SettingRow, ToggleSwitch, make_scroll_page, theme_icon


class SettingsPage(QtWidgets.QWidget):
    """Autostart switches, Light/Dark system theme switch, desktop entry & memory footprint."""

    notify = Signal(str, bool)
    profiles_changed = Signal()
    ambilight_state_changed = Signal()

    def __init__(
        self,
        runner: backend.TaskRunner,
        theme_manager: ThemeManager,
        parent: QtWidgets.QWidget | None = None,
    ) -> None:
        super().__init__(parent)
        self._runner = runner
        self._theme = theme_manager
        self._syncing = False
        self._busy = False

        outer = QtWidgets.QVBoxLayout(self)
        outer.setContentsMargins(0, 0, 0, 0)

        content = QtWidgets.QWidget()
        root = QtWidgets.QVBoxLayout(content)
        root.setContentsMargins(20, 18, 20, 20)
        root.setSpacing(14)

        title = QtWidgets.QLabel("Settings")
        title.setObjectName("PageTitle")
        root.addWidget(title)

        # ------------------------------------------------------------------
        # Autostart card
        # ------------------------------------------------------------------
        auto_card = SectionCard(
            "Startup & Autostart",
            "Control what runs automatically when you log in to KDE Plasma.",
        )
        al = auto_card.body_layout()

        self.handler_switch = ToggleSwitch(False)
        self.handler_switch.clicked.connect(self._on_handler_autostart_toggled)
        self.handler_row = SettingRow(
            "Autostart handler (wake & startup preset)",
            f"Runs relsc-startup.sh at login to power on your light and apply the startup preset.\nEntry: {backend.handler_autostart_path()}",
            self.handler_switch,
        )
        al.addWidget(self.handler_row)

        # Startup preset picker & test actions
        startup_ctrl = QtWidgets.QHBoxLayout()
        startup_ctrl.setSpacing(8)
        startup_ctrl.addWidget(QtWidgets.QLabel("Startup preset:"))
        self.startup_combo = QtWidgets.QComboBox()
        self.startup_combo.setMinimumWidth(200)
        self.startup_combo.currentIndexChanged.connect(self._on_startup_preset_changed)
        startup_ctrl.addWidget(self.startup_combo, 1)

        self.wake_btn = QtWidgets.QPushButton(theme_icon("system-reboot", "media-playback-start"), "Wake Light")
        self.wake_btn.setToolTip("Send the boot power-on signal to the startup device now")
        self.wake_btn.clicked.connect(self._on_wake_startup)
        startup_ctrl.addWidget(self.wake_btn)

        self.run_startup_btn = QtWidgets.QPushButton(theme_icon("media-playback-start"), "Run Startup Now")
        self.run_startup_btn.clicked.connect(self._on_run_startup_now)
        startup_ctrl.addWidget(self.run_startup_btn)
        al.addLayout(startup_ctrl)

        sep = QtWidgets.QFrame()
        sep.setFrameShape(QtWidgets.QFrame.Shape.HLine)
        sep.setFrameShadow(QtWidgets.QFrame.Shadow.Sunken)
        al.addWidget(sep)

        self.gui_switch = ToggleSwitch(False)
        self.gui_switch.clicked.connect(self._on_gui_autostart_toggled)
        self.gui_row = SettingRow(
            "Autostart GUI at login",
            f"Off by default — the GUI does not need to stay open for presets or Ambilight to run.\nEntry: {backend.gui_autostart_path()}",
            self.gui_switch,
        )
        al.addWidget(self.gui_row)
        root.addWidget(auto_card)

        # ------------------------------------------------------------------
        # Appearance / Theme card
        # ------------------------------------------------------------------
        theme_card = SectionCard(
            "Appearance",
            "Automatically follows KDE Plasma's Light/Dark color scheme, or override it below.",
        )
        tl = theme_card.body_layout()
        self.theme_switch = SegmentedSwitch([("system", "System"), ("light", "Light"), ("dark", "Dark")])
        self.theme_switch.value_changed.connect(self._on_theme_changed)
        self.theme_row = SettingRow(
            "Color mode",
            "Detecting system theme…",
            self.theme_switch,
        )
        tl.addWidget(self.theme_row)
        root.addWidget(theme_card)

        # ------------------------------------------------------------------
        # Desktop Integration & Footprint card
        # ------------------------------------------------------------------
        sys_card = SectionCard(
            "Desktop Integration & Footprint",
            "Native Qt6/Breeze widgets — no Chromium, no cloud services, exits cleanly when closed.",
        )
        sl = sys_card.body_layout()

        self.menu_switch = ToggleSwitch(False)
        self.menu_switch.clicked.connect(self._on_app_menu_toggled)
        self.menu_row = SettingRow(
            "KDE Application Launcher entry",
            f"Add RE-LSC to your desktop application menu.\nEntry: {backend.app_menu_desktop_path()}",
            self.menu_switch,
        )
        sl.addWidget(self.menu_row)

        mem_row = QtWidgets.QHBoxLayout()
        self.footprint_label = QtWidgets.QLabel("")
        self.footprint_label.setObjectName("MutedLabel")
        self.footprint_label.setWordWrap(True)
        self.refresh_mem_btn = QtWidgets.QPushButton(theme_icon("view-refresh"), "Refresh")
        self.refresh_mem_btn.clicked.connect(self.refresh_footprint)
        mem_row.addWidget(self.footprint_label, 1)
        mem_row.addWidget(self.refresh_mem_btn)
        sl.addLayout(mem_row)

        root.addWidget(sys_card)
        root.addStretch(1)
        outer.addWidget(make_scroll_page(content))

        self._theme.theme_changed.connect(self._sync_theme_ui)
        self.reload_state()

    def reload_state(self) -> None:
        self._syncing = True
        try:
            self.handler_switch.setChecked(backend.is_handler_autostart_enabled())
            self.gui_switch.setChecked(backend.is_gui_autostart_enabled())
            self.menu_switch.setChecked(backend.is_app_menu_installed())

            self.handler_row.desc_label.setText(
                f"Runs relsc-startup.sh at login to power on your light and apply the startup preset.\n"
                f"Entry: {backend.handler_autostart_path()}"
            )
            self.gui_row.desc_label.setText(
                f"Off by default — the GUI does not need to stay open for presets or Ambilight to run.\n"
                f"Entry: {backend.gui_autostart_path()}"
            )
            self.menu_row.desc_label.setText(
                f"Add RE-LSC to your desktop application menu.\nEntry: {backend.app_menu_desktop_path()}"
            )

            profiles, startup = backend.list_profiles()
            self.startup_combo.clear()
            self.startup_combo.addItem("(None)", None)
            selected_idx = 0
            for name in sorted(profiles, key=str.lower):
                self.startup_combo.addItem(name, name)
                if startup and name.lower() == startup.lower():
                    selected_idx = self.startup_combo.count() - 1
            self.startup_combo.setCurrentIndex(selected_idx)
            has_startup = selected_idx > 0
            self.wake_btn.setEnabled(has_startup and not self._busy)
            self.run_startup_btn.setEnabled(has_startup and not self._busy)
        finally:
            self._syncing = False

        self._sync_theme_ui(self._theme.mode, self._theme.resolved)
        self.refresh_footprint()

    def _sync_theme_ui(self, mode: str, resolved: str) -> None:
        self._syncing = True
        try:
            self.theme_switch.set_value(mode, emit=False)
            sys_scheme = self._theme.system_scheme()
            if mode == "system":
                desc = f"Following KDE Plasma system theme (detected: {sys_scheme.capitalize()})."
            else:
                desc = f"Overridden to {resolved.capitalize()} (system theme is {sys_scheme.capitalize()})."
            self.theme_row.desc_label.setText(desc)
        finally:
            self._syncing = False

    def refresh_footprint(self) -> None:
        rss, anon = backend.process_memory_mb()
        style_name = self._theme.style_name or "Breeze"
        self.footprint_label.setText(
            f"Runtime: {QT_BINDING} ({style_name} style)  ·  "
            f"Memory: {rss:.1f} MB RSS ({anon:.1f} MB private anonymous; rest shared with Plasma Qt6 libs)"
        )

    # ------------------------------------------------------------------
    # Handlers
    # ------------------------------------------------------------------
    def _on_handler_autostart_toggled(self, checked: bool) -> None:
        if self._syncing:
            return
        try:
            backend.set_handler_autostart(checked)
            self.notify.emit(
                "Autostart handler enabled for next login." if checked else "Autostart handler disabled.",
                False,
            )
        except Exception as exc:
            self.handler_switch.setChecked(not checked)
            self.notify.emit(str(exc), True)

    def _on_gui_autostart_toggled(self, checked: bool) -> None:
        if self._syncing:
            return
        try:
            backend.set_gui_autostart(checked)
            self.notify.emit(
                "GUI autostart enabled for next login." if checked else "GUI autostart disabled.",
                False,
            )
        except Exception as exc:
            self.gui_switch.setChecked(not checked)
            self.notify.emit(str(exc), True)

    def _on_app_menu_toggled(self, checked: bool) -> None:
        if self._syncing:
            return
        try:
            backend.set_app_menu_installed(checked)
            self.notify.emit(
                "Installed KDE application launcher entry." if checked else "Removed KDE application launcher entry.",
                False,
            )
        except Exception as exc:
            self.menu_switch.setChecked(not checked)
            self.notify.emit(str(exc), True)

    def _on_startup_preset_changed(self, _index: int) -> None:
        if self._syncing:
            return
        chosen = self.startup_combo.currentData()
        try:
            backend.set_startup_preset(chosen)
            self.wake_btn.setEnabled(bool(chosen))
            self.run_startup_btn.setEnabled(bool(chosen))
            self.profiles_changed.emit()
            msg = f"Startup preset set to '{chosen}'." if chosen else "Startup preset cleared."
            self.notify.emit(msg, False)
        except Exception as exc:
            self.notify.emit(str(exc), True)

    def _on_theme_changed(self, mode: str) -> None:
        if self._syncing:
            return
        self._theme.apply(mode)
        prefs = backend.load_gui_prefs()
        prefs["theme"] = mode
        backend.save_gui_prefs(prefs)

    def _on_wake_startup(self) -> None:
        if self._busy:
            return
        self._busy = True
        self.wake_btn.setEnabled(False)
        self._runner.submit(
            lambda: backend.wake_device(None),
            on_done=lambda msg: self.notify.emit(str(msg), False),
            on_error=lambda err: self.notify.emit(err, True),
            on_finally=lambda: (setattr(self, "_busy", False), self.reload_state()),
        )

    def _on_run_startup_now(self) -> None:
        if self._busy:
            return
        self._busy = True
        self.run_startup_btn.setEnabled(False)
        self._runner.submit(
            backend.run_startup_now,
            on_done=lambda msg: (self.ambilight_state_changed.emit(), self.notify.emit(str(msg), False)),
            on_error=lambda err: self.notify.emit(err, True),
            on_finally=lambda: (setattr(self, "_busy", False), self.reload_state()),
        )
