# M3 status, 2026-12-20

TUN, WFP kill switch and elevated helper written under windows/ in
the WayOut repo. Same repo, same release decision stands: one
version release carries Android and Windows assets together.
Subscription list only, no Psiphon.

TUN: Xray native TUN inbound copied from PattN GenInbounds and
SampleTunInbound (xray_tun, MTU 9000, 172.18.0.1/30, IPv6 gateway
3fff::172:18:0:1/126, sniffing http/tls/quic/fakedns routeOnly).
StrictRoute always on: autoSystemWfpBlockLeak dns plus
misconfigtun. IPv6 decision copied exactly: with the WFP block, an
unrouted IP version is blocked, so IPv6 enters the TUN only when
enabled and not disabled by the OS, fail-closed otherwise.
ChainConfig.ServingTun routes TUN traffic to the serving exit;
rule position 0 stays secondary to exit-node, TUN never reaches
exit-node direct.

Kill switch: WFP writer on the OpenVPN wfp_block road (ALE
auth-connect v4 and v6, app-id permit for both cores, TUN
interface permit, loopback and DHCP permits, block the rest).
Persistent filters under a fixed WayOut provider and sublayer, so
helper death does not fail open. Blocking hold: install before TUN
rises, stay across exit switch, core restart and core death;
removed only on clean disconnect or crash-recovery sweep.
Reinstall replaces only after the new set is up.

Helper: small elevated process, named pipe, strict whitelist
(Ping, InstallKillSwitch, RemoveKillSwitch, StartTunCore,
StopTunCore, Status, Shutdown), plain absolute paths only, no
shell, no network, pipe ACL for the launching user plus admins.
Helper spawns the TUN-mode Xray because wintun creation needs
admin; GUI and Aether stay unelevated. UAC decline (1223) is a
mode, not an exit: TUN stays off, SOCKS and system proxy keep
working, narration says so.

Verification: post-start legs adapter, routes, DNS through the
chain, real data crossing, IPv6 tunneled or blocked; first
failing leg narrates and TUN tears down. No silent
proxy-on-TUN-absent state.

Verified by reading and a Python mirror of the pure tables (IPv6
decision 5 of 5, verification first-failure, blocking hold); not
compiled, no dotnet in the sandbox.

Gate proof owed on a real Windows device, nothing here is called
working until then: compile and test run; leak check during exit
switch and core kill showing no egress outside the tunnel,
verified externally; UAC decline leaves a working SOCKS app;
helper killed mid-session leaves filters up and the sweep removes
exactly ours; IPv6 leak check on a dual-stack road; DNS through
tunnel with the OS resolver watched.
