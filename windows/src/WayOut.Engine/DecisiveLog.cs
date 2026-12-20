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
    private readonly object _gate = new();
    private readonly string _path;
    private readonly Dictionary<string, DateTimeOffset> _lastTick = new();
    private bool _disposed;

    public DecisiveLog(string path)
    {
        _path = path;
        Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(path))!);
    }

    /// <summary>
    /// First line of a session: exact build, core versions from pins,
    /// seed and cache age, timezone offset. Ages are supplied by the
    /// caller; unknown is written as unknown, never guessed.
    /// </summary>
    public void Header(string build, string seedAge, string cacheAge)
    {
        var offset = DateTimeOffset.Now.Offset;
        Write("header",
            $"build={build} aether={EngineConstants.AetherVersion} xray={EngineConstants.XrayVersion} " +
            $"seedAge={seedAge} cacheAge={cacheAge} tzOffset={offset:hh\\:mm} " +
            $"os={Environment.OSVersion.VersionString}");
    }

    /// <summary>
    /// One incident line naming the layer that failed with every leg the
    /// caller measured, as key=value pairs. This line is the verdict a
    /// shared log is judged by, so legs are never dropped to save space.
    /// </summary>
    public void Incident(string layer, params (string Key, string Value)[] legs)
    {
        var text = string.Join(' ', legs.Select(leg => $"{leg.Key}={leg.Value}"));
        Write("incident", $"layer={layer} {text}");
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

    public void Write(string source, string message)
    {
        var line = string.Create(CultureInfo.InvariantCulture,
            $"{DateTimeOffset.Now:yyyy-MM-ddTHH:mm:ss.fffzzz} [{Redact(source)}] {Redact(message)}\n");
        // Hard cap, M6: one line longer than the whole cap is cut to
        // fit with a marker, never written whole past the cap.
        // Room leaves space for the rotation marker too, so marker
        // plus truncated line still fit the hard cap together.
        if (Encoding.UTF8.GetByteCount(line) > EngineConstants.LogCapBytes - 128)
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
        }
        lock (_gate)
        {
            if (_disposed)
            {
                return;
            }
            try
            {
                RotateIfNeeded(Encoding.UTF8.GetByteCount(line));
                File.AppendAllText(_path, line, new UTF8Encoding(false));
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                // Logging must never kill the connection it describes.
            }
        }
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
    }

    /// <summary>
    /// Strict redaction, applied to every line including core output.
    /// Order matters: whole config links first, then the credential
    /// shapes inside anything that remains.
    /// </summary>
    public static string Redact(string text)
    {
        // Control characters first, M6: a core line carrying escape
        // or carriage-return bytes must not forge log lines or hide
        // text in a shared export. Tab survives, the rest become
        // spaces, and ANSI colour sequences go whole.
        var result = AnsiRegex().Replace(text ?? string.Empty, string.Empty);
        result = ControlCharRegex().Replace(result, " ");
        result = ConfigLinkRegex().Replace(result, "<config-link>");
        result = UuidRegex().Replace(result, "<uuid>");
        result = UrlUserinfoRegex().Replace(result, "$1<userinfo>@");
        result = BearerRegex().Replace(result, "$1<redacted>");
        result = CredentialQueryRegex().Replace(result, "$1<redacted>");
        result = CredentialJsonRegex().Replace(result, "$1<redacted>$2");
        result = CredentialBareRegex().Replace(result, "$1<redacted>");
        result = LongSecretRegex().Replace(result, "<secret>");
        return result;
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

    [GeneratedRegex(@"(?i)([?&](?:password|passwd|pwd|pass|token|access[_-]?token|refresh[_-]?token|key|secret|auth|uuid|id|psk|private[_-]?key|public[_-]?key|short[_-]?id|sid)=)[^&\s""']+",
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
            _disposed = true;
        }
    }
}
