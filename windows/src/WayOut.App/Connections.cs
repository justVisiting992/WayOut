// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
// Bettbox Connections, Windows parity (user order 2026-12-23),
// same adaptation as Android Connections.kt: Bettbox reads
// TrackerInfo from the Clash core every second (Active/Closed/
// All tabs, UDP filter, icon, network://host:port, process,
// up/down speed, chain chip, block button). Named adaptation:
// Xray exposes no per-connection API, only aggregate stats,
// and destinations must never reach disk. The founded Windows
// road is the owner-PID socket table (GetExtendedTcpTable /
// GetExtendedUdpTable, the netstat -ano source), filtered to
// sockets sourced from the TUN gateway addresses or connected
// to the local SOCKS inbound in proxy mode, attributed by
// owning process. History is memory-only, capped, never
// logged. Honest limits: the UDP table carries no remote
// endpoint, so UDP rows name the local endpoint; proxy-mode
// rows name the local inbound because the destination lives
// inside the SOCKS handshake; per-connection byte counters do
// not exist, so rates are the owning process IO aggregate
// (GetProcessIoCounters), labeled per process in the UI.
// Closing one connection is impossible from here (the socket
// belongs to another process, Xray has no close API), so no
// fake button.
using System.Diagnostics;
using System.Net;
using System.Runtime.InteropServices;

namespace WayOut.App;

public sealed record ConnectionEntry(
    string Id, string Network, string RemoteHost, int RemotePort,
    int ProcessId, string ProcessName, string? ExePath,
    DateTime FirstSeen, DateTime LastSeen, bool Closed,
    long ProcessUpRate, long ProcessDownRate);

public static class Connections
{
    public const int MaxHistory = 200;
    private static readonly object Gate = new();
    private static readonly Dictionary<string, ConnectionEntry>
        Active = new();
    private static readonly LinkedList<ConnectionEntry> ClosedList =
        new();
    private static readonly Dictionary<int, (long Read, long Write,
        DateTime At)> IoBytes = new();

    // Pure filter road, Bettbox tabs exact: 0 Active, 1 Closed,
    // 2 All, UDP toggle on top, newest first, capped render.
    public static List<ConnectionEntry> Filter(
        IReadOnlyList<ConnectionEntry> active,
        IReadOnlyList<ConnectionEntry> closed,
        int tab, bool udpOnly, int cap = 60)
    {
        IEnumerable<ConnectionEntry> shown = tab switch
        {
            1 => closed,
            2 => active.Concat(closed),
            _ => active,
        };
        return shown
            .Where(e => !udpOnly || e.Network == "udp")
            .OrderByDescending(e => e.FirstSeen)
            .Take(cap)
            .ToList();
    }

    // History fold, pure for tests: vanished active entries move
    // to closed capped, first-seen survives across snapshots.
    public static (List<ConnectionEntry> Active,
        List<ConnectionEntry> Closed) Fold(
        Dictionary<string, ConnectionEntry> active,
        LinkedList<ConnectionEntry> closed,
        List<ConnectionEntry> seen, DateTime now)
    {
        var next = new Dictionary<string, ConnectionEntry>();
        foreach (var entry in seen)
        {
            var first = active.TryGetValue(entry.Id, out var prev)
                ? prev.FirstSeen : entry.FirstSeen;
            next[entry.Id] = entry with
            {
                FirstSeen = first,
                LastSeen = now,
                Closed = false,
            };
        }
        foreach (var (id, entry) in active)
        {
            if (next.ContainsKey(id)) continue;
            closed.AddFirst(entry with
            {
                Closed = true,
                ProcessUpRate = 0,
                ProcessDownRate = 0,
            });
            while (closed.Count > MaxHistory) closed.RemoveLast();
        }
        active.Clear();
        foreach (var pair in next) active[pair.Key] = pair.Value;
        return (active.Values
                .OrderByDescending(e => e.FirstSeen).ToList(),
            closed.ToList());
    }

    public static (List<ConnectionEntry> Active,
        List<ConnectionEntry> Closed) Snapshot(int socksPort)
    {
        var now = DateTime.UtcNow;
        var seen = new List<ConnectionEntry>();
        foreach (var row in TcpRows())
        {
            // Established only, Bettbox active meaning.
            if (row.State != 5 || row.RemotePort == 0) continue;
            var tun = IsTunSource(row.Local);
            var proxy = row.RemotePort == socksPort &&
                IPAddress.IsLoopback(row.Remote);
            if (!tun && !proxy) continue;
            seen.Add(Entry("tcp", row, now));
        }
        foreach (var row in UdpRows())
        {
            // UDP table has no remote; TUN-sourced endpoints only.
            if (!IsTunSource(row.Local)) continue;
            seen.Add(Entry("udp", row, now));
        }
        lock (Gate) return Fold(Active, ClosedList, seen, now);
    }

    private static bool IsTunSource(IPAddress ip) =>
        ip.ToString() is "172.18.0.1" or "3fff::172:18:0:1";

    private static ConnectionEntry Entry(
        string network, SocketRow row, DateTime now)
    {
        var (name, exe) = ProcessOf(row.ProcessId);
        var (up, down) = ProcessRates(row.ProcessId, now);
        var id = $"{network}/{row.Local}:{row.LocalPort}" +
            $"-{row.Remote}:{row.RemotePort}/{row.ProcessId}";
        // UDP rows carry no remote in the table; name the local
        // TUN endpoint honestly instead of 0.0.0.0:0.
        var host = network == "udp" ? row.Local : row.Remote;
        var port = network == "udp" ? row.LocalPort : row.RemotePort;
        return new ConnectionEntry(id, network,
            host.ToString(), port, row.ProcessId,
            name, exe, now, now, false, up, down);
    }

    private static (string Name, string? Exe) ProcessOf(int pid)
    {
        try
        {
            using var process = Process.GetProcessById(pid);
            string? exe = null;
            try { exe = process.MainModule?.FileName; }
            catch (Exception ex) when (ex is
                System.ComponentModel.Win32Exception
                or InvalidOperationException
                or NotSupportedException) { }
            return (process.ProcessName, exe);
        }
        catch (Exception ex) when (ex is ArgumentException
            or InvalidOperationException)
        {
            return ("", null);
        }
    }

    private static (long Up, long Down) ProcessRates(
        int pid, DateTime now)
    {
        try
        {
            using var process = Process.GetProcessById(pid);
            if (!GetProcessIoCounters(process.Handle,
                    out var counters))
                return (0, 0);
            var read = (long)counters.ReadTransferCount;
            var write = (long)counters.WriteTransferCount;
            lock (Gate)
            {
                var had = IoBytes.TryGetValue(pid, out var prev);
                IoBytes[pid] = (read, write, now);
                if (!had || now <= prev.At) return (0, 0);
                var dt = (now - prev.At).TotalSeconds;
                return ((long)(Math.Max(0, write - prev.Write) / dt),
                    (long)(Math.Max(0, read - prev.Read) / dt));
            }
        }
        catch (Exception ex) when (ex is ArgumentException
            or InvalidOperationException
            or System.ComponentModel.Win32Exception)
        {
            return (0, 0);
        }
    }

    private readonly record struct SocketRow(
        IPAddress Local, int LocalPort, IPAddress Remote,
        int RemotePort, int State, int ProcessId);

    private static IEnumerable<SocketRow> TcpRows()
    {
        foreach (var row in TableRows(tcp: true, v6: false))
            yield return row;
        foreach (var row in TableRows(tcp: true, v6: true))
            yield return row;
    }

    private static IEnumerable<SocketRow> UdpRows()
    {
        foreach (var row in TableRows(tcp: false, v6: false))
            yield return row;
        foreach (var row in TableRows(tcp: false, v6: true))
            yield return row;
    }

    // GetExtendedTcpTable TCP_TABLE_OWNER_PID_ALL (5),
    // GetExtendedUdpTable UDP_TABLE_OWNER_PID (1), AF_INET 2,
    // AF_INET6 23. Row layouts are MIB_TCPROW_OWNER_PID and
    // MIB_UDP6ROW_OWNER_PID family, ports network order.
    private static List<SocketRow> TableRows(bool tcp, bool v6)
    {
        var rows = new List<SocketRow>();
        var size = 0;
        var family = v6 ? 23 : 2;
        var tableClass = tcp ? 5 : 1;
        uint Call(IntPtr buffer, ref int length) => tcp
            ? GetExtendedTcpTable(buffer, ref length, false,
                family, tableClass, 0)
            : GetExtendedUdpTable(buffer, ref length, false,
                family, tableClass, 0);
        if (Call(IntPtr.Zero, ref size) != 122 || size <= 0)
            return rows;
        var buffer = Marshal.AllocHGlobal(size);
        try
        {
            if (Call(buffer, ref size) != 0) return rows;
            var count = Marshal.ReadInt32(buffer);
            var rowSize = (tcp, v6) switch
            {
                (true, false) => 24,
                (true, true) => 56,
                (false, false) => 12,
                _ => 28,
            };
            for (var i = 0; i < count; i++)
            {
                var row = buffer + 4 + i * rowSize;
                rows.Add(ReadRow(row, tcp, v6));
            }
        }
        finally { Marshal.FreeHGlobal(buffer); }
        return rows;
    }

    private static SocketRow ReadRow(IntPtr row, bool tcp, bool v6)
    {
        int Port(int offset) =>
            (Marshal.ReadByte(row, offset) << 8) |
            Marshal.ReadByte(row, offset + 1);
        IPAddress Addr4(int offset) => new(
            Marshal.ReadInt32(row, offset) & 0xffffffffL);
        IPAddress Addr6(int offset)
        {
            var bytes = new byte[16];
            Marshal.Copy(row + offset, bytes, 0, 16);
            return new IPAddress(bytes);
        }
        return (tcp, v6) switch
        {
            (true, false) => new SocketRow(
                Addr4(4), Port(8), Addr4(12), Port(16),
                Marshal.ReadInt32(row), Marshal.ReadInt32(row, 20)),
            (true, true) => new SocketRow(
                Addr6(0), Port(20), Addr6(24), Port(44),
                Marshal.ReadInt32(row, 48),
                Marshal.ReadInt32(row, 52)),
            (false, false) => new SocketRow(
                Addr4(0), Port(4), IPAddress.Any, 0, 0,
                Marshal.ReadInt32(row, 8)),
            _ => new SocketRow(
                Addr6(0), Port(20), IPAddress.IPv6Any, 0, 0,
                Marshal.ReadInt32(row, 24)),
        };
    }

    [DllImport("iphlpapi.dll")]
    private static extern uint GetExtendedTcpTable(
        IntPtr table, ref int size, bool sort, int family,
        int tableClass, uint reserved);

    [DllImport("iphlpapi.dll")]
    private static extern uint GetExtendedUdpTable(
        IntPtr table, ref int size, bool sort, int family,
        int tableClass, uint reserved);

    [StructLayout(LayoutKind.Sequential)]
    private struct IoCounters
    {
        public ulong ReadOperationCount;
        public ulong WriteOperationCount;
        public ulong OtherOperationCount;
        public ulong ReadTransferCount;
        public ulong WriteTransferCount;
        public ulong OtherTransferCount;
    }

    [DllImport("kernel32.dll")]
    private static extern bool GetProcessIoCounters(
        IntPtr process, out IoCounters counters);
}
