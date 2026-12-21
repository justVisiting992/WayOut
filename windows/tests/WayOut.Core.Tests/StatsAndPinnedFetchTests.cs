// SPDX-License-Identifier: AGPL-3.0-only
// Persistent stats connection and pinned fetch tests: fake
// transport and loopback only, no cores, no live DNS, no public
// dial. The resolver and connector seams prove the rebinding
// shape: resolve once, screen, dial only the screened answer.
using System.Net;
using System.Net.Sockets;
using System.Text;
using WayOut.Engine;
using Xunit;

namespace WayOut.Core.Tests;

public class StatsAndPinnedFetchTests
{
    // ---- stats wire shape ----

    private static byte[] Varint(ulong value)
    {
        using var memory = new MemoryStream();
        while (value >= 0x80)
        {
            memory.WriteByte((byte)(value | 0x80));
            value >>= 7;
        }
        memory.WriteByte((byte)value);
        return memory.ToArray();
    }

    private static byte[] FieldBytes(int field, byte[] payload) =>
        Varint((ulong)((field << 3) | 2))
            .Concat(Varint((ulong)payload.Length))
            .Concat(payload).ToArray();

    private static byte[] Stat(string name, long value) =>
        FieldBytes(1, Encoding.UTF8.GetBytes(name))
            .Concat(Varint((2 << 3) | 0))
            .Concat(Varint(unchecked((ulong)value))).ToArray();

    private static byte[] StatsResponse(
        params (string Name, long Value)[] stats) =>
        XrayStatsClient.Frame(stats
            .SelectMany(stat => FieldBytes(1, Stat(stat.Name, stat.Value)))
            .ToArray());

    [Fact]
    public void StatsRequestIsEmptyPatternNoReset()
    {
        // The statsquery spawn sent no pattern and no reset flag;
        // the persistent road sends the identical message.
        Assert.Equal(Array.Empty<byte>(),
            XrayStatsClient.EncodeQueryStatsRequest("", reset: false));
        Assert.Equal(
            new byte[] { 0, 0, 0, 0, 0 },
            XrayStatsClient.Frame(
                XrayStatsClient.EncodeQueryStatsRequest("", false)));
        var patterned = XrayStatsClient.EncodeQueryStatsRequest(
            "inbound>>>", reset: true);
        Assert.Equal(0x0A, patterned[0]);
        Assert.Equal(0x10, patterned[^2]);
        Assert.Equal(1, patterned[^1]);
    }

    [Fact]
    public void StatsTotalsKeepSpawnSemantics()
    {
        var framed = StatsResponse(
            ("inbound>>>socks-in>>>traffic>>>downlink", 123),
            ("inbound>>>socks-in>>>traffic>>>uplink", 45),
            ("inbound>>>other>>>traffic>>>downlink", 999),
            ("outbound>>>exit-out>>>traffic>>>downlink", 777));
        var stats = XrayStatsClient.DecodeQueryStatsResponse(framed);
        Assert.NotNull(stats);
        Assert.Equal((123L, 45L),
            XrayStatsClient.TotalsOf(stats!, new[] { "socks-in" }));
        // No matching counter reads (0, 0), as the JSON parser did.
        Assert.Equal((0L, 0L),
            XrayStatsClient.TotalsOf(stats!, new[] { "tun-in" }));
        var empty = XrayStatsClient.DecodeQueryStatsResponse(
            XrayStatsClient.Frame(Array.Empty<byte>()));
        Assert.NotNull(empty);
        Assert.Equal((0L, 0L),
            XrayStatsClient.TotalsOf(empty!, new[] { "socks-in" }));
    }

    [Fact]
    public void StatsMalformedResponseIsRefusedWhole()
    {
        Assert.Null(XrayStatsClient.DecodeQueryStatsResponse(
            new byte[] { 0, 0, 0 }));
        Assert.Null(XrayStatsClient.DecodeQueryStatsResponse(
            new byte[] { 1, 0, 0, 0, 0 })); // compressed flag
        Assert.Null(XrayStatsClient.DecodeQueryStatsResponse(
            new byte[] { 0, 0, 0, 0, 9, 0x0A })); // short frame
        Assert.Null(XrayStatsClient.DecodeQueryStatsResponse(
            XrayStatsClient.Frame(new byte[] { 0x0A, 0x05, 0x01 })));
        // Empty body is no gRPC message at all, not zero.
        Assert.Null(XrayStatsClient.DecodeQueryStatsResponse(
            Array.Empty<byte>()));
    }

    private sealed class FakeStatsHandler(
        Queue<Func<HttpResponseMessage>> replies)
        : HttpMessageHandler
    {
        public int Requests;
        public string? LastPath;
        public Version? LastVersion;
        public string? LastContentType;
        public byte[]? LastBody;

        protected override async Task<HttpResponseMessage> SendAsync(
            HttpRequestMessage request, CancellationToken ct)
        {
            Requests++;
            LastPath = request.RequestUri?.AbsolutePath;
            LastVersion = request.Version;
            LastContentType =
                request.Content?.Headers.ContentType?.MediaType;
            LastBody = request.Content is null
                ? null
                : await request.Content.ReadAsByteArrayAsync(ct);
            return replies.Dequeue()();
        }
    }

    private static HttpResponseMessage GrpcReply(
        byte[] framed, string status = "0")
    {
        var response = new HttpResponseMessage(HttpStatusCode.OK)
        {
            Content = new ByteArrayContent(framed),
        };
        response.TrailingHeaders.Add("grpc-status", status);
        return response;
    }

    [Fact]
    public async Task StatsClientReusesOneConnectionAcrossTicks()
    {
        var framed = StatsResponse(
            ("inbound>>>socks-in>>>traffic>>>downlink", 10),
            ("inbound>>>socks-in>>>traffic>>>uplink", 4));
        var handler = new FakeStatsHandler(new Queue<
            Func<HttpResponseMessage>>(new Func<HttpResponseMessage>[]
            {
                () => GrpcReply(framed),
                () => GrpcReply(framed),
            }));
        var factoryCalls = 0;
        using var client = new XrayStatsClient(
            new Uri("http://127.0.0.1:19090" +
                    "/xray.app.stats.command.StatsService/QueryStats"),
            () =>
            {
                factoryCalls++;
                return handler;
            });
        Assert.Equal((10L, 4L), await client.QueryInboundTotalsAsync(
            new[] { "socks-in" }));
        Assert.Equal((10L, 4L), await client.QueryInboundTotalsAsync(
            new[] { "socks-in" }));
        Assert.Equal(1, factoryCalls);
        Assert.Equal(2, handler.Requests);
        Assert.Equal(
            "/xray.app.stats.command.StatsService/QueryStats",
            handler.LastPath);
        Assert.Equal(HttpVersion.Version20, handler.LastVersion);
        Assert.Equal("application/grpc", handler.LastContentType);
        Assert.Equal(new byte[] { 0, 0, 0, 0, 0 }, handler.LastBody);
    }

    [Fact]
    public async Task StatsClientRecreatesOnceAfterStaleConnection()
    {
        var framed = StatsResponse(
            ("inbound>>>tun-in>>>traffic>>>downlink", 7),
            ("inbound>>>tun-in>>>traffic>>>uplink", 1));
        var handlers = new Queue<HttpMessageHandler>(new[]
        {
            (HttpMessageHandler)new FakeStatsHandler(new Queue<
                Func<HttpResponseMessage>>(
                new Func<HttpResponseMessage>[]
                {
                    () => throw new HttpRequestException("stale"),
                })),
            new FakeStatsHandler(new Queue<Func<HttpResponseMessage>>(
                new Func<HttpResponseMessage>[]
                {
                    () => GrpcReply(framed, status: "14"),
                    () => GrpcReply(framed),
                })),
        });
        using var client = new XrayStatsClient(
            new Uri("http://127.0.0.1:19091" +
                    "/xray.app.stats.command.StatsService/QueryStats"),
            () => handlers.Dequeue());
        // First query: stale connection fails, fresh one answers
        // grpc-status 14 inside the same tick, so null, and the
        // failed client is dropped rather than reused.
        Assert.Null(await client.QueryInboundTotalsAsync(
            new[] { "tun-in" }));
        Assert.Empty(handlers);
    }

    // ---- private classification, Android spellings ----

    [Theory]
    [InlineData("127.0.0.1", true)]
    [InlineData("127.1", true)]
    [InlineData("2130706433", true)]
    [InlineData("0x7f000001", true)]
    [InlineData("0177.0.0.1", true)]
    [InlineData("10.0.0.5", true)]
    [InlineData("172.16.0.1", true)]
    [InlineData("172.32.0.1", false)]
    [InlineData("192.168.1.1", true)]
    [InlineData("169.254.1.1", true)]
    [InlineData("100.64.0.1", true)]
    [InlineData("198.51.100.1", true)]
    [InlineData("8.8.8.8", false)]
    [InlineData("localhost", true)]
    [InlineData("panel.local", true)]
    [InlineData("nas", true)]
    [InlineData("sub.example.com", false)]
    [InlineData("::1", true)]
    [InlineData("fe80::1", true)]
    [InlineData("fd00::1", true)]
    [InlineData("::ffff:7f00:1", true)]
    [InlineData("::ffff:808:808", false)]
    [InlineData("64:ff9b::a00:1", true)]
    [InlineData("64:ff9b::808:808", false)]
    // Local-use NAT64 /48 embeds at groups 3 and 4; a public
    // suffix must not launder a private embedding.
    [InlineData("64:ff9b:1:7f00:1:0:808:808", true)]
    [InlineData("64:ff9b:1:808:808::", false)]
    [InlineData("2002:7f00:1::", true)]
    [InlineData("2606:4700:4700::1111", false)]
    public void PrivateHostSpellings(string host, bool expected) =>
        Assert.Equal(expected, PinnedFetcher.IsPrivateHost(host));

    [Fact]
    public void PrivateAddressEmbeddings()
    {
        Assert.True(PinnedFetcher.IsPrivateAddress(
            IPAddress.Parse("::ffff:10.0.0.1")));
        Assert.False(PinnedFetcher.IsPrivateAddress(
            IPAddress.Parse("::ffff:8.8.8.8")));
        Assert.True(PinnedFetcher.IsPrivateAddress(
            IPAddress.Parse("0.0.0.0")));
        Assert.False(PinnedFetcher.IsPrivateAddress(
            IPAddress.Parse("93.184.216.34")));
    }

    [Fact]
    public void RedirectJudgement()
    {
        var https = new Uri("https://sub.example.com/sub");
        Assert.True(PinnedFetcher.RedirectRefused(https,
            new Uri("http://sub.example.com/sub"), false));
        Assert.True(PinnedFetcher.RedirectRefused(https,
            new Uri("https://127.0.0.1/admin"), false));
        Assert.False(PinnedFetcher.RedirectRefused(https,
            new Uri("https://127.0.0.1/admin"), allowPrivate: true));
        Assert.False(PinnedFetcher.RedirectRefused(https,
            new Uri("https://other.example.com/sub"), false));
    }

    // ---- pinned fetch over a loopback fake server ----

    private sealed class FakeServer : IDisposable
    {
        private readonly TcpListener _listener =
            new(IPAddress.Loopback, 0);
        private readonly Queue<string> _responses;
        private readonly CancellationTokenSource _stop = new();
        private readonly Task _loop;

        public FakeServer(params string[] responses)
        {
            _responses = new Queue<string>(responses);
            _listener.Start();
            Port = ((IPEndPoint)_listener.LocalEndpoint).Port;
            _loop = Task.Run(RunAsync);
        }

        public int Port { get; }
        public List<string> Requests { get; } = new();

        private async Task RunAsync()
        {
            try
            {
                while (!_stop.IsCancellationRequested)
                {
                    using var client = await _listener
                        .AcceptTcpClientAsync(_stop.Token);
                    await using var stream = client.GetStream();
                    var request = new StringBuilder();
                    var buffer = new byte[4096];
                    while (!request.ToString()
                               .Contains("\r\n\r\n"))
                    {
                        var read = await stream.ReadAsync(
                            buffer, _stop.Token);
                        if (read == 0) break;
                        request.Append(
                            Encoding.ASCII.GetString(buffer, 0, read));
                    }
                    lock (Requests) Requests.Add(request.ToString());
                    var response = _responses.Count > 0
                        ? _responses.Dequeue()
                        : "HTTP/1.1 500 No\r\nContent-Length: 0\r\n" +
                          "Connection: close\r\n\r\n";
                    var bytes = Encoding.ASCII.GetBytes(response);
                    await stream.WriteAsync(bytes, _stop.Token);
                }
            }
            catch (Exception ex) when (
                ex is OperationCanceledException or SocketException or
                    ObjectDisposedException or IOException)
            {
            }
        }

        public void Dispose()
        {
            _stop.Cancel();
            _listener.Stop();
            _loop.Wait(TimeSpan.FromSeconds(5));
            _stop.Dispose();
        }
    }

    private static string Ok(string body) =>
        "HTTP/1.1 200 OK\r\n" +
        $"Content-Length: {Encoding.ASCII.GetByteCount(body)}\r\n" +
        "Connection: close\r\n\r\n" + body;

    private static string Redirect(string location) =>
        "HTTP/1.1 302 Found\r\n" +
        $"Location: {location}\r\nContent-Length: 0\r\n" +
        "Connection: close\r\n\r\n";

    private sealed class FetchRig(FakeServer server)
    {
        public List<IReadOnlyList<IPAddress>> Pinned { get; } = new();
        public int ResolverCalls;

        public PinnedFetchOptions Options(
            Func<string, IPAddress[]> resolve) => new()
            {
                Timeout = TimeSpan.FromSeconds(10),
                UserAgent = "v2rayNG/WayOut",
                Resolver = (host, _) =>
                {
                    ResolverCalls++;
                    return Task.FromResult(resolve(host));
                },
                Connector = async (addresses, _, ct) =>
                {
                    Pinned.Add(addresses);
                    var client = new TcpClient();
                    await client.ConnectAsync(
                        IPAddress.Loopback, server.Port, ct);
                    return client.GetStream();
                },
            };
    }

    [Fact]
    public async Task RebindingNameIsResolvedOnceAndPinned()
    {
        using var server = new FakeServer(Ok("vless://x"));
        var rig = new FetchRig(server);
        var answers = new Queue<IPAddress[]>(new[]
        {
            new[] { IPAddress.Parse("93.184.216.34") },
            new[] { IPAddress.Parse("127.0.0.1") },
        });
        var result = await PinnedFetcher.FetchAsync(
            "http://sub.example.com/sub",
            rig.Options(_ => answers.Dequeue()));
        Assert.NotNull(result);
        Assert.Equal("vless://x", result!.BodyText);
        Assert.Equal(1, rig.ResolverCalls);
        Assert.Single(rig.Pinned);
        Assert.Equal(IPAddress.Parse("93.184.216.34"),
            rig.Pinned[0][0]);
        Assert.Contains("Host: sub.example.com",
            server.Requests[0]);
    }

    [Fact]
    public async Task MixedPublicPrivateAnswerIsRefusedWhole()
    {
        using var server = new FakeServer(Ok("never"));
        var rig = new FetchRig(server);
        var result = await PinnedFetcher.FetchAsync(
            "http://sub.example.com/sub",
            rig.Options(_ => new[]
            {
                IPAddress.Parse("93.184.216.34"),
                IPAddress.Parse("10.0.0.1"),
            }));
        Assert.Null(result);
        Assert.Empty(rig.Pinned);
        Assert.Empty(server.Requests);
    }

    [Fact]
    public async Task PublicRedirectIntoPrivateIsRefused()
    {
        using var server = new FakeServer(
            Redirect("http://127.0.0.1/admin"), Ok("never"));
        var rig = new FetchRig(server);
        var result = await PinnedFetcher.FetchAsync(
            "http://sub.example.com/sub",
            rig.Options(_ => new[]
                { IPAddress.Parse("93.184.216.34") }));
        Assert.Null(result);
        Assert.Single(rig.Pinned);
        Assert.Single(server.Requests);
    }

    [Fact]
    public async Task RedirectNameResolvingPrivateIsRefused()
    {
        using var server = new FakeServer(
            Redirect("http://other.example.com/sub"), Ok("never"));
        var rig = new FetchRig(server);
        var result = await PinnedFetcher.FetchAsync(
            "http://sub.example.com/sub",
            rig.Options(host => host.StartsWith("other")
                ? new[] { IPAddress.Parse("192.168.1.1") }
                : new[] { IPAddress.Parse("93.184.216.34") }));
        Assert.Null(result);
        Assert.Equal(2, rig.ResolverCalls);
        Assert.Single(rig.Pinned);
        Assert.Single(server.Requests);
    }

    [Fact]
    public async Task UserEnteredLanSubscriptionStands()
    {
        using var server = new FakeServer(
            Redirect("http://192.168.1.5:8080/sub"), Ok("lan-body"));
        var rig = new FetchRig(server);
        var result = await PinnedFetcher.FetchAsync(
            $"http://127.0.0.1:{server.Port}/sub",
            rig.Options(_ => throw new InvalidOperationException(
                "literal hosts never reach DNS")));
        Assert.NotNull(result);
        Assert.Equal("lan-body", result!.BodyText);
        Assert.Equal(0, rig.ResolverCalls);
        Assert.Equal(2, rig.Pinned.Count);
        Assert.Equal(IPAddress.Parse("192.168.1.5"),
            rig.Pinned[1][0]);
    }

    [Fact]
    public async Task EmbeddedAuthStaysSameOrigin()
    {
        using var server = new FakeServer(
            Redirect("/next"), Ok("same"),
            Redirect("http://other.example.com/next"), Ok("cross"));
        var rig = new FetchRig(server);
        var options = rig.Options(_ => new[]
            { IPAddress.Parse("93.184.216.34") });
        var same = await PinnedFetcher.FetchAsync(
            "http://user:pass@sub.example.com/sub", options);
        var cross = await PinnedFetcher.FetchAsync(
            "http://user:pass@sub.example.com/sub", options);
        Assert.Equal("same", same!.BodyText);
        Assert.Equal("cross", cross!.BodyText);
        Assert.Contains("Authorization: Basic dXNlcjpwYXNz",
            server.Requests[0]);
        Assert.Contains("Authorization: Basic dXNlcjpwYXNz",
            server.Requests[1]);
        Assert.Contains("Authorization: Basic dXNlcjpwYXNz",
            server.Requests[2]);
        Assert.DoesNotContain("Authorization", server.Requests[3]);
    }

    [Fact]
    public async Task OversizeBodyIsRefused()
    {
        using var server = new FakeServer(Ok("hello world"));
        var rig = new FetchRig(server);
        var options = rig.Options(_ => new[]
            { IPAddress.Parse("93.184.216.34") });
        var capped = new PinnedFetchOptions
        {
            Timeout = options.Timeout,
            MaxBodyBytes = 4,
            Resolver = options.Resolver,
            Connector = options.Connector,
        };
        Assert.Null(await PinnedFetcher.FetchAsync(
            "http://sub.example.com/sub", capped));
    }
}
