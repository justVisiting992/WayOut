# M4 status, 2026-12-20

Interface complete written under windows/ in the WayOut repo.
Same repo, same release decision stands. Subscription list only,
no Psiphon.

Layout: WPF landscape two-column permanent shape, 960x640 DIP,
760x560 minimum, PerMonitorV2 DPI manifest, window size and
position remembered, centered update dialogue, autoscroll follows
newest step and never yanks scroll-up.

Themes: Android DesignTokens ported, Obsidian, Daylight, AMOLED
pure black, seven accents on the copied HSL lightness ladder,
semantic role brushes only, every surface themed. Named
adaptation: Windows accent color (DWM) replaces Material You,
unreadable value falls back to Default.

Persian: RTL mirroring flips columns, Vazirmatn from the founded
base64 font road, string table generated from Android L10n.kt,
English jargon stays English script, first launch follows system
language with fa any variant meaning Persian, saved manual choice
wins both directions, traffic counters use the LTR isolate road.

Heartbeat: Android HeroKeyView ring language and motion copied,
connecting orbit 2.4s, connected double-beat 2.6s with beats near
0.29s and 0.86s, disc breath and halo alpha ladders exact,
reduced motion respected.

Tray and autostart: NotifyIcon road founded on PattN, icon encodes
connection state first, menu mirrors connect, disconnect, next
exit, mode, open, quit, balloon only on changes the user did not
cause, close-to-tray only by user choice. Autostart one road,
per-user Task Scheduler via schtasks XML copied from PattN
AutoStartupHandler, adapted: 30 second delay, LeastPrivilege, no
Run-key duplicate, connect-on-start separate argument. Single
instance mutex, second launch focuses the window.

LAN auth surface: bind and auth always visible, authenticated by
default, unauthenticated explicit toggle with plain warning in
both languages. Speed test: Android caps exact, Light 12 MiB down
and 6 MiB up, explicit 20/50/100/500 MB with half up, latency 12
samples, gauge marks copied, traffic through local SOCKS only.
Update dialogue: bilingual notes selection ported from Android
ReleaseNotes, app language only, dashes become bullets, https
link gate, caps before rendering.

Verified by reading and a Python mirror of the heartbeat envelope;
not compiled, no dotnet in the sandbox.

Gate proof owed on a real Windows device, nothing here is called
working until then: compile and test run; Persian fresh install
and manual switch persistence; English and Persian at 100, 125,
150 and 200 percent DPI; heartbeat approved by eye beside the
Android one; tray states and second-launch focus; narrow window
collapse; autoscroll bursts; LAN warning surface; speed test
through the chain; update dialogue in both languages.
