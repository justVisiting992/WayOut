// SPDX-License-Identifier: AGPL-3.0-only
// Watcher, ghost-adjacent store, dead memory and witness tests.
// Pure state and injected delegates only: no cores, no network, no
// real sockets. The shapes pinned here are the Android copies:
// Mullvad constants, RX-fresh suspension, three-leg inputs, the
// 4096 byte learned gate surroundings, cluster guard branding, and
// sequential witnesses that stop at the first answer.
using WayOut.Core;
using WayOut.Engine;
using Xunit;

namespace WayOut.Core.Tests;

public class WatcherEngineTests
{
    // ---- Mullvad constants and establish sequence ----------------

    [Fact]
    public void MullvadConstantsUnchanged()
    {
        Assert.Equal(10_000, Watcher.HeartbeatPingIntervalMs);
        Assert.Equal(3_000, Watcher.HeartbeatReplyTimeoutMs);
        Assert.Equal(5_000, Watcher.TrafficFlowTimeoutMs);
        Assert.Equal(15_000, Watcher.PingTimeoutMs);
        Assert.Equal(3_000, Watcher.PingDelayMs);
        Assert.Equal(4_000, Watcher.InitialEstablishTimeoutMs);
        Assert.Equal(2, Watcher.EstablishTimeoutMultiplier);
        Assert.Equal(1_000, Watcher.ConnectivityCheckIntervalMs);
        Assert.Equal(5_000, Watcher.InboundTrafficTimeoutMs);
        Assert.Equal(120_000, Watcher.TrafficTimeoutMs);
        Assert.Equal(1_000, Watcher.HandoverDebounceMs);
        Assert.Equal(4_000, Watcher.EstablishPingTimeoutMs(0));
        Assert.Equal(8_000, Watcher.EstablishPingTimeoutMs(1));
        Assert.Equal(15_000, Watcher.EstablishPingTimeoutMs(2));
        Assert.Equal(15_000, Watcher.EstablishPingTimeoutMs(5));
    }

    // ---- WatcherSession ------------------------------------------

    [Fact]
    public void ReceivedFreshSuspendsHeartbeatAndFlowGuardRefusesPing()
    {
        var session = new WatcherSession(0);
        Assert.True(session.NoteCounters(0, 1_000, 1_000));
        Assert.False(session.NoteCounters(1_000, 9_000, 1_000));
        Assert.True(session.ReceivedFresh(1_000));
        Assert.Equal(Watcher.Evaluation.SuspendHeartbeat,
            session.Evaluate(1_000));
        Assert.True(session.FlowGuardSuspends(1_000));
        Assert.True(session.HeartbeatSuspended);
    }

    [Fact]
    public void UploadOnlyFlowStillEarnsPing()
    {
        var session = new WatcherSession(0);
        Assert.True(session.NoteCounters(0, 1_000, 1_000));
        Assert.False(session.NoteCounters(1_000, 1_000, 90_000));
        Assert.False(session.ReceivedFresh(1_000));
        Assert.False(session.FlowGuardSuspends(1_000));
        Assert.Equal(Watcher.Evaluation.SendInitialPing,
            session.Evaluate(1_000));
    }

    [Fact]
    public void UnansweredPingCancelsReceivedFreshSuspension()
    {
        var session = new WatcherSession(0);
        session.NoteCounters(0, 1_000, 1_000);
        session.NoteCounters(1_000, 9_000, 1_000);
        Assert.True(session.ReceivedFresh(1_000));
        session.NotePingSent(1_000);
        session.NotePingNoReply();
        Assert.True(session.Suspicion);
        Assert.False(session.HeartbeatSuspended);
        Assert.False(session.ReceivedFresh(2_000));
        Assert.False(session.FlowGuardSuspends(2_000));
    }

    [Fact]
    public void BaselineAndCounterResetSkipEvaluation()
    {
        var session = new WatcherSession(0);
        Assert.True(session.NoteCounters(0, 5_000, 5_000));
        Assert.False(session.NoteCounters(1_000, 6_000, 5_000));
        Assert.True(session.NoteCounters(2_000, 100, 5_000));
    }

    [Fact]
    public void CounterBlindPingsOnlyAndCountersBackRestart()
    {
        var session = new WatcherSession(0);
        session.NoteCounters(0, 1_000, 1_000);
        Assert.False(session.NoteCounters(1_000, null, null));
        Assert.True(session.CounterBlind);
        Assert.True(session.NoteCounters(2_000, 10, 10));
        Assert.False(session.CounterBlind);
        Assert.True(session.Connecting);
        Assert.Equal(2_000, session.TimeoutReferenceMs);
    }

    [Fact]
    public void IncidentVerdictBoundAndPinnedExemption()
    {
        var session = new WatcherSession(0);
        Assert.True(session.NoteVerdict(pinned: false));
        Assert.True(session.NoteVerdict(pinned: false));
        Assert.True(session.NoteVerdict(pinned: false));
        Assert.False(session.NoteVerdict(pinned: false));
        session.RefundVerdict(pinned: false);
        Assert.True(session.NoteVerdict(pinned: false));

        var pinned = new WatcherSession(0);
        for (var i = 0; i < 5; i++)
            Assert.True(pinned.NoteVerdict(pinned: true));
    }

    [Fact]
    public void ResumeDoesNotMoveReferenceWhilePingUnanswered()
    {
        var session = new WatcherSession(0);
        session.NoteSuspended();
        session.NotePingSent(1_000);
        session.NoteResumed(5_000);
        Assert.Equal(0, session.TimeoutReferenceMs);

        var calm = new WatcherSession(0);
        calm.NoteSuspended();
        calm.NoteResumed(5_000);
        Assert.Equal(5_000, calm.TimeoutReferenceMs);
    }

    [Fact]
    public void EstablishVerdictFallsAtFourSecondsConnecting()
    {
        var session = new WatcherSession(0);
        session.NoteCounters(0, 0, 0);
        Assert.Equal(Watcher.Evaluation.PingTimeout,
            session.Evaluate(4_000));
    }

    // ---- AetherEndpoint ------------------------------------------

    [Theory]
    [InlineData("1.2.3.4:443", "1.2.3.4:443")]
    [InlineData("[2001:0db8:0000:0000:0000:ff00:0042:8329]:443",
        "[2001:db8::ff00:42:8329]:443")]
    [InlineData("[::ffff:1.2.3.4]:8443", "[::ffff:102:304]:8443")]
    [InlineData(" 8.8.8.8:53 ", "8.8.8.8:53")]
    public void EndpointCanonicalForm(string input, string expected) =>
        Assert.Equal(expected, AetherEndpoint.Canonical(input));

    [Theory]
    [InlineData("01.2.3.4:443")]
    [InlineData("example.com:443")]
    [InlineData("1.2.3.4:0")]
    [InlineData("1.2.3.4:65536")]
    [InlineData("1.2.3.256:443")]
    [InlineData("2001:db8::1:443")]
    [InlineData(null)]
    [InlineData("")]
    public void EndpointRejectsUncanonical(string? input) =>
        Assert.Null(AetherEndpoint.Canonical(input));

    [Fact]
    public void GatewayCaptureBothLogShapes()
    {
        Assert.Equal("1.2.3.4:443", AetherEndpoint.FromLogLine(
            "info selected MASQUE gateway 1.2.3.4:443 ok"));
        Assert.Equal("[2001:db8::1]:443", AetherEndpoint.FromLogLine(
            "using cloudflare edge [2001:0db8:0000:0000:0000:0000:0000:0001]:443"));
        Assert.Null(AetherEndpoint.FromLogLine(
            "selected MASQUE gateway example.com:443"));
        Assert.Null(AetherEndpoint.FromLogLine("nothing here"));
    }

    // ---- LearnedMemoryStore --------------------------------------

    private static string TempStorePath()
    {
        var dir = Path.Combine(Path.GetTempPath(),
            "wayout-tests-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(dir);
        return Path.Combine(dir, "aether-networks.json");
    }

    [Fact]
    public void LearnedWinnersCarrierSeparatedPeersNewestFirstBounded()
    {
        var store = new LearnedMemoryStore(TempStorePath());
        for (var i = 1; i <= 6; i++)
            store.SaveWinner("net", "h2", "firefox", "chatgpt.com",
                $"1.2.3.{i}:443", nowMs: i);
        store.SaveWinner("net", "h3-stun", "go", "grok.com",
            "5.6.7.8:443", nowMs: 10);
        var loaded = store.Load("net");
        Assert.NotNull(loaded);
        Assert.Equal("chatgpt.com", loaded!.H2!.Sni);
        Assert.Equal(
            new[] { "1.2.3.6:443", "1.2.3.5:443", "1.2.3.4:443",
                "1.2.3.3:443" },
            loaded.H2.Peers);
        Assert.Equal("grok.com", loaded.H3!.Sni);
        Assert.Equal(new[] { "5.6.7.8:443" }, loaded.H3.Peers);
        Assert.Equal("h3-stun", loaded.LastCarrier);
    }

    [Fact]
    public void LearnedNoGatewayCommitPreservesPeers()
    {
        var store = new LearnedMemoryStore(TempStorePath());
        store.SaveWinner("net", "h2", "firefox", "chatgpt.com",
            "1.2.3.4:443", nowMs: 1);
        store.SaveWinner("net", "h2", "go", "grok.com",
            gateway: null, nowMs: 2);
        var loaded = store.Load("net");
        Assert.Equal("grok.com", loaded!.H2!.Sni);
        Assert.Equal(new[] { "1.2.3.4:443" }, loaded.H2.Peers);
    }

    [Fact]
    public void GhostRecordNeverDeletesWinnerAndRxSaveClearsMatchingOnly()
    {
        var store = new LearnedMemoryStore(TempStorePath());
        var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        store.SaveWinner("net", "h2", "firefox", "chatgpt.com",
            "1.2.3.4:443", now);
        var combo = new GhostEntryGuard.Combination(
            "h2", "chatgpt.com", "firefox", "1.2.3.4:443",
            PinnedPeer: true);
        Assert.NotNull(store.RecordGhost("net", combo, now));
        var withGhost = store.Load("net");
        Assert.NotNull(withGhost!.H2);
        Assert.Single(withGhost.GhostsH2);
        // A different name's RX save leaves the ghost standing.
        store.SaveWinner("net", "h2", "go", "grok.com",
            "9.9.9.9:443", now + 1);
        Assert.Single(store.Load("net")!.GhostsH2);
        // The matching name and peer proving RX clears only it.
        store.SaveWinner("net", "h2", "firefox", "chatgpt.com",
            "1.2.3.4:443", now + 2);
        Assert.Empty(store.Load("net")!.GhostsH2);
    }

    [Fact]
    public void GhostOnlyEntryLoadsAndPruneKeepsCurrentPast32()
    {
        var store = new LearnedMemoryStore(TempStorePath());
        var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        store.RecordGhost("ghost-only",
            new GhostEntryGuard.Combination(
                "h3-stun", "grok.com", "go", null, PinnedPeer: false),
            now);
        var loaded = store.Load("ghost-only");
        Assert.NotNull(loaded);
        Assert.Null(loaded!.H3);
        Assert.Single(loaded.GhostsH3);

        for (var i = 0; i < 40; i++)
            store.SaveWinner("net-" + i, "h2", "firefox",
                "chatgpt.com", "1.2.3.4:443", now + i);
        Assert.NotNull(store.Load("net-39"));
        Assert.Null(store.Load("net-0"));
    }

    [Fact]
    public void CorruptStoreBackedUpAndReset()
    {
        var path = TempStorePath();
        File.WriteAllText(path, "{not json");
        var store = new LearnedMemoryStore(path);
        Assert.Null(store.Load("net"));
        Assert.True(File.Exists(path + ".corrupt"));
        store.SaveWinner("net", "h2", "firefox", "chatgpt.com",
            "1.2.3.4:443", nowMs: 1);
        Assert.NotNull(store.Load("net"));
    }

    [Fact]
    public void WrongTypedFieldsReadAsAbsentNotThrow()
    {
        var path = TempStorePath();
        File.WriteAllText(path,
            """{"net":{"fingerprint":7,"sni":"chatgpt.com","learnedAtMs":"soon","carrier":3,"ghosts":[{"sni":"chatgpt.com","fingerprint":"firefox","peer":null,"incidents":"many"}]}}""");
        var store = new LearnedMemoryStore(path);
        var loaded = store.Load("net");
        Assert.NotNull(loaded);
        Assert.Null(loaded!.H2);
        Assert.Single(loaded.GhostsH2);
        Assert.Null(loaded.GhostsH2[0].Peer);
    }

    // ---- DeadCandidateMemory -------------------------------------

    private static string[] Raws(int count) =>
        Enumerable.Range(0, count).Select(i => "raw-" + i).ToArray();

    [Fact]
    public void ClusterAllFailBrandsNobodyEvenEntryProven()
    {
        var memory = new DeadCandidateMemory();
        var (branded, blocked) = memory.BrandRound(
            Raws(5), distinctTested: 5, proved: 0, cancelled: false,
            entryProven: true, nowMs: 0);
        Assert.Equal(0, branded);
        Assert.True(blocked);
        Assert.Equal(0, memory.Count);
    }

    [Fact]
    public void OneProvedBrandsFailuresSmallRoundNeedsEntryProof()
    {
        var memory = new DeadCandidateMemory();
        var (branded, _) = memory.BrandRound(
            Raws(4), distinctTested: 5, proved: 1, cancelled: false,
            entryProven: true, nowMs: 0);
        Assert.Equal(4, branded);
        Assert.True(memory.IsRemembered("raw-0", 0));

        var small = new DeadCandidateMemory();
        Assert.Equal(0, small.BrandRound(
            Raws(2), distinctTested: 2, proved: 0, cancelled: false,
            entryProven: false, nowMs: 0).Branded);
        Assert.Equal(2, small.BrandRound(
            Raws(2), distinctTested: 2, proved: 0, cancelled: false,
            entryProven: true, nowMs: 0).Branded);
    }

    [Fact]
    public void CancelledBrandsNobodyAndMemoryExpires()
    {
        var memory = new DeadCandidateMemory();
        Assert.Equal(0, memory.BrandRound(
            Raws(3), distinctTested: 3, proved: 1, cancelled: true,
            entryProven: true, nowMs: 0).Branded);
        memory.Remember("raw-x", 0);
        Assert.True(memory.IsRemembered(
            "raw-x", DeadCandidateMemory.MemoryMs));
        Assert.False(memory.IsRemembered(
            "raw-x", DeadCandidateMemory.MemoryMs + 1));
        memory.Remember("raw-y", 0);
        memory.Forget("raw-y");
        Assert.False(memory.IsRemembered("raw-y", 0));
    }

    // ---- Witnesses, injected delegates ---------------------------

    [Fact]
    public async Task EntryWitnessSequentialStopsAtFirstTraceSuccess()
    {
        var calls = new List<string>();
        var result = await Witnesses.EntryAliveAsync(
            TimeSpan.FromSeconds(15),
            (host, path, share, token) =>
            {
                calls.Add(host + path);
                return Task.FromResult(host == "cp.cloudflare.com"
                    ? (200, "fl=1\nip=1.2.3.4\n")
                    : (0, ""));
            },
            CancellationToken.None);
        Assert.True(result.Alive);
        Assert.Equal(
            new[] { "www.cloudflare.com/cdn-cgi/trace",
                "cp.cloudflare.com/cdn-cgi/trace" },
            calls);
    }

    [Fact]
    public async Task EntryWitnessTraceFailThenGstaticSuccessAllFailDead()
    {
        var calls = new List<string>();
        var alive = await Witnesses.EntryAliveAsync(
            TimeSpan.FromSeconds(15),
            (host, path, share, token) =>
            {
                calls.Add(host);
                return Task.FromResult(host == "www.gstatic.com"
                    ? (204, "") : (503, "ip=not-an-ip"));
            },
            CancellationToken.None);
        Assert.True(alive.Alive);
        Assert.Equal(
            new[] { "www.cloudflare.com", "cp.cloudflare.com",
                "one.one.one.one", "www.gstatic.com" },
            calls);

        var dead = await Witnesses.EntryAliveAsync(
            TimeSpan.FromSeconds(15),
            (host, path, share, token) => Task.FromResult((0, "")),
            CancellationToken.None);
        Assert.False(dead.Alive);
    }

    [Fact]
    public async Task OutsideWitnessStopsFirstSuccessSlowLine()
    {
        var calls = new List<string>();
        var online = await Witnesses.JudgeOutsideAsync(
            "192.168.1.2",
            (host, port, timeout, token) =>
            {
                calls.Add(host);
                return Task.FromResult(120L);
            },
            (delay, token) => Task.CompletedTask,
            CancellationToken.None);
        Assert.Equal(OutsideState.Online, online.State);
        Assert.Single(calls);

        var slow = await Witnesses.JudgeOutsideAsync(
            "192.168.1.2",
            (host, port, timeout, token) =>
                Task.FromResult(host == "1.1.1.1" ? -1L : 1_500L),
            (delay, token) => Task.CompletedTask,
            CancellationToken.None);
        Assert.Equal(OutsideState.OnlineSlow, slow.State);
        Assert.Equal(GhostEntryGuard.Outside.OnlineSlow,
            slow.ToGhostOutside());
    }

    [Fact]
    public async Task OutsideWitnessTwoRoundsThenDomesticSplit()
    {
        var calls = new List<string>();
        var delays = 0;
        var international = await Witnesses.JudgeOutsideAsync(
            "192.168.1.2",
            (host, port, timeout, token) =>
            {
                calls.Add(host);
                return Task.FromResult(
                    host == "chabokan.net" ? 80L : -1L);
            },
            (delay, token) =>
            {
                delays++;
                Assert.Equal(
                    TimeSpan.FromMilliseconds(Watcher.PingDelayMs),
                    delay);
                return Task.CompletedTask;
            },
            CancellationToken.None);
        Assert.Equal(OutsideState.InternationalDead,
            international.State);
        Assert.Equal(1, delays);
        Assert.Equal(7, calls.Count);

        var offline = await Witnesses.JudgeOutsideAsync(
            "192.168.1.2",
            (host, port, timeout, token) => Task.FromResult(-1L),
            (delay, token) => Task.CompletedTask,
            CancellationToken.None);
        Assert.Equal(OutsideState.OfflineDead, offline.State);
        Assert.Equal(GhostEntryGuard.Outside.Dead,
            offline.ToGhostOutside());
    }

    [Fact]
    public async Task OutsideWitnessNoBindUnknownAndNoConnects()
    {
        var calls = 0;
        foreach (var bind in new string?[] { null, "2001:db8::1", "junk" })
        {
            var result = await Witnesses.JudgeOutsideAsync(
                bind,
                (host, port, timeout, token) =>
                {
                    calls++;
                    return Task.FromResult(1L);
                },
                (delay, token) => Task.CompletedTask,
                CancellationToken.None);
            Assert.Equal(OutsideState.Unknown, result.State);
            Assert.Equal(GhostEntryGuard.Outside.Unknown,
                result.ToGhostOutside());
        }
        Assert.Equal(0, calls);
    }
    [Fact]
    public async Task OutsideWitnessIPv6TrioAndDualStackLead()
    {
        // Android targets() copied: v6-only gets the v6 trio in
        // order, dual-stack leads with the first v6 witness then
        // the IPv4 trio, sequential stop at first answer.
        var calls = new List<string>();
        var v6Only = await Witnesses.JudgeOutsideAsync(
            new OutsideBinds(null, "2606:4700::1", false, true),
            (host, port, timeout, token) =>
            {
                calls.Add(host);
                return Task.FromResult(
                    host == "2620:fe::fe" ? 90L : -1L);
            },
            (delay, token) => Task.CompletedTask,
            CancellationToken.None);
        Assert.Equal(OutsideState.Online, v6Only.State);
        Assert.Equal(
            new[] { "2606:4700:4700::1111",
                "2001:4860:4860::8888", "2620:fe::fe" },
            calls);

        calls.Clear();
        var dual = await Witnesses.JudgeOutsideAsync(
            new OutsideBinds("192.168.1.2", "2606:4700::1", true, true),
            (host, port, timeout, token) =>
            {
                calls.Add(host);
                return Task.FromResult(50L);
            },
            (delay, token) => Task.CompletedTask,
            CancellationToken.None);
        Assert.Equal(OutsideState.Online, dual.State);
        Assert.Equal(new[] { "2606:4700:4700::1111" }, calls);

        // Single-string road: a global v6 bind selects the trio.
        calls.Clear();
        var single = await Witnesses.JudgeOutsideAsync(
            "2606:4700::1",
            (host, port, timeout, token) =>
            {
                calls.Add(host);
                return Task.FromResult(50L);
            },
            (delay, token) => Task.CompletedTask,
            CancellationToken.None);
        Assert.Equal(OutsideState.Online, single.State);
        Assert.Equal(new[] { "2606:4700:4700::1111" }, calls);
    }

    [Fact]
    public async Task OutsideWitnessUnbindableFamilyDropsNeverDead()
    {
        // Default route but no usable bind: that family drops, no
        // unbound socket rides the TUN, and with nothing left the
        // verdict is Unknown with zero connects.
        var calls = 0;
        foreach (var binds in new[]
        {
            new OutsideBinds(null, null, true, true),
            new OutsideBinds("127.0.0.1", "fe80::1", true, true),
            new OutsideBinds("192.168.1.2", null, false, false),
            new OutsideBinds(null, "fd00::1", false, true),
            new OutsideBinds(null, "2001:db8::1", false, true),
        })
        {
            var result = await Witnesses.JudgeOutsideAsync(
                binds,
                (host, port, timeout, token) =>
                {
                    calls++;
                    return Task.FromResult(1L);
                },
                (delay, token) => Task.CompletedTask,
                CancellationToken.None);
            Assert.Equal(OutsideState.Unknown, result.State);
        }
        Assert.Equal(0, calls);

        // Dual default routes, only v4 bindable: v4 trio alone.
        Assert.Equal(
            new[] { "1.1.1.1", "8.8.8.8", "9.9.9.9" },
            Witnesses.OutsideTargets(
                new OutsideBinds("10.0.0.5", null, true, true)));
    }

    [Fact]
    public void SuspendedSpawnQuotingAndEnvironmentBlock()
    {
        // CommandLineToArgvW vectors: plain stays bare, spaces
        // quote, backslashes double only before a quote or the
        // closing quote, empty argument survives as "".
        Assert.Equal("plain", CoreProcess.QuoteArgument("plain"));
        Assert.Equal("\"a b\"", CoreProcess.QuoteArgument("a b"));
        Assert.Equal("\"\"", CoreProcess.QuoteArgument(""));
        Assert.Equal("\"a\\\"b\"", CoreProcess.QuoteArgument("a\"b"));
        Assert.Equal(
            "\"C:\\Program Files\\WayOut\\\\\"",
            CoreProcess.QuoteArgument("C:\\Program Files\\WayOut\\"));
        Assert.Equal(
            "\"C:\\WayOut\\xray.exe\" run -c \"C:\\state dir\\tun.json\"",
            CoreProcess.BuildCommandLine(
                "C:\\WayOut\\xray.exe",
                new[] { "run", "-c", "C:\\state dir\\tun.json" }));

        var block = CoreProcess.BuildEnvironmentBlockText(
            new Dictionary<string, string?>
            {
                ["B"] = "2",
                ["a"] = "1",
                ["BAD=KEY"] = "x",
                [""] = "x",
                ["GONE"] = null,
                ["=C:"] = "C:\\state",
            });
        Assert.Equal("=C:=C:\\state\0a=1\0B=2\0\0", block);
        Assert.Equal("\0\0", CoreProcess.BuildEnvironmentBlockText(
            new Dictionary<string, string?>()));
    }
}
