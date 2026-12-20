// WayOut original, plan section 5 elevation adaptation. PattN
// elevates the whole GUI (ProcUtils.RebootAsAdmin, Verb runas, read
// 2026-12-20); WayOut GUI never elevates. A small helper elevates
// only for TUN, WFP and machine writes, over a named pipe with a
// strict operation whitelist: no shell, no arbitrary paths, no
// network. State paths resolve per-user in the GUI before the helper
// is asked, so a different admin account cannot split config, proxy
// or autostart.
//
// Wire shape: one JSON object per line, request and reply. The
// whitelist is the enum below; anything else is refused by name.

using System.Text.Json;
using System.Text.Json.Serialization;

namespace WayOut.Windows;

public enum HelperOp
{
    Ping,
    InstallKillSwitch,
    RemoveKillSwitch,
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
    ulong? TunInterfaceLuid = null);

public sealed record HelperReply(
    bool Ok,
    string Message,
    IReadOnlyList<ulong>? FilterIds = null,
    int? CorePid = null);

public static class HelperProtocol
{
    public const string PipeName = "WayOut.Helper.v1";

    private static readonly JsonSerializerOptions Json = new()
    {
        Converters = { new JsonStringEnumConverter() },
    };

    public static string Encode(HelperRequest request) =>
        JsonSerializer.Serialize(request, Json);

    public static string Encode(HelperReply reply) =>
        JsonSerializer.Serialize(reply, Json);

    /// <summary>Parse plus whitelist validation. A request that
    /// fails here never reaches an operation.</summary>
    public static bool TryParse(string line, out HelperRequest request, out string refusal)
    {
        request = new HelperRequest(HelperOp.Ping);
        refusal = "";
        HelperRequest? parsed;
        try
        {
            parsed = JsonSerializer.Deserialize<HelperRequest>(line, Json);
        }
        catch (JsonException)
        {
            refusal = "request is not valid JSON";
            return false;
        }
        if (parsed is null || !Enum.IsDefined(parsed.Op))
        {
            refusal = "operation is not on the whitelist";
            return false;
        }
        // Paths, when present, must be absolute exe or config paths
        // the GUI resolved under user state or the install folder.
        // Relative paths, shell metacharacters and wildcards refuse.
        foreach (var path in new[] { parsed.XrayPath, parsed.AetherPath, parsed.ConfigPath })
        {
            if (path is null)
            {
                continue;
            }
            if (!Path.IsPathFullyQualified(path) ||
                path.IndexOfAny(['*', '?', '"', '|', '<', '>', '&', ';', '\n', '\r']) >= 0)
            {
                refusal = "path refused: not a plain absolute path";
                return false;
            }
        }
        if (parsed.Op == HelperOp.InstallKillSwitch &&
            (parsed.XrayPath is null || parsed.AetherPath is null))
        {
            refusal = "kill switch needs both core paths";
            return false;
        }
        if (parsed.Op == HelperOp.StartTunCore &&
            (parsed.XrayPath is null || parsed.ConfigPath is null))
        {
            refusal = "TUN core needs xray path and config path";
            return false;
        }
        request = parsed;
        return true;
    }

    public static bool TryParseReply(string line, out HelperReply reply)
    {
        try
        {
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
