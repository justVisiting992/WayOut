// SPDX-License-Identifier: AGPL-3.0-only
// WayOut original, plan section 5 elevation adaptation. PattN
// elevates the whole GUI (ProcUtils.RebootAsAdmin, Verb runas, read
// 2026-12-20); WayOut GUI never elevates. A small helper elevates
// only for TUN, WFP and machine writes, over a named pipe with a
// strict operation whitelist: no shell, no arbitrary paths, and
// no network but the outside witness below. State paths resolve
// per-user in the GUI before the helper is asked, so a different admin account cannot split config, proxy
// or autostart.
//
// Wire shape: one JSON object per line, request and reply, bounded
// length both ways. The whitelist is the enum below; anything else,
// unknown fields included, is refused by name.
//
// Session identity (overnight flip): there is no secret. The GUI
// creates the named pipe itself (random per-launch name, one
// instance, FirstPipeInstance, ACL for the launching user plus
// administrators) before it launches the helper elevated, and the
// helper connects as the client. Each side then verifies the
// other by kernel-attested process identity before a single byte
// is read or sent: the GUI requires the pipe client PID to equal
// the launched helper PID (fail closed when that PID is
// unreadable), the helper requires the pipe server PID to equal
// the GUI PID bound at launch, with sibling image and launching
// user SID checked beside it. Pipe name, PIDs, SID and state path
// on the runas command line are public facts nobody can forge
// into either process, so no nonce rides anywhere. Paths in
// requests must sit under the
// install root (derived by the helper from its own exe location,
// never caller-supplied) or the state root bound at launch; UNC,
// device paths, traversal, alternate data streams, reserved names
// and non-exe core paths refuse. The TUN interface LUID is not
// trusted from the caller either: the helper discovers the adapter
// itself and a caller value that disagrees refuses.
//
// Outside witness (OutsideWitness, OutsideProbe): under TUN plus
// kill switch a GUI witness socket is blocked by our own WFP
// filters, which permit only the core app paths, so the helper
// runs the judgement itself; its own exe is the one extra app-id
// permit the install adds, from its own location, never caller
// supplied. The request carries no host, port, bind or path:
// targets are the fixed sequential trio in Engine Witnesses and
// the bind is the physical uplink the helper discovers itself,
// so the whitelist gains no general network road. The ops are
// refused from Idle: filters this helper did not install (a
// stranded set from a crashed session, which does not permit
// this helper) would block the witness and manufacture a dead
// verdict, so no install in this session means the client reads
// Unknown and defers, exactly as the GUI road does today.

using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace WayOut.Windows;

public enum HelperOp
{
    Ping,
    InstallKillSwitch,
    RemoveKillSwitch,
    SweepKillSwitch,
    StartTunCore,
    StopTunCore,
    OutsideWitness,
    OutsideProbe,
    EnsureLanFirewallRule,
    Status,
    Shutdown,
}

public sealed record HelperRequest(
    HelperOp Op,
    string? XrayPath = null,
    string? AetherPath = null,
    string? ConfigPath = null,
    ulong? TunInterfaceLuid = null,
    int? LanListenPort = null,
    string? LanListenAddress = null);

public sealed record HelperReply(
    bool Ok,
    string Message,
    IReadOnlyList<ulong>? FilterIds = null,
    int? CorePid = null,
    int? CoreExitCode = null,
    string? WitnessState = null,
    string? WitnessTarget = null,
    long? WitnessLatencyMs = null,
    string? WitnessAttempts = null);

/// <summary>Roots a request path may live under. InstallRoot comes
/// from the helper's own location; StateRoot is bound at launch.</summary>
public sealed record HelperPathRoots(string InstallRoot, string StateRoot);

/// <summary>Pipe naming and the pure identity decision. The
/// name is a locator, never a secret: pipe names are enumerable,
/// randomness only prevents pre-squatting before the GUI creates
/// its one instance.</summary>
public static class HelperIdentity
{
    public static string NewPipeName() =>
        HelperProtocol.PipeName + "." +
        Convert.ToHexString(
            RandomNumberGenerator.GetBytes(8)).ToLowerInvariant();

    public static bool IsPipeName(string? name) =>
        name is not null &&
        name.StartsWith(HelperProtocol.PipeName + ".", StringComparison.Ordinal) &&
        name.Length == HelperProtocol.PipeName.Length + 17 &&
        name[(HelperProtocol.PipeName.Length + 1)..]
            .All(Uri.IsHexDigit);

    /// <summary>Kernel identity decision, pure so tests pin every
    /// leg. PID equality is the proof and fails closed: an
    /// unreadable or mismatched PID refuses. Image and start time
    /// are corroboration: readable and mismatched refuses,
    /// unreadable (elevated peer, unelevated reader) is unknown,
    /// never a failure on its own.</summary>
    public static bool Matches(
        int expectedPid, uint actualPid,
        string? actualImage, string expectedImage,
        DateTime? expectedStart, DateTime? actualStart)
    {
        if (expectedPid <= 0 || actualPid == 0 ||
            actualPid != (uint)expectedPid)
            return false;
        if (actualImage is not null &&
            !string.Equals(actualImage, expectedImage,
                StringComparison.OrdinalIgnoreCase))
            return false;
        if (expectedStart is { } expected &&
            actualStart is { } actual && actual != expected)
            return false;
        return true;
    }
}

/// <summary>Helper session ordering, pure so tests pin every leg.
/// Filters and core are separate facts: kill switch on means
/// filters rise before the core and fall only after it stops;
/// kill switch off (Android default posture) means the TUN core
/// runs with no filters at all. RemoveKillSwitch while the core
/// runs is the fail-open window in either shape. Shutdown with
/// filters up is allowed on purpose (blocking hold); shutdown
/// with the core running is not, stop it explicitly.</summary>
public enum HelperSessionState
{
    Idle,
    KillSwitchUp,
    TunRunning,
    TunRunningNoFilters,
}

public static class HelperOrdering
{
    public static (bool Allowed, HelperSessionState Next, string Refusal) Decide(
        HelperSessionState state, HelperOp op) => (state, op) switch
    {
        (_, HelperOp.Ping or HelperOp.Status) =>
            (true, state, ""),
        // Firewall rule road: state never moves, allowed in
        // every session shape, because sharing guests ride the
        // supervisor Xray in TUN and SOCKS modes alike and the
        // rule is policy, not session state.
        (_, HelperOp.EnsureLanFirewallRule) => (true, state, ""),
        // Witness only behind filters this helper installed, which
        // permit its exe; from Idle a stranded set could block it
        // into a false dead verdict. State never moves.
        (HelperSessionState.KillSwitchUp or HelperSessionState.TunRunning,
            HelperOp.OutsideWitness or HelperOp.OutsideProbe) =>
            (true, state, ""),
        (_, HelperOp.OutsideWitness or HelperOp.OutsideProbe) =>
            (false, state,
                "outside witness needs the kill switch installed " +
                "by this helper first"),
        (HelperSessionState.Idle, HelperOp.InstallKillSwitch) =>
            (true, HelperSessionState.KillSwitchUp, ""),
        (HelperSessionState.KillSwitchUp, HelperOp.InstallKillSwitch) =>
            (true, HelperSessionState.KillSwitchUp, ""),
        (HelperSessionState.TunRunning, HelperOp.InstallKillSwitch) =>
            (true, HelperSessionState.TunRunning, ""),
        (HelperSessionState.TunRunningNoFilters,
            HelperOp.InstallKillSwitch) =>
            (true, HelperSessionState.TunRunning, ""),
        (HelperSessionState.KillSwitchUp, HelperOp.StartTunCore) =>
            (true, HelperSessionState.TunRunning, ""),
        (HelperSessionState.Idle, HelperOp.StartTunCore) =>
            (true, HelperSessionState.TunRunningNoFilters, ""),
        (HelperSessionState.TunRunning or
            HelperSessionState.TunRunningNoFilters,
            HelperOp.StartTunCore) =>
            (false, state, "TUN core already running"),
        (HelperSessionState.TunRunning, HelperOp.StopTunCore) =>
            (true, HelperSessionState.KillSwitchUp, ""),
        (HelperSessionState.TunRunningNoFilters,
            HelperOp.StopTunCore) =>
            (true, HelperSessionState.Idle, ""),
        (_, HelperOp.StopTunCore) => (true, state, ""),
        (HelperSessionState.KillSwitchUp, HelperOp.RemoveKillSwitch) =>
            (true, HelperSessionState.Idle, ""),
        (HelperSessionState.Idle, HelperOp.RemoveKillSwitch) =>
            (true, HelperSessionState.Idle, ""),
        (HelperSessionState.TunRunning or
            HelperSessionState.TunRunningNoFilters,
            HelperOp.RemoveKillSwitch) =>
            (false, state, "stop the TUN core before removing the kill switch"),
        (HelperSessionState.Idle, HelperOp.SweepKillSwitch) =>
            (true, HelperSessionState.Idle, ""),
        // A failed RemoveKillSwitch leaves KillSwitchUp standing;
        // the sweep that follows it in the same session is the
        // recovery road, not a live-session abuse. TUN core
        // stopped is the only precondition that matters.
        (HelperSessionState.KillSwitchUp, HelperOp.SweepKillSwitch) =>
            (true, HelperSessionState.Idle, ""),
        (_, HelperOp.SweepKillSwitch) =>
            (false, state, "stop the TUN core before sweeping the kill switch"),
        (HelperSessionState.TunRunning or
            HelperSessionState.TunRunningNoFilters,
            HelperOp.Shutdown) =>
            (false, state, "stop the TUN core before shutdown"),
        (_, HelperOp.Shutdown) => (true, state, ""),
        _ => (false, state, "operation is not on the whitelist"),
    };

    /// <summary>Core death drops the session back to filters-up
    /// when filters stand, never to Idle under them: the block
    /// holds across the crash. Without filters it is Idle.</summary>
    public static HelperSessionState OnCoreExit(HelperSessionState state) =>
        state switch
        {
            HelperSessionState.TunRunning =>
                HelperSessionState.KillSwitchUp,
            HelperSessionState.TunRunningNoFilters =>
                HelperSessionState.Idle,
            _ => state,
        };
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
        ["Op", "XrayPath", "AetherPath", "ConfigPath",
         "TunInterfaceLuid", "LanListenPort", "LanListenAddress"];

    public static string Encode(HelperRequest request) =>
        JsonSerializer.Serialize(request, Json);

    public static string Encode(HelperReply reply) =>
        JsonSerializer.Serialize(reply, Json);

    /// <summary>Read one newline-terminated line with a hard cap.
    /// Null on clean EOF before any byte. Throws
    /// InvalidDataException past the cap; the caller closes the
    /// pipe, since the stream is desynced from there. Single-line
    /// streams only: a session that reads again must hold one
    /// BoundedLineReader so bytes past the newline, already read
    /// into its buffer, are never lost between lines.</summary>
    public static Task<string?> ReadBoundedLineAsync(
        Stream stream, CancellationToken ct = default) =>
        new BoundedLineReader(stream).ReadLineAsync(ct);

    /// <summary>Buffered bounded line reader for one pipe
    /// session. The byte-at-a-time road paid one async read per
    /// byte, thousands per reply on the elevated pipe; this
    /// reads 4 KB chunks and keeps the leftover past each
    /// newline for the next line. The cap is identical: a line
    /// over MaxLineBytes throws and the caller closes the pipe.
    /// One reader per stream, reads serialized by the caller's
    /// gate, exactly as the pipe protocol already runs.</summary>
    public sealed class BoundedLineReader(Stream stream)
    {
        private readonly byte[] _chunk = new byte[4096];
        private int _start;
        private int _end;
        private readonly List<byte> _line = new(256);

        public async Task<string?> ReadLineAsync(
            CancellationToken ct = default)
        {
            // No clear here: a read cancelled mid-line leaves
            // its partial line standing, and the drain that
            // follows resumes the same line instead of reading
            // its remainder as a new, unparseable one. The
            // buffer clears only when a line completes.
            while (true)
            {
                if (_start >= _end)
                {
                    _start = 0;
                    _end = 0;
                    _end = await stream.ReadAsync(
                        _chunk.AsMemory(), ct)
                        .ConfigureAwait(false);
                    if (_end == 0)
                    {
                        if (_line.Count == 0) return null;
                        var tail = Encoding.UTF8.GetString(
                            _line.ToArray());
                        _line.Clear();
                        return tail;
                    }
                }
                var newline = Array.IndexOf(
                    _chunk, (byte)'\n', _start, _end - _start);
                var takeEnd = newline >= 0 ? newline : _end;
                var take = takeEnd - _start;
                if (_line.Count + take > MaxLineBytes)
                {
                    throw new InvalidDataException(
                        $"pipe line over {MaxLineBytes} bytes refused");
                }
                _line.AddRange(new ArraySegment<byte>(
                    _chunk, _start, take));
                _start = takeEnd;
                if (newline >= 0)
                {
                    _start = newline + 1;
                    if (_line.Count > 0 && _line[^1] == (byte)'\r')
                    {
                        _line.RemoveAt(_line.Count - 1);
                    }
                    var line = Encoding.UTF8.GetString(
                        _line.ToArray());
                    _line.Clear();
                    return line;
                }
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
        var needsFirewall =
            parsed.Op == HelperOp.EnsureLanFirewallRule;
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
        if (parsed.XrayPath is not null && !needsCores &&
            !needsTun)
        {
            // Firewall op included: the helper derives the
            // pinned program path from its own location, so a
            // caller can never point the rule at another
            // binary, another user's install included.
            refusal = "xray path belongs to kill switch or TUN core only";
            return false;
        }
        if (needsFirewall &&
            (parsed.LanListenPort is null ||
             parsed.LanListenAddress is null ||
             parsed.LanListenAddress == "0.0.0.0"))
        {
            // Wildcard bind refuses here even though the kill
            // switch road tolerates it as a named fallback: a
            // firewall decision needs a real shareable bind.
            refusal = "LAN firewall rule needs the guest port " +
                "and a real bind address together";
            return false;
        }
        if (needsCores && (parsed.XrayPath is null || parsed.AetherPath is null))
        {
            refusal = "kill switch needs both core paths";
            return false;
        }
        if ((parsed.LanListenPort is not null ||
             parsed.LanListenAddress is not null) &&
            !needsCores && !needsFirewall)
        {
            refusal = "LAN listen road belongs to kill switch " +
                "install or LAN firewall rule only";
            return false;
        }
        if ((needsCores || needsFirewall) &&
            (parsed.LanListenPort is null) !=
            (parsed.LanListenAddress is null))
        {
            refusal = "LAN listen road needs port and address together";
            return false;
        }
        if (parsed.LanListenPort is { } lanPort &&
            !LanListenRoad.TryCreate("pinned", lanPort,
                parsed.LanListenAddress,
                out _, out refusal))
        {
            return false;
        }
        if (needsTun && (parsed.XrayPath is null || parsed.ConfigPath is null))
        {
            refusal = "TUN core needs xray path and config path";
            return false;
        }

        string? xray = null, aether = null, config = null;
        // Exact pinned core roads, never any exe under a root: a
        // WFP permit or an elevated TUN start for an arbitrary
        // binary is the whole prize, so the whitelist names the
        // two shipped paths and nothing else.
        if (parsed.XrayPath is not null &&
            !TryValidatePinnedCore(parsed.XrayPath, roots,
                "bin\\xray\\p-xray-p.exe", out xray, out refusal))
        {
            return false;
        }
        if (parsed.AetherPath is not null &&
            !TryValidatePinnedCore(parsed.AetherPath, roots,
                "bin\\aether\\aether.exe", out aether, out refusal))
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

    /// <summary>The pinned core road under the install root,
    /// exactly. State-root cores are refused: state is user
    /// writable, install is where the shipped cores live.</summary>
    public static bool TryValidatePinnedCore(
        string path, HelperPathRoots roots, string relative,
        out string? normalized, out string refusal)
    {
        normalized = null;
        if (!TryNormalizeWindowsPath(path, out var clean, out refusal))
            return false;
        var want = roots.InstallRoot.TrimEnd('\\') + "\\" + relative;
        if (!string.Equals(clean, want,
                StringComparison.OrdinalIgnoreCase))
        {
            refusal = "core path refused: not the pinned shipped core";
            return false;
        }
        normalized = clean;
        return true;
    }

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
