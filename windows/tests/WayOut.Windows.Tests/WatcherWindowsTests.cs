// SPDX-License-Identifier: AGPL-3.0-only
// Outside-witness bind pick and helper witness road: the witness
// socket binds the physical uplink address so the TUN default
// route cannot carry it through the tunnel it judges, and under
// kill switch the helper judges with fixed targets. Pure picks
// and tables only, no adapters read, no network.
using WayOut.Core;
using WayOut.Engine;
using WayOut.Windows;
using Xunit;

namespace WayOut.Windows.Tests;

public class WatcherWindowsTests
{
    [Fact]
    public void PickBindAddressSkipsLoopbackLinkLocalAndWildcard()
    {
        Assert.Equal("192.168.1.2", TunVerificationRunner.PickBindAddress(
            new[] { "127.0.0.1", "169.254.9.9", "0.0.0.0",
                "192.168.1.2" }));
        Assert.Equal("10.0.0.5", TunVerificationRunner.PickBindAddress(
            new[] { "2001:db8::1", "junk", "10.0.0.5" }));
        Assert.Null(TunVerificationRunner.PickBindAddress(
            new[] { "127.0.0.1", "169.254.1.1" }));
        Assert.Null(TunVerificationRunner.PickBindAddress(
            Array.Empty<string>()));
    }
    [Fact]
    public void PickBindAddressV6GlobalOnlyLongestLifetime()
    {
        Assert.Equal("2606:4700::2",
            TunVerificationRunner.PickBindAddressV6(new[]
            {
                ("fe80::1", 9999L),
                ("fd00::1", 9999L),
                ("2001:db8::1", 9999L),
                ("::1", 9999L),
                ("2606:4700::1", 100L),
                ("2606:4700::2", 3600L),
            }));
        Assert.Null(TunVerificationRunner.PickBindAddressV6(new[]
        {
            ("fe80::1", 1L), ("junk", 1L),
        }));
    }

    [Fact]
    public void PickWitnessBindsDualV6OnlyAndNoRoad()
    {
        var dual = TunVerificationRunner.PickWitnessBinds(new[]
        {
            new TunVerificationRunner.WitnessAdapter(
                "Wi-Fi", 25, true,
                new[] { ("192.168.1.2", 3600L),
                    ("2606:4700::1", 3600L) }),
            new TunVerificationRunner.WitnessAdapter(
                "Ethernet", 5, false,
                new[] { ("10.0.0.5", 3600L) }),
        });
        // Lowest IPv4 metric names the one uplink adapter; the
        // other adapter's family is never mixed in.
        Assert.Equal("10.0.0.5", dual.IPv4);
        Assert.Null(dual.IPv6);
        Assert.True(dual.HasIPv4Default);
        Assert.False(dual.HasIPv6Default);

        var v6Only = TunVerificationRunner.PickWitnessBinds(new[]
        {
            new TunVerificationRunner.WitnessAdapter(
                "Wi-Fi", null, true,
                new[] { ("2606:4700::1", 3600L) }),
        });
        Assert.Null(v6Only.IPv4);
        Assert.Equal("2606:4700::1", v6Only.IPv6);
        Assert.False(v6Only.HasIPv4Default);
        Assert.True(v6Only.HasIPv6Default);

        // Global address without a gateway is no default road.
        var noRoad = TunVerificationRunner.PickWitnessBinds(new[]
        {
            new TunVerificationRunner.WitnessAdapter(
                "Wi-Fi", null, false,
                new[] { ("2606:4700::1", 3600L) }),
        });
        Assert.Equal(OutsideBinds.None, noRoad);
    }

    [Fact]
    public void HelperWitnessOrderingAndProtocolDiscipline()
    {
        // Refused from Idle: a stranded filter set this helper did
        // not install could block the witness into a false dead.
        foreach (var op in new[]
                 { HelperOp.OutsideWitness, HelperOp.OutsideProbe })
        {
            Assert.False(HelperOrdering.Decide(
                HelperSessionState.Idle, op).Allowed);
            var up = HelperOrdering.Decide(
                HelperSessionState.KillSwitchUp, op);
            Assert.True(up.Allowed);
            Assert.Equal(HelperSessionState.KillSwitchUp, up.Next);
            var running = HelperOrdering.Decide(
                HelperSessionState.TunRunning, op);
            Assert.True(running.Allowed);
            Assert.Equal(HelperSessionState.TunRunning, running.Next);
        }

        var roots = new HelperPathRoots(
            @"C:\WayOut", @"C:\Users\u\AppData\Local\WayOut");
        Assert.True(HelperProtocol.TryParse(
            HelperProtocol.Encode(
                new HelperRequest(HelperOp.OutsideWitness)),
            roots, out var parsed, out _));
        Assert.Equal(HelperOp.OutsideWitness, parsed.Op);
        // No caller-named host, bind or path rides the witness op.
        Assert.False(HelperProtocol.TryParse(
            HelperProtocol.Encode(new HelperRequest(
                HelperOp.OutsideWitness,
                XrayPath: @"C:\WayOut\xray.exe")),
            roots, out _, out _));
        Assert.False(HelperProtocol.TryParse(
            "{\"Op\":\"OutsideWitness\",\"Host\":\"1.1.1.1\"}",
            roots, out _, out _));
    }

    [Fact]
    public void HelperWitnessReplyValidationDefersOnGarbage()
    {
        var good = HelperClient.WitnessResult(new HelperReply(
            true, "outside judged",
            WitnessState: "OnlineSlow",
            WitnessTarget: "2606:4700:4700::1111",
            WitnessLatencyMs: 1500,
            WitnessAttempts: "2606:4700:4700::1111=1500"),
            "refused");
        Assert.Equal(OutsideState.OnlineSlow, good.State);
        Assert.Equal(GhostEntryGuard.Outside.OnlineSlow,
            good.ToGhostOutside());

        foreach (var reply in new[]
        {
            new HelperReply(false, "refused"),
            new HelperReply(true, "x", WitnessState: "1",
                WitnessTarget: "", WitnessLatencyMs: 1,
                WitnessAttempts: ""),
            new HelperReply(true, "x", WitnessState: "Online",
                WitnessTarget: "evil host", WitnessLatencyMs: 1,
                WitnessAttempts: ""),
            new HelperReply(true, "x", WitnessState: "OfflineDead",
                WitnessTarget: "", WitnessLatencyMs: -5,
                WitnessAttempts: "a=b"),
            new HelperReply(true, "x", WitnessState: "OfflineDead",
                WitnessTarget: "", WitnessLatencyMs: -1,
                WitnessAttempts: new string('a', 600)),
        })
        {
            var result = HelperClient.WitnessResult(reply, "refused");
            Assert.Equal(OutsideState.Unknown, result.State);
            Assert.Equal("refused", result.Attempts);
        }
    }

    [Fact]
    public void TunDefaultMustWinOnMetricNotJustExist()
    {
        // TUN index 7, physical index 3.
        Assert.True(TunVerificationRunner.TunDefaultWins(
            new[] { (0, 0, 7, 1), (0, 0, 3, 25) }, 7));
        // Tie is unknown, never a win on route metric alone.
        Assert.False(TunVerificationRunner.TunDefaultWins(
            new[] { (0, 0, 7, 25), (0, 0, 3, 25) }, 7));
        Assert.True(TunVerificationRunner.TunDefaultTies(
            new[] { (0, 0, 7, 25), (0, 0, 3, 25) }, 7));
        Assert.False(TunVerificationRunner.TunDefaultTies(
            new[] { (0, 0, 7, 50), (0, 0, 3, 25) }, 7));
        // Physical default lower: OS legs would answer direct.
        Assert.False(TunVerificationRunner.TunDefaultWins(
            new[] { (0, 0, 7, 50), (0, 0, 3, 25) }, 7));
        Assert.False(TunVerificationRunner.TunDefaultWins(
            new[] { (0, 0, 3, 25) }, 7));
        Assert.False(TunVerificationRunner.TunDefaultWins(
            Array.Empty<(int, int, int, int)>(), 7));
    }

    [Fact]
    public void KillSwitchSpecPermitsHelperForWitnessRoad()
    {
        var spec = KillSwitchSpec.ForChain(
            @"C:\WayOut\bin\xray\p-xray-p.exe",
            @"C:\WayOut\bin\aether\aether.exe",
            @"C:\WayOut\WayOut.Helper.exe",
            tunInterfaceLuid: null);
        Assert.Equal(3, spec.PermitAppPaths.Count);
        Assert.Contains(@"C:\WayOut\WayOut.Helper.exe",
            spec.PermitAppPaths);
        Assert.Null(spec.Refusal);
    }
}
