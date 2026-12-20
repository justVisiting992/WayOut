# WayOut Windows: execution plan, ready to cook

Prepared overnight 2026-12-20. Road A confirmed by the user 2026-12-20.
Decision 2026-12-20: Windows lives inside the existing WayOut repo under
windows/, no new repo, and ALL versions land in the SAME GitHub release:
one version release carries the Android APKs and the Windows assets
together, bot-authored, notes bilingual in one file. CI uses path filters
so Android pushes do not build Windows and the other way around.
Goal in the user's words: a working exe without users' complaints. Fast,
responsive, light, steadfast, native interface compatibility. Seamless
connection is the whole point, exactly as on Android: every background process
subordinate to live traffic, friendly with Iran's internet.

Evidence base, all read before this plan was written: PattN
(patterniha/PattN, branch my-releases, commit 64f9d38, v2rayN fork, C#/.NET
10) machinery read file by file on 2026-12-19; ArtCraft (storytold org,
craft-launcher 0.21.1 as the native utility reference, egui artcraft-native)
for shell, tray and packaging discipline; WayOut Android v0.9.18-beta brain,
constants and log evidence; Patt channel archive through post 274
(SNI-Spoofing for Windows coming soon, no code yet, no entry change founded).

## 1. Stack decision

**Road A: C#/.NET, PattN machinery extracted file by file, new WPF
interface, WayOut brain ported to C# behind shared spec tests. Avalonia head
later for Linux.**

Why A wins for a no-complaints exe:

- The Windows plumbing that strands machines when invented (TUN routes, WFP
  rules, WinINET proxy, RAS entries, Job Objects, elevation, tray, autostart)
  already exists, founded and battle-used, in PattN's C#. Copying it is the
  golden rule. Translating it through JNA (Road B, Kotlin Compose Desktop)
  means re-deriving every registry and WFP edge case on users' machines.
- WPF Persian is proven: shaping, bidi, mirrored layout, Vazirmatn, text
  selection and cursor behavior are native and mature. ArtCraft's egui has
  15 languages and no Persian, no RTL shipped; Road C (Rust egui) puts an
  unproven shaping gate in front of the whole release.
- Road A's known risk is logic drift between the Kotlin brain and the C#
  port. That risk is testable: one shared constants file, one shared
  scenario test suite with identical inputs and expected verdicts, run in
  both repos' CI. Drift becomes a red test, not a user complaint.
- .NET single-file self-contained publish gives one exe users can run
  without installing a runtime. Trimming plus ReadyToRun keeps it light and
  fast to start. WPF hardware rendering keeps animation at display refresh
  with near-zero CPU when idle.

Road B stays honorable if one-brain-forever ever outweighs plumbing risk;
it is not the road to a complaint-free first exe. Road C is rejected for
this release. The decision was held by the user on 2026-12-19; this plan
assumes he confirms Road A in the morning. If he picks B, sections 3, 5
and 6 change, the rest stands.

## 2. Repo and structure

Inside `justVisiting992/WayOut` under `windows/`, AGPL-3.0 (PattN is GPL-3.0;
combined conveyed work under AGPL whole is permitted, with notices,
modified-file marks, complete source and build scripts; Aether and Xray run
as separate processes, aggregation, each under its own license).

```
windows/
  src/
    WayOut.Core/        brain: pool, selection, watcher, ghost, memory,
                        cluster guard, cleanness, narration. No Windows API.
    WayOut.Engine/      process supervision: Aether, Xray, chain config gen,
                        delay testing, list fetch and seed.
    WayOut.Windows/     TUN, WFP, system proxy, terminal proxy, tray,
                        autostart, elevation helper client, LAN sharing.
    WayOut.App/         WPF interface, landscape layout, themes, L10n.
    WayOut.Helper/      small elevated helper: TUN/WFP/proxy operations only,
                        named-pipe IPC, no UI, no network.
  tests/
    WayOut.Core.Tests/  shared scenario suite, mirrors Android tests.
    WayOut.Engine.Tests/
  cores/                pinned core manifest, fetched at build, never in git.
  assets/               seed list snapshot slot, fonts, icons, geo data.
  scripts/              fetch-cores, verify-exe, check-version, pins.env.
  docs/releases/        bilingual notes, same road as Android.
  .github/workflows/    build, test, publish both arch assets, bot-authored.
```

State lives per-user, resolved before any elevation:
`%LOCALAPPDATA%\WayOut\` for config, learned memory, cache list, logs;
WARP identity under the same tree, never under the install folder and never
under an admin profile. Portable mode: a `portable.txt` marker beside the
exe switches state to `.\data\`, ArtCraft's portable-marker discipline.

## 3. PattN: copy, adapt, reject

Copy (founded, take as-is with attribution and modified-file marks):

- Aether spawn discipline: `bin/aether/aether.exe`, working directory under
  user state, ArgumentList with no shell, stdin closed, UTF-8 ANSI-stripped
  log capture, `NO_COLOR=1`, scrubbed environment with explicit identity
  paths, bounded whole-tree kill.
- Fail-closed connection order: missing Aether aborts without touching
  running cores; stop Aether, then Xray, then pre-core; Xray starts first,
  waits for the secondary inbound up to 5 seconds, then Aether spawns;
  either core dying stops both. No half-chain state ever serves traffic.
- Chain shape: Aether outbound SOCKS 127.0.0.1:10819; Aether egress into a
  secondary mixed inbound on listen port +3 (default 10822); routing rule
  at position 0 sends secondary-socks to exit-node ahead of every other
  rule; `--upstream socks5://127.0.0.1:10822` appended unless the profile
  names its own upstream. Exit-node is a named profile chain or freedom;
  a missing, duplicate or unusable named exit refuses the config rather
  than exiting direct through WARP. Exit configs are never dialed direct,
  same axiom as Android.
- Identity under user state, never under `bin/aether` because the updater
  empties it. Renewal stages and verifies new keys before moving over the
  live identity. Saved WARP identity is precious; no flow ever suggests
  clearing it.
- Job Object kill-on-close for core processes, with the race fixed:
  create suspended, assign to job, resume; assignment failure is a start
  failure, named plainly.
- `p-xray-p.exe` discipline: the running Xray is a byte-identical copy,
  SHA-256 checked, update refused while in use, cannot-equal means do not
  run.
- Delay-test subprocess shape. Selection semantics stay WayOut's.
- Xray native TUN sample: name `xray_tun`, MTU 9000 fresh, gateway
  172.18.0.1/30 plus IPv6, auto routes 0.0.0.0/0 and ::/0, sniffing copied,
  StrictRoute WFP block for leak, DNS and misconfig. IPv6 fail-closed
  intent copied exactly.
- Test, scan and key Xrays bind the physical uplink interface so they never
  detour through the session TUN.

Adapt (mechanism founded, WayOut semantics on top):

- System proxy: PattN writes WinINET only, modes ForcedClear, ForcedChange,
  Unchanged, Pac, mixed port plus LAN and RAS entries, no WinHTTP, registry
  fallback incomplete, and no snapshot of prior settings. WayOut adaptation:
  snapshot the full prior WinINET and RAS state before first write, restore
  it exactly on disconnect, on crash recovery and on uninstall; write
  WinHTTP too only behind an explicit user toggle with its own snapshot.
- Terminal proxy: PattN is clipboard only, copy `set` and PowerShell
  `$env:` lines. WayOut keeps per-shell copy (cmd, PowerShell, Git Bash,
  WSL note) and adds an optional user-environment toggle with snapshot,
  restore, `no_proxy` covering localhost and LAN, and a plain warning that
  already-open terminals keep the old value.
- Elevation: PattN elevates the whole GUI; TUN relaunch intent is not
  carried, UAC decline still exits, a different admin account splits proxy,
  autostart and config hive. WayOut adaptation: GUI always runs as the
  user; a small helper process elevates only for TUN, WFP and machine-wide
  proxy writes, over a named pipe with a strict operation whitelist. UAC
  decline leaves the app alive in SOCKS and system-proxy mode with honest
  narration, never a dead exit.
- LAN sharing: PattN's AllowLAN can make the main inbound 0.0.0.0
  unauthenticated even when credentials are set. WayOut shows bind address
  and auth state in the UI at all times; LAN on without credentials needs
  an explicit user ruling in the toggle itself, default authenticated.
- Tray and autostart: PattN tray encodes proxy mode only, duplicate launch
  paths possible. WayOut tray encodes connection state first (disconnected,
  connecting, connected, jammed, error), single-instance mutex with
  second-launch focusing the window, one autostart road (Task Scheduler
  per-user, delayed start, no duplicate Run-key entry).
- Self-update: PattN extracts in place, no rollback, no integrity check.
  WayOut copies ArtCraft instead: format-aware verified update, SHA-256
  from the release, stage beside the install, swap, keep the previous
  version until the new one starts and proves itself, then clean up.

Reject (do not copy):

- PattN defaults WireGuard, h3-only, balanced-only, chrome fingerprint.
  WayOut spawn contract stands: MASQUE, balanced, `--ip both`, explicit
  SNI order, equal h2/h3 testing, Patt's five fingerprints, learned second
  on known MCI, never `--fragment` on IR-MCI, never chrome on IR-MCI.
- Profile-centric model: no automatic pool, no checked-first selection, no
  serving plus spares, no watcher, no learned rotation, no cluster guard,
  no cleanness. The brain is WayOut's, ported, not PattN's.
- Legacy sing-box TUN, Clash/mihomo wholesale TUN, settings fog. One TUN
  road: Xray native TUN. One settings surface, WayOut-shaped.
- Floating latest cores, unchecksummed downloads, the disabled WiX script
  (wrong cores, no Aether, deletes config and WARP identity).
- Handshake-via plus appended upstream (PattN issue 57): WayOut does not
  use handshake-via; the upstream road still needs device proof on Windows
  before it is called working.

## 4. The brain port: spec, constants, tests

The brain is the Android brain, behavior-identical. One shared constants
file (`brain-constants.json`) is the single source for both repos; CI fails
if either side's compiled constants differ from it.

Constants carried verbatim:

- Entry spawn order: binary, `--bind 127.0.0.1:10819`, `--protocol masque`,
  `--scan balanced`, `--ip both`, `--masque-sni <one name>`, h2 adds `--h2`,
  h3 drops it and adds `--opener stun` after the fingerprint, fingerprint
  args, optional `--peer <remembered endpoint>`, `--quick-reconnect`,
  `--log-level info`. Never `--fragment` on IR-MCI. SNI always explicit,
  never auto; `www.cloudflare.com` is blocked as MASQUE SNI since
  2026-12-07 and never appears.
- SNI order: chatgpt.com, grok.com, www.chess.com, www.chatgpt.com,
  chat.openai.com, ws.chatgpt.com, android.chat.openai.com, chess.com.
  Known MCI h2 leads grok.com, learned second; MCI h3 leads www.chess.com,
  learned second. SNI guidance is per firewall base (MCI or Irancell), not
  per provider name. h2 and h3 test equally, no priority; carriers
  alternate identical budgets; a condemned road flips first; RX-proven
  carrier leads as evidence.
- Fingerprints exactly Patt's five: firefox, chrome-120, go, semi-python,
  chrome. Learned first. IR-MCI never chrome.
- Budgets from device logs: proven peer 20s per carrier, silent scan cut
  12s, no-evidence 45s, positive-evidence lead cap 60s, deep pass 120s,
  whole start 600s ceiling across all attempts, not per carrier.
- Checked-first selection: entry up, list, random candidates, real-delay
  batch behind Aether, first answering serves immediately, batch cancelled.
  Width 15 proven good on device, 8 poor. Serving plus 4 spares prefilled
  before serving. No probing beside live serving. Pin negates watcher.
  Country proof before serving; mismatch rejects. Pools Auto, Country,
  Saved, Subscription. Country list omits under 10 configs, a selected
  country below 10 stays visible.
- Watcher: Mullvad TunnelMonitor constants unchanged. Heartbeat suspended
  under received flow; the gentler 2.6s heartbeat approved on device is
  untouchable. Real delay via gstatic/google 204, 2 attempts, 12s.
- Learned memory: per hashed network identity, carrier-separated h2/h3
  winners, fingerprint, SNI, up to four proven peers newest first,
  last-proven carrier. A winner commits only after 4096 received bytes
  cross the serving chain. Greeting alone learns nothing. Failure never
  deletes memory. Pruning only past 32 remembered networks.
- Cluster guard: a round testing at least 5 distinct configs, proving zero,
  all failing, brands nobody dead. One success or a country rejection
  brands failures as before. Under 5 and cancel unchanged.
- Ghost escape: combination carrier plus SNI plus fingerprint plus peer
  condemned only on three legs together, at least 5 zero-proved, entry
  witness failing every host, then sequential outside witness 1.1.1.1,
  8.8.8.8, 9.9.9.9 answering, one at a time, stop at first success.
  Outside dead or unknown means wait, never condemn. Escape monotonic:
  peer, endpoint-less scan, other carrier, next SNI, next fingerprint.
  Selection escapes at most 6 rounds inside the 240s reload budget;
  handover and recovery at most 3 inside existing watchdogs. Two separate
  ghost incidents demote the pinned lead, memory never deleted, RX-proven
  success clears the record. Narration names the layer: entry road not
  carrying data, road to Cloudflare jammed, outside network dead.
- List: cache-first. Under 12 hours serves with no download; older stale
  cache serves the connect with background refresh; no cache tries a
  bounded download first, then the built-in seed list shipped in the exe,
  fetched fresh at build time with the same guards as Android (at least
  1000 parseable configs, size cap, build fails loudly rather than shipping
  seedless). Seed never overwrites a fresher cache, never written to the
  cache file. Usable-list floor 1000 distinct parseable configs for cache,
  seed and download acceptance alike.
- Speed test: Bettbox-adapted Light 12 MiB down, 6 MiB up, explicit
  20/50/100/500 MB down with half up, exact caps, animated two-curve DONE
  gauge. Handshake and ping prove nothing under the upload limit; a real
  check is at least 12 MB upload near no-VPN speed.

Shared scenario tests, identical on both platforms: ghost three-leg verdicts
including UNKNOWN deferring; cluster guard boundaries at 4, 5 and one
success; memory commit only past 4096 bytes; demotion after two incidents
and clearing on RX proof; SNI and fingerprint rotation order per carrier
and known-MCI rules; seed precedence against fresh, stale, torn and
one-config caches; country under-10 with selected exception; watcher
stall, recovery and handover classification; narration strings per layer
in both languages. Android log shapes from December (ghost at 01:25 and
17:01 MCI, fresh-install list death, bridge false verdict) replay as
fixtures. A behavior change lands in constants plus tests first, then both
implementations, or it does not land.

## 5. Chain, TUN, kill switch, elevation

Modes, one meaning per state everywhere, same as Android: whole-system VPN
(TUN), system proxy, local SOCKS only. Connection mode is one setting;
kill switch and always-on guidance live inside it.

- TUN: Xray native TUN only, PattN sample adapted. Post-start verification
  is mandatory and is the named addition PattN lacks: adapter present,
  routes installed, DNS resolving through the tunnel, a real data check
  crossing, IPv6 either tunneled or blocked, never leaking. Verification
  failure tears TUN down, restores prior state, and narrates the failing
  leg. No silent proxy-on-TUN-absent state, which PattN's legacy road
  allows with a log line only.
- Kill switch: WFP filters owned by WayOut, installed by the helper before
  TUN rises, blocking all egress except the tunnel interface, the physical
  uplink paths the cores themselves need, DHCP and captive-portal essentials
  the user explicitly allows. Blocking hold covers the reload window:
  filters stay up across core restarts and exit switches, so a reload never
  fails open, the exact window PattN leaves open. Filters are removed only
  on clean disconnect or by the crash-recovery sweep, and their presence is
  visible in the UI whenever they are up.
- Elevation: helper process, whitelist operations only (install/remove TUN
  routes, WFP filters, machine proxy), named pipe with caller verification,
  no shell, no arbitrary paths. The GUI never elevates. State paths resolve
  per-user before the helper is ever asked, so a different admin account
  cannot split config, proxy or autostart.
- DNS: name resolution through Xray DNS with forced strategy under TUN,
  never the OS resolver. Secondary inbound is mixed, not SOCKS-only, same
  as PattN. DNS-only failure gets its own verdict line, closing the named
  Android gap rather than copying it.
- LAN sharing: bind address and auth state always visible, authenticated
  by default, unauthenticated only by explicit toggle with plain warning.
  Screen-off and sleep behavior: cores survive sleep, wake triggers the
  watcher path, never a blind restart.

## 6. System proxy, terminal proxy, tray, autostart

- System proxy snapshot and restore as in section 3. A crash leaves a
  recovery record; next launch detects a stale WayOut proxy pointing at a
  dead port and offers one-click restore before anything else. The single
  most complaint-generating failure of Windows proxy clients is a dead
  system proxy after a crash; this road is designed out first.
- Terminal proxy: per-shell copy buttons plus the optional environment
  toggle with snapshot, restore and `no_proxy`. Copy text is generated
  from the live listen port, never a hardcoded one.
- Tray: connection state first, right-click menu mirrors the main actions
  (connect, disconnect, next exit, mode, open, quit), balloon only on
  state change the user did not cause. Close button minimizes to tray only
  if the user chose it; default closes the window and keeps the connection
  state explicit in the tray.
- Autostart: one road, per-user Task Scheduler, delayed, with a
  connect-on-start option separate from start-on-login. Single instance
  always.

## 7. Interface: native WPF, landscape, Persian, light

- Layout: the WayOut landscape and tablet two-column layout as the permanent
  Windows shape. Left column hero power key with rings and heartbeat,
  status, Next exit, country. Right column traffic graph, session steps
  with autoscroll following the newest entry (scroll-up never yanked),
  living log. Suggested 960x640 DIP, minimum 760x560, narrow collapse to
  the portrait scroll. Centered dialogs. Window size, position and state
  remembered. PerMonitorV2 DPI, correct at 100, 125, 150 and 200 percent.
- Persian: full RTL mirroring, columns flip, Vazirmatn bundled, system
  language on first launch (fa any variant means Persian, saved manual
  choice wins both directions, same rule as Android v0.9.16). English
  technical terms stay in English script inside Persian text. Release notes
  and announcements show in the app language, styled by the app, dashes
  become real bullets, no raw markdown. Persian writing formal but natural
  human, learned from the user's channel posts, never informal, never
  translated-robot.
- Themes: Default plus the 7 accents, Windows accent color replaces
  Material You. Every surface themed, no unthemed corner. Token-driven
  theming and density from ArtCraft's discipline. Lion-and-sun mark exact.
  Unicolor vector signs, no literal emoji in the UI.
- Animation: modern, classy, no stutters, battery friendly. Connecting
  animation into the gentler heartbeat, 2.6s cycle, equal gentle opening
  and closing, drag following the pointer, reduced-motion respected.
  Animation runs on the WPF composition thread; the UI thread never blocks
  on engine work, ever. Engine events drain per frame, ArtCraft's
  command/event seam: pure core, UI renders state, never reaches into
  engine internals.
- Performance budget, measured in CI and on device: cold start to
  interactive under 1.5s on a mid laptop, idle CPU effectively zero with
  the window open, heartbeat and watcher cost invisible beside live
  traffic, working set dominated by cores and seed, not the shell.
  Single-file self-contained trimmed publish; no runtime install prompt,
  no .NET download wall for users.

## 8. Cores, architectures, pinning

- Cores pinned exactly, versions and SHA-256 in `scripts/pins.env`, fetched
  by the same script CI and a human from a fresh clone run, seed list
  fetched in the same step with its guards. A core bump is a pins change
  plus device proof, never a floating latest.
- Aether: patterniha fork, Windows x64 and arm64 builds of the pinned
  version. Xray: the patterniha fork build PattN ships, `p-xray-p.exe`
  copy discipline. Geo data pinned with the cores. No Zeptun or Hev on
  Windows; Xray native TUN replaces that layer, named as an adaptation.
- Architectures: win-x64 first, win-arm64 in the same release shape.
  Separate assets per arch, update checker picks by process architecture,
  never offers a foreign-arch exe. 32-bit x86 only if a founded core build
  exists and a real user need appears; not in the first release.
- Verify-exe script mirrors Android's verify-apk: version agreement across
  code, both READMEs and bilingual notes; seed present and parseable past
  the 1000 floor; every core present with matching SHA-256; no foreign-arch
  binary inside; signature present on release builds. A seedless or
  wrong-arch exe cannot pass publish.

## 9. Installer, portable, update, signing, SmartScreen

- Two roads, both first-class: portable zip (extract and run, state beside
  the exe with the marker) and a per-user installer (no admin for the app
  itself, helper elevation only at TUN time) that preserves config, learned
  memory, cache and WARP identity across upgrades and uninstall-with-keep-
  data. The installer never deletes identity; uninstall asks, default keep.
- Update: in-app checker on launch, same honesty as Android. Download is
  verified by SHA-256 against the release before anything is staged;
  stage, swap, keep previous until the new build starts and connects or
  the user dismisses, then clean. A failed update leaves the old version
  running, never a half-extracted folder, PattN's in-place road rejected.
- Signing: Authenticode on exe, helper and installer. Without an EV
  certificate, SmartScreen will warn on a new publisher; the plan names
  this plainly instead of hiding it: publish SHA-256 sums beside every
  asset, keep the same publisher identity forever so reputation accrues,
  document the More info, Run anyway step in both READMEs with a
  screenshot, and evaluate an OV/EV certificate or Azure Trusted Signing
  as a user decision with real prices before the first public release.
  No unsigned release asset ever ships.
- Release road copied from Android: notes committed at
  `docs/releases/<version>.md`, bilingual English and پارسی in one file,
  manual workflow run with the version typed in, github-actions[bot]
  creates the prerelease and uploads both arch assets. Ordinary pushes
  publish nothing. Asset names `WayOut-<version>-win-x64.zip`,
  `WayOut-<version>-win-arm64.zip`, installer
  `WayOut-<version>-win-x64-setup.exe`. The arch in the name is what the
  update checker matches on.

## 10. Crash recovery, orphan cleanup, steadfastness

- Job Objects kill cores with the parent; the orphan sweep on startup finds
  leftover Aether and Xray from a previous crash by owner marker and
  start-time guard against PID reuse, kills and verifies death, the same
  stronger-than-brief reaping Android already has.
- Recovery record: mode, proxy snapshot, WFP filter IDs, TUN state, core
  PIDs. On launch, any stale record is reconciled before the UI offers
  connect: proxy restored or re-pointed, filters removed or re-owned,
  narration says what was cleaned. Crash, force-kill, power loss and
  Windows update reboot all land on this road.
- Core death mid-session: fail-closed order, watcher classification, ghost
  and jam narration by layer, bounded restarts inside the incident budget,
  never an infinite restart loop heating the machine. A core that cannot
  load fails once, plainly, instead of rotating names.
- Sleep, wake, network change, VPN-conflict detection (another TUN adapter
  present is named, not fought), captive portal, metered connection:
  each has a named state and a log verdict, none is a silent hang.
- Logging: decisive and lean, Android's road. One incident line per
  failure naming the layer with every leg, entry witness per host, outside
  witness sequential, bulk bytes proof, privacy-safe combination and
  network hashes, stop initiator, header with exact build, core versions,
  seed and cache age, timezone offsets, strict-JSON redaction tested
  against config credential shapes. Rotating cap 512 KB, ticks thinned,
  incident lines compact. Export is one click, safe to share whole.

## 11. Device test matrix, Iranian networks first

No shape is called working until it runs on a real Windows machine on a
real Iranian road. Compile plus CI is not proof, same law as Android.

- Networks: IR-MCI mobile data tethered and fixed line, Irancell, one
  fixed ISP (TCI or Shatel), Wi-Fi with unknown carrier honestly treated
  as unknown. Each: fresh install first connect from seed with list
  download killed, normal connect timing, 12 MB upload proof, ghost road
  behavior if it appears, dead-network wait, Cloudflare-jam narration.
- Modes: TUN with kill switch through core kill, exit switch and reload
  (no leak window, verified by an external IP check during the switch);
  system proxy with a pre-existing user proxy snapshot restored exactly;
  SOCKS only; LAN sharing authenticated and the explicit unauthenticated
  ruling; terminal proxy in cmd, PowerShell and Git Bash.
- Abuse: UAC decline, helper killed, app force-killed mid-connect, power
  loss simulation, sleep and wake connected, network switch mid-session,
  another VPN client running, antivirus present (Defender default),
  SmartScreen first-run path, update from previous version with identity
  and memory intact, uninstall keep-data and remove-data.
- Interface: Persian fresh install, manual language switch persistence,
  RTL mirroring at every dialog, 100 to 200 percent DPI, narrow window
  collapse, tray states, heartbeat feel beside the Android one, autoscroll
  bursts and scroll-up, update dialogue in both languages.
- Architectures: win-x64 on the user's machine first; win-arm64 only
  called proven when a real arm64 Windows device runs it, stated honestly
  in the notes until then, exactly like armv7 on Android.

## 12. Milestones and gates

Each milestone ends at a gate. A gate is device proof or a named honest
limit, never a green CI alone. Rough sizes are labeled rough; they are
planning figures, not commitments.

- M0, foundation (rough: days). Repo, structure, pins, fetch-cores with
  seed, constants file, shared scenario tests ported, Persian WPF spike
  proving shaping, RTL mirror, Vazirmatn, heartbeat animation at refresh
  rate. Gate: spike screenshot in Persian and English, constants diff
  clean against Android.
- M1, brain and chain in SOCKS mode (rough: 1 to 2 weeks). Brain port
  green on the shared suite, Aether and Xray supervision copied from PattN,
  checked-first selection serving through local SOCKS, seed bootstrap,
  decisive log. Gate: real connect on MCI and Irancell roads, 12 MB upload
  proof, log incident line naming a forced failure correctly.
- M2, system proxy and terminal (rough: days). Snapshot and restore,
  crash-recovery record, per-shell copy, environment toggle. Gate: kill
  the app mid-session, next launch restores the prior proxy exactly.
- M3, TUN, WFP, kill switch, helper (rough: 2 to 4 weeks, the hard core).
  Post-start verification, blocking hold across reload, IPv6 fail-closed,
  UAC decline road. Gate: leak check during exit switch and core kill
  shows no egress outside the tunnel; decline leaves a working SOCKS app.
- M4, interface complete (rough: 1 to 2 weeks). Landscape layout, themes,
  tray, autostart, LAN auth surface, speed test, update dialogue bilingual.
  Gate: Persian and English passes at four DPI scales, heartbeat approved
  by eye beside Android.
- M5, packaging and release road (rough: days). Portable zip, per-user
  installer preserving data, verified update with rollback, signing,
  SmartScreen documentation, CI publishing both arch assets bot-authored,
  bilingual notes, READMEs RTL-checked. Gate: clean-machine install,
  upgrade with identity intact, update rollback forced and recovered.
- M6, hardening pass. Whole-code dark-corner audit like the Android
  v0.9.18 rounds, blockers and majors fixed, comments in every section
  carrying purpose, mechanism and Iran-road evidence for the next agent.
  Gate: audit verdict no publish blocker, test matrix section 11 signed
  off line by line or limits named in the notes.

Tomorrow's order, first cooking day: Road A confirmed 2026-12-20, same-repo and same-release
decided the same day, M0 spike and constants first, brain tests before brain code,
PattN extraction list per file written into the repo as the copy, adapt,
reject record. Nothing user-facing ships from M0.

## 13. Risks, named plainly

- Logic drift between brains. Mitigated by constants plus shared tests;
  residual risk is a behavior neither suite covers, caught by log verdicts
  from real roads.
- TUN and WFP edge cases on real machines: other VPNs, antivirus filter
  drivers, corporate policy. Mitigated by verification, blocking hold,
  honest narration and the SOCKS fallback always remaining available.
- SmartScreen reputation: a new unsigned-reputation publisher warns.
  Mitigated by signing from day one, sums published, documentation, and a
  certificate decision made with prices before public release, not after
  complaints.
- Antivirus false positives on a proxy-spawning exe. Mitigated by signing,
  no packers, no obfuscation, source public, cores byte-identical to
  upstream pins.
- Upstream road on Windows (PattN issue 57 shape) unproven until M1 device
  proof. If it fails there, the chain shape is revisited from PattN source,
  not invented around.
- Patt post 274, SNI-Spoofing for Windows coming soon: watched, not waited
  on. If it publishes a founded entry road, it enters as a measured change
  after the first release, one variable at a time.
- Scope creep toward a profile manager. Rejected in advance: WayOut is one
  button, checked-first, honest narration. Settings fog is a complaint
  source, not a feature.

## 14. Definition of done: working exe, no complaints

The first public Windows release is done when all of these are true:

1. A fresh user on Windows 10 or 11, x64, downloads one asset, runs it
   past one documented SmartScreen step, presses connect, and is online
   through the chain in seconds on MCI, Irancell and fixed-line roads,
   including a first connect where the list download dies and the seed
   serves.
2. TUN mode leaks nothing during connect, exit switch, core death, sleep
   and wake, verified externally; kill switch hold has no open window.
3. Crashing or force-killing the app never strands a dead system proxy,
   orphan cores or WFP filters; next launch reconciles and says so.
4. Persian and English are complete, RTL correct, notes bilingual and
   styled, heartbeat and animation feel like WayOut, idle cost invisible.
5. Update preserves identity, memory and settings; a failed update rolls
   back; uninstall never silently deletes the WARP identity.
6. Every failure a user can hit names its layer in the UI and in one log
   incident line, so a shared log answers itself.
7. Honest limits are printed in the notes: beta, arm64 unproven until a
   real device, SmartScreen step, LAN sharing auth state, networks tested.

Anything short of that is a test build for the user's machine, labeled as
such, and does not go public.
