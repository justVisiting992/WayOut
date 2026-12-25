// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
// Bettbox Connections, Windows parity (user order 2026-12-23),
// same adaptation as Android Connections.kt: Bettbox reads
// TrackerInfo from the Clash core every second (Active/Closed/
// All tabs, UDP filter, icon, network://host:port, process,
// up/down speed, chain chip, block button). Named adaptation:
// Xray exposes no per-connection API, only aggregate stats,
// and destinations must never reach disk.
//
// First road failed on device (2026-12-23, empty tab with
// traffic flowing): the owner-PID socket table was polled
// only while the tab was open, so Closed history started
// empty every time and short browser connections that opened
// and closed before the tab never appeared; idle keep-alive
// sockets also vanish between page loads. Proxy rows could
// not name a destination either, it lives inside the proxy
// handshake. The working road copies Android's memory-only
// tap: system-proxy and terminal clients dial the tap, the
// tap replays HTTP CONNECT / plain HTTP / SOCKS5 to the Xray
// mixed inbound verbatim and relays bytes both ways counting
// per connection, destinations read from the handshake.
// Process attribution comes from the socket table at accept
// time (client endpoint to owning PID), the one thing the
// table is exact at. TUN traffic never crosses the mixed
// inbound (the TUN inbound lives inside Xray), so TUN rows
// still come from the socket table filtered to TUN-sourced
// sockets, destination and process exact, rates the owning
// process IO aggregate. A recorder polls while connected so
// Closed history exists before the tab opens, and TIME_WAIT
// rows seed closed history on first sight. History is
// memory-only, capped, never logged: a connection list is
// browsing destinations. If the tap cannot bind, clients
// keep the direct road to Xray and rows fall back to the
// table, never a broken tunnel for a list. Named limits:
// LAN guest clients dial the Xray guest inbound directly and
// stay unseen; UDP table rows in TUN mode name the local
// endpoint (no remote in the table); closing one connection
// is impossible (socket belongs to another process, Xray has
// no close API), so no fake button.
using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Text;

namespace WayOut.App;

// The last four fields are the grouping seam
// (CONNECTIONS-INTEGRATION.md Seam 1), additive and
// defaulted so every older construction stands. Tap rows
// fill all four: DisplayHost is the handshake host (a
// domain on the HTTP and SOCKS domain roads), UpTotal and
// DownTotal are the real per-connection byte counts, and
// Source marks them TapPerConnection. Table rows leave
// DisplayHost null and totals zero with Source
// ProcessIoAggregate: their ProcessUpRate and
// ProcessDownRate hold the owning process IO aggregate
// repeated per row, and no per-connection total exists.
// Source is what tells the two rate meanings apart; totals
// are only ever summed from TapPerConnection rows.
public sealed record ConnectionEntry(
    string Id, string Network, string RemoteHost, int RemotePort,
    int ProcessId, string ProcessName, string? ExePath,
    DateTime FirstSeen, DateTime LastSeen, bool Closed,
    long ProcessUpRate, long ProcessDownRate,
    string? DisplayHost = null, long UpTotal = 0, long DownTotal = 0,
    ConnectionTotalsSource Source = ConnectionTotalsSource.None);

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
    // Fold-once session Sent/Received, tap bytes only
    // (ConnectionsGrouping.cs). Closed rows fold in at
    // their close transition, exactly once per connection
    // instance, separate from the capped history, so
    // eviction past MaxHistory never subtracts from the
    // since-connect total. The accumulator locks itself;
    // fold points below ride Gate like the lists beside it.
    private static readonly ConnectionsSessionTotals
        SessionTotals = new();

    // Session boundary, Android beginSession/endSession
    // road. NotStarted auto-begins on first use, so the
    // roads that predate the boundary (recorder, tap,
    // render snapshot) keep working until AppController
    // calls BeginSession and EndSession at the connect
    // and disconnect landings. Ended is sticky: snapshots
    // return empty and tap rows stop registering, so a
    // render tick or a dying relay after disconnect can
    // never resurrect the cleared session. Only
    // BeginSession (or StartRecorder, the reconnect road)
    // opens the next session. The generation separates a
    // scan that started in one session from a fold that
    // would land in the next.
    private enum SessionState { NotStarted, Active, Ended }
    private static SessionState _sessionState =
        SessionState.NotStarted;
    private static int _sessionGeneration;

    // Caller holds Gate. Idempotent while a session stands:
    // a repeated begin (proxy re-apply, recorder restart
    // mid-session) never zeroes live totals.
    private static void BeginSessionLocked()
    {
        if (_sessionState == SessionState.Active) return;
        ClearSessionLocked();
        _sessionState = SessionState.Active;
        _sessionGeneration++;
    }

    // Caller holds Gate. TapLive goes too: a relay still
    // draining after disconnect holds its LiveTap object
    // and keeps counting into the orphan, but the row
    // never re-enters a later snapshot or fold.
    private static void ClearSessionLocked()
    {
        Active.Clear();
        ClosedList.Clear();
        TapClosed.Clear();
        TapLive.Clear();
        IoBytes.Clear();
        SessionTotals.Clear();
    }

    // Caller holds Gate. True when rows may register and
    // fold; false only in the Ended state.
    private static bool EnsureSessionLocked()
    {
        if (_sessionState == SessionState.Ended) return false;
        BeginSessionLocked();
        return true;
    }

    /// <summary>
    /// Open the since-connect session. Call beside
    /// StartRecorder at the Connected landing; safe to
    /// repeat while the session stands.
    /// </summary>
    public static void BeginSession()
    {
        lock (Gate) BeginSessionLocked();
    }

    /// <summary>
    /// Close the session and clear every row, total and
    /// rate baseline. Call only where the state lands
    /// Disconnected for the user, never inside teardown:
    /// teardown also runs on next-exit, reselect and
    /// TUN-bind failure roads that reconnect, and clearing
    /// there would zero the totals mid-session while the
    /// page still labels them since-connect.
    /// </summary>
    public static void EndSession()
    {
        lock (Gate)
        {
            ClearSessionLocked();
            _sessionState = SessionState.Ended;
            _sessionGeneration++;
        }
    }

    /// <summary>
    /// Session Sent/Received per app group: folded closed
    /// tap bytes plus the live tap bytes in
    /// <paramref name="active"/> (the active list from
    /// <see cref="Snapshot"/>). TUN table rows contribute
    /// no bytes, only the uncounted mark, so a partial
    /// total is never dressed as the whole sum. Empty
    /// after <see cref="EndSession"/>.
    /// </summary>
    public static IReadOnlyDictionary<string, ConnectionSessionTotal>
        SessionTotalsSnapshot(IReadOnlyList<ConnectionEntry> active)
    {
        ArgumentNullException.ThrowIfNull(active);
        lock (Gate)
        {
            if (!EnsureSessionLocked())
                return new Dictionary<string,
                    ConnectionSessionTotal>();
        }
        return SessionTotals.Snapshot(
            active.Select(ConnectionRowInput.FromEntry));
    }

    /// <summary>
    /// The one call the Connections page renders from:
    /// snapshot, session totals and per-process grouping
    /// (caps, chips state, signature-skip RenderKey,
    /// honest totals) in a single road. The caller owns
    /// the filter state, expanded keys and seeded flag
    /// across renders and stores the returned
    /// ExpandedKeys and ExpansionSeeded back; a render
    /// whose RenderKey matches the previous one can skip
    /// rebuilding the cards. ExitLabel is the page-built
    /// exit chip text, RenderContext any string that must
    /// force a rebuild when it changes (language, palette,
    /// font road).
    /// </summary>
    public static ConnectionsGroupingResult GroupedSnapshot(
        int socksPort,
        ConnectionsFilterState filter,
        IReadOnlySet<string> expandedKeys,
        bool expansionSeeded,
        string exitLabel = "",
        string renderContext = "",
        DateTime? now = null)
    {
        var (active, closed) = Snapshot(socksPort);
        return GroupedSnapshot(active, closed, filter,
            expandedKeys, expansionSeeded, exitLabel,
            renderContext, now);
    }

    /// <summary>
    /// Grouping over rows the caller already snapshotted,
    /// with the live session totals folded in. Closed
    /// rows handed here must be rows Snapshot returned
    /// (already folded at their close transition); an
    /// unfolded closed tap row still renders, but its
    /// group total reads as an incomplete floor, never a
    /// claimed-complete sum.
    /// </summary>
    public static ConnectionsGroupingResult GroupedSnapshot(
        IReadOnlyList<ConnectionEntry> active,
        IReadOnlyList<ConnectionEntry> closed,
        ConnectionsFilterState filter,
        IReadOnlySet<string> expandedKeys,
        bool expansionSeeded,
        string exitLabel = "",
        string renderContext = "",
        DateTime? now = null)
    {
        ArgumentNullException.ThrowIfNull(active);
        ArgumentNullException.ThrowIfNull(closed);
        ArgumentNullException.ThrowIfNull(filter);
        ArgumentNullException.ThrowIfNull(expandedKeys);
        var rows = active.Concat(closed)
            .Select(ConnectionRowInput.FromEntry).ToList();
        return ConnectionsGrouping.Group(rows,
            new ConnectionsGroupingOptions(
                filter, expandedKeys, expansionSeeded,
                now ?? DateTime.UtcNow, exitLabel,
                renderContext, SessionTotalsSnapshot(active)));
    }

    // Legacy flat filter road, Bettbox tabs exact: 0 Active,
    // 1 Closed, 2 All, UDP toggle on top, newest first,
    // capped render. Superseded by GroupedSnapshot above
    // (Active/Closed plus TCP/UDP both-on chips, no All);
    // kept only until RenderConnections rewires, then this
    // and its test retire together. Never both roads live
    // on the page.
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
        List<ConnectionEntry> seen, DateTime now,
        ConnectionsSessionTotals? sessionTotals = null)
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
            var vanished = entry with
            {
                Closed = true,
                ProcessUpRate = 0,
                ProcessDownRate = 0,
            };
            // Close transition: fold exactly once. Table
            // rows are aggregate rows, so this only marks
            // the group uncounted and adds no bytes.
            sessionTotals?.FoldClosed(
                ConnectionRowInput.FromEntry(vanished));
            closed.AddFirst(vanished);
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
        int generation;
        lock (Gate)
        {
            if (!EnsureSessionLocked())
                return (new List<ConnectionEntry>(),
                    new List<ConnectionEntry>());
            generation = _sessionGeneration;
        }
        var now = DateTime.UtcNow;
        var seen = new List<ConnectionEntry>();
        var seenClosed = new List<ConnectionEntry>();
        var ownPid = Environment.ProcessId;
        foreach (var row in TcpRows())
        {
            if (row.RemotePort == 0 || row.ProcessId == ownPid)
                continue;
            var tun = IsTunSource(row.Local);
            var proxy = row.RemotePort == socksPort &&
                IPAddress.IsLoopback(row.Remote);
            if (!tun && !proxy) continue;
            // SYN_SENT / SYN_RCVD / ESTABLISHED are active;
            // CLOSE_WAIT / LAST_ACK / CLOSING / TIME_WAIT are
            // connections that already ended, seeded into
            // Closed so history exists on first tab open
            // instead of starting empty (device 2026-12-23).
            if (row.State is 3 or 4 or 5)
                seen.Add(Entry("tcp", row, now));
            else if (row.State is 8 or 9 or 10 or 11)
                seenClosed.Add(Entry("tcp", row, now));
        }
        foreach (var row in UdpRows())
        {
            // UDP table has no remote; TUN-sourced endpoints only.
            if (!IsTunSource(row.Local) ||
                row.ProcessId == ownPid) continue;
            seen.Add(Entry("udp", row, now));
        }
        lock (Gate)
        {
            // The session ended (and maybe a new one began)
            // while the table scan ran: these rows belong
            // to the dead session and fold nowhere.
            if (_sessionState != SessionState.Active ||
                generation != _sessionGeneration)
                return (new List<ConnectionEntry>(),
                    new List<ConnectionEntry>());
            var (active, _) = Fold(Active, ClosedList,
                seen, now, SessionTotals);
            var known = new HashSet<string>(
                active.Select(e => e.Id)
                    .Concat(ClosedList.Select(e => e.Id)));
            foreach (var entry in seenClosed)
            {
                if (!known.Add(entry.Id)) continue;
                var seeded = entry with
                {
                    Closed = true,
                    ProcessUpRate = 0,
                    ProcessDownRate = 0,
                };
                // Seeded TIME_WAIT rows fold too: aggregate
                // rows, uncounted marking only, no bytes.
                SessionTotals.FoldClosed(
                    ConnectionRowInput.FromEntry(seeded));
                ClosedList.AddFirst(seeded);
                while (ClosedList.Count > MaxHistory)
                    ClosedList.RemoveLast();
            }
            var (tapActive, tapClosed) = TapSnapshotLocked(now);
            // ClosedList read fresh, not Fold's earlier
            // copy, so seeded rows show on this snapshot
            // instead of one poll later.
            return (active.Concat(tapActive)
                    .OrderByDescending(e => e.FirstSeen).ToList(),
                ClosedList.Concat(tapClosed)
                    .OrderByDescending(e => e.FirstSeen)
                    .Take(MaxHistory).ToList());
        }
    }

    // Recorder: poll while connected, not only while the tab
    // is open, so Active and Closed history is already there
    // when the user opens the tab (Bettbox's core tracks from
    // connect; the table road must do the same). One second,
    // the Bettbox cadence; reentry-guarded, destinations stay
    // in memory.
    private static Timer? _recorder;
    private static int _recording;

    public static void StartRecorder(Func<int> socksPort)
    {
        lock (Gate)
        {
            // The reconnect road: a recorder start after
            // EndSession opens the fresh session; a start
            // inside a standing session (proxy re-apply)
            // keeps its totals, BeginSessionLocked exact.
            BeginSessionLocked();
            _recorder?.Dispose();
            _recorder = new Timer(_ =>
            {
                if (Interlocked.Exchange(ref _recording, 1) != 0)
                    return;
                try { Snapshot(socksPort()); }
                catch (Exception) { /* a list never breaks traffic */ }
                finally { Volatile.Write(ref _recording, 0); }
            }, null, TimeSpan.Zero, TimeSpan.FromSeconds(1));
        }
    }

    // Stopping the recorder never ends the session:
    // teardown stops it on roads that reconnect. Only
    // EndSession at the Disconnected landing clears.
    public static void StopRecorder()
    {
        lock (Gate)
        {
            _recorder?.Dispose();
            _recorder = null;
        }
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
            name, exe, now, now, false, up, down,
            DisplayHost: null, UpTotal: 0, DownTotal: 0,
            Source: ConnectionTotalsSource.ProcessIoAggregate);
    }

    private static (string Name, string? Exe) ProcessOf(int pid)
    {
        // TIME_WAIT rows carry PID 0; the Idle process name
        // would be a lie on a browser row. Blank is honest.
        if (pid <= 0) return ("", null);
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
        if (pid <= 0) return (0, 0);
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
        // The table grows between the size probe and the read
        // under connection churn; ERROR_INSUFFICIENT_BUFFER
        // (122) on the read is a retry with the new size, not
        // an empty table.
        for (var attempt = 0; attempt < 4; attempt++)
        {
            if (Call(IntPtr.Zero, ref size) != 122 || size <= 0)
                return rows;
            var buffer = Marshal.AllocHGlobal(size);
            try
            {
                var result = Call(buffer, ref size);
                if (result == 122) continue;
                if (result != 0) return rows;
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
                return rows;
            }
            finally { Marshal.FreeHGlobal(buffer); }
        }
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

    // ---- memory-only tap, Android Connections.kt copied ----
    // System-proxy and terminal clients dial the tap port;
    // the tap forwards to the Xray mixed inbound (target) and
    // counts bytes per connection. Process-lifetime listener
    // like Android: an idle loopback listener is the same
    // exposure class as the Xray inbound beside it, and with
    // the system proxy restored no client is pointed at it.
    private sealed class LiveTap
    {
        public required string Id;
        public required string Network;
        public required string Host;
        public required int Port;
        public required int ProcessId;
        public required string ProcessName;
        public required string? ExePath;
        public required DateTime FirstSeen;
        public DateTime LastSeen;
        public long UpBytes;
        public long DownBytes;
        public bool Closed;
        public long SnapUp;
        public long SnapDown;
        public DateTime SnapAt;
    }

    private static readonly Dictionary<string, LiveTap> TapLive =
        new();
    private static readonly LinkedList<ConnectionEntry> TapClosed =
        new();
    private static TcpListener? _tapListener;
    private static int _tapPort;
    private static int _tapTargetPort;
    private static long _tapSeq;

    // The port proxy clients should dial: the tap when it is
    // listening, 0 when it could not bind (caller keeps the
    // direct road to Xray, tunnel never breaks for a list).
    public static int EnsureTap(int targetPort)
    {
        lock (Gate)
        {
            Volatile.Write(ref _tapTargetPort, targetPort);
            if (_tapListener is not null) return _tapPort;
            try
            {
                _tapListener = new TcpListener(
                    IPAddress.Loopback, 0);
                _tapListener.Start();
                _tapPort = ((IPEndPoint)_tapListener
                    .LocalEndpoint).Port;
            }
            catch (SocketException)
            {
                _tapListener = null;
                return 0;
            }
            _ = Task.Run(AcceptLoopAsync);
            return _tapPort;
        }
    }

    private static async Task AcceptLoopAsync()
    {
        while (_tapListener is { } listener)
        {
            TcpClient client;
            try
            {
                client = await listener.AcceptTcpClientAsync()
                    .ConfigureAwait(false);
            }
            catch (Exception ex) when (ex is SocketException
                or ObjectDisposedException
                or InvalidOperationException)
            {
                return;
            }
            _ = Task.Run(() => HandleTapClientAsync(client));
        }
    }

    private static (List<ConnectionEntry> Active,
        List<ConnectionEntry> Closed) TapSnapshotLocked(
        DateTime now)
    {
        var active = new List<ConnectionEntry>();
        foreach (var entry in TapLive.Values.ToList())
        {
            var idleClosed = entry.Network == "udp" &&
                now - entry.LastSeen > TimeSpan.FromSeconds(60);
            if (entry.Closed || idleClosed)
            {
                TapLive.Remove(entry.Id);
                var closedEntry = TapEntry(entry, now, true);
                // Close transition: the tap bytes fold into
                // the session total exactly once, before
                // the capped history can evict the row.
                SessionTotals.FoldClosed(
                    ConnectionRowInput.FromEntry(closedEntry));
                TapClosed.AddFirst(closedEntry);
                while (TapClosed.Count > MaxHistory)
                    TapClosed.RemoveLast();
            }
            else active.Add(TapEntry(entry, now, false));
        }
        return (active, TapClosed.ToList());
    }

    private static ConnectionEntry TapEntry(
        LiveTap entry, DateTime now, bool closed)
    {
        var up = Interlocked.Read(ref entry.UpBytes);
        var down = Interlocked.Read(ref entry.DownBytes);
        var dt = (now - entry.SnapAt).TotalSeconds;
        var upRate = !closed && dt > 0
            ? (long)(Math.Max(0, up - entry.SnapUp) / dt) : 0;
        var downRate = !closed && dt > 0
            ? (long)(Math.Max(0, down - entry.SnapDown) / dt) : 0;
        entry.SnapUp = up;
        entry.SnapDown = down;
        entry.SnapAt = now;
        return new ConnectionEntry(entry.Id, entry.Network,
            entry.Host, entry.Port, entry.ProcessId,
            entry.ProcessName, entry.ExePath, entry.FirstSeen,
            entry.LastSeen, closed, upRate, downRate,
            DisplayHost: entry.Host, UpTotal: up, DownTotal: down,
            Source: ConnectionTotalsSource.TapPerConnection);
    }

    private static LiveTap MakeTapEntry(string network,
        string host, int port, int pid, string name, string? exe)
    {
        var now = DateTime.UtcNow;
        return new LiveTap
        {
            // UDP keyed by owning process plus destination,
            // Android association road: keyed by destination
            // alone, two apps talking to one DNS server
            // merged into one row owned by whoever arrived
            // first, bytes and all.
            Id = network == "udp"
                ? $"udp/{pid}/{host}:{port}"
                : $"tcp/{Interlocked.Increment(ref _tapSeq)}",
            Network = network,
            Host = host,
            Port = port,
            ProcessId = pid,
            ProcessName = name,
            ExePath = exe,
            FirstSeen = now,
            LastSeen = now,
            SnapAt = now,
        };
    }

    private static LiveTap NewTapEntry(string network,
        string host, int port, int pid, string name, string? exe)
    {
        var entry = MakeTapEntry(network, host, port, pid,
            name, exe);
        lock (Gate)
        {
            // After EndSession the relay still counts into
            // its orphan entry; it just never registers,
            // so the cleared session stays cleared.
            if (EnsureSessionLocked())
                TapLive[entry.Id] = entry;
        }
        return entry;
    }

    // Client endpoint to owning process, the socket table's
    // exact leg. Unknown stays blank, never dressed up.
    private static (int Pid, string Name, string? Exe)
        AttributeClient(IPEndPoint client)
    {
        foreach (var row in TcpRows())
        {
            if (row.LocalPort == client.Port &&
                row.Local.Equals(client.Address) &&
                row.ProcessId != Environment.ProcessId)
            {
                var (name, exe) = ProcessOf(row.ProcessId);
                return (row.ProcessId, name, exe);
            }
        }
        return (0, "", null);
    }

    private static async Task HandleTapClientAsync(
        TcpClient client)
    {
        LiveTap? entry = null;
        TcpClient? upstream = null;
        UdpClient? udp = null;
        try
        {
            client.NoDelay = true;
            var clientEnd = (IPEndPoint)client.Client
                .RemoteEndPoint!;
            var (pid, name, exe) = AttributeClient(clientEnd);
            var stream = client.GetStream();
            var first = new byte[1];
            if (await stream.ReadAsync(first).ConfigureAwait(false)
                    != 1)
                return;
            upstream = new TcpClient { NoDelay = true };
            await upstream.ConnectAsync(IPAddress.Loopback,
                Volatile.Read(ref _tapTargetPort))
                .ConfigureAwait(false);
            var up = upstream.GetStream();
            if (first[0] == 5)
            {
                entry = await SocksHandshakeAsync(stream, up,
                    pid, name, exe,
                    socket => udp = socket).ConfigureAwait(false);
                if (entry is null && udp is null) return;
                if (udp is not null)
                {
                    // UDP association lives while the TCP
                    // control connection does; drain it.
                    var drain = new byte[1024];
                    while (await stream.ReadAsync(drain)
                               .ConfigureAwait(false) > 0) { }
                    return;
                }
            }
            else
            {
                entry = await HttpHandshakeAsync(first[0],
                    stream, up, pid, name, exe)
                    .ConfigureAwait(false);
                if (entry is null) return;
            }
            var down = CopyCountedAsync(up, stream, entry!,
                down: true, client);
            await CopyCountedAsync(stream, up, entry!,
                down: false, upstream).ConfigureAwait(false);
            try { upstream.Client.Shutdown(SocketShutdown.Send); }
            catch (SocketException) { }
            await down.WaitAsync(TimeSpan.FromSeconds(30))
                .ConfigureAwait(false);
        }
        catch (Exception ex) when (ex is IOException
            or SocketException or ObjectDisposedException
            or TimeoutException)
        {
            // A relay leg dying closes this connection only.
        }
        finally
        {
            if (entry is not null)
            {
                entry.Closed = true;
                entry.LastSeen = DateTime.UtcNow;
            }
            udp?.Dispose();
            upstream?.Dispose();
            client.Dispose();
        }
    }

    private static async Task CopyCountedAsync(
        NetworkStream from, NetworkStream to, LiveTap entry,
        bool down, TcpClient halfClose)
    {
        var buffer = new byte[32768];
        try
        {
            int read;
            while ((read = await from.ReadAsync(buffer)
                        .ConfigureAwait(false)) > 0)
            {
                await to.WriteAsync(buffer.AsMemory(0, read))
                    .ConfigureAwait(false);
                if (down)
                    Interlocked.Add(ref entry.DownBytes, read);
                else
                    Interlocked.Add(ref entry.UpBytes, read);
                entry.LastSeen = DateTime.UtcNow;
            }
        }
        catch (Exception ex) when (ex is IOException
            or SocketException or ObjectDisposedException) { }
        try { halfClose.Client.Shutdown(SocketShutdown.Send); }
        catch (Exception ex) when (ex is SocketException
            or ObjectDisposedException) { }
    }

    private static async Task<byte[]?> ReadFullyAsync(
        NetworkStream stream, int count)
    {
        var buffer = new byte[count];
        var offset = 0;
        while (offset < count)
        {
            var read = await stream.ReadAsync(
                buffer.AsMemory(offset, count - offset))
                .ConfigureAwait(false);
            if (read == 0) return null;
            offset += read;
        }
        return buffer;
    }

    // SOCKS5, Android handle() copied: greeting, request
    // replayed to Xray verbatim, reply relayed, destination
    // read from the request. UDP ASSOCIATE forwards
    // datagrams, destinations from the SOCKS UDP header.
    private static async Task<LiveTap?> SocksHandshakeAsync(
        NetworkStream stream, NetworkStream up,
        int pid, string name, string? exe,
        Action<UdpClient> setUdp)
    {
        var count = await ReadFullyAsync(stream, 1)
            .ConfigureAwait(false);
        if (count is null) return null;
        var methods = await ReadFullyAsync(stream, count[0])
            .ConfigureAwait(false);
        if (methods is null) return null;
        if (!methods.Contains((byte)0))
        {
            await stream.WriteAsync(new byte[] { 5, 255 })
                .ConfigureAwait(false);
            return null;
        }
        await stream.WriteAsync(new byte[] { 5, 0 })
            .ConfigureAwait(false);
        var head = await ReadFullyAsync(stream, 4)
            .ConfigureAwait(false);
        if (head is null || head[0] != 5) return null;
        var cmd = head[1];
        var atyp = head[3];
        var addr = await ReadAddressAsync(stream, atyp)
            .ConfigureAwait(false);
        var portBytes = await ReadFullyAsync(stream, 2)
            .ConfigureAwait(false);
        if (addr is null || portBytes is null) return null;
        var host = HostOf(atyp, addr);
        var port = (portBytes[0] << 8) | portBytes[1];
        var request = head.Concat(addr).Concat(portBytes).ToArray();

        await up.WriteAsync(new byte[] { 5, 1, 0 })
            .ConfigureAwait(false);
        var greet = await ReadFullyAsync(up, 2)
            .ConfigureAwait(false);
        if (greet is null || greet[1] != 0) return null;
        await up.WriteAsync(request).ConfigureAwait(false);
        var replyHead = await ReadFullyAsync(up, 4)
            .ConfigureAwait(false);
        if (replyHead is null) return null;
        var replyAddr = await ReadAddressAsync(up, replyHead[3])
            .ConfigureAwait(false);
        var replyPort = await ReadFullyAsync(up, 2)
            .ConfigureAwait(false);
        if (replyAddr is null || replyPort is null) return null;
        var reply = replyHead.Concat(replyAddr)
            .Concat(replyPort).ToArray();
        var succeeded = replyHead[1] == 0;

        if (cmd == 3 && succeeded)
        {
            var relay = new IPEndPoint(
                IPAddress.Parse(HostOf(replyHead[3], replyAddr)),
                (replyPort[0] << 8) | replyPort[1]);
            var udp = new UdpClient(
                new IPEndPoint(IPAddress.Loopback, 0));
            setUdp(udp);
            var localPort = ((IPEndPoint)udp.Client
                .LocalEndPoint!).Port;
            await stream.WriteAsync(new byte[]
            {
                5, 0, 0, 1, 127, 0, 0, 1,
                (byte)(localPort >> 8), (byte)localPort,
            }).ConfigureAwait(false);
            _ = Task.Run(() => UdpRelayAsync(udp, relay,
                pid, name, exe));
            return null;
        }
        await stream.WriteAsync(reply).ConfigureAwait(false);
        if (!succeeded || cmd != 1) return null;
        return NewTapEntry("tcp", host, port, pid, name, exe);
    }

    private static async Task<byte[]?> ReadAddressAsync(
        NetworkStream stream, int atyp)
    {
        switch (atyp)
        {
            case 1: return await ReadFullyAsync(stream, 4)
                .ConfigureAwait(false);
            case 4: return await ReadFullyAsync(stream, 16)
                .ConfigureAwait(false);
            case 3:
                var len = await ReadFullyAsync(stream, 1)
                    .ConfigureAwait(false);
                if (len is null) return null;
                var nameBytes = await ReadFullyAsync(stream,
                    len[0]).ConfigureAwait(false);
                return nameBytes is null
                    ? null : len.Concat(nameBytes).ToArray();
            default: return null;
        }
    }

    private static string HostOf(int atyp, byte[] addr) =>
        atyp switch
        {
            1 or 4 => new IPAddress(addr).ToString(),
            3 => Encoding.UTF8.GetString(addr, 1, addr.Length - 1),
            _ => "?",
        };

    private static async Task UdpRelayAsync(UdpClient udp,
        IPEndPoint relay, int pid, string name, string? exe)
    {
        IPEndPoint? clientAddr = null;
        try
        {
            while (true)
            {
                var packet = await udp.ReceiveAsync()
                    .ConfigureAwait(false);
                var from = packet.RemoteEndPoint;
                var dest = UdpDest(packet.Buffer);
                if (from.Equals(relay))
                {
                    if (clientAddr is null) continue;
                    if (dest is { } d)
                        CountUdp(d.Host, d.Port, pid, name, exe,
                            down: packet.Buffer.Length);
                    await udp.SendAsync(packet.Buffer, clientAddr)
                        .ConfigureAwait(false);
                }
                else
                {
                    clientAddr = from;
                    if (dest is { } d)
                        CountUdp(d.Host, d.Port, pid, name, exe,
                            up: packet.Buffer.Length);
                    await udp.SendAsync(packet.Buffer, relay)
                        .ConfigureAwait(false);
                }
            }
        }
        catch (Exception ex) when (ex is SocketException
            or ObjectDisposedException) { }
    }

    private static void CountUdp(string host, int port,
        int pid, string name, string? exe,
        long up = 0, long down = 0)
    {
        var id = $"udp/{pid}/{host}:{port}";
        LiveTap entry;
        lock (Gate)
        {
            if (!EnsureSessionLocked())
                entry = MakeTapEntry("udp", host, port, pid,
                    name, exe);
            else if (!TapLive.TryGetValue(id, out var found) ||
                found.Closed)
            {
                if (found is { Closed: true })
                {
                    // A closed instance still sitting in
                    // TapLive (snapshot has not swept it yet)
                    // folds before the new instance takes its
                    // key, or its bytes vanish unfolded. The
                    // accumulator dedupes by instance, so a
                    // sweep that already folded it is safe.
                    var closedEntry = TapEntry(found,
                        DateTime.UtcNow, true);
                    SessionTotals.FoldClosed(
                        ConnectionRowInput.FromEntry(closedEntry));
                    TapClosed.AddFirst(closedEntry);
                    while (TapClosed.Count > MaxHistory)
                        TapClosed.RemoveLast();
                }
                entry = NewTapEntryLocked("udp", host, port,
                    pid, name, exe);
            }
            else entry = found;
        }
        entry.LastSeen = DateTime.UtcNow;
        if (up > 0) Interlocked.Add(ref entry.UpBytes, up);
        if (down > 0) Interlocked.Add(ref entry.DownBytes, down);
    }

    private static LiveTap NewTapEntryLocked(string network,
        string host, int port, int pid, string name, string? exe)
    {
        // Caller holds Gate and ensured the session;
        // NewTapEntry would re-lock (Monitor is reentrant,
        // but keep the shape explicit).
        var entry = MakeTapEntry(network, host, port, pid,
            name, exe);
        TapLive[entry.Id] = entry;
        return entry;
    }

    // SOCKS UDP header: RSV(2) FRAG(1) ATYP DST.ADDR DST.PORT.
    private static (string Host, int Port)? UdpDest(byte[] buf)
    {
        if (buf.Length < 4) return null;
        var atyp = buf[3];
        var offset = 4;
        string host;
        switch (atyp)
        {
            case 1:
                if (buf.Length < offset + 6) return null;
                host = new IPAddress(
                    buf.AsSpan(offset, 4)).ToString();
                offset += 4;
                break;
            case 3:
                var len = buf[offset];
                if (buf.Length < offset + 1 + len + 2) return null;
                host = Encoding.UTF8.GetString(
                    buf, offset + 1, len);
                offset += 1 + len;
                break;
            case 4:
                if (buf.Length < offset + 18) return null;
                host = new IPAddress(
                    buf.AsSpan(offset, 16)).ToString();
                offset += 16;
                break;
            default: return null;
        }
        return (host, (buf[offset] << 8) | buf[offset + 1]);
    }

    // HTTP proxy road: Edge and every WinINET client speak
    // HTTP CONNECT (https) or absolute-URI (http) to the
    // system proxy, never SOCKS. The header block is read
    // whole, destination parsed from the request line, then
    // every buffered byte forwards verbatim to the Xray
    // mixed inbound, which speaks the same HTTP proxy shape.
    private static async Task<LiveTap?> HttpHandshakeAsync(
        byte first, NetworkStream stream, NetworkStream up,
        int pid, string name, string? exe)
    {
        var buffered = new List<byte> { first };
        var chunk = new byte[8192];
        var headerEnd = -1;
        while (headerEnd < 0 && buffered.Count <= 65536)
        {
            var read = await stream.ReadAsync(chunk)
                .ConfigureAwait(false);
            if (read == 0) return null;
            buffered.AddRange(chunk.AsSpan(0, read).ToArray());
            headerEnd = IndexOfHeaderEnd(buffered);
        }
        if (headerEnd < 0) return null;
        var headerText = Encoding.ASCII.GetString(
            buffered.Take(headerEnd).ToArray());
        var lines = headerText.Split("\r\n");
        var parts = lines[0].Split(' ');
        if (parts.Length < 2) return null;
        var (host, port) = HttpDestination(parts[0], parts[1],
            lines);
        if (host.Length == 0) return null;
        await up.WriteAsync(buffered.ToArray())
            .ConfigureAwait(false);
        return NewTapEntry("tcp", host, port, pid, name, exe);
    }

    private static int IndexOfHeaderEnd(List<byte> buffer)
    {
        for (var i = 0; i + 3 < buffer.Count; i++)
        {
            if (buffer[i] == (byte)'\r' &&
                buffer[i + 1] == (byte)'\n' &&
                buffer[i + 2] == (byte)'\r' &&
                buffer[i + 3] == (byte)'\n')
                return i + 4;
        }
        return -1;
    }

    // CONNECT authority, absolute URI, or Host header;
    // pure for tests.
    public static (string Host, int Port) HttpDestination(
        string method, string target, string[] headerLines)
    {
        if (method.Equals("CONNECT",
                StringComparison.OrdinalIgnoreCase))
            return SplitAuthority(target, 443);
        if (Uri.TryCreate(target, UriKind.Absolute, out var uri) &&
            uri.Host.Length > 0)
            return (uri.Host, uri.Port);
        foreach (var line in headerLines.Skip(1))
        {
            if (line.StartsWith("Host:",
                    StringComparison.OrdinalIgnoreCase))
                return SplitAuthority(line[5..].Trim(), 80);
        }
        return ("", 0);
    }

    private static (string Host, int Port) SplitAuthority(
        string authority, int defaultPort)
    {
        authority = authority.Trim();
        if (authority.StartsWith('['))
        {
            var close = authority.IndexOf(']');
            if (close < 0) return ("", 0);
            var host = authority[1..close];
            return close + 1 < authority.Length &&
                   authority[close + 1] == ':' &&
                   int.TryParse(authority[(close + 2)..],
                       out var v6Port)
                ? (host, v6Port) : (host, defaultPort);
        }
        var colon = authority.LastIndexOf(':');
        if (colon > 0 && int.TryParse(
                authority[(colon + 1)..], out var port))
            return (authority[..colon], port);
        return (authority, defaultPort);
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
