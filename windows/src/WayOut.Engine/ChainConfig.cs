// Modified file. Chain shape copied from patterniha/PattN, branch
// my-releases, Services/CoreConfig/V2ray/V2rayAetherService.cs
// (BuildAetherSecondaryInbound, BuildAetherExitRule, GenAether) and
// Global.cs tags, read 2026-12-20, GPL-3.0.
//
// Copied: Aether SOCKS outbound to 127.0.0.1:10819 with no mux and no
// stream settings; secondary mixed inbound on listen port +3 (10822),
// loopback, noauth, udp true, no sniffing so the destination the core
// gives is used as is; routing rule at position 0 sends secondary-socks
// to exit-node ahead of every other rule; exit-node is a freedom
// outbound; domainStrategy AsIs.
// Adaptations, named: WayOut inverts PattN's profile model. The exit
// config outbound is dialed through Aether by dialerProxy to the
// aether-entry outbound, so an exit config is never dialed direct, the
// Android axiom. An exit outbound that already carries a dialerProxy, a
// freedom, blackhole or dns protocol, or a colliding tag is refused
// rather than chained around. JSON is built with JsonNode directly;
// PattN's typed config model and template road are not copied.
//
// Not yet proven: the exit outbound JSON is supplied by the caller. The
// subscription link parser that turns list lines into outbounds is brain
// and list work, not in this file, and no config here has run in Xray.

using System.Text.Json;
using System.Text.Json.Nodes;

namespace WayOut.Engine;

/// <summary>
/// One exit candidate: a stable id for logs (never the credential), the
/// Xray outbound JSON the parser built, and the country it must prove
/// before serving when the pool demands it.
/// </summary>
public sealed record ExitCandidate(string Id, JsonObject Outbound, string? ExpectedCountry = null);

public sealed class ChainConfigException(string message) : Exception(message);

public static class ChainConfig
{
    private static readonly string[] RefusedProtocols = ["freedom", "blackhole", "dns", "loopback"];
    private static readonly string[] ReservedTags =
        [EngineConstants.SecondarySocksTag, EngineConstants.ExitNodeTag,
         EngineConstants.AetherEntryTag, EngineConstants.ExitOutTag, EngineConstants.LocalInboundTag, TunInbound.TunTag];

    /// <summary>
    /// Serving config for SOCKS mode: local mixed inbound to the serving
    /// exit, exit dialed through Aether, Aether egress through the
    /// secondary inbound to the freedom exit-node. Rule position 0 is
    /// always secondary to exit-node.
    /// </summary>
    public static string Serving(ExitCandidate serving, int localSocksPort)
    {
        var exit = ChainedExit(serving, EngineConstants.ExitOutTag);
        var config = new JsonObject
        {
            ["log"] = new JsonObject { ["loglevel"] = "warning" },
            ["inbounds"] = new JsonArray
            {
                MixedInbound(EngineConstants.LocalInboundTag, localSocksPort),
                SecondaryInbound(),
            },
            ["outbounds"] = new JsonArray
            {
                exit,
                AetherEntryOutbound(),
                ExitNodeOutbound(),
            },
            ["routing"] = new JsonObject
            {
                ["domainStrategy"] = "AsIs",
                ["rules"] = new JsonArray
                {
                    SecondaryRule(),
                    Rule(EngineConstants.LocalInboundTag, EngineConstants.ExitOutTag),
                },
            },
        };
        return config.ToJsonString(new JsonSerializerOptions { WriteIndented = true });
    }

    /// <summary>
    /// TUN serving config (M3): same chain as Serving, plus the Xray
    /// native TUN inbound routed to the serving exit. The local mixed
    /// inbound stays up so verification and terminal road keep working
    /// beside TUN. Rule position 0 is still secondary to exit-node;
    /// TUN traffic can never reach exit-node direct.
    /// </summary>
    public static string ServingTun(
        ExitCandidate serving, int localSocksPort,
        bool enableIPv6Address, bool ipv6DisabledByOs, bool hasGlobalIPv6Address)
    {
        var exit = ChainedExit(serving, EngineConstants.ExitOutTag);
        var config = new JsonObject
        {
            ["log"] = new JsonObject { ["loglevel"] = "warning" },
            ["inbounds"] = new JsonArray
            {
                MixedInbound(EngineConstants.LocalInboundTag, localSocksPort),
                SecondaryInbound(),
                TunInbound.Build(enableIPv6Address, ipv6DisabledByOs, hasGlobalIPv6Address),
            },
            ["outbounds"] = new JsonArray
            {
                exit,
                AetherEntryOutbound(),
                ExitNodeOutbound(),
            },
            ["routing"] = new JsonObject
            {
                ["domainStrategy"] = "AsIs",
                ["rules"] = new JsonArray
                {
                    SecondaryRule(),
                    Rule(EngineConstants.LocalInboundTag, EngineConstants.ExitOutTag),
                    Rule(TunInbound.TunTag, EngineConstants.ExitOutTag),
                },
            },
        };
        return config.ToJsonString(new JsonSerializerOptions { WriteIndented = true });
    }

    /// <summary>
    /// Checked-first test config: one loopback mixed inbound per
    /// candidate, each routed only to its candidate, every candidate
    /// dialed through Aether. The secondary inbound and its position 0
    /// rule are present exactly as in serving, so Aether egress behaves
    /// identically while testing and while serving.
    /// </summary>
    public static string TestBatch(
        IReadOnlyList<ExitCandidate> candidates,
        IReadOnlyList<int> testPorts)
    {
        if (candidates.Count != testPorts.Count)
        {
            throw new ChainConfigException("test batch needs one port per candidate");
        }
        var inbounds = new JsonArray { SecondaryInbound() };
        var outbounds = new JsonArray { AetherEntryOutbound(), ExitNodeOutbound() };
        var rules = new JsonArray { SecondaryRule() };
        for (var i = 0; i < candidates.Count; i++)
        {
            var inboundTag = $"test-in-{i}";
            var outboundTag = $"test-out-{i}";
            inbounds.Add(MixedInbound(inboundTag, testPorts[i]));
            outbounds.Add(ChainedExit(candidates[i], outboundTag));
            rules.Add(Rule(inboundTag, outboundTag));
        }
        var config = new JsonObject
        {
            ["log"] = new JsonObject { ["loglevel"] = "warning" },
            ["inbounds"] = inbounds,
            ["outbounds"] = outbounds,
            ["routing"] = new JsonObject
            {
                ["domainStrategy"] = "AsIs",
                ["rules"] = rules,
            },
        };
        return config.ToJsonString(new JsonSerializerOptions { WriteIndented = true });
    }

    /// <summary>
    /// The candidate outbound retagged and chained through Aether.
    /// Refusal, never repair: a missing protocol, a refused protocol, an
    /// existing dialerProxy or a reserved tag means this outbound cannot
    /// be proven to exit through Aether, so it does not run.
    /// </summary>
    private static JsonObject ChainedExit(ExitCandidate candidate, string tag)
    {
        var outbound = (JsonObject)candidate.Outbound.DeepClone();
        var protocol = TextOf(outbound["protocol"]);
        if (string.IsNullOrWhiteSpace(protocol))
        {
            throw new ChainConfigException($"candidate {candidate.Id} outbound has no protocol");
        }
        if (RefusedProtocols.Contains(protocol, StringComparer.OrdinalIgnoreCase))
        {
            throw new ChainConfigException(
                $"candidate {candidate.Id} protocol {protocol} would not exit through a config");
        }
        var ownTag = TextOf(outbound["tag"]);
        if (ownTag != null && ReservedTags.Contains(ownTag, StringComparer.Ordinal))
        {
            throw new ChainConfigException($"candidate {candidate.Id} tag {ownTag} collides with the chain");
        }
        var stream = outbound["streamSettings"] as JsonObject;
        var sockopt = stream?["sockopt"] as JsonObject;
        if (sockopt?["dialerProxy"] != null)
        {
            throw new ChainConfigException(
                $"candidate {candidate.Id} already names a dialerProxy; refusing to chain around it");
        }
        stream ??= new JsonObject();
        sockopt ??= new JsonObject();
        sockopt["dialerProxy"] = EngineConstants.AetherEntryTag;
        stream["sockopt"] = sockopt;
        outbound["streamSettings"] = stream;
        outbound["tag"] = tag;
        return outbound;
    }

    private static string? TextOf(JsonNode? node) =>
        node is JsonValue value && value.TryGetValue<string>(out var text) ? text : null;

    // Copied shape: SOCKS outbound to the core on loopback, no mux, no
    // stream settings; TLS and masks belong to the exit-node side.
    private static JsonObject AetherEntryOutbound() => new()
    {
        ["tag"] = EngineConstants.AetherEntryTag,
        ["protocol"] = "socks",
        ["settings"] = new JsonObject
        {
            ["address"] = EngineConstants.Loopback,
            ["port"] = EngineConstants.AetherListenPort,
        },
    };

    // Copied: freedom exit-node. In WayOut it carries only Aether's own
    // egress to Cloudflare; user traffic never routes here.
    private static JsonObject ExitNodeOutbound() => new()
    {
        ["tag"] = EngineConstants.ExitNodeTag,
        ["protocol"] = "freedom",
    };

    // Copied from BuildAetherSecondaryInbound: mixed, loopback, noauth,
    // udp, and no sniffing field at all.
    private static JsonObject SecondaryInbound() =>
        MixedInbound(EngineConstants.SecondarySocksTag, EngineConstants.SecondaryPort);

    private static JsonObject MixedInbound(string tag, int port) => new()
    {
        ["tag"] = tag,
        ["listen"] = EngineConstants.Loopback,
        ["port"] = port,
        ["protocol"] = "mixed",
        ["settings"] = new JsonObject { ["auth"] = "noauth", ["udp"] = true },
    };

    // Copied from BuildAetherExitRule. Always inserted at position 0.
    private static JsonObject SecondaryRule() =>
        Rule(EngineConstants.SecondarySocksTag, EngineConstants.ExitNodeTag);

    private static JsonObject Rule(string inboundTag, string outboundTag) => new()
    {
        ["type"] = "field",
        ["inboundTag"] = new JsonArray { inboundTag },
        ["outboundTag"] = outboundTag,
    };
}
