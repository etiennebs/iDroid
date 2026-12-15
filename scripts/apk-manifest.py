#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Stage a custom APK's manifest and resources without changing the source tree."""

import shutil
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ANDROID = "http://schemas.android.com/apk/res/android"
ET.register_namespace("android", ANDROID)
A = "{" + ANDROID + "}"


def stage(out, app_id, label):
    manifest = ET.parse("app/AndroidManifest.xml")
    root = manifest.getroot()
    java = root.attrib["package"]
    root.set("package", app_id)
    app = root.find("application")
    if label:
        # A leading @ or ? would be interpreted as a resource reference by aapt2.
        app.set(A + "label", "\\" + label if label.startswith(("@", "?")) else label)
    for component in app.iter():
        name = component.get(A + "name", "")
        if name.startswith("."):
            component.set(A + "name", java + name)
        for attr in (A + "authorities", A + "taskAffinity"):
            value = component.get(attr, "")
            if value.startswith(java + "."):
                component.set(attr, app_id + value[len(java):])
    manifest.write(out / "AndroidManifest.xml", encoding="utf-8", xml_declaration=True)

    # The long-press shortcut targets the installed package but keeps the Java class.
    shutil.copytree("app/res", out / "res")
    path = out / "res/xml/shortcuts.xml"
    shortcuts = ET.parse(path)
    for intent in shortcuts.iter("intent"):
        if intent.get(A + "targetPackage") == java:
            intent.set(A + "targetPackage", app_id)
    shortcuts.write(path, encoding="utf-8", xml_declaration=True)


if __name__ == "__main__":
    stage(Path(sys.argv[1]), sys.argv[2], sys.argv[3])
