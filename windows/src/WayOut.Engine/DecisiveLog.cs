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
            $"{DateTimeOffset.Now:yyyy-MM-ddTHH:mm:ss.fffzzz} [{source}] {Redact(message)}\n");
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

    // Cap 512 KB total, one file. When the next line would pass the cap,
    // the oldest half is dropped at a line boundary and a marker says so,
    // so a shared log never silently pretends to be complete.
    private void RotateIfNeeded(int incomingBytes)
    {
        var info = new FileInfo(_path);
        if (!info.Exists || info.Length + incomingBytes <= EngineConstants.LogCapBytes)
        {
            return;
        }
        var bytes = File.ReadAllBytes(_path);
        var keepFrom = bytes.Length - EngineConstants.LogCapBytes / 2;
        while (keepFrom < bytes.Length && bytes[keepFrom] != (byte)'\n')
        {
            keepFrom++;
        }
        keepFrom = Math.Min(keepFrom + 1, bytes.Length);
        var marker = Encoding.UTF8.GetBytes(
            $"{DateTimeOffset.Now:yyyy-MM-ddTHH:mm:ss.fffzzz} [log] older lines dropped at 512 KB cap\n");
        using var stream = new FileStream(_path, FileMode.Create, FileAccess.Write, FileShare.Read);
        stream.Write(marker, 0, marker.Length);
        stream.Write(bytes, keepFrom, bytes.Length - keepFrom);
    }

    /// <summary>
    /// Strict redaction, applied to every line including core output.
    /// Order matters: whole config links first, then the credential
    /// shapes inside anything that remains.
    /// </summary>
    public static string Redact(string text)
    {
        var result = ConfigLinkRegex().Replace(text, "<config-link>");
        result = UuidRegex().Replace(result, "<uuid>");
        result = UrlUserinfoRegex().Replace(result, "$1<userinfo>@");
        result = CredentialQueryRegex().Replace(result, "$1<redacted>");
        result = CredentialJsonRegex().Replace(result, "$1<redacted>$2");
        result = LongSecretRegex().Replace(result, "<secret>");
        return result;
    }

    // A subscription config link carries its credential in the link
    // itself; the whole link goes, remark included.
    [GeneratedRegex(@"(?i)\b(?:vless|vmess|trojan|ss|ssr|hysteria2?|tuic|wireguard|socks5?)://\S+",
        RegexOptions.CultureInvariant)]
    private static partial Regex ConfigLinkRegex();

    [GeneratedRegex(@"\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b",
        RegexOptions.CultureInvariant)]
    private static partial Regex UuidRegex();

    [GeneratedRegex(@"([a-zA-Z][a-zA-Z0-9+.-]*://)[^/@\s:]+(?::[^/@\s]*)?@",
        RegexOptions.CultureInvariant)]
    private static partial Regex UrlUserinfoRegex();

    [GeneratedRegex(@"(?i)([?&](?:password|passwd|pwd|token|key|secret|auth|uuid|id|psk|private[_-]?key)=)[^&\s""']+",
        RegexOptions.CultureInvariant)]
    private static partial Regex CredentialQueryRegex();

    [GeneratedRegex(@"(?i)(""?(?:password|passwd|pwd|token|secret|auth|uuid|psk|private[_-]?key|public[_-]?key)""?\s*[:=]\s*"")[^""]*("")",
        RegexOptions.CultureInvariant)]
    private static partial Regex CredentialJsonRegex();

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
