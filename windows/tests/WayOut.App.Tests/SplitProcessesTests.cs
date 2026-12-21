// SPDX-License-Identifier: AGPL-3.0-only
using WayOut.App;
using Xunit;

namespace WayOut.App.Tests;

public class SplitProcessesTests
{
    private static SplitProcessEntry Entry(
        string name, string label, bool system = false) =>
        new(name, label, null, system);

    private static SplitProcessEntry At(
        string path, string label, bool system = false) =>
        // Manual split: the local test runner is Linux,
        // where Path.GetFileName does not split backslashes.
        new(path.Split('\\', '/')[^1], label, path, system);

    [Fact]
    public void AndroidOrderSelectedThenNonSystemThenLabel()
    {
        var sorted = SplitProcesses.Sort(new[]
        {
            Entry("zeta.exe", "Zeta"),
            Entry("sys.exe", "Alpha", system: true),
            Entry("beta.exe", "Beta"),
            Entry("picked.exe", "Picked", system: true),
        }, new[] { "picked.exe" });
        Assert.Equal(
            new[] { "picked.exe", "beta.exe", "zeta.exe", "sys.exe" },
            sorted.Select(entry => entry.ProcessName));
    }

    [Fact]
    public void SearchMatchesLabelAndProcessName()
    {
        var sorted = SplitProcesses.Sort(new[]
        {
            Entry("firefox.exe", "Firefox"),
            Entry("chrome.exe", "Google Chrome"),
        }, Array.Empty<string>());
        Assert.Single(SplitProcesses.Filter(sorted, "fire"));
        Assert.Single(SplitProcesses.Filter(sorted, "CHROME.EXE"));
        Assert.Equal(2, SplitProcesses.Filter(sorted, " ").Count);
        Assert.Empty(SplitProcesses.Filter(sorted, "opera"));
    }

    [Fact]
    public void HostWithArgumentsIsNeverAnApp()
    {
        // Store shortcut and uninstaller shapes.
        Assert.True(SplitProcesses.IsHostWithArguments(
            "explorer.exe", "shell:AppsFolder\\App_123!App"));
        Assert.True(SplitProcesses.IsHostWithArguments(
            "msiexec.exe", "/X{00000000-0000-0000-0000-000000000000}"));
        Assert.True(SplitProcesses.IsHostWithArguments(
            "rundll32.exe", "shell32.dll,Control_RunDLL"));
        // A host with no arguments, and a real app with
        // arguments, both stand.
        Assert.False(SplitProcesses.IsHostWithArguments(
            "explorer.exe", ""));
        Assert.False(SplitProcesses.IsHostWithArguments(
            "firefox.exe", "-private-window"));
        Assert.Equal("Google Chrome",
            SplitProcesses.ShortcutLabel(
                @"C:\ProgramData\Microsoft\Windows\Start Menu" +
                @"\Programs\Google Chrome.lnk"));
    }

    [Fact]
    public void DisplayIconShapesParseOnlyExe()
    {
        // None of these paths exist on the test machine, so a
        // parseable shape still reads null; the shape road is
        // proven by the ico and malformed cases never throwing.
        Assert.Null(SplitProcesses.ExeFromIcon(null));
        Assert.Null(SplitProcesses.ExeFromIcon(""));
        Assert.Null(SplitProcesses.ExeFromIcon(
            @"C:\Apps\thing.ico,0"));
        Assert.Null(SplitProcesses.ExeFromIcon("\"unterminated"));
    }

    [Fact]
    public void SameNameDifferentPathsStaySeparate()
    {
        var merged = SplitProcesses.MergeEntries(new[]
        {
            At(@"C:\Apps\One\tool.exe", "Tool One"),
            At(@"D:\Portable\tool.exe", "Tool Portable"),
            // Same path again from another source merges and
            // keeps the richer label.
            At(@"c:\apps\one\TOOL.EXE", "tool"),
            // A Store app with the same exe name is its own
            // bare-identity row, never folded into a path row.
            At(@"C:\Program Files\WindowsApps\Tool_1.0_x64__abc\tool.exe",
                "Tool Store"),
        });
        Assert.Equal(3, merged.Count);
        Assert.Contains(merged,
            e => e.Label == "Tool One"
                 && e.Identity == @"C:\Apps\One\tool.exe");
        Assert.Contains(merged,
            e => e.Label == "Tool Portable");
        Assert.Contains(merged,
            e => e.Label == "Tool Store"
                 && e.Identity == "tool.exe");
        // Search reaches the path, so same-named rows are
        // findable apart.
        var sorted = SplitProcesses.Sort(
            merged, Array.Empty<string>());
        Assert.Single(SplitProcesses.Filter(sorted, "Portable"));
    }

    [Fact]
    public void BareEntryMergesOnlyWhenUnambiguous()
    {
        var single = SplitProcesses.MergeEntries(new[]
        {
            At(@"C:\Apps\tool.exe", "tool"),
            Entry("tool.exe", "Tool Running"),
        });
        Assert.Single(single);
        Assert.Equal("Tool Running", single[0].Label);
        Assert.Equal(@"C:\Apps\tool.exe", single[0].Identity);

        var ambiguous = SplitProcesses.MergeEntries(new[]
        {
            At(@"C:\Apps\One\tool.exe", "Tool One"),
            At(@"D:\Portable\tool.exe", "Tool Portable"),
            Entry("tool.exe", "tool.exe"),
        });
        Assert.Equal(3, ambiguous.Count);
        Assert.Contains(ambiguous,
            e => e.Identity == "tool.exe" && e.ExePath is null);
    }

    [Fact]
    public void StoreManifestListsVisibleApplications()
    {
        const string xml = """
            <Package xmlns="http://schemas.microsoft.com/appx/manifest/foundation/windows10"
                     xmlns:uap="http://schemas.microsoft.com/appx/manifest/uap/windows10">
              <Identity Name="Contoso.Tool" Publisher="CN=Contoso"
                        Version="1.0.0.0" />
              <Properties>
                <DisplayName>ms-resource:AppName</DisplayName>
              </Properties>
              <Applications>
                <Application Id="App" Executable="Tool.exe"
                             EntryPoint="Windows.FullTrustApplication">
                  <uap:VisualElements DisplayName="Contoso Tool" />
                </Application>
                <Application Id="Helper" Executable="helper\Helper.exe"
                             AppListEntry="none" />
                <Application Id="Escape" Executable="..\evil.exe" />
                <Application Id="Dll" Executable="thing.dll" />
              </Applications>
            </Package>
            """;
        var entries = SplitProcesses.ParseStoreManifest(
            xml, @"C:\Program Files\WindowsApps\Contoso.Tool_1.0_x64__abc",
            registryDisplay: null);
        var entry = Assert.Single(entries);
        Assert.Equal("Tool.exe", entry.ProcessName);
        Assert.Equal("Contoso Tool", entry.Label);
        // WindowsApps identity is the bare name, update-proof.
        Assert.Equal("Tool.exe", entry.Identity);

        // Resource labels never show raw; identity name stands.
        var resourceOnly = SplitProcesses.ParseStoreManifest(
            xml.Replace("Contoso Tool", "ms-resource:ToolName"),
            @"C:\Program Files\WindowsApps\Contoso.Tool_1.0_x64__abc",
            registryDisplay: "ms-resource:RegName");
        Assert.Equal("Contoso.Tool",
            Assert.Single(resourceOnly).Label);

        // Framework shape: no Applications, no rows.
        Assert.Empty(SplitProcesses.ParseStoreManifest(
            "<Package><Identity Name=\"Framework\" /></Package>",
            @"C:\Program Files\WindowsApps\Framework_1.0_x64__abc",
            registryDisplay: null));
    }

    [Fact]
    public void ToggleConvertsBarePickInsteadOfUnpickAll()
    {
        var one = At(@"C:\Apps\One\tool.exe", "Tool One");
        var two = At(@"D:\Portable\tool.exe", "Tool Portable");
        var all = new[] { one, two };
        var selected = new HashSet<string>(
            new[] { "tool.exe" },
            StringComparer.OrdinalIgnoreCase);
        // Both rows read picked through the bare name.
        Assert.True(one.IsSelected(selected));
        Assert.True(two.IsSelected(selected));
        SplitProcesses.ToggleSelected(selected, one, all);
        // Exactly the tapped row unpicks; the other stands
        // picked by its own path identity.
        Assert.False(one.IsSelected(selected));
        Assert.True(two.IsSelected(selected));
        Assert.Equal(new[] { @"D:\Portable\tool.exe" },
            selected);
        // Toggling the standing row unpicks it plainly, and
        // toggling again picks by path identity.
        SplitProcesses.ToggleSelected(selected, two, all);
        Assert.Empty(selected);
        SplitProcesses.ToggleSelected(selected, two, all);
        Assert.Equal(new[] { @"D:\Portable\tool.exe" },
            selected);
    }
}
