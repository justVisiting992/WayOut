// SPDX-License-Identifier: AGPL-3.0-only
// Routing foundation tests: pure JSON shapes and refusals, no cores,
// no geo files, no network. Order, tags and the guest and secondary
// locks are the contract; exact preset fields pin the Android copy.
using System.Text.Json.Nodes;
using WayOut.Engine;
using Xunit;

namespace WayOut.Core.Tests;

public class RoutingRulesTests
{
    private static RoutingOptions SocksOnly(
        RoutingPresetMode preset = RoutingPresetMode.Iran) =>
        new([EngineConstants.LocalInboundTag], Preset: preset);

    private static RoutingOptions BothWithGuest() => new(
        [TunInbound.TunTag, EngineConstants.LocalInboundTag],
        Preset: RoutingPresetMode.Iran,
        IncludeLanGuard: true,
        LanGuestInboundTag: RoutingRules.LanGuestInboundTag,
        SplitMode: SplitTunnelingMode.BypassListed,
        SplitProcesses: ["chrome.exe"],
        TunDefaultRoutePresent: true,
        DirectBindInterface: "Ethernet");

    private static JsonObject SecondaryRule() => new()
    {
        ["type"] = "field",
        ["inboundTag"] = new JsonArray { EngineConstants.SecondarySocksTag },
        ["outboundTag"] = EngineConstants.ExitNodeTag,
    };

    private static JsonObject CatchAll(string inboundTag) => new()
    {
        ["type"] = "field",
        ["inboundTag"] = new JsonArray { inboundTag },
        ["outboundTag"] = EngineConstants.ExitOutTag,
    };

    private static List<JsonObject> Objects(JsonArray rules) =>
        rules.Select(rule => rule!.AsObject()).ToList();

    private static string Out(JsonObject rule) =>
        rule["outboundTag"]!.GetValue<string>();

    private static List<string> Strings(JsonObject rule, string key) =>
        rule[key]!.AsArray().Select(node => node!.GetValue<string>()).ToList();

    private static List<string>? Inbound(JsonObject rule) =>
        rule["inboundTag"] == null ? null : Strings(rule, "inboundTag");

    [Fact]
    public void IranPresetSocksOnlyMatchesAndroidOrderAndFields()
    {
        var rules = Objects(RoutingRules.BuildPresetRules(SocksOnly()));
        Assert.Equal(7, rules.Count);
        Assert.Equal(
            ["direct", "block", "block", "direct", "direct", "direct", "direct"],
            rules.Select(Out));

        // Bittorrent direct, internal only.
        Assert.Equal(["bittorrent"], Strings(rules[0], "protocol"));
        Assert.Equal(["socks-in"], Inbound(rules[0]));

        // UDP 443 and ads block stay unrestricted, Android shape, so
        // a LAN guest is covered too. Rule 0 secondary is the lock
        // that keeps Aether egress out of their reach.
        Assert.Null(Inbound(rules[1]));
        Assert.Equal("443", rules[1]["port"]!.GetValue<string>());
        Assert.Equal("udp", rules[1]["network"]!.GetValue<string>());
        Assert.Null(Inbound(rules[2]));
        Assert.Equal(["geosite:category-ads-all"], Strings(rules[2], "domain"));

        // Private IP carries PattNG's ext rewrite and the loopback
        // source lock on socks-in.
        Assert.Equal(["ext:geoip-only-cn-private.dat:private"],
            Strings(rules[3], "ip"));
        Assert.Equal(["127.0.0.1/32"], Strings(rules[3], "source"));
        Assert.Equal(["socks-in"], Inbound(rules[3]));
        Assert.Equal(["geosite:private"], Strings(rules[4], "domain"));
        Assert.Equal(["127.0.0.1/32"], Strings(rules[4], "source"));

        Assert.Equal(["domain:ir", "geosite:category-ir"],
            Strings(rules[5], "domain"));
        Assert.Equal(["socks-in"], Inbound(rules[5]));
        Assert.Equal(["geoip:ir"], Strings(rules[6], "ip"));
        Assert.Equal(["socks-in"], Inbound(rules[6]));

        Assert.Equal(
            ["geosite.dat", "geoip.dat", "geoip-only-cn-private.dat"],
            RoutingRules.RequiredGeoFiles(SocksOnly()));
        Assert.Equal(
            ["geosite:private", "domain:ir", "geosite:category-ir"],
            RoutingRules.DirectDomains());
    }

    [Fact]
    public void BothInternalTagsExpandPrivateRulesAndBindDirect()
    {
        var options = BothWithGuest();
        var preset = Objects(RoutingRules.BuildPresetRules(options));
        // Seven preset rules, the two private ones once per tag.
        Assert.Equal(9, preset.Count);
        var privateIp = preset
            .Where(rule => rule["ip"] != null
                && Strings(rule, "ip")[0].StartsWith(
                    "ext:geoip-only-cn-private", StringComparison.Ordinal))
            .ToList();
        Assert.Equal(2, privateIp.Count);
        // Canonical internal order socks-in then tun-in, whatever
        // order the caller listed.
        Assert.Equal(["socks-in"], Inbound(privateIp[0]));
        Assert.Equal(["127.0.0.1/32"], Strings(privateIp[0], "source"));
        Assert.Equal(["tun-in"], Inbound(privateIp[1]));
        Assert.Null(privateIp[1]["source"]);
        // Non-private direct rules name both internal tags at once.
        var iranIp = preset[^1];
        Assert.Equal(["geoip:ir"], Strings(iranIp, "ip"));
        Assert.Equal(["socks-in", "tun-in"], Inbound(iranIp));

        // Direct freedom binds to the physical uplink beside TUN.
        var direct = RoutingRules.DirectOutbound(options);
        Assert.Equal("freedom", direct["protocol"]!.GetValue<string>());
        Assert.Equal("direct", direct["tag"]!.GetValue<string>());
        Assert.Equal("Ethernet",
            direct["streamSettings"]!["sockopt"]!["interface"]!
                .GetValue<string>());
        var outbounds = Objects(RoutingRules.BuildOutbounds(options));
        Assert.Equal(["direct", "block", "dns-out"],
            outbounds.Select(o => o["tag"]!.GetValue<string>()));
        Assert.Equal("blackhole",
            outbounds[1]["protocol"]!.GetValue<string>());
    }

    [Fact]
    public void ComposeKeepsSecondaryAtZeroGuardProcessPresetCatchAll()
    {
        var options = BothWithGuest();
        var rules = Objects(RoutingRules.ComposeServingRules(
            SecondaryRule(), options,
            [
                CatchAll(EngineConstants.LocalInboundTag),
                CatchAll(TunInbound.TunTag),
                CatchAll(RoutingRules.LanGuestInboundTag),
            ]));

        Assert.Equal(["secondary-socks"], Inbound(rules[0]));
        Assert.Equal("exit-node", Out(rules[0]));
        // Guard next: guest-scoped block, CIDRs then localhost.
        Assert.Equal(["socks-lan"], Inbound(rules[1]));
        Assert.Equal("block", Out(rules[1]));
        var cidrs = Strings(rules[1], "ip");
        Assert.Equal(57, cidrs.Count);
        Assert.Contains("127.0.0.0/8", cidrs);
        Assert.Contains("fe80::/10", cidrs);
        // RFC 1918 and unique-local absent on purpose: private LAN
        // destinations chain to the exit, never direct, never block.
        Assert.DoesNotContain("10.0.0.0/8", cidrs);
        Assert.DoesNotContain("172.16.0.0/12", cidrs);
        Assert.DoesNotContain("192.168.0.0/16", cidrs);
        Assert.DoesNotContain("fc00::/7", cidrs);
        Assert.Equal(["full:localhost", "domain:localhost"],
            Strings(rules[2], "domain"));
        Assert.Equal(["socks-lan"], Inbound(rules[2]));
        // Process bypass ahead of the preset, internal only.
        Assert.Equal(["chrome.exe"], Strings(rules[3], "process"));
        Assert.Equal(["socks-in", "tun-in"], Inbound(rules[3]));
        Assert.Equal("direct", Out(rules[3]));
        // DNS between process and preset: guest chained, internal
        // hijack, domestic direct, resolver upstream chained.
        Assert.Equal("53", rules[4]["port"]!.GetValue<string>());
        Assert.Equal(["socks-lan"], Inbound(rules[4]));
        Assert.Equal("exit-out", Out(rules[4]));
        Assert.Equal("dns-out", Out(rules[5]));
        Assert.Equal(["socks-in", "tun-in"], Inbound(rules[5]));
        Assert.Equal(["domestic-dns"], Inbound(rules[6]));
        Assert.Equal("direct", Out(rules[6]));
        Assert.Equal(["dns-module"], Inbound(rules[7]));
        Assert.Equal("exit-out", Out(rules[7]));
        // Preset, then the three catch-alls to the chained exit.
        Assert.Equal(["bittorrent"], Strings(rules[8], "protocol"));
        Assert.Equal(
            ["exit-out", "exit-out", "exit-out"],
            rules.Skip(rules.Count - 3).Select(Out));
        Assert.Equal(["socks-lan"], Inbound(rules[^1]));

        // The locks, stated over the whole array: direct never
        // names secondary or the guest, exit-node appears once.
        foreach (var rule in rules.Where(rule => Out(rule) == "direct"))
        {
            Assert.NotNull(Inbound(rule));
            Assert.DoesNotContain("secondary-socks", Inbound(rule)!);
            Assert.DoesNotContain("socks-lan", Inbound(rule)!);
        }
        Assert.Equal(1, rules.Count(rule => Out(rule) == "exit-node"));
        RoutingRules.ValidateRules(
            RoutingRules.ComposeServingRules(
                SecondaryRule(), options,
                [
                    CatchAll(EngineConstants.LocalInboundTag),
                    CatchAll(TunInbound.TunTag),
                    CatchAll(RoutingRules.LanGuestInboundTag),
                ]),
            options);
    }

    [Fact]
    public void PrivateOnlyIsBypassLanWithoutThePreset()
    {
        var options = SocksOnly(RoutingPresetMode.PrivateOnly);
        var rules = Objects(RoutingRules.BuildPresetRules(options));
        Assert.Equal(2, rules.Count);
        Assert.All(rules, rule => Assert.Equal("direct", Out(rule)));
        Assert.Equal(["geosite.dat", "geoip-only-cn-private.dat"],
            RoutingRules.RequiredGeoFiles(options));
        // No block outbound exists when nothing blocks; dns-out
        // rides every serving shape.
        var outbounds = Objects(RoutingRules.BuildOutbounds(options));
        Assert.Equal(["direct", "dns-out"],
            outbounds.Select(o => o["tag"]!.GetValue<string>()));
    }

    [Fact]
    public void RoutingOffBuildsNothingDirectOrBlock()
    {
        var options = SocksOnly(RoutingPresetMode.Off);
        // DNS hijack and resolver road stand routing off too,
        // Android fakeDNS-off shape; nothing direct or block.
        var built = Objects(RoutingRules.BuildRules(options));
        Assert.Equal(["dns-out", "exit-out"], built.Select(Out));
        Assert.Equal(["dns-out"],
            Objects(RoutingRules.BuildOutbounds(options))
                .Select(o => o["tag"]!.GetValue<string>()));
        Assert.Empty(RoutingRules.RequiredGeoFiles(options));
        var composed = Objects(RoutingRules.ComposeServingRules(
            SecondaryRule(), options,
            [CatchAll(EngineConstants.LocalInboundTag)]));
        Assert.Equal(4, composed.Count);
        Assert.Equal("exit-node", Out(composed[0]));
        Assert.Equal("dns-out", Out(composed[1]));
        Assert.Equal("exit-out", Out(composed[^1]));
        // Section: remote default only, no fakedns/domestic.
        var section = DnsConfig.BuildSection(options);
        var servers = section["servers"]!.AsArray();
        Assert.Single(servers);
        Assert.Equal("https://8.8.8.8/dns-query",
            servers[0]!.GetValue<string>());
    }

    [Fact]
    public void DnsSectionActiveScopesFakednsAndDomestic()
    {
        var options = SocksOnly(RoutingPresetMode.Iran);
        var section = DnsConfig.BuildSection(options);
        var servers = section["servers"]!.AsArray();
        Assert.Equal("fakedns",
            servers[0]!["address"]!.GetValue<string>());
        var fakednsDomains = servers[0]!["domains"]!.AsArray()
            .Select(d => d!.GetValue<string>()).ToList();
        Assert.Contains("domain:ir", fakednsDomains);
        Assert.DoesNotContain("geosite:private", fakednsDomains);
        Assert.Equal("https://8.8.8.8/dns-query",
            servers[^1]!.GetValue<string>());
        var domestic = servers.Skip(1).Take(servers.Count - 2)
            .Select(s => s!.AsObject()).ToList();
        Assert.NotEmpty(domestic);
        Assert.All(domestic, server =>
            Assert.Equal("domestic-dns",
                server["tag"]!.GetValue<string>()));
        Assert.True(domestic[^1]["finalQuery"]!.GetValue<bool>());
        Assert.Equal("dns-module",
            section["tag"]!.GetValue<string>());
    }

    [Fact]
    public void SharedLanTagRefusesDirectGuardAndCompose()
    {
        // The current Windows LAN shape: guest widened onto socks-in.
        var shared = new RoutingOptions(
            [EngineConstants.LocalInboundTag],
            LanGuestSharesInternalInbound: true);
        Assert.Throws<RoutingRulesException>(
            () => RoutingRules.BuildPresetRules(shared));
        Assert.Throws<RoutingRulesException>(
            () => RoutingRules.BuildRules(shared));

        var sharedGuard = new RoutingOptions(
            [EngineConstants.LocalInboundTag],
            Preset: RoutingPresetMode.Off,
            IncludeLanGuard: true,
            LanGuestSharesInternalInbound: true);
        Assert.Throws<RoutingRulesException>(
            () => RoutingRules.BuildLanGuardRules(sharedGuard));

        var sharedOff = new RoutingOptions(
            [EngineConstants.LocalInboundTag],
            Preset: RoutingPresetMode.Off,
            LanGuestSharesInternalInbound: true);
        // DNS rules alone build; direct/guard still refused.
        Assert.Equal(["dns-out", "exit-out"],
            Objects(RoutingRules.BuildRules(sharedOff)).Select(Out));
        // Even routing-off cannot compose: the always-on guard has
        // no tag to scope to until the guest gets its own inbound.
        Assert.Throws<RoutingRulesException>(() =>
            RoutingRules.ComposeServingRules(
                SecondaryRule(), sharedOff,
                [CatchAll(EngineConstants.LocalInboundTag)]));
    }

    [Fact]
    public void GuestWithoutGuardAndBadTagsAreRefused()
    {
        var guestNoGuard = new RoutingOptions(
            [EngineConstants.LocalInboundTag],
            LanGuestInboundTag: RoutingRules.LanGuestInboundTag);
        Assert.Throws<RoutingRulesException>(() =>
            RoutingRules.ComposeServingRules(
                SecondaryRule(), guestNoGuard,
                [
                    CatchAll(EngineConstants.LocalInboundTag),
                    CatchAll(RoutingRules.LanGuestInboundTag),
                ]));

        // Secondary and guest tags can never pose as internal.
        Assert.Throws<RoutingRulesException>(() =>
            RoutingRules.BuildPresetRules(new RoutingOptions(
                [EngineConstants.SecondarySocksTag])));
        Assert.Throws<RoutingRulesException>(() =>
            RoutingRules.BuildPresetRules(new RoutingOptions(
                [RoutingRules.LanGuestInboundTag])));
        Assert.Throws<RoutingRulesException>(() =>
            RoutingRules.BuildPresetRules(new RoutingOptions(
                [
                    EngineConstants.LocalInboundTag,
                    EngineConstants.LocalInboundTag,
                ])));
        // Guest tag colliding with internal or secondary.
        Assert.Throws<RoutingRulesException>(() =>
            RoutingRules.ValidateOptions(new RoutingOptions(
                [EngineConstants.LocalInboundTag],
                IncludeLanGuard: true,
                LanGuestInboundTag: EngineConstants.LocalInboundTag)));
        Assert.Throws<RoutingRulesException>(() =>
            RoutingRules.ValidateOptions(new RoutingOptions(
                [EngineConstants.LocalInboundTag],
                IncludeLanGuard: true,
                LanGuestInboundTag: EngineConstants.SecondarySocksTag)));
        // DNS module tags and the absent internal tag are
        // reserved too: guest traffic named domestic-dns would
        // meet the domestic direct rule, and guest traffic
        // named tun-in would pose as internal in a socks-only
        // shape.
        foreach (var tag in new[]
                 {
                     DnsConfig.DomesticTag, DnsConfig.ModuleTag,
                     DnsConfig.DnsOutTag, TunInbound.TunTag,
                 })
        {
            Assert.Throws<RoutingRulesException>(() =>
                RoutingRules.ValidateOptions(new RoutingOptions(
                    [EngineConstants.LocalInboundTag],
                    IncludeLanGuard: true,
                    LanGuestInboundTag: tag)));
        }
        // No internal tag: the DNS hijack would scope to an
        // empty inbound list.
        Assert.Throws<RoutingRulesException>(() =>
            RoutingRules.BuildRules(new RoutingOptions(
                Array.Empty<string>(),
                Preset: RoutingPresetMode.Off)));
        Assert.Throws<RoutingRulesException>(() =>
            DnsConfig.BuildRules(new RoutingOptions(
                Array.Empty<string>(),
                Preset: RoutingPresetMode.Off)));
    }

    [Fact]
    public void TunDirectNeedsPhysicalBind()
    {
        var tunNoBind = new RoutingOptions(
            [TunInbound.TunTag], TunDefaultRoutePresent: true);
        Assert.Throws<RoutingRulesException>(
            () => RoutingRules.BuildPresetRules(tunNoBind));

        var tunContradiction = new RoutingOptions(
            [TunInbound.TunTag],
            TunDefaultRoutePresent: false,
            DirectBindInterface: "Ethernet");
        Assert.Throws<RoutingRulesException>(
            () => RoutingRules.BuildPresetRules(tunContradiction));

        var bindIsTun = new RoutingOptions(
            [EngineConstants.LocalInboundTag],
            TunDefaultRoutePresent: true,
            DirectBindInterface: TunInbound.AdapterName);
        Assert.Throws<RoutingRulesException>(
            () => RoutingRules.BuildPresetRules(bindIsTun));

        // Supervisor socks-in beside the helper TUN: same refusal
        // until the caller names the physical uplink.
        var besideTun = new RoutingOptions(
            [EngineConstants.LocalInboundTag],
            TunDefaultRoutePresent: true);
        Assert.Throws<RoutingRulesException>(
            () => RoutingRules.BuildPresetRules(besideTun));
    }

    [Fact]
    public void SplitBypassNormalizesAndRefusesUnbuiltEntries()
    {
        var normalized = RoutingRules.ValidateSplitProcesses(
            [" chrome.exe ", @"C:\Program Files\App\app.exe",
             "CHROME.EXE", @"\\server\share\tool.exe"]);
        Assert.Equal(
            ["chrome.exe", "C:/Program Files/App/app.exe",
             "//server/share/tool.exe"],
            normalized);

        foreach (var entry in new[]
        {
            "self/", "xray/", @"C:\Apps\", "Apps\\app.exe",
            "*.exe", "chrome", "WayOut.exe", "aether.exe",
            @"C:\WayOut\p-xray-p.exe", "..\\app.exe", "",
        })
        {
            Assert.Throws<RoutingRulesException>(
                () => RoutingRules.ValidateSplitProcesses([entry]));
        }

        // Listed but off, and on but empty, are both refusals,
        // never a silent ignore.
        Assert.Throws<RoutingRulesException>(() =>
            RoutingRules.BuildProcessRules(new RoutingOptions(
                [EngineConstants.LocalInboundTag],
                Preset: RoutingPresetMode.Off,
                SplitProcesses: ["chrome.exe"])));
        Assert.Throws<RoutingRulesException>(() =>
            RoutingRules.BuildProcessRules(new RoutingOptions(
                [EngineConstants.LocalInboundTag],
                Preset: RoutingPresetMode.Off,
                SplitMode: SplitTunnelingMode.BypassListed)));
    }

    [Fact]
    public void OnlyListedChainsListedAndDirectsTheRest()
    {
        var options = new RoutingOptions(
            [EngineConstants.LocalInboundTag, TunInbound.TunTag],
            Preset: RoutingPresetMode.Iran,
            IncludeLanGuard: true,
            LanGuestInboundTag: RoutingRules.LanGuestInboundTag,
            SplitMode: SplitTunnelingMode.OnlyListed,
            SplitProcesses: ["chrome.exe"],
            TunDefaultRoutePresent: true,
            DirectBindInterface: "Ethernet");
        RoutingRules.ValidateOptions(options);
        var rules = Objects(RoutingRules.ComposeServingRules(
            SecondaryRule(), options,
            [
                CatchAll(EngineConstants.LocalInboundTag),
                CatchAll(TunInbound.TunTag),
                CatchAll(RoutingRules.LanGuestInboundTag),
            ]));
        // Secondary first, guest guard, then listed DNS hijack,
        // listed preset, listed process to exit, inverted
        // internal catch-alls direct, guest catch-all chained.
        Assert.Equal(EngineConstants.ExitNodeTag, Out(rules[0]));
        var dns = rules.First(rule =>
            Out(rule) == DnsConfig.DnsOutTag);
        Assert.Equal(["chrome.exe"], Strings(dns, "process"));
        Assert.Equal("53", dns["port"]!.GetValue<string>());
        var preset = rules.Where(rule =>
            rule["process"] != null
            && Out(rule) is RoutingRules.DirectTag
                or RoutingRules.BlockTag).ToList();
        Assert.NotEmpty(preset);
        Assert.All(preset, rule =>
            Assert.Equal(["chrome.exe"],
                Strings(rule, "process")));
        // No unrestricted block: the unlisted rest never meets
        // the preset, Android allowed-set shape.
        Assert.All(rules.Where(rule =>
                Out(rule) == RoutingRules.BlockTag
                && Inbound(rule) is { } tags
                && tags.Any(tag => tag !=
                    RoutingRules.LanGuestInboundTag)),
            rule => Assert.NotNull(rule["process"]));
        var processExit = rules.First(rule =>
            Out(rule) == EngineConstants.ExitOutTag
            && rule["process"] != null);
        Assert.Equal(["chrome.exe"],
            Strings(processExit, "process"));
        // DNS and preset sit before the process exit rule.
        Assert.True(rules.IndexOf(dns)
            < rules.IndexOf(processExit));
        Assert.True(rules.IndexOf(preset[0])
            < rules.IndexOf(processExit));
        // Internal catch-alls inverted direct, guest chained.
        var tail = rules.TakeLast(3).ToList();
        Assert.Equal(
            [RoutingRules.DirectTag, RoutingRules.DirectTag,
             EngineConstants.ExitOutTag],
            tail.Select(Out));
        Assert.Equal([RoutingRules.LanGuestInboundTag],
            Inbound(tail[2]));
        // Direct outbound exists beside the exit, bound.
        var outbounds = Objects(
            RoutingRules.BuildOutbounds(options));
        Assert.Contains(outbounds, outbound =>
            outbound["tag"]!.GetValue<string>()
                == RoutingRules.DirectTag);
        // Tamper: plain internal exit catch-all in only-listed
        // would tunnel the unlisted rest; refused.
        var tampered = RoutingRules.ComposeServingRules(
            SecondaryRule(), options,
            [
                CatchAll(EngineConstants.LocalInboundTag),
                CatchAll(TunInbound.TunTag),
                CatchAll(RoutingRules.LanGuestInboundTag),
            ]);
        Objects(tampered).First(rule =>
                Out(rule) == RoutingRules.DirectTag
                && rule.Count == 3)["outboundTag"] =
            EngineConstants.ExitOutTag;
        Assert.Throws<RoutingRulesException>(
            () => RoutingRules.ValidateRules(tampered, options));
        // Tamper: plain listed direct is bypass semantics.
        var plainDirect = RoutingRules.ComposeServingRules(
            SecondaryRule(), options,
            [
                CatchAll(EngineConstants.LocalInboundTag),
                CatchAll(TunInbound.TunTag),
                CatchAll(RoutingRules.LanGuestInboundTag),
            ]);
        Objects(plainDirect).First(rule =>
                Out(rule) == EngineConstants.ExitOutTag
                && rule["process"] != null)["outboundTag"] =
            RoutingRules.DirectTag;
        Assert.Throws<RoutingRulesException>(
            () => RoutingRules.ValidateRules(
                plainDirect, options));
        // Empty selection still refused by the builders; the
        // caller fail-closed refusal sits in ConnectAsync.
        Assert.Throws<RoutingRulesException>(() =>
            RoutingRules.BuildProcessRules(options with
            {
                SplitProcesses = [],
            }));
    }

    [Fact]
    public void ComposeRefusesMovedSecondaryAndBadCatchAlls()
    {
        var options = SocksOnly();
        var wrongOutbound = SecondaryRule();
        wrongOutbound["outboundTag"] = EngineConstants.ExitOutTag;
        Assert.Throws<RoutingRulesException>(() =>
            RoutingRules.ComposeServingRules(
                wrongOutbound, options,
                [CatchAll(EngineConstants.LocalInboundTag)]));

        var extraKey = SecondaryRule();
        extraKey["domain"] = new JsonArray { "domain:ir" };
        Assert.Throws<RoutingRulesException>(() =>
            RoutingRules.ComposeServingRules(
                extraKey, options,
                [CatchAll(EngineConstants.LocalInboundTag)]));

        // Catch-all to direct or exit-node, and missing coverage.
        var directCatchAll = CatchAll(EngineConstants.LocalInboundTag);
        directCatchAll["outboundTag"] = RoutingRules.DirectTag;
        Assert.Throws<RoutingRulesException>(() =>
            RoutingRules.ComposeServingRules(
                SecondaryRule(), options, [directCatchAll]));
        Assert.Throws<RoutingRulesException>(() =>
            RoutingRules.ComposeServingRules(
                SecondaryRule(), options,
                [CatchAll(RoutingRules.LanGuestInboundTag)]));
        Assert.Throws<RoutingRulesException>(() =>
            RoutingRules.ComposeServingRules(
                SecondaryRule(), options, []));
    }

    [Fact]
    public void ValidateRulesRefusesTamperedDirectAndSecondary()
    {
        var options = BothWithGuest();
        JsonArray Composed() => RoutingRules.ComposeServingRules(
            SecondaryRule(), options,
            [
                CatchAll(EngineConstants.LocalInboundTag),
                CatchAll(TunInbound.TunTag),
                CatchAll(RoutingRules.LanGuestInboundTag),
            ]);

        // Guest added to a direct rule.
        var guestDirect = Composed();
        var direct = Objects(guestDirect)
            .First(rule => Out(rule) == "direct"
                && rule["process"] == null);
        direct["inboundTag"]!.AsArray().Add(
            JsonValue.Create(RoutingRules.LanGuestInboundTag));
        Assert.Throws<RoutingRulesException>(
            () => RoutingRules.ValidateRules(guestDirect, options));

        // Direct made unrestricted.
        var openDirect = Composed();
        Objects(openDirect)
            .First(rule => Out(rule) == "direct")
            .Remove("inboundTag");
        Assert.Throws<RoutingRulesException>(
            () => RoutingRules.ValidateRules(openDirect, options));

        // A second secondary rule behind position 0.
        var secondSecondary = Composed();
        secondSecondary.Add(SecondaryRule());
        Assert.Throws<RoutingRulesException>(
            () => RoutingRules.ValidateRules(secondSecondary, options));

        // Process entry outside the validated bypass list.
        var foreignProcess = Composed();
        Objects(foreignProcess)
            .First(rule => rule["process"] != null)["process"] =
            new JsonArray { "firefox.exe" };
        Assert.Throws<RoutingRulesException>(
            () => RoutingRules.ValidateRules(foreignProcess, options));

        // Direct match values outside the preset, internal tag or not.
        var directAll = Composed();
        Objects(directAll)
            .First(rule => Out(rule) == "direct"
                && rule["ip"] != null)["ip"] =
            new JsonArray { "0.0.0.0/0" };
        Assert.Throws<RoutingRulesException>(
            () => RoutingRules.ValidateRules(directAll, options));

        // Unbuilt field and unbuilt outbound.
        var webhook = Composed();
        webhook.Add(new JsonObject
        {
            ["type"] = "field",
            ["inboundTag"] = new JsonArray
                { EngineConstants.LocalInboundTag },
            ["outboundTag"] = EngineConstants.ExitOutTag,
            ["webhook"] = new JsonObject(),
        });
        Assert.Throws<RoutingRulesException>(
            () => RoutingRules.ValidateRules(webhook, options));
    }

    [Fact]
    public void BuildersReturnFreshNodesEveryCall()
    {
        var first = RoutingRules.BuildRules(BothWithGuest());
        var second = RoutingRules.BuildRules(BothWithGuest());
        Objects(first)[0]["outboundTag"] = "direct";
        Assert.Equal("block", Out(Objects(second)[0]));
        // Composing clones the caller's secondary and catch-alls,
        // so the same caller nodes can compose twice.
        var secondary = SecondaryRule();
        var catchAll = CatchAll(EngineConstants.LocalInboundTag);
        var one = RoutingRules.ComposeServingRules(
            secondary, SocksOnly(), [catchAll]);
        var two = RoutingRules.ComposeServingRules(
            secondary, SocksOnly(), [catchAll]);
        Assert.Equal(one.ToJsonString(), two.ToJsonString());
    }
}
