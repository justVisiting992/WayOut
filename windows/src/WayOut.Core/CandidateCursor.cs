// SPDX-License-Identifier: AGPL-3.0-only
namespace WayOut.Core;

/// <summary>
/// Reusable candidate batches over one pool. A batch is a window
/// that wraps around the pool instead of consuming it: entry
/// rotation must never exhaust a small pool (a sole pinned exit, a
/// handful of saved exits, a narrow country) after one SNI and
/// fingerprint attempt, because a candidate that proved nothing
/// behind a dead entry has proved nothing about itself. The same
/// candidates therefore ride the next entry attempt, and a large
/// pool still walks forward batch by batch before it wraps, so
/// distinct candidates keep entering the evidence. One batch never
/// repeats a candidate inside itself. Poison candidates are the
/// one removal: a candidate that makes Xray refuse its config is
/// not reusable on any entry, and Remove drops it from every
/// later batch of this connect.
/// </summary>
public sealed class CandidateCursor<T>
{
    private readonly int _batchWidth;
    private List<T> _pool;
    private int _index;

    public CandidateCursor(IReadOnlyList<T> pool, int batchWidth)
    {
        _pool = pool.ToList();
        _batchWidth = Math.Max(1, batchWidth);
    }

    public int Count => _pool.Count;

    /// <summary>
    /// The next batch, wrapping at the pool end. A pool no wider
    /// than the batch serves whole on every call, so a sole pick
    /// gets every entry attempt, not only the first.
    /// </summary>
    public List<T> NextBatch()
    {
        if (_pool.Count == 0) return new List<T>();
        var take = Math.Min(_batchWidth, _pool.Count);
        var batch = new List<T>(take);
        for (var i = 0; i < take; i++)
        {
            batch.Add(_pool[(_index + i) % _pool.Count]);
        }
        // Advance past this window; a whole-pool batch stays put so
        // the next attempt retests the same candidates in the same
        // order instead of rotating a one-candidate pool forever.
        _index = _pool.Count <= _batchWidth
            ? 0
            : (_index + take) % _pool.Count;
        return batch;
    }

    /// <summary>Drop poison candidates from every later batch.</summary>
    public int Remove(Func<T, bool> poison)
    {
        var before = _pool.Count;
        var removedBeforeIndex = _pool
            .Take(Math.Min(_index, _pool.Count)).Count(poison);
        _pool = _pool.Where(candidate => !poison(candidate)).ToList();
        _index = Math.Max(0, _index - removedBeforeIndex);
        if (_index >= _pool.Count) _index = 0;
        return before - _pool.Count;
    }
}
