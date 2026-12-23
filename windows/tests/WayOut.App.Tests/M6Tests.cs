// SPDX-License-Identifier: AGPL-3.0-only
// M6 pure-logic tests for the app head wiring: config link
// parsing, LAN and stats mutation of the Engine serving config,
// update version comparison and release picking, settings
// validation and window restore clamping. The live chain, TUN,
// tray and dialogue remain device proof on a real Windows machine.
using System.Text;
using System.Text.Json.Nodes;
using WayOut.App;
using WayOut.Engine;
using Xunit;

namespace WayOut.App.Tests;

public class ConfigLinkParserTests
{
    private static string B64(string text) =>
        Convert.ToBase64String(Encoding.UTF8.GetBytes(text));

    [Fact]
    public void VlessRealityParsesWithCountryFromFlag()
    {
        var line = "vless://11111111-2222-3333-4444-555555555555@example.com:443" +
                   "?type=tcp&security=reality&sni=www.microsoft.com&fp=chrome" +
                   "&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&sid=abcd&flow=xtls-rprx-vision#" +
                   Uri.EscapeDataString("🇳🇱 Netherlands");
        var parsed = ConfigLinkParser.TryParse(line, requireCountryProof: true);
        Assert.NotNull(parsed);
        Assert.Equal("NL", parsed!.CountryCode);
        Assert.Equal("NL", parsed.Candidate.ExpectedCountry);
        Assert.Equal("vless", parsed.Candidate.Outbound["protocol"]!.GetValue<string>());
        var stream = parsed.Candidate.Outbound["streamSettings"]!.AsObject();
        Assert.Equal("reality", stream["security"]!.GetValue<string>());
        Assert.Equal("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            stream["realitySettings"]!["publicKey"]!.GetValue<string>());
        Assert.DoesNotContain("11111111", parsed.Candidate.Id);
    }

    [Fact]
    public void VmessAndShadowsocksAndTrojanParse()
    {
        var vmess = "vmess://" + B64(
            "{\"v\":\"2\",\"ps\":\"DE\",\"add\":\"example.de\",\"port\":\"443\"," +
            "\"id\":\"11111111-2222-3333-4444-555555555555\",\"aid\":\"0\"," +
            "\"net\":\"ws\",\"type\":\"none\",\"host\":\"example.de\"," +
            "\"path\":\"/ws\",\"tls\":\"tls\",\"sni\":\"example.de\"}");
        Assert.Equal("vmess",
            ConfigLinkParser.TryParse(vmess, false)!.Candidate
                .Outbound["protocol"]!.GetValue<string>());

        var ss = "ss://" + B64("aes-256-gcm:secret") + "@example.com:8388#US";
        var parsedSs = ConfigLinkParser.TryParse(ss, false);
        Assert.Equal("shadowsocks",
            parsedSs!.Candidate.Outbound["protocol"]!.GetValue<string>());
        Assert.Equal("", parsedSs.CountryCode);

        var trojan = "trojan://secret@example.com:443?sni=example.com#FR";
        Assert.Equal("trojan",
            ConfigLinkParser.TryParse(trojan, false)!.Candidate
                .Outbound["protocol"]!.GetValue<string>());
    }

    [Fact]
    public void EveryProtocolEmitsFlatSettingsNoNestedArrays()
    {
        // Xray v26.12.20 removed settings.vnext and
        // settings.servers; the 2026-12-23 Windows log died
        // exit 23 on every candidate. Flat address and port
        // directly in settings, Android parity, all protocols.
        var vmess = "vmess://" + B64(
            "{\"v\":\"2\",\"add\":\"example.de\",\"port\":\"443\"," +
            "\"id\":\"11111111-2222-3333-4444-555555555555\",\"aid\":\"0\"," +
            "\"net\":\"tcp\",\"tls\":\"tls\"}");
        var lines = new[]
        {
            "vless://11111111-2222-3333-4444-555555555555@example.com:443?security=tls",
            vmess,
            "trojan://secret@example.com:443?sni=example.com",
            "ss://" + B64("aes-256-gcm:secret") + "@example.com:8388",
            "hy2://secret@example.com:443?sni=example.com",
            "socks5://user:pass@example.com:1080",
        };
        foreach (var line in lines)
        {
            var parsed = ConfigLinkParser.TryParse(line, false);
            Assert.NotNull(parsed);
            var settings = parsed!.Candidate.Outbound["settings"]!.AsObject();
            Assert.Null(settings["vnext"]);
            Assert.Null(settings["servers"]);
            Assert.Equal("example.com".Replace("com",
                    line.StartsWith("vmess") ? "de" : "com"),
                settings["address"]!.GetValue<string>());
            Assert.True(settings["port"]!.GetValue<int>() > 0);
        }
        var vless = ConfigLinkParser.TryParse(lines[0], false)!
            .Candidate.Outbound["settings"]!.AsObject();
        Assert.Equal("11111111-2222-3333-4444-555555555555",
            vless["id"]!.GetValue<string>());
        Assert.Equal("none", vless["encryption"]!.GetValue<string>());
        var socks = ConfigLinkParser.TryParse(lines[5], false)!
            .Candidate.Outbound["settings"]!.AsObject();
        Assert.Equal("user", socks["user"]!.GetValue<string>());
        Assert.Equal("pass", socks["pass"]!.GetValue<string>());
    }

    [Fact]
    public void UnsupportedAndBrokenLinesAreSkipped()
    {
        Assert.Null(ConfigLinkParser.TryParse("tuic://x@example.com:443", false));
        Assert.Null(ConfigLinkParser.TryParse("vless://not-a-uri", false));
        Assert.Null(ConfigLinkParser.TryParse("garbage", false));
        Assert.True(ConfigLinkParser.IsSupportedScheme("hy2://x"));
        Assert.True(ConfigLinkParser.IsSupportedScheme("vless://x"));
    }

    [Fact]
    public void Hysteria2ParsesAndroidOutboundShape()
    {
        var parsed = ConfigLinkParser.TryParse(
            "hy2://secret@example.com:443?sni=cdn.example.com" +
            "&obfs=salamander&obfs-password=obfspass" +
            "&mport=443,8443-8445&insecure=1#NL", false);
        Assert.NotNull(parsed);
        var outbound = parsed!.Candidate.Outbound;
        Assert.Equal("hysteria",
            outbound["protocol"]!.GetValue<string>());
        Assert.Equal(2, outbound["settings"]!["version"]!.GetValue<int>());
        var stream = outbound["streamSettings"]!.AsObject();
        Assert.Equal("hysteria", stream["network"]!.GetValue<string>());
        Assert.Equal("secret",
            stream["hysteriaSettings"]!["auth"]!.GetValue<string>());
        Assert.Equal("h3",
            stream["tlsSettings"]!["alpn"]![0]!.GetValue<string>());
        Assert.Equal("cdn.example.com",
            stream["tlsSettings"]!["serverName"]!.GetValue<string>());
        // Insecure maps to verify-by-name, never allowInsecure.
        Assert.Equal("cdn.example.com",
            stream["tlsSettings"]!["verifyPeerCertByName"]!
                .GetValue<string>());
        Assert.Null(stream["tlsSettings"]!["allowInsecure"]);
        var masks = stream["finalmask"]!["udp"]!.AsArray();
        Assert.Equal(2, masks.Count);
        Assert.Equal("salamander",
            masks[0]!["type"]!.GetValue<string>());
        Assert.Equal("udphop", masks[1]!["type"]!.GetValue<string>());
        // Refusals: obfs without password, unknown obfs, bad mport.
        Assert.Null(ConfigLinkParser.TryParse(
            "hy2://secret@example.com:443?obfs=salamander", false));
        Assert.Null(ConfigLinkParser.TryParse(
            "hy2://secret@example.com:443?obfs=unknown&obfs-password=x",
            false));
        Assert.Null(ConfigLinkParser.TryParse(
            "hysteria2://secret@example.com:443?mport=99999", false));
        Assert.NotNull(ConfigLinkParser.TryParse(
            "hysteria2://secret@example.com:443", false));
    }

    [Fact]
    public void ParseFloorCountsOnlyRealConfigs()
    {
        // Scheme-shaped garbage is supported-scheme but not
        // parseable, so it can never pass the usable-list floor.
        Assert.False(ConfigLinkParser.IsParseable("vless://garbage"));
        Assert.False(ConfigLinkParser.IsParseable("vless://x"));
        Assert.False(ConfigLinkParser.IsParseable(
            "vless://not-a-uuid@example.com:443#NL"));
        Assert.True(ConfigLinkParser.IsParseable(
            "vless://11111111-2222-3333-4444-555555555555" +
            "@example.com:443?type=tcp&security=tls&sni=example.com#NL"));
        Assert.True(ConfigLinkParser.IsParseable(
            "trojan://secret@example.com:443?sni=example.com#FR"));
    }

    [Fact]
    public void CountryFromRemarkNameAndCode()
    {
        // Android rule: flag emoji only, never a name or bare
        // code guessed from the remark text.
        Assert.Equal("", ConfigLinkParser.CountryOfRemark("Germany fast"));
        Assert.Equal("", ConfigLinkParser.CountryOfRemark("node JP 12"));
        Assert.Equal("DE", ConfigLinkParser.CountryOfRemark("🇩🇪 fast"));
        Assert.Equal("", ConfigLinkParser.CountryOfRemark("fast node"));
    }
}

public class InboundConfigTests
{
    private static ExitCandidate Candidate() => new("test", new JsonObject
    {
        ["protocol"] = "vless",
        ["settings"] = new JsonObject(),
    });

    private static string Serving() => ChainConfig.Serving(
        Candidate(), 10808, SecondaryCredentials.New());

    [Fact]
    public void LanAuthenticatedWidensBindWithAccount()
    {
        var json = InboundConfig.Apply(Serving(),
            new LanSettings(true, true, "wayout", "secret",
                "192.168.1.20"), 10085);
        var config = JsonNode.Parse(json)!.AsObject();
        // Internal socks-in stays loopback; LAN guests ride their
        // own socks-lan inbound so routing can tell them apart.
        var internalInbound = config["inbounds"]!.AsArray()
            .Select(n => n!.AsObject())
            .Single(i => i["tag"]!.GetValue<string>() == "socks-in");
        Assert.Equal("127.0.0.1",
            internalInbound["listen"]!.GetValue<string>());
        var inbound = config["inbounds"]!.AsArray()
            .Select(n => n!.AsObject())
            .Single(i => i["tag"]!.GetValue<string>() == "socks-lan");
        Assert.Equal("192.168.1.20", inbound["listen"]!.GetValue<string>());
        var settings = inbound["settings"]!.AsObject();
        Assert.Equal("password", settings["auth"]!.GetValue<string>());
        Assert.Equal("wayout",
            settings["accounts"]![0]!["user"]!.GetValue<string>());
        // Rule position 0 is still secondary to exit-node.
        var firstRule = config["routing"]!["rules"]![0]!.AsObject();
        Assert.Equal("exit-node", firstRule["outboundTag"]!.GetValue<string>());
    }

    [Fact]
    public void LanOffReturnsLoopbackNoauth()
    {
        var json = InboundConfig.Apply(Serving(),
            new LanSettings(false, true, "wayout", "secret"), 10085);
        var inbound = JsonNode.Parse(json)!["inbounds"]!.AsArray()
            .Select(n => n!.AsObject())
            .Single(i => i["tag"]!.GetValue<string>() == "socks-in");
        Assert.Equal("127.0.0.1", inbound["listen"]!.GetValue<string>());
        Assert.Equal("noauth",
            inbound["settings"]!["auth"]!.GetValue<string>());
    }

    [Fact]
    public void LanAuthWithoutCredentialsRefuses()
    {
        Assert.Throws<InvalidOperationException>(() => InboundConfig.Apply(
            Serving(), new LanSettings(true, true, "", "",
                "192.168.1.20"), 10085));
        Assert.Throws<InvalidOperationException>(() => InboundConfig.Apply(
            Serving(), new LanSettings(true, true, "wayout",
                "secret", "0.0.0.0"), 10085));
        Assert.Throws<InvalidOperationException>(() => InboundConfig.Apply(
            Serving(), new LanSettings(true, false, "", "",
                "203.0.113.5"), 10085));
    }

    [Fact]
    public void TunSecondaryMoveNeverCapturesAetherUpstream()
    {
        var credentials = SecondaryCredentials.New();
        var servingTun = ChainConfig.ServingTun(
            Candidate(), 10809, credentials, "Ethernet",
            enableIPv6Address: true, ipv6DisabledByOs: false,
            hasGlobalIPv6Address: false);
        var json = InboundConfig.ApplyTun(servingTun, 10809, 10999, 10086);
        var config = JsonNode.Parse(json)!.AsObject();
        var secondary = config["inbounds"]!.AsArray()
            .Select(n => n!.AsObject())
            .Single(i => i["tag"]!.GetValue<string>() == "secondary-socks");
        // Moved off the fixed supervisor secondary port, still
        // password authenticated with the selection credentials.
        Assert.Equal(10999, secondary["port"]!.GetValue<int>());
        Assert.Equal("password",
            secondary["settings"]!["auth"]!.GetValue<string>());
        // Aether entry still dials the Aether listen port; nothing
        // repoints egress at the moved TUN secondary.
        var entry = config["outbounds"]!.AsArray()
            .Select(n => n!.AsObject())
            .Single(o => o["tag"]!.GetValue<string>() == "aether-entry");
        Assert.Equal(EngineConstants.AetherListenPort,
            entry["settings"]!["port"]!.GetValue<int>());
        // Rule position 0 is still secondary to exit-node.
        var firstRule = config["routing"]!["rules"]![0]!.AsObject();
        Assert.Equal("exit-node", firstRule["outboundTag"]!.GetValue<string>());
    }

    [Fact]
    public void TunSecondaryOnSupervisorPortRefuses()
    {
        var servingTun = ChainConfig.ServingTun(
            Candidate(), 10809, SecondaryCredentials.New(), "Ethernet",
            enableIPv6Address: true, ipv6DisabledByOs: false,
            hasGlobalIPv6Address: false);
        Assert.Throws<InvalidOperationException>(() =>
            InboundConfig.ApplyTun(
                servingTun, 10809, EngineConstants.SecondaryPort, 10086));
        Assert.Throws<InvalidOperationException>(() =>
            InboundConfig.ApplyTun(servingTun, 10809, 10809, 10086));
    }

    [Fact]
    public void TunConfigPassesBuiltShapeValidator()
    {
        // The moved TUN secondary and the validator agree: TUN
        // shape secondary off the fixed port validates, the same
        // config with the secondary back on the fixed supervisor
        // port refuses, and a supervisor shape with a moved
        // secondary refuses.
        var credentials = SecondaryCredentials.New();
        var servingTun = ChainConfig.ServingTun(
            Candidate(), 10809, credentials, "Ethernet",
            enableIPv6Address: true, ipv6DisabledByOs: false,
            hasGlobalIPv6Address: false);
        var json = InboundConfig.ApplyTun(servingTun, 10809, 10999, 10086);
        Assert.Equal(credentials, ChainConfig.ValidateBuiltShape(json));
        var onFixed = JsonNode.Parse(json)!.AsObject();
        onFixed["inbounds"]!.AsArray().Select(n => n!.AsObject())
            .Single(i => i["tag"]!.GetValue<string>() ==
                "secondary-socks")["port"] =
            EngineConstants.SecondaryPort;
        Assert.Throws<ChainConfigException>(() =>
            ChainConfig.ValidateBuiltShape(onFixed.ToJsonString()));
        var supervisor = JsonNode.Parse(Serving())!.AsObject();
        supervisor["inbounds"]!.AsArray().Select(n => n!.AsObject())
            .Single(i => i["tag"]!.GetValue<string>() ==
                "secondary-socks")["port"] = 10999;
        Assert.Throws<ChainConfigException>(() =>
            ChainConfig.ValidateBuiltShape(supervisor.ToJsonString()));
    }

    [Fact]
    public void SuppressedGuestRoutingStaysValidConfig()
    {
        // LAN on in settings, guest suppressed in the config:
        // routing options naming the absent guest must not
        // produce rules for a nonexistent inbound.
        var json = InboundConfig.Apply(Serving(),
            new LanSettings(false, true, "wayout", "secret"), 10085);
        var routed = RoutingConfig.Apply(json, new RoutingOptions(
            InternalInboundTags: new[] { EngineConstants.LocalInboundTag },
            IncludeLanGuard: true,
            LanGuestInboundTag: RoutingRules.LanGuestInboundTag));
        var config = JsonNode.Parse(routed)!.AsObject();
        Assert.DoesNotContain(config["routing"]!["rules"]!.AsArray(),
            rule => rule!.ToJsonString().Contains("socks-lan"));
        Assert.Equal(ChainConfig.ValidateBuiltShape(routed).User,
            "wayout-secondary");
    }

    [Fact]
    public void StatsTotalsParse()
    {
        var json = "{\"stat\":[" +
                   "{\"name\":\"inbound>>>socks-in>>>traffic>>>downlink\",\"value\":\"1000\"}," +
                   "{\"name\":\"inbound>>>socks-in>>>traffic>>>uplink\",\"value\":\"400\"}," +
                   "{\"name\":\"outbound>>>exit-out>>>traffic>>>downlink\",\"value\":\"9999\"}]}";
        var totals = InboundConfig.ParseInboundTotals(json, "socks-in");
        Assert.Equal((1000L, 400L), totals);
        Assert.Null(InboundConfig.ParseInboundTotals("not json", "socks-in"));
    }
}

public class UpdateCheckTests
{
    // Prerelease ordering, the same table the installer
    // downgrade guard mirrors in packaging/WayOut.iss: a beta
    // is older than its plain release and newer than every
    // older core, so 0.9.18-beta never replaces 0.9.18 and
    // 0.9.19-beta always replaces both.
    [Theory]
    [InlineData("v0.9.19-beta", "v0.9.18-beta", 1)]
    [InlineData("v0.9.19", "v0.9.19-beta", 1)]
    [InlineData("v0.9.18-beta", "v0.9.19-beta", -1)]
    [InlineData("v0.9.18-beta", "v0.9.18", -1)]
    [InlineData("v0.9.18", "v0.9.18-beta", 1)]
    [InlineData("v0.9.19-beta", "v0.9.18", 1)]
    [InlineData("v0.9.18", "v0.9.19-beta", -1)]
    [InlineData("v0.9.18-beta", "v0.9.18-beta", 0)]
    [InlineData("v0.9.18-beta.2", "v0.9.18-beta.10", -1)]
    [InlineData("v0.9.18-beta", "v0.9.18-beta.1", -1)]
    [InlineData("v0.9.18-beta.1", "v0.9.18-beta", 1)]
    [InlineData("v1.0.0", "v1.0.0", 0)]
    [InlineData("0.0.0-dev", "v0.9.19-beta", -1)]
    public void VersionOrdering(string a, string b, int sign) =>
        Assert.Equal(sign, Math.Sign(UpdateCheck.CompareVersions(a, b)));

    // User order 2026-12-21: the checker works outside and
    // inside the tunnel, and one filtered direct road must
    // never silence it. Network-off memory gates nothing: not
    // the launch check, not the dialogue. The auto toggle
    // alone decides.
    [Fact]
    public void NetworkOffNeverGatesLaunchOrDialogue()
    {
        Assert.True(UpdateCheck.LaunchCheckDue(
            autoUpdateCheck: true, networkOff: true));
        Assert.True(UpdateCheck.LaunchCheckDue(
            autoUpdateCheck: true, networkOff: false));
        Assert.False(UpdateCheck.LaunchCheckDue(
            autoUpdateCheck: false, networkOff: true));
        Assert.False(UpdateCheck.LaunchCheckDue(
            autoUpdateCheck: false, networkOff: false));

        var release = new ReleaseInfo(
            "0.9.19-beta", "", "", Array.Empty<string>());
        Assert.True(UpdateCheck.ShouldShowAutomatic(
            release, dismissedVersion: "", overlayOpen: false));
        Assert.False(UpdateCheck.ShouldShowAutomatic(
            release, dismissedVersion: "v0.9.19-beta",
            overlayOpen: false));
        Assert.False(UpdateCheck.ShouldShowAutomatic(
            release, dismissedVersion: "", overlayOpen: true));
    }

    // Road discipline: direct only from a settled disconnected
    // app, tunnel SOCKS only while connected, connecting and
    // jammed refuse rather than leak beside the entry.
    [Fact]
    public void RoadChoiceFollowsConnectionState()
    {
        Assert.Equal(UpdateRoad.Direct,
            UpdateCheck.RoadFor(ConnectionState.Disconnected));
        Assert.Equal(UpdateRoad.Direct,
            UpdateCheck.RoadFor(ConnectionState.Error));
        Assert.Equal(UpdateRoad.Tunnel,
            UpdateCheck.RoadFor(ConnectionState.Connected));
        Assert.Equal(UpdateRoad.Refused,
            UpdateCheck.RoadFor(ConnectionState.Connecting));
        Assert.Equal(UpdateRoad.Refused,
            UpdateCheck.RoadFor(ConnectionState.Jammed));
    }

    [Fact]
    public void RoadDeadlinesAreBounded()
    {
        Assert.Equal(TimeSpan.FromSeconds(10),
            UpdateCheck.DeadlineFor(UpdateRoad.Direct));
        Assert.Equal(TimeSpan.FromSeconds(20),
            UpdateCheck.DeadlineFor(UpdateRoad.Tunnel));
        Assert.True(
            UpdateCheck.DeadlineFor(UpdateRoad.Refused) <=
            TimeSpan.FromSeconds(20));
    }

    // Exactly one connected retry: a failed or refused launch
    // check arms it, a check that reached GitHub never does,
    // the toggle must be on, and armed or spent never re-arms.
    [Fact]
    public void ConnectedRetryArmsOnceOnlyOnFailure()
    {
        var refused = new UpdateResult(UpdateVerdict.Failed,
            null, "0.9.18-beta", "still connecting",
            UpdateFailure.Refused);
        var directFiltered = refused with
        {
            Failure = UpdateFailure.DirectNetwork,
        };
        var latest = new UpdateResult(UpdateVerdict.Latest,
            null, "0.9.18-beta", "no newer release");
        var newer = new UpdateResult(UpdateVerdict.Newer,
            new ReleaseInfo("0.9.19-beta", "", "",
                Array.Empty<string>()),
            "0.9.18-beta", "");

        Assert.True(UpdateCheck.ShouldArmConnectedRetry(
            refused, autoUpdateCheck: true,
            retryAlreadyArmedOrSpent: false));
        Assert.True(UpdateCheck.ShouldArmConnectedRetry(
            directFiltered, autoUpdateCheck: true,
            retryAlreadyArmedOrSpent: false));
        Assert.False(UpdateCheck.ShouldArmConnectedRetry(
            latest, autoUpdateCheck: true,
            retryAlreadyArmedOrSpent: false));
        Assert.False(UpdateCheck.ShouldArmConnectedRetry(
            newer, autoUpdateCheck: true,
            retryAlreadyArmedOrSpent: false));
        Assert.False(UpdateCheck.ShouldArmConnectedRetry(
            refused, autoUpdateCheck: false,
            retryAlreadyArmedOrSpent: false));
        Assert.False(UpdateCheck.ShouldArmConnectedRetry(
            refused, autoUpdateCheck: true,
            retryAlreadyArmedOrSpent: true));

        Assert.True(UpdateCheck.ConnectedRetryDue(
            armed: true, autoUpdateCheck: true,
            ConnectionState.Connected));
        Assert.False(UpdateCheck.ConnectedRetryDue(
            armed: true, autoUpdateCheck: true,
            ConnectionState.Connecting));
        Assert.False(UpdateCheck.ConnectedRetryDue(
            armed: true, autoUpdateCheck: true,
            ConnectionState.Disconnected));
        Assert.False(UpdateCheck.ConnectedRetryDue(
            armed: false, autoUpdateCheck: true,
            ConnectionState.Connected));
        Assert.False(UpdateCheck.ConnectedRetryDue(
            armed: true, autoUpdateCheck: false,
            ConnectionState.Connected));
    }

    [Fact]
    public void PickNewerNeedsWindowsAssetForArch()
    {
        var releases = UpdateCheck.ParseReleases(
            "[{\"tag_name\":\"v0.9.20-beta\",\"body\":\"## English\\n- x\"," +
            "\"html_url\":\"https://github.com/x\",\"assets\":[" +
            "{\"name\":\"WayOut-v0.9.20-beta-arm64-v8a.apk\"}]}," +
            "{\"tag_name\":\"v0.9.19-beta\",\"body\":\"\",\"html_url\":\"\"," +
            "\"assets\":[{\"name\":\"WayOut-v0.9.19-beta-win-x64.zip\"}]}]");
        var picked = UpdateCheck.PickNewer(releases, "v0.9.18-beta", "win-x64");
        Assert.Equal("0.9.19-beta", picked!.Version);
        Assert.Null(UpdateCheck.PickNewer(releases, "v0.9.19-beta", "win-x64"));
        Assert.Null(UpdateCheck.PickNewer(releases, "v0.9.18-beta", "win-arm64"));
    }

    [Fact]
    public void PickNewerDistinguishesPortableAndInstalled()
    {
        // One release, both roads' assets: each copy picks
        // only its own, and the picked release names it.
        var both = UpdateCheck.ParseReleases(
            "[{\"tag_name\":\"v0.9.19-beta\",\"body\":\"\"," +
            "\"html_url\":\"\",\"assets\":[" +
            "{\"name\":\"WayOut-v0.9.19-beta-win-x64.zip\"}," +
            "{\"name\":\"WayOut-v0.9.19-beta-win-x64-setup.exe\"}]}]");
        Assert.Equal("WayOut-v0.9.19-beta-win-x64.zip",
            UpdateCheck.PickNewer(
                both, "v0.9.18-beta", "win-x64",
                portable: true)!.UpdateAssetName);
        Assert.Equal("WayOut-v0.9.19-beta-win-x64-setup.exe",
            UpdateCheck.PickNewer(
                both, "v0.9.18-beta", "win-x64",
                portable: false)!.UpdateAssetName);
        // Only the other road's asset: no update for this
        // copy, never the wrong download.
        var setupOnly = UpdateCheck.ParseReleases(
            "[{\"tag_name\":\"v0.9.19-beta\",\"body\":\"\"," +
            "\"html_url\":\"\",\"assets\":[" +
            "{\"name\":\"WayOut-v0.9.19-beta-win-x64-setup.exe\"}]}]");
        Assert.Null(UpdateCheck.PickNewer(
            setupOnly, "v0.9.18-beta", "win-x64",
            portable: true));
        Assert.NotNull(UpdateCheck.PickNewer(
            setupOnly, "v0.9.18-beta", "win-x64",
            portable: false));
        var zipOnly = UpdateCheck.ParseReleases(
            "[{\"tag_name\":\"v0.9.19-beta\",\"body\":\"\"," +
            "\"html_url\":\"\",\"assets\":[" +
            "{\"name\":\"WayOut-v0.9.19-beta-win-x64.zip\"}]}]");
        Assert.Null(UpdateCheck.PickNewer(
            zipOnly, "v0.9.18-beta", "win-x64",
            portable: false));
    }

    [Fact]
    public void PickNewerRefusesStaleAssetAndNonArrayAnswer()
    {
        var stale = UpdateCheck.ParseReleases(
            "[{\"tag_name\":\"v0.9.20-beta\",\"body\":\"\"," +
            "\"html_url\":\"https://example.com/evil\",\"assets\":[" +
            "{\"name\":\"WayOut-v0.9.19-beta-win-x64.zip\"}]}]");
        Assert.Null(UpdateCheck.PickNewer(
            stale, "v0.9.18-beta", "win-x64"));
        Assert.Equal(UpdateCheck.ReleasesPage, stale[0].HtmlUrl);
        Assert.Throws<System.Text.Json.JsonException>(() =>
            UpdateCheck.ParseReleases("{\"message\":\"rate limited\"}"));
    }

    [Fact]
    public void AndroidOnlyReleaseNeverPromptsWindows()
    {
        var releases = UpdateCheck.ParseReleases(
            "[42,\"x\",{\"tag_name\":\"v0.9.20-beta\"," +
            "\"body\":\"a\u202Eb\",\"html_url\":\"\"," +
            "\"assets\":[\"junk\"," +
            "{\"name\":\"WayOut-v0.9.20-beta-arm64-v8a.apk\"}," +
            "{\"name\":\"WayOut-v0.9.20-beta-armeabi-v7a.apk\"}]}]");
        Assert.Single(releases);
        Assert.DoesNotContain('\u202E', releases[0].Body);
        foreach (var portable in new[] { true, false })
        {
            var result = UpdateCheck.Evaluate(
                releases, "v0.9.18-beta", "win-x64", portable);
            Assert.Equal(UpdateVerdict.Latest, result.Verdict);
            Assert.Null(result.Release);
        }
    }

    [Fact]
    public void WindowsAssetReleasePromptsWindows()
    {
        var releases = UpdateCheck.ParseReleases(
            "[{\"tag_name\":\"v0.9.20-beta\",\"body\":\"\"," +
            "\"html_url\":\"\",\"assets\":[" +
            "{\"name\":\"WayOut-v0.9.20-beta-arm64-v8a.apk\"}," +
            "{\"name\":\"WayOut-v0.9.20-beta-win-x64-setup.exe\"}]}]");
        var installed = UpdateCheck.Evaluate(
            releases, "v0.9.19-beta", "win-x64", portable: false);
        Assert.Equal(UpdateVerdict.Newer, installed.Verdict);
        Assert.Equal("0.9.20-beta", installed.Release!.Version);
        Assert.Equal("WayOut-v0.9.20-beta-win-x64-setup.exe",
            installed.Release.UpdateAssetName);
        // Same release, portable road has no asset: no prompt.
        var portable = UpdateCheck.Evaluate(
            releases, "v0.9.19-beta", "win-x64", portable: true);
        Assert.Equal(UpdateVerdict.Latest, portable.Verdict);
        Assert.Null(portable.Release);
    }
}

// The update zip is the portable zip: its root portable.txt
// must be stripped from a staged update for a non-portable
// install before any swap road ships, or the swapped copy
// turns portable and orphans %LOCALAPPDATA% state. The strip
// is unwired library road today; these tests pin it so the
// wiring cannot forget it.
public class UpdateStagingTests : IDisposable
{
    private readonly string _staged = Path.Combine(
        Path.GetTempPath(), "wayout-update-staging-tests",
        Guid.NewGuid().ToString("N"));

    public UpdateStagingTests() => Directory.CreateDirectory(_staged);

    public void Dispose()
    {
        try { Directory.Delete(_staged, recursive: true); }
        catch { /* temp cleanup never fails a test run */ }
    }

    private string Marker =>
        Path.Combine(_staged, UpdateStaging.PortableMarkerFileName);

    [Fact]
    public void StripRemovesRootMarkerForInstalledCopy()
    {
        File.WriteAllText(Marker, "portable");
        File.WriteAllText(Path.Combine(_staged, "WayOut.exe"), "exe");
        Assert.True(UpdateStaging.StripPortableMarker(
            _staged, currentIsPortable: false));
        Assert.False(File.Exists(Marker));
        // Only the marker goes; the staged tree is untouched.
        Assert.True(File.Exists(Path.Combine(_staged, "WayOut.exe")));
        // Already clean is a quiet false, never a throw, so a
        // retry after a partial staging cannot wedge the road.
        Assert.False(UpdateStaging.StripPortableMarker(
            _staged, currentIsPortable: false));
    }

    [Fact]
    public void StripKeepsMarkerForPortableCopy()
    {
        File.WriteAllText(Marker, "portable");
        Assert.False(UpdateStaging.StripPortableMarker(
            _staged, currentIsPortable: true));
        Assert.True(File.Exists(Marker));
    }

    [Fact]
    public void StripRemovesReadOnlyMarker()
    {
        File.WriteAllText(Marker, "portable");
        File.SetAttributes(Marker, FileAttributes.ReadOnly);
        Assert.True(UpdateStaging.StripPortableMarker(
            _staged, currentIsPortable: false));
        Assert.False(File.Exists(Marker));
    }

    [Fact]
    public void StripRefusesAmbiguousStagedTree()
    {
        Assert.Throws<ArgumentException>(() =>
            UpdateStaging.StripPortableMarker(
                "", currentIsPortable: false));
        Assert.Throws<DirectoryNotFoundException>(() =>
            UpdateStaging.StripPortableMarker(
                Path.Combine(_staged, "missing"),
                currentIsPortable: false));
        Directory.CreateDirectory(Marker);
        Assert.Throws<IOException>(() =>
            UpdateStaging.StripPortableMarker(
                _staged, currentIsPortable: false));
    }
}

public class SettingsValidationTests
{
    [Fact]
    public void TornValuesFallBack()
    {
        var settings = new Settings
        {
            ThemeMode = "neon",
            Accent = "plaid",
            Mode = "Teleport",
            ExitCountryCode = "nld",
            SocksPort = 80,
            WindowWidth = double.NaN,
            WindowHeight = 10,
            WindowLeft = double.PositiveInfinity,
            WindowTop = 100,
            EntryPlanOffset = -5,
            KnownMciNetworks = new List<string>
                { "cell:abc", "cell:abc", " ", new string('x', 200) },
        };
        settings.Validate();
        Assert.Equal("system", settings.ThemeMode);
        Assert.Equal("default", settings.Accent);
        Assert.Equal(ConnectionMode.Tun, settings.ConnectionMode);
        Assert.Equal("", settings.ExitCountryCode);
        Assert.Equal(10808, settings.SocksPort);
        Assert.Equal(1100, settings.WindowWidth);
        Assert.Equal(480, settings.WindowHeight);
        Assert.Null(settings.WindowLeft);
        Assert.Null(settings.WindowTop);
        Assert.Equal(0, settings.EntryPlanOffset);
        Assert.Equal(new[] { "cell:abc" }, settings.KnownMciNetworks);
        // Numeric spellings of undefined enum values refuse.
        settings.Accent = "999";
        settings.Mode = "999";
        settings.Validate();
        Assert.Equal("default", settings.Accent);
        Assert.Equal(ConnectionMode.Tun, settings.ConnectionMode);
    }

    [Fact]
    public void WindowClampKeepsGrabbableStrip()
    {
        var (left, top, width, height) = WindowPlacement.Clamp(
            left: 5000, top: -300, width: 4000, height: 3000,
            virtualLeft: 0, virtualTop: 0,
            virtualWidth: 1920, virtualHeight: 1080);
        Assert.Equal(1920, width);
        Assert.Equal(1080, height);
        Assert.True(left <= 1920 - 120);
        Assert.Equal(0, top);
    }
}

public class PoisonLineParserTests
{
    private const string Uuid = "11111111-2222-3333-4444-555555555555";

    [Fact]
    public void RealityWithoutPublicKeyIsSkipped()
    {
        Assert.Null(ConfigLinkParser.TryParse(
            $"vless://{Uuid}@example.com:443?type=tcp&security=reality" +
            "&sni=www.microsoft.com&fp=chrome#NL", false));
        Assert.NotNull(ConfigLinkParser.TryParse(
            $"vless://{Uuid}@example.com:443?type=tcp&security=reality" +
            "&sni=www.microsoft.com&fp=chrome&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA#NL", false));
    }

    [Fact]
    public void NonUuidVlessAndBadFingerprintAreSkipped()
    {
        Assert.Null(ConfigLinkParser.TryParse(
            "vless://not-a-uuid@example.com:443?security=tls#NL", false));
        Assert.Null(ConfigLinkParser.TryParse(
            $"vless://{Uuid}@example.com:443?security=tls&fp=opera#NL",
            false));
        Assert.Null(ConfigLinkParser.TryParse(
            $"vless://{Uuid}@example.com:443?security=xtls#NL", false));
    }

    [Fact]
    public void BadShadowsocksMethodIsSkipped()
    {
        var bad = "ss://" + Convert.ToBase64String(
            System.Text.Encoding.UTF8.GetBytes("aes-999-ultra:secret")) +
            "@example.com:8388#US";
        Assert.Null(ConfigLinkParser.TryParse(bad, false));
        var good = "ss://" + Convert.ToBase64String(
            System.Text.Encoding.UTF8.GetBytes("chacha20-poly1305:secret")) +
            "@example.com:8388#US";
        Assert.NotNull(ConfigLinkParser.TryParse(good, false));
    }
}

public class EngineFindingsTests
{
    [Fact]
    public void HttpAndH2KeepHostListAndPath()
    {
        foreach (var type in new[] { "http", "h2" })
        {
            var parsed = ConfigLinkParser.TryParse(
                "vless://11111111-2222-3333-4444-555555555555" +
                "@example.com:443?type=" + type +
                "&security=tls&sni=example.com" +
                "&host=a.example%2Cb.example&path=%2Fh2path#NL",
                false);
            Assert.NotNull(parsed);
            var stream = parsed!.Candidate.Outbound["streamSettings"]!
                .AsObject();
            Assert.Equal("h2", stream["network"]!.GetValue<string>());
            var http = stream["httpSettings"]!.AsObject();
            Assert.Equal("/h2path", http["path"]!.GetValue<string>());
            var hosts = http["host"]!.AsArray();
            Assert.Equal(2, hosts.Count);
            Assert.Equal("a.example", hosts[0]!.GetValue<string>());
            Assert.Equal("b.example", hosts[1]!.GetValue<string>());
        }
        // vmess net h2 carries host and path in its own fields.
        var vmess = "vmess://" + Convert.ToBase64String(
            Encoding.UTF8.GetBytes(
                "{\"v\":\"2\",\"ps\":\"DE\",\"add\":\"example.de\"," +
                "\"port\":\"443\",\"id\":" +
                "\"11111111-2222-3333-4444-555555555555\",\"aid\":\"0\"," +
                "\"net\":\"h2\",\"type\":\"none\"," +
                "\"host\":\"cdn.example.de\",\"path\":\"/vmess-h2\"," +
                "\"tls\":\"tls\",\"sni\":\"example.de\"}"));
        var parsedVmess = ConfigLinkParser.TryParse(vmess, false);
        Assert.NotNull(parsedVmess);
        var vmessStream = parsedVmess!.Candidate
            .Outbound["streamSettings"]!.AsObject();
        Assert.Equal("h2",
            vmessStream["network"]!.GetValue<string>());
        Assert.Equal("/vmess-h2",
            vmessStream["httpSettings"]!["path"]!
                .GetValue<string>());
        Assert.Equal("cdn.example.de",
            vmessStream["httpSettings"]!["host"]![0]!
                .GetValue<string>());
    }

    [Fact]
    public void StrandedKillSwitchNeverReinstallsWhenOff()
    {
        Assert.False(AppController.KillSwitchReinstallAllowed(
            settingOn: false, stranded: true));
        Assert.True(AppController.KillSwitchReinstallAllowed(
            settingOn: true, stranded: true));
        // Standing session set, setting toggled off mid-session:
        // its LAN permit still maintains until teardown.
        Assert.True(AppController.KillSwitchReinstallAllowed(
            settingOn: false, stranded: false));
    }

    [Fact]
    public void FirewallHelperNeverLaunchesIntoOwnedSession()
    {
        // Clean launch: stops right after the rule.
        Assert.True(AppController.FirewallHelperLaunchAllowed(
            helperStanding: false, tunUp: false,
            killSwitchUp: false));
        // Standing helper rides its own session.
        Assert.True(AppController.FirewallHelperLaunchAllowed(
            helperStanding: true, tunUp: true,
            killSwitchUp: true));
        // TUN or filters standing with no live helper: a fresh
        // helper would remain elevated owning neither.
        Assert.False(AppController.FirewallHelperLaunchAllowed(
            helperStanding: false, tunUp: true,
            killSwitchUp: false));
        Assert.False(AppController.FirewallHelperLaunchAllowed(
            helperStanding: false, tunUp: false,
            killSwitchUp: true));
    }

    [Fact]
    public void SpeedPhaseEndsWhenAllWorkersDie()
    {
        Assert.True(SpeedTestRunner.AllWorkersDone(
            new[] { Task.CompletedTask, Task.CompletedTask }));
        var pending = new TaskCompletionSource();
        Assert.False(SpeedTestRunner.AllWorkersDone(
            new[] { Task.CompletedTask, pending.Task }));
        Assert.False(SpeedTestRunner.AllWorkersDone(
            Array.Empty<Task>()));
    }

    [Fact]
    public void GeoFetchNeverReattributesStandingFiles()
    {
        var required = GeoData.RequiredNames(
            routingEnabled: false, bypassLan: true,
            killSwitch: false);
        Assert.Equal(
            new[] { "geosite.dat", GeoData.SmallFileName },
            required);
        var valid = required.ToHashSet();
        // Valid geosite from another source refetches; the
        // unrelated geoip is not in required and never fetched.
        var fetch = GeoData.FilesToFetch(required, valid,
            new Dictionary<string, string>
            {
                ["geosite.dat"] = "Old/source",
                [GeoData.SmallFileName] = GeoData.SmallSource,
            },
            "New/source");
        Assert.Equal(new[] { "geosite.dat" }, fetch);
        // Same source standing valid: nothing downloads, so
        // nothing earns a fresh source record.
        Assert.Empty(GeoData.FilesToFetch(required, valid,
            new Dictionary<string, string>
            {
                ["geosite.dat"] = "New/source",
                [GeoData.SmallFileName] = GeoData.SmallSource,
            },
            "New/source"));
        // Iran posture: both source files refetch on a source
        // change, the fixed-road small file does not.
        var iran = GeoData.RequiredNames(true, true, false);
        Assert.Equal(GeoData.FileNames, iran);
        Assert.Equal(
            new[] { "geosite.dat", "geoip.dat" },
            GeoData.FilesToFetch(iran, iran.ToHashSet(),
                new Dictionary<string, string>(), "New/source"));
        // Kill switch on, no routing: no geo road.
        Assert.Empty(GeoData.RequiredNames(false, true, true));
        Assert.Empty(GeoData.RequiredNames(false, false, false));
    }

    private static byte[] Varint(long value)
    {
        var bytes = new List<byte>();
        do
        {
            var b = (byte)(value & 0x7F);
            value >>= 7;
            bytes.Add(value > 0 ? (byte)(b | 0x80) : b);
        } while (value > 0);
        return bytes.ToArray();
    }

    private static byte[] Field(byte tag, byte[] payload) =>
        new[] { tag }.Concat(Varint(payload.Length))
            .Concat(payload).ToArray();

    private static byte[] GeositeEntry(string code)
    {
        var domain = Encoding.UTF8.GetBytes(
            new string('a', 180) + ".example");
        var inner = new byte[] { 0x08, 0x02 }
            .Concat(Field(0x12, domain)).ToArray();
        var payload = Field(0x0A, Encoding.UTF8.GetBytes(code))
            .Concat(Field(0x12, inner)).ToArray();
        return Field(0x0A, payload);
    }

    private static byte[] SmallEntry()
    {
        var inner = Field(0x0A, new byte[] { 127, 0, 0, 1 })
            .Concat(new byte[] { 0x10, 8 }).ToArray();
        var payload = Field(0x0A, Encoding.UTF8.GetBytes("PRIVATE"))
            .Concat(Field(0x12, inner)).ToArray();
        return Field(0x0A, payload);
    }

    [Fact]
    public void PrivateOnlyReadinessIgnoresGeoip()
    {
        var dir = Directory.CreateDirectory(Path.Combine(
            Path.GetTempPath(), Guid.NewGuid().ToString("N")));
        try
        {
            File.WriteAllBytes(
                Path.Combine(dir.FullName, "geosite.dat"),
                new[]
                {
                    "PRIVATE", "CATEGORY-ADS-ALL", "CATEGORY-IR",
                    "X-ONE", "X-TWO",
                }.SelectMany(GeositeEntry).ToArray());
            File.WriteAllBytes(
                Path.Combine(dir.FullName, GeoData.SmallFileName),
                Enumerable.Range(0, 4)
                    .SelectMany(_ => SmallEntry()).ToArray());
            File.WriteAllText(
                Path.Combine(dir.FullName, "geoip.dat"),
                "not a geo file at all");
            var required = GeoData.RequiredNames(
                routingEnabled: false, bypassLan: true,
                killSwitch: false);
            Assert.True(GeoData.AllValid(dir.FullName, required));
            Assert.False(GeoData.AllValid(dir.FullName));
        }
        finally { dir.Delete(recursive: true); }
    }
}
