// SPDX-License-Identifier: AGPL-3.0-only
// Entry-alone and outside-tunnel witnesses, ported from Android
// CoreManager.entryAliveDetail and NetworkWitness.judge.
//
// Entry witness: small data through Aether alone, sequential hosts
// inside one budget. The Cloudflare trace hosts first with half the
// budget split across them, then PattNG's two delay URLs
// (www.gstatic.com and www.google.com generate_204) with equal
// shares of what remains, stop at the first answer. Alive when any
// witness answers; dead only when every witness fails, so one
// blocked trace host cannot condemn a living entry. It is one leg
// of the ghost verdict, never the whole verdict, and not bulk proof
// either way. Windows adaptation, named: the fetch rides HttpClient
// over the loopback SOCKS instead of Android's hand-rolled
// SocksHttp; the target is still sent as a domain name, resolution
// happens beyond Aether, and no name is resolved by the local DNS.
//
// Outside witness: mirarr-app/network-checker copied through
// Android NetworkWitness, sequential never parallel, because
// parallel tests pile onto an already shitty connection and
// manufacture the failure they measure. Raw TCP connect to
// 1.1.1.1:53, 8.8.8.8:53, 9.9.9.9:53, 3s timeout, stop at first
// success; a dead verdict needs every witness failing in two
// rounds separated by Mullvad's ping delay, then the domestic
// split (chabokan.net:443) separates total offline from a dead
// international gateway. Slow line is PattNG's 1000ms tcping
// budget. Target order copied from Android targets(): an IPv6
// default route leads with the first IPv6 witness
// (2606:4700:4700::1111) ahead of the IPv4 trio when both
// families are routed, an IPv6-only road gets the IPv6 trio
// (2606:4700:4700::1111, 2001:4860:4860::8888, 2620:fe::fe),
// otherwise the IPv4 trio. A v4-dead, v6-alive road must never
// read as a dead network. Windows adaptations, named: the socket
// binds to the physical uplink address of the target's family,
// so the TUN default route cannot carry the witness through the
// tunnel it is judging, and a family with a default route but no
// usable bind address drops its targets instead of sending an
// unbound socket that could ride the TUN; with no target left
// the verdict is Unknown and condemns nothing. Under TUN plus
// kill switch the GUI socket is blocked by our own WFP filters,
// so the elevated helper runs this same judgement (its exe is
// the one extra app-id permit, targets fixed here, no caller
// host or bind); see HelperProtocol OutsideWitness.
using System.Diagnostics;
using System.Globalization;
using System.Net;
using System.Net.Sockets;
using WayOut.Core;

namespace WayOut.Engine;

public sealed record EntryWitnessResult(bool? Alive, string Legs);

public enum OutsideState
{
    Online,
    OnlineSlow,
    InternationalDead,
    OfflineDead,
    Unknown,
}

public sealed record OutsideWitnessResult(
    OutsideState State, string Target, long LatencyMs, string Attempts)
{
    public bool Dead =>
        State is OutsideState.OfflineDead or OutsideState.InternationalDead;

    public GhostEntryGuard.Outside ToGhostOutside() => State switch
    {
        OutsideState.Online => GhostEntryGuard.Outside.Online,
        OutsideState.OnlineSlow => GhostEntryGuard.Outside.OnlineSlow,
        OutsideState.InternationalDead or OutsideState.OfflineDead =>
            GhostEntryGuard.Outside.Dead,
        _ => GhostEntryGuard.Outside.Unknown,
    };
}

/// <summary>
/// Physical-uplink bind addresses per family plus which families
/// hold a default route on that uplink, the Windows shape of
/// Android's bound upstream network and its route table. A bind
/// is only usable beside its family's default route: an address
/// with no road out would manufacture a dead verdict, and a
/// default route with no bind cannot keep the socket off the TUN.
/// </summary>
public sealed record OutsideBinds(
    string? IPv4, string? IPv6,
    bool HasIPv4Default, bool HasIPv6Default)
{
    public static OutsideBinds None { get; } = new(null, null, false, false);

    /// <summary>One bind address, family read from the literal.</summary>
    public static OutsideBinds FromSingle(string? bindAddress)
    {
        if (bindAddress is null ||
            !IPAddress.TryParse(bindAddress, out var bind))
            return None;
        return bind.AddressFamily == AddressFamily.InterNetworkV6
            ? new OutsideBinds(null, bindAddress, false, true)
            : new OutsideBinds(bindAddress, null, true, false);
    }
}

public static class Witnesses
{
    // Mirarr connect timeout and PattNG slow line, copied unchanged.
    public const int OutsideConnectTimeoutMs = 3000;
    public const long OutsideSlowLineMs = 1000;
    private const int DnsPort = 53;
    private const string DomesticHost = "chabokan.net";
    private const int DomesticPort = 443;

    private static readonly string[] TraceHosts =
        ["www.cloudflare.com", "cp.cloudflare.com", "one.one.one.one"];
    private static readonly (string Name, string Host)[] DelayWitnesses =
        [("gstatic", "www.gstatic.com"), ("google", "www.google.com")];

    /// <summary>
    /// Entry-alone witness through the Aether SOCKS port, one total
    /// budget across every host. Null alive means no budget or the
    /// caller cancelled: defer, never condemn.
    /// </summary>
    public static Task<EntryWitnessResult> EntryAliveAsync(
        int aetherSocksPort, TimeSpan budget, CancellationToken ct = default) =>
        EntryAliveAsync(
            budget,
            (host, path, share, token) =>
                FetchThroughSocksAsync(aetherSocksPort, host, path, share, token),
            ct);

    internal static async Task<EntryWitnessResult> EntryAliveAsync(
        TimeSpan budget,
        Func<string, string, TimeSpan, CancellationToken,
            Task<(int Status, string Body)>> fetch,
        CancellationToken ct)
    {
        if (budget <= TimeSpan.Zero)
            return new EntryWitnessResult(null, "entry:no-budget");
        var deadline = Stopwatch.StartNew();
        try
        {
            return await EntryAliveCoreAsync(
                budget, fetch, ct, deadline).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            return new EntryWitnessResult(null, "entry:cancelled");
        }
    }

    private static async Task<EntryWitnessResult> EntryAliveCoreAsync(
        TimeSpan budget,
        Func<string, string, TimeSpan, CancellationToken,
            Task<(int Status, string Body)>> fetch,
        CancellationToken ct, Stopwatch deadline)
    {
        TimeSpan Remaining() => budget - deadline.Elapsed;
        var legs = new List<string>();
        var attempted = 0;
        // Trace first with half the budget, each host an equal share
        // of what actually remains, Android fetchTraceLegs shape.
        var traceBudget = TimeSpan.FromMilliseconds(
            Math.Max(1, Remaining().TotalMilliseconds / 2));
        var traceDeadline = Stopwatch.StartNew();
        for (var i = 0; i < TraceHosts.Length; i++)
        {
            var remaining = traceBudget - traceDeadline.Elapsed;
            if (remaining <= TimeSpan.Zero) break;
            var share = TimeSpan.FromMilliseconds(Math.Max(
                1, remaining.TotalMilliseconds / (TraceHosts.Length - i)));
            attempted++;
            var started = Stopwatch.StartNew();
            var outcome = await FetchOutcomeAsync(
                fetch, TraceHosts[i], "/cdn-cgi/trace", share, ct)
                .ConfigureAwait(false);
            var ok = outcome.Status == 200 &&
                TraceIp(outcome.Body) is not null;
            legs.Add(string.Create(CultureInfo.InvariantCulture,
                $"trace:{(ok ? "ok" : outcome.Leg)}:{started.ElapsedMilliseconds}/{(long)share.TotalMilliseconds}"));
            if (ok)
                return new EntryWitnessResult(true, string.Join(",", legs));
        }
        for (var i = 0; i < DelayWitnesses.Length; i++)
        {
            var remaining = Remaining();
            if (remaining <= TimeSpan.Zero) break;
            var share = TimeSpan.FromMilliseconds(Math.Max(
                1, remaining.TotalMilliseconds / (DelayWitnesses.Length - i)));
            var (name, host) = DelayWitnesses[i];
            attempted++;
            var started = Stopwatch.StartNew();
            var outcome = await FetchOutcomeAsync(
                fetch, host, "/generate_204", share, ct)
                .ConfigureAwait(false);
            var ok = outcome.Status == 204;
            legs.Add(string.Create(CultureInfo.InvariantCulture,
                $"{name}:{(ok ? "ok" : outcome.Leg)}:{started.ElapsedMilliseconds}/{(long)share.TotalMilliseconds}"));
            if (ok)
                return new EntryWitnessResult(true, string.Join(",", legs));
        }
        // Dead only when every witness actually ran and failed.
        // Budget exhaustion skipping hosts is missing evidence:
        // defer, never condemn on hosts never asked.
        return new EntryWitnessResult(
            attempted == TraceHosts.Length + DelayWitnesses.Length
                ? false : null,
            string.Join(",", legs));
    }

    private static async Task<(int Status, string Body, string Leg)>
        FetchOutcomeAsync(
            Func<string, string, TimeSpan, CancellationToken,
                Task<(int Status, string Body)>> fetch,
            string host, string path, TimeSpan share, CancellationToken ct)
    {
        try
        {
            var (status, body) = await fetch(host, path, share, ct)
                .ConfigureAwait(false);
            return (status, body, "status" + status);
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            return (0, "", "timeout");
        }
        catch (Exception ex) when (ex is HttpRequestException
            or SocketException or IOException)
        {
            return (0, "", ErrorKind(ex));
        }
    }

    private static string ErrorKind(Exception ex)
    {
        var message = ex.Message.ToLowerInvariant();
        return ex switch
        {
            _ when message.Contains("timed out") ||
                   message.Contains("deadline") => "timeout",
            _ when message.Contains("socks") => "socks",
            _ when message.Contains("ssl") || message.Contains("tls") =>
                "tls",
            _ when message.Contains("resolve") ||
                   message.Contains("name or service") => "dns",
            _ when message.Contains("refused") => "connect",
            _ => ex.GetType().Name.ToLowerInvariant()[
                ..Math.Min(16, ex.GetType().Name.Length)],
        };
    }

    /// <summary>The trace ip field, proven a literal before it names anything.</summary>
    internal static string? TraceIp(string body)
    {
        foreach (var line in body.Split('\n'))
        {
            var eq = line.IndexOf('=');
            if (eq <= 0 || line[..eq].Trim() != "ip") continue;
            var ip = line[(eq + 1)..].Trim();
            return IPAddress.TryParse(ip, out _) ? ip : null;
        }
        return null;
    }

    private static async Task<(int Status, string Body)>
        FetchThroughSocksAsync(
            int socksPort, string host, string path, TimeSpan share,
            CancellationToken ct)
    {
        using var deadline = CancellationTokenSource
            .CreateLinkedTokenSource(ct);
        deadline.CancelAfter(share);
        using var handler = new HttpClientHandler
        {
            Proxy = new WebProxy($"socks5://127.0.0.1:{socksPort}"),
            UseProxy = true,
            AllowAutoRedirect = false,
        };
        using var client = new HttpClient(handler)
            { Timeout = Timeout.InfiniteTimeSpan };
        client.DefaultRequestHeaders.UserAgent.ParseAdd("WayOut");
        using var response = await client.GetAsync(
            $"https://{host}{path}",
            HttpCompletionOption.ResponseHeadersRead, deadline.Token)
            .ConfigureAwait(false);
        // Trace body needs only the ip= line; a hostile or
        // broken exit must not allocate unboundedly in the
        // witness share. 16 KB cap, then stop reading.
        await using var stream = await response.Content
            .ReadAsStreamAsync(deadline.Token).ConfigureAwait(false);
        var buffer = new byte[16 * 1024];
        var read = 0;
        while (read < buffer.Length)
        {
            var chunk = await stream.ReadAsync(
                buffer.AsMemory(read), deadline.Token)
                .ConfigureAwait(false);
            if (chunk == 0) break;
            read += chunk;
        }
        var body = System.Text.Encoding.UTF8.GetString(
            buffer, 0, read);
        return ((int)response.StatusCode, body);
    }

    // Mirarr's IPv6 trio through Android, order kept: Cloudflare,
    // Google, Quad9.
    internal static readonly string[] IPv6WitnessHosts =
        ["2606:4700:4700::1111", "2001:4860:4860::8888", "2620:fe::fe"];

    /// <summary>
    /// Android targets() copied: IPv6 leads when a v6 default
    /// route stands, one v6 witness plus the IPv4 trio when both
    /// families are routed so the dead-road cost stays four
    /// connects a round, the IPv6 trio alone on a v6-only road,
    /// else the IPv4 trio. A family whose bind is missing or
    /// unusable drops its targets (named Windows adaptation in
    /// the header); no targets left means Unknown, never dead.
    /// </summary>
    internal static IReadOnlyList<string> OutsideTargets(OutsideBinds binds)
    {
        var v4 = binds.HasIPv4Default && UsableBind(binds.IPv4, v6: false);
        var v6 = binds.HasIPv6Default && UsableBind(binds.IPv6, v6: true);
        if (v6 && v4)
            return [IPv6WitnessHosts[0],
                .. BrainConstants.OutsideWitnessHosts];
        if (v6) return IPv6WitnessHosts;
        if (v4) return BrainConstants.OutsideWitnessHosts;
        return [];
    }

    /// <summary>
    /// A bind the witness may judge from. IPv4: not loopback,
    /// link-local, wildcard, multicast or reserved; private and
    /// CGNAT uplink addresses are the normal road. IPv6: global
    /// unicast 2000::/3 only, documentation and Teredo excluded,
    /// so loopback, link-local and unique-local never judge.
    /// </summary>
    public static bool UsableBind(string? text, bool v6)
    {
        if (text is null || !IPAddress.TryParse(text, out var address))
            return false;
        if (v6)
        {
            if (address.AddressFamily != AddressFamily.InterNetworkV6 ||
                address.IsIPv4MappedToIPv6)
                return false;
            var b = address.GetAddressBytes();
            if ((b[0] & 0xE0) != 0x20) return false; // not 2000::/3
            if (b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x0D &&
                b[3] == 0xB8)
                return false; // 2001:db8::/32 documentation
            if (b[0] == 0x20 && b[1] == 0x01 && b[2] == 0 && b[3] == 0)
                return false; // 2001::/32 Teredo tunnel, not a road
            return true;
        }
        if (address.AddressFamily != AddressFamily.InterNetwork)
            return false;
        var v4 = address.GetAddressBytes();
        return v4[0] is not (0 or 127) && v4[0] < 224 &&
            !(v4[0] == 169 && v4[1] == 254);
    }

    /// <summary>
    /// Full outside judgement after repeated tunnel failure: round
    /// one, and only if every witness failed, a second round after
    /// Mullvad's ping delay, then the domestic split. A live road
    /// pays one connect. Binds name the physical uplink per
    /// family; no usable target means no road to judge from and
    /// the verdict is Unknown.
    /// </summary>
    public static Task<OutsideWitnessResult> JudgeOutsideAsync(
        OutsideBinds binds, CancellationToken ct = default) =>
        JudgeOutsideAsync(
            binds,
            (host, port, timeout, token) =>
                ConnectOnceAsync(binds, host, port, timeout, token),
            (delay, token) => Task.Delay(delay, token),
            ct);

    /// <summary>Single-bind road: the literal's family picks its
    /// trio, so an IPv6-only uplink bind judges over IPv6.</summary>
    public static Task<OutsideWitnessResult> JudgeOutsideAsync(
        string? bindAddress, CancellationToken ct = default) =>
        JudgeOutsideAsync(OutsideBinds.FromSingle(bindAddress), ct);

    internal static Task<OutsideWitnessResult> JudgeOutsideAsync(
        string? bindAddress,
        Func<string, int, TimeSpan, CancellationToken, Task<long>> connect,
        Func<TimeSpan, CancellationToken, Task> delay,
        CancellationToken ct) =>
        JudgeOutsideAsync(
            OutsideBinds.FromSingle(bindAddress), connect, delay, ct);

    internal static async Task<OutsideWitnessResult> JudgeOutsideAsync(
        OutsideBinds binds,
        Func<string, int, TimeSpan, CancellationToken, Task<long>> connect,
        Func<TimeSpan, CancellationToken, Task> delay,
        CancellationToken ct)
    {
        var targets = OutsideTargets(binds);
        if (targets.Count == 0)
            return new OutsideWitnessResult(
                OutsideState.Unknown, "", -1, "no-upstream");
        var attempts = new List<string>();
        var hit = await RoundAsync(targets, connect, attempts, ct)
            .ConfigureAwait(false);
        if (hit is { } first) return Online(first, attempts);
        try
        {
            await delay(
                TimeSpan.FromMilliseconds(Watcher.PingDelayMs), ct)
                .ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            return new OutsideWitnessResult(
                OutsideState.Unknown, "", -1, string.Join(",", attempts));
        }
        attempts.Add(";");
        hit = await RoundAsync(targets, connect, attempts, ct)
            .ConfigureAwait(false);
        if (hit is { } second) return Online(second, attempts);
        var domestic = await connect(
            DomesticHost, DomesticPort,
            TimeSpan.FromMilliseconds(OutsideConnectTimeoutMs), ct)
            .ConfigureAwait(false);
        attempts.Add(
            "domestic=" + (domestic >= 0
                ? domestic.ToString(CultureInfo.InvariantCulture)
                : "fail"));
        return new OutsideWitnessResult(
            domestic >= 0
                ? OutsideState.InternationalDead
                : OutsideState.OfflineDead,
            domestic >= 0 ? DomesticHost : "",
            domestic,
            string.Join(",", attempts));
    }

    /// <summary>
    /// Recovery probe while waiting out a dead verdict: one
    /// sequential round, stop at first success, OR logic. No
    /// usable target answers false and judges nothing; the caller
    /// keeps waiting, it never condemns on a probe.
    /// </summary>
    public static async Task<bool> ProbeOutsideOnceAsync(
        OutsideBinds binds, CancellationToken ct = default)
    {
        var targets = OutsideTargets(binds);
        if (targets.Count == 0) return false;
        var attempts = new List<string>();
        var hit = await RoundAsync(
            targets,
            (host, port, timeout, token) =>
                ConnectOnceAsync(binds, host, port, timeout, token),
            attempts, ct).ConfigureAwait(false);
        return hit is not null;
    }

    public static Task<bool> ProbeOutsideOnceAsync(
        string? bindAddress, CancellationToken ct = default) =>
        ProbeOutsideOnceAsync(OutsideBinds.FromSingle(bindAddress), ct);

    private static OutsideWitnessResult Online(
        (string Target, long LatencyMs) hit, List<string> attempts) =>
        new(
            hit.LatencyMs > OutsideSlowLineMs
                ? OutsideState.OnlineSlow
                : OutsideState.Online,
            hit.Target, hit.LatencyMs, string.Join(",", attempts));

    private static async Task<(string Target, long LatencyMs)?> RoundAsync(
        IReadOnlyList<string> targets,
        Func<string, int, TimeSpan, CancellationToken, Task<long>> connect,
        List<string> attempts, CancellationToken ct)
    {
        // Sequential, stop at first success, never parallel: the
        // founded shape, on every road that calls this.
        foreach (var target in targets)
        {
            var latency = await connect(
                target, DnsPort,
                TimeSpan.FromMilliseconds(OutsideConnectTimeoutMs), ct)
                .ConfigureAwait(false);
            attempts.Add(
                target + "=" + (latency >= 0
                    ? latency.ToString(CultureInfo.InvariantCulture)
                    : "fail"));
            if (latency >= 0) return (target, latency);
        }
        return null;
    }

    /// <summary>
    /// One sequential connect bound to the uplink address of the
    /// target's family; latency ms, or -1. A literal target with
    /// no usable bind of its family fails closed (-1 is never
    /// reached for it: OutsideTargets already dropped it). The
    /// domestic name resolves once, then each family with a
    /// usable bind is tried in turn, IPv4 first, each inside the
    /// same per-connect timeout; named adaptation of Android's
    /// first-resolved-address connect, because Windows resolution
    /// is not bound to the uplink and may answer only the family
    /// this road cannot bind. Resolution itself rides OS routing
    /// (under TUN, the tunnel DNS road); a resolution failure
    /// fails only this split leg, and both split outcomes are
    /// dead-and-wait, never a condemnation difference.
    /// </summary>
    private static async Task<long> ConnectOnceAsync(
        OutsideBinds binds, string host, int port, TimeSpan timeout,
        CancellationToken ct)
    {
        var started = Stopwatch.StartNew();
        try
        {
            List<IPAddress> addresses;
            if (IPAddress.TryParse(host, out var literal))
            {
                addresses = [literal];
            }
            else
            {
                using var dnsDeadline = CancellationTokenSource
                    .CreateLinkedTokenSource(ct);
                dnsDeadline.CancelAfter(timeout);
                var resolved = await Dns.GetHostAddressesAsync(
                    host, dnsDeadline.Token).ConfigureAwait(false);
                // One candidate per bindable family, IPv4 first.
                addresses = [];
                foreach (var v6 in new[] { false, true })
                {
                    var family = v6
                        ? AddressFamily.InterNetworkV6
                        : AddressFamily.InterNetwork;
                    if (!UsableBind(v6 ? binds.IPv6 : binds.IPv4, v6))
                        continue;
                    var pick = resolved.FirstOrDefault(
                        a => a.AddressFamily == family);
                    if (pick is not null) addresses.Add(pick);
                }
                if (addresses.Count == 0) return -1;
            }
            foreach (var address in addresses)
            {
                var v6 = address.AddressFamily ==
                    AddressFamily.InterNetworkV6;
                var bindText = v6 ? binds.IPv6 : binds.IPv4;
                if (!UsableBind(bindText, v6) ||
                    !IPAddress.TryParse(bindText, out var bind))
                    continue;
                try
                {
                    using var socket = new Socket(
                        address.AddressFamily, SocketType.Stream,
                        ProtocolType.Tcp);
                    socket.Bind(new IPEndPoint(bind, 0));
                    using var deadline = CancellationTokenSource
                        .CreateLinkedTokenSource(ct);
                    deadline.CancelAfter(timeout);
                    await socket.ConnectAsync(
                        new IPEndPoint(address, port), deadline.Token)
                        .ConfigureAwait(false);
                    return started.ElapsedMilliseconds;
                }
                catch (Exception ex) when (ex is SocketException
                    or IOException or OperationCanceledException)
                {
                    if (ct.IsCancellationRequested &&
                        ex is OperationCanceledException)
                        throw;
                    // Next family, still sequential.
                }
            }
            return -1;
        }
        catch (Exception ex) when (ex is SocketException or IOException
            or OperationCanceledException)
        {
            if (ct.IsCancellationRequested &&
                ex is OperationCanceledException)
                throw;
            return -1;
        }
    }
}
