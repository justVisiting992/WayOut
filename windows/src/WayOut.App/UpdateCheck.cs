// Update check against GitHub releases, same honesty as Android:
// the checker talks only to GitHub, rides the tunnel while
// connected (the controller passes the live SOCKS port), and shows
// the bilingual notes in the app language. It does not download or
// install anything itself yet: the dialogue offers the release
// page, and the README says so plainly. VerifiedUpdate in
// WayOut.Windows is the staged road for when in-app install lands;
// claiming it here before it is wired would be a false claim.
//
// Version comparison is numeric per component with prerelease
// suffixes ordering before the plain release, so v0.9.19-beta is
// older than v0.9.19 and newer than v0.9.18-beta. The newest
// release carrying a Windows asset for this architecture wins; a
// release without one is never offered as a Windows update.
using System.Net;
using System.Net.Http;
using System.Reflection;
using System.Text.Json;
using WayOut.Windows;

namespace WayOut.App;

public sealed record ReleaseInfo(
    string Version, string Body, string HtmlUrl, IReadOnlyList<string> AssetNames);

public enum UpdateVerdict { Newer, Latest, Failed }

public sealed record UpdateResult(
    UpdateVerdict Verdict, ReleaseInfo? Release, string CurrentVersion, string Detail);

public static class UpdateCheck
{
    public const string ReleasesApi =
        "https://api.github.com/repos/justVisiting992/WayOut/releases?per_page=10";
    public const string ReleasesPage =
        "https://github.com/justVisiting992/WayOut/releases";

    public static string CurrentVersion()
    {
        var assembly = Assembly.GetExecutingAssembly();
        var informational = assembly
            .GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion;
        if (!string.IsNullOrWhiteSpace(informational))
            return informational.Split('+')[0];
        return assembly.GetName().Version?.ToString(3) ?? "0.0.0";
    }

    // Negative: a older. Zero: same. Positive: a newer.
    public static int CompareVersions(string a, string b)
    {
        var (aCore, aPre) = Split(a);
        var (bCore, bPre) = Split(b);
        for (var i = 0; i < Math.Max(aCore.Length, bCore.Length); i++)
        {
            var av = i < aCore.Length ? aCore[i] : 0;
            var bv = i < bCore.Length ? bCore[i] : 0;
            if (av != bv) return av.CompareTo(bv);
        }
        if (aPre.Length == 0 && bPre.Length == 0) return 0;
        if (aPre.Length == 0) return 1;
        if (bPre.Length == 0) return -1;
        return string.Compare(aPre, bPre, StringComparison.OrdinalIgnoreCase);
    }

    private static (int[] Core, string Pre) Split(string version)
    {
        var text = version.Trim().TrimStart('v', 'V').Split('+')[0];
        var dash = text.IndexOf('-');
        var core = dash < 0 ? text : text[..dash];
        var pre = dash < 0 ? "" : text[(dash + 1)..];
        var parts = core.Split('.', StringSplitOptions.RemoveEmptyEntries)
            .Select(p => int.TryParse(p, out var n) ? n : 0)
            .ToArray();
        return (parts.Length > 0 ? parts : new[] { 0 }, pre);
    }

    public static List<ReleaseInfo> ParseReleases(string json)
    {
        var releases = new List<ReleaseInfo>();
        using var doc = JsonDocument.Parse(json);
        if (doc.RootElement.ValueKind != JsonValueKind.Array) return releases;
        foreach (var item in doc.RootElement.EnumerateArray())
        {
            if (item.TryGetProperty("draft", out var draft) &&
                draft.ValueKind == JsonValueKind.True)
                continue;
            var tag = Text(item, "tag_name");
            if (tag.Length == 0) continue;
            var assets = new List<string>();
            if (item.TryGetProperty("assets", out var assetArray) &&
                assetArray.ValueKind == JsonValueKind.Array)
            {
                foreach (var asset in assetArray.EnumerateArray())
                {
                    var name = Text(asset, "name");
                    if (name.Length > 0) assets.Add(name);
                }
            }
            releases.Add(new ReleaseInfo(
                tag, Text(item, "body"), Text(item, "html_url"), assets));
        }
        return releases;
    }

    private static string Text(JsonElement element, string property) =>
        element.TryGetProperty(property, out var value) &&
        value.ValueKind == JsonValueKind.String
            ? value.GetString() ?? "" : "";

    // Newest release that is newer than current and carries a
    // Windows asset for this arch. Pure, so tests pin it.
    public static ReleaseInfo? PickNewer(
        IReadOnlyList<ReleaseInfo> releases, string currentVersion, string arch) =>
        releases
            .Where(r => CompareVersions(r.Version, currentVersion) > 0)
            .Where(r => r.AssetNames.Any(name => VerifiedUpdate.IsOurAsset(name, arch)))
            .OrderByDescending(r => r.Version, Comparer<string>.Create(CompareVersions))
            .FirstOrDefault();

    public static async Task<UpdateResult> CheckAsync(
        int? socksPort, CancellationToken ct = default)
    {
        var current = CurrentVersion();
        try
        {
            var handler = new HttpClientHandler();
            if (socksPort is int port)
            {
                // While connected the check rides the tunnel, never
                // beside it (Android rule, same words in the UI).
                handler.Proxy = new WebProxy($"socks5://127.0.0.1:{port}");
                handler.UseProxy = true;
            }
            using var client = new HttpClient(handler)
            {
                Timeout = TimeSpan.FromSeconds(20),
            };
            client.DefaultRequestHeaders.UserAgent.ParseAdd("WayOut-Windows");
            client.DefaultRequestHeaders.Accept.ParseAdd("application/vnd.github+json");
            using var response = await client.GetAsync(ReleasesApi, ct)
                .ConfigureAwait(false);
            if (!response.IsSuccessStatusCode)
                return new UpdateResult(UpdateVerdict.Failed, null, current,
                    $"GitHub answered {(int)response.StatusCode}");
            var json = await response.Content.ReadAsStringAsync(ct)
                .ConfigureAwait(false);
            var releases = ParseReleases(json);
            string arch;
            try { arch = VerifiedUpdate.CurrentArch(); }
            catch (PlatformNotSupportedException ex)
            {
                return new UpdateResult(UpdateVerdict.Failed, null, current, ex.Message);
            }
            var newer = PickNewer(releases, current, arch);
            return newer is not null
                ? new UpdateResult(UpdateVerdict.Newer, newer, current, "")
                : new UpdateResult(UpdateVerdict.Latest, null, current, "");
        }
        catch (Exception ex) when (ex is HttpRequestException or TaskCanceledException
            or JsonException)
        {
            if (ct.IsCancellationRequested) throw;
            return new UpdateResult(UpdateVerdict.Failed, null, current, ex.Message);
        }
    }
}
