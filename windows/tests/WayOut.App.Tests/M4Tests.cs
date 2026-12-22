// SPDX-License-Identifier: AGPL-3.0-only
// M4 pure-logic tests: heartbeat envelope copied from Android
// HeroKeyView, language resolution, bilingual notes selection,
// autostart task XML, speed caps and gauge. The interface itself
// is device proof, owed at the M4 gate: Persian and English at
// 100, 125, 150 and 200 percent DPI, heartbeat approved by eye
// beside Android, tray states, LAN warning surface.
using WayOut.App;
using WayOut.Windows;
using Xunit;

namespace WayOut.App.Tests;

public class HeartbeatTests
{
    [Fact]
    public void StrongBeatPeaksNearPoint29Seconds()
    {
        // 0.11 of the 2.6s cycle is 0.286s, height 1.
        Assert.True(HeroKey.Heartbeat(0.11) > 0.99);
    }

    [Fact]
    public void SofterBeatAndLongRest()
    {
        Assert.InRange(HeroKey.Heartbeat(0.33), 0.5, 0.6);
        Assert.True(HeroKey.Heartbeat(0.8) < 0.01);
    }
}

public class LanguageTests
{
    [Theory]
    [InlineData(null, "fa-IR", "fa")]
    [InlineData(null, "fas", "fa")]
    [InlineData(null, "en-US", "en")]
    [InlineData("en", "fa-IR", "en")]
    [InlineData("fa", "en-US", "fa")]
    public void SavedChoiceWinsBothDirections(string? saved, string system, string expected) =>
        Assert.Equal(expected, L10n.ResolveLanguage(saved, system));
}

public class ReleaseNotesTests
{
    private const string Body = "## English\n- Fixed the thing\n## پارسی\n- درست شد\n";

    [Fact]
    public void SelectsOnlyAppLanguage()
    {
        Assert.Contains("Fixed", ReleaseNotes.Select(Body, persian: false));
        Assert.DoesNotContain("Fixed", ReleaseNotes.Select(Body, persian: true));
        Assert.Contains("درست", ReleaseNotes.Select(Body, persian: true));
    }

    [Fact]
    public void DashesBecomeBullets()
    {
        var blocks = ReleaseNotes.Parse(ReleaseNotes.Select(Body, false));
        Assert.Single(blocks);
        Assert.Equal("bullet", blocks[0].Kind);
    }

    [Fact]
    public void ItalicStylesAndBareAddressStaysWords()
    {
        // Release notes take the italic marks but not the
        // announcement bare-link road: a quoted address in a
        // note is words, only [label](https://...) links.
        var block = Assert.Single(ReleaseNotes.Parse(
            "Hello *star* and _under_ and https://example.com"));
        Assert.Equal(
            new[] { "text", "italic", "text", "italic", "text" },
            block.Segments.Select(s => s.Kind));
        Assert.Equal(
            "Hello star and under and https://example.com",
            block.Text);
        Assert.DoesNotContain(
            block.Segments, s => s.Kind == "link");
    }

    [Fact]
    public void HtmlInNotesStandsLiteral()
    {
        var block = Assert.Single(ReleaseNotes.Parse(
            "<b>bold</b> <a href=\"https://example.com\">site</a>"));
        var segment = Assert.Single(block.Segments);
        Assert.Equal("text", segment.Kind);
        Assert.Equal(
            "<b>bold</b> <a href=\"https://example.com\">site</a>",
            segment.Text);
    }

    [Theory]
    [InlineData("https://github.com/justVisiting992/WayOut", true)]
    [InlineData("http://github.com/x", false)]
    [InlineData("https://user@github.com/x", false)]
    [InlineData("https://localhost/x", false)]
    public void LinkGate(string url, bool expected) =>
        Assert.Equal(expected, ReleaseNotes.IsSafeLink(url));
}

public class AutostartTests
{
    [Fact]
    public void OneRoadDelayedLeastPrivilege()
    {
        var xml = Autostart.BuildTaskXml(@"C:\WayOut\WayOut.exe", connectOnStart: true);
        Assert.Contains("PT30S", xml);
        Assert.Contains("LeastPrivilege", xml);
        Assert.Contains("--connect-on-start", xml);
        Assert.DoesNotContain("HighestAvailable", xml);
    }
}

public class SpeedTests
{
    [Fact]
    public void CapsAreMiBExact()
    {
        Assert.Equal(12L * 1024 * 1024, SpeedSize.Light.DownBytes);
        Assert.Equal(6L * 1024 * 1024, SpeedSize.Light.UpBytes);
        Assert.False(SpeedSize.Light.Explicit);
        foreach (var size in SpeedSize.All.Skip(1))
        {
            Assert.True(size.Explicit);
            Assert.Equal(size.DownBytes / 2, size.UpBytes);
            Assert.Equal(0, size.DownBytes % (1024 * 1024));
        }
        Assert.Equal(500L * 1024 * 1024, SpeedSize.All[^1].DownBytes);
    }

    [Fact]
    public void GaugePiecewiseMarksExact()
    {
        Assert.Equal(0, SpeedTestRunner.GaugeFraction(0));
        Assert.Equal(1.0 / 8, SpeedTestRunner.GaugeFraction(5), 10);
        Assert.Equal(2.0 / 8, SpeedTestRunner.GaugeFraction(10), 10);
        Assert.Equal(3.0 / 8, SpeedTestRunner.GaugeFraction(50), 10);
        Assert.Equal(4.0 / 8, SpeedTestRunner.GaugeFraction(100), 10);
        Assert.Equal(5.0 / 8, SpeedTestRunner.GaugeFraction(250), 10);
        Assert.Equal(6.0 / 8, SpeedTestRunner.GaugeFraction(500), 10);
        Assert.Equal(7.0 / 8, SpeedTestRunner.GaugeFraction(750), 10);
        Assert.Equal(1, SpeedTestRunner.GaugeFraction(1000));
        Assert.Equal(1, SpeedTestRunner.GaugeFraction(4000));
    }

    [Fact]
    public void ProviderHostsRejectPrivateAndSmuggledForms()
    {
        Assert.True(SpeedTestRunner.IsValidProviderHost(
            "speedtest.example.com"));
        Assert.True(SpeedTestRunner.IsValidProviderHost(
            "speedtest.example.com:8080"));
        Assert.False(SpeedTestRunner.IsValidProviderHost("localhost"));
        Assert.False(SpeedTestRunner.IsValidProviderHost(
            "host.local"));
        Assert.False(SpeedTestRunner.IsValidProviderHost("127.0.0.1"));
        Assert.False(SpeedTestRunner.IsValidProviderHost("10.0.0.5"));
        Assert.False(SpeedTestRunner.IsValidProviderHost(
            "192.168.1.1:8080"));
        Assert.False(SpeedTestRunner.IsValidProviderHost("0x7f000001"));
        Assert.False(SpeedTestRunner.IsValidProviderHost("017700000001"));
        Assert.False(SpeedTestRunner.IsValidProviderHost(
            "user@speedtest.example.com"));
        Assert.False(SpeedTestRunner.IsValidProviderHost(
            "speedtest.example.com/path"));
        Assert.False(SpeedTestRunner.IsValidProviderHost(
            "speedtest.example.com:0"));
        Assert.False(SpeedTestRunner.IsValidProviderHost(
            "speedtest.example.com:70000"));
        Assert.True(SpeedTestRunner.IsPrivateProviderHost("::1"));
        Assert.True(SpeedTestRunner.IsPrivateProviderHost(
            "::ffff:127.0.0.1"));
        Assert.True(SpeedTestRunner.IsPrivateProviderHost(
            "64:ff9b::a00:1"));
    }
}
