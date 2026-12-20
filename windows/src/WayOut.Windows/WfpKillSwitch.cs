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
// not fail open; the recovery record carries the filter IDs.
//
// Not yet proven: nothing here has compiled or run. Struct layouts
// follow fwpmtypes.h; device proof at the M3 gate is a leak check
// during exit switch and core kill showing no egress outside the
// tunnel, on a real Windows machine.

using System.Runtime.InteropServices;

namespace WayOut.Windows;

public sealed class WfpException(string operation, uint error)
    : Exception($"WFP {operation} failed with error {error}")
{
    public uint Error { get; } = error;
}

public static class WfpKillSwitch
{
    // Own provider and sublayer, fixed forever so the sweep can find
    // and remove exactly ours and nothing else.
    public static readonly Guid ProviderKey =
        new("7d3a9c41-2b6e-4f08-9a51-3c8e5d2b6f70");
    public static readonly Guid SubLayerKey =
        new("7d3a9c42-2b6e-4f08-9a51-3c8e5d2b6f70");

    // fwpmu.h GUIDs, via OpenVPN block_dns.c.
    private static readonly Guid LayerAleAuthConnectV4 =
        new("c38d57d1-05a7-4c33-904f-7fbceee60e82");
    private static readonly Guid LayerAleAuthConnectV6 =
        new("4a72393b-319f-44bc-84c3-ba54dcb3b6b4");
    private static readonly Guid ConditionAleAppId =
        new("d78e1e87-8644-4ea5-9437-d809ecefc971");
    private static readonly Guid ConditionIpLocalInterface =
        new("4cd62a49-59c3-4969-b7f3-bda5d32890a4");
    private static readonly Guid ConditionIpRemotePort =
        new("c35a604d-d22b-4e1a-91b4-68f674ee674b");
    private static readonly Guid ConditionIpRemoteAddress =
        new("b235e9a1-1d64-49b8-a44c-5ff3d9095045");

    private const uint FwpUint16 = 2;
    private const uint FwpUint64 = 4;
    private const uint FwpByteBlobType = 12;
    private const uint FwpV4AddrMask = 21;
    private const uint FwpV6AddrMask = 22;
    private const uint MatchEqual = 0;
    private const uint ActionBlock = 0x00001001;
    private const uint ActionPermit = 0x00001002;
    private const uint FlagPersistent = 0x00000001;
    private const uint RpcAuthnWinnt = 10;

    /// <summary>Install the full filter set or none of it. Partial
    /// install rolls back what was added and throws.</summary>
    public static IReadOnlyList<ulong> Install(KillSwitchSpec spec)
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
                    added.Add(AddFilter(engine, allocations, layer, ActionPermit,
                        weight: 0xC000000000000000,
                        ConditionUint16(ConditionIpRemotePort, 67, allocations)));
                }
                // The block itself, lowest weight in our sublayer:
                // everything not permitted above stops here, v4 and v6.
                added.Add(AddFilter(engine, allocations, layer, ActionBlock,
                    weight: 0x1000000000000000));
            }
            return added;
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

    /// <summary>Remove by recorded IDs, then sublayer and provider.
    /// Missing pieces are already-clean, not errors: the sweep must
    /// be idempotent after a crash at any point.</summary>
    public static void Remove(IReadOnlyList<ulong> filterIds)
    {
        var engine = OpenEngine();
        try
        {
            foreach (var id in filterIds)
            {
                FwpmFilterDeleteById0(engine, id);
            }
            var subLayer = SubLayerKey;
            FwpmSubLayerDeleteByKey0(engine, ref subLayer);
            var provider = ProviderKey;
            FwpmProviderDeleteByKey0(engine, ref provider);
        }
        finally
        {
            FwpmEngineClose0(engine);
        }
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
        if (result != 0 && result != 0x80320009) // FWP_E_ALREADY_EXISTS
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
        if (result != 0 && result != 0x80320009)
        {
            throw new WfpException("sublayer add", result);
        }
    }

    private static ulong AddFilter(
        IntPtr engine, List<IntPtr> allocations, Guid layer,
        uint action, ulong weight, FwpmFilterCondition0? condition = null)
    {
        var providerKey = Alloc(allocations, 16);
        Marshal.StructureToPtr(ProviderKey, providerKey, false);
        var weightPtr = Alloc(allocations, 8);
        Marshal.WriteInt64(weightPtr, unchecked((long)weight));
        var conditionsPtr = IntPtr.Zero;
        uint conditionCount = 0;
        if (condition is { } c)
        {
            conditionsPtr = Alloc(allocations, Marshal.SizeOf<FwpmFilterCondition0>());
            Marshal.StructureToPtr(c, conditionsPtr, false);
            conditionCount = 1;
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
            Weight = new FwpValue0 { Type = FwpUint64, Value = weightPtr },
            NumFilterConditions = conditionCount,
            FilterCondition = conditionsPtr,
            Action = new FwpmAction0 { Type = action },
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
        // Blob memory is WFP-owned; copy it so our lifetime is plain.
        var blob = Marshal.PtrToStructure<FwpByteBlob>(blobPtr);
        var dataCopy = Alloc(allocations, (int)blob.Size);
        var bytes = new byte[blob.Size];
        Marshal.Copy(blob.Data, bytes, 0, bytes.Length);
        Marshal.Copy(bytes, 0, dataCopy, bytes.Length);
        var blobCopy = Alloc(allocations, Marshal.SizeOf<FwpByteBlob>());
        Marshal.StructureToPtr(
            new FwpByteBlob { Size = blob.Size, Data = dataCopy }, blobCopy, false);
        FwpmFreeMemory0(ref blobPtr);
        return new FwpmFilterCondition0
        {
            FieldKey = ConditionAleAppId,
            MatchType = MatchEqual,
            ConditionValue = new FwpValue0 { Type = FwpByteBlobType, Value = blobCopy },
        };
    }

    private static FwpmFilterCondition0 ConditionUint64(
        Guid field, ulong value, List<IntPtr> allocations)
    {
        var ptr = Alloc(allocations, 8);
        Marshal.WriteInt64(ptr, unchecked((long)value));
        return new FwpmFilterCondition0
        {
            FieldKey = field,
            MatchType = MatchEqual,
            ConditionValue = new FwpValue0 { Type = FwpUint64, Value = ptr },
        };
    }

    private static FwpmFilterCondition0 ConditionUint16(
        Guid field, ushort value, List<IntPtr> allocations)
    {
        var ptr = Alloc(allocations, 2);
        Marshal.WriteInt16(ptr, unchecked((short)value));
        return new FwpmFilterCondition0
        {
            FieldKey = field,
            MatchType = MatchEqual,
            ConditionValue = new FwpValue0 { Type = FwpUint16, Value = ptr },
        };
    }

    private static FwpmFilterCondition0 ConditionV4Loopback(List<IntPtr> allocations)
    {
        // FWP_V4_ADDR_AND_MASK, host byte order: 127.0.0.0/8.
        var ptr = Alloc(allocations, 8);
        Marshal.WriteInt32(ptr, unchecked((int)0x7F000000));
        Marshal.WriteInt32(ptr + 4, unchecked((int)0xFF000000));
        return new FwpmFilterCondition0
        {
            FieldKey = ConditionIpRemoteAddress,
            MatchType = MatchEqual,
            ConditionValue = new FwpValue0 { Type = FwpV4AddrMask, Value = ptr },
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
            ConditionValue = new FwpValue0 { Type = FwpV6AddrMask, Value = ptr },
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

    [StructLayout(LayoutKind.Sequential)]
    private struct FwpValue0
    {
        public uint Type;
        public IntPtr Value;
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
        public ulong RawContext;
        public IntPtr Reserved;
        public ulong FilterId;
        public FwpValue0 EffectiveWeight;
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

    [DllImport("fwpuclnt.dll", CharSet = CharSet.Unicode)]
    private static extern uint FwpmGetAppIdFromFileName0(
        string fileName, out IntPtr appId);

    [DllImport("fwpuclnt.dll")]
    private static extern void FwpmFreeMemory0(ref IntPtr memory);
}
