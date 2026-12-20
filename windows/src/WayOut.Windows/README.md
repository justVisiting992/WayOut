# WayOut.Windows, M2 system proxy and terminal

Plan sections 3, 6, 12. TUN, WFP and the elevated helper are M3 and
are not in this folder.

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
