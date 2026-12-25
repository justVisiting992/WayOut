// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
// Connections app grouping, Windows parity with Android
// buildConnectionsPage (MainActivity.kt) and
// engine/Connections.kt snapshotAll (user order 2026-12-25):
// app cards with session Sent/Received totals and rates,
// destination rows inside, Active/Closed plus TCP/UDP chips
// both on with the last enabled protocol locked on, first
// group open, group and row caps with +N more, signature-skip
// re-render, Unknown bucket last.
//
// Named Windows adaptation, the honest totals road: Android
// rows all cross its SOCKS tap, so every row carries real
// per-connection bytes and the session total is their sum by
// app. Windows has two row roads (Connections.cs): tap rows
// (system proxy and terminal clients) carry per-connection
// bytes, TUN rows come from the socket table and carry only
// the owning process IO aggregate rate, repeated on every
// row of that process, with no per-connection bytes at all.
// Summing that aggregate per row would count one process
// many times, and printing it as a connection total would
// be a lie. So totals here sum tap bytes only, every row
// and group carries its source flag, a group with TUN rows
// beside tap totals is marked partial instead of silently
// undercounting, and the process aggregate rate is taken
// once per process, never added to tap rates of the same
// process (the tap bytes are already inside that counter).
//
// Pure logic only: no WPF, no socket table, no clock of its
// own. The caller feeds rows, filter state, expanded keys
// and now; the same input always renders the same output
// and the same render key. Destinations stay in memory:
// nothing here logs, persists or formats for disk.
using System;
using System.Collections.Generic;
using System.Linq;
using System.Text;

namespace WayOut.App;

/// <summary>
/// Where a row's byte numbers came from. Totals are only
/// ever TapPerConnection; ProcessIoAggregate describes a
/// rate repeated per row, never a total.
/// </summary>
public enum ConnectionTotalsSource
{
    None = 0,
    TapPerConnection = 1,
    ProcessIoAggregate = 2,
}

/// <summary>Where a group's displayed rate came from.</summary>
public enum ConnectionRateSource
{
    None = 0,
    TapPerConnection = 1,
    ProcessIoAggregate = 2,
    // Different processes in one group contributed different
    // roads. One process never contributes both.
    Mixed = 3,
}

public enum ConnectionsTab
{
    Active = 0,
    Closed = 1,
}

/// <summary>
/// One connection row as grouping sees it. UpRate and
/// DownRate mean per-connection bytes per second on tap
/// rows and the owning process IO aggregate on table rows;
/// Source says which, and grouping never mixes the two for
/// one process. UpTotal and DownTotal are real only on tap
/// rows and ignored otherwise. DisplayHost is the recovered
/// domain when one is known, else the same as RemoteHost.
/// </summary>
public sealed record ConnectionRowInput(
    string Id,
    string Network,
    string RemoteHost,
    string DisplayHost,
    int RemotePort,
    int ProcessId,
    string ProcessName,
    string? ExePath,
    DateTime FirstSeen,
    DateTime LastSeen,
    bool Closed,
    long UpRate,
    long DownRate,
    long UpTotal,
    long DownTotal,
    ConnectionTotalsSource Source)
{
    public bool IsTcp => string.Equals(
        Network, "tcp", StringComparison.OrdinalIgnoreCase);

    public bool IsUdp => string.Equals(
        Network, "udp", StringComparison.OrdinalIgnoreCase);

    public bool HasTotals =>
        Source == ConnectionTotalsSource.TapPerConnection;

    public string GroupKey =>
        ConnectionsGrouping.GroupKeyOf(ProcessName, ExePath);

    public bool IsUnknown => GroupKey == ConnectionsGrouping.UnknownKey;

    // The one adapter from the recorder's row type, reading
    // the extended ConnectionEntry seam fields (DisplayHost,
    // UpTotal, DownTotal, Source) filled at the tap and
    // table construction sites in Connections.cs. The page
    // road is Connections.GroupedSnapshot, which maps rows
    // through here and folds the live session totals in.
    public static ConnectionRowInput FromEntry(ConnectionEntry entry) =>
        new(
            entry.Id,
            entry.Network,
            entry.RemoteHost,
            entry.DisplayHost ?? entry.RemoteHost,
            entry.RemotePort,
            entry.ProcessId,
            entry.ProcessName,
            entry.ExePath,
            entry.FirstSeen,
            entry.LastSeen,
            entry.Closed,
            entry.ProcessUpRate,
            entry.ProcessDownRate,
            entry.UpTotal,
            entry.DownTotal,
            entry.Source);
}

/// <summary>
/// Active/Closed tab plus TCP and UDP chips, Android exact:
/// both protocols on by default, either can turn off, the
/// last enabled one cannot, so the list never traps empty.
/// Immutable; every tap returns the next state.
/// </summary>
public sealed record ConnectionsFilterState(
    ConnectionsTab Tab = ConnectionsTab.Active,
    bool TcpOn = true,
    bool UdpOn = true)
{
    public static ConnectionsFilterState Default => new();

    // A hand-built both-off state (never reachable through
    // the toggles) reads as both on, the Android default,
    // instead of an empty list with no road back.
    public ConnectionsFilterState Normalized
    {
        get
        {
            var tab = Tab is ConnectionsTab.Active or
                ConnectionsTab.Closed
                ? Tab
                : ConnectionsTab.Active;
            return TcpOn || UdpOn
                ? this with { Tab = tab }
                : this with
                {
                    Tab = tab, TcpOn = true, UdpOn = true,
                };
        }
    }

    public ConnectionsFilterState SelectTab(ConnectionsTab tab) =>
        this with { Tab = tab };

    // Android chip road verbatim: if (!tcpOn || udpOn) flip.
    public ConnectionsFilterState ToggleTcp()
    {
        var state = Normalized;
        return !state.TcpOn || state.UdpOn
            ? state with { TcpOn = !state.TcpOn }
            : state;
    }

    public ConnectionsFilterState ToggleUdp()
    {
        var state = Normalized;
        return !state.UdpOn || state.TcpOn
            ? state with { UdpOn = !state.UdpOn }
            : state;
    }

    public bool ShowsProtocol(ConnectionRowInput row)
    {
        var state = Normalized;
        return (state.TcpOn && row.IsTcp) ||
            (state.UdpOn && row.IsUdp);
    }

    public bool Shows(ConnectionRowInput row) =>
        row.Closed == (Tab == ConnectionsTab.Closed) &&
        ShowsProtocol(row);
}

/// <summary>
/// Session Sent/Received for one app group, tap bytes only.
/// HasTapRows separates a real zero from no tap road at
/// all; HasUncountedRows marks TUN rows whose bytes no
/// counter can name, so the total is a floor, not the sum.
/// </summary>
public sealed record ConnectionSessionTotal(
    string GroupKey,
    long SentBytes,
    long ReceivedBytes,
    bool HasTapRows,
    bool HasUncountedRows);

/// <summary>
/// Fold-once session totals, Android FlowAttribution.Totals
/// road: a closed tap row folds its bytes in exactly once,
/// separate from the capped row history, so history
/// eviction never subtracts and a repeated snapshot never
/// double counts. Live rows add on top at snapshot time.
/// The recorder owns one instance per connect session and
/// clears it on disconnect; destinations and totals are
/// memory only, exactly like the row history beside it.
/// </summary>
public sealed class ConnectionsSessionTotals
{
    private readonly object _gate = new();
    private readonly Dictionary<string, ConnectionSessionTotal>
        _folded = new(StringComparer.Ordinal);
    private readonly HashSet<string> _foldedIds =
        new(StringComparer.Ordinal);

    public int FoldedCount
    {
        get { lock (_gate) return _foldedIds.Count; }
    }

    // One connection instance, not one id spelling: a UDP tap
    // id (udp/host:port) and a table id (network/local
    // endpoint) are reused by the next connection to the same
    // place after this one closes, all session long. Folding
    // by id alone would count the first DNS flow and silently
    // drop every later one. FirstSeen separates instances;
    // the same instance folded or snapshotted twice still
    // counts once.
    internal static string InstanceKey(ConnectionRowInput row) =>
        string.Concat(row.Id ?? "", "\u0000",
            row.FirstSeen.Ticks.ToString());

    internal static long SaturatingAdd(long left, long right)
    {
        var a = Math.Max(0, left);
        var b = Math.Max(0, right);
        return a > long.MaxValue - b ? long.MaxValue : a + b;
    }

    // Call at the close transition only. A live row, or a
    // row already folded, changes nothing.
    public void FoldClosed(ConnectionRowInput row)
    {
        ArgumentNullException.ThrowIfNull(row);
        if (!row.Closed) return;
        lock (_gate)
        {
            if (!_foldedIds.Add(InstanceKey(row))) return;
            var key = row.GroupKey;
            _folded.TryGetValue(key, out var total);
            total ??= new ConnectionSessionTotal(key, 0, 0, false, false);
            _folded[key] = row.HasTotals
                ? total with
                {
                    SentBytes = SaturatingAdd(
                        total.SentBytes, row.UpTotal),
                    ReceivedBytes = SaturatingAdd(
                        total.ReceivedBytes, row.DownTotal),
                    HasTapRows = true,
                }
                : total with { HasUncountedRows = true };
        }
    }

    // Folded totals plus the live rows handed in. A live
    // list that still carries a folded row (snapshot race)
    // does not count it twice.
    public IReadOnlyDictionary<string, ConnectionSessionTotal> Snapshot(
        IEnumerable<ConnectionRowInput> liveRows)
    {
        ArgumentNullException.ThrowIfNull(liveRows);
        lock (_gate)
        {
            var result =
                new Dictionary<string, ConnectionSessionTotal>(
                    _folded, StringComparer.Ordinal);
            var seenLive = new HashSet<string>(StringComparer.Ordinal);
            foreach (var row in liveRows)
            {
                if (row is null || row.Closed ||
                    _foldedIds.Contains(InstanceKey(row)) ||
                    !seenLive.Add(InstanceKey(row)))
                    continue;
                var key = row.GroupKey;
                result.TryGetValue(key, out var total);
                total ??= new ConnectionSessionTotal(
                    key, 0, 0, false, false);
                result[key] = row.HasTotals
                    ? total with
                    {
                        SentBytes = SaturatingAdd(
                            total.SentBytes, row.UpTotal),
                        ReceivedBytes = SaturatingAdd(
                            total.ReceivedBytes, row.DownTotal),
                        HasTapRows = true,
                    }
                    : total with { HasUncountedRows = true };
            }
            return result;
        }
    }

    public void Clear()
    {
        lock (_gate)
        {
            _folded.Clear();
            _foldedIds.Clear();
        }
    }
}

/// <summary>
/// One destination row inside an expanded app card:
/// protocol, domain or IP, port, age or Closed, rates,
/// totals when the tap counted them, and the exit chip
/// label the page computed once for every row.
/// </summary>
public sealed record ConnectionDestinationRow(
    string Id,
    string Network,
    string DisplayHost,
    string RemoteHost,
    int RemotePort,
    int ProcessId,
    bool Closed,
    long UpRate,
    long DownRate,
    long? UpTotal,
    long? DownTotal,
    long AgeSeconds,
    string AgeText,
    DateTime FirstSeen,
    DateTime LastSeen,
    string ExitLabel,
    ConnectionTotalsSource Source)
{
    public bool HasTotals => UpTotal.HasValue && DownTotal.HasValue;

    // Android row title verbatim: network://host:port, the
    // domain when recovered, the address otherwise.
    public string Destination =>
        $"{Network}://{Bracketed(DisplayHost)}:{RemotePort}";

    // An IPv6 literal in a host:port title takes brackets,
    // or the port cannot be told from the address.
    private static string Bracketed(string host) =>
        host.Contains(':') && !host.StartsWith('[')
            ? "[" + host + "]"
            : host;

    // The address under the domain, only when they differ.
    public bool ShowRemoteHost => !string.Equals(
        DisplayHost, RemoteHost, StringComparison.OrdinalIgnoreCase);
}

/// <summary>
/// One app card. Counts are the group's whole session shape;
/// ShownCount is what the current tab and protocol chips
/// let through. Totals are session tap totals (or visible
/// row sums when no session totals were supplied, marked
/// TotalsComplete false). Rows are capped; HiddenRowCount
/// is the +N more under the card.
/// </summary>
public sealed record ConnectionAppGroup(
    string Key,
    string ProcessName,
    string? ExePath,
    bool IsUnknown,
    int ActiveCount,
    int ClosedCount,
    int ShownCount,
    long SentBytes,
    long ReceivedBytes,
    long UpRate,
    long DownRate,
    ConnectionTotalsSource TotalsSource,
    ConnectionRateSource RateSource,
    bool HasUncountedRows,
    bool TotalsComplete,
    bool Expanded,
    IReadOnlyList<ConnectionDestinationRow> Rows,
    int HiddenRowCount,
    DateTime LastSeen);

public sealed record ConnectionsGroupingOptions(
    ConnectionsFilterState Filter,
    IReadOnlySet<string> ExpandedKeys,
    bool ExpansionSeeded,
    DateTime Now,
    string ExitLabel = "",
    string RenderContext = "",
    IReadOnlyDictionary<string, ConnectionSessionTotal>?
        SessionTotals = null,
    int MaxGroups = ConnectionsGrouping.DefaultMaxGroups,
    int MaxRowsPerGroup = ConnectionsGrouping.DefaultMaxRowsPerGroup,
    int MaxRenderedRows = ConnectionsGrouping.DefaultMaxRenderedRows);

public sealed record ConnectionsGroupingResult(
    IReadOnlyList<ConnectionAppGroup> Groups,
    int ActiveChipCount,
    int ClosedChipCount,
    int SkippedGroupCount,
    int ShownRowCount,
    bool HasAnyConnections,
    bool HasShownConnections,
    IReadOnlySet<string> ExpandedKeys,
    bool ExpansionSeeded,
    string RenderKey);

public static class ConnectionsGrouping
{
    // Android render caps verbatim: 30 groups, 30 rows per
    // group, 60 expanded rows across the page.
    public const int DefaultMaxGroups = 30;
    public const int DefaultMaxRowsPerGroup = 30;
    public const int DefaultMaxRenderedRows = 60;

    // A lone NUL: every real key is name, NUL, path with at
    // least one side non-empty, so no name and path pair can
    // forge it. The earlier NUL-plus-unknown spelling collided
    // with a path-only row whose path read "unknown".
    public const string UnknownKey = "\u0000";

    /// <summary>
    /// Group identity is process name plus executable path:
    /// two apps sharing a name at different paths stay
    /// separate cards, one app at one path stays one card
    /// across its many processes. Case folds, Windows road.
    /// No name and no path is the Unknown bucket.
    /// </summary>
    public static string GroupKeyOf(string? processName, string? exePath)
    {
        var name = (processName ?? "").Trim();
        var path = (exePath ?? "").Trim();
        if (name.Length == 0 && path.Length == 0) return UnknownKey;
        return string.Concat(
            name.ToLowerInvariant(), "\u0000", path.ToLowerInvariant());
    }

    // Android relativeTime verbatim. "Just now" is an L10n
    // key; the compact forms ride through untranslated.
    public static string AgeTextOf(long ageSeconds)
    {
        var seconds = Math.Max(0, ageSeconds);
        return seconds switch
        {
            < 5 => "Just now",
            < 60 => $"{seconds}s",
            < 3600 => $"{seconds / 60}m",
            _ => $"{seconds / 3600}h",
        };
    }

    public static ConnectionsGroupingResult Group(
        IReadOnlyList<ConnectionRowInput> rows,
        ConnectionsGroupingOptions options)
    {
        ArgumentNullException.ThrowIfNull(rows);
        ArgumentNullException.ThrowIfNull(options);
        ArgumentNullException.ThrowIfNull(options.Filter);
        ArgumentNullException.ThrowIfNull(options.ExpandedKeys);
        var filter = options.Filter.Normalized;
        var deduped = Dedupe(rows);

        // Chip counts are protocol-filtered, Android
        // protoCount road: the Active chip counts what the
        // TCP/UDP chips let through, not every active row.
        var activeChip = deduped.Count(
            r => !r.Closed && filter.ShowsProtocol(r));
        var closedChip = deduped.Count(
            r => r.Closed && filter.ShowsProtocol(r));

        var byKey = deduped
            .GroupBy(r => r.GroupKey, StringComparer.Ordinal)
            .Select(g => BuildGroup(g.Key, g.ToList(), options))
            .Where(g => g.ShownCount > 0)
            // Android snapshotAll order: Unknown last, session
            // total descending, recent activity next. Name and
            // path break final ties so equal groups never
            // shuffle between one-second renders.
            .OrderBy(g => g.IsUnknown)
            .ThenByDescending(g => ConnectionsSessionTotals.SaturatingAdd(
                g.SentBytes, g.ReceivedBytes))
            .ThenByDescending(g => g.LastSeen)
            .ThenBy(g => g.ProcessName, StringComparer.OrdinalIgnoreCase)
            .ThenBy(g => g.ExePath ?? "", StringComparer.OrdinalIgnoreCase)
            .ToList();

        // First group open, Android road with one named
        // adaptation: Android seeds snapshot.groups.first()
        // before its filter loop, so a first group hidden by
        // the chips leaves nothing open. Here the first shown
        // group opens, which is what the Android comment
        // promises: destinations visible without a tap.
        var expanded = new HashSet<string>(
            options.ExpandedKeys, StringComparer.Ordinal);
        var seeded = options.ExpansionSeeded;
        if (!seeded && byKey.Count > 0)
        {
            seeded = true;
            expanded.Add(byKey[0].Key);
        }

        var maxGroups = Math.Max(0, options.MaxGroups);
        var maxRows = Math.Max(0, options.MaxRowsPerGroup);
        var maxRendered = Math.Max(0, options.MaxRenderedRows);
        var rendered = new List<ConnectionAppGroup>();
        var renderedRows = 0;
        var skipped = 0;
        foreach (var group in byKey)
        {
            // Android cap road: the row budget counts rows of
            // expanded groups only, checked at each group
            // start, so collapsed cards stay cheap in a long
            // list and +N more names the skipped groups.
            if (rendered.Count >= maxGroups ||
                renderedRows >= maxRendered)
            {
                skipped++;
                continue;
            }
            var open = expanded.Contains(group.Key);
            var shownRows = group.Rows.Take(maxRows).ToList();
            if (open) renderedRows += shownRows.Count;
            rendered.Add(group with
            {
                Expanded = open,
                Rows = shownRows,
                HiddenRowCount = group.ShownCount - shownRows.Count,
            });
        }

        var renderKey = RenderKeyOf(
            options, filter, activeChip, closedChip,
            rendered, skipped, expanded,
            deduped.Count, byKey.Count);
        return new ConnectionsGroupingResult(
            rendered,
            activeChip,
            closedChip,
            skipped,
            rendered.Sum(g => g.ShownCount),
            deduped.Count > 0,
            byKey.Count > 0,
            expanded,
            seeded,
            renderKey);
    }

    private static ConnectionAppGroup BuildGroup(
        string key,
        List<ConnectionRowInput> rows,
        ConnectionsGroupingOptions options)
    {
        var filter = options.Filter.Normalized;
        var shown = rows
            .Where(filter.Shows)
            .OrderByDescending(r => r.FirstSeen)
            .ThenByDescending(r => r.LastSeen)
            .ThenBy(r => r.Id, StringComparer.Ordinal)
            .ToList();

        // Display identity from the freshest row that carries
        // one; a path-only row lends its file stem so the
        // card is never blank while a path exists.
        var named = rows
            .OrderByDescending(r => r.LastSeen)
            .FirstOrDefault(
                r => (r.ProcessName ?? "").Trim().Length > 0);
        var pathed = rows
            .OrderByDescending(r => r.LastSeen)
            .FirstOrDefault(
                r => !string.IsNullOrWhiteSpace(r.ExePath));
        var exePath = pathed?.ExePath?.Trim();
        var name = named?.ProcessName?.Trim() ?? FileStem(exePath);

        var (sent, received, totalsSource, uncounted, complete) =
            TotalsOf(key, rows, options);
        var (upRate, downRate, rateSource) = RatesOf(rows);

        return new ConnectionAppGroup(
            key,
            name,
            string.IsNullOrEmpty(exePath) ? null : exePath,
            key == UnknownKey,
            rows.Count(r => !r.Closed),
            rows.Count(r => r.Closed),
            shown.Count,
            sent,
            received,
            upRate,
            downRate,
            totalsSource,
            rateSource,
            uncounted,
            complete,
            Expanded: false,
            shown.Select(r => DestinationOf(r, options)).ToList(),
            HiddenRowCount: 0,
            rows.Max(r => r.LastSeen));
    }

    private static (long Sent, long Received,
        ConnectionTotalsSource Source, bool Uncounted, bool Complete)
        TotalsOf(
            string key,
            List<ConnectionRowInput> rows,
            ConnectionsGroupingOptions options)
    {
        var uncounted = rows.Any(r => !r.HasTotals);
        var tap = rows.Where(r => r.HasTotals).ToList();
        var visibleSent = tap.Aggregate(0L, (sum, r) =>
            ConnectionsSessionTotals.SaturatingAdd(sum, r.UpTotal));
        var visibleReceived = tap.Aggregate(0L, (sum, r) =>
            ConnectionsSessionTotals.SaturatingAdd(sum, r.DownTotal));
        if (options.SessionTotals is { } session)
        {
            // Session road: fold-once accumulator output. A
            // group with no entry, or an entry below the tap
            // bytes already in hand, means a fold or a live
            // addition was missed: the visible sum stands as
            // a floor and the total never claims completeness
            // or a measured zero it does not have.
            if (!session.TryGetValue(key, out var total))
            {
                return (visibleSent, visibleReceived,
                    tap.Count > 0
                        ? ConnectionTotalsSource.TapPerConnection
                        : ConnectionTotalsSource.None,
                    uncounted, Complete: false);
            }
            var stale = total.SentBytes < visibleSent ||
                total.ReceivedBytes < visibleReceived ||
                (tap.Count > 0 && !total.HasTapRows);
            var partial = uncounted || total.HasUncountedRows || stale;
            return (
                Math.Max(total.SentBytes, visibleSent),
                Math.Max(total.ReceivedBytes, visibleReceived),
                total.HasTapRows || tap.Count > 0
                    ? ConnectionTotalsSource.TapPerConnection
                    : ConnectionTotalsSource.None,
                partial,
                !partial);
        }
        // Visible-rows road, only when the caller has no
        // accumulator yet: tap rows in hand sum exactly, but
        // the capped history may already have evicted closed
        // rows, so the total never claims completeness.
        return (
            visibleSent,
            visibleReceived,
            tap.Count > 0
                ? ConnectionTotalsSource.TapPerConnection
                : ConnectionTotalsSource.None,
            uncounted,
            Complete: false);
    }

    private static (long Up, long Down, ConnectionRateSource Source)
        RatesOf(List<ConnectionRowInput> rows)
    {
        // Active rows only, Android group rate road. Per
        // process: tap rows sum (each counted its own
        // bytes); a process with no tap row contributes its
        // IO aggregate once, however many table rows repeat
        // it. A process with both contributes the tap sum
        // alone, because its aggregate already contains the
        // tap bytes and adding both double counts.
        long up = 0, down = 0;
        var sawTap = false;
        var sawAggregate = false;
        foreach (var process in rows
                     .Where(r => !r.Closed)
                     .GroupBy(r => r.ProcessId))
        {
            var tap = process.Where(r => r.HasTotals).ToList();
            if (tap.Count > 0)
            {
                sawTap = true;
                foreach (var row in tap)
                {
                    up = ConnectionsSessionTotals.SaturatingAdd(
                        up, row.UpRate);
                    down = ConnectionsSessionTotals.SaturatingAdd(
                        down, row.DownRate);
                }
                continue;
            }
            var aggregate = process
                .Where(r => r.Source ==
                    ConnectionTotalsSource.ProcessIoAggregate)
                .ToList();
            if (aggregate.Count == 0) continue;
            sawAggregate = true;
            up = ConnectionsSessionTotals.SaturatingAdd(up,
                aggregate.Max(r => Math.Max(0, r.UpRate)));
            down = ConnectionsSessionTotals.SaturatingAdd(down,
                aggregate.Max(r => Math.Max(0, r.DownRate)));
        }
        var source = (sawTap, sawAggregate) switch
        {
            (true, true) => ConnectionRateSource.Mixed,
            (true, false) => ConnectionRateSource.TapPerConnection,
            (false, true) => ConnectionRateSource.ProcessIoAggregate,
            _ => ConnectionRateSource.None,
        };
        return (up, down, source);
    }

    private static ConnectionDestinationRow DestinationOf(
        ConnectionRowInput row, ConnectionsGroupingOptions options)
    {
        var age = Math.Max(0,
            (long)(options.Now - row.FirstSeen).TotalSeconds);
        return new ConnectionDestinationRow(
            row.Id ?? "",
            (row.Network ?? "").ToLowerInvariant(),
            row.DisplayHost ?? row.RemoteHost ?? "",
            row.RemoteHost ?? "",
            row.RemotePort,
            row.ProcessId,
            row.Closed,
            row.Closed ? 0 : Math.Max(0, row.UpRate),
            row.Closed ? 0 : Math.Max(0, row.DownRate),
            row.HasTotals ? Math.Max(0, row.UpTotal) : null,
            row.HasTotals ? Math.Max(0, row.DownTotal) : null,
            age,
            AgeTextOf(age),
            row.FirstSeen,
            row.LastSeen,
            options.ExitLabel,
            row.Source);
    }

    // One connection, one row. The snapshot concatenates
    // table and tap lists; if an id ever appears twice the
    // tap row wins (it carries the bytes), then the
    // freshest sighting. Counting both would double totals.
    private static List<ConnectionRowInput> Dedupe(
        IReadOnlyList<ConnectionRowInput> rows)
    {
        var byId = new Dictionary<string, ConnectionRowInput>(
            StringComparer.Ordinal);
        foreach (var row in rows)
        {
            if (row is null) continue;
            // Instance identity, as in the session totals: a
            // closed flow and a new active flow reusing its id
            // spelling are two rows, not one.
            var instance = ConnectionsSessionTotals.InstanceKey(row);
            if (!byId.TryGetValue(instance, out var kept) ||
                (row.HasTotals && !kept.HasTotals) ||
                (row.HasTotals == kept.HasTotals &&
                    row.LastSeen > kept.LastSeen))
                byId[instance] = row;
        }
        return byId.Values.ToList();
    }

    private static string FileStem(string? exePath)
    {
        if (string.IsNullOrWhiteSpace(exePath)) return "";
        var file = exePath.Trim()
            .Split('\\', '/')
            .LastOrDefault() ?? "";
        var dot = file.LastIndexOf('.');
        return dot > 0 ? file[..dot] : file;
    }

    // Signature-skip render key, Android render() road: the
    // one-second tick rebuilds the list only when something
    // on screen would change. Everything rendered is in the
    // key: filter, chip counts, exit label, caller context
    // (language, palette, font road), the minute bucket
    // that ages the rows, expanded keys, skipped groups,
    // and per group and row every displayed number. Fields
    // are length-prefixed so destinations cannot forge a
    // boundary. Rates ride raw, as Android rides them: a
    // moving rate re-renders, a still page costs one string
    // compare per second.
    private static string RenderKeyOf(
        ConnectionsGroupingOptions options,
        ConnectionsFilterState filter,
        int activeChip,
        int closedChip,
        List<ConnectionAppGroup> groups,
        int skipped,
        HashSet<string> expanded,
        int anyCount,
        int shownGroupCount)
    {
        var key = new StringBuilder();
        void Add(object? value)
        {
            var text = value?.ToString() ?? "";
            key.Append(text.Length).Append(':').Append(text).Append(';');
        }

        Add(options.RenderContext);
        Add(options.ExitLabel);
        Add((int)filter.Tab);
        Add(filter.TcpOn);
        Add(filter.UdpOn);
        Add(activeChip);
        Add(closedChip);
        Add(skipped);
        // The empty-state sentence turns on any-versus-shown:
        // a row in neither protocol leaves both chips at zero
        // and no group, and must not render as no connections.
        Add(anyCount);
        Add(shownGroupCount);
        Add(options.Now.Ticks / TimeSpan.TicksPerMinute);
        foreach (var open in expanded.OrderBy(
                     k => k, StringComparer.Ordinal))
            Add(open);
        foreach (var group in groups)
        {
            Add(group.Key);
            Add(group.ProcessName);
            Add(group.ExePath);
            Add(group.ActiveCount);
            Add(group.ClosedCount);
            Add(group.ShownCount);
            Add(group.SentBytes);
            Add(group.ReceivedBytes);
            Add(group.UpRate);
            Add(group.DownRate);
            Add((int)group.TotalsSource);
            Add((int)group.RateSource);
            Add(group.HasUncountedRows);
            Add(group.TotalsComplete);
            Add(group.Expanded);
            Add(group.HiddenRowCount);
            foreach (var row in group.Rows)
            {
                Add(row.Id);
                Add(row.Destination);
                Add(row.RemoteHost);
                Add(row.Closed);
                Add(row.UpRate);
                Add(row.DownRate);
                Add(row.UpTotal);
                Add(row.DownTotal);
                Add(row.AgeText);
                Add((int)row.Source);
            }
        }
        return key.ToString();
    }
}

/// <summary>
/// Swipe pager decisions, Android SwipePagerLayout road in
/// pure form so the WPF adaptation and its facts share one
/// arithmetic: drag follows the finger, release past a
/// quarter width or a fling toward the drag settles to the
/// neighbor, RTL mirrors which swipe advances. Settle and
/// card expand ride the gentle standard curve, cubic
/// Bezier (0.4, 0, 0.2, 1), 450 ms: Android
/// DesignTokens.Motion.expandCurve on the StandardMs road,
/// not the emphasized (0.2, 0, 0, 1) sheet curve.
/// </summary>
public static class ConnectionsPagerMath
{
    public const int SettleMs = 450;
    public const double StandardCurveX1 = 0.4;
    public const double StandardCurveY1 = 0.0;
    public const double StandardCurveX2 = 0.2;
    public const double StandardCurveY2 = 1.0;

    // Neighbor in the drag direction, or -1 at the edge.
    // LTR: swipe left advances. RTL: swipe right advances.
    public static int NeighborFor(
        int currentPage, int pageCount, double dx, bool rtl)
    {
        if (pageCount <= 0 || currentPage < 0 ||
            currentPage >= pageCount || dx == 0 ||
            double.IsNaN(dx))
            return -1;
        var advance = rtl ? dx > 0 : dx < 0;
        var next = advance ? currentPage + 1 : currentPage - 1;
        return next >= 0 && next < pageCount ? next : -1;
    }

    // Intercept only on a clearly horizontal move: past the
    // slop and steeper than 1.5 to 1, so vertical drags
    // stay with the sheet scroll, Android exact.
    public static bool ShouldStartDrag(
        double dx, double dy, double slop, int neighbor) =>
        neighbor >= 0 &&
        Math.Abs(dx) > slop &&
        Math.Abs(dx) > Math.Abs(dy) * 1.5;

    public static double ClampDrag(double dx, double width)
    {
        if (double.IsNaN(dx)) return 0;
        var bound = double.IsNaN(width) ? 1 : Math.Max(1, width);
        return Math.Clamp(dx, -bound, bound);
    }

    // Release settles to the neighbor past a quarter width
    // or on a fling toward the drag; a cancel never commits.
    public static bool ShouldCommit(
        double dx, double width, double velocityX,
        double minFlingVelocity, bool cancelled)
    {
        if (cancelled || dx == 0 || double.IsNaN(dx)) return false;
        // A fling needs a drag direction to fling toward: at
        // dx zero the sign test alone would commit on any
        // positive velocity with no drag at all.
        var flingToward = !double.IsNaN(velocityX) &&
            Math.Abs(velocityX) > minFlingVelocity &&
            (velocityX < 0) == (dx < 0);
        var bound = double.IsNaN(width) ? 1 : Math.Max(1, width);
        return Math.Abs(dx) > bound / 4.0 || flingToward;
    }

    // Incoming page start side, as a width multiplier: end
    // side going forward in LTR, start side in RTL. Android
    // setPage sign road verbatim, physical pixels.
    public static double IncomingSideSign(bool forward, bool rtl) =>
        forward != rtl ? 1.0 : -1.0;
}
