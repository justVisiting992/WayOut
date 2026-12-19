#!/usr/bin/env bash
# Version guard. The code is the truth: versionName and
# versionCode come from app/build.gradle.kts. This script fails
# when a release version handed to it (typed in the Actions tab
# or carried by a tag) disagrees with the code, and when either
# README points at a different version than the code, so a
# release can never ship with a stale badge, a stale download
# link, or a tag that names another build.
#
# Usage: scripts/check-version.sh [vX.Y.Z-suffix]
# Prints VERSION_NAME and VERSION_CODE lines for the caller.
set -euo pipefail

cd "$(dirname "$0")/.."
# shellcheck disable=SC1091
. scripts/pins.env

version_name="$(sed -n 's/.*versionName *= *"\([^"]*\)".*/\1/p' app/build.gradle.kts | head -n 1)"
version_code="$(sed -n 's/.*baseVersionCode *= *\([0-9][0-9]*\).*/\1/p' app/build.gradle.kts | head -n 1)"
if [ -z "$version_name" ] || [ -z "$version_code" ]; then
  echo "::error::Could not read versionName/versionCode from app/build.gradle.kts" >&2
  exit 1
fi
echo "Code version: $version_name (versionCode $version_code)"

if [ "${1:-}" != "" ] && [ "$1" != "v$version_name" ]; then
  echo "::error::Release version $1 does not match code versionName v$version_name. Bump app/build.gradle.kts or type the matching version." >&2
  exit 1
fi

for readme in README.md README.fa.md; do
  # Every release tag link must name the code version.
  tags="$(grep -o 'releases/tag/v[0-9][^)" ]*' "$readme" | sed 's|releases/tag/||' | sort -u || true)"
  for tag in $tags; do
    if [ "$tag" != "v$version_name" ]; then
      echo "::error::$readme links release $tag but code versionName is v$version_name" >&2
      exit 1
    fi
  done
  if [ -z "$tags" ]; then
    echo "::error::$readme has no releases/tag link for v$version_name" >&2
    exit 1
  fi
  # Shields badges escape a hyphen as a double hyphen:
  # version-v0.9.15--beta is v0.9.15-beta.
  badges="$(grep -o 'badge/version-v[0-9][^?)]*' "$readme" | sed 's|badge/version-||; s/--/-/g; s/-[0-9a-fA-F]\{6\}$//' | sort -u || true)"
  for badge in $badges; do
    if [ "$badge" != "v$version_name" ]; then
      echo "::error::$readme version badge says $badge but code versionName is v$version_name" >&2
      exit 1
    fi
  done
  if [ -z "$badges" ]; then
    echo "::error::$readme has no version badge for v$version_name" >&2
    exit 1
  fi
  # The verify-your-download fingerprint must stay printed and
  # must stay the pinned certificate.
  if ! grep -q "$EXPECTED_SIGNING_CERT_SHA256" "$readme"; then
    echo "::error::$readme does not print the pinned signing certificate fingerprint" >&2
    exit 1
  fi
  echo "$readme agrees: v$version_name, fingerprint printed"
done

# Two release notes from now on (user order, 2026-12-19): the
# notes file carries English under "## English" and Persian
# under "## پارسی"; the app shows the app language. A release
# missing either note fails here, before any build.
notes="docs/releases/v$version_name.md"
if [ ! -s "$notes" ]; then
  echo "::error::Release notes $notes missing or empty" >&2
  exit 1
fi
for heading in "## English" "## پارسی"; do
  if ! grep -qx "$heading" "$notes"; then
    echo "::error::$notes lacks the '$heading' release note" >&2
    exit 1
  fi
done
echo "$notes carries English and Persian notes"

echo "VERSION_NAME=$version_name"
echo "VERSION_CODE=$version_code"
