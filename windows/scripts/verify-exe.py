#!/usr/bin/env python3
"""Verify a WayOut Windows portable zip or installer staging.

Mirrors Android verify-apk (plan section 8): seed present and
parseable past the 1000 floor, every core present under the exact
name the engine spawns, no foreign-arch main or helper binary,
portable marker present in the zip and absent from installer
staging, version in the zip asset name, strict bin allowlist,
deps.json runtime assets present and native assets of this
arch, and no extra binary at the package root beyond the
deps-accounted runtime, the host trio and first-party files.
With --signed, the
PE certificate table must stand on every first-party binary
and the setup, so a skipped signing step fails here even
without PowerShell; signer identity and timestamp are the
sign-windows.ps1 gate in CI, where Get-AuthenticodeSignature
exists. With --expect-signed-dir, every signed first-party
file inside the zip must also be byte-identical to the signed
staging file of the same name, so a zip interior swapped after
signing fails here, not on a user machine. --cores-dir is the
fetch-time precheck: pinned core machine types proven right
after fetch, before any publish spends time packaging a
wrong-arch core. --installed is the smoke-test shape of a
real installed tree: the same gates, plus the Inno
uninstaller files an installed copy legitimately carries
and a zip or staging tree must never carry. The geo seed
beside the exe is required whole: exact categories, size
caps, and manifest hashes and sizes matching the shipped
bytes, with the full geo files banned from bin/xray and
everywhere else outside geo-seed. A seedless or
wrong-arch zip cannot pass publish.
"""
import argparse
import hashlib
import os
import re
import struct
import sys
import zipfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from seedcheck import check_seed_bytes, count_parseable

PE_MACHINE = {"win-x64": 0x8664, "win-arm64": 0xAA64}
# The x64 Aether core ships in both zips on PattN's founded road
# for windows-arm64, so its machine type is x64 in both. Xray is
# native per arch (PattN package-zip.yml maps windows-arm64 to
# Xray-windows-arm64-v8a.zip), so p-xray-p.exe and wintun.dll must
# match the package arch: an x64 wintun.dll in the arm64 zip would
# load under emulation in an x64 process, but the native arm64
# helper spawns the native arm64 Xray, which cannot load it, and
# TUN would die on the device. Naming both here makes a silent
# arch drift fail at packaging instead.
# wintun.dll rides in the pinned Xray zip, fetch-cores extracts the
# whole zip and packaging copies the per-arch staging whole (minus
# xray.exe and the geo data), so it must be in the zip beside
# p-xray-p.exe: the TUN inbound cannot create its adapter without it.
def core_machine(arch):
    return {
        "bin/aether/aether.exe": 0x8664,
        "bin/xray/p-xray-p.exe": PE_MACHINE[arch],
        "bin/xray/wintun.dll": PE_MACHINE[arch],
    }
# Seed floor verdict lives in seedcheck.py, shared with fetch:
# ConfigLinkParser.IsParseable shape, never scheme-only counting.


def pe_machine(data: bytes) -> int:
    # Bounds first: a truncated or hostile header must read as
    # a clean refusal, never a struct traceback the caller
    # could mistake for a gate crash instead of a verdict.
    if len(data) < 0x40 or data[:2] != b"MZ":
        raise ValueError("not a PE file")
    pe_off = struct.unpack_from("<I", data, 0x3C)[0]
    if pe_off + 6 > len(data):
        raise ValueError("PE header offset outside file")
    if data[pe_off:pe_off + 4] != b"PE\0\0":
        raise ValueError("PE signature missing")
    return struct.unpack_from("<H", data, pe_off + 4)[0]


# Fetch-time core arch precheck, same machine table the zip
# gate applies later: Aether x64 in both packages (PattN
# road), Xray and wintun native per arch. Paths are relative
# to the cores/ staging fetch-cores.sh fills.
CORE_ARCH_FILES = {
    "aether/aether.exe": 0x8664,
    "xray-x64/p-xray-p.exe": 0x8664,
    "xray-x64/wintun.dll": 0x8664,
    "xray-arm64/p-xray-p.exe": 0xAA64,
    "xray-arm64/wintun.dll": 0xAA64,
}


def check_cores_dir(cores_dir):
    """Problem string or None for the fetched core staging."""
    for rel, want in sorted(CORE_ARCH_FILES.items()):
        path = os.path.join(cores_dir, *rel.split("/"))
        try:
            with open(path, "rb") as handle:
                head = handle.read(4096)
        except OSError as ex:
            return f"verify-exe: core {rel} unreadable: {ex}"
        try:
            machine = pe_machine(head)
        except ValueError as ex:
            return f"verify-exe: core {rel} unreadable: {ex}"
        if machine != want:
            return (f"verify-exe: core {rel} machine "
                    f"{machine:#x}, want {want:#x}; refusing "
                    "to package a wrong-arch core")
    return None


# ---- Geo seed gate ----------------------------------------------
# The exact categories, caps and parser live in
# make-geo-seed.py, loaded here so builder and gate share
# one table. The seed beside the exe is what first-run
# routing reads; a missing file, a swapped full geo file, a
# category drift or a manifest that does not match the
# shipped bytes must fail packaging, not first connection.
def _load_geo_seed():
    import importlib.util
    path = os.path.join(
        os.path.dirname(os.path.abspath(__file__)),
        "make-geo-seed.py")
    spec = importlib.util.spec_from_file_location(
        "make_geo_seed", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


try:
    _GEO = _load_geo_seed()
except Exception as _ex:  # gate must refuse, never skip
    _GEO = None
    _GEO_LOAD_ERROR = str(_ex)


def check_geo_seed(names, read):
    """Problem string or None for the geo-seed folder and
    the full-geo ban. names are package-relative paths,
    read(name) returns bytes."""
    if _GEO is None:
        return (f"verify-exe: make-geo-seed.py unloadable: "
                f"{_GEO_LOAD_ERROR}")
    import json
    expected = {f"geo-seed/{name}"
                for name in _GEO.GEO_SEED_CATEGORIES}
    expected.add(f"geo-seed/{_GEO.GEO_MANIFEST_NAME}")
    present = {name for name in names
               if name.startswith("geo-seed/")}
    if present != expected:
        return (f"verify-exe: geo-seed shape "
                f"{sorted(present)}, want {sorted(expected)}")
    # Full geo banned outside the seed: bin/xray above all,
    # where packaging copies the pinned staging whole before
    # slimming, but a root or nested copy is the same 30 MB
    # of unread categories wearing a seed name.
    for name in sorted(names):
        leaf = name.rsplit("/", 1)[-1].lower()
        if leaf in _GEO.GEO_SEED_CATEGORIES and \
                name not in expected:
            return (f"verify-exe: {name} must not ship, "
                    "full geo lives only as the exact "
                    "geo-seed cut")
    manifest_name = f"geo-seed/{_GEO.GEO_MANIFEST_NAME}"
    try:
        manifest_raw = read(manifest_name)
    except KeyError:
        return f"verify-exe: {manifest_name} missing"
    if len(manifest_raw) > _GEO.GEO_MANIFEST_CAP:
        return (f"verify-exe: {manifest_name} "
                f"{len(manifest_raw)} bytes over the "
                f"{_GEO.GEO_MANIFEST_CAP} cap")
    try:
        manifest = json.loads(manifest_raw)
    except ValueError as ex:
        return f"verify-exe: {manifest_name} unreadable: {ex}"
    if not isinstance(manifest, dict) or \
            set(manifest) != {"generation", "source", "files"}:
        return (f"verify-exe: {manifest_name} keys "
                f"{sorted(manifest) if isinstance(manifest, dict) else type(manifest).__name__}, "
                "want generation, source, files")
    generation = manifest["generation"]
    if not isinstance(generation, str) or \
            not _GEO.GENERATION_RE.fullmatch(generation):
        return (f"verify-exe: geo-seed generation "
                f"{generation!r} is not a pinned version shape")
    source = manifest["source"]
    if not isinstance(source, dict) or \
            set(source) != {"geosite.dat", "geoip.dat"}:
        return ("verify-exe: geo-seed manifest source must "
                "name geosite.dat and geoip.dat")
    for source_name, record in sorted(source.items()):
        if not isinstance(record, dict) or \
                set(record) != {"sha256", "bytes"} or \
                not isinstance(record["sha256"], str) or \
                not re.fullmatch(r"[0-9a-f]{64}",
                                 record["sha256"]) or \
                not isinstance(record["bytes"], int) or \
                isinstance(record["bytes"], bool) or \
                record["bytes"] <= 0 or \
                record["bytes"] > _GEO.GEO_SOURCE_CAP:
            return (f"verify-exe: geo-seed manifest source "
                    f"{source_name} record malformed")
    files = manifest["files"]
    if not isinstance(files, dict) or \
            set(files) != set(_GEO.GEO_SEED_CATEGORIES):
        return ("verify-exe: geo-seed manifest files must "
                "name exactly the three seed files")
    total = 0
    for name, wanted in sorted(
            _GEO.GEO_SEED_CATEGORIES.items()):
        record = files[name]
        if not isinstance(record, dict) or \
                set(record) != {"sha256", "bytes",
                                "categories"}:
            return (f"verify-exe: geo-seed manifest {name} "
                    "record malformed")
        if record["categories"] != list(wanted):
            return (f"verify-exe: geo-seed {name} manifest "
                    f"categories {record['categories']}, "
                    f"want {list(wanted)}")
        try:
            data = read(f"geo-seed/{name}")
        except KeyError:
            return f"verify-exe: geo-seed/{name} missing"
        cap = _GEO.GEO_SEED_CAPS[name]
        if len(data) > cap:
            return (f"verify-exe: geo-seed/{name} "
                    f"{len(data)} bytes over the {cap} cap")
        total += len(data)
        if record["bytes"] != len(data):
            return (f"verify-exe: geo-seed/{name} manifest "
                    f"bytes {record['bytes']}, shipped "
                    f"{len(data)}")
        digest = hashlib.sha256(data).hexdigest()
        if record["sha256"] != digest:
            return (f"verify-exe: geo-seed/{name} sha256 "
                    f"{digest} does not match the manifest")
        try:
            categories = _GEO.categories_of(
                data, f"geo-seed/{name}")
        except _GEO.GeoSeedError as ex:
            return f"verify-exe: {ex}"
        if categories != list(wanted):
            return (f"verify-exe: geo-seed/{name} categories "
                    f"{categories}, want {list(wanted)}")
    if total > _GEO.GEO_SEED_TOTAL_CAP:
        return (f"verify-exe: geo-seed total {total} bytes "
                f"over the {_GEO.GEO_SEED_TOTAL_CAP} cap")
    return None


# ---- PE resource gates -------------------------------------------
# Machine type alone let a publish that dropped the icon or
# stamped 0.0.0.0 pass every gate (the staged dev helper had
# no icon resources at all). The resource directory is walked
# with struct only: RT_GROUP_ICON payloads must hash-equal the
# decoded designed ICO entry for entry, and RT_VERSION fixed
# and string fields must carry the version being packaged.

def _rva_to_off(sections, rva):
    for vsize, vaddr, raw_size, raw_ptr in sections:
        span = max(vsize, raw_size)
        if vaddr <= rva < vaddr + span:
            off = raw_ptr + (rva - vaddr)
            return off
    raise ValueError(f"resource RVA {rva:#x} outside sections")


def pe_resources(data: bytes):
    """{(type, name, lang): bytes} for every resource leaf.
    Name is int for id entries, str for named entries."""
    if data[:2] != b"MZ":
        raise ValueError("not a PE file")
    pe_off = struct.unpack_from("<I", data, 0x3C)[0]
    if data[pe_off:pe_off + 4] != b"PE\0\0":
        raise ValueError("PE signature missing")
    coff = pe_off + 4
    section_count = struct.unpack_from("<H", data, coff + 2)[0]
    opt_size = struct.unpack_from("<H", data, coff + 16)[0]
    opt = coff + 20
    magic = struct.unpack_from("<H", data, opt)[0]
    if magic == 0x20B:
        dir_base = opt + 112
    elif magic == 0x10B:
        dir_base = opt + 96
    else:
        raise ValueError(f"optional header magic {magic:#x}")
    # Data directory index 2 is the resource table.
    res_rva, res_size = struct.unpack_from("<II", data, dir_base + 16)
    if res_rva == 0 or res_size == 0:
        return {}
    sections = []
    sec = opt + opt_size
    for i in range(section_count):
        vsize, vaddr, raw_size, raw_ptr = struct.unpack_from(
            "<IIII", data, sec + i * 40 + 8)
        sections.append((vsize, vaddr, raw_size, raw_ptr))
    res_off = _rva_to_off(sections, res_rva)
    leaves = {}

    def name_of(entry_name, dir_off):
        if entry_name & 0x80000000:
            str_off = res_off + (entry_name & 0x7FFFFFFF)
            length = struct.unpack_from("<H", data, str_off)[0]
            return data[str_off + 2:str_off + 2 + length * 2].decode(
                "utf-16-le", "replace")
        return entry_name & 0xFFFF

    def walk(dir_rel, path, depth):
        if depth > 4:
            raise ValueError("resource directory too deep")
        dir_off = res_off + dir_rel
        named, ids = struct.unpack_from("<HH", data, dir_off + 12)
        for i in range(named + ids):
            entry = dir_off + 16 + i * 8
            entry_name, target = struct.unpack_from("<II", data, entry)
            key = name_of(entry_name, dir_off)
            if target & 0x80000000:
                walk(target & 0x7FFFFFFF, path + [key], depth + 1)
            else:
                data_off = res_off + target
                leaf_rva, leaf_size = struct.unpack_from(
                    "<II", data, data_off)
                off = _rva_to_off(sections, leaf_rva)
                leaf = data[off:off + leaf_size]
                if len(leaf) != leaf_size:
                    raise ValueError("resource leaf truncated")
                leaves[tuple((path + [key] + [0, 0, 0])[:3])] = leaf

    walk(0, [], 0)
    return leaves


def ico_payloads(ico: bytes):
    """{size: sha256} of the designed ICO entries."""
    if len(ico) < 6 or ico[:4] != b"\0\0\x01\0":
        raise ValueError("WayOut.ico is not an ICO")
    count = struct.unpack_from("<H", ico, 4)[0]
    out = {}
    for i in range(count):
        entry = 6 + i * 16
        width = ico[entry] or 256
        size, offset = struct.unpack_from("<II", ico, entry + 8)
        payload = ico[offset:offset + size]
        if len(payload) != size:
            raise ValueError("ICO entry truncated")
        out[width] = hashlib.sha256(payload).hexdigest()
    return out


def check_icon(data: bytes, label: str, want: dict):
    """Group icon sizes and every payload hash equal the
    designed ICO. Returns a problem string or None."""
    try:
        resources = pe_resources(data)
    except (ValueError, struct.error) as ex:
        return f"verify-exe: {label} resources unreadable: {ex}"
    groups = [leaf for (kind, _n, _l), leaf in resources.items()
              if kind == 14]
    if not groups:
        return f"verify-exe: {label} has no group icon resource"
    icons = {}
    for (kind, name, _lang), leaf in resources.items():
        if kind == 3 and isinstance(name, int):
            icons[name] = hashlib.sha256(leaf).hexdigest()
    for group in groups:
        if len(group) < 6:
            return f"verify-exe: {label} group icon truncated"
        count = struct.unpack_from("<H", group, 4)[0]
        got = {}
        for i in range(count):
            entry = 6 + i * 14
            if entry + 14 > len(group):
                return f"verify-exe: {label} group icon truncated"
            width = group[entry] or 256
            icon_id = struct.unpack_from("<H", group, entry + 12)[0]
            if icon_id not in icons:
                return (f"verify-exe: {label} icon {width} "
                        f"id {icon_id} missing its RT_ICON")
            got[width] = icons[icon_id]
        if got == want:
            return None
    return (f"verify-exe: {label} icon is not the designed "
            f"WayOut.ico (sizes or payload hashes differ)")


def _version_strings(blob: bytes):
    """StringFileInfo table of an RT_VERSION leaf."""
    out = {}

    def align4(off):
        return (off + 3) & ~3

    def read_node(off, end):
        if off + 6 > end:
            return None
        length, value_len, kind = struct.unpack_from(
            "<HHH", blob, off)
        if length < 6 or off + length > end + 4:
            return None
        key_start = off + 6
        key_end = key_start
        while key_end + 2 <= off + length and \
                blob[key_end:key_end + 2] != b"\0\0":
            key_end += 2
        key = blob[key_start:key_end].decode("utf-16-le", "replace")
        value_off = align4(key_end + 2)
        return key, value_len, kind, value_off, off + length

    root = read_node(0, len(blob))
    if root is None or root[0] != "VS_VERSION_INFO":
        return out
    # Fixed info sits at the root value; children follow it.
    child = align4(root[3] + root[1])
    while child < root[4]:
        node = read_node(child, root[4])
        if node is None:
            break
        key, _vl, _kind, value_off, node_end = node
        if key == "StringFileInfo":
            table = value_off
            while table < node_end:
                tnode = read_node(table, node_end)
                if tnode is None:
                    break
                entry = tnode[3]
                while entry < tnode[4]:
                    enode = read_node(entry, tnode[4])
                    if enode is None:
                        break
                    ekey, evlen, ekind, evalue, eend = enode
                    raw = blob[evalue:evalue + evlen * 2]
                    out[ekey] = raw.decode(
                        "utf-16-le", "replace").strip("\0 ")
                    entry = align4(eend)
                table = align4(tnode[4])
        child = align4(node_end)
    return out


def numeric_tuple(version: str):
    core = version.lstrip("vV").split("-")[0].split("+")[0]
    parts = [int(p) for p in core.split(".") if p.isdigit()]
    while len(parts) < 4:
        parts.append(0)
    return tuple(parts[:4])


def check_version(data: bytes, label: str, version: str,
                  setup: bool = False, arch: str = ""):
    """RT_VERSION fixed tuple and string table carry the
    packaged version, company and copyright. Apphost shape:
    InternalName is the dll, FileDescription is the Title,
    ProductVersion string is informational with +commit."""
    try:
        resources = pe_resources(data)
    except (ValueError, struct.error) as ex:
        return f"verify-exe: {label} resources unreadable: {ex}"
    leaves = [leaf for (kind, _n, _l), leaf in resources.items()
              if kind == 16]
    if not leaves:
        return f"verify-exe: {label} has no version resource"
    blob = leaves[0]
    sig = blob.find(struct.pack("<I", 0xFEEF04BD))
    if sig < 0 or sig + 52 > len(blob):
        return f"verify-exe: {label} fixed version info missing"
    file_ms, file_ls, prod_ms, prod_ls = struct.unpack_from(
        "<IIII", blob, sig + 8)
    want = numeric_tuple(version)
    fixed = ((file_ms >> 16, file_ms & 0xFFFF,
              file_ls >> 16, file_ls & 0xFFFF),
             (prod_ms >> 16, prod_ms & 0xFFFF,
              prod_ls >> 16, prod_ls & 0xFFFF))
    if fixed != (want, want):
        return (f"verify-exe: {label} version tuple {fixed} "
                f"is not {want}")
    strings = _version_strings(blob)
    for field, expected in (
            ("CompanyName", "justVisiting992"),
            ("ProductName", "WayOut")):
        if strings.get(field) != expected:
            return (f"verify-exe: {label} {field} "
                    f"{strings.get(field)!r} is not {expected!r}")
    copyright_text = strings.get("LegalCopyright", "")
    if "justVisiting992" not in copyright_text or \
            "AGPL" not in copyright_text:
        return (f"verify-exe: {label} LegalCopyright "
                f"{copyright_text!r} does not name the publisher "
                f"and AGPL")
    file_version = strings.get("FileVersion", "")
    if numeric_tuple(file_version) != want:
        return (f"verify-exe: {label} FileVersion string "
                f"{file_version!r} is not {version}")
    product_version = strings.get("ProductVersion", "")
    if setup:
        if product_version != version:
            return (f"verify-exe: {label} ProductVersion string "
                    f"{product_version!r} is not {version}")
        # Arch evidence: ArchitecturesAllowed and MinVersion
        # live in the compressed Inno header, not in any PE
        # field this script can read without reimplementing
        # the Inno format per compiler version. What the PE
        # does carry is VersionInfoOriginalFileName, stamped
        # in WayOut.iss from the same Arch define that picks
        # ArchitecturesAllowed and MinWinVersion, and the
        # static gate pins that mapping in the .iss. Exact
        # match here, arch included, so an x64 setup cannot
        # pass the arm64 gate under a renamed file. Inno
        # stamps the string key as OriginalFileName, capital
        # N (Compiler.ExeUpdateFunc.pas and the SetupLdr
        # version resource in jrsoftware/issrc), not the
        # OriginalFilename spelling .NET apphosts use, so
        # reading the .NET spelling here read empty forever.
        original = strings.get("OriginalFileName", "")
        want_original = f"WayOut-{version}-{arch}-setup.exe"
        if original != want_original:
            return (f"verify-exe: {label} OriginalFileName "
                    f"{original!r} is not {want_original!r}")
    elif not re.fullmatch(
            re.escape(version) + r"(\+[0-9a-fA-F]+)?",
            product_version):
        return (f"verify-exe: {label} ProductVersion string "
                f"{product_version!r} is not {version}")
    return None


def designed_ico():
    path = os.path.join(
        os.path.dirname(os.path.abspath(__file__)), "..",
        "src", "WayOut.App", "Assets", "WayOut.ico")
    with open(path, "rb") as f:
        return ico_payloads(f.read())


def check_manifest(data: bytes, label: str):
    """RT_MANIFEST must carry longPathAware, the Windows 10
    supportedOS id and an explicit asInvoker execution level,
    the app.manifest contract both exes share. The GUI never
    elevates and the helper elevates only through the runas
    verb, so a dropped manifest or a requireAdministrator
    drift changes elevation behavior in silence and gates
    here."""
    try:
        resources = pe_resources(data)
    except (ValueError, struct.error) as ex:
        return f"verify-exe: {label} resources unreadable: {ex}"
    manifests = [leaf for (kind, _n, _l), leaf in resources.items()
                 if kind == 24]
    if not manifests:
        return f"verify-exe: {label} has no manifest resource"
    text = manifests[0].decode("utf-8", "replace")
    if "longPathAware" not in text:
        return f"verify-exe: {label} manifest lacks longPathAware"
    if "8e0f7a12-bfb3-4fe8-b9a5-48fd50a15a9a" not in text:
        return f"verify-exe: {label} manifest lacks supportedOS"
    if 'level="asInvoker"' not in text or \
            'uiAccess="false"' not in text:
        return (f"verify-exe: {label} manifest lacks explicit "
                "asInvoker execution level")
    return None


FIRST_PARTY_SIGNED = (
    "WayOut.exe", "WayOut.Helper.exe", "WayOut.dll",
    "WayOut.Helper.dll", "WayOut.Core.dll",
    "WayOut.Engine.dll", "WayOut.Windows.dll")


def pe_signed(data: bytes) -> bool:
    """Certificate table presence: security data directory
    (index 4) carries a file offset, not an RVA, and a size
    that must land inside the file. PE32 and PE32+ differ
    only in where the directories start."""
    if data[:2] != b"MZ":
        return False
    if len(data) < 0x40:
        return False
    pe_off = struct.unpack_from("<I", data, 0x3C)[0]
    if data[pe_off:pe_off + 4] != b"PE\0\0":
        return False
    opt = pe_off + 24
    if opt + 2 > len(data):
        return False
    magic = struct.unpack_from("<H", data, opt)[0]
    if magic == 0x20B:      # PE32+
        dirs = opt + 112
    elif magic == 0x10B:    # PE32
        dirs = opt + 96
    else:
        return False
    if dirs + 5 * 8 > len(data):
        return False
    cert_off, cert_size = struct.unpack_from(
        "<II", data, dirs + 4 * 8)
    return (cert_off > 0 and cert_size >= 8
            and cert_off + cert_size <= len(data))


# bin/ allowlist, strict: exactly the pinned core payloads,
# plus upstream license, notice or readme text directly
# beside a core, named like text and nothing else. The old
# prefix test let license.exe and readme.dll ride as text;
# a leaf must now full-match the text shape, and the parent
# must be bin/aether or bin/xray exactly, so bin/evil and
# bin/aether/pt cannot borrow the exception. Aether v2.5.4
# also ships its notices one folder down, under
# bin/aether/LICENSES/ (THIRD-PARTY-NOTICES.txt and the
# per-component *-LICENSE.txt files in the pinned zip), so
# that one exact folder is allowed too, text leaves only:
# no executable or library suffix, no deeper nesting, and
# no other subfolder of bin/aether borrows the exception.
BIN_ALLOWED = {"bin/aether/aether.exe",
               "bin/xray/p-xray-p.exe", "bin/xray/wintun.dll"}
BIN_TEXT = re.compile(
    r"(license|notice|readme)([-_][a-z0-9]+)*"
    r"(\.[0-9]+)*(\.(txt|md))?",
    re.IGNORECASE)
BIN_LICENSES_TEXT = re.compile(
    r"([a-z0-9]+([-_][a-z0-9]+)*-)?"
    r"(license|third-party-notices|notices?)"
    r"([-_][a-z0-9]+)*(\.[0-9]+)*(\.(txt|md))?",
    re.IGNORECASE)


def check_bin_allowlist(names):
    """Problem string or None for the bin/ tree shape."""
    for name in sorted(names):
        if not name.startswith("bin/"):
            continue
        if name in BIN_ALLOWED:
            continue
        parent, _, leaf = name.rpartition("/")
        if parent in ("bin/aether", "bin/xray") and \
                BIN_TEXT.fullmatch(leaf):
            continue
        if parent == "bin/aether/LICENSES" and \
                BIN_LICENSES_TEXT.fullmatch(leaf):
            continue
        return f"verify-exe: {name} is not an allowed bin payload"
    return None


# Native assets packaging deliberately slims out of the
# self-contained publish (package-windows.ps1): crash-dump
# diagnostics serve dotnet-dump, not the app. deps.json may
# still name them; their absence is the one allowed gap in
# the deps existence gate, by exact name only.
DEPS_SLIM_REMOVED = {"createdump.exe", "mscordaccore.dll",
                     "mscordbi.dll", "mscorrc.dll"}


def check_deps(names, read, arch):
    """deps.json gates for both heads: the runtime target is
    this arch, every runtime and native asset the target
    names actually stands in the package, and every native
    asset is a PE of this arch. A missing runtime asset or a
    foreign-arch native library passes every file-presence
    check and dies at first launch, so it fails here.
    Resource (satellite) assets are not gated: packaging
    trims satellites to en, ru and zh-Hans while deps.json
    may still list locales that never shipped.
    Managed runtime dlls are not machine-checked: IL-only
    assemblies carry the I386 machine whatever the RID.
    Only the native section and native runtimeTargets carry
    arch truth."""
    import json
    folded = {name.lower(): name for name in names}
    for deps_name in ("WayOut.deps.json",
                      "WayOut.Helper.deps.json"):
        try:
            deps = json.loads(read(deps_name))
        except ValueError as ex:
            return f"verify-exe: {deps_name} unreadable: {ex}"
        target = deps.get("runtimeTarget", {}).get("name", "")
        if not target.endswith("/" + arch):
            return (f"verify-exe: {deps_name} runtimeTarget "
                    f"{target} is not {arch}")
        if "Version=v10.0/" not in target:
            return (f"verify-exe: {deps_name} runtimeTarget "
                    f"{target} is not the pinned .NET 10.0")
        libraries = deps.get("targets", {}).get(target)
        if not isinstance(libraries, dict) or not libraries:
            return (f"verify-exe: {deps_name} has no target "
                    f"libraries for {target}")
        for library, sections in sorted(libraries.items()):
            if not isinstance(sections, dict):
                continue
            assets = []
            for section in ("runtime", "native"):
                for asset in sections.get(section, {}):
                    assets.append((asset, section == "native"))
            for asset, spec in sections.get(
                    "runtimeTargets", {}).items():
                if not isinstance(spec, dict):
                    continue
                rid = spec.get("rid", "")
                if rid and rid != arch and \
                        not arch.startswith(rid + "-"):
                    return (f"verify-exe: {deps_name} {library} "
                            f"asset {asset} rid {rid} is not "
                            f"{arch}")
                assets.append(
                    (asset, spec.get("assetType") == "native"))
            for asset, native in assets:
                path = asset.replace("\\", "/")
                parts = path.split("/")
                if len(parts) > 2 and parts[0] == "runtimes" \
                        and parts[1] != arch:
                    return (f"verify-exe: {deps_name} {library} "
                            f"asset {asset} is under runtimes/"
                            f"{parts[1]}, not {arch}")
                actual = folded.get(path.lower())
                if actual is None:
                    leaf = parts[-1].lower()
                    if leaf in DEPS_SLIM_REMOVED or \
                            leaf.startswith("mscordaccore_"):
                        continue
                    return (f"verify-exe: {deps_name} {library} "
                            f"asset {asset} missing from package")
                if native and actual.lower().endswith(
                        (".dll", ".exe")):
                    try:
                        machine = pe_machine(read(actual)[:4096])
                    except (ValueError, struct.error) as ex:
                        return (f"verify-exe: native asset "
                                f"{actual} unreadable: {ex}")
                    if machine != PE_MACHINE[arch]:
                        return (f"verify-exe: native asset "
                                f"{actual} machine "
                                f"{machine:#x} is not {arch}")
    return None


# Payload gate: bin/ had a strict allowlist while the rest
# of the package accepted any extra exe or dll a stray
# publish output or a planted file dropped beside
# WayOut.exe, where the loader searches first, or under a
# subfolder such as plugins/ or runtimes/<foreign-arch>/,
# where no gate looked at all. Every executable, library
# or script payload anywhere in the package must now be
# accounted for: named as a runtime, native, resources or
# runtimeTargets asset of this arch target in one of the
# two deps.json files, a first-party signed file, a pinned
# core, an allowed satellite resource, or one of the .NET
# host and runtime natives a self-contained publish emits
# outside deps.json accounting (host trio, event log
# resource, debug shim). Script and config payloads have
# no legitimate place in the package at all. The one
# installed-only exception is the Inno uninstaller, and
# only under --installed: a zip or staging tree carrying
# unins000.exe is a planted payload, not an install.
ROOT_BINARY_SUFFIXES = (".exe", ".dll", ".sys", ".ocx",
                        ".com", ".scr", ".cpl", ".drv")
ROOT_SCRIPT_SUFFIXES = (".bat", ".cmd", ".ps1", ".vbs",
                        ".js", ".jse", ".wsf", ".wsh",
                        ".msi", ".reg", ".lnk", ".url",
                        ".config")
ROOT_HOST_BINARIES = {"coreclr.dll", "hostfxr.dll",
                      "hostpolicy.dll", "clretwrc.dll",
                      "dbgshim.dll"}
UNINSTALLER_RE = re.compile(r"unins\d{3}\.(exe|dat|msg)")


def check_root_binaries(names, read, installed=False,
                        arch=None):
    """Problem string or None for unaccounted payloads."""
    import json
    accounted = {name.lower() for name in FIRST_PARTY_SIGNED}
    accounted.update(ROOT_HOST_BINARIES)
    accounted.update(BIN_ALLOWED)
    for deps_name in ("WayOut.deps.json",
                      "WayOut.Helper.deps.json"):
        try:
            deps = json.loads(read(deps_name))
        except (ValueError, KeyError) as ex:
            return f"verify-exe: {deps_name} unreadable: {ex}"
        targets = deps.get("targets", {})
        if arch:
            # Only this arch target accounts for payloads: a
            # foreign-arch target section in deps.json must
            # not bless a foreign-arch binary in the package.
            targets = {key: value for key, value in
                       targets.items()
                       if key.endswith("/" + arch)}
            if not targets:
                return (f"verify-exe: {deps_name} has no "
                        f"{arch} target")
        for libraries in targets.values():
            if not isinstance(libraries, dict):
                continue
            for sections in libraries.values():
                if not isinstance(sections, dict):
                    continue
                for section in ("runtime", "native",
                                "resources",
                                "runtimeTargets"):
                    assets = sections.get(section, {})
                    if isinstance(assets, dict):
                        for asset in assets:
                            accounted.add(
                                asset.replace("\\", "/").lower())
    for name in sorted(names):
        low = name.lower()
        if not low.endswith(ROOT_BINARY_SUFFIXES +
                            ROOT_SCRIPT_SUFFIXES):
            continue
        if low in accounted:
            continue
        parts = low.split("/")
        if len(parts) == 2 and parts[0] in (
                "en", "ru", "zh-hans") and \
                parts[1].endswith(".resources.dll"):
            continue
        if installed and "/" not in low and \
                UNINSTALLER_RE.fullmatch(low):
            continue
        return (f"verify-exe: {name} is an extra payload, "
                "not accounted for by deps.json, the host "
                "runtime, the pinned cores or the "
                "first-party set")
    return None


def check_signed_identity(read, expect_dir):
    """Problem string or None: every signed first-party file
    read from the package must be byte-identical to the
    signed staging file of the same name in expect_dir. A
    certificate table alone proves some signature stands;
    identity proves it is the file packaging signed."""
    for binary in FIRST_PARTY_SIGNED:
        staged = os.path.join(expect_dir, binary)
        try:
            with open(staged, "rb") as handle:
                want = hashlib.sha256(handle.read()).digest()
        except OSError as ex:
            return (f"verify-exe: signed staging {binary} "
                    f"unreadable: {ex}")
        try:
            got = hashlib.sha256(read(binary)).digest()
        except KeyError:
            return f"verify-exe: {binary} missing from package"
        if got != want:
            return (f"verify-exe: {binary} inside the package "
                    "is not byte-identical to the signed "
                    "staging file")
    return None


def check(names, read, arch, portable, version, signed=False,
          expect_signed_dir=None, installed=False):
    """Shared gates for zip and installer staging. portable is
    True for the zip (root marker required) and False for
    installer staging (marker and data folder forbidden).
    installed is the smoke-test installed tree: portable
    False, plus the Inno uninstaller files must stand."""
    # Self-contained shared folder (PattN road, ruling
    # 2026-12-20): one runtime copy in the folder serves app
    # and helper. The runtime files are required by name so
    # a framework-dependent fallback, which would strand
    # users at a runtime download, cannot pass.
    needed = ["WayOut.exe", "WayOut.Helper.exe",
              "mixed_seed.txt", "LICENSE", "NOTICE",
              "WayOut.dll",
              "WayOut.Helper.dll",
              # First-party assemblies by name: app and helper
              # share one folder and one protocol assembly, and
              # a stale or missing copy must fail here, not as
              # a refused helper install on a user machine.
              "WayOut.Core.dll", "WayOut.Engine.dll",
              "WayOut.Windows.dll", "coreclr.dll",
              "hostfxr.dll", "hostpolicy.dll",
              "System.Private.CoreLib.dll",
              "PresentationFramework.dll",
              "WayOut.runtimeconfig.json",
              "WayOut.Helper.runtimeconfig.json",
              "WayOut.deps.json", "WayOut.Helper.deps.json",
              # Geo seed beside the exe, whole: exact
              # categories plus manifest, proven below.
              "geo-seed/geosite.dat", "geo-seed/geoip.dat",
              "geo-seed/geoip-only-cn-private.dat",
              "geo-seed/manifest.json",
              *core_machine(arch)]
    if portable:
        needed.append("portable.txt")
    if installed:
        # A real installed tree carries the Inno uninstaller
        # and its log; their absence means the smoke road is
        # verifying staging, not an install.
        needed.extend(["unins000.exe", "unins000.dat"])
    for name in needed:
        if name not in names:
            print(f"verify-exe: {name} missing")
            return 1, 0
    # Slim gates: the duplicate Xray source binary, the full
    # geo data (the exact geo-seed cut beside the exe is the
    # only geo that ships), and symbols must not ride back
    # into the package.
    for banned in ("bin/xray/xray.exe", "bin/xray/geoip.dat",
                   "bin/xray/geosite.dat",
                   "bin/xray/geoip-only-cn-private.dat",
                   "RUNTIME.txt",
                   "bin/aether/run-aether.bat",
                   "bin/xray/xray_no_window.cmd",
                   "bin/xray/xray_no_window.ps1",
                   "bin/xray/xray_no_window.vbs",
                   "createdump.exe", "mscordaccore.dll",
                   "mscordbi.dll", "mscorrc.dll"):
        if banned in names:
            print(f"verify-exe: {banned} must not ship")
            return 1, 0
    # bin/ allowlist, strict (check_bin_allowlist above):
    # anything else under bin/ is a stray core, a rejected
    # transport or a planted binary and fails here, never on
    # a user machine.
    problem = check_bin_allowlist(names)
    if problem:
        print(problem)
        return 1, 0
    # Geo seed exact shape, manifest hashes, sizes and
    # categories, caps, and the full-geo ban everywhere
    # outside geo-seed (check_geo_seed above).
    problem = check_geo_seed(names, read)
    if problem:
        print(problem)
        return 1, 0
    # Satellite folders: only en, ru, zh-Hans ship
    # (SatelliteResourceLanguages in package-windows.ps1).
    for name in names:
        parts = name.split("/")
        if len(parts) == 2 and parts[1].endswith(".resources.dll"):
            if parts[0] not in ("en", "ru", "zh-Hans"):
                print(f"verify-exe: satellite folder {parts[0]} must not ship")
                return 1, 0
    # Exactly one portable marker, at the root of the zip:
    # Settings reads portable.txt beside the exe, and the staged
    # update strip (UpdateStaging.StripPortableMarker)
    # removes that one root file before a swap into an
    # installed copy. A nested marker copy or a shipped
    # data folder would break that single-marker shape and
    # could carry state into a fresh install, so both fail
    # here instead of on a user machine. Installer staging
    # carries no marker at all: an installed copy keeps state
    # in %LOCALAPPDATA%\WayOut, never beside the exe.
    markers = [n for n in names
               if n.rsplit("/", 1)[-1].lower() == "portable.txt"]
    want_markers = ["portable.txt"] if portable else []
    if markers != want_markers:
        print(f"verify-exe: portable marker shape {markers}, "
              f"want {want_markers}")
        return 1, 0
    if any(n == "data" or n.startswith("data/") for n in names):
        print("verify-exe: data folder must not ship")
        return 1, 0
    if not installed and any(
            "/" not in n and UNINSTALLER_RE.fullmatch(n.lower())
            for n in names):
        print("verify-exe: Inno uninstaller files must not "
              "ship in a zip or staging tree")
        return 1, 0
    if any(n.endswith(".pdb") for n in names):
        print("verify-exe: pdb symbols must not ship")
        return 1, 0
    # Rejected transports, secrets and live state never ship:
    # Psiphon and Tor cores under bin/aether/pt, signing keys,
    # chain configs and identity files have no package road.
    for name in names:
        low = name.lower()
        if (low.startswith("bin/aether/pt/")
                or low.endswith((".pfx", ".p12", ".key", ".pem"))
                or low.rsplit("/", 1)[-1] in (
                    "chain.json", "settings.json",
                    "learned-memory.json", "aether.toml")
                or low.startswith("mscordaccore_")):
            print(f"verify-exe: {name} must not ship")
            return 1, 0
    # License and notice must carry their text, not empty files.
    if len(read("LICENSE")) < 1000 or b"GNU AFFERO" not in read("LICENSE"):
        print("verify-exe: LICENSE missing its AGPL text")
        return 1, 0
    if len(read("NOTICE")) < 100:
        print("verify-exe: NOTICE is empty")
        return 1, 0
    import json
    # Self-contained runtimeconfig names includedFrameworks;
    # plain frameworks would mean the runtime must already be
    # installed, the rejected framework-dependent road.
    # App carries WindowsDesktop, helper is a plain console
    # head and carries NETCore; both must be included, not
    # merely referenced, or the package is not self-contained.
    for rc_name, framework in (
            ("WayOut.runtimeconfig.json",
             "Microsoft.WindowsDesktop.App"),
            ("WayOut.Helper.runtimeconfig.json",
             "Microsoft.NETCore.App")):
        rc = json.loads(read(rc_name))
        included = rc.get("runtimeOptions", {}).get(
            "includedFrameworks", [])
        if not any(f.get("name") == framework and
                   str(f.get("version", "")).startswith("10.0")
                   for f in included):
            print(f"verify-exe: {rc_name} is not self-contained "
                  f"{framework} 10.0")
            return 1, 0
    seed_problem = check_seed_bytes(
        read("mixed_seed.txt"), "verify-exe")
    if seed_problem:
        print(seed_problem)
        return 1, 0
    distinct = count_parseable(
        read("mixed_seed.txt").decode("utf-8", "replace"))
    # deps.json must target this arch RID, every runtime and
    # native asset it names must stand in the package, and
    # native assets must be this arch (check_deps above).
    problem = check_deps(names, read, arch)
    if problem:
        print(problem)
        return 1, 0
    problem = check_root_binaries(
        names, read, installed=installed, arch=arch)
    if problem:
        print(problem)
        return 1, 0
    # Host natives deps.json does not account for, machine
    # checked by name: a foreign-arch hostpolicy, clretwrc
    # or dbgshim passes every presence gate and dies at
    # first launch. The optional pair gates only when the
    # publish emitted it.
    host_binaries = ["WayOut.exe", "WayOut.Helper.exe",
                     "coreclr.dll", "hostfxr.dll",
                     "hostpolicy.dll"]
    host_binaries.extend(
        name for name in ("clretwrc.dll", "dbgshim.dll")
        if name in names)
    for binary in host_binaries:
        try:
            machine = pe_machine(read(binary)[:4096])
        except ValueError as ex:
            print(f"verify-exe: {binary} unreadable: {ex}")
            return 1, 0
        if machine != PE_MACHINE[arch]:
            print(f"verify-exe: {binary} machine {machine:#x} is not {arch}")
            return 1, 0
    for binary, want in core_machine(arch).items():
        try:
            machine = pe_machine(read(binary)[:4096])
        except ValueError as ex:
            print(f"verify-exe: {binary} unreadable: {ex}")
            return 1, 0
        if machine != want:
            print(f"verify-exe: {binary} machine {machine:#x}, want {want:#x}")
            return 1, 0
    # Icon and version resources of both first-party exes:
    # the exact designed artwork and the packaged version,
    # never a dropped icon or a 0.0.0.0 stamp.
    try:
        want_icon = designed_ico()
    except (OSError, ValueError) as ex:
        print(f"verify-exe: designed WayOut.ico unreadable: {ex}")
        return 1, 0
    for binary in ("WayOut.exe", "WayOut.Helper.exe"):
        data = read(binary)
        problem = check_icon(data, binary, want_icon) or \
            check_version(data, binary, version) or \
            check_manifest(data, binary)
        if problem:
            print(problem)
            return 1, 0
    if signed:
        for binary in FIRST_PARTY_SIGNED:
            if not pe_signed(read(binary)):
                print(f"verify-exe: {binary} carries no "
                      "Authenticode certificate table")
                return 1, 0
    if expect_signed_dir:
        problem = check_signed_identity(read, expect_signed_dir)
        if problem:
            print(problem)
            return 1, 0
    return 0, distinct


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("path", nargs="?",
                    help="portable zip, or staging dir with --staging")
    ap.add_argument("--staging", action="store_true",
                    help="verify an installer staging directory")
    ap.add_argument("--installed", action="store_true",
                    help="with --staging, verify a real "
                         "installed tree including the Inno "
                         "uninstaller files")
    ap.add_argument("--setup", action="store_true",
                    help="verify a produced setup exe resources")
    ap.add_argument("--cores-dir",
                    help="fetch-time core arch precheck over "
                         "this cores staging, nothing else")
    ap.add_argument("--expect-signed-dir",
                    help="signed staging dir every signed "
                         "first-party file in the zip must be "
                         "byte-identical to")
    ap.add_argument("--arch", choices=sorted(PE_MACHINE))
    ap.add_argument("--version")
    ap.add_argument("--signed", action="store_true",
                    help="require Authenticode certificate "
                         "tables (release packages)")
    args = ap.parse_args()

    if args.cores_dir:
        problem = check_cores_dir(args.cores_dir)
        if problem:
            print(problem)
            return 1
        print(f"verify-exe: {args.cores_dir} OK "
              "(core machine types)")
        return 0
    if not args.path or not args.arch or not args.version:
        ap.error("path, --arch and --version are required "
                 "outside --cores-dir")
    if args.installed and not args.staging:
        ap.error("--installed requires --staging")

    if args.setup:
        # Inno SetupLdr is x86 for both arches; the arch
        # refusal is ArchitecturesAllowed inside, never the
        # loader machine. Resources are the gate here, and
        # the asset name must carry version and arch like
        # the zip name does.
        if os.path.basename(args.path) != \
                f"WayOut-{args.version}-{args.arch}-setup.exe":
            print(f"verify-exe: setup name must be "
                  f"WayOut-{args.version}-{args.arch}-setup.exe")
            return 1
        with open(args.path, "rb") as f:
            data = f.read()
        if pe_machine(data[:4096]) != 0x14C:
            print("verify-exe: setup loader is not x86 Inno")
            return 1
        try:
            want_icon = designed_ico()
        except (OSError, ValueError) as ex:
            print(f"verify-exe: designed WayOut.ico unreadable: {ex}")
            return 1
        problem = check_icon(data, "setup", want_icon) or \
            check_version(data, "setup", args.version,
                          setup=True, arch=args.arch)
        if not problem and args.signed and not pe_signed(data):
            problem = ("verify-exe: setup carries no "
                       "Authenticode certificate table")
        if problem:
            print(problem)
            return 1
        print(f"verify-exe: {args.path} OK (setup resources, "
              f"{args.arch}, {args.version})")
        return 0
    if args.staging:
        if not os.path.isdir(args.path):
            print(f"verify-exe: staging dir {args.path} missing")
            return 1
        names = set()
        for base, _dirs, files in os.walk(args.path):
            for name in files:
                rel = os.path.relpath(
                    os.path.join(base, name), args.path)
                names.add(rel.replace(os.sep, "/"))

        def read(name):
            with open(os.path.join(args.path, *name.split("/")),
                      "rb") as f:
                return f.read()
        code, distinct = check(names, read, args.arch, portable=False, version=args.version, signed=args.signed, expect_signed_dir=args.expect_signed_dir, installed=args.installed)
    else:
        if f"-{args.arch}.zip" not in args.path or args.version not in args.path:
            print(f"verify-exe: asset name must carry {args.version} and {args.arch}")
            return 1
        with zipfile.ZipFile(args.path) as z:
            # Compress-Archive entry separators differ by PowerShell
            # version; normalize before checking, read by real name.
            raw_names = z.namelist()
            normalized = [n.replace("\\", "/") for n in raw_names]
            folded = [n.lower() for n in normalized]
            if len(set(folded)) != len(folded):
                print("verify-exe: duplicate zip entries (case-folded)")
                return 1
            real = {n.replace("\\", "/"): n for n in raw_names}
            names = set(real)

            def read(name):
                return z.read(real[name])
            code, distinct = check(names, read, args.arch, portable=True, version=args.version, signed=args.signed, expect_signed_dir=args.expect_signed_dir)
    if code:
        return code
    print(f"verify-exe: {args.path} OK ({args.arch}, seed {distinct})")
    return 0

if __name__ == "__main__":
    sys.exit(main())
