// SPDX-License-Identifier: AGPL-3.0-only
// Pool content key and the shared list parse cache: the stale
// pool shapes the old count and tick-sum key served, pinned shut.
using System.Text;
using WayOut.Core;
using WayOut.Engine;
using Xunit;

namespace WayOut.Core.Tests;

public class PoolContentKeyTests
{
    [Fact]
    public void SamePoolSameLinesSameKey()
    {
        var lines = new[] { "vless://a", "trojan://b" };
        Assert.Equal(
            PoolContentKey.Compute("DE", lines),
            PoolContentKey.Compute("DE", lines.ToList()));
        Assert.Equal(
            PoolContentKey.Compute("", Array.Empty<string>()),
            PoolContentKey.Compute("", new List<string>()));
    }

    [Fact]
    public void SameCountEditIsADifferentPool()
    {
        // The stale shape: saved or subscription content swapped
        // line for line at the same count kept the old key.
        var before = new[] { "vless://a", "vless://b", "vless://c" };
        var after = new[] { "vless://a", "vless://b", "vless://z" };
        Assert.NotEqual(
            PoolContentKey.Compute("SAVED", before),
            PoolContentKey.Compute("SAVED", after));
    }

    [Fact]
    public void IdentityOrderAndBoundariesAllMatter()
    {
        var lines = new[] { "ab", "c" };
        Assert.NotEqual(
            PoolContentKey.Compute("DE", lines),
            PoolContentKey.Compute("FR", lines));
        Assert.NotEqual(
            PoolContentKey.Compute("", lines),
            PoolContentKey.Compute("", new[] { "c", "ab" }));
        // Length prefixes keep line boundaries unblurrable.
        Assert.NotEqual(
            PoolContentKey.Compute("", lines),
            PoolContentKey.Compute("", new[] { "a", "bc" }));
        Assert.NotEqual(
            PoolContentKey.Compute("", lines),
            PoolContentKey.Compute("", new[] { "abc" }));
        Assert.NotEqual(
            PoolContentKey.Compute("SUB:x", lines),
            PoolContentKey.Compute("ONE:x", lines));
    }

    [Fact]
    public void ByteKeyIsLengthPlusExactContent()
    {
        var a = Encoding.UTF8.GetBytes("vless://a\n");
        var b = Encoding.UTF8.GetBytes("vless://b\n");
        Assert.Equal(
            PoolContentKey.ForBytes(a), PoolContentKey.ForBytes(a));
        Assert.NotEqual(
            PoolContentKey.ForBytes(a), PoolContentKey.ForBytes(b));
        Assert.StartsWith("v1:" + a.Length + ":",
            PoolContentKey.ForBytes(a), StringComparison.Ordinal);
    }
}

public class SharedListParseCacheTests
{
    private static DirectoryInfo NewTempDir() => Directory.CreateDirectory(
        Path.Combine(Path.GetTempPath(), Guid.NewGuid().ToString("N")));

    private static string UsableBody(string hostPrefix) => string.Join('\n',
        Enumerable.Range(0, 1000)
            .Select(i => $"vless://{hostPrefix}{i}.example.com:443"));

    private static bool Parseable(string line) =>
        line.StartsWith("vless://", StringComparison.Ordinal)
        && line.EndsWith(".example.com:443", StringComparison.Ordinal);

    [Fact]
    public async Task StartupCountsThenConnectParseOnce()
    {
        var dir = NewTempDir();
        try
        {
            var cache = Path.Combine(dir.FullName, "cache.txt");
            var seed = Path.Combine(dir.FullName, "seed.txt");
            File.WriteAllText(cache, UsableBody("host"));
            using var log = new DecisiveLog(
                Path.Combine(dir.FullName, "wayout.log"));
            var parses = 0;
            var bootstrap = new ListBootstrap(cache, seed, log,
                _ => Task.FromResult<string?>(null),
                line => { parses++; return Parseable(line); });
            // Startup country counts road, then the connect road,
            // one shared instance: the second read is the cache.
            var counted = bootstrap.ReadCachedOrSeedLines();
            Assert.Equal(1000, counted!.Count);
            var afterCounts = parses;
            Assert.True(afterCounts > 0);
            var loaded = await bootstrap.LoadAsync();
            Assert.Equal(1000, loaded.Lines.Count);
            Assert.Equal(afterCounts, parses);
            Assert.Same(counted, loaded.Lines);
        }
        finally
        {
            dir.Delete(recursive: true);
        }
    }

    [Fact]
    public async Task IdenticalRewriteHitsByContentEditMisses()
    {
        var dir = NewTempDir();
        try
        {
            var cache = Path.Combine(dir.FullName, "cache.txt");
            var seed = Path.Combine(dir.FullName, "seed.txt");
            File.WriteAllText(cache, UsableBody("host"));
            using var log = new DecisiveLog(
                Path.Combine(dir.FullName, "wayout.log"));
            var parses = 0;
            var bootstrap = new ListBootstrap(cache, seed, log,
                _ => Task.FromResult<string?>(null),
                line => { parses++; return Parseable(line); });
            var first = await bootstrap.LoadAsync();
            var afterFirst = parses;
            // Same bytes, new mtime: content key serves the parse.
            File.WriteAllText(cache, UsableBody("host"));
            File.SetLastWriteTimeUtc(cache, DateTime.UtcNow.AddMinutes(5));
            var second = await bootstrap.LoadAsync();
            Assert.Equal(afterFirst, parses);
            Assert.Same(first.Lines, second.Lines);
            // Same length, different content, mtime forged back:
            // the content key refuses the stale parse.
            File.WriteAllText(cache, UsableBody("h0st"));
            File.SetLastWriteTimeUtc(cache, DateTime.UtcNow.AddMinutes(6));
            var third = await bootstrap.LoadAsync();
            Assert.True(parses > afterFirst);
            Assert.Contains("h0st0", third.Lines[0],
                StringComparison.Ordinal);
        }
        finally
        {
            dir.Delete(recursive: true);
        }
    }

    [Fact]
    public async Task RefreshReturnsLinesAndPrimesTheCache()
    {
        var dir = NewTempDir();
        try
        {
            var cache = Path.Combine(dir.FullName, "cache.txt");
            var seed = Path.Combine(dir.FullName, "seed.txt");
            File.WriteAllText(seed, UsableBody("seed"));
            using var log = new DecisiveLog(
                Path.Combine(dir.FullName, "wayout.log"));
            var parses = 0;
            var bootstrap = new ListBootstrap(cache, seed, log,
                _ => Task.FromResult<string?>(null),
                line => { parses++; return Parseable(line); });
            var seeded = await bootstrap.LoadAsync();
            Assert.Equal(ListSource.Seed, seeded.Source);
            // The tunnel road passes its own download to the one
            // shared instance and adopts the returned lines.
            var refreshed = await bootstrap.RefreshCacheLinesAsync(
                default,
                _ => Task.FromResult<string?>(UsableBody("fresh")));
            Assert.NotNull(refreshed);
            Assert.Contains("fresh0", refreshed![0],
                StringComparison.Ordinal);
            var afterRefresh = parses;
            var loaded = await bootstrap.LoadAsync();
            Assert.Equal(ListSource.FreshCache, loaded.Source);
            Assert.Same(refreshed, loaded.Lines);
            Assert.Equal(afterRefresh, parses);
        }
        finally
        {
            dir.Delete(recursive: true);
        }
    }
}
