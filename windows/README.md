# WayOut for Windows

Windows road of WayOut: Aether chained by checked-first exit configs
from our own subscription list, seamless connection first, Persian
and English, native WPF. Same repo, same release: every version
release is meant to carry the Android APKs and the Windows assets
together, built and published by GitHub Actions.

## Status, plainly

Windows is not released yet. No Windows asset exists in the
releases today, and nothing here is called working until it runs
on a real Windows machine on a real Iranian road: first connect,
TUN with kill switch, system proxy restore, LAN sharing, tray,
Persian layout and the 12 MB upload proof are all device gates
still owed. The signing certificate decision (OV, EV or Azure
Trusted Signing) is also still open, and the release road refuses
to ship an unsigned Windows asset, so Windows joins a release only
after that decision and the device proof.

## Download

When a Windows asset ships, it will be on the
[releases page](https://github.com/justVisiting992/WayOut/releases):

- `WayOut-<version>-win-x64-setup.exe`: per-user installer, no admin
  needed for the app itself. Upgrades keep your settings, learned
  memory and saved connection identity.
- `WayOut-<version>-win-x64.zip` / `-win-arm64.zip`: portable.
  Extract and run; state stays in a `data` folder beside the exe.
- `SHA256SUMS.txt`: SHA-256 of every asset. Compare your download
  against it before running anything.

The in-app update check talks only to GitHub, rides the tunnel
while connected, and shows the bilingual release notes. It opens
the release page for the download; it does not install anything
itself yet.

## First run and SmartScreen

Release builds are signed with one publisher identity, kept forever
so reputation accrues. Until that reputation builds, Windows
SmartScreen may warn on first run because the publisher is new.
That warning is expected, not a sign of a bad file:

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
- win-arm64 ships the x64 Aether and Xray cores, which Windows 11
  on ARM runs. That is stated plainly in the release notes until a
  real arm64 device proves it.
- The exe icon is a ring mark for now. The exact lion-and-sun asset
  is not in the Windows tree yet.

License AGPL-3.0. Plan: WINDOWS-EXECUTION-PLAN.md.
