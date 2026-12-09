#!/bin/bash
# Builds the bridge's two recovery zips from release-signed APKs (see sonybridge/README.md, "Recovery zip").
#   make-zips.sh <LilacSonyBridge.apk> <ImageProcessorPermission.apk> [out dir, default sonybridge/build/zip]
# Both APKs must be signed with the same key (the bridge gets the permission by signature); the zips themselves are
# unsigned, which LineageOS recovery accepts after "Signature verification failed" > "Install anyway?".
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
BRIDGE=${1:?bridge APK}; PERM=${2:?permission APK}; OUT=${3:-$HERE/build/zip}
BT=$(ls -d "${ANDROID_HOME:-$HOME/Library/Android/sdk}"/build-tools/* | sort -V | tail -1)
cert() { "$BT/apksigner" verify --print-certs "$1" 2>/dev/null | sed -n 's/^Signer #1 certificate SHA-256 digest: //p' || true; }
pkg() { "$BT/aapt2" dump packagename "$1"; }
[ "$(pkg "$BRIDGE")" = io.github.lilaccamera.sonybridge ] || { echo "$BRIDGE is not the bridge" >&2; exit 1; }
[ "$(pkg "$PERM")" = com.sonymobile.imageprocessor.permission ] || { echo "$PERM is not the permission package" >&2; exit 1; }
CB=$(cert "$BRIDGE"); CP=$(cert "$PERM")
[ -n "$CB" ] && [ "$CB" = "$CP" ] || { echo "the two APKs must be signed with the same key (bridge ${CB:-unsigned}, permission ${CP:-unsigned})" >&2; exit 1; }
echo "both signed by $CB"

STAMP=$(date -u +%Y-%m-%dT%H:%M:%S)   # the date the zip gives the files it writes
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
mkdir -p "$OUT"; OUT=$(cd "$OUT" && pwd)
zipdir() { # zipdir <name> <update-binary body>; the stage folder $T/$1 already holds its system files
  mkdir -p "$T/$1/META-INF/com/google/android" "$T/$1/META-INF/com/android"
  { echo '#!/sbin/sh'; echo "STAMP=$STAMP"; cat "$HERE/zip/common.sh" "$HERE/zip/$2"; } > "$T/$1/META-INF/com/google/android/update-binary"
  cp "$HERE/zip/metadata" "$T/$1/META-INF/com/android/metadata"
  sh -n "$T/$1/META-INF/com/google/android/update-binary"
  rm -f "$OUT/$1.zip"; (cd "$T/$1" && zip -qrX "$OUT/$1.zip" .)
  unzip -l "$OUT/$1.zip"
}
S="$T/LilacSonyBridge-install/system"
mkdir -p "$S/priv-app/LilacSonyBridge" "$S/app/ImageProcessorPermission" "$S/addon.d"
cp "$BRIDGE" "$S/priv-app/LilacSonyBridge/LilacSonyBridge.apk"
cp "$PERM" "$S/app/ImageProcessorPermission/ImageProcessorPermission.apk"
cp "$HERE/zip/70-lilac-sonybridge.sh" "$S/addon.d/"
sh -n "$S/addon.d/70-lilac-sonybridge.sh"
zipdir LilacSonyBridge-install install.sh
mkdir -p "$T/LilacSonyBridge-uninstall"
zipdir LilacSonyBridge-uninstall uninstall.sh
