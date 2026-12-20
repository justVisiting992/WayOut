# WayOut.Windows, system proxy, terminal, TUN, WFP, helper client

Plan sections 3, 5, 6, 12. M2 landed system proxy and terminal;
M3 added TUN plan and verification, WFP kill switch, helper
protocol and client. The elevated helper itself is
src/WayOut.Helper.

## Files

- `ProxySnapshot.cs`: prior-state records, presence kept distinct
  from empty everywhere.
- `WinInetProxy.cs`: WinINET write road copied from PattN
  ProxySettingWindows (LAN plus every RAS entry, per-connection
  options, settings-changed and refresh notifications, registry
  fallback), query road and exact restore added.
- `RecoveryRecord.cs`: crash-recovery record under user state,
  atomic write, pure launch verdict table.
- `SystemProxySession.cs`: snapshot, record, apply, verify,
  rollback; exact restore; launch recovery before anything else.
- `TerminalProxy.cs`: per-shell copy text from the live port,
  optional user-environment toggle with snapshot and restore.
- `TunPlan.cs`: pure M3 tables, verification legs, elevation road,
  kill-switch spec, blocking hold.
- `TunVerification.cs`: post-start legs gathered from the OS.
- `WfpKillSwitch.cs`: persistent WFP filters, OpenVPN wfp_block road.
- `HelperProtocol.cs`: named-pipe whitelist, plain paths only.
- `HelperClient.cs`: runas launch of the helper only, decline road.

## Copied from PattN (my-releases, read line by line 2026-12-20)

WinINET per-connection option marshaling and allocation discipline,
RAS enumeration with buffer growth, notification pair, registry
fallback shape, local bypass token, terminal copy scheme split
(http and https as http, all_proxy as socks5) and live-port rule.

## Adapted, named in each file header

Snapshot of full prior WinINET and RAS state before first write,
exact restore on disconnect, crash recovery and rollback; recovery
record written and flushed before the first proxy write, deleted
only after verified restore; user-changed and corrupt records never
clobbered or guessed at; registry fallback restores presence and
kind; per-shell copy (cmd, PowerShell, Git Bash, WSL note) with
no_proxy; environment toggle with snapshot, broadcast and the
already-open-terminal warning. No PAC mode, no Psiphon, exit road
is the subscription list only. WinHTTP writing stays behind a
future explicit toggle per plan section 3, not in M2.

## Not yet proven

Nothing here has compiled (no dotnet in the sandbox) or run on
Windows. Decision table and copy text verified by Python mirror
and reading. Device proof owed at the M2 gate: kill the app
mid-session and next launch restores the prior proxy exactly,
including a pre-existing user proxy and a RAS entry; terminal
proxy in cmd, PowerShell and Git Bash; environment toggle restore
with absent variables deleted, not emptied.
