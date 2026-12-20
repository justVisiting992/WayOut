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
// by value next to the 8-byte rawContext.
//
// Not yet proven: nothing here has compiled or run. Struct layouts
// follow fwpmtypes.h; device proof at the M3 gate is a leak check
// during exit switch and core kill showing no egress outside the
// tunnel, on a real Windows machine.

using System.Runtime.InteropServices;

[assembly: System.Runtime.CompilerServices.InternalsVisibleTo(
    "WayOut.Windows.Tests")]

namespace WayOut.Windows;

public sealed class WfpException(string operation, uint error)
    : Exception($"WFP {operation} failed with error 0x{error:X8}")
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
}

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
    private static readonly Guid LayerAleAuthConnectV4 =
        new("c38d57d1-05a7-4c33-904f-7fbceee60e82");
    private static readonly Guid LayerAleAuthConnectV6 =
        new("4a72393b-319f-44bc-84c3-ba54dcb3b6b4");
    private static readonly Guid ConditionAleAppId =
        new("d78e1e87-8644-4ea5-9437-d809ecefc971");
    private static readonly Guid ConditionIpLocalInterface =
        new("4cd62a49-59c3-4969-b7f3-bda5d32890a4");
    private static readonly Guid ConditionIpProtocol =
        new("3971ef2b-623e-4f9a-8cb1-6e79b806b9a7");
    private static readonly Guid ConditionIpLocalPort =
        new("0c1ba1af-5765-453f-af22-a8f791ac775b");
    private static readonly Guid ConditionIpRemotePort =
        new("c35a604d-d22b-4e1a-91b4-68f674ee674b");
    private static readonly Guid ConditionIpRemoteAddress =
        new("b235e9a1-1d64-49b8-a44c-5ff3d9095045");

    // FWP_DATA_TYPE values, fwptypes.h.
    internal const uint FwpUint8 = 1;
    internal const uint FwpUint16 = 2;
    internal const uint FwpUint64 = 4;
    internal const uint FwpByteBlobType = 12;
    internal const uint FwpV4AddrMask = 0x100;
    internal const uint FwpV6AddrMask = 0x101;
    private const uint MatchEqual = 0;
    private const uint ActionBlock = 0x00001001;
    private const uint ActionPermit = 0x00001002;
    private const uint FlagPersistent = 0x00000001;
    private const uint RpcAuthnWinnt = 10;
    private const uint ErrorAlreadyExists = 0x80320009;
    private const uint ErrorNotFound = 0x80320008;
    private const uint ErrorFilterNotFound = 0x80320003;
    private const uint ErrorProviderNotFound = 0x80320005;
    private const uint ErrorSubLayerNotFound = 0x80320007;

    // Layout surface for tests: sizes as marshaled on this process.
    internal static int FilterStructSize => Marshal.SizeOf<FwpmFilter0>();
    internal static int ValueStructSize => Marshal.SizeOf<FwpValue0>();
    internal static int ConditionStructSize =>
        Marshal.SizeOf<FwpmFilterCondition0>();
    internal static int EnumTemplateStructSize =>
        Marshal.SizeOf<FwpmFilterEnumTemplate0>();
    internal static FwpValue0 UInt16ValueForTest(ushort value) =>
        FwpValue0.FromUInt16(value);
    internal static FwpValue0 UInt8ValueForTest(byte value) =>
        FwpValue0.FromUInt8(value);

    /// <summary>Install the full filter set or none of it. Partial
    /// install rolls back what was added and throws, leaving any
    /// earlier session's filters standing. After the new set is up,
    /// stale provider filters from a crashed session are removed;
    /// failures there are reported in the result, never hidden and
    /// never a reason to drop the new block.</summary>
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
            var stale = EnumerateProviderFilterIds(engine);
            AddProvider(engine, allocations);
            AddSubLayer(engine, allocations);
            foreach (var layer in new[] { LayerAleAuthConnectV4, LayerAleAuthConnectV6 })
            {
                var v6 = layer == LayerAleAuthConnectV6;
                foreach (var appPath in spec.PermitAppPaths)
                {
                    added.Add(AddFilter(engine, allocations, layer, ActionPermit,
                        weight: 0xF000000000000000,
                        ConditionAppId(appPath, allocations)));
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
                }
                if (spec.PermitDhcp && !v6)
                {
                    // DHCP narrowed to the actual road: UDP, local
                    // port 68, remote port 67, destination the
                    // limited broadcast. A bare remote-port-67
                    // permit would let any app talk TCP or UDP to
                    // anything on port 67 outside the tunnel.
                    // Unicast renewal to the server address stays
                    // blocked while the switch is up; the lease
                    // road that matters at connect time is
                    // broadcast, and the device gate proves it.
                    added.Add(AddFilter(engine, allocations, layer, ActionPermit,
                        weight: 0xC000000000000000,
                        ConditionUint8(ConditionIpProtocol, 17),
                        ConditionUint16(ConditionIpLocalPort, 68),
                        ConditionUint16(ConditionIpRemotePort, 67),
                        ConditionV4Address(allocations, 0xFFFFFFFF, 0xFFFFFFFF)));
                }
                // The block itself, lowest weight in our sublayer:
                // everything not permitted above stops here, v4 and v6.
                added.Add(AddFilter(engine, allocations, layer, ActionBlock,
                    weight: 0x1000000000000000));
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
        catch
        {
            foreach (var id in added)
            {
                FwpmFilterDeleteById0(engine, id);
            }
            throw;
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
    /// filter our provider owns on both ALE layers, delete them
    /// with error checking, then tear the provider down. Works
    /// when the recorded IDs are lost, which is exactly the crash
    /// shape it exists for. Returns how many filters were found.</summary>
    public static int SweepPersistent()
    {
        var engine = OpenEngine();
        try
        {
            var ids = EnumerateProviderFilterIds(engine);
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
    /// count our provider filters without changing anything.
    /// Returns null when Windows refuses the engine open or the
    /// enumeration to this (unelevated) caller; the caller then
    /// falls back to the marker file instead of guessing or
    /// prompting UAC just to look.</summary>
    public static int? TryCountProviderFilters()
    {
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
            return EnumerateProviderFilterIds(engine).Count;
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

    /// <summary>Enumerate by provider on both layers our filters
    /// use. Each returned filter is re-checked against provider and
    /// sublayer before its ID is trusted, so a template surprise
    /// cannot widen the sweep onto someone else's filters.</summary>
    private static List<ulong> EnumerateProviderFilterIds(IntPtr engine)
    {
        var ids = new List<ulong>();
        foreach (var layer in new[] { LayerAleAuthConnectV4, LayerAleAuthConnectV6 })
        {
            var providerKeyPtr = Marshal.AllocHGlobal(16);
            try
            {
                Marshal.StructureToPtr(ProviderKey, providerKeyPtr, false);
                var template = new FwpmFilterEnumTemplate0
                {
                    ProviderKey = providerKeyPtr,
                    LayerKey = layer,
                    EnumType = 0, // FWP_FILTER_ENUM_FULLY_CONTAINED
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
                                ids.Add(filter.FilterId);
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
        return ids.Distinct().ToList();
    }

    private static IntPtr OpenEngine()
    {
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
        // Already-exists is fine: a previous session installed it and
        // the sweep owns removal.
        if (result != 0 && result != ErrorAlreadyExists)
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
            Weight = 0x8000,
        };
        var result = FwpmSubLayerAdd0(engine, ref subLayer, IntPtr.Zero);
        if (result != 0 && result != ErrorAlreadyExists)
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
            ProviderContextKey = Guid.Empty,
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
        ConditionV4Address(allocations, 0x7F000000, 0xFF000000);

    private static FwpmFilterCondition0 ConditionV4Address(
        List<IntPtr> allocations, uint address, uint mask)
    {
        // FWP_V4_ADDR_AND_MASK, host byte order.
        var ptr = Alloc(allocations, 8);
        Marshal.WriteInt32(ptr, unchecked((int)address));
        Marshal.WriteInt32(ptr + 4, unchecked((int)mask));
        return new FwpmFilterCondition0
        {
            FieldKey = ConditionIpRemoteAddress,
            MatchType = MatchEqual,
            ConditionValue = FwpValue0.FromPointer(FwpV4AddrMask, ptr),
        };
    }

    private static FwpmFilterCondition0 ConditionV6Loopback(List<IntPtr> allocations)
    {
        // FWP_V6_ADDR_AND_MASK: 16 address bytes plus prefix length.
        var ptr = Alloc(allocations, 17);
        Marshal.WriteByte(ptr + 15, 1); // ::1
        Marshal.WriteByte(ptr + 16, 128);
        return new FwpmFilterCondition0
        {
            FieldKey = ConditionIpRemoteAddress,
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

    [StructLayout(LayoutKind.Sequential)]
    private struct FwpmAction0
    {
        public uint Type;
        public Guid FilterType;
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
        // 16 bytes, the GUID shape. Zero serves both readings.
        public Guid ProviderContextKey;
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

    [DllImport("fwpuclnt.dll")]
    private static extern uint FwpmEngineOpen0(
        string? serverName, uint authnService, IntPtr authIdentity,
        IntPtr session, out IntPtr engine);

    [DllImport("fwpuclnt.dll")]
    private static extern uint FwpmEngineClose0(IntPtr engine);

    [DllImport("fwpuclnt.dll")]
    private static extern uint FwpmProviderAdd0(
        IntPtr engine, ref FwpmProvider0 provider, IntPtr sd);

    [DllImport("fwpuclnt.dll")]
    private static extern uint FwpmProviderDeleteByKey0(
        IntPtr engine, ref Guid key);

    [DllImport("fwpuclnt.dll")]
    private static extern uint FwpmSubLayerAdd0(
        IntPtr engine, ref FwpmSubLayer0 subLayer, IntPtr sd);

    [DllImport("fwpuclnt.dll")]
    private static extern uint FwpmSubLayerDeleteByKey0(
        IntPtr engine, ref Guid key);

    [DllImport("fwpuclnt.dll")]
    private static extern uint FwpmFilterAdd0(
        IntPtr engine, ref FwpmFilter0 filter, IntPtr sd, out ulong id);

    [DllImport("fwpuclnt.dll")]
    private static extern uint FwpmFilterDeleteById0(IntPtr engine, ulong id);

    [DllImport("fwpuclnt.dll")]
    private static extern uint FwpmFilterCreateEnumHandle0(
        IntPtr engine, ref FwpmFilterEnumTemplate0 template,
        out IntPtr enumHandle);

    [DllImport("fwpuclnt.dll")]
    private static extern uint FwpmFilterEnum0(
        IntPtr engine, IntPtr enumHandle, uint numEntriesRequested,
        out IntPtr entries, out uint numEntriesReturned);

    [DllImport("fwpuclnt.dll")]
    private static extern uint FwpmFilterDestroyEnumHandle0(
        IntPtr engine, IntPtr enumHandle);

    [DllImport("fwpuclnt.dll", CharSet = CharSet.Unicode)]
    private static extern uint FwpmGetAppIdFromFileName0(
        string fileName, out IntPtr appId);

    [DllImport("fwpuclnt.dll")]
    private static extern void FwpmFreeMemory0(ref IntPtr memory);
}
