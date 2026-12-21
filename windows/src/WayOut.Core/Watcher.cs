// SPDX-License-Identifier: AGPL-3.0-only
namespace WayOut.Core;

/// <summary>
/// Stall watcher classification, ported from the Mullvad TunnelMonitor
/// evaluation copied into Android Engine.kt: state machine, evaluation
/// order and every timing value are Mullvad's defaults, unchanged,
/// with the approved adaptations named in Android: heartbeat suspends
/// while received traffic flows fresh (received bytes are round-trip
/// proof, and a probe beside the flow competes with it), upload-only
/// flow still earns its ping, and an unanswered ping past the reply
/// timeout cancels flow proof because trickle bytes are retries, not
/// life. The ping itself, counters and recovery execution stay with
/// the caller; this classifies one tick from timestamps alone.
/// A pinned config negates recovery: monitoring restarts on the same
/// config instead of switching. Network change is handover reload,
/// debounced, monitoring fresh after.
/// </summary>
public static class Watcher
{
    // Mullvad TunnelMonitorTimings defaults, copied unchanged.
    public const long HeartbeatPingIntervalMs = 10_000;
    public const long HeartbeatReplyTimeoutMs = 3_000;
    public const long TrafficFlowTimeoutMs = HeartbeatPingIntervalMs / 2;
    public const long PingTimeoutMs = 15_000;
    public const long PingDelayMs = 3_000;
    public const long InitialEstablishTimeoutMs = 4_000;
    public const long EstablishTimeoutMultiplier = 2;
    public const long ConnectivityCheckIntervalMs = 1_000;
    public const long InboundTrafficTimeoutMs = 5_000;
    public const long TrafficTimeoutMs = 120_000;

    /// <summary>PattNG NetworkMonitor handover debounce, copied unchanged.</summary>
    public const long HandoverDebounceMs = 1_000;

    public enum Evaluation
    {
        Ok,
        SendInitialPing,
        SendNextPing,
        SendHeartbeatPing,
        RetryHeartbeatPing,
        SuspendHeartbeat,
        InboundTrafficTimeout,
        TrafficTimeout,
        PingTimeout,
    }

    public enum Recovery { SwitchExit, RestartMonitoringSameConfig }

    /// <summary>Pin negates watcher recovery.</summary>
    public static Recovery RecoveryFor(bool pinned) =>
        pinned ? Recovery.RestartMonitoringSameConfig : Recovery.SwitchExit;

    /// <summary>Mullvad establish sequence: 4s, doubling, 15s cap.</summary>
    public static long EstablishPingTimeoutMs(int retryAttempt)
    {
        long timeout = InitialEstablishTimeoutMs;
        for (int i = 0; i < retryAttempt; i++)
        {
            if (timeout < PingTimeoutMs) timeout *= EstablishTimeoutMultiplier;
        }
        return Math.Min(timeout, PingTimeoutMs);
    }

    /// <summary>
    /// Received-fresh flow proof. Counter timestamps only, never
    /// probe-refreshed ones, so a probe cannot manufacture its own
    /// proof. Core downlink freshness allows the ping timeout because
    /// stats publish at most every five seconds screen-off.
    /// </summary>
    public static bool ReceivedFresh(
        long nowMs,
        bool pingUnanswered,
        long? lastCounterRxMs,
        long? lastCoreDownMs) =>
        !pingUnanswered &&
        ((lastCounterRxMs is not null &&
          nowMs - lastCounterRxMs.Value <= TrafficFlowTimeoutMs) ||
         (lastCoreDownMs is not null &&
          nowMs - lastCoreDownMs.Value <= PingTimeoutMs));

    public static bool PingUnanswered(
        long nowMs, bool suspicion, long? lastRequestMs, long? lastReplyMs) =>
        suspicion ||
        (lastRequestMs is not null &&
         (lastReplyMs is null || lastRequestMs.Value > lastReplyMs.Value) &&
         nowMs - lastRequestMs.Value >= HeartbeatReplyTimeoutMs);

    /// <summary>One tick's inputs, all timestamps in the caller's clock.</summary>
    public sealed record Tick(
        long NowMs,
        bool Connecting,
        int RetryAttempt,
        bool CounterBlind,
        bool HeartbeatSuspended,
        bool ReceivedFresh,
        bool PingUnanswered,
        long TimeoutReferenceMs,
        long? LastRequestMs,
        long? LastReplyMs,
        long? LastSeenRxMs,
        long? LastSeenTxMs);

    /// <summary>The evaluation table, Android branch order preserved.</summary>
    public static Evaluation Evaluate(Tick tick)
    {
        long pingTimeoutMs = tick.Connecting
            ? EstablishPingTimeoutMs(tick.RetryAttempt)
            : PingTimeoutMs;
        long now = tick.NowMs;

        if (tick.Connecting)
        {
            if (tick.ReceivedFresh) return Evaluation.SuspendHeartbeat;
            if (now - tick.TimeoutReferenceMs >= pingTimeoutMs)
                return Evaluation.PingTimeout;
            if (tick.LastRequestMs is null) return Evaluation.SendInitialPing;
            if (now - tick.LastRequestMs.Value >= PingDelayMs)
                return Evaluation.SendNextPing;
            return Evaluation.Ok;
        }

        if (tick.CounterBlind)
        {
            if (tick.ReceivedFresh) return Evaluation.SuspendHeartbeat;
            if (now - tick.TimeoutReferenceMs >= pingTimeoutMs)
                return Evaluation.PingTimeout;
            if (tick.LastRequestMs is null) return Evaluation.SendInitialPing;
            if (tick.LastReplyMs is not null &&
                tick.LastRequestMs.Value - tick.LastReplyMs.Value >= HeartbeatReplyTimeoutMs &&
                now - tick.LastRequestMs.Value >= PingDelayMs)
                return Evaluation.RetryHeartbeatPing;
            if (now - tick.LastRequestMs.Value >= HeartbeatPingIntervalMs)
                return Evaluation.SendHeartbeatPing;
            return Evaluation.Ok;
        }

        if (tick.ReceivedFresh) return Evaluation.SuspendHeartbeat;
        if (now - tick.TimeoutReferenceMs >= pingTimeoutMs &&
            (!tick.HeartbeatSuspended || tick.PingUnanswered))
            return Evaluation.PingTimeout;
        if (tick.LastRequestMs is null) return Evaluation.SendInitialPing;
        if (tick.LastReplyMs is not null &&
            tick.LastRequestMs.Value - tick.LastReplyMs.Value >= HeartbeatReplyTimeoutMs &&
            now - tick.LastRequestMs.Value >= PingDelayMs &&
            (!tick.HeartbeatSuspended || tick.PingUnanswered))
            return Evaluation.RetryHeartbeatPing;
        if (tick.LastSeenRxMs is null || tick.LastSeenTxMs is null)
            return Evaluation.Ok;

        long sincePing = now - tick.LastRequestMs.Value;
        long rxElapsed = now - tick.LastSeenRxMs.Value;
        long txElapsed = now - tick.LastSeenTxMs.Value;
        if (sincePing >= HeartbeatPingIntervalMs &&
            txElapsed <= TrafficFlowTimeoutMs)
            return Evaluation.SendHeartbeatPing;
        if (sincePing >= HeartbeatPingIntervalMs && !tick.HeartbeatSuspended)
            return Evaluation.SuspendHeartbeat;
        if (sincePing >= PingDelayMs &&
            (txElapsed >= TrafficTimeoutMs || rxElapsed >= TrafficTimeoutMs))
            return Evaluation.TrafficTimeout;
        if (sincePing >= PingDelayMs &&
            tick.LastSeenTxMs.Value > tick.LastSeenRxMs.Value &&
            rxElapsed >= InboundTrafficTimeoutMs)
            return Evaluation.InboundTrafficTimeout;
        return Evaluation.Ok;
    }
}
