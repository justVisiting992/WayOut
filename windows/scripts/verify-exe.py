#!/usr/bin/env python3
"""Verify a WayOut Windows portable zip before publish.

Mirrors Android verify-apk (plan section 8): seed present and
parseable past the 1000 floor, every core present under the exact
name the engine spawns, no foreign-arch main or helper binary,
portable marker present, version in the asset name. Signature
presence is checked by sign-windows.ps1 in CI, where
Get-AuthenticodeSignature exists. A seedless or wrong-arch zip
cannot pass publish.
"""
import argparse
import struct
import sys
import zipfile

PE_MACHINE = {"win-x64": 0x8664, "win-arm64": 0xAA64}
# The x64 Aether core ships in both zips on PattN's founded road
# for windows-arm64, so its machine type is x64 in both. The Xray
# core is likewise the pinned win-x64 build until an arm64 pin
# exists; both are named here so a silent arch drift fails.
# wintun.dll rides in the pinned Xray zip, fetch-cores extracts the
# whole zip and packaging copies cores/xray whole (minus xray.exe
# and the geo data), so it must be in the zip beside p-xray-p.exe:
# the TUN inbound cannot create its adapter without it.
CORE_MACHINE = {
    "bin/aether/aether.exe": 0x8664,
    "bin/xray/p-xray-p.exe": 0x8664,
    "bin/xray/wintun.dll": 0x8664,
}
# Exactly ConfigLinkParser.IsSupportedScheme, the parser the seed
# is actually served through: hy2, tuic and hysteria2 lines are
# skipped there, so counting them toward the seed floor here
# would pass a seed the app cannot use.
SCHEMES = ("vless://", "vmess://", "trojan://", "ss://",
           "socks5://", "socks://")


def pe_machine(data: bytes) -> int:
    if data[:2] != b"MZ":
        raise ValueError("not a PE file")
    pe_off = struct.unpack_from("<I", data, 0x3C)[0]
    if data[pe_off:pe_off + 4] != b"PE\0\0":
        raise ValueError("PE signature missing")
    return struct.unpack_from("<H", data, pe_off + 4)[0]


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("zip")
    ap.add_argument("--arch", required=True, choices=sorted(PE_MACHINE))
    ap.add_argument("--version", required=True)
    args = ap.parse_args()

    if f"-{args.arch}.zip" not in args.zip or args.version not in args.zip:
        print(f"verify-exe: asset name must carry {args.version} and {args.arch}")
        return 1
    with zipfile.ZipFile(args.zip) as z:
        # Compress-Archive entry separators differ by PowerShell
        # version; normalize before checking, read by real name.
        real = {n.replace("\\", "/"): n for n in z.namelist()}
        names = set(real)

        def read(name):
            return z.read(real[name])
        # Self-contained shared folder (PattN road, ruling
        # 2026-12-20): one runtime copy in the folder serves app
        # and helper. The runtime files are required by name so
        # a framework-dependent fallback, which would strand
        # users at a runtime download, cannot pass.
        for needed in ("WayOut.exe", "WayOut.Helper.exe", "portable.txt",
                       "mixed_seed.txt", "WayOut.dll",
                       "WayOut.Helper.dll", "coreclr.dll",
                       "hostfxr.dll", "hostpolicy.dll",
                       "System.Private.CoreLib.dll",
                       "PresentationFramework.dll",
                       "WayOut.runtimeconfig.json",
                       "WayOut.Helper.runtimeconfig.json",
                       "WayOut.deps.json", "WayOut.Helper.deps.json",
                       *CORE_MACHINE):
            if needed not in names:
                print(f"verify-exe: {needed} missing")
                return 1
        # Slim gates: the duplicate Xray source binary, geo data
        # our AsIs field rules never read, and symbols must not
        # ride back into the package.
        for banned in ("bin/xray/xray.exe", "bin/xray/geoip.dat",
                       "bin/xray/geosite.dat", "RUNTIME.txt"):
            if banned in names:
                print(f"verify-exe: {banned} must not ship")
                return 1
        if any(n.endswith(".pdb") for n in names):
            print("verify-exe: pdb symbols must not ship")
            return 1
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
            if not any(f.get("name") == framework for f in included):
                print(f"verify-exe: {rc_name} is not self-contained "
                      f"{framework}")
                return 1
        seed = read("mixed_seed.txt").decode("utf-8", "replace")
        # IsSupportedScheme matches case-insensitively; the distinct
        # set keeps the original line, as the engine's ordinal
        # distinct does.
        distinct = {ln.strip() for ln in seed.splitlines()
                    if ln.strip().lower().startswith(SCHEMES)}
        if len(distinct) < 1000:
            print(f"verify-exe: seed has {len(distinct)} configs, floor is 1000")
            return 1
        for binary in ("WayOut.exe", "WayOut.Helper.exe",
                       "coreclr.dll", "hostfxr.dll"):
            machine = pe_machine(read(binary)[:4096])
            if machine != PE_MACHINE[args.arch]:
                print(f"verify-exe: {binary} machine {machine:#x} is not {args.arch}")
                return 1
        for binary, want in CORE_MACHINE.items():
            machine = pe_machine(read(binary)[:4096])
            if machine != want:
                print(f"verify-exe: {binary} machine {machine:#x}, want {want:#x}")
                return 1
    print(f"verify-exe: {args.zip} OK ({args.arch}, seed {len(distinct)})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
