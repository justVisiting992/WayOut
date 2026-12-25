// SPDX-License-Identifier: GPL-3.0-only
// Modified file. Chain shape copied from patterniha/PattN, branch
// my-releases, Services/CoreConfig/V2ray/V2rayAetherService.cs
// (BuildAetherSecondaryInbound, BuildAetherExitRule, GenAether) and
// Global.cs tags, read 2026-12-20, GPL-3.0.
//
// Copied: Aether SOCKS outbound to 127.0.0.1:10819 with no mux and no
// stream settings; secondary mixed inbound on listen port +3 (10822),
// loopback, udp true, no sniffing so the destination the core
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
// M6 adaptations, named and stricter: the secondary inbound is
// password authenticated with per-start credentials instead of
// PattN noauth, because noauth on loopback let any local process dial
// the freedom exit-node direct, clearnet, around the whole chain.
// Aether proves itself with the same credentials in its upstream URL,
// which the supervisor builds; nobody else is handed them. TUN
// serving refuses to build without the physical uplink interface
// name and binds the freedom exit-node to it with sockopt.interface,
// because unbound freedom sockets route back into the TUN default
// route and loop. ValidateBuiltShape is the supervisor spawn
// contract: only configs of exactly this built shape may run.
//
// Not yet proven: the exit outbound JSON is supplied by the caller. The
// subscription link parser that turns list lines into outbounds is brain
// and list work, not in this file, and no config here has run in Xray.
// Whether Xray honours sockopt.interface for freedom on Windows and
// whether Aether accepts userinfo in its upstream URL are device
// proof owed; both fail closed (no egress) rather than open if not.

using System.Security.Cryptography;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace WayOut.Engine;

/// <summary>
/// One exit candidate: a stable id for logs (never the credential), the
/// Xray outbound JSON the parser built, and the country it must prove
/// before serving when the pool demands it.
/// </summary>
public sealed record ExitCandidate(string Id, JsonObject Outbound, string? ExpectedCountry = null);

/// <summary>
/// Per-start secondary inbound credentials. Generated fresh for every
/// chain start, carried only inside chain.json (deleted on stop and
/// on failure) and the Aether upstream argument the supervisor
/// builds. Never logged: ToString names no secret.
/// </summary>
public sealed record SecondaryCredentials(string User, string Password)
{
    public static SecondaryCredentials New() => new(
        "wayout-secondary",
        Convert.ToBase64String(RandomNumberGenerator.GetBytes(32))
            .Replace('+', '-').Replace('/', '_').TrimEnd('='));

    public override string ToString() => "SecondaryCredentials(<redacted>)";

    internal void RequireUsable()
    {
        if (string.IsNullOrWhiteSpace(User) || User.Any(c => c is ':' or '@' || char.IsWhiteSpace(c))
            || Password is null || Password.Length < 16
            || Password.Any(c => char.IsWhiteSpace(c) || char.IsControl(c)))
        {
            throw new ChainConfigException(
                "secondary credentials must be a plain user and a password of at least 16 characters");
        }
    }
}

public sealed class ChainConfigException(string message) : Exception(message);

public static class ChainConfig
{
    // One shared options instance: a fresh JsonSerializerOptions
    // per build throws away its internal caches every chain
    // start, test batch and reselection.
    private static readonly JsonSerializerOptions IndentedJson =
        new() { WriteIndented = true };
    private static readonly IReadOnlyList<string> RefusedProtocols =
        Array.AsReadOnly(new[] { "freedom", "blackhole", "dns", "loopback" });
    private static readonly IReadOnlyList<string> ReservedTags = Array.AsReadOnly(new[]
        { EngineConstants.SecondarySocksTag, EngineConstants.ExitNodeTag,
          EngineConstants.AetherEntryTag, EngineConstants.ExitOutTag,
          EngineConstants.LocalInboundTag, TunInbound.TunTag,
          RoutingRules.DirectTag, RoutingRules.BlockTag,
          RoutingRules.LanGuestInboundTag, DnsConfig.DnsOutTag,
          DnsConfig.ModuleTag, DnsConfig.DomesticTag });

    /// <summary>
    /// Serving config for SOCKS mode: local mixed inbound to the serving
    /// exit, exit dialed through Aether, Aether egress through the
    /// authenticated secondary inbound to the freedom exit-node. Rule
    /// position 0 is always secondary to exit-node.
    /// </summary>
    public static string Serving(
        ExitCandidate serving, int localSocksPort, SecondaryCredentials credentials,
        string? egressInterface = null)
    {
        credentials.RequireUsable();
        // Preflight fix: when TUN will rise beside this supervisor
        // config, the caller names the physical uplink here, before
        // TUN exists, so the freedom exit-node that actually carries
        // Aether egress (secondary rule 0 in THIS config) binds
        // outside the TUN default route. The helper TUN config's own
        // exit-node carries nothing: Aether upstream points at this
        // supervisor secondary, never at the moved TUN secondary.
        var bindInterface = egressInterface is null
            ? null : RequirePhysicalInterface(egressInterface);
        var exit = ChainedExit(serving, EngineConstants.ExitOutTag);
        var config = new JsonObject
        {
            ["log"] = new JsonObject { ["loglevel"] = "warning" },
            ["inbounds"] = new JsonArray
            {
                MixedInbound(EngineConstants.LocalInboundTag, localSocksPort),
                SecondaryInbound(credentials),
            },
            ["outbounds"] = new JsonArray
            {
                exit,
                AetherEntryOutbound(),
                ExitNodeOutbound(bindInterface),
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
        return config.ToJsonString(IndentedJson);
    }

    /// <summary>
    /// TUN serving config (M3): same chain as Serving, plus the Xray
    /// native TUN inbound routed to the serving exit. The local mixed
    /// inbound stays up so verification and terminal road keep working
    /// beside TUN. Rule position 0 is still secondary to exit-node;
    /// TUN traffic can never reach exit-node direct.
    /// M6: physicalInterface is required, the name of the real uplink
    /// adapter. The freedom exit-node binds to it, so Aether egress
    /// leaves on the physical road instead of routing back into the
    /// TUN default route. No interface name, no TUN config: refusing
    /// here is the fail-closed honest road until the caller can name
    /// the uplink.
    /// </summary>
    public static string ServingTun(
        ExitCandidate serving, int localSocksPort, SecondaryCredentials credentials,
        string? physicalInterface,
        bool enableIPv6Address, bool ipv6DisabledByOs, bool hasGlobalIPv6Address)
    {
        credentials.RequireUsable();
        var bindInterface = RequirePhysicalInterface(physicalInterface);
        var exit = ChainedExit(serving, EngineConstants.ExitOutTag);
        var config = new JsonObject
        {
            ["log"] = new JsonObject { ["loglevel"] = "warning" },
            ["inbounds"] = new JsonArray
            {
                MixedInbound(EngineConstants.LocalInboundTag, localSocksPort),
                SecondaryInbound(credentials),
                TunInbound.Build(enableIPv6Address, ipv6DisabledByOs, hasGlobalIPv6Address),
            },
            ["outbounds"] = new JsonArray
            {
                exit,
                AetherEntryOutbound(),
                ExitNodeOutbound(bindInterface),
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
        return config.ToJsonString(IndentedJson);
    }

    internal static string RequirePhysicalInterface(string? physicalInterface)
    {
        if (string.IsNullOrWhiteSpace(physicalInterface)
            || string.Equals(physicalInterface.Trim(), TunInbound.AdapterName,
                StringComparison.OrdinalIgnoreCase))
        {
            throw new ChainConfigException(
                "TUN serving needs the physical uplink interface name to bind " +
                "egress outside the TUN; refusing to build a looping config");
        }
        return physicalInterface.Trim();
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
        IReadOnlyList<int> testPorts,
        SecondaryCredentials credentials,
        string? egressInterface = null)
    {
        credentials.RequireUsable();
        if (candidates.Count != testPorts.Count)
        {
            throw new ChainConfigException("test batch needs one port per candidate");
        }
        // Dedupe test ports at build time, not only at pick time:
        // a repeated or fixed chain port makes Xray refuse the
        // whole batch and looks like a poison candidate.
        if (testPorts.Distinct().Count() != testPorts.Count ||
            testPorts.Any(port => port is < 1 or > 65535 ||
                port == EngineConstants.AetherListenPort ||
                port == EngineConstants.SecondaryPort))
        {
            throw new ChainConfigException(
                "test batch ports must be distinct and off the fixed chain ports");
        }
        var bindInterface = egressInterface is null
            ? null : RequirePhysicalInterface(egressInterface);
        var inbounds = new JsonArray { SecondaryInbound(credentials) };
        var outbounds = new JsonArray { AetherEntryOutbound(), ExitNodeOutbound(bindInterface) };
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
        return config.ToJsonString(IndentedJson);
    }

    /// <summary>
    /// The supervisor spawn contract. A config may run only if it is
    /// exactly the built shape: loopback inbounds only, secondary
    /// password authenticated (fixed port in the supervisor shape,
    /// moved off it in the TUN shape), rule 0 secondary to
    /// exit-node, every non-secondary inbound routed only to a chained
    /// exit, every exit dialed through Aether, no other freedom,
    /// blackhole, dns or loopback outbound, and a TUN inbound only
    /// beside a freedom exit-node bound to a physical interface.
    /// Returns the secondary credentials Aether must prove with.
    /// Anything else is refused before a core starts, so a caller
    /// cannot hand the supervisor a direct-egress config.
    /// </summary>
    public static SecondaryCredentials ValidateBuiltShape(string configJson)
    {
        JsonObject config;
        try
        {
            config = JsonNode.Parse(configJson) as JsonObject
                ?? throw new ChainConfigException("chain config is not a JSON object");
        }
        catch (JsonException ex)
        {
            throw new ChainConfigException($"chain config is not valid JSON: {ex.Message}");
        }
        foreach (var key in config.Select(pair => pair.Key))
        {
            if (key is not ("log" or "inbounds" or "outbounds" or "routing"
                or "stats" or "api" or "policy" or "dns"))
            {
                throw new ChainConfigException($"chain config carries an unbuilt section: {key}");
            }
        }
        var inbounds = Objects(config["inbounds"], "inbounds");
        var outbounds = Objects(config["outbounds"], "outbounds");
        var routing = config["routing"] as JsonObject
            ?? throw new ChainConfigException("chain config has no routing object");
        if (TextOf(routing["domainStrategy"]) != "AsIs")
        {
            throw new ChainConfigException("chain routing domainStrategy must be AsIs");
        }
        var rules = Objects(routing["rules"], "routing.rules");
        if (rules.Count == 0)
        {
            throw new ChainConfigException("chain routing has no rules");
        }

        ValidateStatsShape(config);
        ValidateDnsShape(config);
        var inboundTags = new HashSet<string>(StringComparer.Ordinal);
        var ports = new HashSet<string>(StringComparer.Ordinal);
        SecondaryCredentials? credentials = null;
        // The TUN shape is decided before the inbound walk: the
        // helper TUN config moves its secondary off the fixed
        // supervisor port so it can never capture Aether upstream
        // (InboundConfig.ApplyTun), while every supervisor shape
        // keeps the secondary on the fixed port Aether proves
        // against. One validator, two shapes, never both rules.
        var hasTun = inbounds.Any(inbound =>
            TextOf(inbound["tag"]) == TunInbound.TunTag);
        foreach (var inbound in inbounds)
        {
            var tag = TextOf(inbound["tag"])
                ?? throw new ChainConfigException("chain inbound has no tag");
            if (!inboundTags.Add(tag))
            {
                throw new ChainConfigException($"chain inbound tag repeats: {tag}");
            }
            var protocol = TextOf(inbound["protocol"]);
            if (tag == "api-in")
            {
                // Stats API road: loopback dokodemo-door to loopback,
                // routed only to the api tag by the rule check below.
                var apiSettings = inbound["settings"] as JsonObject;
                if (protocol != "dokodemo-door"
                    || TextOf(inbound["listen"]) != EngineConstants.Loopback
                    || TextOf(apiSettings?["address"]) != EngineConstants.Loopback
                    || apiSettings is null || apiSettings.Count != 1
                    || inbound.Count != 5)
                {
                    throw new ChainConfigException(
                        "api inbound must be dokodemo-door on loopback to loopback");
                }
                var apiPort = IntOf(inbound["port"])
                    ?? throw new ChainConfigException("api inbound has no port");
                if (apiPort is < 1 or > 65535
                    || apiPort == EngineConstants.AetherListenPort
                    || apiPort == EngineConstants.SecondaryPort
                    || !ports.Add(EngineConstants.Loopback + ":" + apiPort))
                {
                    throw new ChainConfigException($"api inbound port {apiPort} is not usable");
                }
                continue;
            }
            if (tag == TunInbound.TunTag)
            {
                if (protocol != "tun")
                {
                    throw new ChainConfigException("tun inbound must use the tun protocol");
                }
                ValidateTunInbound(inbound);
                continue;
            }
            // Loopback only, except the separate LAN guest inbound
            // on its interface address. Guest traffic is routed
            // only to a chained exit or block by the rule check.
            var listen = TextOf(inbound["listen"]);
            var isGuest = tag == RoutingRules.LanGuestInboundTag;
            // Guest bind is RFC1918 only: a public uplink
            // address or a wildcard would turn sharing into an
            // internet-facing proxy, authenticated or not.
            if (isGuest
                ? protocol != "socks" || !IsPrivateGuestBind(listen)
                : protocol != "mixed" ||
                    listen != EngineConstants.Loopback)
            {
                throw new ChainConfigException(
                    $"chain inbound {tag} must be mixed on loopback only");
            }
            var port = IntOf(inbound["port"])
                ?? throw new ChainConfigException($"chain inbound {tag} has no port");
            if (port is < 1 or > 65535 || port == EngineConstants.AetherListenPort
                || !ports.Add((listen ?? "") + ":" + port))
            {
                throw new ChainConfigException($"chain inbound {tag} port {port} is not usable");
            }
            var settings = inbound["settings"] as JsonObject;
            ValidateInboundSettings(inbound, tag, settings);
            if (tag == EngineConstants.SecondarySocksTag)
            {
                // Supervisor shape: fixed port, the one Aether
                // upstream dials. TUN shape: any other port, so
                // the helper core can never take the supervisor
                // secondary socket and capture that upstream.
                var portOk = hasTun
                    ? port != EngineConstants.SecondaryPort
                    : port == EngineConstants.SecondaryPort;
                if (!portOk
                    || TextOf(settings?["auth"]) != "password")
                {
                    throw new ChainConfigException(hasTun
                        ? "TUN secondary inbound must be password " +
                          "authenticated off the fixed supervisor port"
                        : "secondary inbound must be password " +
                          "authenticated on its fixed port");
                }
                var accounts = settings?["accounts"] as JsonArray;
                if (accounts is not { Count: 1 }
                    || accounts[0] is not JsonObject account)
                {
                    throw new ChainConfigException(
                        "secondary inbound must carry exactly one account");
                }
                credentials = new SecondaryCredentials(
                    TextOf(account["user"]) ?? string.Empty,
                    TextOf(account["pass"]) ?? string.Empty);
                credentials.RequireUsable();
            }
            else if (port == EngineConstants.SecondaryPort)
            {
                throw new ChainConfigException(
                    "only the secondary inbound may take the secondary port");
            }
        }
        if (credentials == null)
        {
            throw new ChainConfigException("chain config has no secondary inbound");
        }

        var outboundTags = new HashSet<string>(StringComparer.Ordinal);
        var chainedTags = new HashSet<string>(StringComparer.Ordinal);
        var sawAetherEntry = false;
        var sawExitNode = false;
        foreach (var outbound in outbounds)
        {
            var tag = TextOf(outbound["tag"])
                ?? throw new ChainConfigException("chain outbound has no tag");
            if (!outboundTags.Add(tag))
            {
                throw new ChainConfigException($"chain outbound tag repeats: {tag}");
            }
            var protocol = TextOf(outbound["protocol"]) ?? string.Empty;
            // proxySettings is Xray's other chaining road: a
            // tag there dials through that outbound instead of
            // dialerProxy, so any presence is a bypass shape
            // on every outbound, chained or built. A stream or
            // sockopt that is not an object is unbuilt too:
            // reading it as absent waved malformed shapes past.
            if (outbound["proxySettings"] != null)
            {
                throw new ChainConfigException(
                    $"chain outbound {tag} names proxySettings; refusing a chained bypass");
            }
            if (outbound["streamSettings"] is { } streamNode &&
                streamNode is not JsonObject)
            {
                throw new ChainConfigException(
                    $"chain outbound {tag} streamSettings is not an object");
            }
            var stream = outbound["streamSettings"] as JsonObject;
            if (stream?["sockopt"] is { } sockoptNode &&
                sockoptNode is not JsonObject)
            {
                throw new ChainConfigException(
                    $"chain outbound {tag} sockopt is not an object");
            }
            var sockopt = stream?["sockopt"] as JsonObject;
            if (outbound["sendThrough"] != null)
            {
                throw new ChainConfigException(
                    $"chain outbound {tag} names sendThrough; refusing a bound bypass");
            }
            if (tag == EngineConstants.AetherEntryTag)
            {
                var settings = outbound["settings"] as JsonObject;
                if (protocol != "socks"
                    || TextOf(settings?["address"]) != EngineConstants.Loopback
                    || IntOf(settings?["port"]) != EngineConstants.AetherListenPort
                    || settings is null || settings.Count != 2
                    || sockopt is not null)
                {
                    throw new ChainConfigException(
                        "aether-entry must be plain SOCKS to the loopback entry");
                }
                sawAetherEntry = true;
                continue;
            }
            if (tag == EngineConstants.ExitNodeTag)
            {
                if (protocol != "freedom" ||
                    sockopt is not null &&
                    (sockopt.Count != 1 || sockopt["interface"] is null))
                {
                    throw new ChainConfigException("exit-node must be plain freedom");
                }
                var bindInterface = TextOf(sockopt?["interface"]);
                // A bind that names the TUN adapter (or blank) is
                // refused in every shape, not only beside a TUN
                // inbound: the supervisor serving/test config is
                // the one whose exit-node carries Aether egress
                // while the helper TUN default route is up, and it
                // has no TUN inbound of its own.
                if (bindInterface is not null &&
                    (string.IsNullOrWhiteSpace(bindInterface) ||
                     string.Equals(bindInterface.Trim(), TunInbound.AdapterName,
                         StringComparison.OrdinalIgnoreCase)))
                {
                    throw new ChainConfigException(
                        "exit-node bind names no physical interface; " +
                        "egress would loop into the TUN");
                }
                if (hasTun && bindInterface is null)
                {
                    throw new ChainConfigException(
                        "TUN config exit-node is not bound to a physical interface; " +
                        "egress would loop into the TUN");
                }
                sawExitNode = true;
                continue;
            }
            if (tag == RoutingRules.DirectTag)
            {
                var bind = TextOf(sockopt?["interface"]);
                if (protocol != "freedom" ||
                    sockopt is not null &&
                    (sockopt.Count != 1 || sockopt["interface"] is null) ||
                    bind is not null &&
                    (string.IsNullOrWhiteSpace(bind) ||
                     string.Equals(bind.Trim(), TunInbound.AdapterName,
                         StringComparison.OrdinalIgnoreCase)))
                    throw new ChainConfigException(
                        "direct outbound must be plain freedom bound " +
                        "to a physical interface or unbound");
                continue;
            }
            if (tag == RoutingRules.BlockTag)
            {
                if (protocol != "blackhole" || sockopt is not null)
                    throw new ChainConfigException(
                        "block outbound must be plain blackhole");
                continue;
            }
            if (tag == DnsConfig.DnsOutTag)
            {
                var dnsSettings = outbound["settings"] as JsonObject;
                if (protocol != "dns"
                    || IntOf(dnsSettings?["userLevel"]) != 12
                    || sockopt is not null
                    || outbound.Count != 3)
                    throw new ChainConfigException(
                        "dns-out must be the built DNS protocol outbound");
                continue;
            }
            if (RefusedProtocols.Contains(protocol, StringComparer.OrdinalIgnoreCase)
                || protocol.Length == 0)
            {
                throw new ChainConfigException(
                    $"chain outbound {tag} protocol {protocol} would not exit through a config");
            }
            // Exactly dialerProxy and nothing beside it:
            // interface, mark, tproxy or any other sockopt
            // key on a chained exit is a binding the built
            // shape never emits and a bypass road beside
            // Aether.
            if (sockopt is null || sockopt.Count != 1 ||
                TextOf(sockopt["dialerProxy"]) != EngineConstants.AetherEntryTag)
            {
                throw new ChainConfigException(
                    $"chain outbound {tag} is not dialed through Aether");
            }
            // Flat settings only: Xray v26.12.20 removed the
            // nested settings.vnext and settings.servers arrays
            // and refuses the whole config at spawn. Catch the
            // legacy shape here, before any core starts, with a
            // detail identical for every candidate so selection
            // can read a whole batch failing this way as the
            // systemic builder fault it is, never fifteen poison
            // candidates. The tag stays out of the detail for
            // exactly that identity.
            var exitSettings = outbound["settings"] as JsonObject;
            if (exitSettings is not null &&
                (exitSettings["vnext"] is not null ||
                 exitSettings["servers"] is not null))
            {
                throw new ChainConfigException(
                    "chain exit settings carries removed nested " +
                    "vnext/servers; flat settings required");
            }
            chainedTags.Add(tag);
        }
        if (!sawAetherEntry || !sawExitNode || chainedTags.Count == 0)
        {
            throw new ChainConfigException(
                "chain config needs aether-entry, exit-node and a chained exit");
        }

        for (var i = 0; i < rules.Count; i++)
        {
            var rule = rules[i];
            List<string>? ruleInboundTags = null;
            if (rule["inboundTag"] is not null)
            {
                if (rule["inboundTag"] is not JsonArray inboundArray ||
                    inboundArray.Any(node =>
                        string.IsNullOrWhiteSpace(TextOf(node))))
                    throw new ChainConfigException(
                        $"chain routing rule {i} inboundTag is not a built tag list");
                ruleInboundTags = inboundArray
                    .Select(node => TextOf(node)!).ToList();
                if (ruleInboundTags.Distinct(StringComparer.Ordinal)
                        .Count() != ruleInboundTags.Count)
                    throw new ChainConfigException(
                        $"chain routing rule {i} inboundTag repeats");
            }
            var outboundTag = TextOf(rule["outboundTag"]);
            if (ruleInboundTags is { Count: 1 } &&
                ruleInboundTags[0] == "api-in" && outboundTag == "api-in" &&
                TextOf(rule["type"]) == "field" && rule.Count == 3)
            {
                continue;
            }
            foreach (var key in rule.Select(pair => pair.Key))
            {
                if (key is not ("type" or "ip" or "domain" or "source"
                    or "inboundTag" or "outboundTag" or "port"
                    or "network" or "protocol" or "process"))
                    throw new ChainConfigException(
                        $"chain routing rule {i} carries an unbuilt field: {key}");
            }
            if (TextOf(rule["type"]) != "field" || outboundTag == null ||
                !outboundTags.Contains(outboundTag) ||
                ruleInboundTags is not null &&
                ruleInboundTags.Any(tag => !inboundTags.Contains(tag)
                    && tag != DnsConfig.ModuleTag
                    && tag != DnsConfig.DomesticTag))
            {
                throw new ChainConfigException(
                    $"chain routing rule {i} is not a built field rule");
            }
            if (i == 0 &&
                (ruleInboundTags is not { Count: 1 } ||
                 ruleInboundTags[0] != EngineConstants.SecondarySocksTag ||
                 outboundTag != EngineConstants.ExitNodeTag))
            {
                throw new ChainConfigException(
                    "chain routing rule 0 must send secondary to exit-node");
            }
            if (ruleInboundTags is not null &&
                ruleInboundTags.Contains(EngineConstants.SecondarySocksTag) &&
                outboundTag != EngineConstants.ExitNodeTag)
                throw new ChainConfigException(
                    "secondary may route only to exit-node");
            if (outboundTag == EngineConstants.ExitNodeTag && i != 0)
                throw new ChainConfigException(
                    "only rule 0 may route to exit-node");
            if (outboundTag == RoutingRules.DirectTag &&
                (ruleInboundTags is null || ruleInboundTags.Count == 0 ||
                 ruleInboundTags.Any(tag =>
                     tag != EngineConstants.LocalInboundTag &&
                     tag != TunInbound.TunTag &&
                     tag != DnsConfig.DomesticTag)))
                throw new ChainConfigException(
                    "direct rules are internal only, never secondary " +
                    "and never a LAN guest");
            // Generic hijack is four keys; the only-listed
            // listed-scoped hijack adds the process scope.
            if (outboundTag == DnsConfig.DnsOutTag &&
                (TextOf(rule["port"]) != "53" ||
                 rule.Count != (rule["process"] is null ? 4 : 5) ||
                 ruleInboundTags is null || ruleInboundTags.Count == 0 ||
                 ruleInboundTags.Any(tag =>
                     tag != EngineConstants.LocalInboundTag &&
                     tag != TunInbound.TunTag)))
                throw new ChainConfigException(
                    $"chain routing rule {i} is not the built DNS hijack");
            if (outboundTag != RoutingRules.DirectTag &&
                outboundTag != RoutingRules.BlockTag &&
                outboundTag != EngineConstants.ExitNodeTag &&
                outboundTag != DnsConfig.DnsOutTag &&
                !chainedTags.Contains(outboundTag))
                throw new ChainConfigException(
                    $"chain routing rule {i} routes to an unchained outbound");
            if (ruleInboundTags is not null &&
                ruleInboundTags.Contains(RoutingRules.LanGuestInboundTag) &&
                outboundTag != RoutingRules.BlockTag &&
                !chainedTags.Contains(outboundTag))
                throw new ChainConfigException(
                    "LAN guest may route only to a chained exit or block");
            if (rule["process"] is not null)
            {
                if (outboundTag is not (RoutingRules.DirectTag
                        or RoutingRules.BlockTag
                        or EngineConstants.ExitOutTag
                        or DnsConfig.DnsOutTag) ||
                    rule["process"] is not JsonArray processArray ||
                    processArray.Any(node => TextOf(node) is null))
                    throw new ChainConfigException(
                        $"chain routing rule {i} process scope is not a built shape");
                var processes = processArray
                    .Select(node => TextOf(node)!).ToList();
                try
                {
                    if (!RoutingRules.ValidateSplitProcesses(processes)
                            .SequenceEqual(processes, StringComparer.Ordinal))
                        throw new ChainConfigException(
                            $"chain routing rule {i} process entries are not normalized");
                }
                catch (RoutingRulesException ex)
                {
                    throw new ChainConfigException(ex.Message);
                }
            }
            if (outboundTag is RoutingRules.DirectTag
                or RoutingRules.BlockTag
                or EngineConstants.ExitOutTag)
            {
                try
                {
                    RoutingRules.ValidateBuiltRuleValues(
                        rule, i, outboundTag);
                }
                catch (RoutingRulesException ex)
                {
                    throw new ChainConfigException(ex.Message);
                }
            }
        }
        ValidateBuiltCrossShape(config, rules, outboundTags);
        return credentials;
    }

    // Cross-shape audit beside the per-rule one: outbounds
    // and DNS roads exist exactly when rules name them. An
    // unused direct or block outbound, a domestic server
    // with no domestic direct rule, a dns-module rule with
    // no dns section, or a section with no hijack and no
    // resolver upstream road are planted shapes, refused
    // before a core starts. The domestic rule, when it
    // stands, is the one plain domestic-dns to direct rule;
    // the resolver upstream is the one plain dns-module to
    // exit-out rule, so a custom remote resolver is reached
    // through the chain, never direct.
    private static void ValidateBuiltCrossShape(
        JsonObject config, List<JsonObject> rules,
        HashSet<string> outboundTags)
    {
        bool HasRule(string outbound) => rules.Any(rule =>
            TextOf(rule["outboundTag"]) == outbound);
        if (outboundTags.Contains(RoutingRules.DirectTag)
            != HasRule(RoutingRules.DirectTag)
            || outboundTags.Contains(RoutingRules.BlockTag)
                != HasRule(RoutingRules.BlockTag)
            || outboundTags.Contains(DnsConfig.DnsOutTag)
                != (config["dns"] is not null))
        {
            throw new ChainConfigException(
                "chain direct, block and dns-out outbounds must " +
                "stand exactly when built rules name them");
        }
        var domesticServers = (config["dns"] as JsonObject)?["servers"]
            is JsonArray servers
            && servers.OfType<JsonObject>().Any(server =>
                TextOf(server["tag"]) == DnsConfig.DomesticTag);
        var domesticRules = rules.Where(rule =>
            rule["inboundTag"] is JsonArray tags
            && tags.Any(tag =>
                TextOf(tag) == DnsConfig.DomesticTag)).ToList();
        var moduleRules = rules.Where(rule =>
            rule["inboundTag"] is JsonArray tags
            && tags.Any(tag =>
                TextOf(tag) == DnsConfig.ModuleTag)).ToList();
        bool PlainRule(JsonObject rule, string inbound,
            string outbound) =>
            rule.Count == 3
            && TextOf(rule["type"]) == "field"
            && TextOf(rule["outboundTag"]) == outbound
            && rule["inboundTag"] is JsonArray tags
            && tags.Count == 1
            && TextOf(tags[0]) == inbound;
        if (config["dns"] is null)
        {
            if (domesticRules.Count > 0 || moduleRules.Count > 0
                || HasRule(DnsConfig.DnsOutTag))
            {
                throw new ChainConfigException(
                    "dns routing rules without a dns section are unbuilt");
            }
            return;
        }
        if (domesticServers != (domesticRules.Count == 1)
            || domesticRules.Any(rule => !PlainRule(
                rule, DnsConfig.DomesticTag, RoutingRules.DirectTag))
            || moduleRules.Count != 1
            || !PlainRule(moduleRules[0], DnsConfig.ModuleTag,
                EngineConstants.ExitOutTag)
            || !HasRule(DnsConfig.DnsOutTag))
        {
            throw new ChainConfigException(
                "dns section roads are not the built hijack, " +
                "domestic direct and resolver upstream shape");
        }
    }

    // RFC1918 dotted quad only, strict form: no shorthand,
    // no leading zeros, no wildcard, loopback, link-local,
    // CGNAT or public address ever binds the guest inbound.
    internal static bool IsPrivateGuestBind(string? listen)
    {
        if (listen is null) return false;
        var parts = listen.Split('.');
        if (parts.Length != 4) return false;
        var octets = new int[4];
        for (var i = 0; i < 4; i++)
        {
            var part = parts[i];
            if (part.Length is 0 or > 3 ||
                part.Length > 1 && part[0] == '0' ||
                !part.All(c => c is >= '0' and <= '9') ||
                !int.TryParse(part, out octets[i]) || octets[i] > 255)
                return false;
        }
        return octets[0] == 10 ||
            octets[0] == 172 && octets[1] is >= 16 and <= 31 ||
            octets[0] == 192 && octets[1] == 168;
    }

    // The helper TUN config is the one config that runs
    // elevated, so its inbound is exact: adapter, MTU, gateway
    // and route variants TunInbound.Build can emit, WFP leak
    // block always, sniffing routeOnly with fakedns only as the
    // routing-active extra. Anything else is a planted or torn
    // config, refused before the helper core starts.
    private static void ValidateTunInbound(JsonObject inbound)
    {
        var settings = inbound["settings"] as JsonObject;
        var gateway = StringsOf(settings?["gateway"]);
        var dns = StringsOf(settings?["dns"]);
        var routes = StringsOf(settings?["autoSystemRoutingTable"]);
        var leak = StringsOf(settings?["autoSystemWfpBlockLeak"]);
        var ipv6 = gateway is { Count: 2 };
        if (inbound.Count != 4 || settings is null ||
            settings.Count != 7 ||
            TextOf(settings["name"]) != TunInbound.AdapterName ||
            IntOf(settings["MTU"]) != TunInbound.Mtu ||
            dns is not { Count: 2 } ||
            dns[0] != TunInbound.DnsServers[0] ||
            dns[1] != TunInbound.DnsServers[1] ||
            TextOf(settings["autoOutboundsInterface"]) != "auto" ||
            gateway is null ||
            !(gateway.Count == 1 &&
              gateway[0] == TunInbound.Gateway4 ||
              ipv6 && gateway[0] == TunInbound.Gateway4 &&
              gateway[1] == TunInbound.Gateway6) ||
            routes is null ||
            !(routes.Count == 1 && routes[0] == "0.0.0.0/0" && !ipv6 ||
              routes.Count == 2 && routes[0] == "0.0.0.0/0" &&
              routes[1] == "::/0" && ipv6) ||
            leak is not { Count: 2 } || leak[0] != "dns" ||
            leak[1] != "misconfigtun" ||
            !ValidSniffing(inbound["sniffing"] as JsonObject,
                routeOnly: true))
        {
            throw new ChainConfigException(
                "tun inbound is not the built TunInbound shape");
        }
    }

    // Mixed and guest inbounds carry only the settings the app
    // builds: noauth local and test inbounds, password guest or
    // secondary with exactly one account, UDP on, sniffing only
    // on local and guest in the routing shape. Extra settings
    // keys are unbuilt, never silently honored by Xray.
    private static void ValidateInboundSettings(
        JsonObject inbound, string tag, JsonObject? settings)
    {
        var isGuest = tag == RoutingRules.LanGuestInboundTag;
        var isSecondary = tag == EngineConstants.SecondarySocksTag;
        var isLocal = tag == EngineConstants.LocalInboundTag;
        var auth = TextOf(settings?["auth"]);
        var udp = settings?["udp"] is JsonValue udpValue &&
            udpValue.TryGetValue<bool>(out var udpOn) && udpOn;
        var accounts = settings?["accounts"] as JsonArray;
        var accountShape = accounts is { Count: 1 } &&
            accounts[0] is JsonObject account && account.Count == 2 &&
            !string.IsNullOrEmpty(TextOf(account["user"])) &&
            !string.IsNullOrEmpty(TextOf(account["pass"]));
        var settingsOk = settings is not null && udp && (isSecondary
            ? auth == "password" && settings.Count == 3 && accountShape
            : isGuest
                ? auth == "noauth" && settings.Count == 2 ||
                  auth == "password" && settings.Count == 3 && accountShape
                : auth == "noauth" && settings.Count == 2);
        var sniffing = inbound["sniffing"];
        var sniffingOk = isLocal || isGuest
            ? sniffing is null ||
              ValidSniffing(sniffing as JsonObject, routeOnly: false)
            : sniffing is null;
        if (!settingsOk || !sniffingOk ||
            inbound.Count != (sniffing is null ? 5 : 6))
        {
            throw new ChainConfigException(
                $"chain inbound {tag} settings are not the built shape");
        }
    }

    private static bool ValidSniffing(JsonObject? sniffing, bool routeOnly)
    {
        if (sniffing is null || sniffing.Count != 3)
            return false;
        var enabled = sniffing["enabled"] is JsonValue enabledValue &&
            enabledValue.TryGetValue<bool>(out var on) && on;
        var only = sniffing["routeOnly"] is JsonValue onlyValue &&
            onlyValue.TryGetValue<bool>(out var value) &&
            value == routeOnly;
        var dest = StringsOf(sniffing["destOverride"]);
        return enabled && only && dest is not null &&
            (dest.SequenceEqual(new[] { "http", "tls", "quic" }) ||
             dest.SequenceEqual(
                 new[] { "http", "tls", "quic", "fakedns" }));
    }

    private static List<string>? StringsOf(JsonNode? node)
    {
        if (node is not JsonArray array ||
            array.Any(item => TextOf(item) is null))
            return null;
        return array.Select(item => TextOf(item)!).ToList();
    }

    // The only DNS shape the app builds, DnsConfig whole:
    // module tag, PattNG flags, the exact hosts map, then
    // servers in built order. Fakedns first when scopes stand,
    // one domestic object per domestic server carrying the
    // whole merged scope (skipFallback on every object,
    // finalQuery on the last only), then the remote servers
    // as plain strings last. Every server string must
    // round-trip DnsPresets.ParseDns as exactly itself,
    // localhost domestic and fakedns excepted, so a planted
    // +local or tls:// server, which would dial a resolver
    // direct or refuse the whole core config, stays refused.
    // A dns section without dns-out, or dns-out without the
    // section, is unbuilt and refused.
    private static void ValidateDnsShape(JsonObject config)
    {
        var hasDnsOut = (config["outbounds"] as JsonArray)?
            .OfType<JsonObject>()
            .Any(o => TextOf(o["tag"]) == DnsConfig.DnsOutTag) == true;
        if (config["dns"] is not { } dnsNode)
        {
            if (hasDnsOut)
                throw new ChainConfigException(
                    "dns-out without a dns section is unbuilt");
            return;
        }
        if (!hasDnsOut)
            throw new ChainConfigException(
                "dns section without dns-out is unbuilt");
        var dns = dnsNode as JsonObject
            ?? throw new ChainConfigException("dns section is not an object");
        bool Flag(string name, bool want) =>
            dns[name] is JsonValue v && v.TryGetValue<bool>(out var f)
            && f == want;
        var servers = dns["servers"] as JsonArray;
        if (dns.Count != 6
            || TextOf(dns["tag"]) != DnsConfig.ModuleTag
            || !Flag("disableFallbackIfMatch", true)
            || !Flag("serveStale", false)
            || !Flag("enableParallelQuery", false)
            || dns["hosts"] is not JsonObject hosts
            || !JsonNode.DeepEquals(hosts, DnsConfig.Hosts())
            || servers is null || servers.Count == 0)
            throw new ChainConfigException(
                "dns section is not the built DnsConfig shape");

        var index = 0;
        List<string>? scopes = null;
        if (servers[0] is JsonObject first
            && TextOf(first["address"]) == "fakedns")
        {
            scopes = StringsOf(first["domains"]);
            if (first.Count != 2 || scopes is not { Count: > 0 }
                || scopes.Distinct(StringComparer.Ordinal).Count()
                    != scopes.Count
                || scopes.Any(scope =>
                    scope is "geosite:private"
                        or "domain:localhost" or "full:localhost"
                    || scope.StartsWith("geosite:private@",
                        StringComparison.Ordinal)
                    || !RoutingRules.IsBuiltDirectDomainValue(scope)))
                throw new ChainConfigException(
                    "dns fakedns server is not the built scope shape");
            index = 1;
        }
        var domesticAddresses = new List<string>();
        while (index < servers.Count
               && servers[index] is JsonObject domestic)
        {
            var address = TextOf(domestic["address"]);
            var domains = StringsOf(domestic["domains"]);
            var skip = domestic["skipFallback"] is JsonValue skipValue
                && skipValue.TryGetValue<bool>(out var skipOn) && skipOn;
            var final = domestic["finalQuery"];
            var isLastDomestic = index + 1 >= servers.Count
                || servers[index + 1] is not JsonObject;
            var finalOk = isLastDomestic
                ? final is JsonValue finalValue
                    && finalValue.TryGetValue<bool>(out var finalOn)
                    && finalOn
                : final is null;
            if (scopes is null
                || domestic.Count != (isLastDomestic ? 5 : 4)
                || TextOf(domestic["tag"]) != DnsConfig.DomesticTag
                || address is null
                || address != "localhost"
                    && !IsBuiltDnsServer(address)
                || domains is null
                || !domains.SequenceEqual(scopes, StringComparer.Ordinal)
                || !skip || !finalOk)
                throw new ChainConfigException(
                    "dns domestic server is not the built shape");
            domesticAddresses.Add(address);
            index++;
        }
        if (scopes is not null && domesticAddresses.Count == 0)
            throw new ChainConfigException(
                "dns fakedns scope without a domestic server is unbuilt");
        if (domesticAddresses.Count > ManualRouting.MaxDnsServers
            || domesticAddresses.Distinct(StringComparer.Ordinal).Count()
                != domesticAddresses.Count)
            throw new ChainConfigException(
                "dns domestic servers repeat or pass the built cap");
        var remote = new List<string>();
        for (; index < servers.Count; index++)
        {
            var server = TextOf(servers[index]);
            if (server is null || !IsBuiltDnsServer(server))
                throw new ChainConfigException(
                    "dns remote server is not a built preset or manual server");
            remote.Add(server);
        }
        if (remote.Count == 0
            || remote.Count > ManualRouting.MaxDnsServers
            || remote.Distinct(StringComparer.Ordinal).Count()
                != remote.Count)
            throw new ChainConfigException(
                "dns section needs distinct remote servers last, inside the built cap");
    }

    // A server string the presets or the manual parser emit:
    // ParseDns round-trips it as exactly itself, one server,
    // nothing refused. localhost and fakedns never pass here;
    // their roads are named at their own seams.
    private static bool IsBuiltDnsServer(string server)
    {
        var parsed = DnsPresets.ParseDns(server);
        return parsed.Invalid.Count == 0
            && parsed.Servers.Count == 1
            && parsed.Servers[0] == server;
    }

    // The only stats shape the app builds: empty stats, StatsService
    // api under the api-in tag, inbound counters in policy. Anything
    // else in those sections is unbuilt and refused.
    private static void ValidateStatsShape(JsonObject config)
    {
        if (config["stats"] is { } stats
            && (stats is not JsonObject statsObject || statsObject.Count != 0))
        {
            throw new ChainConfigException("chain stats section is not the built shape");
        }
        if (config["api"] is { } api)
        {
            var apiObject = api as JsonObject;
            var services = apiObject?["services"] as JsonArray;
            if (TextOf(apiObject?["tag"]) != "api-in"
                || services is not { Count: 1 }
                || TextOf(services[0]) != "StatsService")
            {
                throw new ChainConfigException("chain api section is not the built stats shape");
            }
        }
        if (config["policy"] is { } policy)
        {
            var system = (policy as JsonObject)?["system"] as JsonObject;
            bool Flag(string name) =>
                system?[name] is JsonValue value
                && value.TryGetValue<bool>(out var flag) && flag;
            if (!Flag("statsInboundUplink") || !Flag("statsInboundDownlink"))
            {
                throw new ChainConfigException("chain policy section is not the built stats shape");
            }
        }
    }

    private static List<JsonObject> Objects(JsonNode? node, string name)
    {
        if (node is not JsonArray array)
        {
            throw new ChainConfigException($"chain config {name} is not an array");
        }
        var objects = new List<JsonObject>();
        foreach (var item in array)
        {
            objects.Add(item as JsonObject
                ?? throw new ChainConfigException($"chain config {name} holds a non-object"));
        }
        return objects;
    }

    private static int? IntOf(JsonNode? node) =>
        node is JsonValue value && value.TryGetValue<int>(out var number) ? number : null;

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
        if (outbound["sendThrough"] != null)
        {
            throw new ChainConfigException(
                $"candidate {candidate.Id} names sendThrough; refusing a bound bypass");
        }
        if (outbound["proxySettings"] != null)
        {
            throw new ChainConfigException(
                $"candidate {candidate.Id} names proxySettings; refusing a chained bypass");
        }
        if (outbound["streamSettings"] is { } streamNode &&
            streamNode is not JsonObject)
        {
            throw new ChainConfigException(
                $"candidate {candidate.Id} streamSettings is not an object");
        }
        var stream = outbound["streamSettings"] as JsonObject;
        if (stream?["sockopt"] is { } sockoptNode &&
            sockoptNode is not JsonObject)
        {
            throw new ChainConfigException(
                $"candidate {candidate.Id} sockopt is not an object");
        }
        var sockopt = stream?["sockopt"] as JsonObject;
        // The parser emits no sockopt at all, so any key
        // standing here (dialerProxy, interface, mark,
        // tproxy, or a future binding) is a bypass shape.
        if (sockopt is { Count: > 0 })
        {
            throw new ChainConfigException(
                $"candidate {candidate.Id} carries sockopt binding; refusing a bypass shape");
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
    // egress to Cloudflare; user traffic never routes here. In TUN
    // mode it binds to the physical interface so that egress cannot
    // route back into the TUN.
    private static JsonObject ExitNodeOutbound(string? bindInterface)
    {
        var outbound = new JsonObject
        {
            ["tag"] = EngineConstants.ExitNodeTag,
            ["protocol"] = "freedom",
        };
        if (bindInterface != null)
        {
            outbound["streamSettings"] = new JsonObject
            {
                ["sockopt"] = new JsonObject { ["interface"] = bindInterface },
            };
        }
        return outbound;
    }

    // Copied from BuildAetherSecondaryInbound (mixed, loopback, udp,
    // no sniffing field at all), with M6 password auth in place of
    // noauth so only Aether, proving the per-start credentials, can
    // reach the freedom exit-node.
    private static JsonObject SecondaryInbound(SecondaryCredentials credentials) => new()
    {
        ["tag"] = EngineConstants.SecondarySocksTag,
        ["listen"] = EngineConstants.Loopback,
        ["port"] = EngineConstants.SecondaryPort,
        ["protocol"] = "mixed",
        ["settings"] = new JsonObject
        {
            ["auth"] = "password",
            ["accounts"] = new JsonArray
            {
                new JsonObject
                {
                    ["user"] = credentials.User,
                    ["pass"] = credentials.Password,
                },
            },
            ["udp"] = true,
        },
    };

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
