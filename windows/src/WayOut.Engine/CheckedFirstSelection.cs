// SPDX-License-Identifier: AGPL-3.0-only
// WayOut original selection semantics on PattN's subprocess shape,
// plan sections 3, 4 and 12 (M1): checked-first selection serving
// through local SOCKS. Entry up first (supervisor), candidates tested
// in a real-delay batch behind Aether, batch width 15. The first
// proof starts a short bounded grace for spares; the serving
// decision among the proven is completion order on the plain
// road and NextExitPolicy uniform with recent avoidance on a
// next-exit press (SelectionOptions policy inputs), never
// fastest-first there. Spares fill only inside that grace,
// never holding serving hostage, and the serving config installs in
// exactly one swap, the caller's final config (LAN, stats, routing)
// when a builder is supplied, so Xray never swaps twice for one
// selection. No probing beside live serving: every probe is
// cancelled and awaited before this returns.
//
// Probe: SOCKS5 through the candidate's test inbound to the gstatic 204
// endpoint, the real-delay road of plan section 4. Handshake and ping
// prove nothing; an HTTP 204 through the whole chain is the proof here.
// Country proof is a caller hook, run only after the 204 proved
// traffic. The 204 and the country hook share one batch deadline,
// itself capped by the caller's attempt and ceiling deadline, so
// country proof can never overrun the attempt budget by a second
// full probe timeout. A candidate that must prove a country with
// no hook supplied is country-rejected, never served on trust and
// never branded dead.
//
// Poison classification, by layer. A candidate whose own outbound
// breaks the built config shape is poison before any core starts.
// An Xray-layer start failure over a batch may be one poison
// candidate refusing the whole config, so the batch bisects: the
// poison is isolated, the good candidates around it still test,
// and only a failure where no half ever started reads systemic
// and propagates. Aether, secondary and job failures are entry or
// systemic, never candidate poison, and discard nobody. A core
// dying mid-probe is reported as a core death, not as a batch of
// failed candidates blaming the entry for the full maturation.
//
// Cluster guard and dead-branding verdicts belong to the brain. This
// file reports every leg (tested, answered, failed, country
// rejected, poison ids) in one incident line shape so the brain
// can judge; it brands nobody dead itself.

using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Text;

namespace WayOut.Engine;

public sealed record SelectionOptions(
    TimeSpan ProbeTimeout,
    Func<ExitCandidate, int, CancellationToken, Task<bool>>? CountryProof = null,
    // Physical uplink interface the supervisor exit-node binds to,
    // named by the caller before TUN rises (or while TUN is up on a
    // reselection). Null only when no TUN road is in play.
    string? EgressInterface = null,
    // Bounded grace after the first proof for spares to answer.
    // Spares are a luxury; serving never waits past this for them.
    // Null takes the default grace.
    TimeSpan? SpareGrace = null,
    // The caller's attempt and whole-start ceiling deadline. The
    // batch, country proof included, never runs past it.
    DateTimeOffset? BatchDeadline = null,
    // Builds the final serving config for the proven candidate
    // with the selection credentials. Selection installs it in the
    // one swap; without a builder the plain serving config swaps.
    Func<ExitCandidate, SecondaryCredentials, string>?
        ServingConfigBuilder = null,
    // Standing ports a test inbound must never take: TUN local
    // and api, stats, guest. A bound listener already refuses
    // the OS pick, but a named-but-unbound standing port (core
    // down between roads) would collide and poison candidates.
    IReadOnlyList<int>? ExcludedPorts = null,
    // Next-exit policy inputs, all optional. Star, pin and
    // exact picks bypass the policy by passing none of these,
    // and the batch keeps completion order. A next-exit press
    // passes RecentExits with RawOf (and DataCenterOf,
    // CurrentRaw, CurrentDataCenter, DifferentDataCenter as
    // they stand): the serving pick among the proven is then
    // NextExitPolicy.Choose, uniform among equals with recent
    // exits and data centers deprioritized, never the first
    // or fastest answerer. Raws never enter logs. The random
    // source is unseeded in production (null reads
    // Random.Shared) and seeded in tests.
    NextExitPolicy.RecentExits? RecentExits = null,
    Func<ExitCandidate, string>? RawOf = null,
    Func<ExitCandidate, string>? DataCenterOf = null,
    string? CurrentRaw = null,
    string? CurrentDataCenter = null,
    bool DifferentDataCenter = false,
    Random? NextExitRandom = null)
{
    public static readonly TimeSpan DefaultSpareGrace =
        TimeSpan.FromSeconds(2);

    public TimeSpan EffectiveSpareGrace => SpareGrace ?? DefaultSpareGrace;
}

/// <summary>
/// One batch verdict. CountryRejectedIds proved traffic through the
/// chain but not the demanded country: they are never dead, and the
/// brain counts them as proved for ghost and cluster shapes.
/// FailedIds proved nothing. PoisonIds made Xray refuse a config
/// and are not reusable on any entry. CoreDiedLayer names a core
/// that died mid-probe; those candidates proved nothing either
/// way and stay reusable. Tested counts only probes that reached
/// a verdict; cancelled probes are awaited and never counted.
/// </summary>
public sealed record SelectionResult(
    ExitCandidate? Serving,
    IReadOnlyList<ExitCandidate> Spares,
    IReadOnlyList<string> AnsweredIds,
    IReadOnlyList<string> FailedIds,
    IReadOnlyList<string> CountryRejectedIds,
    int Tested,
    SecondaryCredentials? Credentials = null,
    IReadOnlyList<string>? PoisonIds = null,
    string? CoreDiedLayer = null)
{
    public IReadOnlyList<string> Poison =>
        PoisonIds ?? Array.AsReadOnly(Array.Empty<string>());

    /// <summary>
    /// The chain actually started and probes reached verdicts, or
    /// a core died trying. A batch where nothing ever started is
    /// the systemic shape, not fifteen poison candidates.
    /// </summary>
    public bool ChainStarted =>
        Serving is not null || Tested > 0 || CoreDiedLayer is not null;
}

/// <summary>Which layer a chain-start failure blames.</summary>
public enum ChainFailureClass
{
    /// <summary>Xray refused a config a candidate rode in: bisect.</summary>
    CandidatePoison,

    /// <summary>Aether or its secondary road: the entry, nobody discarded.</summary>
    EntryOrCore,

    /// <summary>Preflight, job, unknown: rotating candidates cannot fix it.</summary>
    Systemic,
}

public sealed class CheckedFirstSelection
{
    private readonly ChainSupervisor _supervisor;
    private readonly DecisiveLog _log;

    public CheckedFirstSelection(ChainSupervisor supervisor, DecisiveLog log)
    {
        _supervisor = supervisor;
        _log = log;
    }

    private enum ProbeOutcome
    {
        Answered,
        Failed,
        CountryRejected,
        Cancelled,
    }

    /// <summary>
    /// Classify a chain-start failure by its layer. Only the Xray
    /// layer can be a poison candidate, because only Xray reads
    /// candidate outbounds; aether and secondary failures blame
    /// the entry road, and preflight or job failures are systemic
    /// local faults no candidate rotation repairs.
    /// </summary>
    public static ChainFailureClass ClassifyChainFailure(string layer) =>
        ClassifyChainFailure(layer, null);

    /// <summary>
    /// The core naming a removed config feature migrated to
    /// flat settings is a builder fault every candidate shares,
    /// systemic on its first exact rejection: bisecting it
    /// brands the whole pool poison one leaf at a time and
    /// loops batch after batch, the 2026-12-23 Windows log.
    /// </summary>
    public static ChainFailureClass ClassifyChainFailure(
        string layer, string? message) =>
        layer == "systemic-config" ||
        message is not null && message.Contains(
            "has been removed and migrated to flat",
            StringComparison.Ordinal)
            ? ChainFailureClass.Systemic
            : layer switch
            {
                "xray" => ChainFailureClass.CandidatePoison,
                "aether" or "secondary" => ChainFailureClass.EntryOrCore,
                _ => ChainFailureClass.Systemic,
            };

    /// <summary>
    /// The install order for proven candidates. Without policy
    /// inputs this is completion order, the star, pin and
    /// exact road. With them, the serving pick is
    /// NextExitPolicy.Choose over the proven set (current and
    /// recent exits and data centers deprioritized, uniform
    /// among equals), and the rest follow by repeated
    /// NextExitPolicy.ChooseProven draws without replacement,
    /// removing each winner's raw between draws, so spares
    /// are never fastest-first and a duplicated subscription
    /// entry keeps one vote and can never become its own
    /// spare. The poison fall-through walks this order.
    /// Recording into RecentExits is not done here: only a
    /// serving install that actually succeeds records.
    /// </summary>
    public static IReadOnlyList<ExitCandidate>
        OrderAnsweredForServing(
            IReadOnlyList<ExitCandidate> answered,
            SelectionOptions options)
    {
        ArgumentNullException.ThrowIfNull(answered);
        ArgumentNullException.ThrowIfNull(options);
        if (options.RecentExits is null && options.RawOf is null)
        {
            return Array.AsReadOnly(answered.ToArray());
        }
        if (options.RawOf is null)
        {
            throw new ArgumentException(
                "next-exit policy needs RawOf beside RecentExits; " +
                "recent memory cannot name a candidate without it",
                nameof(options));
        }
        var rawOf = options.RawOf;
        var dataCenterOf = options.DataCenterOf
            ?? (_ => string.Empty);
        var recent = options.RecentExits
            ?? new NextExitPolicy.RecentExits();
        var random = options.NextExitRandom ?? Random.Shared;
        var pool = answered.ToList();
        var ordered = new List<ExitCandidate>();
        var serving = NextExitPolicy.Choose(
            pool, rawOf, dataCenterOf, options.CurrentRaw,
            options.CurrentDataCenter, recent,
            options.DifferentDataCenter, random);
        if (serving is null)
        {
            return Array.AsReadOnly(ordered.ToArray());
        }
        ordered.Add(serving);
        pool.RemoveAll(candidate =>
            (rawOf(candidate) ?? string.Empty)
                == (rawOf(serving) ?? string.Empty));
        while (pool.Count > 0)
        {
            var next = NextExitPolicy.ChooseProven(
                pool, rawOf, random);
            if (next is null) break;
            ordered.Add(next);
            pool.RemoveAll(candidate =>
                (rawOf(candidate) ?? string.Empty)
                    == (rawOf(next) ?? string.Empty));
        }
        return Array.AsReadOnly(ordered.ToArray());
    }

    /// <summary>
    /// Tests one batch of at most 15 candidates behind Aether. The
    /// proven candidates install in OrderAnsweredForServing
    /// order; spares fill inside the bounded grace after the
    /// first proof; the serving config installs
    /// in one swap. A new entry attempt while Running restarts the
    /// pair with that attempt; it is never silently ignored in
    /// favour of the entry already running. The same attempt swaps
    /// Xray only and reuses the running secondary credentials.
    /// Poison candidates are isolated by shape pre-check and by
    /// bisect, never discarding the good candidates around them.
    /// </summary>
    public async Task<SelectionResult> SelectAndServeAsync(
        IReadOnlyList<ExitCandidate> candidates,
        int localSocksPort,
        EntryAttempt attempt,
        SelectionOptions options,
        CancellationToken ct = default)
    {
        // Policy inputs are judged before any core starts: a
        // recent memory with no raw selector is a caller fault,
        // never a batch verdict.
        _ = OrderAnsweredForServing(
            Array.Empty<ExitCandidate>(), options);
        var batch = candidates.Take(EngineConstants.BatchWidth).ToList();
        if (batch.Count == 0)
        {
            _log.Incident("selection", ("problem", "empty-batch"));
            return EmptyResult();
        }
        var reuseRunning = _supervisor.State == ChainState.Running
            && _supervisor.CurrentAttempt == attempt
            && _supervisor.CurrentCredentials != null;
        var credentials = reuseRunning
            ? _supervisor.CurrentCredentials!
            : SecondaryCredentials.New();
        // Shape pre-check, one candidate at a time: an outbound
        // that breaks the built shape is poison on its own proof,
        // excluded before any core starts, so it can never refuse
        // the batch around it or read as a systemic failure.
        var clean = new List<ExitCandidate>();
        var poison = new List<string>();
        var poisonDetails = new List<string>();
        foreach (var candidate in batch)
        {
            try
            {
                // No egress bind in the pre-check: a bad interface
                // name is the caller's fault, never candidate
                // poison, and the candidate shape stands alone.
                var single = ChainConfig.TestBatch(
                    new[] { candidate },
                    PickDistinctLoopbackPorts(1, localSocksPort),
                    credentials, egressInterface: null);
                ChainConfig.ValidateBuiltShape(single);
                clean.Add(candidate);
            }
            catch (ChainConfigException ex)
            {
                poison.Add(candidate.Id);
                poisonDetails.Add(ex.Message);
                _log.Incident("selection",
                    ("id", candidate.Id),
                    ("problem", "poison-candidate-shape"),
                    ("detail", ex.Message));
            }
        }
        if (clean.Count == 0 && batch.Count > 1 &&
            poisonDetails.Distinct(StringComparer.Ordinal).Count() == 1)
        {
            // Every candidate in the batch breaks the built
            // shape with the exact same detail: that is the
            // builder, not the candidates. Stop systemic on
            // this verdict instead of returning poison and
            // letting the caller burn the next batch the same
            // way. Nobody is branded.
            _log.Incident("selection",
                ("problem", "systemic-config-shape"),
                ("batch", batch.Count.ToString()),
                ("detail", poisonDetails[0]));
            throw new ChainStartException(
                "systemic-config", poisonDetails[0]);
        }
        if (clean.Count == 0)
        {
            return new SelectionResult(
                null,
                Array.AsReadOnly(Array.Empty<ExitCandidate>()),
                Array.AsReadOnly(Array.Empty<string>()),
                Array.AsReadOnly(Array.Empty<string>()),
                Array.AsReadOnly(Array.Empty<string>()),
                0, credentials,
                Array.AsReadOnly(poison.ToArray()));
        }
        var result = await SelectCoreAsync(
            clean, localSocksPort, attempt, options, credentials, ct)
            .ConfigureAwait(false);
        if (poison.Count == 0) return result;
        return result with
        {
            PoisonIds = Array.AsReadOnly(
                poison.Concat(result.Poison).Distinct().ToArray()),
        };
    }

    /// <summary>
    /// Selection from a built Aether argument list, parsed back to
    /// its entry attempt under the same contract as the supervisor.
    /// A changed list is a changed attempt and restarts the pair.
    /// </summary>
    public Task<SelectionResult> SelectAndServeAsync(
        IReadOnlyList<ExitCandidate> candidates,
        int localSocksPort,
        IReadOnlyList<string> aetherArguments,
        SelectionOptions options,
        CancellationToken ct = default)
    {
        if (!AetherArguments.TryParseBuiltShape(aetherArguments, out var attempt))
        {
            throw new ArgumentException(
                "Aether arguments are not the built WayOut shape; refusing to select",
                nameof(aetherArguments));
        }
        return SelectAndServeAsync(candidates, localSocksPort, attempt, options, ct);
    }

    // One batch, with poison bisect. An Xray-layer start failure
    // over more than one candidate splits the batch and tests each
    // half on the same entry attempt; the half that starts proves
    // the failure was candidate-shaped, and the poison in the
    // other half is isolated down to the candidate where the
    // halves allow it. When no half ever started, the failure is
    // systemic and the original exception propagates instead of
    // branding the whole batch poison.
    private async Task<SelectionResult> SelectCoreAsync(
        List<ExitCandidate> batch,
        int localSocksPort,
        EntryAttempt attempt,
        SelectionOptions options,
        SecondaryCredentials credentials,
        CancellationToken ct)
    {
        try
        {
            return await RunBatchAsync(
                batch, localSocksPort, attempt, options, credentials, ct)
                .ConfigureAwait(false);
        }
        catch (ChainStartException ex)
            when (ClassifyChainFailure(ex.Layer, ex.Message)
                    == ChainFailureClass.CandidatePoison
                  && batch.Count > 1
                  && !ct.IsCancellationRequested)
        {
            var half = batch.Count / 2;
            var leftBatch = batch.Take(half).ToList();
            var rightBatch = batch.Skip(half).ToList();
            _log.Incident("selection",
                ("problem", "poison-bisect"),
                ("batch", batch.Count.ToString()),
                ("left", leftBatch.Count.ToString()),
                ("right", rightBatch.Count.ToString()),
                ("layer", ex.Layer));
            var left = await BisectHalfAsync(
                leftBatch, localSocksPort, attempt, options,
                credentials, ct).ConfigureAwait(false);
            if (left.Serving is not null) return left;
            var right = await BisectHalfAsync(
                rightBatch, localSocksPort, attempt, options,
                credentials, ct).ConfigureAwait(false);
            if (right.Serving is not null)
            {
                return Merge(left, right, servingFromRight: true);
            }
            if (!left.ChainStarted && !right.ChainStarted)
            {
                // No half ever started: a dead core or a busy road,
                // not a batch of poison. The caller classifies the
                // original failure and stops instead of burning
                // the pool candidate by candidate.
                _log.Incident("selection",
                    ("problem", "poison-bisect-systemic"),
                    ("layer", ex.Layer));
                throw;
            }
            return Merge(left, right, servingFromRight: false);
        }
    }

    private async Task<SelectionResult> BisectHalfAsync(
        List<ExitCandidate> batch,
        int localSocksPort,
        EntryAttempt attempt,
        SelectionOptions options,
        SecondaryCredentials credentials,
        CancellationToken ct)
    {
        try
        {
            return await SelectCoreAsync(
                batch, localSocksPort, attempt, options, credentials, ct)
                .ConfigureAwait(false);
        }
        catch (ChainStartException ex)
            when (ClassifyChainFailure(ex.Layer, ex.Message)
                    == ChainFailureClass.CandidatePoison
                  && !ct.IsCancellationRequested)
        {
            // This half never started even after its own bisect.
            // Only a single candidate failing alone is poison on
            // its own proof. A multi-candidate half where every
            // leaf failed reads systemic (dead core, busy road,
            // missing asset) at least as honestly as all-poison,
            // so its candidates stay reusable and unbranded; the
            // caller sees the unstarted half and judges. Branding
            // the whole half discarded good candidates for a
            // systemic fault whenever the other half had started.
            _log.Incident("selection",
                ("problem", batch.Count == 1
                    ? "poison-single" : "poison-suspect-half"),
                ("batch", batch.Count.ToString()),
                ("layer", ex.Layer));
            return new SelectionResult(
                null,
                Array.AsReadOnly(Array.Empty<ExitCandidate>()),
                Array.AsReadOnly(Array.Empty<string>()),
                Array.AsReadOnly(Array.Empty<string>()),
                Array.AsReadOnly(Array.Empty<string>()),
                0, credentials,
                batch.Count == 1
                    ? Array.AsReadOnly(new[] { batch[0].Id })
                    : Array.AsReadOnly(Array.Empty<string>()));
        }
    }

    private static SelectionResult Merge(
        SelectionResult left, SelectionResult right, bool servingFromRight)
    {
        var serving = servingFromRight ? right : left;
        return new SelectionResult(
            serving.Serving,
            serving.Spares,
            Array.AsReadOnly(left.AnsweredIds
                .Concat(right.AnsweredIds).Distinct().ToArray()),
            Array.AsReadOnly(left.FailedIds
                .Concat(right.FailedIds).Distinct().ToArray()),
            Array.AsReadOnly(left.CountryRejectedIds
                .Concat(right.CountryRejectedIds).Distinct().ToArray()),
            left.Tested + right.Tested,
            serving.Credentials ?? left.Credentials ?? right.Credentials,
            Array.AsReadOnly(left.Poison
                .Concat(right.Poison).Distinct().ToArray()),
            left.CoreDiedLayer ?? right.CoreDiedLayer);
    }

    private async Task<SelectionResult> RunBatchAsync(
        List<ExitCandidate> batch,
        int localSocksPort,
        EntryAttempt attempt,
        SelectionOptions options,
        SecondaryCredentials credentials,
        CancellationToken ct)
    {
        var ports = PickDistinctLoopbackPorts(batch.Count,
            new[] { localSocksPort }
                .Concat(options.ExcludedPorts ?? [])
                .ToArray());
        var testConfig = ChainConfig.TestBatch(
            batch, ports, credentials, options.EgressInterface);
        var reuseRunning = _supervisor.State == ChainState.Running
            && _supervisor.CurrentAttempt == attempt
            && _supervisor.CurrentCredentials == credentials;
        if (reuseRunning)
        {
            await _supervisor.SwapXrayAsync(testConfig, ct).ConfigureAwait(false);
        }
        else
        {
            // Fail-closed pair start with the test config and the
            // named entry attempt, restarting a running chain whose
            // entry differs. Aether listening is not entry proof;
            // entry budgets and verdicts are the brain's.
            await _supervisor.StartAsync(testConfig, attempt, ct)
                .ConfigureAwait(false);
        }

        // One batch deadline for the 204 and the country hook
        // together, capped by the caller's attempt deadline.
        var batchDeadline = DateTimeOffset.UtcNow + options.ProbeTimeout;
        if (options.BatchDeadline is { } callerDeadline
            && callerDeadline < batchDeadline)
        {
            batchDeadline = callerDeadline;
        }
        var answered = new List<ExitCandidate>();
        var failed = new List<string>();
        var countryRejected = new List<string>();
        var cancelled = 0;
        string? coreDiedLayer = null;
        void OnCoreDied(string layer, int exitCode) =>
            coreDiedLayer ??= layer;
        _supervisor.CoreDied += OnCoreDied;
        using var batchCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        var probes = batch
            .Select((candidate, i) => ProbeOneAsync(
                candidate, ports[i], options, batchDeadline, batchCts.Token))
            .ToList();
        var remaining = new List<Task<(ExitCandidate Candidate, ProbeOutcome Outcome, long Millis)>>(probes);
        DateTimeOffset? spareDeadline = null;
        try
        {
            while (remaining.Count > 0)
            {
                if (ct.IsCancellationRequested) break;
                if (answered.Count >= 1 + EngineConstants.Spares) break;
                var now = DateTimeOffset.UtcNow;
                // First proof decides serving. Spares fill only
                // inside the grace after it; past the grace, or
                // past the batch deadline, serving proceeds.
                if (spareDeadline is { } grace && now >= grace) break;
                if (now >= batchDeadline) break;
                if (coreDiedLayer is not null
                    || _supervisor.State != ChainState.Running)
                {
                    coreDiedLayer ??= "core";
                    break;
                }
                var waitUntil = spareDeadline is { } g && g < batchDeadline
                    ? g : batchDeadline;
                var tick = Task.Delay(
                    TimeSpan.FromMilliseconds(250), ct);
                var done = await Task.WhenAny(
                    remaining.Append<Task>(tick)).ConfigureAwait(false);
                if (done == tick) continue;
                remaining.Remove((Task<(ExitCandidate, ProbeOutcome, long)>)done);
                var (candidate, outcome, millis) =
                    await ((Task<(ExitCandidate, ProbeOutcome, long)>)done)
                        .ConfigureAwait(false);
                Record(candidate, outcome, millis);
            }
        }
        finally
        {
            // Serving decided, spares filled or grace spent, batch
            // exhausted, core dead, or caller cancelled: cancel the
            // rest and await every probe, so no probe runs beside
            // live serving and none is left unobserved. Cancelled
            // probes count as nothing, and a probe cancelled by a
            // core death blames nobody.
            batchCts.Cancel();
            foreach (var probe in remaining)
            {
                try
                {
                    var (candidate, outcome, millis) = await probe.ConfigureAwait(false);
                    Record(candidate, outcome, millis);
                }
                catch (OperationCanceledException)
                {
                    cancelled++;
                }
            }
            _supervisor.CoreDied -= OnCoreDied;
        }

        void Record(ExitCandidate candidate, ProbeOutcome outcome, long millis)
        {
            switch (outcome)
            {
                case ProbeOutcome.Answered:
                    if (answered.All(c => c.Id != candidate.Id))
                    {
                        answered.Add(candidate);
                        _log.Info("selection",
                            $"answered id={candidate.Id} ms={millis}");
                        // The grace runs from the first proof.
                        spareDeadline ??= DateTimeOffset.UtcNow
                            + options.EffectiveSpareGrace;
                    }
                    break;
                case ProbeOutcome.CountryRejected:
                    if (!countryRejected.Contains(candidate.Id))
                        countryRejected.Add(candidate.Id);
                    break;
                case ProbeOutcome.Cancelled:
                    cancelled++;
                    break;
                default:
                    if (coreDiedLayer is null
                        && !failed.Contains(candidate.Id))
                    {
                        failed.Add(candidate.Id);
                    }
                    break;
            }
        }

        // A core that died under the probes, even after the last
        // verdict, is a core death, not a no-answer batch: the
        // failed ids above were measured into a dead chain and
        // blame neither the candidates nor the entry name.
        if (coreDiedLayer is null && answered.Count == 0
            && _supervisor.State != ChainState.Running)
        {
            coreDiedLayer = "core";
        }
        if (coreDiedLayer is not null && answered.Count == 0)
        {
            failed.Clear();
        }
        var tested = answered.Count + failed.Count + countryRejected.Count;
        // Policy order over whoever proved inside the spare
        // grace. The grace itself is unchanged and no probing
        // is added: first proof starts it, serving proceeds
        // when it expires, and the policy only chooses among
        // the proven. AnsweredIds stay completion order.
        var orderedAnswered =
            OrderAnsweredForServing(answered, options);
        _log.Incident("selection",
            ("tested", tested.ToString()),
            ("answered", answered.Count.ToString()),
            ("failed", failed.Count.ToString()),
            ("countryRejected", countryRejected.Count.ToString()),
            ("cancelled", cancelled.ToString()),
            ("coreDied", coreDiedLayer ?? "none"),
            ("serving", orderedAnswered.FirstOrDefault()?.Id ?? "none"));

        if (answered.Count == 0)
        {
            return new SelectionResult(
                null,
                Array.AsReadOnly(Array.Empty<ExitCandidate>()),
                Array.AsReadOnly(Array.Empty<string>()),
                Array.AsReadOnly(failed.ToArray()),
                Array.AsReadOnly(countryRejected.ToArray()),
                tested,
                credentials,
                CoreDiedLayer: coreDiedLayer);
        }

        // One swap installs the serving config, the caller's final
        // config when a builder is supplied. A serving candidate
        // Xray refuses at install is poison; the next answered
        // candidate installs instead, by pair restart on the same
        // entry attempt because the failed swap stopped the pair.
        // Entry and systemic install failures propagate: nobody
        // answered is branded for a dead entry road.
        // Cancelled while probes answered: installing a serving
        // config now would resurrect a chain disconnect is
        // tearing down. The caller reads cancellation, not a
        // served exit.
        ct.ThrowIfCancellationRequested();
        var poison = new List<string>();
        ChainStartException? lastPoisonFailure = null;
        foreach (var serving in orderedAnswered)
        {
            string servingConfig;
            try
            {
                servingConfig = options.ServingConfigBuilder is { } build
                    ? build(serving, credentials)
                    : ChainConfig.Serving(
                        serving, localSocksPort, credentials,
                        options.EgressInterface);
                ChainConfig.ValidateBuiltShape(servingConfig);
            }
            catch (ChainConfigException ex)
            {
                poison.Add(serving.Id);
                _log.Incident("selection",
                    ("id", serving.Id),
                    ("problem", "poison-serving-shape"),
                    ("detail", ex.Message));
                continue;
            }
            try
            {
                if (_supervisor.State == ChainState.Running
                    && _supervisor.CurrentAttempt == attempt)
                {
                    await _supervisor.SwapXrayAsync(servingConfig, ct)
                        .ConfigureAwait(false);
                }
                else
                {
                    await _supervisor.StartAsync(servingConfig, attempt, ct)
                        .ConfigureAwait(false);
                }
            }
            catch (ChainStartException ex)
                when (ClassifyChainFailure(ex.Layer, ex.Message)
                        == ChainFailureClass.CandidatePoison
                      && !ct.IsCancellationRequested)
            {
                poison.Add(serving.Id);
                lastPoisonFailure = ex;
                _log.Incident("selection",
                    ("id", serving.Id),
                    ("problem", "poison-serving-install"),
                    ("layer", ex.Layer));
                continue;
            }
            catch (ChainStartException ex)
                when (ClassifyChainFailure(ex.Layer, ex.Message)
                        == ChainFailureClass.EntryOrCore
                      && !ct.IsCancellationRequested)
            {
                // The entry road died at install. The answered
                // candidates proved traffic and are not poison;
                // report the core death with their proof intact
                // so the caller retries them on a restarted pair
                // and never reads the round as zero-proved.
                _log.Incident("selection",
                    ("id", serving.Id),
                    ("problem", "core-died-at-serving-install"),
                    ("layer", ex.Layer));
                return new SelectionResult(
                    null,
                    Array.AsReadOnly(Array.Empty<ExitCandidate>()),
                    Array.AsReadOnly(answered.Select(c => c.Id).ToArray()),
                    Array.AsReadOnly(failed.ToArray()),
                    Array.AsReadOnly(countryRejected.ToArray()),
                    tested,
                    credentials,
                    Array.AsReadOnly(poison.ToArray()),
                    CoreDiedLayer: ex.Layer);
            }
            // Recorded only now, after the install actually
            // succeeded: a poison or core-dead round never
            // burns the recent memory. Spares are the policy
            // order after the serving pick, poison removed,
            // never fastest-first.
            if (options.RecentExits is not null
                && options.RawOf is not null)
            {
                options.RecentExits.Record(
                    options.RawOf(serving) ?? string.Empty,
                    options.DataCenterOf?.Invoke(serving)
                        ?? string.Empty);
            }
            var spares = orderedAnswered
                .SkipWhile(c => c.Id != serving.Id).Skip(1)
                .Where(c => !poison.Contains(c.Id))
                .Take(EngineConstants.Spares).ToList();
            _log.Info("selection",
                $"serving id={serving.Id} spares={spares.Count} localSocks={EngineConstants.Loopback}:{localSocksPort}");
            return new SelectionResult(
                serving,
                Array.AsReadOnly(spares.ToArray()),
                Array.AsReadOnly(answered.Select(c => c.Id).ToArray()),
                Array.AsReadOnly(failed.ToArray()),
                Array.AsReadOnly(countryRejected.ToArray()),
                tested,
                credentials,
                Array.AsReadOnly(poison.ToArray()));
        }
        // Every answered candidate refused at install: all poison,
        // serving nobody, the caller retries fresh candidates on
        // the same entry instead of failing the connect.
        _log.Incident("selection",
            ("problem", "all-answered-poison"),
            ("poison", poison.Count.ToString()),
            ("layer", lastPoisonFailure?.Layer ?? "shape"));
        return new SelectionResult(
            null,
            Array.AsReadOnly(Array.Empty<ExitCandidate>()),
            Array.AsReadOnly(answered.Select(c => c.Id).ToArray()),
            Array.AsReadOnly(failed.ToArray()),
            Array.AsReadOnly(countryRejected.ToArray()),
            tested,
            credentials,
            Array.AsReadOnly(poison.ToArray()));
    }

    private static SelectionResult EmptyResult() => new(
        null,
        Array.AsReadOnly(Array.Empty<ExitCandidate>()),
        Array.AsReadOnly(Array.Empty<string>()),
        Array.AsReadOnly(Array.Empty<string>()),
        Array.AsReadOnly(Array.Empty<string>()),
        0);

    private async Task<(ExitCandidate Candidate, ProbeOutcome Outcome, long Millis)> ProbeOneAsync(
        ExitCandidate candidate, int testPort, SelectionOptions options,
        DateTimeOffset batchDeadline, CancellationToken ct)
    {
        var watch = Stopwatch.StartNew();
        try
        {
            // Traffic first, country second (M6): a dead chain is
            // Failed, a live chain in the wrong country is
            // CountryRejected, and the two never blur. Both legs
            // share the one batch deadline: the 204 gets what is
            // left of it, and the country hook gets only what the
            // 204 left behind, never a second full probe timeout
            // past the attempt or ceiling budget.
            var remaining = batchDeadline - DateTimeOffset.UtcNow;
            if (remaining <= TimeSpan.Zero)
            {
                return (candidate, ProbeOutcome.Cancelled,
                    watch.ElapsedMilliseconds);
            }
            var ok = await Socks204ProbeAsync(testPort, remaining, ct)
                .ConfigureAwait(false);
            if (!ok)
            {
                return (candidate, ProbeOutcome.Failed, watch.ElapsedMilliseconds);
            }
            if (candidate.ExpectedCountry == null)
            {
                return (candidate, ProbeOutcome.Answered, watch.ElapsedMilliseconds);
            }
            if (options.CountryProof == null)
            {
                _log.Incident("selection",
                    ("id", candidate.Id), ("problem", "country-proof-missing"));
                return (candidate, ProbeOutcome.CountryRejected, watch.ElapsedMilliseconds);
            }
            bool countryOk;
            // The hook gets only the batch time the 204 left: a
            // hung exit lookup must not hold the batch, serve on
            // trust, or overrun the attempt deadline.
            var hookRemaining = batchDeadline - DateTimeOffset.UtcNow;
            if (hookRemaining <= TimeSpan.Zero)
            {
                _log.Incident("selection",
                    ("id", candidate.Id), ("problem", "country-proof-timeout"),
                    ("expected", candidate.ExpectedCountry));
                return (candidate, ProbeOutcome.CountryRejected,
                    watch.ElapsedMilliseconds);
            }
            using var hookDeadline = CancellationTokenSource.CreateLinkedTokenSource(ct);
            hookDeadline.CancelAfter(hookRemaining);
            Task<bool>? hook = null;
            try
            {
                hook = options.CountryProof(candidate, testPort, hookDeadline.Token);
                // Observe a late fault of an abandoned hook so it
                // cannot surface as an unobserved task exception.
                _ = hook.ContinueWith(
                    task => _ = task.Exception,
                    TaskContinuationOptions.OnlyOnFaulted);
                countryOk = await hook.WaitAsync(hookDeadline.Token)
                    .ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (!ct.IsCancellationRequested)
            {
                // Cancelled and drained before return, the file
                // header promise: no hook probes beside serving.
                // The drain is bounded: a hook ignoring its token
                // must not hang the batch past every ceiling. The
                // caller hook honors cancellation, so the grace
                // is only for a broken hook, and abandoning it is
                // logged by the timeout verdict below.
                if (hook is not null)
                    await DrainHookAsync(hook).ConfigureAwait(false);
                _log.Incident("selection",
                    ("id", candidate.Id), ("problem", "country-proof-timeout"),
                    ("expected", candidate.ExpectedCountry));
                return (candidate, ProbeOutcome.CountryRejected, watch.ElapsedMilliseconds);
            }
            catch (Exception ex) when (ex is not OperationCanceledException)
            {
                _log.Incident("selection",
                    ("id", candidate.Id), ("problem", "country-proof-error"),
                    ("error", ex.GetType().Name));
                return (candidate, ProbeOutcome.CountryRejected, watch.ElapsedMilliseconds);
            }
            if (!countryOk)
            {
                _log.Incident("selection",
                    ("id", candidate.Id), ("problem", "country-mismatch"),
                    ("expected", candidate.ExpectedCountry));
                return (candidate, ProbeOutcome.CountryRejected, watch.ElapsedMilliseconds);
            }
            return (candidate, ProbeOutcome.Answered, watch.ElapsedMilliseconds);
        }
        catch (OperationCanceledException)
        {
            return (candidate, ProbeOutcome.Cancelled, watch.ElapsedMilliseconds);
        }
        catch (Exception ex)
        {
            _log.Incident("selection",
                ("id", candidate.Id), ("problem", "probe-error"), ("error", ex.GetType().Name));
            return (candidate, ProbeOutcome.Failed, watch.ElapsedMilliseconds);
        }
    }

    internal static async Task DrainHookAsync(
        Task<bool> hook, TimeSpan? grace = null)
    {
        try
        {
            await hook.WaitAsync(grace ?? TimeSpan.FromSeconds(1))
                .ConfigureAwait(false);
        }
        catch
        {
            // Timeout verdict already stands; a late fault is
            // observed by the continuation ProbeOneAsync attached.
        }
    }

    /// <summary>
    /// SOCKS5 CONNECT to www.gstatic.com:80 through the test inbound,
    /// then an HTTP generate_204 request. True only on a 204 status
    /// line read through the whole chain within the timeout.
    /// </summary>
    public static async Task<bool> Socks204ProbeAsync(
        int socksPort, TimeSpan timeout, CancellationToken ct = default)
    {
        using var deadline = CancellationTokenSource.CreateLinkedTokenSource(ct);
        deadline.CancelAfter(timeout);
        var token = deadline.Token;
        try
        {
            using var client = new TcpClient();
            await client.ConnectAsync(IPAddress.Loopback, socksPort, token).ConfigureAwait(false);
            var stream = client.GetStream();
            // Greeting: version 5, one method, no auth.
            await stream.WriteAsync(new byte[] { 5, 1, 0 }, token).ConfigureAwait(false);
            var greeting = await ReadExactAsync(stream, 2, token).ConfigureAwait(false);
            if (greeting[0] != 5 || greeting[1] != 0)
            {
                return false;
            }
            var host = Encoding.ASCII.GetBytes("www.gstatic.com");
            var request = new List<byte> { 5, 1, 0, 3, (byte)host.Length };
            request.AddRange(host);
            request.AddRange([0, 80]);
            await stream.WriteAsync(request.ToArray(), token).ConfigureAwait(false);
            var head = await ReadExactAsync(stream, 4, token).ConfigureAwait(false);
            if (head[0] != 5 || head[1] != 0)
            {
                return false;
            }
            var addressLength = head[3] switch
            {
                1 => 4,
                3 => (await ReadExactAsync(stream, 1, token).ConfigureAwait(false))[0],
                4 => 16,
                _ => -1,
            };
            if (addressLength < 0)
            {
                return false;
            }
            await ReadExactAsync(stream, addressLength + 2, token).ConfigureAwait(false);
            var http = Encoding.ASCII.GetBytes(
                "GET /generate_204 HTTP/1.1\r\nHost: www.gstatic.com\r\nConnection: close\r\n\r\n");
            await stream.WriteAsync(http, token).ConfigureAwait(false);
            // Partial reads are normal (M6): accumulate until the
            // status line ends, the headers end, the peer closes, or
            // a sane bound, instead of judging one short read.
            var received = new List<byte>();
            var buffer = new byte[256];
            while (received.Count < 1024)
            {
                var read = await stream.ReadAsync(
                    buffer.AsMemory(0, Math.Min(buffer.Length, 1024 - received.Count)), token)
                    .ConfigureAwait(false);
                if (read == 0)
                {
                    break;
                }
                received.AddRange(buffer.AsSpan(0, read).ToArray());
                var text = Encoding.ASCII.GetString(received.ToArray());
                if (text.Contains("\r\n", StringComparison.Ordinal))
                {
                    break;
                }
            }
            var status = Encoding.ASCII.GetString(received.ToArray());
            var lineEnd = status.IndexOf("\r\n", StringComparison.Ordinal);
            var statusLine = lineEnd >= 0 ? status[..lineEnd] : status;
            return statusLine.StartsWith("HTTP/1.1 204 ", StringComparison.Ordinal)
                || statusLine.StartsWith("HTTP/1.0 204 ", StringComparison.Ordinal)
                || statusLine is "HTTP/1.1 204" or "HTTP/1.0 204";
        }
        catch (Exception ex) when (ex is SocketException or IOException or OperationCanceledException)
        {
            if (ct.IsCancellationRequested)
            {
                throw;
            }
            return false;
        }
    }

    private static async Task<byte[]> ReadExactAsync(
        NetworkStream stream, int count, CancellationToken ct)
    {
        var buffer = new byte[count];
        var offset = 0;
        while (offset < count)
        {
            var read = await stream.ReadAsync(buffer.AsMemory(offset, count - offset), ct)
                .ConfigureAwait(false);
            if (read == 0)
            {
                throw new IOException("probe stream closed early");
            }
            offset += read;
        }
        return buffer;
    }

    /// <summary>Distinct test ports, off the fixed chain ports and
    /// the local SOCKS port. PickLoopbackPort closes its probe
    /// listener, so back-to-back picks can repeat; a repeated test
    /// port makes Xray refuse the whole batch.</summary>
    public static List<int> PickDistinctLoopbackPorts(
        int count, params int[] excluded)
    {
        var ports = new List<int>(count);
        var taken = new HashSet<int>(excluded)
        {
            EngineConstants.AetherListenPort,
            EngineConstants.SecondaryPort,
        };
        for (var guard = 0; ports.Count < count; guard++)
        {
            if (guard > count * 64 + 64)
            {
                throw new InvalidOperationException(
                    "no distinct free loopback ports for the test batch");
            }
            var port = PickLoopbackPort();
            if (taken.Add(port))
            {
                ports.Add(port);
            }
        }
        return ports;
    }

    /// <summary>Copied shape from PattN AetherPorts.PickLoopbackPort.</summary>
    public static int PickLoopbackPort()
    {
        var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        try
        {
            return ((IPEndPoint)listener.LocalEndpoint).Port;
        }
        finally
        {
            listener.Stop();
        }
    }
}
