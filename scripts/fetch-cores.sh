#!/usr/bin/env bash
# Fetch the pinned native cores WayOut bundles, verified by sha256.
# Used by CI and by humans building from a fresh clone: the pins
# live in scripts/pins.env, this script only knows the road each
# artifact takes into the tree.
#
# Where files land (all gitignored, never committed):
#   app/libs/libv2ray.aar                              AndroidLibXrayLite
#   app/src/main/jniLibs/arm64-v8a/libaether.so        Aether
#   app/src/main/jniLibs/arm64-v8a/libzeptun.so        Zeptun
#   app/src/main/jniLibs/arm64-v8a/libzeptun-jni.so    Zeptun JNI
#   app/src/main/jniLibs/arm64-v8a/libhev-socks5-tunnel.so  hev fallback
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

mkdir -p app/libs app/src/main/jniLibs/arm64-v8a

fetch() {
  # fetch <url> <sha256> <dest>
  curl -fsSL --retry 3 -o "$3" "$1"
  echo "$2  $3" | sha256sum -c -
}

echo "AndroidLibXrayLite $LIBV2RAY_VERSION"
fetch "$LIBV2RAY_URL" "$LIBV2RAY_SHA256" app/libs/libv2ray.aar

echo "Aether $AETHER_VERSION"
fetch "$AETHER_URL" "$AETHER_SHA256" "$work/aether.tar.gz"
tar xzf "$work/aether.tar.gz" -C "$work"
cp "$work/aether" app/src/main/jniLibs/arm64-v8a/libaether.so

echo "Zeptun $ZEPTUN_VERSION"
fetch "$ZEPTUN_URL" "$ZEPTUN_SHA256" "$work/zeptun.zip"
unzip -o -q "$work/zeptun.zip" -d "$work/zeptun"
cp "$work/zeptun/jniLibs/arm64-v8a/libzeptun.so" \
  "$work/zeptun/jniLibs/arm64-v8a/libzeptun-jni.so" \
  app/src/main/jniLibs/arm64-v8a/

echo "hev-socks5-tunnel $HEV_VERSION"
fetch "$HEV_URL" "$HEV_SHA256" "$work/hev.zip"
unzip -o -q "$work/hev.zip" -d "$work/hev"
cp "$work/hev/libhev-socks5-tunnel.so" app/src/main/jniLibs/arm64-v8a/

echo "Cores in place:"
ls -l app/libs/libv2ray.aar app/src/main/jniLibs/arm64-v8a/
