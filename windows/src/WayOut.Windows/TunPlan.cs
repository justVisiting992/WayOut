// WayOut original pure decision tables for M3, plan section 5.
// Mechanism founded in PattN (Xray TUN plus StrictRoute) and the
// OpenVPN WFP kill-switch road; the verdicts here are WayOut
// semantics: post-start verification PattN lacks, blocking hold
// across reload, IPv6 fail-closed, UAC decline leaves a working
// SOCKS app. No Windows API in this file, so the tables are testable
// anywhere and mirrored in Python until dotnet runs on device.

namespace WayOut.Windows;

/// <summary>One post-start verification leg. Every leg must pass;
/// the first failing leg names the narration and TUN tears down.</summary>
public enum TunLeg
{
    AdapterPresent,
    RoutesInstalled,
    DnsThroughTunnel,
    DataCrossing,
    IPv6TunneledOrBlocked,
}

public sealed record TunVerification(
    bool AdapterPresent,
    bool RoutesInstalled,
    bool DnsThroughTunnel,
    bool DataCrossing,
    bool IPv6TunneledOrBlocked)
{
    public TunLeg? FirstFailure =>
        !AdapterPresent ? TunLeg.AdapterPresent :
        !RoutesInstalled ? TunLeg.RoutesInstalled :
        !DnsThroughTunnel ? TunLeg.DnsThroughTunnel :
        !DataCrossing ? TunLeg.DataCrossing :
        !IPv6TunneledOrBlocked ? TunLeg.IPv6TunneledOrBlocked :
        null;

    public bool Passed => FirstFailure is null;

    /// <summary>Plain narration per leg, layer named, no silent
    /// proxy-on-TUN-absent state.</summary>
    public string Narration => FirstFailure switch
    {
        null => "TUN verified: adapter, routes, DNS, data and IPv6 all inside the tunnel.",
        TunLeg.AdapterPresent => "TUN adapter did not appear. TUN is off, nothing was routed.",
        TunLeg.RoutesInstalled => "TUN routes were not installed. TUN is off, prior routes restored.",
        TunLeg.DnsThroughTunnel => "DNS is not resolving through the tunnel. TUN is off rather than leak names.",
        TunLeg.DataCrossing => "No data crossed the TUN. TUN is off, the chain itself is checked next.",
        TunLeg.IPv6TunneledOrBlocked => "IPv6 would bypass the tunnel. TUN is off, IPv6 stays fail-closed.",
        _ => "TUN verification failed.",
    };
}

/// <summary>What the app does when elevation is refused or the
/// helper cannot start. Decline is a mode, never a dead exit.</summary>
public enum ElevationOutcome
{
    HelperReady,
    DeclinedByUser,
    HelperFailed,
}

public static class ElevationRoad
{
    /// <summary>TUN needs the helper. Without it the app stays alive
    /// in SOCKS plus system-proxy mode with honest narration.</summary>
    public static (bool TunAllowed, bool SocksAlive, string Narration) Decide(
        ElevationOutcome outcome) => outcome switch
    {
        ElevationOutcome.HelperReady =>
            (true, true, "Helper ready. TUN can start."),
        ElevationOutcome.DeclinedByUser =>
            (false, true, "Elevation declined. TUN stays off; SOCKS and system proxy keep working."),
        _ =>
            (false, true, "Helper could not start. TUN stays off; SOCKS and system proxy keep working."),
    };

    /// <summary>Win32 ERROR_CANCELLED from the runas verb is the
    /// decline road, not an error to retry-loop on.</summary>
    public const int ErrorCancelled = 1223;

    public static ElevationOutcome ClassifyLaunch(bool started, int win32Error) =>
        started ? ElevationOutcome.HelperReady :
        win32Error == ErrorCancelled ? ElevationOutcome.DeclinedByUser :
        ElevationOutcome.HelperFailed;
}

/// <summary>Kill-switch filter intent, pure data. The WFP writer
/// turns this into filters; the table is what tests assert.
/// Blocking hold: filters install before TUN rises and stay across
/// core restarts and exit switches; only clean disconnect or the
/// crash-recovery sweep removes them.</summary>
public sealed record KillSwitchSpec(
    IReadOnlyList<string> PermitAppPaths,
    ulong? TunInterfaceLuid,
    bool PermitDhcp,
    bool PermitLoopback)
{
    public static KillSwitchSpec ForChain(
        string xrayPath, string aetherPath, ulong? tunInterfaceLuid) =>
        new([xrayPath, aetherPath], tunInterfaceLuid,
            PermitDhcp: true, PermitLoopback: true);

    /// <summary>Refusal, never a half kill switch: without both core
    /// paths the block would strand the chain itself.</summary>
    public string? Refusal =>
        PermitAppPaths.Count < 2 || PermitAppPaths.Any(string.IsNullOrWhiteSpace)
            ? "kill switch needs both core paths before it may block"
            : null;
}

/// <summary>Reload hold verdict: during exit switch or core restart
/// the filters stay up. Removing them mid-reload is the fail-open
/// window PattN leaves; WayOut never does.</summary>
public static class BlockingHold
{
    public enum Event { ExitSwitch, CoreRestart, CoreDeath, CleanDisconnect, CrashSweep }

    public static bool FiltersStayUp(Event e) => e switch
    {
        Event.ExitSwitch => true,
        Event.CoreRestart => true,
        Event.CoreDeath => true,
        Event.CleanDisconnect => false,
        Event.CrashSweep => false,
        _ => true,
    };
}
