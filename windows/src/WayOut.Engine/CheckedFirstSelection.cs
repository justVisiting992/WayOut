// WayOut original selection semantics on PattN's subprocess shape,
// plan sections 3, 4 and 12 (M1): checked-first selection serving
// through local SOCKS. Entry up first (supervisor), candidates tested
// in a real-delay batch behind Aether, batch width 15, first answering
// serves, spares 4 prefilled from the same batch before serving, batch
// cancelled once serving plus spares are proven. No probing beside live
// serving: this runs before the serving config swaps in, never after.
//
// Probe: SOCKS5 through the candidate's test inbound to the gstatic 204
// endpoint, the real-delay road of plan section 4. Handshake and ping
// prove nothing; an HTTP 204 through the whole chain is the proof here.
// Country proof is a caller hook: a candidate that must prove a country
// with no hook supplied is refused, never served on trust. The hook
// itself (exit IP lookup through the chain) is not founded in this file
// and is device proof owed.
//
// Cluster guard and dead-branding verdicts belong to the brain. This
// file reports every leg (tested, answered, failed ids) in one incident
// line shape so the brain can judge; it brands nobody itself.

using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Text;

namespace WayOut.Engine;

public sealed record SelectionOptions(
    TimeSpan ProbeTimeout,
    Func<ExitCandidate, int, CancellationToken, Task<bool>>? CountryProof = null);

public sealed record SelectionResult(
    ExitCandidate? Serving,
    IReadOnlyList<ExitCandidate> Spares,
    IReadOnlyList<string> AnsweredIds,
    IReadOnlyList<string> FailedIds,
    int Tested);

public sealed class CheckedFirstSelection
{
    private readonly ChainSupervisor _supervisor;
    private readonly DecisiveLog _log;

    public CheckedFirstSelection(ChainSupervisor supervisor, DecisiveLog log)
    {
        _supervisor = supervisor;
        _log = log;
    }

    /// <summary>
    /// Tests one batch of at most 15 candidates behind the running
    /// Aether, then swaps Xray to the serving config for the first
    /// answering candidate. The caller supplies random candidates from
    /// the pool; ordering and pool rules are the brain's.
    /// </summary>
    public async Task<SelectionResult> SelectAndServeAsync(
        IReadOnlyList<ExitCandidate> candidates,
        int localSocksPort,
        IReadOnlyList<string> aetherArguments,
        SelectionOptions options,
        CancellationToken ct = default)
    {
        var batch = candidates.Take(EngineConstants.BatchWidth).ToList();
        if (batch.Count == 0)
        {
            _log.Incident("selection", ("problem", "empty-batch"));
            return new SelectionResult(null, [], [], [], 0);
        }
        var ports = batch.Select(_ => PickLoopbackPort()).ToList();
        var testConfig = ChainConfig.TestBatch(batch, ports);
        if (_supervisor.State == ChainState.Running)
        {
            await _supervisor.SwapXrayAsync(testConfig, ct).ConfigureAwait(false);
        }
        else
        {
            // Fail-closed pair start with the test config: Xray first,
            // secondary listening, then Aether. Aether process up is not
            // entry proof; entry budgets and verdicts are the brain's.
            await _supervisor.StartAsync(testConfig, aetherArguments, ct)
                .ConfigureAwait(false);
        }

        var answered = new List<ExitCandidate>();
        var failed = new List<string>();
        using var batchCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        var probes = batch
            .Select((candidate, i) => ProbeOneAsync(candidate, ports[i], options, batchCts.Token))
            .ToList();
        try
        {
            while (probes.Count > 0 && answered.Count < 1 + EngineConstants.Spares)
            {
                var done = await Task.WhenAny(probes).ConfigureAwait(false);
                probes.Remove(done);
                var (candidate, ok, millis) = await done.ConfigureAwait(false);
                if (ok)
                {
                    answered.Add(candidate);
                    _log.Info("selection", $"answered id={candidate.Id} ms={millis}");
                }
                else
                {
                    failed.Add(candidate.Id);
                }
            }
        }
        finally
        {
            // Serving plus spares proven, or batch exhausted: cancel the
            // rest. No probing beside live serving.
            batchCts.Cancel();
        }

        _log.Incident("selection",
            ("tested", batch.Count.ToString()),
            ("answered", answered.Count.ToString()),
            ("failed", failed.Count.ToString()),
            ("serving", answered.FirstOrDefault()?.Id ?? "none"));

        if (answered.Count == 0)
        {
            return new SelectionResult(null, [], [], failed, batch.Count);
        }
        var serving = answered[0];
        var spares = answered.Skip(1).Take(EngineConstants.Spares).ToList();
        await _supervisor.SwapXrayAsync(ChainConfig.Serving(serving, localSocksPort), ct)
            .ConfigureAwait(false);
        _log.Info("selection",
            $"serving id={serving.Id} spares={spares.Count} localSocks={EngineConstants.Loopback}:{localSocksPort}");
        return new SelectionResult(
            serving, spares, answered.Select(c => c.Id).ToList(), failed, batch.Count);
    }

    private async Task<(ExitCandidate Candidate, bool Ok, long Millis)> ProbeOneAsync(
        ExitCandidate candidate, int testPort, SelectionOptions options, CancellationToken ct)
    {
        var watch = Stopwatch.StartNew();
        try
        {
            if (candidate.ExpectedCountry != null)
            {
                if (options.CountryProof == null)
                {
                    _log.Incident("selection",
                        ("id", candidate.Id), ("problem", "country-proof-missing"));
                    return (candidate, false, watch.ElapsedMilliseconds);
                }
                if (!await options.CountryProof(candidate, testPort, ct).ConfigureAwait(false))
                {
                    _log.Incident("selection",
                        ("id", candidate.Id), ("problem", "country-mismatch"),
                        ("expected", candidate.ExpectedCountry));
                    return (candidate, false, watch.ElapsedMilliseconds);
                }
            }
            var ok = await Socks204ProbeAsync(testPort, options.ProbeTimeout, ct)
                .ConfigureAwait(false);
            return (candidate, ok, watch.ElapsedMilliseconds);
        }
        catch (OperationCanceledException)
        {
            return (candidate, false, watch.ElapsedMilliseconds);
        }
        catch (Exception ex)
        {
            _log.Incident("selection",
                ("id", candidate.Id), ("problem", "probe-error"), ("error", ex.GetType().Name));
            return (candidate, false, watch.ElapsedMilliseconds);
        }
    }

    /// <summary>
    /// SOCKS5 CONNECT to www.gstatic.com:80 through the test inbound,
    /// then an HTTP generate_204 request. True only on a 204 status
    /// line read through the whole chain within the timeout.
    /// </summary>
    public static async Task<bool> Socks204ProbeAsync(
        int socksPort, TimeSpan timeout, CancellationToken ct = default)
    {
        using var deadline = CancellationTokenSource.CreateLinkedTokenSource(ct);
        deadline.CancelAfter(timeout);
        var token = deadline.Token;
        try
        {
            using var client = new TcpClient();
            await client.ConnectAsync(IPAddress.Loopback, socksPort, token).ConfigureAwait(false);
            var stream = client.GetStream();
            // Greeting: version 5, one method, no auth.
            await stream.WriteAsync(new byte[] { 5, 1, 0 }, token).ConfigureAwait(false);
            var greeting = await ReadExactAsync(stream, 2, token).ConfigureAwait(false);
            if (greeting[0] != 5 || greeting[1] != 0)
            {
                return false;
            }
            var host = Encoding.ASCII.GetBytes("www.gstatic.com");
            var request = new List<byte> { 5, 1, 0, 3, (byte)host.Length };
            request.AddRange(host);
            request.AddRange([0, 80]);
            await stream.WriteAsync(request.ToArray(), token).ConfigureAwait(false);
            var head = await ReadExactAsync(stream, 4, token).ConfigureAwait(false);
            if (head[0] != 5 || head[1] != 0)
            {
                return false;
            }
            var addressLength = head[3] switch
            {
                1 => 4,
                3 => (await ReadExactAsync(stream, 1, token).ConfigureAwait(false))[0],
                4 => 16,
                _ => -1,
            };
            if (addressLength < 0)
            {
                return false;
            }
            await ReadExactAsync(stream, addressLength + 2, token).ConfigureAwait(false);
            var http = Encoding.ASCII.GetBytes(
                "GET /generate_204 HTTP/1.1\r\nHost: www.gstatic.com\r\nConnection: close\r\n\r\n");
            await stream.WriteAsync(http, token).ConfigureAwait(false);
            var buffer = new byte[256];
            var read = await stream.ReadAsync(buffer, token).ConfigureAwait(false);
            var status = Encoding.ASCII.GetString(buffer, 0, read);
            return status.StartsWith("HTTP/1.1 204", StringComparison.Ordinal)
                || status.StartsWith("HTTP/1.0 204", StringComparison.Ordinal);
        }
        catch (Exception ex) when (ex is SocketException or IOException or OperationCanceledException)
        {
            if (ct.IsCancellationRequested)
            {
                throw;
            }
            return false;
        }
    }

    private static async Task<byte[]> ReadExactAsync(
        NetworkStream stream, int count, CancellationToken ct)
    {
        var buffer = new byte[count];
        var offset = 0;
        while (offset < count)
        {
            var read = await stream.ReadAsync(buffer.AsMemory(offset, count - offset), ct)
                .ConfigureAwait(false);
            if (read == 0)
            {
                throw new IOException("probe stream closed early");
            }
            offset += read;
        }
        return buffer;
    }

    /// <summary>Copied shape from PattN AetherPorts.PickLoopbackPort.</summary>
    public static int PickLoopbackPort()
    {
        var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        try
        {
            return ((IPEndPoint)listener.LocalEndpoint).Port;
        }
        finally
        {
            listener.Stop();
        }
    }
}
