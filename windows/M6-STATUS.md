# M6 status, 2026-12-20

Hardening pass done. Three whole-code dark-corner audits (brain and
engine, Windows machinery and helper, app head and packaging), every
blocker and major fixed, then an integration pass reconciling the
cross-scope APIs. Comments in every section carry purpose, mechanism
and Iran-road evidence.

## Audit verdict

No publish blocker remains in the code as read. That is not a working
claim: nothing has compiled or run on Windows yet, no dotnet in the
sandbox. Publishing is still blocked by three named things, none of
them code: the signing certificate decision (his, version runs fail
until the secrets exist, gate not weakened), the updated workflow
proposal needing a browser paste over the live build.yml, and the
device gates below.

## Blockers found and fixed

- App head was unwired: intents had no engine subscriber, connect did
  nothing. AppController now drives supervisor, checked-first
  selection, list bootstrap, system proxy, helper TUN, country
  picker, LAN auth applied to the live inbound, update check with
  bilingual notes, settings and autostart wiring, close-to-tray quit
  bypass, second-launch restore and connect forwarding. A config link
  parser now exists (vless, vmess, trojan, ss, socks; hy2, tuic and
  wireguard lines skipped, never half-parsed).
- Exe name mismatch: project now builds WayOut.exe with icon and
  metadata. Icon rides the base64 road like the fonts.
- Package script masked native failures and zipped stale staging;
  every native call is fatal now, staging is cleaned, portable.txt
  stays out of the installer staging so installed state and the WARP
  identity live outside the install folder.
- Elevated helper was a same-user privilege-escalation road: fixed
  pipe name, no client authentication, arbitrary elevated Xray path.
  Now per-launch nonce with mutual HMAC proof, random pipe name,
  paths validated under install or state root, UNC, traversal, ADS
  and non-exe refused, TUN LUID discovered helper-side, ordering
  state machine, core output drained, kill confirmed.
- WFP kill switch could never install: wrong FWP data-type constants
  (0x100 and 0x101 now), DHCP uint16 inline encoding, filter struct
  union 16 bytes. Persistent filters now sweep by provider
  enumeration with error-checked removal split from provider
  teardown, so a crash cannot strand block filters forever. DHCP
  permit narrowed to UDP broadcast.
- Proxy restore wedged the common no-prior-proxy case forever; null
  strings restore as null, every connection attempted with named
  failures, full-compare recovery classify, owner PID plus name plus
  start time, corrupt-record whitelist, environment toggle ordering.
- TUN verification verified SOCKS, not TUN; real legs now with
  per-leg timeouts, forwarding-table default route, DNS and 204 over
  OS routing, full SOCKS reply read with status check.
- TUN egress could loop into itself; serving TUN requires the
  physical uplink interface and binds the freedom exit-node to it,
  refusing otherwise. Secondary inbound was a noauth direct-egress
  side door; it is password-authenticated per start now, Aether
  upstream carries the credentials, validator enforces the shape.
- Core death during start was lost, then Running declared over a dead
  half-chain; death is watched in Starting and Running, Aether listen
  checked before Running, ports proven free before spawn.
- Selection ignored new entry identity while Running, conflated
  country rejection with death, counted cancelled probes as tested;
  all split and awaited now. Country hook bounded, 204 partial reads
  accumulated.
- Decisive log rotation could throw on a huge line and exceed its
  cap; tail-only rotation with hard cap, redaction widened, control
  characters stripped. Chain config credentials deleted on stop,
  failure and dispose.
- Update swap had crash windows with no journal; journal with flushed
  phases, recovery decision table, path guards, launch recovery
  wired, previous folder cleaned only after first proven connect.
- Workflow exposed signing secrets to dev builds and masked test
  failures; secrets only on the release step, tests split, actions
  and Inno pinned, path gate diffs the whole push. Signing gate not
  weakened: release without cert secrets still fails on purpose.

## Test matrix, section 11, line by line

Every line is device proof owed; none is signed off. Limits named:

- Networks (MCI, Irancell, fixed ISP, unknown Wi-Fi): owed. Seed
  first connect, connect timing, 12 MB upload, ghost road, dead
  network wait, Cloudflare-jam narration all need real roads.
- Modes (TUN kill switch leak check, system proxy exact restore,
  SOCKS only, LAN auth, terminal shells): owed. WFP, WinINET
  null-string clearing, forwarding-table parse and DHCP permit are
  unproven until they run.
- Abuse (UAC decline, helper killed, force-kill, power loss, sleep
  and wake, network switch, other VPN, Defender, SmartScreen,
  update identity, uninstall keep and remove): owed.
- Interface (Persian fresh install, language persistence, RTL at
  every dialog, 100 to 200 percent DPI, narrow collapse, tray,
  heartbeat beside Android, autoscroll, update dialogue): owed.
- Architectures: win-x64 first on his machine; win-arm64 unproven
  until a real arm64 device runs it, stated in the notes.

## Named residuals

- Aether has no SOCKS auth; entry protection is loopback bind plus
  the authenticated secondary closing the direct road. A local
  process can still use the WARP entry itself.
- Xray honouring sockopt.interface on Windows and Aether accepting
  credentials in its upstream URL are device proof; both fail closed.
- Country proof depends on the exit lookup answering through the
  chain; blocked means chosen-country selection fails honestly.
- In-app update checks and shows notes; download and install still
  go through the release page.
- DHCP unicast renewal stays blocked while the kill switch is up, by
  design.
- First CI run must confirm the pinned setup-dotnet, SDK and Inno
  versions exist as pinned, and the xray statsquery syntax.
