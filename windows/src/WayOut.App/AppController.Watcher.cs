// SPDX-License-Identifier: AGPL-3.0-only
// Watcher, ghost, learned memory and dead memory wiring, the
// Windows road of Android Engine's stall watcher and ghost escape.
// The decision tables are Core's (Watcher, WatcherSession,
// GhostEntryGuard, LearnedMemory, DeadMemoryGuard, Mullvad
// constants unchanged); the witnesses and stores are Engine's; this
// partial owns only execution: heartbeat ping only when the
// evaluation asks and received flow is stale, exit switch, entry
// recovery, sequential witnesses, three-leg condemnation, RX-gated
// learned commit, cluster-guarded dead branding, TUN and helper
// death poll. Selection itself stays CheckedFirstSelection's; the
// seams here are the batch verdict wrapper and the entry attempt
// plan, nothing inside the batch.
//
// Named Windows adaptations: counters are the serving plus TUN core
// inbound totals sampled every three seconds (each sample spawns
// the stats query), so the watcher ticks each second on the last
// sample; the outside witness binds the physical uplink address and
// reads Unknown under a kill switch that permits only the cores,
// which defers condemnation and falls to plain entry recovery
// without condemning; entry witness dead with no bound strong shape
// likewise recovers plainly instead of deferring forever, bounded
// by the incident verdict count. Nothing here is device-proven yet.
using System.Diagnostics;
using System.IO;
using WayOut.Core;
using WayOut.Engine;
using WayOut.Windows;

namespace WayOut.App;

public sealed partial class AppController
{
    // Plan section 4 real-delay budget: gstatic/google 204 inside
    // 12 seconds. The watcher ping is one attempt, Android shape.
    private static readonly TimeSpan WatcherPingTimeout =
        TimeSpan.FromSeconds(12);

    private readonly DeadCandidateMemory _deadMemory = new();
    private WatcherSession? _watcher;
    private GhostEntryGuard.Incident _ghostIncident =
        GhostEntryGuard.Incident.Empty;
    private bool? _lastVerdictWasEntry;
    private long _ghostRxBaselineSessionDown = -1;
    private int _condemnedPeerRejections;
    private Carrier? _ghostLeadCarrier;
    private string? _pendingNetworkKey;
    private long _pendingNetworkSinceMs;
    private string? _pendingGuestKey;
    private long _pendingGuestSinceMs;
    private string? _lastGatewaySeen;
    private BatchEvidence? _lastBatchEvidence;
    private PendingWinner? _pendingWinner;
    private (long Down, long Up)? _lastTrafficTotals;

    private sealed record BatchEvidence(
        int Tested,
        int Proved,
        int Failed,
        int PoolSize,
        GhostEntryGuard.Combination? Combination,
        long SessionGeneration,
        string? NetworkKey,
        long AetherSpawnGeneration,
        bool StrongZeroShape);

    private sealed record PendingWinner(
        LearnedMemory.PendingWinnerGate Gate,
        GhostEntryGuard.Combination Combination,
        string? GatewayAtGreeting);

    private static long NowMs() =>
        Stopwatch.GetTimestamp() * 1000 / Stopwatch.Frequency;

    private static long UnixNowMs() =>
        DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();

    // Mirror of NoteNetworkIdentity's key, read-only for the
    // handover poll: one adapter enumeration names uplink,
    // identity and key material together. When the poll
    // confirms a stable change it calls NoteNetworkIdentity
    // itself to set the fields and reload the learned record,
    // so the two roads cannot drift in effect.
    private string ReadNetworkKey()
    {
        try
        {
            var identity =
                TunVerificationRunner.NetworkIdentityNow();
            if (identity is not null)
                return identity.Kind + ":" +
                    LearnedMemoryStore.HashNetworkName(
                        identity.Material);
        }
        catch (Exception ex) when (ex is
            System.Net.NetworkInformation.NetworkInformationException
            or System.Net.Sockets.SocketException)
        {
        }
        return "other";
    }

    private GhostEntryGuard.Combination? CurrentCombination()
    {
        var attempt = _supervisor.CurrentAttempt;
        if (attempt is null) return null;
        var gateway = _supervisor.CurrentGatewayEndpoint;
        var pinned = attempt.Peer is not null && gateway is not null &&
            AetherEndpoint.Canonical(attempt.Peer) ==
            AetherEndpoint.Canonical(gateway);
        return new GhostEntryGuard.Combination(
            attempt.Carrier == AetherCarrier.H2 ? "h2" : "h3-stun",
            attempt.Sni, attempt.Fingerprint,
            AetherEndpoint.Canonical(gateway), pinned);
    }

    // ---- learned peer attempts -----------------------------------
    // Proven peers pin before the scan plan, carriers alternating
    // from the first carrier, each peer its own attempt inside the
    // proven-peer budget. A demoted head peer scans instead (no
    // peer promoted into its lead), a demoted winner name fronts
    // nothing, and a peer this incident condemned never re-enters.
    // The scan plan itself is selection's EntryRotation road.
    private List<(EntryRotation.PlannedAttempt Planned, string? Peer)>
        LearnedPeerAttempts(Carrier firstCarrier)
    {
        var entries =
            new List<(EntryRotation.PlannedAttempt, string?)>();
        var now = UnixNowMs();
        var queues = new Dictionary<Carrier, Queue<string>>();
        foreach (var carrier in new[] { Carrier.H2, Carrier.H3Stun })
        {
            var winner = _learned?.WinnerFor(carrier.Type());
            if (winner?.Sni is null) continue;
            var ghosts = _learned!.GhostsFor(carrier.Type());
            if (GhostEntryGuard.NameDemoted(
                    ghosts, winner.Sni, winner.Fingerprint, now))
                continue;
            var peers = GhostEntryGuard.LeadPeers(ghosts, winner.Peers, now)
                .Where(peer => !GhostEntryGuard.PeerCondemned(
                    _ghostIncident.Avoidance, carrier.Type(), peer))
                .ToList();
            if (peers.Count > 0)
                queues[carrier] = new Queue<string>(peers);
        }
        while (queues.Values.Any(queue => queue.Count > 0))
        {
            foreach (var carrier in
                     new[] { firstCarrier, firstCarrier.Other() })
            {
                if (!queues.TryGetValue(carrier, out var queue) ||
                    queue.Count == 0)
                    continue;
                var winner = _learned!.WinnerFor(carrier.Type())!;
                entries.Add((
                    new EntryRotation.PlannedAttempt(
                        carrier, winner.Sni!, winner.Fingerprint,
                        Pass: 0,
                        BudgetSeconds: BrainConstants
                            .ProvenPeerPerCarrierSeconds),
                    queue.Dequeue()));
            }
        }
        return entries;
    }

    // ---- batch verdict: evidence, dead branding, pending winner --

    // One selection batch finished. Evidence binds to the standing
    // combination, session and network for the ghost verdict; dead
    // branding follows Android flushDead: entry proven by a success
    // in the round, or by the entry witness after a small all-fail
    // round the cluster guard would let brand. A strong zero shape
    // brands nobody and spends no witness here; classification at
    // the attempt boundary owns that witness.
    private async Task NoteBatchResultAsync(
        SelectionResult result,
        IReadOnlyDictionary<string, ParsedCandidate> byId,
        int poolSize, CancellationToken ct)
    {
        var proved = GhostEntryGuard.ServeProved(
            result.AnsweredIds.Count, result.CountryRejectedIds.Count);
        var failedRaws = result.FailedIds
            .Where(byId.ContainsKey).Select(id => byId[id].Raw).ToList();
        foreach (var id in result.AnsweredIds.Concat(
                     result.CountryRejectedIds))
            if (byId.TryGetValue(id, out var answered))
                _deadMemory.Forget(answered.Raw);
        _lastBatchEvidence = new BatchEvidence(
            result.Tested, proved, result.FailedIds.Count, poolSize,
            CurrentCombination(), _sessionGeneration, _networkKey,
            _supervisor.AetherSpawnGeneration,
            GhostEntryGuard.StrongZeroShape(
                result.Tested, proved, poolSize));
        var entryProven = proved > 0;
        if (!entryProven && failedRaws.Count > 0 &&
            DeadMemoryGuard.ShouldBrandFailures(
                result.Tested, proved,
                failedRaws.Distinct().Count(), cancelled: false) &&
            _supervisor.SpawnAlive)
        {
            var witness = await Witnesses.EntryAliveAsync(
                EngineConstants.AetherListenPort,
                TimeSpan.FromMilliseconds(Watcher.PingTimeoutMs), ct)
                .ConfigureAwait(false);
            entryProven = witness.Alive == true;
            AddLog($"entry witness for dead branding: {witness.Legs}");
        }
        var (branded, clusterBlocked) = _deadMemory.BrandRound(
            failedRaws, result.Tested, proved, cancelled: false,
            entryProven, NowMs());
        if (clusterBlocked)
        {
            AddLog("outage cluster guard: all-fail round, nobody branded dead");
            _log.Incident("pool",
                ("problem", "cluster-guard"),
                ("tested", result.Tested.ToString()),
                ("failed", result.FailedIds.Count.ToString()),
                ("proved", proved.ToString()));
        }
        else if (branded > 0)
        {
            AddLog($"dead memory branded={branded} entryProven={entryProven}");
        }
    }

    // A greeted winner waits for its received bytes. Baseline is the
    // session downlink total, monotonic across core swaps, judged
    // against the same Aether spawn and network by the gate.
    private void NotePendingWinner()
    {
        var combo = CurrentCombination();
        if (combo is null) return;
        _pendingWinner = new PendingWinner(
            new LearnedMemory.PendingWinnerGate(
                _networkKey,
                (int)_supervisor.AetherSpawnGeneration,
                _state.SessionDownBytes),
            combo,
            combo.Peer);
        _lastGatewaySeen = combo.Peer;
    }

    // Received bytes landed. The pending winner commits only past
    // 4096 since its greeting; the ghost incident clears only past
    // 4096 since condemnation. Trickle proves neither.
    private void NoteRxProof()
    {
        if (_pendingWinner is { } pending)
        {
            var outcome = pending.Gate.NoteReceivedBytes(
                _state.SessionDownBytes,
                _networkKey,
                (int)_supervisor.AetherSpawnGeneration,
                _supervisor.SpawnAlive);
            if (outcome == LearnedMemory.NoteOutcome.Committed)
            {
                _pendingWinner = null;
                var combo = pending.Combination;
                var currentGateway = _supervisor.CurrentGatewayEndpoint;
                var gatewayMoved = pending.GatewayAtGreeting is not null &&
                    currentGateway is not null &&
                    AetherEndpoint.Canonical(currentGateway) !=
                    pending.GatewayAtGreeting;
                _learnedStore.SaveWinner(
                    pending.Gate.NetworkKey, combo.Carrier,
                    combo.Fingerprint, combo.Sni,
                    gatewayMoved ? null : pending.GatewayAtGreeting,
                    UnixNowMs());
                // No global last-carrier write: carrier lead
                // is per-network learned evidence only.
                AddLog(
                    $"learned winner committed after received bytes " +
                    $"carrier={combo.Carrier} sni={combo.Sni} " +
                    $"fingerprint={combo.Fingerprint} " +
                    $"gatewayMoved={gatewayMoved}");
            }
            else if (outcome == LearnedMemory.NoteOutcome.Discarded)
            {
                _pendingWinner = null;
                AddLog("pending winner discarded, spawn or network moved");
            }
        }
        if (!_ghostIncident.Avoidance.IsEmpty &&
            _ghostRxBaselineSessionDown >= 0)
        {
            var delta = _state.SessionDownBytes -
                _ghostRxBaselineSessionDown;
            var cleared = _ghostIncident.AfterProof(delta);
            if (!ReferenceEquals(cleared, _ghostIncident) &&
                cleared.Avoidance.IsEmpty)
            {
                _ghostIncident = cleared;
                _ghostRxBaselineSessionDown = -1;
                _condemnedPeerRejections = 0;
                _ghostLeadCarrier = null;
                AddLog("ghost incident cleared by received bytes proof");
                _log.Incident("entry",
                    ("verdict", "ghost-cleared-rx"),
                    ("rxDelta", delta.ToString()));
            }
        }
    }

    // ---- ghost classification: three legs, sequential ------------

    private sealed record GhostOutcome(
        GhostEntryGuard.Verdict Verdict,
        bool CondemnSucceeded,
        bool AlreadyCondemned,
        OutsideWitnessResult? Outside,
        Carrier? LeadCarrier = null);

    // Fresh received flow, Android lastReceivedFlowMs shape: a
    // counter rise or a core downlink rise past the flow floor
    // inside one heartbeat interval. The ping-unanswered
    // cancellation of ReceivedFresh does not apply here; real
    // bytes crossing are proof whatever the witness said.
    private bool FreshReceivedFlow()
    {
        var watcher = _watcher;
        if (watcher is null) return false;
        var now = NowMs();
        return (watcher.LastCounterRxMs is { } rx &&
                now - rx <= Watcher.HeartbeatPingIntervalMs) ||
            (watcher.LastCoreDownMs is { } down &&
             now - down <= Watcher.HeartbeatPingIntervalMs);
    }

    // Strong zero shape bound to the standing combination, entry
    // witness failing every host, outside witness answering. Any
    // leg missing defers or waits; nothing condemns on greeting.
    private async Task<GhostOutcome> ClassifyGhostAsync(
        BatchEvidence evidence, string reason, CancellationToken ct,
        bool? knownEntryAlive = null, string knownEntryLegs = "")
    {
        var combo = evidence.Combination;
        // Binding rechecked after each witness leg, Android
        // bindingBound shape: combination, session, network and
        // Aether spawn must still be the ones the evidence was
        // bound to, or the verdict defers instead of condemning
        // whatever road replaced it while witnesses ran.
        bool StillBound() => combo is not null &&
            combo == CurrentCombination() &&
            evidence.SessionGeneration == _sessionGeneration &&
            evidence.NetworkKey == _networkKey &&
            evidence.AetherSpawnGeneration ==
                _supervisor.AetherSpawnGeneration &&
            _supervisor.SpawnAlive;
        // Serving live, Android servingRunning guard in Windows
        // shape: an exit stands and received flow is fresh, so
        // a zero shape beside it condemns nothing. A known entry
        // witness exempts it, exactly as Android exempts the
        // watcher road that already judged the entry dead.
        bool ServingLive() => knownEntryAlive is null &&
            _serving is not null && FreshReceivedFlow();
        if (!StillBound() || !evidence.StrongZeroShape ||
            evidence.Proved > 0)
        {
            return new GhostOutcome(
                evidence.Proved > 0
                    ? GhostEntryGuard.Verdict.EntryAlive
                    : GhostEntryGuard.Verdict.NoVerdict,
                false, false, null);
        }
        bool? entryAlive = knownEntryAlive;
        var entryLegs = knownEntryLegs;
        // Witnesses inherit the connect ceiling while it stands:
        // classification never stretches a start past its bound.
        // A ceiling already spent belongs to a finished connect,
        // not to this classification: watcher and recovery roads
        // hours into a session get their own bounded witness
        // deadline instead of a pre-cancelled token that reads
        // NoVerdict forever and kills ghost escape. A cut either
        // way reads as missing evidence and defers.
        var witnessDeadline = DateTimeOffset.UtcNow
            + TimeSpan.FromSeconds(90);
        if (_connectCeiling is { } ceiling
            && ceiling > DateTimeOffset.UtcNow
            && ceiling < witnessDeadline)
            witnessDeadline = ceiling;
        using var ceilingCts = new CancellationTokenSource(
            witnessDeadline - DateTimeOffset.UtcNow);
        using var witnessCts =
            CancellationTokenSource.CreateLinkedTokenSource(
                ct, ceilingCts.Token);
        var witnessCt = witnessCts.Token;
        if (entryAlive is null)
        {
            EntryWitnessResult witness;
            try
            {
                witness = await Witnesses.EntryAliveAsync(
                    EngineConstants.AetherListenPort,
                    TimeSpan.FromMilliseconds(Watcher.PingTimeoutMs),
                    witnessCt).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
                when (!ct.IsCancellationRequested)
            {
                return new GhostOutcome(
                    GhostEntryGuard.Verdict.NoVerdict,
                    false, false, null);
            }
            entryAlive = witness.Alive;
            entryLegs = witness.Legs;
        }
        if (!StillBound())
        {
            AddLog("ghost verdict deferred, binding moved " +
                   "after entry witness");
            return new GhostOutcome(
                GhostEntryGuard.Verdict.Defer, false, false, null);
        }
        if (entryAlive != false)
        {
            var verdict = GhostEntryGuard.Classify(
                true, evidence.Proved, entryAlive, outside: null,
                servingLive: ServingLive());
            LogGhostVerdict(reason, combo!, verdict, entryLegs, null);
            return new GhostOutcome(verdict, false, false, null);
        }
        AddStep("Checking network outside tunnel");
        Notify(causedByUser: false);
        OutsideWitnessResult outside;
        try
        {
            outside = await JudgeOutsideAsync(witnessCt)
                .ConfigureAwait(false);
        }
        catch (OperationCanceledException)
            when (!ct.IsCancellationRequested)
        {
            return new GhostOutcome(
                GhostEntryGuard.Verdict.NoVerdict, false, false, null);
        }
        if (!StillBound())
        {
            AddLog("ghost verdict deferred, binding moved " +
                   "after outside witness");
            return new GhostOutcome(
                GhostEntryGuard.Verdict.Defer, false, false, outside);
        }
        var ghostVerdict = GhostEntryGuard.Classify(
            true, evidence.Proved, entryWitness: false,
            outside.ToGhostOutside(), servingLive: ServingLive());
        var condemnSucceeded = false;
        var alreadyCondemned = false;
        Carrier? leadCarrier = null;
        if (ghostVerdict == GhostEntryGuard.Verdict.Ghost)
        {
            var outcome = _ghostIncident.Condemn(combo!);
            if (outcome is null)
            {
                AddLog("ghost incident budget spent, nobody condemned");
            }
            else
            {
                _ghostIncident = outcome.Incident;
                condemnSucceeded = outcome.FirstRecord;
                alreadyCondemned = outcome.AlreadyCondemned;
                // The lead is a plan order, not narration: first
                // pinned peer keeps the same carrier in front,
                // a condemned name puts the other carrier first.
                // Stored absolute so watcher recovery and the
                // rest of this rotation both lead with it.
                var condemnedCarrier = combo!.Carrier == "h2"
                    ? Carrier.H2 : Carrier.H3Stun;
                leadCarrier = outcome.Lead ==
                        GhostEntryGuard.Lead.OtherCarrier
                    ? condemnedCarrier.Other() : condemnedCarrier;
                _ghostLeadCarrier = leadCarrier;
                _ghostRxBaselineSessionDown = _state.SessionDownBytes;
                if (outcome.FirstRecord)
                    _learnedStore.RecordGhost(
                        _networkKey, combo!, UnixNowMs());
                AddStep(outcome.Lead == GhostEntryGuard.Lead.OtherCarrier
                    ? "Entry road not carrying data, trying another name"
                    : "Entry road not carrying data, trying another gateway");
            }
        }
        LogGhostVerdict(reason, combo!, ghostVerdict, entryLegs, outside);
        return new GhostOutcome(
            ghostVerdict, condemnSucceeded, alreadyCondemned, outside,
            leadCarrier);
    }

    private void LogGhostVerdict(
        string reason, GhostEntryGuard.Combination combo,
        GhostEntryGuard.Verdict verdict, string entryLegs,
        OutsideWitnessResult? outside)
    {
        var road = GhostEntryGuard.RoadClassFor(
            verdict, _ghostIncident.Avoidance,
            _ghostIncident.Condemnations);
        _log.Incident("entry",
            ("reason", reason.Replace(' ', '-')),
            ("verdict", verdict.ToString()),
            ("roadClass", road.ToString()),
            ("carrier", combo.Carrier),
            ("sni", combo.Sni),
            ("fingerprint", combo.Fingerprint),
            ("peer", combo.Peer is null ? "scan" : "known"),
            ("pinnedPeer", combo.PinnedPeer.ToString()),
            ("entryLegs", entryLegs),
            ("outside", outside?.State.ToString() ?? "not-judged"),
            ("outsideAttempts", outside?.Attempts ?? "none"),
            ("condemnations", _ghostIncident.Condemnations.ToString()));
        AddLog(
            $"ghost verdict={verdict} road={road} entry={entryLegs} " +
            $"outside={outside?.State.ToString() ?? "not-judged"}");
    }

    private async Task<OutsideWitnessResult> JudgeOutsideAsync(
        CancellationToken ct)
    {
        // Under the kill switch a GUI witness socket is blocked
        // by our own WFP filters and would read as a dead
        // network, so the permitted helper judges instead; its
        // targets and binds are fixed helper-side. No connected
        // helper means Unknown, which defers and never condemns.
        // Otherwise the GUI judges from the physical uplink binds,
        // dual-stack leading with the IPv6 witness like Android.
        if (_state.KillSwitchUp)
        {
            if (_helper is { IsConnected: true } helper)
                return await helper.JudgeOutsideAsync(ct)
                    .ConfigureAwait(false);
            return new OutsideWitnessResult(
                OutsideState.Unknown, "", -1,
                "kill-switch-helper-unavailable");
        }
        return await Witnesses.JudgeOutsideAsync(
            TunVerificationRunner.PhysicalUplinkBinds(), ct)
            .ConfigureAwait(false);
    }

    // Outside dead only: wait, never condemn. Unknown is not
    // dead, Android witnessAndWait shape: it returns
    // OnlineFault so the caller fails honestly instead of
    // waiting in Jammed forever on a road nobody could judge,
    // and only OfflineDead or InternationalDead earns the
    // waiting narration. Sequential recovery probes ride
    // Mullvad establish backoff sliced to one second: fresh
    // received flow ends the wait at once, a session
    // generation move aborts it without writing state over
    // the new session, and a selection deadline caps every
    // delay slice and probe at the remaining ceiling.
    private enum OutsideWait { Recovered, OnlineFault, SessionEnded, RoadDied }

    private async Task<OutsideWait> WitnessAndWaitAsync(
        string reason, OutsideWitnessResult? preJudged,
        CancellationToken ct, DateTimeOffset? deadline = null,
        bool gateHeld = false)
    {
        var generation = _sessionGeneration;
        bool SessionMoved() => generation != _sessionGeneration;
        OutsideWait RecoveredFromWait()
        {
            // Never write Connected, or reset the watcher, over
            // a session that replaced the one that waited.
            if (SessionMoved() || !_state.IsConnected)
                return OutsideWait.SessionEnded;
            // Gateless road: an operation that started beside
            // the wait owns the state; never stamp Connected
            // over it. The gate-held roads are the operation.
            if (!gateHeld && _operating)
                return OutsideWait.SessionEnded;
            _watcher?.ResetIncident();
            _watcher?.RestartMonitoring(NowMs());
            // During selection no exit serves yet: recovery
            // restores Connecting, never Connected. An
            // established session restores Connected.
            _state.State = deadline is not null
                ? ConnectionState.Connecting
                : ConnectionState.Connected;
            AddStep("Network back");
            Notify(causedByUser: false);
            return OutsideWait.Recovered;
        }
        // A pre-judged verdict already narrated the checking
        // step in classification; never narrate it twice.
        if (preJudged is null)
        {
            AddStep("Checking network outside tunnel");
            Notify(causedByUser: false);
        }
        OutsideWitnessResult outside;
        if (preJudged is not null)
        {
            outside = preJudged;
        }
        else
        {
            using var ceilingCts = deadline is { } limit
                ? new CancellationTokenSource(
                    limit > DateTimeOffset.UtcNow
                        ? limit - DateTimeOffset.UtcNow
                        : TimeSpan.Zero)
                : null;
            using var judgeCts = ceilingCts is null
                ? CancellationTokenSource.CreateLinkedTokenSource(ct)
                : CancellationTokenSource.CreateLinkedTokenSource(
                    ct, ceilingCts.Token);
            try
            {
                outside = await JudgeOutsideAsync(judgeCts.Token)
                    .ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                return OutsideWait.SessionEnded;
            }
        }
        if (SessionMoved() || ct.IsCancellationRequested)
            return OutsideWait.SessionEnded;
        if (outside.State is OutsideState.Online
            or OutsideState.OnlineSlow or OutsideState.Unknown)
        {
            if (outside.State == OutsideState.OnlineSlow)
                AddStep("Network slow outside tunnel too");
            return OutsideWait.OnlineFault;
        }
        _state.State = ConnectionState.Jammed;
        AddStep(outside.State == OutsideState.InternationalDead
            ? "International network unreachable, waiting"
            : "Network unreachable outside tunnel, waiting");
        Notify(causedByUser: false);
        _log.Incident("net",
            ("reason", reason.Replace(' ', '-')),
            ("outside", outside.State.ToString()),
            ("attempts", outside.Attempts),
            ("verdict", "wait-outside"));
        var rxBaseline = _state.SessionDownBytes;
        var delayMs = Watcher.InitialEstablishTimeoutMs;
        var slices = 0;
        while (!ct.IsCancellationRequested && _state.IsConnected &&
               !SessionMoved())
        {
            var sleptMs = 0L;
            while (sleptMs < delayMs)
            {
                if (ct.IsCancellationRequested ||
                    !_state.IsConnected || SessionMoved())
                    return OutsideWait.SessionEnded;
                if (!gateHeld && _operating)
                    return OutsideWait.SessionEnded;
                // Death facts the starved polls cannot deliver
                // while this wait stands: a dead entry spawn or
                // a dead helper under TUN ends the wait at once
                // and the caller acts under its gate, instead of
                // probing outside forever over a dead road.
                if (!_supervisor.SpawnAlive
                    || (_tunUp && _helper is not
                        { IsConnected: true }))
                    return OutsideWait.RoadDied;
                if (deadline is { } limit &&
                    DateTimeOffset.UtcNow >= limit)
                    return OutsideWait.SessionEnded;
                // Real received traffic is proof the road lives,
                // whatever the witness said: clear the wait at
                // once, never wait over a working chain.
                if (FreshReceivedFlow() ||
                    _state.SessionDownBytes - rxBaseline >=
                        WatcherSession.CoreFlowMinBytes)
                    return RecoveredFromWait();
                var sliceMs = Math.Min(
                    Watcher.ConnectivityCheckIntervalMs,
                    delayMs - sleptMs);
                if (deadline is { } cap)
                {
                    var remainingMs =
                        (cap - DateTimeOffset.UtcNow).TotalMilliseconds;
                    if (remainingMs <= 0)
                        return OutsideWait.SessionEnded;
                    sliceMs = Math.Min(sliceMs,
                        Math.Max(1, (long)remainingMs));
                }
                try
                {
                    await Task.Delay(
                        TimeSpan.FromMilliseconds(sliceMs), ct)
                        .ConfigureAwait(false);
                }
                catch (OperationCanceledException)
                {
                    return OutsideWait.SessionEnded;
                }
                sleptMs += sliceMs;
                slices++;
                // Sample on the standing three-second cadence
                // on every road or fresh RX can never be seen;
                // the single-flight sampler claim keeps the
                // session loop and this wait from ever composing
                // deltas over the same totals at once.
                if (slices % 3 == 0)
                {
                    try
                    {
                        _lastTrafficTotals =
                            await SampleTrafficAsync(ct)
                                .ConfigureAwait(false);
                        NoteRxProof();
                        if (_watcher is { } watcher &&
                            _lastTrafficTotals is { } totals)
                            watcher.NoteCounters(
                                NowMs(), totals.Down, totals.Up);
                    }
                    catch (OperationCanceledException)
                    {
                        return OutsideWait.SessionEnded;
                    }
                    catch (Exception)
                    {
                        // Blind sample: the wait stands, the
                        // outside probe still judges recovery.
                    }
                }
            }
            if (ct.IsCancellationRequested || !_state.IsConnected ||
                SessionMoved())
                return OutsideWait.SessionEnded;
            // Recovery probing follows the same road as judging:
            // helper-side under the kill switch, physical binds
            // otherwise. No helper under the switch keeps
            // waiting. The probe inherits the ceiling, so a
            // selection wait never probes past its bound.
            using var probeCeilingCts = deadline is { } probeLimit
                ? new CancellationTokenSource(
                    probeLimit > DateTimeOffset.UtcNow
                        ? probeLimit - DateTimeOffset.UtcNow
                        : TimeSpan.Zero)
                : null;
            using var probeCts = probeCeilingCts is null
                ? CancellationTokenSource.CreateLinkedTokenSource(ct)
                : CancellationTokenSource.CreateLinkedTokenSource(
                    ct, probeCeilingCts.Token);
            bool answered;
            try
            {
                answered = _state.KillSwitchUp
                    ? _helper is { IsConnected: true } helper &&
                        await helper.ProbeOutsideOnceAsync(
                                probeCts.Token)
                            .ConfigureAwait(false)
                    : await Witnesses.ProbeOutsideOnceAsync(
                            TunVerificationRunner
                                .PhysicalUplinkBinds(),
                            probeCts.Token)
                        .ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                return OutsideWait.SessionEnded;
            }
            if (answered) return RecoveredFromWait();
            delayMs = Math.Min(
                delayMs * Watcher.EstablishTimeoutMultiplier,
                Watcher.PingTimeoutMs);
        }
        return OutsideWait.SessionEnded;
    }

    // ---- session watcher loop ------------------------------------

    private async Task WatcherTickAsync(int tick, CancellationToken ct)
    {
        var watcher = _watcher;
        if (watcher is null || !_state.IsConnected) return;
        var now = NowMs();
        if (tick % 3 == 0)
        {
            _lastTrafficTotals = await SampleTrafficAsync(ct)
                .ConfigureAwait(false);
            NoteRxProof();
            await PollTunAndHelperAsync(ct).ConfigureAwait(false);
            if (!_state.IsConnected || _watcher is null) return;
            await PollSupervisorDeathAsync(ct).ConfigureAwait(false);
            if (!_state.IsConnected) return;
        }
        // Network identity rides the OS address-change event
        // with a 60s backstop poll; enumerating every adapter
        // and the forward table every 5s was pure battery cost.
        // The debounce inside PollNetworkChangeAsync still
        // needs a second look, so a pending key keeps the 5s
        // cadence until it settles or clears.
        if (_networkAddressChanged || _pendingNetworkKey is not null
            || tick % 60 == 0)
        {
            _networkAddressChanged = false;
            if (await PollNetworkChangeAsync(ct)
                    .ConfigureAwait(false))
                return;
        }
        // Guest bind poll beside the network poll, never folded
        // into the network key: a hotspot toggle or DHCP host
        // change must move the guest inbound and its WFP permit
        // without full entry recovery or dead-memory clearing.
        // Same cadence discipline as the network poll: the OS
        // address-change event leads, a pending guest key keeps
        // the 1s debounce cadence, and a 60s backstop catches
        // what the event missed. Enumerating every adapter
        // every 5s for a bind that moves on address events was
        // pure battery cost. Suppressed while a network change
        // is pending, recovery rebuilds the guest; the guest
        // check flag stands through the suppression, so the
        // event is not lost when the network settles unchanged.
        // Sharing off, this poll does not run at all: no guest
        // inbound stands, so no adapter enumeration, no bind
        // snapshot and no wake is spent watching for one. The
        // toggle road resolves a fresh snapshot when the user
        // turns sharing on.
        if (_settings.LanOn
            && (_guestBindCheckPending || _pendingGuestKey is not null
                || tick % 60 == 0)
            && _pendingNetworkKey is null
            && await PollGuestBindChangeAsync(ct)
                .ConfigureAwait(false))
            return;
        now = NowMs();
        var totals = _lastTrafficTotals;
        var skipEvaluation = watcher.NoteCounters(
            now, totals?.Down, totals?.Up);
        if (await PollCondemnedPeerMoveAsync(ct).ConfigureAwait(false))
            return;
        if (skipEvaluation) return;
        var evaluation = watcher.Evaluate(now);
        switch (evaluation)
        {
            case Watcher.Evaluation.Ok:
                if (watcher.ReceivedFresh(now))
                {
                    _probeFailures = 0;
                    _coreDeathRecoveries = 0;
                }
                return;
            case Watcher.Evaluation.SuspendHeartbeat:
                watcher.NoteSuspended();
                _probeFailures = 0;
                _coreDeathRecoveries = 0;
                if (_state.State == ConnectionState.Jammed)
                {
                    _state.State = ConnectionState.Connected;
                    AddStep("Connected");
                    Notify(causedByUser: false);
                }
                return;
            case Watcher.Evaluation.PingTimeout:
                await HandleStallVerdictAsync(ct).ConfigureAwait(false);
                return;
            default:
                watcher.NoteResumed(now);
                await WatcherPingAsync(ct).ConfigureAwait(false);
                return;
        }
    }

    // Heartbeat probe only when stale: the evaluation asked, and
    // the flow guard still refuses beside fresh received traffic.
    private async Task WatcherPingAsync(CancellationToken ct)
    {
        var watcher = _watcher;
        if (watcher is null) return;
        if (watcher.FlowGuardSuspends(NowMs()))
        {
            _probeFailures = 0;
            return;
        }
        watcher.NotePingSent(NowMs());
        var started = Stopwatch.StartNew();
        var ok = await CheckedFirstSelection.Socks204ProbeAsync(
            _state.SocksPort, WatcherPingTimeout, ct)
            .ConfigureAwait(false);
        if (!_state.IsConnected || _watcher is null) return;
        if (ok)
        {
            _state.PingMs = Math.Max(1, started.ElapsedMilliseconds);
            _probeFailures = 0;
            watcher.NotePingReply(NowMs());
            _lastVerdictWasEntry = null;
            if (_state.State == ConnectionState.Jammed)
            {
                _state.State = ConnectionState.Connected;
                AddStep("Connected");
                Notify(causedByUser: false);
            }
            return;
        }
        watcher.NotePingNoReply();
        _probeFailures++;
        var pinned = _serving is not null &&
            _saved.PinnedRaw == _serving.Raw;
        if (_probeFailures >= 2 &&
            _state.State == ConnectionState.Connected)
        {
            _state.State = ConnectionState.Jammed;
            AddStep(pinned ? "Exit stalled, pinned" : "Traffic blocked");
            _log.Incident("watcher",
                ("problem", "heartbeat-failed"),
                ("failures", _probeFailures.ToString()),
                ("pinned", pinned.ToString()));
            Notify(causedByUser: false);
        }
    }

    // Stall verdict: entry versus exit distinguished first, flowing
    // traffic protected, pin never switched, incident bound spent
    // witnesses outside before failing honestly.
    private async Task HandleStallVerdictAsync(CancellationToken ct)
    {
        var watcher = _watcher;
        if (watcher is null) return;
        var pinned = _serving is not null &&
            _saved.PinnedRaw == _serving.Raw;
        if (!watcher.NoteVerdict(pinned))
        {
            var wait = await WitnessAndWaitAsync(
                "stall incident bound spent", preJudged: null, ct)
                .ConfigureAwait(false);
            if (wait is OutsideWait.OnlineFault
                or OutsideWait.RoadDied)
                await FailSessionAsync(
                    "Exit stalled, giving up", "incident-bound")
                    .ConfigureAwait(false);
            return;
        }
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (!_state.IsConnected || _watcher is null) return;
            _operating = true;
            var now = NowMs();
            if (watcher.FlowingBothFresh(now))
            {
                var (_, ip) = await ExitFactsViaSocksAsync(
                    _state.SocksPort, ct).ConfigureAwait(false);
                if (ip.Length > 0)
                {
                    watcher.ResetIncident();
                    _lastVerdictWasEntry = null;
                    _state.State = ConnectionState.Connected;
                    AddLog("traffic flowing and exit proven, no switch");
                    Notify(causedByUser: false);
                    return;
                }
                AddLog("traffic flowing but exit proof failed, switching exit");
                _lastVerdictWasEntry = false;
                await SwitchExitLockedAsync(pinned, ct)
                    .ConfigureAwait(false);
                return;
            }
            if (!_supervisor.SpawnAlive)
            {
                _lastVerdictWasEntry = true;
                AddLog("watcher verdict: entry not running, plain recovery");
                await RecoverEntryLockedAsync(ct).ConfigureAwait(false);
                return;
            }
            var witness = await Witnesses.EntryAliveAsync(
                EngineConstants.AetherListenPort,
                TimeSpan.FromMilliseconds(Watcher.PingTimeoutMs), ct)
                .ConfigureAwait(false);
            if (witness.Alive is null)
            {
                watcher.RefundVerdict(pinned);
                AddLog($"watcher verdict deferred: {witness.Legs}");
                return;
            }
            if (witness.Alive.Value)
            {
                AddLog($"watcher verdict: entry alive, switching exit {witness.Legs}");
                _lastVerdictWasEntry = false;
                await SwitchExitLockedAsync(pinned, ct)
                    .ConfigureAwait(false);
                return;
            }
            // Entry dead on every witness host. Bound strong shape
            // earns the three-leg classification; without it, plain
            // recovery without condemning, alternating to an exit
            // switch when the last verdict already recovered entry.
            var evidence = _lastBatchEvidence;
            var boundStrong = evidence is { StrongZeroShape: true } &&
                evidence.Combination == CurrentCombination() &&
                evidence.SessionGeneration == _sessionGeneration &&
                evidence.NetworkKey == _networkKey;
            if (boundStrong)
            {
                var outcome = await ClassifyGhostAsync(
                    evidence!, "watcher entry dead verdict", ct,
                    knownEntryAlive: false, witness.Legs)
                    .ConfigureAwait(false);
                var action = GhostEntryGuard.DecideWatcherAction(
                    entryAlive: false, outcome.Verdict,
                    outcome.CondemnSucceeded, outcome.AlreadyCondemned,
                    _lastVerdictWasEntry == true);
                AddLog(
                    $"watcher verdict action={action} verdict={outcome.Verdict}");
                switch (action)
                {
                    case GhostEntryGuard.WatcherAction.WaitOutside:
                        var waited = await WitnessAndWaitAsync(
                            "watcher ghost check, outside dead",
                            outcome.Outside, ct, gateHeld: true)
                            .ConfigureAwait(false);
                        if (waited == OutsideWait.RoadDied)
                        {
                            _lastVerdictWasEntry = true;
                            await RecoverEntryLockedAsync(ct)
                                .ConfigureAwait(false);
                        }
                        return;
                    case GhostEntryGuard.WatcherAction.RecoverEntry:
                        _lastVerdictWasEntry = true;
                        await RecoverEntryLockedAsync(ct)
                            .ConfigureAwait(false);
                        return;
                    case GhostEntryGuard.WatcherAction.SwitchExit:
                        _lastVerdictWasEntry = false;
                        await SwitchExitLockedAsync(pinned, ct)
                            .ConfigureAwait(false);
                        return;
                    default:
                        watcher.RefundVerdict(pinned);
                        return;
                }
            }
            AddLog(
                "watcher verdict: entry dead, no bound strong shape, " +
                $"restart without condemning {witness.Legs}");
            if (_lastVerdictWasEntry == true)
            {
                _lastVerdictWasEntry = false;
                await SwitchExitLockedAsync(pinned, ct)
                    .ConfigureAwait(false);
            }
            else
            {
                _lastVerdictWasEntry = true;
                await RecoverEntryLockedAsync(ct).ConfigureAwait(false);
            }
        }
        finally
        {
            _operating = false;
            _watcher?.RestartMonitoring(NowMs());
            _gate.Release();
        }
    }

    // Exit switch under the gate. Pin negates watcher recovery:
    // monitoring restarts on the same config, narration only.
    private async Task SwitchExitLockedAsync(bool pinned, CancellationToken ct)
    {
        if (pinned)
        {
            AddStep("Exit stalled, pinned");
            Notify(causedByUser: false);
            return;
        }
        AddStep("Exit stalled, switching");
        Notify(causedByUser: false);
        var previous = _serving;
        if (previous is not null)
            _deadMemory.Remember(previous.Raw, NowMs());
        if (_spares.Count > 0)
        {
            _serving = _spares.Dequeue();
            await ApplyServingInboundLockedAsync(ct).ConfigureAwait(false);
            await RestartTunCoreLockedAsync(ct).ConfigureAwait(false);
            SetExitCountry(_serving.CountryCode);
            _state.State = ConnectionState.Connected;
            AddStep("Exit stalled, switched");
        }
        else if (await ReselectLockedAsync(ct).ConfigureAwait(false))
        {
            _state.State = ConnectionState.Connected;
            AddStep("Exit stalled, switched");
        }
        else if (_state.IsConnected)
        {
            _state.State = ConnectionState.Jammed;
            AddStep("Exit unproven, watcher checking");
        }
        Notify(causedByUser: false);
        Fire(ProveExitCountryAsync());
    }

    // Entry recovery under the gate: dead memory and spares clear
    // with the ground, the serving exit leads the fresh selection
    // so the exit survives where it can, condemned names stay out
    // of the plan, TUN restarts under its blocking hold.
    private async Task RecoverEntryLockedAsync(CancellationToken ct)
    {
        AddStep("Entry down, reconnecting");
        Notify(causedByUser: false);
        _deadMemory.Clear();
        var preferred = new List<ParsedCandidate>();
        if (_serving is not null) preferred.Add(_serving);
        preferred.AddRange(_spares);
        _spares.Clear();
        _pendingWinner = null;
        if (_settings.ConnectionMode == ConnectionMode.Tun)
            _egressInterface =
                TunVerificationRunner.PhysicalUplinkInterfaceName()
                ?? _egressInterface;
        await _supervisor.StopAsync("entry-recovery")
            .ConfigureAwait(false);
        _boundInterface = null;
        _sessionGeneration++;
        if (!await SelectWithEntryRotationAsync(ct, preferred)
                .ConfigureAwait(false))
        {
            await TeardownLockedAsync("entry-recovery-failed")
                .ConfigureAwait(false);
            _state.State = ConnectionState.Error;
            AddStep("Entry down");
            Notify(causedByUser: false);
            return;
        }
        if (_tunUp)
            await RestartTunCoreLockedAsync(ct).ConfigureAwait(false);
        _state.State = ConnectionState.Connected;
        AddStep("Entry reconnected");
        Notify(causedByUser: false);
        Fire(ProveExitCountryAsync());
    }

    private async Task FailSessionAsync(string step, string initiator)
    {
        await _gate.WaitAsync().ConfigureAwait(false);
        try
        {
            if (!_state.IsConnected) return;
            _operating = true;
            await TeardownLockedAsync(initiator).ConfigureAwait(false);
            _state.State = ConnectionState.Error;
            AddStep(step);
            Notify(causedByUser: false);
        }
        finally
        {
            _operating = false;
            _gate.Release();
        }
    }

    // A scan-selected gateway moving onto a peer this incident
    // condemned, before bulk RX proof, stands the escape back on
    // the ghost: reject and recover, bounded per incident.
    private async Task<bool> PollCondemnedPeerMoveAsync(
        CancellationToken ct)
    {
        var gateway = _supervisor.CurrentGatewayEndpoint;
        var previous = _lastGatewaySeen;
        _lastGatewaySeen = gateway;
        if (gateway is null || previous is null || gateway == previous)
            return false;
        var combo = CurrentCombination();
        if (combo is null) return false;
        var rxProved = _ghostRxBaselineSessionDown >= 0 &&
            _state.SessionDownBytes - _ghostRxBaselineSessionDown >=
            BrainConstants.RxProofBytes;
        if (!GhostEntryGuard.MovedToCondemnedPeer(
                _ghostIncident.Avoidance, combo.Carrier, previous,
                gateway, rxProved))
            return false;
        if (_condemnedPeerRejections >=
            GhostEntryGuard.MaxCondemnedPeerRejectionsPerStart)
        {
            AddLog("condemned peer move, rejection budget spent");
            return false;
        }
        _condemnedPeerRejections++;
        AddLog("gateway moved to condemned peer, recovering entry");
        _log.Incident("entry",
            ("problem", "condemned-peer-move"),
            ("rejections", _condemnedPeerRejections.ToString()));
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (!_state.IsConnected) return true;
            _operating = true;
            _lastVerdictWasEntry = true;
            await RecoverEntryLockedAsync(ct).ConfigureAwait(false);
        }
        finally
        {
            _operating = false;
            _watcher?.RestartMonitoring(NowMs());
            _gate.Release();
        }
        return true;
    }

    // ---- TUN, helper and supervisor death poll -------------------

    private async Task PollTunAndHelperAsync(CancellationToken ct)
    {
        if (!_tunUp) return;
        string? death = null;
        if (_helper is null || !_helper.IsConnected)
        {
            death = "helper pipe closed";
        }
        else
        {
            var status = await _helper.SendAsync(
                new HelperRequest(HelperOp.Status), ct)
                .ConfigureAwait(false);
            if (!status.Ok && status.Message.Contains(
                    "busy", StringComparison.OrdinalIgnoreCase))
                // Queue timeout is unknown, never death: a busy
                // helper judging a witness is alive.
                return;
            if (!status.Ok)
                death = $"helper status failed: {status.Message}";
            else if (status.CorePid is null)
                death = $"tun core exited code={status.CoreExitCode}";
        }
        if (death is null) return;
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (!_tunUp || !_state.IsConnected) return;
            // Re-poll inside the gate: a user operation may have
            // restarted a healthy TUN while this verdict queued,
            // and stale evidence must not tear it down.
            if (_helper is { IsConnected: true })
            {
                var fresh = await _helper.SendAsync(
                    new HelperRequest(HelperOp.Status), ct)
                    .ConfigureAwait(false);
                if (fresh.Ok && fresh.CorePid is not null) return;
                if (!fresh.Ok && fresh.Message.Contains(
                        "busy", StringComparison.OrdinalIgnoreCase))
                    return;
            }
            _operating = true;
            _log.Incident("tun",
                ("problem", "tun-or-helper-died"),
                ("detail", death),
                ("killSwitchUp", _state.KillSwitchUp.ToString()));
            AddLog($"TUN death poll: {death}");
            AddStep("Tunnel failed");
            var killSwitchWasUp = _state.KillSwitchUp;
            await StopTunLockedAsync().ConfigureAwait(false);
            if (killSwitchWasUp && _state.KillSwitchUp)
            {
                // Filters stranded behind a dead helper fail closed:
                // the chain still serves SOCKS through the permitted
                // cores, everything else stays blocked, and the
                // sweep road is disconnect or next connect. Claiming
                // a clean fallback would be a lie.
                _strandedKillSwitch = true;
                WriteKillSwitchMarker();
                AddStep("Kill switch");
                AddLog("kill switch stranded by helper death; " +
                       "sweep on disconnect or next connect");
            }
            else if (_state.IsConnected)
            {
                PersistTunFallbackLocked();
            }
            Notify(causedByUser: false);
        }
        finally
        {
            _operating = false;
            _gate.Release();
        }
    }

    private async Task PollSupervisorDeathAsync(CancellationToken ct)
    {
        if (!_state.IsConnected || _operating) return;
        if (_supervisor.State == ChainState.Running) return;
        await _gate.WaitAsync().ConfigureAwait(false);
        try
        {
            if (!_state.IsConnected ||
                _supervisor.State == ChainState.Running)
                return;
            _operating = true;
            AddLog($"supervisor death poll: state={_supervisor.State}");
            if (CoreDeathRecoveryAllowed(_coreDeathRecoveries))
            {
                _coreDeathRecoveries++;
                AddStep("Core failed, reconnecting");
                await RecoverEntryLockedAsync(ct)
                    .ConfigureAwait(false);
                return;
            }
            AddStep("Core failed");
            await TeardownLockedAsync("core-died-poll")
                .ConfigureAwait(false);
            _state.State = ConnectionState.Error;
            Notify(causedByUser: false);
        }
        finally
        {
            _operating = false;
            _gate.Release();
        }
    }

    // Network identity change, debounced by PattNG's handover
    // interval: dead memory clears, the pending winner's key moves
    // under it, and entry recovery reloads on the new road instead
    // of judging the old road's timestamps.
    // Guest address moved under a live session: hotspot
    // toggled, DHCP handed a new host address on the same
    // subnet, address appeared or vanished. Debounced like
    // the network poll (stable across one poll interval),
    // then the SetLanAsync ordering: permit first when a new
    // bind rises under the kill switch, inbound out first
    // when it vanishes. A probe-failed bind is remembered by
    // key and not retried until the snapshot moves.
    private async Task<bool> PollGuestBindChangeAsync(
        CancellationToken ct)
    {
        if (_operating)
        {
            // An operation owns the guest road right now. The
            // pending key and the address-event flag both stand,
            // so the first poll after it settles the move
            // instead of the event dying here and the bind
            // waiting for the 60s backstop.
            return false;
        }
        // This poll resolves the snapshot, so it consumes the
        // address event. Sharing off or no session consumes it
        // too: the toggle and connect roads resolve fresh.
        _guestBindCheckPending = false;
        if (!_settings.LanOn || !_state.IsConnected)
        {
            _pendingGuestKey = null;
            return false;
        }
        var snapshot = ResolveGuestSnapshot();
        var key = snapshot is null ? "" : GuestKey(snapshot);
        var appliedKey = _appliedGuestBind is null
            ? "" : GuestKey(_appliedGuestBind);
        // A suppressed failed bind reads as guest-off applied:
        // no retry until the address itself moves.
        if (snapshot is not null &&
            _guestProbeFailedKey == key)
            key = "";
        if (key == appliedKey)
        {
            _pendingGuestKey = null;
            // Panel truth even when the bind stands: hotspot
            // flag and failure state follow the snapshot.
            RestoreLanToState(snapshot);
            return false;
        }
        var now = NowMs();
        if (_pendingGuestKey != key)
        {
            _pendingGuestKey = key;
            _pendingGuestSinceMs = now;
            return false;
        }
        if (now - _pendingGuestSinceMs <
            Watcher.HandoverDebounceMs)
            return false;
        _pendingGuestKey = null;
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (!_state.IsConnected || !_settings.LanOn)
                return true;
            // Re-resolve under the gate: the snapshot that
            // debounced may already be gone.
            snapshot = ResolveGuestSnapshot();
            var freshKey = snapshot is null
                ? "" : GuestKey(snapshot);
            if (snapshot is not null &&
                _guestProbeFailedKey == freshKey)
                freshKey = "";
            if (freshKey == appliedKey) return true;
            _operating = true;
            if (snapshot is not null && _state.KillSwitchUp &&
                !await ReinstallKillSwitchLockedAsync(
                    ct, snapshot, snapshotExplicit: true)
                    .ConfigureAwait(false))
            {
                AddLog("guest bind move refused: kill switch " +
                    "permit reinstall failed, guest stays on " +
                    "the old road");
                return true;
            }
            await ApplyServingInboundLockedAsync(
                ct, snapshot, snapshotExplicit: true)
                .ConfigureAwait(false);
            if (snapshot is null && _state.KillSwitchUp &&
                !await ReinstallKillSwitchLockedAsync(
                    ct, snapshot, snapshotExplicit: true)
                    .ConfigureAwait(false))
                AddLog("guest bind gone, stale permit remains " +
                    "until the next filter install; nothing " +
                    "listens on the guest road");
            AddStep(snapshot is null
                ? "No local network found.\nJoin Wi-Fi or start your hotspot, then reopen this panel."
                : "Share address changed");
            _log.Incident("lan",
                ("verdict", "guest-bind-moved"),
                ("hotspot",
                    (snapshot?.Hotspot == true).ToString()));
            Notify(causedByUser: false);
            return true;
        }
        finally
        {
            _operating = false;
            _gate.Release();
        }
    }

    private async Task<bool> PollNetworkChangeAsync(CancellationToken ct)
    {
        var key = ReadNetworkKey();
        if (key == _networkKey)
        {
            _pendingNetworkKey = null;
            return false;
        }
        var now = NowMs();
        if (_pendingNetworkKey != key)
        {
            _pendingNetworkKey = key;
            _pendingNetworkSinceMs = now;
            return false;
        }
        if (now - _pendingNetworkSinceMs < Watcher.HandoverDebounceMs)
            return false;
        _pendingNetworkKey = null;
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (!_state.IsConnected) return true;
            // Identity moves inside the gate, never under a user
            // operation mid-selection, and a gate-wait cancel
            // leaves no mutation standing.
            if (ReadNetworkKey() == _networkKey) return false;
            NoteNetworkIdentity();
            _deadMemory.Clear();
            AddStep("Network changed, reconnecting");
            Notify(causedByUser: false);
            _log.Incident("net", ("verdict", "network-changed"));
            _operating = true;
            await RecoverEntryLockedAsync(ct).ConfigureAwait(false);
        }
        finally
        {
            _operating = false;
            _watcher?.RestartMonitoring(NowMs());
            _gate.Release();
        }
        return true;
    }

    // Fresh connect, fresh incident: every transient watcher
    // fact from the last session resets, persistent ghost
    // records and learned winners stand in the store. Pending
    // network and guest keys, the guest probe failure, the
    // last gateway, traffic totals and the core-death budget
    // and queue all belong to the old session: carried over,
    // a stale pending key debounces against a road it never
    // saw, a probe-failed guest stays suppressed on a fresh
    // session, stale totals feed the new watcher its first
    // counters, and an exhausted core-death budget tears the
    // new session down on its first death instead of
    // recovering. A core death queued before this connect
    // names cores this connect replaces; one arriving during
    // selection queues after the reset and still rechecks.
    private void ResetWatcherForConnect() =>
        ResetWatcherTransientState();

    private void ClearWatcherState()
    {
        _watcher = null;
        ResetWatcherTransientState();
    }

    private void ResetWatcherTransientState()
    {
        _ghostIncident = GhostEntryGuard.Incident.Empty;
        _ghostLeadCarrier = null;
        _ghostRxBaselineSessionDown = -1;
        _deadMemory.Clear();
        _pendingWinner = null;
        _lastBatchEvidence = null;
        _lastVerdictWasEntry = null;
        _condemnedPeerRejections = 0;
        _probeFailures = 0;
        _pendingNetworkKey = null;
        _pendingNetworkSinceMs = 0;
        _pendingGuestKey = null;
        _pendingGuestSinceMs = 0;
        _guestBindCheckPending = false;
        _guestProbeFailedKey = null;
        _guestFailureNarrated = false;
        _lastGatewaySeen = null;
        _lastTrafficTotals = null;
        _lastDownTotal = 0;
        _lastUpTotal = 0;
        _lastSampleAt = DateTime.UtcNow;
        _coreDeathRecoveries = 0;
        lock (_coreDeathLock) _pendingCoreDeath = null;
    }
}
