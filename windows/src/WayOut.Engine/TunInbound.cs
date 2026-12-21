// SPDX-License-Identifier: GPL-3.0-only
// Modified file. Xray native TUN inbound copied from patterniha/PattN,
// branch my-releases, ServiceLib/Services/CoreConfig/V2ray/
// V2rayInboundService.cs GenInbounds plus ServiceLib/Sample/
// SampleTunInbound and Global.cs TunMtus/TunIPv4Address/TunIPv6Address,
// read 2026-12-20, GPL-3.0.
//
// Copied: adapter name xray_tun on Windows; MTU 9000 fresh (first
// PattN choice when unset is 1280 in code, plan section 3 fixes 9000);
// gateway 172.18.0.1/30, IPv6 gateway 3fff::172:18:0:1/126 (RFC 9637
// documentation prefix, PattN comment: ULA would demote IPv6 under
// RFC 6724 Rule 5); autoSystemRoutingTable 0.0.0.0/0 plus ::/0 by the
// IPv6 decision below; sniffing http/tls/quic routeOnly true, fakedns dropped with no fakedns server, Android shape
// from the sample; StrictRoute becomes autoSystemWfpBlockLeak
// ["dns","misconfigtun"] on Windows.
// IPv6 decision copied exactly: with WFP leak block on, an IP version
// with no route into the TUN is blocked by misconfigtun, so IPv6
// enters the TUN only when enabled and not disabled by the OS, and is
// blocked otherwise (fail-closed). Without the WFP block, ::/0 is
// added whenever a global IPv6 address exists so it cannot bypass.
// Adaptations, named: no user settings surface (WayOut is one button);
// StrictRoute is always on in TUN mode, never a toggle a user can
// leak through; no route-exclude list. M6: the TUN default route
// would swallow the freedom exit-node sockets that carry Aether
// egress, looping them back into the TUN. ChainConfig.ServingTun
// therefore refuses to build without the physical uplink interface
// name and binds exit-node to it; naming that adapter is caller and
// helper work, and until a caller can, TUN serving does not build.
// Not yet proven: no config here has run in Xray on Windows.

using System.Text.Json.Nodes;

namespace WayOut.Engine;

public static class TunInbound
{
    public const string AdapterName = "xray_tun";
    public const string TunTag = "tun-in";
    public const int Mtu = 9000;
    public const string Gateway4 = "172.18.0.1/30";
    public const string Gateway6 = "3fff::172:18:0:1/126";

    /// <summary>PattN IPv6 road, verbatim logic. Returns whether the
    /// TUN carries IPv6 and whether ::/0 routes into it.</summary>
    public static (bool TunIPv6, bool RouteIPv6) IPv6Decision(
        bool strictRouteWfp, bool enableIPv6Address,
        bool ipv6DisabledByOs, bool hasGlobalIPv6Address)
    {
        var tunIPv6 = enableIPv6Address && !ipv6DisabledByOs;
        var routeIPv6 = tunIPv6 || (!strictRouteWfp && hasGlobalIPv6Address);
        return (tunIPv6, routeIPv6);
    }

    public static JsonObject Build(
        bool enableIPv6Address, bool ipv6DisabledByOs, bool hasGlobalIPv6Address)
    {
        // StrictRoute always on: WFP blocks DNS leak and any IP version
        // with no route into the TUN (misconfigtun). IPv6 fail-closed.
        var (tunIPv6, routeIPv6) = IPv6Decision(
            strictRouteWfp: true, enableIPv6Address,
            ipv6DisabledByOs, hasGlobalIPv6Address);
        var gateway = new JsonArray { Gateway4 };
        if (tunIPv6)
        {
            gateway.Add(Gateway6);
        }
        var routes = new JsonArray { "0.0.0.0/0" };
        if (routeIPv6)
        {
            routes.Add("::/0");
        }
        return new JsonObject
        {
            ["tag"] = TunTag,
            ["protocol"] = "tun",
            ["settings"] = new JsonObject
            {
                ["name"] = AdapterName,
                ["MTU"] = Mtu,
                ["gateway"] = gateway,
                ["autoSystemRoutingTable"] = routes,
                ["autoSystemWfpBlockLeak"] = new JsonArray { "dns", "misconfigtun" },
            },
            ["sniffing"] = new JsonObject
            {
                ["enabled"] = true,
                ["destOverride"] = new JsonArray { "http", "tls", "quic" },
                ["routeOnly"] = true,
            },
        };
    }
}
