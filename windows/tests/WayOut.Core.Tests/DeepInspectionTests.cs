// SPDX-License-Identifier: AGPL-3.0-only
// Deep-inspection fixes: proxySettings and sockopt validator
// strictness, guest bind guard.
using System.Text.Json.Nodes;
using WayOut.Engine;
using Xunit;

namespace WayOut.Core.Tests;

public class DeepInspectionValidatorTests
{
    private static ExitCandidate Candidate(JsonObject? extra = null)
    {
        var outbound = JsonNode.Parse(
            """{"protocol":"vless","settings":{"address":"example.com","port":443,"id":"00000000-0000-4000-8000-000000000001","encryption":"none"}}""")
            as JsonObject ?? throw new InvalidOperationException();
        if (extra is not null)
            foreach (var pair in extra)
                outbound[pair.Key] = pair.Value?.DeepClone();
        return new ExitCandidate("cand-1", outbound);
    }

    private static string Serving(ExitCandidate candidate) =>
        ChainConfig.Serving(candidate, 10808,
            SecondaryCredentials.New());

    [Fact]
    public void ProxySettingsRefusedAtBuildAndValidate()
    {
        var poisoned = Candidate(new JsonObject
        {
            ["proxySettings"] = new JsonObject
            {
                ["tag"] = EngineConstants.ExitNodeTag,
            },
        });
        Assert.Throws<ChainConfigException>(() => Serving(poisoned));

        var config = JsonNode.Parse(Serving(Candidate()))!.AsObject();
        var exit = config["outbounds"]!.AsArray()
            .Select(node => node!.AsObject())
            .Single(o => o["tag"]!.GetValue<string>() ==
                EngineConstants.ExitOutTag);
        exit["proxySettings"] = new JsonObject
        {
            ["tag"] = RoutingRules.DirectTag,
        };
        Assert.Throws<ChainConfigException>(() =>
            ChainConfig.ValidateBuiltShape(config.ToJsonString()));
    }

    [Fact]
    public void ChainedSockoptMustBeExactlyDialerProxy()
    {
        foreach (var sockopt in new[]
                 {
                     new JsonObject
                     {
                         ["dialerProxy"] =
                             EngineConstants.AetherEntryTag,
                         ["interface"] = "Ethernet",
                     },
                     new JsonObject
                     {
                         ["dialerProxy"] =
                             EngineConstants.AetherEntryTag,
                         ["mark"] = 7,
                     },
                     new JsonObject
                     {
                         ["dialerProxy"] =
                             EngineConstants.AetherEntryTag,
                         ["tproxy"] = "redirect",
                     },
                 })
        {
            var config = JsonNode.Parse(Serving(Candidate()))!.AsObject();
            var exit = config["outbounds"]!.AsArray()
                .Select(node => node!.AsObject())
                .Single(o => o["tag"]!.GetValue<string>() ==
                    EngineConstants.ExitOutTag);
            exit["streamSettings"]!["sockopt"] = sockopt;
            Assert.Throws<ChainConfigException>(() =>
                ChainConfig.ValidateBuiltShape(config.ToJsonString()));
        }
        // Candidate carrying any sockopt refuses at build.
        var bound = Candidate(new JsonObject
        {
            ["streamSettings"] = new JsonObject
            {
                ["sockopt"] = new JsonObject
                {
                    ["happyEyeballs"] = new JsonObject(),
                },
            },
        });
        Assert.Throws<ChainConfigException>(() => Serving(bound));
    }

    [Fact]
    public void MalformedStreamAndSockoptRefuse()
    {
        var config = JsonNode.Parse(Serving(Candidate()))!.AsObject();
        var aether = config["outbounds"]!.AsArray()
            .Select(node => node!.AsObject())
            .Single(o => o["tag"]!.GetValue<string>() ==
                EngineConstants.AetherEntryTag);
        aether["streamSettings"] = new JsonObject
        {
            ["sockopt"] = new JsonObject
            {
                ["dialerProxy"] = EngineConstants.ExitNodeTag,
            },
        };
        Assert.Throws<ChainConfigException>(() =>
            ChainConfig.ValidateBuiltShape(config.ToJsonString()));
    }

    [Theory]
    [InlineData("192.168.1.20", true)]
    [InlineData("10.0.0.5", true)]
    [InlineData("172.16.0.5", true)]
    [InlineData("172.31.255.5", true)]
    [InlineData("172.32.0.5", false)]
    [InlineData("203.0.113.5", false)]
    [InlineData("100.64.3.5", false)]
    [InlineData("0.0.0.0", false)]
    [InlineData("127.0.0.1", false)]
    [InlineData("169.254.1.2", false)]
    [InlineData("192.168.01.5", false)]
    [InlineData(null, false)]
    public void GuestBindIsRfc1918Only(string? listen, bool expected) =>
        Assert.Equal(expected,
            ChainConfig.IsPrivateGuestBind(listen));
}
