#!/usr/bin/env bash
# Fetch pinned cores plus seed, verified by sha256. Adapted from the
# Android scripts/fetch-cores.sh road: pins in pins.env, no stale seed
# survives a failed run, seed guards identical (1000 distinct parseable
# floor, 16 MiB cap), atomic seed install.
set -euo pipefail
cd "$(dirname "$0")/.."
. scripts/pins.env
for tool in curl unzip sha256sum python3; do
  command -v "$tool" >/dev/null 2>&1 || { echo "fetch-cores: $tool required" >&2; exit 1; }
done
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
mkdir -p cores assets
rm -f assets/mixed_seed.txt
fetch() { curl -fsSL --retry 3 -o "$3" "$1"; echo "$2  $3" | sha256sum -c -; }
echo "Aether $AETHER_VERSION win-x64"
fetch "$AETHER_WIN_X64_URL" "$AETHER_WIN_X64_SHA256" "$work/aether.zip"
unzip -o -q "$work/aether.zip" -d cores/aether
if [ -z "$XRAY_WIN_X64_URL" ]; then
  echo "fetch-cores: XRAY pin empty, not yet verified from PattN source. Refusing to guess." >&2
  exit 1
fi
fetch "$XRAY_WIN_X64_URL" "$XRAY_WIN_X64_SHA256" "$work/xray.zip"
unzip -o -q "$work/xray.zip" -d cores/xray
echo "Seed list mixed_iran.txt"
curl -fsSL --retry 3 --max-filesize 16777216 -o "$work/mixed_seed.txt" "$SEED_URL"
python3 scripts/validate-seed.py "$work/mixed_seed.txt"
cp "$work/mixed_seed.txt" assets/.mixed_seed.tmp
mv -f assets/.mixed_seed.tmp assets/mixed_seed.txt
ls -l cores assets
