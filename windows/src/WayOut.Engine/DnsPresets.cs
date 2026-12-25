// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
// Android ManualRouting.kt DNS half ported whole: preset server
// lists and the custom DNS parser. DNS server shapes are
// PattNG's founded set (Utils.isCoreDNSAddress: https, tcp,
// quic, localhost, beside a pure IP). There is no tls:// DNS
// server shape in that set, so tls:// is refused by name
// instead of handed to the core to reject the whole config. The
// +local variants (https+local://, tcp+local://) are refused
// too: in Xray they dial the resolver direct, outside routing,
// which would leak resolution past the chain; the resolver
// module's upstream road stays dns-module to exit-out
// (DnsConfig). Remote presets are reached through the chain,
// domestic presets on the direct road scoped to direct names.
// Labels are the dropdown labels; ids are the stored mode
// strings, Android's exact mode names.
namespace WayOut.Engine;

public static class DnsPresets
{
    /// <summary>One dropdown preset: stored mode id, display
    /// label, and the exact server list it stands for. The
    /// manual choice stores "custom", Android exact, so saved
    /// state reads the same on both apps and a validator over
    /// these ids never resets a manual pick to the default.
    /// It carries an empty list: its servers come from the
    /// parsed custom text. The older "manual" spelling is
    /// accepted on read by RemoteServers and DomesticServers
    /// and is never written.</summary>
    public sealed record Preset(
        string Id, string Label, IReadOnlyList<string> Servers);

    private static Preset P(string id, string label, params string[] servers) =>
        new(id, label, Array.AsReadOnly(servers));

    /// <summary>Remote presets in dropdown order: Auto,
    /// Cloudflare, Google, Quad9, AdGuard, Verisign, Dyn,
    /// Manual.</summary>
    public static readonly IReadOnlyList<Preset> RemotePresets =
        Array.AsReadOnly(new[]
        {
            P("auto", "Auto", ManualRouting.AutoDns),
            P("cloudflare", "Cloudflare", "https://1.1.1.1/dns-query"),
            P("google", "Google", ManualRouting.AutoDns),
            P("quad9", "Quad9", "https://9.9.9.9/dns-query"),
            // Plain pairs, reached through the tunnel: AdGuard
            // unfiltered DoH exists, but its hostname has no
            // hosts pin in DnsConfig, and an unpinned DoH host
            // would need resolution before the resolver road
            // stands. Dyn (Oracle recursive) and Verisign
            // publish no DoH or DoT endpoint. The label stays
            // plain AdGuard, the servers are the unfiltered
            // pair, exactly as Android.
            P("adguard", "AdGuard", "94.140.14.140", "94.140.14.141"),
            P("verisign", "Verisign", "64.6.64.6", "64.6.65.6"),
            P("dyn", "Dyn", "216.146.35.35", "216.146.36.36"),
            P("custom", "Manual"),
        });

    /// <summary>Domestic presets in dropdown order: System,
    /// Electro, Radar Game, Shecan, Yandex, AliDNS, Manual.
    /// System is PattNG's "localhost", the machine resolver on
    /// the direct road.</summary>
    public static readonly IReadOnlyList<Preset> DomesticPresets =
        Array.AsReadOnly(new[]
        {
            P("system", "System", "localhost"),
            // Iranian domestic presets, plain DNS only: no
            // official DoH endpoint was found for any of the
            // three, so none is invented here. Electro pair
            // from Electro Team's own published post; Shecan
            // pair is dns.shecan.ir's own addresses; Radar
            // pair is private 10.202 space that only Iranian
            // networks route, dead outside them, which the UI
            // note and the test button say plainly.
            P("electro", "Electro", "78.157.42.100", "78.157.42.101"),
            P("radar", "Radar Game", "10.202.10.10", "10.202.10.11"),
            P("shecan", "Shecan", "178.22.122.100", "185.51.200.2"),
            // Yandex Basic (unfiltered), for Russian users:
            // DoH first, hosts-pinned in DnsConfig to the
            // plain pair behind it as fallback, same shape
            // as AliDNS.
            P("yandex", "Yandex",
                "https://common.dot.dns.yandex.net/dns-query",
                "77.88.8.8", "77.88.8.1"),
            // AliDNS: DoH first, DnsConfig's hosts map already
            // pins dns.alidns.com to 223.5.5.5 and 223.6.6.6,
            // so the DoH road needs no prior resolution, and
            // the plain pair stands behind it as fallback.
            P("alidns", "AliDNS",
                "https://dns.alidns.com/dns-query",
                "223.5.5.5", "223.6.6.6"),
            P("custom", "Manual"),
        });

    /// <summary>
    /// The remote DNS servers for a mode: auto and google are
    /// PattNG's default, cloudflare and quad9 their DoH
    /// endpoints, adguard, verisign and dyn plain pairs through
    /// the tunnel, manual (or the older custom spelling) the
    /// parsed custom list. An unknown mode, or a manual list
    /// with no valid server, falls back to auto, never to an
    /// empty resolver road. A manual list with some valid
    /// servers uses those; the refused ones are the UI's to
    /// show from ParseDns.
    /// </summary>
    public static IReadOnlyList<string> RemoteServers(
        string? mode, string? custom) =>
        (mode ?? "").Trim().ToLowerInvariant() switch
        {
            "cloudflare" => ServersOf(RemotePresets, "cloudflare"),
            "google" => ServersOf(RemotePresets, "google"),
            "quad9" => ServersOf(RemotePresets, "quad9"),
            "adguard" => ServersOf(RemotePresets, "adguard"),
            "verisign" => ServersOf(RemotePresets, "verisign"),
            "dyn" => ServersOf(RemotePresets, "dyn"),
            "custom" or "manual" => ParseDns(custom).Servers is { Count: > 0 } servers
                ? servers
                : ServersOf(RemotePresets, "auto"),
            _ => ServersOf(RemotePresets, "auto"),
        };

    /// <summary>
    /// Domestic DNS servers for a mode. System is PattNG's
    /// "localhost". Manual (or custom) is the parsed custom
    /// list; empty or unknown falls back to system, never to
    /// the remote road, so direct names can never silently
    /// resolve through the tunnel.
    /// </summary>
    public static IReadOnlyList<string> DomesticServers(
        string? mode, string? custom) =>
        (mode ?? "").Trim().ToLowerInvariant() switch
        {
            "alidns" => ServersOf(DomesticPresets, "alidns"),
            "electro" => ServersOf(DomesticPresets, "electro"),
            "radar" => ServersOf(DomesticPresets, "radar"),
            "shecan" => ServersOf(DomesticPresets, "shecan"),
            "yandex" => ServersOf(DomesticPresets, "yandex"),
            "custom" or "manual" => ParseDns(custom).Servers is { Count: > 0 } servers
                ? servers
                : ServersOf(DomesticPresets, "system"),
            _ => ServersOf(DomesticPresets, "system"),
        };

    private static IReadOnlyList<string> ServersOf(
        IReadOnlyList<Preset> presets, string id) =>
        presets.First(preset => preset.Id == id).Servers;

    /// <summary>
    /// Parse a custom DNS list, entries separated by lines or
    /// commas, # comment lines ignored. Accepted: a bare IPv4
    /// or IPv6 address (plain), an https:// DNS-over-HTTPS URL
    /// (DoH), tcp:// and quic:// servers (DoQ; PattNG's founded
    /// core shapes). Refused by name: tls:// (no such Xray DNS
    /// server shape, reason "unsupported"), the +local variants
    /// (they dial direct and leak resolution, reason "local"),
    /// a bare hostname or localhost (nothing here may resolve
    /// through the machine's own resolver as the remote road),
    /// userinfo, query and fragment. At most
    /// ManualRouting.MaxDnsServers unique servers; further
    /// valid entries are invalid "limit", never silently
    /// dropped. Refused entries keep their 1-based line.
    /// </summary>
    public static ManualRouting.DnsParsed ParseDns(string? text)
    {
        var servers = new List<string>();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var invalid = new List<ManualRouting.InvalidEntry>();
        var lines = (text ?? "").Split('\n');
        for (var index = 0; index < lines.Length; index++)
        {
            var line = lines[index].Trim();
            if (line.Length == 0 || line.StartsWith('#')) continue;
            foreach (var token in line.Split(','))
            {
                var entry = token.Trim();
                if (entry.Length == 0) continue;
                var normalized = NormalizeDnsServer(entry);
                if (normalized is null)
                {
                    invalid.Add(new ManualRouting.InvalidEntry(
                        index + 1, entry, DnsRefusalReason(entry)));
                }
                else if (seen.Contains(normalized))
                {
                    continue;
                }
                else if (servers.Count >= ManualRouting.MaxDnsServers)
                {
                    invalid.Add(new ManualRouting.InvalidEntry(
                        index + 1, entry, "limit"));
                }
                else
                {
                    seen.Add(normalized);
                    servers.Add(normalized);
                }
            }
        }
        return new ManualRouting.DnsParsed(
            Array.AsReadOnly(servers.ToArray()),
            Array.AsReadOnly(invalid.ToArray()));
    }

    private static string DnsRefusalReason(string entry)
    {
        var lower = entry.ToLowerInvariant();
        if (entry.Any(c => c > 127)) return "idn";
        if (lower.StartsWith("tls://", StringComparison.Ordinal))
            return "unsupported";
        if (lower.Contains("+local://", StringComparison.Ordinal))
            return "local";
        if (lower.Contains("://", StringComparison.Ordinal) &&
            !lower.StartsWith("https://", StringComparison.Ordinal) &&
            !lower.StartsWith("tcp://", StringComparison.Ordinal) &&
            !lower.StartsWith("quic://", StringComparison.Ordinal))
        {
            return "unsupported";
        }
        if (entry.Contains('%') && entry.Contains(':')) return "zone";
        return "dns";
    }

    private static string? NormalizeDnsServer(string entry)
    {
        if (entry.Any(c => c > 127 || char.IsWhiteSpace(c))) return null;
        if (entry.Contains('%')) return null;
        var lower = entry.ToLowerInvariant();
        var schemeEnd = lower.IndexOf("://", StringComparison.Ordinal);
        if (schemeEnd < 0)
        {
            // Bare address only. A CIDR is a range, not a server.
            if (entry.Contains('/')) return null;
            var bare = entry.StartsWith('[') && entry.EndsWith(']')
                ? entry[1..^1]
                : entry;
            if (ManualRouting.ParseIpv4(bare) is { } v4)
                return ManualRouting.FormatIpv4(v4);
            if (ManualRouting.ParseIpv6(bare) is { } groups)
            {
                return ManualRouting.IsIpv4Mapped(groups)
                    ? ManualRouting.FormatIpv4(
                        ((long)groups[6] << 16) | (uint)groups[7])
                    : ManualRouting.FormatIpv6(groups);
            }
            return null;
        }
        var scheme = lower[..schemeEnd];
        if (scheme is not ("https" or "tcp" or "quic")) return null;
        var rest = entry[(schemeEnd + 3)..];
        if (rest.Length == 0 || rest.Contains('@') ||
            rest.Contains('?') || rest.Contains('#'))
        {
            return null;
        }
        var path = "";
        var slash = rest.IndexOf('/');
        if (slash >= 0)
        {
            path = rest[slash..];
            rest = rest[..slash];
        }
        // Split host and port; a bracketed IPv6 host keeps its colons.
        string host;
        var portTail = "";
        if (rest.StartsWith('['))
        {
            var close = rest.IndexOf(']');
            if (close < 0) return null;
            host = rest[1..close];
            portTail = rest[(close + 1)..];
            if (ManualRouting.ParseIpv6(host) is not { } groups) return null;
            host = ManualRouting.IsIpv4Mapped(groups)
                ? ManualRouting.FormatIpv4(
                    ((long)groups[6] << 16) | (uint)groups[7])
                : $"[{ManualRouting.FormatIpv6(groups)}]";
        }
        else
        {
            var colon = rest.LastIndexOf(':');
            if (colon >= 0)
            {
                if (rest.IndexOf(':') != colon) return null;
                portTail = rest[colon..];
                host = rest[..colon];
            }
            else host = rest;
            if (ManualRouting.ParseIpv4(host) is { } v4)
            {
                host = ManualRouting.FormatIpv4(v4);
            }
            else
            {
                // A resolver hostname rides the hosts map or the
                // chain's own resolution; a single label or
                // localhost would name this machine itself.
                host = ManualRouting.NormalizeHost(host, requireDot: true)
                    ?? "";
                if (host.Length == 0) return null;
            }
        }
        if (portTail.Length > 0 && !ManualRouting.ValidPortTail(portTail))
            return null;
        // Canonical port spelling: :0443 and :443 are one
        // server and must dedupe as one.
        if (portTail.Length > 0)
            portTail = ":" + int.Parse(portTail[1..]).ToString();
        return scheme switch
        {
            "https" => path.Length > 0 &&
                    !path.All(c => char.IsLetterOrDigit(c) ||
                        c is '/' or '.' or '_' or '~' or '-')
                ? null
                : $"https://{host}{portTail}" +
                    (path.Length == 0 || path == "/" ? "/dns-query" : path),
            "tcp" => path.Length == 0 || path == "/"
                ? $"tcp://{host}{portTail}" : null,
            _ => path.Length == 0 || path == "/"
                ? $"quic://{host}{portTail}" : null,
        };
    }
}
