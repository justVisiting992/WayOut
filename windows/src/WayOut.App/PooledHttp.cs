// SPDX-License-Identifier: AGPL-3.0-only
// Pooled HttpClient for the direct roads only. The founded
// .NET road is one long-lived handler with a bounded pooled
// connection lifetime, so DNS changes are picked up and
// sockets are not churned per call. The SOCKS roads are
// deliberately not pooled: a pooled connection through the
// serving SOCKS rides the exit it was opened through, so
// reusing it after an exit switch would report the old
// exit's facts, mask a ghost entry, or fetch beside the new
// chain. Those callers keep one handler per call, disposed
// with it; loopback SOCKS sockets are cheap. PinnedFetcher
// likewise never pools, pooling would defeat the pin.
using System.Net;

namespace WayOut.App;

internal static class PooledHttp
{
    private static readonly SocketsHttpHandler DirectHandler = new()
    {
        UseProxy = false,
        AllowAutoRedirect = false,
        AutomaticDecompression =
            DecompressionMethods.GZip | DecompressionMethods.Deflate,
        PooledConnectionLifetime = TimeSpan.FromMinutes(2),
        PooledConnectionIdleTimeout = TimeSpan.FromMinutes(1),
        MaxConnectionsPerServer = 4,
        ConnectTimeout = TimeSpan.FromSeconds(15),
    };

    /// <summary>Direct, no system proxy, no redirects. The
    /// caller bounds the call with its own deadline token;
    /// this client never times out on its own.</summary>
    public static readonly HttpClient Direct =
        new(DirectHandler, disposeHandler: false)
        {
            Timeout = Timeout.InfiniteTimeSpan,
        };

    private static readonly SocketsHttpHandler
        DirectRedirectHandler = new()
    {
        UseProxy = false,
        // Geo data rides GitHub release downloads, which
        // redirect to the asset host; five hops, https only
        // is the caller's final-scheme check.
        AllowAutoRedirect = true,
        MaxAutomaticRedirections = 5,
        AutomaticDecompression = DecompressionMethods.None,
        PooledConnectionLifetime = TimeSpan.FromMinutes(2),
        PooledConnectionIdleTimeout = TimeSpan.FromMinutes(1),
        MaxConnectionsPerServer = 4,
        ConnectTimeout = TimeSpan.FromSeconds(15),
    };

    public static readonly HttpClient DirectRedirect =
        new(DirectRedirectHandler, disposeHandler: false)
        {
            Timeout = Timeout.InfiniteTimeSpan,
        };
}
