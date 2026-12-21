// SPDX-License-Identifier: AGPL-3.0-only
// Local proxy sharing defaults (user order 2026-12-21,
// battery and CPU): off on a fresh install, off when an old
// settings file has no LanOn field at all, and an explicit
// saved choice preserved exactly in both directions. Off
// also means no guest inbound stands in the serving config,
// even when credentials from an earlier enable remain saved
// and even when a stale guest inbound rides the input.
using System.Text.Json;
using System.Text.Json.Nodes;
using WayOut.App;
using WayOut.Engine;
using Xunit;

namespace WayOut.App.Tests;

public class LanSharingDefaultTests
{
    [Fact]
    public void FreshInstallSharingOffAuthOn()
    {
        var settings = new Settings();
        Assert.False(settings.LanOn);
        Assert.True(settings.LanAuthenticated);
        Assert.False(new AppState().LanOn);
        Assert.True(new AppState().LanAuthenticated);
    }

    [Fact]
    public void AbsentLanOnInOldSettingsFileLoadsOff()
    {
        // A settings file from before the field existed, or
        // with the field removed by hand. Saved credentials
        // alone never turn sharing on.
        var settings = JsonSerializer.Deserialize<Settings>(
            """{"LanAuthenticated":true,"LanUser":"wayout","LanPassword":"secret","SocksPort":10808}""")!;
        settings.Validate();
        Assert.False(settings.LanOn);
        Assert.True(settings.LanAuthenticated);
        Assert.Equal("wayout", settings.LanUser);
    }

    [Fact]
    public void ExplicitLanChoicePreservedExactly()
    {
        var on = JsonSerializer.Deserialize<Settings>(
            """{"LanOn":true,"LanAuthenticated":false}""")!;
        on.Validate();
        Assert.True(on.LanOn);
        Assert.False(on.LanAuthenticated);

        var off = JsonSerializer.Deserialize<Settings>(
            """{"LanOn":false,"LanAuthenticated":true}""")!;
        off.Validate();
        Assert.False(off.LanOn);
        Assert.True(off.LanAuthenticated);
    }

    [Fact]
    public void FreshSettingsSerializeSharingOff()
    {
        var json = JsonSerializer.Serialize(new Settings());
        using var doc = JsonDocument.Parse(json);
        Assert.False(doc.RootElement.GetProperty("LanOn")
            .GetBoolean());
        var roundTrip = JsonSerializer.Deserialize<Settings>(
            json)!;
        roundTrip.Validate();
        Assert.False(roundTrip.LanOn);
    }

    private static string Serving() => ChainConfig.Serving(
        new ExitCandidate("test", new JsonObject
        {
            ["protocol"] = "vless",
            ["settings"] = new JsonObject(),
        }), 10808, SecondaryCredentials.New());

    private static string[] InboundTags(string json) =>
        JsonNode.Parse(json)!["inbounds"]!.AsArray()
            .Select(node => node!.AsObject()["tag"]!
                .GetValue<string>())
            .ToArray();

    [Fact]
    public void SharingOffBuildsNoGuestInbound()
    {
        var json = InboundConfig.Apply(Serving(),
            new LanSettings(false, true, "wayout", "secret"),
            10085);
        Assert.DoesNotContain("socks-lan", InboundTags(json));
        var local = JsonNode.Parse(json)!["inbounds"]!.AsArray()
            .Select(node => node!.AsObject())
            .Single(inbound => inbound["tag"]!
                .GetValue<string>() == "socks-in");
        Assert.Equal("127.0.0.1",
            local["listen"]!.GetValue<string>());
    }

    [Fact]
    public void SharingOffRemovesStaleGuestInbound()
    {
        var shared = InboundConfig.Apply(Serving(),
            new LanSettings(true, true, "wayout", "secret",
                "192.168.1.20"), 10085);
        Assert.Contains("socks-lan", InboundTags(shared));
        var off = InboundConfig.Apply(shared,
            new LanSettings(false, true, "wayout", "secret"),
            10085);
        Assert.DoesNotContain("socks-lan", InboundTags(off));
    }
}
