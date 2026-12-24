#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 the WayOut project
# Build libzeptun-jni.so for both ABIs from the vendored
# upstream JNI source (app/src/main/cpp/zeptun_jni.c, MIT)
# plus the WayOut flow-callback adaptation, linked against
# the shared libzeptun.so fetch-cores.sh landed.
#
# Why not the release zip's bridge: it statically links its
# own engine copy and exports every zeptun_* symbol itself,
# so the handle lives inside that copy and no separate shim
# can register zeptun_set_flow_callback on the running
# engine. One engine, in libzeptun.so, handle owned here.
#
# Symbol pin: before compiling, every zeptun_* symbol the
# bridge needs must be a defined GLOBAL FUNC in the fetched
# libzeptun.so, per ABI. After compiling, the bridge must
# need libzeptun.so, reference zeptun_set_flow_callback as
# undefined, define JNI_OnLoad, and carry 16 KB LOAD
# alignment. Any miss fails the build: a Zeptun ABI drift
# becomes red CI, never a silent Unknown column.
set -euo pipefail

cd "$(dirname "$0")/.."
# shellcheck disable=SC1091
. scripts/pins.env

ndk_root="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}/ndk/$NDK_VERSION"
if [ ! -d "$ndk_root" ]; then
  echo "build-zeptun-jni: pinned NDK $NDK_VERSION not at $ndk_root" >&2
  echo "install it with: sdkmanager \"ndk;$NDK_VERSION\"" >&2
  exit 1
fi
toolchain="$ndk_root/toolchains/llvm/prebuilt/linux-x86_64/bin"
readelf="$toolchain/llvm-readelf"
strip_tool="$toolchain/llvm-strip"

# Header version must match the pin: v1.1.3 to 1/1/3.
pin_version="${ZEPTUN_VERSION#v}"
for part in MAJOR MINOR PATCH; do
  want="$(echo "$pin_version" | cut -d. -f$([ "$part" = MAJOR ] && echo 1 || ([ "$part" = MINOR ] && echo 2 || echo 3)))"
  got="$(grep -E "^#define ZEPTUN_VERSION_$part " app/src/main/cpp/zeptun.h | awk '{print $3}')"
  if [ "$got" != "$want" ]; then
    echo "build-zeptun-jni: vendored zeptun.h $part=$got, pin $ZEPTUN_VERSION" >&2
    exit 1
  fi
done

required_symbols="zeptun_set_flow_callback zeptun_create_from_toml \
zeptun_create zeptun_config_init zeptun_set_device_fd \
zeptun_set_protect_callback zeptun_run zeptun_stop \
zeptun_destroy zeptun_stats zeptun_version_string"

build_abi() {
  # build_abi <abi> <clang-target>
  local abi="$1" target="$2"
  local core="app/src/main/jniLibs/$abi/libzeptun.so"
  local out="app/src/main/jniLibs/$abi/libzeptun-jni.so"
  if [ ! -f "$core" ]; then
    echo "build-zeptun-jni: $core missing, run fetch-cores.sh first" >&2
    exit 1
  fi
  local dynsyms
  dynsyms="$("$readelf" --dyn-syms -W "$core")"
  for symbol in $required_symbols; do
    if ! echo "$dynsyms" | grep -E "GLOBAL +DEFAULT +[0-9]+ $symbol\$" >/dev/null; then
      echo "build-zeptun-jni: $core lacks defined GLOBAL $symbol" >&2
      exit 1
    fi
  done
  local tmp_out="$out.tmp"
  "$toolchain/clang" \
    --target="$target" \
    -O2 -fPIC -shared -std=c11 -Wall -Wextra -Werror \
    -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
    -Wl,-soname,libzeptun-jni.so \
    -Iapp/src/main/cpp \
    app/src/main/cpp/zeptun_jni.c \
    -L"app/src/main/jniLibs/$abi" -lzeptun -llog \
    -o "$tmp_out"
  "$strip_tool" "$tmp_out"
  local needed undef defined
  needed="$("$readelf" -d -W "$tmp_out")"
  echo "$needed" | grep -q "Shared library: \[libzeptun.so\]" || {
    echo "build-zeptun-jni: $abi bridge does not need libzeptun.so" >&2
    exit 1
  }
  undef="$("$readelf" --dyn-syms -W "$tmp_out")"
  echo "$undef" | grep -E "UND +zeptun_set_flow_callback\$" >/dev/null || {
    echo "build-zeptun-jni: $abi bridge lacks undefined zeptun_set_flow_callback" >&2
    exit 1
  }
  echo "$undef" | grep -E "GLOBAL +DEFAULT +[0-9]+ JNI_OnLoad\$" >/dev/null || {
    echo "build-zeptun-jni: $abi bridge lacks defined JNI_OnLoad" >&2
    exit 1
  }
  if "$readelf" -l -W "$tmp_out" | awk '$1 == "LOAD" && $NF != "0x4000" { bad = 1 } END { exit bad }'; then
    :
  else
    echo "build-zeptun-jni: $abi bridge LOAD alignment is not 16 KB" >&2
    exit 1
  fi
  mv -f "$tmp_out" "$out"
  echo "build-zeptun-jni: $out built against $core"
}

build_abi arm64-v8a aarch64-linux-android29
build_abi armeabi-v7a armv7a-linux-androideabi29
