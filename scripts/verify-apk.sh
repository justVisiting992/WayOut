#!/usr/bin/env bash
# Built-APK guard. Reads the APK itself, not the build files:
# badging must carry the code versionName and versionCode and
# arm64-v8a native code only. With --release, the signing
# certificate SHA-256 fingerprint must also match the pin in
# scripts/pins.env, derived from the published signed APK, so a
# release signed with the wrong key fails before publishing.
#
# Usage: scripts/verify-apk.sh <apk> [--release]
# Needs aapt2 and apksigner from the Android SDK build-tools,
# found on PATH or under $ANDROID_HOME / $ANDROID_SDK_ROOT.
set -euo pipefail

cd "$(dirname "$0")/.."
# shellcheck disable=SC1091
. scripts/pins.env

apk="${1:?usage: verify-apk.sh <apk> [--release]}"
release="${2:-}"
if [ ! -s "$apk" ]; then
  echo "::error::APK not found or empty: $apk" >&2
  exit 1
fi

find_tool() {
  if command -v "$1" >/dev/null 2>&1; then
    command -v "$1"
    return
  fi
  for root in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}"; do
    if [ -n "$root" ] && [ -d "$root/build-tools" ]; then
      # Newest build-tools wins.
      found="$(ls -d "$root"/build-tools/*/ 2>/dev/null | sort -V | tail -n 1)"
      if [ -n "$found" ] && [ -x "${found}$1" ]; then
        echo "${found}$1"
        return
      fi
    fi
  done
  echo "::error::$1 not found on PATH or under ANDROID_HOME build-tools" >&2
  exit 1
}

aapt2="$(find_tool aapt2)"
apksigner="$(find_tool apksigner)"

expected_name="$(sed -n 's/.*versionName *= *"\([^"]*\)".*/\1/p' app/build.gradle.kts | head -n 1)"
expected_code="$(sed -n 's/.*versionCode *= *\([0-9][0-9]*\).*/\1/p' app/build.gradle.kts | head -n 1)"

badging="$("$aapt2" dump badging "$apk")"
package_line="$(printf '%s\n' "$badging" | grep '^package:' | head -n 1)"
apk_name="$(printf '%s' "$package_line" | sed -n "s/.*versionName='\([^']*\)'.*/\1/p")"
apk_code="$(printf '%s' "$package_line" | sed -n "s/.*versionCode='\([^']*\)'.*/\1/p")"
if [ "$apk_name" != "$expected_name" ]; then
  echo "::error::APK versionName $apk_name does not match code versionName $expected_name" >&2
  exit 1
fi
if [ "$apk_code" != "$expected_code" ]; then
  echo "::error::APK versionCode $apk_code does not match code versionCode $expected_code" >&2
  exit 1
fi
native_line="$(printf '%s\n' "$badging" | grep '^native-code:' | head -n 1 || true)"
if [ "$native_line" != "native-code: 'arm64-v8a'" ]; then
  echo "::error::APK native code is [$native_line], expected exactly arm64-v8a" >&2
  exit 1
fi
echo "APK badging OK: versionName $apk_name, versionCode $apk_code, native-code arm64-v8a"

if [ "$release" = "--release" ]; then
  certs="$("$apksigner" verify --print-certs "$apk")"
  digest="$(printf '%s\n' "$certs" | sed -n 's/.*certificate SHA-256 digest: *\([0-9a-fA-F]*\).*/\1/p' | head -n 1 | tr 'A-F' 'a-f')"
  if [ -z "$digest" ]; then
    echo "::error::apksigner printed no SHA-256 certificate digest" >&2
    exit 1
  fi
  if [ "$digest" != "$EXPECTED_SIGNING_CERT_SHA256" ]; then
    echo "::error::Signing certificate $digest does not match the pinned $EXPECTED_SIGNING_CERT_SHA256. Refusing to publish an APK signed with a different key." >&2
    exit 1
  fi
  echo "Signing certificate OK: SHA-256 $digest"
fi
