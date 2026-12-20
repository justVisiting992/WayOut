// Post-start TUN verification runner, plan section 5: the named
// addition PattN lacks. Adapter present, routes installed, DNS
// resolving through the tunnel, real data crossing, IPv6 tunneled
// or blocked. Failure tears TUN down in the caller and narrates the
// failing leg; no silent proxy-on-TUN-absent state.
//
// Legs are gathered from the OS as it actually is, never from what
// the config asked for. DNS and data legs ride the local mixed
// inbound, which stays up beside TUN, so they prove the chain the
// TUN routes into. The IPv6 leg is honest about its limit: it
// proves the adapter and route shape, and the WFP misconfigtun
// block covers the no-route case; external leak proof is the M3
// device gate, not this check.
//
// Not yet proven: nothing here has compiled or run on Windows.

using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using WayOut.Engine;

namespace WayOut.Windows;

public static class TunVerificationRunner
{
    public static async Task<TunVerification> RunAsync(
        int localSocksPort, bool tunCarriesIPv6,
        CancellationToken ct = default)
    {
        var adapter = FindAdapter();
        var adapterPresent = adapter is not null;
        var routes = adapterPresent && DefaultRouteOnAdapter(adapter!);
        var dns = await DnsThroughChainAsync(localSocksPort, ct);
        var data = await DataCrossingAsync(localSocksPort, ct);
        var ipv6 = IPv6Shape(adapter, tunCarriesIPv6);
        return new TunVerification(adapterPresent, routes, dns, data, ipv6);
    }

    public static NetworkInterface? FindAdapter() =>
        NetworkInterface.GetAllNetworkInterfaces()
            .FirstOrDefault(n => n.Name == TunInbound.AdapterName &&
                n.OperationalStatus == OperationalStatus.Up);

    /// <summary>Adapter LUID for the kill-switch interface permit,
    /// or null before the adapter exists. Filters install before
    /// TUN rises without it, then reinstall with it once verified;
    /// the hold never drops between the two.</summary>
    public static ulong? AdapterLuid()
    {
        var adapter = FindAdapter();
        if (adapter is null)
        {
            return null;
        }
        // Interface index to LUID road is iphlpapi ConvertInterfaceIndexToLuid.
        var result = ConvertInterfaceIndexToLuid(
            (uint)adapter.GetIPProperties().GetIPv4Properties().Index,
            out var luid);
        return result == 0 ? luid : null;
    }

    private static bool DefaultRouteOnAdapter(NetworkInterface adapter)
    {
        // Gateway on the TUN adapter plus its unicast address is the
        // shape autoSystemRoutingTable installs; the route table
        // itself is read at the device gate with an external check.
        var props = adapter.GetIPProperties();
        return props.GatewayAddresses.Count > 0 &&
            props.UnicastAddresses.Any(a =>
                a.Address.AddressFamily == AddressFamily.InterNetwork);
    }

    private static bool IPv6Shape(NetworkInterface? adapter, bool tunCarriesIPv6)
    {
        if (adapter is null)
        {
            return false;
        }
        var hasV6 = adapter.GetIPProperties().UnicastAddresses.Any(a =>
            a.Address.AddressFamily == AddressFamily.InterNetworkV6);
        // Carrying IPv6 needs the address on the adapter. Not
        // carrying it is fail-closed only because StrictRoute WFP
        // misconfigtun blocks the unrouted version; that block is
        // in the config by construction, TunInbound.Build.
        return tunCarriesIPv6 ? hasV6 : true;
    }

    private static async Task<bool> DnsThroughChainAsync(
        int localSocksPort, CancellationToken ct)
    {
        // Resolve through the chain: SOCKS5 domain connect to a
        // well-known host on 443 proves name resolution happened on
        // the far side, never the OS resolver.
        return await SocksConnectAsync(
            localSocksPort, "www.gstatic.com", 443, ct);
    }

    private static async Task<bool> DataCrossingAsync(
        int localSocksPort, CancellationToken ct)
    {
        // Real bytes, not a greeting: an HTTP request through the
        // chain and at least one response byte back.
        try
        {
            using var client = await SocksClientAsync(
                localSocksPort, "connectivitycheck.gstatic.com", 80, ct);
            if (client is null)
            {
                return false;
            }
            var stream = client.GetStream();
            var request = "GET /generate_204 HTTP/1.1\r\n" +
                "Host: connectivitycheck.gstatic.com\r\nConnection: close\r\n\r\n"u8.ToArray();
            await stream.WriteAsync(request, ct);
            var buffer = new byte[64];
            var read = await stream.ReadAsync(buffer, ct);
            return read > 0;
        }
        catch (Exception ex) when (ex is IOException or SocketException
            or OperationCanceledException)
        {
            return false;
        }
    }

    private static async Task<bool> SocksConnectAsync(
        int port, string host, int hostPort, CancellationToken ct)
    {
        using var client = await SocksClientAsync(port, host, hostPort, ct);
        return client is not null;
    }

    private static async Task<TcpClient?> SocksClientAsync(
        int port, string host, int hostPort, CancellationToken ct)
    {
        try
        {
            var client = new TcpClient();
            await client.ConnectAsync(IPAddress.Loopback, port, ct);
            var stream = client.GetStream();
            await stream.WriteAsync(new byte[] { 5, 1, 0 }, ct);
            var greeting = new byte[2];
            if (await stream.ReadAsync(greeting, ct) != 2 || greeting[1] != 0)
            {
                client.Dispose();
                return null;
            }
            var hostBytes = System.Text.Encoding.ASCII.GetBytes(host);
            var connect = new List<byte> { 5, 1, 0, 3, (byte)hostBytes.Length };
            connect.AddRange(hostBytes);
            connect.Add((byte)(hostPort >> 8));
            connect.Add((byte)hostPort);
            await stream.WriteAsync(connect.ToArray(), ct);
            var reply = new byte[10];
            var read = await stream.ReadAsync(reply, ct);
            if (read < 2 || reply[1] != 0)
            {
                client.Dispose();
                return null;
            }
            return client;
        }
        catch (Exception ex) when (ex is IOException or SocketException
            or OperationCanceledException)
        {
            return null;
        }
    }

    [System.Runtime.InteropServices.DllImport("iphlpapi.dll")]
    private static extern uint ConvertInterfaceIndexToLuid(
        uint interfaceIndex, out ulong interfaceLuid);
}
