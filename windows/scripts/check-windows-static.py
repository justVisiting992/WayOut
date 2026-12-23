#!/usr/bin/env python3
# Static gate for the Windows exact-tablet batch. CI is still the
# compiler; this catches the classes CI already burned us on:
# XAML that does not parse, handlers that do not exist, duplicate
# x:Name values, ambiguous WPF/WinForms/Drawing type names after
# global usings were removed, missing SPDX headers on owned C#,
# and the em dash the user banned everywhere.
import glob
import os
import re
import sys
import xml.etree.ElementTree as ET

root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
fails = []


def read(path):
    with open(path, encoding="utf-8") as handle:
        return handle.read()


xaml_files = sorted(glob.glob(os.path.join(root, "src/**/*.xaml"), recursive=True))
cs_files = sorted(glob.glob(os.path.join(root, "src/**/*.cs"), recursive=True))
all_cs = "\n".join(read(path) for path in cs_files)

for path in xaml_files:
    rel = os.path.relpath(path, root)
    try:
        tree = ET.parse(path)
    except ET.ParseError as error:
        fails.append(f"{rel}: XAML parse failed: {error}")
        continue
    names = []
    for element in tree.iter():
        for attr, value in element.attrib.items():
            local = attr.rsplit("}", 1)[-1]
            if local == "Name":
                names.append(value)
            if local in {
                "Click", "Checked", "Unchecked", "TextChanged",
                "MouseLeftButtonUp", "KeyDown", "PreviewKeyDown",
                "KeyUp", "PasswordChanged",
                "Drop", "DragOver", "Loaded",
            }:
                if not re.search(rf"\b{re.escape(value)}\s*\(", all_cs):
                    fails.append(f"{rel}: handler {value} not found in C#")
    # Template names repeat legally across control templates.
    # The window code-behind names must be unique.
    if rel.endswith("MainWindow.xaml"):
        for name in sorted(set(names)):
            if names.count(name) > 1:
                fails.append(f"{rel}: duplicate x:Name {name}")

# Types that exist in more than one imported namespace family.
# Bare use is only safe when the file imports exactly one owner
# and never System.Windows.Shapes beside System.IO.
ambiguous = {
    "Path": ("System.Windows.Shapes", "System.IO"),
    "Button": ("System.Windows.Controls", "System.Windows.Forms"),
    "Color": ("System.Windows.Media", "System.Drawing"),
    "Point": ("System.Windows", "System.Drawing"),
    "Size": ("System.Windows", "System.Drawing"),
    "Rectangle": ("System.Windows.Shapes", "System.Drawing"),
    "Ellipse": ("System.Windows.Shapes", "System.Drawing"),
    "Image": ("System.Windows.Controls", "System.Drawing"),
    "TextBox": ("System.Windows.Controls", "System.Windows.Forms"),
    "CheckBox": ("System.Windows.Controls", "System.Windows.Forms"),
    "Timer": ("System.Windows.Threading", "System.Windows.Forms"),
}
for path in cs_files:
    rel = os.path.relpath(path, root)
    text = read(path)
    usings = set(re.findall(r"^using\s+([\w.]+);", text, re.M))
    if "System.Windows.Shapes" in usings and "System.IO" in usings:
        fails.append(f"{rel}: imports Shapes and IO, Path is ambiguous")
    for type_name, owners in ambiguous.items():
        imported = [owner for owner in owners if owner in usings]
        if len(imported) < 2:
            continue
        if re.search(rf"(?<![\w.]){type_name}(?![\w])", text):
            fails.append(
                f"{rel}: bare {type_name} with owners {imported} imported")
    if "SPDX-License-Identifier:" not in text[:2000]:
        fails.append(f"{rel}: missing SPDX header")
    if "\u2014" in text:
        fails.append(f"{rel}: em dash is banned")

for path in xaml_files:
    if "\u2014" in read(path):
        fails.append(f"{os.path.relpath(path, root)}: em dash is banned")

# Exact-tablet press and elevation contracts: timed pointer
# press in code, no instant XAML scale, pressed fills named,
# sheet/panel/clean shadows present, update Later separated.
app_xaml = read(os.path.join(root, "src/WayOut.App/App.xaml"))
main_cs = read(os.path.join(root, "src/WayOut.App/MainWindow.xaml.cs"))
press_cs = read(os.path.join(root, "src/WayOut.App/PressScale.cs"))
if 'ScaleTransform ScaleX="0.98"' in app_xaml:
    fails.append("App.xaml: instant press scale trigger remains")
for token in ("PrimaryPressed", "SecondaryPressed"):
    if token not in app_xaml:
        fails.append(f"App.xaml: {token} pressed fill missing")
for token in ("new(0.98, new Duration(TimeSpan.FromMilliseconds(100)))",
              "new(1, new Duration(TimeSpan.FromMilliseconds(200)))",
              "ClientAreaAnimation"):
    if token not in press_cs:
        fails.append(f"PressScale.cs: {token} missing")
for token in ("DropShadowEffect", "SheetShadow", "ApplyPanelElevation",
              "ApplyCleanElevation", "OnUpdateLater",
              "UpdateNotesScroll", "ServingConfigName",
              "StepGeometry", "HH:mm:ss"):
    if token not in main_cs:
        fails.append(f"MainWindow.xaml.cs: {token} missing")

# Markup-compile classes the stub compile cannot see: Control-only
# attributes on local FrameworkElement types (IsTabStop on the
# speed gauge blocked CI markup compile), and a duplicated Setter
# property inside one Style.
for path in xaml_files:
    rel = os.path.relpath(path, root)
    try:
        tree = ET.parse(path)
    except ET.ParseError:
        continue
    for element in tree.iter():
        tag = element.tag
        if "clr-namespace" in tag or tag.startswith("{local"):
            for attr in element.attrib:
                local = attr.rsplit("}", 1)[-1]
                if local in {"IsTabStop", "TabIndex"}:
                    fails.append(
                        f"{rel}: {local} on local element "
                        f"{tag.rsplit('}', 1)[-1]} is Control-only")
        if tag.rsplit("}", 1)[-1] == "Style":
            seen = []
            for child in element:
                if child.tag.rsplit("}", 1)[-1] == "Setter":
                    prop = child.attrib.get("Property", "")
                    if prop in seen:
                        fails.append(
                            f"{rel}: duplicate Setter {prop} in one Style")
                    seen.append(prop)

# Resource identity classes markup compile and first launch
# would otherwise decide: duplicate x:Key in one file,
# StaticResource names with no definition, template
# TargetName with no named part, and Flag geometry strings
# outside the WPF path mini-language alphabet (F0/F1 fill
# rule included). A bad geometry converts at dictionary
# load on startup, so CI green alone would not catch it.
_defined_keys = set()
for path in xaml_files:
    rel = os.path.relpath(path, root)
    try:
        tree = ET.parse(path)
    except ET.ParseError:
        continue
    keys = []
    for element in tree.iter():
        for attr, value in element.attrib.items():
            if attr.rsplit("}", 1)[-1] == "Key":
                keys.append(value)
    _defined_keys.update(keys)
    for key in sorted(set(keys)):
        if keys.count(key) > 1:
            fails.append(f"{rel}: duplicate x:Key {key}")
    for element in tree.iter():
        if element.tag.rsplit("}", 1)[-1] in (
                "ControlTemplate", "DataTemplate"):
            part_names = {
                value
                for node in element.iter()
                for attr, value in node.attrib.items()
                if attr.rsplit("}", 1)[-1] == "Name"}
            for node in element.iter():
                for attr, value in node.attrib.items():
                    if (attr.rsplit("}", 1)[-1] == "TargetName"
                            and value not in part_names):
                        fails.append(
                            f"{rel}: TargetName {value} has no "
                            f"named part in its template")
    text = read(path)
    for ref in sorted(set(re.findall(
            r"\{StaticResource\s+([^}\s]+)", text))):
        if ref.startswith("{"):
            continue
        if ref not in _defined_keys:
            fails.append(
                f"{rel}: StaticResource {ref} is not defined")
    for geom in re.findall(r'Geometry="([^"]+)"', text):
        if re.search(
                r"[^FMLHVCSQTAZfmlhvcsqtaz0-9eE\.\-+,\s]", geom):
            fails.append(
                f"{rel}: geometry outside path alphabet: "
                f"{geom[:60]}")

# Installer wizard and version-resource intent: the .iss must
# name the wizard bitmaps and every VersionInfo field
# verify-exe gates in the produced setup, and the decoded
# BMPs must carry the founded dimensions. Inno embeds wizard
# bitmaps in setup data, not PE resources, so this static
# gate is the only pre-device check on them.
iss = read(os.path.join(root, "packaging/WayOut.iss"))
# Encoding contract, founded on Inno Setup translation rules:
# the .iss carries Persian, Chinese and Russian custom
# messages, so it is UTF-8 with BOM, the marker ISCC uses to
# read it as UTF-8 instead of the system code page. The
# vendored .isl is the opposite road: official translations
# are UTF-8 without BOM, CRLF, LanguageCodePage naming the
# legacy page (1256 for Persian). Either marker flipped
# compiles silently into mojibake wizard text.
with open(os.path.join(root, "packaging/WayOut.iss"), "rb") as _h:
    if not _h.read(3).startswith(b"\xef\xbb\xbf"):
        fails.append(
            "WayOut.iss: missing UTF-8 BOM, custom messages "
            "would compile as mojibake")
for token in ("SetupIconFile=", "UninstallDisplayIcon=",
              'IconFilename: "{app}\\WayOut.exe"',
              "WizardImageFile=", "WizardSmallImageFile=",
              "WizardImageBackColor=", "WizardSmallImageBackColor=",
              "VersionInfoCopyright=", "VersionInfoProductName=",
              "VersionInfoProductVersion=", "VersionInfoTextVersion=",
              "VersionInfoProductTextVersion=",
              "VersionInfoOriginalFileName=", "AppCopyright="):
    if token not in iss:
        fails.append(f"WayOut.iss: {token} missing")
import struct as _struct
for bmp_name, want_w, want_h in (
        ("WizardImage.bmp", 246, 471),
        ("WizardSmallImage.bmp", 147, 147)):
    bmp_path = os.path.join(
        root, "src/WayOut.App/Assets", bmp_name)
    if not os.path.exists(bmp_path):
        fails.append(f"{bmp_name}: not decoded, run decode-icon.py")
        continue
    with open(bmp_path, "rb") as handle:
        head = handle.read(30)
    if len(head) < 30 or head[:2] != b"BM":
        fails.append(f"{bmp_name}: not a BMP")
        continue
    width, height = _struct.unpack_from("<ii", head, 18)
    bpp = _struct.unpack_from("<H", head, 28)[0]
    if (width, abs(height), bpp) != (want_w, want_h, 24):
        fails.append(
            f"{bmp_name}: {width}x{height} {bpp}bpp, "
            f"want {want_w}x{want_h} 24bpp")


# Installer languages: four entries, official Russian and
# Simplified Chinese vendored like Persian (the runner
# compiler lacks ChineseSimplified.isl, proven 2026-12-22),
# all three with pinned hashes, and every custom message in
# all four languages with the same placeholders. A missing
# translation would silently fall back to English chrome
# around a translated wizard, the exact half-localized
# installer this gate exists to refuse.
for token in ('Name: "english"; MessagesFile: "compiler:Default.isl"',
              'Name: "persian"; MessagesFile: "languages\\Farsi.isl"',
              'Name: "chinesesimplified"; MessagesFile: '
              '"languages\\ChineseSimplified.isl"',
              'Name: "russian"; MessagesFile: '
              '"languages\\Russian.isl"',
              "{cm:CreateDesktopShortcut}", "{cm:LaunchWayOut}",
              "CustomMessage('DowngradeRefused')",
              "{cm:StrandedRecovery}", "{cm:KeepData}"):
    if token not in iss:
        fails.append(f"WayOut.iss: {token} missing")
custom = {}
for lang, key, value in re.findall(
        r"^(english|persian|chinesesimplified|russian)"
        r"\.(\w+)=(.*)$", iss, re.M):
    custom.setdefault(key, {})[lang] = value
for key, by_lang in sorted(custom.items()):
    if set(by_lang) != {"english", "persian",
                        "chinesesimplified", "russian"}:
        fails.append(
            f"WayOut.iss: custom message {key} languages "
            f"{sorted(by_lang)}, want all four")
        continue
    want = sorted(re.findall(r"%\d", by_lang["english"]))
    for lang, value in by_lang.items():
        if sorted(re.findall(r"%\d", value)) != want:
            fails.append(
                f"WayOut.iss: custom message {key} {lang} "
                f"placeholders differ from english")
        if "\u2014" in value:
            fails.append(
                f"WayOut.iss: custom message {key} {lang} "
                f"em dash is banned")
if len(custom) != 6:
    fails.append(
        f"WayOut.iss: {len(custom)} custom messages, want 6")
import hashlib as _hashlib
for isl_name, isl_pin, isl_tokens in (
        ("Farsi.isl",
         "7554d5513e72165894f2a4c1db5eb75adf0c53f"
         "16ba0f8ae1147aecc05153fff",
         ("LanguageID=$0429", "LanguageCodePage=1256",
          "RightToLeft=yes", "Peyman Mohammadi")),
        ("ChineseSimplified.isl",
         "e0b0b350e2245f3c5e65586dfe43d574f6e7f06f"
         "2261149aba284954b3fc9a8d",
         ("LanguageID=$0804", "LanguageCodePage=936")),
        ("Russian.isl",
         "0def13d0a979bd3d062ef7ce960264df17f908fb"
         "62af46bb81970e2abee53919",
         ("LanguageID=$0419", "LanguageCodePage=1251",
          "Dmitry Kann"))):
    isl_path = os.path.join(
        root, "packaging/languages", isl_name)
    if not os.path.exists(isl_path):
        fails.append(f"packaging/languages/{isl_name} missing")
        continue
    with open(isl_path, "rb") as handle:
        isl_bytes = handle.read()
    digest = _hashlib.sha256(isl_bytes).hexdigest()
    if digest != isl_pin:
        fails.append(
            f"{isl_name}: sha256 {digest} differs from the "
            f"vendored pin, update the pin deliberately")
    if isl_bytes.startswith(b"\xef\xbb\xbf"):
        fails.append(
            f"{isl_name}: BOM present, official Inno "
            "translations are UTF-8 without BOM")
    if b"\r\n" not in isl_bytes or re.search(
            rb"(?<!\r)\n", isl_bytes):
        fails.append(f"{isl_name}: line breaks are not CRLF")
    isl = isl_bytes.decode("utf-8", errors="replace")
    if "\ufffd" in isl:
        fails.append(f"{isl_name}: replacement character present")
    for token in isl_tokens:
        if token not in isl:
            fails.append(f"{isl_name}: {token} missing")
    keys = re.findall(r"^([A-Za-z]\w*)=", isl, re.M)
    dupes = sorted({k for k in keys if keys.count(k) > 1})
    if dupes:
        fails.append(f"{isl_name}: duplicate keys {dupes}")
    if len(keys) < 290:
        fails.append(
            f"{isl_name}: {len(keys)} message keys, want the "
            f"full 6.5.0+ set")

# Pascal [Code] lexical traps ISCC only finds at packaging
# time, both proven in CI 2026-12-22/23: a brace constant
# inside a brace comment closes the comment at its own
# closing brace and the rest reads as code, and a line
# starting with [ reads as a section header even inside
# [Code]. Tokenize strings and both comment forms so a
# brace inside a string literal stays legal.
_iss_lines = iss.splitlines()
_code_at = next(
    (n for n, line in enumerate(_iss_lines)
     if line.strip() == "[Code]"), None)
if _code_at is None:
    fails.append("WayOut.iss: [Code] section missing")
else:
    _state = "code"
    for _n in range(_code_at + 1, len(_iss_lines)):
        _line = _iss_lines[_n]
        if _state == "code" and _line.lstrip().startswith("["):
            fails.append(
                f"WayOut.iss:{_n + 1}: line starts with [, "
                "ISCC reads it as a section header")
        _j = 0
        while _j < len(_line):
            _c = _line[_j]
            _two = _line[_j:_j + 2]
            if _state == "code":
                if _c == "'":
                    _state = "string"
                elif _c == "{":
                    _state = "brace"
                elif _two == "(*":
                    _state = "paren"
                    _j += 1
                elif _two == "//":
                    break
                elif _c == "}":
                    fails.append(
                        f"WayOut.iss:{_n + 1}: stray closing "
                        "brace in [Code]")
            elif _state == "string":
                if _c == "'":
                    if _two == "''":
                        _j += 1
                    else:
                        _state = "code"
            elif _state == "brace":
                if _c == "}":
                    _state = "code"
                elif _c == "{":
                    fails.append(
                        f"WayOut.iss:{_n + 1}: brace inside a "
                        "brace comment in [Code], its closing "
                        "brace ends the comment early")
            elif _state == "paren" and _two == "*)":
                _state = "code"
                _j += 1
            _j += 1
        if _state == "string":
            fails.append(
                f"WayOut.iss:{_n + 1}: unterminated string "
                "in [Code]")
            _state = "code"
    if _state != "code":
        fails.append(
            f"WayOut.iss: unterminated {_state} comment "
            "in [Code]")

# Workflow source of truth: the live separated trio when
# it stands beside this tree (../.github/workflows/ in the
# WayOut repo, .github/workflows/ when windows/ is the
# repo root), else the proposal copies. Ordinary pushes
# build Android and Windows separately (android.yml,
# windows.yml, each path-filtered); build.yml is the
# release coordinator only, calling the chosen platform
# workflows at one commit and publishing one bot-authored
# release. Gating the proposal while CI runs a drifted
# live trio would prove nothing; gating the live trio
# once it exists is the whole point.
wf_names = ("build.yml", "android.yml", "windows.yml")
wf_dirs = [
    os.path.join(root, "..", ".github", "workflows"),
    os.path.join(root, ".github", "workflows"),
    os.path.join(root, "workflow-proposal"),
]
wf_dir = next(
    (d for d in wf_dirs
     if all(os.path.exists(os.path.join(d, n)) for n in wf_names)),
    wf_dirs[-1])
wf_label = os.path.relpath(wf_dir, root)
wf_texts = {}
for _name in wf_names:
    _path = os.path.join(wf_dir, _name)
    wf_texts[_name] = read(_path) if os.path.exists(_path) else ""
    if not wf_texts[_name]:
        fails.append(f"{wf_label}/{_name}: workflow missing")
wf_text = "\n".join(wf_texts.values())

# .NET SDK pin agreement: pins.env, global.json and the
# workflow setup-dotnet literal must name one version, or a
# human package and CI silently build with different SDKs.
import json as _json
pins = read(os.path.join(root, "scripts/pins.env"))
m = re.search(r'DOTNET_SDK_VERSION="([0-9.]+)"', pins)
if not m:
    fails.append("pins.env: DOTNET_SDK_VERSION missing")
else:
    sdk_pin = m.group(1)
    try:
        gj = _json.loads(read(os.path.join(root, "global.json")))
        if gj.get("sdk", {}).get("version") != sdk_pin:
            fails.append("global.json sdk version != pins.env DOTNET_SDK_VERSION")
        if gj.get("sdk", {}).get("rollForward") != "disable":
            fails.append("global.json rollForward must be disable")
    except Exception as ex:
        fails.append(f"global.json unreadable: {ex}")
    if f'dotnet-version: "{sdk_pin}"' not in wf_text:
        fails.append(
            f"{wf_label}: dotnet-version != pins.env "
            "DOTNET_SDK_VERSION")
# Portrait mainScale contract: the 22 main text blocks carry
# the exact Android base sizes in XAML, the registry applies
# base * scale absolutely, no transform scales the content,
# and FitFooter carries the scale in base and fit key. A
# drift here silently breaks either portrait text or the
# exact tablet landscape shape at scale 1.
main_xaml = read(os.path.join(root, "src/WayOut.App/MainWindow.xaml"))
main_bases = {
    "Wordmark": "32", "Kicker": "12", "StatusText": "14",
    "NextExitText": "14", "ExitText": "16",
    "ExitDetailText": "14", "PercentText": "14",
    "LevelText": "14", "TrafficTitle": "13",
    "SpeedDownSign": "18", "SpeedDownText": "18",
    "SpeedUpSign": "18", "SpeedUpText": "18",
    "TotalTitle": "13", "TotalDownSign": "18",
    "TotalDownText": "18", "TotalUpSign": "18",
    "TotalUpText": "18", "CountryLabelText": "12",
    "CountryValueText": "16", "CountryChevron": "26",
    "FooterText": "12",
}
for name, base in main_bases.items():
    if not re.search(
            rf'x:Name="{name}"[^>]*FontSize="{base}"', main_xaml):
        fails.append(
            f"MainWindow.xaml: {name} base FontSize {base} missing")
for token in ("MainScaleFor", "baseSize * scale",
              "_wordmarkLineHeight * scale",
              "12 * _mainScale", '"|" + _mainScale'):
    if token not in main_cs:
        fails.append(f"MainWindow.xaml.cs: mainScale token {token} missing")
if "ContentGrid.LayoutTransform" in main_cs or \
        "ContentGrid.RenderTransform" in main_cs:
    fails.append("MainWindow.xaml.cs: content transform scale is banned")

# Signing road contract: thumbprint signing from a store
# session, password never on a command line, Inno signed
# uninstaller wired release-only, smoke gate proves it. A
# regression here either leaks the password to the process
# list or ships an unsigned uninstaller in a signed setup.
sign_ps1 = read(os.path.join(root, "scripts/sign-windows.ps1"))
package_ps1 = read(os.path.join(
    root, "scripts/package-windows.ps1"))
for token in ("Import-PfxCertificate", "/sha1 $script:pin /s My",
              "Cert:\\CurrentUser\\My", '"preexisting"',
              '"imported"', "VerifyOnly",
              "WINDOWS_SIGNING_CERT_SHA256"):
    if token not in sign_ps1:
        fails.append(f"sign-windows.ps1: {token} missing")
if re.search(r"signtool[^\n]*/p\s", sign_ps1) or \
        "/p $env:WINDOWS_CERT_PASSWORD" in sign_ps1:
    fails.append("sign-windows.ps1: password on signtool argv")
for token in ("Invoke-SignImport", "Get-InnoSignToolCommand",
              "/DSignUninstaller=1", "/Swayoutsign=",
              "/DSignedUninstallerDir=", "Invoke-VerifySigned",
              '"--signed"'):
    if token not in package_ps1:
        fails.append(f"package-windows.ps1: {token} missing")
for token in ("#ifdef SignUninstaller", "SignTool=wayoutsign",
              "SignedUninstaller=yes",
              "SignedUninstallerDir={#SignedUninstallerDir}",
              "SignToolRetryCount=2"):
    if token not in iss:
        fails.append(f"WayOut.iss: {token} missing")
if "signed by the pinned certificate" not in wf_text:
    fails.append(
        f"{wf_label}: signed uninstaller smoke gate missing")
# Inno two-phase uninstall: first phase exits before the
# temp-copy second phase deletes unins000.exe, so both
# smoke uninstall polls must wait on unins* leftovers or
# the leftover assert races Inno's own self-delete
# (CI run 17, 2026-12-23).
if wf_text.count("Test-UninsLeftovers") < 3:
    fails.append(
        f"{wf_label}: smoke uninstall polls must wait on "
        "Test-UninsLeftovers (definition plus both cycles)")

# Workflow checkout and SDK contracts: every job fetches the
# exact github.sha (a moved ref must not change the tree
# under a run, and coordinator, Android, Windows and publish
# must build one commit), the SDK assert runs dotnet
# --version inside windows/, and the test steps run there
# too so global.json pins the SDK. dotnet test from the repo
# root resolves no global.json and silently uses the runner
# default SDK.
if wf_text.count(
        'git fetch --depth=1 origin "${{ github.sha }}"') != 4:
    fails.append(
        f"{wf_label}: want 4 checkout fetches of github.sha "
        f"(coordinator mode, Android, Windows, publish), "
        f"found {wf_text.count('git fetch --depth=1')}")
if re.search(r"git fetch[^\n]*github\.ref", wf_text):
    fails.append(
        f"{wf_label}: git fetch of github.ref remains, "
        "fetch github.sha")
for token in ("dotnet --version", "DOTNET_SDK_VERSION",
              "working-directory: windows",
              "dotnet test tests/WayOut.Core.Tests",
              "dotnet test tests/WayOut.Windows.Tests",
              "dotnet test tests/WayOut.App.Tests"):
    if token not in wf_text:
        fails.append(f"{wf_label}: {token} missing")
if "dotnet test windows/tests" in wf_text:
    fails.append(
        f"{wf_label}: dotnet test from repo root remains, "
        "tests must run in windows/ for global.json")
if wf_text.count("working-directory: windows") < 4:
    fails.append(
        f"{wf_label}: SDK assert plus three test steps must "
        "each carry working-directory: windows")

# Signing wrong-cert road: the removal must name the
# imported certificate by its own thumbprint, never the
# pinned store path, or a wrong PFX deletes the pinned
# certificate and leaves the wrong one standing.
if 'Cert:\\CurrentUser\\My\\$($imported.Thumbprint)' \
        not in sign_ps1:
    fails.append(
        "sign-windows.ps1: wrong-cert removal does not "
        "remove the imported certificate")

# Installer arch, silent and reparse contracts: unknown
# Arch refuses at compile time, the Arch to
# ArchitecturesAllowed and MinWinVersion mapping is pinned
# here (verify-exe can only read the stamped
# OriginalFilename from the produced setup), silent
# downgrade logs instead of prompting, and the state-tree
# delete refuses reparse points.
for token in ('#error Unknown Arch',
              '#define ArchAllowed "arm64"',
              '#define MinWinVersion "10.0.22000"',
              '#define ArchAllowed "x64os"',
              '#define MinWinVersion "10.0.17763"',
              "ArchitecturesAllowed={#ArchAllowed}",
              "MinVersion={#MinWinVersion}",
              "ShowLanguageDialog=yes",
              "if not WizardSilent then",
              "GetFileAttributesW@kernel32.dll",
              "TreeHasReparsePoint(DataDir, 0)"):
    if token not in iss:
        fails.append(f"WayOut.iss: {token} missing")
# Token presence alone would pass with the two arch
# branches swapped, an arm64-named setup refusing arm64
# machines. Each branch must carry its own defines.
for _branch in (
        r'#if Arch == "win-arm64"\s+'
        r'#define ArchAllowed "arm64"[^#]*'
        r'#define MinWinVersion "10\.0\.22000"',
        r'#elif Arch == "win-x64"\s+'
        r'#define ArchAllowed "x64os"[^#]*'
        r'#define MinWinVersion "10\.0\.17763"'):
    if not re.search(_branch, iss):
        fails.append(
            f"WayOut.iss: arch branch shape missing: {_branch}")
# Manifest elevation contract, both exes: explicit
# asInvoker, never requireAdministrator, long paths and
# the Windows 10 supportedOS id. verify-exe gates the
# produced PE resources; this gates the source manifests
# before a publish spends time proving the same drift.
for _manifest in ("src/WayOut.App/app.manifest",
                  "src/WayOut.Helper/app.manifest"):
    _text = read(os.path.join(root, _manifest))
    for _token in ('level="asInvoker"', 'uiAccess="false"',
                   "longPathAware",
                   "8e0f7a12-bfb3-4fe8-b9a5-48fd50a15a9a"):
        if _token not in _text:
            fails.append(f"{_manifest}: {_token} missing")
    if "requireAdministrator" in _text:
        fails.append(
            f"{_manifest}: requireAdministrator is banned")

# verify-exe bin allowlist and deps gates, proven on
# synthetic packages here so a loosened regex or a dropped
# asset check fails this gate, not a release. The old bin
# prefix test let license.exe ride as license text.
import importlib.util as _ilu
_spec = _ilu.spec_from_file_location(
    "verify_exe", os.path.join(root, "scripts/verify-exe.py"))
_verify = _ilu.module_from_spec(_spec)
_spec.loader.exec_module(_verify)
_bin_ok = {"bin/aether/aether.exe", "bin/xray/p-xray-p.exe",
           "bin/xray/wintun.dll", "bin/xray/LICENSE.txt",
           "bin/aether/README.md", "WayOut.exe",
           # Aether v2.5.4 pinned zip LICENSES folder, whole.
           "bin/aether/LICENSES/THIRD-PARTY-NOTICES.txt",
           "bin/aether/LICENSES/aether-LICENSE.txt",
           "bin/aether/LICENSES/lyrebird-LICENSE.txt",
           "bin/aether/LICENSES/lyrebird-LICENSE-GPL3.txt",
           "bin/aether/LICENSES/lyrebird-THIRD-PARTY-NOTICES.txt",
           "bin/aether/LICENSES/psiphon-tunnel-core-LICENSE.txt",
           "bin/aether/LICENSES/psiphon-tunnel-core-THIRD-PARTY-NOTICES.txt"}
if _verify.check_bin_allowlist(_bin_ok) is not None:
    fails.append("verify-exe: clean bin tree refused")
for _bad in ("bin/xray/license.exe", "bin/aether/readme.dll",
             "bin/evil/LICENSE", "bin/aether/pt/LICENSE",
             "bin/xray/geoip.dat", "bin/aether/extra.exe",
             "bin/aether/LICENSES/evil.exe",
             "bin/aether/LICENSES/THIRD-PARTY-NOTICES.dll",
             "bin/aether/LICENSES/nested/LICENSE.txt",
             "bin/aether/licenses/THIRD-PARTY-NOTICES.txt",
             "bin/xray/LICENSES/THIRD-PARTY-NOTICES.txt",
             "bin/aether/LICENSES/notes.txt"):
    if _verify.check_bin_allowlist(_bin_ok | {_bad}) is None:
        fails.append(f"verify-exe: bin allowlist accepts {_bad}")


def _pe(machine):
    data = bytearray(0x100)
    data[0:2] = b"MZ"
    _struct.pack_into("<I", data, 0x3C, 0x80)
    data[0x80:0x84] = b"PE\0\0"
    _struct.pack_into("<H", data, 0x84, machine)
    return bytes(data)


def _deps_problem(assets, files, arch="win-x64"):
    target = f".NETCoreApp,Version=v10.0/{arch}"
    deps = _json.dumps({
        "runtimeTarget": {"name": target},
        "targets": {target: {"Lib/1.0.0": assets}},
    }).encode()
    store = {"WayOut.deps.json": deps,
             "WayOut.Helper.deps.json": deps}
    store.update(files)
    return _verify.check_deps(
        set(store), lambda name: store[name], arch)


_deps_ok = _deps_problem(
    {"runtime": {"WayOut.dll": {}},
     "native": {"coreclr.dll": {}, "createdump.exe": {}}},
    {"WayOut.dll": _pe(0x14C), "coreclr.dll": _pe(0x8664)})
if _deps_ok is not None:
    fails.append(f"verify-exe: clean deps refused: {_deps_ok}")
if _deps_problem({"runtime": {"Missing.dll": {}}},
                 {}) is None:
    fails.append("verify-exe: deps missing runtime asset accepted")
if _deps_problem({"native": {"coreclr.dll": {}}},
                 {"coreclr.dll": _pe(0xAA64)}) is None:
    fails.append("verify-exe: deps foreign-arch native accepted")
if _deps_problem(
        {"runtimeTargets": {
            "runtimes/win-arm64/native/x.dll":
                {"rid": "win-arm64", "assetType": "native"}}},
        {"runtimes/win-arm64/native/x.dll": _pe(0xAA64)}) is None:
    fails.append("verify-exe: deps foreign rid asset accepted")

# Packaging findings gates, each proven here so a loosened
# road fails this gate, not a release or a user machine:
# CRLF sums, signature status over-acceptance, signed zip
# identity, extra root binaries, portable versus installed
# update selection, core arch precheck, Windows CI serial
# behind Android.
if 'Out-File "$dist/SHA256SUMS.txt"' in package_ps1:
    fails.append(
        "package-windows.ps1: SHA256SUMS via Out-File "
        "writes CRLF and breaks Ubuntu sha256sum -c")
for token in ('($lines -join "`n") + "`n"',
              "[IO.File]::WriteAllText",
              "$expectedAssets",
              "--expect-signed-dir"):
    if token not in package_ps1:
        fails.append(f"package-windows.ps1: {token} missing")
if package_ps1.count("--expect-signed-dir") < 2:
    fails.append(
        "package-windows.ps1: zip identity must gate at "
        "creation and again in the final pass before sums")
for token in ('$sig.Status -ne "Valid"',
              '$sig.Status -ne "NotTrusted"',
              "Signer SHA-256 mismatch"):
    if token not in sign_ps1:
        fails.append(f"sign-windows.ps1: {token} missing")
if '$sig.Status -eq "NotSigned"' in sign_ps1:
    fails.append(
        "sign-windows.ps1: status denylist remains, "
        "allowlist Valid and NotTrusted only")
fetch_sh = read(os.path.join(root, "scripts/fetch-cores.sh"))
if "verify-exe.py --cores-dir cores" not in fetch_sh:
    fails.append(
        "fetch-cores.sh: core arch precheck missing")
_update_cs = read(os.path.join(
    root, "src/WayOut.App/UpdateCheck.cs"))
_verified_cs = read(os.path.join(
    root, "src/WayOut.Windows/VerifiedUpdate.cs"))
for token in ("AssetNameFor", "SetupAssetName",
              "-{arch}-setup.exe"):
    if token not in _verified_cs and token not in _update_cs:
        fails.append(f"update selection: {token} missing")
for token in ("IsPortableInstall()",
              "PickNewer(releases, currentVersion, arch, portable)",
              "Evaluate(", "IsPortableInstall())",
              "UpdateAssetName"):
    if token not in _update_cs:
        fails.append(f"UpdateCheck.cs: {token} missing")
# Separated-build contract (user ruling 2026-12-21):
# ordinary pushes build each platform alone on its own
# paths, so one red run never blocks the other's artifact;
# the coordinator is release-only, calls the chosen
# platform workflows at the same commit, and publish is
# the only job waiting on both. A reusable workflow and
# its caller must never share a concurrency group: the
# first Android-only publish run deadlocked on exactly
# that, so the coordinator group stands apart by name.
_coord = wf_texts["build.yml"]
for token in ("name: Build WayOut",
              "group: wayout-release-coordinator",
              "options: [android, both]",
              "  mode:\n",
              "  android:\n    needs: mode\n"
              "    uses: ./.github/workflows/android.yml",
              "  windows:\n    needs: mode\n"
              "    if: needs.mode.outputs.platforms == 'both'\n"
              "    uses: ./.github/workflows/windows.yml",
              "needs: [mode, android, windows]",
              "needs.android.result == 'success'",
              "needs.windows.result == 'success'",
              "secrets: inherit"):
    if token not in _coord:
        fails.append(
            f"{wf_label}/build.yml: {token.strip()} missing")
if "branches:" in _coord:
    fails.append(
        f"{wf_label}/build.yml: coordinator runs on branch "
        "pushes again, ordinary pushes belong to the "
        "platform workflows")
for _name, _own in (("android.yml", "'app/**'"),
                    ("windows.yml", "'windows/**'")):
    _text = wf_texts[_name]
    for token in ("workflow_call:", "workflow_dispatch:",
                  _own, f"'.github/workflows/{_name}'"):
        if token not in _text:
            fails.append(
                f"{wf_label}/{_name}: {token} missing")
    if "wayout-release-coordinator" in _text:
        fails.append(
            f"{wf_label}/{_name}: shares the coordinator "
            "concurrency group, publish deadlocks")
# The two platform release groups must also stand apart:
# one shared group serializes a both-platform publish
# behind whichever platform starts first, undoing the
# separation the coordinator exists for.
if "'wayout-release-windows'" not in wf_texts["windows.yml"]:
    fails.append(
        f"{wf_label}/windows.yml: release concurrency "
        "group is not wayout-release-windows")
if "'wayout-release'" not in wf_texts["android.yml"]:
    fails.append(
        f"{wf_label}/android.yml: release concurrency "
        "group is not wayout-release")
for token in ("SHA256SUMS.txt carries CRLF",
              "--staging --installed",
              "sha256sum --strict -c",
              "actual_sums",
              "TAG_COMMIT",
              "$sig.Status -ne 'NotTrusted'"):
    if token not in wf_text:
        fails.append(f"{wf_label}: {token.strip()} missing")
if "build-windows:" in wf_text or "needs.build.outputs" in wf_text:
    fails.append(
        f"{wf_label}: monolithic build-windows shape "
        "remains, builds are separated")

# Synthetic verify-exe and seedcheck fixtures.
import tempfile as _tempfile
_root_store = {
    "WayOut.deps.json": _json.dumps({"targets": {"t": {
        "Lib/1.0.0": {"runtime": {"WayOut.dll": {},
                                  "System.Foo.dll": {}}}}}}).encode(),
    "WayOut.Helper.deps.json": _json.dumps(
        {"targets": {"t": {}}}).encode(),
}
_root_names = set(_root_store) | {
    "WayOut.exe", "WayOut.Helper.exe", "coreclr.dll",
    "hostfxr.dll", "System.Foo.dll", "mixed_seed.txt"}
if _verify.check_root_binaries(
        _root_names, lambda n: _root_store[n]) is not None:
    fails.append("verify-exe: clean root refused")
for _bad in ("evil.exe", "planted.dll", "extra.sys",
             "WayOut-Setup.exe",
             # Subfolder and script payloads: the old root
             # only gate looked at neither, so a planted
             # plugins/evil.exe or run.bat shipped clean.
             "plugins/evil.exe",
             "runtimes/win-arm64/native/planted.dll",
             "run.bat", "tools/setup.ps1", "WayOut.dll.config",
             # The Inno uninstaller is installed-only: in a
             # zip or staging tree it is a planted payload.
             "unins000.exe"):
    if _verify.check_root_binaries(
            _root_names | {_bad},
            lambda n: _root_store[n]) is None:
        fails.append(
            f"verify-exe: payload gate accepts {_bad}")
# Installed shape: the same uninstaller stands legitimately
# in a real installed tree, and the smoke gate verifies
# that tree. Refusing it there failed every smoke run;
# accepting it everywhere would bless it in the zip.
if _verify.check_root_binaries(
        _root_names | {"unins000.exe"},
        lambda n: _root_store[n],
        installed=True) is not None:
    fails.append(
        "verify-exe: installed uninstaller refused")
if _verify.check_root_binaries(
        _root_names | {"unins000.exe", "evil.exe"},
        lambda n: _root_store[n],
        installed=True) is None:
    fails.append(
        "verify-exe: installed gate accepts evil.exe")
# Seed floor identity: one config under many remarks is
# one config. The old distinct-line count let a seed of
# remark duplicates pass the 1000 floor with a single
# usable exit behind it.
import seedcheck as _seedcheck
_vless = ("vless://123e4567-e89b-12d3-a456-426614174000"
          "@example.com:443?security=tls")
if _seedcheck.count_parseable(
        _vless + "#first\n" + _vless + "#second\n") != 1:
    fails.append(
        "seedcheck: remark duplicates count as distinct")
if _seedcheck.count_parseable(
        _vless + "#first\n"
        + _vless.replace("example.com", "example.org")
        + "#second\n") != 2:
    fails.append(
        "seedcheck: distinct hosts collapse to one")
with _tempfile.TemporaryDirectory() as _td:
    _signed = {name: _pe(0x8664) + name.encode()
               for name in _verify.FIRST_PARTY_SIGNED}
    for _name, _data in _signed.items():
        with open(os.path.join(_td, _name), "wb") as _h:
            _h.write(_data)
    if _verify.check_signed_identity(
            lambda n: _signed[n], _td) is not None:
        fails.append("verify-exe: identical signed zip refused")
    _swapped = dict(_signed)
    _swapped["WayOut.exe"] = _pe(0x8664) + b"swapped"
    if _verify.check_signed_identity(
            lambda n: _swapped[n], _td) is None:
        fails.append(
            "verify-exe: swapped signed zip file accepted")
    for _rel, _machine in _verify.CORE_ARCH_FILES.items():
        _path = os.path.join(_td, "cores", *_rel.split("/"))
        os.makedirs(os.path.dirname(_path), exist_ok=True)
        with open(_path, "wb") as _h:
            _h.write(_pe(_machine))
    if _verify.check_cores_dir(
            os.path.join(_td, "cores")) is not None:
        fails.append("verify-exe: clean cores refused")
    with open(os.path.join(
            _td, "cores", "xray-arm64", "wintun.dll"),
            "wb") as _h:
        _h.write(_pe(0x8664))
    if _verify.check_cores_dir(
            os.path.join(_td, "cores")) is None:
        fails.append(
            "verify-exe: x64 wintun in arm64 cores accepted")
try:
    _verify.pe_machine(b"MZ" + b"\0" * 10)
    fails.append("verify-exe: truncated PE accepted")
except ValueError:
    pass

# Internals grants, every test seam explicit in the csproj,
# never an assembly attribute in a source file and never
# injected by local tooling. App.Tests uses App internals;
# Core.Tests uses Engine internals; Windows.Tests uses
# Engine and Windows internals. Core has no internals and
# App.Tests uses no Engine or Windows internals, so those
# grants must not appear either: an unused grant widens
# the internal surface for nothing. A missing or extra
# grant fails here, not first on the CI runner.
ivt_expected = {
    "src/WayOut.App/WayOut.App.csproj": {"WayOut.App.Tests"},
    "src/WayOut.Engine/WayOut.Engine.csproj": {
        "WayOut.Core.Tests", "WayOut.Windows.Tests"},
    "src/WayOut.Windows/WayOut.Windows.csproj": {
        "WayOut.Windows.Tests"},
    "src/WayOut.Core/WayOut.Core.csproj": set(),
    "src/WayOut.Helper/WayOut.Helper.csproj": set(),
}
for rel, want in sorted(ivt_expected.items()):
    got = set(re.findall(
        r'InternalsVisibleTo Include="([^"]+)"',
        read(os.path.join(root, rel))))
    if got != want:
        fails.append(
            f"{rel}: InternalsVisibleTo grants "
            f"{sorted(got)}, want {sorted(want)}")
if "InternalsVisibleTo(" in all_cs:
    fails.append(
        "src: InternalsVisibleTo assembly attribute remains, "
        "grants belong in the csproj")

# Transient feedback arms its expiry timer at every setter
# outside Render, and palette-sensitive render caches carry
# the palette hash, so a system theme change or an idle
# window never leaves stale colors or a stale Copied note.
_main = read(os.path.join(
    root, "src/WayOut.App/MainWindow.xaml.cs"))
if _main.count("ArmTransientTimer();") < 11:
    fails.append(
        "MainWindow: transient setter without timer arm")
for _token in ("cache.Palette == _app.Palette.GetHashCode()",
               "_app.Palette.GetHashCode(),\n            _updateChecking",
               "_speedProvider == provider",
               "_speedSizeIndex == index",
               "Clipboard.GetText().Trim()"):
    if _token not in _main:
        fails.append(f"MainWindow: {_token} missing")

# Local proxy sharing off by default (2026-12-21): the
# settings default is explicit false, the disabled share
# panel stands enable-option first with QR, address and copy
# collapsed, and the guest bind poll plus its address-event
# arm run only while sharing is on, so a disabled guest
# spends no listener and no watcher wake.
_settings = read(os.path.join(
    root, "src/WayOut.App/Settings.cs"))
if "public bool LanOn { get; set; } = false;" not in _settings:
    fails.append("Settings: LanOn default is not explicit false")
_share_xaml = read(os.path.join(
    root, "src/WayOut.App/MainWindow.xaml"))
if not (0 <= _share_xaml.find('x:Name="ShareEnableButton"')
        < _share_xaml.find('x:Name="ShareGuideCard"')):
    fails.append(
        "SharePanel: enable option is not first in the panel")
for _token in (
        "ShareEnableButton.Visibility = state.LanOn",
        "LanText.Visibility = sharing",
        "ShareUriText.Visibility = LanText.Visibility",
        "ShareCopyButton.Visibility = LanText.Visibility",
        "await _app.Controller.SetLanAsync(true,"):
    if _token not in _main:
        fails.append(f"SharePanel: {_token} missing")
_watcher = read(os.path.join(
    root, "src/WayOut.App/AppController.Watcher.cs"))
if "if (_settings.LanOn\n            && (_guestBindCheckPending" \
        not in _watcher:
    fails.append(
        "Watcher: guest bind poll is not gated on LanOn")
_controller = read(os.path.join(
    root, "src/WayOut.App/AppController.cs"))
if "if (_settings.LanOn) _guestBindCheckPending = true;" \
        not in _controller:
    fails.append(
        "AppController: address event arms the guest check "
        "while sharing is off")

# Donation card (2026-12-21): visible card under the first
# About card and above Project and Updates, old hidden row
# and its URL road gone, Arman's four checksum-verified
# entries exact, glow gated on About visibility, window
# state and reduced motion, dialogue floating above About
# in z-order.
_donation_xaml = read(os.path.join(
    root, "src/WayOut.App/MainWindow.xaml"))
if not (0 <= _donation_xaml.find('x:Name="AboutExplainCard"')
        < _donation_xaml.find('x:Name="AboutDonationCard"')
        < _donation_xaml.find('x:Name="AboutProjectCard"')):
    fails.append(
        "AboutPanel: donation card is not between the "
        "explanation and project cards")
if not (0 <= _donation_xaml.find('x:Name="DialoguePanel"')
        < _donation_xaml.find('x:Name="DonationPanel"')
        < _donation_xaml.find('x:Name="UpdatePanel"')):
    fails.append(
        "DonationPanel: not floating above About in z-order")
for _gone in ("AboutDonationButton", "SafeDonationUrl",
              "DonationUrl"):
    if _gone in _main or _gone in _donation_xaml:
        fails.append(f"Donation: old hidden road {_gone} remains")
_donations = read(os.path.join(
    root, "src/WayOut.App/Donations.cs"))
for _entry in (
        '"USDT", "TRC20",\n'
        '                "TM1af8sE86r61wqwpuicD46EK622FWDnut"',
        '"USDT", "BEP20",\n'
        '                "0xfbd156D521455C7438BB13112dDaEF7dD172a3e2"',
        '"TON (GRAM)", "TON",\n'
        '                "UQDZaSqKVzSfV3LRy6zYwKjyaM02jKxVDFkvqFw-p4KH7Bp5"'):
    if _entry not in _donations:
        fails.append(
            "Donations: supplied entry missing or altered: "
            + _entry.splitlines()[0])
if "http" in _donations:
    fails.append("Donations: invented link in the entries file")
for _token in ("Donations.ShouldAnimate(",
               "WindowState == WindowState.Minimized",
               "ReducedMotion",
               "TimeSpan.FromMilliseconds(50)",
               "Donations.ValidEntries()",
               "Check the network before sending. ",
               "WayOut is free and independent, made by one developer. Keeping it alive takes a lot of time and effort. If it helped you, please consider a donation.",
               "Donations.CopyText(entry)"):
    if _token not in _main:
        fails.append(f"Donation: {_token} missing")
# No QR codes in the donation dialogue (user order
# 2026-12-21), message first, network caution last, after
# the entry list.
for _gone in ("Donations.QrPayload",
              "QR code for the donation address",
              "_donationQrGeneration"):
    if _gone in _main or _gone in _donations:
        fails.append(f"Donation: QR road {_gone} remains")
if not (0 <= _main.find("WayOut is free and independent, made")
        < _main.find("DonationEntryCard(entries[i], i, blockTop)")
        < _main.find("Check the network before sending. ")):
    fails.append(
        "Donation: message, entries, caution order broken")

# Announcement dismiss delay and glow (2026-12-21): the
# generic field parses whole inside its cap with the camel
# alias, every dismissal road asks the one gate, Got it
# stands disabled under the countdown, the timers stop on
# close, and the donation flow washes behind the words only
# while the announcement is on screen.
_announcements = read(os.path.join(
    root, "src/WayOut.App/Announcements.cs"))
for _token in ('"dismiss_delay_seconds", "dismissDelaySeconds"',
               "MaxDismissDelaySeconds = 60",
               "DismissRemainingSeconds",
               "ShouldAnimateGlow",
               "GlowWashOpacity = 0.25"):
    if _token not in _announcements:
        fails.append(f"Announcements: {_token} missing")
for _token in ("announcement.DismissDelaySeconds",
               "DialogueDismissHeld",
               "DialogueCloseButton.IsEnabled = !held",
               "DialogueLinkButton.IsEnabled = !held",
               "_dialogueCountdownTimer.Stop()",
               "Announcements.ShouldAnimateGlow(",
               "SystemParameters.HighContrast",
               "_announcementGlowTimer.Stop()"):
    if _token not in _main:
        fails.append(f"Announcement dialogue: {_token} missing")
if not (0 <= _donation_xaml.find('x:Name="DialogueGlowSurface"')
        < _donation_xaml.find('x:Name="DialogueTitle"')):
    fails.append(
        "DialoguePanel: glow wash is not behind the words")

# Donation action announcement (2026-12-21): generic action
# field, Support beside the held Not now, scrim and Esc no
# bypass, persisted queue offered before power on the
# previous sessions' count, support flow holding the power
# gate until the donation modal closes.
for _token in ('"action"', "AnnouncementAction.Donation",
               "cached_announcements"):
    if _token not in _announcements:
        fails.append(f"Announcements: {_token} missing")
for _token in ('L10n.T("Support")', 'L10n.T("Not now")',
               "OpenSupportFlow", "OnDialogueScrim",
               "SyncPowerBlock", "_supportFlowOpen"):
    if _token not in _main:
        fails.append(f"Announcement dialogue: {_token} missing")
_app = read(os.path.join(root, "src/WayOut.App/App.xaml.cs"))
for _token in ("ShowLaunchAnnouncementOr",
               "Controller.LaunchAnnouncement()"):
    if _token not in _app:
        fails.append(f"Launch order: {_token} missing")
_state = read(os.path.join(root, "src/WayOut.App/AppState.cs"))
if "PowerBlocked" not in _state:
    fails.append("AppIntents: power block gate missing")

if fails:
    print("check-windows-static FAILED:")
    for fail in fails:
        print(" -", fail)
    sys.exit(1)
print(f"check-windows-static ok: {len(xaml_files)} XAML, "
      f"{len(cs_files)} C# files")
