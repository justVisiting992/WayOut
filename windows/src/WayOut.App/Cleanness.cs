// SPDX-License-Identifier: AGPL-3.0-only
// Bettbox cleanness, copied from Android Cleanness.kt: one
// Scamalytics page fetch per exit IP through the caller-provided
// SOCKS port (the serving chain, never a direct socket and never
// the Aether entry alone, or the page would judge a different
// egress than the user sees), Bettbox's exact desktop Chrome user
// agent, regex parsing of the raw HTML, fraud score and risk word,
// datacenter / blacklist / proxy checks, Server implies Datacenter
// fix-up, home-broadband zero-score correction, level thresholds,
// info fields by exact row name, gradient green-amber-red stops.
// Cache is Bettbox's, as on Android: per IP, cache-first, failures
// never cached, 30-day TTL, 1024-entry FIFO, persisted beside the
// settings state, corrupt files backed up before any overwrite,
// saves atomic and batched. Concurrent callers for one IP coalesce
// onto one fetch and share its failure; a failed forced refresh
// keeps the still-fresh cached score instead of blanking the card.
// The HTML is untrusted input: byte, char, check-count, field and
// opener caps bound it, every regex carries a match timeout, and
// only the named info rows are lifted out. The score is real or
// absent; nothing here invents a number.
using System.Globalization;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;

namespace WayOut.App;

public sealed record CleannessCheck(string Name, string Group, bool? Hit);

public sealed record CleannessResult(
    string Ip, int FraudScore, string Level, string? CountryCode,
    bool HomeBroadband, IReadOnlyList<CleannessCheck> Checks,
    string? Hostname, string? Asn, string? Isp, string? Organization,
    string? CountryName, string? Region, string? City)
{
    public int Percent => 100 - FraudScore;
}

/// <summary>Options for the FetchAsync overload. The plain
/// FetchAsync(ip, socksPort) call is cache-first against the
/// default cache under Settings.StateDir. ForceRefresh refetches
/// even on a cache hit, keeping the cached score if the fetch
/// fails. CacheFilePath injects the cache file (one shared cache
/// instance per path, so coalescing and batched saves hold across
/// calls); Cache injects the instance itself and wins over the
/// path. Fetcher replaces the network fetch entirely: a host or
/// test seam that must still honor the caller-provided SOCKS port
/// and the cancellation token, and return a result for the exact
/// IP asked for or null.</summary>
public sealed class CleannessFetchOptions
{
    public bool ForceRefresh { get; init; }
    public string? CacheFilePath { get; init; }
    public CleannessCache? Cache { get; init; }
    public Func<string, int, CancellationToken, Task<CleannessResult?>>?
        Fetcher { get; init; }
}

public static class Cleanness
{
    // Bettbox's desktop Chrome user agent, character for character
    // as Android sends it. The page answers differently to mobile
    // agents, so this string is part of the method, not dressing.
    public const string BrowserUserAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36";

    internal const long TtlMs = 30L * 24 * 60 * 60 * 1000;
    internal const int MaxEntries = 1024;
    internal const long MaxCacheFileBytes = 8L * 1024 * 1024;
    internal const int MaxChecks = 256;
    internal const int MaxFieldChars = 512;
    private const int MaxHtmlChars = 4 * 1024 * 1024;
    // Transport cap before any string exists, Android SocksHttp's
    // text-fetch cap. The parser's tighter char cap applies after
    // decoding, exactly the Android layering.
    private const long MaxHtmlBytes = 16L * 1024 * 1024;
    private const int MaxThOpeners = 4096;
    private static readonly TimeSpan ConnectTimeout =
        TimeSpan.FromSeconds(15);
    // Android's read timeout is a total per-attempt deadline,
    // connect included, not a per-read timeout: a slow drip through
    // a two-hop chain cannot hold the fetch past it.
    private static readonly TimeSpan ReadTimeout =
        TimeSpan.FromSeconds(30);
    private static readonly TimeSpan RegexTimeout =
        TimeSpan.FromSeconds(2);

    // ECMAScript classes pin \d and \s to the ASCII sets the
    // Android (Java) regexes match; .NET's default \d also matches
    // Unicode digits, which the score parse would then refuse.
    private const RegexOptions RegOptions = RegexOptions.Compiled |
        RegexOptions.CultureInvariant | RegexOptions.ECMAScript;
    private static readonly Regex ScoreReg =
        new("Fraud Score:\\s*(\\d+)", RegOptions, RegexTimeout);
    private static readonly Regex JsonScoreReg =
        new("\"score\"\\s*:\\s*\"(\\d+)\"", RegOptions, RegexTimeout);
    private static readonly Regex JsonRiskReg =
        new("\"risk\"\\s*:\\s*\"([^\"]+)\"", RegOptions, RegexTimeout);
    private static readonly Regex PanelRiskReg =
        new("class=\"panel_title[^\"]*\"[^>]*>([^<]+)<",
            RegOptions, RegexTimeout);
    private static readonly Regex RowReg = new(
        "<th\\s+class=\"title[^\"]*\"[^>]*>([\\s\\S]*?)</th>|" +
        "<th>([\\s\\S]*?)</th>\\s*<td[^>]*>([\\s\\S]*?)</td>",
        RegOptions, RegexTimeout);
    private static readonly Regex SpaceReg =
        new("\\s+", RegOptions, RegexTimeout);

    // One fetch per cache-and-IP at a time: concurrent callers for
    // the same exit coalesce instead of stampeding the scrape road.
    // The gate table is reference-counted and entries leave with
    // their last user, so it cannot grow one entry per exit IP for
    // the life of the process. Android's fetch lock table, async.
    private sealed class FetchGate
    {
        public readonly SemaphoreSlim Semaphore = new(1, 1);
        public int Users;
    }

    private static readonly object GatesGuard = new();
    private static readonly Dictionary<string, FetchGate> Gates = new();
    // Last failure per cache-and-IP, bounded: callers that were
    // already waiting when a fetch failed take that failure instead
    // of each retrying the scrape in turn. A caller arriving after
    // the failure may retry at once, force included.
    private static readonly Dictionary<string, long> FailureStamps =
        new();
    private static readonly LinkedList<string> FailureOrder = new();
    private const int MaxFailureStamps = 256;

    // Shared cache instances per injected path, bounded: repeated
    // calls with one path share memory, coalescing and the batched
    // save clock. Eviction flushes first, so no dirty score is
    // dropped with its instance.
    private static readonly object RegistryGuard = new();
    private static readonly Dictionary<string, CleannessCache> Registry =
        new(OperatingSystem.IsWindows()
            ? StringComparer.OrdinalIgnoreCase
            : StringComparer.Ordinal);
    private static readonly LinkedList<string> RegistryOrder = new();
    private const int MaxRegistryCaches = 16;

    /// <summary>Strict IP literal check, Android's gate: an IPv4
    /// dotted quad with in-range octets and no leading zeros, or an
    /// IPv6 literal whose embedded IPv4 tail, when present, obeys
    /// the same quad rule. Anything else, a hostname, a path
    /// fragment, a trace field smuggling separators, is refused
    /// before it can reach a request path or the cache key space,
    /// so no reader downstream can reinterpret the address.</summary>
    public static bool IsValidIpLiteral(string? value)
    {
        if (string.IsNullOrEmpty(value) || value.Length > 45)
            return false;
        if (!value.Contains(':')) return IsStrictIpv4Quad(value);
        foreach (var c in value)
        {
            var hex = c is >= '0' and <= '9' or >= 'a' and <= 'f'
                or >= 'A' and <= 'F';
            if (!hex && c != ':' && c != '.') return false;
        }
        if (value.Contains('.'))
        {
            var tail = value[(value.LastIndexOf(':') + 1)..];
            if (!IsStrictIpv4Quad(tail)) return false;
        }
        return IPAddress.TryParse(value, out var address) &&
            address.AddressFamily == AddressFamily.InterNetworkV6;
    }

    private static bool IsStrictIpv4Quad(string value)
    {
        var parts = value.Split('.');
        if (parts.Length != 4) return false;
        foreach (var part in parts)
        {
            if (part.Length is < 1 or > 3) return false;
            if (part.Length > 1 && part[0] == '0') return false;
            var octet = 0;
            foreach (var c in part)
            {
                if (c is < '0' or > '9') return false;
                octet = octet * 10 + (c - '0');
            }
            if (octet > 255) return false;
        }
        return true;
    }

    public static Task<CleannessResult?> FetchAsync(
        string ip, int socksPort, CancellationToken ct = default) =>
        FetchAsync(ip, socksPort, null, ct);

    /// <summary>Cache-first lookup; a fresh fetch happens only on
    /// a miss or with ForceRefresh. The fetch rides only the
    /// caller-provided SOCKS port, which must be the serving chain.
    /// A failed fetch is never cached, and a failed forced refresh
    /// returns the still-fresh cached score. Caller cancellation
    /// returns the cached score or null, the behavior this API has
    /// always had, and never stamps a shared failure.</summary>
    public static async Task<CleannessResult?> FetchAsync(
        string ip, int socksPort, CleannessFetchOptions? options,
        CancellationToken ct = default)
    {
        if (!IsValidIpLiteral(ip) || socksPort is < 1 or > 65535)
            return null;
        options ??= new CleannessFetchOptions();
        CleannessCache cache;
        try
        {
            cache = options.Cache ?? CacheForPath(
                options.CacheFilePath ?? DefaultCachePath());
        }
        catch
        {
            return null; // an unusable cache path, never a crash
        }
        var callStartedMs = cache.NowMs();
        var previous = cache.TryGet(ip, out var cached) ? cached : null;
        if (!options.ForceRefresh && previous is not null)
            return previous;
        if (ct.IsCancellationRequested) return previous;

        var key = cache.CacheKey + "\n" + ip;
        FetchGate gate;
        lock (GatesGuard)
        {
            if (!Gates.TryGetValue(key, out gate!))
            {
                gate = new FetchGate();
                Gates[key] = gate;
            }
            gate.Users++;
        }
        try
        {
            try
            {
                await gate.Semaphore.WaitAsync(ct)
                    .ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                return previous;
            }
            try
            {
                // A caller that waited here while another fetched
                // the same IP takes that fresh result, force
                // included: the stampede collapses to one scrape.
                if (cache.TryGetEntry(ip, out var fresh, out var atMs) &&
                    atMs >= callStartedMs)
                    return fresh;
                long? failedAt;
                lock (GatesGuard)
                {
                    failedAt = FailureStamps.TryGetValue(key, out var f)
                        ? f : null;
                }
                if (failedAt is long stamp && stamp >= callStartedMs)
                {
                    // The fetch this caller waited behind failed:
                    // share the failure, keep any cached score.
                    return previous;
                }
                CleannessResult? fetched;
                try
                {
                    fetched = options.Fetcher is not null
                        ? await options.Fetcher(ip, socksPort, ct)
                            .ConfigureAwait(false)
                        : await FetchViaSocksAsync(ip, socksPort, ct)
                            .ConfigureAwait(false);
                }
                catch (OperationCanceledException)
                    when (ct.IsCancellationRequested)
                {
                    return previous;
                }
                catch
                {
                    fetched = null;
                }
                if (fetched is null || fetched.Ip != ip)
                {
                    lock (GatesGuard)
                    {
                        StampFailureLocked(key, cache.NowMs());
                    }
                    return previous;
                }
                lock (GatesGuard) RemoveFailureLocked(key);
                return cache.Store(fetched);
            }
            finally
            {
                gate.Semaphore.Release();
            }
        }
        finally
        {
            lock (GatesGuard)
            {
                if (--gate.Users <= 0)
                {
                    Gates.Remove(key);
                    gate.Semaphore.Dispose();
                }
            }
        }
    }

    private static void StampFailureLocked(string key, long atMs)
    {
        if (!FailureStamps.ContainsKey(key))
            FailureOrder.AddLast(key);
        FailureStamps[key] = atMs;
        while (FailureStamps.Count > MaxFailureStamps)
        {
            var eldest = FailureOrder.First!.Value;
            FailureOrder.RemoveFirst();
            FailureStamps.Remove(eldest);
        }
    }

    private static void RemoveFailureLocked(string key)
    {
        if (FailureStamps.Remove(key)) FailureOrder.Remove(key);
    }

    private static string DefaultCachePath() =>
        Path.Combine(Settings.StateDir(), "clean_cache.json");

    private static CleannessCache CacheForPath(string path)
    {
        var full = Path.GetFullPath(path);
        CleannessCache? evicted = null;
        CleannessCache cache;
        lock (RegistryGuard)
        {
            if (Registry.TryGetValue(full, out cache!))
            {
                RegistryOrder.Remove(full);
                RegistryOrder.AddLast(full);
                return cache;
            }
            cache = new CleannessCache(full);
            Registry[full] = cache;
            RegistryOrder.AddLast(full);
            if (Registry.Count > MaxRegistryCaches)
            {
                var eldest = RegistryOrder.First!.Value;
                RegistryOrder.RemoveFirst();
                evicted = Registry[eldest];
                Registry.Remove(eldest);
            }
        }
        evicted?.Flush();
        return cache;
    }

    // One page fetch, sized for a heavy HTML page through a two-hop
    // chain: an explicit 15s connect timeout inside a 30s total
    // deadline per attempt. Exactly one retry on a timeout, connect
    // or read; any other failure, a refusal, or a parse failure is
    // final for this fetch, and a failed fetch is never cached.
    private static async Task<CleannessResult?> FetchViaSocksAsync(
        string ip, int socksPort, CancellationToken ct)
    {
        for (var attempt = 1; attempt <= 2; attempt++)
        {
            try
            {
                using var deadline = CancellationTokenSource
                    .CreateLinkedTokenSource(ct);
                deadline.CancelAfter(ReadTimeout);
                using var handler = new SocketsHttpHandler
                {
                    Proxy = new WebProxy(
                        $"socks5://127.0.0.1:{socksPort}"),
                    UseProxy = true,
                    ConnectTimeout = ConnectTimeout,
                    AllowAutoRedirect = true,
                    MaxAutomaticRedirections = 5,
                    // Android's response-head cap, in the KB this
                    // handler counts in.
                    MaxResponseHeadersLength = 256,
                    AutomaticDecompression = DecompressionMethods.None,
                };
                using var client = new HttpClient(handler)
                {
                    Timeout = Timeout.InfiniteTimeSpan,
                };
                using var request = new HttpRequestMessage(
                    HttpMethod.Get, $"https://scamalytics.com/ip/{ip}");
                request.Headers.UserAgent.ParseAdd(BrowserUserAgent);
                request.Headers.Accept.ParseAdd("*/*");
                using var response = await client.SendAsync(request,
                    HttpCompletionOption.ResponseHeadersRead,
                    deadline.Token).ConfigureAwait(false);
                if (response.StatusCode != HttpStatusCode.OK)
                    return null;
                var html = await ReadCappedAsync(
                    response.Content, deadline.Token)
                    .ConfigureAwait(false);
                return html is null ? null : Parse(ip, html);
            }
            catch (OperationCanceledException)
                when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception ex) when (IsTimeout(ex))
            {
                if (attempt == 2) return null;
                // Timed out once: exactly one retry, as Android.
            }
            catch
            {
                return null;
            }
        }
        return null;
    }

    // A timeout is the deadline firing, the connect timeout firing,
    // or a socket reporting TimedOut, anywhere in the chain. Caller
    // cancellation is filtered by the caller before this is asked.
    private static bool IsTimeout(Exception ex)
    {
        for (Exception? e = ex; e is not null; e = e.InnerException)
        {
            if (e is TimeoutException or OperationCanceledException)
                return true;
            if (e is SocketException socket &&
                socket.SocketErrorCode == SocketError.TimedOut)
                return true;
        }
        return false;
    }

    // Streamed byte cap before any string exists: a declared length
    // over the cap refuses up front, and the copy aborts the moment
    // the cap is crossed, so a hostile or broken page cannot grow
    // memory first and be measured after.
    private static async Task<string?> ReadCappedAsync(
        HttpContent content, CancellationToken token)
    {
        if (content.Headers.ContentLength is long declared &&
            declared > MaxHtmlBytes)
            return null;
        await using var stream = await content
            .ReadAsStreamAsync(token).ConfigureAwait(false);
        using var buffer = new MemoryStream();
        var chunk = new byte[16 * 1024];
        while (true)
        {
            var read = await stream.ReadAsync(chunk.AsMemory(), token)
                .ConfigureAwait(false);
            if (read == 0) break;
            if (buffer.Length + read > MaxHtmlBytes) return null;
            buffer.Write(chunk, 0, read);
        }
        var encoding = EncodingOf(content.Headers.ContentType?.CharSet);
        var text = encoding.GetString(buffer.ToArray());
        return text.Length > 0 && text[0] == '\uFEFF'
            ? text[1..] : text;
    }

    private static Encoding EncodingOf(string? charset)
    {
        if (string.IsNullOrWhiteSpace(charset)) return Encoding.UTF8;
        try
        {
            return Encoding.GetEncoding(charset.Trim().Trim('"'));
        }
        catch (Exception ex) when (ex is ArgumentException
            or NotSupportedException)
        {
            return Encoding.UTF8;
        }
    }

    /// <summary>Bettbox's parser, step for step. Null when the IP
    /// is not a strict literal, the page is empty or over the char
    /// cap, carries an opener flood, times a regex out, or carries
    /// no fraud score.</summary>
    public static CleannessResult? Parse(string ip, string? htmlRaw)
    {
        if (!IsValidIpLiteral(ip) || string.IsNullOrEmpty(htmlRaw) ||
            htmlRaw.Length > MaxHtmlChars)
            return null;
        // Opener guard: the row regex backtracks quadratically over
        // a flood of unclosed table headers. A real page carries
        // dozens; thousands is a hostile or broken page, refused
        // before the regex ever runs.
        if (CountOccurrences(htmlRaw, "<th", MaxThOpeners) > MaxThOpeners)
            return null;
        try
        {
            var html = StripComments(htmlRaw);
            var scoreText = ScoreReg.Match(html) is { Success: true } m1
                ? m1.Groups[1].Value
                : JsonScoreReg.Match(html) is { Success: true } m2
                    ? m2.Groups[1].Value : null;
            if (scoreText is null || !int.TryParse(scoreText,
                    NumberStyles.None, CultureInfo.InvariantCulture,
                    out var parsedScore))
                return null;
            var score = Math.Clamp(parsedScore, 0, 100);
            var riskWord = JsonRiskReg.Match(html) is { Success: true } r1
                ? r1.Groups[1].Value
                : PanelRiskReg.Match(html) is { Success: true } r2
                    ? r2.Groups[1].Value : null;
            var wordLevel = riskWord is null
                ? null : LevelOfWord(riskWord);
            var checks = new List<CleannessCheck>();
            var info = new Dictionary<string, string>();
            var section = "";
            foreach (Match match in RowReg.Matches(html))
            {
                if (match.Groups[1].Success)
                {
                    section = CleanText(match.Groups[1].Value)
                        .ToLowerInvariant();
                    continue;
                }
                var name = CleanText(match.Groups[2].Value);
                var value = CleanText(match.Groups[3].Value);
                if (name.Length == 0) continue;
                bool? hit = value.Equals("yes",
                        StringComparison.OrdinalIgnoreCase) ? true
                    : value.Equals("no",
                        StringComparison.OrdinalIgnoreCase) ? false
                    : null;
                if (checks.Count >= MaxChecks && section is
                    "datacenter" or "external blacklists" or "proxies"
                    or "residential proxy")
                    continue;
                switch (section)
                {
                    case "datacenter":
                        checks.Add(new CleannessCheck(
                            name, "datacenter", hit));
                        break;
                    case "external blacklists":
                        checks.Add(new CleannessCheck(
                            name, "blacklist", hit));
                        break;
                    case "proxies":
                        checks.Add(new CleannessCheck(
                            name, "proxy", hit));
                        break;
                    case "residential proxy"
                        when name == "Residential Proxy":
                        checks.Add(new CleannessCheck(
                            name, "datacenter", hit));
                        break;
                    default:
                        if (info.Count < 64 &&
                            !info.ContainsKey(name) &&
                            !value.Equals("n/a",
                                StringComparison.OrdinalIgnoreCase))
                            info[name] = value;
                        break;
                }
            }
            // Bettbox's fix-up: a Server hit implies the Datacenter
            // check.
            var serverIdx = checks.FindIndex(c =>
                c.Group == "datacenter" && c.Name == "Datacenter" &&
                c.Hit is null);
            if (serverIdx >= 0 && checks.Any(c =>
                    c.Group == "proxy" && c.Name == "Server" &&
                    c.Hit == true))
                checks[serverIdx] = checks[serverIdx] with { Hit = true };
            var homeBroadband = checks.Count > 0 &&
                checks.Any(c => c.Group == "datacenter") &&
                checks.All(c => c.Hit != true);
            if (!homeBroadband && score == 0) score = 1;
            var level = wordLevel ?? (score >= 90 ? "VERY_HIGH"
                : score >= 60 ? "HIGH"
                : score >= 30 ? "MEDIUM" : "LOW");
            string? Field(string key) =>
                info.TryGetValue(key, out var v) && v.Length > 0
                    ? v : null;
            var asnRaw = Field("ASN");
            var country = Field("Country Code")?.ToUpperInvariant();
            return new CleannessResult(
                ip, score, level,
                country is { Length: 2 } &&
                    country.All(c => c is >= 'A' and <= 'Z')
                    ? country : null,
                homeBroadband, checks,
                Field("Hostname"),
                asnRaw is null ? null
                    : asnRaw.StartsWith("AS",
                        StringComparison.OrdinalIgnoreCase)
                        ? asnRaw : "AS" + asnRaw,
                Field("ISP Name"), Field("Organization Name"),
                Field("Country Name"), Field("State / Province"),
                Field("City"));
        }
        catch (RegexMatchTimeoutException)
        {
            return null;
        }
    }

    private static int CountOccurrences(
        string text, string needle, int stopAfter)
    {
        var count = 0;
        var at = 0;
        while (count <= stopAfter &&
            (at = text.IndexOf(needle, at, StringComparison.Ordinal)) >= 0)
        {
            count++;
            at += needle.Length;
        }
        return count;
    }

    // Android strips comments with the lazy regex <!--[\s\S]*?-->.
    // Named adaptation: the same leftmost, first-closer result by
    // linear scan, because the regex rescans to the end of the page
    // for every unclosed opener and a page of openers is quadratic.
    // An unclosed opener and everything after it stay untouched,
    // exactly what the regex leaves.
    private static string StripComments(string html)
    {
        var first = html.IndexOf("<!--", StringComparison.Ordinal);
        if (first < 0) return html;
        var builder = new StringBuilder(html.Length);
        var pos = 0;
        while (first >= 0)
        {
            var close = html.IndexOf("-->", first + 4,
                StringComparison.Ordinal);
            if (close < 0) break;
            builder.Append(html, pos, first - pos);
            pos = close + 3;
            first = html.IndexOf("<!--", pos, StringComparison.Ordinal);
        }
        builder.Append(html, pos, html.Length - pos);
        return builder.ToString();
    }

    private static string? LevelOfWord(string word)
    {
        var w = word.ToLowerInvariant();
        return w.Contains("very high") ? "VERY_HIGH"
            : w.Contains("high") ? "HIGH"
            : w.Contains("medium") ? "MEDIUM"
            : w.Contains("low") ? "LOW" : null;
    }

    private static string CleanText(string raw)
    {
        var text = StripTags(raw)
            .Replace("&amp;", "&").Replace("&nbsp;", " ")
            .Replace("&lt;", "<").Replace("&gt;", ">")
            .Replace("&quot;", "\"").Replace("&#39;", "'")
            .Replace("&rsquo;", "'");
        text = SpaceReg.Replace(text, " ").Trim();
        return text.Length <= MaxFieldChars
            ? text : text[..MaxFieldChars];
    }

    // Android strips tags with <[^>]+>. Named adaptation: the same
    // result by linear scan, first closer ends the tag, an empty
    // <> is not a tag, an unclosed < stays literal. The regex
    // rescans to the end for every unclosed opener in a field that
    // can be megabytes before the 512-char truncation.
    private static string StripTags(string raw)
    {
        var first = raw.IndexOf('<');
        if (first < 0) return raw;
        var builder = new StringBuilder(raw.Length);
        var pos = 0;
        var open = first;
        while (open >= 0)
        {
            var close = raw.IndexOf('>', open + 1);
            if (close < 0) break;
            if (close == open + 1)
            {
                // "<>" is not a tag: keep the <, search on after it.
                builder.Append(raw, pos, open + 1 - pos);
                pos = open + 1;
            }
            else
            {
                builder.Append(raw, pos, open - pos);
                builder.Append(' ');
                pos = close + 1;
            }
            open = raw.IndexOf('<', pos);
        }
        builder.Append(raw, pos, raw.Length - pos);
        return builder.ToString();
    }

    // Bettbox gradient stops: Material green, pinned amber, red.
    public static (byte R, byte G, byte B) ScoreColor(int fraudScore)
    {
        (double R, double G, double B) green = (0x4C, 0xAF, 0x50);
        (double R, double G, double B) amber = (0xC5, 0x7F, 0x0A);
        (double R, double G, double B) red = (0xF4, 0x43, 0x36);
        var score = Math.Clamp(fraudScore, 0, 100);
        var (from, to, f) = score <= 50
            ? (green, amber, score / 50.0)
            : (amber, red, (score - 50) / 50.0);
        return ((byte)(from.R + (to.R - from.R) * f),
            (byte)(from.G + (to.G - from.G) * f),
            (byte)(from.B + (to.B - from.B) * f));
    }
}

/// <summary>Per-IP cleanness cache, Bettbox's discipline as on
/// Android: 30-day TTL, 1024-entry FIFO, failures never stored,
/// expired and future-stamped entries pruned, one torn entry skips
/// itself without discarding the rest. The file is display-only
/// data, so saves are batched (at most once per 30 seconds or every
/// 16 changes, no fsync) and atomic by tmp-plus-rename with the
/// previous good file kept as .bak; a corrupt main file is copied
/// to a fresh .corrupt name, never overwritten, before any save may
/// replace it, and the .bak is recovered when the main file cannot
/// be read whole. Load and save never throw into the caller.
/// The clock is injectable for tests; production uses UTC now.</summary>
public sealed class CleannessCache
{
    private sealed class Entry
    {
        public readonly CleannessResult Result;
        public readonly long FetchedAtMs;
        public readonly LinkedListNode<string> Node;

        public Entry(CleannessResult result, long fetchedAtMs,
            LinkedListNode<string> node)
        {
            Result = result;
            FetchedAtMs = fetchedAtMs;
            Node = node;
        }
    }

    private const long SaveIntervalMs = 30_000;
    private const int SaveEveryChanges = 16;

    private readonly string _filePath;
    private readonly Func<DateTimeOffset> _clock;
    private readonly object _lock = new();
    private readonly Dictionary<string, Entry> _entries = new();
    private readonly LinkedList<string> _order = new();
    private bool _loaded;
    private bool _corruptPendingBackup;
    private bool _mainKnownGood;
    private bool _dirty;
    private int _dirtyChanges;
    private long _lastSaveMs;

    public CleannessCache(string filePath,
        Func<DateTimeOffset>? clock = null)
    {
        if (string.IsNullOrWhiteSpace(filePath))
            throw new ArgumentException(
                "cache file path is empty", nameof(filePath));
        _filePath = Path.GetFullPath(filePath);
        _clock = clock ?? (() => DateTimeOffset.UtcNow);
    }

    public string FilePath => _filePath;

    internal string CacheKey => _filePath;

    internal long NowMs() => _clock().ToUnixTimeMilliseconds();

    public int Count
    {
        get
        {
            lock (_lock)
            {
                LoadLocked();
                return _entries.Count;
            }
        }
    }

    public bool TryGet(string ip, out CleannessResult? result) =>
        TryGetEntry(ip, out result, out _);

    internal bool TryGetEntry(string ip, out CleannessResult? result,
        out long fetchedAtMs)
    {
        result = null;
        fetchedAtMs = 0;
        if (!Cleanness.IsValidIpLiteral(ip)) return false;
        lock (_lock)
        {
            LoadLocked();
            if (!_entries.TryGetValue(ip, out var entry)) return false;
            var age = NowMs() - entry.FetchedAtMs;
            if (age < 0 || age > Cleanness.TtlMs)
            {
                RemoveLocked(ip);
                MarkDirtyLocked();
                return false;
            }
            result = entry.Result;
            fetchedAtMs = entry.FetchedAtMs;
            return true;
        }
    }

    /// <summary>Stores a fetched result, stamped now, moving its
    /// IP to the newest FIFO position. Returns the normalized
    /// result actually held. Only successes are ever stored; the
    /// fetch road keeps failures out.</summary>
    public CleannessResult Store(CleannessResult result)
    {
        ArgumentNullException.ThrowIfNull(result);
        if (!Cleanness.IsValidIpLiteral(result.Ip))
            throw new ArgumentException(
                "result IP is not a strict IP literal", nameof(result));
        lock (_lock)
        {
            LoadLocked();
            var normalized = Normalize(result);
            RemoveLocked(normalized.Ip);
            var node = _order.AddLast(normalized.Ip);
            _entries[normalized.Ip] =
                new Entry(normalized, NowMs(), node);
            while (_entries.Count > Cleanness.MaxEntries)
                RemoveLocked(_order.First!.Value);
            MarkDirtyLocked();
            return normalized;
        }
    }

    /// <summary>Writes the batched save now, if one is pending.
    /// Process death without it loses only recent scores, which
    /// refetch; that is the Android bargain.</summary>
    public void Flush()
    {
        lock (_lock) SaveLocked();
    }

    // A result from any road, parser, cache file or injected
    // fetcher, is held to the same caps before it is kept or
    // written: score clamped, level one of the four words, country
    // a real pair, fields and checks truncated, checks copied so a
    // caller mutating its list cannot rewrite the cache.
    private static CleannessResult Normalize(CleannessResult result)
    {
        var checks = new List<CleannessCheck>();
        if (result.Checks is not null)
        {
            foreach (var check in result.Checks)
            {
                if (checks.Count >= Cleanness.MaxChecks) break;
                if (check is null) continue;
                checks.Add(new CleannessCheck(
                    Truncate(check.Name ?? "", Cleanness.MaxFieldChars),
                    Truncate(check.Group ?? "", 64),
                    check.Hit));
            }
        }
        var country = result.CountryCode?.ToUpperInvariant();
        var score = Math.Clamp(result.FraudScore, 0, 100);
        return new CleannessResult(
            result.Ip,
            score,
            result.Level is "LOW" or "MEDIUM" or "HIGH" or "VERY_HIGH"
                ? result.Level
                : score >= 90 ? "VERY_HIGH"
                : score >= 60 ? "HIGH"
                : score >= 30 ? "MEDIUM" : "LOW",
            country is { Length: 2 } &&
                country.All(c => c is >= 'A' and <= 'Z')
                ? country : null,
            result.HomeBroadband,
            checks.AsReadOnly(),
            FieldOrNull(result.Hostname),
            FieldOrNull(result.Asn),
            FieldOrNull(result.Isp),
            FieldOrNull(result.Organization),
            FieldOrNull(result.CountryName),
            FieldOrNull(result.Region),
            FieldOrNull(result.City));
    }

    private static string Truncate(string value, int max) =>
        value.Length <= max ? value : value[..max];

    private static string? FieldOrNull(string? value) =>
        string.IsNullOrEmpty(value)
            ? null : Truncate(value, Cleanness.MaxFieldChars);

    private void RemoveLocked(string ip)
    {
        if (_entries.Remove(ip, out var entry))
            _order.Remove(entry.Node);
    }

    private void LoadLocked()
    {
        if (_loaded) return;
        _loaded = true;
        try
        {
            var backupPath = _filePath + ".bak";
            List<(string Ip, CleannessResult Result, long AtMs)>? map =
                null;
            var mainExists = File.Exists(_filePath);
            if (mainExists)
            {
                map = ParseCacheFileLocked(_filePath, isMain: true);
                if (map is not null) _mainKnownGood = true;
                else BackupCorruptLocked();
            }
            if (map is null && File.Exists(backupPath))
                map = ParseCacheFileLocked(backupPath, isMain: false);
            if (map is null) return;
            foreach (var (ip, result, atMs) in map)
            {
                var node = _order.AddLast(ip);
                _entries[ip] = new Entry(result, atMs, node);
            }
        }
        catch
        {
            // Display-only cache: a load failure is an empty cache,
            // never a crash on the connect road.
        }
    }

    // Parsed cache in file order, or null when the file cannot be
    // read whole. Partial loss keeps the good entries and backs the
    // main file up; expiry is not corruption and is not backed up.
    private List<(string Ip, CleannessResult Result, long AtMs)>?
        ParseCacheFileLocked(string path, bool isMain)
    {
        try
        {
            var info = new FileInfo(path);
            if (!info.Exists ||
                info.Length > Cleanness.MaxCacheFileBytes)
                return null;
            byte[] bytes;
            using (var stream = File.OpenRead(path))
            {
                var read = ReadCappedBytes(stream);
                if (read is null) return null;
                bytes = read;
            }
            using var doc = JsonDocument.Parse(bytes,
                new JsonDocumentOptions { MaxDepth = 32 });
            if (doc.RootElement.ValueKind != JsonValueKind.Object)
                return null;
            var list =
                new List<(string, CleannessResult, long)>();
            var seen = new HashSet<string>();
            var skipped = 0;
            var nowMs = NowMs();
            foreach (var property in doc.RootElement.EnumerateObject())
            {
                var ip = property.Name;
                var parsed = TryParseEntry(ip, property.Value, nowMs,
                    ref skipped, out var atMs, out var expired);
                if (parsed is null)
                {
                    if (!expired) skipped++;
                    continue;
                }
                if (!seen.Add(ip))
                {
                    // Duplicate key: the later value wins at the
                    // first key's FIFO position.
                    var index = list.FindIndex(e => e.Item1 == ip);
                    list[index] = (ip, parsed, atMs);
                    continue;
                }
                if (list.Count >= Cleanness.MaxEntries)
                {
                    skipped++;
                    continue;
                }
                list.Add((ip, parsed, atMs));
            }
            if (skipped > 0 && isMain) BackupCorruptLocked();
            return list;
        }
        catch
        {
            return null;
        }
    }

    private static byte[]? ReadCappedBytes(Stream stream)
    {
        using var buffer = new MemoryStream();
        var chunk = new byte[16 * 1024];
        while (true)
        {
            var read = stream.Read(chunk, 0, chunk.Length);
            if (read == 0) break;
            if (buffer.Length + read > Cleanness.MaxCacheFileBytes)
                return null;
            buffer.Write(chunk, 0, read);
        }
        return buffer.ToArray();
    }

    private static CleannessResult? TryParseEntry(string ip,
        JsonElement entry, long nowMs, ref int skipped,
        out long atMs, out bool expired)
    {
        atMs = 0;
        expired = false;
        if (!Cleanness.IsValidIpLiteral(ip) ||
            entry.ValueKind != JsonValueKind.Object)
            return null;
        if (!entry.TryGetProperty("at", out var atElement) ||
            !atElement.TryGetInt64(out atMs))
            return null;
        var age = nowMs - atMs;
        if (age < 0 || age > Cleanness.TtlMs)
        {
            expired = true;
            return null;
        }
        if (!entry.TryGetProperty("score", out var scoreElement) ||
            !scoreElement.TryGetInt32(out var score))
            return null;
        var level = GetString(entry, "level");
        if (level is not ("LOW" or "MEDIUM" or "HIGH" or "VERY_HIGH"))
            return null;
        var checks = new List<CleannessCheck>();
        if (entry.TryGetProperty("checks", out var checkArray) &&
            checkArray.ValueKind == JsonValueKind.Array)
        {
            if (checkArray.GetArrayLength() > Cleanness.MaxChecks)
                skipped++;
            foreach (var check in checkArray.EnumerateArray())
            {
                if (checks.Count >= Cleanness.MaxChecks) break;
                if (check.ValueKind != JsonValueKind.Object)
                {
                    skipped++;
                    continue;
                }
                var name = GetString(check, "n") ?? "";
                var group = GetString(check, "g") ?? "";
                if (name.Length > Cleanness.MaxFieldChars ||
                    group.Length > 64)
                    skipped++;
                bool? hit = check.TryGetProperty("h", out var h) &&
                        h.TryGetInt32(out var hitValue)
                    ? hitValue == 1 ? true
                        : hitValue == 0 ? false : null
                    : null;
                checks.Add(new CleannessCheck(
                    Truncate(name, Cleanness.MaxFieldChars),
                    Truncate(group, 64), hit));
            }
        }
        var home = entry.TryGetProperty("home", out var homeElement) &&
            homeElement.ValueKind == JsonValueKind.True;
        return Normalize(new CleannessResult(
            ip, score, level,
            GetString(entry, "country"),
            home, checks,
            GetString(entry, "hostname"),
            GetString(entry, "asn"),
            GetString(entry, "isp"),
            GetString(entry, "org"),
            GetString(entry, "countryName"),
            GetString(entry, "region"),
            GetString(entry, "city")));
    }

    private static string? GetString(JsonElement entry, string name) =>
        entry.TryGetProperty(name, out var value) &&
            value.ValueKind == JsonValueKind.String
            ? value.GetString() : null;

    // SavedExits backup discipline, as Android: a fresh name, never
    // overwriting an earlier backup, and persist waits for the
    // copy. A failed copy leaves the pending flag set, so the save
    // road retries the backup and refuses to overwrite until it
    // succeeds.
    private void BackupCorruptLocked()
    {
        try
        {
            // Capped like the durable stores: at most three
            // corrupt copies kept, oldest pruned, and an
            // oversized source never copied whole.
            if (new FileInfo(_filePath).Length >
                2 * Cleanness.MaxCacheFileBytes)
            {
                _corruptPendingBackup = false;
                return;
            }
            var directory = Path.GetDirectoryName(_filePath) ?? ".";
            var baseName = Path.GetFileName(_filePath);
            var kept = Directory.EnumerateFiles(
                    directory, baseName + ".corrupt*")
                .Where(path =>
                {
                    var name = Path.GetFileName(path);
                    var stem = baseName + ".corrupt";
                    return name == stem ||
                        name.StartsWith(stem + "-",
                            StringComparison.Ordinal) &&
                        name[(stem.Length + 1)..]
                            .All(char.IsAsciiDigit);
                })
                .OrderBy(path => new FileInfo(path)
                    .LastWriteTimeUtc)
                .ToList();
            while (kept.Count >= 3)
            {
                File.Delete(kept[0]);
                kept.RemoveAt(0);
            }
            var backup = Path.Combine(directory, baseName + ".corrupt");
            var suffix = 1;
            while (File.Exists(backup))
            {
                suffix++;
                backup = Path.Combine(directory,
                    $"{baseName}.corrupt-{suffix}");
            }
            File.Copy(_filePath, backup, overwrite: false);
            _corruptPendingBackup = false;
        }
        catch
        {
            _corruptPendingBackup = true;
        }
    }

    // Caller holds the lock. Flushes when the batch is due: the
    // cache is display-only, so a store or an expiry marks it dirty
    // and the file rewrites at most once per interval, or every 16
    // changes, with no fsync.
    private void MarkDirtyLocked()
    {
        _dirty = true;
        _dirtyChanges++;
        if (_dirtyChanges >= SaveEveryChanges ||
            NowMs() - _lastSaveMs >= SaveIntervalMs)
            SaveLocked();
    }

    private void SaveLocked()
    {
        if (!_dirty) return;
        string? tmp = null;
        try
        {
            if (_corruptPendingBackup && File.Exists(_filePath))
            {
                BackupCorruptLocked();
                if (_corruptPendingBackup) return;
            }
            var directory = Path.GetDirectoryName(_filePath);
            if (!string.IsNullOrEmpty(directory))
                Directory.CreateDirectory(directory);
            // Serialize, then prune eldest entries until the file
            // fits the same cap load enforces: the write side never
            // produces a cache the load side refuses whole.
            // Approximate size first, so pruning is one pass instead
            // of a full serialize per dropped entry.
            long approx = 0;
            foreach (var entry in _entries.Values)
                approx += ApproxBytes(entry.Result);
            while (approx > Cleanness.MaxCacheFileBytes &&
                _entries.Count > 1)
            {
                var eldest = _order.First!.Value;
                approx -= ApproxBytes(_entries[eldest].Result);
                RemoveLocked(eldest);
            }
            var text = SerializeLocked();
            while (Encoding.UTF8.GetByteCount(text) >
                    Cleanness.MaxCacheFileBytes &&
                _entries.Count > 1)
            {
                RemoveLocked(_order.First!.Value);
                text = SerializeLocked();
            }
            if (Encoding.UTF8.GetByteCount(text) >
                Cleanness.MaxCacheFileBytes)
                return; // dirty stays; a later save retries smaller
            tmp = _filePath + ".tmp";
            var backup = _filePath + ".bak";
            File.WriteAllText(tmp, text, new UTF8Encoding(false));
            // No fsync: display-only cache, rename atomicity is
            // enough and the sync cost per rewrite is not.
            if (File.Exists(_filePath) && _mainKnownGood)
            {
                try { File.Delete(backup); }
                catch { /* the move below then fails safe */ }
                try
                {
                    File.Move(_filePath, backup);
                }
                catch
                {
                    TryDelete(tmp);
                    return;
                }
            }
            try
            {
                File.Move(tmp, _filePath, overwrite: true);
            }
            catch
            {
                if (!File.Exists(_filePath) && File.Exists(backup))
                {
                    try { File.Move(backup, _filePath); }
                    catch { /* previous cache kept in .bak */ }
                }
                TryDelete(tmp);
                return;
            }
            _dirty = false;
            _mainKnownGood = true;
            _dirtyChanges = 0;
            _lastSaveMs = NowMs();
        }
        catch
        {
            // Previous cache kept; dirty stays for the next batch.
            if (tmp is not null) TryDelete(tmp);
        }
    }

    private static void TryDelete(string path)
    {
        try { File.Delete(path); }
        catch { /* a leftover tmp is overwritten next save */ }
    }

    private static long ApproxBytes(CleannessResult result)
    {
        long bytes = 256;
        foreach (var field in new[]
        {
            result.Hostname, result.Asn, result.Isp,
            result.Organization, result.CountryName, result.Region,
            result.City,
        })
        {
            bytes += (field?.Length ?? 0) * 3L;
        }
        foreach (var check in result.Checks)
            bytes += (check.Name.Length + check.Group.Length) * 3L + 24;
        return bytes;
    }

    // Android's cache file shape, key for key, so the two apps'
    // caches read as one design: score, level, country, home, at,
    // the info fields, checks as n/g/h with 1, 0, -1 for the hit.
    private string SerializeLocked()
    {
        var root = new JsonObject();
        foreach (var ip in _order)
        {
            var entry = _entries[ip];
            var result = entry.Result;
            var checkArray = new JsonArray();
            foreach (var check in result.Checks)
            {
                checkArray.Add(new JsonObject
                {
                    ["n"] = JsonValue.Create(check.Name),
                    ["g"] = JsonValue.Create(check.Group),
                    ["h"] = JsonValue.Create(
                        check.Hit == true ? 1
                        : check.Hit == false ? 0 : -1),
                });
            }
            root[ip] = new JsonObject
            {
                ["score"] = JsonValue.Create(result.FraudScore),
                ["level"] = JsonValue.Create(result.Level),
                ["country"] =
                    JsonValue.Create(result.CountryCode ?? ""),
                ["home"] = JsonValue.Create(result.HomeBroadband),
                ["at"] = JsonValue.Create(entry.FetchedAtMs),
                ["hostname"] =
                    JsonValue.Create(result.Hostname ?? ""),
                ["asn"] = JsonValue.Create(result.Asn ?? ""),
                ["isp"] = JsonValue.Create(result.Isp ?? ""),
                ["org"] =
                    JsonValue.Create(result.Organization ?? ""),
                ["countryName"] =
                    JsonValue.Create(result.CountryName ?? ""),
                ["region"] = JsonValue.Create(result.Region ?? ""),
                ["city"] = JsonValue.Create(result.City ?? ""),
                ["checks"] = checkArray,
            };
        }
        return root.ToJsonString();
    }
}
