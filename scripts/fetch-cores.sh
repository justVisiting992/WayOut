#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 the WayOut project
# Fetch the pinned native cores WayOut bundles, verified by sha256,
# plus the built-in seed list. Used by CI and by humans building
# from a fresh clone: the pins live in scripts/pins.env, this
# script only knows the road each artifact takes into the tree.
#
# Where files land (all gitignored, never committed):
#   app/libs/libv2ray.aar                              AndroidLibXrayLite
#   app/src/main/jniLibs/<abi>/libaether.so            Aether
#   app/src/main/jniLibs/<abi>/libzeptun.so            Zeptun
#   app/src/main/jniLibs/<abi>/libzeptun-jni.so        Zeptun JNI,
#     built by scripts/build-zeptun-jni.sh at the end of
#     this fetch, never copied from the zip: the zip bridge statically
#     links its own engine copy, so the flow callback could
#     never reach the running engine through it.
#   app/src/main/jniLibs/<abi>/libhev-socks5-tunnel.so hev fallback
# <abi> is arm64-v8a and armeabi-v7a, the two shipped splits.
# AndroidLibXrayLite's one AAR already carries libgojni.so for
# both; the splits pick the folder per APK.
#   app/src/main/assets/mixed_seed.txt                 seed exit list
#
# Section map:
#   1. Setup: repo root, pins.env, required tools, temp dir
#      with cleanup trap, destination folders, and removal
#      of any previous seed so a failed run leaves none.
#   2. fetch(): download one pinned artifact and verify its
#      sha256 pin before anything unpacks it.
#   3. Cores, one block per core: AndroidLibXrayLite AAR,
#      Aether per ABI, Zeptun both ABIs from one zip, hev
#      per ABI. Each block fetches, unpacks, copies into
#      the jniLibs folder of its ABI.
#   4. Seed list: fetch the Collector list, validate it
#      through scripts/verify-apk.sh --validate-seed (the
#      one validator, owned there), install atomically.
#   5. Zeptun JNI bridge: install the pinned NDK through
#      sdkmanager when absent, then build the bridge with
#      scripts/build-zeptun-jni.sh. This lives here, not
#      only in a CI step, so every road that fetches cores
#      lands a complete jniLibs set or fails closed.
#   6. Listing of what landed, for the build log.
# This script carries no parser of its own: python3 is
# required only because the seed validator it calls is the
# embedded Python in verify-apk.sh.
set -euo pipefail

cd "$(dirname "$0")/.."
# shellcheck disable=SC1091
. scripts/pins.env

for tool in curl tar unzip sha256sum python3; do
  command -v "$tool" >/dev/null 2>&1 || {
    echo "fetch-cores: $tool is required but not on PATH" >&2
    exit 1
  }
done

work="$(mktemp -d)"
seed_tmp=""
trap 'rm -rf "$work"; [ -z "$seed_tmp" ] || rm -f "$seed_tmp"' EXIT

mkdir -p app/libs app/src/main/jniLibs/arm64-v8a app/src/main/jniLibs/armeabi-v7a \
  app/src/main/assets

# No stale seed survives a failed run: the previous seed is
# removed before anything is fetched, so any failure below
# (a core, the seed fetch, its validation) leaves no seed
# asset for a later packaging step to pick up by accident.
# A fresh seed is installed only at the end, atomically.
rm -f app/src/main/assets/mixed_seed.txt \
  app/src/main/assets/.mixed_seed.txt.*

# Section 2: the one download road. Every pinned artifact
# passes through here, so no core can land unverified.
fetch() {
  # fetch <url> <sha256> <dest>
  curl -fsSL --retry 3 -o "$3" "$1"
  echo "$2  $3" | sha256sum -c -
}

# Section 3: cores. Version, URL and sha256 for every block
# come from pins.env; changing a core never edits this file.
echo "AndroidLibXrayLite $LIBV2RAY_VERSION"
fetch "$LIBV2RAY_URL" "$LIBV2RAY_SHA256" app/libs/libv2ray.aar

echo "Aether $AETHER_VERSION"
fetch "$AETHER_URL" "$AETHER_SHA256" "$work/aether-arm64.tar.gz"
mkdir -p "$work/aether-arm64"
tar --no-same-owner -xzf "$work/aether-arm64.tar.gz" -C "$work/aether-arm64"
cp "$work/aether-arm64/aether" app/src/main/jniLibs/arm64-v8a/libaether.so
fetch "$AETHER_ARMV7_URL" "$AETHER_ARMV7_SHA256" "$work/aether-armv7.tar.gz"
mkdir -p "$work/aether-armv7"
tar --no-same-owner -xzf "$work/aether-armv7.tar.gz" -C "$work/aether-armv7"
cp "$work/aether-armv7/aether" app/src/main/jniLibs/armeabi-v7a/libaether.so

echo "Zeptun $ZEPTUN_VERSION"
fetch "$ZEPTUN_URL" "$ZEPTUN_SHA256" "$work/zeptun.zip"
unzip -o -q "$work/zeptun.zip" -d "$work/zeptun"
cp "$work/zeptun/jniLibs/arm64-v8a/libzeptun.so" \
  app/src/main/jniLibs/arm64-v8a/
cp "$work/zeptun/jniLibs/armeabi-v7a/libzeptun.so" \
  app/src/main/jniLibs/armeabi-v7a/
# The vendored header must be the pinned zip's header.
echo "$ZEPTUN_HEADER_SHA256  $work/zeptun/zeptun.h" | sha256sum -c -
# No stale bridge survives: a skipped shim build must fail
# verify, never silently ship the old static-copy bridge.
rm -f app/src/main/jniLibs/arm64-v8a/libzeptun-jni.so \
  app/src/main/jniLibs/armeabi-v7a/libzeptun-jni.so

echo "hev-socks5-tunnel $HEV_VERSION"
fetch "$HEV_URL" "$HEV_SHA256" "$work/hev-arm64.zip"
unzip -o -q "$work/hev-arm64.zip" -d "$work/hev-arm64"
cp "$work/hev-arm64/libhev-socks5-tunnel.so" app/src/main/jniLibs/arm64-v8a/
fetch "$HEV_ARMV7_URL" "$HEV_ARMV7_SHA256" "$work/hev-armv7.zip"
unzip -o -q "$work/hev-armv7.zip" -d "$work/hev-armv7"
cp "$work/hev-armv7/libhev-socks5-tunnel.so" app/src/main/jniLibs/armeabi-v7a/

# Built-in seed list: the entire Collector mixed_iran.txt as
# of this build, shipped in the APK so a fresh install still
# has exit configs when the list download through the entry
# road fails. Fetched fresh here, never committed, so no
# stale snapshot rots in the repo and every release build
# carries the list as of that build. No sha pin: the list
# republishes every 12 hours by design. The guards instead:
# the fetch must succeed, the body must hold at least 1000
# distinct parseable configs (the exact count the app's own
# ProxyLink road returns, junk and verbatim duplicates never
# counted), and it must fit the app's own 16 MiB list cap,
# exactly 16 MiB included: the same boundary ListSeed, the
# cache and the list fetch enforce. The validator is the one
# scripts/verify-apk.sh owns and runs again on the extracted
# APK asset, so the fetch road and the APK road cannot
# drift. Any failure stops the build loudly rather than
# silently shipping a seedless or stale-seeded APK.
echo "Seed list mixed_iran.txt"
curl -fsSL --retry 3 --max-filesize 16777216 -o "$work/mixed_seed.txt" \
  "https://raw.githubusercontent.com/justVisiting992/xray-Config-Collector/main/mixed_iran.txt"
scripts/verify-apk.sh --validate-seed "$work/mixed_seed.txt"
# Atomic install: copy beside the destination, then rename
# over it, so the asset is never a half-written file and a
# reader never sees a torn seed.
seed_tmp="$(mktemp app/src/main/assets/.mixed_seed.txt.XXXXXX)"
cp "$work/mixed_seed.txt" "$seed_tmp"
mv -f "$seed_tmp" app/src/main/assets/mixed_seed.txt
seed_tmp=""

# Section 5: Zeptun JNI bridge. The bridge is built from
# the vendored source against the shared libzeptun.so
# landed above; the release zip's bridge is never used.
# The pinned NDK comes from scripts/pins.env and is
# installed through sdkmanager only when absent, the same
# road the CI step took. Any miss fails closed here: a
# fetch that cannot build the bridge must never leave a
# jniLibs set verify-apk.sh would reject later, or worse,
# one a packaging step could ship without the bridge.
echo "Zeptun JNI bridge (NDK $NDK_VERSION)"
sdk_root="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$sdk_root" ]; then
  echo "fetch-cores: ANDROID_HOME or ANDROID_SDK_ROOT must name the Android SDK" >&2
  echo "fetch-cores: the pinned NDK $NDK_VERSION is required to build libzeptun-jni.so" >&2
  exit 1
fi
if [ ! -d "$sdk_root/ndk/$NDK_VERSION" ]; then
  sdkmanager=""
  for candidate in \
    "$sdk_root/cmdline-tools/latest/bin/sdkmanager" \
    "$sdk_root/tools/bin/sdkmanager"; do
    if [ -x "$candidate" ]; then
      sdkmanager="$candidate"
      break
    fi
  done
  if [ -z "$sdkmanager" ] && command -v sdkmanager >/dev/null 2>&1; then
    sdkmanager="$(command -v sdkmanager)"
  fi
  if [ -z "$sdkmanager" ]; then
    echo "fetch-cores: pinned NDK $NDK_VERSION absent and no sdkmanager found" >&2
    echo "fetch-cores: looked under $sdk_root/cmdline-tools, $sdk_root/tools and PATH" >&2
    exit 1
  fi
  echo "Installing pinned NDK $NDK_VERSION with $sdkmanager"
  # yes answers the license prompts. Its SIGPIPE exit once
  # sdkmanager stops reading must not mask the real
  # verdict, so success is judged by the NDK landing.
  yes | "$sdkmanager" "ndk;$NDK_VERSION" >/dev/null || true
  if [ ! -d "$sdk_root/ndk/$NDK_VERSION" ]; then
    echo "fetch-cores: sdkmanager did not install pinned NDK $NDK_VERSION" >&2
    exit 1
  fi
fi
# build-zeptun-jni.sh reads the same SDK root variables
# and the same pin, and fails closed on any symbol,
# alignment or header miss.
ANDROID_HOME="$sdk_root" bash scripts/build-zeptun-jni.sh
for abi in arm64-v8a armeabi-v7a; do
  if [ ! -f "app/src/main/jniLibs/$abi/libzeptun-jni.so" ]; then
    echo "fetch-cores: libzeptun-jni.so missing for $abi after bridge build" >&2
    exit 1
  fi
done

# Section 6: report what landed.
echo "Cores in place:"
ls -l app/libs/libv2ray.aar app/src/main/jniLibs/arm64-v8a/ app/src/main/jniLibs/armeabi-v7a/ app/src/main/assets/
