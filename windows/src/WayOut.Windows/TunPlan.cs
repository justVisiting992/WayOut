// SPDX-License-Identifier: AGPL-3.0-only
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
/// <summary>The one inbound road the kill switch may open: LAN
/// sharing guests dialing the supervisor Xray guest inbound.
/// Narrowed to that socket alone: pinned Xray app path, live
/// listen port, and the specific LAN bind address when one is
/// known (null only for the 0.0.0.0 wildcard fallback bind).
/// TCP and UDP both ride, matching the guest inbound udp:true.
/// No other listening socket of either core is opened.</summary>
public sealed record LanListenRoad(
    string AppPath, int Port, uint? LocalAddressV4)
{
    // Fixed chain ports (EngineConstants): a LAN permit on either
    // would open Aether or the secondary inbound, never sharing.
    public const int AetherPort = 10819;
    public const int SecondaryPort = 10822;

    public string? Refusal =>
        string.IsNullOrWhiteSpace(AppPath)
            ? "LAN listen road needs the pinned Xray path"
            : Port is < 1024 or > 65535 || Port == AetherPort ||
              Port == SecondaryPort
                ? "LAN listen port refused"
                : LocalAddressV4 is { } address &&
                  !IsShareableAddress(address)
                    ? "LAN listen address refused"
                    : null;

    /// <summary>Strict dotted-quad parse, no IPAddress.TryParse
    /// shorthand forms. 0.0.0.0 is the wildcard fallback bind and
    /// becomes a null local address; loopback, multicast and
    /// broadcast refuse, they are never a guest road.</summary>
    public static bool TryCreate(
        string appPath, int port, string? address,
        out LanListenRoad? road, out string refusal)
    {
        road = null;
        refusal = "";
        if (address is null || !TryParseV4(address, out var value))
        {
            refusal = "LAN listen address refused";
            return false;
        }
        road = new LanListenRoad(appPath, port,
            value == 0 ? null : value);
        refusal = road.Refusal ?? "";
        if (refusal.Length > 0)
        {
            road = null;
            return false;
        }
        return true;
    }

    public static bool TryParseV4(string text, out uint value)
    {
        value = 0;
        var parts = text.Split('.');
        if (parts.Length != 4) return false;
        foreach (var part in parts)
        {
            if (part.Length is 0 or > 3 ||
                (part.Length > 1 && part[0] == '0') ||
                !part.All(c => c is >= '0' and <= '9') ||
                !byte.TryParse(part, out var octet))
                return false;
            value = (value << 8) | octet;
        }
        return true;
    }

    /// <summary>Remote ranges a guest may dial from: RFC1918
    /// always, plus the bind /24 when the bind itself sits
    /// outside RFC1918 (CGNAT or public subnet numbering), so
    /// same-subnet guests work and internet sources never do.
    /// Wildcard bind rests on the private ranges alone.</summary>
    public IReadOnlyList<(uint Address, uint Mask)> RemoteRanges()
    {
        var ranges = new List<(uint, uint)>
        {
            (0x0A000000, 0xFF000000),
            (0xAC100000, 0xFFF00000),
            (0xC0A80000, 0xFFFF0000),
        };
        if (LocalAddressV4 is { } bind && !IsPrivate(bind))
            ranges.Add((bind & 0xFFFFFF00, 0xFFFFFF00));
        return ranges;
    }

    private static bool IsPrivate(uint address) =>
        (address >> 24) == 10 ||
        (address & 0xFFF00000) == 0xAC100000 ||
        (address & 0xFFFF0000) == 0xC0A80000;

    private static bool IsShareableAddress(uint address)
    {
        var first = address >> 24;
        return address != 0xFFFFFFFF && first is not 0 and not 127 &&
            first < 224;
    }
}

public sealed record KillSwitchSpec(
    IReadOnlyList<string> PermitAppPaths,
    ulong? TunInterfaceLuid,
    bool PermitDhcp,
    bool PermitLoopback,
    LanListenRoad? LanListen = null)
{
    public static KillSwitchSpec ForChain(
        string xrayPath, string aetherPath, ulong? tunInterfaceLuid) =>
        new([xrayPath, aetherPath], tunInterfaceLuid,
            PermitDhcp: true, PermitLoopback: true);

    /// <summary>
    /// The chain plus the helper itself. The helper permit exists
    /// for exactly one road: the outside witness under TUN plus
    /// kill switch, whose fixed sequential targets live in Engine
    /// Witnesses and whose bind the helper discovers itself. It
    /// is not a general egress permit in intent, and the honest
    /// limit stands: WFP app-id permits the process, so helper
    /// code discipline (whitelist ops, no other network road) is
    /// what keeps the permit narrow. The path is the helper's own
    /// exe location, never caller supplied.
    /// </summary>
    public static KillSwitchSpec ForChain(
        string xrayPath, string aetherPath, string helperPath,
        ulong? tunInterfaceLuid, LanListenRoad? lanListen = null) =>
        new([xrayPath, aetherPath, helperPath], tunInterfaceLuid,
            PermitDhcp: true, PermitLoopback: true,
            LanListen: lanListen);

    /// <summary>Refusal, never a half kill switch: without both core
    /// paths the block would strand the chain itself.</summary>
    public string? Refusal =>
        PermitAppPaths.Count < 2 ||
        PermitAppPaths.Any(string.IsNullOrWhiteSpace) ||
        PermitAppPaths.Distinct(StringComparer.OrdinalIgnoreCase).Count()
            != PermitAppPaths.Count
            ? "kill switch needs both distinct core paths before it may block"
            : LanListen?.Refusal;
}

/// <summary>The standing TUN shape an exit switch restarts under:
/// adapter LUID, egress interface, kill-switch posture, IPv6 shape
/// and the three loopback ports the standing core already proved.
/// Captured from the last successful start; an exit switch changes
/// the exit, none of this, so any of it moving is ground change,
/// not a switch.</summary>
public sealed record TunSwitchShape(
    ulong? AdapterLuid,
    string? EgressInterface,
    bool KillSwitchUp,
    bool Ipv6Disabled,
    bool HasGlobalIpv6,
    int TunLocalPort,
    int TunApiPort,
    int SecondaryPort,
    int LanListenPort = 0,
    string LanListenAddress = "");

/// <summary>What an exit-switch TUN restart may skip, pure table.
/// Named adaptation from the full restart: the helper core still
/// cycles under the blocking hold (no helper road swaps a live
/// core), but identical work is not repeated. Ports the standing
/// core proved are reused instead of three fresh probe binds; the
/// WFP set is not deleted and re-added when the adapter comes
/// back with the exact LUID the standing filters already permit;
/// verification keeps the cheap local legs (adapter identity,
/// routes, IPv6 shape) as the unchanged proof plus the OS-routed
/// DNS and data legs as the exit proof, and drops only the
/// duplicate SOCKS-side sub-proofs beside them. Every doubt is
/// the full road: no standing shape, egress or IPv6 shape moved,
/// kill-switch posture flipped, ports unproven or colliding, or
/// the adapter returning under another LUID. A light start that
/// fails any leg retries the full road once in the caller before
/// TUN is given up, so the light road can never be the reason a
/// switch fails closed that the full road would have carried.</summary>
public static class TunSwitchCost
{
    public sealed record Decision(
        bool ReusePorts,
        bool SkipFilterReinstall,
        bool DataPlaneOnlyVerification);

    public static readonly Decision Full = new(false, false, false);

    /// <summary>Pre-start eligibility, decided before the core
    /// cycles: may this switch reuse the standing ports and aim
    /// for the light road at all. The two post-start skips stay
    /// false here; they are earned only by the adapter returning
    /// under the standing LUID (see AfterStart).</summary>
    public static Decision BeforeStart(
        TunSwitchShape? standing,
        string? egressInterface,
        bool killSwitchUp,
        bool ipv6Disabled,
        bool hasGlobalIpv6,
        int socksPort,
        int lanListenPort = 0,
        string lanListenAddress = "")
    {
        if (standing is null
            || standing.LanListenPort != lanListenPort
            || !string.Equals(standing.LanListenAddress,
                lanListenAddress, StringComparison.Ordinal)
            || standing.AdapterLuid is null
            || string.IsNullOrEmpty(standing.EgressInterface)
            || !string.Equals(standing.EgressInterface,
                egressInterface, StringComparison.Ordinal)
            || standing.KillSwitchUp != killSwitchUp
            || standing.Ipv6Disabled != ipv6Disabled
            || standing.HasGlobalIpv6 != hasGlobalIpv6
            || !PortsProven(standing, socksPort))
        {
            return Full;
        }
        return new Decision(
            ReusePorts: true,
            SkipFilterReinstall: false,
            DataPlaneOnlyVerification: false);
    }

    /// <summary>Post-start verdict once the adapter is back: the
    /// filter reinstall and the duplicate SOCKS sub-proofs are
    /// skipped only when the adapter carries the exact standing
    /// LUID, which is what makes the standing filters and routes
    /// provably the same objects the last full proof judged. Any
    /// other LUID, or none readable, is the full road.</summary>
    public static Decision AfterStart(
        Decision before, TunSwitchShape? standing, ulong? adapterLuid)
    {
        if (!before.ReusePorts
            || standing?.AdapterLuid is null
            || adapterLuid is null
            || adapterLuid.Value != standing.AdapterLuid.Value)
        {
            return before with
            {
                SkipFilterReinstall = false,
                DataPlaneOnlyVerification = false,
            };
        }
        return before with
        {
            SkipFilterReinstall = true,
            DataPlaneOnlyVerification = true,
        };
    }

    private static bool PortsProven(TunSwitchShape shape, int socksPort)
    {
        var ports = new[]
        {
            shape.TunLocalPort, shape.TunApiPort, shape.SecondaryPort,
        };
        return ports.All(port => port > 0 && port != socksPort)
            && ports.Distinct().Count() == ports.Length;
    }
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
