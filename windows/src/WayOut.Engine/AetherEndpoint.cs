// SPDX-License-Identifier: AGPL-3.0-only
// Port of Android AetherEndpoint.kt, itself copied from PattNG's
// dto/AetherEndpoint.kt. Canonical form is load-bearing: an IPv6
// gateway is stored and pinned as [host]:port, and the same gateway
// in two log spellings compares equal for the RX-gated winner
// attribution. IP literals only, never a hostname, so no DNS lookup
// and no resolver reinterpretation can enter a pinned gateway: IPv4
// octets reject leading zeros, IPv6 is expanded and re-rendered with
// the longest zero run compressed, an embedded IPv4 tail folds into
// hex groups, and the port is decimal 1..65535. Anything else is
// null, never a best-effort endpoint.
using System.Globalization;
using System.Text.RegularExpressions;

namespace WayOut.Engine;

public sealed partial record AetherEndpoint(string Host, int Port)
{
    public override string ToString() =>
        Host.Contains(':') ? $"[{Host}]:{Port}" : $"{Host}:{Port}";

    public static AetherEndpoint? Of(string? host, string? port)
    {
        var trimmed = host?.Trim().Trim('[', ']');
        var address = trimmed is null ? null : CanonicalAddress(trimmed);
        var number = Decimal(port?.Trim());
        return address is not null && number is >= 1 and <= 65535
            ? new AetherEndpoint(address, number.Value)
            : null;
    }

    public static AetherEndpoint? Parse(string? value)
    {
        var text = value?.Trim() ?? "";
        var separator = text.LastIndexOf(':');
        if (separator <= 0) return null;
        var host = text[..separator];
        if (host.Contains(':') &&
            !(host.StartsWith('[') && host.EndsWith(']')))
            return null;
        return Of(host, text[(separator + 1)..]);
    }

    /// <summary>Canonical endpoint string, or null when uncanonical.</summary>
    public static string? Canonical(string? value) => Parse(value)?.ToString();

    // Android AetherSupervisor gateway capture, copied: the two log
    // shapes that name the selected MASQUE gateway. The captured
    // word still passes Parse before it may pin or compare.
    [GeneratedRegex(@"(?:selected MASQUE gateway|using cloudflare edge) (\S+)")]
    private static partial Regex GatewayRegex();

    /// <summary>The gateway one Aether output line names, canonical, or null.</summary>
    public static string? FromLogLine(string line)
    {
        var match = GatewayRegex().Match(line);
        return match.Success ? Canonical(match.Groups[1].Value) : null;
    }

    private static string? CanonicalAddress(string address) =>
        address.Contains(':')
            ? Ipv6Groups(address) is { } groups ? FormatIpv6(groups) : null
            : Ipv4Octets(address) is { } octets
                ? string.Join(".", octets)
                : null;

    private static int? Decimal(string? text)
    {
        if (string.IsNullOrEmpty(text) || text.Length > 5) return null;
        var value = 0;
        foreach (var ch in text)
        {
            if (ch is < '0' or > '9') return null;
            value = value * 10 + (ch - '0');
        }
        return value;
    }

    private static int[]? Ipv4Octets(string address)
    {
        var parts = address.Split('.');
        if (parts.Length != 4) return null;
        var octets = new int[4];
        for (var i = 0; i < 4; i++)
        {
            var part = parts[i];
            if (part.Length is < 1 or > 3) return null;
            if (part.Length > 1 && part[0] == '0') return null;
            var value = Decimal(part);
            if (value is null or > 255) return null;
            octets[i] = value.Value;
        }
        return octets;
    }

    private static int[]? Ipv6Groups(string address)
    {
        var halves = address.Split("::", StringSplitOptions.None);
        if (halves.Length > 2) return null;
        var compressed = halves.Length == 2;
        var head = HexGroups(halves[0], allowIpv4: !compressed);
        if (head is null) return null;
        var tail = compressed
            ? HexGroups(halves[1], allowIpv4: true)
            : new List<int>();
        if (tail is null) return null;
        var missing = 8 - head.Count - tail.Count;
        if (compressed ? missing < 1 : missing != 0) return null;
        var groups = new List<int>(head);
        for (var i = 0; i < missing; i++) groups.Add(0);
        groups.AddRange(tail);
        return groups.ToArray();
    }

    private static List<int>? HexGroups(string section, bool allowIpv4)
    {
        if (section.Length == 0) return new List<int>();
        var pieces = section.Split(':');
        var groups = new List<int>();
        for (var index = 0; index < pieces.Length; index++)
        {
            var piece = pieces[index];
            if (allowIpv4 && index == pieces.Length - 1 &&
                piece.Contains('.'))
            {
                var octets = Ipv4Octets(piece);
                if (octets is null) return null;
                groups.Add(octets[0] << 8 | octets[1]);
                groups.Add(octets[2] << 8 | octets[3]);
                continue;
            }
            if (piece.Length is < 1 or > 4) return null;
            var value = 0;
            foreach (var ch in piece)
            {
                var digit = ch switch
                {
                    >= '0' and <= '9' => ch - '0',
                    >= 'a' and <= 'f' => ch - 'a' + 10,
                    >= 'A' and <= 'F' => ch - 'A' + 10,
                    _ => -1,
                };
                if (digit < 0) return null;
                value = value * 16 + digit;
            }
            groups.Add(value);
        }
        return groups;
    }

    private static string FormatIpv6(int[] groups)
    {
        var runStart = -1;
        var runLength = 1;
        var index = 0;
        while (index < groups.Length)
        {
            var start = index;
            while (index < groups.Length && groups[index] == 0) index++;
            if (index - start > runLength)
            {
                runStart = start;
                runLength = index - start;
            }
            index++;
        }
        var text = groups
            .Select(g => g.ToString("x", CultureInfo.InvariantCulture))
            .ToArray();
        if (runStart < 0) return string.Join(":", text);
        var head = string.Join(":", text[..runStart]);
        var tail = string.Join(":", text[(runStart + runLength)..]);
        return $"{head}::{tail}";
    }
}
