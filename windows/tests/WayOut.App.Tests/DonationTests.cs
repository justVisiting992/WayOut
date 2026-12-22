// SPDX-License-Identifier: AGPL-3.0-only
// Donation card contracts, Android Donations.kt and
// DonationCardView.kt exact: no invented address stands in
// the list, only whole entries render, copy carries the
// exact address and no QR road stands in the dialogue, the
// glow runs only while About is on screen
// with motion allowed, and the gradient stops keep onPrimary
// text at contrast over the whole flow.
using WayOut.App;
using Xunit;

namespace WayOut.App.Tests;

public class DonationTests
{
    [Fact]
    public void SuppliedEntriesStandExactAndRender()
    {
        // Coin, network and address exactly as Arman supplied
        // them, Android exact, checksums verified before
        // entry: TRON Base58Check, BEP20 EIP-55, TON CRC16.
        var expected = new[]
        {
            new DonationEntry(
                "USDT", "TRC20",
                "TM1af8sE86r61wqwpuicD46EK622FWDnut"),
            new DonationEntry(
                "USDT", "BEP20",
                "0xfbd156D521455C7438BB13112dDaEF7dD172a3e2"),
            new DonationEntry(
                "TON (GRAM)", "TON",
                "UQDZaSqKVzSfV3LRy6zYwKjyaM02jKxVDFkvqFw-p4KH7Bp5"),
        };
        Assert.Equal(expected, Donations.Entries);
        Assert.Equal(expected, Donations.ValidEntries());
        foreach (var entry in expected)
        {
            Assert.Equal(entry.Address, Donations.CopyText(entry));
        }
    }

    [Fact]
    public void ValidEntriesTrimAndDropHalfWritten()
    {
        var visible = Donations.ValidEntries(new[]
        {
            new DonationEntry(" BTC ", " Bitcoin ", " bc1qExample "),
            new DonationEntry("", "Bitcoin", "bc1qOther"),
            new DonationEntry("ETH", "", "0xExample"),
            new DonationEntry("ETH", "Ethereum", "  "),
            // Whitespace inside an address is a broken entry,
            // never a row a supporter can send money to.
            new DonationEntry("ETH", "Ethereum", "0x Exam ple"),
            new DonationEntry("ETH", "Ethereum", "0xExample"),
        });
        Assert.Equal(2, visible.Count);
        Assert.Equal(
            new DonationEntry("BTC", "Bitcoin", "bc1qExample"),
            visible[0]);
        Assert.Equal(
            new DonationEntry("ETH", "Ethereum", "0xExample"),
            visible[1]);
    }

    [Fact]
    public void CopyCarriesTheExactAddress()
    {
        var entry = new DonationEntry(
            "BTC", "Bitcoin", " bc1qExampleAddress ");
        Assert.Equal("bc1qExampleAddress",
            Donations.CopyText(entry));
    }

    [Theory]
    // window, minimized, about, donation open, reduced, want
    [InlineData(true, false, true, false, false, true)]
    [InlineData(false, false, true, false, false, false)]
    [InlineData(true, true, true, false, false, false)]
    [InlineData(true, false, false, false, false, false)]
    [InlineData(true, false, true, true, false, false)]
    [InlineData(true, false, true, false, true, false)]
    public void GlowRunsOnlyWhileAboutIsOnScreen(
        bool windowVisible, bool minimized, bool aboutVisible,
        bool donationOpen, bool reducedMotion, bool want) =>
        Assert.Equal(want, Donations.ShouldAnimate(
            windowVisible, minimized, aboutVisible,
            donationOpen, reducedMotion));

    [Fact]
    public void GradientStopsMirrorAndKeepContrast()
    {
        // Obsidian dark: bright stops stand as made, near
        // black onPrimary over them.
        var dark = DonationGlow.Stops(
            (0x10, 0xE5, 0x9B), (0x38, 0xBD, 0xF8),
            (0xA7, 0x8B, 0xFA), (0x04, 0x14, 0x0D));
        Assert.Equal(((byte)0x10, (byte)0xE5, (byte)0x9B),
            dark[0]);
        Assert.Equal(dark[0], dark[4]);
        Assert.Equal(dark[1], dark[3]);
        // Daylight light: white onPrimary, stops deepen 28
        // percent toward black until white clears contrast.
        var light = DonationGlow.Stops(
            (0x05, 0x96, 0x69), (0x02, 0x84, 0xC7),
            (0x7C, 0x3A, 0xED), (0xFF, 0xFF, 0xFF));
        Assert.True(light[0].G < 0x96);
        foreach (var stop in dark)
            Assert.True(Contrast(
                stop, (0x04, 0x14, 0x0D)) >= 4.5,
                $"dark stop {stop} under contrast");
        foreach (var stop in light)
            Assert.True(Contrast(stop, (0xFF, 0xFF, 0xFF)) >= 4.5,
                $"light stop {stop} under contrast");
        Assert.Equal(0, DonationGlow.Drift(0), 9);
        Assert.Equal(1, DonationGlow.Drift(0.25), 9);
    }

    private static double Contrast(
        (byte R, byte G, byte B) a,
        (byte R, byte G, byte B) b)
    {
        var (hi, lo) = DonationGlow.Luminance(a) >
            DonationGlow.Luminance(b)
            ? (DonationGlow.Luminance(a),
                DonationGlow.Luminance(b))
            : (DonationGlow.Luminance(b),
                DonationGlow.Luminance(a));
        return (hi + 0.05) / (lo + 0.05);
    }
}
