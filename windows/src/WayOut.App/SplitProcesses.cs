// SPDX-License-Identifier: AGPL-3.0-only
// Split tunneling process picker, the Windows road of the
// Android app picker (MainActivity buildAppListView): selected
// first, then non-system before system, then the collator on
// the label; search over label and process name; tapping a
// row toggles the staged set only, the settings tick saves.
// Android lists installed apps; Windows has no package
// manager, so the founded sources are the installed-apps
// registry (DisplayName plus DisplayIcon or InstallLocation
// executable), the Start Menu shortcut catalog (the All-apps
// list Windows itself shows, resolved through the shell's own
// IShellLinkW, never a hand-parsed .lnk and never Resolve,
// which can trigger MSI repair), the Store catalog (the
// per-user AppModel repository Windows itself registers
// packaged apps in, read with each package manifest, the
// PowerToys UWP road without a PowerShell spawn or a WinRT
// projection), App Paths, and the running processes.
// Deduplication is by persisted identity, the absolute path
// when known, so same-named executables at different paths
// stay separate rows and picking one never split-routes the
// other; a bare name (no path known, or a WindowsApps path
// whose versioned folder rots on every Store update) is its
// own identity and matches every same-named process in
// Xray's rule, which the row set algebra below keeps true.
// WayOut and its cores are never listed: their
// traffic must never enter the split set, and RoutingRules
// refuses them as entries anyway. A selected process that
// is neither installed nor running stays listed from the
// staged set itself, so it can always be unpicked.
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using System.Xml;
using System.Xml.Linq;
using Microsoft.Win32;

namespace WayOut.App;

public sealed record SplitProcessEntry(
    string ProcessName,
    string Label,
    string? ExePath,
    bool System)
{
    /// <summary>Persisted identity: the absolute path when
    /// known, so a same-named executable elsewhere is never
    /// bypassed by accident. Bare name only when no path is
    /// known or under WindowsApps, whose versioned path rots
    /// on every Store update.</summary>
    public string Identity =>
        ExePath is { Length: > 0 } path
        && !path.Contains("\\WindowsApps\\",
            StringComparison.OrdinalIgnoreCase)
            ? path : ProcessName;

    public bool IsSelected(IReadOnlyCollection<string> selected) =>
        selected.Contains(Identity, StringComparer.OrdinalIgnoreCase)
        || selected.Contains(
            ProcessName, StringComparer.OrdinalIgnoreCase);
}

public static class SplitProcesses
{
    private static readonly HashSet<string> OwnProcesses =
        new(StringComparer.OrdinalIgnoreCase)
        {
            "WayOut.exe", "WayOut.Helper.exe", "aether.exe",
            "p-xray-p.exe", "xray.exe",
        };

    /// <summary>Android order: selected first, non-system
    /// before system, then label collation, process name as
    /// the stable tiebreak.</summary>
    public static List<SplitProcessEntry> Sort(
        IEnumerable<SplitProcessEntry> entries,
        IReadOnlyCollection<string> selected)
    {
        var picked = new HashSet<string>(
            selected, StringComparer.OrdinalIgnoreCase);
        bool Picked(SplitProcessEntry entry) =>
            picked.Contains(entry.Identity)
            || picked.Contains(entry.ProcessName);
        var collator = System.Globalization.CultureInfo
            .CurrentCulture.CompareInfo;
        return entries
            .OrderBy(entry => Picked(entry) ? 0 : 1)
            .ThenBy(entry => entry.System ? 1 : 0)
            .ThenBy(entry => entry.Label, Comparer<string>.Create(
                (a, b) => collator.Compare(a, b,
                    System.Globalization.CompareOptions.IgnoreCase)))
            .ThenBy(entry => entry.ProcessName,
                StringComparer.OrdinalIgnoreCase)
            .ThenBy(entry => entry.Identity,
                StringComparer.OrdinalIgnoreCase)
            .ToList();
    }

    public static List<SplitProcessEntry> Filter(
        IReadOnlyList<SplitProcessEntry> sorted, string query)
    {
        var trimmed = query.Trim();
        if (trimmed.Length == 0) return sorted.ToList();
        return sorted.Where(entry =>
            entry.Label.Contains(
                trimmed, StringComparison.OrdinalIgnoreCase) ||
            entry.ProcessName.Contains(
                trimmed, StringComparison.OrdinalIgnoreCase) ||
            (entry.ExePath?.Contains(
                trimmed, StringComparison.OrdinalIgnoreCase)
                ?? false))
            .ToList();
    }

    /// <summary>Installed plus Store plus running, merged
    /// by identity. Runs off the UI thread; every source is
    /// best-effort, a refused registry view or process
    /// module skips that entry, never the whole list.</summary>
    public static List<SplitProcessEntry> Load(
        IReadOnlyCollection<string> selected)
    {
        var all = new List<SplitProcessEntry>();
        all.AddRange(InstalledApps());
        all.AddRange(StartMenuApps());
        all.AddRange(StoreApps());
        all.AddRange(AppPaths());
        all.AddRange(RunningProcesses());
        foreach (var name in selected)
        {
            // Stale selection stays pickable-off even when the
            // app is gone, Android stale-selection road. A
            // saved path keeps its path identity and label.
            var isPath = name.Contains('\\') || name.Contains('/');
            all.Add(new SplitProcessEntry(
                isPath ? Path.GetFileName(name) : name,
                isPath ? Path.GetFileNameWithoutExtension(name)
                    : name,
                isPath ? name : null, false));
        }
        return Sort(MergeEntries(all), selected);
    }

    private static bool HasPathIdentity(SplitProcessEntry entry) =>
        entry.ExePath is { Length: > 0 } path
        && !path.Contains("\\WindowsApps\\",
            StringComparison.OrdinalIgnoreCase);

    private static bool IsStoreEntry(SplitProcessEntry entry) =>
        entry.ExePath is { Length: > 0 } path
        && path.Contains("\\WindowsApps\\",
            StringComparison.OrdinalIgnoreCase);

    private static bool IsBareEntry(SplitProcessEntry entry) =>
        string.IsNullOrEmpty(entry.ExePath);

    // Three merge kinds: a path row, a Store row (bare
    // identity, WindowsApps path kept for the icon), and a
    // bare row with no path at all. A Store app and a
    // desktop app sharing an exe name are different picks
    // and never fold into each other.
    private static string MergeKey(SplitProcessEntry entry) =>
        HasPathIdentity(entry)
            ? "path:" + entry.ExePath
            : IsStoreEntry(entry)
                ? "store:" + entry.ProcessName
                : "name:" + entry.ProcessName;

    private static string RicherLabel(
        SplitProcessEntry old, SplitProcessEntry entry)
    {
        bool Rich(SplitProcessEntry e) =>
            e.Label.Length > 0
            && !string.Equals(e.Label, e.ProcessName,
                StringComparison.OrdinalIgnoreCase)
            && !string.Equals(e.Label,
                Path.GetFileNameWithoutExtension(e.ProcessName),
                StringComparison.OrdinalIgnoreCase);
        return Rich(old) ? old.Label
            : Rich(entry) ? entry.Label : old.Label;
    }

    private static SplitProcessEntry MergePair(
        SplitProcessEntry old, SplitProcessEntry entry) =>
        old with
        {
            Label = RicherLabel(old, entry),
            ExePath = old.ExePath ?? entry.ExePath,
            System = old.System && entry.System,
        };

    /// <summary>Identity merge, pure for tests. Same path
    /// merges, same name at different paths stays separate,
    /// a bare entry merges into the single path entry of its
    /// name and stays its own row when two or more paths
    /// share the name, because a bare pick split-routes all
    /// of them and must stay visible as that choice.</summary>
    internal static List<SplitProcessEntry> MergeEntries(
        IEnumerable<SplitProcessEntry> entries)
    {
        var byKey = new Dictionary<string, SplitProcessEntry>(
            StringComparer.OrdinalIgnoreCase);
        // Two passes: path rows first, bare rows after, so a
        // bare pick folds only when exactly one path row of
        // its name exists in the whole catalog, never merely
        // the first one seen.
        foreach (var entry in entries
                     .OrderBy(e => IsBareEntry(e) ? 1 : 0))
        {
            if (OwnProcesses.Contains(entry.ProcessName)) continue;
            // DisplayIcon often names the uninstaller; picking
            // it would split-route an uninstall, never the app.
            if (entry.ProcessName.StartsWith(
                    "unins", StringComparison.OrdinalIgnoreCase)
                || entry.ProcessName.StartsWith(
                    "uninstall", StringComparison.OrdinalIgnoreCase))
                continue;
            if (!entry.ProcessName.EndsWith(
                    ".exe", StringComparison.OrdinalIgnoreCase))
                continue;
            var key = MergeKey(entry);
            if (byKey.TryGetValue(key, out var same))
            {
                byKey[key] = MergePair(same, entry);
                continue;
            }
            var bareKey = "name:" + entry.ProcessName;
            if (!IsBareEntry(entry)
                && byKey.TryGetValue(bareKey, out var bare)
                && !byKey.Values.Any(other =>
                    !IsBareEntry(other)
                    && string.Equals(other.ProcessName,
                        entry.ProcessName,
                        StringComparison.OrdinalIgnoreCase)))
            {
                // The bare row was the same app before its
                // path was known; fold it into the path row.
                byKey.Remove(bareKey);
                byKey[key] = MergePair(entry, bare) with
                {
                    ExePath = entry.ExePath,
                };
                continue;
            }
            if (IsBareEntry(entry))
            {
                var paths = byKey.Values.Where(other =>
                    !IsBareEntry(other)
                    && string.Equals(other.ProcessName,
                        entry.ProcessName,
                        StringComparison.OrdinalIgnoreCase))
                    .ToList();
                if (paths.Count == 1)
                {
                    var pathKey = MergeKey(paths[0]);
                    byKey[pathKey] = MergePair(paths[0], entry);
                    continue;
                }
            }
            byKey[key] = entry;
        }
        return byKey.Values.ToList();
    }

    /// <summary>Row toggle set algebra, pure for tests.
    /// Picking adds the row identity. Unpicking a row that
    /// stands picked only through a legacy bare name (which
    /// split-routes every same-named process) converts the
    /// bare pick into the other same-named identities, so
    /// exactly the tapped row unpicks and the rest stay
    /// picked, never a silent unpick-all. The 512 cap
    /// settings enforce bounds the conversion; past it the
    /// bare pick drops whole rather than overflowing.</summary>
    internal static void ToggleSelected(
        HashSet<string> selected, SplitProcessEntry entry,
        IReadOnlyCollection<SplitProcessEntry> all,
        int cap = 512)
    {
        var identity = entry.Identity;
        var bare = entry.ProcessName;
        var identityPicked = selected.Contains(identity);
        var barePicked = !string.Equals(identity, bare,
                StringComparison.OrdinalIgnoreCase)
            && selected.Contains(bare);
        if (!identityPicked && !barePicked)
        {
            if (selected.Count < cap) selected.Add(identity);
            return;
        }
        if (identityPicked && !barePicked)
        {
            selected.Remove(identity);
            return;
        }
        var others = all
            .Where(other => string.Equals(other.ProcessName,
                    bare, StringComparison.OrdinalIgnoreCase)
                && !string.Equals(other.Identity, identity,
                    StringComparison.OrdinalIgnoreCase))
            .Select(other => other.Identity)
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .Where(other => !selected.Contains(other))
            .ToList();
        selected.Remove(identity);
        selected.Remove(bare);
        if (selected.Count + others.Count <= cap)
            foreach (var other in others) selected.Add(other);
    }

    private static IEnumerable<SplitProcessEntry> InstalledApps()
    {
        foreach (var hive in new[]
                 { RegistryHive.LocalMachine, RegistryHive.CurrentUser })
        foreach (var view in new[]
                 { RegistryView.Registry64, RegistryView.Registry32 })
        {
            RegistryKey? uninstall = null;
            try
            {
                using var baseKey = RegistryKey.OpenBaseKey(hive, view);
                uninstall = baseKey.OpenSubKey(
                    @"Software\Microsoft\Windows\CurrentVersion\Uninstall");
            }
            catch (Exception ex) when (ex is System.Security.SecurityException
                or UnauthorizedAccessException or IOException)
            {
            }
            if (uninstall is null) continue;
            using (uninstall)
            {
                foreach (var subName in uninstall.GetSubKeyNames())
                {
                    SplitProcessEntry? entry = null;
                    try
                    {
                        using var sub = uninstall.OpenSubKey(subName);
                        if (sub is null) continue;
                        if (sub.GetValue("SystemComponent") is 1)
                            continue;
                        var label = sub.GetValue("DisplayName")
                            as string;
                        if (string.IsNullOrWhiteSpace(label))
                            continue;
                        var exe = ExeFromIcon(
                                sub.GetValue("DisplayIcon") as string)
                            ?? ExeFromInstallLocation(
                                sub.GetValue("InstallLocation")
                                    as string);
                        if (exe is null) continue;
                        entry = new SplitProcessEntry(
                            Path.GetFileName(exe), label.Trim(),
                            exe, IsSystemPath(exe));
                    }
                    catch (Exception ex) when (ex is
                        System.Security.SecurityException
                        or UnauthorizedAccessException
                        or IOException)
                    {
                    }
                    if (entry is not null) yield return entry;
                }
            }
        }
    }

    // DisplayIcon shapes: "C:\path\app.exe",0 / C:\path\app.exe,0
    // / C:\path\app.ico. Only an exe path names a process.
    internal static string? ExeFromIcon(string? displayIcon)
    {
        if (string.IsNullOrWhiteSpace(displayIcon)) return null;
        var text = displayIcon.Trim();
        string path;
        if (text.StartsWith('"'))
        {
            var close = text.IndexOf('"', 1);
            if (close < 0) return null;
            path = text[1..close];
        }
        else
        {
            var comma = text.LastIndexOf(',');
            path = comma > 0 && int.TryParse(
                    text[(comma + 1)..].Trim(), out _)
                ? text[..comma].Trim()
                : text;
        }
        return path.EndsWith(".exe", StringComparison.OrdinalIgnoreCase)
            && File.Exists(path) ? path : null;
    }

    private static string? ExeFromInstallLocation(string? location)
    {
        if (string.IsNullOrWhiteSpace(location)) return null;
        try
        {
            if (!Directory.Exists(location)) return null;
            // One level only, bounded: the main exe of an
            // install folder, never a recursive walk of a
            // game library on the settings road.
            var exes = Directory.EnumerateFiles(
                    location, "*.exe", SearchOption.TopDirectoryOnly)
                .Take(32).ToList();
            return exes.Count == 1 ? exes[0] : null;
        }
        catch (Exception ex) when (ex is IOException
            or UnauthorizedAccessException)
        {
            return null;
        }
    }

    // ---- Store catalog ---------------------------------------
    // Packaged apps list only while running was the named
    // gap. Founded road, PowerToys UWP in substance: the
    // packages registered for this user, each package
    // manifest naming its applications. Adaptations named:
    // the registry AppModel repository is the per-user
    // registration record PackageManager reads, so no
    // PowerShell spawn, no WinRT projection and no admin;
    // the manifest is parsed as plain XML with DTD refused,
    // not through the Appx COM reader; AppListEntry none
    // stays hidden, the PowerToys rule; framework and
    // resource packages name no Application and list
    // nothing. Identity stays the bare exe name, because a
    // WindowsApps path carries the package version and rots
    // on every Store update; the path rides only for the
    // icon and the same-name subtitle. A sparse package
    // outside WindowsApps keeps its path identity like any
    // desktop app. Labels that are ms-resource references
    // are never shown raw: registry display name, package
    // display name, then the package identity name stand
    // in, in that order.
    private static IEnumerable<SplitProcessEntry> StoreApps()
    {
        RegistryKey? packages = null;
        try
        {
            packages = Registry.CurrentUser.OpenSubKey(
                @"Software\Classes\Local Settings\Software" +
                @"\Microsoft\Windows\CurrentVersion\AppModel" +
                @"\Repository\Packages");
        }
        catch (Exception ex) when (ex is
            System.Security.SecurityException
            or UnauthorizedAccessException or IOException)
        {
        }
        if (packages is null) yield break;
        using (packages)
        {
            var budget = 1024;
            foreach (var subName in packages.GetSubKeyNames())
            {
                if (budget-- <= 0) yield break;
                List<SplitProcessEntry> entries;
                try
                {
                    using var sub = packages.OpenSubKey(subName);
                    var root = sub?.GetValue("PackageRootFolder")
                        as string;
                    if (string.IsNullOrWhiteSpace(root))
                        continue;
                    var display = sub?.GetValue("DisplayName")
                        as string;
                    var manifest = Path.Combine(
                        root.Trim(), "AppxManifest.xml");
                    var info = new FileInfo(manifest);
                    if (!info.Exists || info.Length == 0
                        || info.Length > 2 * 1024 * 1024)
                        continue;
                    entries = ParseStoreManifest(
                        File.ReadAllText(manifest),
                        root.Trim(), display);
                }
                catch (Exception ex) when (ex is
                    System.Security.SecurityException
                    or UnauthorizedAccessException
                    or IOException or XmlException
                    or ArgumentException)
                {
                    continue;
                }
                foreach (var entry in entries) yield return entry;
            }
        }
    }

    private static string? CleanStoreLabel(string? label)
    {
        if (string.IsNullOrWhiteSpace(label)) return null;
        var text = label.Trim();
        return text.StartsWith("ms-resource:",
                   StringComparison.OrdinalIgnoreCase)
               || text.StartsWith('@')
            ? null
            : text;
    }

    /// <summary>Manifest parse, pure for tests. Every
    /// Application with a visible app-list entry and a
    /// package-relative .exe becomes a row; traversal,
    /// rooted and hidden entries refuse.</summary>
    internal static List<SplitProcessEntry> ParseStoreManifest(
        string xml, string packageRoot, string? registryDisplay)
    {
        var entries = new List<SplitProcessEntry>();
        var settings = new XmlReaderSettings
        {
            DtdProcessing = DtdProcessing.Prohibit,
            XmlResolver = null,
            MaxCharactersInDocument = 2 * 1024 * 1024,
        };
        using var reader = XmlReader.Create(
            new StringReader(xml), settings);
        var doc = XDocument.Load(reader);
        if (doc.Root is null
            || doc.Root.Name.LocalName != "Package")
            return entries;
        string? ChildText(string parent, string child) =>
            doc.Root.Elements()
                .FirstOrDefault(e => e.Name.LocalName == parent)
                ?.Elements()
                .FirstOrDefault(e => e.Name.LocalName == child)
                ?.Value;
        var packageLabel = CleanStoreLabel(registryDisplay)
            ?? CleanStoreLabel(ChildText("Properties", "DisplayName"))
            ?? CleanStoreLabel(doc.Root.Elements()
                .FirstOrDefault(e => e.Name.LocalName == "Identity")
                ?.Attribute("Name")?.Value);
        var applications = doc.Root.Elements()
            .FirstOrDefault(e => e.Name.LocalName == "Applications");
        if (applications is null) return entries;
        foreach (var app in applications.Elements()
                     .Where(e => e.Name.LocalName == "Application"))
        {
            if (string.Equals(
                    app.Attribute("AppListEntry")?.Value, "none",
                    StringComparison.OrdinalIgnoreCase))
                continue;
            var executable = app.Attribute("Executable")?.Value
                ?.Trim();
            if (string.IsNullOrEmpty(executable)
                || !executable.EndsWith(".exe",
                    StringComparison.OrdinalIgnoreCase))
                continue;
            var segments = executable.Split('\\', '/');
            if (segments.Any(segment => segment is ".." or "")
                || Path.IsPathRooted(executable)
                || (executable.Length > 1
                    && executable[1] == ':'))
                continue;
            var full = Path.GetFullPath(Path.Combine(
                packageRoot,
                string.Join(Path.DirectorySeparatorChar,
                    segments)));
            var name = segments[^1];
            var visual = app.Elements().FirstOrDefault(
                e => e.Name.LocalName == "VisualElements");
            var label = CleanStoreLabel(
                    visual?.Attribute("DisplayName")?.Value)
                ?? packageLabel
                ?? Path.GetFileNameWithoutExtension(name);
            entries.Add(new SplitProcessEntry(
                name, label, full, false));
        }
        return entries;
    }

    // App Paths: exe name to full path, the registry road
    // Office and many installers register; covers apps whose
    // uninstall entry names no executable.
    private static IEnumerable<SplitProcessEntry> AppPaths()
    {
        foreach (var hive in new[]
                 { RegistryHive.LocalMachine, RegistryHive.CurrentUser })
        foreach (var view in new[]
                 { RegistryView.Registry64, RegistryView.Registry32 })
        {
            RegistryKey? paths = null;
            try
            {
                using var baseKey = RegistryKey.OpenBaseKey(hive, view);
                paths = baseKey.OpenSubKey(
                    @"Software\Microsoft\Windows\CurrentVersion\App Paths");
            }
            catch (Exception ex) when (ex is
                System.Security.SecurityException
                or UnauthorizedAccessException or IOException)
            {
            }
            if (paths is null) continue;
            using (paths)
            {
                foreach (var subName in paths.GetSubKeyNames())
                {
                    SplitProcessEntry? entry = null;
                    try
                    {
                        using var sub = paths.OpenSubKey(subName);
                        var raw = sub?.GetValue(null) as string;
                        if (string.IsNullOrWhiteSpace(raw)) continue;
                        var exe = Environment.ExpandEnvironmentVariables(
                            raw.Trim().Trim('"'));
                        if (!exe.EndsWith(".exe",
                                StringComparison.OrdinalIgnoreCase)
                            || !File.Exists(exe))
                            continue;
                        entry = new SplitProcessEntry(
                            Path.GetFileName(exe),
                            Path.GetFileNameWithoutExtension(exe),
                            exe, IsSystemPath(exe));
                    }
                    catch (Exception ex) when (ex is
                        System.Security.SecurityException
                        or UnauthorizedAccessException
                        or IOException)
                    {
                    }
                    if (entry is not null) yield return entry;
                }
            }
        }
    }

    private static IEnumerable<SplitProcessEntry> RunningProcesses()
    {
        Process[] processes;
        try
        {
            processes = Process.GetProcesses();
        }
        catch (Exception ex) when (ex is InvalidOperationException
            or System.ComponentModel.Win32Exception)
        {
            yield break;
        }
        foreach (var process in processes)
        {
            SplitProcessEntry? entry = null;
            try
            {
                var name = process.ProcessName + ".exe";
                string? path = null;
                string label = name;
                try
                {
                    path = process.MainModule?.FileName;
                    var info = process.MainModule?.FileVersionInfo;
                    label = FirstNonEmpty(info?.FileDescription,
                        info?.ProductName) ?? name;
                }
                catch (Exception ex) when (ex is
                    System.ComponentModel.Win32Exception
                    or InvalidOperationException
                    or NotSupportedException)
                {
                    // Elevated or system process: name alone
                    // still names it for the process rule.
                }
                entry = new SplitProcessEntry(
                    name, label, path,
                    path is not null && IsSystemPath(path));
            }
            catch (Exception ex) when (ex is
                InvalidOperationException
                or System.ComponentModel.Win32Exception)
            {
            }
            finally
            {
                process.Dispose();
            }
            if (entry is not null) yield return entry;
        }
    }

    private static string? FirstNonEmpty(
        params string?[] values) =>
        values.FirstOrDefault(
            value => !string.IsNullOrWhiteSpace(value))?.Trim();

    // ---- Start Menu shortcut catalog --------------------------
    // The All-apps road: per-user Programs first (its label
    // wins), then common Programs, recursive, bounded. The
    // Startup folder is not an app list and is skipped, hidden
    // shortcuts match All-apps by staying hidden, reparse
    // points are never followed so a junction cannot loop the
    // walk. Resolution is the shell's own IShellLinkW on one
    // dedicated STA thread (the coclass is apartment-threaded;
    // the threadpool MTA road marshals every call). GetPath
    // with SLGP_RAWPATH plus our own environment expansion is
    // read-only; Resolve is never called, because it can
    // search the network, trigger MSI repair or install on
    // demand, and write the shortcut. Advertised MSI shortcuts
    // name no exe through GetPath (an Installer icon path or
    // empty), so those fall back to MsiGetShortcutTargetW plus
    // MsiGetComponentPathW, read-only descriptor reads that
    // never install; only a local/source component whose
    // keypath is an existing .exe is accepted. Store shortcuts
    // target explorer.exe with a shell:AppsFolder argument or
    // are PIDL-only; the host-with-arguments rule drops them
    // with every other host launch (rundll32, cmd, powershell,
    // msiexec uninstallers), because picking the host would
    // split-route every app that rides it.

    private static readonly HashSet<string> HostProcesses =
        new(StringComparer.OrdinalIgnoreCase)
        {
            "explorer.exe", "rundll32.exe", "cmd.exe",
            "powershell.exe", "pwsh.exe", "wscript.exe",
            "cscript.exe", "mshta.exe", "control.exe",
            "msiexec.exe", "conhost.exe", "dllhost.exe",
            "svchost.exe", "regsvr32.exe", "java.exe",
            "javaw.exe", "python.exe", "pythonw.exe",
            "node.exe",
        };

    internal static bool IsHostWithArguments(
        string processName, string? arguments) =>
        HostProcesses.Contains(processName)
        && !string.IsNullOrWhiteSpace(arguments);

    internal static string ShortcutLabel(string shortcutPath)
    {
        var name = shortcutPath
            .Split('\\', '/')[^1];
        var dot = name.LastIndexOf('.');
        return (dot > 0 ? name[..dot] : name).Trim();
    }

    private static List<SplitProcessEntry> StartMenuApps()
    {
        var found = new List<SplitProcessEntry>();
        var thread = new Thread(() =>
        {
            try
            {
                found = StartMenuAppsSta();
            }
            catch (Exception ex) when (ex is COMException
                or IOException or UnauthorizedAccessException
                or System.Security.SecurityException)
            {
                // The catalog is one source of four; its
                // failure never empties the picker.
                found = new List<SplitProcessEntry>();
            }
        });
        thread.SetApartmentState(ApartmentState.STA);
        thread.IsBackground = true;
        thread.Start();
        // Bounded join: a wedged shell extension must not hang
        // the picker. The thread is background and read-only;
        // abandoning it loses only this source.
        return thread.Join(TimeSpan.FromSeconds(15))
            ? found
            : new List<SplitProcessEntry>();
    }

    private static List<SplitProcessEntry> StartMenuAppsSta()
    {
        var entries = new List<SplitProcessEntry>();
        var seenPaths = new HashSet<string>(
            StringComparer.OrdinalIgnoreCase);
        var budget = 1000;
        foreach (var root in new[]
                 {
                     Environment.GetFolderPath(
                         Environment.SpecialFolder.Programs),
                     Environment.GetFolderPath(
                         Environment.SpecialFolder.CommonPrograms),
                 })
        {
            if (root.Length == 0 || !Directory.Exists(root))
                continue;
            WalkShortcuts(root, depth: 0);
        }
        return entries;

        void WalkShortcuts(string folder, int depth)
        {
            if (depth > 8 || budget <= 0) return;
            IEnumerable<string> files;
            IEnumerable<string> folders;
            try
            {
                files = Directory.EnumerateFiles(folder)
                    .ToList();
                folders = Directory.EnumerateDirectories(folder)
                    .ToList();
            }
            catch (Exception ex) when (ex is IOException
                or UnauthorizedAccessException)
            {
                return;
            }
            foreach (var file in files)
            {
                if (budget-- <= 0) return;
                var entry = ShortcutEntry(file);
                if (entry is null) continue;
                if (entry.ExePath is { } path
                    && !seenPaths.Add(path))
                    continue;
                entries.Add(entry);
            }
            foreach (var sub in folders)
            {
                var name = Path.GetFileName(sub);
                if (depth == 0 && string.Equals(name, "Startup",
                        StringComparison.OrdinalIgnoreCase))
                    continue;
                try
                {
                    var attributes = File.GetAttributes(sub);
                    if (attributes.HasFlag(
                            FileAttributes.ReparsePoint)
                        || attributes.HasFlag(
                            FileAttributes.Hidden))
                        continue;
                }
                catch (Exception ex) when (ex is IOException
                    or UnauthorizedAccessException)
                {
                    continue;
                }
                WalkShortcuts(sub, depth + 1);
            }
        }
    }

    private static SplitProcessEntry? ShortcutEntry(string file)
    {
        try
        {
            if (File.GetAttributes(file).HasFlag(
                    FileAttributes.Hidden))
                return null;
        }
        catch (Exception ex) when (ex is IOException
            or UnauthorizedAccessException)
        {
            return null;
        }
        string? exe = null;
        if (file.EndsWith(".exe",
                StringComparison.OrdinalIgnoreCase))
        {
            // A bare executable dropped in Programs.
            exe = file;
        }
        else if (file.EndsWith(".lnk",
                     StringComparison.OrdinalIgnoreCase))
        {
            exe = ResolveShortcut(file);
        }
        else
        {
            // .url and friends name no process.
            return null;
        }
        if (exe is null
            || !exe.EndsWith(".exe",
                StringComparison.OrdinalIgnoreCase)
            || !File.Exists(exe))
            return null;
        var label = ShortcutLabel(file);
        if (label.Length == 0)
            label = Path.GetFileNameWithoutExtension(exe);
        return new SplitProcessEntry(
            Path.GetFileName(exe), label, exe, IsSystemPath(exe));
    }

    private static string? ResolveShortcut(string shortcutPath)
    {
        object? link = null;
        try
        {
            link = new ShellLinkCoClass();
            var persist =
                (System.Runtime.InteropServices.ComTypes
                    .IPersistFile)link;
            // STGM_READ | STGM_SHARE_DENY_NONE.
            persist.Load(shortcutPath, 0x40);
            var shellLink = (IShellLinkW)link;
            var buffer = new StringBuilder(1024);
            // SLGP_RAWPATH: unexpanded, expanded by us below.
            var hr = shellLink.GetPath(buffer, buffer.Capacity,
                IntPtr.Zero, 0x4);
            var raw = hr == 0 ? buffer.ToString() : "";
            var exe = raw.Length == 0
                ? null
                : Environment.ExpandEnvironmentVariables(
                    raw.Trim().Trim('"'));
            if (exe is null
                || !exe.EndsWith(".exe",
                    StringComparison.OrdinalIgnoreCase)
                || exe.Contains("\\Windows\\Installer\\",
                    StringComparison.OrdinalIgnoreCase)
                || !File.Exists(exe))
            {
                // Advertised shortcut road, or a stale target
                // the descriptor still names honestly.
                return AdvertisedShortcutTarget(shortcutPath);
            }
            var args = new StringBuilder(1024);
            var argsHr = shellLink.GetArguments(
                args, args.Capacity);
            if (argsHr == 0 && IsHostWithArguments(
                    Path.GetFileName(exe), args.ToString()))
                return null;
            return exe;
        }
        catch (Exception ex) when (ex is COMException
            or IOException or UnauthorizedAccessException
            or InvalidCastException)
        {
            return null;
        }
        finally
        {
            if (link is not null)
                Marshal.FinalReleaseComObject(link);
        }
    }

    // MsiGetShortcutTargetW plus MsiGetComponentPathW: reads
    // the advertised descriptor only. INSTALLSTATE_LOCAL (3)
    // and SOURCE (4) with an existing .exe keypath accept;
    // advertised-but-absent skips, never installs.
    private static string? AdvertisedShortcutTarget(
        string shortcutPath)
    {
        try
        {
            var product = new StringBuilder(39);
            var feature = new StringBuilder(39);
            var component = new StringBuilder(39);
            if (MsiGetShortcutTargetW(shortcutPath, product,
                    feature, component) != 0)
                return null;
            var path = new StringBuilder(1024);
            var length = (uint)path.Capacity;
            var state = MsiGetComponentPathW(
                product.ToString(), component.ToString(),
                path, ref length);
            if (state is not (3 or 4)) return null;
            var exe = path.ToString();
            return exe.EndsWith(".exe",
                       StringComparison.OrdinalIgnoreCase)
                   && File.Exists(exe)
                ? exe
                : null;
        }
        catch (Exception ex) when (ex is DllNotFoundException
            or EntryPointNotFoundException)
        {
            return null;
        }
    }

    [DllImport("msi.dll", CharSet = CharSet.Unicode,
        ExactSpelling = true)]
    private static extern uint MsiGetShortcutTargetW(
        string shortcutTarget, StringBuilder productCode,
        StringBuilder featureId, StringBuilder componentCode);

    [DllImport("msi.dll", CharSet = CharSet.Unicode,
        ExactSpelling = true)]
    private static extern int MsiGetComponentPathW(
        string product, string component, StringBuilder path,
        ref uint pathLength);

    // CLSID_ShellLink and IShellLinkW, Windows SDK shobjidl.
    // Vtable order is declaration order after IUnknown; the
    // unused slots are load-bearing placeholders, skipping one
    // shifts every later call into the wrong method.
    [ComImport,
     Guid("00021401-0000-0000-C000-000000000046"),
     ClassInterface(ClassInterfaceType.None)]
    private sealed class ShellLinkCoClass
    {
    }

    [ComImport,
     Guid("000214F9-0000-0000-C000-000000000046"),
     InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IShellLinkW
    {
        [PreserveSig]
        int GetPath(
            [Out, MarshalAs(UnmanagedType.LPWStr)]
            StringBuilder file, int capacity, IntPtr findData,
            uint flags);

        [PreserveSig]
        int GetIDList(out IntPtr idList);

        [PreserveSig]
        int SetIDList(IntPtr idList);

        [PreserveSig]
        int GetDescription(
            [Out, MarshalAs(UnmanagedType.LPWStr)]
            StringBuilder name, int capacity);

        [PreserveSig]
        int SetDescription(
            [MarshalAs(UnmanagedType.LPWStr)] string name);

        [PreserveSig]
        int GetWorkingDirectory(
            [Out, MarshalAs(UnmanagedType.LPWStr)]
            StringBuilder directory, int capacity);

        [PreserveSig]
        int SetWorkingDirectory(
            [MarshalAs(UnmanagedType.LPWStr)] string directory);

        [PreserveSig]
        int GetArguments(
            [Out, MarshalAs(UnmanagedType.LPWStr)]
            StringBuilder arguments, int capacity);
    }

    internal static bool IsSystemPath(string path)
    {
        var windows = Environment.GetFolderPath(
            Environment.SpecialFolder.Windows);
        return windows.Length > 0 && path.StartsWith(
            windows.TrimEnd('\\') + "\\",
            StringComparison.OrdinalIgnoreCase);
    }
}
