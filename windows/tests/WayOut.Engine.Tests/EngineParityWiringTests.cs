// SPDX-License-Identifier: AGPL-3.0-only
// Windows parity engine wiring: manual bypass order and
// scopes, DNS preset and manual server shapes, the built
// config validators, next-exit policy order, and the pure
// upgrade guards. Pure JSON shapes, no cores, no network.
using System.Text.Json;
using System.Text.Json.Nodes;
using WayOut.Engine;
using Xunit;

namespace WayOut.Engine.Tests;

public class EngineParityWiringTests
{
    private static RoutingOptions Socks(
        RoutingPresetMode preset = RoutingPresetMode.Off,
        string manualText = "",
        bool includeGeo = false,
        string remoteMode = "auto",
        string remoteCustom = "",
        string domesticMode = "system",
        string domesticCustom = "") => new(
        [EngineConstants.LocalInboundTag],
        Preset: preset,
        Manual: ManualRouting.Parse(manualText),
        ManualIncludeGeo: includeGeo,
        RemoteDnsMode: remoteMode,
        RemoteDnsCustom: remoteCustom,
        DomesticDnsMode: domesticMode,
        DomesticDnsCustom: domesticCustom);

    private static JsonObject SecondaryRule() => new()
    {
        ["type"] = "field",
        ["inboundTag"] = new JsonArray
            { EngineConstants.SecondarySocksTag },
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
        rule[key]!.AsArray()
            .Select(node => node!.GetValue<string>()).ToList();

    private static List<string>? Inbound(JsonObject rule) =>
        rule["inboundTag"] == null
            ? null : Strings(rule, "inboundTag");

    private static int IndexOf(
        List<JsonObject> rules, Func<JsonObject, bool> match) =>
        rules.FindIndex(rule => match(rule));

    [Fact]
    public void ManualWinsPresetBlocksBehindGuardAndDnsHijack()
    {
        var options = new RoutingOptions(
            [EngineConstants.LocalInboundTag, TunInbound.TunTag],
            Preset: RoutingPresetMode.Iran,
            IncludeLanGuard: true,
            LanGuestInboundTag: RoutingRules.LanGuestInboundTag,
            TunDefaultRoutePresent: true,
            DirectBindInterface: "Ethernet",
            Manual: ManualRouting.Parse(
                "ads.example\n203.0.113.7"));
        var rules = Objects(RoutingRules.ComposeServingRules(
            SecondaryRule(), options,
            [
                CatchAll(EngineConstants.LocalInboundTag),
                CatchAll(TunInbound.TunTag),
                CatchAll(RoutingRules.LanGuestInboundTag),
            ]));
        var guard = IndexOf(rules, rule =>
            Out(rule) == RoutingRules.BlockTag
            && Inbound(rule) is { } tags
            && tags.Contains(RoutingRules.LanGuestInboundTag));
        var guestDns = IndexOf(rules, rule =>
            Out(rule) == EngineConstants.ExitOutTag
            && rule["port"]?.GetValue<string>() == "53");
        var hijack = IndexOf(rules, rule =>
            Out(rule) == DnsConfig.DnsOutTag);
        var domestic = IndexOf(rules, rule =>
            Inbound(rule) is { } tags
            && tags.Contains(DnsConfig.DomesticTag));
        var module = IndexOf(rules, rule =>
            Inbound(rule) is { } tags
            && tags.Contains(DnsConfig.ModuleTag));
        var manual = IndexOf(rules, rule =>
            rule["domain"] != null
            && Strings(rule, "domain")
                .Contains("domain:ads.example"));
        var adsBlock = IndexOf(rules, rule =>
            Out(rule) == RoutingRules.BlockTag
            && rule["domain"] != null
            && Strings(rule, "domain")
                .Contains("geosite:category-ads-all"));
        var udpBlock = IndexOf(rules, rule =>
            Out(rule) == RoutingRules.BlockTag
            && rule["port"]?.GetValue<string>() == "443");
        // Android order: guard, DNS, manual, preset.
        Assert.True(0 < guard && guard < guestDns);
        Assert.True(guestDns < hijack && hijack < domestic);
        Assert.True(domestic < module && module < manual);
        Assert.True(manual < adsBlock && manual < udpBlock);
        // Manual is internal only: a guest never goes direct.
        var manualRules = rules.Where(rule =>
            Out(rule) == RoutingRules.DirectTag
            && (rule["domain"] != null
                && Strings(rule, "domain")
                    .Contains("domain:ads.example")
                || rule["ip"] != null
                && Strings(rule, "ip")
                    .Contains("203.0.113.7/32"))).ToList();
        Assert.Equal(2, manualRules.Count);
        Assert.All(manualRules, rule =>
            Assert.Equal(
                [EngineConstants.LocalInboundTag, TunInbound.TunTag],
                Inbound(rule)));
    }

    [Fact]
    public void PresetOffManualStillDirectWithDomesticScope()
    {
        var options = Socks(manualText: "example.com\n1.2.3.4");
        var outbounds = Objects(
            RoutingRules.BuildOutbounds(options));
        Assert.Equal(["direct", "dns-out"],
            outbounds.Select(o => o["tag"]!.GetValue<string>()));
        Assert.True(DnsConfig.HasFakednsScope(options));
        Assert.True(DnsConfig.HasManualDomainScopes(options));
        Assert.Equal(["domain:example.com"],
            DnsConfig.DirectDomainScopes(options));
        var section = DnsConfig.BuildSection(options);
        var servers = section["servers"]!.AsArray();
        Assert.Equal("fakedns",
            servers[0]!["address"]!.GetValue<string>());
        Assert.Equal("localhost",
            servers[1]!["address"]!.GetValue<string>());
        Assert.Equal("domestic-dns",
            servers[1]!["tag"]!.GetValue<string>());
        Assert.True(servers[1]!["skipFallback"]!.GetValue<bool>());
        Assert.True(servers[1]!["finalQuery"]!.GetValue<bool>());
        Assert.Equal("https://8.8.8.8/dns-query",
            servers[^1]!.GetValue<string>());
        var rules = Objects(RoutingRules.ComposeServingRules(
            SecondaryRule(), options,
            [CatchAll(EngineConstants.LocalInboundTag)]));
        Assert.Contains(rules, rule =>
            Out(rule) == RoutingRules.DirectTag
            && Inbound(rule) is { } tags
            && tags.Contains(DnsConfig.DomesticTag));
    }

    [Fact]
    public void OnlyListedManualIsProcessScopedOrRefused()
    {
        var options = new RoutingOptions(
            [EngineConstants.LocalInboundTag],
            Preset: RoutingPresetMode.Off,
            SplitMode: SplitTunnelingMode.OnlyListed,
            SplitProcesses: ["chrome.exe"],
            Manual: ManualRouting.Parse("example.com\n1.2.3.4"));
        var rules = Objects(RoutingRules.ComposeServingRules(
            SecondaryRule(), options,
            [CatchAll(EngineConstants.LocalInboundTag)]));
        var manual = rules.Where(rule =>
            Out(rule) == RoutingRules.DirectTag
            && (rule["domain"] != null || rule["ip"] != null))
            .ToList();
        Assert.Equal(2, manual.Count);
        Assert.All(manual, rule =>
            Assert.Equal(["chrome.exe"], Strings(rule, "process")));
        // The hijack keeps its listed scope; manual scopes do
        // not widen it.
        var hijack = rules.First(rule =>
            Out(rule) == DnsConfig.DnsOutTag);
        Assert.Equal(["chrome.exe"], Strings(hijack, "process"));
        // Unscoped manual in only-listed is a leak: refused.
        var tampered = RoutingRules.ComposeServingRules(
            SecondaryRule(), options,
            [CatchAll(EngineConstants.LocalInboundTag)]);
        Objects(tampered).First(rule =>
            rule["domain"] != null
            && Strings(rule, "domain")
                .Contains("domain:example.com"))
            .Remove("process");
        Assert.Throws<RoutingRulesException>(() =>
            RoutingRules.ValidateRules(tampered, options));
    }

    [Fact]
    public void BypassProcessFirstThenDnsThenManual()
    {
        var options = new RoutingOptions(
            [EngineConstants.LocalInboundTag],
            Preset: RoutingPresetMode.Iran,
            SplitMode: SplitTunnelingMode.BypassListed,
            SplitProcesses: ["chrome.exe"],
            Manual: ManualRouting.Parse("example.com"));
        var rules = Objects(RoutingRules.BuildRules(options));
        var process = IndexOf(rules, rule =>
            rule["process"] != null);
        var hijack = IndexOf(rules, rule =>
            Out(rule) == DnsConfig.DnsOutTag);
        var manual = IndexOf(rules, rule =>
            rule["domain"] != null
            && Strings(rule, "domain")
                .Contains("domain:example.com"));
        var preset = IndexOf(rules, rule =>
            rule["domain"] != null
            && Strings(rule, "domain")
                .Contains("geosite:category-ads-all"));
        Assert.True(process < hijack && hijack < manual);
        Assert.True(manual < preset);
    }

    [Fact]
    public void GeoFilesNamedAndGeoDroppedCleanly()
    {
        const string text =
            "example.com\ngeosite:category-ir\ngeoip:ir\n" +
            "geoip:private\ngeoip:cn";
        var dropped = Socks(manualText: text, includeGeo: false);
        Assert.Equal(
            ["geosite.dat", "geoip.dat",
             "geoip-only-cn-private.dat"],
            RoutingRules.RequiredGeoFiles(dropped));
        var droppedRules = Objects(
            RoutingRules.BuildManualRules(dropped));
        Assert.Single(droppedRules);
        Assert.Equal(["domain:example.com"],
            Strings(droppedRules[0], "domain"));
        Assert.Equal(["domain:example.com"],
            DnsConfig.DirectDomainScopes(dropped));

        var kept = Socks(manualText: text, includeGeo: true);
        var keptRules = Objects(
            RoutingRules.BuildManualRules(kept));
        Assert.Equal(2, keptRules.Count);
        Assert.Contains("geosite:category-ir",
            Strings(keptRules[0], "domain"));
        Assert.Equal(
            ["geoip:ir",
             "ext:geoip-only-cn-private.dat:private",
             "ext:geoip-only-cn-private.dat:cn"],
            Strings(keptRules[1], "ip"));

        // Geo-only manual dropped for missing files builds no
        // direct feature at all.
        var geoOnly = Socks(
            manualText: "geosite:category-ir",
            includeGeo: false);
        Assert.Equal(["geosite.dat"],
            RoutingRules.RequiredGeoFiles(geoOnly));
        Assert.False(DnsConfig.HasFakednsScope(geoOnly));
        Assert.Equal(["dns-out"],
            Objects(RoutingRules.BuildOutbounds(geoOnly))
                .Select(o => o["tag"]!.GetValue<string>()));
        // Small file only for the exact private and cn roads.
        var smallOnly = Socks(
            manualText: "geoip:private\ngeoip:cn");
        Assert.Equal(["geoip-only-cn-private.dat"],
            RoutingRules.RequiredGeoFiles(smallOnly));
        Assert.Equal(
            ["geosite.dat", "geoip.dat",
             "geoip-only-cn-private.dat"],
            RoutingRules.ManualRequiredGeoFiles(dropped));
        Assert.Empty(RoutingRules.ManualRequiredGeoFiles(
            Socks(preset: RoutingPresetMode.Iran)));
    }

    [Fact]
    public void ValidatorsReparseAndBindManualValues()
    {
        var options = Socks(manualText: "example.com\n1.2.3.4");
        JsonArray Composed() => RoutingRules.ComposeServingRules(
            SecondaryRule(), options,
            [CatchAll(EngineConstants.LocalInboundTag)]);
        // A manual-looking value the list does not hold.
        var foreign = Composed();
        Objects(foreign).First(rule => rule["domain"] != null)
            ["domain"] = new JsonArray { "domain:other.example" };
        Assert.Throws<RoutingRulesException>(() =>
            RoutingRules.ValidateRules(foreign, options));
        // 0.0.0.0/0 not entered: refused.
        var directAll = Composed();
        Objects(directAll).First(rule => rule["ip"] != null)
            ["ip"] = new JsonArray { "0.0.0.0/0" };
        Assert.Throws<RoutingRulesException>(() =>
            RoutingRules.ValidateRules(directAll, options));
        // Literally entered: the user's explicit order stands.
        var entered = Socks(manualText: "0.0.0.0/0");
        var enteredRules = Objects(
            RoutingRules.ComposeServingRules(
                SecondaryRule(), entered,
                [CatchAll(EngineConstants.LocalInboundTag)]));
        Assert.Contains(enteredRules, rule =>
            rule["ip"] != null
            && Strings(rule, "ip").Contains("0.0.0.0/0"));
        // Hand-built parsed values past the parser: refused.
        var handBuilt = Socks() with
        {
            Manual = new ManualRouting.Parsed(
                ["evil"], [], [], 1),
        };
        Assert.Throws<RoutingRulesException>(() =>
            RoutingRules.ValidateOptions(handBuilt));
        var duplicated = Socks() with
        {
            Manual = new ManualRouting.Parsed(
                ["domain:example.com", "domain:example.com"],
                [], [], 2),
        };
        Assert.Throws<RoutingRulesException>(() =>
            RoutingRules.ValidateOptions(duplicated));
    }

    [Fact]
    public void DnsPresetsMergeScopesAndBoundDomesticObjects()
    {
        var options = Socks(
            preset: RoutingPresetMode.Iran,
            manualText: "example.com\ndomain:ir",
            remoteMode: "cloudflare",
            domesticMode: "electro");
        var scopes = DnsConfig.DirectDomainScopes(options);
        Assert.Equal(
            ["domain:ir", "geosite:category-ir",
             "domain:example.com"],
            scopes);
        var servers = DnsConfig.BuildSection(options)["servers"]!
            .AsArray();
        Assert.Equal("fakedns",
            servers[0]!["address"]!.GetValue<string>());
        var domestic = servers.Skip(1).Take(2)
            .Select(s => s!.AsObject()).ToList();
        Assert.Equal(["78.157.42.100", "78.157.42.101"],
            domestic.Select(s =>
                s["address"]!.GetValue<string>()));
        Assert.All(domestic, server =>
        {
            Assert.Equal(scopes, Strings(server, "domains"));
            Assert.True(
                server["skipFallback"]!.GetValue<bool>());
            Assert.Equal("domestic-dns",
                server["tag"]!.GetValue<string>());
        });
        Assert.Null(domestic[0]["finalQuery"]);
        Assert.True(domestic[1]["finalQuery"]!.GetValue<bool>());
        Assert.Equal("https://1.1.1.1/dns-query",
            servers[^1]!.GetValue<string>());
    }

    [Fact]
    public void DnsManualChoicesAndRefusedShapes()
    {
        var options = Socks(
            manualText: "example.com",
            remoteMode: "custom",
            remoteCustom: "94.140.14.140\nhttps://dns.example/dns-query",
            domesticMode: "custom",
            domesticCustom: "https://dns.alidns.com/dns-query");
        var servers = DnsConfig.BuildSection(options)["servers"]!
            .AsArray();
        Assert.Equal("https://dns.alidns.com/dns-query",
            servers[1]!["address"]!.GetValue<string>());
        Assert.Equal(
            ["94.140.14.140", "https://dns.example/dns-query"],
            servers.Skip(2)
                .Select(s => s!.GetValue<string>()));
        // +local and tls:// refuse at parse and fall back.
        var refused = DnsPresets.ParseDns(
            "https+local://8.8.8.8/dns-query\ntls://8.8.8.8");
        Assert.Empty(refused.Servers);
        Assert.Equal(2, refused.Invalid.Count);
        Assert.Equal(["https://8.8.8.8/dns-query"],
            DnsPresets.RemoteServers("custom",
                "https+local://8.8.8.8/dns-query"));
        Assert.Equal(["localhost"],
            DnsPresets.DomesticServers("custom", "tls://8.8.8.8"));
        // Unknown modes read the defaults, never empty.
        Assert.Equal(["https://8.8.8.8/dns-query"],
            DnsPresets.RemoteServers("bogus", ""));
        Assert.Equal(["localhost"],
            DnsPresets.DomesticServers("bogus", ""));
    }

    // The App serving seam in miniature: plain ChainConfig
    // serving, rules composed, outbounds and dns section
    // joined, exactly the shape ValidateBuiltShape gates.
    private static JsonObject ServingConfig(
        RoutingOptions options, bool guest = false)
    {
        var candidate = new ExitCandidate("cand-1", new JsonObject
        {
            ["protocol"] = "vless",
            ["settings"] = new JsonObject
            {
                ["address"] = "exit.example",
                ["port"] = 443,
                ["id"] = "00000000-0000-4000-8000-000000000001",
            },
        });
        var json = ChainConfig.Serving(
            candidate, 10808, SecondaryCredentials.New());
        var config = JsonNode.Parse(json)!.AsObject();
        var oldRules = config["routing"]!["rules"]!.AsArray()
            .Select(r => r!.AsObject()).ToList();
        var catchAlls = new List<JsonObject>
        {
            CatchAll(EngineConstants.LocalInboundTag),
        };
        if (guest)
        {
            config["inbounds"]!.AsArray().Add(new JsonObject
            {
                ["tag"] = RoutingRules.LanGuestInboundTag,
                ["listen"] = "192.168.1.2",
                ["port"] = 10810,
                ["protocol"] = "socks",
                ["settings"] = new JsonObject
                {
                    ["auth"] = "noauth",
                    ["udp"] = true,
                },
            });
            catchAlls.Add(
                CatchAll(RoutingRules.LanGuestInboundTag));
        }
        config["routing"]!["rules"] =
            RoutingRules.ComposeServingRules(
                (JsonObject)oldRules[0].DeepClone(),
                options, catchAlls);
        foreach (var outbound in
                 RoutingRules.BuildOutbounds(options))
        {
            config["outbounds"]!.AsArray()
                .Add(outbound!.DeepClone());
        }
        config["dns"] = DnsConfig.BuildSection(options);
        return config;
    }

    private static string Json(JsonObject config) =>
        config.ToJsonString();

    [Fact]
    public void BuiltShapeAcceptsParityServingConfigs()
    {
        var shapes = new[]
        {
            Socks(manualText: "example.com\n1.2.3.4",
                remoteMode: "custom",
                remoteCustom: "94.140.14.140",
                domesticMode: "shecan"),
            Socks(preset: RoutingPresetMode.Iran,
                manualText: "example.com",
                remoteMode: "adguard",
                domesticMode: "yandex"),
            Socks(),
            Socks(preset: RoutingPresetMode.PrivateOnly),
        };
        foreach (var options in shapes)
        {
            var credentials = ChainConfig.ValidateBuiltShape(
                Json(ServingConfig(options)));
            Assert.NotNull(credentials);
        }
        // Guest shape: guard stands, guest chains, never direct.
        var guestOptions = new RoutingOptions(
            [EngineConstants.LocalInboundTag],
            Preset: RoutingPresetMode.Iran,
            IncludeLanGuard: true,
            LanGuestInboundTag: RoutingRules.LanGuestInboundTag,
            Manual: ManualRouting.Parse("example.com"));
        var guestConfig = ServingConfig(guestOptions, guest: true);
        ChainConfig.ValidateBuiltShape(Json(guestConfig));
        var rules = guestConfig["routing"]!["rules"]!.AsArray()
            .Select(r => r!.AsObject()).ToList();
        Assert.All(
            rules.Where(r => Out(r) == RoutingRules.DirectTag),
            rule => Assert.DoesNotContain(
                RoutingRules.LanGuestInboundTag,
                Inbound(rule) ?? []));
    }

    [Fact]
    public void BuiltShapeRefusesPlantedDnsAndDirectShapes()
    {
        var options = Socks(
            manualText: "example.com",
            remoteMode: "cloudflare",
            domesticMode: "electro");
        void Refused(Action<JsonObject> tamper)
        {
            var config = ServingConfig(options);
            tamper(config);
            Assert.Throws<ChainConfigException>(() =>
                ChainConfig.ValidateBuiltShape(Json(config)));
        }
        JsonArray Servers(JsonObject config) =>
            config["dns"]!["servers"]!.AsArray();
        // +local and tls:// remote servers.
        Refused(config => Servers(config)[^1] =
            JsonValue.Create("https+local://8.8.8.8/dns-query"));
        Refused(config => Servers(config)[^1] =
            JsonValue.Create("tls://8.8.8.8"));
        // Domestic finalQuery placement and scope equality.
        Refused(config =>
            Servers(config)[2]!.AsObject().Remove("finalQuery"));
        Refused(config =>
            Servers(config)[1]!.AsObject()["domains"] =
                new JsonArray { "domain:other.example" });
        // Hosts map is the built one, not a planted redirect.
        Refused(config =>
            config["dns"]!["hosts"]!.AsObject()["dns.google"] =
                JsonValue.Create("203.0.113.9"));
        // Domestic server without its direct rule.
        Refused(config =>
        {
            var rules = config["routing"]!["rules"]!.AsArray();
            var domestic = rules.First(r =>
                r!["inboundTag"] is JsonArray tags
                && tags.Any(t =>
                    t!.GetValue<string>() == DnsConfig.DomesticTag));
            rules.Remove(domestic);
        });
        // Resolver upstream direct instead of through the chain.
        Refused(config =>
        {
            var module = config["routing"]!["rules"]!.AsArray()
                .Select(r => r!.AsObject()).First(r =>
                    Inbound(r) is { } tags
                    && tags.Contains(DnsConfig.ModuleTag));
            module["outboundTag"] = RoutingRules.DirectTag;
        });
        // Guest added to a manual direct rule.
        Refused(config =>
        {
            var manual = config["routing"]!["rules"]!.AsArray()
                .Select(r => r!.AsObject()).First(r =>
                    r["domain"] != null);
            manual["inboundTag"]!.AsArray().Add(
                JsonValue.Create(RoutingRules.LanGuestInboundTag));
        });
    }

    private static ExitCandidate Candidate(string id) => new(
        id, new JsonObject { ["protocol"] = "vless" });

    [Fact]
    public void NextExitOrderAvoidsRecentAndDedupesRaw()
    {
        var answered = new[]
        {
            Candidate("a"), Candidate("b"), Candidate("c"),
            Candidate("d"), Candidate("e"), Candidate("c2"),
        };
        var raws = new Dictionary<string, string>
        {
            ["a"] = "raw-a", ["b"] = "raw-b", ["c"] = "raw-c",
            ["d"] = "raw-d", ["e"] = "raw-e", ["c2"] = "raw-c",
        };
        var dcs = new Dictionary<string, string>
        {
            ["a"] = "dc1", ["b"] = "dc1", ["c"] = "dc2",
            ["d"] = "dc3", ["e"] = "dc3", ["c2"] = "dc2",
        };
        var recent = new NextExitPolicy.RecentExits();
        recent.Record("raw-b", "dc1");
        recent.Record("raw-a", "dc1");
        for (var seed = 0; seed < 200; seed++)
        {
            var options = new SelectionOptions(
                TimeSpan.FromSeconds(1),
                RecentExits: recent,
                RawOf: c => raws[c.Id],
                DataCenterOf: c => dcs[c.Id],
                CurrentRaw: "raw-a",
                CurrentDataCenter: "dc1",
                NextExitRandom: new Random(seed));
            var ordered =
                CheckedFirstSelection.OrderAnsweredForServing(
                    answered, options);
            // Winner is fresh: not current, not recent, not on
            // a recent data center while fresh tiers stand.
            Assert.Contains(ordered[0].Id, new[] { "c", "d", "e" });
            // One vote per raw; the duplicate never spares.
            Assert.Equal(5, ordered.Count);
            Assert.Equal(ordered.Count,
                ordered.Select(c => raws[c.Id]).Distinct().Count());
        }
        // Ordering records nothing: only a successful install
        // records, so a poison round burns no memory.
        Assert.Equal(2, recent.Count);
    }

    [Fact]
    public void NextExitBypassTinyPoolAndDifferentDataCenter()
    {
        var answered = new[] { Candidate("a"), Candidate("b") };
        // No policy inputs: completion order, the exact road.
        var plain = CheckedFirstSelection.OrderAnsweredForServing(
            answered, new SelectionOptions(TimeSpan.FromSeconds(1)));
        Assert.Equal(["a", "b"], plain.Select(c => c.Id));
        // Recent memory with no raw selector is refused by name.
        Assert.Throws<ArgumentException>(() =>
            CheckedFirstSelection.OrderAnsweredForServing(
                answered,
                new SelectionOptions(
                    TimeSpan.FromSeconds(1),
                    RecentExits: new NextExitPolicy.RecentExits())));
        // Tiny pool still switches, even onto the current exit.
        var recent = new NextExitPolicy.RecentExits();
        recent.Record("raw-a", "dc1");
        var tiny = CheckedFirstSelection.OrderAnsweredForServing(
            [Candidate("a")],
            new SelectionOptions(
                TimeSpan.FromSeconds(1),
                RecentExits: recent,
                RawOf: _ => "raw-a",
                DataCenterOf: _ => "dc1",
                CurrentRaw: "raw-a",
                CurrentDataCenter: "dc1",
                NextExitRandom: new Random(7)));
        Assert.Equal(["a"], tiny.Select(c => c.Id));
        // Different data center must be proven on both sides.
        for (var seed = 0; seed < 100; seed++)
        {
            var ordered =
                CheckedFirstSelection.OrderAnsweredForServing(
                    answered,
                    new SelectionOptions(
                        TimeSpan.FromSeconds(1),
                        RecentExits:
                            new NextExitPolicy.RecentExits(),
                        RawOf: c => "raw-" + c.Id,
                        DataCenterOf: c =>
                            c.Id == "a" ? "dc1" : "dc2",
                        CurrentRaw: "raw-current",
                        CurrentDataCenter: "dc1",
                        DifferentDataCenter: true,
                        NextExitRandom: new Random(seed)));
            Assert.Equal("b", ordered[0].Id);
        }
    }

    [Fact]
    public void UpgradeGuardsJudgeStoresAndWrongTypes()
    {
        using var future = JsonDocument.Parse(
            """{"version":2,"entries":[]}""");
        Assert.Equal(
            UpgradeGuards.StoreVerdict.RefuseFutureVersion,
            UpgradeGuards.JudgeStore(
                future.RootElement, currentVersion: 1,
                entriesProperty: "entries"));
        using var legacy = JsonDocument.Parse(
            """{"saved":[]}""");
        Assert.Equal(
            UpgradeGuards.StoreVerdict.AcceptLegacy,
            UpgradeGuards.JudgeStore(
                legacy.RootElement, currentVersion: 1,
                entriesProperty: "saved"));
        using var settings = JsonDocument.Parse(
            """{"port":1.5,"names":["ok",7],"mode":"auto"}""");
        var wrong = UpgradeGuards.WrongTypedKeys(
            settings.RootElement,
            [
                ("port", UpgradeGuards.FieldKind.Int),
                ("names", UpgradeGuards.FieldKind.StringList),
                ("mode", UpgradeGuards.FieldKind.String),
            ]);
        Assert.Equal(["port", "names"], wrong);
        Assert.Equal(
            UpgradeGuards.GenerationVerdict.KeepStanding,
            UpgradeGuards.JudgeGeneration(3, 3));
        Assert.Equal(
            UpgradeGuards.GenerationVerdict.Extract,
            UpgradeGuards.JudgeGeneration(3, 4));
    }
}
