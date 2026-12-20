// Shared scenario suite: the 13 rules of tests/scenarios.json, ported
// from the Android tests (GhostEntryGuardTest, DeadMemoryGuardTest,
// ListSeedTest, CountriesTest) and the AetherSupervisor rotation and
// Engine watcher tables. The identical scenarios.json drives the
// Android side; drift is a red test.
using WayOut.Core;
using Xunit;

namespace WayOut.Core.Tests;

public class ScenarioTests
{
    private static GhostEntryGuard.Combination Combo(
        string carrier = "h3-stun",
        string sni = "www.chess.com",
        string fingerprint = "firefox",
        string? peer = "162.159.198.2:443",
        bool pinnedPeer = true) =>
        new(carrier, sni, fingerprint, peer, pinnedPeer);

    [Fact]
    public void GhostNeedsClusterEntryDeadAndOutsideAlive()
    {
        // All three legs together condemn.
        Assert.Equal(
            GhostEntryGuard.Verdict.Ghost,
            GhostEntryGuard.Classify(
                strongZeroShape: GhostEntryGuard.ClusterShape(5, 0),
                proved: 0,
                entryWitness: false,
                outside: GhostEntryGuard.Outside.Online));
        // A slow outside answer is still an answer.
        Assert.Equal(
            GhostEntryGuard.Verdict.Ghost,
            GhostEntryGuard.Classify(true, 0, false, GhostEntryGuard.Outside.OnlineSlow));
        // Each leg missing in turn: no ghost.
        Assert.Equal(
            GhostEntryGuard.Verdict.NoVerdict,
            GhostEntryGuard.Classify(false, 0, false, GhostEntryGuard.Outside.Online));
        Assert.Equal(
            GhostEntryGuard.Verdict.Defer,
            GhostEntryGuard.Classify(true, 0, null, GhostEntryGuard.Outside.Online));
        Assert.Equal(
            GhostEntryGuard.Verdict.EntryAlive,
            GhostEntryGuard.Classify(true, 0, true, GhostEntryGuard.Outside.Online));
        // One proved chain breaks the shape, country rejections included.
        Assert.Equal(
            GhostEntryGuard.Verdict.EntryAlive,
            GhostEntryGuard.Classify(true, 1, false, GhostEntryGuard.Outside.Online));
        Assert.False(GhostEntryGuard.ServeStrongShape(8, 0, 1));
        Assert.True(GhostEntryGuard.ServeStrongShape(5, 0, 0));
        // Cancelled, network down, or serving live: no verdict at all.
        Assert.Equal(
            GhostEntryGuard.Verdict.NoVerdict,
            GhostEntryGuard.Classify(
                true, 0, false, GhostEntryGuard.Outside.Online, cancelled: true));
        Assert.Equal(
            GhostEntryGuard.Verdict.NoVerdict,
            GhostEntryGuard.Classify(
                true, 0, false, GhostEntryGuard.Outside.Online, networkDown: true));
        Assert.Equal(
            GhostEntryGuard.Verdict.NoVerdict,
            GhostEntryGuard.Classify(
                true, 0, false, GhostEntryGuard.Outside.Online, servingLive: true));
        // Strong shape requires at least 5 distinct failed (M6): a
        // whole small pool exhausted under that minimum is not
        // strong, a whole pool at the minimum is.
        Assert.False(GhostEntryGuard.StrongZeroShape(3, 0, 3));
        Assert.False(GhostEntryGuard.StrongZeroShape(4, 0, 4));
        Assert.True(GhostEntryGuard.StrongZeroShape(5, 0, 5));
        Assert.False(GhostEntryGuard.StrongZeroShape(4, 0, 40));
        Assert.False(GhostEntryGuard.StrongZeroShape(0, 0, 0));
        Assert.False(GhostEntryGuard.WholePoolExhaustedShape(3, 0, 3));
    }

    [Fact]
    public void UnknownOutsideDefersNeverGhosts()
    {
        Assert.Equal(
            GhostEntryGuard.Verdict.Defer,
            GhostEntryGuard.Classify(true, 0, false, GhostEntryGuard.Outside.Unknown));
        Assert.Equal(
            GhostEntryGuard.Verdict.Defer,
            GhostEntryGuard.Classify(true, 0, false, null));
        // Outside dead means wait, never condemn.
        Assert.Equal(
            GhostEntryGuard.Verdict.WaitOutside,
            GhostEntryGuard.Classify(true, 0, false, GhostEntryGuard.Outside.Dead));
        // And no flip is allowed off anything but a landed ghost.
        Assert.False(GhostEntryGuard.FlipAllowed(GhostEntryGuard.Verdict.Defer, true));
        Assert.False(GhostEntryGuard.FlipAllowed(GhostEntryGuard.Verdict.WaitOutside, true));
        Assert.False(GhostEntryGuard.FlipAllowed(GhostEntryGuard.Verdict.Ghost, false));
        Assert.True(GhostEntryGuard.FlipAllowed(GhostEntryGuard.Verdict.Ghost, true));
        Assert.True(GhostEntryGuard.FlipAllowed(
            GhostEntryGuard.Verdict.Ghost, false, alreadyCondemned: true));
    }

    [Fact]
    public void EscapeNeverOscillatesBack()
    {
        // The 2026-12-19 log shape: h3 peer, h2 peer, then the old
        // code returned to the h3 remembered combination. Here the
        // condemned set only grows.
        var incident = GhostEntryGuard.Incident.Empty;
        var first = incident.Condemn(Combo());
        Assert.NotNull(first);
        Assert.True(first!.FirstRecord);
        // First pinned peer: peer only, same carrier leads, scan next.
        Assert.Equal(GhostEntryGuard.Lead.SameCarrier, first.Lead);
        Assert.True(GhostEntryGuard.PlanAllowed(
            first.Incident.Avoidance, "h3-stun", "www.chess.com", "firefox"));
        Assert.Empty(GhostEntryGuard.AllowedPeers(
            first.Incident.Avoidance, "h3-stun", new[] { "162.159.198.2:443" }));
        Assert.Equal(
            GhostEntryGuard.GreetingPeerVerdict.RejectCondemnedPeer,
            GhostEntryGuard.GreetingPeerVerdictFor(
                first.Incident.Avoidance, "h3-stun", "162.159.198.2:443"));

        var second = first.Incident.Condemn(
            Combo(carrier: "h2", sni: "grok.com", peer: "162.159.198.1:443"));
        Assert.NotNull(second);
        Assert.Empty(GhostEntryGuard.AllowedPeers(
            second!.Incident.Avoidance, "h3-stun", new[] { "162.159.198.2:443" }));
        Assert.Empty(GhostEntryGuard.AllowedPeers(
            second.Incident.Avoidance, "h2", new[] { "162.159.198.1:443" }));
        Assert.Equal(2, second.Incident.Avoidance.Exact.Count);

        // Duplicate condemnation is idempotent and burns no budget.
        var duplicate = second.Incident.Condemn(Combo());
        Assert.NotNull(duplicate);
        Assert.False(duplicate!.FirstRecord);
        Assert.True(duplicate.AlreadyCondemned);
        Assert.Equal(2, duplicate.Incident.Condemnations);

        // A scan-selected ghost condemns the whole name; the other
        // carrier leads and the name never re-enters the plan.
        var scan = second.Incident.Condemn(Combo(peer: null, pinnedPeer: false));
        Assert.NotNull(scan);
        Assert.Equal(GhostEntryGuard.Lead.OtherCarrier, scan!.Lead);
        Assert.False(GhostEntryGuard.PlanAllowed(
            scan.Incident.Avoidance, "h3-stun", "www.chess.com", "firefox"));
        Assert.False(EntryRotation.AttemptAllowed(
            scan.Incident.Avoidance, Carrier.H3Stun,
            "www.chess.com", "firefox", knownMci: true));
        // Next SNI and next fingerprint stay open: monotonic progress.
        Assert.True(GhostEntryGuard.PlanAllowed(
            scan.Incident.Avoidance, "h3-stun", "grok.com", "firefox"));
        Assert.True(GhostEntryGuard.PlanAllowed(
            scan.Incident.Avoidance, "h3-stun", "www.chess.com", "go"));

        // Second pinned peer under one name also condemns the name.
        var twoPeers = GhostEntryGuard.Incident.Empty.Condemn(Combo())!.Incident
            .Condemn(Combo(peer: "162.159.198.3:443"));
        Assert.Equal(GhostEntryGuard.Lead.OtherCarrier, twoPeers!.Lead);

        // Bulk RX proof clears the incident; trickle preserves it.
        Assert.Equal(scan.Incident, scan.Incident.AfterProof(4095));
        Assert.Equal(
            GhostEntryGuard.Incident.Empty, scan.Incident.AfterProof(4096));
        Assert.Equal(scan.Incident, scan.Incident.AfterOutsideWait());
    }

    [Fact]
    public void ClusterGuardBoundary4()
    {
        // 4 distinct all failing brands failures as before.
        Assert.True(DeadMemoryGuard.ShouldBrandFailures(4, 0, 4, cancelled: false));
        Assert.True(DeadMemoryGuard.ShouldBrandFailures(1, 0, 1, cancelled: false));
        Assert.False(GhostEntryGuard.ClusterShape(4, 0));
    }

    [Fact]
    public void ClusterGuardBoundary5()
    {
        // 5 distinct zero proved brands nobody dead.
        Assert.False(DeadMemoryGuard.ShouldBrandFailures(5, 0, 5, cancelled: false));
        Assert.False(DeadMemoryGuard.ShouldBrandFailures(15, 0, 15, cancelled: false));
        Assert.True(GhostEntryGuard.ClusterShape(5, 0));
        // A cancelled round brands nobody at any size.
        Assert.False(DeadMemoryGuard.ShouldBrandFailures(15, 0, 15, cancelled: true));
        Assert.False(DeadMemoryGuard.ShouldBrandFailures(15, 1, 14, cancelled: true));
    }

    [Fact]
    public void ClusterGuardOneSuccess()
    {
        // One success brands failures as before; a country rejection
        // still proves traffic, so it counts as proved.
        Assert.True(DeadMemoryGuard.ShouldBrandFailures(15, 1, 14, cancelled: false));
        Assert.True(DeadMemoryGuard.ShouldBrandFailures(15, 3, 12, cancelled: false));
        Assert.False(GhostEntryGuard.ClusterShape(15, 1));
    }

    [Fact]
    public void MemoryCommitOnlyPast4096()
    {
        Assert.False(LearnedMemory.ShouldCommit(0));
        Assert.False(LearnedMemory.ShouldCommit(4095));
        Assert.True(LearnedMemory.ShouldCommit(4096));
        Assert.False(GhostEntryGuard.DataPlaneProved(4095, 0));
        Assert.True(GhostEntryGuard.DataPlaneProved(4096, 0));
        Assert.True(GhostEntryGuard.DataPlaneProved(0, 1));

        var gate = new LearnedMemory.PendingWinnerGate("net-a", spawnGen: 7, baselineRx: 1000);
        Assert.Equal(
            LearnedMemory.NoteOutcome.Waiting,
            gate.NoteReceivedBytes(1000 + 4095, "net-a", 7, spawnAlive: true));
        Assert.Equal(
            LearnedMemory.NoteOutcome.Committed,
            gate.NoteReceivedBytes(1000 + 4096, "net-a", 7, spawnAlive: true));

        // Counter reset rebases; the reset itself never fakes the gate.
        var reset = new LearnedMemory.PendingWinnerGate("net-a", 7, baselineRx: 9000);
        Assert.Equal(
            LearnedMemory.NoteOutcome.Rebased,
            reset.NoteReceivedBytes(100, "net-a", 7, spawnAlive: true));
        Assert.Equal(
            LearnedMemory.NoteOutcome.Waiting,
            reset.NoteReceivedBytes(100 + 4095, "net-a", 7, spawnAlive: true));

        // Spawn or network move discards the pending winner.
        var moved = new LearnedMemory.PendingWinnerGate("net-a", 7, baselineRx: 0);
        Assert.Equal(
            LearnedMemory.NoteOutcome.Discarded,
            moved.NoteEntryReceivedBytes(100_000, "net-b", 7, spawnAlive: true));
        var dead = new LearnedMemory.PendingWinnerGate("net-a", 7, baselineRx: 0);
        Assert.Equal(
            LearnedMemory.NoteOutcome.Discarded,
            dead.NoteEntryReceivedBytes(100_000, "net-a", 7, spawnAlive: false));
        // Entry bytes (the list body) commit on the same gate.
        var entry = new LearnedMemory.PendingWinnerGate("net-a", 7, baselineRx: 0);
        Assert.Equal(
            LearnedMemory.NoteOutcome.Committed,
            entry.NoteEntryReceivedBytes(4096, "net-a", 7, spawnAlive: true));
    }

    [Fact]
    public void DemotionAfterTwoIncidentsClearsOnRx()
    {
        long now = 1_700_000_000_000L;
        var records = GhostEntryGuard.MemoryEvidence.RecordGhost(
            Array.Empty<GhostEntryGuard.MemoryEvidence>(), Combo(), now);
        // One transient ghost changes nothing persistent.
        Assert.False(GhostEntryGuard.ShouldDemotePeer(1));
        Assert.Empty(GhostEntryGuard.DemotedPeers(records, now));
        Assert.Equal(
            new[] { "162.159.198.2:443", "162.159.198.9:443" },
            GhostEntryGuard.LeadPeers(
                records, new[] { "162.159.198.2:443", "162.159.198.9:443" }, now));

        // Second separate incident demotes the pinned lead: scan
        // first, no next peer promoted into its place.
        records = GhostEntryGuard.MemoryEvidence.RecordGhost(records, Combo(), now + 1000);
        Assert.True(GhostEntryGuard.ShouldDemotePeer(2));
        Assert.Contains("162.159.198.2:443", GhostEntryGuard.DemotedPeers(records, now + 1000));
        Assert.Empty(GhostEntryGuard.LeadPeers(
            records, new[] { "162.159.198.2:443", "162.159.198.9:443" }, now + 1000));
        // A demoted peer behind the head only leaves the pin queue.
        Assert.Equal(
            new[] { "162.159.198.9:443" },
            GhostEntryGuard.LeadPeers(
                records, new[] { "162.159.198.9:443", "162.159.198.2:443" }, now + 1000));
        // The name demotes too after two incidents under it.
        Assert.True(GhostEntryGuard.NameDemoted(
            records, "www.chess.com", "firefox", now + 1000));
        Assert.True(GhostEntryGuard.SniDemoted(records, "www.chess.com", now + 1000));

        // RX-proven success clears only the matching record.
        var other = GhostEntryGuard.MemoryEvidence.RecordGhost(
            records,
            Combo(sni: "grok.com", peer: "162.159.198.5:443"),
            now + 2000);
        var cleared = GhostEntryGuard.ClearedByRx(
            other, "www.chess.com", "firefox", "162.159.198.2:443");
        Assert.Null(GhostEntryGuard.MemoryRecord(
            cleared, "www.chess.com", "firefox", "162.159.198.2:443"));
        Assert.NotNull(GhostEntryGuard.MemoryRecord(
            cleared, "grok.com", "firefox", "162.159.198.5:443"));

        // Decay restores the lead: one incident per week.
        long later = now + 1000 + 2 * GhostEntryGuard.MemoryDecayMs;
        Assert.Empty(GhostEntryGuard.DemotedPeers(records, later));
    }

    [Fact]
    public void SniRotationKnownMci()
    {
        // Non-MCI order verbatim, grok.com second, blocked name absent.
        var plain = EntryRotation.SnisFor(Carrier.H2, null, knownMci: false);
        Assert.Equal(BrainConstants.SniOrder, plain);
        Assert.Equal("chatgpt.com", plain[0]);
        Assert.Equal("grok.com", plain[1]);
        Assert.DoesNotContain(BrainConstants.BlockedSni, plain);

        // Known MCI: h2 leads grok.com, h3 leads www.chess.com.
        Assert.Equal(
            "grok.com",
            EntryRotation.SnisFor(Carrier.H2, null, knownMci: true)[0]);
        Assert.Equal(
            "www.chess.com",
            EntryRotation.SnisFor(Carrier.H3Stun, null, knownMci: true)[0]);

        // Learned second under the prescribed lead, even when the
        // learned name would otherwise front the rotation.
        var learnedSecond = EntryRotation.SnisFor(
            Carrier.H2, "chat.openai.com", knownMci: true);
        Assert.Equal("grok.com", learnedSecond[0]);
        Assert.Equal("chat.openai.com", learnedSecond[1]);
        // Off MCI the learned winner fronts.
        Assert.Equal(
            "chat.openai.com",
            EntryRotation.SnisFor(Carrier.H2, "chat.openai.com", knownMci: false)[0]);
        // A demoted prescribed name is not re-fronted by prescription.
        var demoted = EntryRotation.SnisFor(
            Carrier.H2, null, knownMci: true, prescribedSniDemoted: true);
        Assert.Equal("chatgpt.com", demoted[0]);
        Assert.Equal("grok.com", demoted[1]);
        // A demoted winner name fronts nothing.
        Assert.Equal(
            "chatgpt.com",
            EntryRotation.SnisFor(
                Carrier.H2, "chat.openai.com",
                knownMci: false, winnerNameDemoted: true)[0]);
        // No duplicates, ever.
        Assert.Equal(8, learnedSecond.Distinct().Count());
    }

    [Fact]
    public void FingerprintNeverChromeOnIrMci()
    {
        // Patt's five in rotation order, chrome last.
        Assert.Equal(
            new[] { "firefox", "chrome-120", "go", "semi-python", "chrome" },
            EntryRotation.FingerprintsFor(null));
        // Learned winner fronts, chrome included off MCI.
        Assert.Equal("chrome", EntryRotation.FingerprintsFor("chrome")[0]);
        // IR-MCI rotation excludes chrome entirely, learned or not.
        Assert.DoesNotContain(
            "chrome", EntryRotation.AllowedFingerprints(null, knownMci: true));
        Assert.DoesNotContain(
            "chrome", EntryRotation.AllowedFingerprints("chrome", knownMci: true));
        Assert.Equal(
            4, EntryRotation.AllowedFingerprints(null, knownMci: true).Count);
        Assert.Contains(
            "chrome", EntryRotation.AllowedFingerprints(null, knownMci: false));
        // chrome-120 is a different shape and stays.
        Assert.Contains(
            "chrome-120", EntryRotation.AllowedFingerprints(null, knownMci: true));
        // Attempt admissibility says the same, and the blocked SNI is
        // out on every road.
        Assert.False(EntryRotation.AttemptAllowed(
            GhostEntryGuard.Avoidance.Empty, Carrier.H2,
            "grok.com", "chrome", knownMci: true));
        Assert.True(EntryRotation.AttemptAllowed(
            GhostEntryGuard.Avoidance.Empty, Carrier.H2,
            "grok.com", "chrome", knownMci: false));
        Assert.False(EntryRotation.AttemptAllowed(
            GhostEntryGuard.Avoidance.Empty, Carrier.H2,
            BrainConstants.BlockedSni, "firefox", knownMci: false));
    }

    [Fact]
    public void SeedPrecedence()
    {
        long maxAge = 12L * 60 * 60 * 1000;
        // Fresh cache wins; seed never consulted, no fetch, no refresh.
        var fresh = ListSeed.DecidePlan(
            cacheUsable: true, cacheAgeMs: 1000, maxAge, seedUsable: true);
        Assert.True(fresh.UseCache);
        Assert.False(fresh.TryFetchFirst);
        Assert.False(fresh.SeedFallback);
        Assert.False(fresh.QueueRefreshAfterConnect);
        // Cache at exact max age is still fresh.
        Assert.False(ListSeed.DecidePlan(true, maxAge, maxAge, true)
            .QueueRefreshAfterConnect);
        // Stale usable cache serves the connect, refresh queued after,
        // seed still not consulted.
        var stale = ListSeed.DecidePlan(true, maxAge + 1, maxAge, seedUsable: true);
        Assert.True(stale.UseCache);
        Assert.True(stale.QueueRefreshAfterConnect);
        Assert.False(stale.SeedFallback);
        // No usable cache: bounded download first, seed behind it.
        var noCache = ListSeed.DecidePlan(false, 0, maxAge, seedUsable: true);
        Assert.False(noCache.UseCache);
        Assert.True(noCache.TryFetchFirst);
        Assert.True(noCache.SeedFallback);
        Assert.Equal(ListSeed.FetchTimeoutWithSeedMs, noCache.FetchTimeoutMs);
        // No cache and no seed keeps the full fetch deadline.
        var bare = ListSeed.DecidePlan(false, 0, maxAge, seedUsable: false);
        Assert.False(bare.SeedFallback);
        Assert.Equal(ListSeed.FetchTimeoutWithoutSeedMs, bare.FetchTimeoutMs);
        Assert.True(
            ListSeed.FetchTimeoutWithSeedMs < ListSeed.FetchTimeoutWithoutSeedMs);
        // Seed is never written to the cache file, in any plan.
        Assert.False(fresh.SeedWrittenToCache);
        Assert.False(stale.SeedWrittenToCache);
        Assert.False(noCache.SeedWrittenToCache);
        // Usable floor boundaries: a one-config or torn cache is no
        // cache, so it cannot beat the seed.
        Assert.False(ListSeed.IsUsableList(0));
        Assert.False(ListSeed.IsUsableList(1));
        Assert.False(ListSeed.IsUsableList(ListSeed.MinUsableConfigs - 1));
        Assert.True(ListSeed.IsUsableList(ListSeed.MinUsableConfigs));
        // Stale recovery: once, never for a sole pick.
        Assert.Equal(
            ListSeed.StaleRecovery.DownloadThenSeed,
            ListSeed.StaleCacheRecovery(
                ListSeed.Source.StaleCache, zeroProved: true,
                solePick: false, alreadyRecovered: false));
        Assert.Equal(
            ListSeed.StaleRecovery.None,
            ListSeed.StaleCacheRecovery(
                ListSeed.Source.StaleCache, true, solePick: true, false));
        Assert.Equal(
            ListSeed.StaleRecovery.None,
            ListSeed.StaleCacheRecovery(
                ListSeed.Source.FreshCache, true, false, false));
    }

    [Fact]
    public void CountryUnder10SelectedStays()
    {
        static (Countries.Country, int) C(string code, int count) =>
            (new Countries.Country(code, code), count);

        // Nine omitted, ten shown, zero never shows.
        var visible = Countries.Visible(
            new[] { C("DE", 9), C("NL", 10), C("US", 500) }, selectedCode: null);
        Assert.Equal(new[] { "NL", "US" }, visible.Select(it => it.Country.Code));
        Assert.Equal(
            new[] { "NL" },
            Countries.Visible(new[] { C("DE", 0), C("NL", 10) }, (string?)null)
                .Select(it => it.Country.Code));

        // Selected below 10 stays visible; unselected below 10 goes.
        var selected = Countries.Visible(
            new[] { C("DE", 3), C("NL", 9), C("US", 10) }, selectedCode: "DE");
        Assert.Equal(new[] { "DE", "US" }, selected.Select(it => it.Country.Code));

        // A non-country selection grants no exception.
        Assert.Equal(
            new[] { "US" },
            Countries.Visible(new[] { C("DE", 3), C("US", 10) }, "SAVED")
                .Select(it => it.Country.Code));

        // Absent selected dynamic country resurrects at zero, from
        // its code alone through the name lookup, sorted into place.
        var resurrected = Countries.Visible(
            new[]
            {
                (new Countries.Country("NL", "Netherlands"), 10),
                (new Countries.Country("US", "United States"), 500),
            },
            "EE",
            code => code == "EE" ? "Estonia" : null);
        Assert.Equal(
            new[] { "EE", "NL", "US" }, resurrected.Select(it => it.Country.Code));
        Assert.Equal(0, resurrected[0].Count);
        Assert.Equal("Estonia", resurrected[0].Country.EnglishName);

        // Present selected at zero stays without duplicating.
        Assert.Equal(
            new[] { "DE", "US" },
            Countries.Visible(
                new[] { C("DE", 0), C("US", 10) },
                new Countries.Country("DE", "Germany"))
                .Select(it => it.Country.Code));

        // EU never resurrects, by object or by code.
        Assert.Equal(
            new[] { "US" },
            Countries.Visible(
                new[] { C("US", 10) }, new Countries.Country("EU", "Europe"))
                .Select(it => it.Country.Code));
        Assert.Equal(
            new[] { "US" },
            Countries.Visible(new[] { C("US", 10) }, "EU")
                .Select(it => it.Country.Code));

        // Count source: tiny cache yields to seed, usable cache never
        // touches the seed, tiny both sides counts neither.
        Assert.Equal(
            13_092,
            Countries.CountedCandidateCount(
                ListSeed.MinUsableConfigs - 1, () => 13_092));
        bool seedRead = false;
        Assert.Equal(
            ListSeed.MinUsableConfigs,
            Countries.CountedCandidateCount(
                ListSeed.MinUsableConfigs,
                () => { seedRead = true; return 13_092; }));
        Assert.False(seedRead);
        Assert.Equal(
            0,
            Countries.CountedCandidateCount(1, () => ListSeed.MinUsableConfigs - 1));
    }

    [Fact]
    public void WatcherClassification()
    {
        // Ghost watcher action table.
        var ghost = GhostEntryGuard.Verdict.Ghost;
        Assert.Equal(
            GhostEntryGuard.WatcherAction.Defer,
            GhostEntryGuard.DecideWatcherAction(null, ghost, condemnSucceeded: true));
        Assert.Equal(
            GhostEntryGuard.WatcherAction.SwitchExit,
            GhostEntryGuard.DecideWatcherAction(true, null));
        Assert.Equal(
            GhostEntryGuard.WatcherAction.SwitchExit,
            GhostEntryGuard.DecideWatcherAction(
                false, GhostEntryGuard.Verdict.EntryAlive));
        Assert.Equal(
            GhostEntryGuard.WatcherAction.WaitOutside,
            GhostEntryGuard.DecideWatcherAction(
                false, GhostEntryGuard.Verdict.WaitOutside,
                lastVerdictWasEntry: true));
        Assert.Equal(
            GhostEntryGuard.WatcherAction.Defer,
            GhostEntryGuard.DecideWatcherAction(
                false, GhostEntryGuard.Verdict.Defer, lastVerdictWasEntry: true));
        Assert.Equal(
            GhostEntryGuard.WatcherAction.Defer,
            GhostEntryGuard.DecideWatcherAction(false, null));
        Assert.Equal(
            GhostEntryGuard.WatcherAction.RecoverEntry,
            GhostEntryGuard.DecideWatcherAction(false, ghost, condemnSucceeded: true));
        Assert.Equal(
            GhostEntryGuard.WatcherAction.RecoverEntry,
            GhostEntryGuard.DecideWatcherAction(
                false, ghost, condemnSucceeded: true, lastVerdictWasEntry: true));
        // Already-standing condemnation recovers once, then alternates.
        Assert.Equal(
            GhostEntryGuard.WatcherAction.RecoverEntry,
            GhostEntryGuard.DecideWatcherAction(false, ghost, alreadyCondemned: true));
        Assert.Equal(
            GhostEntryGuard.WatcherAction.SwitchExit,
            GhostEntryGuard.DecideWatcherAction(
                false, ghost, alreadyCondemned: true, lastVerdictWasEntry: true));
        // Refused condemnation never flips blind.
        Assert.Equal(
            GhostEntryGuard.WatcherAction.Defer,
            GhostEntryGuard.DecideWatcherAction(false, ghost));
        Assert.Equal(
            GhostEntryGuard.WatcherAction.SwitchExit,
            GhostEntryGuard.DecideWatcherAction(
                false, ghost, lastVerdictWasEntry: true));

        // Mullvad establish sequence: 4s, 8s, 15s cap.
        Assert.Equal(4_000, Watcher.EstablishPingTimeoutMs(0));
        Assert.Equal(8_000, Watcher.EstablishPingTimeoutMs(1));
        Assert.Equal(15_000, Watcher.EstablishPingTimeoutMs(2));
        Assert.Equal(15_000, Watcher.EstablishPingTimeoutMs(9));

        // Pin negates watcher recovery.
        Assert.Equal(
            Watcher.Recovery.RestartMonitoringSameConfig,
            Watcher.RecoveryFor(pinned: true));
        Assert.Equal(
            Watcher.Recovery.SwitchExit, Watcher.RecoveryFor(pinned: false));

        static Watcher.Tick Tick(
            long now = 100_000,
            bool connecting = false,
            bool counterBlind = false,
            bool suspended = false,
            bool receivedFresh = false,
            bool pingUnanswered = false,
            long timeoutReference = 100_000,
            long? lastRequest = 99_000,
            long? lastReply = 99_500,
            long? seenRx = 99_500,
            long? seenTx = 99_500,
            int retryAttempt = 0) =>
            new(now, connecting, retryAttempt, counterBlind, suspended,
                receivedFresh, pingUnanswered, timeoutReference,
                lastRequest, lastReply, seenRx, seenTx);

        // Received flow suspends the heartbeat in every mode.
        Assert.Equal(
            Watcher.Evaluation.SuspendHeartbeat,
            Watcher.Evaluate(Tick(receivedFresh: true)));
        Assert.Equal(
            Watcher.Evaluation.SuspendHeartbeat,
            Watcher.Evaluate(Tick(connecting: true, receivedFresh: true)));
        // Connecting: initial ping, next ping after ping delay, then
        // ping timeout on the establish budget.
        Assert.Equal(
            Watcher.Evaluation.SendInitialPing,
            Watcher.Evaluate(Tick(connecting: true, lastRequest: null)));
        Assert.Equal(
            Watcher.Evaluation.SendNextPing,
            Watcher.Evaluate(Tick(connecting: true, lastRequest: 96_000)));
        Assert.Equal(
            Watcher.Evaluation.Ok,
            Watcher.Evaluate(Tick(connecting: true, lastRequest: 99_000)));
        Assert.Equal(
            Watcher.Evaluation.PingTimeout,
            Watcher.Evaluate(Tick(
                connecting: true, timeoutReference: 96_000, lastRequest: 99_000)));
        // Established, quiet but inside every timeout: ok, then the
        // heartbeat ping when upload flowed fresh.
        Assert.Equal(Watcher.Evaluation.Ok, Watcher.Evaluate(Tick()));
        Assert.Equal(
            Watcher.Evaluation.SendHeartbeatPing,
            Watcher.Evaluate(Tick(lastRequest: 89_000, seenTx: 99_000)));
        Assert.Equal(
            Watcher.Evaluation.SuspendHeartbeat,
            Watcher.Evaluate(Tick(lastRequest: 89_000, seenTx: 80_000)));
        // Stall verdicts: traffic timeout and inbound timeout.
        Assert.Equal(
            Watcher.Evaluation.TrafficTimeout,
            Watcher.Evaluate(Tick(
                now: 300_000, suspended: true, timeoutReference: 300_000,
                lastRequest: 290_000, lastReply: 290_500,
                seenRx: 100_000, seenTx: 100_000)));
        Assert.Equal(
            Watcher.Evaluation.InboundTrafficTimeout,
            Watcher.Evaluate(Tick(
                lastRequest: 96_000, lastReply: 96_500,
                seenRx: 90_000, seenTx: 95_000)));
        // Ping timeout past the reference, unless heartbeat suspended
        // with no unanswered ping outstanding.
        Assert.Equal(
            Watcher.Evaluation.PingTimeout,
            Watcher.Evaluate(Tick(timeoutReference: 80_000)));
        Assert.Equal(
            Watcher.Evaluation.Ok,
            Watcher.Evaluate(Tick(timeoutReference: 80_000, suspended: true)));
        Assert.Equal(
            Watcher.Evaluation.PingTimeout,
            Watcher.Evaluate(Tick(
                timeoutReference: 80_000, suspended: true, pingUnanswered: true)));
        // Counter-blind mode still heartbeats on Mullvad timings.
        Assert.Equal(
            Watcher.Evaluation.SendHeartbeatPing,
            Watcher.Evaluate(Tick(counterBlind: true, lastRequest: 89_000)));
        Assert.Equal(
            Watcher.Evaluation.SendInitialPing,
            Watcher.Evaluate(Tick(counterBlind: true, lastRequest: null)));

        // Flow proof helpers: fresh received counters prove, an
        // unanswered ping cancels the proof.
        Assert.True(Watcher.ReceivedFresh(100_000, false, 96_000, null));
        Assert.False(Watcher.ReceivedFresh(100_000, true, 96_000, null));
        Assert.False(Watcher.ReceivedFresh(100_000, false, 90_000, null));
        Assert.True(Watcher.PingUnanswered(100_000, false, 96_000, 95_000));
        Assert.False(Watcher.PingUnanswered(100_000, false, 99_000, 99_500));
    }

    [Fact]
    public void SharedConstantsAreReadOnly()
    {
        // No caller can mutate the shared tables through a cast.
        Assert.IsNotType<string[]>(BrainConstants.SniOrder);
        Assert.IsNotType<string[]>(BrainConstants.Fingerprints);
        Assert.IsNotType<string[]>(BrainConstants.OutsideWitnessHosts);
        Assert.IsNotType<Countries.Country[]>(Countries.All);
        Assert.True(((System.Collections.IList)BrainConstants.SniOrder).IsReadOnly);
        Assert.True(((System.Collections.IList)Countries.All).IsReadOnly);
        // The shared empty avoidance is frozen, not a castable set.
        Assert.IsNotType<HashSet<GhostEntryGuard.Combination>>(
            GhostEntryGuard.Avoidance.Empty.Exact);
        Assert.IsNotType<HashSet<GhostEntryGuard.Combination>>(
            GhostEntryGuard.Incident.Empty.Recorded);
    }

    [Fact]
    public void FutureCacheIsStaleNeverFresh()
    {
        long maxAge = 12L * 60 * 60 * 1000;
        // Negative age (future-dated cache) serves with refresh.
        var future = ListSeed.DecidePlan(true, -1, maxAge, seedUsable: true);
        Assert.True(future.UseCache);
        Assert.True(future.QueueRefreshAfterConnect);
        // Exactly max age is still fresh, parity with the engine.
        var boundary = ListSeed.DecidePlan(true, maxAge, maxAge, seedUsable: true);
        Assert.True(boundary.UseCache);
        Assert.False(boundary.QueueRefreshAfterConnect);
    }
}

public class EntryPlanTests
{
    [Fact]
    public void PlanReachesEverySniAndFingerprintOnBothCarriers()
    {
        var plan = EntryRotation.Plan(Carrier.H2, knownMci: false);
        // 8 SNIs x 5 fingerprints x 2 carriers, all pairs present.
        Assert.Equal(80, plan.Count);
        Assert.Equal(80, plan.Distinct().Count());
        foreach (var carrier in new[] { Carrier.H2, Carrier.H3Stun })
        {
            var mine = plan.Where(p => p.Carrier == carrier).ToList();
            Assert.Equal(
                BrainConstants.SniOrder.OrderBy(s => s),
                mine.Select(p => p.Sni).Distinct().OrderBy(s => s));
            Assert.Equal(
                BrainConstants.Fingerprints.OrderBy(f => f),
                mine.Select(p => p.Fingerprint).Distinct().OrderBy(f => f));
            // Within the first SNI-list length of attempts on this
            // carrier, every SNI and every fingerprint appeared:
            // not the old four-deep diagonal.
            var head = mine.Take(BrainConstants.SniOrder.Count).ToList();
            Assert.Equal(BrainConstants.SniOrder.Count,
                head.Select(p => p.Sni).Distinct().Count());
            Assert.Equal(BrainConstants.Fingerprints.Count,
                head.Select(p => p.Fingerprint).Distinct().Count());
        }
        // Carriers alternate, lead pair first, SNI order starts
        // chatgpt.com, grok.com, www.chess.com per carrier.
        Assert.Equal(Carrier.H2, plan[0].Carrier);
        Assert.Equal(Carrier.H3Stun, plan[1].Carrier);
        Assert.Equal("chatgpt.com", plan[0].Sni);
        Assert.Equal("firefox", plan[0].Fingerprint);
        var h2Snis = plan.Where(p => p.Carrier == Carrier.H2)
            .Take(3).Select(p => p.Sni).ToList();
        Assert.Equal(
            new[] { "chatgpt.com", "grok.com", "www.chess.com" }, h2Snis);
    }

    [Fact]
    public void PlanKnownMciNeverChromeAndLeadsPrescribed()
    {
        var plan = EntryRotation.Plan(Carrier.H3Stun, knownMci: true);
        Assert.DoesNotContain(plan, p => p.Fingerprint == "chrome");
        Assert.Equal("www.chess.com", plan[0].Sni);
        var h2 = plan.First(p => p.Carrier == Carrier.H2);
        Assert.Equal("grok.com", h2.Sni);
    }
}
