// M6 engine hardening tests: pure shapes and loopback only, no cores.
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json.Nodes;
using WayOut.Engine;
using Xunit;

namespace WayOut.Core.Tests;

public class EngineTests
{
    private static ExitCandidate Candidate(string id = "cand-1") => new(
        id,
        JsonNode.Parse(
            """{"protocol":"vless","settings":{"vnext":[{"address":"example.com","port":443}]}}""")
            as JsonObject ?? throw new InvalidOperationException());

    [Fact]
    public void SecondaryIsAuthenticatedAndShapeValidates()
    {
        var credentials = SecondaryCredentials.New();
        var config = ChainConfig.Serving(Candidate(), 10808, credentials);
        Assert.Contains("\"auth\": \"password\"", config);
        Assert.DoesNotContain("\"auth\": \"noauth\",\n            \"udp\": true,\n            \"accounts\"", config);
        var parsed = ChainConfig.ValidateBuiltShape(config);
        Assert.Equal(credentials, parsed);
        // A noauth secondary is the old fail-open road: refused.
        var open = config.Replace("\"auth\": \"password\"", "\"auth\": \"noauth\"");
        Assert.Throws<ChainConfigException>(() => ChainConfig.ValidateBuiltShape(open));
        // A direct rule from the local inbound to freedom is refused.
        var direct = config.Replace(
            "\"outboundTag\": \"exit-out\"", "\"outboundTag\": \"exit-node\"");
        Assert.Throws<ChainConfigException>(() => ChainConfig.ValidateBuiltShape(direct));
    }

    [Fact]
    public void TunRefusesWithoutPhysicalInterface()
    {
        var credentials = SecondaryCredentials.New();
        Assert.Throws<ChainConfigException>(() => ChainConfig.ServingTun(
            Candidate(), 10808, credentials, physicalInterface: null,
            enableIPv6Address: false, ipv6DisabledByOs: false, hasGlobalIPv6Address: false));
        Assert.Throws<ChainConfigException>(() => ChainConfig.ServingTun(
            Candidate(), 10808, credentials, physicalInterface: TunInbound.AdapterName,
            enableIPv6Address: false, ipv6DisabledByOs: false, hasGlobalIPv6Address: false));
        var bound = ChainConfig.ServingTun(
            Candidate(), 10808, credentials, physicalInterface: "Ethernet",
            enableIPv6Address: false, ipv6DisabledByOs: false, hasGlobalIPv6Address: false);
        Assert.Contains("\"interface\": \"Ethernet\"", bound);
        Assert.Equal(credentials, ChainConfig.ValidateBuiltShape(bound));
        // Stripping the bind makes the TUN shape unbuildable again.
        var unbound = bound.Replace("\"interface\": \"Ethernet\"", "\"interface\": \"xray_tun\"");
        Assert.Throws<ChainConfigException>(() => ChainConfig.ValidateBuiltShape(unbound));
    }

    [Fact]
    public void CallerUpstreamIsStrippedAndBuiltShapeRequired()
    {
        var attempt = new EntryAttempt(AetherCarrier.H3, "www.chess.com", "firefox");
        var built = AetherArguments.Build(attempt);
        AetherArguments.RequireBuiltShape(built, attempt);
        var credentials = SecondaryCredentials.New();
        var poisoned = built.Concat(["--upstream", "socks5://203.0.113.9:1080"]).ToList();
        var through = AetherArguments.ThroughSecondary(poisoned, credentials);
        Assert.DoesNotContain(through, arg => arg.Contains("203.0.113.9"));
        Assert.Equal(1, through.Count(arg => arg == AetherArguments.Upstream));
        Assert.Contains(through, arg =>
            arg.StartsWith("socks5://wayout-secondary:", StringComparison.Ordinal)
            && arg.EndsWith("@127.0.0.1:10822", StringComparison.Ordinal));
        // Raw caller arguments are not the built shape.
        Assert.Throws<ArgumentException>(
            () => AetherArguments.RequireBuiltShape(poisoned, attempt));
        Assert.Throws<ArgumentException>(() => AetherArguments.RequireBuiltShape(
            ["--bind", "0.0.0.0:10819"], attempt));
        Assert.IsNotType<string[]>(built);
        Assert.IsNotType<string[]>(AetherFingerprint.All);
    }

    [Fact]
    public void RedactionCoversHy2BareCredentialsTokensAndControls()
    {
        var cases = new[]
        {
            "dial hy2://secretpass@example.com:443?insecure=1 failed",
            "core said password=hunter2secret shortId: ab12cd34 token: toksecret99",
            "Authorization: Bearer abcdefgh12345678",
            """{"shortId":"sidsecret","password":"jsonsecret","access_token":"toksecret"}""",
            "https://example.com/sub?token=querysecret&x=1",
            "line one\r\nforged [incident] layer=fake\u0007bell",
        };
        foreach (var text in cases)
        {
            var redacted = DecisiveLog.Redact(text);
            // Ordinal, always: xUnit's default substring comparison is
            // culture sensitive, and culture collation treats control
            // characters like bell as ignorable, so searching for one
            // matches at position 0 of any string (CI run 225 failed
            // exactly that way on a correctly redacted line).
            Assert.DoesNotContain("secret", redacted, StringComparison.Ordinal);
            Assert.DoesNotContain("hunter2", redacted, StringComparison.Ordinal);
            Assert.DoesNotContain("ab12cd34", redacted, StringComparison.Ordinal);
            Assert.DoesNotContain("\r", redacted, StringComparison.Ordinal);
            Assert.DoesNotContain("\n", redacted, StringComparison.Ordinal);
            Assert.DoesNotContain("\u0007", redacted, StringComparison.Ordinal);
        }
    }

    [Fact]
    public void LogHardCapHoldsForHugeLinesAndOversizedFiles()
    {
        var dir = Directory.CreateDirectory(
            Path.Combine(Path.GetTempPath(), Guid.NewGuid().ToString("N")));
        try
        {
            var path = Path.Combine(dir.FullName, "wayout.log");
            using var log = new DecisiveLog(path);
            log.Info("test", new string('a', 600 * 1024));
            Assert.True(new FileInfo(path).Length <= EngineConstants.LogCapBytes);
            // Pre-existing oversized file rotates down on next write.
            File.WriteAllText(path, string.Concat(
                Enumerable.Repeat("old line of text here\n", 60_000)));
            log.Info("test", "fresh incident line");
            Assert.True(new FileInfo(path).Length <= EngineConstants.LogCapBytes);
            Assert.Contains("fresh incident line", File.ReadAllText(path));
        }
        finally
        {
            dir.Delete(recursive: true);
        }
    }

    [Fact]
    public async Task FutureCacheIsStaleInBootstrapToo()
    {
        var dir = Directory.CreateDirectory(
            Path.Combine(Path.GetTempPath(), Guid.NewGuid().ToString("N")));
        try
        {
            var cache = Path.Combine(dir.FullName, "cache.txt");
            var seed = Path.Combine(dir.FullName, "seed.txt");
            File.WriteAllLines(cache,
                Enumerable.Range(0, 1000).Select(i => $"vless://host{i}.example.com:443"));
            using var log = new DecisiveLog(Path.Combine(dir.FullName, "wayout.log"));
            var bootstrap = new ListBootstrap(
                cache, seed, log, _ => Task.FromResult<string?>(null));
            File.SetLastWriteTimeUtc(cache, DateTime.UtcNow.AddHours(1));
            var future = await bootstrap.LoadAsync();
            Assert.Equal(ListSource.StaleCache, future.Source);
            Assert.True(future.RefreshInBackground);
            File.SetLastWriteTimeUtc(cache, DateTime.UtcNow.AddHours(-1));
            var fresh = await bootstrap.LoadAsync();
            Assert.Equal(ListSource.FreshCache, fresh.Source);
            Assert.IsNotType<string[]>(fresh.Lines);
            Assert.IsNotType<List<string>>(fresh.Lines);
        }
        finally
        {
            dir.Delete(recursive: true);
        }
    }

    private static DirectoryInfo NewTempDir() => Directory.CreateDirectory(
        Path.Combine(Path.GetTempPath(), Guid.NewGuid().ToString("N")));

    private static void WriteUsableList(string path) => File.WriteAllLines(path,
        Enumerable.Range(0, 1000).Select(i => $"vless://host{i}.example.com:443"));

    [Fact]
    public async Task SeedFirstServesSeedWithoutDownloading()
    {
        var dir = NewTempDir();
        try
        {
            var cache = Path.Combine(dir.FullName, "cache.txt");
            var seed = Path.Combine(dir.FullName, "seed.txt");
            WriteUsableList(seed);
            using var log = new DecisiveLog(Path.Combine(dir.FullName, "wayout.log"));
            var downloads = 0;
            var bootstrap = new ListBootstrap(cache, seed, log, _ =>
            {
                downloads++;
                // The download deadline firing on a filtered road:
                // TaskCanceledException while no caller cancelled.
                return Task.FromException<string?>(new TaskCanceledException());
            });
            var result = await bootstrap.LoadAsync();
            Assert.Equal(ListSource.Seed, result.Source);
            Assert.True(result.RefreshInBackground);
            Assert.Contains("seed", result.Detail, StringComparison.Ordinal);
            Assert.Equal(1000, result.Lines.Count);
            // Seed-first: the download runs only as the background
            // refresh, never before the connect is served.
            Assert.Equal(0, downloads);
            Assert.False(File.Exists(cache));
            // That refresh timing out is a plain false, not a user
            // cancellation, and seed still never lands in the cache.
            Assert.False(await bootstrap.RefreshCacheAsync());
            Assert.Equal(1, downloads);
            Assert.False(File.Exists(cache));
        }
        finally
        {
            dir.Delete(recursive: true);
        }
    }

    [Fact]
    public async Task DownloadTimeoutWithoutSeedIsNotUserCancel()
    {
        var dir = NewTempDir();
        try
        {
            var cache = Path.Combine(dir.FullName, "cache.txt");
            var seed = Path.Combine(dir.FullName, "seed.txt");
            using var log = new DecisiveLog(Path.Combine(dir.FullName, "wayout.log"));
            var bootstrap = new ListBootstrap(cache, seed, log,
                _ => Task.FromException<string?>(new TaskCanceledException()));
            // No cache, no seed, deadline throws, caller never
            // cancelled: an honest no-list result, not an exception
            // Connect would narrate as the user disconnecting.
            var result = await bootstrap.LoadAsync(CancellationToken.None);
            Assert.Equal(ListSource.None, result.Source);
            Assert.Empty(result.Lines);
            Assert.False(result.RefreshInBackground);
        }
        finally
        {
            dir.Delete(recursive: true);
        }
    }

    [Fact]
    public async Task CallerCancellationStillPropagates()
    {
        var dir = NewTempDir();
        try
        {
            var cache = Path.Combine(dir.FullName, "cache.txt");
            var seed = Path.Combine(dir.FullName, "seed.txt");
            using var log = new DecisiveLog(Path.Combine(dir.FullName, "wayout.log"));
            // Cancelled mid-download: the caller's token is the one
            // that fired, so both roads must propagate it.
            using var loadCts = new CancellationTokenSource();
            var loadBootstrap = new ListBootstrap(cache, seed, log, token =>
            {
                loadCts.Cancel();
                return Task.FromException<string?>(
                    new OperationCanceledException(token));
            });
            await Assert.ThrowsAnyAsync<OperationCanceledException>(
                () => loadBootstrap.LoadAsync(loadCts.Token));
            using var refreshCts = new CancellationTokenSource();
            var refreshBootstrap = new ListBootstrap(cache, seed, log, token =>
            {
                refreshCts.Cancel();
                return Task.FromException<string?>(
                    new OperationCanceledException(token));
            });
            await Assert.ThrowsAnyAsync<OperationCanceledException>(
                () => refreshBootstrap.RefreshCacheAsync(refreshCts.Token));
            // Already cancelled before a seed-first load: no list is
            // served to a user who already disconnected.
            WriteUsableList(seed);
            var downloads = 0;
            var seedBootstrap = new ListBootstrap(cache, seed, log, _ =>
            {
                downloads++;
                return Task.FromResult<string?>(null);
            });
            using var cancelled = new CancellationTokenSource();
            cancelled.Cancel();
            await Assert.ThrowsAnyAsync<OperationCanceledException>(
                () => seedBootstrap.LoadAsync(cancelled.Token));
            Assert.Equal(0, downloads);
        }
        finally
        {
            dir.Delete(recursive: true);
        }
    }

    [Fact]
    public async Task DownloadStillServesWhenNoSeed()
    {
        var dir = NewTempDir();
        try
        {
            var cache = Path.Combine(dir.FullName, "cache.txt");
            var seed = Path.Combine(dir.FullName, "seed.txt");
            using var log = new DecisiveLog(Path.Combine(dir.FullName, "wayout.log"));
            var body = string.Join('\n',
                Enumerable.Range(0, 1000)
                    .Select(i => $"vless://host{i}.example.com:443"));
            var bootstrap = new ListBootstrap(cache, seed, log,
                _ => Task.FromResult<string?>(body));
            var result = await bootstrap.LoadAsync();
            Assert.Equal(ListSource.Download, result.Source);
            Assert.False(result.RefreshInBackground);
            Assert.Equal(1000, result.Lines.Count);
            Assert.True(File.Exists(cache));
        }
        finally
        {
            dir.Delete(recursive: true);
        }
    }

    [Fact]
    public void VerifyCoreRejectsTextAndTruncatedFiles()
    {
        var dir = Directory.CreateDirectory(
            Path.Combine(Path.GetTempPath(), Guid.NewGuid().ToString("N")));
        try
        {
            var fake = Path.Combine(dir.FullName, "aether.exe");
            File.WriteAllText(fake, new string('x', 8192));
            Assert.False(EngineFolders.VerifyCore(fake));
            Assert.False(EngineFolders.VerifyCore(Path.Combine(dir.FullName, "missing.exe")));
        }
        finally
        {
            dir.Delete(recursive: true);
        }
    }

    [Fact]
    public async Task Socks204SurvivesPartialStatusLine()
    {
        var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        var port = ((IPEndPoint)listener.LocalEndpoint).Port;
        var server = Task.Run(async () =>
        {
            using var client = await listener.AcceptTcpClientAsync();
            var stream = client.GetStream();
            var greeting = await ReadExact(stream, 3);
            Assert.Equal(new byte[] { 5, 1, 0 }, greeting);
            await stream.WriteAsync(new byte[] { 5, 0 });
            var head = await ReadExact(stream, 5);
            await ReadExact(stream, head[4] + 2);
            await stream.WriteAsync(new byte[] { 5, 0, 0, 1, 127, 0, 0, 1, 0, 80 });
            var request = new List<byte>();
            var buffer = new byte[256];
            while (!Encoding.ASCII.GetString(request.ToArray())
                       .Contains("\r\n\r\n", StringComparison.Ordinal))
            {
                var read = await stream.ReadAsync(buffer);
                if (read == 0)
                {
                    break;
                }
                request.AddRange(buffer.AsSpan(0, read).ToArray());
            }
            await stream.WriteAsync(Encoding.ASCII.GetBytes("HTTP/1.1 20"));
            await stream.FlushAsync();
            await Task.Delay(50);
            await stream.WriteAsync(Encoding.ASCII.GetBytes("4 No Content\r\n\r\n"));
        });
        try
        {
            var ok = await CheckedFirstSelection.Socks204ProbeAsync(
                port, TimeSpan.FromSeconds(5));
            Assert.True(ok);
            await server;
        }
        finally
        {
            listener.Stop();
        }

        static async Task<byte[]> ReadExact(NetworkStream stream, int count)
        {
            var buffer = new byte[count];
            var offset = 0;
            while (offset < count)
            {
                var read = await stream.ReadAsync(buffer.AsMemory(offset, count - offset));
                Assert.True(read > 0);
                offset += read;
            }
            return buffer;
        }
    }
}

public class EgressBindTests
{
    private static ExitCandidate Candidate(string id = "cand-1") => new(
        id,
        JsonNode.Parse(
            """{"protocol":"vless","settings":{"vnext":[{"address":"example.com","port":443}]}}""")
            as JsonObject ?? throw new InvalidOperationException());

    [Fact]
    public void SupervisorServingAndTestBindEgressBeforeTun()
    {
        var credentials = SecondaryCredentials.New();
        // The supervisor config is the one whose exit-node carries
        // Aether egress while TUN is up; it must bind physical.
        var serving = ChainConfig.Serving(
            Candidate(), 10808, credentials, egressInterface: "Wi-Fi");
        Assert.Contains("\"interface\": \"Wi-Fi\"", serving);
        Assert.Equal(credentials, ChainConfig.ValidateBuiltShape(serving));
        var batch = ChainConfig.TestBatch(
            [Candidate()], [21001], credentials, egressInterface: "Wi-Fi");
        Assert.Contains("\"interface\": \"Wi-Fi\"", batch);
        Assert.Equal(credentials, ChainConfig.ValidateBuiltShape(batch));
        // Binding to the TUN adapter itself is refused everywhere.
        Assert.Throws<ChainConfigException>(() => ChainConfig.Serving(
            Candidate(), 10808, credentials,
            egressInterface: TunInbound.AdapterName));
        var looping = serving.Replace(
            "\"interface\": \"Wi-Fi\"", "\"interface\": \"xray_tun\"");
        Assert.Throws<ChainConfigException>(
            () => ChainConfig.ValidateBuiltShape(looping));
    }

    [Fact]
    public void TestBatchPortsMustBeDistinctAndOffFixedPorts()
    {
        var credentials = SecondaryCredentials.New();
        Assert.Throws<ChainConfigException>(() => ChainConfig.TestBatch(
            [Candidate("a"), Candidate("b")], [21001, 21001], credentials));
        Assert.Throws<ChainConfigException>(() => ChainConfig.TestBatch(
            [Candidate()], [EngineConstants.SecondaryPort], credentials));
        Assert.Throws<ChainConfigException>(() => ChainConfig.TestBatch(
            [Candidate()], [EngineConstants.AetherListenPort], credentials));
        var ports = CheckedFirstSelection.PickDistinctLoopbackPorts(15, 10808);
        Assert.Equal(15, ports.Distinct().Count());
        Assert.DoesNotContain(10808, ports);
        Assert.DoesNotContain(EngineConstants.SecondaryPort, ports);
        Assert.DoesNotContain(EngineConstants.AetherListenPort, ports);
    }
}
