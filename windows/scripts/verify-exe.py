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
CORE_MACHINE = {
    "bin/aether/aether.exe": 0x8664,
    "bin/xray/p-xray-p.exe": 0x8664,
}
SCHEMES = ("vless://", "vmess://", "trojan://", "ss://",
           "socks5://", "socks://", "hysteria2://", "hy2://", "tuic://")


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
        for needed in ("WayOut.exe", "WayOut.Helper.exe", "portable.txt",
                       "mixed_seed.txt", *CORE_MACHINE):
            if needed not in names:
                print(f"verify-exe: {needed} missing")
                return 1
        seed = read("mixed_seed.txt").decode("utf-8", "replace")
        distinct = {ln.strip() for ln in seed.splitlines()
                    if ln.strip().startswith(SCHEMES)}
        if len(distinct) < 1000:
            print(f"verify-exe: seed has {len(distinct)} configs, floor is 1000")
            return 1
        for binary in ("WayOut.exe", "WayOut.Helper.exe"):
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
