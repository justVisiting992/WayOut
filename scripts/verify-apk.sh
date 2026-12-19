#!/usr/bin/env bash
# Built-APK guard. Reads the APK itself, not the build files:
# badging must carry the code versionName, the split
# versionCode for its ABI (base + 1 arm64-v8a, base + 2
# armeabi-v7a, PattNG's offsets), and exactly that one ABI's
# native code. The seed list and every bundled core library
# must be inside the APK for that ABI. With --release, the signing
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
base_code="$(sed -n 's/.*baseVersionCode *= *\([0-9][0-9]*\).*/\1/p' app/build.gradle.kts | head -n 1)"
if [ -z "$base_code" ]; then
  echo "::error::Could not read baseVersionCode from app/build.gradle.kts" >&2
  exit 1
fi

badging="$("$aapt2" dump badging "$apk")"
package_line="$(printf '%s\n' "$badging" | grep '^package:' | head -n 1)"
apk_name="$(printf '%s' "$package_line" | sed -n "s/.*versionName='\([^']*\)'.*/\1/p")"
apk_code="$(printf '%s' "$package_line" | sed -n "s/.*versionCode='\([^']*\)'.*/\1/p")"
if [ "$apk_name" != "$expected_name" ]; then
  echo "::error::APK versionName $apk_name does not match code versionName $expected_name" >&2
  exit 1
fi
native_line="$(printf '%s\n' "$badging" | grep '^native-code:' | head -n 1 || true)"
case "$native_line" in
  "native-code: 'arm64-v8a'") abi="arm64-v8a"; offset=1 ;;
  "native-code: 'armeabi-v7a'") abi="armeabi-v7a"; offset=2 ;;
  *)
    echo "::error::APK native code is [$native_line], expected exactly arm64-v8a or armeabi-v7a" >&2
    exit 1
    ;;
esac
expected_code=$((base_code + offset))
if [ "$apk_code" != "$expected_code" ]; then
  echo "::error::APK versionCode $apk_code does not match $abi split code $expected_code (base $base_code + $offset)" >&2
  exit 1
fi
echo "APK badging OK: versionName $apk_name, versionCode $apk_code, native-code $abi"

# Contents guard: the seed list and every bundled core for
# this ABI must be inside the APK, and no other ABI's native
# folder may ride along. A split that silently lost a core
# fails here, not on a phone.
listing="$(unzip -l "$apk" | awk '{print $4}')"
for entry in \
  "assets/mixed_seed.txt" \
  "lib/$abi/libaether.so" \
  "lib/$abi/libgojni.so" \
  "lib/$abi/libzeptun.so" \
  "lib/$abi/libzeptun-jni.so" \
  "lib/$abi/libhev-socks5-tunnel.so"; do
  if ! printf '%s\n' "$listing" | grep -qx "$entry"; then
    echo "::error::APK $apk is missing $entry" >&2
    exit 1
  fi
done
foreign="$(printf '%s\n' "$listing" | grep '^lib/' | grep -v "^lib/$abi/" || true)"
if [ -n "$foreign" ]; then
  echo "::error::APK $apk carries foreign native libraries: $foreign" >&2
  exit 1
fi
echo "APK contents OK: seed list and $abi cores present, no foreign ABI"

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
