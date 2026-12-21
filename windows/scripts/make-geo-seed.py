#!/usr/bin/env python3
"""Build the bundled geo seed from the pinned Xray geo files.

The full geosite.dat and geoip.dat in the pinned Xray zip are
about 30 MB together, and WayOut routing reads exactly five
categories from them: geosite PRIVATE, CATEGORY-ADS-ALL and
CATEGORY-IR, geoip IR, and the small ext file PRIVATE plus CN
(RoutingRules preset, GeoData required categories). Shipping
the full files beside the exe, or downloading geo before the
first connection can route, both lose to a seed cut from the
same pinned bytes fetch-cores already verified by sha256.

This script cuts exactly those categories, entry bytes
verbatim, from the pinned geosite.dat and geoip.dat, and
writes assets/geo-seed/ with the three seed files plus a
manifest naming the generation (the pinned XRAY_VERSION),
the source hashes and sizes, and per seed file its sha256,
byte size and exact category list. verify-exe.py re-proves
all of it inside the packaged zip and installer staging.

Fail closed, every road: a missing, duplicated or
case-drifted category, malformed protobuf framing anywhere
in a source file, an entry without payload, a source over
the size cap, or geo files that differ between the two
pinned architecture zips all refuse and write nothing. A
seed that cannot be proven exact must never ship silently
in place of the full data.
"""
import argparse
import hashlib
import json
import os
import re
import shutil
import sys
import tempfile

# Exact seed shape, single source: verify-exe.py loads these
# tables from this file instead of restating them, so the
# builder and the package gate can never drift apart.
GEO_SEED_CATEGORIES = {
    "geosite.dat": ("PRIVATE", "CATEGORY-ADS-ALL",
                    "CATEGORY-IR"),
    "geoip.dat": ("IR",),
    "geoip-only-cn-private.dat": ("PRIVATE", "CN"),
}
# Which pinned source each seed file is cut from. The small
# ext file comes from the pinned geoip.dat too, never from a
# separate download: one pinned generation for the whole set.
GEO_SEED_SOURCES = {
    "geosite.dat": "geosite.dat",
    "geoip.dat": "geoip.dat",
    "geoip-only-cn-private.dat": "geoip.dat",
}
# Size caps, bytes. The AAR-measured seed (2026-12-21) is
# geosite about 8.0 MB, geoip IR about 36 KB, small about
# 333 KB. Caps leave growth room for a pinned generation
# bump while staying far below the full files (geosite
# about 13 MB, geoip about 17 MB), so a full file swapped
# in under a seed name fails on size even before the exact
# category check reads it. Bump deliberately with the pin.
GEO_SEED_CAPS = {
    "geosite.dat": 10 * 1024 * 1024,
    "geoip.dat": 512 * 1024,
    "geoip-only-cn-private.dat": 1024 * 1024,
}
GEO_SEED_TOTAL_CAP = 12 * 1024 * 1024
GEO_MANIFEST_NAME = "manifest.json"
GEO_MANIFEST_CAP = 64 * 1024
# Source cap: the pinned full files are about 13 and 17 MB.
# Anything near the GeoData download ceiling is not the
# pinned asset shape and refuses before parsing.
GEO_SOURCE_CAP = 64 * 1024 * 1024
GENERATION_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9._+-]{0,63}")


class GeoSeedError(Exception):
    pass


def _varint(data, pos, end, label):
    """One canonical protobuf varint. Overlong encodings,
    overflow past 64 bits and truncation all refuse: the
    pinned files are machine-written protobuf, so anything
    else is corruption or a different format wearing the
    name."""
    value = 0
    shift = 0
    start = pos
    while True:
        if pos >= end:
            raise GeoSeedError(f"{label}: truncated varint")
        byte = data[pos]
        pos += 1
        if shift == 63 and byte > 1:
            raise GeoSeedError(f"{label}: varint overflows 64 bits")
        value |= (byte & 0x7F) << shift
        if not byte & 0x80:
            break
        shift += 7
        if shift >= 70:
            raise GeoSeedError(f"{label}: varint too long")
    # Canonical form: the encoding must be the shortest one
    # for the value, exactly as a protobuf writer emits.
    if pos - start != max(1, (value.bit_length() + 6) // 7):
        raise GeoSeedError(f"{label}: non-canonical varint")
    return value, pos


def _entry_code(entry, label):
    """Category code of one GeoSite or GeoIP entry, with the
    entry framing proven: field 1 the code, first and once,
    then one or more field 2 payloads, nothing else, exact
    consumption. A category with no payload would route
    nothing while looking present, so it refuses here."""
    pos = 0
    end = len(entry)
    tag, pos = _varint(entry, pos, end, label)
    if tag != 0x0A:
        raise GeoSeedError(
            f"{label}: entry does not start with its code field")
    length, pos = _varint(entry, pos, end, label)
    if length == 0 or length > 64 or pos + length > end:
        raise GeoSeedError(f"{label}: entry code length {length}")
    raw_code = entry[pos:pos + length]
    pos += length
    if any(byte < 0x21 or byte > 0x7E for byte in raw_code):
        raise GeoSeedError(f"{label}: entry code not printable ASCII")
    code = raw_code.decode("ascii")
    payloads = 0
    while pos < end:
        tag, pos = _varint(entry, pos, end, label)
        if tag != 0x12:
            raise GeoSeedError(
                f"{label}: entry {code} carries field tag "
                f"{tag:#x}, want payload field only")
        length, pos = _varint(entry, pos, end, label)
        if length == 0 or pos + length > end:
            raise GeoSeedError(
                f"{label}: entry {code} payload length {length}")
        pos += length
        payloads += 1
    if payloads == 0:
        raise GeoSeedError(f"{label}: entry {code} has no payload")
    return code


def parse_entries(data, label):
    """[(code, raw entry bytes)] for a whole geo file, exact
    framing end to end. Raw bytes include the outer tag and
    length, so a cut seed is byte-identical entries from the
    pinned source, never a re-encode that could drift."""
    if not data:
        raise GeoSeedError(f"{label}: empty geo file")
    if len(data) > GEO_SOURCE_CAP:
        raise GeoSeedError(
            f"{label}: {len(data)} bytes over the "
            f"{GEO_SOURCE_CAP} source cap")
    entries = []
    pos = 0
    while pos < len(data):
        start = pos
        tag, pos = _varint(data, pos, len(data), label)
        if tag != 0x0A:
            raise GeoSeedError(
                f"{label}: top-level field tag {tag:#x} at "
                f"{start}, want entry field only")
        length, pos = _varint(data, pos, len(data), label)
        if length == 0 or pos + length > len(data):
            raise GeoSeedError(
                f"{label}: entry length {length} at {start} "
                "runs past the file")
        entry = data[pos:pos + length]
        pos += length
        code = _entry_code(entry, label)
        entries.append((code, data[start:pos]))
    return entries


def categories_of(data, label):
    return [code for code, _raw in parse_entries(data, label)]


def cut_seed(source_data, source_label, wanted):
    """Seed bytes carrying exactly the wanted categories, in
    wanted order. Each must stand exactly once under its
    exact uppercase code: a lowercase or duplicated twin is
    upstream drift a human must look at, not a match to
    quietly take."""
    entries = parse_entries(source_data, source_label)
    by_code = {}
    for code, raw in entries:
        upper = code.upper()
        if upper in wanted:
            if code != upper:
                raise GeoSeedError(
                    f"{source_label}: category {code!r} is not "
                    f"the exact code {upper!r}")
            if upper in by_code:
                raise GeoSeedError(
                    f"{source_label}: category {upper} stands "
                    "more than once")
            by_code[upper] = raw
    missing = [code for code in wanted if code not in by_code]
    if missing:
        raise GeoSeedError(
            f"{source_label}: categories missing: "
            f"{', '.join(missing)}")
    return b"".join(by_code[code] for code in wanted)


def build_seed(geosite_data, geoip_data, generation):
    """({filename: bytes}, manifest dict) for one pinned
    generation. Pure over the source bytes so tests and the
    package gate exercise the same road as fetch-cores."""
    if not GENERATION_RE.fullmatch(generation or ""):
        raise GeoSeedError(
            f"generation {generation!r} is not a pinned "
            "version shape")
    sources = {"geosite.dat": geosite_data,
               "geoip.dat": geoip_data}
    files = {}
    for name, wanted in GEO_SEED_CATEGORIES.items():
        source_name = GEO_SEED_SOURCES[name]
        seed = cut_seed(sources[source_name], source_name, wanted)
        cap = GEO_SEED_CAPS[name]
        if len(seed) > cap:
            raise GeoSeedError(
                f"{name}: seed {len(seed)} bytes over the "
                f"{cap} cap; refusing to ship an oversized "
                "seed, bump the cap deliberately with the pin")
        # The cut must read back as exactly the wanted list:
        # builder output proven by the same parser the
        # package gate uses, never trusted by construction.
        if categories_of(seed, name) != list(wanted):
            raise GeoSeedError(
                f"{name}: cut seed does not read back as "
                f"{list(wanted)}")
        files[name] = seed
    total = sum(len(seed) for seed in files.values())
    if total > GEO_SEED_TOTAL_CAP:
        raise GeoSeedError(
            f"geo seed total {total} bytes over the "
            f"{GEO_SEED_TOTAL_CAP} cap")
    manifest = {
        "generation": generation,
        "source": {
            name: {
                "sha256": hashlib.sha256(data).hexdigest(),
                "bytes": len(data),
            }
            for name, data in sorted(sources.items())
        },
        "files": {
            name: {
                "sha256": hashlib.sha256(files[name]).hexdigest(),
                "bytes": len(files[name]),
                "categories": list(GEO_SEED_CATEGORIES[name]),
            }
            for name in sorted(files)
        },
    }
    return files, manifest


def manifest_bytes(manifest):
    return (json.dumps(manifest, indent=2, sort_keys=True)
            + "\n").encode("utf-8")


def write_seed(out_dir, files, manifest):
    """Atomic install: build beside the target, then swap.
    A failed build leaves no partial seed folder for a later
    packaging step to pick up."""
    parent = os.path.dirname(os.path.abspath(out_dir))
    os.makedirs(parent, exist_ok=True)
    staging = tempfile.mkdtemp(
        prefix=".geo-seed-", dir=parent)
    try:
        for name, data in files.items():
            with open(os.path.join(staging, name), "wb") as handle:
                handle.write(data)
        with open(os.path.join(staging, GEO_MANIFEST_NAME),
                  "wb") as handle:
            handle.write(manifest_bytes(manifest))
        if os.path.isdir(out_dir):
            trash = tempfile.mkdtemp(
                prefix=".geo-seed-old-", dir=parent)
            os.rmdir(trash)
            os.rename(out_dir, trash)
            try:
                os.rename(staging, out_dir)
            except OSError:
                os.rename(trash, out_dir)
                raise
            shutil.rmtree(trash)
        elif os.path.exists(out_dir):
            raise GeoSeedError(
                f"{out_dir} stands and is not a directory")
        else:
            os.rename(staging, out_dir)
        staging = None
    finally:
        if staging is not None:
            shutil.rmtree(staging, ignore_errors=True)


def _read_source(path, label):
    try:
        with open(path, "rb") as handle:
            data = handle.read(GEO_SOURCE_CAP + 1)
    except OSError as ex:
        raise GeoSeedError(f"{label}: unreadable: {ex}")
    if len(data) > GEO_SOURCE_CAP:
        raise GeoSeedError(
            f"{label}: over the {GEO_SOURCE_CAP} source cap")
    return data


def main() -> int:
    ap = argparse.ArgumentParser(
        description="Cut the exact-category geo seed from "
                    "the pinned Xray geo files.")
    ap.add_argument("--geosite", required=True,
                    help="pinned geosite.dat path")
    ap.add_argument("--geoip", required=True,
                    help="pinned geoip.dat path")
    ap.add_argument("--also-geosite",
                    help="second architecture geosite.dat; "
                         "must be byte-identical")
    ap.add_argument("--also-geoip",
                    help="second architecture geoip.dat; "
                         "must be byte-identical")
    ap.add_argument("--generation", required=True,
                    help="pinned XRAY_VERSION the seed is "
                         "cut from, recorded in the manifest")
    ap.add_argument("--out", required=True,
                    help="seed folder to write, assets/geo-seed")
    args = ap.parse_args()
    try:
        geosite = _read_source(args.geosite, "geosite.dat")
        geoip = _read_source(args.geoip, "geoip.dat")
        # Both architecture zips carry geo data; the seed
        # ships in both packages from one cut, so the two
        # pinned copies must be the same bytes. A drift
        # between them is a pin problem a human decides,
        # never a silent pick of one architecture's data.
        for also, primary, label in (
                (args.also_geosite, geosite, "geosite.dat"),
                (args.also_geoip, geoip, "geoip.dat")):
            if also and _read_source(also, label) != primary:
                raise GeoSeedError(
                    f"{label} differs between the pinned "
                    "architecture zips; refusing to pick one")
        files, manifest = build_seed(
            geosite, geoip, args.generation)
        write_seed(args.out, files, manifest)
    except GeoSeedError as ex:
        print(f"make-geo-seed: {ex}", file=sys.stderr)
        return 1
    for name in sorted(files):
        print(f"geo-seed {name}: {len(files[name])} bytes "
              f"sha256 {manifest['files'][name]['sha256']} "
              f"categories "
              f"{','.join(GEO_SEED_CATEGORIES[name])}")
    print(f"geo-seed generation {args.generation} "
          f"total {sum(len(d) for d in files.values())} bytes "
          f"-> {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
