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
    private static readonly IReadOnlyList<string> RefusedProtocols =
        Array.AsReadOnly(new[] { "freedom", "blackhole", "dns", "loopback" });
    private static readonly IReadOnlyList<string> ReservedTags = Array.AsReadOnly(new[]
        { EngineConstants.SecondarySocksTag, EngineConstants.ExitNodeTag,
          EngineConstants.AetherEntryTag, EngineConstants.ExitOutTag,
          EngineConstants.LocalInboundTag, TunInbound.TunTag });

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
        return config.ToJsonString(new JsonSerializerOptions { WriteIndented = true });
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
        return config.ToJsonString(new JsonSerializerOptions { WriteIndented = true });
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
        return config.ToJsonString(new JsonSerializerOptions { WriteIndented = true });
    }

    /// <summary>
    /// The supervisor spawn contract. A config may run only if it is
    /// exactly the built shape: loopback inbounds only, secondary
    /// password authenticated on its fixed port, rule 0 secondary to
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
                or "stats" or "api" or "policy"))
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
        var inboundTags = new HashSet<string>(StringComparer.Ordinal);
        var ports = new HashSet<int>();
        SecondaryCredentials? credentials = null;
        var hasTun = false;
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
                    || TextOf(apiSettings?["address"]) != EngineConstants.Loopback)
                {
                    throw new ChainConfigException(
                        "api inbound must be dokodemo-door on loopback to loopback");
                }
                var apiPort = IntOf(inbound["port"])
                    ?? throw new ChainConfigException("api inbound has no port");
                if (apiPort is < 1 or > 65535
                    || apiPort == EngineConstants.AetherListenPort
                    || apiPort == EngineConstants.SecondaryPort
                    || !ports.Add(apiPort))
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
                hasTun = true;
                continue;
            }
            // Loopback only, except the local inbound in explicit
            // LAN sharing shape (0.0.0.0, still routed only to a
            // chained exit by the rule check below).
            var listen = TextOf(inbound["listen"]);
            if (protocol != "mixed"
                || (listen != EngineConstants.Loopback
                    && !(tag == EngineConstants.LocalInboundTag && listen == "0.0.0.0")))
            {
                throw new ChainConfigException(
                    $"chain inbound {tag} must be mixed on loopback only");
            }
            var port = IntOf(inbound["port"])
                ?? throw new ChainConfigException($"chain inbound {tag} has no port");
            if (port is < 1 or > 65535 || port == EngineConstants.AetherListenPort
                || !ports.Add(port))
            {
                throw new ChainConfigException($"chain inbound {tag} port {port} is not usable");
            }
            var settings = inbound["settings"] as JsonObject;
            if (tag == EngineConstants.SecondarySocksTag)
            {
                if (port != EngineConstants.SecondaryPort
                    || TextOf(settings?["auth"]) != "password")
                {
                    throw new ChainConfigException(
                        "secondary inbound must be password authenticated on its fixed port");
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
            var sockopt = (outbound["streamSettings"] as JsonObject)?["sockopt"] as JsonObject;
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
                    || sockopt?["dialerProxy"] != null)
                {
                    throw new ChainConfigException(
                        "aether-entry must be plain SOCKS to the loopback entry");
                }
                sawAetherEntry = true;
                continue;
            }
            if (tag == EngineConstants.ExitNodeTag)
            {
                if (protocol != "freedom" || sockopt?["dialerProxy"] != null)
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
            if (RefusedProtocols.Contains(protocol, StringComparer.OrdinalIgnoreCase)
                || protocol.Length == 0)
            {
                throw new ChainConfigException(
                    $"chain outbound {tag} protocol {protocol} would not exit through a config");
            }
            if (TextOf(sockopt?["dialerProxy"]) != EngineConstants.AetherEntryTag)
            {
                throw new ChainConfigException(
                    $"chain outbound {tag} is not dialed through Aether");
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
            var inboundTag = (rule["inboundTag"] as JsonArray) is { Count: 1 } tags
                ? TextOf(tags[0])
                : null;
            var outboundTag = TextOf(rule["outboundTag"]);
            if (inboundTag == "api-in" && outboundTag == "api-in"
                && TextOf(rule["type"]) == "field")
            {
                continue;
            }
            if (TextOf(rule["type"]) != "field" || inboundTag == null || outboundTag == null
                || !inboundTags.Contains(inboundTag) || !outboundTags.Contains(outboundTag))
            {
                throw new ChainConfigException($"chain routing rule {i} is not a built field rule");
            }
            if (i == 0
                && (inboundTag != EngineConstants.SecondarySocksTag
                    || outboundTag != EngineConstants.ExitNodeTag))
            {
                throw new ChainConfigException(
                    "chain routing rule 0 must send secondary to exit-node");
            }
            if (inboundTag == EngineConstants.SecondarySocksTag
                && outboundTag != EngineConstants.ExitNodeTag)
            {
                throw new ChainConfigException("secondary may route only to exit-node");
            }
            if (inboundTag != EngineConstants.SecondarySocksTag
                && !chainedTags.Contains(outboundTag))
            {
                throw new ChainConfigException(
                    $"inbound {inboundTag} may route only to a chained exit, never direct");
            }
        }
        return credentials;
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
        var stream = outbound["streamSettings"] as JsonObject;
        var sockopt = stream?["sockopt"] as JsonObject;
        if (sockopt?["dialerProxy"] != null)
        {
            throw new ChainConfigException(
                $"candidate {candidate.Id} already names a dialerProxy; refusing to chain around it");
        }
        if (sockopt?["interface"] != null || sockopt?["mark"] != null
            || sockopt?["tproxy"] != null)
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
