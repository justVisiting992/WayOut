// WayOut original, plan section 5 elevation adaptation. PattN
// elevates the whole GUI (ProcUtils.RebootAsAdmin, Verb runas, read
// 2026-12-20); WayOut GUI never elevates. A small helper elevates
// only for TUN, WFP and machine writes, over a named pipe with a
// strict operation whitelist: no shell, no arbitrary paths, no
// network. State paths resolve per-user in the GUI before the helper
// is asked, so a different admin account cannot split config, proxy
// or autostart.
//
// Wire shape: one JSON object per line, request and reply, bounded
// length both ways. The whitelist is the enum below; anything else,
// unknown fields included, is refused by name.
//
// Session auth (M6): the GUI generates a per-launch nonce and a
// per-launch pipe name and passes them to the helper on its command
// line (runas road) or environment (already-admin road). Neither
// side ever sends the nonce on the pipe: a squatter who received it
// could replay it to the real helper. Instead both sides prove
// possession with HMAC-SHA256 over a fresh challenge from the peer
// (Hello, then Authenticate). Until Authenticate passes, every
// other operation is refused. Paths in requests must sit under the
// install root (derived by the helper from its own exe location,
// never caller-supplied) or the state root bound at launch; UNC,
// device paths, traversal, alternate data streams, reserved names
// and non-exe core paths refuse. The TUN interface LUID is not
// trusted from the caller either: the helper discovers the adapter
// itself and a caller value that disagrees refuses.

using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace WayOut.Windows;

public enum HelperOp
{
    Hello,
    Authenticate,
    Ping,
    InstallKillSwitch,
    RemoveKillSwitch,
    SweepKillSwitch,
    StartTunCore,
    StopTunCore,
    Status,
    Shutdown,
}

public sealed record HelperRequest(
    HelperOp Op,
    string? XrayPath = null,
    string? AetherPath = null,
    string? ConfigPath = null,
    ulong? TunInterfaceLuid = null,
    string? Challenge = null,
    string? Proof = null);

public sealed record HelperReply(
    bool Ok,
    string Message,
    IReadOnlyList<ulong>? FilterIds = null,
    int? CorePid = null,
    string? Challenge = null,
    string? Proof = null,
    int? CoreExitCode = null);

/// <summary>Roots a request path may live under. InstallRoot comes
/// from the helper's own location; StateRoot is bound at launch.</summary>
public sealed record HelperPathRoots(string InstallRoot, string StateRoot);

public static class HelperAuth
{
    public const int NonceBytes = 32;
    public const int ChallengeBytes = 16;

    public static string NewNonce() => Hex(RandomNumberGenerator.GetBytes(NonceBytes));

    public static string NewChallenge() =>
        Hex(RandomNumberGenerator.GetBytes(ChallengeBytes));

    /// <summary>Per-launch pipe name: a squatter cannot pre-create a
    /// name it has not seen, and the handshake covers the race after
    /// launch.</summary>
    public static string NewPipeName() =>
        HelperProtocol.PipeName + "." +
        Hex(RandomNumberGenerator.GetBytes(8));

    public static bool IsPipeName(string? name) =>
        name is not null &&
        name.StartsWith(HelperProtocol.PipeName + ".", StringComparison.Ordinal) &&
        IsHex(name[(HelperProtocol.PipeName.Length + 1)..], 16);

    public static bool IsNonce(string? nonce) => IsHex(nonce, NonceBytes * 2);

    public static bool IsChallenge(string? challenge) =>
        IsHex(challenge, ChallengeBytes * 2);

    public static bool IsProof(string? proof) => IsHex(proof, 64);

    /// <summary>Proof of nonce possession for one role and one fresh
    /// challenge. Roles keep a helper proof from being replayed back
    /// as a client proof.</summary>
    public static string Proof(string nonceHex, string role, string challengeHex)
    {
        var key = Convert.FromHexString(nonceHex);
        var message = Encoding.UTF8.GetBytes($"wayout-helper-v1:{role}:{challengeHex}");
        return Hex(HMACSHA256.HashData(key, message));
    }

    public static bool Verify(string nonceHex, string role, string challengeHex, string? proof)
    {
        if (!IsNonce(nonceHex) || !IsChallenge(challengeHex) || !IsProof(proof))
        {
            return false;
        }
        var expected = Convert.FromHexString(Proof(nonceHex, role, challengeHex));
        var actual = Convert.FromHexString(proof!);
        return CryptographicOperations.FixedTimeEquals(expected, actual);
    }

    private static string Hex(byte[] bytes) =>
        Convert.ToHexString(bytes).ToLowerInvariant();

    private static bool IsHex(string? value, int length) =>
        value is not null && value.Length == length && value.All(Uri.IsHexDigit);
}

/// <summary>Helper session ordering, pure so tests pin every leg.
/// Filters rise before the core and fall only after it stops:
/// StartTunCore from Idle would leak before the block exists, and
/// RemoveKillSwitch while the core runs is the fail-open window.
/// Shutdown with filters up is allowed on purpose (blocking hold);
/// shutdown with the core running is not, stop it explicitly.</summary>
public enum HelperSessionState
{
    Idle,
    KillSwitchUp,
    TunRunning,
}

public static class HelperOrdering
{
    public static (bool Allowed, HelperSessionState Next, string Refusal) Decide(
        HelperSessionState state, HelperOp op) => (state, op) switch
    {
        (_, HelperOp.Hello or HelperOp.Authenticate or HelperOp.Ping
            or HelperOp.Status) => (true, state, ""),
        (HelperSessionState.Idle, HelperOp.InstallKillSwitch) =>
            (true, HelperSessionState.KillSwitchUp, ""),
        (HelperSessionState.KillSwitchUp, HelperOp.InstallKillSwitch) =>
            (true, HelperSessionState.KillSwitchUp, ""),
        (HelperSessionState.TunRunning, HelperOp.InstallKillSwitch) =>
            (true, HelperSessionState.TunRunning, ""),
        (HelperSessionState.KillSwitchUp, HelperOp.StartTunCore) =>
            (true, HelperSessionState.TunRunning, ""),
        (HelperSessionState.Idle, HelperOp.StartTunCore) =>
            (false, state, "kill switch must be up before the TUN core starts"),
        (HelperSessionState.TunRunning, HelperOp.StartTunCore) =>
            (false, state, "TUN core already running"),
        (HelperSessionState.TunRunning, HelperOp.StopTunCore) =>
            (true, HelperSessionState.KillSwitchUp, ""),
        (_, HelperOp.StopTunCore) => (true, state, ""),
        (HelperSessionState.KillSwitchUp, HelperOp.RemoveKillSwitch) =>
            (true, HelperSessionState.Idle, ""),
        (HelperSessionState.Idle, HelperOp.RemoveKillSwitch) =>
            (true, HelperSessionState.Idle, ""),
        (HelperSessionState.TunRunning, HelperOp.RemoveKillSwitch) =>
            (false, state, "stop the TUN core before removing the kill switch"),
        (HelperSessionState.Idle, HelperOp.SweepKillSwitch) =>
            (true, HelperSessionState.Idle, ""),
        (_, HelperOp.SweepKillSwitch) =>
            (false, state, "sweep is a recovery road, not a live-session road"),
        (HelperSessionState.TunRunning, HelperOp.Shutdown) =>
            (false, state, "stop the TUN core before shutdown"),
        (_, HelperOp.Shutdown) => (true, state, ""),
        _ => (false, state, "operation is not on the whitelist"),
    };

    /// <summary>Core death drops the session back to filters-up,
    /// never to Idle: the block holds across the crash.</summary>
    public static HelperSessionState OnCoreExit(HelperSessionState state) =>
        state == HelperSessionState.TunRunning
            ? HelperSessionState.KillSwitchUp
            : state;
}

public static class HelperProtocol
{
    public const string PipeName = "WayOut.Helper.v1";

    /// <summary>One line, either direction, never more. Requests and
    /// replies are small; an unbounded line is a memory attack on an
    /// elevated process.</summary>
    public const int MaxLineBytes = 16 * 1024;

    private static readonly JsonSerializerOptions Json = new()
    {
        Converters = { new JsonStringEnumConverter() },
        MaxDepth = 8,
    };

    private static readonly string[] RequestFields =
        ["Op", "XrayPath", "AetherPath", "ConfigPath", "TunInterfaceLuid",
         "Challenge", "Proof"];

    public static string Encode(HelperRequest request) =>
        JsonSerializer.Serialize(request, Json);

    public static string Encode(HelperReply reply) =>
        JsonSerializer.Serialize(reply, Json);

    /// <summary>Read one newline-terminated line with a hard cap.
    /// Null on clean EOF before any byte. Throws
    /// InvalidDataException past the cap; the caller closes the
    /// pipe, since the stream is desynced from there.</summary>
    public static async Task<string?> ReadBoundedLineAsync(
        Stream stream, CancellationToken ct = default)
    {
        var buffer = new List<byte>(256);
        var one = new byte[1];
        while (true)
        {
            var read = await stream.ReadAsync(one.AsMemory(0, 1), ct);
            if (read == 0)
            {
                return buffer.Count == 0
                    ? null
                    : Encoding.UTF8.GetString(buffer.ToArray());
            }
            if (one[0] == (byte)'\n')
            {
                if (buffer.Count > 0 && buffer[^1] == (byte)'\r')
                {
                    buffer.RemoveAt(buffer.Count - 1);
                }
                return Encoding.UTF8.GetString(buffer.ToArray());
            }
            buffer.Add(one[0]);
            if (buffer.Count > MaxLineBytes)
            {
                throw new InvalidDataException(
                    $"pipe line over {MaxLineBytes} bytes refused");
            }
        }
    }

    public static async Task WriteLineAsync(
        Stream stream, string line, CancellationToken ct = default)
    {
        var bytes = Encoding.UTF8.GetBytes(line + "\n");
        if (bytes.Length > MaxLineBytes)
        {
            throw new InvalidDataException("outgoing pipe line too long");
        }
        await stream.WriteAsync(bytes, ct);
        await stream.FlushAsync(ct);
    }

    /// <summary>Parse plus whitelist validation against the launch
    /// roots. A request that fails here never reaches an operation.
    /// Returned paths are normalized; callers use those, not the raw
    /// strings.</summary>
    public static bool TryParse(
        string line, HelperPathRoots roots,
        out HelperRequest request, out string refusal)
    {
        request = new HelperRequest(HelperOp.Ping);
        refusal = "";
        if (line.Length > MaxLineBytes)
        {
            refusal = "request line too long";
            return false;
        }
        try
        {
            using var doc = JsonDocument.Parse(line,
                new JsonDocumentOptions { MaxDepth = 8 });
            if (doc.RootElement.ValueKind != JsonValueKind.Object)
            {
                refusal = "request is not a JSON object";
                return false;
            }
            var seen = new HashSet<string>(StringComparer.Ordinal);
            foreach (var property in doc.RootElement.EnumerateObject())
            {
                if (!RequestFields.Contains(property.Name) || !seen.Add(property.Name))
                {
                    refusal = $"field {property.Name} is not on the whitelist";
                    return false;
                }
            }
        }
        catch (JsonException)
        {
            refusal = "request is not valid JSON";
            return false;
        }
        HelperRequest? parsed;
        try
        {
            parsed = JsonSerializer.Deserialize<HelperRequest>(line, Json);
        }
        catch (JsonException)
        {
            // An unknown operation name fails enum conversion here,
            // before the whitelist check below can name it.
            refusal = "request is not valid JSON or operation " +
                "is not on the whitelist";
            return false;
        }
        if (parsed is null || !Enum.IsDefined(parsed.Op))
        {
            refusal = "operation is not on the whitelist";
            return false;
        }

        // Field discipline per operation: a field an operation does
        // not need is refused, not ignored.
        var needsCores = parsed.Op == HelperOp.InstallKillSwitch;
        var needsTun = parsed.Op == HelperOp.StartTunCore;
        if (parsed.Op == HelperOp.Hello)
        {
            if (!HelperAuth.IsChallenge(parsed.Challenge) ||
                parsed.Proof is not null || HasPaths(parsed))
            {
                refusal = "hello needs exactly one fresh challenge";
                return false;
            }
            request = parsed;
            return true;
        }
        if (parsed.Op == HelperOp.Authenticate)
        {
            if (!HelperAuth.IsProof(parsed.Proof) ||
                parsed.Challenge is not null || HasPaths(parsed))
            {
                refusal = "authenticate needs exactly one proof";
                return false;
            }
            request = parsed;
            return true;
        }
        if (parsed.Challenge is not null || parsed.Proof is not null)
        {
            refusal = "challenge and proof belong to the handshake only";
            return false;
        }
        if (parsed.TunInterfaceLuid is not null && !needsCores)
        {
            refusal = "interface LUID belongs to kill switch install only";
            return false;
        }
        if (parsed.AetherPath is not null && !needsCores)
        {
            refusal = "aether path belongs to kill switch install only";
            return false;
        }
        if (parsed.ConfigPath is not null && !needsTun)
        {
            refusal = "config path belongs to TUN core start only";
            return false;
        }
        if (parsed.XrayPath is not null && !needsCores && !needsTun)
        {
            refusal = "xray path belongs to kill switch or TUN core only";
            return false;
        }
        if (needsCores && (parsed.XrayPath is null || parsed.AetherPath is null))
        {
            refusal = "kill switch needs both core paths";
            return false;
        }
        if (needsTun && (parsed.XrayPath is null || parsed.ConfigPath is null))
        {
            refusal = "TUN core needs xray path and config path";
            return false;
        }

        string? xray = null, aether = null, config = null;
        if (parsed.XrayPath is not null &&
            !TryValidateExePath(parsed.XrayPath, roots, out xray, out refusal))
        {
            return false;
        }
        if (parsed.AetherPath is not null &&
            !TryValidateExePath(parsed.AetherPath, roots, out aether, out refusal))
        {
            return false;
        }
        if (parsed.ConfigPath is not null &&
            !TryValidateConfigPath(parsed.ConfigPath, roots, out config, out refusal))
        {
            return false;
        }
        request = parsed with
        {
            XrayPath = xray,
            AetherPath = aether,
            ConfigPath = config,
        };
        return true;
    }

    private static bool HasPaths(HelperRequest request) =>
        request.XrayPath is not null || request.AetherPath is not null ||
        request.ConfigPath is not null || request.TunInterfaceLuid is not null;

    /// <summary>Core exes live under install or state, end in .exe,
    /// and pass the plain-path rules below.</summary>
    public static bool TryValidateExePath(
        string path, HelperPathRoots roots, out string? normalized, out string refusal)
    {
        normalized = null;
        if (!TryNormalizeWindowsPath(path, out var clean, out refusal))
        {
            return false;
        }
        if (!clean.EndsWith(".exe", StringComparison.OrdinalIgnoreCase))
        {
            refusal = "core path refused: not an .exe";
            return false;
        }
        if (!IsUnderRoot(clean, roots.InstallRoot) &&
            !IsUnderRoot(clean, roots.StateRoot))
        {
            refusal = "core path refused: outside install and state roots";
            return false;
        }
        normalized = clean;
        return true;
    }

    /// <summary>The TUN config is generated state, so state root
    /// only, .json only.</summary>
    public static bool TryValidateConfigPath(
        string path, HelperPathRoots roots, out string? normalized, out string refusal)
    {
        normalized = null;
        if (!TryNormalizeWindowsPath(path, out var clean, out refusal))
        {
            return false;
        }
        if (!clean.EndsWith(".json", StringComparison.OrdinalIgnoreCase))
        {
            refusal = "config path refused: not a .json";
            return false;
        }
        if (!IsUnderRoot(clean, roots.StateRoot))
        {
            refusal = "config path refused: outside the state root";
            return false;
        }
        normalized = clean;
        return true;
    }

    /// <summary>Validate a root itself (launch-bound state root, or
    /// the helper's own install root).</summary>
    public static bool TryValidateRoot(
        string path, out string? normalized, out string refusal)
    {
        normalized = null;
        if (!TryNormalizeWindowsPath(path, out var clean, out refusal))
        {
            return false;
        }
        // A bare drive root as a state or install root would make
        // the under-root check meaningless.
        if (clean.Length <= 3)
        {
            refusal = "root refused: too broad";
            return false;
        }
        normalized = clean;
        return true;
    }

    /// <summary>Plain absolute Windows path, checked as text so the
    /// rules are testable anywhere: drive-letter absolute only, no
    /// UNC, no device namespace, no forward slashes, no traversal or
    /// dot segments, no alternate data stream colon, no trailing dot
    /// or space segment, no reserved device name, no shell or
    /// wildcard characters.</summary>
    public static bool TryNormalizeWindowsPath(
        string path, out string normalized, out string refusal)
    {
        normalized = "";
        refusal = "";
        if (string.IsNullOrWhiteSpace(path) || path.Length > 1024)
        {
            refusal = "path refused: empty or too long";
            return false;
        }
        if (path.IndexOfAny(['*', '?', '"', '|', '<', '>', '&', ';', '/',
                '\n', '\r', '\0']) >= 0 || path.Any(char.IsControl))
        {
            refusal = "path refused: not a plain absolute path";
            return false;
        }
        if (path.Length < 3 || !char.IsAsciiLetter(path[0]) ||
            path[1] != ':' || path[2] != '\\')
        {
            refusal = "path refused: not a plain absolute path";
            return false;
        }
        // Any further colon is an alternate data stream or a second
        // drive trick.
        if (path.IndexOf(':', 2) >= 0)
        {
            refusal = "path refused: alternate data stream";
            return false;
        }
        var segments = path[3..].Split('\\');
        foreach (var segment in segments)
        {
            if (segment.Length == 0 || segment is "." or ".." ||
                segment.EndsWith('.') || segment.EndsWith(' '))
            {
                refusal = "path refused: traversal or empty segment";
                return false;
            }
            var stem = segment.Split('.')[0];
            if (ReservedNames.Contains(stem))
            {
                refusal = "path refused: reserved device name";
                return false;
            }
        }
        normalized = path[..2].ToUpperInvariant() + "\\" +
            string.Join("\\", segments);
        return true;
    }

    private static readonly HashSet<string> ReservedNames =
        new(StringComparer.OrdinalIgnoreCase)
        {
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7",
            "COM8", "COM9", "LPT1", "LPT2", "LPT3", "LPT4", "LPT5",
            "LPT6", "LPT7", "LPT8", "LPT9",
        };

    /// <summary>Segment-wise under-root, case-insensitive, root
    /// itself does not count as a file under it.</summary>
    public static bool IsUnderRoot(string normalizedPath, string root)
    {
        if (!TryNormalizeWindowsPath(root, out var cleanRoot, out _))
        {
            return false;
        }
        return normalizedPath.Length > cleanRoot.Length &&
            normalizedPath.StartsWith(cleanRoot + "\\",
                StringComparison.OrdinalIgnoreCase);
    }

    public static bool TryParseReply(string line, out HelperReply reply)
    {
        try
        {
            if (line.Length > MaxLineBytes)
            {
                reply = new HelperReply(false, "reply line too long");
                return false;
            }
            reply = JsonSerializer.Deserialize<HelperReply>(line, Json)
                ?? new HelperReply(false, "empty reply");
            return true;
        }
        catch (JsonException)
        {
            reply = new HelperReply(false, "reply is not valid JSON");
            return false;
        }
    }
}
