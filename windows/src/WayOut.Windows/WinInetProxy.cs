// SPDX-License-Identifier: GPL-3.0-only
// Copied from PattN (patterniha/PattN, branch my-releases,
// v2rayN/ServiceLib/Handler/SysProxy/ProxySettingWindows.cs, read line
// by line 2026-12-20), which is itself the v2rayN WinINET road: LAN
// plus every RAS entry, INTERNET_OPTION_PER_CONNECTION_OPTION, then
// SETTINGS_CHANGED and REFRESH notifications, registry fallback on
// failure. Attribution kept; modified-file marks below.
//
// Adaptations, named:
// 1. Query road added (InternetQueryOption, same option list shape):
//    PattN never reads prior state, WayOut snapshots before writing.
// 2. Restore writes the snapshot flags and strings back verbatim,
//    including AUTO_DETECT and PAC shapes PattN would flatten.
// 3. Registry fallback restores recorded presence and kind, deleting
//    values that were absent, instead of PattN's write-empty road.
// 4. Failures return a named result instead of PattN's catch-all
//    false, so the decisive log can name the failing leg.
// 5. No PAC mode and no advanced-protocol template: WayOut writes one
//    mixed-port proxy string, plan section 6.
// 6. M6 exactness: null strings are written as null, never omitted
//    (omitting leaves the applied value standing), every connection
//    is attempted before failure is reported, RAS enumeration
//    failure surfaces instead of silently shrinking the write set,
//    and registry restore attempts every value with its exact kind.

using System.Runtime.InteropServices;
using System.Runtime.Versioning;
using Microsoft.Win32;

namespace WayOut.Windows;

[SupportedOSPlatform("windows")]
public static class WinInetProxy
{
    private const string RegPath = @"Software\Microsoft\Windows\CurrentVersion\Internet Settings";

    // The registry values the fallback road may touch. Snapshot covers
    // exactly this set, nothing wider.
    public static readonly string[] RegistryValueNames =
        ["ProxyEnable", "ProxyServer", "ProxyOverride", "AutoConfigURL", "AutoDetect"];

    public sealed record Result(bool Ok, string Leg, int Win32Error)
    {
        public static Result Success(string leg) => new(true, leg, 0);
        public static Result Failure(string leg, int error) => new(false, leg, error);
    }

    /// <summary>Read LAN plus every RAS entry, the PattN write set.</summary>
    public static (ProxySnapshot? Snapshot, Result Result) Snapshot()
    {
        var connections = new List<ConnectionProxyState>();
        var lan = QueryConnection(null);
        if (lan.State is null)
        {
            return (null, lan.Result);
        }
        connections.Add(lan.State);
        var (rasNames, rasResult) = EnumerateRasEntries();
        if (!rasResult.Ok)
        {
            return (null, rasResult);
        }
        foreach (var name in rasNames)
        {
            var entry = QueryConnection(name);
            if (entry.State is null)
            {
                return (null, entry.Result);
            }
            connections.Add(entry.State);
        }
        return (new ProxySnapshot(connections, SnapshotRegistry()), Result.Success("snapshot"));
    }

    /// <summary>
    /// Write the WayOut proxy to LAN and every RAS entry, PattN shape:
    /// DIRECT | PROXY flags, server string, bypass string. The bypass
    /// keeps PattN's local-address rule: the literal local token first.
    /// </summary>
    public static Result Apply(string proxyServer, string bypass)
    {
        var state = new ConnectionProxyState(
            null,
            (int)(PerConnFlags.PROXY_TYPE_DIRECT | PerConnFlags.PROXY_TYPE_PROXY),
            proxyServer,
            bypass,
            null);
        return WriteAll(state);
    }

    /// <summary>Restore every connection in the snapshot verbatim.
    /// Every connection that still exists is attempted: stopping
    /// at the first failure would leave later connections on the
    /// WayOut proxy while the caller believes restore was tried.
    /// A RAS entry deleted since the snapshot took its proxy
    /// settings with it; writing to its name can only fail, and
    /// failing restore on it forever is the recovery wedge of
    /// risk 16, so a successful enumeration skips it. When
    /// enumeration itself fails, every connection is attempted
    /// as before. The registry road then enforces the LAN key
    /// exactly (presence and kind), which WinINET alone
    /// normalizes away.</summary>
    public static Result Restore(ProxySnapshot snapshot)
    {
        var (rasNames, rasResult) = EnumerateRasEntries();
        if (!rasResult.Ok)
        {
            return RestoreWith(snapshot, WriteConnection, RestoreRegistry);
        }
        var live = rasNames.ToHashSet(StringComparer.OrdinalIgnoreCase);
        var standing = snapshot with
        {
            Connections = snapshot.Connections
                .Where(c => c.ConnectionName is null ||
                    live.Contains(c.ConnectionName))
                .ToList(),
        };
        return RestoreWith(standing, WriteConnection, RestoreRegistry);
    }

    internal static Result RestoreWith(
        ProxySnapshot snapshot,
        Func<ConnectionProxyState, Result> writeConnection,
        Func<IReadOnlyList<RegistryValueState>, Result> restoreRegistry)
    {
        var failures = new List<Result>();
        var lanFailed = false;
        foreach (var connection in snapshot.Connections)
        {
            var result = writeConnection(connection);
            if (!result.Ok)
            {
                failures.Add(Result.Failure(
                    $"restore:{connection.ConnectionName ?? "lan"}",
                    result.Win32Error));
                lanFailed |= connection.ConnectionName is null;
            }
        }
        var registry = restoreRegistry(snapshot.RegistryValues);
        if (!registry.Ok)
        {
            failures.Add(registry);
        }
        else if (lanFailed)
        {
            // The registry road covers the LAN key exactly, so a
            // LAN WinINET refusal is healed; RAS refusals are not.
            failures.RemoveAll(f => f.Leg == "restore:lan");
        }
        return failures.Count == 0
            ? Result.Success("restore")
            : Result.Failure(
                string.Join(";", failures.Select(f => f.Leg)),
                failures[0].Win32Error);
    }

    private static Result WriteAll(ConnectionProxyState template)
    {
        var (rasNames, rasResult) = EnumerateRasEntries();
        if (!rasResult.Ok)
        {
            return rasResult;
        }
        return WriteAllWith(template, rasNames, WriteConnection);
    }

    internal static Result WriteAllWith(
        ConnectionProxyState template,
        IReadOnlyList<string> rasNames,
        Func<ConnectionProxyState, Result> writeConnection)
    {
        var failures = new List<Result>();
        var lan = writeConnection(template);
        if (!lan.Ok)
        {
            failures.Add(lan);
        }
        foreach (var name in rasNames)
        {
            var result = writeConnection(
                template with { ConnectionName = name });
            if (!result.Ok)
            {
                failures.Add(Result.Failure(
                    $"apply:{name}", result.Win32Error));
            }
        }
        return failures.Count == 0
            ? Result.Success("apply")
            : Result.Failure(
                string.Join(";", failures.Select(f => f.Leg)),
                failures[0].Win32Error);
    }

    /// <summary>The exact write plan for one connection, pure for
    /// tests: flags plus all three strings, nulls included as
    /// null. Omitting a null string leaves whatever value is
    /// currently set standing, which is how a restored proxy used
    /// to keep the WayOut server.</summary>
    internal static IReadOnlyList<(PerConnOption Option, string? Value)>
        WritePlan(ConnectionProxyState state) =>
    [
        (PerConnOption.INTERNET_PER_CONN_FLAGS, state.Flags.ToString()),
        (PerConnOption.INTERNET_PER_CONN_PROXY_SERVER, state.ProxyServer),
        (PerConnOption.INTERNET_PER_CONN_PROXY_BYPASS, state.ProxyBypass),
        (PerConnOption.INTERNET_PER_CONN_AUTOCONFIG_URL, state.AutoConfigUrl),
    ];

    private static (ConnectionProxyState? State, Result Result) QueryConnection(string? connectionName)
    {
        // Same option list shape as the PattN write road, read side.
        var options = new InternetConnectionOption[4];
        options[0].m_Option = PerConnOption.INTERNET_PER_CONN_FLAGS;
        options[1].m_Option = PerConnOption.INTERNET_PER_CONN_PROXY_SERVER;
        options[2].m_Option = PerConnOption.INTERNET_PER_CONN_PROXY_BYPASS;
        options[3].m_Option = PerConnOption.INTERNET_PER_CONN_AUTOCONFIG_URL;
        var (ok, error, listPtr, optionsPtr, namePtr) = MarshalOptions(connectionName, options);
        if (!ok)
        {
            return (null, Result.Failure($"query:{connectionName ?? "lan"}", error));
        }
        try
        {
            var size = Marshal.SizeOf<InternetPerConnOptionList>();
            if (!NativeMethods.InternetQueryOption(
                    nint.Zero, InternetOption.INTERNET_OPTION_PER_CONNECTION_OPTION, listPtr, ref size))
            {
                return (null, Result.Failure(
                    $"query:{connectionName ?? "lan"}", Marshal.GetLastPInvokeError()));
            }
            // Read the filled options back out of the marshaled array.
            var optSize = Marshal.SizeOf<InternetConnectionOption>();
            var filled = new InternetConnectionOption[options.Length];
            for (var i = 0; i < options.Length; i++)
            {
                filled[i] = Marshal.PtrToStructure<InternetConnectionOption>(
                    new nint(optionsPtr.ToInt64() + (i * optSize)));
            }
            string? ReadString(int index) =>
                filled[index].m_Value.m_StringPtr == nint.Zero
                    ? null
                    : Marshal.PtrToStringAuto(filled[index].m_Value.m_StringPtr);
            var state = new ConnectionProxyState(
                connectionName,
                filled[0].m_Value.m_Int,
                ReadString(1),
                ReadString(2),
                ReadString(3));
            foreach (var option in filled.Skip(1))
            {
                if (option.m_Value.m_StringPtr != nint.Zero)
                {
                    // Query results are allocated by WinINET with
                    // GlobalAlloc; freeing them is the caller's duty.
                    NativeMethods.GlobalFree(option.m_Value.m_StringPtr);
                }
            }
            return (state, Result.Success("query"));
        }
        finally
        {
            FreeMarshaled(listPtr, optionsPtr, namePtr, []);
        }
    }

    private static Result WriteConnection(ConnectionProxyState state)
    {
        // PattN option construction, extended to carry the snapshot
        // flags and autoconfig string on restore, and to write null
        // strings as null pointers. An omitted option leaves the
        // current value standing, so omission is not exact restore.
        var owned = new List<nint>();
        var options = new List<InternetConnectionOption>
        {
            new()
            {
                m_Option = PerConnOption.INTERNET_PER_CONN_FLAGS,
                m_Value = new InternetConnectionOption.InternetConnectionOptionValue
                {
                    m_Int = state.Flags,
                },
            },
        };
        void AddString(PerConnOption option, string? value)
        {
            var ptr = value is null
                ? nint.Zero
                : Marshal.StringToHGlobalAuto(value);
            if (ptr != nint.Zero)
            {
                owned.Add(ptr);
            }
            options.Add(new InternetConnectionOption
            {
                m_Option = option,
                m_Value = new InternetConnectionOption.InternetConnectionOptionValue
                {
                    m_StringPtr = ptr,
                },
            });
        }
        AddString(PerConnOption.INTERNET_PER_CONN_PROXY_SERVER, state.ProxyServer);
        AddString(PerConnOption.INTERNET_PER_CONN_PROXY_BYPASS, state.ProxyBypass);
        AddString(PerConnOption.INTERNET_PER_CONN_AUTOCONFIG_URL, state.AutoConfigUrl);

        var array = options.ToArray();
        var (ok, error, listPtr, optionsPtr, namePtr) = MarshalOptions(state.ConnectionName, array);
        if (!ok)
        {
            foreach (var ptr in owned)
            {
                Marshal.FreeHGlobal(ptr);
            }
            return Result.Failure($"write:{state.ConnectionName ?? "lan"}", error);
        }
        try
        {
            var size = Marshal.SizeOf<InternetPerConnOptionList>();
            if (!NativeMethods.InternetSetOption(
                    nint.Zero, InternetOption.INTERNET_OPTION_PER_CONNECTION_OPTION, listPtr, size))
            {
                return Result.Failure(
                    $"write:{state.ConnectionName ?? "lan"}", Marshal.GetLastPInvokeError());
            }
            // PattN notification pair, verbatim: settings changed, refresh.
            _ = NativeMethods.InternetSetOption(
                nint.Zero, InternetOption.INTERNET_OPTION_SETTINGS_CHANGED, nint.Zero, 0);
            _ = NativeMethods.InternetSetOption(
                nint.Zero, InternetOption.INTERNET_OPTION_REFRESH, nint.Zero, 0);
            return Result.Success("write");
        }
        finally
        {
            FreeMarshaled(listPtr, optionsPtr, namePtr, owned);
        }
    }

    // Marshaling discipline copied from PattN SetConnectionProxy:
    // connection name, option array and list each get their own
    // allocation, every one freed in FreeMarshaled, no exceptions.
    private static (bool Ok, int Error, nint ListPtr, nint OptionsPtr, nint NamePtr)
        MarshalOptions(string? connectionName, InternetConnectionOption[] options)
    {
        var list = new InternetPerConnOptionList
        {
            dwSize = Marshal.SizeOf<InternetPerConnOptionList>(),
            szConnection = connectionName is null
                ? nint.Zero
                : Marshal.StringToHGlobalAuto(connectionName),
            dwOptionCount = options.Length,
            dwOptionError = 0,
        };
        var optSize = Marshal.SizeOf<InternetConnectionOption>();
        var optionsPtr = Marshal.AllocCoTaskMem(optSize * options.Length);
        for (var i = 0; i < options.Length; i++)
        {
            Marshal.StructureToPtr(
                options[i], new nint(optionsPtr.ToInt64() + (i * optSize)), false);
        }
        list.options = optionsPtr;
        var listPtr = Marshal.AllocCoTaskMem(list.dwSize);
        Marshal.StructureToPtr(list, listPtr, false);
        return (true, 0, listPtr, optionsPtr, list.szConnection);
    }

    private static void FreeMarshaled(
        nint listPtr, nint optionsPtr, nint namePtr,
        IReadOnlyList<nint> ownedStrings)
    {
        if (namePtr != nint.Zero)
        {
            Marshal.FreeHGlobal(namePtr);
        }
        // Only write-side strings allocated by us, tracked in a
        // per-call list: a shared static set was neither thread
        // safe nor able to tell our pointers from WinINET-owned
        // query results.
        foreach (var ptr in ownedStrings)
        {
            Marshal.FreeHGlobal(ptr);
        }
        Marshal.FreeCoTaskMem(optionsPtr);
        Marshal.FreeCoTaskMem(listPtr);
    }

    internal static IReadOnlyList<RegistryValueState> SnapshotRegistry()
    {
        using var key = Registry.CurrentUser.OpenSubKey(RegPath, writable: false);
        var values = new List<RegistryValueState>();
        foreach (var name in RegistryValueNames)
        {
            var value = key?.GetValue(name, null, RegistryValueOptions.DoNotExpandEnvironmentNames);
            if (value is null)
            {
                values.Add(new RegistryValueState(name, false, null, 0));
                continue;
            }
            var kind = key!.GetValueKind(name);
            // Exact value text per kind: multi-string joins on NUL,
            // binary is base64, everything else its plain text.
            // ToString on an array or byte[] would record a type
            // name and restore garbage.
            var text = value switch
            {
                string[] multi => string.Join("\0", multi),
                byte[] binary => Convert.ToBase64String(binary),
                _ => value.ToString(),
            };
            values.Add(new RegistryValueState(name, true, text, (int)kind));
        }
        return values;
    }

    private static Result RestoreRegistry(IReadOnlyList<RegistryValueState> values)
    {
        // Every value attempted; one refusal does not strand the
        // rest. Kinds restore exactly, absent values delete.
        var failures = new List<string>();
        try
        {
            using var key = Registry.CurrentUser.CreateSubKey(RegPath, writable: true);
            foreach (var value in values)
            {
                try
                {
                    if (!value.Present)
                    {
                        key.DeleteValue(value.Name, throwOnMissingValue: false);
                        continue;
                    }
                    var kind = (RegistryValueKind)value.Kind;
                    object data = kind switch
                    {
                        RegistryValueKind.DWord when
                            int.TryParse(value.Value, out var dword) => dword,
                        RegistryValueKind.QWord when
                            long.TryParse(value.Value, out var qword) => qword,
                        RegistryValueKind.MultiString =>
                            (value.Value ?? "").Split('\0'),
                        RegistryValueKind.Binary =>
                            Convert.FromBase64String(value.Value ?? ""),
                        RegistryValueKind.ExpandString => value.Value ?? "",
                        RegistryValueKind.String => value.Value ?? "",
                        _ => throw new InvalidOperationException(
                            $"registry kind {value.Kind} for {value.Name} refused"),
                    };
                    key.SetValue(value.Name, data, kind);
                }
                catch (Exception ex) when (ex is UnauthorizedAccessException
                    or IOException or InvalidOperationException
                    or FormatException or ArgumentException)
                {
                    failures.Add($"restore-registry:{value.Name}");
                }
            }
        }
        catch (Exception ex) when (ex is UnauthorizedAccessException or IOException)
        {
            return Result.Failure("restore-registry", Marshal.GetHRForException(ex));
        }
        _ = NativeMethods.InternetSetOption(
            nint.Zero, InternetOption.INTERNET_OPTION_SETTINGS_CHANGED, nint.Zero, 0);
        _ = NativeMethods.InternetSetOption(
            nint.Zero, InternetOption.INTERNET_OPTION_REFRESH, nint.Zero, 0);
        return failures.Count == 0
            ? Result.Success("restore-registry")
            : Result.Failure(string.Join(";", failures), 0);
    }

    /// <summary>
    /// RAS entry names, copied from PattN EnumerateRasEntries: one-entry
    /// buffer first, grow on ERROR_BUFFER_TOO_SMALL, PPPoE included.
    /// Adaptation: failure surfaces as a named result. Returning
    /// empty on error would silently shrink snapshot, apply and
    /// restore to LAN only while RAS entries kept the old or the
    /// WayOut proxy, which is worse than failing the leg.
    /// </summary>
    public static (IReadOnlyList<string> Names, Result Result)
        EnumerateRasEntries()
    {
        var entries = 0;
        var names = new InternetConnectionOption.RASENTRYNAME[1];
        var bufferSize = Marshal.SizeOf<InternetConnectionOption.RASENTRYNAME>();
        names[0].dwSize = bufferSize;
        var result = NativeMethods.RasEnumEntries(null, null, names, ref bufferSize, ref entries);
        if (result == (uint)ErrorCode.ERROR_BUFFER_TOO_SMALL)
        {
            names = new InternetConnectionOption.RASENTRYNAME[
                bufferSize / Marshal.SizeOf<InternetConnectionOption.RASENTRYNAME>()];
            for (var i = 0; i < names.Length; i++)
            {
                names[i].dwSize = Marshal.SizeOf<InternetConnectionOption.RASENTRYNAME>();
            }
            result = NativeMethods.RasEnumEntries(null, null, names, ref bufferSize, ref entries);
        }
        if (result != 0)
        {
            return ([], Result.Failure("ras-enumerate", (int)result));
        }
        if (entries < 0 || entries > names.Length)
        {
            return ([], Result.Failure("ras-enumerate-count", entries));
        }
        var entryNames = new List<string>();
        for (var i = 0; i < entries; i++)
        {
            if (!string.IsNullOrEmpty(names[i].szEntryName))
            {
                entryNames.Add(names[i].szEntryName);
            }
        }
        return (entryNames, Result.Success("ras-enumerate"));
    }

    #region WinInet structures, copied from PattN

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Auto)]
    public struct InternetPerConnOptionList
    {
        public int dwSize;
        public nint szConnection;
        public int dwOptionCount;
        public int dwOptionError;
        public nint options;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Auto)]
    public struct InternetConnectionOption
    {
        public PerConnOption m_Option;
        public InternetConnectionOptionValue m_Value;

        [StructLayout(LayoutKind.Explicit)]
        public struct InternetConnectionOptionValue
        {
            [FieldOffset(0)]
            public System.Runtime.InteropServices.ComTypes.FILETIME m_FileTime;

            [FieldOffset(0)]
            public int m_Int;

            [FieldOffset(0)]
            public nint m_StringPtr;
        }

        [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Auto)]
        public struct RASENTRYNAME
        {
            public int dwSize;

            [MarshalAs(UnmanagedType.ByValTStr, SizeConst = RAS_MaxEntryName + 1)]
            public string szEntryName;

            public int dwFlags;

            [MarshalAs(UnmanagedType.ByValTStr, SizeConst = MAX_PATH + 1)]
            public string szPhonebookPath;
        }

        public const int RAS_MaxEntryName = 256;
        public const int MAX_PATH = 260;
    }

    #endregion

    #region WinInet enums, copied from PattN

    public enum InternetOption : uint
    {
        INTERNET_OPTION_PER_CONNECTION_OPTION = 75,
        INTERNET_OPTION_REFRESH = 37,
        INTERNET_OPTION_SETTINGS_CHANGED = 39,
    }

    public enum PerConnOption
    {
        INTERNET_PER_CONN_FLAGS = 1,
        INTERNET_PER_CONN_PROXY_SERVER = 2,
        INTERNET_PER_CONN_PROXY_BYPASS = 3,
        INTERNET_PER_CONN_AUTOCONFIG_URL = 4,
    }

    [Flags]
    public enum PerConnFlags
    {
        PROXY_TYPE_DIRECT = 0x00000001,
        PROXY_TYPE_PROXY = 0x00000002,
        PROXY_TYPE_AUTO_PROXY_URL = 0x00000004,
        PROXY_TYPE_AUTO_DETECT = 0x00000008,
    }

    public enum ErrorCode : uint
    {
        ERROR_BUFFER_TOO_SMALL = 603,
        ERROR_INVALID_SIZE = 632,
    }

    #endregion

    internal static class NativeMethods
    {
        [DllImport("WinInet.dll", SetLastError = true, CharSet = CharSet.Auto)]
        [return: MarshalAs(UnmanagedType.Bool)]
        public static extern bool InternetSetOption(
            nint hInternet, InternetOption dwOption, nint lpBuffer, int dwBufferLength);

        [DllImport("WinInet.dll", SetLastError = true, CharSet = CharSet.Auto)]
        [return: MarshalAs(UnmanagedType.Bool)]
        public static extern bool InternetQueryOption(
            nint hInternet, InternetOption dwOption, nint lpBuffer, ref int lpdwBufferLength);

        [DllImport("kernel32.dll", SetLastError = true)]
        public static extern nint GlobalFree(nint hMem);

        [DllImport("Rasapi32.dll", CharSet = CharSet.Auto)]
        public static extern uint RasEnumEntries(
            string? reserved,
            string? lpszPhonebook,
            [In, Out] InternetConnectionOption.RASENTRYNAME[]? lprasentryname,
            ref int lpcb,
            ref int lpcEntries);
    }
}
