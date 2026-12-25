// SPDX-License-Identifier: AGPL-3.0-only
// Connections grouping parity facts: per-process cards,
// TCP/UDP both-on last-locked chips, caps, signature-skip
// render key, honest totals (tap bytes only, TUN aggregate
// once per process and never double counted), fold-once
// session totals, pager math. Pure logic; the socket
// table, tap relay and WPF render remain device proof.
using WayOut.App;
using Xunit;

namespace WayOut.App.Tests;

public class ConnectionsGroupingTests
{
    private static readonly DateTime Now =
        new(2026, 12, 25, 3, 0, 0, DateTimeKind.Utc);

    private static ConnectionRowInput Row(
        string id, string network = "tcp", string host = "1.2.3.4",
        string? display = null, int port = 443, int pid = 100,
        string name = "firefox", string? exe = @"C:\Apps\firefox.exe",
        bool closed = false, long upRate = 0, long downRate = 0,
        long upTotal = 0, long downTotal = 0,
        ConnectionTotalsSource source =
            ConnectionTotalsSource.TapPerConnection,
        int ageSeconds = 30) =>
        new(id, network, host, display ?? host, port, pid, name, exe,
            Now.AddSeconds(-ageSeconds), Now.AddSeconds(-1), closed,
            upRate, downRate, upTotal, downTotal, source);

    private static ConnectionsGroupingOptions Options(
        ConnectionsFilterState? filter = null,
        HashSet<string>? expanded = null, bool seeded = false,
        IReadOnlyDictionary<string, ConnectionSessionTotal>?
            session = null,
        string exit = "", string context = "en|palette1") =>
        new(filter ?? ConnectionsFilterState.Default,
            expanded ?? new HashSet<string>(), seeded, Now,
            exit, context, session);

    [Fact]
    public void ChipsBothOnLastEnabledLocked()
    {
        var filter = ConnectionsFilterState.Default;
        Assert.True(filter.TcpOn && filter.UdpOn);
        Assert.False(filter.ToggleTcp().TcpOn);
        Assert.True(filter.ToggleTcp().UdpOn);
        Assert.True(filter.ToggleTcp().ToggleUdp().UdpOn);
        Assert.True(filter.ToggleUdp().ToggleTcp().TcpOn);
        Assert.True(filter.ToggleTcp().ToggleTcp().TcpOn);
        var bothOff = new ConnectionsFilterState(
            ConnectionsTab.Active, false, false);
        Assert.True(bothOff.Normalized.TcpOn);
        Assert.True(bothOff.Normalized.UdpOn);
        var toggled = bothOff.ToggleTcp();
        Assert.False(toggled.TcpOn);
        Assert.True(toggled.UdpOn);
    }

    [Fact]
    public void GroupsByNamePlusPathUnknownLastFirstOpen()
    {
        var rows = new List<ConnectionRowInput>
        {
            Row("tcp/1", upTotal: 100, downTotal: 900,
                upRate: 10, downRate: 90),
            Row("tcp/2", host: "5.6.7.8", display: "example.com",
                upTotal: 50, downTotal: 50, upRate: 5, downRate: 5),
            Row("tcp/3", exe: @"C:\Other\firefox.exe",
                upTotal: 10, downTotal: 10),
            Row("tcp/4", pid: 0, name: "", exe: null,
                upTotal: 99999, downTotal: 99999),
        };
        var result = ConnectionsGrouping.Group(rows, Options());
        Assert.Equal(3, result.Groups.Count);
        Assert.Equal(150, result.Groups[0].SentBytes);
        Assert.Equal(950, result.Groups[0].ReceivedBytes);
        Assert.Equal(15, result.Groups[0].UpRate);
        Assert.Equal(95, result.Groups[0].DownRate);
        Assert.True(result.Groups[^1].IsUnknown);
        Assert.True(result.Groups[0].Expanded);
        Assert.False(result.Groups[1].Expanded);
        Assert.True(result.ExpansionSeeded);
        Assert.Contains(result.Groups[0].Key, result.ExpandedKeys);
        var domain = result.Groups[0].Rows.First(r => r.Id == "tcp/2");
        Assert.Equal("tcp://example.com:443", domain.Destination);
        Assert.True(domain.ShowRemoteHost);
        Assert.Equal("5.6.7.8", domain.RemoteHost);
        Assert.Equal("30s", domain.AgeText);
        Assert.True(domain.HasTotals);
        Assert.False(result.Groups[0].TotalsComplete);
    }

    [Fact]
    public void CaseFoldsAndPathOnlyNamesItself()
    {
        var folded = ConnectionsGrouping.Group(
            new List<ConnectionRowInput>
            {
                Row("tcp/5", name: "Firefox",
                    exe: @"c:\apps\FIREFOX.EXE"),
                Row("tcp/6"),
            }, Options());
        Assert.Single(folded.Groups);
        var pathOnly = ConnectionsGrouping.Group(
            new List<ConnectionRowInput>
            {
                Row("tcp/7", name: "", exe: @"C:\Apps\Telegram.exe"),
            }, Options());
        Assert.Equal("Telegram", pathOnly.Groups[0].ProcessName);
        Assert.False(pathOnly.Groups[0].IsUnknown);
        var pathUnknown = ConnectionsGrouping.Group(
            new List<ConnectionRowInput>
            {
                Row("tcp/8", name: "", exe: "unknown"),
            }, Options());
        Assert.False(pathUnknown.Groups[0].IsUnknown);
    }

    [Fact]
    public void TunAggregateOncePerProcessNoTotals()
    {
        var rows = new List<ConnectionRowInput>
        {
            Row("tun/1", upRate: 1000, downRate: 2000,
                source: ConnectionTotalsSource.ProcessIoAggregate),
            Row("tun/2", host: "9.9.9.9", upRate: 1000,
                downRate: 2000,
                source: ConnectionTotalsSource.ProcessIoAggregate),
            Row("tun/3", pid: 200, upRate: 300, downRate: 400,
                source: ConnectionTotalsSource.ProcessIoAggregate),
        };
        var result = ConnectionsGrouping.Group(rows, Options());
        var group = result.Groups[0];
        Assert.Equal(1300, group.UpRate);
        Assert.Equal(2400, group.DownRate);
        Assert.Equal(ConnectionTotalsSource.None, group.TotalsSource);
        Assert.Equal(0, group.SentBytes);
        Assert.True(group.HasUncountedRows);
        Assert.False(group.TotalsComplete);
        Assert.All(group.Rows, r => Assert.False(r.HasTotals));
        Assert.All(group.Rows, r => Assert.Null(r.UpTotal));
        Assert.Equal(ConnectionRateSource.ProcessIoAggregate,
            group.RateSource);
    }

    [Fact]
    public void SameProcessTapPlusTableNeverDoubleCounts()
    {
        var result = ConnectionsGrouping.Group(
            new List<ConnectionRowInput>
            {
                Row("tcp/9", upRate: 10, downRate: 20,
                    upTotal: 100, downTotal: 200),
                Row("tun/4", upRate: 1000, downRate: 2000,
                    source:
                        ConnectionTotalsSource.ProcessIoAggregate),
            }, Options());
        var group = result.Groups[0];
        Assert.Equal(10, group.UpRate);
        Assert.Equal(20, group.DownRate);
        Assert.Equal(100, group.SentBytes);
        Assert.True(group.HasUncountedRows);
        Assert.False(group.TotalsComplete);
        Assert.Equal(ConnectionRateSource.TapPerConnection,
            group.RateSource);
    }

    [Fact]
    public void DifferentProcessesDifferentRoadsMixed()
    {
        var result = ConnectionsGrouping.Group(
            new List<ConnectionRowInput>
            {
                Row("tcp/10", pid: 100, upRate: 10, downRate: 20),
                Row("tun/5", pid: 200, upRate: 300, downRate: 400,
                    source:
                        ConnectionTotalsSource.ProcessIoAggregate),
            }, Options());
        Assert.Equal(310, result.Groups[0].UpRate);
        Assert.Equal(ConnectionRateSource.Mixed,
            result.Groups[0].RateSource);
    }

    [Fact]
    public void ProtocolChipsNarrowRowsAndChipCounts()
    {
        var filter = ConnectionsFilterState.Default;
        var rows = new List<ConnectionRowInput>
        {
            Row("tcp/11"),
            Row("udp/1", network: "udp", port: 53),
            Row("tcp/12", closed: true),
            Row("udp/2", network: "udp", port: 53, closed: true),
        };
        var all = ConnectionsGrouping.Group(rows, Options());
        Assert.Equal(2, all.ActiveChipCount);
        Assert.Equal(2, all.ClosedChipCount);
        Assert.Equal(2, all.Groups[0].ActiveCount);
        Assert.Equal(2, all.Groups[0].ClosedCount);
        Assert.Equal(2, all.Groups[0].ShownCount);
        var tcpOnly = ConnectionsGrouping.Group(rows,
            Options(filter.ToggleUdp()));
        Assert.Equal(1, tcpOnly.ActiveChipCount);
        Assert.Equal(1, tcpOnly.ClosedChipCount);
        Assert.Equal(1, tcpOnly.Groups[0].ShownCount);
        Assert.Equal(2, tcpOnly.Groups[0].ActiveCount);
        var closedTab = ConnectionsGrouping.Group(rows,
            Options(filter.SelectTab(ConnectionsTab.Closed)));
        Assert.Equal(2, closedTab.Groups[0].ShownCount);
        Assert.All(closedTab.Groups[0].Rows,
            r => Assert.True(r.Closed && r.UpRate == 0));
        var noMatch = ConnectionsGrouping.Group(
            new List<ConnectionRowInput>
                { Row("udp/3", network: "udp") },
            Options(filter.ToggleUdp()));
        Assert.Empty(noMatch.Groups);
        Assert.True(noMatch.HasAnyConnections);
        Assert.False(noMatch.HasShownConnections);
    }

    [Fact]
    public void DuplicateInstanceCountedOnceTapWins()
    {
        var result = ConnectionsGrouping.Group(
            new List<ConnectionRowInput>
            {
                Row("tcp/13", upTotal: 500, downTotal: 500,
                    source:
                        ConnectionTotalsSource.ProcessIoAggregate),
                Row("tcp/13", upTotal: 70, downTotal: 80),
            }, Options());
        Assert.Equal(1, result.Groups[0].ShownCount);
        Assert.Equal(70, result.Groups[0].SentBytes);
    }

    [Fact]
    public void ReusedIdKeepsBothInstancesAndFoldsEachOnce()
    {
        var result = ConnectionsGrouping.Group(
            new List<ConnectionRowInput>
            {
                Row("udp/100/8.8.8.8:53", network: "udp", port: 53,
                    closed: true, upTotal: 10, downTotal: 20,
                    ageSeconds: 600),
                Row("udp/100/8.8.8.8:53", network: "udp", port: 53,
                    upTotal: 1, downTotal: 2, ageSeconds: 5),
            }, Options());
        Assert.Equal(1, result.Groups[0].ShownCount);
        Assert.Equal(1, result.Groups[0].ActiveCount);
        Assert.Equal(1, result.Groups[0].ClosedCount);
        var totals = new ConnectionsSessionTotals();
        totals.FoldClosed(Row("udp/100/8.8.8.8:53",
            network: "udp", closed: true, upTotal: 10,
            downTotal: 20, ageSeconds: 600));
        totals.FoldClosed(Row("udp/100/8.8.8.8:53",
            network: "udp", closed: true, upTotal: 1,
            downTotal: 2, ageSeconds: 5));
        totals.FoldClosed(Row("udp/100/8.8.8.8:53",
            network: "udp", closed: true, upTotal: 1,
            downTotal: 2, ageSeconds: 5));
        Assert.Equal(2, totals.FoldedCount);
        var key = Row("x").GroupKey;
        Assert.Equal(11, totals
            .Snapshot(Array.Empty<ConnectionRowInput>())[key]
            .SentBytes);
    }

    [Fact]
    public void SessionTotalsFoldOnceLiveOnTopClearResets()
    {
        var totals = new ConnectionsSessionTotals();
        var closedTap = Row("tcp/14", closed: true,
            upTotal: 1000, downTotal: 2000);
        totals.FoldClosed(closedTap);
        totals.FoldClosed(closedTap);
        totals.FoldClosed(Row("tcp/15", upTotal: 5, downTotal: 5));
        Assert.Equal(1, totals.FoldedCount);
        var live = Row("tcp/16", upTotal: 10, downTotal: 20);
        var snapshot = totals.Snapshot(new[] { live, closedTap });
        var key = live.GroupKey;
        Assert.Equal(1010, snapshot[key].SentBytes);
        Assert.Equal(2020, snapshot[key].ReceivedBytes);
        Assert.True(snapshot[key].HasTapRows);
        Assert.False(snapshot[key].HasUncountedRows);
        var result = ConnectionsGrouping.Group(
            new List<ConnectionRowInput> { live },
            Options(session: snapshot));
        Assert.Equal(1010, result.Groups[0].SentBytes);
        Assert.True(result.Groups[0].TotalsComplete);
        totals.FoldClosed(Row("tun/6", closed: true,
            source: ConnectionTotalsSource.ProcessIoAggregate));
        var partial = totals.Snapshot(
            Array.Empty<ConnectionRowInput>());
        Assert.True(partial[key].HasUncountedRows);
        Assert.Equal(1000, partial[key].SentBytes);
        totals.Clear();
        Assert.Equal(0, totals.FoldedCount);
        Assert.Equal(10, totals.Snapshot(new[] { live })[key]
            .SentBytes);
    }

    [Fact]
    public void StaleOrMissingSessionTotalIsIncompleteFloor()
    {
        var key = Row("x").GroupKey;
        var staleSession = new Dictionary<string,
            ConnectionSessionTotal>
        {
            [key] = new(key, 5, 5, true, false),
        };
        var stale = ConnectionsGrouping.Group(
            new List<ConnectionRowInput>
            {
                Row("tcp/17", upTotal: 100, downTotal: 200),
            }, Options(session: staleSession));
        Assert.Equal(100, stale.Groups[0].SentBytes);
        Assert.False(stale.Groups[0].TotalsComplete);
        var missing = ConnectionsGrouping.Group(
            new List<ConnectionRowInput>
            {
                Row("tcp/18", upTotal: 7, downTotal: 8),
            }, Options(session: new Dictionary<string,
                ConnectionSessionTotal>()));
        Assert.Equal(7, missing.Groups[0].SentBytes);
        Assert.False(missing.Groups[0].TotalsComplete);
    }

    [Fact]
    public void CapsGroupsRowsAndExpandedBudget()
    {
        var many = new List<ConnectionRowInput>();
        for (var app = 0; app < 35; app++)
            many.Add(Row($"tcp/a{app}", name: $"app{app}",
                exe: $@"C:\Apps\app{app}.exe",
                upTotal: 10000 - app));
        var capped = ConnectionsGrouping.Group(many, Options());
        Assert.Equal(30, capped.Groups.Count);
        Assert.Equal(5, capped.SkippedGroupCount);
        var fat = new List<ConnectionRowInput>();
        for (var i = 0; i < 45; i++) fat.Add(Row($"tcp/f{i}"));
        var fatResult = ConnectionsGrouping.Group(fat, Options());
        Assert.Equal(30, fatResult.Groups[0].Rows.Count);
        Assert.Equal(15, fatResult.Groups[0].HiddenRowCount);
        var budget = new List<ConnectionRowInput>();
        var expanded = new HashSet<string>();
        for (var app = 0; app < 4; app++)
        {
            expanded.Add(ConnectionsGrouping.GroupKeyOf(
                $"app{app}", $@"C:\Apps\app{app}.exe"));
            for (var i = 0; i < 25; i++)
                budget.Add(Row($"tcp/b{app}-{i}", name: $"app{app}",
                    exe: $@"C:\Apps\app{app}.exe",
                    upTotal: 10000 - app));
        }
        var budgetResult = ConnectionsGrouping.Group(budget,
            Options(expanded: expanded, seeded: true));
        Assert.Equal(3, budgetResult.Groups.Count);
        Assert.Equal(1, budgetResult.SkippedGroupCount);
        var collapsed = ConnectionsGrouping.Group(budget,
            Options(seeded: true));
        Assert.Equal(4, collapsed.Groups.Count);
    }

    [Fact]
    public void RenderKeyStableAndMovesOnShownChange()
    {
        var filter = ConnectionsFilterState.Default;
        var rows = new List<ConnectionRowInput>
        {
            Row("tcp/19", upRate: 10, downRate: 20,
                upTotal: 100, downTotal: 200),
        };
        var first = ConnectionsGrouping.Group(rows, Options());
        var again = ConnectionsGrouping.Group(rows, Options());
        Assert.Equal(first.RenderKey, again.RenderKey);
        var moved = ConnectionsGrouping.Group(
            new List<ConnectionRowInput>
            {
                Row("tcp/19", upRate: 11, downRate: 20,
                    upTotal: 100, downTotal: 200),
            }, Options());
        Assert.NotEqual(first.RenderKey, moved.RenderKey);
        Assert.NotEqual(first.RenderKey, ConnectionsGrouping.Group(
            rows, Options(filter.ToggleUdp())).RenderKey);
        Assert.NotEqual(first.RenderKey, ConnectionsGrouping.Group(
            rows, Options(context: "fa|palette2")).RenderKey);
        Assert.NotEqual(first.RenderKey, ConnectionsGrouping.Group(
            rows, Options() with { Now = Now.AddMinutes(2) })
            .RenderKey);
        var emptyKey = ConnectionsGrouping.Group(
            new List<ConnectionRowInput>(), Options()).RenderKey;
        var alienKey = ConnectionsGrouping.Group(
            new List<ConnectionRowInput>
            {
                Row("icmp/1", network: "icmp"),
            }, Options()).RenderKey;
        Assert.NotEqual(emptyKey, alienKey);
    }

    [Fact]
    public void AgeBucketsAndIpv6Destination()
    {
        Assert.Equal("Just now", ConnectionsGrouping.AgeTextOf(0));
        Assert.Equal("59s", ConnectionsGrouping.AgeTextOf(59));
        Assert.Equal("1h", ConnectionsGrouping.AgeTextOf(3600));
        var v6 = ConnectionsGrouping.Group(
            new List<ConnectionRowInput>
            {
                Row("tcp/20", host: "2001:db8::1"),
            }, Options());
        Assert.Equal("tcp://[2001:db8::1]:443",
            v6.Groups[0].Rows[0].Destination);
    }

    [Fact]
    public void PagerMathNeighborDragCommitRtl()
    {
        Assert.Equal(1, ConnectionsPagerMath.NeighborFor(
            0, 2, -50, rtl: false));
        Assert.Equal(-1, ConnectionsPagerMath.NeighborFor(
            0, 2, 50, rtl: false));
        Assert.Equal(1, ConnectionsPagerMath.NeighborFor(
            0, 2, 50, rtl: true));
        Assert.Equal(0, ConnectionsPagerMath.NeighborFor(
            1, 2, -50, rtl: true));
        Assert.Equal(-1, ConnectionsPagerMath.NeighborFor(
            0, 2, 0, rtl: false));
        Assert.True(ConnectionsPagerMath.ShouldStartDrag(
            -30, 10, 10, 1));
        Assert.False(ConnectionsPagerMath.ShouldStartDrag(
            -30, 25, 10, 1));
        Assert.False(ConnectionsPagerMath.ShouldStartDrag(
            -8, 0, 10, 1));
        Assert.True(ConnectionsPagerMath.ShouldCommit(
            -101, 400, 0, 400, false));
        Assert.False(ConnectionsPagerMath.ShouldCommit(
            -50, 400, 0, 400, false));
        Assert.True(ConnectionsPagerMath.ShouldCommit(
            -50, 400, -900, 400, false));
        Assert.False(ConnectionsPagerMath.ShouldCommit(
            -50, 400, 900, 400, false));
        Assert.False(ConnectionsPagerMath.ShouldCommit(
            -300, 400, -900, 400, true));
        Assert.False(ConnectionsPagerMath.ShouldCommit(
            0, 400, 900, 400, false));
        Assert.Equal(1, ConnectionsPagerMath.IncomingSideSign(
            true, false));
        Assert.Equal(-1, ConnectionsPagerMath.IncomingSideSign(
            true, true));
        Assert.Equal(450, ConnectionsPagerMath.SettleMs);
        Assert.Equal(0.4, ConnectionsPagerMath.StandardCurveX1);
        Assert.Equal(0.2, ConnectionsPagerMath.StandardCurveX2);
    }
}
