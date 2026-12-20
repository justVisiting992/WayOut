#!/usr/bin/env python3
"""Verify a WayOut Windows portable zip before publish.

Mirrors Android verify-apk (plan section 8): seed present and
parseable past the 1000 floor, every core present, no foreign-arch
main binary, portable marker present, version in the asset name.
Signature presence is checked by sign-windows.ps1 in CI, where
Get-AuthenticodeSignature exists. A seedless or wrong-arch zip
cannot pass publish.
"""
import argparse
import struct
import sys
import zipfile

PE_MACHINE = {"win-x64": 0x8664, "win-arm64": 0xAA64}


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
        names = set(z.namelist())
        for needed in ("WayOut.exe", "WayOut.Helper.exe", "portable.txt",
                       "mixed_seed.txt"):
            if needed not in names:
                print(f"verify-exe: {needed} missing")
                return 1
        if not any(n.startswith("bin/aether/") for n in names):
            print("verify-exe: Aether core missing")
            return 1
        if not any(n.startswith("bin/xray/") for n in names):
            print("verify-exe: Xray core missing")
            return 1
        seed = z.read("mixed_seed.txt").decode("utf-8", "replace")
        distinct = {ln.strip() for ln in seed.splitlines() if "://" in ln}
        if len(distinct) < 1000:
            print(f"verify-exe: seed has {len(distinct)} configs, floor is 1000")
            return 1
        machine = pe_machine(z.read("WayOut.exe")[:4096])
        if machine != PE_MACHINE[args.arch]:
            print(f"verify-exe: WayOut.exe machine {machine:#x} is not {args.arch}")
            return 1
    print(f"verify-exe: {args.zip} OK ({args.arch}, seed {len(distinct)})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
