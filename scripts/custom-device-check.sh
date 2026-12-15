#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Read-only checks for the custom build on a phone over adb: which network Android uses, whether
# a 464XLAT CLAT link exists, what iDroid published for iOS, Shizuku, and the status bar disable
# flags the gesture guard sets. Changes nothing on the phone. Addresses are masked unless
# SHOW_ADDRESSES=1, so the output can be shared.
#
#   ANDROID_SERIAL=<serial> scripts/custom-device-check.sh [package]
set -u
if [ -n "${1:-}" ]; then IDROID_APP_ID=$1; fi
. "$(dirname "$0")/app-id.sh"
mask() { if [ "${SHOW_ADDRESSES:-0}" = 1 ]; then cat; else sed -E 's/([0-9]{1,3}\.){3}[0-9]{1,3}/<ipv4>/g; s/([0-9a-fA-F]{1,4}:){2,7}[0-9a-fA-F]{0,4}/<ipv6>/g'; fi; }
a() { adb shell "$@" 2>/dev/null | tr -d '\r'; }

echo "== device"
echo "model $(a getprop ro.product.model) · Android $(a getprop ro.build.version.release) (SDK $(a getprop ro.build.version.sdk))"
echo "navigation_mode $(a settings get secure navigation_mode)  (0 buttons, 2 gestures)"
echo "app $(a dumpsys package "$PKG" | grep -m1 versionName | sed 's/^ *//')"

echo "== default network"
a dumpsys connectivity | grep -m3 -E "Active default network|NetworkAgentInfo.*(WIFI|CELLULAR|VPN)" | cut -c1-200 | mask
echo "-- CLAT (464XLAT) links"
a ip -o addr show | grep -E " v4-" | awk '{print $2, $3, $4}' | mask || true
[ -z "$(a ip -o addr show | grep ' v4-')" ] && echo "none (dual-stack or Wi-Fi)"

echo "== what iDroid gave iOS (needs a debuggable build for run-as)"
if a run-as "$PKG" true >/dev/null 2>&1 && [ -z "$(a run-as "$PKG" true 2>&1)" ]; then
  echo "network-v4 bytes: $(a run-as "$PKG" sh -c 'wc -c < files/network-v4' 2>/dev/null)  (16 per IPv4 record; 0 = none)"
  echo "network-dns servers: $(a run-as "$PKG" sh -c 'grep -c . files/network-dns' 2>/dev/null)"
else
  echo "not debuggable: use Settings → Network diagnostics in the app instead"
fi

echo "== Shizuku"
if [ -n "$(a pidof shizuku_server)" ]; then echo "server running"; else echo "server not running"; fi

echo "== status bar disable flags (the gesture guard's, while iDroid is in front)"
a dumpsys statusbar | grep -E -i "mDisabled|disable" | head -6

echo "== guest reachability hint"
echo "Open iDroid → Settings → Network diagnostics → Run check, once on Wi-Fi and once on mobile data."
