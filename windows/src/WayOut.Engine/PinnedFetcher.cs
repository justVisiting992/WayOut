// SPDX-License-Identifier: AGPL-3.0-only
// Subscription and list fetch with the DNS answer pinned, copied
// from Android Subscriptions.fetchDirect and fetchWithRedirects.
//
// The residual this closes: the old Windows road resolved the
// host, screened the answer for private ranges, then handed the
// URL to HttpClient, which resolved a second time. A rebinding
// name could answer public for the check and private for the
// dial, and the fetch landed on the user's own network. Here the
// host resolves once per hop, every answer is screened, and the
// connection dials only those screened addresses through
// SocketsHttpHandler.ConnectCallback. The request URI still names
// the original host, so the handler derives TLS SNI and
// certificate hostname validation from it, never from the pinned
// address; the callback supplies transport only.
//
// Android rulings copied whole:
// - A private literal or local name the user pasted themselves
//   stands (LAN panels work), redirects included.
// - A public name resolving to any private, loopback, link-local
//   or reserved address is refused whole, every hop.
// - A public link may not redirect into a private host under any
//   spelling: inet_aton forms, expanded IPv6, IPv4-mapped, NAT64
//   and 6to4 embeddings are all read as the address they spell.
// - Manual redirects, at most five; HTTPS never downgrades to
//   HTTP; embedded basic auth rides same-origin hops only and is
//   dropped, not leaked, on a cross-origin redirect.
// - One deadline bounds the whole road, redirects included.
//
// The tunnel road (SocksPort set) cannot pin: resolution happens
// at the exit by design, and resolving locally would leak the
// name beside the tunnel. It keeps the redirect-into-private
// literal guard, which is exactly the Android tunnel shape; a
// public name rebinding at the exit reaches the exit's network,
// never the user's LAN, and the chain routing guard owns that
// side. Direct always refuses the system proxy, which would
// re-resolve the name outside the pin.
using System.Net;
using System.Net.Http.Headers;
using System.Net.Sockets;
using System.Text;

namespace WayOut.Engine;

public sealed class PinnedFetchOptions
{
    public int MaxRedirects { get; init; } = 5;
    public long MaxBodyBytes { get; init; } = 16L * 1024 * 1024;
    /// <summary>Whole-road deadline, redirects included. Null
    /// leaves bounding to the caller's token.</summary>
    public TimeSpan? Timeout { get; init; }
    public string? UserAgent { get; init; }
    /// <summary>Loopback SOCKS port for the tunnel road; null is
    /// the direct pinned road.</summary>
    public int? SocksPort { get; init; }
    /// <summary>Asked before resolving and again before dialing
    /// every hop, so the caller can re-prove its road still
    /// stands (engine off for direct, tunnel up for SOCKS).
    /// False refuses the hop.</summary>
    public Func<Uri, CancellationToken, Task<bool>>? BeforeHop
    {
        get;
        init;
    }

    // Test seams: the resolver and the dialer, so rebinding is
    // proven without a live DNS or a public dial.
    internal Func<string, CancellationToken, Task<IPAddress[]>>?
        Resolver { get; init; }
    internal Func<IReadOnlyList<IPAddress>, int, CancellationToken,
        Task<Stream>>? Connector { get; init; }
}

public sealed record PinnedFetchResult(
    int StatusCode,
    IReadOnlyDictionary<string, string> Headers,
    byte[] Body,
    Uri FinalUri)
{
    public string BodyText => Encoding.UTF8.GetString(Body);

    // Host, status and size only: the final URI can carry a
    // subscription token and the body whole configs.
    public override string ToString() =>
        $"PinnedFetchResult({FinalUri.Host}, HTTP {StatusCode}, " +
        $"{Body.Length} bytes)";
}

public static class PinnedFetcher
{
    private static readonly int[] RedirectStatuses =
        { 301, 302, 303, 307, 308 };

    /// <summary>Fetch one URL under the discipline above. Null on
    /// refusal, non-success status, oversize body or network
    /// failure. Cancellation, the caller's or the road deadline,
    /// throws OperationCanceledException so callers can tell a
    /// timeout from a refusal, the ListBootstrap shape.</summary>
    public static async Task<PinnedFetchResult?> FetchAsync(
        string url, PinnedFetchOptions options,
        CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(options);
        if (options.MaxRedirects is < 0 or > 20)
            throw new ArgumentOutOfRangeException(
                nameof(options), "redirect cap out of range");
        if (options.MaxBodyBytes <= 0)
            throw new ArgumentOutOfRangeException(
                nameof(options), "body cap must be positive");
        if (options.Timeout is { } bound && bound <= TimeSpan.Zero)
            throw new ArgumentOutOfRangeException(
                nameof(options), "timeout must be positive");
        if (options.SocksPort is < 1 or > 65535)
            throw new ArgumentOutOfRangeException(
                nameof(options), "SOCKS port out of range");
        if (!Uri.TryCreate(url, UriKind.Absolute, out var original) ||
            !IsHttp(original) || original.Host.Length == 0)
            return null;
        // The one private allowance: the host the user entered.
        var allowPrivate = IsPrivateHost(original.Host);

        using var deadline = CancellationTokenSource
            .CreateLinkedTokenSource(ct);
        if (options.Timeout is { } timeout)
            deadline.CancelAfter(timeout);
        var token = deadline.Token;

        var current = original;
        for (var redirect = 0; ; redirect++)
        {
            if (!IsHttp(current) || current.Host.Length == 0)
                return null;
            if (!allowPrivate && IsPrivateHost(current.Host))
                return null;
            if (!await RoadStandsAsync(options, current, token)
                    .ConfigureAwait(false))
                return null;

            IReadOnlyList<IPAddress>? pinned = null;
            if (options.SocksPort is null)
            {
                pinned = await ResolvePinnedAsync(
                        current, allowPrivate, options, token)
                    .ConfigureAwait(false);
                if (pinned is null) return null;
                // Re-ask after resolving, before dialing: a
                // connect starting mid-fetch stops this road
                // instead of leaking beside the live engine.
                if (!await RoadStandsAsync(options, current, token)
                        .ConfigureAwait(false))
                    return null;
            }

            using var handler = new SocketsHttpHandler
            {
                AllowAutoRedirect = false,
                UseProxy = options.SocksPort is not null,
                AutomaticDecompression =
                    DecompressionMethods.GZip |
                    DecompressionMethods.Deflate,
            };
            if (options.SocksPort is { } socksPort)
            {
                handler.Proxy = new WebProxy(
                    $"socks5://{EngineConstants.Loopback}:{socksPort}");
            }
            else
            {
                var addresses = pinned!;
                var port = current.Port;
                handler.ConnectCallback = async (_, connectToken) =>
                    options.Connector is { } connector
                        ? await connector(addresses, port,
                                connectToken).ConfigureAwait(false)
                        : await DialPinnedAsync(addresses, port,
                                connectToken).ConfigureAwait(false);
            }
            using var client = new HttpClient(handler)
                { Timeout = Timeout.InfiniteTimeSpan };
            using var request = new HttpRequestMessage(
                HttpMethod.Get, current);
            if (options.UserAgent is { Length: > 0 } agent)
                request.Headers.UserAgent.ParseAdd(agent);
            request.Headers.ConnectionClose = true;
            if (AuthHeader(current, original) is { } auth)
                request.Headers.Authorization = auth;

            HttpResponseMessage response;
            try
            {
                response = await client.SendAsync(request,
                    HttpCompletionOption.ResponseHeadersRead, token)
                    .ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                throw;
            }
            catch (Exception ex) when (
                ex is HttpRequestException or IOException or
                    SocketException)
            {
                return null;
            }
            using (response)
            {
                if (RedirectStatuses.Contains(
                        (int)response.StatusCode) &&
                    response.Headers.Location is { } location)
                {
                    if (redirect >= options.MaxRedirects)
                        return null;
                    var next = new Uri(current, location);
                    if (RedirectRefused(current, next, allowPrivate))
                        return null;
                    current = next;
                    continue;
                }
                if (!response.IsSuccessStatusCode) return null;
                var headers = new Dictionary<string, string>(
                    StringComparer.OrdinalIgnoreCase);
                foreach (var header in response.Headers)
                    headers[header.Key] =
                        string.Join(", ", header.Value);
                foreach (var header in response.Content.Headers)
                    headers[header.Key] =
                        string.Join(", ", header.Value);
                var body = await ReadCappedAsync(
                        response.Content, options.MaxBodyBytes, token)
                    .ConfigureAwait(false);
                if (body is null) return null;
                return new PinnedFetchResult(
                    (int)response.StatusCode, headers, body, current);
            }
        }
    }

    private static bool IsHttp(Uri uri) =>
        uri.Scheme is "http" or "https";

    /// <summary>One redirect hop judged before it is followed:
    /// non-HTTP targets, HTTPS downgrades and, unless the user
    /// entered a private host, private targets are refused.</summary>
    internal static bool RedirectRefused(
        Uri current, Uri next, bool allowPrivate) =>
        !IsHttp(next) || next.Host.Length == 0 ||
        current.Scheme == "https" && next.Scheme != "https" ||
        !allowPrivate && IsPrivateHost(next.Host);

    private static async Task<bool> RoadStandsAsync(
        PinnedFetchOptions options, Uri uri, CancellationToken token)
    {
        token.ThrowIfCancellationRequested();
        return options.BeforeHop is null ||
               await options.BeforeHop(uri, token)
                   .ConfigureAwait(false);
    }

    /// <summary>Resolve once, screen every answer, return the
    /// addresses the dial may use. Null refuses the hop.</summary>
    private static async Task<IReadOnlyList<IPAddress>?>
        ResolvePinnedAsync(
            Uri uri, bool allowPrivate,
            PinnedFetchOptions options, CancellationToken token)
    {
        var host = uri.Host;
        IPAddress[] addresses;
        if (TryLiteralAddress(host, out var literal))
        {
            addresses = new[] { literal };
        }
        else
        {
            try
            {
                addresses = options.Resolver is { } resolver
                    ? await resolver(host, token)
                        .ConfigureAwait(false)
                    : await Dns.GetHostAddressesAsync(host, token)
                        .ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                throw;
            }
            catch (Exception ex) when (
                ex is SocketException or ArgumentException)
            {
                return null;
            }
        }
        if (addresses.Length == 0) return null;
        if (!allowPrivate && addresses.Any(IsPrivateAddress))
            return null;
        // Android dials at most four answers; screening above
        // still covered every answer, capped or not.
        return addresses.Take(4)
            .Select(address => address.IsIPv4MappedToIPv6
                ? address.MapToIPv4()
                : address)
            .ToArray();
    }

    private static async Task<Stream> DialPinnedAsync(
        IReadOnlyList<IPAddress> addresses, int port,
        CancellationToken token)
    {
        Exception? last = null;
        for (var i = 0; i < addresses.Count; i++)
        {
            token.ThrowIfCancellationRequested();
            var socket = new Socket(
                addresses[i].AddressFamily, SocketType.Stream,
                ProtocolType.Tcp)
            {
                NoDelay = true,
            };
            try
            {
                // A dead first answer must not eat the whole
                // road deadline while a live second waits.
                using var attempt = CancellationTokenSource
                    .CreateLinkedTokenSource(token);
                if (i < addresses.Count - 1)
                    attempt.CancelAfter(TimeSpan.FromSeconds(5));
                await socket.ConnectAsync(
                        new IPEndPoint(addresses[i], port),
                        attempt.Token)
                    .ConfigureAwait(false);
                return new NetworkStream(socket, ownsSocket: true);
            }
            catch (OperationCanceledException)
                when (token.IsCancellationRequested)
            {
                socket.Dispose();
                throw;
            }
            catch (Exception ex) when (
                ex is SocketException or OperationCanceledException)
            {
                socket.Dispose();
                last = ex;
            }
        }
        throw last ?? new SocketException(
            (int)SocketError.HostUnreachable);
    }

    private static async Task<byte[]?> ReadCappedAsync(
        HttpContent content, long cap, CancellationToken token)
    {
        if (content.Headers.ContentLength is { } length &&
            length > cap)
            return null;
        try
        {
            await using var stream = await content
                .ReadAsStreamAsync(token).ConfigureAwait(false);
            using var memory = new MemoryStream();
            var buffer = new byte[64 * 1024];
            int read;
            while ((read = await stream.ReadAsync(buffer, token)
                       .ConfigureAwait(false)) > 0)
            {
                memory.Write(buffer, 0, read);
                if (memory.Length > cap) return null;
            }
            return memory.ToArray();
        }
        catch (OperationCanceledException)
        {
            throw;
        }
        catch (Exception ex) when (
            ex is HttpRequestException or IOException)
        {
            return null;
        }
    }

    // Android fetchOnce: auth from this hop's userinfo, else the
    // original's, and only while the hop is same-origin with the
    // original. Cross-origin hops drop it and proceed.
    private static AuthenticationHeaderValue? AuthHeader(
        Uri current, Uri original)
    {
        var sameOrigin = current.Scheme == original.Scheme &&
            string.Equals(current.Host, original.Host,
                StringComparison.OrdinalIgnoreCase) &&
            current.Port == original.Port;
        if (!sameOrigin) return null;
        var userInfo = current.UserInfo.Length > 0
            ? current.UserInfo
            : original.UserInfo;
        if (userInfo.Length == 0) return null;
        var colon = userInfo.IndexOf(':');
        var user = Uri.UnescapeDataString(
            colon >= 0 ? userInfo[..colon] : userInfo);
        var pass = Uri.UnescapeDataString(
            colon >= 0 ? userInfo[(colon + 1)..] : "");
        return new AuthenticationHeaderValue("Basic",
            Convert.ToBase64String(
                Encoding.UTF8.GetBytes($"{user}:{pass}")));
    }

    // ---- private classification, Android Subscriptions copied ----

    /// <summary>Loopback, private, link-local and local-name
    /// hosts, every literal form a resolver might reinterpret:
    /// inet_aton forms (2130706433, 0x7f000001, 0177.0.0.1,
    /// 127.1), expanded IPv6, hex IPv4-mapped, NAT64 and 6to4
    /// embeddings of a private IPv4.</summary>
    public static bool IsPrivateHost(string host)
    {
        var h = host.ToLowerInvariant().TrimEnd('.')
            .Trim('[', ']');
        if (h.Length == 0) return true;
        // A single-label name is a LAN name by shape: private
        // for redirect purposes, allowed when the user pasted it.
        if (!h.Contains('.') && !h.Contains(':') &&
            ParseInetAton(h) is null)
            return true;
        if (h == "localhost" ||
            h.EndsWith(".localhost", StringComparison.Ordinal) ||
            h.EndsWith(".local", StringComparison.Ordinal) ||
            h.EndsWith(".internal", StringComparison.Ordinal) ||
            h.EndsWith(".home.arpa", StringComparison.Ordinal) ||
            h.EndsWith(".lan", StringComparison.Ordinal) ||
            h.EndsWith(".intranet", StringComparison.Ordinal) ||
            h.EndsWith(".corp", StringComparison.Ordinal))
            return true;
        if (h.Contains(':'))
        {
            var groups = ParseIpv6Groups(h);
            return groups is null || IsPrivateIpv6Groups(groups);
        }
        if (ParseInetAton(h) is { } v4)
            return IsPrivateIpv4(v4);
        // A bare numeric or hex label that did not parse as an
        // address is refused as private: some resolver down the
        // road may still read it as one.
        if (h.All(c => char.IsDigit(c) || c == '.') ||
            h.StartsWith("0x", StringComparison.Ordinal) &&
            h[2..].All(c => c is >= '0' and <= '9' or
                >= 'a' and <= 'f'))
            return true;
        return false;
    }

    public static bool IsPrivateAddress(IPAddress address)
    {
        if (IPAddress.IsLoopback(address) ||
            address.Equals(IPAddress.Any) ||
            address.Equals(IPAddress.IPv6Any) ||
            address.IsIPv6LinkLocal || address.IsIPv6SiteLocal ||
            address.IsIPv6Multicast)
            return true;
        var bytes = address.GetAddressBytes();
        if (bytes.Length == 4)
        {
            uint v = 0;
            foreach (var b in bytes) v = (v << 8) | b;
            return IsPrivateIpv4(v);
        }
        if (bytes.Length == 16)
        {
            var groups = new int[8];
            for (var i = 0; i < 8; i++)
                groups[i] = (bytes[i * 2] << 8) | bytes[i * 2 + 1];
            return IsPrivateIpv6Groups(groups);
        }
        return true;
    }

    private static bool IsPrivateIpv4(uint v)
    {
        var a = v >> 24;
        var b = (v >> 16) & 0xFF;
        var c = (v >> 8) & 0xFF;
        return a == 0 || a == 10 || a == 127 || a >= 224 ||
               a == 172 && b is >= 16 and <= 31 ||
               a == 192 && b == 168 ||
               a == 169 && b == 254 ||
               a == 100 && b is >= 64 and <= 127 ||
               a == 192 && b == 0 ||
               a == 198 && b is 18 or 19 ||
               a == 198 && b == 51 && c == 100 ||
               a == 203 && b == 0 && c == 113;
    }

    private static bool IsPrivateIpv6Groups(int[] g)
    {
        if (g.All(x => x == 0)) return true;
        if (g[7] == 1 && g.Take(7).All(x => x == 0)) return true;
        if (g[0] is >= 0xFE80 and <= 0xFEBF ||
            g[0] is >= 0xFC00 and <= 0xFDFF ||
            g[0] is >= 0xFF00 and <= 0xFFFF)
            return true;
        if (g[0] == 0x2001 && g[1] == 0x0DB8) return true;
        // IPv4-mapped and IPv4-compatible embeddings.
        if (g.Take(5).All(x => x == 0) && g[5] is 0xFFFF or 0)
            return IsPrivateIpv4(
                (uint)((g[6] << 16) | g[7]));
        // NAT64 well-known 64:ff9b::/96 embeds the IPv4 in the
        // last two groups. Local-use 64:ff9b:1::/48 embeds it
        // at bits 48 to 79, groups 3 and 4, RFC 6052; reading
        // the tail there lets a private embedding pose public
        // behind a public-looking suffix.
        if (g[0] == 0x0064 && g[1] == 0xFF9B &&
            g[2] == 0 && g[3] == 0 && g[4] == 0 && g[5] == 0)
            return IsPrivateIpv4(
                (uint)((g[6] << 16) | g[7]));
        if (g[0] == 0x0064 && g[1] == 0xFF9B && g[2] == 0x0001)
            return IsPrivateIpv4(
                (uint)((g[3] << 16) | g[4]));
        // 6to4 embeds the IPv4 in groups 1 and 2.
        if (g[0] == 0x2002)
            return IsPrivateIpv4(
                (uint)((g[1] << 16) | g[2]));
        return false;
    }

    /// <summary>Literal host to the address it spells, inet_aton
    /// and IPv6 forms included, so a literal never reaches DNS
    /// to be reinterpreted there.</summary>
    private static bool TryLiteralAddress(
        string host, out IPAddress address)
    {
        address = IPAddress.None;
        var h = host.Trim('[', ']');
        if (h.Contains(':'))
        {
            var groups = ParseIpv6Groups(
                h.ToLowerInvariant());
            if (groups is null)
            {
                // Scoped link-local and other spellings the
                // group parser refuses: the platform parser is
                // the last word, and screening still applies.
                return IPAddress.TryParse(h, out address!);
            }
            var bytes = new byte[16];
            for (var i = 0; i < 8; i++)
            {
                bytes[i * 2] = (byte)(groups[i] >> 8);
                bytes[i * 2 + 1] = (byte)groups[i];
            }
            address = new IPAddress(bytes);
            return true;
        }
        if (ParseInetAton(h) is { } v4)
        {
            address = new IPAddress(new[]
            {
                (byte)(v4 >> 24), (byte)(v4 >> 16),
                (byte)(v4 >> 8), (byte)v4,
            });
            return true;
        }
        return false;
    }

    /// <summary>inet_aton grammar: 1 to 4 parts, each decimal,
    /// octal or hex, the last part spanning the rest.</summary>
    internal static uint? ParseInetAton(string host)
    {
        if (host.Length == 0) return null;
        var parts = host.Split('.');
        if (parts.Length > 4) return null;
        var values = new ulong[parts.Length];
        for (var i = 0; i < parts.Length; i++)
        {
            var part = parts[i];
            if (part.Length == 0 ||
                !part.All(c => char.IsAsciiLetterOrDigit(c)))
                return null;
            ulong value;
            try
            {
                if (part.StartsWith("0x",
                        StringComparison.OrdinalIgnoreCase))
                {
                    if (part.Length == 2) return null;
                    value = Convert.ToUInt64(part[2..], 16);
                }
                else if (part.Length > 1 && part[0] == '0')
                {
                    value = Convert.ToUInt64(part, 8);
                }
                else
                {
                    if (!part.All(char.IsDigit)) return null;
                    value = Convert.ToUInt64(part, 10);
                }
            }
            catch (Exception ex) when (
                ex is FormatException or OverflowException)
            {
                return null;
            }
            values[i] = value;
        }
        for (var i = 0; i < values.Length - 1; i++)
            if (values[i] > 0xFF) return null;
        var lastBits = (4 - (values.Length - 1)) * 8;
        if (values[^1] >= 1UL << lastBits) return null;
        var result = (uint)values[^1];
        for (var i = 0; i < values.Length - 1; i++)
            result |= (uint)values[i] << (24 - i * 8);
        return result;
    }

    /// <summary>Eight 16-bit groups, :: expansion and an embedded
    /// inet_aton tail included.</summary>
    internal static int[]? ParseIpv6Groups(string host)
    {
        var text = host;
        int[]? tailGroups = null;
        if (text.Contains('.'))
        {
            var cut = text.LastIndexOf(':');
            if (cut < 0) return null;
            if (ParseInetAton(text[(cut + 1)..]) is not { } v4)
                return null;
            tailGroups = new[]
            {
                (int)(v4 >> 16), (int)(v4 & 0xFFFF),
            };
            text = text[..cut];
            if (text.EndsWith(':')) text += ":";
        }
        var tail = tailGroups ?? Array.Empty<int>();
        var doubleAt = text.IndexOf("::", StringComparison.Ordinal);
        if (doubleAt < 0)
        {
            var groups = Side(text);
            if (groups is null || groups.Length + tail.Length != 8)
                return null;
            return groups.Concat(tail).ToArray();
        }
        if (text.IndexOf("::", doubleAt + 2,
                StringComparison.Ordinal) >= 0)
            return null;
        var left = Side(text[..doubleAt]);
        var right = Side(text[(doubleAt + 2)..]);
        if (left is null || right is null) return null;
        var missing = 8 - left.Length - right.Length - tail.Length;
        if (missing < 1) return null;
        return left.Concat(new int[missing]).Concat(right)
            .Concat(tail).ToArray();

        static int[]? Side(string part)
        {
            if (part.Length == 0) return Array.Empty<int>();
            var pieces = part.Split(':');
            var output = new int[pieces.Length];
            for (var i = 0; i < pieces.Length; i++)
            {
                if (pieces[i].Length is 0 or > 4 ||
                    !pieces[i].All(c => c is >= '0' and <= '9' or
                        >= 'a' and <= 'f' or >= 'A' and <= 'F'))
                    return null;
                try
                {
                    output[i] = Convert.ToInt32(pieces[i], 16);
                }
                catch (FormatException)
                {
                    return null;
                }
            }
            return output;
        }
    }
}
