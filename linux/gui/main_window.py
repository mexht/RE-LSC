"""Main window for the RE-LSC KDE Plasma 6 GUI."""
from __future__ import annotations

from . import backend
from .pages.ambilight_page import AmbilightPage
from .pages.devices_page import DevicesPage
from .pages.light_page import LightPage
from .pages.presets_page import PresetsPage
from .pages.settings_page import SettingsPage
from .qt_compat import QtCore, QtGui, QtWidgets, Signal
from .theme import ThemeManager
from .widgets import theme_icon


class NavRail(QtWidgets.QWidget):
    """Button-based vertical navigation rail that respects KDE font metrics and DPI without clipping."""

    currentRowChanged = Signal(int)

    def __init__(self, parent: QtWidgets.QWidget | None = None) -> None:
        super().__init__(parent)
        self._layout = QtWidgets.QVBoxLayout(self)
        self._layout.setContentsMargins(0, 4, 0, 4)
        self._layout.setSpacing(4)
        self._group = QtWidgets.QButtonGroup(self)
        self._group.setExclusive(True)
        self._buttons: list[QtWidgets.QPushButton] = []

    def add_item(self, label: str, icon: QtGui.QIcon) -> QtWidgets.QPushButton:
        idx = len(self._buttons)
        btn = QtWidgets.QPushButton(icon, f"  {label}")
        btn.setObjectName("NavButton")
        btn.setCheckable(True)
        btn.setIconSize(QtCore.QSize(18, 18))
        btn.setCursor(QtCore.Qt.CursorShape.PointingHandCursor)
        btn.setSizePolicy(QtWidgets.QSizePolicy.Policy.Expanding, QtWidgets.QSizePolicy.Policy.Fixed)
        self._group.addButton(btn, idx)
        self._buttons.append(btn)
        btn.clicked.connect(lambda _c, i=idx: self.currentRowChanged.emit(i))
        self._layout.addWidget(btn)
        return btn

    def setCurrentRow(self, row: int) -> None:
        if 0 <= row < len(self._buttons):
            self._buttons[row].setChecked(True)
            self.currentRowChanged.emit(row)

    def currentRow(self) -> int:
        for idx, btn in enumerate(self._buttons):
            if btn.isChecked():
                return idx
        return -1

    def button(self, row: int) -> QtWidgets.QPushButton | None:
        return self._buttons[row] if 0 <= row < len(self._buttons) else None


class MainWindow(QtWidgets.QMainWindow):
    """Clean, low-footprint KDE Plasma 6 main window with Kirigami-inspired sidebar navigation."""

    def __init__(self, theme_manager: ThemeManager) -> None:
        super().__init__()
        self._theme = theme_manager
        self._runner = backend.TaskRunner(self)
        self._prefs = backend.load_gui_prefs()

        self.setWindowTitle("RE-LSC")
        self.setMinimumSize(760, 540)
        self.resize(900, 650)

        svg = backend.icon_path()
        if svg.is_file():
            self.setWindowIcon(QtGui.QIcon(str(svg)))

        central = QtWidgets.QWidget()
        self.setCentralWidget(central)
        main_layout = QtWidgets.QHBoxLayout(central)
        main_layout.setContentsMargins(0, 0, 0, 0)
        main_layout.setSpacing(0)

        # ------------------------------------------------------------------
        # Left Navigation Sidebar
        # ------------------------------------------------------------------
        sidebar = QtWidgets.QWidget()
        sidebar.setObjectName("Sidebar")
        sidebar.setFixedWidth(196)
        sb_lay = QtWidgets.QVBoxLayout(sidebar)
        sb_lay.setContentsMargins(10, 14, 10, 12)
        sb_lay.setSpacing(8)

        # Compact brand header
        brand_row = QtWidgets.QHBoxLayout()
        brand_row.setSpacing(8)
        icon_lbl = QtWidgets.QLabel()
        if svg.is_file():
            icon_lbl.setPixmap(QtGui.QIcon(str(svg)).pixmap(26, 26))
        brand_text = QtWidgets.QVBoxLayout()
        brand_text.setSpacing(0)
        app_lbl = QtWidgets.QLabel("RE-LSC")
        app_lbl.setObjectName("SectionTitle")
        sub_lbl = QtWidgets.QLabel("Local LAN Lights")
        sub_lbl.setObjectName("MutedLabel")
        brand_text.addWidget(app_lbl)
        brand_text.addWidget(sub_lbl)
        brand_row.addWidget(icon_lbl)
        brand_row.addLayout(brand_text, 1)
        sb_lay.addLayout(brand_row)

        # Navigation items (button-based rail: never clips text/icons across DPI or Breeze font sizes)
        self.nav_list = NavRail()
        self._nav_specs = [
            ("Light", ("lightbulb", "preferences-desktop-color", "brightness-high")),
            ("Presets", ("view-list-icons", "bookmarks", "rating")),
            ("Ambilight", ("video-display", "preferences-desktop-display")),
            ("Devices", ("network-wired", "preferences-system-network")),
            ("Settings", ("configure", "preferences-system")),
        ]
        for label, icon_names in self._nav_specs:
            self.nav_list.add_item(label, theme_icon(*icon_names))
        sb_lay.addWidget(self.nav_list)
        sb_lay.addStretch(1)

        # Sidebar footer: live ambilight pill + quick System/Light/Dark switch
        self.ambi_footer_label = QtWidgets.QLabel("Ambilight: Off")
        self.ambi_footer_label.setObjectName("MutedLabel")
        self.ambi_footer_label.setContentsMargins(6, 0, 6, 0)
        sb_lay.addWidget(self.ambi_footer_label)

        self.theme_quick_btn = QtWidgets.QPushButton()
        self.theme_quick_btn.setObjectName("ThemePill")
        self.theme_quick_btn.setCursor(QtCore.Qt.CursorShape.PointingHandCursor)
        self.theme_quick_btn.setToolTip("Cycle color theme: System → Light → Dark")
        self.theme_quick_btn.clicked.connect(self._on_quick_theme_cycle)
        sb_lay.addWidget(self.theme_quick_btn)

        main_layout.addWidget(sidebar)

        # ------------------------------------------------------------------
        # Right Content Area (subtle toast banner + stacked pages)
        # ------------------------------------------------------------------
        right = QtWidgets.QWidget()
        right_lay = QtWidgets.QVBoxLayout(right)
        right_lay.setContentsMargins(0, 0, 0, 0)
        right_lay.setSpacing(0)

        # Non-intrusive toast banner (hidden when idle)
        self.toast_frame = QtWidgets.QFrame()
        self.toast_frame.setObjectName("ToastBanner")
        self.toast_frame.setVisible(False)
        toast_lay = QtWidgets.QHBoxLayout(self.toast_frame)
        toast_lay.setContentsMargins(12, 8, 10, 8)
        self.toast_label = QtWidgets.QLabel("")
        self.toast_label.setWordWrap(True)
        toast_close = QtWidgets.QToolButton()
        toast_close.setText("×")
        toast_close.setAutoRaise(True)
        toast_close.clicked.connect(self.toast_frame.hide)
        toast_lay.addWidget(self.toast_label, 1)
        toast_lay.addWidget(toast_close)

        toast_wrap = QtWidgets.QWidget()
        tw_lay = QtWidgets.QVBoxLayout(toast_wrap)
        tw_lay.setContentsMargins(20, 10, 20, 0)
        tw_lay.addWidget(self.toast_frame)
        right_lay.addWidget(toast_wrap)

        self._toast_timer = QtCore.QTimer(self)
        self._toast_timer.setSingleShot(True)
        self._toast_timer.timeout.connect(self.toast_frame.hide)

        # Pages
        self.stack = QtWidgets.QStackedWidget()
        self.light_page = LightPage(self._runner, self)
        self.presets_page = PresetsPage(self._runner, self)
        self.ambilight_page = AmbilightPage(self._runner, self)
        self.devices_page = DevicesPage(self._runner, self)
        self.settings_page = SettingsPage(self._runner, self._theme, self)

        for page in (
            self.light_page,
            self.presets_page,
            self.ambilight_page,
            self.devices_page,
            self.settings_page,
        ):
            self.stack.addWidget(page)
            page.notify.connect(self.show_toast)

        right_lay.addWidget(self.stack, 1)
        main_layout.addWidget(right, 1)

        # Cross-page synchronization
        self.nav_list.currentRowChanged.connect(self._on_page_selected)
        self.light_page.profiles_changed.connect(self._sync_profiles)
        self.light_page.device_selected.connect(self._on_device_selected)
        self.presets_page.profiles_changed.connect(self._sync_profiles)
        self.presets_page.ambilight_state_changed.connect(self._refresh_ambilight_status)
        self.presets_page.status_updated.connect(self.light_page.apply_status_payload)
        self.ambilight_page.profiles_changed.connect(self._sync_profiles)
        self.ambilight_page.ambilight_state_changed.connect(self._refresh_ambilight_status)
        self.devices_page.devices_changed.connect(self._sync_devices)
        self.settings_page.profiles_changed.connect(self._sync_profiles)
        self.settings_page.ambilight_state_changed.connect(self._refresh_ambilight_status)
        self._theme.theme_changed.connect(self._on_theme_updated)

        # Gentle PID-only poll (zero network I/O) to keep ambilight running indicator accurate.
        self._pid_timer = QtCore.QTimer(self)
        self._pid_timer.setInterval(2500)
        self._pid_timer.timeout.connect(self._refresh_ambilight_status)
        self._pid_timer.start()

        # Initial load
        self._sync_devices(preferred_id=self._prefs.get("last_device"))
        self._update_theme_pill(self._theme.mode, self._theme.resolved)
        self._refresh_ambilight_status()
        self.nav_list.setCurrentRow(0)

    def _on_page_selected(self, row: int) -> None:
        if 0 <= row < self.stack.count():
            self.stack.setCurrentIndex(row)
            if row == 2:
                self.ambilight_page.refresh_running_state()
                if not getattr(self.ambilight_page, "_screens_loaded", False):
                    self.ambilight_page.refresh_screens()
            elif row == 4:
                self.settings_page.reload_state()

    def _sync_devices(self, preferred_id: str | None = None) -> None:
        self.light_page.reload_devices(preferred_id=preferred_id)
        self.presets_page.reload_all(preferred_device_id=self.light_page.current_device_id())
        self.ambilight_page.reload_all()
        self.devices_page.reload_devices()
        self.settings_page.reload_state()

    def _sync_profiles(self) -> None:
        self.presets_page.reload_all(preferred_device_id=self.light_page.current_device_id())
        self.ambilight_page.reload_all()
        self.settings_page.reload_state()

    def _on_device_selected(self, device_id: str) -> None:
        if self._prefs.get("last_device") != device_id:
            self._prefs["last_device"] = device_id
            backend.save_gui_prefs(self._prefs)

    def _refresh_ambilight_status(self) -> None:
        running = self.ambilight_page.refresh_running_state()
        if running:
            self.ambi_footer_label.setObjectName("StatusSuccess")
            self.ambi_footer_label.setText("● Ambilight: Running")
        else:
            self.ambi_footer_label.setObjectName("MutedLabel")
            self.ambi_footer_label.setText("○ Ambilight: Off")
        self.ambi_footer_label.style().unpolish(self.ambi_footer_label)
        self.ambi_footer_label.style().polish(self.ambi_footer_label)

    def _on_quick_theme_cycle(self) -> None:
        mode = self._theme.cycle_mode()
        self._prefs["theme"] = mode
        backend.save_gui_prefs(self._prefs)

    def _on_theme_updated(self, mode: str, resolved: str) -> None:
        self._update_theme_pill(mode, resolved)
        self._refresh_icons()

    def _refresh_icons(self) -> None:
        """Re-fetch monochrome KDE Breeze icons after Light/Dark icon-theme switches."""
        for idx, (_label, icon_names) in enumerate(self._nav_specs):
            btn = self.nav_list.button(idx)
            if btn is not None:
                btn.setIcon(theme_icon(*icon_names))
        self.light_page.refresh_btn.setIcon(theme_icon("view-refresh"))
        self.light_page.wake_btn.setIcon(theme_icon("system-reboot", "media-playback-start"))
        self.light_page.save_preset_btn.setIcon(theme_icon("document-save"))
        self.light_page.shuffle_btn.setIcon(theme_icon("media-playlist-shuffle", "roll"))
        self.light_page.color_dialog_btn.setIcon(theme_icon("color-picker", "preferences-desktop-color"))
        self.presets_page.save_live_btn.setIcon(theme_icon("document-save"))
        self.presets_page.new_btn.setIcon(theme_icon("list-add"))
        self.presets_page.random_new_btn.setIcon(theme_icon("roll", "view-refresh"))
        self.presets_page.shuffle_btn.setIcon(theme_icon("media-playlist-shuffle"))
        self.presets_page.import_btn.setIcon(theme_icon("document-import", "document-open"))
        self.presets_page.export_btn.setIcon(theme_icon("document-export", "document-save-as"))
        self.presets_page.apply_btn.setIcon(theme_icon("dialog-ok-apply", "media-playback-start"))
        self.presets_page.edit_btn.setIcon(theme_icon("document-edit"))
        self.presets_page.startup_btn.setIcon(theme_icon("rating", "emblem-favorite"))
        self.presets_page.json_btn.setIcon(theme_icon("code-context", "document-preview"))
        self.presets_page.delete_btn.setIcon(theme_icon("edit-delete"))
        self.ambilight_page.log_btn.setIcon(theme_icon("text-x-log", "document-preview"))
        self.ambilight_page.dry_run_btn.setIcon(theme_icon("view-preview", "camera-photo"))
        self.ambilight_page.start_btn.setIcon(theme_icon("media-playback-start"))
        self.ambilight_page.stop_btn.setIcon(theme_icon("media-playback-stop"))
        self.ambilight_page.refresh_screens_btn.setIcon(theme_icon("view-refresh"))
        self.ambilight_page.save_preset_btn.setIcon(theme_icon("document-save"))
        self.devices_page.edit_btn.setIcon(theme_icon("document-edit"))
        self.devices_page.import_btn.setIcon(theme_icon("document-import", "document-open"))
        self.devices_page.adb_refresh_btn.setIcon(theme_icon("view-refresh"))
        self.devices_page.adb_pull_btn.setIcon(theme_icon("phone", "download"))
        self.devices_page.scan_btn.setIcon(theme_icon("network-wired", "edit-find"))
        self.settings_page.wake_btn.setIcon(theme_icon("system-reboot", "media-playback-start"))
        self.settings_page.run_startup_btn.setIcon(theme_icon("media-playback-start"))
        self.settings_page.refresh_mem_btn.setIcon(theme_icon("view-refresh"))

    def _update_theme_pill(self, mode: str, resolved: str) -> None:
        if mode == "system":
            label = f"Theme: Auto ({resolved.capitalize()})"
            ico = theme_icon(
                "weather-clear-night" if resolved == "dark" else "weather-clear",
                "preferences-desktop-theme",
            )
        elif mode == "dark":
            label = "Theme: Dark"
            ico = theme_icon("weather-clear-night", "color-management")
        else:
            label = "Theme: Light"
            ico = theme_icon("weather-clear", "color-management")
        self.theme_quick_btn.setIcon(ico)
        self.theme_quick_btn.setText(f" {label}")

    def show_toast(self, message: str, is_error: bool = False) -> None:
        self.toast_label.setText(message)
        self.toast_label.setObjectName("StatusDanger" if is_error else "")
        self.toast_label.style().unpolish(self.toast_label)
        self.toast_label.style().polish(self.toast_label)
        self.toast_frame.setVisible(True)
        self._toast_timer.start(6500 if is_error else 4000)
