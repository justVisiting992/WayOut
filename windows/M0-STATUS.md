# M0 status, 2026-12-20

Done locally: structure per plan section 2; brain-constants.json diffed
clean against Android source by scripts/check-constants.py; pins.env with
Aether v2.5.2 Windows x64 hashed from downloaded bytes; fetch-cores.sh
with Android seed guards; shared scenario list plus C# test skeleton
(brain tests before brain code, red until M1 by design); Persian WPF
spike source (shaping, RTL toggle, Vazirmatn, 2.6s heartbeat);
PattN copy/adapt/reject record.

Honest limits: no dotnet on the Linux sandbox, WPF cannot compile or run
here, spike screenshot gate is blocked on a real Windows device. No
Windows arm64 Aether asset exists upstream at v2.5.2; PattN's founded
road ships the x64 core for windows-arm64, which Windows 11 on ARM runs,
so arm64 is a device-proof question, not a dead end. Xray pin filled
2026-12-20 from PattN source: patterniha/Xray-core v26.12.15 (same core
version as Android), hash from downloaded bytes cross-checked against
the release .dgst; the zip carries xray.exe, wintun.dll and geo data.
Decision 2026-12-20: same repo, same release. Windows lands inside
justVisiting992/WayOut under windows/, no new repo, and every version
release carries Android APKs and Windows assets together. The two
Vazirmatn TTFs ride the founded Android road: base64 chunks already in
app/font/, decoded at build time by scripts/decode-fonts.py with SHA-256
verification, hashes in assets/fonts/README.md.
