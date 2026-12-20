# WayOut.App, M4 interface and M6 app head

Native WPF landscape interface, copied from the Android interface
language: two-column layout (hero power key, status, Next exit,
country; traffic graph, session steps with autoscroll, living log),
960x640 DIP suggested, 760x560 minimum, PerMonitorV2 DPI.

Themes ported from Android DesignTokens: Obsidian, Daylight, AMOLED
pure black, seven accents on the same HSL ladder, semantic roles
only. Named adaptation: Windows accent color replaces Material You.

Persian: full RTL mirroring, Vazirmatn decoded at build time from
the repository base64 font chunks, string table generated from
Android L10n.kt so both apps speak one language, English technical
terms stay in English script. First launch follows the system
language, saved manual choice wins both directions.

Heartbeat ported from Android HeroKeyView: connecting orbit 2.4s,
connected double-beat 2.6s, beats near 0.29s and 0.86s, reduced
motion respected, composition-thread rendering.

Tray encodes connection state first, menu mirrors main actions,
balloon only on changes the user did not cause. Autostart is one
road: per-user Task Scheduler, 30 second delay, LeastPrivilege,
connect-on-start separate. Single instance, second launch focuses.

LAN surface: bind address and auth state always visible,
authenticated by default, unauthenticated only by explicit toggle
with a plain warning. Speed test caps copied from Android: Light
12 MiB down and 6 MiB up, explicit sizes with half up, exact caps,
through the local SOCKS chain only. Update dialogue shows only the
app language section of the bilingual notes, styled, bullets real.

Gate owed on a real Windows device: Persian and English at 100,
125, 150 and 200 percent DPI, heartbeat approved by eye beside
Android, tray states, narrow collapse, autoscroll bursts.

AppController (M6) wires the head to the engine: Connect,
Disconnect, Next exit, mode and country intents drive
ChainSupervisor, CheckedFirstSelection, ListBootstrap,
SystemProxySession and the helper TUN; steps, log, status and
traffic render from AppState. Country selection persists and
reselects live. LAN settings restore at launch and apply to the
live inbound, credentials generated once and persisted. The
update check reads GitHub releases, rides the tunnel while
connected, and shows the bilingual notes, never an empty
dialogue. Settings controls cover close-to-tray, autostart,
connect-on-start, automatic update check, pure black and accent.
Tray Quit bypasses close-to-tray; a second launch restores the
window and forwards a connect request. Missing Engine surface is
named in AppController.cs: no parser, no LAN or stats config
surface, no Xray-only stop, no log line event, no single-instance
payload. Each is filled in the app head or named as a limit.

Gate owed on a real Windows device: the whole connect road in all
three modes, TUN verification legs, kill-switch hold across exit
switch, LAN auth from a second device, traffic counters from
xray api statsquery, update dialogue against a real release.
