"""Headless automated verification suite for the RE-LSC KDE Plasma GUI."""
from __future__ import annotations

import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

# Ensure offscreen Qt before importing Qt bindings.
os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")

REPO_ROOT = Path(__file__).resolve().parent.parent
LINUX_DIR = REPO_ROOT / "linux"
if str(LINUX_DIR) not in sys.path:
    sys.path.insert(0, str(LINUX_DIR))

from gui import backend, theme  # noqa: E402
from gui.main_window import MainWindow  # noqa: E402
from gui.qt_compat import QtWidgets  # noqa: E402


SAMPLE_EXPORT = {
    "format": "relsc-export",
    "version": 1,
    "exportedAt": 1700000000,
    "devices": [
        {
            "id": "bf0000000000000001strip",
            "name": "Monitor Strip",
            "productId": "prod_strip",
            "category": "dd",
            "localKey": "0123456789abcdef",
            "ip": "192.168.1.50",
            "version": "3.5",
            "dataPoints": [
                {"id": "20", "code": "switch_led", "name": "Switch", "mode": "rw", "schemaType": "bool"},
                {
                    "id": "21",
                    "code": "work_mode",
                    "name": "Mode",
                    "mode": "rw",
                    "schemaType": "enum",
                    "property": json.dumps({"range": ["white", "colour", "scene", "music"]}),
                },
                {
                    "id": "24",
                    "code": "colour_data",
                    "name": "Colour",
                    "mode": "rw",
                    "schemaType": "string",
                    "property": json.dumps({"type": "string", "maxlen": 12}),
                },
                {
                    "id": "53",
                    "code": "lightpixel_number_set",
                    "name": "Pixels",
                    "mode": "rw",
                    "schemaType": "value",
                    "property": json.dumps({"min": 10, "max": 100}),
                },
            ],
        },
        {
            "id": "bf0000000000000002bulb",
            "name": "Desk Bulb",
            "productId": "prod_bulb",
            "category": "dj",
            "localKey": "fedcba9876543210",
            "ip": "192.168.1.51",
            "version": "3.4",
            "dataPoints": [
                {"id": "20", "code": "switch_led", "name": "Switch", "mode": "rw", "schemaType": "bool"},
                {
                    "id": "21",
                    "code": "work_mode",
                    "name": "Mode",
                    "mode": "rw",
                    "schemaType": "enum",
                    "property": json.dumps({"range": ["white", "colour", "scene"]}),
                },
                {
                    "id": "22",
                    "code": "bright_value_v2",
                    "name": "Brightness",
                    "mode": "rw",
                    "schemaType": "value",
                    "property": json.dumps({"min": 10, "max": 1000}),
                },
                {
                    "id": "23",
                    "code": "temp_value_v2",
                    "name": "Temperature",
                    "mode": "rw",
                    "schemaType": "value",
                    "property": json.dumps({"min": 0, "max": 1000}),
                },
                {
                    "id": "24",
                    "code": "colour_data_v2",
                    "name": "Colour",
                    "mode": "rw",
                    "schemaType": "string",
                    "property": json.dumps({"type": "json"}),
                },
            ],
        },
    ],
}


class GuiTestSuite(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.app = QtWidgets.QApplication.instance() or QtWidgets.QApplication(["test_gui"])

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp_path = Path(self._tmp.name)
        self._env_backup = {
            k: os.environ.get(k)
            for k in ("XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_STATE_HOME", "RE_LSC_CONFIG")
        }
        os.environ["XDG_CONFIG_HOME"] = str(self.tmp_path / "config")
        os.environ["XDG_DATA_HOME"] = str(self.tmp_path / "data")
        os.environ["XDG_STATE_HOME"] = str(self.tmp_path / "state")
        os.environ.pop("RE_LSC_CONFIG", None)

    def tearDown(self) -> None:
        for k, v in self._env_backup.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v
        self._tmp.cleanup()

    def _write_kdeglobals(self, bg_rgb: str, scheme_name: str) -> None:
        cfg_dir = Path(os.environ["XDG_CONFIG_HOME"])
        cfg_dir.mkdir(parents=True, exist_ok=True)
        (cfg_dir / "kdeglobals").write_text(
            f"[General]\nColorScheme={scheme_name}\n\n[Colors:Window]\nBackgroundNormal={bg_rgb}\n",
            encoding="utf-8",
        )

    def _import_sample_devices(self) -> None:
        exp = self.tmp_path / "relsc-export.json"
        exp.write_text(json.dumps(SAMPLE_EXPORT), encoding="utf-8")
        devs = backend.import_devices_file(str(exp))
        self.assertEqual(len(devs), 2)

    def test_theme_system_detection_and_override(self) -> None:
        self._write_kdeglobals("35,38,41", "BreezeDark")
        self.assertEqual(theme.detect_system_scheme(self.app), "dark")

        tm = theme.ThemeManager(self.app, initial_mode="system")
        self.assertEqual(tm.mode, "system")
        self.assertEqual(tm.resolved, "dark")

        tm.apply("light")
        self.assertEqual(tm.mode, "light")
        self.assertEqual(tm.resolved, "light")

        tm.apply("dark")
        self.assertEqual(tm.mode, "dark")
        self.assertEqual(tm.resolved, "dark")

        # Switching kdeglobals to BreezeLight should be detected when returning to system.
        self._write_kdeglobals("239,240,241", "BreezeLight")
        tm.apply("system")
        self.assertEqual(tm.resolved, "light")

    def test_autostart_switches_and_gui_default_off(self) -> None:
        # Neither autostart entry exists by default; GUI MUST NOT autostart by default.
        self.assertFalse(backend.is_handler_autostart_enabled())
        self.assertFalse(backend.is_gui_autostart_enabled())

        tm = theme.ThemeManager(self.app, initial_mode="system")
        win = MainWindow(tm)
        try:
            # Creating/opening the GUI must never auto-install either autostart file.
            self.assertFalse(backend.is_handler_autostart_enabled())
            self.assertFalse(backend.is_gui_autostart_enabled())
            self.assertFalse(win.settings_page.handler_switch.isChecked())
            self.assertFalse(win.settings_page.gui_switch.isChecked())

            # Toggle Autostart Handler ON -> creates re-lsc.desktop pointing to relsc-startup.sh.
            win.settings_page.handler_switch.click()
            self.assertTrue(backend.is_handler_autostart_enabled())
            handler_text = backend.handler_autostart_path().read_text(encoding="utf-8")
            self.assertIn("relsc-startup.sh", handler_text)
            # GUI autostart must still be OFF!
            self.assertFalse(backend.is_gui_autostart_enabled())

            # Toggle GUI Autostart ON -> creates re-lsc-gui.desktop pointing to re-lsc-gui.
            win.settings_page.gui_switch.click()
            self.assertTrue(backend.is_gui_autostart_enabled())
            gui_text = backend.gui_autostart_path().read_text(encoding="utf-8")
            self.assertIn("re-lsc-gui", gui_text)

            # Toggle both OFF cleanly.
            win.settings_page.handler_switch.click()
            win.settings_page.gui_switch.click()
            self.assertFalse(backend.is_handler_autostart_enabled())
            self.assertFalse(backend.is_gui_autostart_enabled())
        finally:
            win.close()

    def test_main_window_pages_devices_presets_ambilight_and_controls(self) -> None:
        self._import_sample_devices()
        self._write_kdeglobals("35,38,41", "BreezeDark")
        tm = theme.ThemeManager(self.app, initial_mode="system")
        win = MainWindow(tm)
        try:
            # Verify Devices page populated both devices.
            self.assertEqual(win.devices_page.dev_table.rowCount(), 2)

            # Light page adapts controls to colour-only Monitor Strip vs full Desk Bulb.
            self.assertEqual(win.light_page.device_combo.count(), 2)
            # Strip has no temp DP and uses colour-level fallback.
            self.assertFalse(win.light_page.temp_container.isVisibleTo(win.light_page))
            self.assertIn("Colour Level", win.light_page.bright_title.text())
            self.assertEqual(win.light_page.dp_table.rowCount(), 4)

            # Switch to Desk Bulb -> shows temp slider & native Brightness title.
            win.light_page.device_combo.setCurrentIndex(1)
            self.assertTrue(win.light_page.temp_container.isVisibleTo(win.light_page))
            self.assertEqual(win.light_page.bright_title.text(), "Brightness")

            # Applying a live status payload updates UI controls cleanly.
            win.light_page.apply_status_payload(
                {
                    "device": backend.list_devices()[1],
                    "version": "3.4",
                    "dps": {
                        "20": True,
                        "21": "colour",
                        "22": 505,
                        "23": 700,
                        "24": json.dumps({"h": 180, "s": 1000, "v": 800}),
                    },
                }
            )
            self.assertTrue(win.light_page.power_switch.isChecked())
            self.assertEqual(win.light_page.bright_slider.value(), 50)
            self.assertEqual(win.light_page.temp_slider.value(), 70)

            # Define, randomize, export, import, set startup, and delete presets.
            backend.save_defined_profile(
                "Night Reading",
                device_id="bf0000000000000001strip",
                power=True,
                mode="colour",
                colour_hsv=(30, 800, 500),
                raw_specs=["lightpixel_number_set=88"],
            )
            backend.create_random_profile("bf0000000000000001strip", name="Random Test")
            backend.save_ambilight_preset(
                "Ambilight",
                "bf0000000000000001strip",
                {"screen": "primary", "mode": "edges", "fps": 12, "max_brightness_pct": 80},
                set_as_startup=True,
            )
            # Saving ambilight preset from GUI must NOT secretly enable autostart!
            self.assertFalse(backend.is_handler_autostart_enabled())

            win._sync_profiles()
            self.assertEqual(win.presets_page.preset_list.count(), 3)
            self.assertEqual(win.ambilight_page.fps_spin.value(), 12.0)
            self.assertEqual(win.settings_page.startup_combo.currentData(), "Ambilight")

            # Export and re-import profiles round-trip.
            prof_file = self.tmp_path / "profiles.json"
            self.assertEqual(backend.export_profiles_file(str(prof_file)), 3)
            backend.delete_profile("Random Test")
            count, updated = backend.import_profiles_file(str(prof_file))
            self.assertEqual(count, 3)
            self.assertEqual(updated, 2)

            # Quick theme cycle button persists theme to gui.json.
            win.theme_quick_btn.click()  # system -> light
            self.assertEqual(tm.mode, "light")
            self.assertEqual(backend.load_gui_prefs()["theme"], "light")
            win.theme_quick_btn.click()  # light -> dark
            self.assertEqual(tm.mode, "dark")
            win.theme_quick_btn.click()  # dark -> system
            self.assertEqual(tm.mode, "system")

            # Edit device settings updates config.json.
            updated_dev = backend.update_device_settings(
                "bf0000000000000001strip", name="Desk Strip", ip="192.168.1.99", version="3.5"
            )
            self.assertEqual(updated_dev["name"], "Desk Strip")
            self.assertEqual(updated_dev["ip"], "192.168.1.99")

            # Check memory footprint stays lean.
            rss_mb, anon_mb = backend.process_memory_mb()
            self.assertGreater(rss_mb, 0.0)
            self.assertLess(anon_mb, 60.0)
        finally:
            win.close()

    def test_ambilight_page_option_collection_and_app_menu_toggle(self) -> None:
        self._import_sample_devices()
        tm = theme.ThemeManager(self.app, initial_mode="light")
        win = MainWindow(tm)
        try:
            win.ambilight_page.mode_switch.set_value("full", emit=True)
            self.assertFalse(win.ambilight_page.edge_spin.isEnabled())
            opts = win.ambilight_page.collect_options()
            self.assertEqual(opts["mode"], "full")
            self.assertEqual(opts["sample_cols"], 64)
            self.assertEqual(opts["sample_rows"], 36)

            # App menu desktop entry switch.
            self.assertFalse(backend.is_app_menu_installed())
            win.settings_page.menu_switch.click()
            self.assertTrue(backend.is_app_menu_installed())
            win.settings_page.menu_switch.click()
            self.assertFalse(backend.is_app_menu_installed())
        finally:
            win.close()

    def test_launcher_scripts_follow_symlinks(self) -> None:
        import subprocess

        bin_dir = self.tmp_path / "local_bin"
        bin_dir.mkdir()
        chain_dir = self.tmp_path / "chain_bin"
        chain_dir.mkdir()

        # Direct symlink and chained relative symlink (mirrors ~/.local/bin -> repo).
        for name in ("re-lsc", "re-lsc-gui"):
            direct = bin_dir / name
            direct.symlink_to(REPO_ROOT / name)
            chained = chain_dir / name
            chained.symlink_to(os.path.relpath(direct, chain_dir))

            for link in (direct, chained):
                proc = subprocess.run(
                    [str(link), "--help"],
                    cwd=str(self.tmp_path),
                    capture_output=True,
                    text=True,
                    timeout=10,
                )
                self.assertEqual(proc.returncode, 0, msg=f"{link} failed: {proc.stderr}")
                self.assertIn(name, proc.stdout)


if __name__ == "__main__":
    unittest.main()
