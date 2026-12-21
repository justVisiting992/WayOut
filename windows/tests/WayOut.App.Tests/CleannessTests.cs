// SPDX-License-Identifier: AGPL-3.0-only
// Cleanness tests: Bettbox parser fixtures, strict IP literal
// gate, per-IP cache discipline (TTL, FIFO, corrupt backup, .bak
// recovery, batched atomic save) and fetch coalescing with failure
// sharing through the injected fetcher seam. No network: the live
// SOCKS fetch, its timeouts and the streaming cap are device and
// CI proof, not unit proof.
using WayOut.App;
using Xunit;

namespace WayOut.App.Tests;

public class CleannessTests
{
    private const string Ip = "203.0.113.7";

    private static CleannessResult Result(
        string ip = Ip, int score = 12, string level = "LOW") =>
        new(ip, score, level, "NL", false,
            new[] { new CleannessCheck("Datacenter", "datacenter", false) },
            "host.example", "AS12345", "Example ISP", "Example Org",
            "Netherlands", "North Holland", "Amsterdam");

    private sealed class TempDir : IDisposable
    {
        public readonly string Path = System.IO.Path.Combine(
            System.IO.Path.GetTempPath(),
            "wayout-cleanness-" + Guid.NewGuid().ToString("N"));

        public TempDir() => Directory.CreateDirectory(Path);

        public string CacheFile =>
            System.IO.Path.Combine(Path, "clean_cache.json");

        public void Dispose()
        {
            try { Directory.Delete(Path, recursive: true); }
            catch { /* temp litter is the OS problem */ }
        }
    }

    // ---- user agent and IP gate -----------------------------------

    [Fact]
    public void BrowserUserAgentIsBettboxDesktopChromeExact()
    {
        Assert.Equal(
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/143.0.0.0 Safari/537.36",
            Cleanness.BrowserUserAgent);
    }

    [Theory]
    [InlineData("203.0.113.7")]
    [InlineData("0.0.0.0")]
    [InlineData("255.255.255.255")]
    [InlineData("::1")]
    [InlineData("::")]
    [InlineData("2001:db8::1")]
    [InlineData("2001:0db8:0000:0000:0000:ff00:0042:8329")]
    [InlineData("fe80::a634:d9ff:fe07:c5a8")]
    [InlineData("::ffff:203.0.113.7")]
    [InlineData("64:ff9b::203.0.113.7")]
    [InlineData("FFFF::ABCD")]
    public void ValidIpLiteralsPass(string value) =>
        Assert.True(Cleanness.IsValidIpLiteral(value));

    [Theory]
    [InlineData(null)]
    [InlineData("")]
    [InlineData("example.com")]
    [InlineData("203.0.113")]
    [InlineData("203.0.113.7.1")]
    [InlineData("203.0.113.256")]
    [InlineData("203.0.113.-1")]
    [InlineData("203.0.113.+7")]
    [InlineData("0203.0.113.7")]
    [InlineData("203.00.113.7")]
    [InlineData("203.0.113.07")]
    [InlineData(" 203.0.113.7")]
    [InlineData("203.0.113.7 ")]
    [InlineData("203.0.113.7/24")]
    [InlineData("203.0.113.7:443")]
    [InlineData("0xcb.0.113.7")]
    [InlineData("203.0.113.7\n")]
    [InlineData("::ffff:0203.0.113.7")]
    [InlineData("::ffff:203.0.113.07")]
    [InlineData("::ffff:203.0.113.256")]
    [InlineData("::ffff:203.0.113")]
    [InlineData("::ffff:203.0.113.7.1")]
    [InlineData("1::2::3")]
    [InlineData(":::")]
    [InlineData(":")]
    [InlineData("12345::")]
    [InlineData("gggg::1")]
    [InlineData("fe80::1%eth0")]
    [InlineData("[2001:db8::1]")]
    [InlineData("2001:db8::1/64")]
    [InlineData("1:2:3:4:5:6:7:8:9")]
    [InlineData("1:2:3:4:5:6:7:")]
    public void InvalidIpLiteralsRefused(string? value) =>
        Assert.False(Cleanness.IsValidIpLiteral(value));

    [Fact]
    public async Task FetchRefusesBadIpAndBadPortWithoutFetching()
    {
        var calls = 0;
        var options = new CleannessFetchOptions
        {
            Fetcher = (_, _, _) =>
            {
                calls++;
                return Task.FromResult<CleannessResult?>(Result());
            },
        };
        Assert.Null(await Cleanness.FetchAsync(
            "example.com", 10808, options));
        Assert.Null(await Cleanness.FetchAsync(Ip, 0, options));
        Assert.Null(await Cleanness.FetchAsync(Ip, 65536, options));
        Assert.Equal(0, calls);
    }

    // ---- parser ----------------------------------------------------

    private const string Page = """
        <html><head><title>IP</title></head><body>
        <!-- Fraud Score: 99 -->
        <div class="panel_title">Low Risk</div>
        <p>Fraud Score: 12</p>
        <table>
        <th class="title">IP Information</th>
        <th>Hostname</th><td><b>host&amp;name.example</b></td>
        <th>ASN</th><td>12345</td>
        <th>ISP Name</th><td>Example ISP</td>
        <th>Organization Name</th><td>Example Org</td>
        <th>Country Code</th><td>nl</td>
        <th>Country Name</th><td>Netherlands</td>
        <th>State / Province</th><td>North Holland</td>
        <th>City</th><td>Amsterdam</td>
        <th class="title">Datacenter</th>
        <th>Datacenter</th><td>No</td>
        <th class="title">External Blacklists</th>
        <th>Spamhaus</th><td>No</td>
        <th class="title">Proxies</th>
        <th>Server</th><td>No</td>
        <th>VPN</th><td>No</td>
        <th class="title">Residential Proxy</th>
        <th>Residential Proxy</th><td>No</td>
        </table></body></html>
        """;

    [Fact]
    public void ParseReadsScoreChecksAndInfoFields()
    {
        var result = Cleanness.Parse(Ip, Page);
        Assert.NotNull(result);
        Assert.Equal(Ip, result!.Ip);
        Assert.Equal(12, result.FraudScore);
        Assert.Equal(88, result.Percent);
        Assert.Equal("LOW", result.Level);
        Assert.Equal("NL", result.CountryCode);
        Assert.True(result.HomeBroadband);
        Assert.Equal("host&name.example", result.Hostname);
        Assert.Equal("AS12345", result.Asn);
        Assert.Equal("Example ISP", result.Isp);
        Assert.Equal("Example Org", result.Organization);
        Assert.Equal("Netherlands", result.CountryName);
        Assert.Equal("North Holland", result.Region);
        Assert.Equal("Amsterdam", result.City);
        Assert.Contains(result.Checks, c =>
            c.Name == "Datacenter" && c.Group == "datacenter" &&
            c.Hit == false);
        Assert.Contains(result.Checks, c =>
            c.Name == "Spamhaus" && c.Group == "blacklist");
        Assert.Contains(result.Checks, c =>
            c.Name == "Server" && c.Group == "proxy");
        Assert.Contains(result.Checks, c =>
            c.Name == "Residential Proxy" && c.Group == "datacenter");
    }

    [Fact]
    public void ParseHomeBroadbandKeepsZeroAndOtherZeroBecomesOne()
    {
        var home = Cleanness.Parse(Ip, Page.Replace(
            "Fraud Score: 12", "Fraud Score: 0"));
        Assert.NotNull(home);
        Assert.True(home!.HomeBroadband);
        Assert.Equal(0, home.FraudScore);

        var hit = Cleanness.Parse(Ip, Page
            .Replace("Fraud Score: 12", "Fraud Score: 0")
            .Replace("<th>VPN</th><td>No</td>",
                "<th>VPN</th><td>Yes</td>"));
        Assert.NotNull(hit);
        Assert.False(hit!.HomeBroadband);
        Assert.Equal(1, hit.FraudScore);
    }

    [Fact]
    public void ParseServerHitImpliesDatacenter()
    {
        var result = Cleanness.Parse(Ip, Page
            .Replace("<th>Datacenter</th><td>No</td>",
                "<th>Datacenter</th><td>Unknown</td>")
            .Replace("<th>Server</th><td>No</td>",
                "<th>Server</th><td>Yes</td>"));
        Assert.NotNull(result);
        Assert.Contains(result!.Checks, c =>
            c.Name == "Datacenter" && c.Hit == true);
        Assert.False(result.HomeBroadband);
    }

    [Fact]
    public void ParseJsonScoreAndRiskWordWinOverBuckets()
    {
        var result = Cleanness.Parse(Ip,
            """{"score":"5","risk":"Very High Risk"}""");
        Assert.NotNull(result);
        Assert.Equal(5, result!.FraudScore);
        Assert.Equal("VERY_HIGH", result.Level);
        Assert.False(result.HomeBroadband);
    }

    [Theory]
    [InlineData(0, "LOW")]
    [InlineData(29, "LOW")]
    [InlineData(30, "MEDIUM")]
    [InlineData(59, "MEDIUM")]
    [InlineData(60, "HIGH")]
    [InlineData(89, "HIGH")]
    [InlineData(90, "VERY_HIGH")]
    [InlineData(150, "VERY_HIGH")]
    public void ParseLevelBucketsAndScoreClamp(int score, string level)
    {
        var result = Cleanness.Parse(Ip, $"Fraud Score: {score}");
        Assert.NotNull(result);
        Assert.Equal(Math.Min(score, 100) == 0 ? 1 : Math.Min(score, 100),
            result!.FraudScore);
        Assert.Equal(level, result.Level);
    }

    [Fact]
    public void ParseRefusesNoScoreBadIpEmptyAndOversize()
    {
        Assert.Null(Cleanness.Parse(Ip, "<html>no score here</html>"));
        Assert.Null(Cleanness.Parse("example.com", Page));
        Assert.Null(Cleanness.Parse(Ip, null));
        Assert.Null(Cleanness.Parse(Ip, ""));
        Assert.Null(Cleanness.Parse(Ip,
            "Fraud Score: 1" + new string('x', 4 * 1024 * 1024)));
    }

    [Fact]
    public void ParseUnclosedCommentOpenerLeavesRestAlone()
    {
        var result = Cleanness.Parse(Ip,
            "Fraud Score: 10 <!-- unclosed Fraud Score: 99");
        Assert.NotNull(result);
        Assert.Equal(10, result!.FraudScore);

        var flood = Cleanness.Parse(Ip,
            string.Concat(Enumerable.Repeat("<!--", 100_000)) +
            "Fraud Score: 10");
        Assert.NotNull(flood);
        Assert.Equal(10, flood!.FraudScore);
    }

    [Fact]
    public void ParseRefusesTableHeaderOpenerFlood()
    {
        var flood = "Fraud Score: 10" + string.Concat(
            Enumerable.Repeat("<th>a</th>", 5000));
        Assert.Null(Cleanness.Parse(Ip, flood));
    }

    [Fact]
    public void ScoreColorStopsAndMidpoints()
    {
        Assert.Equal(((byte)0x4C, (byte)0xAF, (byte)0x50),
            Cleanness.ScoreColor(0));
        Assert.Equal(((byte)0xC5, (byte)0x7F, (byte)0x0A),
            Cleanness.ScoreColor(50));
        Assert.Equal(((byte)0xF4, (byte)0x43, (byte)0x36),
            Cleanness.ScoreColor(100));
        Assert.Equal(Cleanness.ScoreColor(0),
            Cleanness.ScoreColor(-20));
        Assert.Equal(Cleanness.ScoreColor(100),
            Cleanness.ScoreColor(140));
    }

    // ---- cache -----------------------------------------------------

    [Fact]
    public void CachePersistsAcrossInstancesWithAllFields()
    {
        using var dir = new TempDir();
        var now = new DateTimeOffset(2026, 1, 1, 0, 0, 0, TimeSpan.Zero);
        var cache = new CleannessCache(dir.CacheFile, () => now);
        cache.Store(Result());
        cache.Flush();
        Assert.True(File.Exists(dir.CacheFile));
        Assert.False(File.Exists(dir.CacheFile + ".tmp"));

        var reopened = new CleannessCache(dir.CacheFile, () => now);
        Assert.True(reopened.TryGet(Ip, out var hit));
        Assert.Equal(12, hit!.FraudScore);
        Assert.Equal("NL", hit.CountryCode);
        Assert.Equal("host.example", hit.Hostname);
        Assert.Equal("AS12345", hit.Asn);
        Assert.Single(hit.Checks);
        Assert.Equal(false, hit.Checks[0].Hit);
    }

    [Fact]
    public void CacheExpiresAfterThirtyDaysAndOnFutureStamp()
    {
        using var dir = new TempDir();
        var now = new DateTimeOffset(2026, 1, 1, 0, 0, 0, TimeSpan.Zero);
        var cache = new CleannessCache(dir.CacheFile, () => now);
        cache.Store(Result());

        now = now.AddDays(30);
        Assert.True(cache.TryGet(Ip, out _));
        now = now.AddMilliseconds(1);
        Assert.False(cache.TryGet(Ip, out _));
        Assert.Equal(0, cache.Count);

        cache.Store(Result());
        now = now.AddMilliseconds(-1);
        Assert.False(cache.TryGet(Ip, out _));
    }

    [Fact]
    public void CacheFifoEvictsEldestAndRestoredIpMovesToNewest()
    {
        using var dir = new TempDir();
        var now = new DateTimeOffset(2026, 1, 1, 0, 0, 0, TimeSpan.Zero);
        var cache = new CleannessCache(dir.CacheFile, () => now);
        string Address(int i) =>
            $"10.{(i >> 16) & 255}.{(i >> 8) & 255}.{i & 255}";
        for (var i = 0; i < 1024; i++)
            cache.Store(Result(Address(i)));
        Assert.Equal(1024, cache.Count);

        // Re-storing the eldest makes it newest, so the next new
        // entry evicts the second eldest instead.
        cache.Store(Result(Address(0), score: 44));
        cache.Store(Result(Address(1024)));
        Assert.Equal(1024, cache.Count);
        Assert.True(cache.TryGet(Address(0), out var kept));
        Assert.Equal(44, kept!.FraudScore);
        Assert.False(cache.TryGet(Address(1), out _));
        Assert.True(cache.TryGet(Address(1024), out _));
    }

    [Fact]
    public void CacheSaveIsBatchedThenAtomicWithBackup()
    {
        using var dir = new TempDir();
        var now = new DateTimeOffset(2026, 1, 1, 0, 0, 0, TimeSpan.Zero);
        var cache = new CleannessCache(dir.CacheFile, () => now);
        cache.Store(Result("203.0.113.1"));
        var firstSave = File.ReadAllText(dir.CacheFile);
        Assert.Contains("203.0.113.1", firstSave);

        // Inside the batch interval the file is not rewritten.
        now = now.AddSeconds(5);
        cache.Store(Result("203.0.113.2"));
        Assert.Equal(firstSave, File.ReadAllText(dir.CacheFile));

        // Past the interval the next change rewrites, keeping the
        // previous good file as .bak and leaving no tmp behind.
        now = now.AddSeconds(31);
        cache.Store(Result("203.0.113.3"));
        var secondSave = File.ReadAllText(dir.CacheFile);
        Assert.Contains("203.0.113.2", secondSave);
        Assert.Contains("203.0.113.3", secondSave);
        Assert.Equal(firstSave,
            File.ReadAllText(dir.CacheFile + ".bak"));
        Assert.False(File.Exists(dir.CacheFile + ".tmp"));
    }

    [Fact]
    public void CacheCorruptMainIsBackedUpAndBackupRecovered()
    {
        using var dir = new TempDir();
        var now = new DateTimeOffset(2026, 1, 1, 0, 0, 0, TimeSpan.Zero);
        var cache = new CleannessCache(dir.CacheFile, () => now);
        cache.Store(Result("203.0.113.1"));
        now = now.AddSeconds(31);
        cache.Store(Result("203.0.113.2"));
        // Main now holds both, .bak holds only the first.
        File.WriteAllText(dir.CacheFile, "torn json {{{");

        var reopened = new CleannessCache(dir.CacheFile, () => now);
        Assert.True(reopened.TryGet("203.0.113.1", out _));
        Assert.False(reopened.TryGet("203.0.113.2", out _));
        var corrupt = dir.CacheFile + ".corrupt";
        Assert.True(File.Exists(corrupt));
        Assert.Equal("torn json {{{", File.ReadAllText(corrupt));

        // A later save replaces the corrupt main only after the
        // backup copy exists, and the .bak stays untouched.
        var bakBefore = File.ReadAllText(dir.CacheFile + ".bak");
        reopened.Store(Result("203.0.113.9"));
        reopened.Flush();
        Assert.Contains("203.0.113.9",
            File.ReadAllText(dir.CacheFile));
        Assert.Equal(bakBefore,
            File.ReadAllText(dir.CacheFile + ".bak"));
        Assert.Equal("torn json {{{", File.ReadAllText(corrupt));
    }

    [Fact]
    public void CachePartialCorruptionKeepsGoodEntriesAndBacksUp()
    {
        using var dir = new TempDir();
        var now = new DateTimeOffset(2026, 1, 1, 0, 0, 0, TimeSpan.Zero);
        var atMs = now.ToUnixTimeMilliseconds();
        File.WriteAllText(dir.CacheFile,
            "{\"203.0.113.1\":{\"score\":12,\"level\":\"LOW\"," +
            "\"country\":\"NL\",\"home\":false,\"at\":" + atMs +
            ",\"checks\":[]}," +
            "\"203.0.113.2\":{\"score\":12,\"level\":\"BOGUS\"," +
            "\"at\":" + atMs + ",\"checks\":[]}," +
            "\"not-an-ip\":{\"score\":1,\"level\":\"LOW\",\"at\":" +
            atMs + ",\"checks\":[]}}");

        var cache = new CleannessCache(dir.CacheFile, () => now);
        Assert.True(cache.TryGet("203.0.113.1", out var hit));
        Assert.Equal(12, hit!.FraudScore);
        Assert.False(cache.TryGet("203.0.113.2", out _));
        Assert.True(File.Exists(dir.CacheFile + ".corrupt"));
    }

    [Fact]
    public void CacheOversizedFileIsRefusedAndBackedUp()
    {
        using var dir = new TempDir();
        var now = new DateTimeOffset(2026, 1, 1, 0, 0, 0, TimeSpan.Zero);
        File.WriteAllText(dir.CacheFile,
            new string('x', 8 * 1024 * 1024 + 1));
        var cache = new CleannessCache(dir.CacheFile, () => now);
        Assert.False(cache.TryGet(Ip, out _));
        Assert.True(File.Exists(dir.CacheFile + ".corrupt"));
        cache.Store(Result());
        cache.Flush();
        Assert.Contains(Ip, File.ReadAllText(dir.CacheFile));
    }

    [Fact]
    public void CacheStoreNormalizesAndRefusesBadIp()
    {
        using var dir = new TempDir();
        var cache = new CleannessCache(dir.CacheFile);
        var stored = cache.Store(new CleannessResult(
            Ip, 250, "BOGUS", "nld", false,
            new[] { new CleannessCheck(new string('n', 600), "g", true) },
            "", null, null, null, null, null, null));
        Assert.Equal(100, stored.FraudScore);
        // A bogus level word derives from the clamped score bucket
        // instead of masquerading as low risk.
        Assert.Equal("VERY_HIGH", stored.Level);
        Assert.Null(stored.CountryCode);
        Assert.Null(stored.Hostname);
        Assert.Equal(512, stored.Checks[0].Name.Length);
        Assert.Throws<ArgumentException>(() =>
            cache.Store(Result("example.com")));
    }

    // ---- fetch road --------------------------------------------------

    [Fact]
    public async Task FetchIsCacheFirstAndForceKeepsCachedOnFailure()
    {
        using var dir = new TempDir();
        var now = new DateTimeOffset(2026, 1, 1, 0, 0, 0, TimeSpan.Zero);
        var cache = new CleannessCache(dir.CacheFile, () => now);
        cache.Store(Result(score: 12));
        now = now.AddSeconds(5);

        var calls = 0;
        CleannessFetchOptions Options(bool force) => new()
        {
            Cache = cache,
            ForceRefresh = force,
            Fetcher = (_, _, _) =>
            {
                calls++;
                return Task.FromResult<CleannessResult?>(null);
            },
        };

        var hit = await Cleanness.FetchAsync(Ip, 10808, Options(false));
        Assert.Equal(12, hit!.FraudScore);
        Assert.Equal(0, calls);

        var kept = await Cleanness.FetchAsync(Ip, 10808, Options(true));
        Assert.Equal(12, kept!.FraudScore);
        Assert.Equal(1, calls);
        // The failure was not cached over the good score.
        Assert.True(cache.TryGet(Ip, out var still));
        Assert.Equal(12, still!.FraudScore);
    }

    [Fact]
    public async Task FetchFailureIsNotCachedAndLaterCallerRetries()
    {
        using var dir = new TempDir();
        var now = new DateTimeOffset(2026, 1, 1, 0, 0, 0, TimeSpan.Zero);
        var cache = new CleannessCache(dir.CacheFile, () => now);
        var calls = 0;
        var options = new CleannessFetchOptions
        {
            Cache = cache,
            Fetcher = (_, _, _) =>
            {
                calls++;
                return Task.FromResult<CleannessResult?>(
                    calls == 1 ? null : Result(score: 33));
            },
        };

        Assert.Null(await Cleanness.FetchAsync(Ip, 10808, options));
        Assert.False(cache.TryGet(Ip, out _));

        now = now.AddMilliseconds(1);
        var retried = await Cleanness.FetchAsync(Ip, 10808, options);
        Assert.Equal(33, retried!.FraudScore);
        Assert.Equal(2, calls);
        Assert.True(cache.TryGet(Ip, out _));
    }

    [Fact]
    public async Task FetchCoalescesConcurrentCallersOntoOneFetch()
    {
        using var dir = new TempDir();
        var now = new DateTimeOffset(2026, 1, 1, 0, 0, 0, TimeSpan.Zero);
        var cache = new CleannessCache(dir.CacheFile, () => now);
        var calls = 0;
        var release = new TaskCompletionSource<CleannessResult?>();
        var options = new CleannessFetchOptions
        {
            Cache = cache,
            Fetcher = (_, _, _) =>
            {
                calls++;
                return release.Task;
            },
        };

        var first = Cleanness.FetchAsync(Ip, 10808, options);
        var second = Cleanness.FetchAsync(Ip, 10808, options);
        Assert.Equal(1, calls);
        release.SetResult(Result(score: 21));
        Assert.Equal(21, (await first)!.FraudScore);
        Assert.Equal(21, (await second)!.FraudScore);
        Assert.Equal(1, calls);
    }

    [Fact]
    public async Task FetchWaitersShareFailureInsteadOfRetrying()
    {
        using var dir = new TempDir();
        var now = new DateTimeOffset(2026, 1, 1, 0, 0, 0, TimeSpan.Zero);
        var cache = new CleannessCache(dir.CacheFile, () => now);
        cache.Store(Result(score: 12));
        now = now.AddSeconds(5);
        var calls = 0;
        var release = new TaskCompletionSource<CleannessResult?>();
        var options = new CleannessFetchOptions
        {
            Cache = cache,
            ForceRefresh = true,
            Fetcher = (_, _, _) =>
            {
                calls++;
                return release.Task;
            },
        };

        var first = Cleanness.FetchAsync(Ip, 10808, options);
        var second = Cleanness.FetchAsync(Ip, 10808, options);
        Assert.Equal(1, calls);
        release.SetResult(null);
        // Both keep the cached score; the waiter does not scrape
        // again behind the failure it waited on.
        Assert.Equal(12, (await first)!.FraudScore);
        Assert.Equal(12, (await second)!.FraudScore);
        Assert.Equal(1, calls);
    }

    [Fact]
    public async Task FetchRejectsResultForWrongIp()
    {
        using var dir = new TempDir();
        var cache = new CleannessCache(dir.CacheFile);
        var options = new CleannessFetchOptions
        {
            Cache = cache,
            Fetcher = (_, _, _) => Task.FromResult<CleannessResult?>(
                Result("198.51.100.9")),
        };
        Assert.Null(await Cleanness.FetchAsync(Ip, 10808, options));
        Assert.False(cache.TryGet(Ip, out _));
        Assert.False(cache.TryGet("198.51.100.9", out _));
    }

    [Fact]
    public async Task FetchByInjectedPathSharesOneCache()
    {
        using var dir = new TempDir();
        var calls = 0;
        var options = new CleannessFetchOptions
        {
            CacheFilePath = dir.CacheFile,
            Fetcher = (_, _, _) =>
            {
                calls++;
                return Task.FromResult<CleannessResult?>(Result());
            },
        };
        Assert.NotNull(await Cleanness.FetchAsync(Ip, 10808, options));
        Assert.NotNull(await Cleanness.FetchAsync(Ip, 10808, options));
        Assert.Equal(1, calls);
        Assert.True(File.Exists(dir.CacheFile));
    }
}
