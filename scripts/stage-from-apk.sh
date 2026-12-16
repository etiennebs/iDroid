#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Stages the parts only a Mac with Xcode (or the GPU toolchain) builds from an official
# iDroid APK into build/, where scripts/build-apk.sh looks for them, so a Linux host can
# pack an APK with its own ikernel, app and fwprep. The APK must be built from the same
# commit (the "beta" release follows main): its GPU host and guest daemons speak the
# links of the ikernel and app built here.
#
#   scripts/stage-from-apk.sh iDroid-beta.apk
set -e
[ -f "$1" ] || { echo "usage: $0 APK" >&2; exit 1; }
cd "$(dirname "$0")/.."
APK="$(cd "$(dirname "$1")" && pwd)/$(basename "$1")"
X=build/stage-apk
rm -rf "$X" && mkdir -p "$X" && (cd "$X" && unzip -q "$APK")
L="$X/lib/arm64-v8a"
A="$X/assets"

# The GPU host, its library and compile helper, the Metal bundles and the Vulkan adapter.
mkdir -p build/gpu/host/bin build/gpu/host/lib build/gpu/driver
cp "$L/libgpuhost.so" build/gpu/host/bin/gpu-host
cp "$L/libreims_vgpu.so" build/gpu/host/lib/libreims_vgpu.so
cp "$L/libreims_vgpu_compile.so" build/gpu/host/bin/reims-vgpu-compile
for b in gpu:bundle gpu-watch:bundle-watch gpu-mac:bundle-mac; do
  src="$A/${b%%:*}/reims-graphics.bundle"
  dst="build/gpu/${b#*:}"
  if [ -d "$src" ]; then rm -rf "$dst" && mkdir -p "$dst" && cp -R "$src" "$dst/"; fi
done
rm -f build/gpu/driver/*.so
for so in "$L"/*.so; do
  case "$(basename "$so")" in
    libikernel.so|libidroidpanel.so|libidroidrelay.so|libfwprep.so|libgpuhost.so|libreims_vgpu.so|libreims_vgpu_compile.so) ;;
    *) cp "$so" build/gpu/driver/ ;;
  esac
done
# The driver's notices: what the APK's NOTICES.txt carries after the Go modules.
awk '/^== (Mesa|libadrenotools|linkernsbypass)/ {on=1} on' "$A/NOTICES.txt" > build/gpu/driver/LICENSES.txt

# The camera provider, the speaker's drivers and the daemons.
mkdir -p build/camera build/guest-audio build/guest-audio-mac build/guest-installer build/guest-dns build/guest-location
[ -f "$A/camera/ISP.mediacapture" ] && cp "$A/camera/ISP.mediacapture" build/camera/
rm -rf build/guest-audio/iDroidAudio.driver build/guest-audio-mac/iDroidAudio.driver
[ -d "$A/audio/iDroidAudio.driver" ] && cp -R "$A/audio/iDroidAudio.driver" build/guest-audio/
[ -d "$A/audio-mac/iDroidAudio.driver" ] && cp -R "$A/audio-mac/iDroidAudio.driver" build/guest-audio-mac/
for f in idroid-installd idroid-map-snapshot.dylib idroid-sensors.dylib; do
  [ -f "$A/daemons/$f" ] && cp "$A/daemons/$f" build/guest-installer/
done
[ -f "$A/daemons/idroid-dns" ] && cp "$A/daemons/idroid-dns" build/guest-dns/
[ -f "$A/daemons/idroid-location" ] && cp "$A/daemons/idroid-location" build/guest-location/
[ -f "$A/daemons-mac/idroid-dns" ] && cp "$A/daemons-mac/idroid-dns" build/guest-dns/idroid-dns-mac
if [ -d "$A/share/Payload" ]; then
  rm -rf build/guest-installer/share && mkdir -p build/guest-installer/share
  cp -R "$A/share/Payload" build/guest-installer/share/
fi
# The modes need no care: the app sets them as it copies these into the root (GuestFiles).
rm -rf "$X"
echo "stage-from-apk.sh: staged GPU and guest parts from $(basename "$APK")"
