// SPDX-License-Identifier: AGPL-3.0-only
// Routing and split applied to a built serving config. Order is
// the contract: secondary rule 0 first, LAN guard, process
// bypass, Iran preset, catch-all chained exit, stats api last.
// Direct and block outbounds join after the chained exit, never
// first. Validation in ChainConfig refuses any other shape.
using System.Text.Json;
using System.Text.Json.Nodes;
using WayOut.Engine;

namespace WayOut.App;

public static class RoutingConfig
{
    public static string Apply(string servingJson, RoutingOptions options)
    {
        var config = JsonNode.Parse(servingJson) as JsonObject
            ?? throw new InvalidOperationException(
                "serving config is not a JSON object");
        var routing = config["routing"] as JsonObject
            ?? throw new InvalidOperationException(
                "serving config has no routing");
        var oldRules = (routing["rules"] as JsonArray ?? new JsonArray())
            .OfType<JsonObject>().ToList();
        if (oldRules.Count == 0)
            throw new InvalidOperationException(
                "serving config has no routing rules");
        var secondary = (JsonObject)oldRules[0].DeepClone();
        var catchAlls = new List<JsonObject>();
        JsonObject? apiRule = null;
        foreach (var rule in oldRules.Skip(1))
        {
            var inbound = (rule["inboundTag"] as JsonArray)?
                .FirstOrDefault()?.GetValue<string>();
            if (inbound == InboundConfig.ApiTag)
                apiRule = (JsonObject)rule.DeepClone();
            else
                catchAlls.Add((JsonObject)rule.DeepClone());
        }
        // LAN guest catch-all: chained exit only, guard rules sit
        // ahead of it in ComposeServingRules.
        if (options.LanGuestInboundTag is not null &&
            (config["inbounds"] as JsonArray ?? new JsonArray())
                .OfType<JsonObject>().Any(inbound =>
                    inbound["tag"]?.GetValue<string>() ==
                    options.LanGuestInboundTag) &&
            catchAlls.All(rule =>
                (rule["inboundTag"] as JsonArray)?.FirstOrDefault()
                    ?.GetValue<string>() != options.LanGuestInboundTag))
        {
            catchAlls.Add(new JsonObject
            {
                ["type"] = "field",
                ["inboundTag"] = new JsonArray
                    { JsonValue.Create(options.LanGuestInboundTag) },
                ["outboundTag"] = EngineConstants.ExitOutTag,
            });
        }
        // A suppressed guest (firewall, probe failure, no bind,
        // blank auth) leaves no socks-lan inbound in the config,
        // while the caller options still name the guest from the
        // LAN setting alone. Rules naming an absent inbound are
        // an invalid config Xray refuses whole, so the guest
        // options stand only when the guest inbound does.
        var guestPresent = options.LanGuestInboundTag is not null &&
            (config["inbounds"] as JsonArray ?? new JsonArray())
                .OfType<JsonObject>().Any(inbound =>
                    inbound["tag"]?.GetValue<string>() ==
                    options.LanGuestInboundTag);
        if (!guestPresent && options.LanGuestInboundTag is not null)
            options = options with
            {
                IncludeLanGuard = false,
                LanGuestInboundTag = null,
            };
        var rules = RoutingRules.ComposeServingRules(
            secondary, options, catchAlls);
        if (apiRule is not null) rules.Add(apiRule);
        routing["rules"] = rules;
        var outbounds = config["outbounds"] as JsonArray ?? new JsonArray();
        config["outbounds"] = outbounds;
        foreach (var outbound in RoutingRules.BuildOutbounds(options))
            outbounds.Add(outbound!.DeepClone());
        // DNS mechanism, Android DnsConfig whole: section, and
        // sniffing so domain rules and fakedns see names. Local
        // and guest routeOnly false (Android socks shape); TUN
        // routeOnly true; fakedns rides destOverride exactly
        // while a fakedns scope stands.
        config["dns"] = DnsConfig.BuildSection(options);
        // Fakedns sniffing follows the fakedns scope, manual
        // domain scopes included, never routing-active alone:
        // manual domains with routing off still stand a
        // fakedns server and destOverride must name it.
        var active = DnsConfig.HasFakednsScope(options);
        foreach (var inbound in (config["inbounds"] as JsonArray
                     ?? new JsonArray()).OfType<JsonObject>())
        {
            var tag = inbound["tag"]?.GetValue<string>();
            if (tag is EngineConstants.LocalInboundTag
                or RoutingRules.LanGuestInboundTag)
            {
                var dest = new JsonArray { "http", "tls", "quic" };
                if (active) dest.Add("fakedns");
                inbound["sniffing"] = new JsonObject
                {
                    ["enabled"] = true,
                    ["destOverride"] = dest,
                    ["routeOnly"] = false,
                };
            }
            else if (tag == TunInbound.TunTag)
            {
                var dest = new JsonArray { "http", "tls", "quic" };
                if (active) dest.Add("fakedns");
                inbound["sniffing"] = new JsonObject
                {
                    ["enabled"] = true,
                    ["destOverride"] = dest,
                    ["routeOnly"] = true,
                };
            }
        }
        var json = config.ToJsonString(
            new JsonSerializerOptions { WriteIndented = true });
        ChainConfig.ValidateBuiltShape(json);
        return json;
    }
}
