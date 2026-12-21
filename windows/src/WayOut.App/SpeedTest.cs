// SPDX-License-Identifier: AGPL-3.0-only
// Bettbox-adapted speed test, copied from Android SpeedTest.kt:
// Apple default, Cloudflare and Speedtest provider roads, Light
// 12 MiB down and 6 MiB up by default (Iran data-frugal),
// explicit 20/50/100/500 MiB down with half up, exact caps
// reserved before bytes move, four download streams and two
// upload streams staggered by 300ms, download grace 800ms,
// upload counted only on server acknowledgement, stable speed
// after the ramp, loaded latency probe beside the load, and
// the Iran adaptive stop for Light. Traffic rides the local
// SOCKS inbound through the chain, never direct. Provider data
// is untrusted: HTTPS only, redirects bounded, Ookla hosts
// must be bare public hostnames, private literals refused in
// every spelling a resolver might reinterpret. Named Windows
// adaptation: HttpClient over the SOCKS proxy replaces the
// Android raw socket road; the prepare, measure, cap and
// reporting shapes are the Android ones.
using System.Buffers;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Http;
using System.Text;
using System.Text.Json;

namespace WayOut.App;

public enum SpeedProvider { Apple, Cloudflare, Speedtest }

public sealed record SpeedSize(
    string Name, long DownBytes, long UpBytes, bool Explicit = false)
{
    public static readonly SpeedSize Light =
        new("Light", 12L * 1024 * 1024, 6L * 1024 * 1024);
    public static readonly SpeedSize[] All =
    {
        Light,
        new("20 MB", 20L * 1024 * 1024, 10L * 1024 * 1024, true),
        new("50 MB", 50L * 1024 * 1024, 25L * 1024 * 1024, true),
        new("100 MB", 100L * 1024 * 1024, 50L * 1024 * 1024, true),
        new("500 MB", 500L * 1024 * 1024, 250L * 1024 * 1024, true),
    };
}

public enum SpeedPhase
{
    Idle, Connecting, Latency, Download, Upload, Done, Failed,
}

public sealed record SpeedProgress(
    SpeedPhase Phase, double Bps, double Fraction,
    double LatencyMs = 0, double JitterMs = 0,
    double DownBps = 0, double UpBps = 0,
    string ServerCountry = "", string ServerCity = "",
    string ServerColo = "", string ServerSponsor = "",
    string Error = "");

public sealed record SpeedResult(
    double DownBps, double UpBps, long DelayMs, long JitterMs);

public sealed class SpeedTestRunner
{
    private const int DownloadStreams = 4;
    private const int UploadStreams = 2;
    private const int StreamStaggerMs = 300;
    private const int DownloadGraceMs = 800;
    private const long UploadBlobBytes = 64L * 1024;
    private const long DownloadEnoughBytes = 4L * 1024 * 1024;
    private const long UploadEnoughBytes = 1_572_864;
    private const long EnoughMeasuredMs = 2_000;
    private const long EnoughLateMs = 4_000;
    private const long EnoughLateBytes = 1L * 1024 * 1024;
    private const int LatencyCount = 12;
    private const int RequestTimeoutMs = 8_000;
    private const int SampleIntervalMs = 100;
    private const int LoadedIntervalMs = 1_000;
    private const double RampUp = 0.3;
    private const long TransferBytes = 4_000_000;
    private const long DurationMs = 8_000;
    private const long SizeDurationMs = 600_000;
    private const string AppleConfigUrl =
        "https://mensura.cdn-apple.com/api/v1/gm/config";
    private const string CloudflareHost = "https://speed.cloudflare.com";
    private const string SpeedtestServersUrl =
        "https://www.speedtest.net/api/js/servers?engine=js&limit=10&https_functional=true";

    private readonly int _socksPort;
    public SpeedTestRunner(int socksPort) => _socksPort = socksPort;

    public static string ProviderLabel(SpeedProvider provider) =>
        provider switch
        {
            SpeedProvider.Cloudflare => "Cloudflare",
            SpeedProvider.Speedtest => "Speedtest",
            _ => "Apple",
        };

    private sealed class Blocked : IOException
    {
        public Blocked() : base("speed test blocked") { }
    }

    private sealed class BudgetReached : IOException
    {
        public BudgetReached() : base("data cap reached") { }
    }

    private sealed record Target(
        string LatencyUrl, string DownloadUrl, string UploadUrl,
        string Country = "", string City = "", string Colo = "",
        string Sponsor = "");

    private HttpClient Client() => new(new HttpClientHandler
    {
        Proxy = new WebProxy($"socks5://127.0.0.1:{_socksPort}"),
        UseProxy = true,
        AllowAutoRedirect = false,
        AutomaticDecompression = DecompressionMethods.None,
    })
    { Timeout = Timeout.InfiniteTimeSpan };

    public async Task<SpeedResult> RunAsync(
        SpeedSize size, SpeedProvider provider,
        IProgress<SpeedProgress> progress,
        CancellationToken ct = default,
        Func<bool>? isConnected = null)
    {
        using var client = Client();
        var state = new SpeedProgress(SpeedPhase.Connecting, 0, 0);
        void Push(SpeedProgress next)
        {
            state = next;
            progress.Report(next);
        }
        void CheckAlive()
        {
            ct.ThrowIfCancellationRequested();
            if (isConnected is not null && !isConnected())
                throw new OperationCanceledException(ct);
        }
        try
        {
            Push(state);
            var prepareDeadline = DateTime.UtcNow.AddMilliseconds(
                RequestTimeoutMs * 2);
            var target = await PrepareAsync(
                client, provider, prepareDeadline, ct)
                .ConfigureAwait(false);
            CheckAlive();
            state = state with
            {
                ServerCountry = target.Country,
                ServerCity = target.City,
                ServerColo = target.Colo,
                ServerSponsor = target.Sponsor,
            };
            Push(state with { Phase = SpeedPhase.Latency, Fraction = 0 });
            var samples = await MeasureLatencyAsync(
                client, target, sample =>
                {
                    var (latency, jitter) = LatencyStats(sample);
                    Push(state with
                    {
                        Phase = SpeedPhase.Latency,
                        Fraction = (double)sample.Count / LatencyCount,
                        LatencyMs = latency,
                        JitterMs = jitter,
                    });
                }, ct).ConfigureAwait(false);
            CheckAlive();
            if (samples.Count == 0) throw new Blocked();
            var (delay, jitterMs) = LatencyStats(samples);
            state = state with { LatencyMs = delay, JitterMs = jitterMs };
            Push(state with
            {
                Phase = SpeedPhase.Download, Bps = 0, Fraction = 0,
            });
            var down = await MeasureLoadAsync(
                client, size, provider, target, upload: false,
                (bps, fraction) => Push(state with
                {
                    Phase = SpeedPhase.Download,
                    Bps = bps,
                    Fraction = fraction,
                    DownBps = bps,
                }), CheckAlive, ct).ConfigureAwait(false);
            CheckAlive();
            if (down <= 0) throw new Blocked();
            state = state with { DownBps = down };
            Push(state with
            {
                Phase = SpeedPhase.Upload, Bps = 0, Fraction = 0,
            });
            var up = await MeasureLoadAsync(
                client, size, provider, target, upload: true,
                (bps, fraction) => Push(state with
                {
                    Phase = SpeedPhase.Upload,
                    Bps = bps,
                    Fraction = fraction,
                    UpBps = bps,
                }), CheckAlive, ct).ConfigureAwait(false);
            CheckAlive();
            if (up <= 0) throw new Blocked();
            state = state with { UpBps = up };
            Push(state with
            {
                Phase = SpeedPhase.Done, Bps = 0, Fraction = 1,
            });
            return new SpeedResult(
                down, up, (long)Math.Round(delay),
                (long)Math.Round(jitterMs));
        }
        catch (OperationCanceledException) { throw; }
        catch (Exception ex)
        {
            Push(state with
            {
                Phase = SpeedPhase.Failed,
                Bps = 0,
                Error = ex is Blocked
                    ? "Test server refused the test."
                    : "Speed test failed. Check the connection and try again.",
            });
            throw;
        }
    }

    private async Task<Target> PrepareAsync(
        HttpClient client, SpeedProvider provider,
        DateTime deadline, CancellationToken ct) => provider switch
    {
        SpeedProvider.Cloudflare => await PrepareCloudflareAsync(
            client, deadline, ct).ConfigureAwait(false),
        SpeedProvider.Speedtest => await PrepareSpeedtestAsync(
            client, deadline, ct).ConfigureAwait(false),
        _ => await PrepareAppleAsync(client, deadline, ct)
            .ConfigureAwait(false),
    };

    private static int PrepareRemainingMs(DateTime deadline)
    {
        var remaining = (int)(deadline - DateTime.UtcNow)
            .TotalMilliseconds;
        if (remaining <= 0) throw new Blocked();
        return Math.Min(remaining, RequestTimeoutMs);
    }

    private async Task<Target> PrepareAppleAsync(
        HttpClient client, DateTime deadline, CancellationToken ct)
    {
        var (status, body) = await FetchTextAsync(
            client, AppleConfigUrl, 64 * 1024, deadline, ct)
            .ConfigureAwait(false);
        try
        {
            using var doc = JsonDocument.Parse(body);
            var root = doc.RootElement;
            if (!root.TryGetProperty("urls", out var urls))
                throw new Blocked();
            var large = JsonString(urls, "large_https_download_url");
            var upload = JsonString(urls, "https_upload_url");
            if (status != 200 || large.Length == 0 || upload.Length == 0)
                throw new Blocked();
            var small = JsonString(urls, "small_https_download_url");
            var endpoint = JsonString(root, "test_endpoint");
            var (country, colo) = ParseAppleEndpoint(endpoint);
            return new Target(
                small.Length > 0 ? small : large, large, upload,
                Country: country, Colo: colo);
        }
        catch (JsonException) { throw new Blocked(); }
    }

    private async Task<Target> PrepareCloudflareAsync(
        HttpClient client, DateTime deadline, CancellationToken ct)
    {
        var (status, body) = await FetchTextAsync(
            client, CloudflareHost + "/cdn-cgi/trace", 4096,
            deadline, ct).ConfigureAwait(false);
        var trace = ParseTrace(body);
        if (status != 200 || !trace.TryGetValue("ip", out var ip) ||
            ip.Length == 0)
            throw new Blocked();
        return new Target(
            CloudflareHost + "/__down?bytes=0",
            CloudflareHost + "/__down?bytes=" + TransferBytes,
            CloudflareHost + "/__up",
            Colo: trace.GetValueOrDefault("colo", "")
                .ToUpperInvariant());
    }

    private async Task<Target> PrepareSpeedtestAsync(
        HttpClient client, DateTime deadline, CancellationToken ct)
    {
        try
        {
            return await PrepareSpeedtestOnceAsync(
                client, deadline, ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException) { throw; }
        catch
        {
            return await PrepareSpeedtestOnceAsync(
                client, deadline, ct).ConfigureAwait(false);
        }
    }

    private async Task<Target> PrepareSpeedtestOnceAsync(
        HttpClient client, DateTime deadline, CancellationToken ct)
    {
        var (status, body) = await FetchTextAsync(
            client, SpeedtestServersUrl, 256 * 1024, deadline, ct)
            .ConfigureAwait(false);
        var hosts = new List<(string Host, string Cc, string Name,
            string Sponsor)>();
        try
        {
            using var doc = JsonDocument.Parse(body);
            if (status != 200 ||
                doc.RootElement.ValueKind != JsonValueKind.Array ||
                doc.RootElement.GetArrayLength() == 0)
                throw new Blocked();
            var count = Math.Min(doc.RootElement.GetArrayLength(), 10);
            for (var i = 0; i < count; i++)
            {
                var server = doc.RootElement[i];
                if (server.ValueKind != JsonValueKind.Object) continue;
                var host = JsonString(server, "host");
                if (!IsValidProviderHost(host)) continue;
                hosts.Add((host,
                    JsonString(server, "cc").ToUpperInvariant(),
                    JsonString(server, "name"),
                    JsonString(server, "sponsor")));
            }
        }
        catch (JsonException) { throw new Blocked(); }
        if (hosts.Count == 0) throw new Blocked();
        var pickDeadline = DateTime.UtcNow.AddMilliseconds(
            Math.Min(RequestTimeoutMs,
                Math.Max(1, (deadline - DateTime.UtcNow)
                    .TotalMilliseconds)));
        var picks = hosts.Select(async server =>
        {
            try
            {
                var remaining = (int)(pickDeadline - DateTime.UtcNow)
                    .TotalMilliseconds;
                if (remaining <= 0) return -1.0;
                var (rtt, code) = await LatencyOnceAsync(
                    client, $"https://{server.Host}/latency.txt",
                    remaining, ct).ConfigureAwait(false);
                return code == 200 ? Math.Max(rtt, 0.001) : -1.0;
            }
            catch { return -1.0; }
        }).ToArray();
        var latencies = await Task.WhenAll(picks).ConfigureAwait(false);
        var best = -1;
        for (var i = 0; i < hosts.Count; i++)
            if (latencies[i] > 0 &&
                (best < 0 || latencies[i] < latencies[best]))
                best = i;
        if (best < 0) throw new Blocked();
        var picked = hosts[best];
        var baseUrl = $"https://{picked.Host}";
        return new Target(
            baseUrl + "/latency.txt",
            baseUrl + "/download?size=" + TransferBytes,
            baseUrl + "/upload",
            Country: picked.Cc, City: picked.Name,
            Sponsor: picked.Sponsor);
    }

    private static string JsonString(JsonElement element, string name) =>
        element.TryGetProperty(name, out var value) &&
        value.ValueKind == JsonValueKind.String
            ? value.GetString() ?? "" : "";

    private static (string Country, string Colo) ParseAppleEndpoint(
        string host)
    {
        var label = host.Split('-')[0];
        if (label.Length < 5 ||
            label.Take(5).Any(c => c is < 'a' or > 'z'))
            return ("", "");
        return (label[..2].ToUpperInvariant(),
            label[2..5].ToUpperInvariant());
    }

    private static Dictionary<string, string> ParseTrace(string body)
    {
        var result = new Dictionary<string, string>();
        foreach (var raw in body.Split('\n'))
        {
            var line = raw.Trim();
            var cut = line.IndexOf('=');
            if (cut > 0) result[line[..cut]] = line[(cut + 1)..];
        }
        return result;
    }

    private async Task<(int Status, string Body)> FetchTextAsync(
        HttpClient client, string url, int limit,
        DateTime deadline, CancellationToken ct)
    {
        var current = url;
        for (var hops = 0; ; hops++)
        {
            using var timeout = CancellationTokenSource
                .CreateLinkedTokenSource(ct);
            timeout.CancelAfter(PrepareRemainingMs(deadline));
            using var request = Request(HttpMethod.Get, current);
            using var response = await client.SendAsync(
                request, HttpCompletionOption.ResponseHeadersRead,
                timeout.Token).ConfigureAwait(false);
            var status = (int)response.StatusCode;
            if (status is 301 or 302 or 303 or 307 or 308 &&
                response.Headers.Location is { } location)
            {
                if (hops >= 5) throw new Blocked();
                var next = new Uri(new Uri(current), location);
                if (next.Scheme != Uri.UriSchemeHttps ||
                    !IsValidProviderHost(next.Host) ||
                    IsPrivateProviderHost(next.Host))
                    throw new Blocked();
                current = next.ToString();
                continue;
            }
            var bytes = await ReadLimitedAsync(
                response, limit, timeout.Token).ConfigureAwait(false);
            return (status, Encoding.UTF8.GetString(bytes));
        }
    }

    private static HttpRequestMessage Request(
        HttpMethod method, string url)
    {
        if (!Uri.TryCreate(url, UriKind.Absolute, out var uri) ||
            uri.Scheme != Uri.UriSchemeHttps ||
            uri.UserInfo.Length > 0 || uri.Fragment.Length > 0 ||
            uri.Port is < 1 or > 65535 ||
            !IsValidProviderHost(uri.Host) ||
            IsPrivateProviderHost(uri.Host))
            throw new Blocked();
        var request = new HttpRequestMessage(method, uri);
        request.Headers.TryAddWithoutValidation("User-Agent", "WayOut");
        request.Headers.TryAddWithoutValidation("Accept", "*/*");
        request.Headers.TryAddWithoutValidation(
            "Accept-Encoding", "identity");
        return request;
    }

    private static async Task<byte[]> ReadLimitedAsync(
        HttpResponseMessage response, int limit, CancellationToken ct)
    {
        await using var stream = await response.Content
            .ReadAsStreamAsync(ct).ConfigureAwait(false);
        using var memory = new MemoryStream();
        var buffer = ArrayPool<byte>.Shared.Rent(16 * 1024);
        try
        {
            while (true)
            {
                var read = await stream.ReadAsync(
                    buffer.AsMemory(0, Math.Min(16 * 1024,
                        limit + 1 - (int)memory.Length)), ct)
                    .ConfigureAwait(false);
                if (read == 0) break;
                memory.Write(buffer, 0, read);
                if (memory.Length > limit) throw new Blocked();
            }
            return memory.ToArray();
        }
        finally { ArrayPool<byte>.Shared.Return(buffer); }
    }

    private async Task<List<double>> MeasureLatencyAsync(
        HttpClient client, Target target,
        Action<List<double>> onSample, CancellationToken ct)
    {
        var samples = new List<double>(LatencyCount);
        for (var i = 0; i < LatencyCount; i++)
        {
            if (ct.IsCancellationRequested) break;
            try
            {
                var (rtt, code) = await LatencyOnceAsync(
                    client, target.LatencyUrl, RequestTimeoutMs, ct)
                    .ConfigureAwait(false);
                if (code != 200) throw new Blocked();
                samples.Add(rtt);
            }
            catch (OperationCanceledException) { throw; }
            catch { /* reopen on the next sample, Android shape */ }
            onSample(samples);
        }
        return samples;
    }

    private async Task<(double Rtt, int Code)> LatencyOnceAsync(
        HttpClient client, string url, int timeoutMs,
        CancellationToken ct)
    {
        using var timeout = CancellationTokenSource
            .CreateLinkedTokenSource(ct);
        timeout.CancelAfter(Math.Clamp(timeoutMs, 1, RequestTimeoutMs));
        var started = Stopwatch.GetTimestamp();
        using var request = Request(HttpMethod.Get, url);
        using var response = await client.SendAsync(
            request, HttpCompletionOption.ResponseHeadersRead,
            timeout.Token).ConfigureAwait(false);
        var elapsed = Stopwatch.GetElapsedTime(started)
            .TotalMilliseconds;
        var serverTiming = 0.0;
        if (response.Headers.TryGetValues(
                "Server-Timing", out var values))
            serverTiming = ParseServerTiming(string.Join(",", values));
        var rtt = elapsed - serverTiming;
        if (rtt <= 0) rtt = elapsed;
        await DrainLimitedAsync(response, 256 * 1024, timeout.Token)
            .ConfigureAwait(false);
        return (rtt, (int)response.StatusCode);
    }

    private static double ParseServerTiming(string header)
    {
        foreach (var part in header.Split(';', ','))
        {
            var trimmed = part.Trim();
            var cut = trimmed.IndexOf('=');
            if (cut > 0 && trimmed[..cut] == "dur" &&
                double.TryParse(trimmed[(cut + 1)..],
                    System.Globalization.NumberStyles.Float,
                    System.Globalization.CultureInfo.InvariantCulture,
                    out var dur))
                return Math.Clamp(dur, 0, RequestTimeoutMs);
        }
        return 0;
    }

    private static async Task DrainLimitedAsync(
        HttpResponseMessage response, int limit, CancellationToken ct)
    {
        await using var stream = await response.Content
            .ReadAsStreamAsync(ct).ConfigureAwait(false);
        var buffer = ArrayPool<byte>.Shared.Rent(16 * 1024);
        try
        {
            var total = 0;
            while (total <= limit)
            {
                var read = await stream.ReadAsync(
                    buffer.AsMemory(0, Math.Min(16 * 1024,
                        limit + 1 - total)), ct).ConfigureAwait(false);
                if (read == 0) return;
                total += read;
            }
        }
        finally { ArrayPool<byte>.Shared.Return(buffer); }
    }

    private sealed class PhaseCounter
    {
        private readonly long _graceDoneTimestamp;
        private long _measured;
        private long _actual;
        public long CapBytes { get; }

        public PhaseCounter(long graceMs, long capBytes)
        {
            CapBytes = capBytes;
            _graceDoneTimestamp = Stopwatch.GetTimestamp() +
                (long)(graceMs * Stopwatch.Frequency / 1000.0);
        }

        public long Claim(long max)
        {
            while (true)
            {
                var current = Volatile.Read(ref _actual);
                var remaining = CapBytes - current;
                if (remaining <= 0) return 0;
                var taken = Math.Min(max, remaining);
                if (Interlocked.CompareExchange(
                        ref _actual, current + taken, current) == current)
                    return taken;
            }
        }

        public void Release(long delta)
        {
            if (delta > 0) Interlocked.Add(ref _actual, -delta);
        }

        public void AddMeasured(long delta)
        {
            if (delta <= 0 ||
                Stopwatch.GetTimestamp() < _graceDoneTimestamp)
                return;
            Interlocked.Add(ref _measured, delta);
        }

        public long Measured => Volatile.Read(ref _measured);
        public long Actual => Volatile.Read(ref _actual);
        public bool CapReached => Actual >= CapBytes;
    }

    private async Task<double> MeasureLoadAsync(
        HttpClient client, SpeedSize size, SpeedProvider provider,
        Target target, bool upload,
        Action<double, double> onSample, Action checkAlive,
        CancellationToken ct)
    {
        var graceMs = upload ? 0 : DownloadGraceMs;
        var streamCount = upload ? UploadStreams : DownloadStreams;
        var phaseUrl = upload ? target.UploadUrl : target.DownloadUrl;
        var counter = new PhaseCounter(
            graceMs, upload ? size.UpBytes : size.DownBytes);
        var failures = 0;
        var durationMs = size.Explicit ? SizeDurationMs : DurationMs;
        using var phaseCts = CancellationTokenSource
            .CreateLinkedTokenSource(ct);
        var deadline = DateTime.UtcNow.AddMilliseconds(durationMs);
        var phaseStart = Stopwatch.GetTimestamp();
        var graceDone = phaseStart +
            (long)(graceMs * Stopwatch.Frequency / 1000.0);

        async Task Worker(int streamIndex)
        {
            if (streamIndex > 0)
            {
                try
                {
                    await Task.Delay(
                        StreamStaggerMs * streamIndex, phaseCts.Token)
                        .ConfigureAwait(false);
                }
                catch { return; }
            }
            while (!phaseCts.IsCancellationRequested &&
                   DateTime.UtcNow < deadline)
            {
                try
                {
                    var actualBefore = counter.Actual;
                    if (upload)
                        await UploadWorkerAsync(
                            client, provider, size, phaseUrl, counter,
                            phaseCts.Token).ConfigureAwait(false);
                    else
                        await DownloadWorkerAsync(
                            client, phaseUrl, counter, phaseCts.Token)
                            .ConfigureAwait(false);
                    // Zero-byte success is a failure shape: count
                    // it and back off instead of spinning to the
                    // phase deadline.
                    if (!upload && counter.Actual <= actualBefore &&
                        !counter.CapReached)
                    {
                        if (Interlocked.Increment(ref failures) >
                            streamCount * 3)
                            break;
                        await Task.Delay(200, phaseCts.Token)
                            .ConfigureAwait(false);
                    }
                }
                catch (BudgetReached) { break; }
                catch (OperationCanceledException) { break; }
                catch
                {
                    if (counter.CapReached ||
                        phaseCts.IsCancellationRequested ||
                        DateTime.UtcNow >= deadline)
                        break;
                    if (Interlocked.Increment(ref failures) >
                        streamCount * 3)
                        break;
                    try
                    {
                        await Task.Delay(200, phaseCts.Token)
                            .ConfigureAwait(false);
                    }
                    catch { break; }
                }
            }
        }

        async Task Probe()
        {
            while (!phaseCts.IsCancellationRequested &&
                   DateTime.UtcNow < deadline)
            {
                try
                {
                    await Task.Delay(LoadedIntervalMs, phaseCts.Token)
                        .ConfigureAwait(false);
                    await LatencyOnceAsync(
                        client, target.LatencyUrl, RequestTimeoutMs,
                        phaseCts.Token).ConfigureAwait(false);
                }
                catch { /* probe never fails the phase */ }
            }
        }

        var workers = Enumerable.Range(0, streamCount)
            .Select(Worker).ToArray();
        var probe = Probe();
        var samples = new List<(long AtMs, long Bytes)> { (0, 0) };
        try
        {
            while (!ct.IsCancellationRequested &&
                   DateTime.UtcNow < deadline)
            {
                await Task.Delay(SampleIntervalMs, ct)
                    .ConfigureAwait(false);
                var now = Stopwatch.GetTimestamp();
                var atMs = (long)Stopwatch.GetElapsedTime(
                    graceDone, now).TotalMilliseconds;
                if (atMs >= 0) samples.Add((atMs, counter.Measured));
                var bps = atMs < 0 ? 0
                    : upload && atMs > 0
                        ? counter.Measured * 8.0 / (atMs / 1000.0)
                        : WindowSpeed(samples, 1000);
                var fraction = size.Explicit
                    ? Math.Clamp(
                        (double)counter.Actual / counter.CapBytes, 0, 1)
                    : Math.Clamp(
                        Stopwatch.GetElapsedTime(phaseStart, now)
                            .TotalMilliseconds / DurationMs, 0, 1);
                onSample(bps, fraction);
                checkAlive();
                // Every worker dead ends the phase now, explicit
                // sizes included: the 600s size deadline is a
                // cap for a slow live transfer, never a hang
                // after the last stream gave up.
                if (AllWorkersDone(workers)) break;
                var enoughBytes = upload
                    ? UploadEnoughBytes : DownloadEnoughBytes;
                if (counter.CapReached ||
                    (!size.Explicit &&
                     ((atMs >= EnoughMeasuredMs &&
                       counter.Measured >= enoughBytes) ||
                      (atMs >= EnoughLateMs &&
                       counter.Measured >= EnoughLateBytes))))
                    break;
            }
        }
        finally
        {
            phaseCts.Cancel();
            samples.Add((Math.Max(0, (long)Stopwatch.GetElapsedTime(
                graceDone).TotalMilliseconds), counter.Measured));
            try
            {
                await Task.WhenAll(workers.Append(probe))
                    .WaitAsync(TimeSpan.FromSeconds(2))
                    .ConfigureAwait(false);
            }
            catch { /* phase end closes the roads */ }
        }
        var stable = StableSpeed(samples);
        if (stable > 0) return stable;
        var elapsedSec = Math.Max(1,
            Stopwatch.GetElapsedTime(phaseStart).TotalMilliseconds) /
            1000.0;
        return counter.Actual * 8.0 / elapsedSec;
    }

    internal static bool AllWorkersDone(
        IReadOnlyList<Task> workers) =>
        workers.Count > 0 && workers.All(t => t.IsCompleted);

    private async Task DownloadWorkerAsync(
        HttpClient client, string url, PhaseCounter counter,
        CancellationToken ct)
    {
        var current = url;
        for (var hops = 0; ; hops++)
        {
            using var headerTimeout = CancellationTokenSource
                .CreateLinkedTokenSource(ct);
            headerTimeout.CancelAfter(RequestTimeoutMs);
            using var request = Request(HttpMethod.Get, current);
            using var response = await client.SendAsync(
                request, HttpCompletionOption.ResponseHeadersRead,
                headerTimeout.Token).ConfigureAwait(false);
            var status = (int)response.StatusCode;
            if (status is 301 or 302 or 303 or 307 or 308 &&
                response.Headers.Location is { } location)
            {
                if (hops >= 5) throw new Blocked();
                var next = new Uri(new Uri(current), location);
                var here = new Uri(current);
                if (next.Scheme != Uri.UriSchemeHttps ||
                    next.Host != here.Host || next.Port != here.Port)
                    throw new Blocked();
                current = next.ToString();
                continue;
            }
            if (status != 200) throw new Blocked();
            await using var stream = await response.Content
                .ReadAsStreamAsync(ct).ConfigureAwait(false);
            var buffer = ArrayPool<byte>.Shared.Rent(64 * 1024);
            try
            {
            while (true)
            {
                // Slice to the exact Android chunk: a pooled
                // rental may be larger, and the claim size is
                // the cap granularity.
                var claimed = counter.Claim(64 * 1024);
                if (claimed <= 0) throw new BudgetReached();
                int read;
                try
                {
                    // Android socket timeout is per read, not per
                    // request: a slow explicit size must not die at
                    // eight seconds while bytes keep arriving.
                    using var readTimeout = CancellationTokenSource
                        .CreateLinkedTokenSource(ct);
                    readTimeout.CancelAfter(RequestTimeoutMs);
                    read = await stream.ReadAsync(
                        buffer.AsMemory(0, (int)claimed),
                        readTimeout.Token).ConfigureAwait(false);
                }
                catch
                {
                    counter.Release(claimed);
                    throw;
                }
                if (read == 0)
                {
                    counter.Release(claimed);
                    return;
                }
                if (read < claimed) counter.Release(claimed - read);
                counter.AddMeasured(read);
            }
            }
            finally { ArrayPool<byte>.Shared.Return(buffer); }
        }
    }

    private async Task UploadWorkerAsync(
        HttpClient client, SpeedProvider provider, SpeedSize size,
        string url, PhaseCounter counter, CancellationToken ct)
    {
        var desiredBlob = size.Explicit
            ? Math.Min(1024L * 1024,
                Math.Max(UploadBlobBytes, size.UpBytes / 20))
            : UploadBlobBytes;
        var blob = counter.Claim(desiredBlob);
        if (blob <= 0) throw new BudgetReached();
        var postUrl = provider == SpeedProvider.Cloudflare
            ? $"{url}?bytes={blob}" : url;
        long written = 0;
        HttpRequestMessage request;
        try
        {
            request = Request(HttpMethod.Post, postUrl);
        }
        catch
        {
            // Nothing moved yet, so the reservation returns.
            // A failure after send keeps its claim: bytes may
            // have crossed, and the cap is data-frugal truth.
            counter.Release(blob);
            throw;
        }
        using var requestOwner = request;
        request.Content = new ZeroContent(blob, sent => written = sent);
        using var response = await client.SendAsync(
            request, HttpCompletionOption.ResponseHeadersRead, ct)
            .ConfigureAwait(false);
        var accepted = (int)response.StatusCode is >= 200 and <= 299;
        try
        {
            await DrainLimitedAsync(response, 256 * 1024, ct)
                .ConfigureAwait(false);
        }
        catch
        {
            if (accepted) counter.AddMeasured(written);
            throw;
        }
        if (!accepted) throw new Blocked();
        counter.AddMeasured(written);
    }

    private sealed class ZeroContent : HttpContent
    {
        private readonly long _length;
        private readonly Action<long> _onSent;
        private static readonly byte[] Buffer = new byte[64 * 1024];

        public ZeroContent(long length, Action<long> onSent)
        {
            _length = length;
            _onSent = onSent;
            Headers.TryAddWithoutValidation(
                "Content-Type", "application/octet-stream");
        }

        protected override Task SerializeToStreamAsync(
            Stream stream, TransportContext? context) =>
            SerializeToStreamAsync(stream, context, CancellationToken.None);

        protected override async Task SerializeToStreamAsync(
            Stream stream, TransportContext? context,
            CancellationToken ct)
        {
            long sent = 0;
            while (sent < _length)
            {
                var count = (int)Math.Min(Buffer.Length, _length - sent);
                using var writeTimeout = CancellationTokenSource
                    .CreateLinkedTokenSource(ct);
                writeTimeout.CancelAfter(RequestTimeoutMs);
                await stream.WriteAsync(
                    Buffer.AsMemory(0, count), writeTimeout.Token)
                    .ConfigureAwait(false);
                sent += count;
                _onSent(sent);
            }
        }

        protected override bool TryComputeLength(out long length)
        {
            length = _length;
            return true;
        }
    }

    private static double WindowSpeed(
        List<(long AtMs, long Bytes)> samples, long windowMs)
    {
        if (samples.Count < 2) return 0;
        var last = samples[^1];
        var first = samples[0];
        for (var i = samples.Count - 2; i >= 0; i--)
        {
            first = samples[i];
            if (last.AtMs - samples[i].AtMs >= windowMs) break;
        }
        var elapsed = (last.AtMs - first.AtMs) / 1000.0;
        return elapsed <= 0 ? 0
            : Math.Max(0, last.Bytes - first.Bytes) * 8.0 / elapsed;
    }

    private static double StableSpeed(
        List<(long AtMs, long Bytes)> samples)
    {
        if (samples.Count < 2) return 0;
        var last = samples[^1];
        var cut = (long)(last.AtMs * RampUp);
        var first = samples[0];
        foreach (var sample in samples)
            if (sample.AtMs >= cut) { first = sample; break; }
        var elapsed = (last.AtMs - first.AtMs) / 1000.0;
        return elapsed <= 0 ? 0
            : Math.Max(0, last.Bytes - first.Bytes) * 8.0 / elapsed;
    }

    private static (double Latency, double Jitter) LatencyStats(
        List<double> samples)
    {
        if (samples.Count == 0) return (0, 0);
        if (samples.Count < 2) return (Median(samples), 0);
        var total = 0.0;
        for (var i = 1; i < samples.Count; i++)
            total += Math.Abs(samples[i] - samples[i - 1]);
        return (Median(samples), total / (samples.Count - 1));
    }

    private static double Median(List<double> values)
    {
        if (values.Count == 0) return 0;
        var sorted = values.OrderBy(v => v).ToArray();
        var middle = sorted.Length / 2;
        return sorted.Length % 2 == 0
            ? (sorted[middle - 1] + sorted[middle]) / 2
            : sorted[middle];
    }

    public static bool IsValidProviderHost(string host)
    {
        if (host.Length == 0 || host.Length > 259) return false;
        var name = host;
        if (host.StartsWith('['))
        {
            var close = host.IndexOf(']');
            if (close < 0) return false;
            name = host[1..close];
            if (close + 1 < host.Length &&
                (host[close + 1] != ':' ||
                 !int.TryParse(host[(close + 2)..], out var port) ||
                 port is < 1 or > 65535))
                return false;
        }
        else if (host.Count(c => c == ':') == 1)
        {
            var colon = host.IndexOf(':');
            name = host[..colon];
            if (!int.TryParse(host[(colon + 1)..], out var port) ||
                port is < 1 or > 65535)
                return false;
        }
        var lower = name.ToLowerInvariant();
        return IsValidHost(lower) && !IsPrivateProviderHost(lower);
    }

    private static bool IsValidHost(string host)
    {
        if (host.Length == 0 || host.Length > 253) return false;
        if (host.Contains(':'))
            return ParseIpv6Groups(host) is not null;
        if (ParseInetAton(host) is not null) return true;
        var labels = host.TrimEnd('.').Split('.');
        foreach (var label in labels)
        {
            if (label.Length is < 1 or > 63) return false;
            if (label.StartsWith('-') || label.EndsWith('-'))
                return false;
            foreach (var c in label)
                if (!(c is >= 'a' and <= 'z' or >= '0' and <= '9' or '-'))
                    return false;
        }
        return true;
    }

    public static bool IsPrivateProviderHost(string host)
    {
        var h = host.TrimEnd('.').Trim('[', ']')
            .ToLowerInvariant();
        if (h == "localhost" || h.EndsWith(".localhost") ||
            h.EndsWith(".local") || h.EndsWith(".internal") ||
            h.EndsWith(".home.arpa") || h.EndsWith(".lan") ||
            !h.Contains('.') && !h.Contains(':'))
        {
            if (ParseInetAton(h) is null) return true;
        }
        if (h.Contains(':'))
        {
            var groups = ParseIpv6Groups(h);
            if (groups is null) return true;
            if (groups.All(g => g == 0)) return true;
            if (groups[7] == 1 && groups.Take(7).All(g => g == 0))
                return true;
            if (groups[0] is >= 0xFE80 and <= 0xFEBF ||
                groups[0] is >= 0xFC00 and <= 0xFDFF ||
                groups[0] >= 0xFF00)
                return true;
            // Documentation 2001:db8::/32, Teredo 2001::/32
            // (embeds an IPv4 road), discard-only 100::/64.
            if (groups[0] == 0x2001 &&
                groups[1] is 0x0DB8 or 0x0000)
                return true;
            if (groups[0] == 0x0100 && groups[1] == 0 &&
                groups[2] == 0 && groups[3] == 0)
                return true;
            if (groups.Take(5).All(g => g == 0) &&
                (groups[5] == 0xFFFF || groups[5] == 0))
                return IsPrivateIpv4(
                    ((long)groups[6] << 16) | (uint)groups[7]);
            if (groups[0] == 0x0064 && groups[1] == 0xFF9B)
                return IsPrivateIpv4(
                    ((long)groups[6] << 16) | (uint)groups[7]);
            if (groups[0] == 0x2002)
                return IsPrivateIpv4(
                    ((long)groups[1] << 16) | (uint)groups[2]);
            return false;
        }
        var v4 = ParseInetAton(h);
        if (v4 is not null) return IsPrivateIpv4(v4.Value);
        return h.All(c => char.IsDigit(c) || c == '.') ||
            h.StartsWith("0x") &&
            h[2..].All(c => c is >= '0' and <= '9' or >= 'a' and <= 'f');
    }

    private static bool IsPrivateIpv4(long v)
    {
        var a = (v >> 24) & 0xFF;
        var b = (v >> 16) & 0xFF;
        var c = (v >> 8) & 0xFF;
        return a == 0 || a == 10 || a == 127 || a >= 224 ||
            a == 172 && b is >= 16 and <= 31 ||
            a == 192 && b == 168 ||
            a == 169 && b == 254 ||
            a == 100 && b is >= 64 and <= 127 ||
            a == 192 && b == 0 ||
            a == 198 && b is 18 or 19 ||
            // Documentation TEST-NET-1/2/3, never a provider.
            a == 192 && b == 0 && c == 2 ||
            a == 198 && b == 51 && c == 100 ||
            a == 203 && b == 0 && c == 113;
    }

    private static long? ParseInetAton(string host)
    {
        if (host.Length == 0) return null;
        var parts = host.Split('.');
        if (parts.Length > 4) return null;
        var values = new long[parts.Length];
        for (var i = 0; i < parts.Length; i++)
        {
            var part = parts[i];
            if (part.Length == 0) return null;
            long? value;
            if (part.StartsWith("0x"))
                value = part.Length > 2 &&
                    long.TryParse(part[2..],
                        System.Globalization.NumberStyles.HexNumber,
                        System.Globalization.CultureInfo.InvariantCulture,
                        out var hex) ? hex : null;
            else if (part.Length > 1 && part[0] == '0')
                value = part.Length <= 12 &&
                    part.All(c => c is >= '0' and <= '7')
                    ? Convert.ToInt64(part, 8) : null;
            else
                value = part.All(char.IsDigit) &&
                    long.TryParse(part, out var dec) ? dec : null;
            if (value is null or < 0) return null;
            values[i] = value.Value;
        }
        for (var i = 0; i < values.Length - 1; i++)
            if (values[i] > 0xFF) return null;
        var lastBits = (4 - (values.Length - 1)) * 8;
        if (values[^1] >= 1L << lastBits) return null;
        var result = values[^1];
        for (var i = 0; i < values.Length - 1; i++)
            result |= values[i] << (24 - i * 8);
        return result;
    }

    private static int[]? ParseIpv6Groups(string host)
    {
        var text = host;
        var tail = Array.Empty<int>();
        if (text.Contains('.'))
        {
            var cut = text.LastIndexOf(':');
            if (cut < 0) return null;
            var v4 = ParseInetAton(text[(cut + 1)..]);
            if (v4 is null) return null;
            tail = new[]
            {
                (int)((v4.Value >> 16) & 0xFFFF),
                (int)(v4.Value & 0xFFFF),
            };
            text = text[..cut];
            if (text.EndsWith(':')) text += ":";
        }
        int[]? Side(string part)
        {
            if (part.Length == 0) return Array.Empty<int>();
            var pieces = part.Split(':');
            var output = new int[pieces.Length];
            for (var i = 0; i < pieces.Length; i++)
            {
                if (pieces[i].Length is < 1 or > 4 ||
                    !int.TryParse(pieces[i],
                        System.Globalization.NumberStyles.HexNumber,
                        System.Globalization.CultureInfo.InvariantCulture,
                        out output[i]))
                    return null;
            }
            return output;
        }
        var doubleAt = text.IndexOf("::", StringComparison.Ordinal);
        if (doubleAt < 0)
        {
            var groups = Side(text);
            if (groups is null || groups.Length + tail.Length != 8)
                return null;
            return groups.Concat(tail).ToArray();
        }
        if (text.IndexOf("::", doubleAt + 2,
                StringComparison.Ordinal) >= 0)
            return null;
        var left = Side(text[..doubleAt]);
        var right = Side(text[(doubleAt + 2)..]);
        if (left is null || right is null) return null;
        var missing = 8 - left.Length - right.Length - tail.Length;
        if (missing < 1) return null;
        return left.Concat(new int[missing]).Concat(right)
            .Concat(tail).ToArray();
    }

    // Gauge marks copied from Android SpeedGaugeView: piecewise
    // linear between 0, 5, 10, 50, 100, 250, 500, 750, 1000 Mbps.
    public static readonly double[] GaugeMarksMbps =
        { 0, 5, 10, 50, 100, 250, 500, 750, 1000 };

    public static double GaugeFraction(double mbps)
    {
        // NaN is no reading, not a full gauge: every comparison
        // below is false for NaN and it used to fall to 1.
        if (double.IsNaN(mbps) || mbps <= 0) return 0;
        if (double.IsPositiveInfinity(mbps)) return 1;
        var segments = GaugeMarksMbps.Length - 1;
        for (var i = 0; i < segments; i++)
            if (mbps <= GaugeMarksMbps[i + 1])
                return (i + (mbps - GaugeMarksMbps[i]) /
                    (GaugeMarksMbps[i + 1] - GaugeMarksMbps[i])) /
                    segments;
        return 1;
    }
}

// Android SpeedGaugeView geometry and center wording, in one
// place the view and its automation share, so the painted
// gauge and the spoken gauge cannot drift. The gauge is
// display-only: it takes no keyboard focus (the size and
// provider chips and the Start button are the controls), but
// it belongs in the automation tree with a name, a value and
// a state, announced politely when AnnouncementKey changes,
// never on every 100ms sample.
public sealed record SpeedGaugeDescription(
    string Name, string PhaseWord, string CenterNumber,
    string CenterUnit, bool ShowPhase, double DownMbps,
    double UpMbps, double DelayMs, double JitterMs,
    int? PercentComplete, bool IsRunning,
    string EnglishValue, string EnglishState,
    string AnnouncementKey);

public static class SpeedGaugeHooks
{
    public const double StartAngleDegrees = 150;
    public const double SweepDegrees = 240;
    public const int TickCount = 48;
    public static readonly string[] MarkLabels =
        { "0", "5", "10", "50", "100", "250", "500", "750", "1G+" };

    public static double AngleDegrees(double fraction) =>
        StartAngleDegrees +
        SweepDegrees * Math.Clamp(
            double.IsNaN(fraction) ? 0 : fraction, 0, 1);

    // Exact center phase words, English in Rajdhani on Android
    // and Windows alike; localized words ride legend and tiles.
    public static string PhaseLabel(SpeedPhase phase, bool running) =>
        phase switch
        {
            SpeedPhase.Connecting => running ? "Connecting" : "Ready",
            SpeedPhase.Latency => "Delay",
            SpeedPhase.Download => "Download",
            SpeedPhase.Upload => "Upload",
            SpeedPhase.Done => "DONE",
            SpeedPhase.Failed => "Failed",
            _ => "Ready",
        };

    // Exact center reading: DONE alone over Mbps when finished,
    // delay milliseconds in the latency phase, Gbps at 1000+.
    public static (string Number, string Unit, bool ShowPhase)
        CenterReading(SpeedPhase phase, double liveMbps,
            double delayMs)
    {
        var invariant = System.Globalization.CultureInfo
            .InvariantCulture;
        if (phase == SpeedPhase.Done) return ("DONE", "Mbps", false);
        if (phase == SpeedPhase.Latency)
            return (delayMs > 0 && !double.IsNaN(delayMs)
                ? delayMs.ToString("0", invariant) : "-", "ms", true);
        if (double.IsNaN(liveMbps) || liveMbps <= 0)
            return ("-", "Mbps", true);
        return liveMbps >= 1000
            ? ((liveMbps / 1000).ToString("0.00", invariant),
                "Gbps", true)
            : (liveMbps.ToString("0.0", invariant), "Mbps", true);
    }

    private static string Mbps(double mbps) =>
        double.IsNaN(mbps) || mbps <= 0
            ? "-"
            : mbps.ToString("0.0",
                System.Globalization.CultureInfo.InvariantCulture) +
              " Mbps";

    // localize maps the English keys ("Speed test", "Download",
    // "Upload", "Delay", "Jitter", "Done", "Failed", "Ready",
    // "Connecting", "Running", "percent complete",
    // "milliseconds") through L10n; null keeps English. The
    // structured fields let the window compose its own
    // sentence when a language needs different grammar.
    public static SpeedGaugeDescription Describe(
        SpeedPhase phase, bool running, double fraction,
        double downMbps, double upMbps, double liveMbps,
        double delayMs, double jitterMs,
        Func<string, string>? localize = null)
    {
        string T(string key) => localize?.Invoke(key) ?? key;
        var (number, unit, showPhase) =
            CenterReading(phase, liveMbps, delayMs);
        var phaseWord = phase == SpeedPhase.Done
            ? T("Done") : T(PhaseLabel(phase, running));
        int? percent = running && phase is SpeedPhase.Connecting
                or SpeedPhase.Latency or SpeedPhase.Download
                or SpeedPhase.Upload
            ? (int)Math.Round(Math.Clamp(
                double.IsNaN(fraction) ? 0 : fraction, 0, 1) * 100)
            : null;
        var value = phaseWord + ", " +
            (number == "-" ? T("No reading yet")
                : number + " " + (unit == "ms"
                    ? T("milliseconds") : unit)) +
            ", " + T("Download") + " " + Mbps(downMbps) +
            ", " + T("Upload") + " " + Mbps(upMbps) +
            (delayMs > 0 && !double.IsNaN(delayMs)
                ? ", " + T("Delay") + " " +
                  Math.Round(delayMs) + " " + T("milliseconds") +
                  ", " + T("Jitter") + " " +
                  Math.Round(double.IsNaN(jitterMs)
                      ? 0 : Math.Max(0, jitterMs)) + " " +
                  T("milliseconds")
                : "") +
            (percent is { } pct
                ? ", " + pct + " " + T("percent complete") : "");
        var state = running ? T("Running") : phaseWord;
        // Announcement buckets: phase changes always announce;
        // a running phase re-announces on a 5 Mbps or 5ms step
        // or a 10 percent step, not on every sample.
        var bucket = phase switch
        {
            SpeedPhase.Download or SpeedPhase.Upload =>
                (int)(Math.Max(0, double.IsNaN(liveMbps)
                    ? 0 : liveMbps) / 5),
            SpeedPhase.Latency =>
                (int)(Math.Max(0, double.IsNaN(delayMs)
                    ? 0 : delayMs) / 5),
            SpeedPhase.Connecting => (percent ?? 0) / 10,
            SpeedPhase.Done => (int)(Math.Max(0, downMbps) +
                Math.Max(0, upMbps)),
            _ => 0,
        };
        var key = phase + "|" + running + "|" + bucket;
        return new SpeedGaugeDescription(
            T("Speed test"), phaseWord, number, unit, showPhase,
            downMbps, upMbps, delayMs, jitterMs, percent,
            running, value, state, key);
    }

    public static bool ShouldAnnounce(
        string? previousKey, SpeedGaugeDescription next) =>
        previousKey != next.AnnouncementKey;
}
