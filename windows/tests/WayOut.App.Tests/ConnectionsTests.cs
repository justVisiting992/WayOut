// SPDX-License-Identifier: AGPL-3.0-only
// Connections tab pure logic: Bettbox filter tabs, UDP toggle,
// history fold into closed capped. Native socket table and
// process attribution remain device proof on Windows.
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
}
