#!/usr/bin/env bash
# Fetch pinned cores plus seed, verified by sha256. Adapted from the
# Android scripts/fetch-cores.sh road: pins in pins.env, no stale seed
# survives a failed run, seed guards identical (1000 distinct parseable
# floor, 16 MiB cap), atomic seed install.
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
PYTHON="$(command -v python3 || command -v python || true)"
[ -n "$PYTHON" ] || { echo "fetch-cores: python3 or python required" >&2; exit 1; }
extract() { "$PYTHON" -c 'import sys, zipfile; zipfile.ZipFile(sys.argv[1]).extractall(sys.argv[2])' "$1" "$2"; }
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
mkdir -p cores assets
rm -f assets/mixed_seed.txt
rm -rf cores/aether cores/xray
mkdir -p cores/aether cores/xray
fetch() { curl -fsSL --retry 3 --max-time 300 -o "$3" "$1"; echo "$2  $3" | sha256sum -c -; }
echo "Aether $AETHER_VERSION win-x64"
fetch "$AETHER_WIN_X64_URL" "$AETHER_WIN_X64_SHA256" "$work/aether.zip"
extract "$work/aether.zip" cores/aether
if [ ! -f cores/aether/aether.exe ]; then
  echo "fetch-cores: aether.exe not in the pinned Aether zip" >&2
  find cores/aether -type f >&2
  exit 1
fi
if [ -z "${XRAY_WIN_X64_URL:-}" ]; then
  echo "fetch-cores: XRAY pin empty, not yet verified from PattN source. Refusing to guess." >&2
  exit 1
fi
echo "Xray $XRAY_VERSION win-x64"
fetch "$XRAY_WIN_X64_URL" "$XRAY_WIN_X64_SHA256" "$work/xray.zip"
extract "$work/xray.zip" cores/xray
if [ -f cores/xray/xray.exe ]; then
  cp -f cores/xray/xray.exe cores/xray/p-xray-p.exe
fi
if [ ! -f cores/xray/p-xray-p.exe ]; then
  echo "fetch-cores: neither xray.exe nor p-xray-p.exe in the pinned Xray zip" >&2
  find cores/xray -type f >&2
  exit 1
fi
# The copy must be byte-identical to the pinned binary.
if [ -f cores/xray/xray.exe ]; then
  cmp cores/xray/xray.exe cores/xray/p-xray-p.exe
fi
echo "Seed list mixed_iran.txt"
curl -fsSL --retry 3 --max-time 120 --max-filesize 16777216 -o "$work/mixed_seed.txt" "$SEED_URL"
"$PYTHON" scripts/validate-seed.py "$work/mixed_seed.txt"
cp "$work/mixed_seed.txt" assets/.mixed_seed.tmp
mv -f assets/.mixed_seed.tmp assets/mixed_seed.txt
ls -l cores assets
