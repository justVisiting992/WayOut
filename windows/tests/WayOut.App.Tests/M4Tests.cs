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
    public void LightCapsExact()
    {
        Assert.Equal(12L * 1024 * 1024, SpeedSize.Light.DownBytes);
        Assert.Equal(6L * 1024 * 1024, SpeedSize.Light.UpBytes);
    }

    [Fact]
    public void GaugeLogScale()
    {
        Assert.Equal(0, SpeedTestRunner.GaugeFraction(0));
        Assert.True(SpeedTestRunner.GaugeFraction(1000) > 0.99);
        Assert.True(SpeedTestRunner.GaugeFraction(10) < SpeedTestRunner.GaugeFraction(100));
    }
}
