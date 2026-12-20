#!/usr/bin/env python3
"""Decode Vazirmatn TTFs from the Android base64 chunks in app/font/.

Same founded road as Android: fonts live in git as text chunks, the
build materializes the binaries and verifies SHA-256 before use.
Run from windows/: python3 scripts/decode-fonts.py [out-dir]
"""
import base64, hashlib, pathlib, sys

EXPECTED = {
    "regular": ("Vazirmatn-Regular.ttf",
                "ac74c5afbeec8c8284f60e0b87c1551f8dd2720b5c3c44a0d04efbcd964e1a41"),
    "bold": ("Vazirmatn-Bold.ttf",
             "547eac7cc61797e2c0598e98587072835868968ef274031b12acda12c25b6e43"),
}

def main() -> int:
    here = pathlib.Path(__file__).resolve().parent.parent
    font_src = here.parent / "app" / "font"
    out = pathlib.Path(sys.argv[1]) if len(sys.argv) > 1 else here / "assets" / "fonts"
    out.mkdir(parents=True, exist_ok=True)
    for weight, (name, want) in EXPECTED.items():
        chunks = sorted(font_src.glob(f"vazirmatn_{weight}.ttf.b64.*"))
        if not chunks:
            print(f"missing chunks for {weight} in {font_src}", file=sys.stderr)
            return 1
        data = base64.b64decode("".join(c.read_text() for c in chunks))
        got = hashlib.sha256(data).hexdigest()
        if got != want:
            print(f"hash mismatch {name}: {got} != {want}", file=sys.stderr)
            return 1
        (out / name).write_bytes(data)
        print(f"{name} ok sha256 {got}")
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
