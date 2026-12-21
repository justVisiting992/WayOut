// SPDX-License-Identifier: AGPL-3.0-only
// Exit-switch TUN restart cost table: the light road is earned
// only by an unchanged standing shape and the adapter returning
// under the standing LUID; every doubt is the full road.
using WayOut.Windows;
using Xunit;

namespace WayOut.Windows.Tests;

public class TunSwitchCostTests
{
    private static TunSwitchShape Standing() => new(
        AdapterLuid: 4242,
        EgressInterface: "Wi-Fi",
        KillSwitchUp: true,
        Ipv6Disabled: false,
        HasGlobalIpv6: true,
        TunLocalPort: 21001,
        TunApiPort: 21002,
        SecondaryPort: 21003);

    private static TunSwitchCost.Decision Before(
        TunSwitchShape? standing) => TunSwitchCost.BeforeStart(
            standing, "Wi-Fi", killSwitchUp: true,
            ipv6Disabled: false, hasGlobalIpv6: true, socksPort: 10808);

    [Fact]
    public void UnchangedShapeReusesPortsOnly()
    {
        var decision = Before(Standing());
        Assert.True(decision.ReusePorts);
        // The post-start skips are not earned before the adapter
        // is back under the standing LUID.
        Assert.False(decision.SkipFilterReinstall);
        Assert.False(decision.DataPlaneOnlyVerification);
    }

    [Fact]
    public void SameLuidEarnsTheLightRoad()
    {
        var decision = TunSwitchCost.AfterStart(
            Before(Standing()), Standing(), adapterLuid: 4242);
        Assert.True(decision.ReusePorts);
        Assert.True(decision.SkipFilterReinstall);
        Assert.True(decision.DataPlaneOnlyVerification);
    }

    [Theory]
    [InlineData(9999UL)]
    [InlineData(null)]
    public void OtherOrMissingLuidIsTheFullProof(ulong? luid)
    {
        var decision = TunSwitchCost.AfterStart(
            Before(Standing()), Standing(), luid);
        Assert.False(decision.SkipFilterReinstall);
        Assert.False(decision.DataPlaneOnlyVerification);
    }

    [Fact]
    public void NoStandingShapeIsTheFullRoad()
    {
        Assert.Equal(TunSwitchCost.Full, Before(null));
        Assert.Equal(TunSwitchCost.Full,
            Before(Standing() with { AdapterLuid = null }));
        Assert.Equal(TunSwitchCost.Full,
            Before(Standing() with { EgressInterface = null }));
    }

    [Fact]
    public void GroundChangeIsTheFullRoad()
    {
        var standing = Standing();
        Assert.Equal(TunSwitchCost.Full, TunSwitchCost.BeforeStart(
            standing, "Ethernet", true, false, true, 10808));
        Assert.Equal(TunSwitchCost.Full, TunSwitchCost.BeforeStart(
            standing, null, true, false, true, 10808));
        // Kill-switch posture flipped either way.
        Assert.Equal(TunSwitchCost.Full, TunSwitchCost.BeforeStart(
            standing, "Wi-Fi", false, false, true, 10808));
        // IPv6 shape moved either leg.
        Assert.Equal(TunSwitchCost.Full, TunSwitchCost.BeforeStart(
            standing, "Wi-Fi", true, true, true, 10808));
        Assert.Equal(TunSwitchCost.Full, TunSwitchCost.BeforeStart(
            standing, "Wi-Fi", true, false, false, 10808));
    }

    [Fact]
    public void UnprovenOrCollidingPortsAreTheFullRoad()
    {
        Assert.Equal(TunSwitchCost.Full,
            Before(Standing() with { TunLocalPort = 0 }));
        Assert.Equal(TunSwitchCost.Full,
            Before(Standing() with { TunApiPort = 21001 }));
        Assert.Equal(TunSwitchCost.Full, TunSwitchCost.BeforeStart(
            Standing(), "Wi-Fi", true, false, true, socksPort: 21002));
    }

    [Fact]
    public void LanRoadChangeIsTheFullRoad()
    {
        var standing = Standing() with
        {
            LanListenPort = 10808, LanListenAddress = "192.168.1.5",
        };
        Assert.True(TunSwitchCost.BeforeStart(
            standing, "Wi-Fi", true, false, true, 10808,
            10808, "192.168.1.5").ReusePorts);
        // Toggled off, port moved, bind moved: each is ground
        // change, the standing filters carry the old guest road.
        Assert.Equal(TunSwitchCost.Full, TunSwitchCost.BeforeStart(
            standing, "Wi-Fi", true, false, true, 10808));
        Assert.Equal(TunSwitchCost.Full, TunSwitchCost.BeforeStart(
            standing, "Wi-Fi", true, false, true, 10808,
            10809, "192.168.1.5"));
        Assert.Equal(TunSwitchCost.Full, TunSwitchCost.BeforeStart(
            standing, "Wi-Fi", true, false, true, 10808,
            10808, "192.168.1.6"));
    }

    [Fact]
    public void KillSwitchOffSwitchStillEarnsLightByLuid()
    {
        var standing = Standing() with { KillSwitchUp = false };
        var before = TunSwitchCost.BeforeStart(
            standing, "Wi-Fi", killSwitchUp: false,
            ipv6Disabled: false, hasGlobalIpv6: true, socksPort: 10808);
        var decision = TunSwitchCost.AfterStart(before, standing, 4242);
        Assert.True(decision.DataPlaneOnlyVerification);
    }
}
