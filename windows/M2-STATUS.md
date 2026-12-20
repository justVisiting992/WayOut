# M2 status, 2026-12-20

System proxy and terminal proxy written under windows/ in the
WayOut repo (src/WayOut.Windows plus tests/WayOut.Windows.Tests).
Same repo, same release decision stands: one version release
carries Android and Windows assets together. Subscription list
only, no Psiphon.

System proxy: PattN WinINET road copied with attribution (LAN plus
every RAS entry, per-connection options, notification pair,
registry fallback), adapted with full prior-state snapshot before
first write, crash-recovery record flushed to user state before
any proxy write, read-back verify with rollback, exact restore
verified before the record is deleted, launch recovery classifying
stale-ours, user-changed, owner-alive and corrupt records, never
clobbering a proxy the user changed since.

Terminal: per-shell copy text (cmd, PowerShell, Git Bash, WSL
note) generated from the live port with no_proxy covering
localhost and LAN, optional user-environment toggle with snapshot,
exact restore and setting-change broadcast, already-open-terminal
warning named.

Verified by reading and a Python mirror of the recovery decision
table (6 of 6 cases); not compiled, no dotnet in the sandbox.

Gate proof owed on a real Windows device, nothing here is called
working until then: compile and test run; kill the app mid-session,
next launch restores the prior proxy exactly, including a
pre-existing user proxy; terminal proxy in cmd, PowerShell and
Git Bash; environment toggle restore deleting absent variables.
