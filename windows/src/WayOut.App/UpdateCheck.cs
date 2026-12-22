// SPDX-License-Identifier: AGPL-3.0-only
// Update check against GitHub releases, same honesty as Android:
// the checker talks only to GitHub, rides the tunnel while
// connected (the controller passes the live SOCKS port), and shows
// the bilingual notes in the app language. It does not download or
// install anything itself yet: the dialogue offers the release
// page, and the README says so plainly. VerifiedUpdate in
// WayOut.Windows is the staged road for when in-app install lands;
// claiming it here before it is wired would be a false claim.
// UpdateStaging below is one precondition of that road, unit
// pinned and still unwired: selection distinguishes the roads,
// a portable copy is offered the portable zip and an installed
// copy the setup exe, whose root portable.txt in the zip would
// turn an installed copy portable and orphan its
// %LOCALAPPDATA% state, so a staged zip update for a
// non-portable install must have the marker stripped before any
// swap. Nothing here downloads, extracts or swaps yet.
//
// Version comparison is numeric per component with prerelease
// suffixes ordering before the plain release, so v0.9.19-beta is
// older than v0.9.19 and newer than v0.9.18-beta. The newest
// release carrying a Windows asset for this architecture wins; a
// release without one is never offered as a Windows update.
using System.IO;
using System.Net;
using System.Net.Http;
using System.Reflection;
using System.Text.Json;
using WayOut.Windows;

namespace WayOut.App;

public sealed record ReleaseInfo(
    string Version, string Body, string HtmlUrl, IReadOnlyList<string> AssetNames)
{
    // The exact asset PickNewer selected for this copy's
    // road and arch, set only on a picked release: portable
    // zip for a portable copy, setup exe for an installed
    // copy. Null on a merely parsed release, so no surface
    // can name an update asset selection never made.
    public string? UpdateAssetName { get; init; }
}

// NewerNoAsset: a newer release exists but carries no Windows
// asset for this arch. Never rendered as "latest version";
// the dialogue still opens the release page, Android shape.
public enum UpdateVerdict { Newer, NewerNoAsset, Latest, Failed }

// Why a check failed decides both the words shown and whether
// the network-off memory is written. Only a direct-road
// transport failure writes it; tunnel, HTTP, parse, arch and
// refused-road failures never masquerade as no network. The
// memory is a record only (user order 2026-12-21): it never
// gates a launch check, the dialogue, or the auto toggle,
// because one filtered direct road must not silence every
// future check, and the tunnel road can still reach GitHub.
public enum UpdateFailure
{
    None, DirectNetwork, TunnelNetwork, Http, Parse, Arch, Refused,
}

public sealed record UpdateResult(
    UpdateVerdict Verdict, ReleaseInfo? Release, string CurrentVersion,
    string Detail, UpdateFailure Failure = UpdateFailure.None)
{
    public bool NoNetwork => Failure == UpdateFailure.DirectNetwork;
    public string MessageKey => Failure switch
    {
        UpdateFailure.DirectNetwork or UpdateFailure.TunnelNetwork =>
            "GitHub could not be reached.",
        UpdateFailure.Refused => "Connect first, then check again.",
        UpdateFailure.Arch => "No Windows build for this computer.",
        _ => "Update check failed.",
    };
}

// The one road a check may take; see UpdateCheck.RoadFor.
public enum UpdateRoad { Direct, Tunnel, Refused }

public static class UpdateCheck
{
    public const string ReleasesApi =
        "https://api.github.com/repos/justVisiting992/WayOut/releases?per_page=10";
    public const string ReleasesPage =
        "https://github.com/justVisiting992/WayOut/releases";

    // Android strips the tag's leading v once; every surface
    // then adds it back only where the chip asks for it, so no
    // vv version and no dismissed-version mismatch can appear.
    // Only a v directly before a digit is a version prefix; a
    // word that merely starts with v keeps its letter.
    public static string NormalizeVersion(string? version)
    {
        var text = (version ?? "").Trim();
        return text.Length > 1 && text[0] is 'v' or 'V' &&
               char.IsAsciiDigit(text[1])
            ? text[1..].Trim() : text;
    }

    // Automatic display policy, pure for tests: manual checks
    // always report, automatic checks stay quiet for a dismissed
    // version or an open overlay. Network-off memory is not an
    // input: it must never suppress a found update.
    public static bool ShouldShowAutomatic(
        ReleaseInfo release, string dismissedVersion,
        bool overlayOpen) =>
        !overlayOpen &&
        NormalizeVersion(release.Version) !=
            NormalizeVersion(dismissedVersion);

    // The one road a check may take for a connection state,
    // pure for tests. Direct only from a settled disconnected
    // app (Error is settled too: the engine already tore down),
    // tunnel SOCKS only while Connected, and Connecting or
    // Jammed refuses rather than leaking beside a live entry
    // or riding a tunnel that is not carrying yet.
    public static UpdateRoad RoadFor(ConnectionState state) =>
        state switch
        {
            ConnectionState.Connected => UpdateRoad.Tunnel,
            ConnectionState.Connecting or ConnectionState.Jammed =>
                UpdateRoad.Refused,
            _ => UpdateRoad.Direct,
        };

    // Bounded deadlines per road: a filtered direct road must
    // fail fast enough that the launch dialogue is not left
    // hanging, the tunnel road gets the longer bound a chained
    // exit needs. Neither ever blocks connecting; both run in
    // the background behind live traffic.
    public static TimeSpan DeadlineFor(UpdateRoad road) =>
        road == UpdateRoad.Tunnel
            ? TimeSpan.FromSeconds(20)
            : TimeSpan.FromSeconds(10);

    // Launch eligibility, pure for tests: the user's auto
    // toggle alone decides. Network-off memory rides along as
    // a named input so tests pin that it changes nothing.
    public static bool LaunchCheckDue(
        bool autoUpdateCheck, bool networkOff) => autoUpdateCheck;

    // One connected retry per session, pure for tests: a failed
    // or refused launch check arms it, a check that reached
    // GitHub (newer or latest) never does, the auto toggle must
    // still be on, and an armed or spent retry never re-arms,
    // so the retry cannot loop.
    public static bool ShouldArmConnectedRetry(
        UpdateResult launchResult, bool autoUpdateCheck,
        bool retryAlreadyArmedOrSpent) =>
        autoUpdateCheck && !retryAlreadyArmedOrSpent &&
        launchResult.Verdict == UpdateVerdict.Failed;

    // The armed retry fires only on Connected with the toggle
    // still on; every other state keeps it armed and waiting.
    public static bool ConnectedRetryDue(
        bool armed, bool autoUpdateCheck, ConnectionState state) =>
        armed && autoUpdateCheck &&
        state == ConnectionState.Connected;

    public static string CurrentVersion()
    {
        var assembly = Assembly.GetExecutingAssembly();
        var informational = assembly
            .GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion;
        if (!string.IsNullOrWhiteSpace(informational))
            return NormalizeVersion(informational.Split('+')[0]);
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
        return ComparePrerelease(aPre, bPre);
    }

    // Semver prerelease order: dot identifiers left to right,
    // numeric identifiers compare as numbers (beta.10 after
    // beta.2, never the lexical reverse) and sort before
    // alphanumeric ones, a shorter list before a longer one it
    // prefixes. The beta suffixes this project ships order
    // exactly as they read.
    private static int ComparePrerelease(string a, string b)
    {
        var aParts = a.Split('.');
        var bParts = b.Split('.');
        for (var i = 0; i < Math.Min(aParts.Length, bParts.Length); i++)
        {
            var aNum = IsNumericIdentifier(aParts[i]);
            var bNum = IsNumericIdentifier(bParts[i]);
            var order = (aNum, bNum) switch
            {
                (true, true) => CompareNumericIdentifiers(
                    aParts[i], bParts[i]),
                (true, false) => -1,
                (false, true) => 1,
                _ => string.Compare(aParts[i], bParts[i],
                    StringComparison.Ordinal),
            };
            if (order != 0) return order;
        }
        return aParts.Length.CompareTo(bParts.Length);
    }

    // Digits only, compared by trimmed length then ordinal, so
    // an identifier too large for a long still orders as a
    // number and a signed fragment never reads as numeric. The
    // installer guard in packaging/WayOut.iss mirrors this exact
    // rule, so setup and the checker can never disagree on
    // whether 0.9.18-beta is older than 0.9.18.
    private static bool IsNumericIdentifier(string part) =>
        part.Length > 0 && part.All(char.IsAsciiDigit);

    private static int CompareNumericIdentifiers(string a, string b)
    {
        var at = a.TrimStart('0');
        var bt = b.TrimStart('0');
        var order = at.Length.CompareTo(bt.Length);
        return order != 0 ? order
            : string.Compare(at, bt, StringComparison.Ordinal);
    }

    // One comparator for update and announcement targeting:
    // long components, ordinal prerelease segments, empty core
    // components read as zero, matching Android isNewer.
    private static (long[] Core, string Pre) Split(string version)
    {
        var text = NormalizeVersion(version).Split('+')[0];
        var dash = text.IndexOf('-');
        var core = dash < 0 ? text : text[..dash];
        var pre = dash < 0 ? "" : text[(dash + 1)..];
        var parts = core.Split('.')
            .Select(LeadingNumber)
            .ToArray();
        return (parts.Length > 0 ? parts : new[] { 0L }, pre);
    }

    // A core component reads its leading digits, so a stray
    // suffix on a component cannot zero the whole component.
    private static long LeadingNumber(string part)
    {
        var end = 0;
        while (end < part.Length && char.IsAsciiDigit(part[end]))
            end++;
        return end > 0 && long.TryParse(part[..end], out var n) ? n : 0L;
    }

    // The release page a dialogue may open: this repository's
    // own releases road over https, nothing else the API answer
    // claims. Anything else falls back to the releases page.
    private static string SafeReleaseUrl(string url) =>
        ReleaseNotes.IsSafeLink(url) &&
        Uri.TryCreate(url, UriKind.Absolute, out var uri) &&
        string.Equals(uri.Host, "github.com",
            StringComparison.OrdinalIgnoreCase) &&
        uri.AbsolutePath.StartsWith(
            "/justVisiting992/WayOut/releases/",
            StringComparison.OrdinalIgnoreCase)
            ? url : ReleasesPage;

    public static List<ReleaseInfo> ParseReleases(string json)
    {
        var releases = new List<ReleaseInfo>();
        using var doc = JsonDocument.Parse(json);
        // A shape that is not the releases array is a failed
        // check, never an empty list the caller would read as
        // "you have the latest version".
        if (doc.RootElement.ValueKind != JsonValueKind.Array)
            throw new JsonException(
                "GitHub releases answer is not an array.");
        var seen = 0;
        foreach (var item in doc.RootElement.EnumerateArray())
        {
            if (++seen > 10) break;
            if (item.ValueKind != JsonValueKind.Object) continue;
            if (item.TryGetProperty("draft", out var draft) &&
                draft.ValueKind == JsonValueKind.True)
                continue;
            var tag = Text(item, "tag_name");
            if (tag.Length == 0) continue;
            var assets = new List<string>();
            if (item.TryGetProperty("assets", out var assetArray) &&
                assetArray.ValueKind == JsonValueKind.Array)
            {
                var assetSeen = 0;
                foreach (var asset in assetArray.EnumerateArray())
                {
                    if (++assetSeen > 64) break;
                    if (asset.ValueKind != JsonValueKind.Object)
                        continue;
                    var name = Text(asset, "name");
                    if (name.Length > 0) assets.Add(name);
                }
            }
            // The body is capped per language at parse time, so
            // ten releases cannot hold ten unbounded bodies in
            // memory before the dialogue ever caps the one it
            // shows; the cap is the dialogue's own, so nothing
            // it could render is lost.
            releases.Add(new ReleaseInfo(
                NormalizeVersion(tag),
                ReleaseNotes.CapPerLanguage(
                    StripFormatControls(Text(item, "body"))),
                SafeReleaseUrl(Text(item, "html_url")), assets));
        }
        return releases;
    }

    // Android strips Unicode format controls except ZWNJ/ZWJ
    // before capping notes, so a bidi override in a note cannot
    // reorder displayed text or link labels.
    private static string StripFormatControls(string text) =>
        new(text.Where(c => c is '\u200C' or '\u200D' ||
            System.Globalization.CharUnicodeInfo.GetUnicodeCategory(c)
                != System.Globalization.UnicodeCategory.Format)
            .ToArray());

    private static string Text(JsonElement element, string property) =>
        element.TryGetProperty(property, out var value) &&
        value.ValueKind == JsonValueKind.String
            ? value.GetString() ?? "" : "";

    // This copy's road, read the same way Settings.StateDir
    // reads it: the portable marker beside the exe. The
    // checker passes it to PickNewer so an installed copy is
    // offered the setup asset and a portable copy the zip,
    // never one road's asset to the other.
    public static bool IsPortableInstall() =>
        File.Exists(Path.Combine(
            AppContext.BaseDirectory,
            UpdateStaging.PortableMarkerFileName));

    // Newest release that is newer than current and carries
    // the Windows asset for this arch, this exact version and
    // this copy's road: a stale asset from an older version
    // riding a newer release is not this release's update,
    // and neither is the other road's asset. A release
    // carrying only the setup exe is no update for a portable
    // copy, and one carrying only the zip is none for an
    // installed copy; both read NewerNoAsset, never a wrong
    // download. Pure, so tests pin it. The portable default
    // keeps older callers on the zip road they named.
    public static ReleaseInfo? PickNewer(
        IReadOnlyList<ReleaseInfo> releases, string currentVersion,
        string arch, bool portable = true)
    {
        var picked = releases
            .Where(r => CompareVersions(r.Version, currentVersion) > 0)
            .Where(r => r.AssetNames.Contains(
                VerifiedUpdate.AssetNameFor(
                    "v" + NormalizeVersion(r.Version), arch, portable),
                StringComparer.Ordinal))
            .OrderByDescending(r => r.Version, Comparer<string>.Create(CompareVersions))
            .FirstOrDefault();
        return picked is null
            ? null
            : picked with
            {
                UpdateAssetName = VerifiedUpdate.AssetNameFor(
                    "v" + NormalizeVersion(picked.Version),
                    arch, portable),
            };
    }

    public static ReleaseInfo? PickNewerAny(
        IReadOnlyList<ReleaseInfo> releases, string currentVersion) =>
        releases
            .Where(r => CompareVersions(r.Version, currentVersion) > 0)
            .OrderByDescending(r => r.Version,
                Comparer<string>.Create(CompareVersions))
            .FirstOrDefault();

    // Ten releases with capped bodies fit far inside this; the
    // bound exists so a hostile or broken answer cannot grow
    // memory without limit before the parser ever runs.
    private const int MaxResponseBytes = 4 * 1024 * 1024;

    private static async Task<string> ReadBoundedAsync(
        HttpContent content, CancellationToken ct)
    {
        if (content.Headers.ContentLength is long declared &&
            declared > MaxResponseBytes)
            throw new JsonException("GitHub releases answer too large.");
        await using var stream = await content
            .ReadAsStreamAsync(ct).ConfigureAwait(false);
        using var copy = new MemoryStream();
        var buffer = new byte[81920];
        int read;
        while ((read = await stream.ReadAsync(buffer, ct)
                   .ConfigureAwait(false)) > 0)
        {
            if (copy.Length + read > MaxResponseBytes)
                throw new JsonException(
                    "GitHub releases answer too large.");
            copy.Write(buffer, 0, read);
        }
        return System.Text.Encoding.UTF8.GetString(copy.ToArray());
    }

    // The caller names the road's deadline (DeadlineFor); the
    // clamp here keeps every road inside the tunnel bound even
    // if a future caller asks for more.
    public static async Task<UpdateResult> CheckAsync(
        int? socksPort, TimeSpan deadline,
        CancellationToken ct = default)
    {
        var current = CurrentVersion();
        if (socksPort is int wanted && wanted is < 1 or > 65535)
            return new UpdateResult(UpdateVerdict.Failed, null, current,
                "No tunnel running for the update",
                UpdateFailure.Refused);
        try
        {
            // Direct rides the pooled handler (no redirects:
            // the API road is fixed, a redirect is a broken or
            // hostile answer). While connected the check rides
            // the tunnel per-call, never beside it and never
            // pooled across exits (Android rule, same words in
            // the UI). The road deadline is the token bound now,
            // headers on the request, never the shared client.
            using var deadlineSource = CancellationTokenSource
                .CreateLinkedTokenSource(ct);
            deadlineSource.CancelAfter(
                deadline > TimeSpan.FromSeconds(20)
                    ? TimeSpan.FromSeconds(20) : deadline);
            using var socksClient = socksPort is int port
                ? new HttpClient(new HttpClientHandler
                {
                    Proxy = new WebProxy(
                        $"socks5://127.0.0.1:{port}"),
                    UseProxy = true,
                    AllowAutoRedirect = false,
                    AutomaticDecompression =
                        DecompressionMethods.GZip |
                        DecompressionMethods.Deflate,
                }) { Timeout = Timeout.InfiniteTimeSpan }
                : null;
            var client = socksClient ?? PooledHttp.Direct;
            using var request = new HttpRequestMessage(
                HttpMethod.Get, ReleasesApi);
            request.Headers.UserAgent.ParseAdd("WayOut-Windows");
            request.Headers.Accept.ParseAdd(
                "application/vnd.github+json");
            using var response = await client.SendAsync(
                    request, HttpCompletionOption.ResponseHeadersRead,
                    deadlineSource.Token)
                .ConfigureAwait(false);
            if (!response.IsSuccessStatusCode)
                return new UpdateResult(UpdateVerdict.Failed, null, current,
                    $"GitHub answered {(int)response.StatusCode}",
                    UpdateFailure.Http);
            var json = await ReadBoundedAsync(response.Content, deadlineSource.Token)
                .ConfigureAwait(false);
            var releases = ParseReleases(json);
            string arch;
            try { arch = VerifiedUpdate.CurrentArch(); }
            catch (PlatformNotSupportedException ex)
            {
                return new UpdateResult(UpdateVerdict.Failed, null, current,
                    ex.Message, UpdateFailure.Arch);
            }
            var portable = IsPortableInstall();
            var newer = PickNewer(releases, current, arch, portable);
            if (newer is not null)
                return new UpdateResult(
                    UpdateVerdict.Newer, newer, current, "");
            var anyNewer = PickNewerAny(releases, current);
            return anyNewer is not null
                ? new UpdateResult(UpdateVerdict.NewerNoAsset,
                    anyNewer, current,
                    "newer release has no Windows " +
                    (portable ? "portable zip" : "setup") +
                    " asset for " + arch)
                : new UpdateResult(UpdateVerdict.Latest, null,
                    current, "no newer release");
        }
        catch (JsonException ex)
        {
            return new UpdateResult(UpdateVerdict.Failed, null, current,
                ex.Message, UpdateFailure.Parse);
        }
        catch (Exception ex) when (ex is HttpRequestException
            or OperationCanceledException or IOException)
        {
            if (ct.IsCancellationRequested) throw;
            return new UpdateResult(UpdateVerdict.Failed, null, current,
                ex.Message, socksPort is null
                    ? UpdateFailure.DirectNetwork
                    : UpdateFailure.TunnelNetwork);
        }
    }
}

// Staging precondition for the future in-app swap road, still
// unwired: the dialogue opens the release page and nothing calls
// this yet. It exists now, unit pinned, so the swap road cannot
// ship later and silently forget it. The update asset is the
// portable zip (VerifiedUpdate.AssetName), and verify-exe.py
// requires exactly one marker, portable.txt at the zip root,
// which Settings.StateDir reads beside the exe. Extracted whole
// over an installed copy, that marker would switch state from
// %LOCALAPPDATA%\WayOut to .\data and orphan settings, learned
// memory, cache and the saved WARP identity. The installer road
// already strips it three ways (package script staging, the
// .iss Excludes, InstallDelete); this is the same strip for the
// staged-update road. A portable current install keeps the
// marker, because its state already lives beside the exe;
// carrying that data folder across a swap is a separate
// precondition the swap wiring still owes, named here so the
// strip is never mistaken for the whole portable road.
public static class UpdateStaging
{
    public const string PortableMarkerFileName = "portable.txt";

    // Remove the root marker from an extracted update staged
    // beside a non-portable install. Returns true when a marker
    // was removed, false when there was nothing to strip (a
    // portable current install, or a staged tree already clean).
    // Fail closed: a missing staged folder, a reparse-point
    // staged folder, or a directory wearing the marker name all
    // throw, because a swap must never proceed on a staged tree
    // whose state road is ambiguous. Only the root marker is
    // touched; nothing else in the staged tree is read or moved.
    public static bool StripPortableMarker(
        string stagedDir, bool currentIsPortable)
    {
        if (string.IsNullOrWhiteSpace(stagedDir))
            throw new ArgumentException(
                "staged update folder is empty", nameof(stagedDir));
        if (!Directory.Exists(stagedDir))
            throw new DirectoryNotFoundException(
                $"staged update folder missing: {stagedDir}");
        if ((File.GetAttributes(stagedDir) &
                FileAttributes.ReparsePoint) != 0)
            throw new InvalidOperationException(
                $"staged update folder refused: reparse point at {stagedDir}");
        if (currentIsPortable)
            return false;
        var marker = Path.Combine(stagedDir, PortableMarkerFileName);
        if (Directory.Exists(marker))
            throw new IOException(
                $"staged update refused: {PortableMarkerFileName} " +
                "is a folder, not the portable marker file");
        if (!File.Exists(marker))
            return false;
        // A read-only marker (zip extraction can preserve the
        // attribute) must not block the strip and then ride the
        // swap in. Clearing attributes on the marker file only;
        // a reparse marker deletes as the link itself.
        File.SetAttributes(marker, FileAttributes.Normal);
        File.Delete(marker);
        return !File.Exists(marker);
    }
}
