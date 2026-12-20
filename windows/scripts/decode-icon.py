# Icon road: the connector push is text-only, so the generated ring icon
# rides as base64 text under assets/icon/, decoded before publish with
# SHA-256 verification, same founded road as the Vazirmatn fonts.
import base64, hashlib, pathlib, sys
ROOT = pathlib.Path(__file__).resolve().parent.parent
PINS = {
    "WayOut.ico": "071455fb6f49050725892d8d98f263eb43f5a3e3eb885a527004e4a056bf1389",
    "WayOut.png": "a146ba0ba32c77ad642948cc287a8ac621aaa9c38d02cb149af0ebb1edd8ba9a",
}
def main():
    out = ROOT / "src/WayOut.App/Assets"
    out.mkdir(parents=True, exist_ok=True)
    for name, pin in PINS.items():
        data = base64.b64decode((ROOT / "assets/icon" / (name + ".b64")).read_text())
        digest = hashlib.sha256(data).hexdigest()
        if digest != pin:
            print(f"icon hash mismatch {name}: {digest}", file=sys.stderr); return 1
        tmp = out / (name + ".tmp"); tmp.write_bytes(data); tmp.replace(out / name)
    print("icon decoded and verified"); return 0
if __name__ == "__main__":
    raise SystemExit(main())
