// SPDX-License-Identifier: AGPL-3.0-only
// Subscription link parser for the app head. The Engine takes
// ExitCandidate outbounds and names the parser as caller work
// (ChainConfig header); no parser existed anywhere in the Windows
// tree, so Connect had nothing to select from. This is that missing
// surface, kept in the app head because Engine and Core are out of
// the M6 edit scope.
//
// Supported, because Xray runs them as outbounds: vless, vmess,
// trojan, shadowsocks (ss), hysteria2 (hy2), socks5/socks. tuic
// and wireguard lines are counted as unsupported and skipped,
// never half-parsed
// into a config Xray would refuse at spawn. A line that does not
// parse cleanly is skipped; selection only ever sees candidates
// whose outbound JSON is complete.
//
// The candidate Id is a hash of the line, never the credential.
// Country comes from the remark flag only, Android
// ProxyLink.countryCodeOf parity: a flag emoji decodes to its
// ISO code, a country name or bare code never counts. The
// remark is the URI fragment, or the vmess ps field. That
// remark country only filters the pool; serving a chosen country
// still needs the country proof hook in the controller.
using System.Buffers;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using WayOut.Core;
using WayOut.Engine;

namespace WayOut.App;

// Raw is identity for star/pin/exact pick only. It is a credential:
// never log it, never show it, never interpolate it into a message.
// ToString is overridden so an accidental interpolation cannot leak it.
public sealed record ParsedCandidate(
    ExitCandidate Candidate, string CountryCode, string Raw = "", string Name = "")
{
    public override string ToString() =>
        $"ParsedCandidate({Candidate.Id}, {CountryCode})";
}

public static class ConfigLinkParser
{
    public static bool IsSupportedScheme(string line) =>
        line.StartsWith("vless://", StringComparison.OrdinalIgnoreCase) ||
        line.StartsWith("vmess://", StringComparison.OrdinalIgnoreCase) ||
        line.StartsWith("trojan://", StringComparison.OrdinalIgnoreCase) ||
        line.StartsWith("ss://", StringComparison.OrdinalIgnoreCase) ||
        line.StartsWith("hy2://", StringComparison.OrdinalIgnoreCase) ||
        line.StartsWith("hysteria2://", StringComparison.OrdinalIgnoreCase) ||
        line.StartsWith("socks5://", StringComparison.OrdinalIgnoreCase) ||
        line.StartsWith("socks://", StringComparison.OrdinalIgnoreCase);

    /// <summary>
    /// The usable-list floor verdict: the real parser accepts the
    /// line into a complete outbound. Scheme shape alone never
    /// counts, so garbage vless lines cannot pass the floor, block
    /// the download, and parse to zero in the pool.
    /// </summary>
    public static bool IsParseable(string line) =>
        TryParse(line, requireCountryProof: false) is not null;

    public static string IdFor(string line)
    {
        // Same identity as before, first 12 lowercase hex of the
        // SHA-256 of the UTF-8 line, without allocating the byte
        // array, the full hex string, or its lowercase copy for
        // every one of thousands of pool lines.
        var byteCount = Encoding.UTF8.GetByteCount(line);
        var rented = ArrayPool<byte>.Shared.Rent(byteCount);
        try
        {
            var written = Encoding.UTF8.GetBytes(line, rented);
            Span<byte> hash = stackalloc byte[32];
            SHA256.HashData(rented.AsSpan(0, written), hash);
            return string.Create(
                12,
                (hash[0], hash[1], hash[2], hash[3], hash[4], hash[5]),
                static (chars, bytes) =>
                {
                    const string hex = "0123456789abcdef";
                    Span<byte> six =
                    [
                        bytes.Item1, bytes.Item2, bytes.Item3,
                        bytes.Item4, bytes.Item5, bytes.Item6,
                    ];
                    for (var i = 0; i < six.Length; i++)
                    {
                        chars[i * 2] = hex[six[i] >> 4];
                        chars[i * 2 + 1] = hex[six[i] & 0xF];
                    }
                });
        }
        finally
        {
            ArrayPool<byte>.Shared.Return(rented);
        }
    }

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
                "hy2" or "hysteria2" => ParseHysteria2(trimmed),
                "socks5" or "socks" => ParseSocks(trimmed),
                _ => null,
            };
            if (outbound is null) return null;
            var expected = requireCountryProof && country.Length == 2 ? country : null;
            return new ParsedCandidate(
                new ExitCandidate(IdFor(trimmed), outbound, expected), country,
                trimmed, remark);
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
        var trimmed = line.Trim();
        // Android parity: vmess carries its name in the ps
        // field of the base64 JSON, not a fragment. Reading
        // only the fragment left every vmess candidate
        // countryless in counts, pools and exact pick names.
        if (trimmed.StartsWith("vmess://",
                StringComparison.OrdinalIgnoreCase))
        {
            try
            {
                var payload = trimmed["vmess://".Length..]
                    .Split('#')[0].Trim();
                var json = Encoding.UTF8.GetString(
                    DecodeBase64(payload));
                using var doc = JsonDocument.Parse(json);
                if (doc.RootElement.TryGetProperty("ps", out var ps) &&
                    ps.ValueKind == JsonValueKind.String)
                    return ps.GetString() ?? "";
                return "";
            }
            catch
            {
                return "";
            }
        }
        var hash = trimmed.IndexOf('#');
        if (hash < 0 || hash == trimmed.Length - 1) return "";
        try { return Uri.UnescapeDataString(trimmed[(hash + 1)..]); }
        catch { return trimmed[(hash + 1)..]; }
    }

    // Flag emoji are two regional indicator symbols; decode
    // them to the ISO code. Flag only, Android parity.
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
            "xhttp", "splithttp",
        };

    // Shadowsocks methods Xray accepts. An unknown method string
    // is a spawn-refusing poison line, skipped here instead.
    private static readonly HashSet<string> KnownSsMethods =
        new(StringComparer.OrdinalIgnoreCase)
        {
            "aes-128-gcm", "aes-256-gcm", "chacha20-poly1305",
            "xchacha20-poly1305", "aes-128-ctr", "aes-256-ctr",
            "aes-128-cfb", "aes-256-cfb", "chacha20",
            "chacha20-ietf", "chacha20-ietf-poly1305", "rc4-md5",
            "plain", "none", "2022-blake3-aes-128-gcm",
            "2022-blake3-aes-256-gcm",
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
        // Fields no road here can honor refuse every protocol,
        // Android rule, never silently build weaker.
        foreach (var banned in new[]
                 { "fm", "dialMode", "tut", "echOutbound" })
            if (!string.IsNullOrEmpty(query(banned))) return null;
        security = security.ToLowerInvariant();
        if (security is not ("" or "none" or "tls" or "reality"))
            return null;
        if (network.Length > 0 && !KnownNetworks.Contains(network))
            return null;
        var fp = query("fp");
        if (!string.IsNullOrEmpty(fp) && !KnownFingerprints.Contains(fp))
            return null;
        if (security == "reality")
        {
            var pbk = query("pbk") ?? "";
            // Reality public key is 32 bytes base64url, short id
            // even-length hex up to 16, spiderX bounded.
            try
            {
                if (DecodeBase64(pbk).Length != 32) return null;
            }
            catch { return null; }
            var sid = query("sid") ?? "";
            if (sid.Length > 16 || sid.Length % 2 != 0 ||
                !sid.All(Uri.IsHexDigit))
                return null;
            if ((query("spx") ?? "").Length > 256) return null;
            if (!string.IsNullOrEmpty(query("alpn"))) return null;
        }
        else if (!string.IsNullOrEmpty(query("pbk")) ||
                 !string.IsNullOrEmpty(query("sid")) ||
                 !string.IsNullOrEmpty(query("spx")) ||
                 !string.IsNullOrEmpty(query("pqv")))
            return null;
        var normalized = network.ToLowerInvariant() switch
        {
            "" => "tcp",
            "raw" => "tcp",
            // Android OutboundBuilder: http and h2 are one h2
            // road with httpSettings host list plus path.
            "http" or "h2" => "h2",
            var other => other,
        };
        var stream = new JsonObject { ["network"] = normalized };
        if (security is "tls" or "reality")
        {
            stream["security"] = security;
            var sni = query("sni") ?? query("peer") ?? fallbackSni ??
                (System.Net.IPAddress.TryParse(address, out _) ? "" : address);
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
            case "h2":
                var hosts = (query("host") ?? "")
                    .Split(',')
                    .Select(h => h.Trim())
                    .Where(h => h.Length > 0)
                    .Select(h => (JsonNode)JsonValue.Create(h)!)
                    .ToArray();
                stream["httpSettings"] = new JsonObject
                {
                    ["host"] = new JsonArray(hosts),
                    ["path"] = query("path") ?? "/",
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
            var key = Uri.UnescapeDataString(eq < 0 ? pair : pair[..eq]);
            // Duplicate keys refuse the line: security=tls beside
            // security=none must not pick the weaker road by
            // position, Android rule.
            if (query.ContainsKey(key))
                throw new FormatException("duplicate query key");
            query[key] = eq < 0 ? "" :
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
        var port = uri.Port > 0 ? uri.Port : 443;
        if (!ValidEndpoint(uri.Host, port) || !Guid.TryParse(id, out _))
            return null;
        var query = QueryOf(uri);
        string? Get(string key) => query.TryGetValue(key, out var v) ? v : null;
        var stream = StreamSettings(
            Get("type") ?? "tcp", Get("security") ?? "none", Get, uri.Host);
        if (stream is null) return null;
        var encryption = Get("encryption") ?? "none";
        if (encryption != "none" &&
            !encryption.StartsWith("mlkem768x25519plus.",
                StringComparison.Ordinal))
            return null;
        var user = new JsonObject
        {
            ["id"] = id,
            ["encryption"] = encryption,
        };
        var flow = Get("flow");
        if (!string.IsNullOrEmpty(flow))
        {
            if (flow is not ("xtls-rprx-vision" or "xtls-rprx-vision-udp443"))
                return null;
            // Flow rides tls/reality over tcp only, Android rule.
            var net = (Get("type") ?? "tcp").ToLowerInvariant();
            var sec = (Get("security") ?? "none").ToLowerInvariant();
            if (net is not ("tcp" or "raw") || sec is not ("tls" or "reality"))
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
                        ["port"] = port,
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
        var trojanFlow = Get("flow");
        if (!string.IsNullOrEmpty(trojanFlow) &&
            trojanFlow is not ("xtls-rprx-vision" or "xtls-rprx-vision-udp443"))
            return null;
        var trojanServer = new JsonObject
        {
            ["address"] = uri.Host,
            ["port"] = uri.Port,
            ["password"] = Uri.UnescapeDataString(uri.UserInfo),
        };
        if (!string.IsNullOrEmpty(trojanFlow))
            trojanServer["flow"] = trojanFlow;
        return new JsonObject
        {
            ["protocol"] = "trojan",
            ["settings"] = new JsonObject
            {
                ["servers"] = new JsonArray { trojanServer },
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
        if (Text("net").Length == 0) return null;
        if (int.TryParse(Text("aid"), out var aidValue) && aidValue != 0)
            return null;
        var tlsField = Text("tls").ToLowerInvariant();
        if (tlsField is not ("" or "none" or "tls")) return null;
        var stream = StreamSettings(
            Text("net"),
            tlsField == "tls" ? "tls" : "none", Get, address,
            fallbackSni: Text("host").Length > 0 ? Text("host") : null);
        if (stream is null) return null;
        var user = new JsonObject
        {
            ["id"] = Text("id"),
            ["alterId"] = 0,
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
                        ["method"] = method.ToLowerInvariant(),
                        ["password"] = password,
                    },
                },
            },
        };
    }

    // Hysteria2, Android OutboundBuilder.hysteria2 copied in
    // shape: protocol hysteria version 2, network hysteria,
    // security tls with alpn forced h3, auth in hysteriaSettings,
    // salamander/gecko obfs and mport port hopping as finalmask
    // udp masks, pin from pcs or pinSHA256, insecure mapping to
    // verifyPeerCertByName only while no pin stands (the fork
    // removed allowInsecure). A field this road cannot honor
    // (unknown obfs, obfs without its password, bad mport, bad
    // pin, fm/dialMode/tut/echOutbound) refuses the line plainly
    // instead of building a weaker outbound.
    private static JsonObject? ParseHysteria2(string line)
    {
        var uri = new Uri(line);
        var auth = Uri.UnescapeDataString(uri.UserInfo);
        if (!ValidEndpoint(uri.Host, uri.Port) || auth.Length == 0)
            return null;
        var query = QueryOf(uri);
        string? Get(string key) =>
            query.TryGetValue(key, out var v) && v.Length > 0 ? v : null;
        if (Get("fm") is not null || Get("dialMode") is not null ||
            Get("tut") is not null || Get("echOutbound") is not null)
            return null;
        var security = (Get("security") ?? "tls").ToLowerInvariant();
        if (security != "tls") return null;
        var obfs = Get("obfs");
        if (string.Equals(obfs, "none", StringComparison.OrdinalIgnoreCase))
            obfs = null;
        var obfsPassword = Get("obfs-password");
        if (obfs is not null && obfsPassword is null) return null;
        if (obfs is not null &&
            obfs.ToLowerInvariant() is not ("salamander" or "gecko"))
            return null;
        var masks = new JsonArray();
        if (obfs is not null)
        {
            var settings = new JsonObject { ["password"] = obfsPassword };
            if (string.Equals(obfs, "gecko",
                    StringComparison.OrdinalIgnoreCase))
            {
                var min = ParseIntOr(Get("minPacketSize"), 512);
                var max = ParseIntOr(Get("maxPacketSize"), 1200);
                if (min is null || max is null ||
                    min is < 1 or > 65535 || max is < 1 or > 65535 ||
                    min > max)
                    return null;
                settings["packetSize"] = $"{min}-{max}";
            }
            masks.Add(new JsonObject
            {
                ["type"] = "salamander",
                ["settings"] = settings,
            });
        }
        var mport = Get("mport");
        if (mport is not null)
        {
            if (!ValidPortHopping(mport)) return null;
            masks.Add(new JsonObject
            {
                ["type"] = "udphop",
                ["settings"] = new JsonObject
                {
                    ["mode"] = "intervallocal,intervalremote",
                    ["interval"] = HopInterval(Get("hopInterval")),
                    ["remotePorts"] = mport,
                },
            });
        }
        var tls = HysteriaTls(Get, uri.Host);
        if (tls is null) return null;
        return new JsonObject
        {
            ["protocol"] = "hysteria",
            ["settings"] = new JsonObject
            {
                ["version"] = 2,
                ["address"] = uri.Host,
                ["port"] = uri.Port,
            },
            ["streamSettings"] = new JsonObject
            {
                ["network"] = "hysteria",
                ["security"] = "tls",
                ["tlsSettings"] = tls,
                ["hysteriaSettings"] = new JsonObject
                {
                    ["version"] = 2,
                    ["auth"] = auth,
                },
                ["finalmask"] = new JsonObject
                {
                    ["udp"] = masks,
                    ["quicParams"] = new JsonObject(),
                },
            },
        };
    }

    private static int? ParseIntOr(string? raw, int fallback) =>
        raw is null ? fallback
        : int.TryParse(raw, out var value) ? value : null;

    private static bool ValidPortHopping(string mport) =>
        mport.Split(',').All(item =>
        {
            var bounds = item.Trim().Split('-');
            return bounds.Length switch
            {
                1 => int.TryParse(bounds[0].Trim(), out var single)
                     && single is >= 1 and <= 65535,
                2 => int.TryParse(bounds[0].Trim(), out var start)
                     && int.TryParse(bounds[1].Trim(), out var end)
                     && start is >= 1 and <= 65535
                     && end >= start && end <= 65535,
                _ => false,
            };
        });

    // PattNG port hopping interval: a single value under 5 or an
    // unreadable range falls back to 30, Android copied.
    private static string HopInterval(string? raw)
    {
        var value = raw?.Trim();
        if (string.IsNullOrEmpty(value)) return "30";
        if (int.TryParse(value, out var single))
            return single < 5 ? "30" : value;
        var bounds = value.Split('-');
        if (bounds.Length == 2 &&
            int.TryParse(bounds[0].Trim(), out var start) &&
            int.TryParse(bounds[1].Trim(), out var end))
        {
            var minStart = Math.Max(5, start);
            var minEnd = Math.Max(minStart, end);
            return $"{minStart}-{minEnd}";
        }
        return "30";
    }

    // Android tlsSettings for the hysteria road: SNI from the
    // link, else the server when it is a domain, never a bare
    // IP; alpn forced h3; fingerprint gated; pin from pcs or
    // pinSHA256 gated to 64 hex or base64 of 32 bytes; insecure
    // (three spellings, 1 or true) maps to verifyPeerCertByName
    // only while no pin stands; explicit vcn always lands.
    private static JsonObject? HysteriaTls(
        Func<string, string?> get, string server)
    {
        var sni = get("sni") ??
            (System.Net.IPAddress.TryParse(server, out _) ? null : server);
        if (sni is not null &&
            (sni.StartsWith("*.", StringComparison.Ordinal) ||
             sni.Any(c => char.IsControl(c) || char.IsWhiteSpace(c))))
            return null;
        var fp = get("fp")?.ToLowerInvariant();
        if (fp is not null && !KnownFingerprints.Contains(fp) &&
            fp is not ("chrome_psk" or "chrome_psk_shuffle"
                or "chrome_padding_psk_shuffle" or "chrome_pq"
                or "chrome_pq_psk"))
            return null;
        var pin = get("pcs") ?? get("pinSHA256");
        if (pin is not null && !ValidPin(pin)) return null;
        var insecure = false;
        foreach (var key in new[] { "insecure", "allowInsecure", "allow_insecure" })
        {
            var value = get(key)?.ToLowerInvariant();
            if (value is null or "0" or "false") continue;
            if (value is "1" or "true") insecure = true;
            else return null;
        }
        var tls = new JsonObject();
        if (sni is not null) tls["serverName"] = sni.ToLowerInvariant();
        if (fp is not null) tls["fingerprint"] = fp;
        tls["alpn"] = new JsonArray { JsonValue.Create("h3") };
        var verifyByName = get("vcn") ??
            (insecure && pin is null ? sni ?? server : null);
        if (verifyByName is not null)
            tls["verifyPeerCertByName"] = verifyByName.ToLowerInvariant();
        if (pin is not null) tls["pinnedPeerCertSha256"] = pin.Trim();
        return tls;
    }

    private static bool ValidPin(string raw)
    {
        var compact = raw.Replace(":", "").Trim();
        if (compact.Length == 64 &&
            compact.All(c => Uri.IsHexDigit(c)))
            return true;
        try { return DecodeBase64(raw.Trim()).Length == 32; }
        catch { return false; }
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
