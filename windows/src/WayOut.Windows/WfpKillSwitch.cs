// SPDX-License-Identifier: AGPL-3.0-only
// Kill switch WFP writer, plan section 5. Founded road: the OpenVPN
// wfp_block pattern (ALE auth-connect layers, app-id permit for the
// core, local-interface permit for the TUN, block the rest), layer
// and condition GUIDs from the Windows SDK fwpmu.h as carried in
// OpenVPN block_dns.c, read 2026-12-20. PattN StrictRoute already
// blocks DNS and misrouted IP versions inside Xray; this is the
// outer hold PattN lacks: filters install before TUN rises, stay
// across core restarts and exit switches, and are removed only on
// clean disconnect or by the crash-recovery sweep. Filters are
// persistent and owned by a WayOut provider, so a dead helper does
// not fail open; the recovery record carries the filter IDs, and
// the sweep also enumerates by provider so a lost record cannot
// strand the block forever.
//
// Layout facts pinned by tests (M6): FWP_V4_ADDR_MASK is 0x100 and
// FWP_V6_ADDR_MASK 0x101 in FWP_DATA_TYPE, not small integers.
// FWP_VALUE0 stores uint8/uint16/uint32 inline in the union and
// only uint64 and larger shapes by pointer. The FWPM_FILTER0
// context union is 16 bytes because providerContextKey is a GUID
// by value next to the 8-byte rawContext, and the UINT64 member
// forces 8-byte alignment: on 64-bit the union sits at offset 152,
// after 4 bytes of padding behind the 20-byte action. A plain
// Guid field there marshals at offset 148 (Guid alignment is 4),
// same total size, wrong union address; the explicit union struct
// below is the fix, and tests pin the offsets, not only sizes.
// Every layer and condition GUID was re-read against fwpmu.h on
// 2026-12-21; that read caught IP_REMOTE_ADDRESS transposed
// (b235e9a1 for b235ae9a), which would have refused every
// loopback and DHCP permit filter at install. The layouts here
// are the 64-bit shapes (win-x64 and win-arm64 are the shipped
// roads); a 32-bit process refuses instead of marshaling wrong.
//
// Permit set, outbound (ALE_AUTH_CONNECT): both core app paths,
// the TUN interface, loopback, narrowed DHCP, narrowed NDP, and
// the helper exe path the helper itself adds for the outside
// witness (KillSwitchSpec.ForChain). Nothing else egresses; in
// particular no remote-address permit for the witness targets,
// which would let any app reach them. Inbound
// (ALE_AUTH_RECV_ACCEPT) carries the same set minus the app
// paths, plus the block. The one inbound exception is the LAN
// sharing guest road when the spec carries it: pinned Xray app
// id plus live listen port plus bind address, TCP and UDP, v4
// layer only, so exactly that socket opens and no other core
// listener does. LAN off means no such permit at all. Install runs
// in one WFP transaction with every block added before any
// permit, so a partial set never becomes visible; abort
// restores the prior set, and an abort failure throws with the
// filter IDs instead of failing open silently.
//
// Not yet proven: nothing here has compiled or run. Struct layouts
// follow fwpmtypes.h; device proof at the M3 gate is a leak check
// during exit switch and core kill showing no egress outside the
// tunnel, on a real Windows machine.

using System.Runtime.InteropServices;

namespace WayOut.Windows;

public sealed class WfpException(
    string operation, uint error, Exception? inner = null)
    : Exception($"WFP {operation} failed with error 0x{error:X8}", inner)
{
    public uint Error { get; } = error;
}

/// <summary>Install outcome: the new filter IDs plus any stale
/// filters from an earlier session that could not be removed, so
/// the caller keeps owning them instead of forgetting a live
/// block.</summary>
public sealed record WfpInstallResult(
    IReadOnlyList<ulong> FilterIds,
    IReadOnlyList<ulong> StaleNotRemoved,
    string? StaleRemovalError);

/// <summary>Launch verdict for filters a crashed session may have
/// stranded. Enumeration is tried read-only first; where Windows
/// refuses it unelevated, the marker file the GUI writes before it
/// asks for install (and clears only after removal plus sweep are
/// confirmed) is the evidence. Neither road needs elevation, so
/// launch never prompts UAC just to look.</summary>
public enum StrandedKillSwitch
{
    None,
    Stranded,
    // Filters exist but every one is disabled (FWPM_FILTER_FLAG_
    // DISABLED): they block nothing, so traffic is not held, yet
    // the objects are stranded and the next install or sweep
    // must clear them. Distinct from Stranded so narration never
    // claims a block that is not holding.
    DisabledOnly,
}

/// <summary>Enabled and disabled provider filter counts, kept
/// apart because a disabled filter blocks nothing.</summary>
public sealed record ProviderFilterState(int Enabled, int Disabled);

public static class KillSwitchMarker
{
    public const string FileName = "killswitch-up.marker";

    /// <summary>Pure verdict. A live enumeration count decides
    /// outright: filters present is stranded whatever the marker
    /// says, zero filters means a present marker is stale. Only
    /// when enumeration is unavailable (null) does the marker
    /// decide.</summary>
    public static StrandedKillSwitch Decide(
        bool markerPresent, int? enumeratedFilterCount) =>
        enumeratedFilterCount switch
        {
            > 0 => StrandedKillSwitch.Stranded,
            0 => StrandedKillSwitch.None,
            _ => markerPresent
                ? StrandedKillSwitch.Stranded
                : StrandedKillSwitch.None,
        };

    /// <summary>True when the marker is proven stale by a zero
    /// enumeration and may be cleared without elevation.</summary>
    public static bool MarkerIsStale(
        bool markerPresent, int? enumeratedFilterCount) =>
        markerPresent && enumeratedFilterCount == 0;

    /// <summary>Verdict with enabled and disabled counts apart.
    /// Any enabled filter is stranded and holding. Disabled-only
    /// filters hold nothing and read DisabledOnly, never
    /// Stranded. Either count unavailable falls back to the
    /// marker, exactly as the count-only verdict does.</summary>
    public static StrandedKillSwitch Decide(
        bool markerPresent, int? enabledCount, int? disabledCount) =>
        (enabledCount, disabledCount) switch
        {
            (> 0, _) => StrandedKillSwitch.Stranded,
            (0, > 0) => StrandedKillSwitch.DisabledOnly,
            (0, 0) => StrandedKillSwitch.None,
            _ => markerPresent
                ? StrandedKillSwitch.Stranded
                : StrandedKillSwitch.None,
        };

    /// <summary>Marker stale only when both counts prove zero;
    /// disabled filters still own the marker until swept.</summary>
    public static bool MarkerIsStale(
        bool markerPresent, int? enabledCount, int? disabledCount) =>
        markerPresent && enabledCount == 0 && disabledCount == 0;

    /// <summary>Plain narration per verdict; the disabled road
    /// says traffic is not held, because it is not.</summary>
    public static string Narration(StrandedKillSwitch verdict) =>
        verdict switch
        {
            StrandedKillSwitch.Stranded =>
                "stranded kill switch filters from a previous " +
                "session are holding; direct traffic stays " +
                "blocked until the elevated sweep removes them",
            StrandedKillSwitch.DisabledOnly =>
                "stranded kill switch filters from a previous " +
                "session are disabled and block nothing; direct " +
                "traffic is not held, and the elevated sweep " +
                "clears them on connect or disconnect",
            _ => "no stranded kill switch filters",
        };
}

public static class WfpKillSwitch
{
    // Own provider and sublayer, fixed forever so the sweep can find
    // and remove exactly ours and nothing else.
    public static readonly Guid ProviderKey =
        new("7d3a9c41-2b6e-4f08-9a51-3c8e5d2b6f70");
    public static readonly Guid SubLayerKey =
        new("7d3a9c42-2b6e-4f08-9a51-3c8e5d2b6f70");

    // fwpmu.h GUIDs, via OpenVPN block_dns.c; protocol and local
    // port read from fwpmu.h directly 2026-12-20.
    internal static readonly Guid LayerAleAuthConnectV4 =
        new("c38d57d1-05a7-4c33-904f-7fbceee60e82");
    internal static readonly Guid LayerAleAuthConnectV6 =
        new("4a72393b-319f-44bc-84c3-ba54dcb3b6b4");
    // fwpmu.h FWPM_LAYER_ALE_AUTH_RECV_ACCEPT_V4/V6, read from
    // the header text 2026-12-21 and cross-checked against a
    // second source naming both GUIDs as the ALE Receive/Accept
    // v4 and v6 layers. Not guessed.
    internal static readonly Guid LayerAleAuthRecvAcceptV4 =
        new("e1cd9fe7-f4b5-4273-96c0-592e487b8650");
    internal static readonly Guid LayerAleAuthRecvAcceptV6 =
        new("a3b42c97-9f04-4672-b87e-cee9c483257f");
    internal static readonly Guid ConditionAleAppId =
        new("d78e1e87-8644-4ea5-9437-d809ecefc971");
    internal static readonly Guid ConditionIpLocalInterface =
        new("4cd62a49-59c3-4969-b7f3-bda5d32890a4");
    internal static readonly Guid ConditionIpProtocol =
        new("3971ef2b-623e-4f9a-8cb1-6e79b806b9a7");
    internal static readonly Guid ConditionIpLocalPort =
        new("0c1ba1af-5765-453f-af22-a8f791ac775b");
    internal static readonly Guid ConditionIpRemotePort =
        new("c35a604d-d22b-4e1a-91b4-68f674ee674b");
    internal static readonly Guid ConditionIpRemoteAddress =
        new("b235ae9a-1d64-49b8-a44c-5ff3d9095045");
    // fwpmu.h FWPM_CONDITION_IP_LOCAL_ADDRESS, same header read.
    internal static readonly Guid ConditionIpLocalAddress =
        new("d9ee00de-c1ef-4617-bfe3-ffd8f5a08957");
    // fwpmu.h aliases, not separate GUIDs: FWPM_CONDITION_ICMP_
    // TYPE is FWPM_CONDITION_IP_LOCAL_PORT and FWPM_CONDITION_
    // ICMP_CODE is FWPM_CONDITION_IP_REMOTE_PORT. Named apart
    // here so NDP filters read as ICMP, not as ports.
    internal static readonly Guid ConditionIcmpType =
        new("0c1ba1af-5765-453f-af22-a8f791ac775b");
    internal static readonly Guid ConditionIcmpCode =
        new("c35a604d-d22b-4e1a-91b4-68f674ee674b");

    private static Guid[] AllLayers =>
    [
        LayerAleAuthConnectV4, LayerAleAuthConnectV6,
        LayerAleAuthRecvAcceptV4, LayerAleAuthRecvAcceptV6,
    ];

    // FWP_DATA_TYPE values, fwptypes.h.
    internal const uint FwpUint8 = 1;
    internal const uint FwpUint16 = 2;
    internal const uint FwpUint64 = 4;
    internal const uint FwpByteBlobType = 12;
    internal const uint FwpV4AddrMask = 0x100;
    internal const uint FwpV6AddrMask = 0x101;
    internal const uint MatchEqual = 0;
    internal const uint ActionBlock = 0x00001001;
    internal const uint ActionPermit = 0x00001002;
    internal const uint FlagPersistent = 0x00000001;
    // fwpmtypes.h: FWPM_FILTER_FLAG_DISABLED, returned on
    // enumeration when BFE disabled the filter; and
    // FWPM_PROVIDER_FLAG_DISABLED for its provider.
    internal const uint FlagFilterDisabled = 0x00000020;
    internal const uint FlagProviderDisabled = 0x00000010;
    // Highest sublayer weight: no other sublayer permit may sit
    // above the block and reopen a road around it.
    internal const ushort SubLayerWeight = 0xFFFF;
    internal const ushort DhcpV6ClientPort = 546;
    internal const ushort DhcpV6ServerPort = 547;
    private const uint RpcAuthnWinnt = 10;
    private const uint ErrorAlreadyExists = 0x80320009;
    private const uint ErrorNotFound = 0x80320008;
    private const uint ErrorFilterNotFound = 0x80320003;
    private const uint ErrorProviderNotFound = 0x80320005;
    private const uint ErrorSubLayerNotFound = 0x80320007;

    // Layout surface for tests: sizes and offsets as marshaled on
    // this process, against the fwpmtypes.h 64-bit shapes.
    internal static bool LayoutSupported => IntPtr.Size == 8;
    internal static int FilterStructSize => Marshal.SizeOf<FwpmFilter0>();
    internal static int ValueStructSize => Marshal.SizeOf<FwpValue0>();
    internal static int ConditionStructSize =>
        Marshal.SizeOf<FwpmFilterCondition0>();
    internal static int EnumTemplateStructSize =>
        Marshal.SizeOf<FwpmFilterEnumTemplate0>();
    internal static int ProviderStructSize =>
        Marshal.SizeOf<FwpmProvider0>();
    internal static int SubLayerStructSize =>
        Marshal.SizeOf<FwpmSubLayer0>();
    internal static int DisplayDataStructSize =>
        Marshal.SizeOf<FwpmDisplayData0>();
    internal static int ByteBlobStructSize =>
        Marshal.SizeOf<FwpByteBlob>();
    internal static int ActionStructSize => Marshal.SizeOf<FwpmAction0>();
    internal static int FilterProviderKeyOffset =>
        Marshal.OffsetOf<FwpmFilter0>(nameof(FwpmFilter0.ProviderKey))
            .ToInt32();
    internal static int FilterSubLayerKeyOffset =>
        Marshal.OffsetOf<FwpmFilter0>(nameof(FwpmFilter0.SubLayerKey))
            .ToInt32();
    internal static int FilterWeightOffset =>
        Marshal.OffsetOf<FwpmFilter0>(nameof(FwpmFilter0.Weight))
            .ToInt32();
    internal static int FilterActionOffset =>
        Marshal.OffsetOf<FwpmFilter0>(nameof(FwpmFilter0.Action))
            .ToInt32();
    internal static int FilterContextOffset =>
        Marshal.OffsetOf<FwpmFilter0>(nameof(FwpmFilter0.Context))
            .ToInt32();
    internal static int FilterReservedOffset =>
        Marshal.OffsetOf<FwpmFilter0>(nameof(FwpmFilter0.Reserved))
            .ToInt32();
    internal static int FilterIdOffset =>
        Marshal.OffsetOf<FwpmFilter0>(nameof(FwpmFilter0.FilterId))
            .ToInt32();
    internal static int FilterEffectiveWeightOffset =>
        Marshal.OffsetOf<FwpmFilter0>(
            nameof(FwpmFilter0.EffectiveWeight)).ToInt32();
    internal static int ConditionValueOffset =>
        Marshal.OffsetOf<FwpmFilterCondition0>(
            nameof(FwpmFilterCondition0.ConditionValue)).ToInt32();
    internal static int ValueUnionOffset =>
        Marshal.OffsetOf<FwpValue0>(nameof(FwpValue0.Pointer)).ToInt32();
    internal static int ByteBlobDataOffset =>
        Marshal.OffsetOf<FwpByteBlob>(nameof(FwpByteBlob.Data))
            .ToInt32();
    internal static FwpValue0 UInt16ValueForTest(ushort value) =>
        FwpValue0.FromUInt16(value);
    internal static FwpValue0 UInt8ValueForTest(byte value) =>
        FwpValue0.FromUInt8(value);

    /// <summary>Install the full filter set or none of it, in
    /// one WFP transaction: provider and sublayer verified or
    /// recreated, every block added before any permit, commit
    /// makes the set visible at once. A failure aborts, which
    /// restores the prior set (an earlier block keeps holding;
    /// no prior set means the throw itself is the loud signal,
    /// never a silent fail-open). An abort failure throws with
    /// the added filter IDs so the caller keeps owning them.
    /// After commit, stale provider filters from a crashed
    /// session are removed; failures there are reported in the
    /// result, never hidden and never a reason to drop the new
    /// block.</summary>
    public static WfpInstallResult Install(KillSwitchSpec spec)
    {
        if (spec.Refusal is { } refusal)
        {
            throw new InvalidOperationException(refusal);
        }
        var engine = OpenEngine();
        var added = new List<ulong>();
        var allocations = new List<IntPtr>();
        try
        {
            var stale = EnumerateProviderFilters(engine)
                .Select(f => f.Id).ToList();
            var begin = FwpmTransactionBegin0(engine, 0);
            if (begin != 0)
            {
                // No transaction, no install: a non-transactional
                // partial set is exactly the fail-open shape the
                // transaction exists to refuse.
                throw new WfpException("transaction begin", begin);
            }
            try
            {
                EnsureProviderAndSubLayer(engine, allocations, stale);
                // Blocks first, all four layers, lowest weight in
                // our sublayer. Inside the transaction nothing is
                // visible yet; the order is the second lock if a
                // future road ever installs without one.
                foreach (var layer in AllLayers)
                {
                    added.Add(AddFilter(engine, allocations, layer,
                        ActionBlock, weight: 0x1000000000000000));
                }
                foreach (var (layer, v6, inbound) in new[]
                {
                    (LayerAleAuthConnectV4, false, false),
                    (LayerAleAuthConnectV6, true, false),
                    (LayerAleAuthRecvAcceptV4, false, true),
                    (LayerAleAuthRecvAcceptV6, true, true),
                })
                {
                    AddPermits(engine, allocations, spec,
                        layer, v6, inbound, added);
                }
                var commit = FwpmTransactionCommit0(engine);
                if (commit != 0)
                {
                    throw new WfpException("transaction commit", commit);
                }
            }
            catch (Exception installFailure)
            {
                var abort = FwpmTransactionAbort0(engine);
                if (abort != 0)
                {
                    throw new WfpException(
                        "install abort, filter state unknown, " +
                        "added filters: " + string.Join(",", added),
                        abort, installFailure);
                }
                throw;
            }
            var staleLeft = new List<ulong>();
            string? staleError = null;
            foreach (var id in stale.Except(added))
            {
                var result = FwpmFilterDeleteById0(engine, id);
                if (result != 0 && !IsNotFound(result))
                {
                    staleLeft.Add(id);
                    staleError = $"stale filter {id} delete error 0x{result:X8}";
                }
            }
            return new WfpInstallResult(added, staleLeft, staleError);
        }
        finally
        {
            foreach (var ptr in allocations)
            {
                Marshal.FreeHGlobal(ptr);
            }
            FwpmEngineClose0(engine);
        }
    }

    /// <summary>Permit set for one layer. Outbound carries the
    /// app paths; inbound carries only the narrowed LAN guest
    /// road when the spec names it (app id, listen port, bind
    /// address, TCP and UDP, v4 only), never a bare app permit
    /// that would open every core listening socket. TUN,
    /// loopback, DHCP and NDP ride both directions, narrowed
    /// per direction below.</summary>
    private static void AddPermits(
        IntPtr engine, List<IntPtr> allocations, KillSwitchSpec spec,
        Guid layer, bool v6, bool inbound, List<ulong> added)
    {
        if (!inbound)
        {
            foreach (var appPath in spec.PermitAppPaths)
            {
                added.Add(AddFilter(engine, allocations, layer, ActionPermit,
                    weight: 0xF000000000000000,
                    ConditionAppId(appPath, allocations)));
            }
        }
        if (inbound && !v6 && spec.LanListen is { } lan)
        {
            // Guest road only: the supervisor Xray guest inbound
            // is IPv4, TCP plus UDP (udp:true). Local address
            // narrows to the bind the panel shows; the wildcard
            // fallback bind carries no address condition and
            // rests on app id plus port alone, named in the spec.
            foreach (var protocol in new byte[] { 6, 17 })
            foreach (var (remote, mask) in lan.RemoteRanges())
            {
                var conditions = new List<FwpmFilterCondition0>
                {
                    ConditionAppId(lan.AppPath, allocations),
                    ConditionUint8(ConditionIpProtocol, protocol),
                    ConditionUint16(ConditionIpLocalPort,
                        (ushort)lan.Port),
                    ConditionV4Address(allocations,
                        ConditionIpRemoteAddress, remote, mask),
                };
                if (lan.LocalAddressV4 is { } bind)
                {
                    conditions.Add(ConditionV4Address(allocations,
                        ConditionIpLocalAddress, bind, 0xFFFFFFFF));
                }
                added.Add(AddFilter(engine, allocations, layer,
                    ActionPermit, weight: 0xA000000000000000,
                    conditions.ToArray()));
            }
        }
        if (spec.TunInterfaceLuid is { } luid)
        {
            added.Add(AddFilter(engine, allocations, layer, ActionPermit,
                weight: 0xE000000000000000,
                ConditionUint64(ConditionIpLocalInterface, luid, allocations)));
        }
        if (spec.PermitLoopback)
        {
            added.Add(AddFilter(engine, allocations, layer, ActionPermit,
                weight: 0xD000000000000000,
                v6 ? ConditionV6Loopback(allocations)
                   : ConditionV4Loopback(allocations)));
            if (v6)
            {
                // IPv4-mapped loopback ::ffff:127.0.0.0/104: a
                // dual-stack socket dialing or accepting mapped
                // 127.x is loopback, not egress.
                added.Add(AddFilter(engine, allocations, layer,
                    ActionPermit, weight: 0xD000000000000000,
                    ConditionV6MappedLoopback(allocations)));
            }
        }
        if (spec.PermitDhcp && !v6 && !inbound)
        {
            // DHCP narrowed to the actual road: UDP, local
            // port 68, remote port 67, destination the limited
            // broadcast. A bare remote-port-67 permit would let
            // any app talk TCP or UDP to anything on port 67
            // outside the tunnel. Unicast renewal to the server
            // address stays blocked while the switch is up; the
            // lease road that matters at connect time is
            // broadcast, and the device gate proves it.
            added.Add(AddFilter(engine, allocations, layer, ActionPermit,
                weight: 0xC000000000000000,
                ConditionUint8(ConditionIpProtocol, 17),
                ConditionUint16(ConditionIpLocalPort, 68),
                ConditionUint16(ConditionIpRemotePort, 67),
                ConditionV4Address(allocations,
                    ConditionIpRemoteAddress, 0xFFFFFFFF, 0xFFFFFFFF)));
        }
        if (spec.PermitDhcp && !v6 && inbound)
        {
            // DHCP reply road: UDP to local port 68 from remote
            // port 67. The server address is not in the spec, so
            // no remote-address narrowing is possible; the port
            // pair is the narrowing, and the socket is the
            // system DHCP client, not an app listener.
            added.Add(AddFilter(engine, allocations, layer, ActionPermit,
                weight: 0xC000000000000000,
                ConditionUint8(ConditionIpProtocol, 17),
                ConditionUint16(ConditionIpLocalPort, 68),
                ConditionUint16(ConditionIpRemotePort, 67)));
        }
        if (spec.PermitDhcp && v6 && !inbound)
        {
            // DHCPv6 narrowed the same way: UDP, local port 546,
            // remote port 547, destination only
            // All_DHCP_Relay_Agents_and_Servers ff02::1:2.
            // Without it an IPv6 lease cannot renew while the
            // switch is up; with a bare port permit any app
            // could talk UDP to anything on 547. Unicast renewal
            // stays blocked, matching v4.
            added.Add(AddFilter(engine, allocations, layer, ActionPermit,
                weight: 0xC000000000000000,
                ConditionUint8(ConditionIpProtocol, 17),
                ConditionUint16(ConditionIpLocalPort, DhcpV6ClientPort),
                ConditionUint16(ConditionIpRemotePort, DhcpV6ServerPort),
                ConditionV6DhcpMulticast(allocations)));
        }
        if (spec.PermitDhcp && v6 && inbound)
        {
            // DHCPv6 reply: UDP to local 546 from remote 547,
            // source narrowed to link-local fe80::/10, where a
            // relay or server answer on the link comes from.
            added.Add(AddFilter(engine, allocations, layer, ActionPermit,
                weight: 0xC000000000000000,
                ConditionUint8(ConditionIpProtocol, 17),
                ConditionUint16(ConditionIpLocalPort, DhcpV6ClientPort),
                ConditionUint16(ConditionIpRemotePort, DhcpV6ServerPort),
                ConditionV6Prefix(allocations,
                    ConditionIpRemoteAddress, 0xFE, 0x80, 10)));
        }
        if (v6)
        {
            AddNdpPermits(engine, allocations, layer, inbound, added);
        }
    }

    /// <summary>NDP, narrowed as far as the ALE conditions
    /// allow: protocol 58, one ICMPv6 type and code 0 per
    /// filter, and the tightest destination or source prefix
    /// that type actually uses, inside ff02::/10 and fe80::/10.
    /// Outbound: Router Solicitation 133 to ff02::2 only,
    /// Neighbor Solicitation 135 to the solicited-node
    /// ff02::1:ff00:0/104 or a link-local peer, Neighbor
    /// Advertisement 136 to a link-local peer or ff02::1.
    /// Inbound: Router Advertisement 134 and Neighbor
    /// Advertisement 136 only from link-local, Neighbor
    /// Solicitation 135 only from link-local or the unspecified
    /// address (duplicate address detection), to solicited-node
    /// or link-local. No local-address condition outbound: the
    /// DAD source is the unspecified address, and narrowing it
    /// to fe80::/10 would break address configuration. Kernel
    /// NDP may never reach ALE at all; where it does, these
    /// permits are the road, and no other ICMPv6 type rides.</summary>
    private static void AddNdpPermits(
        IntPtr engine, List<IntPtr> allocations, Guid layer,
        bool inbound, List<ulong> added)
    {
        void Permit(ushort type, params FwpmFilterCondition0[] address)
        {
            var conditions = new List<FwpmFilterCondition0>
            {
                ConditionUint8(ConditionIpProtocol, 58),
                ConditionUint16(ConditionIcmpType, type),
                ConditionUint16(ConditionIcmpCode, 0),
            };
            conditions.AddRange(address);
            added.Add(AddFilter(engine, allocations, layer, ActionPermit,
                weight: 0xB000000000000000, conditions.ToArray()));
        }
        FwpmFilterCondition0 Remote(byte b0, byte b1, byte prefix) =>
            ConditionV6Prefix(allocations,
                ConditionIpRemoteAddress, b0, b1, prefix);
        FwpmFilterCondition0 Local(byte b0, byte b1, byte prefix) =>
            ConditionV6Prefix(allocations,
                ConditionIpLocalAddress, b0, b1, prefix);
        if (!inbound)
        {
            Permit(133, ConditionV6Exact(allocations,
                ConditionIpRemoteAddress,
                new byte[] { 0xFF, 0x02, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2 }));
            Permit(135, ConditionV6SolicitedNode(allocations,
                ConditionIpRemoteAddress));
            Permit(135, Remote(0xFE, 0x80, 10));
            Permit(136, Remote(0xFE, 0x80, 10));
            Permit(136, ConditionV6Exact(allocations,
                ConditionIpRemoteAddress,
                new byte[] { 0xFF, 0x02, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1 }));
        }
        else
        {
            Permit(134, Remote(0xFE, 0x80, 10));
            Permit(135, Remote(0xFE, 0x80, 10),
                ConditionV6SolicitedNode(allocations,
                    ConditionIpLocalAddress));
            Permit(135, Remote(0xFE, 0x80, 10), Local(0xFE, 0x80, 10));
            Permit(135, ConditionV6Exact(allocations,
                    ConditionIpRemoteAddress, new byte[16]),
                ConditionV6SolicitedNode(allocations,
                    ConditionIpLocalAddress));
            Permit(136, Remote(0xFE, 0x80, 10), Local(0xFE, 0x80, 10));
            Permit(136, Remote(0xFE, 0x80, 10),
                ConditionV6Exact(allocations, ConditionIpLocalAddress,
                    new byte[] { 0xFF, 0x02, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1 }));
        }
    }

    /// <summary>Remove filters only, provider and sublayer stay.
    /// This is the reload road: replacing one set with another must
    /// never tear down the provider the new set references. Every
    /// deletion is error-checked; not-found is already-clean, any
    /// other error throws after attempting the rest, naming the IDs
    /// that remain.</summary>
    public static void RemoveFilters(IReadOnlyList<ulong> filterIds)
    {
        var engine = OpenEngine();
        try
        {
            var failed = DeleteFilters(engine, filterIds);
            if (failed.Count > 0)
            {
                throw new WfpException(
                    $"filter delete, still present: {string.Join(",", failed)}",
                    failed[0].Error);
            }
        }
        finally
        {
            FwpmEngineClose0(engine);
        }
    }

    /// <summary>Provider and sublayer teardown, split from filter
    /// removal. Call only once no filters remain. Error-checked;
    /// not-found is already-clean.</summary>
    public static void RemoveProvider()
    {
        var engine = OpenEngine();
        try
        {
            var subLayer = SubLayerKey;
            var result = FwpmSubLayerDeleteByKey0(engine, ref subLayer);
            if (result != 0 && result != ErrorSubLayerNotFound &&
                result != ErrorNotFound)
            {
                throw new WfpException("sublayer delete", result);
            }
            var provider = ProviderKey;
            result = FwpmProviderDeleteByKey0(engine, ref provider);
            if (result != 0 && result != ErrorProviderNotFound &&
                result != ErrorNotFound)
            {
                throw new WfpException("provider delete", result);
            }
        }
        finally
        {
            FwpmEngineClose0(engine);
        }
    }

    /// <summary>Full removal for clean disconnect: filters first,
    /// teardown only when they are gone. A filter that refuses
    /// keeps the provider standing and throws.</summary>
    public static void Remove(IReadOnlyList<ulong> filterIds)
    {
        RemoveFilters(filterIds);
        RemoveProvider();
    }

    /// <summary>Crash-recovery sweep: enumerate every persistent
    /// filter our provider owns on all four ALE layers, enabled
    /// and disabled alike, delete them with error checking, then tear the provider down. Works
    /// when the recorded IDs are lost, which is exactly the crash
    /// shape it exists for. Returns how many filters were found.</summary>
    public static int SweepPersistent()
    {
        var engine = OpenEngine();
        try
        {
            var ids = EnumerateProviderFilters(engine)
                .Select(f => f.Id).ToList();
            var failed = DeleteFilters(engine, ids);
            if (failed.Count > 0)
            {
                throw new WfpException(
                    $"sweep filter delete, still present: " +
                    $"{string.Join(",", failed)}",
                    failed[0].Error);
            }
            var subLayer = SubLayerKey;
            var result = FwpmSubLayerDeleteByKey0(engine, ref subLayer);
            if (result != 0 && result != ErrorSubLayerNotFound &&
                result != ErrorNotFound)
            {
                throw new WfpException("sweep sublayer delete", result);
            }
            var provider = ProviderKey;
            result = FwpmProviderDeleteByKey0(engine, ref provider);
            if (result != 0 && result != ErrorProviderNotFound &&
                result != ErrorNotFound)
            {
                throw new WfpException("sweep provider delete", result);
            }
            return ids.Count;
        }
        finally
        {
            FwpmEngineClose0(engine);
        }
    }

    /// <summary>Read-only stranded-filter detection for launch:
    /// count our enabled provider filters without changing
    /// anything. Disabled filters block nothing and are not
    /// counted here; TryCountProviderFilterStates keeps the two
    /// apart for narration. Returns null when Windows refuses
    /// the engine open or the enumeration to this (unelevated)
    /// caller; the caller then falls back to the marker file
    /// instead of guessing or prompting UAC just to look.</summary>
    public static int? TryCountProviderFilters() =>
        TryCountProviderFilterStates()?.Enabled;

    /// <summary>Enabled and disabled counts apart, same
    /// read-only road and same null contract as
    /// TryCountProviderFilters.</summary>
    public static ProviderFilterState? TryCountProviderFilterStates()
    {
        if (!LayoutSupported)
        {
            return null;
        }
        IntPtr engine;
        try
        {
            var result = FwpmEngineOpen0(
                null, RpcAuthnWinnt, IntPtr.Zero, IntPtr.Zero, out engine);
            if (result != 0)
            {
                return null;
            }
        }
        catch (Exception ex) when (ex is DllNotFoundException
            or EntryPointNotFoundException)
        {
            return null;
        }
        try
        {
            var filters = EnumerateProviderFilters(engine);
            return new ProviderFilterState(
                filters.Count(f => !f.Disabled),
                filters.Count(f => f.Disabled));
        }
        catch (WfpException)
        {
            return null;
        }
        finally
        {
            FwpmEngineClose0(engine);
        }
    }

    private static bool IsNotFound(uint result) =>
        result is ErrorNotFound or ErrorFilterNotFound;

    private sealed record DeleteFailure(ulong Id, uint Error)
    {
        public override string ToString() => $"{Id} (0x{Error:X8})";
    }

    private static List<DeleteFailure> DeleteFilters(
        IntPtr engine, IReadOnlyList<ulong> filterIds)
    {
        var failed = new List<DeleteFailure>();
        foreach (var id in filterIds.Distinct())
        {
            var result = FwpmFilterDeleteById0(engine, id);
            if (result != 0 && !IsNotFound(result))
            {
                failed.Add(new DeleteFailure(id, result));
            }
        }
        return failed;
    }

    private sealed record ProviderFilter(ulong Id, bool Disabled);

    /// <summary>Enumerate by provider on all four layers our
    /// filters use, reading each filter's Flags so a disabled
    /// filter (0x20) is never mistaken for a holding block.
    /// Each returned filter is re-checked against provider and
    /// sublayer before its ID is trusted, so a template surprise
    /// cannot widen the sweep onto someone else's filters.</summary>
    private static List<ProviderFilter> EnumerateProviderFilters(
        IntPtr engine)
    {
        var found = new Dictionary<ulong, bool>();
        foreach (var layer in AllLayers)
        {
            var providerKeyPtr = Marshal.AllocHGlobal(16);
            try
            {
                Marshal.StructureToPtr(ProviderKey, providerKeyPtr, false);
                var template = new FwpmFilterEnumTemplate0
                {
                    ProviderKey = providerKeyPtr,
                    LayerKey = layer,
                    // FWP_FILTER_ENUM_OVERLAPPING: the sweep net is
                    // the wider one. The template carries no
                    // conditions, and every returned filter is
                    // re-checked against provider and sublayer
                    // below, so width here cannot widen the sweep
                    // onto another provider's filters.
                    EnumType = 1,
                    Flags = 0,
                    ProviderContextTemplate = IntPtr.Zero,
                    NumFilterConditions = 0,
                    FilterCondition = IntPtr.Zero,
                    ActionMask = 0xFFFFFFFF,
                    CalloutKey = IntPtr.Zero,
                };
                var result = FwpmFilterCreateEnumHandle0(
                    engine, ref template, out var enumHandle);
                if (result == ErrorProviderNotFound || result == ErrorNotFound)
                {
                    // First install, or a sweep after a clean
                    // removal: no provider means no filters of ours.
                    continue;
                }
                if (result != 0)
                {
                    throw new WfpException("filter enum handle", result);
                }
                try
                {
                    while (true)
                    {
                        result = FwpmFilterEnum0(
                            engine, enumHandle, 64,
                            out var entries, out var returned);
                        if (result != 0)
                        {
                            throw new WfpException("filter enum", result);
                        }
                        try
                        {
                            if (returned == 0)
                            {
                                break;
                            }
                            for (var i = 0; i < returned; i++)
                            {
                                var filterPtr = Marshal.ReadIntPtr(
                                    entries, i * IntPtr.Size);
                                var filter = Marshal
                                    .PtrToStructure<FwpmFilter0>(filterPtr);
                                if (filter.SubLayerKey != SubLayerKey ||
                                    filter.ProviderKey == IntPtr.Zero ||
                                    Marshal.PtrToStructure<Guid>(
                                        filter.ProviderKey) != ProviderKey)
                                {
                                    continue;
                                }
                                var disabled = (filter.Flags &
                                    FlagFilterDisabled) != 0;
                                // A filter seen twice keeps the
                                // enabled reading: one enabled
                                // sighting means it can hold.
                                found[filter.FilterId] =
                                    found.TryGetValue(filter.FilterId,
                                        out var was) && !was
                                        ? false
                                        : disabled;
                            }
                        }
                        finally
                        {
                            if (entries != IntPtr.Zero)
                            {
                                FwpmFreeMemory0(ref entries);
                            }
                        }
                    }
                }
                finally
                {
                    var destroy = FwpmFilterDestroyEnumHandle0(engine, enumHandle);
                    if (destroy != 0)
                    {
                        throw new WfpException("filter enum destroy", destroy);
                    }
                }
            }
            finally
            {
                Marshal.FreeHGlobal(providerKeyPtr);
            }
        }
        return found.Select(kv => new ProviderFilter(kv.Key, kv.Value))
            .ToList();
    }

    private static IntPtr OpenEngine()
    {
        if (!LayoutSupported)
        {
            // The explicit FWP_VALUE0 and context-union offsets are
            // the 64-bit shapes. Refusing beats handing BFE a
            // struct whose union sits 4 bytes from where it reads.
            throw new PlatformNotSupportedException(
                "WFP kill switch needs a 64-bit process");
        }
        var result = FwpmEngineOpen0(
            null, RpcAuthnWinnt, IntPtr.Zero, IntPtr.Zero, out var engine);
        if (result != 0)
        {
            throw new WfpException("engine open", result);
        }
        return engine;
    }

    private static IntPtr Alloc(List<IntPtr> allocations, int bytes)
    {
        var ptr = Marshal.AllocHGlobal(bytes);
        allocations.Add(ptr);
        for (var i = 0; i < bytes; i++)
        {
            Marshal.WriteByte(ptr, i, 0);
        }
        return ptr;
    }

    private static IntPtr WideString(List<IntPtr> allocations, string text)
    {
        var ptr = Marshal.StringToHGlobalUni(text);
        allocations.Add(ptr);
        return ptr;
    }

    /// <summary>Provider and sublayer, verified before trust.
    /// An existing provider must be persistent, not disabled,
    /// and carry no service name (a named service that is not
    /// auto-start is exactly how BFE disables its filters). An
    /// existing sublayer must belong to our provider, be
    /// persistent, and carry the full 0xFFFF weight. Anything
    /// else is recreated inside the install transaction: stale
    /// filters go first, then sublayer, then provider, so the
    /// abort road restores the whole prior set untouched and no
    /// window opens between delete and re-add. AlreadyExists
    /// from an add is verified the same way, never waved
    /// through: a mismatch there throws and aborts.</summary>
    private static void EnsureProviderAndSubLayer(
        IntPtr engine, List<IntPtr> allocations,
        IReadOnlyList<ulong> staleIds)
    {
        var (providerFound, providerOk) = ProviderShape(engine);
        var (subLayerFound, subLayerOk) = SubLayerShape(engine);
        if (!providerOk || !subLayerOk)
        {
            var failed = DeleteFilters(engine, staleIds);
            if (failed.Count > 0)
            {
                throw new WfpException(
                    "recreate provider, stale filters still " +
                    $"present: {string.Join(",", failed)}",
                    failed[0].Error);
            }
            if (subLayerFound)
            {
                var key = SubLayerKey;
                var result = FwpmSubLayerDeleteByKey0(engine, ref key);
                if (result != 0 && result != ErrorSubLayerNotFound &&
                    result != ErrorNotFound)
                {
                    throw new WfpException("sublayer recreate delete", result);
                }
                subLayerFound = false;
            }
            if (!providerOk && providerFound)
            {
                var key = ProviderKey;
                var result = FwpmProviderDeleteByKey0(engine, ref key);
                if (result != 0 && result != ErrorProviderNotFound &&
                    result != ErrorNotFound)
                {
                    throw new WfpException("provider recreate delete", result);
                }
                providerFound = false;
            }
        }
        if (!providerFound)
        {
            AddProvider(engine, allocations);
        }
        if (!subLayerFound)
        {
            AddSubLayer(engine, allocations);
        }
    }

    /// <summary>Found and ours-in-shape, judged while the
    /// WFP-owned block is still alive; nothing points into it
    /// after FwpmFreeMemory0.</summary>
    private static (bool Found, bool Ours) ProviderShape(IntPtr engine)
    {
        var key = ProviderKey;
        var result = FwpmProviderGetByKey0(engine, ref key, out var ptr);
        if (result == ErrorProviderNotFound || result == ErrorNotFound)
        {
            return (false, false);
        }
        if (result != 0)
        {
            throw new WfpException("provider get", result);
        }
        try
        {
            var provider = Marshal.PtrToStructure<FwpmProvider0>(ptr);
            return (true,
                provider.ProviderKey == ProviderKey &&
                (provider.Flags & FlagPersistent) != 0 &&
                (provider.Flags & FlagProviderDisabled) == 0 &&
                provider.ServiceName == IntPtr.Zero);
        }
        finally
        {
            FwpmFreeMemory0(ref ptr);
        }
    }

    private static (bool Found, bool Ours) SubLayerShape(IntPtr engine)
    {
        var key = SubLayerKey;
        var result = FwpmSubLayerGetByKey0(engine, ref key, out var ptr);
        if (result == ErrorSubLayerNotFound || result == ErrorNotFound)
        {
            return (false, false);
        }
        if (result != 0)
        {
            throw new WfpException("sublayer get", result);
        }
        try
        {
            var subLayer = Marshal.PtrToStructure<FwpmSubLayer0>(ptr);
            return (true,
                subLayer.SubLayerKey == SubLayerKey &&
                (subLayer.Flags & FlagPersistent) != 0 &&
                subLayer.Weight == SubLayerWeight &&
                subLayer.ProviderKey != IntPtr.Zero &&
                Marshal.PtrToStructure<Guid>(subLayer.ProviderKey)
                    == ProviderKey);
        }
        finally
        {
            FwpmFreeMemory0(ref ptr);
        }
    }

    private static void AddProvider(IntPtr engine, List<IntPtr> allocations)
    {
        var provider = new FwpmProvider0
        {
            ProviderKey = ProviderKey,
            DisplayData = new FwpmDisplayData0
            {
                Name = WideString(allocations, "WayOut kill switch"),
            },
            Flags = FlagPersistent,
        };
        var result = FwpmProviderAdd0(engine, ref provider, IntPtr.Zero);
        if (result == ErrorAlreadyExists)
        {
            // Raced or pre-existing: trust only after the same
            // verification Ensure applies. A provider that is
            // not ours in shape aborts the install.
            if (!ProviderShape(engine).Ours)
            {
                throw new WfpException(
                    "provider already exists with wrong shape", result);
            }
            return;
        }
        if (result != 0)
        {
            throw new WfpException("provider add", result);
        }
    }

    private static void AddSubLayer(IntPtr engine, List<IntPtr> allocations)
    {
        var providerKey = Alloc(allocations, 16);
        Marshal.StructureToPtr(ProviderKey, providerKey, false);
        var subLayer = new FwpmSubLayer0
        {
            SubLayerKey = SubLayerKey,
            DisplayData = new FwpmDisplayData0
            {
                Name = WideString(allocations, "WayOut kill switch"),
            },
            Flags = FlagPersistent,
            ProviderKey = providerKey,
            Weight = SubLayerWeight,
        };
        var result = FwpmSubLayerAdd0(engine, ref subLayer, IntPtr.Zero);
        if (result == ErrorAlreadyExists)
        {
            if (!SubLayerShape(engine).Ours)
            {
                throw new WfpException(
                    "sublayer already exists with wrong shape", result);
            }
            return;
        }
        if (result != 0)
        {
            throw new WfpException("sublayer add", result);
        }
    }

    private static ulong AddFilter(
        IntPtr engine, List<IntPtr> allocations, Guid layer,
        uint action, ulong weight,
        params FwpmFilterCondition0[] conditions)
    {
        var providerKey = Alloc(allocations, 16);
        Marshal.StructureToPtr(ProviderKey, providerKey, false);
        var weightPtr = Alloc(allocations, 8);
        Marshal.WriteInt64(weightPtr, unchecked((long)weight));
        var conditionsPtr = IntPtr.Zero;
        if (conditions.Length > 0)
        {
            var conditionSize = Marshal.SizeOf<FwpmFilterCondition0>();
            conditionsPtr = Alloc(allocations, conditionSize * conditions.Length);
            for (var i = 0; i < conditions.Length; i++)
            {
                Marshal.StructureToPtr(
                    conditions[i],
                    new IntPtr(conditionsPtr.ToInt64() + (i * conditionSize)),
                    false);
            }
        }
        var filter = new FwpmFilter0
        {
            FilterKey = Guid.NewGuid(),
            DisplayData = new FwpmDisplayData0
            {
                Name = WideString(allocations, "WayOut kill switch"),
            },
            Flags = FlagPersistent,
            ProviderKey = providerKey,
            LayerKey = layer,
            SubLayerKey = SubLayerKey,
            Weight = FwpValue0.FromPointer(FwpUint64, weightPtr),
            NumFilterConditions = (uint)conditions.Length,
            FilterCondition = conditionsPtr,
            Action = new FwpmAction0 { Type = action },
            // Context union zeroed: rawContext 0, no provider
            // context flag, so BFE reads the first 8 bytes.
            Context = new FwpmFilterContext { RawContext = 0 },
        };
        var result = FwpmFilterAdd0(engine, ref filter, IntPtr.Zero, out var filterId);
        if (result != 0)
        {
            throw new WfpException("filter add", result);
        }
        return filterId;
    }

    private static FwpmFilterCondition0 ConditionAppId(
        string appPath, List<IntPtr> allocations)
    {
        var result = FwpmGetAppIdFromFileName0(appPath, out var blobPtr);
        if (result != 0)
        {
            throw new WfpException("app id from file name", result);
        }
        try
        {
            // Blob memory is WFP-owned; copy it so our lifetime is plain.
            var blob = Marshal.PtrToStructure<FwpByteBlob>(blobPtr);
            if (blob.Size == 0 || blob.Data == IntPtr.Zero)
            {
                throw new WfpException("app id from file name, empty blob", 0);
            }
            var dataCopy = Alloc(allocations, (int)blob.Size);
            var bytes = new byte[blob.Size];
            Marshal.Copy(blob.Data, bytes, 0, bytes.Length);
            Marshal.Copy(bytes, 0, dataCopy, bytes.Length);
            var blobCopy = Alloc(allocations, Marshal.SizeOf<FwpByteBlob>());
            Marshal.StructureToPtr(
                new FwpByteBlob { Size = blob.Size, Data = dataCopy },
                blobCopy, false);
            return new FwpmFilterCondition0
            {
                FieldKey = ConditionAleAppId,
                MatchType = MatchEqual,
                ConditionValue = FwpValue0.FromPointer(FwpByteBlobType, blobCopy),
            };
        }
        finally
        {
            FwpmFreeMemory0(ref blobPtr);
        }
    }

    private static FwpmFilterCondition0 ConditionUint64(
        Guid field, ulong value, List<IntPtr> allocations)
    {
        // uint64 is the pointer-shaped integer in FWP_VALUE0.
        var ptr = Alloc(allocations, 8);
        Marshal.WriteInt64(ptr, unchecked((long)value));
        return new FwpmFilterCondition0
        {
            FieldKey = field,
            MatchType = MatchEqual,
            ConditionValue = FwpValue0.FromPointer(FwpUint64, ptr),
        };
    }

    private static FwpmFilterCondition0 ConditionUint16(Guid field, ushort value) =>
        new()
        {
            FieldKey = field,
            MatchType = MatchEqual,
            // Inline in the union, never a pointer to a ushort.
            ConditionValue = FwpValue0.FromUInt16(value),
        };

    private static FwpmFilterCondition0 ConditionUint8(Guid field, byte value) =>
        new()
        {
            FieldKey = field,
            MatchType = MatchEqual,
            ConditionValue = FwpValue0.FromUInt8(value),
        };

    private static FwpmFilterCondition0 ConditionV4Loopback(
        List<IntPtr> allocations) =>
        ConditionV4Address(allocations, ConditionIpRemoteAddress,
            0x7F000000, 0xFF000000);

    private static FwpmFilterCondition0 ConditionV4Address(
        List<IntPtr> allocations, Guid field, uint address, uint mask)
    {
        // FWP_V4_ADDR_AND_MASK, host byte order: 192.168.1.5 is
        // 0xC0A80105 here, first octet in the high byte.
        var ptr = Alloc(allocations, 8);
        Marshal.WriteInt32(ptr, unchecked((int)address));
        Marshal.WriteInt32(ptr + 4, unchecked((int)mask));
        return new FwpmFilterCondition0
        {
            FieldKey = field,
            MatchType = MatchEqual,
            ConditionValue = FwpValue0.FromPointer(FwpV4AddrMask, ptr),
        };
    }

    private static FwpmFilterCondition0 ConditionV6Loopback(
        List<IntPtr> allocations)
    {
        var address = new byte[16];
        address[15] = 1; // ::1
        return ConditionV6Address(allocations,
            ConditionIpRemoteAddress, address, 128);
    }

    private static FwpmFilterCondition0 ConditionV6MappedLoopback(
        List<IntPtr> allocations)
    {
        var address = new byte[16];
        address[10] = 0xFF;
        address[11] = 0xFF;
        address[12] = 127; // ::ffff:127.0.0.0/104
        return ConditionV6Address(allocations,
            ConditionIpRemoteAddress, address, 104);
    }

    private static FwpmFilterCondition0 ConditionV6DhcpMulticast(
        List<IntPtr> allocations)
    {
        var address = new byte[16];
        address[0] = 0xFF;
        address[1] = 0x02;
        address[13] = 1;
        address[15] = 2; // ff02::1:2
        return ConditionV6Address(allocations,
            ConditionIpRemoteAddress, address, 128);
    }

    /// <summary>Two leading bytes plus a prefix length, for
    /// ff02::/10 and fe80::/10 shaped permits.</summary>
    private static FwpmFilterCondition0 ConditionV6Prefix(
        List<IntPtr> allocations, Guid field,
        byte first, byte second, byte prefixLength)
    {
        var address = new byte[16];
        address[0] = first;
        address[1] = second;
        return ConditionV6Address(allocations, field, address, prefixLength);
    }

    private static FwpmFilterCondition0 ConditionV6SolicitedNode(
        List<IntPtr> allocations, Guid field)
    {
        var address = new byte[16];
        address[0] = 0xFF;
        address[1] = 0x02;
        address[11] = 1;
        address[12] = 0xFF; // ff02::1:ff00:0/104
        return ConditionV6Address(allocations, field, address, 104);
    }

    private static FwpmFilterCondition0 ConditionV6Exact(
        List<IntPtr> allocations, Guid field, byte[] address) =>
        ConditionV6Address(allocations, field, address, 128);

    private static FwpmFilterCondition0 ConditionV6Address(
        List<IntPtr> allocations, Guid field,
        byte[] address, byte prefixLength)
    {
        // FWP_V6_ADDR_AND_MASK: 16 address bytes plus prefix length.
        var ptr = Alloc(allocations, 17);
        Marshal.Copy(address, 0, ptr, 16);
        Marshal.WriteByte(ptr + 16, prefixLength);
        return new FwpmFilterCondition0
        {
            FieldKey = field,
            MatchType = MatchEqual,
            ConditionValue = FwpValue0.FromPointer(FwpV6AddrMask, ptr),
        };
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct FwpmDisplayData0
    {
        public IntPtr Name;
        public IntPtr Description;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct FwpByteBlob
    {
        public uint Size;
        public IntPtr Data;
    }

    /// <summary>FWP_VALUE0: type tag, padding, then the union.
    /// uint8/uint16/uint32 sit inline at the union offset; uint64,
    /// blobs and address masks are pointers. Explicit offsets keep
    /// the inline shapes from being mistaken for addresses.</summary>
    [StructLayout(LayoutKind.Explicit, Size = 16)]
    internal struct FwpValue0
    {
        [FieldOffset(0)] public uint Type;
        [FieldOffset(8)] public byte UInt8;
        [FieldOffset(8)] public ushort UInt16;
        [FieldOffset(8)] public uint UInt32;
        [FieldOffset(8)] public IntPtr Pointer;

        public static FwpValue0 FromUInt8(byte value) =>
            new() { Type = FwpUint8, UInt8 = value };

        public static FwpValue0 FromUInt16(ushort value) =>
            new() { Type = FwpUint16, UInt16 = value };

        public static FwpValue0 FromPointer(uint type, IntPtr pointer) =>
            new() { Type = type, Pointer = pointer };
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct FwpmProvider0
    {
        public Guid ProviderKey;
        public FwpmDisplayData0 DisplayData;
        public uint Flags;
        public FwpByteBlob ProviderData;
        public IntPtr ServiceName;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct FwpmSubLayer0
    {
        public Guid SubLayerKey;
        public FwpmDisplayData0 DisplayData;
        public uint Flags;
        public IntPtr ProviderKey;
        public FwpByteBlob ProviderData;
        public ushort Weight;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct FwpmFilterCondition0
    {
        public Guid FieldKey;
        public uint MatchType;
        public FwpValue0 ConditionValue;
    }

    /// <summary>FWPM_ACTION0: type, then the filterType/calloutKey
    /// GUID union at offset 4. GUID alignment is 4, so the struct
    /// is 20 bytes with no padding; explicit offsets pin that
    /// against a sequential layout quietly inserting 4.</summary>
    [StructLayout(LayoutKind.Explicit, Size = 20)]
    private struct FwpmAction0
    {
        [FieldOffset(0)] public uint Type;
        [FieldOffset(4)] public Guid FilterType;
        [FieldOffset(4)] public Guid CalloutKey;
    }

    /// <summary>The FWPM_FILTER0 context union: UINT64 rawContext
    /// over GUID providerContextKey, 16 bytes. The ulong member
    /// is what gives the union 8-byte alignment inside the filter
    /// struct; a bare Guid field would sit 4 bytes early.</summary>
    [StructLayout(LayoutKind.Explicit, Size = 16)]
    private struct FwpmFilterContext
    {
        [FieldOffset(0)] public ulong RawContext;
        [FieldOffset(0)] public Guid ProviderContextKey;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct FwpmFilter0
    {
        public Guid FilterKey;
        public FwpmDisplayData0 DisplayData;
        public uint Flags;
        public IntPtr ProviderKey;
        public FwpByteBlob ProviderData;
        public Guid LayerKey;
        public Guid SubLayerKey;
        public FwpValue0 Weight;
        public uint NumFilterConditions;
        public IntPtr FilterCondition;
        public FwpmAction0 Action;
        // Union of UINT64 rawContext and GUID providerContextKey:
        // 16 bytes at offset 152 on 64-bit. Zero serves both
        // readings; the flags never claim a provider context.
        public FwpmFilterContext Context;
        public IntPtr Reserved;
        public ulong FilterId;
        public FwpValue0 EffectiveWeight;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct FwpmFilterEnumTemplate0
    {
        public IntPtr ProviderKey;
        public Guid LayerKey;
        public uint EnumType;
        public uint Flags;
        public IntPtr ProviderContextTemplate;
        public uint NumFilterConditions;
        public IntPtr FilterCondition;
        public uint ActionMask;
        public IntPtr CalloutKey;
    }

    // serverName is a wchar_t pointer in fwpmu.h; null is the
    // only value ever passed, and Unicode keeps that honest if a
    // name is ever named.
    [DllImport("fwpuclnt.dll", ExactSpelling = true,
        CharSet = CharSet.Unicode)]
    private static extern uint FwpmEngineOpen0(
        string? serverName, uint authnService, IntPtr authIdentity,
        IntPtr session, out IntPtr engine);

    [DllImport("fwpuclnt.dll", ExactSpelling = true)]
    private static extern uint FwpmEngineClose0(IntPtr engine);

    // Transaction trio, fwpmu.h: begin takes flags (0 here),
    // commit and abort take the engine handle alone.
    [DllImport("fwpuclnt.dll", ExactSpelling = true)]
    private static extern uint FwpmTransactionBegin0(
        IntPtr engine, uint flags);

    [DllImport("fwpuclnt.dll", ExactSpelling = true)]
    private static extern uint FwpmTransactionCommit0(IntPtr engine);

    [DllImport("fwpuclnt.dll", ExactSpelling = true)]
    private static extern uint FwpmTransactionAbort0(IntPtr engine);

    [DllImport("fwpuclnt.dll", ExactSpelling = true)]
    private static extern uint FwpmProviderGetByKey0(
        IntPtr engine, ref Guid key, out IntPtr provider);

    [DllImport("fwpuclnt.dll", ExactSpelling = true)]
    private static extern uint FwpmSubLayerGetByKey0(
        IntPtr engine, ref Guid key, out IntPtr subLayer);

    [DllImport("fwpuclnt.dll", ExactSpelling = true)]
    private static extern uint FwpmProviderAdd0(
        IntPtr engine, ref FwpmProvider0 provider, IntPtr sd);

    [DllImport("fwpuclnt.dll", ExactSpelling = true)]
    private static extern uint FwpmProviderDeleteByKey0(
        IntPtr engine, ref Guid key);

    [DllImport("fwpuclnt.dll", ExactSpelling = true)]
    private static extern uint FwpmSubLayerAdd0(
        IntPtr engine, ref FwpmSubLayer0 subLayer, IntPtr sd);

    [DllImport("fwpuclnt.dll", ExactSpelling = true)]
    private static extern uint FwpmSubLayerDeleteByKey0(
        IntPtr engine, ref Guid key);

    [DllImport("fwpuclnt.dll", ExactSpelling = true)]
    private static extern uint FwpmFilterAdd0(
        IntPtr engine, ref FwpmFilter0 filter, IntPtr sd, out ulong id);

    [DllImport("fwpuclnt.dll", ExactSpelling = true)]
    private static extern uint FwpmFilterDeleteById0(IntPtr engine, ulong id);

    [DllImport("fwpuclnt.dll", ExactSpelling = true)]
    private static extern uint FwpmFilterCreateEnumHandle0(
        IntPtr engine, ref FwpmFilterEnumTemplate0 template,
        out IntPtr enumHandle);

    [DllImport("fwpuclnt.dll", ExactSpelling = true)]
    private static extern uint FwpmFilterEnum0(
        IntPtr engine, IntPtr enumHandle, uint numEntriesRequested,
        out IntPtr entries, out uint numEntriesReturned);

    [DllImport("fwpuclnt.dll", ExactSpelling = true)]
    private static extern uint FwpmFilterDestroyEnumHandle0(
        IntPtr engine, IntPtr enumHandle);

    [DllImport("fwpuclnt.dll", ExactSpelling = true,
        CharSet = CharSet.Unicode)]
    private static extern uint FwpmGetAppIdFromFileName0(
        string fileName, out IntPtr appId);

    [DllImport("fwpuclnt.dll", ExactSpelling = true)]
    private static extern void FwpmFreeMemory0(ref IntPtr memory);
}
