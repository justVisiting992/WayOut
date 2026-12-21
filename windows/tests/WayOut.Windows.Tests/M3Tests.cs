// SPDX-License-Identifier: AGPL-3.0-only
// M3 pure-logic tests: TUN IPv6 decision copied from PattN,
// verification verdicts, UAC decline road, kill-switch refusal,
// blocking hold, helper whitelist. The WFP writer, helper pipe and
// TUN itself are device proof, owed at the M3 gate: leak check
// during exit switch and core kill, decline leaves a working
// SOCKS app.
using WayOut.Engine;
using WayOut.Windows;
using Xunit;

namespace WayOut.Windows.Tests;

public class TunIPv6DecisionTests
{
    [Fact]
    public void StrictRouteBlocksUnroutedIPv6()
    {
        // WFP misconfigtun blocks it: not carried, not routed, and
        // crucially not bypassing.
        var (tun, route) = TunInbound.IPv6Decision(
            strictRouteWfp: true, enableIPv6Address: false,
            ipv6DisabledByOs: false, hasGlobalIPv6Address: true);
        Assert.False(tun);
        Assert.False(route);
    }

    [Fact]
    public void EnabledIPv6EntersTun()
    {
        var (tun, route) = TunInbound.IPv6Decision(true, true, false, true);
        Assert.True(tun);
        Assert.True(route);
    }

    [Fact]
    public void OsDisabledIPv6NeverAsked()
    {
        var (tun, route) = TunInbound.IPv6Decision(true, true, true, true);
        Assert.False(tun);
        Assert.False(route);
    }

    [Fact]
    public void WithoutWfpGlobalIPv6RoutesIn()
    {
        var (tun, route) = TunInbound.IPv6Decision(false, false, false, true);
        Assert.False(tun);
        Assert.True(route);
    }
}

public class TunVerificationTests
{
    [Fact]
    public void AllLegsPass()
    {
        var v = new TunVerification(true, true, true, true, true);
        Assert.True(v.Passed);
        Assert.Null(v.FirstFailure);
    }

    [Fact]
    public void FirstFailureNamesTheLeg()
    {
        var v = new TunVerification(true, true, false, false, false);
        Assert.Equal(TunLeg.DnsThroughTunnel, v.FirstFailure);
        Assert.Contains("DNS", v.Narration);
        var v6 = new TunVerification(true, true, true, true, false);
        Assert.Equal(TunLeg.IPv6TunneledOrBlocked, v6.FirstFailure);
        Assert.Contains("fail-closed", v6.Narration);
    }
}

public class ElevationRoadTests
{
    [Fact]
    public void DeclineLeavesSocksAlive()
    {
        var (tun, socks, narration) =
            ElevationRoad.Decide(ElevationOutcome.DeclinedByUser);
        Assert.False(tun);
        Assert.True(socks);
        Assert.Contains("SOCKS", narration);
    }

    [Fact]
    public void CancelledIsDeclineNotFailure()
    {
        Assert.Equal(ElevationOutcome.DeclinedByUser,
            ElevationRoad.ClassifyLaunch(false, 1223));
        Assert.Equal(ElevationOutcome.HelperFailed,
            ElevationRoad.ClassifyLaunch(false, 5));
        Assert.Equal(ElevationOutcome.HelperReady,
            ElevationRoad.ClassifyLaunch(true, 0));
    }
}

public class KillSwitchAndHoldTests
{
    [Fact]
    public void SpecRefusesMissingCorePath()
    {
        Assert.NotNull(new KillSwitchSpec(
            ["C:\\WayOut\\xray.exe"], null, true, true).Refusal);
        Assert.Null(KillSwitchSpec.ForChain(
            "C:\\WayOut\\xray.exe", "C:\\WayOut\\aether.exe", null).Refusal);
    }

    [Fact]
    public void HoldCoversReloadAndDeath()
    {
        Assert.True(BlockingHold.FiltersStayUp(BlockingHold.Event.ExitSwitch));
        Assert.True(BlockingHold.FiltersStayUp(BlockingHold.Event.CoreRestart));
        Assert.True(BlockingHold.FiltersStayUp(BlockingHold.Event.CoreDeath));
        Assert.False(BlockingHold.FiltersStayUp(BlockingHold.Event.CleanDisconnect));
        Assert.False(BlockingHold.FiltersStayUp(BlockingHold.Event.CrashSweep));
    }
}

public class HelperProtocolTests
{
    private static readonly HelperPathRoots Roots = new(
        @"C:\WayOut", @"C:\Users\u\AppData\Local\WayOut");

    [Fact]
    public void WhitelistRoundTrip()
    {
        var line = HelperProtocol.Encode(new HelperRequest(
            HelperOp.InstallKillSwitch,
            XrayPath: @"C:\WayOut\bin\xray\p-xray-p.exe",
            AetherPath: @"C:\WayOut\bin\aether\aether.exe"));
        Assert.True(HelperProtocol.TryParse(line, Roots, out var parsed, out _));
        Assert.Equal(HelperOp.InstallKillSwitch, parsed.Op);
    }

    [Fact]
    public void RefusalsAreNamed()
    {
        Assert.False(HelperProtocol.TryParse(
            "{\"Op\":\"RunShell\"}", Roots, out _, out var refusal));
        Assert.Contains("whitelist", refusal);
        Assert.False(HelperProtocol.TryParse(
            HelperProtocol.Encode(new HelperRequest(
                HelperOp.StartTunCore, XrayPath: "xray.exe",
                ConfigPath: @"C:\Users\u\AppData\Local\WayOut\tun.json")),
            Roots, out _, out refusal));
        Assert.Contains("absolute", refusal);
        Assert.False(HelperProtocol.TryParse(
            HelperProtocol.Encode(new HelperRequest(
                HelperOp.InstallKillSwitch,
                XrayPath: @"C:\WayOut\xray.exe")), Roots, out _, out refusal));
        Assert.Contains("both core paths", refusal);
        // Arbitrary exe under the install root is not a core: the
        // permit road names the pinned shipped paths exactly.
        Assert.False(HelperProtocol.TryParse(
            HelperProtocol.Encode(new HelperRequest(
                HelperOp.InstallKillSwitch,
                XrayPath: @"C:\WayOut\evil.exe",
                AetherPath: @"C:\WayOut\bin\aether\aether.exe")),
            Roots, out _, out refusal));
        Assert.Contains("pinned shipped core", refusal);
    }
}
