// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
// Android DnsTest.kt ported as pure transport logic: packet
// build and parse, road planning, dial-form decisions, SOCKS
// framing, timeout arithmetic. No sockets here; the caller
// owns the actual dial and must follow the plan this file
// returns, because the plan is where the leak rules live.
//
// Roads, and why each is leak-safe, Android exact:
// - Remote servers are reached only through the serving
//   core's loopback SOCKS inbound, the same road remote
//   resolution rides in the serving config. The caller
//   refuses while not connected, so a remote test can never
//   dial a resolver direct beside a dead tunnel. Plain and
//   tcp:// servers on port 53 meet the core's port-53
//   hijack there, so that leg proves the resolution road,
//   not the named server in isolation; DoH legs chain to
//   the named endpoint itself.
// - Domestic servers are dialed direct from this app's own
//   process on the direct road. System localhost resolves
//   through the computer resolver by the caller's system
//   road, never through a cached lookup here.
// - A hostname is never resolved before the dial. Remote
//   hostnames ride the SOCKS domain form, so resolution
//   happens beyond the SOCKS, inside the chain. Domestic
//   hostnames dial only a pinned literal from the hosts map
//   below, with the original name kept for SNI and the Host
//   header; an unpinned domestic hostname is refused, never
//   handed to the computer resolver, which would leak the
//   resolver name and prove the wrong road.
// - quic:// has no test transport here and reports
//   unsupported instead of pretending: cannot test this
//   kind here.
//
// Nothing here logs: the queried name is a fixed public
// name, results carry only ok, latency and answer count,
// and server addresses never leave the caller's UI.
using System.Security.Cryptography;
using System.Text;

namespace WayOut.Engine;

public static class DnsTestParity
{
    public const string TestName = "example.com";
    public const int TimeoutMs = 5_000;
    public static readonly TimeSpan Timeout =
        TimeSpan.FromMilliseconds(TimeoutMs);

    /// <summary>One leg outcome. Unsupported is the quic://
    /// and untestable-shape answer, never a failure dressed
    /// as no answer.</summary>
    public sealed record Result(
        bool Ok, long LatencyMs, int Answers,
        bool Unsupported = false);

    public enum Leg
    {
        Remote,
        Domestic,
    }

    public enum Road
    {
        Udp,
        Tcp,
        Doh,
        SystemResolver,
        Unsupported,
    }

    /// <summary>
    /// The planned test for one server string. Host is the
    /// literal or hostname as entered, Port the dial port,
    /// Path the DoH path. NeedsConnected gates the remote
    /// leg: the caller reads connect first instead of
    /// testing beside a dead tunnel.
    /// </summary>
    public sealed record Plan(
        Road Road, string Host, int Port, string Path,
        bool NeedsConnected);

    private static Plan UnsupportedPlan(bool needsConnected) =>
        new(Road.Unsupported, "", 0, "", needsConnected);

    /// <summary>
    /// Plan one server for one leg. Accepted shapes are the
    /// normalized preset and manual shapes DnsPresets
    /// produces, plus localhost for the domestic system
    /// road. Everything else, quic:// included, plans
    /// Unsupported. A bare hostname plans Unsupported: plain
    /// DNS servers are literals only, and resolving a name
    /// here would leak it before the test starts.
    /// </summary>
    public static Plan PlanFor(string? server, Leg leg)
    {
        var needsConnected = leg == Leg.Remote;
        var text = (server ?? "").Trim();
        if (text.Length == 0 || text.Any(c => c > 127 ||
                char.IsWhiteSpace(c)) || text.Contains('%'))
            return UnsupportedPlan(needsConnected);
        var lower = text.ToLowerInvariant();
        if (lower == "localhost")
        {
            return leg == Leg.Domestic
                ? new Plan(Road.SystemResolver, "localhost", 0, "",
                    NeedsConnected: false)
                : UnsupportedPlan(needsConnected);
        }
        var schemeEnd = lower.IndexOf("://", StringComparison.Ordinal);
        if (schemeEnd < 0)
        {
            // Plain server: a literal address on port 53.
            var bare = text.StartsWith('[') && text.EndsWith(']')
                ? text[1..^1]
                : text;
            return IsLiteral(bare)
                ? new Plan(Road.Udp, bare, 53, "", needsConnected)
                : UnsupportedPlan(needsConnected);
        }
        var scheme = lower[..schemeEnd];
        var rest = text[(schemeEnd + 3)..];
        if (rest.Length == 0 || rest.Contains('@') ||
            rest.Contains('?') || rest.Contains('#'))
            return UnsupportedPlan(needsConnected);
        var path = "";
        var slash = rest.IndexOf('/');
        if (slash >= 0)
        {
            path = rest[slash..];
            rest = rest[..slash];
        }
        if (!SplitAuthority(rest, scheme == "https" ? 443 : 53,
                out var host, out var port))
            return UnsupportedPlan(needsConnected);
        return scheme switch
        {
            "https" => new Plan(Road.Doh, host, port,
                path.Length == 0 || path == "/" ? "/dns-query" : path,
                needsConnected),
            "tcp" => path.Length == 0 || path == "/"
                ? new Plan(Road.Tcp, host, port, "", needsConnected)
                : UnsupportedPlan(needsConnected),
            // quic:// cannot test here, and tls:// and the
            // +local variants are not founded server shapes.
            _ => UnsupportedPlan(needsConnected),
        };
    }

    private static bool SplitAuthority(
        string authority, int defaultPort,
        out string host, out int port)
    {
        host = "";
        port = defaultPort;
        if (authority.Length == 0) return false;
        string tail;
        if (authority.StartsWith('['))
        {
            var close = authority.IndexOf(']');
            if (close < 0) return false;
            host = authority[1..close];
            tail = authority[(close + 1)..];
            if (ManualRouting.ParseIpv6(host) is null) return false;
        }
        else
        {
            var colon = authority.LastIndexOf(':');
            if (colon >= 0)
            {
                if (authority.IndexOf(':') != colon) return false;
                tail = authority[colon..];
                host = authority[..colon];
            }
            else
            {
                tail = "";
                host = authority;
            }
            if (!IsLiteral(host) &&
                ManualRouting.NormalizeHost(host, requireDot: true)
                    is null)
                return false;
            host = host.ToLowerInvariant();
        }
        if (tail.Length == 0) return true;
        if (!ManualRouting.ValidPortTail(tail)) return false;
        port = int.Parse(tail[1..]);
        return true;
    }

    /// <summary>True for an IPv4 or IPv6 literal. The check
    /// itself never resolves: a hostname is false here even
    /// when the computer resolver could answer it.</summary>
    public static bool IsLiteral(string? host)
    {
        if (string.IsNullOrEmpty(host)) return false;
        var bare = host.StartsWith('[') && host.EndsWith(']')
            ? host[1..^1]
            : host;
        return ManualRouting.ParseIpv4(bare) is not null ||
            ManualRouting.ParseIpv6(bare) is not null;
    }

    // Pinned DoH hosts, mirroring DnsConfig hosts and Android
    // DnsTest, so a direct test never asks the computer
    // resolver for the resolver.
    private static readonly IReadOnlyDictionary<string, string>
        PinnedHosts = new Dictionary<string, string>(
            StringComparer.Ordinal)
        {
            ["dns.alidns.com"] = "223.5.5.5",
            ["common.dot.dns.yandex.net"] = "77.88.8.8",
            ["dns.google"] = "8.8.8.8",
            ["dns.cloudflare.com"] = "162.159.61.8",
            ["one.one.one.one"] = "1.1.1.1",
            ["dns.quad9.net"] = "9.9.9.9",
        };

    public enum DialForm
    {
        /// <summary>Remote hostname in SOCKS domain form:
        /// resolution happens beyond the SOCKS.</summary>
        SocksDomain,
        /// <summary>Remote literal in SOCKS address form.</summary>
        SocksLiteral,
        /// <summary>Domestic literal dialed direct.</summary>
        DirectLiteral,
        /// <summary>Domestic hostname dialed at its pinned
        /// literal; SNI and Host keep the original name.</summary>
        DirectPinned,
        /// <summary>Domestic hostname with no pin: refuse.
        /// Dialing it would need a computer-resolver lookup
        /// before the test, leaking the resolver name.</summary>
        RefuseUnpinnedHostname,
        Unsupported,
    }

    /// <summary>The dial decision for a plan: the form, the
    /// address or name to hand the socket or the SOCKS, and
    /// the name to keep for SNI and Host. No decision here
    /// ever names a lookup.</summary>
    public sealed record DialDecision(
        DialForm Form, string DialHost, string ServerName);

    public static DialDecision DecideDial(Plan plan, Leg leg)
    {
        ArgumentNullException.ThrowIfNull(plan);
        if (plan.Road is Road.Unsupported or Road.SystemResolver)
            return new DialDecision(
                DialForm.Unsupported, "", plan.Host);
        if (IsLiteral(plan.Host))
        {
            return leg == Leg.Remote
                ? new DialDecision(
                    DialForm.SocksLiteral, plan.Host, plan.Host)
                : new DialDecision(
                    DialForm.DirectLiteral, plan.Host, plan.Host);
        }
        if (leg == Leg.Remote)
        {
            // Domain form: the name crosses the SOCKS as a
            // name and resolves inside the chain. Resolving
            // it here first is the leak Android fixed.
            return new DialDecision(
                DialForm.SocksDomain, plan.Host, plan.Host);
        }
        return PinnedHosts.TryGetValue(
                plan.Host.ToLowerInvariant(), out var pinned)
            ? new DialDecision(DialForm.DirectPinned, pinned, plan.Host)
            : new DialDecision(
                DialForm.RefuseUnpinnedHostname, "", plan.Host);
    }

    /// <summary>A fresh query id from the operating system
    /// random source, the SecureRandom road. A predictable id
    /// lets an off-path answer spoof the test.</summary>
    public static int NewQueryId() =>
        RandomNumberGenerator.GetInt32(0x10000);

    /// <summary>Seeded form for facts: the source must return
    /// a value in range, or the id is refused, never masked
    /// into a predictable corner.</summary>
    public static int NewQueryId(Func<int, int> nextBelow)
    {
        ArgumentNullException.ThrowIfNull(nextBelow);
        var id = nextBelow(0x10000);
        if (id is < 0 or >= 0x10000)
            throw new ArgumentOutOfRangeException(
                nameof(nextBelow), "query id source out of range");
        return id;
    }

    /// <summary>DNS wire query, A record, recursion desired.
    /// Pure. Labels are ASCII LDH, 1 to 63 each, the whole
    /// name at most 253; anything else is refused before a
    /// packet exists.</summary>
    public static byte[] BuildQuery(string name, int id)
    {
        ArgumentNullException.ThrowIfNull(name);
        var trimmed = name.TrimEnd('.');
        if (trimmed.Length is 0 or > 253)
            throw new ArgumentException("bad name", nameof(name));
        using var output = new MemoryStream();
        output.WriteByte((byte)(id >> 8));
        output.WriteByte((byte)id);
        output.WriteByte(0x01);
        output.WriteByte(0x00); // RD
        output.WriteByte(0);
        output.WriteByte(1); // QDCOUNT
        output.WriteByte(0);
        output.WriteByte(0);
        output.WriteByte(0);
        output.WriteByte(0);
        output.WriteByte(0);
        output.WriteByte(0);
        foreach (var label in trimmed.Split('.'))
        {
            if (label.Length is 0 or > 63 ||
                label[0] == '-' || label[^1] == '-' ||
                label.Any(c => !(char.IsAsciiLetterOrDigit(c) ||
                    c == '-')))
            {
                throw new ArgumentException(
                    "bad label", nameof(name));
            }
            output.WriteByte((byte)label.Length);
            output.Write(Encoding.ASCII.GetBytes(label));
        }
        output.WriteByte(0);
        output.WriteByte(0);
        output.WriteByte(1); // A
        output.WriteByte(0);
        output.WriteByte(1); // IN
        return output.ToArray();
    }

    /// <summary>
    /// Answer count when the packet is a matching NOERROR
    /// response to the test query, else -1. Pure. Rejects a
    /// wrong id, a non-response, an opcode, the truncated
    /// flag (a truncated answer proves nothing), an error
    /// rcode, a question that is not the test name A IN, and
    /// an answer count the packet bytes do not actually
    /// carry: a header claiming answers the body never
    /// delivered is not a proven answer.
    /// </summary>
    public static int ParseAnswers(byte[] bytes, int id) =>
        ParseAnswers(bytes, id, TestName);

    public static int ParseAnswers(
        byte[] bytes, int id, string expectedName)
    {
        ArgumentNullException.ThrowIfNull(bytes);
        if (bytes.Length < 12) return -1;
        int U16(int at) => (bytes[at] << 8) | bytes[at + 1];
        if (U16(0) != (id & 0xFFFF)) return -1;
        var flags = U16(2);
        if ((flags & 0x8000) == 0) return -1; // not a response
        if ((flags & 0x7800) != 0) return -1; // opcode
        if ((flags & 0x0200) != 0) return -1; // truncated
        if ((flags & 0x000F) != 0) return -1; // rcode
        if (U16(4) != 1) return -1; // exactly our one question
        var at = 12;
        if (!ReadName(bytes, ref at, out var question) ||
            !string.Equals(question, expectedName.TrimEnd('.'),
                StringComparison.OrdinalIgnoreCase))
            return -1;
        if (at + 4 > bytes.Length || U16(at) != 1 || U16(at + 2) != 1)
            return -1;
        at += 4;
        var answers = U16(6);
        for (var i = 0; i < answers; i++)
        {
            if (!SkipName(bytes, ref at)) return -1;
            if (at + 10 > bytes.Length) return -1;
            var rdLength = U16(at + 8);
            at += 10;
            if (at + rdLength > bytes.Length) return -1;
            at += rdLength;
        }
        return answers;
    }

    // A wire name at the cursor: labels, optionally ending
    // in a compression pointer. The cursor lands after the
    // name as stored, pointer included. Pointer targets are
    // bounds-checked and pointer loops refused by a jump cap.
    private static bool ReadName(
        byte[] bytes, ref int at, out string name)
    {
        name = "";
        var labels = new List<string>();
        var cursor = at;
        var jumped = false;
        for (var jumps = 0; jumps < 16; jumps++)
        {
            if (cursor >= bytes.Length) return false;
            var length = bytes[cursor];
            if (length == 0)
            {
                if (!jumped) at = cursor + 1;
                name = string.Join(".", labels);
                return true;
            }
            if ((length & 0xC0) == 0xC0)
            {
                if (cursor + 1 >= bytes.Length) return false;
                var target = ((length & 0x3F) << 8) | bytes[cursor + 1];
                if (target >= bytes.Length) return false;
                if (!jumped) at = cursor + 2;
                jumped = true;
                cursor = target;
                continue;
            }
            if ((length & 0xC0) != 0) return false;
            if (cursor + 1 + length > bytes.Length) return false;
            labels.Add(Encoding.ASCII.GetString(
                bytes, cursor + 1, length));
            cursor += 1 + length;
        }
        return false;
    }

    private static bool SkipName(byte[] bytes, ref int at) =>
        ReadName(bytes, ref at, out _);

    /// <summary>DoH GET path with the query in the dns
    /// parameter, base64url without padding, binary kept
    /// binary.</summary>
    public static string DohRequestPath(string path, byte[] query)
    {
        ArgumentNullException.ThrowIfNull(path);
        ArgumentNullException.ThrowIfNull(query);
        var encoded = Convert.ToBase64String(query)
            .TrimEnd('=').Replace('+', '-').Replace('/', '_');
        var separator = path.Contains('?') ? "&" : "?";
        return path + separator + "dns=" + encoded;
    }

    /// <summary>TCP DNS framing: two length bytes, then the
    /// packet. A response length outside 12 to 65535 is
    /// refused before the body is read.</summary>
    public static byte[] TcpFrame(byte[] query)
    {
        ArgumentNullException.ThrowIfNull(query);
        if (query.Length is < 12 or > 65535)
            throw new ArgumentException(
                "dns packet length", nameof(query));
        var framed = new byte[query.Length + 2];
        framed[0] = (byte)(query.Length >> 8);
        framed[1] = (byte)query.Length;
        query.CopyTo(framed, 2);
        return framed;
    }

    public static bool TryTcpFrameLength(
        byte first, byte second, out int length)
    {
        length = (first << 8) | second;
        return length is >= 12 and <= 65535;
    }

    /// <summary>
    /// SOCKS5 CONNECT request for the remote leg. A literal
    /// rides address form; a hostname rides domain form and
    /// resolves beyond the SOCKS, never here. Refuses a
    /// non-ASCII or overlong name and a bad port before any
    /// byte is built.
    /// </summary>
    public static byte[] BuildSocksConnectRequest(string host, int port)
    {
        ArgumentNullException.ThrowIfNull(host);
        if (port is < 1 or > 65535)
            throw new ArgumentOutOfRangeException(nameof(port));
        using var output = new MemoryStream();
        output.WriteByte(5);
        output.WriteByte(1);
        output.WriteByte(0);
        if (LiteralBytes(host) is { } raw)
        {
            output.WriteByte((byte)(raw.Length == 4 ? 1 : 4));
            output.Write(raw);
        }
        else
        {
            if (host.Length is 0 or > 255 ||
                host.Any(c => c > 127) ||
                ManualRouting.NormalizeHost(host, requireDot: true)
                    is null)
            {
                throw new ArgumentException(
                    "bad socks host", nameof(host));
            }
            var name = Encoding.ASCII.GetBytes(host.ToLowerInvariant());
            output.WriteByte(3);
            output.WriteByte((byte)name.Length);
            output.Write(name);
        }
        output.WriteByte((byte)(port >> 8));
        output.WriteByte((byte)port);
        return output.ToArray();
    }

    /// <summary>SOCKS5 UDP packet to a literal server on the
    /// given port, RSV and FRAG zero. The target is a
    /// literal by construction: plain servers are literals,
    /// so no name crosses here either.</summary>
    public static byte[] BuildSocksUdpPacket(
        string literalHost, int port, byte[] query)
    {
        ArgumentNullException.ThrowIfNull(query);
        if (port is < 1 or > 65535)
            throw new ArgumentOutOfRangeException(nameof(port));
        var raw = LiteralBytes(literalHost) ??
            throw new ArgumentException(
                "udp target must be a literal", nameof(literalHost));
        using var output = new MemoryStream();
        output.WriteByte(0);
        output.WriteByte(0);
        output.WriteByte(0); // RSV, FRAG
        output.WriteByte((byte)(raw.Length == 4 ? 1 : 4));
        output.Write(raw);
        output.WriteByte((byte)(port >> 8));
        output.WriteByte((byte)port);
        output.Write(query);
        return output.ToArray();
    }

    /// <summary>
    /// Payload offset of a SOCKS5 UDP reply, or -1. RSV must
    /// be zero and FRAG must be zero: a fragmented reply is
    /// not one answer and is refused whole, never parsed as
    /// if the fragment were the packet. Address forms are
    /// bounds-checked against the received length.
    /// </summary>
    public static int SocksUdpPayloadOffset(byte[] reply, int length)
    {
        ArgumentNullException.ThrowIfNull(reply);
        if (length < 0 || length > reply.Length) return -1;
        if (length < 4) return -1;
        if (reply[0] != 0 || reply[1] != 0 || reply[2] != 0)
            return -1;
        var at = 3;
        at += reply[at] switch
        {
            1 => 1 + 4,
            4 => 1 + 16,
            3 => length > at + 1 ? 1 + 1 + reply[at + 1] : -1,
            _ => -1,
        };
        if (at < 0) return -1;
        at += 2; // port
        return length > at ? at : -1;
    }

    private static byte[]? LiteralBytes(string? host)
    {
        if (string.IsNullOrEmpty(host)) return null;
        var bare = host.StartsWith('[') && host.EndsWith(']')
            ? host[1..^1]
            : host;
        if (ManualRouting.ParseIpv4(bare) is { } v4)
        {
            return
            [
                (byte)(v4 >> 24), (byte)(v4 >> 16),
                (byte)(v4 >> 8), (byte)v4,
            ];
        }
        if (ManualRouting.ParseIpv6(bare) is { } groups)
        {
            if (ManualRouting.IsIpv4Mapped(groups))
            {
                var mapped = ((long)groups[6] << 16) | (uint)groups[7];
                return
                [
                    (byte)(mapped >> 24), (byte)(mapped >> 16),
                    (byte)(mapped >> 8), (byte)mapped,
                ];
            }
            var raw = new byte[16];
            for (var i = 0; i < 8; i++)
            {
                raw[i * 2] = (byte)(groups[i] >> 8);
                raw[i * 2 + 1] = (byte)groups[i];
            }
            return raw;
        }
        return null;
    }

    /// <summary>Time left of the one-leg budget after the
    /// elapsed road, never negative. Zero means the leg is
    /// out of time and the caller stops instead of starting
    /// another dial inside a dead budget.</summary>
    public static TimeSpan Remaining(TimeSpan elapsed) =>
        elapsed >= Timeout ? TimeSpan.Zero : Timeout - elapsed;

    public static bool IsTimedOut(TimeSpan elapsed) =>
        elapsed >= Timeout;

    /// <summary>Result from an answer count and a measured
    /// latency: ok only with at least one answer, latency
    /// at least one millisecond on a measured leg, a
    /// refused parse reads as zero answers, never -1.</summary>
    public static Result ResultFromAnswers(int answers, long latencyMs) =>
        new(answers > 0, Math.Max(1, latencyMs),
            Math.Max(0, answers));

    public static Result UnsupportedResult() => new(false, 0, 0, true);
}
