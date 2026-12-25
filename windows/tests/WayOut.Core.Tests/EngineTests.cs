// SPDX-License-Identifier: AGPL-3.0-only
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
            """{"protocol":"vless","settings":{"address":"example.com","port":443,"id":"00000000-0000-4000-8000-000000000001","encryption":"none"}}""")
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
        // ServingTun alone still carries the secondary on the
        // fixed supervisor port; the spawn shape is the moved
        // one ApplyTun builds, and the validator refuses the
        // fixed port in a TUN config so the helper core can
        // never capture Aether upstream.
        Assert.Throws<ChainConfigException>(
            () => ChainConfig.ValidateBuiltShape(bound));
        var moved = bound.Replace(
            $"\"port\": {EngineConstants.SecondaryPort}",
            "\"port\": 10999");
        Assert.Equal(credentials, ChainConfig.ValidateBuiltShape(moved));
        // Stripping the bind makes the TUN shape unbuildable again.
        var unbound = moved.Replace("\"interface\": \"Ethernet\"", "\"interface\": \"xray_tun\"");
        Assert.Throws<ChainConfigException>(() => ChainConfig.ValidateBuiltShape(unbound));
    }

    [Fact]
    public void TunInboundAndDirectRuleValuesAreExact()
    {
        var credentials = SecondaryCredentials.New();
        var bound = ChainConfig.ServingTun(
            Candidate(), 10808, credentials, physicalInterface: "Ethernet",
            enableIPv6Address: false, ipv6DisabledByOs: false,
            hasGlobalIPv6Address: false);
        var moved = bound.Replace(
            $"\"port\": {EngineConstants.SecondaryPort}",
            "\"port\": 10999");
        Assert.Equal(credentials, ChainConfig.ValidateBuiltShape(moved));

        // PattN SampleTunInbound traffic fields, exact: the dns
        // pair pointing the OS resolver into the TUN and
        // autoOutboundsInterface auto binding the helper core's
        // outbounds to the physical road. MTU is PattN's fresh
        // 1280, not the sample's 9000.
        Assert.Contains("\"MTU\": 1280", moved);
        Assert.Contains("\"8.8.8.8\"", moved);
        Assert.Contains("\"8.8.4.4\"", moved);
        Assert.Contains("\"autoOutboundsInterface\": \"auto\"", moved);

        // The elevated TUN shape refuses a renamed adapter, a
        // dropped WFP leak block, a widened route table, a
        // swapped adapter DNS resolver and a named outbound
        // interface in place of PattN auto.
        foreach (var tampered in new[]
                 {
                     moved.Replace("\"name\": \"xray_tun\"",
                         "\"name\": \"other_tun\""),
                     moved.Replace("\"misconfigtun\"", "\"other\""),
                     moved.Replace("\"MTU\": 1280", "\"MTU\": 9000"),
                     moved.Replace("\"8.8.8.8\"", "\"1.1.1.1\""),
                     moved.Replace(
                         "\"autoOutboundsInterface\": \"auto\"",
                         "\"autoOutboundsInterface\": \"Ethernet\""),
                 })
        {
            Assert.Throws<ChainConfigException>(
                () => ChainConfig.ValidateBuiltShape(tampered));
        }

        // A direct rule naming every address is a built shape
        // only as the user's literally entered manual bypass
        // entry: the option-blind shape audit accepts the
        // re-parsing value, and RoutingRules.ValidateRules
        // refuses it when the manual list does not hold it
        // (pinned in EngineParityWiringTests).
        var config = JsonNode.Parse(ChainConfig.Serving(
            Candidate(), 10808, credentials))!.AsObject();
        config["outbounds"]!.AsArray().Add(
            RoutingRules.DirectOutbound(new RoutingOptions(
                [EngineConstants.LocalInboundTag],
                Preset: RoutingPresetMode.Off)));
        config["routing"]!["rules"]!.AsArray().Insert(1, new JsonObject
        {
            ["type"] = "field",
            ["ip"] = new JsonArray { "0.0.0.0/0" },
            ["inboundTag"] = new JsonArray
            {
                EngineConstants.LocalInboundTag,
            },
            ["outboundTag"] = RoutingRules.DirectTag,
        });
        Assert.Equal(credentials,
            ChainConfig.ValidateBuiltShape(config.ToJsonString()));
    }

    [Fact]
    public async Task CountryHookDrainIsBounded()
    {
        var never = new TaskCompletionSource<bool>();
        await CheckedFirstSelection.DrainHookAsync(
            never.Task, TimeSpan.FromMilliseconds(20));
        Assert.False(never.Task.IsCompleted);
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
    public void GhostEscapeSpawnShapeAndSelectedDialOutcome()
    {
        // Normal connect: balanced session road.
        var normal = AetherArguments.Build(new EntryAttempt(
            AetherCarrier.H2, "chatgpt.com", "firefox"));
        Assert.Contains("balanced", normal);
        Assert.Contains("--quick-reconnect", normal);
        Assert.DoesNotContain("--no-quick-reconnect", normal);

        // Ghost escape lead: verified, no remembered ring.
        var escapeAttempt = new EntryAttempt(
            AetherCarrier.H2, "chatgpt.com", "firefox",
            ScanRoad: true, VerifiedScan: true);
        var escape = AetherArguments.Build(escapeAttempt);
        Assert.Contains("verified", escape);
        Assert.Contains("--no-quick-reconnect", escape);
        AetherArguments.RequireBuiltShape(escape, escapeAttempt);
        Assert.True(AetherArguments.TryParseBuiltShape(
            escape, out var parsed));
        Assert.Equal(escapeAttempt, parsed);

        // Deep pass caller clears VerifiedScan: balanced,
        // still no ring. Pinned peer keeps session shape.
        var deep = AetherArguments.Build(escapeAttempt with
        {
            VerifiedScan = false,
        });
        Assert.Contains("balanced", deep);
        Assert.Contains("--no-quick-reconnect", deep);
        var pinned = AetherArguments.Build(escapeAttempt with
        {
            Peer = "162.159.199.1:443",
        });
        Assert.Contains("balanced", pinned);
        Assert.Contains("--quick-reconnect", pinned);

        // Selected dial corpse: 10 s, lead pass only,
        // never before connecting, never after TLS.
        var dialing = AetherEvidence.Empty with
        {
            SelectedDialStartedAt =
                DateTimeOffset.UtcNow - TimeSpan.FromSeconds(11),
        };
        Assert.True(dialing.SelectedDialExpired(pass: 0));
        Assert.False(dialing.SelectedDialExpired(pass: 1));
        Assert.False(AetherEvidence.Empty.SelectedDialExpired(0));
        Assert.False((dialing with { TlsEstablished = true })
            .SelectedDialExpired(0));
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
    public void RedactionCoversHttpsPathTokens()
    {
        // Subscription token as a bare path segment, after a
        // credential word, and tokenish without a keyword.
        foreach (var text in new[]
        {
            "fetch https://example.com/sub/abc123tokenvalue99 failed",
            "fetch https://example.com/token/shortsecret failed",
            "fetch https://example.com/a/b2c3d4e5f6g7h8 failed",
            "fetch https://example.com/x#token=fragmentsecret failed",
        })
        {
            var redacted = DecisiveLog.Redact(text);
            Assert.DoesNotContain("secret", redacted,
                StringComparison.Ordinal);
            Assert.DoesNotContain("abc123tokenvalue99", redacted,
                StringComparison.Ordinal);
            Assert.DoesNotContain("b2c3d4e5f6g7h8", redacted,
                StringComparison.Ordinal);
            Assert.Contains("example.com", redacted,
                StringComparison.Ordinal);
        }
        // Ordinary https paths survive: file names, version
        // segments and plain words are not tokens.
        Assert.Equal(
            "get https://example.com/releases/latest/download/geosite.dat ok",
            DecisiveLog.Redact(
                "get https://example.com/releases/latest/download/geosite.dat ok"));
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
            // Pre-existing oversized file rotates down at the
            // next flush (stat rides the flush, never a line).
            File.WriteAllText(path, string.Concat(
                Enumerable.Repeat("old line of text here\n", 60_000)));
            log.Info("test", "fresh incident line");
            log.Dispose();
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
                cache, seed, log, _ => Task.FromResult<string?>(null),
                TestParseable);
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

    // The injected real-parser double: only the exact usable-list
    // shape counts, scheme-shaped garbage never does.
    private static bool TestParseable(string line) =>
        line.StartsWith("vless://host", StringComparison.Ordinal)
        && line.EndsWith(".example.com:443", StringComparison.Ordinal);

    private static string UsableBody() => string.Join('\n',
        Enumerable.Range(0, 1000)
            .Select(i => $"vless://host{i}.example.com:443"));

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
            }, TestParseable);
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
                _ => Task.FromException<string?>(new TaskCanceledException()),
                TestParseable);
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
            }, TestParseable);
            await Assert.ThrowsAnyAsync<OperationCanceledException>(
                () => loadBootstrap.LoadAsync(loadCts.Token));
            using var refreshCts = new CancellationTokenSource();
            var refreshBootstrap = new ListBootstrap(cache, seed, log, token =>
            {
                refreshCts.Cancel();
                return Task.FromException<string?>(
                    new OperationCanceledException(token));
            }, TestParseable);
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
            }, TestParseable);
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
                _ => Task.FromResult<string?>(body), TestParseable);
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
    public async Task GarbageSchemeLinesFailTheParseFloor()
    {
        var dir = NewTempDir();
        try
        {
            var cache = Path.Combine(dir.FullName, "cache.txt");
            var seed = Path.Combine(dir.FullName, "seed.txt");
            // 1000 scheme-shaped garbage lines in the cache and in
            // the download: the parser floor rejects both, so the
            // garbage cache cannot block the download and the
            // garbage download cannot pose as the list.
            var garbage = string.Join('\n',
                Enumerable.Range(0, 1000).Select(i => $"vless://garbage{i}"));
            File.WriteAllText(cache, garbage);
            using var log = new DecisiveLog(Path.Combine(dir.FullName, "wayout.log"));
            var bootstrap = new ListBootstrap(cache, seed, log,
                _ => Task.FromResult<string?>(garbage), TestParseable);
            var result = await bootstrap.LoadAsync();
            Assert.Equal(ListSource.None, result.Source);
            // Duplicates never inflate the floor either: 1000
            // copies of one parseable line are one config.
            var dupes = string.Join('\n',
                Enumerable.Repeat("vless://host1.example.com:443", 1000));
            var dupeBootstrap = new ListBootstrap(cache, seed, log,
                _ => Task.FromResult<string?>(dupes), TestParseable);
            Assert.Equal(ListSource.None,
                (await dupeBootstrap.LoadAsync()).Source);
        }
        finally
        {
            dir.Delete(recursive: true);
        }
    }

    [Fact]
    public async Task StaleCacheZeroProvedRecoversDownloadThenSeed()
    {
        var dir = NewTempDir();
        try
        {
            var cache = Path.Combine(dir.FullName, "cache.txt");
            var seed = Path.Combine(dir.FullName, "seed.txt");
            WriteUsableList(cache);
            WriteUsableList(seed);
            using var log = new DecisiveLog(Path.Combine(dir.FullName, "wayout.log"));
            // Download lands usable: it serves and replaces cache.
            var downloadBootstrap = new ListBootstrap(cache, seed, log,
                _ => Task.FromResult<string?>(UsableBody()), TestParseable);
            var recovered = await downloadBootstrap.RecoverAsync(
                ListSource.StaleCache, zeroProved: true,
                solePick: false, alreadyRecovered: false);
            Assert.Equal(ListSource.Download, recovered!.Source);
            Assert.Equal(1000, recovered.Lines.Count);
            // Download fails: the seed behind it serves instead,
            // and is never written into the cache file.
            File.Delete(cache);
            var seedBootstrap = new ListBootstrap(cache, seed, log,
                _ => Task.FromResult<string?>(null), TestParseable);
            var seedRecovered = await seedBootstrap.RecoverAsync(
                ListSource.StaleCache, zeroProved: true,
                solePick: false, alreadyRecovered: false);
            Assert.Equal(ListSource.Seed, seedRecovered!.Source);
            Assert.True(seedRecovered.RefreshInBackground);
            Assert.False(File.Exists(cache));
        }
        finally
        {
            dir.Delete(recursive: true);
        }
    }

    [Fact]
    public async Task SeedZeroProvedRecoversByDownloadOnly()
    {
        var dir = NewTempDir();
        try
        {
            var cache = Path.Combine(dir.FullName, "cache.txt");
            var seed = Path.Combine(dir.FullName, "seed.txt");
            WriteUsableList(seed);
            using var log = new DecisiveLog(Path.Combine(dir.FullName, "wayout.log"));
            // Dead seed, download lands: the fresh list serves.
            var bootstrap = new ListBootstrap(cache, seed, log,
                _ => Task.FromResult<string?>(UsableBody()), TestParseable);
            var recovered = await bootstrap.RecoverAsync(
                ListSource.Seed, zeroProved: true,
                solePick: false, alreadyRecovered: false);
            Assert.Equal(ListSource.Download, recovered!.Source);
            // Dead seed, download fails: serving the same seed
            // again is not recovery, so nothing new is returned.
            var deadBootstrap = new ListBootstrap(cache, seed, log,
                _ => Task.FromResult<string?>(null), TestParseable);
            Assert.Null(await deadBootstrap.RecoverAsync(
                ListSource.Seed, zeroProved: true,
                solePick: false, alreadyRecovered: false));
        }
        finally
        {
            dir.Delete(recursive: true);
        }
    }

    [Fact]
    public async Task RecoveryRefusesFreshSoleAlreadyAndUnproved()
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
                return Task.FromResult<string?>(UsableBody());
            }, TestParseable);
            Assert.Null(await bootstrap.RecoverAsync(
                ListSource.FreshCache, true, false, false));
            Assert.Null(await bootstrap.RecoverAsync(
                ListSource.Download, true, false, false));
            Assert.Null(await bootstrap.RecoverAsync(
                ListSource.StaleCache, true, solePick: true, false));
            Assert.Null(await bootstrap.RecoverAsync(
                ListSource.StaleCache, true, false, alreadyRecovered: true));
            Assert.Null(await bootstrap.RecoverAsync(
                ListSource.StaleCache, zeroProved: false, false, false));
            // No refusal road even attempted the download.
            Assert.Equal(0, downloads);
        }
        finally
        {
            dir.Delete(recursive: true);
        }
    }

    [Fact]
    public void ChainFailureClassifiesByLayer()
    {
        // Only Xray reads candidate outbounds, so only its layer
        // can be poison; entry layers discard nobody, preflight
        // and job are systemic.
        Assert.Equal(ChainFailureClass.CandidatePoison,
            CheckedFirstSelection.ClassifyChainFailure("xray"));
        Assert.Equal(ChainFailureClass.EntryOrCore,
            CheckedFirstSelection.ClassifyChainFailure("aether"));
        Assert.Equal(ChainFailureClass.EntryOrCore,
            CheckedFirstSelection.ClassifyChainFailure("secondary"));
        Assert.Equal(ChainFailureClass.Systemic,
            CheckedFirstSelection.ClassifyChainFailure("preflight"));
        Assert.Equal(ChainFailureClass.Systemic,
            CheckedFirstSelection.ClassifyChainFailure("job"));
        // The core naming a removed feature migrated to flat
        // settings is systemic on first rejection, never
        // candidate poison to bisect.
        Assert.Equal(ChainFailureClass.Systemic,
            CheckedFirstSelection.ClassifyChainFailure("xray",
                "The feature VLESS outbound settings.vnext has " +
                "been removed and migrated to flat settings"));
        Assert.Equal(ChainFailureClass.Systemic,
            CheckedFirstSelection.ClassifyChainFailure(
                "systemic-config", "anything"));
    }

    [Fact]
    public async Task IdenticalShapeFailureWholeBatchIsSystemic()
    {
        var dir = NewTempDir();
        try
        {
            using var log = new DecisiveLog(Path.Combine(dir.FullName, "wayout.log"));
            using var supervisor = new ChainSupervisor(
                new EngineFolders(dir.FullName, dir.FullName), log);
            var selection = new CheckedFirstSelection(supervisor, log);
            // Legacy nested settings on every candidate: one
            // builder fault, systemic verdict, nobody poison.
            ExitCandidate Legacy(string id) => new(id,
                JsonNode.Parse(
                    "{\"protocol\":\"vless\",\"settings\":" +
                    "{\"vnext\":[{\"address\":\"example.com\"}]}}")
                as JsonObject ?? throw new InvalidOperationException());
            var ex = await Assert.ThrowsAsync<ChainStartException>(
                () => selection.SelectAndServeAsync(
                    new[] { Legacy("a"), Legacy("b") }, 10808,
                    new EntryAttempt(AetherCarrier.H2, "chatgpt.com", "firefox"),
                    new SelectionOptions(TimeSpan.FromSeconds(1))));
            Assert.Equal("systemic-config", ex.Layer);
            Assert.Contains("flat settings required", ex.Message);
        }
        finally
        {
            dir.Delete(recursive: true);
        }
    }

    [Fact]
    public async Task PoisonShapeCandidatesIsolateBeforeAnyCoreStarts()
    {
        var dir = NewTempDir();
        try
        {
            using var log = new DecisiveLog(Path.Combine(dir.FullName, "wayout.log"));
            using var supervisor = new ChainSupervisor(
                new EngineFolders(dir.FullName, dir.FullName), log);
            var selection = new CheckedFirstSelection(supervisor, log);
            // A freedom outbound is a direct-egress poison shape:
            // refused per candidate, no core ever starts, and the
            // verdict names the poison instead of failing the batch.
            var poison = new ExitCandidate("poison-1",
                JsonNode.Parse("""{"protocol":"freedom"}""") as JsonObject
                ?? throw new InvalidOperationException());
            var result = await selection.SelectAndServeAsync(
                new[] { poison }, 10808,
                new EntryAttempt(AetherCarrier.H2, "chatgpt.com", "firefox"),
                new SelectionOptions(TimeSpan.FromSeconds(1)));
            Assert.Null(result.Serving);
            Assert.Equal(new[] { "poison-1" }, result.Poison);
            Assert.Equal(0, result.Tested);
            Assert.False(result.ChainStarted);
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
            """{"protocol":"vless","settings":{"address":"example.com","port":443,"id":"00000000-0000-4000-8000-000000000001","encryption":"none"}}""")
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
