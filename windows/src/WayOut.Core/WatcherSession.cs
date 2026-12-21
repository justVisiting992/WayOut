// SPDX-License-Identifier: AGPL-3.0-only
namespace WayOut.Core;

/// <summary>
/// One serving session's stall-watcher state, the mutable half of
/// Android Engine.watcherLoop around the pure Watcher evaluation
/// table. Mullvad TunnelMonitor constants and branch order stay in
/// Watcher; this owns the timestamps one loop carries between ticks:
/// counter freshness separate from probe-refreshed seen timestamps,
/// heartbeat suspension under received flow, suspicion from an
/// unanswered ping cancelling that suspension, and the incident
/// verdict count whose establish timeout grows 4s, 8s, 15s.
///
/// Windows adaptation, named: the counters are the serving core's
/// inbound totals (plus the TUN core's while TUN is up), sampled by
/// the caller every few seconds because each sample spawns the core
/// stats query. There is no bridge counter on Windows, so the same
/// totals feed both the counter timestamps (any rise) and the core
/// flow timestamps (a rise past the 4096 byte floor, Android
/// CORE_FLOW_MIN_BYTES, so one probe or cleanness fetch never reads
/// as user flow). A failed sample is counter-blind, ping-only
/// judging, never a dead watcher. No IO and no clock of its own:
/// callers pass nowMs from one monotonic clock.
/// </summary>
public sealed class WatcherSession
{
    /// <summary>Android CORE_FLOW_MIN_BYTES, copied unchanged.</summary>
    public const long CoreFlowMinBytes = 4096;

    /// <summary>Android INCIDENT_MAX_VERDICTS, copied unchanged.</summary>
    public const int IncidentMaxVerdicts = 3;

    private long _netRx;
    private long _netTx;
    private bool _counterBaselinePending = true;
    private long _prevCoreDown = -1;
    private long _prevCoreUp = -1;

    public WatcherSession(long nowMs)
    {
        TimeoutReferenceMs = nowMs;
    }

    public bool Connecting { get; private set; } = true;
    public bool HeartbeatSuspended { get; private set; }
    public bool Suspicion { get; private set; }
    public bool CounterBlind { get; private set; }
    public int RetryAttempt { get; private set; }
    public int IncidentVerdicts { get; private set; }
    public long TimeoutReferenceMs { get; private set; }
    public long? LastRequestMs { get; private set; }
    public long? LastReplyMs { get; private set; }
    public long? LastSeenRxMs { get; private set; }
    public long? LastSeenTxMs { get; private set; }
    public long? LastCounterRxMs { get; private set; }
    public long? LastCounterTxMs { get; private set; }
    public long? LastCoreDownMs { get; private set; }
    public long? LastCoreUpMs { get; private set; }

    /// <summary>
    /// One counter sample. Null totals are a blind tick: ping-only
    /// judging until counters return, then monitoring restarts fresh
    /// on the returned counters (Android bridge-counters-back road).
    /// Returns true when this tick adopted a baseline or a counter
    /// reset and evaluation must skip, Mullvad's counter-reset shape:
    /// bytes moved before this watcher are not fresh traffic for it.
    /// </summary>
    public bool NoteCounters(long nowMs, long? downBytes, long? upBytes)
    {
        if (downBytes is null || upBytes is null)
        {
            CounterBlind = true;
            return false;
        }
        var rx = downBytes.Value;
        var tx = upBytes.Value;
        if (_prevCoreDown >= 0 && rx - _prevCoreDown >= CoreFlowMinBytes)
            LastCoreDownMs = nowMs;
        if (_prevCoreUp >= 0 && tx - _prevCoreUp >= CoreFlowMinBytes)
            LastCoreUpMs = nowMs;
        _prevCoreDown = rx;
        _prevCoreUp = tx;
        if (CounterBlind)
        {
            CounterBlind = false;
            RestartMonitoring(nowMs);
        }
        if (_counterBaselinePending)
        {
            _netRx = rx;
            _netTx = tx;
            _counterBaselinePending = false;
            return true;
        }
        if (rx < _netRx || tx < _netTx)
        {
            _netRx = rx;
            _netTx = tx;
            return true;
        }
        if (rx > _netRx)
        {
            LastSeenRxMs = nowMs;
            LastCounterRxMs = nowMs;
        }
        if (tx > _netTx)
        {
            LastSeenTxMs = nowMs;
            LastCounterTxMs = nowMs;
        }
        _netRx = rx;
        _netTx = tx;
        return false;
    }

    public bool PingUnanswered(long nowMs) =>
        Watcher.PingUnanswered(nowMs, Suspicion, LastRequestMs, LastReplyMs);

    /// <summary>
    /// Received-fresh flow proof, counter timestamps only. An
    /// unanswered ping cancels it: trickle retry bytes after a
    /// no-reply are not proof of life.
    /// </summary>
    public bool ReceivedFresh(long nowMs) =>
        Watcher.ReceivedFresh(
            nowMs, PingUnanswered(nowMs), LastCounterRxMs, LastCoreDownMs);

    /// <summary>Both-directions flow, the verdict-time entry protection.</summary>
    public bool FlowingBothFresh(long nowMs) =>
        (LastCounterRxMs is { } rx && LastCounterTxMs is { } tx &&
         nowMs - rx <= Watcher.TrafficFlowTimeoutMs &&
         nowMs - tx <= Watcher.TrafficFlowTimeoutMs) ||
        (LastCoreDownMs is { } down && LastCoreUpMs is { } up &&
         nowMs - down <= Watcher.PingTimeoutMs &&
         nowMs - up <= Watcher.PingTimeoutMs);

    /// <summary>One evaluation tick, Watcher branch order preserved.</summary>
    public Watcher.Evaluation Evaluate(long nowMs) =>
        Watcher.Evaluate(new Watcher.Tick(
            NowMs: nowMs,
            Connecting: Connecting,
            RetryAttempt: RetryAttempt,
            CounterBlind: CounterBlind,
            HeartbeatSuspended: HeartbeatSuspended,
            ReceivedFresh: ReceivedFresh(nowMs),
            PingUnanswered: PingUnanswered(nowMs),
            TimeoutReferenceMs: TimeoutReferenceMs,
            LastRequestMs: LastRequestMs,
            LastReplyMs: LastReplyMs,
            LastSeenRxMs: LastSeenRxMs,
            LastSeenTxMs: LastSeenTxMs));

    /// <summary>
    /// The last-line flow guard before any ping is sent: received
    /// bytes rising inside the flow timeout prove the chain carries
    /// the main flow, and a probe beside it competes with that flow.
    /// True means suspend instead of probing. Suspicion outstanding
    /// never suspends.
    /// </summary>
    public bool FlowGuardSuspends(long nowMs)
    {
        if (Suspicion) return false;
        var fresh =
            LastCounterRxMs is { } rx &&
                nowMs - rx <= Watcher.TrafficFlowTimeoutMs ||
            LastCoreDownMs is { } down &&
                nowMs - down <= Watcher.PingTimeoutMs;
        if (!fresh) return false;
        HeartbeatSuspended = true;
        Connecting = false;
        TimeoutReferenceMs = nowMs;
        return true;
    }

    public void NotePingSent(long nowMs) => LastRequestMs = nowMs;

    /// <summary>
    /// A reply through the serving chain: suspicion clears, the
    /// stall incident resets, seen timestamps refresh (the probe
    /// dials inside the core and moves no counter the caller reads
    /// as bridge liveness), and the connecting state ends. The ghost
    /// incident is not this class's to clear; bulk RX owns that.
    /// </summary>
    public void NotePingReply(long nowMs)
    {
        Suspicion = false;
        IncidentVerdicts = 0;
        LastReplyMs = nowMs;
        TimeoutReferenceMs = nowMs;
        LastSeenRxMs = nowMs;
        LastSeenTxMs = nowMs;
        if (Connecting)
        {
            Connecting = false;
            RetryAttempt = 0;
        }
    }

    /// <summary>
    /// No reply: suspicion stands and heartbeat suspension falls, so
    /// trickle bytes cannot re-suspend the watcher past a verdict.
    /// </summary>
    public void NotePingNoReply()
    {
        Suspicion = true;
        HeartbeatSuspended = false;
    }

    /// <summary>SuspendHeartbeat evaluation landed.</summary>
    public void NoteSuspended()
    {
        Connecting = false;
        HeartbeatSuspended = true;
    }

    /// <summary>
    /// A ping evaluation landed while suspended: resume, and move
    /// the timeout reference only with no ping unanswered, or
    /// trickle suspend-resume cycles postpone the verdict forever.
    /// </summary>
    public void NoteResumed(long nowMs)
    {
        if (!HeartbeatSuspended) return;
        HeartbeatSuspended = false;
        if (!PingUnanswered(nowMs)) TimeoutReferenceMs = nowMs;
    }

    /// <summary>
    /// A verdict is about to run. Returns false when the incident
    /// bound is already spent and the caller must witness-and-wait
    /// or fail honestly instead of scanning forever. A pinned exit
    /// never reaches the scan and is exempt.
    /// </summary>
    public bool NoteVerdict(bool pinned)
    {
        RetryAttempt++;
        if (pinned) return true;
        if (IncidentVerdicts >= IncidentMaxVerdicts) return false;
        IncidentVerdicts++;
        return true;
    }

    /// <summary>A deferred verdict refunds its incident count.</summary>
    public void RefundVerdict(bool pinned)
    {
        if (!pinned && IncidentVerdicts > 0) IncidentVerdicts--;
    }

    public void ResetIncident()
    {
        IncidentVerdicts = 0;
        Suspicion = false;
    }

    /// <summary>
    /// Monitoring restarts fresh after a verdict, a network return,
    /// a sleep gap with no received rise, or a pin holding: a new
    /// ping is sent and judged before any verdict can fall on stale
    /// timestamps. Incident verdicts survive; only proof resets them.
    /// </summary>
    public void RestartMonitoring(long nowMs)
    {
        _netRx = 0;
        _netTx = 0;
        LastSeenRxMs = null;
        LastSeenTxMs = null;
        LastRequestMs = null;
        LastReplyMs = null;
        HeartbeatSuspended = false;
        Suspicion = false;
        Connecting = true;
        TimeoutReferenceMs = nowMs;
        LastCounterRxMs = null;
        LastCounterTxMs = null;
        LastCoreDownMs = null;
        LastCoreUpMs = null;
        _prevCoreDown = -1;
        _prevCoreUp = -1;
        _counterBaselinePending = true;
    }
}
