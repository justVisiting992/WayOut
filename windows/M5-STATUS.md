# M5 status, 2026-12-20

Packaging and release road written under windows/ in the WayOut
repo. Same repo, same release ruling binding: one version release
carries Android APKs and Windows assets together, bot-authored.
Subscription list only, no Psiphon.

Portable zip per arch with portable.txt marker (state in .\data),
per-user Inno Setup installer for x64 preserving config, learned
memory, cache and WARP identity by construction (state outside
the install folder), uninstall asks with keep as default, identity
never deleted without explicit say. PattN disabled WiX rejected.

Verified update with rollback: SHA-256 from release SHA256SUMS
verified before staging, stage beside install, swap, previous
kept until new build proves itself, rollback restores exactly,
foreign-arch asset never offered. PattN in-place road rejected,
ArtCraft discipline copied. Tests written for asset naming, sums
parsing, stage table, bad-hash deletion.

Signing: Authenticode on exe, helper and installer from CI
secrets only, timestamped, signature verified after signing,
release without secrets fails on purpose. Certificate choice
(OV, EV, Azure Trusted Signing) is the user decision with real
prices before first public release; no unsigned asset ships.
SmartScreen first-run step documented in both READMEs (More info,
Run anyway, official page only, sums beside every asset).

READMEs: English and پارسی, Persian RTL checked by construction
(dir rtl wrapper, پارسی not فارسی, English jargon in English
script, no em dash). Bilingual release notes template at
docs/releases/TEMPLATE.md; real notes stay at repo root
docs/releases/<version>.md, one file both languages.

CI: whole modified workflow prepared at
workflow-proposal/build.yml for his hand paste, NOT live.
Workflow files cannot be pushed through the connector. It adds a
path-filtered build-windows job and same-release publishing of
both arch zips, x64 setup and SHA256SUMS. Plain warning in the
file and HAND-PASTE.md: after paste, version runs fail until
signing secrets exist, so paste timing follows the certificate
decision.

Verified here: verify-exe.py mirror-tested on a synthetic zip
(seed floor, cores, PE arch, wrong-arch rejected), workflow YAML
parses, em dash check clean. Not compiled, no dotnet or Inno in
the sandbox, nothing called working.

Gate proof owed on a real Windows device: clean-machine install,
upgrade with identity and memory intact, forced update rollback
recovered, SmartScreen first-run path, portable state beside exe,
uninstall keep-data and remove-data, signed assets verified.
