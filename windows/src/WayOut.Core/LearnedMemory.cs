// SPDX-License-Identifier: AGPL-3.0-only
namespace WayOut.Core;

/// <summary>
/// Learned-memory commit gate, ported from Android AetherSupervisor's
/// pending winner. A greeted winner waits; it commits only after
/// 4096 received bytes cross the chain since its greeting, judged
/// against the same spawn and network. Greeting alone learns nothing:
/// 4096 clears keepalive drip and proves the road carries data.
/// A counter reset under the same spawn rebases, never letting the
/// reset itself fake the gate. A spawn or network move discards the
/// pending winner. Failure never deletes memory; pruning is only
/// past 32 remembered networks, and that store stays with the caller.
/// </summary>
public static class LearnedMemory
{
    public const long RxGateBytes = BrainConstants.RxProofBytes;

    public static bool ShouldCommit(long receivedDeltaBytes) =>
        receivedDeltaBytes >= RxGateBytes;

    public enum NoteOutcome { Waiting, Committed, Rebased, Discarded }

    /// <summary>One greeted winner waiting for its received bytes.</summary>
    public sealed class PendingWinnerGate
    {
        public PendingWinnerGate(string networkKey, int spawnGen, long baselineRx)
        {
            NetworkKey = networkKey;
            SpawnGen = spawnGen;
            BaselineRx = baselineRx;
        }

        public string NetworkKey { get; }
        public int SpawnGen { get; }
        public long BaselineRx { get; private set; }
        public bool Settled { get; private set; }

        private bool StillCurrent(string networkKey, int spawnGen, bool spawnAlive)
        {
            if (networkKey == NetworkKey && spawnGen == SpawnGen && spawnAlive)
                return true;
            Settled = true;
            return false;
        }

        /// <summary>Serving downlink total from the stats poll.</summary>
        public NoteOutcome NoteReceivedBytes(
            long totalDownBytes, string networkKey, int spawnGen, bool spawnAlive)
        {
            if (Settled) return NoteOutcome.Discarded;
            if (!StillCurrent(networkKey, spawnGen, spawnAlive))
                return NoteOutcome.Discarded;
            if (totalDownBytes < BaselineRx)
            {
                BaselineRx = totalDownBytes;
                return NoteOutcome.Rebased;
            }
            return Commit(totalDownBytes - BaselineRx);
        }

        /// <summary>
        /// Bytes through the entry itself, the list body above all:
        /// the same 4096 gate, so a first run whose list crossed
        /// commits before selection even starts.
        /// </summary>
        public NoteOutcome NoteEntryReceivedBytes(
            long receivedBytes, string networkKey, int spawnGen, bool spawnAlive)
        {
            if (Settled) return NoteOutcome.Discarded;
            if (!StillCurrent(networkKey, spawnGen, spawnAlive))
                return NoteOutcome.Discarded;
            return Commit(receivedBytes);
        }

        private NoteOutcome Commit(long delta)
        {
            if (delta < RxGateBytes) return NoteOutcome.Waiting;
            Settled = true;
            return NoteOutcome.Committed;
        }
    }
}
