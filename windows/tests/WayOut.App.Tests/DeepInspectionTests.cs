// SPDX-License-Identifier: AGPL-3.0-only
// Deep-inspection fixes: settings total validation, vmess ps
// country parity, corrupt backup cap.
using System.Text;
using WayOut.App;
using Xunit;

namespace WayOut.App.Tests;

public class DeepInspectionAppTests
{
    [Fact]
    public void SettingsValidateSurvivesNullsAndJunk()
    {
        var settings = new Settings
        {
            Language = "xx",
            ThemeMode = null!,
            Accent = null!,
            Mode = null!,
            TerminalShell = null!,
            GeoSource = null!,
            LastCarrier = null!,
            LanUser = new string('u', 500),
            LanPassword = "bad\0password",
            SplitProcesses = Enumerable.Repeat("bad|name", 10000)
                .ToList(),
            KnownMciNetworks = Enumerable.Repeat("key", 10000)
                .ToList(),
        };
        settings.Validate();
        Assert.Null(settings.Language);
        Assert.Equal("system", settings.ThemeMode);
        Assert.Equal("", settings.LanUser);
        Assert.Equal("", settings.LanPassword);
        Assert.Empty(settings.SplitProcesses);
        Assert.True(settings.KnownMciNetworks.Count <= 32);
    }

    [Fact]
    public void VmessCountryComesFromPsField()
    {
        var json = """{"v":"2","ps":"🇩🇪 Frankfurt","add":"example.com","port":"443","id":"11111111-2222-3333-4444-555555555555","aid":"0","net":"tcp","type":"none","host":"","path":"","tls":""}""";
        var line = "vmess://" + Convert.ToBase64String(
            Encoding.UTF8.GetBytes(json));
        Assert.Equal("🇩🇪 Frankfurt",
            ConfigLinkParser.RemarkOf(line));
        var parsed = ConfigLinkParser.TryParse(
            line, requireCountryProof: true);
        Assert.NotNull(parsed);
        Assert.Equal("DE", parsed!.CountryCode);
        Assert.Equal("DE", parsed.Candidate.ExpectedCountry);
    }

    [Fact]
    public void CorruptBackupsAreCapped()
    {
        var dir = Path.Combine(Path.GetTempPath(),
            Path.GetRandomFileName());
        Directory.CreateDirectory(dir);
        try
        {
            var path = Path.Combine(dir, "store.json");
            // Six partial loads, each backing the corrupt
            // main up: at most three copies may stand.
            for (var i = 0; i < 6; i++)
            {
                File.WriteAllText(path, "{corrupt " + i);
                var file = new DurableJsonFile(path, 1024 * 1024);
                file.EnsureLoaded<string>(
                    _ => ("value", 1), out _);
            }
            var backups = Directory.GetFiles(dir, "store.json.corrupt*");
            Assert.True(backups.Length <= 3,
                $"expected at most 3 corrupt backups, found {backups.Length}");
        }
        finally
        {
            Directory.Delete(dir, recursive: true);
        }
    }

    [Fact]
    public void OversizedCorruptFileIsNotCopied()
    {
        var dir = Path.Combine(Path.GetTempPath(),
            Path.GetRandomFileName());
        Directory.CreateDirectory(dir);
        try
        {
            var path = Path.Combine(dir, "store.json");
            File.WriteAllText(path, new string('x', 4096));
            var file = new DurableJsonFile(path, 1024);
            file.EnsureLoaded<string>(_ => ("value", 1), out _);
            Assert.Empty(Directory.GetFiles(
                dir, "store.json.corrupt*"));
        }
        finally
        {
            Directory.Delete(dir, recursive: true);
        }
    }
}
