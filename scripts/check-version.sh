#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 the WayOut project
# Version guard. The code is the truth: versionName and
# baseVersionCode come from app/build.gradle.kts, anchored to
# their one assignment each. This script fails when a release
# version handed to it (typed in the Actions tab or carried by
# a tag) disagrees with the code, when any README points
# at a different version than the code (release tag links,
# version badge, download badge and its alt text), when a
# README states a bundled core version other than the
# scripts/pins.env pin, when the printed signing fingerprint
# is not the pinned 64-digit hex digest, and when the release
# notes are not exactly one English note then one Persian
# note, no preamble, both nonempty and each within the app's
# 12000-character per-language cap. A release can therefore
# never ship with a stale badge, a stale download link, a
# stale core claim, or a note the app would truncate.
#
# VersionCode monotonicity against the previous release is
# deliberately not checked here: nothing in the repo records
# the previous release's code, so a local check would be
# guessing. The bump-past-both-offsets rule lives in
# app/build.gradle.kts beside the base.
#
# Usage: scripts/check-version.sh [vX.Y.Z-suffix]
# Prints VERSION_NAME and VERSION_CODE lines for the caller.
#
# Section map:
#   1. Arguments and python3 presence.
#   2. Anchored code version: exactly one versionName and
#      one baseVersionCode in app/build.gradle.kts, shape
#      checked, and the optional release argument must
#      equal v<versionName>.
#   3. Pinned signing fingerprint shape: a whole 64-digit
#      hex digest before it is searched for anywhere.
#   4. Embedded Python, first half: all four READMEs must
#      agree with the code version (release tag links,
#      version badge, both direct APK download buttons and
#      their alt text), print the
#      pinned fingerprint whole, and state each bundled
#      core at its pins.env version.
#   5. Embedded Python, second half: the committed release
#      notes carry exactly one English then one Persian
#      section, coherent line endings, each nonempty and
#      within the app cap.
#   6. VERSION_NAME and VERSION_CODE lines for the caller.
set -euo pipefail

cd "$(dirname "$0")/.."
# shellcheck disable=SC1091
. scripts/pins.env

if [ "$#" -gt 1 ]; then
  echo "::error::usage: check-version.sh [vX.Y.Z-suffix] (extra argument: $2)" >&2
  exit 1
fi
command -v python3 >/dev/null 2>&1 || {
  echo "::error::python3 is required but not on PATH" >&2
  exit 1
}

# Anchored, exactly one each: a comment or a buildConfigField
# mentioning versionName must never be read as the version,
# and a second assignment must never hide behind the first.
name_assignments="$(grep -cE '^[[:space:]]*versionName[[:space:]]*=' app/build.gradle.kts || true)"
code_assignments="$(grep -cE '^val baseVersionCode[[:space:]]*=' app/build.gradle.kts || true)"
if [ "$name_assignments" -ne 1 ] || [ "$code_assignments" -ne 1 ]; then
  echo "::error::app/build.gradle.kts must carry exactly one versionName assignment and one val baseVersionCode (found $name_assignments and $code_assignments)" >&2
  exit 1
fi
version_name="$(sed -n 's/^[[:space:]]*versionName[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' app/build.gradle.kts)"
version_code="$(sed -n 's/^val baseVersionCode[[:space:]]*=[[:space:]]*\([0-9][0-9]*\).*/\1/p' app/build.gradle.kts)"
if [ -z "$version_name" ] || [ -z "$version_code" ]; then
  echo "::error::Could not read versionName/baseVersionCode from app/build.gradle.kts" >&2
  exit 1
fi
if ! printf '%s' "$version_name" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+(\.[0-9]+)?(-[0-9A-Za-z.-]+)?$'; then
  echo "::error::versionName $version_name in app/build.gradle.kts is not a X.Y.Z[.W][-suffix] version" >&2
  exit 1
fi
if [ "$version_code" -le 0 ]; then
  echo "::error::baseVersionCode $version_code in app/build.gradle.kts is not positive" >&2
  exit 1
fi
echo "Code version: $version_name (versionCode $version_code)"

if [ "${1:-}" != "" ] && [ "$1" != "v$version_name" ]; then
  echo "::error::Release version $1 does not match code versionName v$version_name. Bump app/build.gradle.kts or type the matching version." >&2
  exit 1
fi

# The pinned fingerprint must be a whole SHA-256 digest
# before it is searched for: an empty or truncated pin would
# otherwise match every README by substring.
pinned_fingerprint="$(printf '%s' "${EXPECTED_SIGNING_CERT_SHA256:-}" | tr 'A-F' 'a-f')"
if ! printf '%s' "$pinned_fingerprint" | grep -Eq '^[0-9a-f]{64}$'; then
  echo "::error::EXPECTED_SIGNING_CERT_SHA256 in scripts/pins.env is not a 64-digit hex SHA-256 fingerprint" >&2
  exit 1
fi

python3 - "$version_name" "$pinned_fingerprint" \
  "${LIBV2RAY_VERSION:-}" "${AETHER_VERSION:-}" \
  "${ZEPTUN_VERSION:-}" "${HEV_VERSION:-}" <<'PYEOF'
# Embedded Python map: helpers (fail, read_text,
# shield_version), then section 4, the per-README agreement
# loop, then section 5, the release-notes shape check.
# Arguments arrive from the shell: code version, pinned
# fingerprint, and the four core version pins.
import re
import sys

version, fingerprint = sys.argv[1], sys.argv[2]
core_pins = {
    "AndroidLibXrayLite": sys.argv[3],
    "Aether": sys.argv[4],
    "Zeptun": sys.argv[5],
}
hev_pin = sys.argv[6]
wanted = "v" + version


def fail(message):
    print(f"::error::{message}", file=sys.stderr)
    sys.exit(1)


def read_text(path):
    try:
        with open(path, "rb") as handle:
            return handle.read().decode("utf-8")
    except (OSError, UnicodeDecodeError) as error:
        fail(f"{path} unreadable as UTF-8: {error}")


def shield_version(raw):
    # Shields escapes a hyphen as a double hyphen and appends
    # -<color>: version-v0.9.18--beta-0ea472 is v0.9.18-beta.
    match = re.fullmatch(r"(v.+)-([0-9A-Za-z]+)", raw)
    if match is None:
        return None
    return match.group(1).replace("--", "-")


# Section 4: README agreement, same checks for all four files.
for readme in ("README.md", "README.fa.md", "README.zh-CN.md", "README.ru.md"):
    text = read_text(readme)

    # Every release tag link must name the code version.
    tags = re.findall(r"releases/tag/(v[^\s)\"']+)", text)
    if not tags:
        fail(f"{readme} has no releases/tag link for {wanted}")
    for tag in tags:
        if tag != wanted:
            fail(f"{readme} links release {tag} but code versionName is {wanted}")

    # Every version badge must name the code version.
    badges = re.findall(r"badge/version-([^\s?\"')]+)", text)
    if not badges:
        fail(f"{readme} has no version badge for {wanted}")
    for badge in badges:
        if shield_version(badge) != wanted:
            fail(
                f"{readme} version badge says {badge} "
                f"but code versionName is {wanted}"
            )

    # Two download buttons, one per ABI, each linking straight
    # to its APK asset, never to the release page. Badge, alt
    # text and direct link must all name the code version and
    # the same ABI, exactly once each.
    abis = ("arm64-v8a", "armeabi-v7a")
    downloads = re.findall(r"badge/DOWNLOAD-([^\s?\"')]+)", text)
    found_badges = []
    for download in downloads:
        match = re.fullmatch(r"(.+)_(v.+)-([0-9A-Za-z]+)", download)
        abi = match.group(1).replace("--", "-") if match else None
        named = match.group(2).replace("--", "-") if match else None
        if abi not in abis or named != wanted:
            fail(
                f"{readme} download badge says {download} "
                f"but code versionName is {wanted} and ABIs are {abis}"
            )
        found_badges.append(abi)
    if sorted(found_badges) != sorted(abis):
        fail(f"{readme} download badges are {found_badges}, want one per ABI {abis}")
    alts = re.findall(r'alt="Download WayOut ([^"]*)"', text)
    if sorted(alts) != sorted(f"{wanted} {abi} APK" for abi in abis):
        fail(f"{readme} download alt texts are {alts}, want one per ABI for {wanted}")
    direct = re.findall(r"releases/download/([^\s\"')]+)", text)
    want_direct = sorted(f"{wanted}/WayOut-{wanted}-{abi}.apk" for abi in abis)
    if sorted(direct) != want_direct:
        fail(f"{readme} direct APK links are {direct}, want {want_direct}")

    # The verify-your-download fingerprint must stay printed,
    # whole, as the pinned certificate: not a substring of a
    # longer hex string.
    if not re.search(
        r"(?<![0-9a-fA-F])" + fingerprint + r"(?![0-9a-fA-F])",
        text,
        re.IGNORECASE,
    ):
        fail(f"{readme} does not print the pinned signing certificate fingerprint")

    # Bundled core versions stated in the README must be the
    # pins.env pins. A version named beside a core is a claim
    # about that core; every such claim must match, and each
    # core must be claimed at least once.
    for core, pin in core_pins.items():
        if not pin:
            fail(f"scripts/pins.env carries no version pin for {core}")
        stated = re.findall(
            re.escape(core) + r"[^\n]{0,40}?(v\d+(?:\.\d+)+)", text
        )
        if not stated:
            fail(f"{readme} states no {core} version; pin is {pin}")
        for found in stated:
            if found != pin:
                fail(f"{readme} states {core} {found} but scripts/pins.env pins {pin}")
    if not hev_pin:
        fail("scripts/pins.env carries no version pin for hev-socks5-tunnel")
    stated_hev = re.findall(
        r"hev-socks5-tunnel[^()（）]{0,40}?[(（](hev-[^)）]+)[)）]", text
    )
    if not stated_hev:
        fail(f"{readme} states no hev-socks5-tunnel release; pin is {hev_pin}")
    for found in stated_hev:
        if found != hev_pin:
            fail(
                f"{readme} states hev-socks5-tunnel ({found}) "
                f"but scripts/pins.env pins {hev_pin}"
            )

    print(
        f"{readme} agrees: {wanted}, download badge and alt, "
        "fingerprint printed, core versions pinned"
    )

# Two release notes (user order, 2026-12-19): exactly one
# English note then exactly one Persian note, English first,
# no preamble, both nonempty, each within the 12000 character
# per-language cap the app applies (ReleaseNotes
# .capPerLanguage), so no note is silently truncated in the
# update dialogue. Line endings must be coherent: all CRLF or
# all LF, never mixed and never a lone CR, because the app
# normalizes CRLF and a mixed file reads differently in the
# release body than in the dialogue.
notes = f"docs/releases/{wanted}.md"
try:
    with open(notes, "rb") as handle:
        raw_notes = handle.read()
except OSError as error:
    fail(f"Release notes {notes} missing or unreadable: {error}")
if not raw_notes:
    fail(f"Release notes {notes} missing or empty")
try:
    notes_text = raw_notes.decode("utf-8")
except UnicodeDecodeError as error:
    fail(f"Release notes {notes} is not valid UTF-8: {error}")

crlf = notes_text.count("\r\n")
lone_lf = notes_text.count("\n") - crlf
lone_cr = notes_text.count("\r") - crlf
if lone_cr or (crlf and lone_lf):
    fail(
        f"{notes} mixes line endings ({crlf} CRLF, {lone_lf} lone LF, "
        f"{lone_cr} lone CR); use one kind throughout"
    )
normalized = notes_text.replace("\r\n", "\n")
if not normalized.startswith("## English\n"):
    fail(f"{notes} must open with '## English' and no preamble")
lines = normalized.split("\n")
english_at = [i for i, line in enumerate(lines) if line.strip() == "## English"]
persian_at = [i for i, line in enumerate(lines) if line.strip() == "## پارسی"]
if len(english_at) != 1 or len(persian_at) != 1:
    fail(
        f"{notes} must carry exactly one '## English' and one "
        f"'## پارسی' note (found {len(english_at)} and {len(persian_at)})"
    )
if lines[english_at[0]] != "## English" or lines[persian_at[0]] != "## پارسی":
    fail(f"{notes} language headings must stand exactly as '## English' and '## پارسی'")
if persian_at[0] < english_at[0]:
    fail(f"{notes} must carry the English note first, then the Persian note")

sections = {
    "English": "\n".join(lines[english_at[0] + 1:persian_at[0]]).strip(),
    "Persian": "\n".join(lines[persian_at[0] + 1:]).strip(),
}
for language, section in sections.items():
    if not section:
        fail(f"{notes} {language} note is empty")
    # The app cap counts Kotlin chars (UTF-16 units).
    chars = len(section.encode("utf-16-le")) // 2
    if chars > 12000:
        fail(
            f"{notes} {language} note is {chars} characters, over the "
            "12000 per-language cap the app applies"
        )
print(
    f"{notes} carries English and Persian notes "
    f"({len(sections['English'].encode('utf-16-le')) // 2} and "
    f"{len(sections['Persian'].encode('utf-16-le')) // 2} characters)"
)
PYEOF

echo "VERSION_NAME=$version_name"
echo "VERSION_CODE=$version_code"
