#!/usr/bin/env bash
# Fetch the pinned native cores WayOut bundles, verified by sha256,
# plus the built-in seed list. Used by CI and by humans building
# from a fresh clone: the pins live in scripts/pins.env, this
# script only knows the road each artifact takes into the tree.
#
# Where files land (all gitignored, never committed):
#   app/libs/libv2ray.aar                              AndroidLibXrayLite
#   app/src/main/jniLibs/<abi>/libaether.so            Aether
#   app/src/main/jniLibs/<abi>/libzeptun.so            Zeptun
#   app/src/main/jniLibs/<abi>/libzeptun-jni.so        Zeptun JNI
#   app/src/main/jniLibs/<abi>/libhev-socks5-tunnel.so hev fallback
# <abi> is arm64-v8a and armeabi-v7a, the two shipped splits.
# AndroidLibXrayLite's one AAR already carries libgojni.so for
# both; the splits pick the folder per APK.
#   app/src/main/assets/mixed_seed.txt                 seed exit list
set -euo pipefail

cd "$(dirname "$0")/.."
# shellcheck disable=SC1091
. scripts/pins.env

for tool in curl tar unzip sha256sum; do
  command -v "$tool" >/dev/null 2>&1 || {
    echo "fetch-cores: $tool is required but not on PATH" >&2
    exit 1
  }
done

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

mkdir -p app/libs app/src/main/jniLibs/arm64-v8a app/src/main/jniLibs/armeabi-v7a

fetch() {
  # fetch <url> <sha256> <dest>
  curl -fsSL --retry 3 -o "$3" "$1"
  echo "$2  $3" | sha256sum -c -
}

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
  "$work/zeptun/jniLibs/arm64-v8a/libzeptun-jni.so" \
  app/src/main/jniLibs/arm64-v8a/
cp "$work/zeptun/jniLibs/armeabi-v7a/libzeptun.so" \
  "$work/zeptun/jniLibs/armeabi-v7a/libzeptun-jni.so" \
  app/src/main/jniLibs/armeabi-v7a/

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
# config links, and it must stay under the app's own 16 MiB
# list cap. Any failure stops the build loudly rather than
# silently shipping a seedless APK.
echo "Seed list mixed_iran.txt"
mkdir -p app/src/main/assets
curl -fsSL --retry 3 -o "$work/mixed_seed.txt" \
  "https://raw.githubusercontent.com/justVisiting992/xray-Config-Collector/main/mixed_iran.txt"
seed_links="$(grep -c '://' "$work/mixed_seed.txt" || true)"
seed_bytes="$(wc -c < "$work/mixed_seed.txt")"
if [ "$seed_links" -lt 1000 ] || [ "$seed_bytes" -ge 16777216 ]; then
  echo "fetch-cores: seed list unusable: $seed_links links, $seed_bytes bytes" >&2
  exit 1
fi
cp "$work/mixed_seed.txt" app/src/main/assets/mixed_seed.txt
echo "Seed list: $seed_links links, $seed_bytes bytes"

echo "Cores in place:"
ls -l app/libs/libv2ray.aar app/src/main/jniLibs/arm64-v8a/ app/src/main/jniLibs/armeabi-v7a/ app/src/main/assets/
