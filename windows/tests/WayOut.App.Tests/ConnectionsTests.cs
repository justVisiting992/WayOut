// SPDX-License-Identifier: AGPL-3.0-only
// Connections tab pure logic: legacy Bettbox filter tabs,
// history fold into closed capped, tap HTTP destination
// parse, tap-bytes seam, fold-once session totals, session
// clear, grouped snapshot road.
// Native socket table, tap relay and process attribution
// remain device proof on Windows.
using WayOut.App;
using Xunit;

namespace WayOut.App.Tests;

public class ConnectionsTests
{
    private static ConnectionEntry Entry(
        string id, string network = "tcp", int minute = 0,
        bool closed = false) => new(
        id, network, "203.0.113.1", 443, 42, "browser", null,
        DateTime.UtcNow.AddMinutes(minute),
        DateTime.UtcNow, closed, 0, 0);

    [Fact]
    public void FilterTabsAndUdpToggle()
    {
        var active = new List<ConnectionEntry>
            { Entry("a", minute: 1), Entry("b", "udp", 2) };
        var closed = new List<ConnectionEntry>
            { Entry("c", minute: 3, closed: true) };
        Assert.Equal(2, Connections.Filter(
            active, closed, 0, false).Count);
        Assert.Single(Connections.Filter(
            active, closed, 1, false));
        Assert.Equal(3, Connections.Filter(
            active, closed, 2, false).Count);
        var udp = Connections.Filter(active, closed, 2, true);
        Assert.Single(udp);
        Assert.Equal("b", udp[0].Id);
    }

    [Fact]
    public void FoldMovesVanishedToClosedKeepingFirstSeen()
    {
        var active = new Dictionary<string, ConnectionEntry>();
        var closed = new LinkedList<ConnectionEntry>();
        var t0 = DateTime.UtcNow;
        var first = Entry("a") with { FirstSeen = t0 };
        Connections.Fold(active, closed,
            new List<ConnectionEntry> { first }, t0);
        var (still, _) = Connections.Fold(active, closed,
            new List<ConnectionEntry>
                { Entry("a") with { FirstSeen = t0.AddMinutes(1) } },
            t0.AddMinutes(1));
        Assert.Equal(t0, still[0].FirstSeen);
        var (gone, history) = Connections.Fold(active, closed,
            new List<ConnectionEntry>(), t0.AddMinutes(2));
        Assert.Empty(gone);
        Assert.Single(history);
        Assert.True(history[0].Closed);
    }

    [Fact]
    public void HttpDestinationConnectAbsoluteAndHost()
    {
        Assert.Equal(("example.com", 443),
            Connections.HttpDestination("CONNECT",
                "example.com:443", Array.Empty<string>()));
        Assert.Equal(("example.com", 8080),
            Connections.HttpDestination("GET",
                "http://example.com:8080/path",
                Array.Empty<string>()));
        Assert.Equal(("example.com", 80),
            Connections.HttpDestination("GET", "/path",
                new[] { "GET /path HTTP/1.1",
                    "Host: example.com" }));
        Assert.Equal(("2001:db8::1", 443),
            Connections.HttpDestination("CONNECT",
                "[2001:db8::1]:443", Array.Empty<string>()));
        Assert.Equal(("", 0),
            Connections.HttpDestination("GET", "/path",
                Array.Empty<string>()));
    }

    [Fact]
    public void ClosedHistoryCapped()
    {
        var active = new Dictionary<string, ConnectionEntry>();
        var closed = new LinkedList<ConnectionEntry>();
        var many = Enumerable.Range(0, 250)
            .Select(i => Entry("id" + i)).ToList();
        Connections.Fold(active, closed, many, DateTime.UtcNow);
        Connections.Fold(active, closed,
            new List<ConnectionEntry>(), DateTime.UtcNow);
        Assert.Equal(Connections.MaxHistory, closed.Count);
    }

    [Fact]
    public void EntrySeamDefaultsAndFromEntry()
    {
        var legacy = Entry("a");
        Assert.Null(legacy.DisplayHost);
        Assert.Equal(0, legacy.UpTotal);
        Assert.Equal(ConnectionTotalsSource.None, legacy.Source);
        var tap = legacy with
        {
            DisplayHost = "example.com",
            UpTotal = 100,
            DownTotal = 200,
            Source = ConnectionTotalsSource.TapPerConnection,
        };
        var row = ConnectionRowInput.FromEntry(tap);
        Assert.Equal("example.com", row.DisplayHost);
        Assert.Equal(100, row.UpTotal);
        Assert.True(row.HasTotals);
        var table = legacy with
        {
            Source = ConnectionTotalsSource.ProcessIoAggregate,
        };
        var tableRow = ConnectionRowInput.FromEntry(table);
        Assert.Equal("203.0.113.1", tableRow.DisplayHost);
        Assert.False(tableRow.HasTotals);
    }

    [Fact]
    public void FoldFoldsVanishedIntoSessionTotalsOnce()
    {
        var active = new Dictionary<string, ConnectionEntry>();
        var closed = new LinkedList<ConnectionEntry>();
        var totals = new ConnectionsSessionTotals();
        var t0 = DateTime.UtcNow;
        var tun = Entry("tun/1") with
        {
            FirstSeen = t0,
            Source = ConnectionTotalsSource.ProcessIoAggregate,
        };
        Connections.Fold(active, closed,
            new List<ConnectionEntry> { tun }, t0, totals);
        Connections.Fold(active, closed,
            new List<ConnectionEntry>(), t0.AddMinutes(1), totals);
        Connections.Fold(active, closed,
            new List<ConnectionEntry>(), t0.AddMinutes(2), totals);
        Assert.Equal(1, totals.FoldedCount);
        var key = ConnectionRowInput.FromEntry(tun).GroupKey;
        var snapshot = totals.Snapshot(
            Array.Empty<ConnectionRowInput>());
        Assert.True(snapshot[key].HasUncountedRows);
        Assert.Equal(0, snapshot[key].SentBytes);
    }

    // Static session state: this class is the only one
    // touching it, and the finally reopens a fresh session
    // so no later fact inherits the Ended state.
    [Fact]
    public void SessionClearAndBeginIdempotent()
    {
        var live = Entry("tcp/1") with
        {
            DisplayHost = "example.com",
            UpTotal = 100,
            DownTotal = 200,
            Source = ConnectionTotalsSource.TapPerConnection,
        };
        try
        {
            Connections.EndSession();
            Connections.BeginSession();
            var before = Connections.SessionTotalsSnapshot(
                new List<ConnectionEntry> { live });
            var key = ConnectionRowInput.FromEntry(live).GroupKey;
            Assert.Equal(100, before[key].SentBytes);
            // Repeated begin inside the session keeps totals.
            Connections.BeginSession();
            Assert.Equal(100, Connections.SessionTotalsSnapshot(
                new List<ConnectionEntry> { live })[key].SentBytes);
            Connections.EndSession();
            Assert.Empty(Connections.SessionTotalsSnapshot(
                new List<ConnectionEntry> { live }));
            var grouped = Connections.GroupedSnapshot(
                new List<ConnectionEntry>(),
                new List<ConnectionEntry>(),
                ConnectionsFilterState.Default,
                new HashSet<string>(), false);
            Assert.False(grouped.HasAnyConnections);
            Assert.Empty(grouped.Groups);
        }
        finally
        {
            Connections.BeginSession();
        }
    }

    [Fact]
    public void GroupedSnapshotRowsHonestTotals()
    {
        try
        {
            Connections.EndSession();
            Connections.BeginSession();
            var tap = Entry("tcp/2") with
            {
                ProcessUpRate = 10,
                ProcessDownRate = 20,
                DisplayHost = "example.com",
                UpTotal = 100,
                DownTotal = 200,
                Source = ConnectionTotalsSource.TapPerConnection,
            };
            var tun = Entry("tun/2") with
            {
                ProcessUpRate = 1000,
                ProcessDownRate = 2000,
                Source =
                    ConnectionTotalsSource.ProcessIoAggregate,
            };
            var result = Connections.GroupedSnapshot(
                new List<ConnectionEntry> { tap, tun },
                new List<ConnectionEntry>(),
                ConnectionsFilterState.Default,
                new HashSet<string>(), false,
                exitLabel: "DE · exit", renderContext: "en|p1");
            var group = Assert.Single(result.Groups);
            Assert.Equal(100, group.SentBytes);
            Assert.Equal(200, group.ReceivedBytes);
            Assert.Equal(10, group.UpRate);
            Assert.True(group.HasUncountedRows);
            Assert.False(group.TotalsComplete);
            Assert.Equal("DE · exit", group.Rows[0].ExitLabel);
            Assert.True(group.Expanded);
        }
        finally
        {
            Connections.EndSession();
            Connections.BeginSession();
        }
    }
}
