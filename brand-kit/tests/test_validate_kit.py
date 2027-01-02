# SPDX-FileCopyrightText: 2026 CrossWalk Data
# SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary
import os
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))
import make_sample_kit  # noqa: E402
import validate_kit  # noqa: E402


class ValidateKit(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.kit = self.tmp.name
        make_sample_kit.make(self.kit)

    def tearDown(self):
        self.tmp.cleanup()

    def overlay(self, text):
        with open(os.path.join(self.kit, "laf-overlay.properties"), "w") as f:
            f.write(text)

    def problems(self):
        return validate_kit.check(self.kit)[0]

    def test_sample_kit_is_ok(self):
        self.assertEqual([], self.problems())

    def test_checked_in_sample_is_ok(self):
        sample = os.path.join(os.path.dirname(HERE), "sample")
        self.assertEqual([], validate_kit.check(sample)[0])

    def test_missing_overlay(self):
        os.remove(os.path.join(self.kit, "laf-overlay.properties"))
        self.assertIn("laf-overlay.properties is missing", self.problems())

    def test_missing_image(self):
        self.overlay("splash_image=images/none.png\n")
        self.assertTrue(any("does not exist" in p for p in self.problems()))

    def test_wrong_size_splash(self):
        with open(os.path.join(self.kit, "images", "splash.png"), "wb") as f:
            f.write(make_sample_kit.png(100, 100, (1, 2, 3)))
        self.assertTrue(any("700x500" in p for p in self.problems()))

    def test_splash_must_be_png(self):
        self.overlay("splash_image=images/app.ico\n")
        self.assertTrue(any("must be a PNG" in p for p in self.problems()))

    def test_fake_png_and_ico(self):
        with open(os.path.join(self.kit, "images", "splash.png"), "wb") as f:
            f.write(b"not a picture")
        with open(os.path.join(self.kit, "images", "app.ico"), "wb") as f:
            f.write(b"not an icon")
        p = self.problems()
        self.assertTrue(any("not a PNG" in x for x in p))
        self.assertTrue(any("not an ICO" in x for x in p))

    def test_path_outside_the_kit(self):
        self.overlay("splash_image=../outside.png\nspoon_icon=/etc/hosts.ico\n")
        p = self.problems()
        self.assertEqual(2, sum("inside the kit" in x for x in p))

    def test_big_image(self):
        with open(os.path.join(self.kit, "images", "app.ico"), "wb") as f:
            f.write(b"\x00\x00\x01\x00" + b"x" * (600 * 1024))
        self.assertTrue(any("512 KB" in p for p in self.problems()))

    def test_empty_message(self):
        self.overlay("message.Spoon.Application.Name=\n")
        self.assertTrue(any("is empty" in p for p in self.problems()))

    def test_unknown_key_is_a_warning_only(self):
        self.overlay("Button_Position=left\n")
        problems, warnings = validate_kit.check(self.kit)
        self.assertEqual([], problems)
        self.assertTrue(any("not supported" in w for w in warnings))

    def test_command_line_exit_codes(self):
        script = os.path.join(os.path.dirname(HERE), "validate_kit.py")
        self.assertEqual(0, subprocess.run([sys.executable, script, self.kit], capture_output=True).returncode)
        self.overlay("splash_image=images/none.png\n")
        self.assertEqual(1, subprocess.run([sys.executable, script, self.kit], capture_output=True).returncode)


class Launchers(unittest.TestCase):
    """The kit is switched on through PENTAHO_DI_JAVA_OPTIONS: both launchers must pass it to java (headless check)."""
    ROOT = os.path.join(os.path.dirname(os.path.dirname(HERE)), "assemblies", "static", "src", "main", "resources-filtered")

    def lines(self, name):
        with open(os.path.join(self.ROOT, name), encoding="utf-8", errors="replace") as f:
            return f.read().splitlines()

    def test_spoon_sh_passes_the_variable_into_the_java_options(self):
        self.assertTrue(any(l.startswith("OPT=") and "$PENTAHO_DI_JAVA_OPTIONS" in l for l in self.lines("spoon.sh")))

    def test_spoon_bat_passes_the_variable_into_the_java_options(self):
        self.assertTrue(any("SET \"OPT=" in l and "%PENTAHO_DI_JAVA_OPTIONS%" in l for l in self.lines("Spoon.bat")))

    def test_the_bat_example_sets_the_property_the_overlay_handler_reads(self):
        with open(os.path.join(os.path.dirname(HERE), "kit.bat.example")) as f:
            self.assertIn("-Dorg.pentaho.di.laf.alt=", f.read())


if __name__ == "__main__":
    unittest.main()
