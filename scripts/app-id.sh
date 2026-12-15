# SPDX-License-Identifier: GPL-3.0-or-later

# Shared by the APK build and adb scripts. Validate before using the ID in remote
# shell commands or paths. An explicitly empty ID must not select the official app.
JAVA_PACKAGE=dev.idroid.panel
PKG=${IDROID_APP_ID-$JAVA_PACKAGE}
if ! printf '%s\n' "$PKG" | LC_ALL=C awk '
    NR != 1 || !/^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$/ { exit 1 }
'; then
    echo "Invalid IDROID_APP_ID: expected a dotted Android application ID" >&2
    exit 1
fi
# Keep the custom panel and audio links outside the default app's port search.
APP_PANEL_PORT=27042
if [ "$PKG" != "$JAVA_PACKAGE" ]; then APP_PANEL_PORT=28042; fi
