// SPDX-License-Identifier: AGPL-3.0-only
// Persistent Xray stats connection, replacing the per-tick
// `xray api statsquery` process spawn.
//
// Founded shape, Xray-core app/stats/command/command.proto:
// service xray.app.stats.command.StatsService, method QueryStats,
// QueryStatsRequest { string pattern = 1; bool reset = 2; },
// QueryStatsResponse { repeated Stat stat = 1; },
// Stat { string name = 1; int64 value = 2; }. The api inbound the
// app builds is a loopback dokodemo-door to the core's own gRPC
// server, the same endpoint `xray api --server=127.0.0.1:<port>`
// dials, so this client speaks plain HTTP/2 prior knowledge (h2c)
// to 127.0.0.1 only. No gRPC package: the wire work is the
// five-byte gRPC frame plus the two protobuf messages above, and
// nothing else of gRPC is needed for one unary call.
//
// Semantics copy the spawn road exactly: pattern empty and reset
// false (every counter, nothing reset), inbound totals filtered
// by tag from inbound>>>tag>>>traffic>>>downlink|uplink names, a
// response with no matching counter reads (0, 0), and any failure
// reads null so the caller keeps the last honest value. One
// HttpClient and one pooled HTTP/2 connection serve every tick;
// a failed query disposes that client and retries once on a fresh
// connection inside the same three-second deadline, which is the
// core-swap case where the pooled connection points at a dead
// core. No process is spawned per tick, so none can leak per tick.
using System.Net;
using System.Net.Http.Headers;
using System.Text;

namespace WayOut.Engine;

public sealed class XrayStatsClient : IDisposable
{
    private const string QueryStatsPath =
        "/xray.app.stats.command.StatsService/QueryStats";
    private const int MaxResponseBytes = 1024 * 1024;
    private static readonly TimeSpan QueryDeadline =
        TimeSpan.FromSeconds(3);

    private readonly Uri _endpoint;
    private readonly Func<HttpMessageHandler> _handlerFactory;
    private readonly SemaphoreSlim _gate = new(1, 1);
    // Client creation and Dispose claim under one lock: a
    // query racing Dispose either creates before the claim
    // (Dispose then captures and closes that client) or sees
    // disposed and creates nothing. No road recreates a client
    // after Dispose has passed, which would leak it forever.
    private readonly object _sync = new();
    private HttpClient? _client;
    private volatile bool _disposed;

    /// <summary>The api port this client is bound to; the owner
    /// recreates the client when the port changes.</summary>
    public int ApiPort { get; private set; }

    public XrayStatsClient(int apiPort)
        : this(EndpointFor(apiPort),
            static () => new SocketsHttpHandler
            {
                UseProxy = false,
                // One connection is the point: ticks reuse it
                // instead of spawning a process or a connection.
                EnableMultipleHttp2Connections = false,
                PooledConnectionLifetime = Timeout.InfiniteTimeSpan,
                PooledConnectionIdleTimeout =
                    Timeout.InfiniteTimeSpan,
                AutomaticDecompression = DecompressionMethods.None,
            })
    {
        ApiPort = apiPort;
    }

    private static Uri EndpointFor(int apiPort)
    {
        if (apiPort is < 1 or > 65535)
            throw new ArgumentOutOfRangeException(nameof(apiPort));
        return new Uri(
            $"http://{EngineConstants.Loopback}:{apiPort}" +
            QueryStatsPath);
    }

    internal XrayStatsClient(
        Uri endpoint, Func<HttpMessageHandler> handlerFactory)
    {
        _endpoint = endpoint;
        ApiPort = endpoint.Port;
        _handlerFactory = handlerFactory;
    }

    /// <summary>Inbound down/up totals for the named tags, the
    /// exact numbers the statsquery spawn returned. Null on any
    /// failure, including cancellation and the deadline.</summary>
    public async Task<(long Down, long Up)?> QueryInboundTotalsAsync(
        IReadOnlyCollection<string> tags,
        CancellationToken ct = default)
    {
        if (tags.Count == 0) return (0, 0);
        using var deadline = CancellationTokenSource
            .CreateLinkedTokenSource(ct);
        deadline.CancelAfter(QueryDeadline);
        try
        {
            await _gate.WaitAsync(deadline.Token)
                .ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            return null;
        }
        try
        {
            if (_disposed) return null;
            // Two attempts at most: the pooled connection, then
            // one fresh connection if it was stale. Both share
            // the one deadline, so a hung core still bounds the
            // tick at three seconds like the spawn road did.
            for (var attempt = 0; attempt < 2; attempt++)
            {
                if (_disposed) return null;
                try
                {
                    var stats = await QueryOnceAsync(deadline.Token)
                        .ConfigureAwait(false);
                    return TotalsOf(stats, tags);
                }
                catch (Exception ex) when (
                    ex is not OperationCanceledException)
                {
                    DropClientLocked();
                    if (deadline.IsCancellationRequested)
                        return null;
                }
                catch (OperationCanceledException)
                {
                    // Deadline or caller cancellation. The pooled
                    // connection may be mid-frame, so it is never
                    // reused after an aborted query.
                    DropClientLocked();
                    return null;
                }
            }
            return null;
        }
        finally
        {
            _gate.Release();
        }
    }

    private async Task<IReadOnlyList<(string Name, long Value)>>
        QueryOnceAsync(CancellationToken ct)
    {
        HttpClient client;
        lock (_sync)
        {
            if (_disposed)
            {
                throw new ObjectDisposedException(
                    nameof(XrayStatsClient));
            }
            if (_client is null)
            {
                var handler = _handlerFactory();
                try
                {
                    _client = new HttpClient(handler,
                        disposeHandler: true)
                    {
                        Timeout = Timeout.InfiniteTimeSpan,
                    };
                }
                catch
                {
                    handler.Dispose();
                    throw;
                }
            }
            client = _client;
        }
        using var request = new HttpRequestMessage(
            HttpMethod.Post, _endpoint)
        {
            Version = HttpVersion.Version20,
            VersionPolicy = HttpVersionPolicy.RequestVersionExact,
            Content = new ByteArrayContent(
                Frame(EncodeQueryStatsRequest("inbound>>>", reset: false))),
        };
        request.Headers.TryAddWithoutValidation("TE", "trailers");
        request.Content.Headers.ContentType =
            new MediaTypeHeaderValue("application/grpc");
        using var response = await client.SendAsync(request,
            HttpCompletionOption.ResponseHeadersRead, ct)
            .ConfigureAwait(false);
        if (response.StatusCode != HttpStatusCode.OK)
            throw new HttpRequestException(
                $"stats query HTTP {(int)response.StatusCode}");
        var body = await ReadCappedAsync(response.Content, ct)
            .ConfigureAwait(false);
        // grpc-status rides the trailers, or the headers on a
        // trailers-only error response. Anything but 0 is a
        // failed query, never a fabricated zero.
        var status = GrpcStatusOf(response);
        if (status is not null and not "0")
            throw new HttpRequestException(
                $"stats query grpc-status {status}");
        return DecodeQueryStatsResponse(body)
            ?? throw new InvalidDataException(
                "stats response is not the QueryStats shape");
    }

    private static string? GrpcStatusOf(HttpResponseMessage response)
    {
        if (response.TrailingHeaders.TryGetValues(
                "grpc-status", out var trailers))
            return trailers.FirstOrDefault();
        if (response.Headers.TryGetValues(
                "grpc-status", out var headers))
            return headers.FirstOrDefault();
        return null;
    }

    private static async Task<byte[]> ReadCappedAsync(
        HttpContent content, CancellationToken ct)
    {
        if (content.Headers.ContentLength is > MaxResponseBytes)
            throw new InvalidDataException("stats response too large");
        await using var stream = await content
            .ReadAsStreamAsync(ct).ConfigureAwait(false);
        using var memory = new MemoryStream();
        var buffer = new byte[16 * 1024];
        int read;
        while ((read = await stream.ReadAsync(buffer, ct)
                   .ConfigureAwait(false)) > 0)
        {
            memory.Write(buffer, 0, read);
            if (memory.Length > MaxResponseBytes)
                throw new InvalidDataException(
                    "stats response too large");
        }
        return memory.ToArray();
    }

    private void DropClientLocked()
    {
        // Capture under the lock, dispose outside it: Dispose
        // racing a query's drop closes the client exactly once,
        // and the query's next creation check sees the claim.
        HttpClient? client;
        lock (_sync)
        {
            client = _client;
            _client = null;
        }
        client?.Dispose();
    }

    public void Dispose()
    {
        // Claim and capture atomically against creation: a
        // query in flight fails into its null road, and no
        // later attempt can recreate a client nobody closes.
        HttpClient? client;
        lock (_sync)
        {
            _disposed = true;
            client = _client;
            _client = null;
        }
        client?.Dispose();
        // The gate is left undisposed on purpose: a query queued
        // on it must wake into its null road, not an
        // ObjectDisposedException, and a SemaphoreSlim whose
        // wait handle was never taken needs no disposal.
    }

    // ---- totals, copied from the statsquery JSON parser ----

    internal static (long Down, long Up) TotalsOf(
        IReadOnlyList<(string Name, long Value)> stats,
        IReadOnlyCollection<string> tags)
    {
        long down = 0, up = 0;
        var seen = false;
        foreach (var (name, value) in stats)
        {
            var parts = name.Split(">>>", StringSplitOptions.None);
            if (parts.Length != 4 || parts[0] != "inbound" ||
                !tags.Contains(parts[1]) || parts[2] != "traffic")
                continue;
            seen = true;
            if (parts[3] == "downlink") down += value;
            else if (parts[3] == "uplink") up += value;
        }
        return seen ? (down, up) : (0, 0);
    }

    // ---- gRPC frame and protobuf, command.proto shapes only ----

    internal static byte[] Frame(byte[] message)
    {
        var framed = new byte[5 + message.Length];
        framed[0] = 0; // not compressed; none is advertised
        framed[1] = (byte)(message.Length >> 24);
        framed[2] = (byte)(message.Length >> 16);
        framed[3] = (byte)(message.Length >> 8);
        framed[4] = (byte)message.Length;
        message.CopyTo(framed, 5);
        return framed;
    }

    internal static byte[] EncodeQueryStatsRequest(
        string pattern, bool reset)
    {
        using var memory = new MemoryStream();
        if (pattern.Length > 0)
        {
            var bytes = Encoding.UTF8.GetBytes(pattern);
            WriteVarint(memory, (1 << 3) | 2);
            WriteVarint(memory, (ulong)bytes.Length);
            memory.Write(bytes, 0, bytes.Length);
        }
        if (reset)
        {
            WriteVarint(memory, (2 << 3) | 0);
            WriteVarint(memory, 1);
        }
        return memory.ToArray();
    }

    private static void WriteVarint(Stream stream, ulong value)
    {
        while (value >= 0x80)
        {
            stream.WriteByte((byte)(value | 0x80));
            value >>= 7;
        }
        stream.WriteByte((byte)value);
    }

    /// <summary>Decode the framed QueryStatsResponse. Null on
    /// any malformed byte: a counter list that cannot be read
    /// whole is never half-trusted.</summary>
    internal static List<(string Name, long Value)>?
        DecodeQueryStatsResponse(byte[] framed)
    {
        // A unary gRPC reply carries exactly one message frame;
        // an empty body is a broken reply, never zero counters.
        if (framed.Length == 0) return null;
        var stats = new List<(string, long)>();
        var offset = 0;
        while (offset < framed.Length)
        {
            if (framed.Length - offset < 5) return null;
            if (framed[offset] != 0) return null; // compressed
            var length = (framed[offset + 1] << 24) |
                         (framed[offset + 2] << 16) |
                         (framed[offset + 3] << 8) |
                         framed[offset + 4];
            offset += 5;
            if (length < 0 || length > framed.Length - offset)
                return null;
            var reader = new ProtoReader(framed, offset, length);
            while (!reader.AtEnd)
            {
                if (!reader.ReadTag(out var field, out var wire))
                    return null;
                if (field == 1 && wire == 2)
                {
                    if (!reader.ReadBytes(out var statBytes))
                        return null;
                    var stat = DecodeStat(statBytes);
                    if (stat is null) return null;
                    stats.Add(stat.Value);
                }
                else if (!reader.Skip(wire))
                {
                    return null;
                }
            }
            offset += length;
        }
        return stats;
    }

    private static (string Name, long Value)? DecodeStat(byte[] bytes)
    {
        var reader = new ProtoReader(bytes, 0, bytes.Length);
        var name = "";
        long value = 0;
        while (!reader.AtEnd)
        {
            if (!reader.ReadTag(out var field, out var wire))
                return null;
            if (field == 1 && wire == 2)
            {
                if (!reader.ReadBytes(out var nameBytes))
                    return null;
                name = Encoding.UTF8.GetString(nameBytes);
            }
            else if (field == 2 && wire == 0)
            {
                if (!reader.ReadVarint(out var raw)) return null;
                value = unchecked((long)raw);
            }
            else if (!reader.Skip(wire))
            {
                return null;
            }
        }
        return (name, value);
    }

    private sealed class ProtoReader(byte[] bytes, int start, int length)
    {
        private int _pos = start;
        private readonly int _end = start + length;

        public bool AtEnd => _pos >= _end;

        public bool ReadVarint(out ulong value)
        {
            value = 0;
            for (var i = 0; i < 10; i++)
            {
                if (_pos >= _end) return false;
                var b = bytes[_pos++];
                if (i == 9 && b > 1) return false; // overflows 64 bits
                value |= (ulong)(b & 0x7F) << (7 * i);
                if ((b & 0x80) == 0) return true;
            }
            return false;
        }

        public bool ReadTag(out int field, out int wire)
        {
            field = 0;
            wire = 0;
            if (!ReadVarint(out var tag) || tag == 0 ||
                tag > int.MaxValue)
                return false;
            field = (int)(tag >> 3);
            wire = (int)(tag & 7);
            return field > 0;
        }

        public bool ReadBytes(out byte[] value)
        {
            value = Array.Empty<byte>();
            if (!ReadVarint(out var length) ||
                length > (ulong)(_end - _pos))
                return false;
            value = bytes.AsSpan(_pos, (int)length).ToArray();
            _pos += (int)length;
            return true;
        }

        public bool Skip(int wire)
        {
            switch (wire)
            {
                case 0:
                    return ReadVarint(out _);
                case 1:
                    return Advance(8);
                case 2:
                    return ReadBytes(out _);
                case 5:
                    return Advance(4);
                default:
                    return false;
            }
        }

        private bool Advance(int count)
        {
            if (_end - _pos < count) return false;
            _pos += count;
            return true;
        }
    }
}
