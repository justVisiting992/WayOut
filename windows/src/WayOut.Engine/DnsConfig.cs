// SPDX-License-Identifier: AGPL-3.0-only
// Android DnsConfig.kt ported whole, which is PattNG's
// CoreConfigManager configureDns/configureLocalDns with its
// AppConfig defaults. Adaptations named: internal tags are the
// Windows socks-in and tun-in, the serving outbound is exit-out,
// the guest tag is socks-lan. Routing active means the Iran
// preset: fakedns scoped to the preset's non-blocked direct
// domains, domestic localhost servers for the same scopes, then
// PattNG's remote default Google DNS over HTTPS. Routing off or
// PrivateOnly is PattNG's fakeDNS-off shape: remote default only,
// no fakedns server and no fakedns destOverride, because an
// unscoped fakedns would answer every name with a fake IP while
// no rule exists to carry the domestic names it exists for.
// Manual bypass domains join the fakedns and domestic scopes
// in either routing state, and the remote and domestic server
// lists are the user's preset or manual choices
// (DnsPresets): remote servers ride the dns-module rule to
// exit-out, reached through the chain, never direct, and the
// +local shapes that would dial them direct are refused at
// parse time. Domestic servers are one object per server
// carrying the whole merged scope, skipFallback on every
// object and finalQuery on the last only, the Android audit
// shape. No scope at all means no fakedns server, no domestic
// server and no fakedns destOverride.
// The port-53 hijack feeds dns-out so app DNS entering TUN or
// the local SOCKS is answered by the core resolver instead of
// riding the exit as raw UDP an exit server may not relay.
// Guest port-53 chains to the exit, never dns-out, so the
// domestic localhost scope can never answer a guest from this
// machine. Resolver upstream queries ride exit-out; domestic
// queries go direct while routing is active or manual scopes
// stand. Private DNS on 853
// and DoH are ordinary TLS and chain like other traffic, named
// here rather than silently assumed hijacked. No queryStrategy:
// PattNG's shape, AAAA rides as resolvers give it.
using System.Text.Json.Nodes;

namespace WayOut.Engine;

public static class DnsConfig
{
    public const string DnsOutTag = "dns-out";
    public const string ModuleTag = "dns-module";
    public const string DomesticTag = "domestic-dns";

    public static bool RoutingActive(RoutingOptions options) =>
        options.Preset == RoutingPresetMode.Iran;

    /// <summary>
    /// The merged fakedns and domestic scope: preset direct
    /// domains minus geosite:private while routing is active,
    /// joined with the manual direct domain scopes under the
    /// geo verdict, distinct, preset first, Android order.
    /// Manual domains alone stand here with routing off.
    /// </summary>
    public static IReadOnlyList<string> DirectDomainScopes(
        RoutingOptions options)
    {
        RoutingRules.ValidateOptions(options);
        var preset = RoutingActive(options)
            ? RoutingRules.DirectDomains()
                .Where(domain => domain != "geosite:private")
            : Enumerable.Empty<string>();
        return Array.AsReadOnly(preset
            .Concat(RoutingRules.ManualDomainScopes(options))
            .Distinct(StringComparer.Ordinal).ToArray());
    }

    /// <summary>
    /// True when a fakedns server stands in the section, so
    /// serving inbound sniffing must carry fakedns in
    /// destOverride exactly then, manual scopes included.
    /// The App sniffing seam reads this, never RoutingActive
    /// alone.
    /// </summary>
    public static bool HasFakednsScope(RoutingOptions options) =>
        DirectDomainScopes(options).Count > 0;

    /// <summary>True when manual domain scopes alone bring
    /// the domestic resolver road, either routing state.</summary>
    public static bool HasManualDomainScopes(
        RoutingOptions options)
    {
        RoutingRules.ValidateOptions(options);
        return RoutingRules.ManualDomainScopes(options).Count > 0;
    }

    public static JsonObject BuildSection(RoutingOptions options)
    {
        var scopes = DirectDomainScopes(options);
        var servers = new JsonArray();
        if (scopes.Count > 0)
        {
            servers.Add(new JsonObject
            {
                ["address"] = "fakedns",
                ["domains"] = Strings(scopes),
            });
            var domestic = DnsPresets.DomesticServers(
                options.DomesticDnsMode, options.DomesticDnsCustom);
            for (var i = 0; i < domestic.Count; i++)
            {
                var server = new JsonObject
                {
                    ["address"] = domestic[i],
                    ["domains"] = Strings(scopes),
                    ["skipFallback"] = true,
                };
                if (i == domestic.Count - 1)
                    server["finalQuery"] = true;
                server["tag"] = DomesticTag;
                servers.Add(server);
            }
        }
        foreach (var remote in DnsPresets.RemoteServers(
                     options.RemoteDnsMode, options.RemoteDnsCustom))
        {
            servers.Add(JsonValue.Create(remote));
        }
        return new JsonObject
        {
            ["servers"] = servers,
            ["hosts"] = Hosts(),
            ["disableFallbackIfMatch"] = true,
            ["serveStale"] = false,
            ["enableParallelQuery"] = false,
            ["tag"] = ModuleTag,
        };
    }

    public static JsonObject Outbound() => new()
    {
        ["tag"] = DnsOutTag,
        ["protocol"] = "dns",
        ["settings"] = new JsonObject { ["userLevel"] = 12 },
    };

    // Placement: RoutingRules.BuildRules owns the order. Bypass
    // puts the process rule first, so a bypassed process is
    // never DNS-hijacked; its DNS already matched direct.
    // Only-listed scopes the hijack itself to the listed
    // processes: a listed app's DNS is answered by the core
    // resolver (remote over the exit, domestic direct for the
    // preset scopes), an unlisted app's DNS falls through to
    // the direct catch-all exactly as it would outside the
    // Android allowed set, never hijacked and never chained.
    public static JsonArray BuildRules(RoutingOptions options)
    {
        RoutingRules.ValidateOptions(options);
        var rules = new JsonArray();
        if (options.LanGuestInboundTag is { } guest)
        {
            rules.Add(new JsonObject
            {
                ["type"] = "field",
                ["outboundTag"] = EngineConstants.ExitOutTag,
                ["port"] = "53",
                ["inboundTag"] = Strings([guest]),
            });
        }
        var hijack = new JsonObject
        {
            ["type"] = "field",
            ["outboundTag"] = DnsOutTag,
            ["port"] = "53",
            // Canonical internal order socks-in then tun-in,
            // whatever order the caller listed, matching
            // RoutingRules.Normalize.
            ["inboundTag"] = Strings(new[]
                {
                    EngineConstants.LocalInboundTag, TunInbound.TunTag,
                }.Where(options.InternalInboundTags.Contains)),
        };
        if (options.SplitMode == SplitTunnelingMode.OnlyListed)
        {
            hijack["process"] = Strings(
                RoutingRules.ValidateSplitProcesses(
                    options.SplitProcesses
                    ?? Array.Empty<string>()));
        }
        rules.Add(hijack);
        // Domestic direct rides while routing is active or
        // manual scopes stand, the states where a domestic
        // server exists. Only-listed scopes the hijack above;
        // manual scopes never widen it, and this rule names
        // the resolver inbound only, never an app inbound.
        if (RoutingActive(options)
            || RoutingRules.ManualDomainScopes(options).Count > 0)
        {
            rules.Add(new JsonObject
            {
                ["type"] = "field",
                ["outboundTag"] = RoutingRules.DirectTag,
                ["inboundTag"] = Strings([DomesticTag]),
            });
        }
        rules.Add(new JsonObject
        {
            ["type"] = "field",
            ["outboundTag"] = EngineConstants.ExitOutTag,
            ["inboundTag"] = Strings([ModuleTag]),
        });
        return rules;
    }

    // PattNG's hardcoded hosts map, verbatim and in its order:
    // resolving DNS provider hostnames never depends on a
    // resolver that is not up yet.
    internal static JsonObject Hosts()
    {
        string[] cisco = ["208.67.220.220", "208.67.222.222",
            "2620:119:35::35", "2620:119:53::53"];
        string[] cloudflare = ["1.1.1.1", "1.0.0.1",
            "2606:4700:4700::1111", "2606:4700:4700::1001"];
        string[] tencent = ["1.12.12.12", "120.53.53.53"];
        return new JsonObject
        {
            ["domain:googleapis.cn"] = "googleapis.com",
            ["dns.alidns.com"] = Strings(
                ["223.5.5.5", "223.6.6.6", "2400:3200::1", "2400:3200:baba::1"]),
            ["dns.sse.cisco.com"] = Strings(cisco),
            ["dns.umbrella.com"] = Strings(cisco),
            ["one.one.one.one"] = Strings(cloudflare),
            ["1dot1dot1dot1.cloudflare-dns.com"] = Strings(cloudflare),
            ["dns.cloudflare.com"] = Strings(
                ["162.159.61.8", "172.64.41.8", "2a06:98c1:52::8", "2803:f800:53::8"]),
            ["cloudflare-dns.com"] = Strings(
                ["104.16.248.249", "104.16.249.249",
                 "2606:4700::6810:f8f9", "2606:4700::6810:f9f9"]),
            ["engage.cloudflareclient.com"] = Strings(
                ["162.159.192.1", "2606:4700:d0::a29f:c001"]),
            ["doh.pub"] = Strings(tencent),
            ["dot.pub"] = Strings(tencent),
            ["dns.google"] = Strings(
                ["8.8.8.8", "8.8.4.4", "2001:4860:4860::8888", "2001:4860:4860::8844"]),
            ["dns.quad9.net"] = Strings(
                ["9.9.9.9", "149.112.112.112", "2620:fe::fe", "2620:fe::9"]),
            ["dns.sb"] = Strings(
                ["45.11.45.11", "185.222.222.222", "2a09::", "2a11::"]),
            ["common.dot.dns.yandex.net"] = Strings(
                ["77.88.8.8", "77.88.8.1", "2a02:6b8::feed:0ff", "2a02:6b8:0:1::feed:0ff"]),
        };
    }

    private static JsonArray Strings(IEnumerable<string> values)
    {
        var array = new JsonArray();
        foreach (var value in values) array.Add(JsonValue.Create(value));
        return array;
    }
}
