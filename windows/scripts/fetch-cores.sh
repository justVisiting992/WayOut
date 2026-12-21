#!/usr/bin/env bash
# Fetch pinned cores plus seed, verified by sha256. Adapted from the
# Android scripts/fetch-cores.sh road: pins in pins.env, no stale seed
# survives a failed run, seed guards identical (1000 distinct parseable
# floor, 16 MiB cap), atomic seed install. The geo seed is cut here
# too, from the pinned Xray geo files, so the first connection routes
# on bundled exact-category data instead of a download.
#
# Core folders are cleaned before unzip, so a renamed or dropped
# file from an older core can never ride along. The Xray binary is
# copied to p-xray-p.exe, the PattN byte-identical copy discipline
# EngineFolders expects; packaging refuses a staging without it.
set -euo pipefail
cd "$(dirname "$0")/.."
. scripts/pins.env
for tool in curl sha256sum; do
  command -v "$tool" >/dev/null 2>&1 || { echo "fetch-cores: $tool required" >&2; exit 1; }
done
# No unzip: the Windows runner's Git Bash does not ship it (CI 238
# packaging died on exactly that), while python zipfile is already
# the founded road in verify-exe.py. The runner guarantees python,
# not python3, so accept either name.
# python first: on Windows python3 can be the Microsoft Store
# stub while a real python stands beside it. Prove the pick
# runs before trusting it.
PYTHON=""
for candidate in python python3; do
  if command -v "$candidate" >/dev/null 2>&1 &&
     "$candidate" -c 'import zipfile' >/dev/null 2>&1; then
    PYTHON="$candidate"; break
  fi
done
[ -n "$PYTHON" ] || { echo "fetch-cores: working python required" >&2; exit 1; }
extract() { "$PYTHON" -c 'import sys, zipfile; zipfile.ZipFile(sys.argv[1]).extractall(sys.argv[2])' "$1" "$2"; }
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
mkdir -p cores assets
rm -f assets/mixed_seed.txt
# No stale geo seed survives a failed run either: a seed cut
# from an older pin must never ride into a package whose
# cores moved on.
rm -rf assets/geo-seed
rm -rf cores/aether cores/xray cores/xray-x64 cores/xray-arm64
mkdir -p cores/aether cores/xray-x64 cores/xray-arm64
fetch() { curl -fsSL --proto '=https' --proto-redir '=https' --retry 3 --max-time 300 --max-filesize "$4" -o "$3" "$1"; echo "$2  $3" | sha256sum -c -; }
echo "Aether $AETHER_VERSION win-x64"
fetch "$AETHER_WIN_X64_URL" "$AETHER_WIN_X64_SHA256" "$work/aether.zip" "$AETHER_ZIP_MAX_BYTES"
extract "$work/aether.zip" cores/aether
if [ ! -f cores/aether/aether.exe ]; then
  echo "fetch-cores: aether.exe not in the pinned Aether zip" >&2
  find cores/aether -type f >&2
  exit 1
fi
# One Xray staging per architecture, PattN package-zip.yml road:
# windows-arm64 gets the native arm64 Xray asset, not the x64 one.
# Each zip carries its own signed wintun.dll for that architecture,
# so TUN is native on both. A staging without wintun.dll fails
# here, at fetch time, not on a user device at TUN time.
fetch_xray() {
  local label="$1" url="$2" sha="$3" dir="$4"
  if [ -z "$url" ] || [ -z "$sha" ]; then
    echo "fetch-cores: Xray $label pin empty. Refusing to guess." >&2
    exit 1
  fi
  echo "Xray $XRAY_VERSION $label"
  fetch "$url" "$sha" "$work/xray-$label.zip" "$XRAY_ZIP_MAX_BYTES"
  extract "$work/xray-$label.zip" "$dir"
  if [ -f "$dir/xray.exe" ]; then
    cp -f "$dir/xray.exe" "$dir/p-xray-p.exe"
  fi
  if [ ! -f "$dir/p-xray-p.exe" ]; then
    echo "fetch-cores: neither xray.exe nor p-xray-p.exe in the pinned Xray $label zip" >&2
    find "$dir" -type f >&2
    exit 1
  fi
  # The copy must be byte-identical to the pinned binary.
  if [ -f "$dir/xray.exe" ]; then
    cmp "$dir/xray.exe" "$dir/p-xray-p.exe"
  fi
  if [ ! -f "$dir/wintun.dll" ]; then
    echo "fetch-cores: wintun.dll missing from the pinned Xray $label zip, TUN cannot work" >&2
    find "$dir" -type f >&2
    exit 1
  fi
}
fetch_xray win-x64 "${XRAY_WIN_X64_URL:-}" "${XRAY_WIN_X64_SHA256:-}" cores/xray-x64
fetch_xray win-arm64 "${XRAY_WIN_ARM64_URL:-}" "${XRAY_WIN_ARM64_SHA256:-}" cores/xray-arm64
# Core architecture precheck, at fetch time: sha256 pins prove
# the bytes are the pinned bytes, never that the pin itself
# names the right architecture. A swapped x64/arm64 pin pair
# would otherwise surface only in verify-exe after both
# publishes, or on a device. Machine types now: Aether x64,
# Xray and wintun native per arch, same table as the zip gate.
"$PYTHON" scripts/verify-exe.py --cores-dir cores
# Geo seed from the pinned Xray geo files, generation the
# pinned XRAY_VERSION: exact categories only (geosite
# PRIVATE, CATEGORY-ADS-ALL, CATEGORY-IR; geoip IR; small
# PRIVATE and CN from the same pinned geoip), manifest with
# hashes, sizes and categories, fail closed on any drift.
# Both architecture zips must carry identical geo bytes, so
# one cut serves both packages. The full geo files stay in
# the core staging only; packaging bans them from bin/xray
# and ships this seed beside the exe instead.
echo "Geo seed from pinned Xray $XRAY_VERSION geo files"
"$PYTHON" scripts/make-geo-seed.py \
  --geosite cores/xray-x64/geosite.dat \
  --geoip cores/xray-x64/geoip.dat \
  --also-geosite cores/xray-arm64/geosite.dat \
  --also-geoip cores/xray-arm64/geoip.dat \
  --generation "$XRAY_VERSION" \
  --out assets/geo-seed
echo "Seed list mixed_iran.txt"
curl -fsSL --proto '=https' --proto-redir '=https' --retry 3 --max-time 120 --max-filesize 16777216 -o "$work/mixed_seed.txt" "$SEED_URL"
"$PYTHON" scripts/validate-seed.py "$work/mixed_seed.txt"
# Seed evidence into the package log: hash and size of the exact
# list that ships, so a stale or swapped seed is visible in CI.
echo "Seed sha256: $(sha256sum "$work/mixed_seed.txt" | cut -d' ' -f1) bytes: $(wc -c < "$work/mixed_seed.txt")"
cp "$work/mixed_seed.txt" assets/.mixed_seed.tmp
mv -f assets/.mixed_seed.tmp assets/mixed_seed.txt
ls -l cores assets assets/geo-seed
