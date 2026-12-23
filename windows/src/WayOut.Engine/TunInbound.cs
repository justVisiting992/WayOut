// SPDX-License-Identifier: GPL-3.0-only
// Modified file. Xray native TUN inbound copied from patterniha/PattN,
// branch my-releases, ServiceLib/Services/CoreConfig/V2ray/
// V2rayInboundService.cs GenInbounds plus ServiceLib/Sample/
// SampleTunInbound and Global.cs TunMtus/TunIPv4Address/TunIPv6Address,
// read 2026-12-20, GPL-3.0.
//
// Copied: adapter name xray_tun on Windows; MTU 1280, PattN's fresh
// value (TunModeItem.Mtu unset becomes Global.TunMtus.First() in
// GenInbounds; the sample's 9000 never survives a fresh config, and
// WayOut shipped 9000 until 2026-12-23, when browser traffic died
// in VPN mode while small verification packets crossed);
// gateway 172.18.0.1/30, IPv6 gateway 3fff::172:18:0:1/126 (RFC 9637
// documentation prefix, PattN comment: ULA would demote IPv6 under
// RFC 6724 Rule 5); dns ["8.8.8.8","8.8.4.4"] and
// autoOutboundsInterface "auto" from SampleTunInbound verbatim,
// which GenInbounds keeps unless the user named a bind interface:
// the dns pair is what points the OS resolver at resolvers the TUN
// routes and the port-53 hijack answers, and without it the WFP
// dns leak block below blocks the browser's router DNS outright
// (the other half of the 2026-12-23 dead-browser road; WayOut
// omitted both fields). autoSystemRoutingTable 0.0.0.0/0 plus ::/0
// by the IPv6 decision below; sniffing http/tls/quic routeOnly
// true, fakedns dropped with no fakedns server, Android shape
// from the sample; StrictRoute becomes autoSystemWfpBlockLeak
// ["dns","misconfigtun"] on Windows.
// IPv6 decision copied exactly: with WFP leak block on, an IP version
// with no route into the TUN is blocked by misconfigtun, so IPv6
// enters the TUN only when enabled and not disabled by the OS, and is
// blocked otherwise (fail-closed). Without the WFP block, ::/0 is
// added whenever a global IPv6 address exists so it cannot bypass.
// Adaptations, named: no user settings surface (WayOut is one button);
// StrictRoute is always on in TUN mode, never a toggle a user can
// leak through; no route-exclude list. The GUI stays independent
// (user ruling 2026-12-23): PattN elevates its whole GUI and runs
// one core, WayOut keeps the unelevated GUI plus elevated helper
// and copies only the TUN and traffic management. That split is
// why autoOutboundsInterface alone is not the whole direct
// protection here: it binds the helper core's outbounds, while
// Aether egress rides the supervisor core's freedom exit-node,
// which ChainConfig still binds to the named physical uplink.
// Not yet proven: no config here has run in Xray on Windows.

using System.Text.Json.Nodes;

namespace WayOut.Engine;

public static class TunInbound
{
    public const string AdapterName = "xray_tun";
    public const string TunTag = "tun-in";
    public const int Mtu = 1280;
    public const string Gateway4 = "172.18.0.1/30";
    public const string Gateway6 = "3fff::172:18:0:1/126";
    // SampleTunInbound dns pair, verbatim and in order. The
    // verification runner demands one of these on the adapter.
    public static readonly string[] DnsServers = ["8.8.8.8", "8.8.4.4"];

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
                ["dns"] = new JsonArray { DnsServers[0], DnsServers[1] },
                ["autoSystemRoutingTable"] = routes,
                ["autoOutboundsInterface"] = "auto",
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
