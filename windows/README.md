# WayOut for Windows

Windows road of WayOut: Aether chained by checked-first exit configs
from our own subscription list, seamless connection first, Persian
and English, native WPF. Same repo, same release: every version
release carries the Android APKs and the Windows assets together,
built and published by GitHub Actions.

## Download

From the [releases page](https://github.com/justVisiting992/WayOut/releases):

- `WayOut-<version>-win-x64-setup.exe`: per-user installer, no admin
  needed for the app itself. Upgrades keep your settings, learned
  memory and saved connection identity.
- `WayOut-<version>-win-x64.zip` / `-win-arm64.zip`: portable.
  Extract and run; state stays in a `data` folder beside the exe.
- `SHA256SUMS.txt`: SHA-256 of every asset. The in-app updater
  verifies the download against it before staging anything, and a
  failed update leaves the old version running.

## First run and SmartScreen

WayOut is signed with one publisher identity, kept forever so
reputation accrues. Until that reputation builds, Windows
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
- Uninstall asks whether to keep your data. Keeping it is the
  default and the safe choice; your saved identity is never deleted
  without your explicit say.
- win-arm64 ships the x64 Aether core, which Windows 11 on ARM
  runs. It is stated plainly in the release notes until a real
  arm64 device proves it.

License AGPL-3.0. Plan: WINDOWS-EXECUTION-PLAN.md.
