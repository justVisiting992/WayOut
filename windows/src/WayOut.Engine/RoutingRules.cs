// SPDX-License-Identifier: AGPL-3.0-only
// Routing and split foundation, isolated: nothing here is wired into
// ChainConfig yet, and no config built from these pieces has run in
// Xray on Windows. Pure JsonObject construction plus refusal
// validation, so the integration step only has to place the pieces
// and teach ChainConfig.ValidateBuiltShape the new built shape.
//
// Copied: Android RoutingRules.kt whole in substance, which is
// PattNG's "custom_routing_white_iran" preset in its own order and
// fields (bittorrent direct, UDP 443 block, ads block, private IP
// and domains direct, Iran domains and IP direct), PattNG's rewrite
// of geoip:private to ext:geoip-only-cn-private.dat:private, the
// always-on LAN guard with its exact blocked CIDR list (RFC 1918 and
// unique-local deliberately absent, so private LAN destinations
// chain to the exit), the localhost domain guard, and the direct
// (freedom) plus block (blackhole) outbound pair. Block rules stay
// unrestricted exactly as Android, so they cover a LAN guest too;
// the caller's secondary rule at position 0 is what keeps Aether
// egress out of their reach.
//
// Adaptations, named:
// 1. Inbound tags are the Windows tags. Internal means socks-in
//    (EngineConstants.LocalInboundTag) and tun-in (TunInbound.TunTag)
//    only. Every direct rule is scoped to internal tags, never to
//    secondary-socks and never to a LAN guest tag.
// 2. Windows today widens socks-in itself to 0.0.0.0 for LAN sharing
//    (InboundConfig.ApplyLan), so guest and internal traffic share
//    one tag. Direct rules or the LAN guard on that shape would
//    serve or block the wrong side, so both are refused while
//    LanGuestSharesInternalInbound is set. Integration must give
//    the guest its own inbound first; LanGuestInboundTag names the
//    Android tag, socks-lan, for that inbound.
// 3. The private rules keep Android's source 127.0.0.1/32 lock on
//    socks-in, where the client really is loopback. A tun-in client
//    source is a TUN-side address, not loopback, so the tun-in copy
//    of each private rule drops the source lock and the inboundTag
//    is the lock: nothing off-machine can arrive on tun-in. With
//    both internal tags each private rule is emitted once per tag.
// 4. PrivateOnly is the BypassLan-without-routing shape. Android
//    gets it from VPN route exclusion; Windows TUN has no
//    route-exclude list, so the preset's two private rules stand
//    alone here, in preset order, and nothing else from the preset
//    rides with them.
// 5. A freedom direct outbound beside a TUN default route loops
//    back into the TUN, the same trap ChainConfig binds exit-node
//    against. Any direct feature while TunDefaultRoutePresent
//    therefore requires DirectBindInterface, the physical uplink
//    name, and the direct outbound carries sockopt.interface.
//    TunDefaultRoutePresent is explicit because the supervisor
//    socks-in config also sits beside the helper TUN in TUN mode.
// 6. Split tunneling by process is Xray's own field rule "process"
//    matcher, verified in the pinned core: the shipped
//    p-xray-p.exe carries app/router.NewProcessNameMatcher,
//    (*ProcessNameMatcher).Apply and common/net.FindProcess from
//    find_process_windows.go, matching the upstream source read
//    locally (xtls/xray-core v1.260113.0 and v1.260327.0;
//    v1.251208.0 does not have it, so the pin matters). The matcher
//    looks the source IP and port up in the Windows TCP/UDP owner
//    tables and compares the executable name (bare name, .exe
//    trimmed by the core), an absolute path, or a folder prefix.
//    Both split modes are built on that matcher. BypassListed:
//    listed processes go direct from internal inbounds, ahead of
//    the preset, the way Android per-app bypass never enters the
//    tunnel at all. OnlyListed is Android general mode (PattNG
//    addAllowedApplication) expressed in rules, because Windows
//    TUN has no per-app route exclusion: listed processes chain
//    to the exit, the internal catch-all inverts to direct, and
//    the preset and the port-53 hijack are scoped to the listed
//    processes, so an unlisted app is neither blocked by the
//    preset nor DNS-hijacked, exactly as an app outside the
//    Android allowed set never enters the TUN. The LAN guest
//    catch-all stays chained in both modes. An empty or all-stale
//    only-listed selection is refused by the caller before
//    connect, Android fail-closed: zero allowed never means all
//    allowed. Kill switch keeps split off in both modes (the WFP
//    hold blocks direct egress while searching, which only-listed
//    direct traffic cannot ride), narrated by the caller. Folder
//    entries
//    and the core's self/ and xray/ spellings are refused; a bare
//    name or an absolute .exe path is the whole surface. WayOut's
//    own processes and cores are refused as entries, because
//    bypassing them would direct the app's own proofs and cores.
//
// Geo data: the preset names geosite:category-ads-all,
// geosite:private, geosite:category-ir, geoip:ir and the ext small
// file. RequiredGeoFiles names the files per shape; the caller
// must place valid copies where the core resolves assets (the
// executable folder, bin/xray, or the xray.location.asset env dir)
// and must not enable a shape whose files are missing or invalid,
// the Android GeoAssets road. Packaging today deletes geoip.dat
// and geosite.dat and verify-exe.py bans them, so integration has
// to reverse that and add geoip-only-cn-private.dat, which the
// Xray zip does not carry at all.
//
// Placement contract for the caller, Android CoreManager order
// adapted to the chain: secondary rule at position 0 exactly as
// ChainConfig builds it, then LAN guard, then the split/DNS/
// manual/preset block in mode order (bypass: process, DNS,
// manual, preset; only-listed: listed DNS, listed manual,
// listed preset, process to exit; off: DNS, manual, preset),
// then the explicit catch-all rules. Manual rules are internal
// only and process-scoped in only-listed, so neither a LAN
// guest nor an unlisted app ever takes a manual direct road. ComposeServingRules builds
// that array and validates the whole of it. The direct and
// block outbounds join after the chained exit, never first: the
// first outbound is Xray's default, and it must stay the exit.

using System.Text.Json.Nodes;

namespace WayOut.Engine;

public enum RoutingPresetMode
{
    Off,
    Iran,
    PrivateOnly,
}

public enum SplitTunnelingMode
{
    Off,
    BypassListed,
    OnlyListed,
}

/// <summary>
/// Explicit routing shape. InternalInboundTags names which internal
/// inbounds this config actually has (socks-in, tun-in, or both).
/// LanGuestInboundTag names a separate guest inbound when one
/// exists; LanGuestSharesInternalInbound says the guest instead
/// arrives on an internal tag, the current Windows LAN shape, which
/// refuses every direct feature and the guard. SplitProcesses is
/// the validated process list for SplitMode. TunDefaultRoutePresent
/// and DirectBindInterface carry the TUN loop guard for direct.
/// </summary>
public sealed record RoutingOptions(
    IReadOnlyList<string> InternalInboundTags,
    RoutingPresetMode Preset = RoutingPresetMode.Iran,
    bool IncludeLanGuard = false,
    string? LanGuestInboundTag = null,
    bool LanGuestSharesInternalInbound = false,
    SplitTunnelingMode SplitMode = SplitTunnelingMode.Off,
    IReadOnlyList<string>? SplitProcesses = null,
    bool TunDefaultRoutePresent = false,
    string? DirectBindInterface = null,
    // Manual bypass and DNS choices, parsed once at the settings
    // seam (ManualRouting.Parse, DnsPresets ids). ManualIncludeGeo
    // is the caller's geo verdict: true only when every file
    // RequiredGeoFiles names for the manual geo entries stands
    // valid; false drops the geo entries and keeps the plain
    // ones, the Android fallback, never the whole connect.
    ManualRouting.Parsed? Manual = null,
    bool ManualIncludeGeo = false,
    string RemoteDnsMode = "auto",
    string RemoteDnsCustom = "",
    string DomesticDnsMode = "system",
    string DomesticDnsCustom = "");

public sealed class RoutingRulesException(string message) : Exception(message);

public static class RoutingRules
{
    public const string DirectTag = "direct";
    public const string BlockTag = "block";

    // Android's guest tag, reserved here for the separate Windows
    // LAN inbound integration must create.
    public const string LanGuestInboundTag = "socks-lan";

    public const string GeositeFile = "geosite.dat";
    public const string GeoipFile = "geoip.dat";
    public const string SmallGeoipFile = "geoip-only-cn-private.dat";

    private const int MaxSplitProcesses = 512;
    private const int MaxProcessEntryLength = 1024;

    private static readonly IReadOnlyList<string> KnownInternalTags =
        Array.AsReadOnly(new[]
        {
            EngineConstants.LocalInboundTag, TunInbound.TunTag,
        });

    private static readonly IReadOnlyList<string> ReservedProcessNames =
        Array.AsReadOnly(new[]
        {
            "wayout", "wayout.helper", "aether", "p-xray-p", "xray",
        });

    // One preset rule, Android's table. Absent fields stay absent.
    // Private marks the two rules PrivateOnly keeps and the ones
    // expanded per internal tag with the source lock on socks-in.
    private sealed record PresetRule(
        string OutboundTag,
        string[]? Protocol = null,
        string? Port = null,
        string? Network = null,
        string[]? Domain = null,
        string[]? Ip = null,
        bool InternalOnly = false,
        bool Private = false);

    private static readonly IReadOnlyList<PresetRule> Preset =
        Array.AsReadOnly(new[]
        {
            // "Bypass bittorrent"
            new PresetRule(DirectTag, Protocol: ["bittorrent"],
                InternalOnly: true),
            // "Block udp443"
            new PresetRule(BlockTag, Port: "443", Network: "udp"),
            // "Block ads"
            new PresetRule(BlockTag, Domain: ["geosite:category-ads-all"]),
            // "Direct LAN IP"
            new PresetRule(DirectTag, Ip: ["geoip:private"],
                InternalOnly: true, Private: true),
            // "Direct LAN domains"
            new PresetRule(DirectTag, Domain: ["geosite:private"],
                InternalOnly: true, Private: true),
            // "Bypass Iran domains"
            new PresetRule(DirectTag,
                Domain: ["domain:ir", "geosite:category-ir"],
                InternalOnly: true),
            // "Bypass Iran IP"
            new PresetRule(DirectTag, Ip: ["geoip:ir"],
                InternalOnly: true),
        });

    // Blocked for LAN guests, copied exact from Android. RFC 1918
    // and unique-local are absent on purpose: private LAN
    // destinations chain to the exit. No ::ffff:0:0/96 entry, for
    // the Android reason: Xray unwraps IPv4-mapped IPv6 before
    // prefix checks, so that spelling refuses the whole config.
    private static readonly IReadOnlyList<string> GuardCidrs =
        Array.AsReadOnly(new[]
        {
            "0.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8",
            "169.254.0.0/16", "192.0.0.0/24", "192.0.2.0/24",
            "192.31.196.0/24", "192.52.193.0/24", "192.88.99.0/24",
            "192.175.48.0/24", "198.51.100.0/24", "203.0.113.0/24",
            "224.0.0.0/4", "240.0.0.0/4", "255.255.255.255/32",
            "::/96", "64:ff9b:1::/48",
            "100::/64", "2001::/32", "2001:2::/48", "2001:db8::/32",
            "2001:10::/28", "2001:20::/28", "5f00::/16",
            "fec0::/10", "fe80::/10", "ff00::/8",
            "64:ff9b::/104", "64:ff9b::6440:0/106",
            "64:ff9b::7f00:0/104", "64:ff9b::a9fe:0/112",
            "64:ff9b::c000:0/120", "64:ff9b::c000:200/120",
            "64:ff9b::c01f:c400/120", "64:ff9b::c034:c100/120",
            "64:ff9b::c058:6300/120", "64:ff9b::c0af:3000/120",
            "64:ff9b::c633:6400/120", "64:ff9b::cb00:7100/120",
            "64:ff9b::e000:0/100", "64:ff9b::f000:0/100",
            "64:ff9b::ffff:ffff/128",
            "2002:0000::/24", "2002:6440::/26", "2002:7f00::/24",
            "2002:a9fe::/32", "2002:c000:0000::/40",
            "2002:c000:0200::/40", "2002:c01f:c400::/40",
            "2002:c034:c100::/40", "2002:c058:6300::/40",
            "2002:c0af:3000::/40", "2002:c633:6400::/40",
            "2002:cb00:7100::/40", "2002:e000::/20",
            "2002:f000::/20", "2002:ffff:ffff::/48",
        });

    private sealed record Normalized(
        IReadOnlyList<string> InternalTags,
        string? GuestTag,
        IReadOnlyList<string> Processes,
        string? BindInterface)
    {
        // Preset, split, or manual entries that actually build
        // a direct rule. Manual geo entries dropped for missing
        // geo files build nothing, so they alone demand no
        // direct outbound and no TUN bind.
        public bool HasDirectFeature(RoutingOptions options) =>
            options.Preset != RoutingPresetMode.Off
            || options.SplitMode != SplitTunnelingMode.Off
            || HasManualDirect(options);
    }

    // Manual entries standing as built direct rules under the
    // geo verdict: plain entries always, geo entries only
    // while ManualIncludeGeo.
    internal static bool HasManualDirect(RoutingOptions options)
    {
        if (options.Manual is not { } manual) return false;
        return manual.DomainRules.Any(rule =>
                options.ManualIncludeGeo
                || !rule.StartsWith("geosite:",
                    StringComparison.Ordinal))
            || manual.IpRules.Any(rule =>
                options.ManualIncludeGeo
                || !rule.StartsWith("geoip:",
                    StringComparison.Ordinal));
    }

    // Manual domain scopes standing for fakedns and the
    // domestic resolver, geo-filtered, private-free.
    internal static IReadOnlyList<string> ManualDomainScopes(
        RoutingOptions options) =>
        options.Manual is { } manual
            ? ManualRouting.DirectDomainScopes(
                manual, options.ManualIncludeGeo)
            : Array.AsReadOnly(Array.Empty<string>());

    /// <summary>
    /// The geo files a shape needs beside the core before it may
    /// run, in Android GeoAssets order. Guard and split need none:
    /// the guard is explicit CIDRs and the process matcher reads
    /// the OS tables.
    /// </summary>
    public static IReadOnlyList<string> RequiredGeoFiles(RoutingOptions options)
    {
        _ = Normalize(options);
        // Preset files plus the files the manual geo entries
        // need, named whether or not ManualIncludeGeo already
        // stands: this list is how the caller reaches that
        // verdict. Manual geosite needs geosite.dat; manual
        // geoip needs geoip.dat except the exact private and
        // cn categories, which ride the small ext file
        // (ManualRouting.RewriteGeoIp). Canonical order.
        var needed = new HashSet<string>(StringComparer.Ordinal);
        if (options.Preset == RoutingPresetMode.Iran)
        {
            needed.Add(GeositeFile);
            needed.Add(GeoipFile);
            needed.Add(SmallGeoipFile);
        }
        else if (options.Preset == RoutingPresetMode.PrivateOnly)
        {
            needed.Add(GeositeFile);
            needed.Add(SmallGeoipFile);
        }
        if (options.Manual is { } manual)
        {
            if (manual.DomainRules.Any(rule => rule.StartsWith(
                    "geosite:", StringComparison.Ordinal)))
            {
                needed.Add(GeositeFile);
            }
            foreach (var rule in manual.IpRules)
            {
                if (rule is "geoip:private" or "geoip:cn")
                    needed.Add(SmallGeoipFile);
                else if (rule.StartsWith("geoip:",
                             StringComparison.Ordinal))
                    needed.Add(GeoipFile);
            }
        }
        return Array.AsReadOnly(new[]
            { GeositeFile, GeoipFile, SmallGeoipFile }
            .Where(needed.Contains).ToArray());
    }

    /// <summary>
    /// Only the files the manual geo entries need, canonical
    /// order: the caller sets ManualIncludeGeo true exactly
    /// when every one of these stands valid, separate from
    /// the preset geo verdict that may flip the preset off.
    /// </summary>
    public static IReadOnlyList<string> ManualRequiredGeoFiles(
        RoutingOptions options)
    {
        _ = Normalize(options);
        var needed = new HashSet<string>(StringComparer.Ordinal);
        if (options.Manual is { } manual)
        {
            if (manual.DomainRules.Any(rule => rule.StartsWith(
                    "geosite:", StringComparison.Ordinal)))
            {
                needed.Add(GeositeFile);
            }
            foreach (var rule in manual.IpRules)
            {
                if (rule is "geoip:private" or "geoip:cn")
                    needed.Add(SmallGeoipFile);
                else if (rule.StartsWith("geoip:",
                             StringComparison.Ordinal))
                    needed.Add(GeoipFile);
            }
        }
        return Array.AsReadOnly(new[]
            { GeositeFile, GeoipFile, SmallGeoipFile }
            .Where(needed.Contains).ToArray());
    }

    /// <summary>
    /// Refusal validation of the shape alone, for callers that want
    /// the verdict before building anything. Builders run it too.
    /// </summary>
    public static void ValidateOptions(RoutingOptions options) =>
        _ = Normalize(options);

    /// <summary>
    /// The preset rules in preset order, fresh nodes every call:
    /// JsonNode is mutable and single-parent, so Android's built
    /// once immutable array cannot be copied as a shared instance.
    /// </summary>
    public static JsonArray BuildPresetRules(RoutingOptions options)
    {
        var shape = Normalize(options);
        var rules = new JsonArray();
        if (options.Preset == RoutingPresetMode.Off)
        {
            return rules;
        }
        // Only-listed scopes the whole preset to the listed
        // processes: an unlisted app never enters the Android
        // TUN, so it must not meet the preset's blocks either.
        // The unrestricted block rules gain the internal tags
        // plus the process scope; the guest keeps only the LAN
        // guard, as in Android where the guest is not per-app.
        var onlyListed =
            options.SplitMode == SplitTunnelingMode.OnlyListed;
        foreach (var rule in Preset)
        {
            if (options.Preset == RoutingPresetMode.PrivateOnly
                && !rule.Private)
            {
                continue;
            }
            if (rule.Private)
            {
                // One copy per internal tag: the socks-in copy
                // keeps the loopback source lock, the tun-in copy
                // cannot, named adaptation 3 in the header.
                foreach (var tag in shape.InternalTags)
                {
                    rules.Add(BuildPresetRule(rule, [tag],
                        sourceLock: tag == EngineConstants.LocalInboundTag,
                        processes: onlyListed ? shape.Processes : null));
                }
            }
            else
            {
                rules.Add(BuildPresetRule(rule,
                    rule.InternalOnly || onlyListed
                        ? shape.InternalTags : null,
                    sourceLock: false,
                    processes: onlyListed ? shape.Processes : null));
            }
        }
        return rules;
    }

    private static JsonObject BuildPresetRule(
        PresetRule rule, IReadOnlyList<string>? inboundTags,
        bool sourceLock, IReadOnlyList<string>? processes = null)
    {
        // PattNG RulesBean key order, as Android emits it.
        var json = new JsonObject { ["type"] = "field" };
        if (rule.Ip != null)
        {
            json["ip"] = Strings(rule.Ip.Select(RewriteIp));
        }
        if (rule.Domain != null)
        {
            json["domain"] = Strings(rule.Domain);
        }
        if (sourceLock)
        {
            json["source"] = Strings(["127.0.0.1/32"]);
        }
        if (inboundTags != null)
        {
            json["inboundTag"] = Strings(inboundTags);
        }
        json["outboundTag"] = rule.OutboundTag;
        if (rule.Port != null)
        {
            json["port"] = rule.Port;
        }
        if (rule.Network != null)
        {
            json["network"] = rule.Network;
        }
        if (rule.Protocol != null)
        {
            json["protocol"] = Strings(rule.Protocol);
        }
        if (processes != null)
        {
            json["process"] = Strings(processes);
        }
        return json;
    }

    // PattNG's rewrite: the private (and cn) geoip categories
    // resolve from the small ext file, not geoip.dat.
    private static string RewriteIp(string entry) => entry switch
    {
        "geoip:private" => "ext:geoip-only-cn-private.dat:private",
        "geoip:cn" => "ext:geoip-only-cn-private.dat:cn",
        _ => entry,
    };

    /// <summary>
    /// The LAN guard: blocked CIDRs and localhost names from the
    /// guest inbound only, always present when a guest exists,
    /// routing on or off. Empty when the guard is not included;
    /// including it without a separate guest tag is refused.
    /// </summary>
    public static JsonArray BuildLanGuardRules(RoutingOptions options)
    {
        var shape = Normalize(options);
        var rules = new JsonArray();
        if (!options.IncludeLanGuard)
        {
            return rules;
        }
        // Normalize has already refused a guard with no separate
        // guest tag, so GuestTag is present here.
        rules.Add(new JsonObject
        {
            ["type"] = "field",
            ["ip"] = Strings(GuardCidrs),
            ["inboundTag"] = Strings([shape.GuestTag!]),
            ["outboundTag"] = BlockTag,
        });
        rules.Add(new JsonObject
        {
            ["type"] = "field",
            ["domain"] = Strings(["full:localhost", "domain:localhost"]),
            ["inboundTag"] = Strings([shape.GuestTag!]),
            ["outboundTag"] = BlockTag,
        });
        return rules;
    }

    /// <summary>
    /// The split process rule from internal inbounds only:
    /// bypass-listed sends listed processes direct, only-listed
    /// chains listed processes to the exit (the unlisted rest
    /// meets the inverted direct catch-all). Empty when off.
    /// </summary>
    public static JsonArray BuildProcessRules(RoutingOptions options)
    {
        var shape = Normalize(options);
        var rules = new JsonArray();
        if (options.SplitMode != SplitTunnelingMode.Off)
        {
            rules.Add(new JsonObject
            {
                ["type"] = "field",
                ["process"] = Strings(shape.Processes),
                ["inboundTag"] = Strings(shape.InternalTags),
                ["outboundTag"] =
                    options.SplitMode
                        == SplitTunnelingMode.BypassListed
                        ? DirectTag
                        : EngineConstants.ExitOutTag,
            });
        }
        return rules;
    }

    /// <summary>
    /// The manual bypass rules for the shape, internal tags
    /// only, geo-filtered by ManualIncludeGeo. Only-listed
    /// scopes them to the validated listed processes: an
    /// unscoped manual rule there would send unlisted apps
    /// direct by name, the one road only-listed exists to
    /// close, so the scope is built in, never optional.
    /// </summary>
    public static JsonArray BuildManualRules(RoutingOptions options)
    {
        var shape = Normalize(options);
        if (options.Manual is not { } manual)
        {
            return new JsonArray();
        }
        var rules = ManualRouting.BuildRules(
            manual, options.ManualIncludeGeo, shape.InternalTags);
        if (options.SplitMode == SplitTunnelingMode.OnlyListed)
        {
            foreach (var node in rules)
            {
                node!.AsObject()["process"] =
                    Strings(shape.Processes);
            }
        }
        return rules;
    }

    /// <summary>
    /// Guard first, then the mode order, Android CoreManager
    /// order at the manual seam: the DNS rules (guest port-53
    /// chained, internal hijack, domestic direct, resolver
    /// upstream) ahead of manual, so the hijack still answers
    /// internal DNS even for a manual resolver address, and
    /// manual ahead of the preset, so the user's explicit
    /// bypass wins over the preset's ads and UDP 443 blocks
    /// for the named destination. Bypass puts the process rule
    /// before DNS so a bypassed process is never DNS-hijacked;
    /// only-listed puts the listed-scoped DNS hijack, manual
    /// and preset before the process-to-exit rule, so a listed
    /// app's DNS is answered by the core resolver and its
    /// manual and Iran/private traffic still goes direct,
    /// while unlisted traffic falls through every scoped rule
    /// to the direct catch-all. Off is DNS, manual, preset.
    /// </summary>
    public static JsonArray BuildRules(RoutingOptions options)
    {
        _ = Normalize(options);
        var rules = new JsonArray();
        void AddAll(JsonArray built)
        {
            foreach (var rule in built)
                rules.Add(rule!.DeepClone());
        }
        AddAll(BuildLanGuardRules(options));
        switch (options.SplitMode)
        {
            case SplitTunnelingMode.BypassListed:
                AddAll(BuildProcessRules(options));
                AddAll(DnsConfig.BuildRules(options));
                AddAll(BuildManualRules(options));
                AddAll(BuildPresetRules(options));
                break;
            case SplitTunnelingMode.OnlyListed:
                AddAll(DnsConfig.BuildRules(options));
                AddAll(BuildManualRules(options));
                AddAll(BuildPresetRules(options));
                AddAll(BuildProcessRules(options));
                break;
            default:
                AddAll(DnsConfig.BuildRules(options));
                AddAll(BuildManualRules(options));
                AddAll(BuildPresetRules(options));
                break;
        }
        return rules;
    }

    /// <summary>
    /// The direct outbound: plain freedom, bound to the physical
    /// uplink when the shape names one. Caller placement: after
    /// the chained exit, never first.
    /// </summary>
    public static JsonObject DirectOutbound(RoutingOptions options)
    {
        var shape = Normalize(options);
        var outbound = new JsonObject
        {
            ["protocol"] = "freedom",
            ["tag"] = DirectTag,
        };
        if (shape.BindInterface != null)
        {
            outbound["streamSettings"] = new JsonObject
            {
                ["sockopt"] = new JsonObject
                {
                    ["interface"] = shape.BindInterface,
                },
            };
        }
        return outbound;
    }

    /// <summary>The block outbound: plain blackhole, Android shape.</summary>
    public static JsonObject BlockOutbound() => new()
    {
        ["protocol"] = "blackhole",
        ["tag"] = BlockTag,
    };

    /// <summary>
    /// Exactly the outbounds the shape's rules name, direct before
    /// block, Android serving order. A shape with no rules names
    /// no outbound, so nothing direct exists to leak through.
    /// </summary>
    public static JsonArray BuildOutbounds(RoutingOptions options)
    {
        var shape = Normalize(options);
        var outbounds = new JsonArray();
        if (shape.HasDirectFeature(options))
        {
            outbounds.Add(DirectOutbound(options));
        }
        if (options.Preset == RoutingPresetMode.Iran
            || options.IncludeLanGuard)
        {
            outbounds.Add(BlockOutbound());
        }
        // dns-out rides every serving shape: the port-53 hijack
        // exists routing on or off, Android road.
        outbounds.Add(DnsConfig.Outbound());
        return outbounds;
    }

    /// <summary>
    /// The whole serving rule array: the caller's secondary rule
    /// cloned at position 0, guard, the split/DNS/preset block,
    /// then the catch-all rules last. The secondary rule must be
    /// exactly the ChainConfig shape, field, secondary-socks to
    /// exit-node, no other keys. Caller catch-alls must be plain
    /// field rules to exit-out covering every internal tag and
    /// the guest tag when one exists, so a guest chains and
    /// nothing falls through to a default outbound by accident.
    /// Only-listed inverts the internal catch-all to direct here
    /// (a mixed internal-plus-guest catch-all splits in two, the
    /// guest half stays chained): the caller states coverage,
    /// the mode states the internal outbound, and no caller can
    /// tunnel the unlisted rest by handing over an exit catch-all.
    /// A separate guest without the guard is refused, and a guest
    /// sharing an internal tag is refused outright: the guard
    /// cannot be expressed on that shape.
    /// </summary>
    public static JsonArray ComposeServingRules(
        JsonObject secondaryRule,
        RoutingOptions options,
        IReadOnlyList<JsonObject> catchAllRules)
    {
        ArgumentNullException.ThrowIfNull(secondaryRule);
        ArgumentNullException.ThrowIfNull(catchAllRules);
        var shape = Normalize(options);
        if (options.LanGuestSharesInternalInbound)
        {
            throw new RoutingRulesException(
                "LAN guest shares an internal inbound tag; the LAN " +
                "guard cannot be expressed and direct rules would " +
                "serve the guest. Give the guest its own inbound " +
                $"({LanGuestInboundTag}) first");
        }
        if (shape.GuestTag != null && !options.IncludeLanGuard)
        {
            throw new RoutingRulesException(
                "a LAN guest inbound needs the LAN guard in every " +
                "serving shape, routing on or off");
        }
        if (shape.InternalTags.Count == 0)
        {
            throw new RoutingRulesException(
                "serving rules need at least one internal inbound tag");
        }
        RequireSecondaryRule(secondaryRule, "secondary rule");
        if (catchAllRules.Count == 0)
        {
            throw new RoutingRulesException(
                "serving rules need explicit catch-all rules to " +
                EngineConstants.ExitOutTag);
        }
        var covered = new HashSet<string>(StringComparer.Ordinal);
        foreach (var catchAll in catchAllRules)
        {
            foreach (var tag in RequireCatchAll(catchAll, shape))
            {
                covered.Add(tag);
            }
        }
        foreach (var tag in shape.InternalTags)
        {
            if (!covered.Contains(tag))
            {
                throw new RoutingRulesException(
                    $"catch-all rules do not cover internal inbound {tag}");
            }
        }
        if (shape.GuestTag != null && !covered.Contains(shape.GuestTag))
        {
            throw new RoutingRulesException(
                $"catch-all rules do not cover LAN guest inbound {shape.GuestTag}; " +
                "guest traffic must chain to the exit");
        }

        var rules = new JsonArray { secondaryRule.DeepClone() };
        foreach (var rule in BuildRules(options))
        {
            rules.Add(rule!.DeepClone());
        }
        foreach (var catchAll in catchAllRules)
        {
            if (options.SplitMode
                    != SplitTunnelingMode.OnlyListed)
            {
                rules.Add(catchAll.DeepClone());
                continue;
            }
            var tags = RequireCatchAll(catchAll, shape);
            var internalTags = tags
                .Where(tag => shape.InternalTags.Contains(tag))
                .ToList();
            var guestTags = tags
                .Where(tag => tag == shape.GuestTag).ToList();
            if (internalTags.Count > 0)
            {
                rules.Add(new JsonObject
                {
                    ["type"] = "field",
                    ["inboundTag"] = Strings(internalTags),
                    ["outboundTag"] = DirectTag,
                });
            }
            if (guestTags.Count > 0)
            {
                rules.Add(new JsonObject
                {
                    ["type"] = "field",
                    ["inboundTag"] = Strings(guestTags),
                    ["outboundTag"] = EngineConstants.ExitOutTag,
                });
            }
        }
        ValidateRules(rules, options);
        return rules;
    }

    /// <summary>
    /// Audit of a composed serving rule array against the shape:
    /// rule 0 exactly secondary to exit-node, no other secondary or
    /// exit-node rule anywhere, direct only from internal tags and
    /// only for a built feature, process entries only the validated
    /// split list in the mode's own shapes (plain process direct
    /// is bypass only, plain process exit is only-listed only,
    /// preset/DNS process scope is only-listed only), block only
    /// where the preset or guard builds it and never unrestricted
    /// in only-listed, a plain internal exit catch-all refused in
    /// only-listed and a plain internal direct catch-all refused
    /// outside it, exit-out only from internal or guest tags, and
    /// no unbuilt rule fields. This is the check ChainConfig's
    /// validator integration should run beside its own shape
    /// checks; DNS rules carry their own exact audit here; stats rules
    /// are a separate built shape refused here.
    /// </summary>
    public static void ValidateRules(JsonArray rules, RoutingOptions options)
    {
        ArgumentNullException.ThrowIfNull(rules);
        var shape = Normalize(options);
        if (rules.Count == 0)
        {
            throw new RoutingRulesException("routing rules are empty");
        }
        for (var i = 0; i < rules.Count; i++)
        {
            var rule = rules[i] as JsonObject
                ?? throw new RoutingRulesException(
                    $"routing rule {i} is not an object");
            if (i == 0)
            {
                RequireSecondaryRule(rule, "routing rule 0");
                continue;
            }
            foreach (var key in rule.Select(pair => pair.Key))
            {
                if (key is not ("type" or "ip" or "domain" or "source"
                    or "inboundTag" or "outboundTag" or "port"
                    or "network" or "protocol" or "process"))
                {
                    throw new RoutingRulesException(
                        $"routing rule {i} carries an unbuilt field: {key}");
                }
            }
            if (TextOf(rule["type"]) != "field")
            {
                throw new RoutingRulesException(
                    $"routing rule {i} is not a field rule");
            }
            var outbound = TextOf(rule["outboundTag"]);
            var inbound = InboundTagsOf(rule, i);
            if (inbound != null
                && inbound.Contains(EngineConstants.SecondarySocksTag))
            {
                throw new RoutingRulesException(
                    $"routing rule {i} names the secondary inbound; " +
                    "only rule 0 may, and only to exit-node");
            }
            var process = rule["process"] == null
                ? null
                : StringsOf(rule["process"], $"routing rule {i} process");
            // Manual scopes standing bring the domestic direct
            // rule in either routing state, Android
            // DnsConfig.buildRules(routingActive,
            // hasManualDirect) shape.
            var hasManualScopes =
                ManualDomainScopes(options).Count > 0;
            switch (outbound)
            {
                case DirectTag:
                    if (inbound == null || inbound.Count == 0
                        || inbound.Any(tag =>
                            !shape.InternalTags.Contains(tag)
                            && !(tag == DnsConfig.DomesticTag
                                && (options.Preset
                                        == RoutingPresetMode.Iran
                                    || hasManualScopes))))
                    {
                        throw new RoutingRulesException(
                            $"routing rule {i} goes direct from outside " +
                            "the internal inbounds; direct is internal only, " +
                            "never secondary and never a LAN guest");
                    }
                    if (process != null)
                    {
                        if (process.Any(entry =>
                                !shape.Processes.Contains(entry,
                                    StringComparer.OrdinalIgnoreCase)))
                        {
                            throw new RoutingRulesException(
                                $"routing rule {i} process entries are not " +
                                "the validated split list");
                        }
                        // A plain process-to-direct rule is the
                        // bypass shape; in only-listed a listed
                        // process goes direct only through a
                        // preset match, never plainly.
                        var plainProcess = rule.Count == 4;
                        if (plainProcess
                            && options.SplitMode
                                != SplitTunnelingMode.BypassListed)
                        {
                            throw new RoutingRulesException(
                                $"routing rule {i} sends listed " +
                                "processes direct plainly outside " +
                                "bypass mode");
                        }
                        if (!plainProcess
                            && options.SplitMode
                                != SplitTunnelingMode.OnlyListed)
                        {
                            throw new RoutingRulesException(
                                $"routing rule {i} scopes a direct " +
                                "match to processes outside " +
                                "only-listed mode");
                        }
                    }
                    else if (rule.Count == 3
                        && inbound!.Any(tag =>
                            shape.InternalTags.Contains(tag)))
                    {
                        // Plain internal direct is the only-listed
                        // inverted catch-all, nothing else.
                        if (options.SplitMode
                                != SplitTunnelingMode.OnlyListed)
                        {
                            throw new RoutingRulesException(
                                $"routing rule {i} is a plain " +
                                "internal direct catch-all outside " +
                                "only-listed mode");
                        }
                    }
                    else if (options.Preset == RoutingPresetMode.Off
                        && !HasManualDirect(options)
                        && !hasManualScopes)
                    {
                        throw new RoutingRulesException(
                            $"routing rule {i} goes direct with no preset " +
                            "or manual list built; that is not a built shape");
                    }
                    // A direct match in only-listed is
                    // process-scoped or it is a leak: preset
                    // and manual matches alike. The plain
                    // count-3 shapes (domestic rule, inverted
                    // catch-all) are the only unscoped direct.
                    if (options.SplitMode
                            == SplitTunnelingMode.OnlyListed
                        && process == null && rule.Count != 3)
                    {
                        throw new RoutingRulesException(
                            $"routing rule {i} matches direct " +
                            "unscoped in only-listed mode; " +
                            "unlisted apps would take it");
                    }
                    RequireBuiltValues(rule, i, outbound, process != null);
                    RequireOptionBoundDirectValues(rule, i, options);
                    break;
                case BlockTag:
                    if (process != null
                        && (options.SplitMode
                                != SplitTunnelingMode.OnlyListed
                            || options.Preset
                                != RoutingPresetMode.Iran
                            || process.Any(entry =>
                                !shape.Processes.Contains(entry,
                                    StringComparer.OrdinalIgnoreCase))))
                    {
                        throw new RoutingRulesException(
                            $"routing rule {i} carries process entries " +
                            "to block outside the only-listed Iran " +
                            "preset scope");
                    }
                    if (inbound == null)
                    {
                        if (options.Preset != RoutingPresetMode.Iran
                            || options.SplitMode
                                == SplitTunnelingMode.OnlyListed)
                        {
                            throw new RoutingRulesException(
                                $"routing rule {i} blocks unrestricted " +
                                "with no Iran preset built, or in " +
                                "only-listed where the unlisted rest " +
                                "must never meet the preset");
                        }
                    }
                    else if (inbound.Any(tag =>
                        !shape.InternalTags.Contains(tag)
                        && tag != shape.GuestTag))
                    {
                        throw new RoutingRulesException(
                            $"routing rule {i} blocks from an unbuilt inbound");
                    }
                    else if (options.Preset != RoutingPresetMode.Iran
                        && (!options.IncludeLanGuard
                            || inbound.Any(tag => tag != shape.GuestTag)))
                    {
                        // Without the Iran preset the only built
                        // block is the guard, guest-scoped only.
                        throw new RoutingRulesException(
                            $"routing rule {i} blocks with no preset " +
                            "or guard built for that inbound");
                    }
                    // Preset blocks in only-listed are
                    // process-scoped; only the guest guard
                    // blocks unscoped there.
                    if (options.SplitMode
                            == SplitTunnelingMode.OnlyListed
                        && process == null
                        && (inbound == null
                            || inbound.Any(tag =>
                                tag != shape.GuestTag)))
                    {
                        throw new RoutingRulesException(
                            $"routing rule {i} blocks unscoped " +
                            "in only-listed mode; the unlisted " +
                            "rest must never meet the preset");
                    }
                    RequireBuiltValues(rule, i, outbound, process != null);
                    break;
                case EngineConstants.ExitOutTag:
                    if (process != null
                        && (options.SplitMode
                                != SplitTunnelingMode.OnlyListed
                            || rule.Count != 4
                            || process.Any(entry =>
                                !shape.Processes.Contains(entry,
                                    StringComparer.OrdinalIgnoreCase))))
                    {
                        throw new RoutingRulesException(
                            $"routing rule {i} carries process entries " +
                            "to the exit outside the plain " +
                            "only-listed shape");
                    }
                    if (process == null && rule.Count == 3
                        && inbound != null
                        && inbound.Any(tag =>
                            shape.InternalTags.Contains(tag))
                        && options.SplitMode
                            == SplitTunnelingMode.OnlyListed)
                    {
                        throw new RoutingRulesException(
                            $"routing rule {i} is a plain internal " +
                            "exit catch-all in only-listed mode; " +
                            "it would tunnel the unlisted rest");
                    }
                    if (inbound == null || inbound.Count == 0
                        || inbound.Any(tag =>
                            !shape.InternalTags.Contains(tag)
                            && tag != shape.GuestTag
                            && tag != DnsConfig.ModuleTag))
                    {
                        throw new RoutingRulesException(
                            $"routing rule {i} chains from outside the " +
                            "internal and guest inbounds");
                    }
                    RequireBuiltValues(rule, i, outbound, process != null);
                    break;
                case DnsConfig.DnsOutTag:
                    // Generic hijack (split off or bypass, where
                    // the bypass rule already took listed DNS
                    // direct) or listed-scoped hijack
                    // (only-listed; unlisted DNS falls to the
                    // direct catch-all, never hijacked).
                    var dnsShapeOk = inbound != null
                        && inbound.Count > 0
                        && inbound.All(tag =>
                            shape.InternalTags.Contains(tag))
                        && TextOf(rule["port"]) == "53"
                        && (process == null
                            ? rule.Count == 4
                                && options.SplitMode
                                    != SplitTunnelingMode.OnlyListed
                            : rule.Count == 5
                                && options.SplitMode
                                    == SplitTunnelingMode.OnlyListed
                                && process.All(entry =>
                                    shape.Processes.Contains(entry,
                                        StringComparer
                                            .OrdinalIgnoreCase)));
                    if (!dnsShapeOk)
                    {
                        throw new RoutingRulesException(
                            $"routing rule {i} is not the built " +
                            "port-53 DNS hijack from internal inbounds");
                    }
                    break;
                default:
                    throw new RoutingRulesException(
                        $"routing rule {i} outbound " +
                        $"{outbound ?? "<missing>"} is not a built routing outbound");
            }
        }
    }

    // ChainConfig runs the same value audit on a config whose
    // routing options it cannot recover: direct, block and
    // exit-out match values are built shapes or refused, while
    // the option-dependent tag audit stays in ValidateRules.
    internal static void ValidateBuiltRuleValues(
        JsonObject rule, int index, string outbound) =>
        RequireBuiltValues(rule, index, outbound,
            rule["process"] is not null);

    // A domain value the builders can emit: a preset string,
    // or a manual entry that re-parses as exactly itself.
    internal static bool IsBuiltDirectDomainValue(string value)
    {
        if (value is "geosite:private" or "domain:ir"
            or "geosite:category-ir")
        {
            return true;
        }
        var parsed = ManualRouting.Parse(value);
        return parsed.Invalid.Count == 0
            && parsed.IpRules.Count == 0
            && parsed.DomainRules.Count == 1
            && parsed.DomainRules[0] == value;
    }

    // An ip value the builders can emit: a preset string, or
    // a manual entry that re-parses as exactly itself after
    // reversing the ext small-file rewrite. Any other ext:
    // spelling is unbuilt and refused.
    internal static bool IsBuiltDirectIpValue(string value)
    {
        var reversed = value switch
        {
            "ext:geoip-only-cn-private.dat:private" =>
                "geoip:private",
            "ext:geoip-only-cn-private.dat:cn" => "geoip:cn",
            _ => value,
        };
        if (reversed.StartsWith("ext:",
                StringComparison.Ordinal))
        {
            return false;
        }
        var parsed = ManualRouting.Parse(reversed);
        return parsed.Invalid.Count == 0
            && parsed.DomainRules.Count == 0
            && parsed.IpRules.Count == 1
            && parsed.IpRules[0] == reversed;
    }

    // Option-bound half of the direct audit ValidateRules
    // runs and ChainConfig cannot: match values must be ones
    // this shape actually builds, the preset's for its mode
    // or the manual list's under the geo verdict. A
    // manual-looking value with no manual list standing, or
    // a preset value with the preset off, is refused here
    // even though it re-parses clean.
    private static void RequireOptionBoundDirectValues(
        JsonObject rule, int index, RoutingOptions options)
    {
        IReadOnlyList<string> Values(string key) => rule[key] == null
            ? []
            : StringsOf(rule[key], $"routing rule {index} {key}");
        var ip = Values("ip");
        var domain = Values("domain");
        var source = Values("source");
        var protocol = Values("protocol");
        if (ip.Count == 0 && domain.Count == 0
            && protocol.Count == 0)
        {
            return;
        }
        var allowedDomains = new HashSet<string>(
            StringComparer.Ordinal);
        var allowedIps = new HashSet<string>(
            StringComparer.Ordinal);
        if (options.Preset == RoutingPresetMode.Iran)
        {
            allowedDomains.UnionWith(
                ["geosite:private", "domain:ir",
                 "geosite:category-ir"]);
            allowedIps.UnionWith(
                ["ext:geoip-only-cn-private.dat:private",
                 "geoip:ir"]);
        }
        else if (options.Preset == RoutingPresetMode.PrivateOnly)
        {
            allowedDomains.Add("geosite:private");
            allowedIps.Add(
                "ext:geoip-only-cn-private.dat:private");
        }
        if (options.Manual is { } manual)
        {
            foreach (var value in manual.DomainRules)
            {
                if (options.ManualIncludeGeo
                    || !value.StartsWith("geosite:",
                        StringComparison.Ordinal))
                {
                    allowedDomains.Add(value);
                }
            }
            foreach (var value in manual.IpRules)
            {
                if (options.ManualIncludeGeo
                    || !value.StartsWith("geoip:",
                        StringComparison.Ordinal))
                {
                    allowedIps.Add(ManualRouting.RewriteGeoIp(value));
                }
            }
        }
        var sourceOk = source.Count == 0
            || options.Preset != RoutingPresetMode.Off
                && ip.All(value => value ==
                    "ext:geoip-only-cn-private.dat:private")
                && domain.All(value => value == "geosite:private")
                && (ip.Count > 0 || domain.Count > 0);
        if (domain.Any(value => !allowedDomains.Contains(value))
            || ip.Any(value => !allowedIps.Contains(value))
            || (protocol.Count > 0
                && options.Preset != RoutingPresetMode.Iran)
            || !sourceOk)
        {
            throw new RoutingRulesException(
                $"routing rule {index} direct match values are " +
                "not built by this routing shape");
        }
    }

    // Value audit beside the tag audit: a direct rule naming
    // 0.0.0.0/0 from an internal tag is still not a built shape.
    // Match values must be the preset's or guard's own strings.
    private static void RequireBuiltValues(
        JsonObject rule, int index, string outbound, bool hasProcess)
    {
        IReadOnlyList<string> Values(string key) => rule[key] == null
            ? []
            : StringsOf(rule[key], $"routing rule {index} {key}");
        void Refuse(string field) => throw new RoutingRulesException(
            $"routing rule {index} {field} values are not a built shape");
        var ip = Values("ip");
        var domain = Values("domain");
        var source = Values("source");
        var protocol = Values("protocol");
        var port = TextOf(rule["port"]);
        var network = TextOf(rule["network"]);
        if ((rule["port"] != null && port == null)
            || (rule["network"] != null && network == null))
        {
            Refuse("port or network");
        }
        switch (outbound)
        {
            case DirectTag when hasProcess && rule.Count == 4:
                // Plain bypass process rule: no match fields.
                if (ip.Count > 0 || domain.Count > 0 || source.Count > 0
                    || protocol.Count > 0 || port != null || network != null)
                {
                    Refuse("process rule match");
                }
                break;
            case DirectTag when rule.Count == 3:
                // domestic-dns to direct, or the only-listed
                // inverted catch-all: plain, no match fields.
                if (ip.Count > 0 || domain.Count > 0
                    || source.Count > 0 || protocol.Count > 0
                    || port != null || network != null)
                {
                    Refuse("domestic DNS match");
                }
                break;
            case DirectTag:
                // Match values are the preset's own strings or
                // manual entries proven by re-parse: each value
                // fed back through ManualRouting.Parse must
                // come out as exactly itself, the ext rewrite
                // reversed first for ip values. Anything else
                // is an unbuilt direct match, 0.0.0.0/0
                // included unless the user literally entered
                // it, in which case it parses as itself and
                // stands as their explicit order. Built rules
                // never mix domain and ip, and the bittorrent
                // protocol rule carries no other match.
                if (ip.Any(value => !IsBuiltDirectIpValue(value))
                    || domain.Any(value =>
                        !IsBuiltDirectDomainValue(value))
                    || ip.Distinct(StringComparer.Ordinal).Count()
                        != ip.Count
                    || domain.Distinct(StringComparer.Ordinal).Count()
                        != domain.Count
                    || (ip.Count > 0 && domain.Count > 0)
                    || source.Any(value => value != "127.0.0.1/32")
                    || protocol.Any(value => value != "bittorrent")
                    || (protocol.Count > 0
                        && (ip.Count > 0 || domain.Count > 0
                            || source.Count > 0))
                    || port != null || network != null
                    || (ip.Count == 0 && domain.Count == 0
                        && protocol.Count == 0))
                {
                    Refuse("direct match");
                }
                break;
            case BlockTag:
                if (ip.Any(value => !GuardCidrs.Contains(value))
                    || domain.Any(value => value is not
                        ("geosite:category-ads-all" or "full:localhost"
                            or "domain:localhost"))
                    || source.Count > 0 || protocol.Count > 0
                    || (port != null && (port != "443" || network != "udp"))
                    || (network != null && (network != "udp" || port != "443"))
                    || (ip.Count == 0 && domain.Count == 0 && port == null))
                {
                    Refuse("block match");
                }
                break;
            default:
                // exit-out shapes: plain catch-all, guest port-53
                // chained, dns-module upstream plain, plain
                // only-listed process rule. Nothing else.
                var plain = rule.Count == 3;
                var guestDns = rule.Count == 4 && port == "53"
                    && !hasProcess;
                var processPlain = rule.Count == 4 && hasProcess
                    && port == null;
                if ((!plain && !guestDns && !processPlain)
                    || ip.Count > 0
                    || domain.Count > 0 || source.Count > 0
                    || protocol.Count > 0 || network != null
                    || (port != null && port != "53"))
                {
                    Refuse("catch-all match");
                }
                break;
        }
    }

    /// <summary>
    /// The preset's direct domain scopes, preset order, distinct:
    /// the strings a future DNS section scopes domestic servers
    /// to, taken from here so they live in one place, Android road.
    /// </summary>
    public static IReadOnlyList<string> DirectDomains() =>
        Array.AsReadOnly(Preset
            .Where(rule => rule.OutboundTag == DirectTag)
            .SelectMany(rule => rule.Domain ?? Array.Empty<string>())
            .Distinct(StringComparer.Ordinal)
            .ToArray());

    /// <summary>Direct domain rules as separate lists, preset order.</summary>
    public static IReadOnlyList<IReadOnlyList<string>> DirectRuleDomains() =>
        Array.AsReadOnly(Preset
            .Where(rule => rule.OutboundTag == DirectTag
                && rule.Domain is { Length: > 0 })
            .Select(rule => (IReadOnlyList<string>)
                Array.AsReadOnly(rule.Domain!.ToArray()))
            .ToArray());

    /// <summary>
    /// Validated, normalized split process entries: trimmed, path
    /// separators as slashes for the core matcher, duplicates
    /// dropped case-insensitively, order kept. A bare .exe name
    /// matches that executable name anywhere; an absolute path
    /// matches only that file. Everything else is refused, never
    /// repaired into a guess.
    /// </summary>
    public static IReadOnlyList<string> ValidateSplitProcesses(
        IReadOnlyList<string> processes)
    {
        ArgumentNullException.ThrowIfNull(processes);
        if (processes.Count > MaxSplitProcesses)
        {
            throw new RoutingRulesException(
                $"split process list holds more than {MaxSplitProcesses} entries");
        }
        var normalized = new List<string>();
        var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        foreach (var raw in processes)
        {
            var entry = ValidateProcessEntry(raw);
            if (seen.Add(entry))
            {
                normalized.Add(entry);
            }
        }
        return Array.AsReadOnly(normalized.ToArray());
    }

    private static string ValidateProcessEntry(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw))
        {
            throw new RoutingRulesException("split process entry is empty");
        }
        var entry = raw.Trim().Replace('\\', '/');
        if (entry.Length > MaxProcessEntryLength
            || entry.Any(c => char.IsControl(c)
                || c is '*' or '?' or '<' or '>' or '|' or '"'))
        {
            throw new RoutingRulesException(
                $"split process entry {raw} is not a plain executable name or path");
        }
        var lower = entry.ToLowerInvariant();
        if (lower is "self/" or "xray/" or "self" or "xray")
        {
            throw new RoutingRulesException(
                $"split process entry {raw} names the core itself; refused");
        }
        if (entry.EndsWith('/'))
        {
            throw new RoutingRulesException(
                $"split process entry {raw} is a folder; " +
                "name the executable, not its folder");
        }
        string fileName;
        if (entry.Contains('/'))
        {
            var absolute = entry.Length > 3
                && char.IsAsciiLetter(entry[0]) && entry[1] == ':'
                && entry[2] == '/';
            var unc = entry.StartsWith("//", StringComparison.Ordinal)
                && entry.Length > 2 && entry[2] != '/';
            if (!absolute && !unc)
            {
                throw new RoutingRulesException(
                    $"split process entry {raw} is a relative path; " +
                    "use a bare .exe name or an absolute path");
            }
            var segments = entry.Split('/',
                StringSplitOptions.RemoveEmptyEntries);
            if (segments.Any(segment => segment is "." or ".."))
            {
                throw new RoutingRulesException(
                    $"split process entry {raw} carries a dot segment; refused");
            }
            fileName = segments[^1];
        }
        else
        {
            if (entry.Contains(':'))
            {
                throw new RoutingRulesException(
                    $"split process entry {raw} is not a plain executable name");
            }
            fileName = entry;
        }
        if (!fileName.EndsWith(".exe", StringComparison.OrdinalIgnoreCase)
            || fileName.Length <= 4)
        {
            throw new RoutingRulesException(
                $"split process entry {raw} does not name an .exe file");
        }
        var stem = fileName[..^4].ToLowerInvariant();
        if (ReservedProcessNames.Contains(stem))
        {
            throw new RoutingRulesException(
                $"split process entry {raw} names WayOut or its cores; " +
                "bypassing them would direct the app's own traffic");
        }
        return entry;
    }

    private static Normalized Normalize(RoutingOptions options)
    {
        ArgumentNullException.ThrowIfNull(options);
        if (!Enum.IsDefined(options.Preset)
            || !Enum.IsDefined(options.SplitMode))
        {
            throw new RoutingRulesException(
                "routing preset or split mode is not a known value");
        }
        if (options.InternalInboundTags == null)
        {
            throw new RoutingRulesException(
                "internal inbound tags are missing");
        }
        var internalTags = new List<string>();
        foreach (var tag in KnownInternalTags)
        {
            if (options.InternalInboundTags.Contains(tag))
            {
                internalTags.Add(tag);
            }
        }
        foreach (var tag in options.InternalInboundTags)
        {
            if (!KnownInternalTags.Contains(tag))
            {
                throw new RoutingRulesException(
                    $"internal inbound tag {tag ?? "<missing>"} is not a " +
                    "Windows internal inbound (socks-in or tun-in); " +
                    "secondary and guest tags can never be internal");
            }
        }
        if (internalTags.Count != options.InternalInboundTags.Count)
        {
            throw new RoutingRulesException(
                "internal inbound tags repeat");
        }
        if (internalTags.Count == 0)
        {
            throw new RoutingRulesException(
                "routing needs at least one internal inbound tag; " +
                "the DNS hijack has no inbound to scope to without one");
        }

        var guestTag = options.LanGuestInboundTag;
        if (guestTag != null)
        {
            if (string.IsNullOrWhiteSpace(guestTag)
                || guestTag != guestTag.Trim()
                || guestTag.Any(char.IsControl)
                || KnownInternalTags.Contains(guestTag)
                || guestTag is EngineConstants.SecondarySocksTag
                    or EngineConstants.ExitNodeTag
                    or EngineConstants.AetherEntryTag
                    or EngineConstants.ExitOutTag
                    or DirectTag or BlockTag or "api-in"
                    or DnsConfig.DnsOutTag or DnsConfig.ModuleTag
                    or DnsConfig.DomesticTag
                || guestTag.StartsWith("test-in-",
                    StringComparison.Ordinal))
            {
                throw new RoutingRulesException(
                    $"LAN guest inbound tag {guestTag} collides with " +
                    "an internal, secondary or built tag");
            }
            if (options.LanGuestSharesInternalInbound)
            {
                throw new RoutingRulesException(
                    "LAN guest cannot both share an internal inbound " +
                    "and name a separate guest tag");
            }
        }
        if (options.IncludeLanGuard && guestTag == null)
        {
            throw new RoutingRulesException(
                "the LAN guard needs a separate LAN guest inbound " +
                $"tag ({LanGuestInboundTag}); on a shared internal " +
                "tag it would block internal traffic instead");
        }

        var processes = options.SplitProcesses == null
            ? Array.AsReadOnly(Array.Empty<string>())
            : ValidateSplitProcesses(options.SplitProcesses);
        if (options.SplitMode == SplitTunnelingMode.Off
            && processes.Count > 0)
        {
            throw new RoutingRulesException(
                "split processes are listed while split tunneling " +
                "is off; refusing to silently ignore them");
        }
        if (options.SplitMode != SplitTunnelingMode.Off
            && processes.Count == 0)
        {
            throw new RoutingRulesException(
                "split tunneling is on with no processes listed");
        }

        ValidateManualAndDns(options);
        var hasDirectFeature = options.Preset != RoutingPresetMode.Off
            || options.SplitMode != SplitTunnelingMode.Off
            || HasManualDirect(options);
        if (hasDirectFeature && internalTags.Count == 0)
        {
            throw new RoutingRulesException(
                "direct routing needs at least one internal inbound tag");
        }
        if (hasDirectFeature && options.LanGuestSharesInternalInbound)
        {
            throw new RoutingRulesException(
                "LAN guest shares an internal inbound tag, so direct " +
                "rules would serve the guest direct; give the guest " +
                $"its own inbound ({LanGuestInboundTag}) first");
        }
        if (internalTags.Contains(TunInbound.TunTag)
            && !options.TunDefaultRoutePresent)
        {
            throw new RoutingRulesException(
                "tun-in is internal but TunDefaultRoutePresent is " +
                "false; the shape contradicts itself");
        }
        string? bind = null;
        if (options.DirectBindInterface != null)
        {
            bind = options.DirectBindInterface.Trim();
            if (bind.Length == 0 || bind.Any(char.IsControl)
                || string.Equals(bind, TunInbound.AdapterName,
                    StringComparison.OrdinalIgnoreCase))
            {
                throw new RoutingRulesException(
                    "direct bind interface names no physical uplink; " +
                    "direct egress would loop into the TUN");
            }
        }
        if (hasDirectFeature && options.TunDefaultRoutePresent
            && bind == null)
        {
            throw new RoutingRulesException(
                "direct routing beside a TUN default route needs " +
                "the physical uplink interface to bind direct " +
                "egress outside the TUN; refusing a looping shape");
        }
        return new Normalized(
            Array.AsReadOnly(internalTags.ToArray()),
            guestTag, processes, bind);
    }

    // The parsed manual list and DNS choices, refused whole
    // when hand-built past the parsers: every manual value
    // must re-parse as exactly itself, distinct, inside the
    // entry cap, so no builder ever emits a value the core
    // or the validators would refuse beside live traffic.
    // DNS custom text is bounded; the parser caps govern
    // effect and invalid lines are the UI's to show, never a
    // connect failure. Null modes and customs read as the
    // defaults, the settings road.
    private static void ValidateManualAndDns(RoutingOptions options)
    {
        const int maxDnsCustomLength = 8192;
        if ((options.RemoteDnsCustom?.Length ?? 0)
                > maxDnsCustomLength
            || (options.DomesticDnsCustom?.Length ?? 0)
                > maxDnsCustomLength
            || (options.RemoteDnsMode?.Length ?? 0) > 64
            || (options.DomesticDnsMode?.Length ?? 0) > 64)
        {
            throw new RoutingRulesException(
                "DNS choice text is longer than a built shape carries");
        }
        if (options.Manual is not { } manual)
        {
            return;
        }
        if (manual.DomainRules is null || manual.IpRules is null
            || manual.Invalid is null)
        {
            throw new RoutingRulesException(
                "manual bypass list is missing its parsed shape");
        }
        if (manual.DomainRules.Count + manual.IpRules.Count
            > ManualRouting.MaxEntries)
        {
            throw new RoutingRulesException(
                $"manual bypass list holds more than {ManualRouting.MaxEntries} entries");
        }
        if (manual.DomainRules.Distinct(StringComparer.Ordinal).Count()
                != manual.DomainRules.Count
            || manual.IpRules.Distinct(StringComparer.Ordinal).Count()
                != manual.IpRules.Count
            || manual.DomainRules.Any(value =>
                string.IsNullOrEmpty(value)
                || !IsBuiltDirectDomainValue(value)
                || value.StartsWith("ext:",
                    StringComparison.Ordinal))
            || manual.IpRules.Any(value =>
                string.IsNullOrEmpty(value)
                || value.StartsWith("ext:",
                    StringComparison.Ordinal)
                || !IsBuiltDirectIpValue(
                    ManualRouting.RewriteGeoIp(value))))
        {
            throw new RoutingRulesException(
                "manual bypass entries are not parsed manual values");
        }
    }

    private static void RequireSecondaryRule(JsonObject rule, string what)
    {
        var inbound = rule["inboundTag"] as JsonArray;
        if (rule.Count != 3
            || TextOf(rule["type"]) != "field"
            || inbound is not { Count: 1 }
            || TextOf(inbound[0]) != EngineConstants.SecondarySocksTag
            || TextOf(rule["outboundTag"]) != EngineConstants.ExitNodeTag)
        {
            throw new RoutingRulesException(
                $"{what} must be exactly the secondary rule: field, " +
                "secondary-socks to exit-node, no other keys, at " +
                "position 0 ahead of every routing rule");
        }
    }

    private static IReadOnlyList<string> RequireCatchAll(
        JsonObject rule, Normalized shape)
    {
        ArgumentNullException.ThrowIfNull(rule);
        var inbound = InboundTagsOf(rule, -1);
        if (rule.Count != 3
            || TextOf(rule["type"]) != "field"
            || TextOf(rule["outboundTag"]) != EngineConstants.ExitOutTag
            || inbound == null || inbound.Count == 0
            || inbound.Any(tag => !shape.InternalTags.Contains(tag)
                && tag != shape.GuestTag))
        {
            throw new RoutingRulesException(
                "catch-all rules must be plain field rules from " +
                "internal or guest inbounds to " +
                EngineConstants.ExitOutTag + ", no other keys");
        }
        return inbound;
    }

    private static IReadOnlyList<string>? InboundTagsOf(
        JsonObject rule, int index)
    {
        if (rule["inboundTag"] == null)
        {
            return null;
        }
        var tags = StringsOf(rule["inboundTag"],
            index >= 0 ? $"routing rule {index} inboundTag" : "catch-all inboundTag");
        if (tags.Distinct(StringComparer.Ordinal).Count() != tags.Count)
        {
            throw new RoutingRulesException(
                "inboundTag repeats a tag");
        }
        return tags;
    }

    private static IReadOnlyList<string> StringsOf(JsonNode? node, string what)
    {
        if (node is not JsonArray array)
        {
            throw new RoutingRulesException($"{what} is not an array");
        }
        var values = new List<string>();
        foreach (var item in array)
        {
            values.Add(TextOf(item)
                ?? throw new RoutingRulesException(
                    $"{what} holds a non-string entry"));
        }
        return values;
    }

    private static JsonArray Strings(IEnumerable<string> values)
    {
        var array = new JsonArray();
        foreach (var value in values)
        {
            array.Add(JsonValue.Create(value));
        }
        return array;
    }

    private static string? TextOf(JsonNode? node) =>
        node is JsonValue value && value.TryGetValue<string>(out var text)
            ? text
            : null;
}
