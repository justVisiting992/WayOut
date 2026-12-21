// SPDX-License-Identifier: AGPL-3.0-only
// Overnight audit 2026-12-21, risks 11, 12, 14, 16 plus the WFP
// struct audit. Pure tables and marshaled layout only: the pipe,
// the filters and the registry roads themselves are device proof
// on a real Windows machine, still owed.
using WayOut.Windows;
using Xunit;

namespace WayOut.Windows.Tests;

public class WfpGuidAndEnumTests
{
    [Fact]
    public void LayerAndConditionGuidsMatchFwpmu()
    {
        // Re-read against fwpmu.h 2026-12-21. IP_REMOTE_ADDRESS
        // was transposed in the tree (b235e9a1); the header value
        // is b235ae9a, and the wrong one refuses every loopback
        // and DHCP permit filter at install.
        Assert.Equal(new Guid("c38d57d1-05a7-4c33-904f-7fbceee60e82"),
            WfpKillSwitch.LayerAleAuthConnectV4);
        Assert.Equal(new Guid("4a72393b-319f-44bc-84c3-ba54dcb3b6b4"),
            WfpKillSwitch.LayerAleAuthConnectV6);
        Assert.Equal(new Guid("d78e1e87-8644-4ea5-9437-d809ecefc971"),
            WfpKillSwitch.ConditionAleAppId);
        Assert.Equal(new Guid("4cd62a49-59c3-4969-b7f3-bda5d32890a4"),
            WfpKillSwitch.ConditionIpLocalInterface);
        Assert.Equal(new Guid("3971ef2b-623e-4f9a-8cb1-6e79b806b9a7"),
            WfpKillSwitch.ConditionIpProtocol);
        Assert.Equal(new Guid("0c1ba1af-5765-453f-af22-a8f791ac775b"),
            WfpKillSwitch.ConditionIpLocalPort);
        Assert.Equal(new Guid("c35a604d-d22b-4e1a-91b4-68f674ee674b"),
            WfpKillSwitch.ConditionIpRemotePort);
        Assert.Equal(new Guid("b235ae9a-1d64-49b8-a44c-5ff3d9095045"),
            WfpKillSwitch.ConditionIpRemoteAddress);
        Assert.Equal(new Guid("e1cd9fe7-f4b5-4273-96c0-592e487b8650"),
            WfpKillSwitch.LayerAleAuthRecvAcceptV4);
        Assert.Equal(new Guid("a3b42c97-9f04-4672-b87e-cee9c483257f"),
            WfpKillSwitch.LayerAleAuthRecvAcceptV6);
        Assert.Equal(new Guid("d9ee00de-c1ef-4617-bfe3-ffd8f5a08957"),
            WfpKillSwitch.ConditionIpLocalAddress);
    }

    [Fact]
    public void ActionMatchAndFlagValues()
    {
        // FWP_ACTION_TYPE, FWP_MATCH_TYPE and the persistent flag
        // shared by provider, sublayer and filter.
        Assert.Equal(0x00001001u, WfpKillSwitch.ActionBlock);
        Assert.Equal(0x00001002u, WfpKillSwitch.ActionPermit);
        Assert.Equal(0u, WfpKillSwitch.MatchEqual);
        Assert.Equal(1u, WfpKillSwitch.FlagPersistent);
        // DHCPv6 client and server ports, RFC 8415. The permit
        // itself is narrowed to ff02::1:2 in Install.
        Assert.Equal((ushort)546, WfpKillSwitch.DhcpV6ClientPort);
        Assert.Equal((ushort)547, WfpKillSwitch.DhcpV6ServerPort);
    }

    [Fact]
    public void StructSizesAndOffsetsOn64Bit()
    {
        if (IntPtr.Size != 8)
        {
            Assert.False(WfpKillSwitch.LayoutSupported);
            return;
        }
        Assert.True(WfpKillSwitch.LayoutSupported);
        Assert.Equal(200, WfpKillSwitch.FilterStructSize);
        Assert.Equal(16, WfpKillSwitch.ValueStructSize);
        Assert.Equal(40, WfpKillSwitch.ConditionStructSize);
        Assert.Equal(72, WfpKillSwitch.EnumTemplateStructSize);
        Assert.Equal(64, WfpKillSwitch.ProviderStructSize);
        Assert.Equal(72, WfpKillSwitch.SubLayerStructSize);
        Assert.Equal(16, WfpKillSwitch.DisplayDataStructSize);
        Assert.Equal(16, WfpKillSwitch.ByteBlobStructSize);
        Assert.Equal(20, WfpKillSwitch.ActionStructSize);
        // FWPM_FILTER0 field offsets, fwpmtypes.h. The context
        // union at 152 is the regression pin: a bare Guid field
        // marshals at 148 with the same total size.
        Assert.Equal(40, WfpKillSwitch.FilterProviderKeyOffset);
        Assert.Equal(80, WfpKillSwitch.FilterSubLayerKeyOffset);
        Assert.Equal(96, WfpKillSwitch.FilterWeightOffset);
        Assert.Equal(128, WfpKillSwitch.FilterActionOffset);
        Assert.Equal(152, WfpKillSwitch.FilterContextOffset);
        Assert.Equal(168, WfpKillSwitch.FilterReservedOffset);
        Assert.Equal(176, WfpKillSwitch.FilterIdOffset);
        Assert.Equal(184, WfpKillSwitch.FilterEffectiveWeightOffset);
        Assert.Equal(24, WfpKillSwitch.ConditionValueOffset);
        Assert.Equal(8, WfpKillSwitch.ValueUnionOffset);
        Assert.Equal(8, WfpKillSwitch.ByteBlobDataOffset);
    }
}

public class TunIPv6LegTests
{
    [Theory]
    // Carried whole passes on every road.
    [InlineData(true, true, true, true, true)]
    [InlineData(true, true, true, false, true)]
    [InlineData(false, true, true, true, true)]
    // Half-carried fails on every road.
    [InlineData(true, true, false, false, false)]
    [InlineData(true, false, true, false, false)]
    [InlineData(false, true, false, true, false)]
    // Not carried on an IPv4-only road passes, claim or not:
    // the working IPv4 tunnel on an Iranian ISP road.
    [InlineData(true, false, false, false, true)]
    [InlineData(false, false, false, false, true)]
    // Not carried while a v6 road exists outside fails closed,
    // claim or not.
    [InlineData(true, false, false, true, false)]
    [InlineData(false, false, false, true, false)]
    public void LegTable(
        bool claim, bool address, bool gateway, bool uplink, bool passes)
    {
        Assert.Equal(passes, TunVerificationRunner.IPv6LegPasses(
            claim, address, gateway, uplink));
    }
}

public class ProxyWrittenFieldsTests
{
    private static readonly ConnectionProxyState LanApplied =
        new(null, 3, "127.0.0.1:10822", "<local>;localhost;127.0.0.1", null);
    private static readonly ConnectionProxyState RasApplied =
        new("ras1", 3, "127.0.0.1:10822", "<local>;localhost;127.0.0.1", null);

    [Fact]
    public void ExtraAndDeletedConnectionsDoNotWedgeVerify()
    {
        // RAS entry added by the user mid-session: not ours.
        Assert.True(ProxySnapshotEquality.WrittenConnectionsMatch(
            [LanApplied, RasApplied,
             new ConnectionProxyState("ras2", 3, "10.0.0.5:8080", null, null)],
            [LanApplied, RasApplied]));
        // RAS entry deleted mid-session: settings went with it.
        Assert.True(ProxySnapshotEquality.WrittenConnectionsMatch(
            [LanApplied], [LanApplied, RasApplied]));
        // LAN gone is never judgeable.
        Assert.False(ProxySnapshotEquality.WrittenConnectionsMatch(
            [RasApplied], [LanApplied, RasApplied]));
        // A written field that did not land still fails.
        Assert.False(ProxySnapshotEquality.WrittenConnectionsMatch(
            [LanApplied with { ProxyServer = "10.0.0.5:8080" }],
            [LanApplied]));
        Assert.False(ProxySnapshotEquality.WrittenConnectionsMatch(
            [LanApplied with { Flags = 1 }], [LanApplied]));
    }

    [Fact]
    public void BypassReadbackNormalizationPassesTokenChangeFails()
    {
        Assert.True(ProxySnapshotEquality.WrittenConnectionsMatch(
            [LanApplied with
                { ProxyBypass = "127.0.0.1; LOCALHOST ;<local>;" }],
            [LanApplied]));
        Assert.False(ProxySnapshotEquality.WrittenConnectionsMatch(
            [LanApplied with
                { ProxyBypass = "<local>;localhost;127.0.0.1;example.com" }],
            [LanApplied]));
    }

    [Fact]
    public void RegistryNormalizationPassesRealChangeFails()
    {
        var written = new[]
        {
            new RegistryValueState("ProxyEnable", false, null, 0),
            new RegistryValueState("ProxyServer", false, null, 0),
            new RegistryValueState("ProxyOverride", true, "<local>;localhost", 1),
            new RegistryValueState("AutoConfigURL", true, "http://pac/x", 1),
            new RegistryValueState("AutoDetect", true, "0", 4),
        };
        // Windows recreated ProxyEnable as 0, cleared ProxyServer
        // to empty, reordered the bypass, flipped the PAC kind.
        var current = new[]
        {
            new RegistryValueState("ProxyEnable", true, "0", 4),
            new RegistryValueState("ProxyServer", true, "", 1),
            new RegistryValueState("ProxyOverride", true, "localhost;<local>", 2),
            new RegistryValueState("AutoConfigURL", true, "http://pac/x", 2),
            new RegistryValueState("AutoDetect", false, null, 0),
        };
        Assert.True(ProxySnapshotEquality.RegistryWrittenMatch(
            written, current));
        // Proxy left enabled is a real failed restore.
        var stillOn = current
            .Select(v => v.Name == "ProxyEnable"
                ? v with { Value = "1" }
                : v)
            .ToArray();
        Assert.False(ProxySnapshotEquality.RegistryWrittenMatch(
            written, stillOn));
        // Binary kind change is not normalization.
        Assert.False(ProxySnapshotEquality.RegistryWrittenMatch(
            [new RegistryValueState("ProxyServer", true, "AAE=", 3)],
            [new RegistryValueState("ProxyServer", true, "AAE=", 1)]));
    }

    [Fact]
    public void ClassifyIgnoresAddedConnectionsOnly()
    {
        var record = new RecoveryRecord(
            RecoveryRecord.CurrentSchema,
            DateTimeOffset.UtcNow,
            1234,
            "127.0.0.1:10822",
            10822,
            new ProxySnapshot(
                [new ConnectionProxyState(null, 1, null, null, null),
                 new ConnectionProxyState("ras1", 1, null, null, null)],
                [new RegistryValueState("ProxyEnable", true, "0", 4),
                 new RegistryValueState("ProxyServer", false, null, 0),
                 new RegistryValueState("ProxyOverride", false, null, 0),
                 new RegistryValueState("AutoConfigURL", false, null, 0),
                 new RegistryValueState("AutoDetect", false, null, 0)]),
            null);
        var applied = ProxySnapshotEquality.ExpectedApplied(
            record.PriorProxy.Connections,
            record.AppliedProxyServer, record.AppliedBypass);
        // Added user connection does not block stale recovery.
        Assert.Equal(RecoveryDecision.Verdict.StaleOursRestore,
            RecoveryDecision.ClassifyFull(
                true, false, false,
                [.. applied,
                 new ConnectionProxyState("ras2", 3, "10.0.0.5:8080",
                     null, null)],
                record));
        // Added connection in our applied shape is ours to clear.
        Assert.Equal(RecoveryDecision.Verdict.StaleOursRestore,
            RecoveryDecision.ClassifyFull(
                true, false, false,
                [.. applied,
                 new ConnectionProxyState("ras2", 3, "127.0.0.1:10822",
                     record.AppliedBypass, null)],
                record));
        // Recorded connection gone is still a ruling.
        Assert.Equal(RecoveryDecision.Verdict.UserChangedSince,
            RecoveryDecision.ClassifyFull(
                true, false, false, [applied[0]], record));
    }
}

public class HelperClientSessionTests
{
    [Fact]
    public async Task UnconnectedSendRefusesAndDisposeIsIdempotent()
    {
        using var client = new HelperClient();
        Assert.False(client.IsConnected);
        var reply = await client.SendAsync(
            new HelperRequest(HelperOp.Ping));
        Assert.False(reply.Ok);
        client.Dispose();
        client.Dispose();
        Assert.False(client.IsConnected);
    }

    [Fact]
    public async Task ConcurrentInvalidStartsFailWithoutHanging()
    {
        using var client = new HelperClient();
        var starts = await Task.WhenAll(
            client.StartAsync(
                @"C:\WayOut\missing-helper.exe", @"C:\WayOut\state"),
            client.StartAsync(
                @"C:\WayOut\missing-helper.exe", @"C:\WayOut\state"));
        Assert.All(starts,
            outcome => Assert.Equal(ElevationOutcome.HelperFailed, outcome));
        Assert.False(client.IsConnected);
    }
}
