# Icon road: the connector push is text-only, so the designed WayOut
# bird icon (navy plate, teal-to-orange gradient frame, same artwork
# as the Android launcher icon in docs/icon.png) rides as base64 text
# under assets/icon/, decoded before publish with SHA-256
# verification, same founded road as the Vazirmatn fonts. The ICO
# carries PNG entries at 16, 20, 24, 32, 40, 48, 64, 128 and 256 so
# exe, setup, shortcuts, taskbar and tray each get a native size;
# the PNG is the 256 bird for the window icon and tray base.
import base64, hashlib, pathlib, sys
ROOT = pathlib.Path(__file__).resolve().parent.parent
PINS = {
    "WayOut.ico": "ac735dca32feb5caebe59c27d953a11b0fffb52d321e424347dd9993a6a9694b",
    "WayOut.png": "0407c12d7de57e1381efa771fe9ab5719134830d24e09c60335d6ed7a3f7f543",
    # Installer wizard artwork, same bird on the Obsidian
    # surface color. BMP, not PNG: PNG wizard images need
    # Inno 6.5.2; BMP reads on every compiler. Large is the
    # founded 164:314 aspect above both display eras, small
    # is Inno's own 147 square.
    "WizardImage.bmp": "249313f9aecb88b1d2c34425e7ab7b941623fb860c3466db369c41d9b1bf77db",
    "WizardSmallImage.bmp": "c4f529f1afad816474a4871699e66b30d45a09f7b724471f7debd54d8fbefdcc",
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
