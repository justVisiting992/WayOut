// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
// Android ManualRouting.kt ported whole, pure parsing and JSON
// construction: no settings, no logging, no dialing. Rule shapes
// are Xray's founded ones: domain rules domain:/full:/keyword:/
// regexp:/geosite:, ip rules geoip: and CIDR, sni: as domain:.
// Named limits, same as Android: a domain entry matches only
// when the core sees a name (TLS, HTTP or QUIC sniffing, or a
// fakedns address); a bare-IP destination with no SNI cannot
// match it and chains, so an ip/CIDR entry is the road for
// those. Manual direct rides only while the serving core runs;
// with the core stopped nothing leaks direct. Every manual rule
// names internal inbounds only, so a LAN guest never takes a
// manual direct road. Candidate testing, speedtest, subscription
// and saved-config roads never read this list: it shapes the
// serving config only. Non-ASCII names are refused with reason
// "idn": the punycode xn-- spelling is the accepted form, never
// a silent conversion the user cannot see. Windows adaptation,
// named: the internal inbound tags are socks-in and tun-in
// (EngineConstants.LocalInboundTag, TunInbound.TunTag) instead of
// Android's single "socks", and the caller passes exactly the
// tags the serving config actually has.
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;

namespace WayOut.Engine;

public static class ManualRouting
{
    /// <summary>Valid unique bypass entries kept; further valid
    /// lines are invalid with reason "limit", never silently
    /// dropped.</summary>
    public const int MaxEntries = 500;

    /// <summary>Valid unique custom DNS servers kept; further
    /// valid entries are invalid with reason "limit".</summary>
    public const int MaxDnsServers = 4;

    /// <summary>PattNG's remote DNS default, the auto and google
    /// preset and the custom fallback.</summary>
    public const string AutoDns = "https://8.8.8.8/dns-query";

    private const int MaxRegexpLength = 256;
    private const int MaxKeywordLength = 253;

    /// <summary>One refused line or DNS entry: 1-based line, the
    /// trimmed text as entered, and a stable reason code for the
    /// UI.</summary>
    public sealed record InvalidEntry(int Line, string Text, string Reason);

    /// <summary>A parsed bypass list. DomainRules and IpRules hold
    /// normalized Xray entries in entry order, deduped. Entries is
    /// the kept count. Invalid holds every refused non-comment
    /// line, in line order.</summary>
    public sealed record Parsed(
        IReadOnlyList<string> DomainRules,
        IReadOnlyList<string> IpRules,
        IReadOnlyList<InvalidEntry> Invalid,
        int Entries);

    /// <summary>A parsed custom DNS list: normalized servers in
    /// entry order, deduped, and every refused entry.</summary>
    public sealed record DnsParsed(
        IReadOnlyList<string> Servers,
        IReadOnlyList<InvalidEntry> Invalid);

    private static readonly HashSet<string> DomainPrefixes =
        new(StringComparer.Ordinal)
            { "domain", "full", "keyword", "regexp", "geosite", "sni" };
    private static readonly HashSet<string> IpPrefixes =
        new(StringComparer.Ordinal) { "geoip", "ip", "cidr" };

    /// <summary>
    /// Parse the bypass text, one entry per line. Blank lines and
    /// lines starting with # are ignored. Accepted: a bare domain
    /// or SNI hostname (suffix match, domain:), a pasted http(s)
    /// URL, a host with port or path, a *. wildcard host, a bare
    /// IPv4/IPv6 address, a CIDR, and the prefixed Xray shapes
    /// domain:/full:/keyword:/regexp:/geosite:/geoip:/ip:/cidr:/
    /// sni: (sni: is domain:). Everything else is invalid with a
    /// reason code, never dropped quietly. Null reads as empty,
    /// the Windows settings road; Android takes non-null text.
    /// </summary>
    public static Parsed Parse(string? text)
    {
        var domains = new List<string>();
        var domainSeen = new HashSet<string>(StringComparer.Ordinal);
        var ips = new List<string>();
        var ipSeen = new HashSet<string>(StringComparer.Ordinal);
        var invalid = new List<InvalidEntry>();
        var lines = (text ?? "").Split('\n');
        for (var index = 0; index < lines.Length; index++)
        {
            var line = lines[index].Trim();
            if (line.Length == 0 || line.StartsWith('#')) continue;
            var lineNo = index + 1;
            switch (ParseEntry(line))
            {
                case EntryResult.Refused refused:
                    invalid.Add(new InvalidEntry(lineNo, line, refused.Reason));
                    break;
                case EntryResult.Domain domain:
                    if (domainSeen.Contains(domain.Rule)) continue;
                    if (domains.Count + ips.Count >= MaxEntries)
                        invalid.Add(new InvalidEntry(lineNo, line, "limit"));
                    else
                    {
                        domainSeen.Add(domain.Rule);
                        domains.Add(domain.Rule);
                    }
                    break;
                case EntryResult.Ip ip:
                    if (ipSeen.Contains(ip.Rule)) continue;
                    if (domains.Count + ips.Count >= MaxEntries)
                        invalid.Add(new InvalidEntry(lineNo, line, "limit"));
                    else
                    {
                        ipSeen.Add(ip.Rule);
                        ips.Add(ip.Rule);
                    }
                    break;
            }
        }
        return new Parsed(
            Array.AsReadOnly(domains.ToArray()),
            Array.AsReadOnly(ips.ToArray()),
            Array.AsReadOnly(invalid.ToArray()),
            domains.Count + ips.Count);
    }

    /// <summary>Custom DNS parsing lives in DnsPresets on Windows;
    /// this forward keeps the Android call shape.</summary>
    public static DnsParsed ParseDns(string? text) => DnsPresets.ParseDns(text);

    /// <summary>
    /// The manual rules as routing JSON: at most two rules, the
    /// domain rule then the ip rule, both direct and both scoped
    /// to the internal inbounds the caller names, so a LAN guest
    /// never leaves direct by a manual entry. Geo entries ride
    /// only when includeGeo: with routing off or geo data
    /// refused, the plain entries stand and the geo entries drop,
    /// the same fallback shape the preset takes. geoip:private
    /// and geoip:cn take PattNG's ext-file rewrite. Tags are
    /// validated to the two known internal tags and emitted in
    /// canonical socks-in then tun-in order, matching
    /// RoutingRules.Normalize.
    /// </summary>
    public static JsonArray BuildRules(
        Parsed parsed, bool includeGeo,
        IReadOnlyList<string> internalInboundTags)
    {
        ArgumentNullException.ThrowIfNull(parsed);
        ArgumentNullException.ThrowIfNull(internalInboundTags);
        if (parsed.DomainRules is null || parsed.IpRules is null ||
            parsed.DomainRules.Any(string.IsNullOrEmpty) ||
            parsed.IpRules.Any(string.IsNullOrEmpty))
        {
            throw new ArgumentException(
                "parsed manual rules must be non-empty strings",
                nameof(parsed));
        }
        var tags = new[] { "socks-in", "tun-in" }
            .Where(internalInboundTags.Contains).ToArray();
        if (tags.Length == 0 ||
            internalInboundTags.Any(tag => tag is not ("socks-in" or "tun-in")))
        {
            throw new ArgumentException(
                "manual rules need internal inbound tags socks-in and/or tun-in",
                nameof(internalInboundTags));
        }
        var domains = parsed.DomainRules
            .Where(rule => includeGeo ||
                !rule.StartsWith("geosite:", StringComparison.Ordinal))
            .ToArray();
        var ips = parsed.IpRules
            .Where(rule => includeGeo ||
                !rule.StartsWith("geoip:", StringComparison.Ordinal))
            .Select(RewriteGeoIp).ToArray();
        var rules = new JsonArray();
        if (domains.Length > 0)
        {
            rules.Add(new JsonObject
            {
                ["type"] = "field",
                ["domain"] = Strings(domains),
                ["inboundTag"] = Strings(tags),
                ["outboundTag"] = "direct",
            });
        }
        if (ips.Length > 0)
        {
            rules.Add(new JsonObject
            {
                ["type"] = "field",
                ["ip"] = Strings(ips),
                ["inboundTag"] = Strings(tags),
                ["outboundTag"] = "direct",
            });
        }
        return rules;
    }

    /// <summary>
    /// The manual domain rules DnsConfig scopes fakedns and the
    /// domestic server to, geo-filtered like the rules.
    /// geosite:private and the localhost names stay out, the
    /// preset's own LAN adaptation: the dns section cannot scope
    /// a server by inbound, so private names are never answered
    /// from the domestic resolver scope; the direct routing rule
    /// still carries them, resolved by the direct outbound.
    /// </summary>
    public static IReadOnlyList<string> DirectDomainScopes(
        Parsed parsed, bool includeGeo)
    {
        ArgumentNullException.ThrowIfNull(parsed);
        if (parsed.DomainRules is null ||
            parsed.DomainRules.Any(string.IsNullOrEmpty))
        {
            throw new ArgumentException(
                "parsed manual rules must be non-empty strings",
                nameof(parsed));
        }
        return Array.AsReadOnly(parsed.DomainRules.Where(rule =>
            (includeGeo ||
                !rule.StartsWith("geosite:", StringComparison.Ordinal)) &&
            rule != "geosite:private" &&
            !rule.StartsWith("geosite:private@",
                StringComparison.Ordinal) &&
            rule != "domain:localhost" &&
            rule != "full:localhost").ToArray());
    }

    /// <summary>PattNG's rewrite, shared with RoutingRules:
    /// private and cn resolve from the small ext file.</summary>
    internal static string RewriteGeoIp(string entry) => entry switch
    {
        "geoip:private" => "ext:geoip-only-cn-private.dat:private",
        "geoip:cn" => "ext:geoip-only-cn-private.dat:cn",
        _ => entry,
    };

    private abstract record EntryResult
    {
        public sealed record Domain(string Rule) : EntryResult;
        public sealed record Ip(string Rule) : EntryResult;
        public sealed record Refused(string Reason) : EntryResult;
    }

    private static EntryResult ParseEntry(string line)
    {
        if (line.Any(c => c > 127)) return new EntryResult.Refused("idn");
        if (line.Any(char.IsWhiteSpace)) return new EntryResult.Refused("format");
        if (line.Contains('%'))
        {
            // An IPv6 zone id (fe80::1%eth0) names an interface
            // the core cannot route by; a percent anywhere else
            // is not a host either.
            return new EntryResult.Refused(
                line.Contains(':') ? "zone" : "format");
        }
        var lower = line.ToLowerInvariant();
        // Pasted URL: scheme, host, optional port and path. Only
        // http/https name a web host a bypass entry can mean.
        var schemeEnd = lower.IndexOf("://", StringComparison.Ordinal);
        if (schemeEnd > 0)
        {
            var scheme = lower[..schemeEnd];
            if (scheme is not ("http" or "https"))
                return new EntryResult.Refused("scheme");
            return BareHostOrIp(line[(schemeEnd + 3)..], fromUrl: true);
        }
        // Prefixed shapes. A bare IPv6 address also carries
        // colons and can start with a hex word (abcd::1), so an
        // unknown prefix is only refused after the IP road fails.
        var colon = line.IndexOf(':');
        if (colon > 0)
        {
            var prefix = lower[..colon];
            var rest = line[(colon + 1)..];
            if (DomainPrefixes.Contains(prefix))
                return PrefixedDomain(prefix, rest);
            if (IpPrefixes.Contains(prefix))
                return PrefixedIp(prefix, rest);
            if (prefix.All(c => char.IsLetter(c) || c is '-' or '_'))
            {
                // IpOrCidrRule first: abcd::1 is an address, not a prefix.
                if (IpOrCidrRule(line) is { } rule)
                    return new EntryResult.Ip(rule);
                return new EntryResult.Refused("prefix");
            }
        }
        return BareHostOrIp(line);
    }

    private static EntryResult PrefixedDomain(string prefix, string rest)
    {
        if (rest.Length == 0)
        {
            return new EntryResult.Refused(
                prefix == "geosite" ? "geosite" : "domain");
        }
        switch (prefix)
        {
            case "domain":
            case "sni":
                return HostRule(rest, "domain", requireDot: false);
            case "full":
                return HostRule(rest, "full", requireDot: false);
            case "keyword":
            {
                var keyword = rest.ToLowerInvariant();
                if (keyword.Length > MaxKeywordLength ||
                    keyword.Any(c => !(char.IsLetterOrDigit(c) ||
                        c is '-' or '.' or '_')))
                {
                    return new EntryResult.Refused("keyword");
                }
                return new EntryResult.Domain($"keyword:{keyword}");
            }
            case "regexp":
            {
                // Xray compiles with Go RE2: lookahead, lookbehind
                // and backreferences compile in .NET but make the
                // core refuse the whole config, so refuse them
                // here. Same refusal list as Android.
                if (rest.Length > MaxRegexpLength ||
                    rest.Contains("(?=", StringComparison.Ordinal) ||
                    rest.Contains("(?!", StringComparison.Ordinal) ||
                    rest.Contains("(?<=", StringComparison.Ordinal) ||
                    rest.Contains("(?<!", StringComparison.Ordinal) ||
                    rest.Contains("(?>", StringComparison.Ordinal) ||
                    rest.Contains("(?P", StringComparison.Ordinal) ||
                    // .NET-only shapes Go RE2 refuses whole:
                    // comments, backreference by name, balancing
                    // groups, the \G anchor, and character class
                    // subtraction. Each compiles here and would
                    // make the core refuse the whole config.
                    rest.Contains("(?#", StringComparison.Ordinal) ||
                    rest.Contains(@"\k<", StringComparison.Ordinal) ||
                    rest.Contains(@"\k'", StringComparison.Ordinal) ||
                    rest.Contains(@"\G", StringComparison.Ordinal) ||
                    HasBalancingGroup(rest) ||
                    HasClassSubtraction(rest) ||
                    HasBackreference(rest) ||
                    // Possessive quantifiers compile in .NET,
                    // not in Go RE2.
                    HasPossessiveQuantifier(rest))
                {
                    return new EntryResult.Refused("regexp");
                }
                try
                {
                    _ = new Regex(rest);
                }
                catch (ArgumentException)
                {
                    return new EntryResult.Refused("regexp");
                }
                return new EntryResult.Domain($"regexp:{rest}");
            }
            case "geosite":
                return CategoryRule(rest, "geosite") is { } category
                    ? new EntryResult.Domain(category)
                    : new EntryResult.Refused("geosite");
            default:
                return new EntryResult.Refused("prefix");
        }
    }

    // A backreference is an odd run of backslashes before a
    // digit 1 to 9. An even run is a literal backslash and a
    // literal digit, which RE2 accepts, so \\1 in the entry
    // text is not refused for the second backslash alone.
    private static bool HasBackreference(string text)
    {
        var run = 0;
        foreach (var c in text)
        {
            if (c == '\\') { run++; continue; }
            if (run % 2 == 1 && c is >= '1' and <= '9') return true;
            run = 0;
        }
        return false;
    }

    // Possessive quantifier: an unescaped *, + or ? outside a
    // character class, or a {n,m} quantifier, immediately
    // followed by +. A ] or an escaped quantifier before the
    // + is an ordinary atom taking an ordinary quantifier:
    // [+]+ and a\\*+ are valid RE2 and stay accepted.
    private static bool HasPossessiveQuantifier(string text)
    {
        var inClass = false;
        for (var i = 0; i < text.Length; i++)
        {
            var c = text[i];
            if (c == '\\') { i++; continue; }
            if (c == '[') inClass = true;
            else if (c == ']' && inClass) inClass = false;
            else if (!inClass && c is '*' or '+' or '?' or '}' &&
                     i + 1 < text.Length && text[i + 1] == '+')
            {
                // } only counts after a {n,m} shape; a literal
                // } taking a + quantifier is ordinary.
                if (c != '}' || IsBraceQuantifierEnd(text, i))
                    return true;
            }
        }
        return false;
    }

    private static bool IsBraceQuantifierEnd(string text, int close)
    {
        var open = text.LastIndexOf('{', close);
        if (open < 0) return false;
        var inside = text[(open + 1)..close];
        return inside.Length > 0 &&
            inside.All(c => char.IsDigit(c) || c == ',') &&
            inside.Any(char.IsDigit);
    }

    // .NET character class subtraction, [a-z-[b]]: an
    // unescaped -[ inside a class. A -[ outside a class is
    // literal text RE2 accepts.
    private static bool HasClassSubtraction(string text)
    {
        var inClass = false;
        for (var i = 0; i < text.Length; i++)
        {
            var c = text[i];
            if (c == '\\') { i++; continue; }
            if (c == '[' && !inClass) inClass = true;
            else if (c == ']' && inClass) inClass = false;
            else if (inClass && c == '-' && i + 1 < text.Length &&
                     text[i + 1] == '[')
                return true;
        }
        return false;
    }

    // .NET balancing group (?<name-name>...): a named group
    // whose name carries a dash. Plain (?<name>...) is RE2
    // and stays accepted; (?<= and (?<! are refused above.
    private static bool HasBalancingGroup(string text)
    {
        var at = 0;
        while (true)
        {
            var open = text.IndexOf("(?<", at, StringComparison.Ordinal);
            if (open < 0) return false;
            var close = text.IndexOf('>', open + 3);
            if (close < 0) return false;
            if (text[(open + 3)..close].Contains('-')) return true;
            at = close + 1;
        }
    }

    private static EntryResult PrefixedIp(string prefix, string rest)
    {
        if (rest.Length == 0)
        {
            return new EntryResult.Refused(
                prefix == "geoip" ? "geoip" : "ip");
        }
        return prefix switch
        {
            "geoip" => CategoryRule(rest, "geoip") is { } category
                ? new EntryResult.Ip(category)
                : new EntryResult.Refused("geoip"),
            "ip" or "cidr" => IpOrCidrRule(rest) is { } rule
                ? new EntryResult.Ip(rule)
                : new EntryResult.Refused(rest.Contains('/') ? "cidr" : "ip"),
            _ => new EntryResult.Refused("prefix"),
        };
    }

    // geosite:/geoip: category, with an optional @attribute:
    // lowercase letters, digits, dash, underscore.
    private static string? CategoryRule(string rest, string kind)
    {
        var category = rest.ToLowerInvariant();
        var parts = category.Split('@');
        if (parts.Length > 2) return null;
        static bool ValidPart(string part) =>
            part.Length is > 0 and <= 64 &&
            part.All(c => char.IsLetterOrDigit(c) || c is '-' or '_') &&
            char.IsLetterOrDigit(part[0]);
        if (!ValidPart(parts[0])) return null;
        if (parts.Length == 2 && !ValidPart(parts[1])) return null;
        return $"{kind}:{category}";
    }

    // A bare entry: IP, CIDR, bracketed IPv6 with optional port,
    // or a host with optional *. wildcard, port and path. A bare
    // host needs a dot (a single label is not an SNI), localhost
    // excepted.
    private static EntryResult BareHostOrIp(string text, bool fromUrl = false)
    {
        var rest = text;
        // Path, query and fragment of a pasted URL carry no host.
        var pathStart = rest.IndexOfAny(['/', '?', '#']);
        // A slash can also be a CIDR prefix: a bare IP before a
        // slash is a CIDR attempt, valid or refused as one, and
        // never a host with a path. Inside a pasted URL the
        // slash is a path even after an IP host, so the host
        // alone is the entry.
        if (pathStart >= 0)
        {
            var beforeSlash = rest[..pathStart];
            var cidrAttempt = !fromUrl && rest[pathStart] == '/' &&
                (ParseIpv4(beforeSlash) is not null ||
                 ParseIpv6(beforeSlash) is not null);
            if (cidrAttempt)
            {
                return IpOrCidrRule(rest) is { } cidr
                    ? new EntryResult.Ip(cidr)
                    : new EntryResult.Refused("cidr");
            }
            // A bracketed IPv6 with a prefix, [2001:db8::1]/32,
            // is a CIDR, never the bare host with the prefix
            // silently dropped. A bracketed host with a port
            // and a path still truncates to the host below.
            if (!fromUrl && rest[pathStart] == '/' &&
                beforeSlash.StartsWith('[') &&
                beforeSlash.EndsWith(']'))
            {
                var inside = beforeSlash[1..^1];
                var prefix = rest[(pathStart + 1)..];
                return IpOrCidrRule(inside + "/" + prefix) is { } bcidr
                    ? new EntryResult.Ip(bcidr)
                    : new EntryResult.Refused("cidr");
            }
            if (IpOrCidrRule(rest) is null)
                rest = beforeSlash;
        }
        if (rest.Length == 0) return new EntryResult.Refused("format");
        if (IpOrCidrRule(rest) is { } ipRule)
            return new EntryResult.Ip(ipRule);
        if (rest.Contains('/')) return new EntryResult.Refused("cidr");
        // Bracketed IPv6, optionally with a port: [::1]:443.
        if (rest.StartsWith('['))
        {
            var close = rest.IndexOf(']');
            if (close < 0) return new EntryResult.Refused("ip");
            var inside = rest[1..close];
            var tail = rest[(close + 1)..];
            if (tail.Length > 0 && !ValidPortTail(tail))
                return new EntryResult.Refused("port");
            return IpOrCidrRule(inside) is { } bracketed
                ? new EntryResult.Ip(bracketed)
                : new EntryResult.Refused("ip");
        }
        // Host with optional port. More than one colon is an
        // IPv6 shape that already failed the IP road.
        var host = rest;
        var colon = rest.LastIndexOf(':');
        if (colon >= 0)
        {
            if (rest.IndexOf(':') != colon)
                return new EntryResult.Refused("ip");
            if (!ValidPortTail(rest[colon..]))
                return new EntryResult.Refused("port");
            host = rest[..colon];
        }
        if (host.StartsWith("*.", StringComparison.Ordinal))
            host = host[2..];
        else if (host.Contains('*'))
            return new EntryResult.Refused("wildcard");
        if (host.StartsWith('.')) host = host[1..];
        return HostRule(host, "domain", requireDot: true);
    }

    internal static bool ValidPortTail(string tail)
    {
        if (!tail.StartsWith(':') || tail.Length == 1) return false;
        var port = tail[1..];
        if (!port.All(char.IsDigit)) return false;
        return int.TryParse(port, out var value) && value is >= 1 and <= 65535;
    }

    private static EntryResult HostRule(
        string rawHost, string kind, bool requireDot)
    {
        // A prefixed host may still arrive pasted with a path, a
        // port or (except full:, where it would change the
        // meaning) a *. wildcard; strip those, keep the host.
        var host = rawHost.Split('/')[0].Split('?')[0].Split('#')[0];
        if (host.StartsWith("*.", StringComparison.Ordinal) && kind != "full")
            host = host[2..];
        var colon = host.LastIndexOf(':');
        if (colon >= 0 && host.IndexOf(':') == colon &&
            ValidPortTail(host[colon..]))
        {
            host = host[..colon];
        }
        var normalized = NormalizeHost(host, requireDot);
        if (normalized is null)
        {
            var trimmed = host.TrimEnd('.');
            return new EntryResult.Refused(
                host.Contains('*') ? "wildcard" :
                host.Contains('_') ? "domain" :
                requireDot && !trimmed.Contains('.') &&
                    trimmed.ToLowerInvariant() != "localhost"
                    ? "single-label"
                    : "domain");
        }
        return new EntryResult.Domain($"{kind}:{normalized}");
    }

    /// <summary>A validated lowercase hostname, or null. Labels
    /// are LDH (letters, digits, hyphen, never leading or
    /// trailing), punycode xn-- labels included; a trailing dot
    /// is stripped. An all-numeric last label is an IP shape, not
    /// a host.</summary>
    internal static string? NormalizeHost(string host, bool requireDot)
    {
        var name = host.ToLowerInvariant();
        if (name.EndsWith('.')) name = name[..^1];
        if (name.Length is 0 or > 253) return null;
        if (name.Any(c => !(char.IsLetterOrDigit(c) || c is '-' or '.')))
            return null;
        var labels = name.Split('.');
        if (requireDot && labels.Length == 1 && name != "localhost")
            return null;
        foreach (var label in labels)
        {
            if (label.Length is 0 or > 63) return null;
            if (label[0] == '-' || label[^1] == '-') return null;
            if (label.StartsWith("xn--", StringComparison.Ordinal) &&
                label.Length <= 4)
                return null;
        }
        if (labels[^1].All(char.IsDigit)) return null;
        return name;
    }

    // A normalized CIDR rule for a bare IP or CIDR, or null. A
    // bare address becomes /32 or /128. Host bits in a CIDR are
    // accepted and masked to the network address. An IPv4-mapped
    // IPv6 address becomes the IPv4 rule Xray itself unwraps it
    // to; a mapped CIDR wider than /96 cannot be said as IPv4
    // and is refused rather than handed to the core in the
    // spelling it rejects.
    internal static string? IpOrCidrRule(string text)
    {
        var slash = text.IndexOf('/');
        var address = slash >= 0 ? text[..slash] : text;
        var prefixText = slash >= 0 ? text[(slash + 1)..] : null;
        if (prefixText is not null &&
            (prefixText.Length == 0 || !prefixText.All(char.IsDigit)))
        {
            return null;
        }
        int? prefix = null;
        if (prefixText is not null)
        {
            if (!int.TryParse(prefixText, out var parsed)) return null;
            prefix = parsed;
        }
        if (ParseIpv4(address) is { } v4)
        {
            var bits = prefix ?? 32;
            if (bits is < 0 or > 32) return null;
            return $"{FormatIpv4(MaskV4(v4, bits))}/{bits}";
        }
        if (ParseIpv6(address) is { } groups)
        {
            if (IsIpv4Mapped(groups))
            {
                var mapped = ((long)groups[6] << 16) | (uint)groups[7];
                int bits;
                if (prefix is null) bits = 32;
                else if (prefix is >= 96 and <= 128) bits = prefix.Value - 96;
                else return null;
                return $"{FormatIpv4(MaskV4(mapped, bits))}/{bits}";
            }
            var v6Bits = prefix ?? 128;
            if (v6Bits is < 0 or > 128) return null;
            return $"{FormatIpv6(MaskV6(groups, v6Bits))}/{v6Bits}";
        }
        return null;
    }

    internal static long? ParseIpv4(string text)
    {
        var parts = text.Split('.');
        if (parts.Length != 4) return null;
        long value = 0;
        foreach (var part in parts)
        {
            if (part.Length is 0 or > 3 || !part.All(char.IsDigit))
                return null;
            // A leading zero is the old octal spelling; refusing
            // it keeps one address one meaning.
            if (part.Length > 1 && part[0] == '0') return null;
            var octet = int.Parse(part);
            if (octet > 255) return null;
            value = (value << 8) | (uint)octet;
        }
        return value;
    }

    internal static string FormatIpv4(long value) =>
        string.Join(".", new[] { 24, 16, 8, 0 }
            .Select(shift => ((value >> shift) & 0xFF).ToString()));

    private static long MaskV4(long value, int bits) =>
        bits == 0 ? 0L : value & (0xFFFFFFFFL << (32 - bits)) & 0xFFFFFFFFL;

    /// <summary>Eight 16-bit groups, or null. One :: compression,
    /// an embedded IPv4 tail allowed.</summary>
    internal static int[]? ParseIpv6(string text)
    {
        if (text.Length == 0 || !text.Contains(':')) return null;
        var body = text.ToLowerInvariant();
        var tailGroups = new List<int>();
        if (body.Contains('.'))
        {
            var lastColon = body.LastIndexOf(':');
            if (lastColon < 0) return null;
            if (ParseIpv4(body[(lastColon + 1)..]) is not { } v4) return null;
            tailGroups = [(int)(v4 >> 16), (int)(v4 & 0xFFFF)];
            body = body[..lastColon];
            // The colon before the tail may be half of a ::.
            if (body.EndsWith(':')) body += ":";
        }
        var halves = body.Split("::", StringSplitOptions.None);
        if (halves.Length > 2) return null;
        static List<int>? Side(string part)
        {
            if (part.Length == 0) return [];
            var groups = new List<int>();
            foreach (var piece in part.Split(':'))
            {
                if (piece.Length is 0 or > 4 ||
                    !piece.All(c => char.IsDigit(c) || c is >= 'a' and <= 'f'))
                {
                    return null;
                }
                groups.Add(Convert.ToInt32(piece, 16));
            }
            return groups;
        }
        if (Side(halves[0]) is not { } head) return null;
        List<int> groups;
        if (halves.Length == 2)
        {
            if (Side(halves[1]) is not { } tail) return null;
            var zeros = 8 - head.Count - tail.Count - tailGroups.Count;
            if (zeros < 1) return null;
            groups = [.. head, .. Enumerable.Repeat(0, zeros),
                .. tail, .. tailGroups];
        }
        else
        {
            if (head.Count + tailGroups.Count != 8) return null;
            groups = [.. head, .. tailGroups];
        }
        return groups.ToArray();
    }

    internal static bool IsIpv4Mapped(int[] groups) =>
        groups[0] == 0 && groups[1] == 0 && groups[2] == 0 &&
        groups[3] == 0 && groups[4] == 0 && groups[5] == 0xFFFF;

    private static int[] MaskV6(int[] groups, int bits)
    {
        var output = new int[8];
        for (var i = 0; i < 8; i++)
        {
            var groupBits = bits - i * 16;
            output[i] = groupBits >= 16 ? groups[i] :
                groupBits <= 0 ? 0 :
                groups[i] & (0xFFFF << (16 - groupBits)) & 0xFFFF;
        }
        return output;
    }

    /// <summary>Canonical compressed form: the longest zero run
    /// of two or more becomes ::.</summary>
    internal static string FormatIpv6(int[] groups)
    {
        var bestStart = -1;
        var bestLength = 0;
        var i = 0;
        while (i < 8)
        {
            if (groups[i] == 0)
            {
                var j = i;
                while (j < 8 && groups[j] == 0) j++;
                if (j - i > bestLength)
                {
                    bestStart = i;
                    bestLength = j - i;
                }
                i = j;
            }
            else i++;
        }
        if (bestLength < 2) bestStart = -1;
        var output = new System.Text.StringBuilder();
        i = 0;
        while (i < 8)
        {
            if (i == bestStart)
            {
                if (output.Length == 0 || output[^1] != ':')
                    output.Append(':');
                output.Append(':');
                i += bestLength;
                if (i >= 8) break;
                continue;
            }
            if (output.Length > 0 && output[^1] != ':')
                output.Append(':');
            output.Append(groups[i].ToString("x"));
            i++;
        }
        return output.Length == 0 ? "::" : output.ToString();
    }

    private static JsonArray Strings(IEnumerable<string> values)
    {
        var array = new JsonArray();
        foreach (var value in values) array.Add(JsonValue.Create(value));
        return array;
    }
}
