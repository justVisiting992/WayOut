# WayOut for Windows

Windows road of WayOut: Aether chained by checked-first exit configs
from our own subscription list, seamless connection first, Persian, English, Simplified Chinese
and Russian, native WPF. Same repo, same release: every version
release is meant to carry the Android APKs and the Windows assets
together, built and published by GitHub Actions.

## Status, plainly

Windows is not released yet. No Windows asset exists in the
releases today, and nothing here is called working until it runs
on a real Windows machine on a real Iranian road: first connect,
TUN with kill switch, system proxy restore, LAN sharing, tray,
Persian layout and the 12 MB upload proof are all device gates
still owed. Signing is decided: self-signed like the Android APK,
our own WayOut certificate, no certificate authority. The release
road refuses to ship an unsigned Windows asset, so Windows joins a
release after the device proof.

## Download

When a Windows asset ships, it will be on the
[releases page](https://github.com/justVisiting992/WayOut/releases):

- `WayOut-<version>-win-x64-setup.exe` / `-win-arm64-setup.exe`:
  per-user installer for your architecture, no admin
  needed for the app itself. Upgrades keep your settings, learned
  memory and saved connection identity.
- `WayOut-<version>-win-x64.zip` / `-win-arm64.zip`: portable.
  Extract and run; state stays in a `data` folder beside the exe.
- Nothing extra to install: each package is self-contained and
  carries its own runtime, one copy shared by the app and its
  helper. Download only your architecture.
- `SHA256SUMS.txt`: SHA-256 of every asset. Compare your download
  against it before running anything.

The in-app update check talks only to GitHub, rides the tunnel
while connected, and shows the bilingual release notes. It opens
the release page for the download; it does not install anything
itself yet.

## First run and SmartScreen

Release builds are signed with our own self-signed WayOut
certificate, the same road as the Android APK: no certificate
authority vouches for us, by choice. Windows SmartScreen will
therefore warn on first run and may call the publisher unknown.
That warning is expected, not a sign of a bad file. The signing
certificate SHA-256 fingerprint is pinned here and in
`scripts/pins.env`, so you can check the signer yourself:

`25:D0:12:08:99:E7:CD:76:35:96:40:B2:8B:96:D3:18:A7:06:B7:41:0C:49:B3:37:19:42:2A:E1:FC:9E:AA:DA`

1. Check the file name matches the release asset and, if you want
   certainty, compare its SHA-256 with `SHA256SUMS.txt`.
2. In the SmartScreen window, click **More info**.
3. Click **Run anyway**.

Only ever do this for a file downloaded from the official releases
page above.

## Notes

- TUN mode asks for admin once, through a small helper; declining
  keeps the app working in system-proxy and SOCKS mode.
- LAN sharing is authenticated by default. The bind address,
  username and password are shown in the app; turning the password
  off is an explicit choice with a plain warning.
- Uninstall asks whether to keep your data. Keeping it is the
  default and the safe choice; your saved identity is never deleted
  without your explicit say.
- win-arm64 ships a native arm64 Xray core with its native arm64
  Wintun driver, so TUN is native there. Only the Aether entry
  core is the x64 build, which Windows 11 on ARM runs emulated.
  That is stated plainly in the release notes until a real arm64
  device proves it.
- Upgrading or uninstalling while WayOut runs: Setup asks you to
  close WayOut first and never force-closes it. Quit from the
  tray so TUN, the kill switch and the system proxy come down
  cleanly, then continue. Your settings and saved identity are
  kept either way.
- The exe, installer, shortcut and tray carry the designed
  WayOut bird icon; the package gate hashes the icon resources
  inside every shipped exe against the designed artwork.

License AGPL-3.0. Plan: WINDOWS-EXECUTION-PLAN.md.
