// SPDX-License-Identifier: AGPL-3.0-only
// WayOut original. The content key that decides whether a cached
// parsed pool may serve again. The old key was counts and tick
// sums: a saved pool edited in place, a subscription refreshed to
// different configs at the same count, or a manual set swapped
// line for line all kept the old key and served the stale parse.
// This key is the exact content instead: pool identity plus every
// line, length prefixed so line boundaries can never blur, hashed
// with SHA-256 over the strings' own UTF-16 bytes. Hashing the
// roughly 14k list lines is one linear pass with no allocation;
// the parse it gates does URI, JSON, base64 and a SHA per line,
// so the key is never the expensive half. Nothing is retained:
// the caller keeps one key string beside its one cached pool, so
// memory stays bounded by that single entry.
using System.Buffers.Binary;
using System.Runtime.InteropServices;
using System.Security.Cryptography;

namespace WayOut.Core;

public static class PoolContentKey
{
    /// <summary>Key for one pool identity over its exact lines, in
    /// order. Same identity and same lines give the same key;
    /// any line added, removed, edited or reordered, or another
    /// pool over the same lines, gives a different key.</summary>
    public static string Compute(
        string poolIdentity, IReadOnlyList<string> lines)
    {
        using var hash = IncrementalHash.CreateHash(
            HashAlgorithmName.SHA256);
        AppendText(hash, poolIdentity ?? "");
        Span<byte> count = stackalloc byte[4];
        BinaryPrimitives.WriteInt32LittleEndian(count, lines.Count);
        hash.AppendData(count);
        foreach (var line in lines)
            AppendText(hash, line ?? "");
        return "v1:" + lines.Count + ":" +
            Convert.ToHexStringLower(hash.GetHashAndReset());
    }

    /// <summary>Key for exact file bytes: length plus SHA-256, so
    /// a list file rewritten with identical content under a new
    /// mtime still hits the parsed-lines cache, and a same-length
    /// edit under a forged or coarse mtime never does.</summary>
    public static string ForBytes(ReadOnlySpan<byte> bytes) =>
        "v1:" + bytes.Length + ":" +
        Convert.ToHexStringLower(SHA256.HashData(bytes));

    private static void AppendText(IncrementalHash hash, string text)
    {
        Span<byte> length = stackalloc byte[4];
        BinaryPrimitives.WriteInt32LittleEndian(length, text.Length);
        hash.AppendData(length);
        if (text.Length > 0)
            hash.AppendData(MemoryMarshal.AsBytes(text.AsSpan()));
    }
}
