// SPDX-License-Identifier: AGPL-3.0-only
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
// IPv6 demand follows the road, not the wish (risk 14): much of
// Iran is IPv4-only at the ISP, and a TUN whose config claims an
// IPv6 address that never materializes on such a road is a
// working IPv4 tunnel, not a leak. The leg therefore demands a
// global v6 address plus gateway on the TUN adapter only when a
// v6 road actually exists to leak onto: a global address or a v6
// gateway on a physical adapter. When that road exists and the
// adapter does not carry v6 whole, the leg fails closed, config
// claim or not. A half-installed adapter shape (address without
// gateway, or gateway without address) fails on every road.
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
        var routesStrict = adapterPresent
            && DefaultRouteOnAdapter(adapter!);
        var routesTie = adapterPresent && !routesStrict
            && DefaultRouteTiesOnAdapter(adapter!);
        var (dns, dnsDetail) = await WithTimeoutDetail(
            token => DnsLegAsync(adapter, localSocksPort, token),
            DnsTimeout, ct);
        var (data, dataDetail) = await WithTimeoutDetail(
            token => DataCrossingAsync(localSocksPort, token),
            DataTimeout, ct);
        var ipv6 = IPv6Shape(adapter, tunCarriesIPv6, UplinkHasIPv6());
        // Metric tie is unknown, not a win: effective metric adds
        // the interface metric this table does not carry. A tie
        // passes only when DNS and data legs prove OS traffic
        // really crossed the TUN.
        var routes = routesStrict || (routesTie && dns && data);
        return new TunVerification(adapterPresent, routes, dns, data,
            ipv6, Detail(adapterPresent, routesStrict, routesTie,
                dnsDetail, dataDetail, ipv6));
    }

    /// <summary>Exit-switch re-proof, the data-plane road of
    /// TunSwitchCost: the caller has already proved the adapter
    /// returned under the standing LUID, so adapter, routes and
    /// IPv6 shape are re-read locally (cheap table reads, and
    /// they are the unchanged proof, not skipped), while DNS and
    /// data keep their OS-routed legs, the proof the new exit
    /// carries traffic inside the TUN. Only the duplicate
    /// SOCKS-side sub-proofs drop: the supervisor exit was
    /// already proven by selection or spare verification before
    /// the switch, and the OS-routed legs cross that same chain
    /// end to end. A missing adapter or a route that no longer
    /// wins fails its leg here exactly as the full road fails
    /// it; the caller then retries the full road once.</summary>
    public static async Task<TunVerification> RunSwitchAsync(
        int localSocksPort, bool tunCarriesIPv6,
        CancellationToken ct = default)
    {
        var adapter = FindAdapter();
        var adapterPresent = adapter is not null;
        var routesStrict = adapterPresent
            && DefaultRouteOnAdapter(adapter!);
        var routesTie = adapterPresent && !routesStrict
            && DefaultRouteTiesOnAdapter(adapter!);
        var (dns, dnsDetail) = await WithTimeoutDetail(
            token => DnsLegAsync(adapter, localSocksPort, token,
                socksProof: false), DnsTimeout, ct);
        var (data, dataDetail) = await WithTimeoutDetail(
            token => DataCrossingAsync(localSocksPort, token,
                socksProof: false), DataTimeout, ct);
        var ipv6 = IPv6Shape(adapter, tunCarriesIPv6, UplinkHasIPv6());
        var routes = routesStrict || (routesTie && dns && data);
        return new TunVerification(adapterPresent, routes, dns, data,
            ipv6, Detail(adapterPresent, routesStrict, routesTie,
                dnsDetail, dataDetail, ipv6));
    }

    private static string Detail(
        bool adapterPresent, bool routesStrict, bool routesTie,
        string dnsDetail, string dataDetail, bool ipv6) =>
        $"adapter={adapterPresent} routesStrict={routesStrict} " +
        $"routesTie={routesTie} {dnsDetail} {dataDetail} ipv6={ipv6}";

    private static async Task<(bool, string)> WithTimeoutDetail(
        Func<CancellationToken, Task<(bool, string)>> leg,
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
            return (false, "timeout");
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
        int index;
        try
        {
            index = adapter.GetIPProperties()
                .GetIPv4Properties().Index;
        }
        catch (NetworkInformationException)
        {
            // Adapter without IPv4 properties: no LUID to name,
            // null like a missing adapter, never a throw into
            // the install road.
            return null;
        }
        // Interface index to LUID road is iphlpapi ConvertInterfaceIndexToLuid.
        var result = ConvertInterfaceIndexToLuid(
            (uint)index, out var luid);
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
    public static string? PhysicalUplinkInterfaceName() =>
        UplinkNameFromSnapshots(CollectAdapterSnapshots());

    // One adapter enumeration serving every uplink, guest and
    // network-identity read. The separate roads enumerated all
    // adapters again per question (uplink, then identity, then
    // key material re-picking the uplink: up to six passes and
    // two forwarding-table reads for one network key, beside
    // live traffic on the watcher poll). A snapshot keeps the
    // adapter, its IPv4 index and its properties object from
    // the single pass; property collections are read only for
    // the adapters a decision actually names. A properties
    // failure is carried, not swallowed or thrown early: each
    // road rethrows or skips at the same decision point the
    // separate enumerations did.
    private sealed record AdapterSnapshot(
        NetworkInterface Adapter,
        int? IPv4Index,
        IPInterfaceProperties? Properties,
        NetworkInformationException? PropertiesError);

    private static List<AdapterSnapshot> CollectAdapterSnapshots()
    {
        var snapshots = new List<AdapterSnapshot>();
        foreach (var adapter in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (adapter.OperationalStatus != OperationalStatus.Up ||
                adapter.NetworkInterfaceType == NetworkInterfaceType.Loopback)
            {
                snapshots.Add(new AdapterSnapshot(
                    adapter, null, null, null));
                continue;
            }
            IPInterfaceProperties? properties = null;
            NetworkInformationException? error = null;
            int? index = null;
            try
            {
                properties = adapter.GetIPProperties();
            }
            catch (NetworkInformationException ex)
            {
                error = ex;
            }
            if (properties is not null)
            {
                try
                {
                    index = properties.GetIPv4Properties().Index;
                }
                catch (NetworkInformationException)
                {
                    // No IPv4 on this adapter; it cannot carry
                    // the IPv4 default route the bind names.
                }
            }
            snapshots.Add(new AdapterSnapshot(
                adapter, index, properties, error));
        }
        return snapshots;
    }

    private static string? UplinkNameFromSnapshots(
        List<AdapterSnapshot> snapshots)
    {
        var byIndex = new Dictionary<int, string>();
        foreach (var snapshot in snapshots)
        {
            if (snapshot.IPv4Index is { } index)
                byIndex[index] = snapshot.Adapter.Name;
        }
        var picked = PickPhysicalInterface(DefaultRoutes(), byIndex);
        if (picked is not null) return picked;
        // IPv6-only uplink: no IPv4 default route exists to read.
        // The adapter holding a global v6 address and a v6
        // gateway is the road; its name is the egress bind.
        foreach (var snapshot in snapshots)
        {
            var adapter = snapshot.Adapter;
            if (adapter.OperationalStatus != OperationalStatus.Up
                || adapter.NetworkInterfaceType
                    == NetworkInterfaceType.Loopback
                || string.Equals(adapter.Name, TunInbound.AdapterName,
                    StringComparison.OrdinalIgnoreCase))
                continue;
            if (snapshot.PropertiesError is { } error)
                throw error;
            var props = snapshot.Properties!;
            if (props.GatewayAddresses.Any(g =>
                    g.Address.AddressFamily
                        == AddressFamily.InterNetworkV6
                    && !g.Address.Equals(IPAddress.IPv6Any))
                && props.UnicastAddresses.Any(a =>
                    Witnesses.UsableBind(a.Address.ToString(), v6: true)))
                return adapter.Name;
        }
        return null;
    }

    /// <summary>Network identity from one adapter enumeration:
    /// the kind word, the unhashed key material exactly as
    /// NetworkKeyMaterial composed it (or the name-plus-gateways
    /// fallback when no physical uplink stands), and the
    /// identity adapter name and description for the operator
    /// read. Null when no up non-loopback adapter stands, the
    /// caller reads that as the other network. The caller
    /// hashes the material; it never enters a store or log.</summary>
    public sealed record NetworkIdentity(
        string Kind, string Material,
        string AdapterName, string AdapterDescription)
    {
        // Material is raw network identity: never print it.
        public override string ToString() =>
            $"NetworkIdentity({Kind})";
    }

    public static NetworkIdentity? NetworkIdentityNow()
    {
        var snapshots = CollectAdapterSnapshots();
        var uplinkName = UplinkNameFromSnapshots(snapshots);
        AdapterSnapshot? identity = null;
        foreach (var snapshot in snapshots)
        {
            var adapter = snapshot.Adapter;
            if (adapter.OperationalStatus != OperationalStatus.Up
                || adapter.NetworkInterfaceType
                    == NetworkInterfaceType.Loopback
                || (uplinkName is not null
                    && !string.Equals(
                        adapter.Name, uplinkName,
                        StringComparison.OrdinalIgnoreCase)))
                continue;
            identity = snapshot;
            break;
        }
        if (identity is null) return null;
        if (identity.PropertiesError is { } identityError)
            throw identityError;
        var gateways = identity.Properties!.GatewayAddresses
            .Select(gateway => gateway.Address.ToString())
            .OrderBy(address => address, StringComparer.Ordinal)
            .ToList();
        string? material = null;
        if (uplinkName is not null)
        {
            // The material adapter pick, PhysicalUplinkAdapter
            // exact: first up adapter carrying the uplink name,
            // loopback included in the search.
            foreach (var snapshot in snapshots)
            {
                var adapter = snapshot.Adapter;
                if (adapter.OperationalStatus != OperationalStatus.Up
                    || !string.Equals(adapter.Name, uplinkName,
                        StringComparison.OrdinalIgnoreCase))
                    continue;
                if (snapshot.PropertiesError is { } error)
                    throw error;
                var properties = snapshot.Properties
                    ?? adapter.GetIPProperties();
                material = KeyMaterial(adapter, properties);
                break;
            }
        }
        var kind = identity.Adapter.NetworkInterfaceType switch
        {
            NetworkInterfaceType.Wwanpp
                or NetworkInterfaceType.Wwanpp2 => "cell",
            NetworkInterfaceType.Wireless80211 => "wifi",
            NetworkInterfaceType.Ethernet => "ethernet",
            _ => "other",
        };
        return new NetworkIdentity(
            kind,
            material ?? identity.Adapter.Name + "|" +
                string.Join(",", gateways),
            identity.Adapter.Name,
            identity.Adapter.Description ?? "");
    }

    private static string KeyMaterial(
        NetworkInterface adapter, IPInterfaceProperties properties)
    {
        var gateways = properties.GatewayAddresses
            .Select(g => g.Address.ToString())
            .OrderBy(g => g, StringComparer.Ordinal);
        var dns = properties.DnsAddresses
            .Select(d => d.ToString())
            .OrderBy(d => d, StringComparer.Ordinal);
        // Subnet networks distinguish two Wi-Fi networks behind
        // one adapter sharing gateway and DNS addresses: the
        // network part of each unicast address, never the host
        // part, so DHCP churn inside one network keeps its key.
        var subnets = properties.UnicastAddresses
            .Select(u => SubnetOf(u.Address, u.IPv4Mask))
            .Where(x => x is not null)
            .Select(x => x!)
            .Distinct(StringComparer.Ordinal)
            .OrderBy(x => x, StringComparer.Ordinal);
        return adapter.Id + "|" + adapter.NetworkInterfaceType + "|" +
            string.Join(",", gateways) + "|" + string.Join(",", dns) +
            "|" + string.Join(",", subnets);
    }

    /// <summary>The real LAN IPv4 address on the physical uplink
    /// interface, for the LAN sharing panel: other devices dial
    /// this address, never the 0.0.0.0 bind wildcard. Null when
    /// the uplink has no usable IPv4 address; the caller narrates
    /// that instead of showing a wildcard as if it were an
    /// address.</summary>
    public static string? PhysicalUplinkAddress()
    {
        var snapshots = CollectAdapterSnapshots();
        var name = UplinkNameFromSnapshots(snapshots);
        if (name is null)
        {
            return null;
        }
        foreach (var snapshot in snapshots)
        {
            var adapter = snapshot.Adapter;
            if (!string.Equals(adapter.Name, name,
                    StringComparison.OrdinalIgnoreCase) ||
                adapter.OperationalStatus != OperationalStatus.Up)
            {
                continue;
            }
            if (snapshot.PropertiesError is { } error)
                throw error;
            var properties = snapshot.Properties
                ?? adapter.GetIPProperties();
            var addresses = properties.UnicastAddresses
                .Select(a => a.Address)
                .Where(a => a.AddressFamily == AddressFamily.InterNetwork)
                .Select(a => a.ToString())
                .ToList();
            return PickLanAddress(addresses);
        }
        return null;
    }

    /// <summary>The physical uplink adapter itself, by the same
    /// lowest-metric non-TUN default route road, or null.</summary>
    private static NetworkInterface? PhysicalUplinkAdapter()
    {
        var snapshots = CollectAdapterSnapshots();
        var name = UplinkNameFromSnapshots(snapshots);
        if (name is null) return null;
        foreach (var snapshot in snapshots)
        {
            var adapter = snapshot.Adapter;
            if (string.Equals(adapter.Name, name,
                    StringComparison.OrdinalIgnoreCase) &&
                adapter.OperationalStatus == OperationalStatus.Up)
                return adapter;
        }
        return null;
    }

    /// <summary>
    /// Bind addresses for the outside-tunnel witness, per family,
    /// on the one physical uplink adapter, so the TUN default
    /// route cannot carry the witness through the tunnel it
    /// judges. Adapter pick: lowest-metric IPv4 default route
    /// first (the standing road), else an adapter holding a
    /// global IPv6 address and an IPv6 gateway, the IPv6-only
    /// road the IPv4 table cannot see. HasIPv6Default reads that
    /// gateway shape as the default-route evidence, the same
    /// shape IPv6Shape trusts for the TUN adapter; Android reads
    /// the route table itself, and proving the equivalence on a
    /// real v6 road is device proof owed. One adapter only, as
    /// Android binds one upstream network: a second adapter's
    /// other family is not mixed in. Null binds mean the witness
    /// verdict is Unknown, never dead.
    /// </summary>
    public static OutsideBinds PhysicalUplinkBinds()
    {
        var v4MetricByIndex = new Dictionary<int, int>();
        foreach (var (index, metric) in DefaultRoutes())
        {
            if (!v4MetricByIndex.TryGetValue(index, out var known) ||
                metric < known)
                v4MetricByIndex[index] = metric;
        }
        var candidates = new List<WitnessAdapter>();
        foreach (var adapter in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (adapter.OperationalStatus != OperationalStatus.Up ||
                adapter.NetworkInterfaceType == NetworkInterfaceType.Loopback ||
                string.Equals(adapter.Name, TunInbound.AdapterName,
                    StringComparison.OrdinalIgnoreCase))
                continue;
            var properties = adapter.GetIPProperties();
            int? v4Metric = null;
            try
            {
                var index = properties.GetIPv4Properties().Index;
                if (v4MetricByIndex.TryGetValue(index, out var metric))
                    v4Metric = metric;
            }
            catch (NetworkInformationException)
            {
                // No IPv4 on this adapter; the v6 road may still stand.
            }
            var addresses = properties.UnicastAddresses
                .Select(a => (Address: a.Address.ToString(),
                    PreferredLifetime: a.AddressPreferredLifetime))
                .ToList();
            var hasV6Gateway = properties.GatewayAddresses.Any(g =>
                g.Address.AddressFamily == AddressFamily.InterNetworkV6 &&
                !g.Address.Equals(IPAddress.IPv6Any));
            candidates.Add(new WitnessAdapter(
                adapter.Name, v4Metric, hasV6Gateway, addresses));
        }
        return PickWitnessBinds(candidates);
    }

    /// <summary>One uplink candidate for the witness pick, pure
    /// data so tests pin the table without adapters.</summary>
    internal sealed record WitnessAdapter(
        string Name, int? IPv4DefaultMetric, bool HasIPv6Gateway,
        IReadOnlyList<(string Address, long PreferredLifetime)> Addresses);

    /// <summary>Pure witness adapter and bind pick, tests pin it.</summary>
    internal static OutsideBinds PickWitnessBinds(
        IReadOnlyList<WitnessAdapter> candidates)
    {
        var picked = candidates
            .Where(c => c.IPv4DefaultMetric is not null)
            .OrderBy(c => c.IPv4DefaultMetric)
            .ThenBy(c => c.Name, StringComparer.Ordinal)
            .FirstOrDefault()
            ?? candidates
                .Where(c => c.HasIPv6Gateway &&
                    PickBindAddressV6(c.Addresses) is not null)
                .OrderBy(c => c.Name, StringComparer.Ordinal)
                .FirstOrDefault();
        if (picked is null) return OutsideBinds.None;
        var texts = picked.Addresses.Select(a => a.Address).ToList();
        return new OutsideBinds(
            IPv4: PickBindAddress(texts),
            IPv6: PickBindAddressV6(picked.Addresses),
            HasIPv4Default: picked.IPv4DefaultMetric is not null,
            HasIPv6Default: picked.HasIPv6Gateway);
    }

    /// <summary>
    /// Single bind address for callers that carry one string: the
    /// IPv4 bind when it stands, else the IPv6 bind, whose family
    /// alone selects the IPv6 witness trio. Null when the uplink
    /// has neither: the witness verdict is Unknown, never dead.
    /// </summary>
    public static string? PhysicalUplinkBindAddress()
    {
        var binds = PhysicalUplinkBinds();
        // Only a family holding its default route may judge: a
        // bind without the road would manufacture a dead verdict.
        if (binds.HasIPv4Default && binds.IPv4 is not null)
            return binds.IPv4;
        if (binds.HasIPv6Default && binds.IPv6 is not null)
            return binds.IPv6;
        return null;
    }

    /// <summary>Pure IPv4 bind pick, tests pin it. Unlike the LAN
    /// panel pick, a public uplink address is a valid bind here;
    /// loopback, link-local and the wildcard are not.</summary>
    internal static string? PickBindAddress(
        IReadOnlyList<string> addresses)
    {
        foreach (var text in addresses)
        {
            if (Witnesses.UsableBind(text, v6: false))
                return text;
        }
        return null;
    }

    /// <summary>
    /// Pure IPv6 bind pick, tests pin it: global unicast only
    /// (Witnesses.UsableBind), longest preferred lifetime first
    /// so a rotating privacy address is the last choice, address
    /// text as the deterministic tie-break.
    /// </summary>
    internal static string? PickBindAddressV6(
        IReadOnlyList<(string Address, long PreferredLifetime)> addresses)
    {
        return addresses
            .Where(a => Witnesses.UsableBind(a.Address, v6: true))
            .OrderByDescending(a => a.PreferredLifetime)
            .ThenBy(a => a.Address, StringComparer.Ordinal)
            .Select(a => a.Address)
            .FirstOrDefault();
    }

    /// <summary>
    /// Material for the learned-memory network key: the physical
    /// uplink adapter identity plus its gateway addresses, the
    /// finest network identity this tree can read without inventing
    /// an SSID road. The caller hashes it; the raw material never
    /// enters the store or the log. Named limit: two networks behind
    /// the same adapter with the same gateway address read as one,
    /// so their learned winners share a key until an SSID or
    /// profile road is founded and device-proven. Null when no
    /// physical uplink stands.
    /// </summary>
    public static string? NetworkKeyMaterial()
    {
        var adapter = PhysicalUplinkAdapter();
        if (adapter is null) return null;
        return KeyMaterial(adapter, adapter.GetIPProperties());
    }

    internal static string? SubnetOf(
        IPAddress address, IPAddress? mask)
    {
        if (address.AddressFamily != AddressFamily.InterNetwork
            || mask is null)
            return null;
        var a = address.GetAddressBytes();
        var m = mask.GetAddressBytes();
        if (a.Length != 4 || m.Length != 4) return null;
        var network = new byte[4];
        for (var i = 0; i < 4; i++) network[i] = (byte)(a[i] & m[i]);
        var bits = m.Sum(b => System.Numerics.BitOperations
            .PopCount((uint)b));
        return new IPAddress(network) + "/" + bits;
    }

    /// <summary>The address a guest device dials, and whether it
    /// is this computer's hotspot gateway. Android
    /// Engine.lanShareAddress copy, adapted: hotspot first, then
    /// the physical uplink. Android binds its guest at 0.0.0.0 on
    /// a separate port, so only its panel needs this pick;
    /// Windows binds the guest at this one address on the socks
    /// port (standing shape), so the pick is also the bind, and
    /// a hotspot guest and a Wi-Fi guest cannot both be served
    /// while the hotspot stands. That trade is Android's order,
    /// named, not hidden.</summary>
    public sealed record LanShareAddress(string Ip, bool Hotspot);

    /// <summary>One adapter as the LAN pick sees it, pure data
    /// so tests pin the table without adapters. Addresses carry
    /// their IPv4 mask text; HasGateway is any IPv4 gateway.</summary>
    internal sealed record LanAdapterCandidate(
        string Name, string Description, bool IsUplink,
        bool HasGateway,
        IReadOnlyList<(string Address, string? Mask)> Addresses);

    /// <summary>Resolve the guest bind snapshot from the live
    /// adapters: up, non-loopback, never xray_tun. Null when no
    /// private IPv4 road stands; the caller narrates no LAN
    /// address instead of binding a wildcard.</summary>
    public static LanShareAddress? LanShareAddressNow()
    {
        // Uplink and candidates from the one enumeration: the
        // guest poll rides this beside live traffic, and the
        // uplink read alone used to enumerate every adapter
        // (twice on the IPv6-only road) before this loop did.
        var snapshots = CollectAdapterSnapshots();
        var uplink = UplinkNameFromSnapshots(snapshots);
        var candidates = new List<LanAdapterCandidate>();
        foreach (var snapshot in snapshots)
        {
            var adapter = snapshot.Adapter;
            if (adapter.OperationalStatus != OperationalStatus.Up ||
                adapter.NetworkInterfaceType ==
                    NetworkInterfaceType.Loopback ||
                string.Equals(adapter.Name, TunInbound.AdapterName,
                    StringComparison.OrdinalIgnoreCase))
                continue;
            // A properties failure skips the candidate here,
            // exactly the separate enumeration's catch; the
            // uplink road above already threw it when the
            // IPv6 fallback scan reached this adapter first.
            if (snapshot.Properties is not { } properties)
                continue;
            var addresses = properties.UnicastAddresses
                .Where(a => a.Address.AddressFamily ==
                    AddressFamily.InterNetwork)
                .Select(a => (a.Address.ToString(),
                    a.IPv4Mask?.ToString()))
                .ToList();
            if (addresses.Count == 0) continue;
            candidates.Add(new LanAdapterCandidate(
                adapter.Name, adapter.Description ?? "",
                string.Equals(adapter.Name, uplink,
                    StringComparison.OrdinalIgnoreCase),
                properties.GatewayAddresses.Any(g =>
                    g.Address.AddressFamily ==
                        AddressFamily.InterNetwork &&
                    !g.Address.Equals(IPAddress.Any)),
                addresses));
        }
        return PickLanShareAddress(candidates);
    }

    /// <summary>Pure hotspot-first pick, tests pin it.
    /// Strong hotspot evidence is the virtual adapter Windows
    /// Mobile Hotspot raises: description Microsoft Wi-Fi Direct
    /// Virtual Adapter (connection name is localized and
    /// renamable, never evidence), holding a private IPv4,
    /// 192.168.137.1 preferred, then any .1 gateway shape.
    /// Next, the ICS downstream guess: a non-uplink adapter
    /// holding exactly 192.168.137.1/24 with no gateway is
    /// classic Internet Connection Sharing to a wired or
    /// Bluetooth downstream; known virtualization adapters are
    /// excluded because a VM switch mimics the shape. Then the
    /// uplink road, PickLanAddress unchanged. APIPA, loopback
    /// and the wildcard never qualify anywhere.</summary>
    internal static LanShareAddress? PickLanShareAddress(
        IReadOnlyList<LanAdapterCandidate> candidates)
    {
        static bool Private(string text) =>
            IPAddress.TryParse(text, out var address) &&
            address.AddressFamily == AddressFamily.InterNetwork &&
            PickLanAddress(new[] { text }) == text &&
            IsPrivate(address);
        static string? GatewayPick(LanAdapterCandidate c)
        {
            var privates = c.Addresses.Select(a => a.Address)
                .Where(Private).ToList();
            return privates.FirstOrDefault(a => a == "192.168.137.1")
                ?? privates.FirstOrDefault(a =>
                    a.EndsWith(".1", StringComparison.Ordinal))
                ?? privates.OrderBy(a => a, StringComparer.Ordinal)
                    .FirstOrDefault();
        }
        foreach (var c in candidates)
        {
            if (c.Description.Contains(
                    "Microsoft Wi-Fi Direct Virtual Adapter",
                    StringComparison.OrdinalIgnoreCase) ||
                c.Description.Contains(
                    "Microsoft Hosted Network Virtual Adapter",
                    StringComparison.OrdinalIgnoreCase))
            {
                if (GatewayPick(c) is { } ip)
                    return new LanShareAddress(ip, Hotspot: true);
            }
        }
        foreach (var c in candidates)
        {
            if (c.IsUplink || c.HasGateway) continue;
            if (c.Description.Contains("Hyper-V",
                    StringComparison.OrdinalIgnoreCase) ||
                c.Description.Contains("VMware",
                    StringComparison.OrdinalIgnoreCase) ||
                c.Description.Contains("VirtualBox",
                    StringComparison.OrdinalIgnoreCase) ||
                c.Description.Contains("WSL",
                    StringComparison.OrdinalIgnoreCase) ||
                c.Description.Contains("Docker",
                    StringComparison.OrdinalIgnoreCase))
                continue;
            if (c.Addresses.Any(a => a.Address == "192.168.137.1" &&
                    a.Mask == "255.255.255.0"))
                return new LanShareAddress(
                    "192.168.137.1", Hotspot: true);
        }
        foreach (var c in candidates)
        {
            if (!c.IsUplink) continue;
            var ip = PickLanAddress(
                c.Addresses.Select(a => a.Address).ToList());
            return ip is null ? null
                : new LanShareAddress(ip, Hotspot: false);
        }
        return null;
    }

    private static bool IsPrivate(IPAddress address)
    {
        var bytes = address.GetAddressBytes();
        return bytes.Length == 4 && (bytes[0] == 10 ||
            (bytes[0] == 172 && bytes[1] is >= 16 and <= 31) ||
            (bytes[0] == 192 && bytes[1] == 168));
    }

    /// <summary>Pure LAN address pick, tests pin it: first private
    /// IPv4 wins; loopback, link-local and the wildcard are
    /// never shown as a dialable address. The adapter itself is
    /// already the physical uplink, never xray_tun.</summary>
    internal static string? PickLanAddress(
        IReadOnlyList<string> addresses)
    {
        // RFC1918 only, no fallback: a public uplink address
        // (direct public, PPPoE, VPS) as guest bind would
        // expose sharing to the internet. No private address
        // means no guest road, said plainly by the panel.
        foreach (var text in addresses)
        {
            if (!IPAddress.TryParse(text, out var address) ||
                address.AddressFamily != AddressFamily.InterNetwork)
            {
                continue;
            }
            if (IsPrivate(address)) return text;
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
    /// (0.0.0.0/0) on the TUN adapter that also wins. Existence
    /// alone proves nothing: if the physical default carries the
    /// lower metric, OS-routing legs answer direct and TUN
    /// verification passes while the tunnel carries nothing,
    /// with no WFP backstop when the kill switch is off.</summary>
    private static bool DefaultRouteOnAdapter(NetworkInterface adapter)
    {
        int index;
        try
        {
            index = adapter.GetIPProperties()
                .GetIPv4Properties().Index;
        }
        catch (NetworkInformationException)
        {
            return false;
        }
        return ForwardingTableTunDefaultWins(index);
    }

    internal static bool ForwardingTableTunDefaultWins(
        int interfaceIndex) =>
        TunDefaultWins(ForwardingRows(), interfaceIndex);

    /// <summary>Pure metric verdict, tests pin it: the TUN
    /// default must exist and every other default must carry a
    /// strictly higher route metric. A tie is unknown (interface
    /// metric decides), judged by TunDefaultTies plus data legs.</summary>
    internal static bool TunDefaultWins(
        IReadOnlyList<(int Dest, int Mask, int InterfaceIndex,
            int Metric)> rows,
        int interfaceIndex)
    {
        var defaults = rows
            .Where(r => r.Dest == 0 && r.Mask == 0)
            .ToList();
        var tun = defaults
            .Where(r => r.InterfaceIndex == interfaceIndex)
            .Select(r => (int?)r.Metric)
            .Min();
        if (tun is null) return false;
        return defaults.All(r =>
            r.InterfaceIndex == interfaceIndex ||
            r.Metric > tun.Value);
    }

    /// <summary>Pure tie verdict: TUN default exists, none lower,
    /// at least one other default at the same route metric.</summary>
    internal static bool TunDefaultTies(
        IReadOnlyList<(int Dest, int Mask, int InterfaceIndex,
            int Metric)> rows,
        int interfaceIndex)
    {
        var defaults = rows
            .Where(r => r.Dest == 0 && r.Mask == 0).ToList();
        var tun = defaults
            .Where(r => r.InterfaceIndex == interfaceIndex)
            .Select(r => (int?)r.Metric).Min();
        if (tun is null) return false;
        return defaults.Any(r =>
                r.InterfaceIndex != interfaceIndex
                && r.Metric == tun.Value)
            && defaults.All(r =>
                r.InterfaceIndex == interfaceIndex
                || r.Metric >= tun.Value);
    }

    private static bool DefaultRouteTiesOnAdapter(
        NetworkInterface adapter)
    {
        int index;
        try
        {
            index = adapter.GetIPProperties()
                .GetIPv4Properties().Index;
        }
        catch (NetworkInformationException)
        {
            return false;
        }
        return TunDefaultTies(ForwardingRows(), index);
    }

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
            const int rowBytes = 14 * 4;
            // Header count is never trusted past the allocation:
            // a table shrinking between sizing and read must not
            // walk reads past the buffer.
            var count = Math.Clamp(Marshal.ReadInt32(table), 0,
                Math.Max(0, (size - 4) / rowBytes));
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

    private static bool IPv6Shape(
        NetworkInterface? adapter, bool tunCarriesIPv6, bool uplinkHasIPv6)
    {
        if (adapter is null)
        {
            return false;
        }
        var props = adapter.GetIPProperties();
        var hasV6 = props.UnicastAddresses.Any(a =>
            a.Address.AddressFamily == AddressFamily.InterNetworkV6 &&
            !a.Address.IsIPv6LinkLocal);
        var hasGateway = props.GatewayAddresses.Any(g =>
            g.Address.AddressFamily == AddressFamily.InterNetworkV6 &&
            !g.Address.Equals(IPAddress.IPv6Any));
        return IPv6LegPasses(
            tunCarriesIPv6, hasV6, hasGateway, uplinkHasIPv6);
    }

    /// <summary>
    /// The IPv6 leg verdict, pure so tests pin the whole table.
    /// Carried whole (global address plus gateway on the TUN
    /// adapter) passes on any road. Half-carried fails on any
    /// road: a half-installed v6 shape is how traffic finds the
    /// physical interface. Not carried passes only when no v6
    /// road exists outside the tunnel, whatever the config
    /// claimed; when the uplink has v6, not carried is the leak
    /// shape and fails closed even if the config never claimed
    /// v6, because the kill switch is a user setting and this
    /// leg must not lean on it.
    /// </summary>
    internal static bool IPv6LegPasses(
        bool tunClaimsIPv6, bool adapterHasGlobalV6,
        bool adapterHasV6Gateway, bool uplinkHasIPv6)
    {
        _ = tunClaimsIPv6; // The road decides; see the summary.
        if (adapterHasGlobalV6 && adapterHasV6Gateway)
        {
            return true;
        }
        if (adapterHasGlobalV6 || adapterHasV6Gateway)
        {
            return false;
        }
        return !uplinkHasIPv6;
    }

    /// <summary>
    /// A v6 road exists outside the tunnel: a global unicast
    /// address (Witnesses.UsableBind shape, so link-local,
    /// unique-local and documentation never count) or a v6
    /// gateway on any up physical adapter. The gateway leg
    /// catches the router-advertising road whose SLAAC address
    /// has not landed yet. The TUN adapter itself never counts:
    /// its address is the claim being judged.
    /// </summary>
    private static bool UplinkHasIPv6()
    {
        try
        {
            foreach (var adapter in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (adapter.OperationalStatus != OperationalStatus.Up ||
                    adapter.NetworkInterfaceType ==
                        NetworkInterfaceType.Loopback ||
                    string.Equals(adapter.Name, TunInbound.AdapterName,
                        StringComparison.OrdinalIgnoreCase))
                {
                    continue;
                }
                var props = adapter.GetIPProperties();
                if (props.GatewayAddresses.Any(g =>
                        g.Address.AddressFamily ==
                            AddressFamily.InterNetworkV6 &&
                        !g.Address.Equals(IPAddress.IPv6Any)) ||
                    props.UnicastAddresses.Any(a =>
                        Witnesses.UsableBind(
                            a.Address.ToString(), v6: true)))
                {
                    return true;
                }
            }
        }
        catch (NetworkInformationException)
        {
            // Enumeration refused: fail closed. A v6 road we
            // cannot see is treated as a v6 road that exists, so
            // only a TUN adapter carrying v6 whole passes.
            return true;
        }
        return false;
    }

    // The adapter DNS road, PattN SampleTunInbound dns pair: the
    // core must have pointed the OS resolver at a resolver the
    // TUN routes, or the WFP dns leak block kills the browser's
    // router DNS while every packet proof here still passes.
    // That exact gap shipped until 2026-12-23: TUN standing,
    // verification green, browser dead. Adapter DNS addresses
    // are read from the OS, never assumed from the config.
    internal static (bool Ok, string Detail) AdapterDns(
        NetworkInterface? adapter)
    {
        if (adapter is null)
            return (false, "adapterDns=none");
        try
        {
            var addresses = adapter.GetIPProperties().DnsAddresses
                .Select(a => a.ToString()).ToArray();
            var ok = addresses.Any(a =>
                TunInbound.DnsServers.Contains(a));
            return (ok,
                $"adapterDns=[{string.Join(",", addresses)}]");
        }
        catch (NetworkInformationException)
        {
            return (false, "adapterDns=unreadable");
        }
    }

    private static async Task<(bool, string)> DnsLegAsync(
        NetworkInterface? adapter, int localSocksPort,
        CancellationToken ct, bool socksProof = true)
    {
        // Three proofs: adapter DNS pointing into the TUN, a DNS
        // packet over OS routing, and resolution on the far side
        // of the chain by SOCKS domain connect. Any failing fails
        // the leg. The switch road keeps the adapter and OS
        // packet proofs and drops the SOCKS duplicate
        // (RunSwitchAsync).
        var (adapterDns, adapterDetail) = AdapterDns(adapter);
        var packet = await DnsPacketThroughOsAsync(ct);
        if (!adapterDns || !packet || !socksProof)
        {
            return (adapterDns && packet,
                $"{adapterDetail} dnsPacket={packet}");
        }
        var socks = await SocksConnectAsync(
            localSocksPort, "www.gstatic.com", 443, ct);
        return (socks,
            $"{adapterDetail} dnsPacket={packet} dnsSocks={socks}");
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

    private static async Task<(bool, string)> DataCrossingAsync(
        int localSocksPort, CancellationToken ct,
        bool socksProof = true)
    {
        // OS-routing data first: this is the TUN data plane itself.
        // Its hostname connect rides the OS resolver, so it also
        // proves the resolver road the browser takes.
        var os = await HttpGenerate204Async(
            useSocksPort: null, localSocksPort, ct);
        if (!os || !socksProof)
        {
            return (os, $"dataOs={os}");
        }
        // Then the chain beside it, same status check.
        var socks = await HttpGenerate204Async(
            localSocksPort, localSocksPort, ct);
        return (socks, $"dataOs={os} dataSocks={socks}");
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
