// M6 pure-logic tests: helper auth and path whitelist, ordering,
// WFP constants and struct layout, proxy write plan and aggregate
// restore, recovery validation and full classify, environment
// gate, TUN reply and DNS packet shapes, update swap guards and
// journal recovery, autostart ordering. Live roads (pipe, WFP,
// WinINET, TUN, schtasks) remain device proof.
using WayOut.Windows;
using Xunit;

namespace WayOut.Windows.Tests;

public class HelperAuthTests
{
    [Fact]
    public void ProofVerifiesOnlyForItsRoleAndChallenge()
    {
        var nonce = HelperAuth.NewNonce();
        var challenge = HelperAuth.NewChallenge();
        var proof = HelperAuth.Proof(nonce, "client", challenge);
        Assert.True(HelperAuth.Verify(nonce, "client", challenge, proof));
        Assert.False(HelperAuth.Verify(nonce, "helper", challenge, proof));
        Assert.False(HelperAuth.Verify(
            nonce, "client", HelperAuth.NewChallenge(), proof));
        Assert.False(HelperAuth.Verify(
            HelperAuth.NewNonce(), "client", challenge, proof));
        Assert.False(HelperAuth.Verify(nonce, "client", challenge, "00"));
        Assert.False(HelperAuth.Verify(nonce, "client", challenge, null));
    }

    [Fact]
    public void PipeNameShape()
    {
        Assert.True(HelperAuth.IsPipeName(HelperAuth.NewPipeName()));
        Assert.False(HelperAuth.IsPipeName(HelperProtocol.PipeName));
        Assert.False(HelperAuth.IsPipeName("WayOut.Helper.v1.xyz"));
        Assert.False(HelperAuth.IsPipeName(null));
    }
}

public class HelperPathTests
{
    private static readonly HelperPathRoots Roots = new(
        @"C:\WayOut", @"C:\Users\u\AppData\Local\WayOut");

    [Theory]
    [InlineData(@"\\server\share\xray.exe")]
    [InlineData(@"\\?\C:\WayOut\xray.exe")]
    [InlineData(@"C:\WayOut\..\evil\xray.exe")]
    [InlineData(@"C:\WayOut\xray.exe:ads")]
    [InlineData(@"C:\WayOut\xray.bat")]
    [InlineData(@"C:\WayOut\CON.exe")]
    [InlineData(@"C:\Elsewhere\xray.exe")]
    [InlineData(@"C:\WayOutEvil\xray.exe")]
    [InlineData("C:/WayOut/xray.exe")]
    [InlineData(@"C:\WayOut\xray.exe ")]
    public void ExePathsRefused(string path)
    {
        Assert.False(HelperProtocol.TryValidateExePath(
            path, Roots, out _, out _));
    }

    [Fact]
    public void ExePathsAcceptedUnderBothRoots()
    {
        Assert.True(HelperProtocol.TryValidateExePath(
            @"C:\WayOut\cores\xray.exe", Roots, out var clean, out _));
        Assert.Equal(@"C:\WayOut\cores\xray.exe", clean);
        Assert.True(HelperProtocol.TryValidateExePath(
            @"c:\users\u\appdata\local\wayout\aether.exe",
            Roots, out _, out _));
    }

    [Fact]
    public void ConfigOnlyUnderStateAsJson()
    {
        Assert.True(HelperProtocol.TryValidateConfigPath(
            @"C:\Users\u\AppData\Local\WayOut\tun.json",
            Roots, out _, out _));
        Assert.False(HelperProtocol.TryValidateConfigPath(
            @"C:\WayOut\tun.json", Roots, out _, out _));
        Assert.False(HelperProtocol.TryValidateConfigPath(
            @"C:\Users\u\AppData\Local\WayOut\tun.txt",
            Roots, out _, out _));
    }

    [Fact]
    public void UnknownFieldsAndMisplacedFieldsRefused()
    {
        Assert.False(HelperProtocol.TryParse(
            "{\"Op\":\"Ping\",\"Shell\":\"calc\"}",
            Roots, out _, out var refusal));
        Assert.Contains("whitelist", refusal);
        Assert.False(HelperProtocol.TryParse(
            HelperProtocol.Encode(new HelperRequest(
                HelperOp.Ping, XrayPath: @"C:\WayOut\xray.exe")),
            Roots, out _, out refusal));
        Assert.False(HelperProtocol.TryParse(
            HelperProtocol.Encode(new HelperRequest(
                HelperOp.RemoveKillSwitch, TunInterfaceLuid: 123)),
            Roots, out _, out refusal));
        Assert.Contains("LUID", refusal);
    }

    [Fact]
    public async Task BoundedLineReaderCaps()
    {
        using var stream = new MemoryStream(
            System.Text.Encoding.UTF8.GetBytes("ok\n"));
        Assert.Equal("ok",
            await HelperProtocol.ReadBoundedLineAsync(stream));
        using var big = new MemoryStream(
            new byte[HelperProtocol.MaxLineBytes + 10]);
        await Assert.ThrowsAsync<InvalidDataException>(
            () => HelperProtocol.ReadBoundedLineAsync(big));
    }
}

public class HelperOrderingTests
{
    [Fact]
    public void FiltersBeforeCoreAndFallAfter()
    {
        Assert.False(HelperOrdering.Decide(
            HelperSessionState.Idle, HelperOp.StartTunCore).Allowed);
        var up = HelperOrdering.Decide(
            HelperSessionState.Idle, HelperOp.InstallKillSwitch);
        Assert.True(up.Allowed);
        Assert.Equal(HelperSessionState.KillSwitchUp, up.Next);
        var running = HelperOrdering.Decide(
            up.Next, HelperOp.StartTunCore);
        Assert.True(running.Allowed);
        Assert.False(HelperOrdering.Decide(
            running.Next, HelperOp.RemoveKillSwitch).Allowed);
        Assert.False(HelperOrdering.Decide(
            running.Next, HelperOp.Shutdown).Allowed);
        Assert.True(HelperOrdering.Decide(
            running.Next, HelperOp.InstallKillSwitch).Allowed);
        var stopped = HelperOrdering.Decide(
            running.Next, HelperOp.StopTunCore);
        Assert.Equal(HelperSessionState.KillSwitchUp, stopped.Next);
        Assert.True(HelperOrdering.Decide(
            stopped.Next, HelperOp.RemoveKillSwitch).Allowed);
        Assert.True(HelperOrdering.Decide(
            stopped.Next, HelperOp.Shutdown).Allowed);
    }

    [Fact]
    public void SweepIsRecoveryOnlyAndCoreExitKeepsFilters()
    {
        Assert.True(HelperOrdering.Decide(
            HelperSessionState.Idle, HelperOp.SweepKillSwitch).Allowed);
        Assert.False(HelperOrdering.Decide(
            HelperSessionState.KillSwitchUp,
            HelperOp.SweepKillSwitch).Allowed);
        Assert.Equal(HelperSessionState.KillSwitchUp,
            HelperOrdering.OnCoreExit(HelperSessionState.TunRunning));
        Assert.Equal(HelperSessionState.Idle,
            HelperOrdering.OnCoreExit(HelperSessionState.Idle));
    }
}

public class WfpLayoutTests
{
    [Fact]
    public void DataTypeConstants()
    {
        Assert.Equal(0x100u, WfpKillSwitch.FwpV4AddrMask);
        Assert.Equal(0x101u, WfpKillSwitch.FwpV6AddrMask);
        Assert.Equal(1u, WfpKillSwitch.FwpUint8);
        Assert.Equal(2u, WfpKillSwitch.FwpUint16);
        Assert.Equal(4u, WfpKillSwitch.FwpUint64);
        Assert.Equal(12u, WfpKillSwitch.FwpByteBlobType);
    }

    [Fact]
    public void SmallIntegersAreInlineNotPointers()
    {
        var port = WfpKillSwitch.UInt16ValueForTest(67);
        Assert.Equal(WfpKillSwitch.FwpUint16, port.Type);
        Assert.Equal((ushort)67, port.UInt16);
        Assert.Equal((nint)67, port.Pointer);
        var proto = WfpKillSwitch.UInt8ValueForTest(17);
        Assert.Equal(WfpKillSwitch.FwpUint8, proto.Type);
        Assert.Equal((byte)17, proto.UInt8);
    }

    [Fact]
    public void StructSizesOn64Bit()
    {
        if (IntPtr.Size != 8)
        {
            return;
        }
        // FWPM_FILTER0 with the 16-byte context union is 200 bytes
        // on x64/arm64; the 8-byte-union shape was 192 and shifted
        // reserved, filterId and effectiveWeight.
        Assert.Equal(200, WfpKillSwitch.FilterStructSize);
        Assert.Equal(16, WfpKillSwitch.ValueStructSize);
        Assert.Equal(40, WfpKillSwitch.ConditionStructSize);
        Assert.Equal(72, WfpKillSwitch.EnumTemplateStructSize);
    }
}

public class ProxyExactnessTests
{
    [Fact]
    public void WritePlanCarriesNulls()
    {
        var plan = WinInetProxy.WritePlan(
            new ConnectionProxyState(null, 1, null, null, null));
        Assert.Equal(4, plan.Count);
        Assert.Null(plan[1].Value);
        Assert.Null(plan[2].Value);
        Assert.Null(plan[3].Value);
        var empty = WinInetProxy.WritePlan(
            new ConnectionProxyState(null, 1, "", "", ""));
        Assert.Equal("", empty[1].Value);
    }

    [Fact]
    public void RestoreAttemptsEveryConnection()
    {
        var snapshot = new ProxySnapshot(
            [
                new ConnectionProxyState(null, 1, null, null, null),
                new ConnectionProxyState("ras1", 1, null, null, null),
                new ConnectionProxyState("ras2", 1, null, null, null),
            ],
            []);
        var attempted = new List<string>();
        var result = WinInetProxy.RestoreWith(snapshot,
            connection =>
            {
                attempted.Add(connection.ConnectionName ?? "lan");
                return WinInetProxy.Result.Failure("write", 5);
            },
            _ => WinInetProxy.Result.Success("restore-registry"));
        Assert.Equal<string>(["lan", "ras1", "ras2"], attempted);
        // LAN healed by registry, both RAS failures named.
        Assert.False(result.Ok);
        Assert.Contains("restore:ras1", result.Leg);
        Assert.Contains("restore:ras2", result.Leg);
        Assert.DoesNotContain("restore:lan", result.Leg);
    }

    [Fact]
    public void ApplyAttemptsEveryConnection()
    {
        var attempted = new List<string>();
        var result = WinInetProxy.WriteAllWith(
            new ConnectionProxyState(null, 3, "127.0.0.1:1", "<local>", null),
            ["ras1"],
            connection =>
            {
                attempted.Add(connection.ConnectionName ?? "lan");
                return WinInetProxy.Result.Failure("write", 5);
            });
        Assert.Equal<string>(["lan", "ras1"], attempted);
        Assert.False(result.Ok);
    }
}

public class RecoveryValidationTests
{
    internal static RecoveryRecord ValidRecord() => new(
        RecoveryRecord.CurrentSchema,
        DateTimeOffset.UtcNow,
        4242,
        "127.0.0.1:10822",
        10822,
        new ProxySnapshot(
            [new ConnectionProxyState(null, 1, null, null, null),
             new ConnectionProxyState("ras1", 9, null, null,
                 "http://pac.example/x.pac")],
            [new RegistryValueState("ProxyEnable", true, "0", 4),
             new RegistryValueState("ProxyServer", false, null, 0),
             new RegistryValueState("ProxyOverride", false, null, 0),
             new RegistryValueState("AutoConfigURL", false, null, 0),
             new RegistryValueState("AutoDetect", false, null, 0)]),
        null,
        OwnerProcessName: "WayOut",
        OwnerStartTimeUtc: DateTimeOffset.UtcNow.AddMinutes(-5));

    [Fact]
    public void ValidRecordPasses()
    {
        Assert.True(RecoveryRecordValidation.IsValid(
            ValidRecord(), out var refusal), refusal);
    }

    [Fact]
    public void TamperedRecordsAreCorrupt()
    {
        var valid = ValidRecord();
        Assert.False(RecoveryRecordValidation.IsValid(
            valid with { AppliedProxyServer = "10.0.0.5:8080" }, out _));
        Assert.False(RecoveryRecordValidation.IsValid(
            valid with { AppliedPort = 99999 }, out _));
        Assert.False(RecoveryRecordValidation.IsValid(
            valid with
            {
                PriorProxy = valid.PriorProxy with
                {
                    RegistryValues =
                    [
                        new RegistryValueState("Run", true, "calc", 1),
                        .. valid.PriorProxy.RegistryValues.Skip(1),
                    ],
                },
            }, out _));
        Assert.False(RecoveryRecordValidation.IsValid(
            valid with
            {
                PriorEnvironment = new EnvironmentSnapshot(
                    [new RegistryValueState("PATH", true, "x", 0)]),
            }, out _));
        Assert.False(RecoveryRecordValidation.IsValid(
            valid with
            {
                PriorProxy = valid.PriorProxy with
                {
                    Connections =
                    [
                        new ConnectionProxyState(null, 0xFF, null, null, null),
                    ],
                },
            }, out _));
    }

    [Fact]
    public void ClassifyFullComparesEveryConnection()
    {
        var record = ValidRecord();
        var applied = ProxySnapshotEquality.ExpectedApplied(
            record.PriorProxy.Connections,
            record.AppliedProxyServer, record.AppliedBypass);
        Assert.Equal(RecoveryDecision.Verdict.StaleOursRestore,
            RecoveryDecision.ClassifyFull(
                true, false, false, applied, record));
        // Mix of applied and prior is crash mid-apply, still ours.
        Assert.Equal(RecoveryDecision.Verdict.StaleOursRestore,
            RecoveryDecision.ClassifyFull(
                true, false, false,
                [applied[0], record.PriorProxy.Connections[1]], record));
        // One connection matching neither shape is a user ruling.
        Assert.Equal(RecoveryDecision.Verdict.UserChangedSince,
            RecoveryDecision.ClassifyFull(
                true, false, false,
                [applied[0],
                 new ConnectionProxyState("ras1", 3, "10.0.0.5:8080",
                     "<local>", null)],
                record));
        // LAN matching alone no longer passes.
        Assert.Equal(RecoveryDecision.Verdict.UserChangedSince,
            RecoveryDecision.ClassifyFull(
                true, false, false, [applied[0]], record));
        Assert.Equal(RecoveryDecision.Verdict.UserChangedSince,
            RecoveryDecision.ClassifyFull(
                true, false, false, null, record));
    }
}

public class EnvironmentGateTests
{
    [Fact]
    public void ApplyRestoreOrdering()
    {
        var gate = new EnvironmentToggleGate();
        Assert.False(gate.TryBeginRestore(recovery: false));
        Assert.True(gate.TryBeginApply());
        Assert.False(gate.TryBeginApply());
        Assert.True(gate.TryBeginRestore(recovery: false));
        Assert.False(gate.TryBeginRestore(recovery: false));
        Assert.True(gate.TryBeginRestore(recovery: true));
    }
}

public class TunShapeTests
{
    [Fact]
    public void SocksReplyHeaderAndAddressLengths()
    {
        Assert.True(SocksReply.IsSuccessHeader([5, 0, 0, 1]));
        Assert.False(SocksReply.IsSuccessHeader([5, 5, 0, 1]));
        Assert.False(SocksReply.IsSuccessHeader([4, 0, 0, 1]));
        Assert.Equal(4, SocksReply.BoundAddressLength(1));
        Assert.Equal(0, SocksReply.BoundAddressLength(3));
        Assert.Equal(16, SocksReply.BoundAddressLength(4));
        Assert.Equal(-1, SocksReply.BoundAddressLength(2));
    }

    [Fact]
    public void DnsPacketBuildAndAnswer()
    {
        var query = DnsPacket.BuildQuery(0x1234, "www.gstatic.com");
        Assert.Equal(0x12, query[0]);
        Assert.Equal(0x34, query[1]);
        var answer = (byte[])query.Clone();
        answer[2] = 0x81;
        answer[3] = 0x80;
        answer[6] = 0;
        answer[7] = 1;
        Assert.True(DnsPacket.IsAnswerFor(answer, 0x1234));
        Assert.False(DnsPacket.IsAnswerFor(answer, 0x9999));
        answer[3] = 0x83;
        Assert.False(DnsPacket.IsAnswerFor(answer, 0x1234));
    }

    [Fact]
    public void HttpStatusMustBe204()
    {
        Assert.True(TunVerificationRunner.HttpStatusIsSuccess(
            "HTTP/1.1 204 No Content"));
        Assert.False(TunVerificationRunner.HttpStatusIsSuccess(
            "HTTP/1.1 200 OK"));
        Assert.False(TunVerificationRunner.HttpStatusIsSuccess(
            "HTTP/1.1 403 Forbidden"));
        Assert.False(TunVerificationRunner.HttpStatusIsSuccess("junk"));
    }
}

public class UpdateSwapTests
{
    [Fact]
    public void RecoveryDecisionTable()
    {
        Assert.Equal(SwapRecovery.DiscardJournal,
            VerifiedUpdate.DecideRecovery(
                SwapPhase.Prepared, true, true, false));
        Assert.Equal(SwapRecovery.FinishSwap,
            VerifiedUpdate.DecideRecovery(
                SwapPhase.InstallMoved, false, true, true));
        Assert.Equal(SwapRecovery.RollBack,
            VerifiedUpdate.DecideRecovery(
                SwapPhase.InstallMoved, false, false, true));
        Assert.Equal(SwapRecovery.AlreadySwapped,
            VerifiedUpdate.DecideRecovery(
                SwapPhase.Swapped, true, false, true));
        Assert.Equal(SwapRecovery.NeedsUser,
            VerifiedUpdate.DecideRecovery(
                SwapPhase.Swapped, false, false, false));
        Assert.Equal(SwapRecovery.FinishSwap,
            VerifiedUpdate.DecideRecovery(
                SwapPhase.Prepared, false, true, true));
    }

    [Fact]
    public void SwapGuardsAndJournalRoundTrip()
    {
        var parent = Path.Combine(
            Path.GetTempPath(), Path.GetRandomFileName());
        var install = Path.Combine(parent, "WayOut");
        var staged = Path.Combine(parent, "WayOut-staged");
        var previous = Path.Combine(parent, "WayOut-previous");
        try
        {
            Directory.CreateDirectory(install);
            Directory.CreateDirectory(staged);
            File.WriteAllText(Path.Combine(install, "version.txt"), "old");
            File.WriteAllText(Path.Combine(staged, "version.txt"), "new");
            Assert.False(VerifiedUpdate.ValidateSwapPaths(
                install, install, previous, out _));
            Assert.False(VerifiedUpdate.ValidateSwapPaths(
                install, Path.Combine(install, "inner"), previous, out _));
            VerifiedUpdate.Swap(install, staged, previous);
            Assert.Equal("new",
                File.ReadAllText(Path.Combine(install, "version.txt")));
            Assert.Equal("old",
                File.ReadAllText(Path.Combine(previous, "version.txt")));
            var journal = VerifiedUpdate.ReadJournal(install);
            Assert.NotNull(journal);
            Assert.Equal(SwapPhase.Swapped, journal!.Phase);
            VerifiedUpdate.Rollback(install, previous);
            Assert.Equal("old",
                File.ReadAllText(Path.Combine(install, "version.txt")));
            Assert.Null(VerifiedUpdate.ReadJournal(install));
        }
        finally
        {
            if (Directory.Exists(parent))
            {
                Directory.Delete(parent, recursive: true);
            }
        }
    }

    [Fact]
    public void InterruptedSwapFinishesByJournal()
    {
        var parent = Path.Combine(
            Path.GetTempPath(), Path.GetRandomFileName());
        var install = Path.Combine(parent, "WayOut");
        var staged = Path.Combine(parent, "WayOut-staged");
        var previous = Path.Combine(parent, "WayOut-previous");
        try
        {
            Directory.CreateDirectory(staged);
            Directory.CreateDirectory(previous);
            File.WriteAllText(Path.Combine(staged, "version.txt"), "new");
            File.WriteAllText(Path.Combine(previous, "version.txt"), "old");
            // Simulate crash after install moved to previous.
            var journalPath = Path.Combine(
                parent, VerifiedUpdate.JournalFileName);
            File.WriteAllText(journalPath,
                System.Text.Json.JsonSerializer.Serialize(
                    new SwapJournal(SwapPhase.InstallMoved,
                        install, staged, previous,
                        DateTimeOffset.UtcNow)));
            Assert.Equal(SwapRecovery.FinishSwap,
                VerifiedUpdate.RecoverInterruptedSwap(install));
            Assert.Equal("new",
                File.ReadAllText(Path.Combine(install, "version.txt")));
        }
        finally
        {
            if (Directory.Exists(parent))
            {
                Directory.Delete(parent, recursive: true);
            }
        }
    }

    [Fact]
    public void SumsRejectPathsAndAmbiguity()
    {
        var a = new string('a', 64);
        var b = new string('b', 64);
        var sums = VerifiedUpdate.ParseSums(
            $"{a}  WayOut-v1-win-x64.zip\n" +
            $"{b}  WayOut-v1-win-x64.zip\n" +
            $"{a}  ../evil.zip\n");
        Assert.Empty(sums);
    }
}

public class AutostartOrderingTests
{
    [Fact]
    public void EnableCreatesWithoutDeletingFirst()
    {
        var calls = new List<string>();
        var exe = Path.Combine(Path.GetTempPath(), "WayOut.exe");
        var ok = Autostart.SetWith(true, exe, false, args =>
        {
            calls.Add(args[0]);
            return true;
        });
        Assert.True(ok);
        Assert.Equal<string>(["/Create"], calls);
    }

    [Fact]
    public void DisableAbsentTaskIsSuccess()
    {
        var calls = new List<string>();
        var ok = Autostart.SetWith(false, "ignored", false, args =>
        {
            calls.Add(args[0]);
            return false;
        });
        Assert.True(ok);
        Assert.Equal<string>(["/Delete", "/Query"], calls);
    }

    [Fact]
    public void SchtasksLivesInSystem32()
    {
        Assert.Equal(
            Path.Combine(@"C:\Windows\System32", "schtasks.exe"),
            Autostart.SchtasksPath(@"C:\Windows\System32"));
    }
}

public class PhysicalUplinkPickTests
{
    [Fact]
    public void LowestMetricNonTunDefaultRouteWins()
    {
        var names = new Dictionary<int, string>
        {
            [7] = "xray_tun",
            [3] = "Wi-Fi",
            [5] = "Ethernet",
        };
        // TUN default route lingers at the lowest metric on a core
        // restart; the physical road is the next default route.
        var routes = new List<(int, int)> { (7, 5), (3, 35), (5, 25) };
        Assert.Equal("Ethernet",
            TunVerificationRunner.PickPhysicalInterface(routes, names));
        Assert.Equal("Wi-Fi", TunVerificationRunner.PickPhysicalInterface(
            new List<(int, int)> { (3, 35) }, names));
    }

    [Fact]
    public void OnlyTunOrUnknownRoutesRefuse()
    {
        var names = new Dictionary<int, string> { [7] = "xray_tun" };
        Assert.Null(TunVerificationRunner.PickPhysicalInterface(
            new List<(int, int)> { (7, 5), (99, 10) }, names));
        Assert.Null(TunVerificationRunner.PickPhysicalInterface(
            new List<(int, int)>(), names));
    }
}

public class StrandedKillSwitchTests
{
    [Fact]
    public void MarkerVerdictTable()
    {
        // Enumeration decides outright when it answers.
        Assert.Equal(StrandedKillSwitch.Stranded,
            KillSwitchMarker.Decide(markerPresent: false, 3));
        Assert.Equal(StrandedKillSwitch.None,
            KillSwitchMarker.Decide(markerPresent: true, 0));
        Assert.True(KillSwitchMarker.MarkerIsStale(true, 0));
        // Enumeration unavailable: the marker decides, no prompt.
        Assert.Equal(StrandedKillSwitch.Stranded,
            KillSwitchMarker.Decide(markerPresent: true, null));
        Assert.Equal(StrandedKillSwitch.None,
            KillSwitchMarker.Decide(markerPresent: false, null));
        Assert.False(KillSwitchMarker.MarkerIsStale(true, null));
    }

    [Fact]
    public void LanAddressPickNeverShowsWildcardOrLoopback()
    {
        Assert.Equal("192.168.1.5", TunVerificationRunner.PickLanAddress(
            new[] { "127.0.0.1", "169.254.1.2", "192.168.1.5" }));
        Assert.Null(TunVerificationRunner.PickLanAddress(
            new[] { "0.0.0.0", "127.0.0.1" }));
        Assert.Null(TunVerificationRunner.PickLanAddress(
            Array.Empty<string>()));
    }
}
