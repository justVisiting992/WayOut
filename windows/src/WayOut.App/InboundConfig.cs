// SPDX-License-Identifier: AGPL-3.0-only
// LAN sharing and traffic stats applied to the serving config.
//
// Why post-processing: ChainConfig.Serving and ServingTun build the
// local inbound as loopback noauth and expose no LAN or stats
// surface, and Engine is out of the M6 edit scope. The controller
// therefore takes the exact JSON the Engine built, mutates only
// the socks-in inbound (bind address and auth) and adds the Xray
// stats API inbound, then swaps it in through the supervisor.
// Routing rules, the secondary inbound at position 0 and the
// chained exit are never touched here; a test pins that.
//
// Authenticated LAN is the default: bind the RFC1918 LAN
// address with auth "password" and one account. A wildcard or
// public bind refuses here and in the spawn validator, so
// sharing can never become an internet-facing proxy.
// Unauthenticated LAN is the explicit
// toggle only, and the panel carries the plain warning. LAN off
// always returns the inbound to loopback noauth, whatever the
// toggles say, so a stale credential can never widen the bind.
using System.Text.Json;
using System.Text.Json.Nodes;
using WayOut.Engine;

namespace WayOut.App;

public sealed record LanSettings(bool On, bool Authenticated, string User, string Password, string Bind = "");

public static class InboundConfig
{
    public const string ApiTag = "api-in";
    public const string StatsInboundTag = EngineConstants.LocalInboundTag;

    public static string Apply(string servingJson, LanSettings lan, int apiPort)
    {
        var config = JsonNode.Parse(servingJson) as JsonObject
            ?? throw new InvalidOperationException("serving config is not a JSON object");
        ApplyLan(config, lan);
        ApplyStats(config, apiPort);
        return config.ToJsonString(new JsonSerializerOptions { WriteIndented = true });
    }

    // TUN variant: the helper Xray local inbound stays loopback
    // noauth for verification only. LAN sharing is served by the
    // supervisor Xray inbound, so the TUN config never widens.
    // Ports that would collide with the supervisor Xray (local and
    // secondary) move to caller-picked free ports. The secondary
    // move must never capture Aether egress: Aether upstream is
    // built by the supervisor against its own secondary inbound on
    // the fixed port, and nothing here repoints the aether-entry
    // outbound or that upstream at the TUN secondary. The moved
    // secondary stays password authenticated with the selection
    // credentials and nobody is handed its port; the config file
    // carrying those credentials is deleted on TUN stop and on
    // every failure road (AppController.DeleteTunConfigFile).
    public static string ApplyTun(
        string servingTunJson, int localPort, int secondaryPort, int apiPort)
    {
        if (secondaryPort == EngineConstants.SecondaryPort ||
            secondaryPort == EngineConstants.AetherListenPort ||
            secondaryPort == localPort || secondaryPort == apiPort ||
            localPort == apiPort ||
            localPort == EngineConstants.SecondaryPort ||
            localPort == EngineConstants.AetherListenPort ||
            apiPort == EngineConstants.SecondaryPort ||
            apiPort == EngineConstants.AetherListenPort)
        {
            throw new InvalidOperationException(
                "TUN ports must stay distinct from the supervisor " +
                "secondary and Aether ports; refusing a config that " +
                "could capture Aether upstream");
        }
        var config = JsonNode.Parse(servingTunJson) as JsonObject
            ?? throw new InvalidOperationException("TUN config is not a JSON object");
        foreach (var inbound in Inbounds(config))
        {
            var tag = inbound["tag"]?.GetValue<string>();
            if (tag == EngineConstants.LocalInboundTag)
            {
                inbound["listen"] = EngineConstants.Loopback;
                inbound["port"] = localPort;
                inbound["settings"] = new JsonObject
                {
                    ["auth"] = "noauth",
                    ["udp"] = true,
                };
            }
            else if (tag == EngineConstants.SecondarySocksTag)
            {
                inbound["port"] = secondaryPort;
            }
        }
        ApplyStats(config, apiPort);
        return config.ToJsonString(new JsonSerializerOptions { WriteIndented = true });
    }

    private static IEnumerable<JsonObject> Inbounds(JsonObject config) =>
        (config["inbounds"] as JsonArray ?? new JsonArray())
            .OfType<JsonObject>();

    private static void ApplyLan(JsonObject config, LanSettings lan)
    {
        JsonObject? local = null;
        foreach (var inbound in Inbounds(config))
            if (inbound["tag"]?.GetValue<string>() ==
                EngineConstants.LocalInboundTag)
                local = inbound;
        if (local is null)
            throw new InvalidOperationException(
                "serving config has no local inbound");
        // Internal traffic stays loopback socks-in. LAN guests get
        // their own socks-lan inbound, Android tag, so routing
        // direct rules and the LAN guard can tell them apart.
        local["listen"] = EngineConstants.Loopback;
        local["settings"] = new JsonObject
        {
            ["auth"] = "noauth",
            ["udp"] = true,
        };
        var inbounds = config["inbounds"] as JsonArray ?? new JsonArray();
        config["inbounds"] = inbounds;
        for (var i = inbounds.Count - 1; i >= 0; i--)
            if (inbounds[i] is JsonObject item &&
                item["tag"]?.GetValue<string>() ==
                    RoutingRules.LanGuestInboundTag)
                inbounds.RemoveAt(i);
        if (!lan.On) return;
        if (!WayOut.Windows.LanListenRoad.TryCreate(
                "pinned", 10808, lan.Bind, out _, out _))
            throw new InvalidOperationException(
                "LAN sharing needs an RFC1918 bind address; " +
                "wildcard and public binds refuse");
        if (lan.Authenticated &&
            (lan.User.Length == 0 || lan.Password.Length == 0))
            throw new InvalidOperationException(
                "LAN sharing with auth needs a username and password");
        var guest = (JsonObject)local.DeepClone();
        guest["tag"] = RoutingRules.LanGuestInboundTag;
        // SOCKS only, Android guest shape: the clone would
        // otherwise expose an HTTP proxy beside the SOCKS road
        // the QR advertises, wider in unauthenticated mode.
        guest["protocol"] = "socks";
        guest["listen"] = lan.Bind.Trim();
        guest["settings"] = lan.Authenticated
            ? new JsonObject
            {
                ["auth"] = "password",
                ["accounts"] = new JsonArray
                {
                    new JsonObject
                    {
                        ["user"] = lan.User,
                        ["pass"] = lan.Password,
                    },
                },
                ["udp"] = true,
            }
            : new JsonObject { ["auth"] = "noauth", ["udp"] = true };
        inbounds.Add(guest);
    }

    // Xray stats road: stats object, api service, policy counters
    // for inbounds, and a loopback dokodemo-door api inbound routed
    // to the api outbound. The controller reads counters with the
    // core's own `xray api statsquery` command; no gRPC client and
    // no invented protocol. The api rule is appended last so rule
    // position 0 (secondary to exit-node) never moves.
    private static void ApplyStats(JsonObject config, int apiPort)
    {
        config["stats"] = new JsonObject();
        config["api"] = new JsonObject
        {
            ["tag"] = ApiTag,
            ["services"] = new JsonArray { JsonValue.Create("StatsService") },
        };
        config["policy"] = new JsonObject
        {
            ["system"] = new JsonObject
            {
                ["statsInboundUplink"] = true,
                ["statsInboundDownlink"] = true,
            },
        };
        var inbounds = config["inbounds"] as JsonArray ?? new JsonArray();
        config["inbounds"] = inbounds;
        inbounds.Add(new JsonObject
        {
            ["tag"] = ApiTag,
            ["listen"] = EngineConstants.Loopback,
            ["port"] = apiPort,
            ["protocol"] = "dokodemo-door",
            ["settings"] = new JsonObject { ["address"] = EngineConstants.Loopback },
        });
        var routing = config["routing"] as JsonObject ?? new JsonObject();
        config["routing"] = routing;
        var rules = routing["rules"] as JsonArray ?? new JsonArray();
        routing["rules"] = rules;
        rules.Add(new JsonObject
        {
            ["type"] = "field",
            ["inboundTag"] = new JsonArray { JsonValue.Create(ApiTag) },
            ["outboundTag"] = ApiTag,
        });
    }

    // Parse `xray api statsquery` JSON into inbound totals. Names
    // look like inbound>>>socks-in>>>traffic>>>downlink. Unknown
    // shapes return null so the caller keeps the last honest value
    // instead of showing a fabricated zero.
    public static (long Down, long Up)? ParseInboundTotals(string json, params string[] tags)
    {
        try
        {
            using var doc = JsonDocument.Parse(json);
            if (!doc.RootElement.TryGetProperty("stat", out var stats) ||
                stats.ValueKind != JsonValueKind.Array)
                return null;
            long down = 0, up = 0;
            var seen = false;
            foreach (var entry in stats.EnumerateArray())
            {
                var name = entry.TryGetProperty("name", out var n) ? n.GetString() ?? "" : "";
                var parts = name.Split(">>>", StringSplitOptions.None);
                if (parts.Length != 4 || parts[0] != "inbound" ||
                    !tags.Contains(parts[1]) || parts[2] != "traffic")
                    continue;
                var raw = entry.TryGetProperty("value", out var v)
                    ? v.ValueKind == JsonValueKind.String ? v.GetString() : v.ToString()
                    : null;
                if (!long.TryParse(raw, out var value) || value < 0)
                    continue;
                if (parts[3] == "downlink") { down += value; seen = true; }
                else if (parts[3] == "uplink") { up += value; seen = true; }
            }
            return seen ? (down, up) : null;
        }
        catch
        {
            return null;
        }
    }
}
