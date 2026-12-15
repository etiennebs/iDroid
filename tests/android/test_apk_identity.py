# SPDX-License-Identifier: GPL-3.0-or-later
"""Check the real build script's inputs to aapt2 and javac without an Android SDK."""

import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[2]
JAVA = "dev.idroid.panel"
A = "{http://schemas.android.com/apk/res/android}"


class ApkIdentityTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        for name in ("scripts/build-apk.sh", "scripts/app-id.sh", "scripts/apk-manifest.py",
                     "app/AndroidManifest.xml", "app/res/xml/shortcuts.xml"):
            (self.root / name).parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(ROOT / name, self.root / name)
        (self.root / "app/src").mkdir()
        (self.root / "sdk/platforms/android-36").mkdir(parents=True)
        (self.root / "sdk/platforms/android-36/android.jar").touch()
        for name, body in {
            "sdk/build-tools/36/aapt2": 'printf "%s\\n" "$@" > "$1.args"',
            "bin/python3": 'exec "$TEST_PYTHON" "$@"',
            "bin/javac": 'printf "%s\\n" "$@" > javac.args; exit 42',
        }.items():
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(("#!/bin/sh\n" + body + "\n").encode())
            path.chmod(0o755)

    def build(self, expected=42, **options):
        env = os.environ.copy()
        for name in ("IDROID_APP_ID", "IDROID_APP_LABEL"):
            env.pop(name, None)
        env.update(options, ANDROID_HOME="sdk", VERSION_CODE="1", VERSION_NAME="test",
                   TEST_PYTHON=Path(sys.executable).as_posix())
        result = subprocess.run(["sh", "-c", 'PATH="$PWD/bin:$PATH" sh scripts/build-apk.sh'],
                                cwd=self.root, env=env, capture_output=True, text=True)
        self.assertEqual(result.returncode, expected, result.stderr)

    def test_default_uses_original_inputs(self):
        self.build()
        self.assertIn("app/res", (self.root / "compile.args").read_text().splitlines())
        args = (self.root / "link.args").read_text().splitlines()
        self.assertNotIn("--custom-package", args)
        manifest = self.root / args[args.index("--manifest") + 1]
        self.assertEqual(manifest.read_bytes(), (ROOT / "app/AndroidManifest.xml").read_bytes())
        self.assertIn("PANEL_PORT = 27042;", (self.root / "build/apk/gen/ApkConfig.java").read_text())

    def test_independent_overrides(self):
        for options, pkg, label in [
            ({"IDROID_APP_ID": JAVA + ".custom"}, JAVA + ".custom", "iDroid"),
            ({"IDROID_APP_LABEL": "Local build"}, JAVA, "Local build"),
        ]:
            with self.subTest(options=options):
                self.build(**options)
                manifest = ET.parse(self.root / "build/apk/AndroidManifest.xml").getroot()
                self.assertEqual(manifest.get("package"), pkg)
                self.assertEqual(manifest.find("application").get(A + "label"), label)

    def test_custom(self):
        pkg = "example.s25_test"
        label = 'S25 & "Friends" <test>'
        self.build(IDROID_APP_ID=pkg, IDROID_APP_LABEL=label)
        args = (self.root / "link.args").read_text().splitlines()
        self.assertEqual(args[args.index("--custom-package") + 1], JAVA)
        manifest = ET.parse(self.root / args[args.index("--manifest") + 1]).getroot()
        self.assertEqual(manifest.get("package"), pkg)
        app = manifest.find("application")
        self.assertEqual(app.get(A + "label"), label)
        self.assertEqual({p.get(A + "authorities") for p in app.findall("provider")},
                         {pkg + ".logs", pkg + ".shizuku"})
        for component in app:
            self.assertTrue(component.get(A + "name").startswith(JAVA + "."))
        settings = app.find("activity[@" + A + "name='" + JAVA + ".SettingsActivity']")
        self.assertEqual(settings.get(A + "taskAffinity"), pkg + ".settings")
        compile_args = (self.root / "compile.args").read_text().splitlines()
        res = self.root / compile_args[compile_args.index("--dir") + 1]
        intent = ET.parse(res / "xml/shortcuts.xml").find(".//intent")
        self.assertEqual(intent.get(A + "targetPackage"), pkg)
        self.assertEqual(intent.get(A + "targetClass"), JAVA + ".SettingsActivity")
        config = "build/apk/gen/ApkConfig.java"
        self.assertIn(config, (self.root / "javac.args").read_text().splitlines())
        self.assertIn('APPLICATION_ID = "' + pkg + '"', (self.root / config).read_text())
        self.assertIn("PANEL_PORT = 28042;", (self.root / config).read_text())

    def test_invalid_id(self):
        for value in ("", "single", "bad..id", "example.2bad", "a.b;cmd", "a.b\nc.d"):
            with self.subTest(value=value):
                self.build(expected=1, IDROID_APP_ID=value)
                self.assertFalse((self.root / "compile.args").exists())


if __name__ == "__main__":
    unittest.main()
