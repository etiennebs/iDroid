<!-- SPDX-License-Identifier: GPL-3.0-or-later -->
# iDroid custom build (Galaxy S25): status

This build is based on **v0.8** (`5513f0f`). Its branches are in the local clone:

| Branch | Content |
| --- | --- |
| `custom/integration` | v0.8 plus the five workstreams below, merged |
| `custom/ws-c-network` | Workstream C: mobile data and 464XLAT, network diagnostics |
| `custom/ws-a-gestures` | Workstream A: Shizuku gesture guard |
| `custom/ws-b-account` | Workstream B: Apple Account job restore (backport of #1627) |
| `custom/ws-d-perf` | Workstream D: performance overlay (Codex, reviewed) |
| `custom/ws-e-package` | Workstream E: opt-in application ID for a side-by-side APK (Codex, reviewed) |

`main` and the upstream branches are untouched.

> **The APK has not been compiled or tested on a phone.** The packaging tests check
> build inputs without a JDK, Android SDK or NDK. Device behavior remains unverified.

## Changelog (against v0.8)

**Networking (C)**
- `guest/dns/idroid-dns.c`: on a **direct default route** (mobile data: Android gives the link
  no IPv4 gateway), en0's service now publishes **Router = en0's own address**. Apple's
  IPMonitor (`configd/Plugins/IPMonitor/ip_plugin.c`) demotes a service with no Router and
  installs **no default route** for it. Network Information then has no default path, so
  Settings and the App Store report offline while Safari still loads pages. A Router equal to
  the interface address means "all routes local to the interface", and IPMonitor installs the
  default route. On Wi-Fi (with a gateway) nothing changes. *Needs Xcode to build.*
- `NetworkLink.java`: on IPv6-only carriers, Android's IPv4 is on the CLAT's stacked
  `v4-<iface>` link, which `LinkProperties` does not list. The snapshot was then empty ("no
  IPv4 records", as in #2135). It now records the CLAT address as a direct default route.
- Network diagnostics now show the transport (Wi-Fi, mobile data, Ethernet, VPN), the IPv4
  route given to iOS (none, direct, via gateway) and the number of DNS servers. **Refresh link**
  publishes the default network again without restarting iOS.
- Backport #2106: guest HTTPS is reported separately when libc DNS fails.

**Gestures (A)**
- New **Settings → iOS gestures**: Shizuku status and permission, plus a switch (off by default) that
  turns off Android's notification shade, Quick Settings, Home and Recents gestures **only while
  iDroid is in front**. It uses `cmd statusbar send-disable-flag`, the mechanism setup wizards
  and lock-task mode use. Android is not modified, and nothing needs root or ADB at each start.
- Android's gestures come back whenever iDroid stops being the top resumed activity: on pause,
  multi-window, picture in picture, close or an uncaught crash. As a backstop, a single watchdog
  shell runs through Shizuku and is confirmed running before any flag is set. It clears the
  flags within about 4 s once iDroid has no resumed activity, even if iDroid was killed or
  Shizuku stopped. A reboot also clears them.
- **Emergency exit:** hold both volume keys for 3 seconds to restore Android's gestures and go to
  Android's Home. Locking the phone also restores them.
- Shizuku is used through a small client written from its published AIDL (`ShizukuLink.java`),
  with no library and no Gradle.

**Apple Account (B)**
- Backport of #1627: `fwprep` restores the Apple Account, iCloud and Find My launchd jobs on
  demand. In v0.8 these daemons are removed, which is why **Continue does nothing** in
  Settings → Sign in (#689).

## Apple ID / iCloud status

The investigation was done with Codex, read-only, from the source and issues #689, #852, #410
and #1627.

1. **Fixed in source:** v0.8 removes `akd`, `appleaccountd`, `adid`, `cdpd`, `apsd`, `cloudd`
   and related jobs (`tools/fwprep/launchd.go`), so Settings cannot reach AuthKit. The #1627
   backport restores them, and upstream testers then reached the password screen.
2. **Still missing:** `com.apple.hsa-authentication-server` (provided by `imagent`, still
   disabled upstream). Restoring it removed one lookup failure in an upstream test, but
   verification still failed.
3. **Hard blockers, not to be worked around:** device tests upstream show FairPlay device-type
   error 655, a zero ChipID and ECID (no hardware identity), anisette/ADI errors (-45059, -8025),
   and failed Secure Enclave-backed key creation and MobileActivation attestation. Apple's
   servers require identity that only genuine Apple hardware has. Faking it means spoofing device
   identity or using third-party anisette servers. Both are out of scope by your own
   requirements and by the project's rules.

**Conclusion:** sign-in, 2FA, iCloud sync, App Store downloads, Find My, iMessage and FaceTime
**cannot work legitimately** in iDroid today. Networking is not the blocker: AuthKit reached
Apple's configuration servers over TLS in upstream tests. What remains possible is local keychain
compatibility (for example upstream PR #2112, AKS selector 43), which helps apps but not sign-in.

## Networking status

| Case | Expected with this build | Verified |
| --- | --- | --- |
| Wi-Fi (gateway) | Unchanged from v0.8: works | No |
| Mobile data, dual-stack (direct IPv4 route) | iOS now sees a default route; apps should stop reporting offline | **No** |
| Mobile data, IPv6-only + 464XLAT | IPv4 snapshot no longer empty. IPMonitor treats the /32 CLAT address as a gateway route to itself, still with a default route; this needs a test | **No** |
| VPN on Android | Guest traffic uses Android sockets, so the VPN's routing applies | No |
| Wi-Fi ↔ mobile data handover | Snapshot republished on every LinkProperties change, and the kernel rechecks within 3 s | No |
| Native IPv6 inside iOS | Not added: en0 is IPv4-only, and IPv6 destinations go out through Android sockets | — |
| QUIC/HTTP3 | Still refused (needs NECP flow registration); browsers fall back to TCP | — |

The Wi-Fi icon and Settings' Wi-Fi state come from upstream's Wi-Fi bridge (#235, already in
v0.8). On mobile data iOS shows Wi-Fi off and no cellular service. That is accurate: iOS has no
modem. It reaches the Internet through Android anyway.

## Performance

v0.8 already has a refresh-rate cap (Auto/60/30), Turnip driver modes, ADPF hint sessions with
frame-critical threads, and render quality and zoom.

**New: Settings → Performance overlay** (off by default). It is upstream's #788, backported to
v0.8 by Codex (GPT-6.3-Astra) and extended. It shows:
- Delivered FPS, timed from iOS's frame arrivals on the hardware (GPU) and software paths.
  Android redraws are not counted, and a window where both paths deliver is left out of the
  average.
- Session average FPS, and 1% low over up to 500 frame intervals (shown after 100).
- A graph of the last 120 frame times, the display mode, the rate iOS requested, and the
  rendering path.
- CPU (100% = one core) and RAM (PSS) summed over **every iDroid process, iOS included**.
  Claude's review changed this: Codex's version counted only the Android UI process.
- Battery temperature (Android gives an app no SoC temperature).
- **GPU n/a**: an unprivileged app cannot read Adreno utilisation.

No GPU, kernel or scheduler optimisation was made without profiling. No benchmark has been run,
and none is claimed. Use the overlay, `gpu/perf/present.py`, Perfetto and simpleperf on the phone
to find the actual bottlenecks first.

## Review

Codex (GPT-6.3-Astra) wrote workstreams D (overlay) and E (application ID), which Claude reviewed.
Codex also reviewed workstreams A and C. All 8 findings were fixed in follow-up
commits: Shizuku loss, multi-window and Watch cases in the guard; the watchdog handshake;
command timeouts; the provider caller check; Shizuku metadata; Refresh status; and the /32 note.

## Shizuku setup (once)

1. Install Shizuku from https://shizuku.rikka.app/download/.
2. Turn on Developer options and **Wireless debugging**, open Shizuku, then **Pairing** and pair
   from the notification.
3. Tap **Start** in Shizuku. It must be started again after each reboot (Android limit without
   root).
4. Open iDroid, then **Settings → iOS gestures**. Tap **Shizuku** and allow iDroid. Turn on **Keep
   Android's edge gestures off**.
5. Check: swipe down from the top right (Control Center) and the top left (Notification Center),
   swipe up from the bottom (Home), and swipe up and hold (App Switcher).

Open question for the S25: whether One UI's launcher honours DISABLE_HOME/DISABLE_RECENT under
gesture navigation as AOSP's Launcher3 does. `scripts/custom-device-check.sh` shows the flags
SystemUI holds.

## Installation and migration

- Your installed iDroid is signed with the project's private release key. A local build is signed
  with your own key, so **Android refuses to install it over the official app**. Android does not
  remove anything in that case: your app, firmware and iOS data stay as they are.
- **Do not uninstall the official app to make room.** That deletes its prepared firmware and iOS data.
- For a separate install, follow [Building a side-by-side APK](#building-a-side-by-side-apk).
  Budget for another firmware download (~11 GB) and preparation (~50 GB free).
- iOS data cannot move between the two apps without root: each app's data is private.

## How to build the APK

From a Linux or macOS machine with ~25 GB free (see `docs/building.md`):

```sh
# Run from the checkout containing the changes you want to build.
scripts/build.sh && scripts/build-fwprep.sh
scripts/gpu-sources.sh && scripts/build-gpu.sh   # GPU rendering
scripts/build-dns.sh                              # macOS + Xcode only (needed for the cellular fix)
scripts/build-apk.sh                              # default ID, not for side-by-side installation
```

Alternatively, CI: `.github/workflows/apk.yml` builds everything except the iOS parts on GitHub's
Ubuntu runners. The iOS parts run on a self-hosted `xcode-27` runner that a fork does not have.

## Device test plan

Run `scripts/custom-device-check.sh` with the phone on Wi-Fi, then again on mobile data. In each
case, run **Settings → Network diagnostics → Run check**, open the App Store, and load a page in
Safari. Then test the gesture steps above with gesture navigation, and again with 3-button
navigation.

## Building a side-by-side APK

From a checkout with this change, build the components you need as described in
[docs/building.md](docs/building.md). With Python 3 and Go available, run the following
for a private test build. Keep the ID exported for any later device scripts in this shell.

```sh
export IDROID_APP_ID=dev.idroid.panel.custom
scripts/build.sh &&
  IDROID_APP_LABEL="iDroid S25" scripts/build-apk.sh &&
  adb install build/apk/idroid.apk &&
  adb shell am start -n "$IDROID_APP_ID/dev.idroid.panel.MainActivity"
```

The ID selects the installed package and both provider authorities. The label alone
doesn't create a separate install. The build creates or reuses **your own** local
`build/debug.keystore`. Keep it for updates to this ID. You never need or reuse the
project's private signing key. Leave the official app installed. The second app has
its own storage and must download and prepare its own firmware.

Before distributing a modified build, follow [TRADEMARKS.md](TRADEMARKS.md). Choose a
distinct name, package and icon, and replace the project artwork and boot picture.
These options leave the Java namespace, in-app branding and artwork unchanged.
