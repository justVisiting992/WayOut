// Post-start TUN verification runner, plan section 5: the named
// addition PattN lacks. Adapter present, routes installed, DNS
// resolving through the tunnel, real data crossing, IPv6 tunneled
// or blocked. Failure tears TUN down in the caller and narrates the
// failing leg; no silent proxy-on-TUN-absent state.
//
// Legs are gathered from the OS as it actually is, never from what
// the config asked for, and every leg carries its own timeout so a
// blackholed road fails in seconds instead of hanging the connect
// narration. Routes read the real IPv4 forwarding table. DNS sends
// a real query packet through OS routing (with the kill switch up,
// that packet crosses the TUN or is blocked, it cannot leak direct)
// and also proves name resolution through the chain by SOCKS
// domain connect. Data crosses twice: an HTTP request over OS
// routing, which only works if the TUN data plane carries it, with
// the response status checked, not just a byte count.
//
// Honest limits, device proof owed: from inside the process there
// is no proof the OS resolver service itself used the tunnel for
// its own queries, and no proof IPv6 cannot leak on a road shape
// this machine does not have. Those are the M3 device gate with an
// external leak check. The IPv6 leg here proves adapter shape; the
// WFP v6 block filter and StrictRoute misconfigtun are the
// fail-closed mechanism behind it.
//
// Not yet proven: nothing here has compiled or run on Windows.

using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Text;
using WayOut.Engine;

namespace WayOut.Windows;

public static class TunVerificationRunner
{
    private static readonly TimeSpan AdapterTimeout = TimeSpan.FromSeconds(10);
    private static readonly TimeSpan DnsTimeout = TimeSpan.FromSeconds(6);
    private static readonly TimeSpan DataTimeout = TimeSpan.FromSeconds(8);

    public static async Task<TunVerification> RunAsync(
        int localSocksPort, bool tunCarriesIPv6,
        CancellationToken ct = default)
    {
        var adapter = await WaitForAdapterAsync(ct);
        var adapterPresent = adapter is not null;
        var routes = adapterPresent && DefaultRouteOnAdapter(adapter!);
        var dns = await WithTimeout(
            token => DnsLegAsync(localSocksPort, token), DnsTimeout, ct);
        var data = await WithTimeout(
            token => DataCrossingAsync(localSocksPort, token), DataTimeout, ct);
        var ipv6 = IPv6Shape(adapter, tunCarriesIPv6);
        return new TunVerification(adapterPresent, routes, dns, data, ipv6);
    }

    private static async Task<bool> WithTimeout(
        Func<CancellationToken, Task<bool>> leg,
        TimeSpan timeout, CancellationToken ct)
    {
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(timeout);
        try
        {
            return await leg(cts.Token);
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            return false;
        }
    }

    public static NetworkInterface? FindAdapter() =>
        NetworkInterface.GetAllNetworkInterfaces()
            .FirstOrDefault(n => n.Name == TunInbound.AdapterName &&
                n.OperationalStatus == OperationalStatus.Up);

    private static async Task<NetworkInterface?> WaitForAdapterAsync(
        CancellationToken ct)
    {
        // The adapter can lag the core start by a beat; poll with a
        // bound instead of one look that races it.
        var deadline = DateTimeOffset.UtcNow + AdapterTimeout;
        while (true)
        {
            var adapter = FindAdapter();
            if (adapter is not null || DateTimeOffset.UtcNow >= deadline)
            {
                return adapter;
            }
            await Task.Delay(250, ct);
        }
    }

    /// <summary>Adapter LUID for the kill-switch interface permit,
    /// or null before the adapter exists. Filters install before
    /// TUN rises without it, then reinstall with it once verified;
    /// the hold never drops between the two. The helper calls this
    /// itself rather than trusting a caller-supplied LUID.</summary>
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

    /// <summary>The physical uplink adapter name for the TUN
    /// config egress bind: the lowest-metric default route whose
    /// interface is up and is not xray_tun. Before TUN rises that
    /// is the real road; on a core restart the TUN default route
    /// may still linger at the lowest metric, so it is skipped
    /// and the next default route names the uplink. Null when no
    /// such route exists: the caller refuses TUN rather than
    /// build a config whose egress loops into the tunnel.</summary>
    public static string? PhysicalUplinkInterfaceName()
    {
        var byIndex = new Dictionary<int, string>();
        foreach (var adapter in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (adapter.OperationalStatus != OperationalStatus.Up ||
                adapter.NetworkInterfaceType == NetworkInterfaceType.Loopback)
            {
                continue;
            }
            try
            {
                var index = adapter.GetIPProperties()
                    .GetIPv4Properties().Index;
                byIndex[index] = adapter.Name;
            }
            catch (NetworkInformationException)
            {
                // No IPv4 on this adapter; it cannot carry the
                // IPv4 default route the bind names.
            }
        }
        return PickPhysicalInterface(DefaultRoutes(), byIndex);
    }

    /// <summary>The real LAN IPv4 address on the physical uplink
    /// interface, for the LAN sharing panel: other devices dial
    /// this address, never the 0.0.0.0 bind wildcard. Null when
    /// the uplink has no usable IPv4 address; the caller narrates
    /// that instead of showing a wildcard as if it were an
    /// address.</summary>
    public static string? PhysicalUplinkAddress()
    {
        var name = PhysicalUplinkInterfaceName();
        if (name is null)
        {
            return null;
        }
        foreach (var adapter in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (!string.Equals(adapter.Name, name,
                    StringComparison.OrdinalIgnoreCase) ||
                adapter.OperationalStatus != OperationalStatus.Up)
            {
                continue;
            }
            var addresses = adapter.GetIPProperties().UnicastAddresses
                .Select(a => a.Address)
                .Where(a => a.AddressFamily == AddressFamily.InterNetwork)
                .Select(a => a.ToString())
                .ToList();
            return PickLanAddress(addresses);
        }
        return null;
    }

    /// <summary>Pure LAN address pick, tests pin it: first private
    /// IPv4 wins; loopback, link-local and the wildcard are
    /// never shown as a dialable address. The adapter itself is
    /// already the physical uplink, never xray_tun.</summary>
    internal static string? PickLanAddress(
        IReadOnlyList<string> addresses)
    {
        foreach (var text in addresses)
        {
            if (!IPAddress.TryParse(text, out var address) ||
                address.AddressFamily != AddressFamily.InterNetwork)
            {
                continue;
            }
            var bytes = address.GetAddressBytes();
            if (bytes[0] == 127 || bytes[0] == 0 ||
                (bytes[0] == 169 && bytes[1] == 254))
            {
                continue;
            }
            return text;
        }
        return null;
    }

    /// <summary>Pure pick, tests pin it: lowest metric first,
    /// xray_tun and unknown interfaces skipped, never guessed.</summary>
    internal static string? PickPhysicalInterface(
        IReadOnlyList<(int InterfaceIndex, int Metric)> defaultRoutes,
        IReadOnlyDictionary<int, string> nameByIndex)
    {
        foreach (var route in defaultRoutes.OrderBy(r => r.Metric))
        {
            if (nameByIndex.TryGetValue(route.InterfaceIndex, out var name) &&
                !string.Equals(name, TunInbound.AdapterName,
                    StringComparison.OrdinalIgnoreCase) &&
                !string.IsNullOrWhiteSpace(name))
            {
                return name;
            }
        }
        return null;
    }

    private static List<(int InterfaceIndex, int Metric)> DefaultRoutes() =>
        ForwardingRows()
            .Where(r => r.Dest == 0 && r.Mask == 0)
            .Select(r => (r.InterfaceIndex, r.Metric))
            .ToList();

    /// <summary>Real forwarding-table leg: a default route
    /// (0.0.0.0/0) whose interface index is the TUN adapter's.
    /// Gateway addresses on the adapter alone proved only the shape
    /// the config asked for.</summary>
    private static bool DefaultRouteOnAdapter(NetworkInterface adapter)
    {
        var index = adapter.GetIPProperties().GetIPv4Properties().Index;
        return ForwardingTableHasDefaultRoute(index);
    }

    internal static bool ForwardingTableHasDefaultRoute(int interfaceIndex) =>
        ForwardingRows().Any(r =>
            r.Dest == 0 && r.Mask == 0 && r.InterfaceIndex == interfaceIndex);

    // The real IPv4 forwarding table. MIB_IPFORWARDROW is 14
    // DWORDs: dest, mask, policy, next hop, interface index, then
    // type, proto, age, next-hop AS and five metrics; metric1 is
    // the route metric the default-route pick orders by.
    private static List<(int Dest, int Mask, int InterfaceIndex, int Metric)>
        ForwardingRows()
    {
        var rows = new List<(int, int, int, int)>();
        var size = 0;
        GetIpForwardTable(IntPtr.Zero, ref size, false);
        if (size <= 0)
        {
            return rows;
        }
        var table = Marshal.AllocHGlobal(size);
        try
        {
            if (GetIpForwardTable(table, ref size, false) != 0)
            {
                return rows;
            }
            var count = Marshal.ReadInt32(table);
            const int rowBytes = 14 * 4;
            for (var i = 0; i < count; i++)
            {
                var row = new IntPtr(table.ToInt64() + 4 + (i * rowBytes));
                rows.Add((
                    Marshal.ReadInt32(row),
                    Marshal.ReadInt32(row + 4),
                    Marshal.ReadInt32(row + 16),
                    Marshal.ReadInt32(row + 36)));
            }
            return rows;
        }
        finally
        {
            Marshal.FreeHGlobal(table);
        }
    }

    private static bool IPv6Shape(NetworkInterface? adapter, bool tunCarriesIPv6)
    {
        if (adapter is null)
        {
            return false;
        }
        var props = adapter.GetIPProperties();
        var hasV6 = props.UnicastAddresses.Any(a =>
            a.Address.AddressFamily == AddressFamily.InterNetworkV6 &&
            !a.Address.IsIPv6LinkLocal);
        if (tunCarriesIPv6)
        {
            // Carrying IPv6 needs a global address and a v6 gateway
            // on the adapter, the shape autoSystemRoutingTable
            // installs for the v6 default route.
            return hasV6 && props.GatewayAddresses.Any(g =>
                g.Address.AddressFamily == AddressFamily.InterNetworkV6);
        }
        // Not carrying it is fail-closed only because the WFP v6
        // block and StrictRoute misconfigtun stop the unrouted
        // version; that mechanism is by construction, and the
        // external leak proof is the device gate, named in the
        // header. The adapter itself must not hold a global v6
        // address that suggests a half-installed v6 road.
        return !hasV6;
    }

    private static async Task<bool> DnsLegAsync(
        int localSocksPort, CancellationToken ct)
    {
        // Two proofs: a DNS packet over OS routing, and resolution
        // on the far side of the chain by SOCKS domain connect.
        // Either failing fails the leg.
        var packet = await DnsPacketThroughOsAsync(ct);
        if (!packet)
        {
            return false;
        }
        return await SocksConnectAsync(
            localSocksPort, "www.gstatic.com", 443, ct);
    }

    private static async Task<bool> DnsPacketThroughOsAsync(CancellationToken ct)
    {
        // Query a public resolver directly over UDP. With TUN
        // routes and the kill switch up, this crosses the tunnel;
        // without routes it is blocked, not leaked, and the leg
        // fails honestly. Xray DNS hijack answering instead still
        // proves the packet entered the TUN.
        foreach (var server in new[] { "1.1.1.1", "8.8.8.8" })
        {
            try
            {
                using var serverCts = CancellationTokenSource
                    .CreateLinkedTokenSource(ct);
                serverCts.CancelAfter(TimeSpan.FromSeconds(2.5));
                using var udp = new UdpClient();
                udp.Connect(IPAddress.Parse(server), 53);
                var id = (ushort)Random.Shared.Next(1, 65536);
                var query = DnsPacket.BuildQuery(id, "www.gstatic.com");
                await udp.SendAsync(query, serverCts.Token);
                var response = await udp.ReceiveAsync(serverCts.Token);
                if (DnsPacket.IsAnswerFor(response.Buffer, id))
                {
                    return true;
                }
            }
            catch (Exception ex) when (ex is IOException or SocketException
                or OperationCanceledException)
            {
                if (ct.IsCancellationRequested)
                {
                    throw;
                }
                // Try the second resolver.
            }
        }
        return false;
    }

    private static async Task<bool> DataCrossingAsync(
        int localSocksPort, CancellationToken ct)
    {
        // OS-routing data first: this is the TUN data plane itself.
        if (!await HttpGenerate204Async(
                useSocksPort: null, localSocksPort, ct))
        {
            return false;
        }
        // Then the chain beside it, same status check.
        return await HttpGenerate204Async(localSocksPort, localSocksPort, ct);
    }

    private static async Task<bool> HttpGenerate204Async(
        int? useSocksPort, int localSocksPort, CancellationToken ct)
    {
        try
        {
            TcpClient? client;
            if (useSocksPort is { } socksPort)
            {
                client = await SocksClientAsync(
                    socksPort, "connectivitycheck.gstatic.com", 80, ct);
            }
            else
            {
                client = new TcpClient();
                await client.ConnectAsync(
                    "connectivitycheck.gstatic.com", 80, ct);
            }
            if (client is null)
            {
                return false;
            }
            using (client)
            {
                var stream = client.GetStream();
                // ASCII bytes, same shape as CheckedFirstSelection:
                // a u8 suffix binds only to the last literal, so
                // string concatenation would hand WriteAsync a
                // string, not bytes (CI 226 CS1503).
                var request = Encoding.ASCII.GetBytes(
                    "GET /generate_204 HTTP/1.1\r\n" +
                    "Host: connectivitycheck.gstatic.com\r\n" +
                    "Connection: close\r\n\r\n");
                await stream.WriteAsync(request, ct);
                var statusLine = await ReadStatusLineAsync(stream, ct);
                return statusLine is not null &&
                    HttpStatusIsSuccess(statusLine);
            }
        }
        catch (Exception ex) when (ex is IOException or SocketException
            or OperationCanceledException)
        {
            if (ex is OperationCanceledException && ct.IsCancellationRequested)
            {
                throw;
            }
            return false;
        }
    }

    private static async Task<string?> ReadStatusLineAsync(
        NetworkStream stream, CancellationToken ct)
    {
        // Bounded header read: status line only, 1 KB cap.
        var buffer = new List<byte>(128);
        var one = new byte[1];
        while (buffer.Count <= 1024)
        {
            var read = await stream.ReadAsync(one.AsMemory(0, 1), ct);
            if (read == 0)
            {
                break;
            }
            if (one[0] == (byte)'\n')
            {
                break;
            }
            buffer.Add(one[0]);
        }
        return buffer.Count == 0
            ? null
            : Encoding.ASCII.GetString(buffer.ToArray()).TrimEnd('\r');
    }

    /// <summary>Pure status check: generate_204 answers 204, a
    /// captive or filtered road answering 200 with a portal page or
    /// a block page status is not data crossing. 204 exactly, plus
    /// 200 only from the real endpoint shape is not distinguishable,
    /// so 204 is the leg.</summary>
    internal static bool HttpStatusIsSuccess(string statusLine)
    {
        var parts = statusLine.Split(' ');
        return parts.Length >= 2 &&
            parts[0].StartsWith("HTTP/", StringComparison.Ordinal) &&
            parts[1] == "204";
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
        var client = new TcpClient();
        try
        {
            await client.ConnectAsync(IPAddress.Loopback, port, ct);
            var stream = client.GetStream();
            await stream.WriteAsync(new byte[] { 5, 1, 0 }, ct);
            var greeting = await ReadExactlyAsync(stream, 2, ct);
            if (greeting is null || greeting[0] != 5 || greeting[1] != 0)
            {
                client.Dispose();
                return null;
            }
            var hostBytes = Encoding.ASCII.GetBytes(host);
            var connect = new List<byte> { 5, 1, 0, 3, (byte)hostBytes.Length };
            connect.AddRange(hostBytes);
            connect.Add((byte)(hostPort >> 8));
            connect.Add((byte)hostPort);
            await stream.WriteAsync(connect.ToArray(), ct);
            // Full reply: header, bound address by type, bound port.
            // A short read that stops at the status byte leaves the
            // rest of the reply in the stream to corrupt the first
            // application bytes.
            var header = await ReadExactlyAsync(stream, 4, ct);
            if (header is null || !SocksReply.IsSuccessHeader(header))
            {
                client.Dispose();
                return null;
            }
            var addressBytes = SocksReply.BoundAddressLength(header[3]);
            if (addressBytes < 0)
            {
                client.Dispose();
                return null;
            }
            if (header[3] == 3)
            {
                var lengthByte = await ReadExactlyAsync(stream, 1, ct);
                if (lengthByte is null)
                {
                    client.Dispose();
                    return null;
                }
                addressBytes = lengthByte[0];
            }
            var rest = await ReadExactlyAsync(stream, addressBytes + 2, ct);
            if (rest is null)
            {
                client.Dispose();
                return null;
            }
            return client;
        }
        catch (Exception ex) when (ex is IOException or SocketException
            or OperationCanceledException)
        {
            client.Dispose();
            if (ex is OperationCanceledException && ct.IsCancellationRequested)
            {
                throw;
            }
            return null;
        }
    }

    private static async Task<byte[]?> ReadExactlyAsync(
        NetworkStream stream, int count, CancellationToken ct)
    {
        var buffer = new byte[count];
        var offset = 0;
        while (offset < count)
        {
            var read = await stream.ReadAsync(
                buffer.AsMemory(offset, count - offset), ct);
            if (read == 0)
            {
                return null;
            }
            offset += read;
        }
        return buffer;
    }

    [DllImport("iphlpapi.dll")]
    private static extern uint ConvertInterfaceIndexToLuid(
        uint interfaceIndex, out ulong interfaceLuid);

    [DllImport("iphlpapi.dll")]
    private static extern uint GetIpForwardTable(
        IntPtr table, ref int size, bool order);
}

/// <summary>SOCKS5 reply shape, pure for tests.</summary>
internal static class SocksReply
{
    /// <summary>Version 5, status 0 (succeeded), reserved 0. Any
    /// other status is a named refusal by the chain, not success.</summary>
    public static bool IsSuccessHeader(byte[] header) =>
        header.Length >= 4 && header[0] == 5 && header[1] == 0 &&
        header[2] == 0;

    /// <summary>Bound address byte count by address type, -1 for a
    /// type that does not exist, -2 sentinel handled by caller for
    /// domain form where a length byte comes first.</summary>
    public static int BoundAddressLength(byte addressType) => addressType switch
    {
        1 => 4,
        3 => 0,
        4 => 16,
        _ => -1,
    };
}

/// <summary>Minimal DNS A query build and answer check, pure.</summary>
internal static class DnsPacket
{
    public static byte[] BuildQuery(ushort id, string host)
    {
        var packet = new List<byte>
        {
            (byte)(id >> 8), (byte)id,
            0x01, 0x00, // recursion desired
            0x00, 0x01, // one question
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        };
        foreach (var label in host.Split('.'))
        {
            packet.Add((byte)label.Length);
            packet.AddRange(Encoding.ASCII.GetBytes(label));
        }
        packet.Add(0);
        packet.AddRange(new byte[] { 0x00, 0x01, 0x00, 0x01 }); // A, IN
        return packet.ToArray();
    }

    /// <summary>Answer for our id: response bit set, rcode 0, at
    /// least one answer record.</summary>
    public static bool IsAnswerFor(byte[] packet, ushort id)
    {
        if (packet.Length < 12)
        {
            return false;
        }
        var responseId = (ushort)((packet[0] << 8) | packet[1]);
        var flags = (packet[2] << 8) | packet[3];
        var answers = (packet[6] << 8) | packet[7];
        return responseId == id &&
            (flags & 0x8000) != 0 &&
            (flags & 0x000F) == 0 &&
            answers > 0;
    }
}
