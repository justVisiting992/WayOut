#!/usr/bin/env python3
"""Decode Vazirmatn TTFs from the Android base64 chunks in app/font/
and copy Rajdhani from the Android res/font binaries.

Same founded road as Android: fonts live in git as text chunks, the
build materializes the binaries and verifies SHA-256 before use.
Run from windows/: python3 scripts/decode-fonts.py [out-dir]

A windows-only checkout has no app/font chunks. If the decoded TTF
already sits in the output folder with the pinned hash, it is
accepted as is; a wrong hash still fails loudly. Writes are
atomic, so a killed run never leaves a torn font behind.
"""
import base64, binascii, hashlib, os, pathlib, sys

EXPECTED = {
    "regular": ("Vazirmatn-Regular.ttf",
                "ac74c5afbeec8c8284f60e0b87c1551f8dd2720b5c3c44a0d04efbcd964e1a41"),
    "medium": ("Vazirmatn-Medium.ttf",
               "aefc0078da74a7f69a4bdafdf10b21ca142327e5aef13163854d59db8809eb28"),
    "bold": ("Vazirmatn-Bold.ttf",
             "547eac7cc61797e2c0598e98587072835868968ef274031b12acda12c25b6e43"),
}

def main() -> int:
    here = pathlib.Path(__file__).resolve().parent.parent
    font_src = here.parent / "app" / "font"
    out = pathlib.Path(sys.argv[1]) if len(sys.argv) > 1 else here / "assets" / "fonts"
    out.mkdir(parents=True, exist_ok=True)
    for weight, (name, want) in EXPECTED.items():
        target = out / name
        chunks = sorted(font_src.glob(f"vazirmatn_{weight}.ttf.b64.*"))
        if not chunks:
            if target.exists() and hashlib.sha256(
                    target.read_bytes()).hexdigest() == want:
                print(f"{name} ok sha256 {want} (already decoded)")
                continue
            print(f"missing chunks for {weight} in {font_src} and no "
                  f"hash-verified {name} in {out}", file=sys.stderr)
            return 1
        try:
            data = base64.b64decode(
                "".join(c.read_text() for c in chunks), validate=False)
        except (binascii.Error, ValueError) as error:
            print(f"base64 decode failed for {name}: {error}", file=sys.stderr)
            return 1
        got = hashlib.sha256(data).hexdigest()
        if got != want:
            print(f"hash mismatch {name}: {got} != {want}", file=sys.stderr)
            return 1
        tmp = target.with_suffix(".ttf.tmp")
        tmp.write_bytes(data)
        os.replace(tmp, target)
        print(f"{name} ok sha256 {got}")
    raj_src = here.parent / "app" / "src" / "main" / "res" / "font"
    for name, want in {
        "Rajdhani-SemiBold.ttf":
            "94bbd25a18ca665999feb05a537de9fd2b860dcfb78bbe9ca00270825bf235da",
        "Rajdhani-Bold.ttf":
            "691470dd3286a14e9677940d0bf75796179841ba5215cbda1a2c8910a3226afd",
    }.items():
        target = out / name
        source = raj_src / name.lower().replace("-", "_")
        data = source.read_bytes() if source.exists() else (
            target.read_bytes() if target.exists() else b"")
        got = hashlib.sha256(data).hexdigest() if data else ""
        if got != want:
            print(f"hash mismatch {name}: {got} != {want}", file=sys.stderr)
            return 1
        if source.exists():
            tmp = target.with_suffix(".ttf.tmp")
            tmp.write_bytes(data)
            os.replace(tmp, target)
        print(f"{name} ok sha256 {got}")
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
