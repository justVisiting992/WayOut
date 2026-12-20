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
                   "&pbk=publickey&sid=abcd&flow=xtls-rprx-vision#" +
                   Uri.EscapeDataString("🇳🇱 Netherlands");
        var parsed = ConfigLinkParser.TryParse(line, requireCountryProof: true);
        Assert.NotNull(parsed);
        Assert.Equal("NL", parsed!.CountryCode);
        Assert.Equal("NL", parsed.Candidate.ExpectedCountry);
        Assert.Equal("vless", parsed.Candidate.Outbound["protocol"]!.GetValue<string>());
        var stream = parsed.Candidate.Outbound["streamSettings"]!.AsObject();
        Assert.Equal("reality", stream["security"]!.GetValue<string>());
        Assert.Equal("publickey",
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
        Assert.Equal("US", parsedSs.CountryCode);

        var trojan = "trojan://secret@example.com:443?sni=example.com#FR";
        Assert.Equal("trojan",
            ConfigLinkParser.TryParse(trojan, false)!.Candidate
                .Outbound["protocol"]!.GetValue<string>());
    }

    [Fact]
    public void UnsupportedAndBrokenLinesAreSkipped()
    {
        Assert.Null(ConfigLinkParser.TryParse("hy2://secret@example.com:443", false));
        Assert.Null(ConfigLinkParser.TryParse("tuic://x@example.com:443", false));
        Assert.Null(ConfigLinkParser.TryParse("vless://not-a-uri", false));
        Assert.Null(ConfigLinkParser.TryParse("garbage", false));
        Assert.False(ConfigLinkParser.IsSupportedScheme("hy2://x"));
        Assert.True(ConfigLinkParser.IsSupportedScheme("vless://x"));
    }

    [Fact]
    public void CountryFromRemarkNameAndCode()
    {
        Assert.Equal("DE", ConfigLinkParser.CountryOfRemark("Germany fast"));
        Assert.Equal("JP", ConfigLinkParser.CountryOfRemark("node JP 12"));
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
            new LanSettings(true, true, "wayout", "secret"), 10085);
        var config = JsonNode.Parse(json)!.AsObject();
        var inbound = config["inbounds"]!.AsArray()
            .Select(n => n!.AsObject())
            .Single(i => i["tag"]!.GetValue<string>() == "socks-in");
        Assert.Equal("0.0.0.0", inbound["listen"]!.GetValue<string>());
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
            Serving(), new LanSettings(true, true, "", ""), 10085));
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
    [Theory]
    [InlineData("v0.9.19-beta", "v0.9.18-beta", 1)]
    [InlineData("v0.9.19", "v0.9.19-beta", 1)]
    [InlineData("v0.9.18-beta", "v0.9.19-beta", -1)]
    [InlineData("v1.0.0", "v1.0.0", 0)]
    [InlineData("0.0.0-dev", "v0.9.19-beta", -1)]
    public void VersionOrdering(string a, string b, int sign) =>
        Assert.Equal(sign, Math.Sign(UpdateCheck.CompareVersions(a, b)));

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
        Assert.Equal("v0.9.19-beta", picked!.Version);
        Assert.Null(UpdateCheck.PickNewer(releases, "v0.9.19-beta", "win-x64"));
        Assert.Null(UpdateCheck.PickNewer(releases, "v0.9.18-beta", "win-arm64"));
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
        };
        settings.Validate();
        Assert.Equal("system", settings.ThemeMode);
        Assert.Equal("default", settings.Accent);
        Assert.Equal(ConnectionMode.Tun, settings.ConnectionMode);
        Assert.Equal("", settings.ExitCountryCode);
        Assert.Equal(10808, settings.SocksPort);
        Assert.Equal(960, settings.WindowWidth);
        Assert.Equal(560, settings.WindowHeight);
        Assert.Null(settings.WindowLeft);
        Assert.Null(settings.WindowTop);
        Assert.Equal(0, settings.EntryPlanOffset);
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
            "&sni=www.microsoft.com&fp=chrome&pbk=publickey#NL", false));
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
