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
// Country proof is a caller hook, run only after the 204 proved
// traffic and bounded by the probe timeout: a candidate that must
// prove a country with no hook supplied is country-rejected, never
// served on trust and never branded dead. The hook itself (exit IP
// lookup through the chain) is not founded in this file and is
// device proof owed.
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
    Func<ExitCandidate, int, CancellationToken, Task<bool>>? CountryProof = null,
    // Physical uplink interface the supervisor exit-node binds to,
    // named by the caller before TUN rises (or while TUN is up on a
    // reselection). Null only when no TUN road is in play.
    string? EgressInterface = null);

/// <summary>
/// One batch verdict. CountryRejectedIds proved traffic through the
/// chain but not the demanded country: they are never dead, and the
/// brain counts them as proved for ghost and cluster shapes.
/// FailedIds proved nothing. Tested counts only probes that reached
/// a verdict; cancelled probes are awaited and never counted.
/// </summary>
public sealed record SelectionResult(
    ExitCandidate? Serving,
    IReadOnlyList<ExitCandidate> Spares,
    IReadOnlyList<string> AnsweredIds,
    IReadOnlyList<string> FailedIds,
    IReadOnlyList<string> CountryRejectedIds,
    int Tested,
    SecondaryCredentials? Credentials = null);

public sealed class CheckedFirstSelection
{
    private readonly ChainSupervisor _supervisor;
    private readonly DecisiveLog _log;

    public CheckedFirstSelection(ChainSupervisor supervisor, DecisiveLog log)
    {
        _supervisor = supervisor;
        _log = log;
    }

    private enum ProbeOutcome
    {
        Answered,
        Failed,
        CountryRejected,
        Cancelled,
    }

    /// <summary>
    /// Tests one batch of at most 15 candidates behind Aether, then
    /// swaps Xray to the serving config for the first answering
    /// candidate. The caller supplies random candidates from the
    /// pool; ordering and pool rules are the brain's. M6: a new
    /// entry attempt while Running restarts the pair with that
    /// attempt; it is never silently ignored in favour of the entry
    /// already running. The same attempt swaps Xray only and reuses
    /// the running secondary credentials.
    /// </summary>
    public async Task<SelectionResult> SelectAndServeAsync(
        IReadOnlyList<ExitCandidate> candidates,
        int localSocksPort,
        EntryAttempt attempt,
        SelectionOptions options,
        CancellationToken ct = default)
    {
        var batch = candidates.Take(EngineConstants.BatchWidth).ToList();
        if (batch.Count == 0)
        {
            _log.Incident("selection", ("problem", "empty-batch"));
            return EmptyResult();
        }
        var ports = PickDistinctLoopbackPorts(batch.Count, localSocksPort);
        var reuseRunning = _supervisor.State == ChainState.Running
            && _supervisor.CurrentAttempt == attempt
            && _supervisor.CurrentCredentials != null;
        var credentials = reuseRunning
            ? _supervisor.CurrentCredentials!
            : SecondaryCredentials.New();
        var testConfig = ChainConfig.TestBatch(
            batch, ports, credentials, options.EgressInterface);
        if (reuseRunning)
        {
            await _supervisor.SwapXrayAsync(testConfig, ct).ConfigureAwait(false);
        }
        else
        {
            // Fail-closed pair start with the test config and the
            // named entry attempt, restarting a running chain whose
            // entry differs. Aether listening is not entry proof;
            // entry budgets and verdicts are the brain's.
            await _supervisor.StartAsync(testConfig, attempt, ct)
                .ConfigureAwait(false);
        }

        var answered = new List<ExitCandidate>();
        var failed = new List<string>();
        var countryRejected = new List<string>();
        var cancelled = 0;
        using var batchCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        var probes = batch
            .Select((candidate, i) => ProbeOneAsync(candidate, ports[i], options, batchCts.Token))
            .ToList();
        var remaining = new List<Task<(ExitCandidate Candidate, ProbeOutcome Outcome, long Millis)>>(probes);
        try
        {
            while (remaining.Count > 0 && answered.Count < 1 + EngineConstants.Spares)
            {
                var done = await Task.WhenAny(remaining).ConfigureAwait(false);
                remaining.Remove(done);
                var (candidate, outcome, millis) = await done.ConfigureAwait(false);
                Record(candidate, outcome, millis);
            }
        }
        finally
        {
            // Serving plus spares proven, batch exhausted, or caller
            // cancelled: cancel the rest and await every probe, so
            // no probe runs beside live serving and none is left
            // unobserved. Cancelled probes count as nothing.
            batchCts.Cancel();
            foreach (var probe in remaining)
            {
                try
                {
                    var (candidate, outcome, millis) = await probe.ConfigureAwait(false);
                    Record(candidate, outcome, millis);
                }
                catch (OperationCanceledException)
                {
                    cancelled++;
                }
            }
        }

        void Record(ExitCandidate candidate, ProbeOutcome outcome, long millis)
        {
            switch (outcome)
            {
                case ProbeOutcome.Answered:
                    answered.Add(candidate);
                    _log.Info("selection", $"answered id={candidate.Id} ms={millis}");
                    break;
                case ProbeOutcome.CountryRejected:
                    countryRejected.Add(candidate.Id);
                    break;
                case ProbeOutcome.Cancelled:
                    cancelled++;
                    break;
                default:
                    failed.Add(candidate.Id);
                    break;
            }
        }

        var tested = answered.Count + failed.Count + countryRejected.Count;
        _log.Incident("selection",
            ("tested", tested.ToString()),
            ("answered", answered.Count.ToString()),
            ("failed", failed.Count.ToString()),
            ("countryRejected", countryRejected.Count.ToString()),
            ("cancelled", cancelled.ToString()),
            ("serving", answered.FirstOrDefault()?.Id ?? "none"));

        if (answered.Count == 0)
        {
            return new SelectionResult(
                null,
                Array.AsReadOnly(Array.Empty<ExitCandidate>()),
                Array.AsReadOnly(Array.Empty<string>()),
                Array.AsReadOnly(failed.ToArray()),
                Array.AsReadOnly(countryRejected.ToArray()),
                tested,
                credentials);
        }
        var serving = answered[0];
        var spares = answered.Skip(1).Take(EngineConstants.Spares).ToList();
        await _supervisor.SwapXrayAsync(
            ChainConfig.Serving(serving, localSocksPort, credentials,
                options.EgressInterface), ct)
            .ConfigureAwait(false);
        _log.Info("selection",
            $"serving id={serving.Id} spares={spares.Count} localSocks={EngineConstants.Loopback}:{localSocksPort}");
        return new SelectionResult(
            serving,
            Array.AsReadOnly(spares.ToArray()),
            Array.AsReadOnly(answered.Select(c => c.Id).ToArray()),
            Array.AsReadOnly(failed.ToArray()),
            Array.AsReadOnly(countryRejected.ToArray()),
            tested,
            credentials);
    }

    /// <summary>
    /// Selection from a built Aether argument list, parsed back to
    /// its entry attempt under the same contract as the supervisor.
    /// A changed list is a changed attempt and restarts the pair.
    /// </summary>
    public Task<SelectionResult> SelectAndServeAsync(
        IReadOnlyList<ExitCandidate> candidates,
        int localSocksPort,
        IReadOnlyList<string> aetherArguments,
        SelectionOptions options,
        CancellationToken ct = default)
    {
        if (!AetherArguments.TryParseBuiltShape(aetherArguments, out var attempt))
        {
            throw new ArgumentException(
                "Aether arguments are not the built WayOut shape; refusing to select",
                nameof(aetherArguments));
        }
        return SelectAndServeAsync(candidates, localSocksPort, attempt, options, ct);
    }

    private static SelectionResult EmptyResult() => new(
        null,
        Array.AsReadOnly(Array.Empty<ExitCandidate>()),
        Array.AsReadOnly(Array.Empty<string>()),
        Array.AsReadOnly(Array.Empty<string>()),
        Array.AsReadOnly(Array.Empty<string>()),
        0);

    private async Task<(ExitCandidate Candidate, ProbeOutcome Outcome, long Millis)> ProbeOneAsync(
        ExitCandidate candidate, int testPort, SelectionOptions options, CancellationToken ct)
    {
        var watch = Stopwatch.StartNew();
        try
        {
            // Traffic first, country second (M6): a dead chain is
            // Failed, a live chain in the wrong country is
            // CountryRejected, and the two never blur.
            var ok = await Socks204ProbeAsync(testPort, options.ProbeTimeout, ct)
                .ConfigureAwait(false);
            if (!ok)
            {
                return (candidate, ProbeOutcome.Failed, watch.ElapsedMilliseconds);
            }
            if (candidate.ExpectedCountry == null)
            {
                return (candidate, ProbeOutcome.Answered, watch.ElapsedMilliseconds);
            }
            if (options.CountryProof == null)
            {
                _log.Incident("selection",
                    ("id", candidate.Id), ("problem", "country-proof-missing"));
                return (candidate, ProbeOutcome.CountryRejected, watch.ElapsedMilliseconds);
            }
            bool countryOk;
            // The hook gets the probe timeout, M6: a hung exit lookup
            // must not hold the batch or serve on trust.
            using var hookDeadline = CancellationTokenSource.CreateLinkedTokenSource(ct);
            hookDeadline.CancelAfter(options.ProbeTimeout);
            try
            {
                var hook = options.CountryProof(candidate, testPort, hookDeadline.Token);
                // Observe a late fault of an abandoned hook so it
                // cannot surface as an unobserved task exception.
                _ = hook.ContinueWith(
                    task => _ = task.Exception,
                    TaskContinuationOptions.OnlyOnFaulted);
                countryOk = await hook.WaitAsync(hookDeadline.Token)
                    .ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (!ct.IsCancellationRequested)
            {
                _log.Incident("selection",
                    ("id", candidate.Id), ("problem", "country-proof-timeout"),
                    ("expected", candidate.ExpectedCountry));
                return (candidate, ProbeOutcome.CountryRejected, watch.ElapsedMilliseconds);
            }
            catch (Exception ex) when (ex is not OperationCanceledException)
            {
                _log.Incident("selection",
                    ("id", candidate.Id), ("problem", "country-proof-error"),
                    ("error", ex.GetType().Name));
                return (candidate, ProbeOutcome.CountryRejected, watch.ElapsedMilliseconds);
            }
            if (!countryOk)
            {
                _log.Incident("selection",
                    ("id", candidate.Id), ("problem", "country-mismatch"),
                    ("expected", candidate.ExpectedCountry));
                return (candidate, ProbeOutcome.CountryRejected, watch.ElapsedMilliseconds);
            }
            return (candidate, ProbeOutcome.Answered, watch.ElapsedMilliseconds);
        }
        catch (OperationCanceledException)
        {
            return (candidate, ProbeOutcome.Cancelled, watch.ElapsedMilliseconds);
        }
        catch (Exception ex)
        {
            _log.Incident("selection",
                ("id", candidate.Id), ("problem", "probe-error"), ("error", ex.GetType().Name));
            return (candidate, ProbeOutcome.Failed, watch.ElapsedMilliseconds);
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
            // Partial reads are normal (M6): accumulate until the
            // status line ends, the headers end, the peer closes, or
            // a sane bound, instead of judging one short read.
            var received = new List<byte>();
            var buffer = new byte[256];
            while (received.Count < 1024)
            {
                var read = await stream.ReadAsync(
                    buffer.AsMemory(0, Math.Min(buffer.Length, 1024 - received.Count)), token)
                    .ConfigureAwait(false);
                if (read == 0)
                {
                    break;
                }
                received.AddRange(buffer.AsSpan(0, read).ToArray());
                var text = Encoding.ASCII.GetString(received.ToArray());
                if (text.Contains("\r\n", StringComparison.Ordinal))
                {
                    break;
                }
            }
            var status = Encoding.ASCII.GetString(received.ToArray());
            var lineEnd = status.IndexOf("\r\n", StringComparison.Ordinal);
            var statusLine = lineEnd >= 0 ? status[..lineEnd] : status;
            return statusLine.StartsWith("HTTP/1.1 204 ", StringComparison.Ordinal)
                || statusLine.StartsWith("HTTP/1.0 204 ", StringComparison.Ordinal)
                || statusLine is "HTTP/1.1 204" or "HTTP/1.0 204";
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

    /// <summary>Distinct test ports, off the fixed chain ports and
    /// the local SOCKS port. PickLoopbackPort closes its probe
    /// listener, so back-to-back picks can repeat; a repeated test
    /// port makes Xray refuse the whole batch.</summary>
    public static List<int> PickDistinctLoopbackPorts(
        int count, params int[] excluded)
    {
        var ports = new List<int>(count);
        var taken = new HashSet<int>(excluded)
        {
            EngineConstants.AetherListenPort,
            EngineConstants.SecondaryPort,
        };
        for (var guard = 0; ports.Count < count; guard++)
        {
            if (guard > count * 64 + 64)
            {
                throw new InvalidOperationException(
                    "no distinct free loopback ports for the test batch");
            }
            var port = PickLoopbackPort();
            if (taken.Add(port))
            {
                ports.Add(port);
            }
        }
        return ports;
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
