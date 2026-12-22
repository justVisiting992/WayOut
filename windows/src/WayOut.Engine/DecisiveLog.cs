// SPDX-License-Identifier: AGPL-3.0-only
// WayOut original, plan sections 10 and 12 (M1 decisive log). Android's
// road: one incident line per failure naming the layer with every leg,
// header with exact build and core versions, rotating cap 512 KB, ticks
// thinned, strict redaction so the export is safe to share whole.
//
// Redaction is fail-closed and shape based: config links, UUIDs, URL
// userinfo, credential query parameters, JSON credential fields and long
// secret-looking tokens never reach the file. It is tested by reading
// here; the redaction test suite against config credential shapes is
// owed with the Engine tests (plan section 10).

using System.Globalization;
using System.Text;
using System.Text.RegularExpressions;

namespace WayOut.Engine;

public sealed partial class DecisiveLog : IDisposable
{
    // Routine lines batch in memory and reach the file in one
    // append per flush, not one open/append/close per line: core
    // output arrives in bursts exactly when the road is worst,
    // and per-line file opens on Windows also invite antivirus
    // scans of a file in the state folder. A flush happens on
    // every incident and header (the verdict lines a shared log
    // is judged by are never only in memory), when the batch
    // reaches 16 KB, on the first line after 2 seconds since
    // the last flush (bounding share-log staleness while the
    // cores speak),
    // when the file plus batch would pass the cap, and on
    // dispose. The file is never held open between flushes, so
    // the share/export reader needs no sharing negotiation.
    private const int BufferFlushBytes = 16 * 1024;
    private static readonly TimeSpan FlushInterval = TimeSpan.FromSeconds(2);
    // Identical routine lines inside this window are one fact
    // repeated, typically a core retrying against a filtered
    // road; they are counted, not written, and the count lands
    // as one line before the next distinct line. Thinning runs
    // before redaction, so a spam loop pays neither the regex
    // chain nor the file. Incidents and headers never thin.
    private static readonly TimeSpan DuplicateWindow = TimeSpan.FromSeconds(2);

    private readonly object _gate = new();
    // File IO runs under this gate, never under _gate: a slow
    // disk or antivirus scan on flush must not stall every
    // core-output writer behind the log lock. The batch swap
    // happens under both gates in flush order, so lines land
    // in append order however writers race the flush.
    private readonly object _flushGate = new();
    // Tracked file length, statted once at construction and
    // on each flush, never per line.
    private long _fileLength;
    private readonly string _path;
    private readonly Dictionary<string, DateTimeOffset> _lastTick = new();
    private readonly StringBuilder _buffer = new();
    private int _bufferedBytes;
    private DateTimeOffset _lastFlush = DateTimeOffset.MinValue;
    private string? _lastRoutineSource;
    private string? _lastRoutineMessage;
    private DateTimeOffset _lastRoutineAt;
    private int _suppressed;
    private string? _suppressedSource;
    private bool _disposed;

    public DecisiveLog(string path)
    {
        _path = path;
        Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(path))!);
        _fileLength = StatLength();
    }

    private long StatLength()
    {
        try
        {
            var info = new FileInfo(_path);
            return info.Exists ? info.Length : 0;
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            return 0;
        }
    }

    /// <summary>
    /// First line of a session: exact build, core versions from pins,
    /// seed and cache age, timezone offset. Ages are supplied by the
    /// caller; unknown is written as unknown, never guessed.
    /// </summary>
    public void Header(string build, string seedAge, string cacheAge)
    {
        var offset = DateTimeOffset.Now.Offset;
        WriteCore("header",
            $"build={build} aether={EngineConstants.AetherVersion} xray={EngineConstants.XrayVersion} " +
            $"seedAge={seedAge} cacheAge={cacheAge} tzOffset={offset:hh\\:mm} " +
            $"os={Environment.OSVersion.VersionString}", flushNow: true);
    }

    /// <summary>
    /// One incident line naming the layer that failed with every leg the
    /// caller measured, as key=value pairs. This line is the verdict a
    /// shared log is judged by, so legs are never dropped to save space.
    /// </summary>
    public void Incident(string layer, params (string Key, string Value)[] legs)
    {
        var text = string.Join(' ', legs.Select(leg => $"{leg.Key}={leg.Value}"));
        WriteCore("incident", $"layer={layer} {text}", flushNow: true);
    }

    public void Info(string source, string message) => Write(source, message);

    /// <summary>
    /// A repeating tick, thinned: the same key writes at most once per
    /// interval. Heartbeat and watcher ticks go through here so the cap
    /// is spent on incidents, not on proof that nothing happened.
    /// </summary>
    public void Tick(string key, TimeSpan interval, string message)
    {
        lock (_gate)
        {
            var now = DateTimeOffset.UtcNow;
            if (_lastTick.TryGetValue(key, out var last) && now - last < interval)
            {
                return;
            }
            _lastTick[key] = now;
        }
        Write(key, message);
    }

    public void Write(string source, string message) =>
        WriteCore(source, message, flushNow: false);

    private void WriteCore(string source, string message, bool flushNow)
    {
        // Duplicate thinning first, before any redaction cost.
        // The suppressed count is taken here and written ahead
        // of this line below, so the count is never lost when
        // the next fact arrives or an incident flushes.
        var suppressed = 0;
        string? suppressedSource = null;
        if (!flushNow)
        {
            lock (_gate)
            {
                if (_disposed)
                {
                    return;
                }
                var now = DateTimeOffset.UtcNow;
                if (string.Equals(source, _lastRoutineSource, StringComparison.Ordinal)
                    && string.Equals(message, _lastRoutineMessage, StringComparison.Ordinal)
                    && now - _lastRoutineAt < DuplicateWindow)
                {
                    _suppressed++;
                    _suppressedSource = source;
                    return;
                }
                _lastRoutineSource = source;
                _lastRoutineMessage = message;
                _lastRoutineAt = now;
                suppressed = _suppressed;
                suppressedSource = _suppressedSource;
                _suppressed = 0;
                _suppressedSource = null;
            }
        }
        else
        {
            lock (_gate)
            {
                suppressed = _suppressed;
                suppressedSource = _suppressedSource;
                _suppressed = 0;
                _suppressedSource = null;
            }
        }
        var (line, lineBytes) = BuildLine(source, message);
        // No stat per line: core output bursts are exactly
        // when that burns CPU beside a bad road. The tracked
        // length decides the flush, and Flush stats once
        // before rotating, so a file that grew past the cap
        // outside this instance (older build, restored copy)
        // rotates at the next flush, at most one flush
        // interval later, instead of batching past the cap.
        var flush = false;
        lock (_gate)
        {
            if (_disposed)
            {
                return;
            }
            if (suppressed > 0)
            {
                AppendLocked(BuildLine("log",
                    $"identical routine line from [{suppressedSource}] repeated {suppressed} more times, thinned"));
            }
            AppendLocked((line, lineBytes));
            flush = flushNow
                || _bufferedBytes >= BufferFlushBytes
                || DateTimeOffset.UtcNow - _lastFlush >= FlushInterval
                || _fileLength + _bufferedBytes
                    > EngineConstants.LogCapBytes;
        }
        if (flush)
        {
            Flush();
        }
    }

    private void AppendLocked((string Line, int Bytes) built)
    {
        _buffer.Append(built.Line);
        _bufferedBytes += built.Bytes;
    }

    // Swap the batch under both gates, write it under the
    // flush gate alone. Rotation by halves already stands in
    // RotateIfNeeded: at the cap at most half the file is
    // kept, so the rewrite cost is paid once per half-cap of
    // new lines, never per line. A failed flush drops the
    // batch: logging must never kill the connection it
    // describes, and a buffer kept against a full disk grows
    // without bound. The stat rides the flush, so a file that
    // grew outside this instance still rotates at the cap on
    // the next flush instead of batching past it.
    private void Flush()
    {
        lock (_flushGate)
        {
            string batch;
            int batchBytes;
            lock (_gate)
            {
                batch = _buffer.ToString();
                batchBytes = _bufferedBytes;
                _buffer.Clear();
                _bufferedBytes = 0;
                _lastFlush = DateTimeOffset.UtcNow;
            }
            if (batch.Length == 0)
            {
                return;
            }
            try
            {
                _fileLength = StatLength();
                RotateIfNeeded(batchBytes);
                File.AppendAllText(_path, batch,
                    new UTF8Encoding(false));
                _fileLength += batchBytes;
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                // Logging must never kill the connection it describes.
                _fileLength = StatLength();
            }
        }
    }

    private static (string Line, int Bytes) BuildLine(string source, string message)
    {
        var line = string.Create(CultureInfo.InvariantCulture,
            $"{DateTimeOffset.Now:yyyy-MM-ddTHH:mm:ss.fffzzz} [{Redact(source)}] {Redact(message)}\n");
        // Hard cap, M6: one line longer than the whole cap is cut to
        // fit with a marker, never written whole past the cap.
        // Room leaves space for the rotation marker too, so marker
        // plus truncated line still fit the hard cap together.
        var bytes = Encoding.UTF8.GetByteCount(line);
        if (bytes > EngineConstants.LogCapBytes - 128)
        {
            var marker = " <line truncated at log cap>\n";
            var room = EngineConstants.LogCapBytes - 128
                - Encoding.UTF8.GetByteCount(marker);
            var cut = line;
            while (Encoding.UTF8.GetByteCount(cut) > room)
            {
                cut = cut[..(cut.Length / 2)];
            }
            // Grow back to the largest fitting prefix, char by char
            // is too slow on a huge line; binary search the length.
            var lo = cut.Length;
            var hi = line.Length;
            while (lo < hi)
            {
                var mid = lo + (hi - lo + 1) / 2;
                if (Encoding.UTF8.GetByteCount(line.AsSpan(0, mid)) <= room)
                {
                    lo = mid;
                }
                else
                {
                    hi = mid - 1;
                }
            }
            line = line[..lo] + marker;
            bytes = Encoding.UTF8.GetByteCount(line);
        }
        return (line, bytes);
    }

    // Cap 512 KB total, one file, hard. When the next line would
    // pass the cap, only enough tail is kept that marker plus tail
    // plus the incoming line fit the cap, dropped at a line boundary
    // with a marker saying so. M6: keepFrom is clamped at zero (a
    // small file plus a huge line made it negative and threw), and
    // only the tail is read, so a pre-existing oversized file is
    // rotated down without loading it whole.
    private void RotateIfNeeded(int incomingBytes)
    {
        var info = new FileInfo(_path);
        if (!info.Exists || info.Length + incomingBytes <= EngineConstants.LogCapBytes)
        {
            return;
        }
        var marker = Encoding.UTF8.GetBytes(
            $"{DateTimeOffset.Now:yyyy-MM-ddTHH:mm:ss.fffzzz} [log] older lines dropped at 512 KB cap\n");
        var keepBytes = Math.Max(0,
            EngineConstants.LogCapBytes - incomingBytes - marker.Length);
        keepBytes = Math.Min(keepBytes, EngineConstants.LogCapBytes / 2);
        var tail = Array.Empty<byte>();
        if (keepBytes > 0 && info.Length > 0)
        {
            var take = (int)Math.Min(info.Length, keepBytes + 1L);
            tail = new byte[take];
            using var read = new FileStream(_path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite);
            read.Seek(info.Length - take, SeekOrigin.Begin);
            var offset = 0;
            while (offset < take)
            {
                var readNow = read.Read(tail, offset, take - offset);
                if (readNow == 0)
                {
                    break;
                }
                offset += readNow;
            }
            if (offset < take)
            {
                Array.Resize(ref tail, offset);
            }
            // Drop the partial first line of the tail.
            var firstNewline = Array.IndexOf(tail, (byte)'\n');
            if (info.Length > take && firstNewline >= 0)
            {
                tail = tail[(firstNewline + 1)..];
            }
            else if (info.Length > take)
            {
                tail = Array.Empty<byte>();
            }
        }
        using var stream = new FileStream(_path, FileMode.Create, FileAccess.Write, FileShare.Read);
        stream.Write(marker, 0, marker.Length);
        stream.Write(tail, 0, tail.Length);
        _fileLength = marker.Length + tail.Length;
    }

    /// <summary>
    /// Strict redaction, applied to every line including core output.
    /// Order matters: whole config links first, then the credential
    /// shapes inside anything that remains.
    /// </summary>
    public static string Redact(string text)
    {
        if (string.IsNullOrEmpty(text))
        {
            return string.Empty;
        }
        // Fast path, correctness first: every regex below needs a
        // trigger shape in the text, and a regex whose trigger is
        // absent cannot match, so it is skipped. One scan collects
        // the triggers; routine core lines (a level, a timestamp,
        // a short fact) then pay the scan, not ten regex passes.
        // Escape or control bytes are the exception: removing
        // them can join fragments into a credential shape that
        // was not contiguous before ("pa" + escape + "ssword="),
        // so their presence runs the whole chain exactly as
        // before. The other replacements insert <...> tokens,
        // which break joins instead of making them.
        var escOrControl = false;
        var hasAt = false;
        var hasEq = false;
        var hasColon = false;
        var hasQuote = false;
        var hasDash = false;
        var hasQuerySep = false;
        var run = 0;
        var longRun = false;
        foreach (var c in text)
        {
            if ((c < ' ' && c != '\t') || c == '\x7f')
            {
                escOrControl = true;
            }
            switch (c)
            {
                case '@': hasAt = true; break;
                case '=': hasEq = true; break;
                case ':': hasColon = true; break;
                case '"': hasQuote = true; break;
                case '-': hasDash = true; break;
                case '?':
                case '&':
                case '#': hasQuerySep = true; break;
            }
            // LongSecret's character class; a 40-plus run is a
            // necessary condition for that regex to match.
            if (c is >= 'A' and <= 'Z' or >= 'a' and <= 'z'
                or >= '0' and <= '9' or '+' or '/' or '=' or '_' or '-')
            {
                if (++run >= 40)
                {
                    longRun = true;
                }
            }
            else
            {
                run = 0;
            }
        }
        var hasSchemeSep = text.Contains("://", StringComparison.Ordinal);
        // Credential keyword stems: "pass" covers password,
        // passwd and pass; "token" covers the access and refresh
        // forms; "private", "public" and "short" cover their
        // key and id forms. A stem inside an innocent word only
        // costs the regex, never correctness.
        var keyword = (hasEq || hasColon)
            && (ContainsAny(text, "pass", "pwd", "token", "secret",
                    "auth", "psk", "private", "public", "short", "sid")
                || ContainsAny(text, "uuid"));
        var result = text;
        if (escOrControl)
        {
            result = AnsiRegex().Replace(result, string.Empty);
            result = ControlCharRegex().Replace(result, " ");
            result = ConfigLinkRegex().Replace(result, "<config-link>");
            result = HttpsPathKeywordRegex().Replace(result, "$1<redacted>");
            result = HttpsPathTokenRegex().Replace(result, "$1<redacted>");
            result = UuidRegex().Replace(result, "<uuid>");
            result = UrlUserinfoRegex().Replace(result, "$1<userinfo>@");
            result = BearerRegex().Replace(result, "$1<redacted>");
            result = CredentialQueryRegex().Replace(result, "$1<redacted>");
            result = CredentialJsonRegex().Replace(result, "$1<redacted>$2");
            result = CredentialBareRegex().Replace(result, "$1<redacted>");
            result = LongSecretRegex().Replace(result, "<secret>");
            return result;
        }
        if (hasSchemeSep)
        {
            result = ConfigLinkRegex().Replace(result, "<config-link>");
            // https is not a config scheme, so the whole link
            // survives above; its path can still carry the
            // subscription token as a bare segment.
            result = HttpsPathKeywordRegex().Replace(result, "$1<redacted>");
            result = HttpsPathTokenRegex().Replace(result, "$1<redacted>");
        }
        if (hasDash && text.Length >= 36)
        {
            result = UuidRegex().Replace(result, "<uuid>");
        }
        if (hasSchemeSep && hasAt)
        {
            result = UrlUserinfoRegex().Replace(result, "$1<userinfo>@");
        }
        if (text.Contains("bearer", StringComparison.OrdinalIgnoreCase))
        {
            result = BearerRegex().Replace(result, "$1<redacted>");
        }
        // Query keys also include bare key and id, which are too
        // common as substrings to gate on alone; the anchored
        // forms are the necessary shapes.
        if (hasQuerySep && hasEq
            && (keyword || ContainsAny(text, "key=", "id=")))
        {
            result = CredentialQueryRegex().Replace(result, "$1<redacted>");
        }
        if (hasQuote && (hasEq || hasColon) && keyword)
        {
            result = CredentialJsonRegex().Replace(result, "$1<redacted>$2");
        }
        if ((hasEq || hasColon) && keyword)
        {
            result = CredentialBareRegex().Replace(result, "$1<redacted>");
        }
        if (longRun)
        {
            result = LongSecretRegex().Replace(result, "<secret>");
        }
        return result;
    }

    private static bool ContainsAny(string text, params string[] stems)
    {
        foreach (var stem in stems)
        {
            if (text.Contains(stem, StringComparison.OrdinalIgnoreCase))
            {
                return true;
            }
        }
        return false;
    }

    [GeneratedRegex("\x1b\\[[0-9;]*[A-Za-z]", RegexOptions.CultureInvariant)]
    private static partial Regex AnsiRegex();

    [GeneratedRegex("[\\x00-\\x08\\x0a-\\x1f\\x7f]", RegexOptions.CultureInvariant)]
    private static partial Regex ControlCharRegex();

    // A subscription config link carries its credential in the link
    // itself; the whole link goes, remark included. hy2 is the
    // hysteria2 alias configs actually ship with (M6).
    [GeneratedRegex(@"(?i)\b(?:vless|vmess|trojan|ss|ssr|hy2|hysteria2?|tuic|anytls|wireguard|socks5h?|http)://\S+",
        RegexOptions.CultureInvariant)]
    private static partial Regex ConfigLinkRegex();

    // Token as an https path segment after a credential word:
    // /sub/<token>, /token/<token>. The value class keeps dots,
    // so a JWT-shaped value goes whole.
    [GeneratedRegex(@"(?i)(https://[^\s/""'<>]+(?:/[^\s/""'<>]*?)?/(?:token|access[_-]?token|refresh[_-]?token|auth|secret|key|api[_-]?key|sub|subscription)/)[^\s/""'<>?#]+",
        RegexOptions.CultureInvariant)]
    private static partial Regex HttpsPathKeywordRegex();

    // Bare tokenish https path segment: 12 plus letters and
    // digits with at least one of each, no dot, so file names
    // and version segments survive while subscription tokens
    // and hex keys do not.
    [GeneratedRegex(@"(?i)(https://[^\s/""'<>]+(?:/[^\s/""'<>]*?)?/)(?=[A-Za-z0-9_-]*[0-9])(?=[A-Za-z0-9_-]*[A-Za-z])[A-Za-z0-9_-]{12,}(?=/|\?|#|\s|$|[""'<>])",
        RegexOptions.CultureInvariant)]
    private static partial Regex HttpsPathTokenRegex();

    [GeneratedRegex(@"\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b",
        RegexOptions.CultureInvariant)]
    private static partial Regex UuidRegex();

    [GeneratedRegex(@"([a-zA-Z][a-zA-Z0-9+.-]*://)[^/@\s:]+(?::[^/@\s]*)?@",
        RegexOptions.CultureInvariant)]
    private static partial Regex UrlUserinfoRegex();

    // Authorization bearer tokens and their kin, M6.
    [GeneratedRegex(@"(?i)\b(bearer\s+)[A-Za-z0-9._~+/=-]{8,}",
        RegexOptions.CultureInvariant)]
    private static partial Regex BearerRegex();

    [GeneratedRegex(@"(?i)([?&#](?:password|passwd|pwd|pass|token|access[_-]?token|refresh[_-]?token|key|secret|auth|uuid|id|psk|private[_-]?key|public[_-]?key|short[_-]?id|sid)=)[^&\s""']+",
        RegexOptions.CultureInvariant)]
    private static partial Regex CredentialQueryRegex();

    [GeneratedRegex(@"(?i)(""?(?:password|passwd|pwd|pass|token|access[_-]?token|refresh[_-]?token|secret|auth|uuid|psk|private[_-]?key|public[_-]?key|short[_-]?id|sid)""?\s*[:=]\s*"")[^""]*("")",
        RegexOptions.CultureInvariant)]
    private static partial Regex CredentialJsonRegex();

    // Bare assignments outside JSON and query strings, M6:
    // password=hunter2, shortId: ab12, token: xyz in a core line.
    [GeneratedRegex(@"(?i)\b((?:password|passwd|pwd|pass|token|access[_-]?token|refresh[_-]?token|secret|auth|psk|private[_-]?key|public[_-]?key|short[_-]?id|sid)\s*[:=]\s*)[^\s"",}\]]+",
        RegexOptions.CultureInvariant)]
    private static partial Regex CredentialBareRegex();

    // Long base64 or hex runs are key material until proven otherwise.
    // Short hashes and version strings survive; 40 plus chars do not.
    [GeneratedRegex(@"\b[A-Za-z0-9+/=_-]{40,}\b", RegexOptions.CultureInvariant)]
    private static partial Regex LongSecretRegex();

    public void Dispose()
    {
        lock (_gate)
        {
            if (_disposed)
            {
                return;
            }
            _disposed = true;
            // The batch and any thinned-duplicate count land
            // before the log closes; a shutdown that drops the
            // last routine lines would hide exactly the tail a
            // user shares after a failure.
            if (_suppressed > 0)
            {
                AppendLocked(BuildLine("log",
                    $"identical routine line from [{_suppressedSource}] repeated {_suppressed} more times, thinned"));
                _suppressed = 0;
                _suppressedSource = null;
            }
        }
        Flush();
    }
}
