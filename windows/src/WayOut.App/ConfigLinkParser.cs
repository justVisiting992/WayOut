// Subscription link parser for the app head. The Engine takes
// ExitCandidate outbounds and names the parser as caller work
// (ChainConfig header); no parser existed anywhere in the Windows
// tree, so Connect had nothing to select from. This is that missing
// surface, kept in the app head because Engine and Core are out of
// the M6 edit scope.
//
// Supported, because Xray runs them as outbounds: vless, vmess,
// trojan, shadowsocks (ss), socks5/socks. hy2, tuic and wireguard
// lines are counted as unsupported and skipped, never half-parsed
// into a config Xray would refuse at spawn. A line that does not
// parse cleanly is skipped; selection only ever sees candidates
// whose outbound JSON is complete.
//
// The candidate Id is a hash of the line, never the credential.
// Country comes from the remark: a flag emoji decodes to its ISO
// code, otherwise a country name or bare code in the remark. That
// remark country only filters the pool; serving a chosen country
// still needs the country proof hook in the controller.
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using WayOut.Core;
using WayOut.Engine;

namespace WayOut.App;

public sealed record ParsedCandidate(ExitCandidate Candidate, string CountryCode);

public static class ConfigLinkParser
{
    public static bool IsSupportedScheme(string line) =>
        line.StartsWith("vless://", StringComparison.OrdinalIgnoreCase) ||
        line.StartsWith("vmess://", StringComparison.OrdinalIgnoreCase) ||
        line.StartsWith("trojan://", StringComparison.OrdinalIgnoreCase) ||
        line.StartsWith("ss://", StringComparison.OrdinalIgnoreCase) ||
        line.StartsWith("socks5://", StringComparison.OrdinalIgnoreCase) ||
        line.StartsWith("socks://", StringComparison.OrdinalIgnoreCase);

    public static string IdFor(string line) =>
        Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(line)))[..12]
            .ToLowerInvariant();

    public static ParsedCandidate? TryParse(string line, bool requireCountryProof)
    {
        try
        {
            var trimmed = line.Trim();
            if (!IsSupportedScheme(trimmed)) return null;
            var remark = RemarkOf(trimmed);
            var country = CountryOfRemark(remark);
            var outbound = trimmed[..trimmed.IndexOf("://", StringComparison.Ordinal)]
                .ToLowerInvariant() switch
            {
                "vless" => ParseVless(trimmed),
                "vmess" => ParseVmess(trimmed),
                "trojan" => ParseTrojan(trimmed),
                "ss" => ParseShadowsocks(trimmed),
                "socks5" or "socks" => ParseSocks(trimmed),
                _ => null,
            };
            if (outbound is null) return null;
            var expected = requireCountryProof && country.Length == 2 ? country : null;
            return new ParsedCandidate(
                new ExitCandidate(IdFor(trimmed), outbound, expected), country);
        }
        catch
        {
            // One bad line never poisons the pool.
            return null;
        }
    }

    // ---- remark and country -------------------------------------

    public static string RemarkOf(string line)
    {
        var hash = line.IndexOf('#');
        if (hash < 0 || hash == line.Length - 1) return "";
        try { return Uri.UnescapeDataString(line[(hash + 1)..]); }
        catch { return line[(hash + 1)..]; }
    }

    // Flag emoji are two regional indicator symbols; decode them to
    // the ISO code. Otherwise look for a known country name or a
    // bare two-letter code token in the remark.
    public static string CountryOfRemark(string remark)
    {
        var runes = remark.EnumerateRunes().ToList();
        for (var i = 0; i + 1 < runes.Count; i++)
        {
            var a = runes[i].Value;
            var b = runes[i + 1].Value;
            if (a is >= 0x1F1E6 and <= 0x1F1FF && b is >= 0x1F1E6 and <= 0x1F1FF)
                return new string(new[]
                {
                    (char)('A' + a - 0x1F1E6),
                    (char)('A' + b - 0x1F1E6),
                });
        }
        foreach (var country in Countries.All)
        {
            if (remark.Contains(country.EnglishName, StringComparison.OrdinalIgnoreCase))
                return country.Code;
        }
        foreach (var token in remark.Split(
            new[] { ' ', '-', '_', '|', '/', '(', ')', '[', ']', ':' },
            StringSplitOptions.RemoveEmptyEntries))
        {
            if (token.Length == 2 &&
                token.All(c => c is >= 'A' and <= 'Z') &&
                Countries.Of(token) is not null)
                return token;
        }
        return "";
    }

    // ---- shared stream settings ---------------------------------

    // uTLS fingerprint names Xray accepts in tls/reality settings.
    // Anything else makes Xray refuse the whole config at spawn,
    // which used to poison the selection batch it rode in.
    private static readonly HashSet<string> KnownFingerprints =
        new(StringComparer.OrdinalIgnoreCase)
        {
            "chrome", "firefox", "safari", "ios", "android", "edge",
            "360", "qq", "random", "randomized",
        };

    private static readonly HashSet<string> KnownNetworks =
        new(StringComparer.OrdinalIgnoreCase)
        {
            "tcp", "raw", "ws", "grpc", "http", "h2", "httpupgrade",
            "xhttp", "splithttp", "kcp", "quic",
        };

    // Shadowsocks methods Xray accepts. An unknown method string
    // is a spawn-refusing poison line, skipped here instead.
    private static readonly HashSet<string> KnownSsMethods =
        new(StringComparer.OrdinalIgnoreCase)
        {
            "aes-128-gcm", "aes-192-gcm", "aes-256-gcm",
            "chacha20-poly1305", "xchacha20-poly1305",
            "aes-128-cfb", "aes-192-cfb", "aes-256-cfb",
            "aes-128-ctr", "aes-192-ctr", "aes-256-ctr",
            "camellia-128-cfb", "camellia-192-cfb", "camellia-256-cfb",
            "chacha20", "chacha20-ietf", "salsa20", "rc4-md5",
            "none", "plain",
            "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm",
            "2022-blake3-chacha20-poly1305",
        };

    // Null means the line is refused: unknown network or security,
    // a bad fingerprint, or reality without its public key. Each
    // of those used to build an outbound Xray refuses at spawn,
    // killing the whole test batch around it.
    private static JsonObject? StreamSettings(
        string network, string security, Func<string, string?> query,
        string address, string? fallbackSni = null)
    {
        security = security.ToLowerInvariant();
        if (security is not ("" or "none" or "tls" or "reality"))
            return null;
        if (network.Length > 0 && !KnownNetworks.Contains(network))
            return null;
        var fp = query("fp");
        if (!string.IsNullOrEmpty(fp) && !KnownFingerprints.Contains(fp))
            return null;
        if (security == "reality" &&
            string.IsNullOrWhiteSpace(query("pbk")))
            return null;
        var normalized = network.ToLowerInvariant() switch
        {
            "" => "tcp",
            "raw" => "tcp",
            "h2" => "http",
            var other => other,
        };
        var stream = new JsonObject { ["network"] = normalized };
        if (security is "tls" or "reality")
        {
            stream["security"] = security;
            var sni = query("sni") ?? query("peer") ?? fallbackSni ?? address;
            if (security == "tls")
            {
                var tls = new JsonObject
                {
                    ["serverName"] = sni,
                    ["allowInsecure"] = query("allowInsecure") is "1" or "true",
                };
                var alpn = query("alpn");
                if (!string.IsNullOrEmpty(alpn))
                    tls["alpn"] = new JsonArray(
                        alpn.Split(',').Select(a => (JsonNode)JsonValue.Create(a.Trim())!).ToArray());
                if (!string.IsNullOrEmpty(fp)) tls["fingerprint"] = fp;
                stream["tlsSettings"] = tls;
            }
            else
            {
                var reality = new JsonObject
                {
                    ["serverName"] = sni,
                    ["publicKey"] = query("pbk") ?? "",
                    ["shortId"] = query("sid") ?? "",
                };
                if (!string.IsNullOrEmpty(fp)) reality["fingerprint"] = fp;
                var spx = query("spx");
                if (!string.IsNullOrEmpty(spx)) reality["spiderX"] = spx;
                stream["realitySettings"] = reality;
            }
        }
        switch (stream["network"]!.GetValue<string>())
        {
            case "ws":
                var ws = new JsonObject { ["path"] = query("path") ?? "/" };
                var host = query("host");
                if (!string.IsNullOrEmpty(host))
                    ws["headers"] = new JsonObject { ["Host"] = host };
                stream["wsSettings"] = ws;
                break;
            case "grpc":
                stream["grpcSettings"] = new JsonObject
                {
                    ["serviceName"] = query("serviceName") ?? query("path") ?? "",
                    ["multiMode"] = query("mode") == "multi",
                };
                break;
            case "httpupgrade":
                var upgrade = new JsonObject { ["path"] = query("path") ?? "/" };
                var upgradeHost = query("host");
                if (!string.IsNullOrEmpty(upgradeHost)) upgrade["host"] = upgradeHost;
                stream["httpupgradeSettings"] = upgrade;
                break;
            case "xhttp":
            case "splithttp":
                var xhttp = new JsonObject { ["path"] = query("path") ?? "/" };
                var xhttpHost = query("host");
                if (!string.IsNullOrEmpty(xhttpHost)) xhttp["host"] = xhttpHost;
                var mode = query("mode");
                if (!string.IsNullOrEmpty(mode)) xhttp["mode"] = mode;
                stream["xhttpSettings"] = xhttp;
                break;
            case "kcp":
                stream["kcpSettings"] = new JsonObject
                {
                    ["header"] = new JsonObject
                    {
                        ["type"] = query("headerType") ?? "none",
                    },
                    ["seed"] = query("seed") ?? "",
                };
                break;
            case "quic":
                stream["quicSettings"] = new JsonObject
                {
                    ["security"] = query("quicSecurity") ?? "none",
                    ["key"] = query("key") ?? "",
                    ["header"] = new JsonObject
                    {
                        ["type"] = query("headerType") ?? "none",
                    },
                };
                break;
            case "tcp":
                if (query("headerType") == "http")
                {
                    stream["tcpSettings"] = new JsonObject
                    {
                        ["header"] = new JsonObject
                        {
                            ["type"] = "http",
                            ["request"] = new JsonObject
                            {
                                ["path"] = new JsonArray
                                {
                                    JsonValue.Create(query("path") ?? "/"),
                                },
                                ["headers"] = new JsonObject
                                {
                                    ["Host"] = new JsonArray
                                    {
                                        JsonValue.Create(query("host") ?? address),
                                    },
                                },
                            },
                        },
                    };
                }
                break;
        }
        return stream;
    }

    private static Dictionary<string, string> QueryOf(Uri uri)
    {
        var query = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        foreach (var pair in uri.Query.TrimStart('?')
                     .Split('&', StringSplitOptions.RemoveEmptyEntries))
        {
            var eq = pair.IndexOf('=');
            if (eq < 0) query[Uri.UnescapeDataString(pair)] = "";
            else query[Uri.UnescapeDataString(pair[..eq])] =
                Uri.UnescapeDataString(pair[(eq + 1)..]);
        }
        return query;
    }

    private static bool ValidEndpoint(string address, int port) =>
        address.Length > 0 && port is >= 1 and <= 65535;

    // ---- protocols ----------------------------------------------

    private static JsonObject? ParseVless(string line)
    {
        var uri = new Uri(line);
        var id = Uri.UnescapeDataString(uri.UserInfo);
        // A non-UUID vless id is refused by Xray at spawn and
        // poisons its whole test batch; skip the line here.
        if (!ValidEndpoint(uri.Host, uri.Port) || !Guid.TryParse(id, out _))
            return null;
        var query = QueryOf(uri);
        string? Get(string key) => query.TryGetValue(key, out var v) ? v : null;
        var stream = StreamSettings(
            Get("type") ?? "tcp", Get("security") ?? "none", Get, uri.Host);
        if (stream is null) return null;
        var user = new JsonObject
        {
            ["id"] = id,
            ["encryption"] = Get("encryption") ?? "none",
        };
        var flow = Get("flow");
        if (!string.IsNullOrEmpty(flow))
        {
            if (flow is not ("xtls-rprx-vision" or "xtls-rprx-vision-udp443"))
                return null;
            user["flow"] = flow;
        }
        return new JsonObject
        {
            ["protocol"] = "vless",
            ["settings"] = new JsonObject
            {
                ["vnext"] = new JsonArray
                {
                    new JsonObject
                    {
                        ["address"] = uri.Host,
                        ["port"] = uri.Port,
                        ["users"] = new JsonArray { user },
                    },
                },
            },
            ["streamSettings"] = stream,
        };
    }

    private static JsonObject? ParseTrojan(string line)
    {
        var uri = new Uri(line);
        if (!ValidEndpoint(uri.Host, uri.Port) || uri.UserInfo.Length == 0) return null;
        var query = QueryOf(uri);
        string? Get(string key) => query.TryGetValue(key, out var v) ? v : null;
        var stream = StreamSettings(
            Get("type") ?? "tcp", Get("security") ?? "tls", Get, uri.Host);
        if (stream is null) return null;
        return new JsonObject
        {
            ["protocol"] = "trojan",
            ["settings"] = new JsonObject
            {
                ["servers"] = new JsonArray
                {
                    new JsonObject
                    {
                        ["address"] = uri.Host,
                        ["port"] = uri.Port,
                        ["password"] = Uri.UnescapeDataString(uri.UserInfo),
                    },
                },
            },
            ["streamSettings"] = stream,
        };
    }

    private static JsonObject? ParseVmess(string line)
    {
        var payload = line["vmess://".Length..].Split('#')[0].Trim();
        var json = Encoding.UTF8.GetString(DecodeBase64(payload));
        using var doc = JsonDocument.Parse(json);
        var root = doc.RootElement;
        string Text(string key) =>
            root.TryGetProperty(key, out var v)
                ? v.ValueKind == JsonValueKind.String ? v.GetString() ?? "" : v.ToString()
                : "";
        var address = Text("add");
        if (!int.TryParse(Text("port"), out var port) ||
            !ValidEndpoint(address, port) ||
            !Guid.TryParse(Text("id"), out _))
            return null;
        var fields = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase)
        {
            ["path"] = Text("path"),
            ["host"] = Text("host"),
            ["sni"] = Text("sni"),
            ["alpn"] = Text("alpn"),
            ["fp"] = Text("fp"),
            ["headerType"] = Text("type"),
            ["serviceName"] = Text("path"),
        };
        string? Get(string key) =>
            fields.TryGetValue(key, out var v) && v.Length > 0 ? v : null;
        if (Text("scy").Length > 0 && Text("scy") is not
            ("auto" or "aes-128-gcm" or "chacha20-poly1305" or "none" or "zero"))
            return null;
        var stream = StreamSettings(
            Text("net").Length > 0 ? Text("net") : "tcp",
            Text("tls") == "tls" ? "tls" : "none", Get, address,
            fallbackSni: Text("host").Length > 0 ? Text("host") : null);
        if (stream is null) return null;
        var user = new JsonObject
        {
            ["id"] = Text("id"),
            ["alterId"] = int.TryParse(Text("aid"), out var aid) ? aid : 0,
            ["security"] = Text("scy").Length > 0 ? Text("scy") : "auto",
        };
        return new JsonObject
        {
            ["protocol"] = "vmess",
            ["settings"] = new JsonObject
            {
                ["vnext"] = new JsonArray
                {
                    new JsonObject
                    {
                        ["address"] = address,
                        ["port"] = port,
                        ["users"] = new JsonArray { user },
                    },
                },
            },
            ["streamSettings"] = stream,
        };
    }

    private static JsonObject? ParseShadowsocks(string line)
    {
        // SIP002: ss://base64(method:password)@host:port#remark, and
        // the legacy whole-URI base64 form.
        var body = line["ss://".Length..].Split('#')[0];
        // A plugin transport we do not build would dial wrong;
        // refuse the line instead of half-parsing it.
        if (body.Contains("plugin=", StringComparison.OrdinalIgnoreCase))
            return null;
        string method, password, host;
        int port;
        var at = body.LastIndexOf('@');
        if (at >= 0)
        {
            var userInfo = body[..at];
            var decoded = userInfo.Contains(':')
                ? Uri.UnescapeDataString(userInfo)
                : Encoding.UTF8.GetString(DecodeBase64(userInfo));
            var colon = decoded.IndexOf(':');
            if (colon < 0) return null;
            method = decoded[..colon];
            password = decoded[(colon + 1)..];
            var endpoint = body[(at + 1)..].Split('?')[0];
            if (!SplitEndpoint(endpoint, out host, out port)) return null;
        }
        else
        {
            var decoded = Encoding.UTF8.GetString(DecodeBase64(body.Split('?')[0]));
            var innerAt = decoded.LastIndexOf('@');
            var colon = decoded.IndexOf(':');
            if (innerAt < 0 || colon < 0 || colon > innerAt) return null;
            method = decoded[..colon];
            password = decoded[(colon + 1)..innerAt];
            if (!SplitEndpoint(decoded[(innerAt + 1)..], out host, out port)) return null;
        }
        if (!ValidEndpoint(host, port) || password.Length == 0 ||
            !KnownSsMethods.Contains(method))
            return null;
        return new JsonObject
        {
            ["protocol"] = "shadowsocks",
            ["settings"] = new JsonObject
            {
                ["servers"] = new JsonArray
                {
                    new JsonObject
                    {
                        ["address"] = host,
                        ["port"] = port,
                        ["method"] = method,
                        ["password"] = password,
                    },
                },
            },
        };
    }

    private static JsonObject? ParseSocks(string line)
    {
        var uri = new Uri(line);
        if (!ValidEndpoint(uri.Host, uri.Port)) return null;
        var server = new JsonObject
        {
            ["address"] = uri.Host,
            ["port"] = uri.Port,
        };
        if (uri.UserInfo.Length > 0)
        {
            var parts = Uri.UnescapeDataString(uri.UserInfo).Split(':', 2);
            server["users"] = new JsonArray
            {
                new JsonObject
                {
                    ["user"] = parts[0],
                    ["pass"] = parts.Length > 1 ? parts[1] : "",
                },
            };
        }
        return new JsonObject
        {
            ["protocol"] = "socks",
            ["settings"] = new JsonObject
            {
                ["servers"] = new JsonArray { server },
            },
        };
    }

    private static bool SplitEndpoint(string endpoint, out string host, out int port)
    {
        host = "";
        port = 0;
        endpoint = endpoint.Trim().TrimEnd('/');
        if (endpoint.StartsWith('['))
        {
            var close = endpoint.IndexOf(']');
            if (close < 0) return false;
            host = endpoint[1..close];
            return endpoint.Length > close + 1 && endpoint[close + 1] == ':' &&
                   int.TryParse(endpoint[(close + 2)..], out port);
        }
        var colon = endpoint.LastIndexOf(':');
        if (colon < 0) return false;
        host = endpoint[..colon];
        return int.TryParse(endpoint[(colon + 1)..], out port);
    }

    private static byte[] DecodeBase64(string text)
    {
        var clean = text.Trim().Replace('-', '+').Replace('_', '/');
        clean = clean.PadRight((clean.Length + 3) / 4 * 4, '=');
        return Convert.FromBase64String(clean);
    }
}
