// SPDX-License-Identifier: AGPL-3.0-only
// M2 pure-logic tests: recovery decision table, terminal copy text,
// recovery record round trip. The WinINET write and restore road
// itself is device proof, owed at the M2 gate on a real Windows
// machine: kill the app mid-session, next launch restores the prior
// proxy exactly.
using WayOut.Windows;
using Xunit;

namespace WayOut.Windows.Tests;

public class RecoveryDecisionTests
{
    [Fact]
    public void NoRecordIsClean()
    {
        Assert.Equal(
            RecoveryDecision.Verdict.None,
            RecoveryDecision.Classify(false, false, false, null, null));
    }

    [Fact]
    public void StaleOursRestores()
    {
        Assert.Equal(
            RecoveryDecision.Verdict.StaleOursRestore,
            RecoveryDecision.Classify(
                true, false, false, "127.0.0.1:10822", "127.0.0.1:10822"));
    }

    [Fact]
    public void UserChangedSinceNeverClobbers()
    {
        Assert.Equal(
            RecoveryDecision.Verdict.UserChangedSince,
            RecoveryDecision.Classify(
                true, false, false, "10.0.0.5:8080", "127.0.0.1:10822"));
        // Proxy cleared by hand is also a user ruling.
        Assert.Equal(
            RecoveryDecision.Verdict.UserChangedSince,
            RecoveryDecision.Classify(true, false, false, null, "127.0.0.1:10822"));
    }

    [Fact]
    public void OwnerAliveTouchesNothing()
    {
        Assert.Equal(
            RecoveryDecision.Verdict.OwnerAlive,
            RecoveryDecision.Classify(
                true, false, true, "127.0.0.1:10822", "127.0.0.1:10822"));
    }

    [Fact]
    public void CorruptRecordNeverGuesses()
    {
        Assert.Equal(
            RecoveryDecision.Verdict.Corrupt,
            RecoveryDecision.Classify(true, true, false, null, null));
    }
}

public class TerminalProxyTests
{
    [Fact]
    public void CopyTextUsesLivePortAndShellSyntax()
    {
        Assert.Contains("set http_proxy=http://127.0.0.1:20822",
            TerminalProxy.CopyText(TerminalShell.Cmd, 20822));
        Assert.Contains("$env:all_proxy=\"socks5://127.0.0.1:20822\"",
            TerminalProxy.CopyText(TerminalShell.PowerShell, 20822));
        Assert.Contains("export https_proxy=http://127.0.0.1:20822",
            TerminalProxy.CopyText(TerminalShell.GitBash, 20822));
        Assert.Contains("mirrored networking",
            TerminalProxy.CopyText(TerminalShell.Wsl, 20822));
    }

    [Fact]
    public void EveryShellCarriesNoProxy()
    {
        foreach (var shell in Enum.GetValues<TerminalShell>())
        {
            Assert.Contains("no_proxy", TerminalProxy.CopyText(shell, 10822));
            Assert.Contains("localhost", TerminalProxy.CopyText(shell, 10822));
        }
    }
}

public class RecoveryRecordTests
{
    [Fact]
    public void RecordRoundTripsSnapshotPresence()
    {
        var dir = Path.Combine(Path.GetTempPath(), Path.GetRandomFileName());
        try
        {
            var record = new RecoveryRecord(
                RecoveryRecord.CurrentSchema,
                DateTimeOffset.Now,
                1234,
                "127.0.0.1:10822",
                10822,
                new ProxySnapshot(
                    [new ConnectionProxyState(null, 1, null, null, null)],
                    [new RegistryValueState("ProxyEnable", true, "0", 4),
                     new RegistryValueState("ProxyServer", false, null, 0),
                     new RegistryValueState("ProxyOverride", false, null, 0),
                     new RegistryValueState("AutoConfigURL", false, null, 0),
                     new RegistryValueState("AutoDetect", false, null, 0)]),
                null);
            RecoveryRecordStore.Write(dir, record);
            var (read, corrupt) = RecoveryRecordStore.Read(dir);
            Assert.False(corrupt);
            Assert.NotNull(read);
            Assert.Equal("127.0.0.1:10822", read!.AppliedProxyServer);
            Assert.False(read.PriorProxy.RegistryValues[1].Present);
            RecoveryRecordStore.Delete(dir);
            var (gone, goneCorrupt) = RecoveryRecordStore.Read(dir);
            Assert.Null(gone);
            Assert.False(goneCorrupt);
        }
        finally
        {
            if (Directory.Exists(dir))
            {
                Directory.Delete(dir, recursive: true);
            }
        }
    }
}
