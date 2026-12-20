// Bettbox-adapted speed test, same caps as Android SpeedTest.kt:
// Light 12 MiB down and 6 MiB up by default (Iran data-frugal),
// explicit 20/50/100/500 MB down with half up, exact caps, runs
// only when the user taps Start. Traffic rides the local SOCKS
// inbound through the chain, never direct. Handshake and ping
// prove nothing under the upload limit; the upload leg is the
// real check, at least 12 MB near no-VPN speed on the big sizes.
using System.IO;
using System.Net;
using System.Net.Http;

namespace WayOut.App;

public sealed record SpeedSize(string Name, long DownBytes, long UpBytes)
{
    public static readonly SpeedSize Light = new("Light", 12L * 1024 * 1024, 6L * 1024 * 1024);
    public static readonly SpeedSize[] All =
    {
        Light,
        new("20 MB", 20L * 1000 * 1000, 10L * 1000 * 1000),
        new("50 MB", 50L * 1000 * 1000, 25L * 1000 * 1000),
        new("100 MB", 100L * 1000 * 1000, 50L * 1000 * 1000),
        new("500 MB", 500L * 1000 * 1000, 250L * 1000 * 1000),
    };
}

public enum SpeedPhase { Idle, Latency, Download, Upload, Done, Failed }

public sealed record SpeedProgress(SpeedPhase Phase, double Bps, double Fraction);

public sealed class SpeedTestRunner
{
    private readonly int _socksPort;
    public SpeedTestRunner(int socksPort) => _socksPort = socksPort;

    private HttpClient Client() => new(new HttpClientHandler
    {
        Proxy = new WebProxy($"socks5://127.0.0.1:{_socksPort}"),
        UseProxy = true,
    }) { Timeout = TimeSpan.FromSeconds(60) };

    public async Task<(double DownBps, double UpBps)> RunAsync(
        SpeedSize size, string downloadUrl, string uploadUrl,
        IProgress<SpeedProgress> progress, CancellationToken ct = default)
    {
        using var client = Client();
        // Latency: 12 samples, Android LATENCY_COUNT.
        progress.Report(new SpeedProgress(SpeedPhase.Latency, 0, 0));
        for (var i = 0; i < 12; i++)
        {
            using var head = new HttpRequestMessage(HttpMethod.Head, downloadUrl);
            using var response = await client.SendAsync(head, ct);
        }
        var down = await MeasureDownload(client, size, downloadUrl, progress, ct);
        var up = await MeasureUpload(client, size, uploadUrl, progress, ct);
        progress.Report(new SpeedProgress(SpeedPhase.Done, 0, 1));
        return (down, up);
    }

    private static async Task<double> MeasureDownload(HttpClient client, SpeedSize size,
        string url, IProgress<SpeedProgress> progress, CancellationToken ct)
    {
        using var response = await client.GetAsync(url,
            HttpCompletionOption.ResponseHeadersRead, ct);
        response.EnsureSuccessStatusCode();
        await using var stream = await response.Content.ReadAsStreamAsync(ct);
        var buffer = new byte[64 * 1024];
        long total = 0;
        var started = DateTime.UtcNow;
        while (total < size.DownBytes)
        {
            var read = await stream.ReadAsync(
                buffer.AsMemory(0, (int)Math.Min(buffer.Length, size.DownBytes - total)), ct);
            if (read == 0) break;
            total += read;
            var seconds = (DateTime.UtcNow - started).TotalSeconds;
            if (seconds > 0)
                progress.Report(new SpeedProgress(SpeedPhase.Download,
                    total * 8.0 / seconds, (double)total / size.DownBytes));
        }
        var elapsed = (DateTime.UtcNow - started).TotalSeconds;
        return elapsed > 0 ? total * 8.0 / elapsed : 0;
    }

    private static async Task<double> MeasureUpload(HttpClient client, SpeedSize size,
        string url, IProgress<SpeedProgress> progress, CancellationToken ct)
    {
        // Streamed zeros, never a 250 MB array for the big size.
        // Progress reports as bytes leave, so the gauge moves and
        // Stop cancels mid-upload instead of after it.
        var started = DateTime.UtcNow;
        using var content = new ZeroContent(size.UpBytes, sent =>
        {
            var seconds = (DateTime.UtcNow - started).TotalSeconds;
            if (seconds > 0)
                progress.Report(new SpeedProgress(SpeedPhase.Upload,
                    sent * 8.0 / seconds, (double)sent / size.UpBytes));
        });
        using var response = await client.PostAsync(url, content, ct);
        response.EnsureSuccessStatusCode();
        var elapsed = (DateTime.UtcNow - started).TotalSeconds;
        progress.Report(new SpeedProgress(SpeedPhase.Upload,
            elapsed > 0 ? size.UpBytes * 8.0 / elapsed : 0, 1));
        return elapsed > 0 ? size.UpBytes * 8.0 / elapsed : 0;
    }

    private sealed class ZeroContent(long length, Action<long> onSent)
        : HttpContent
    {
        protected override Task SerializeToStreamAsync(
            Stream stream, TransportContext? context) =>
            SerializeToStreamAsync(stream, context, CancellationToken.None);

        protected override async Task SerializeToStreamAsync(
            Stream stream, TransportContext? context, CancellationToken ct)
        {
            var buffer = new byte[64 * 1024];
            long sent = 0;
            while (sent < length)
            {
                var count = (int)Math.Min(buffer.Length, length - sent);
                await stream.WriteAsync(buffer.AsMemory(0, count), ct);
                sent += count;
                onSent(sent);
            }
        }

        protected override bool TryComputeLength(out long computed)
        {
            computed = length;
            return true;
        }
    }

    // Gauge marks copied from Android: 0, 5, 10, 50, 100, 250,
    // 500, 750, 1000 Mbps, log-scaled two-curve DONE gauge.
    public static readonly double[] GaugeMarksMbps =
        { 0, 5, 10, 50, 100, 250, 500, 750, 1000 };
    public static double GaugeFraction(double mbps) =>
        mbps <= 0 ? 0 : Math.Min(1, Math.Log10(1 + mbps) / Math.Log10(1001));
}
