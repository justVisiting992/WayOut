// SPDX-License-Identifier: AGPL-3.0-only
// Verified update with rollback, plan section 9. PattN extracts in
// place with no integrity check and no rollback; that road is
// rejected. ArtCraft discipline copied: format-aware, SHA-256 from
// the release verified before anything is staged, stage beside the
// install, swap, keep the previous version until the new build
// starts and proves itself or the user dismisses, then clean. A
// failed update leaves the old version running, never a
// half-extracted folder. State lives outside the install folder
// (%LOCALAPPDATA%\WayOut or portable .\data), so a swap can never
// touch config, learned memory, cache or the WARP identity.
//
// M6 swap hardening: a journal beside the install records the
// phase before each directory move, flushed, so a crash or power
// loss mid-swap is recovered by rule at next launch instead of
// leaving no install folder at all. All three directories must be
// siblings on one volume (a cross-volume move is a copy, not a
// rename, and can tear), plain paths with no UNC, traversal or
// reparse points, and none may contain another.
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text.Json;

namespace WayOut.Windows;

public enum UpdateStage
{
    Idle, Downloaded, Verified, Staged, Swapped, Proven, RolledBack, Failed,
}

public sealed record UpdateAsset(string Version, string Arch, string FileName, string Sha256);

public enum SwapPhase
{
    Prepared,
    InstallMoved,
    Swapped,
    RollingBack,
}

public sealed record SwapJournal(
    SwapPhase Phase, string InstallDir, string StagedDir,
    string PreviousDir, DateTimeOffset WrittenAtUtc);

public enum SwapRecovery
{
    None,
    FinishSwap,
    RollBack,
    AlreadySwapped,
    DiscardJournal,
    NeedsUser,
}

public static class VerifiedUpdate
{
    // One journal per install folder, never one per parent:
    // two copies side by side (an installed copy and a
    // portable copy, or two portable copies in one folder)
    // must never read, quarantine or recover each other's
    // journal. The name carries the folder leaf for the human
    // reading the parent folder and a hash of the normalized
    // full path, so same-named folders in one parent still
    // differ and a foreign journal is simply not this copy's
    // file. The swap road itself stays unwired: the checker
    // opens the release page, the installed copy updates by
    // running the new setup (Inno owns the uninstaller
    // registration a folder swap would orphan), and a
    // portable copy updates by extracting the new zip over
    // itself by hand, data folder preserved. Wiring a zip
    // swap needs a survivor updater process that outlives
    // the app, helper and cores it replaces; until that
    // exists, this journal machinery is recovery-only for a
    // swap nothing starts, and its guards are unit pinned.
    public static string JournalFileNameFor(string installDir)
    {
        var normalized = NormalizeDir(installDir);
        var leaf = Path.GetFileName(normalized);
        var safe = new string(leaf.Select(c =>
            char.IsAsciiLetterOrDigit(c) || c is '.' or '_' or '-'
                ? c : '-').ToArray());
        if (safe.Length == 0) safe = "install";
        if (safe.Length > 32) safe = safe[..32];
        var hash = Convert.ToHexString(SHA256.HashData(
            System.Text.Encoding.UTF8.GetBytes(
                normalized.ToUpperInvariant())))[..16]
            .ToLowerInvariant();
        return $"wayout-update-journal-{safe}-{hash}.json";
    }

    // The arch in the asset name is what the checker matches on.
    // Machine arch, never process arch: the x64 zip running
    // emulated on Windows 11 ARM64 must be offered the native
    // win-arm64 asset, not x64 forever.
    public static string CurrentArch() => RuntimeInformation.OSArchitecture switch
    {
        Architecture.X64 => "win-x64",
        Architecture.Arm64 => "win-arm64",
        var other => throw new PlatformNotSupportedException(
            $"No WayOut Windows build for {other}."),
    };

    // Two Windows assets per arch, one per install road: the
    // portable zip for a portable copy, the setup exe for an
    // installed copy, because Inno owns the uninstaller
    // registration a zip swap would orphan. AssetName keeps
    // naming the zip (the staged swap road's asset);
    // AssetNameFor is the selection the checker makes, and
    // it must never offer one road the other road's asset.
    public static string AssetName(string version, string arch) =>
        $"WayOut-{version}-{arch}.zip";

    public static string SetupAssetName(string version, string arch) =>
        $"WayOut-{version}-{arch}-setup.exe";

    public static string AssetNameFor(
        string version, string arch, bool portable) =>
        portable
            ? AssetName(version, arch)
            : SetupAssetName(version, arch);

    public static bool IsOurAsset(string fileName, string arch) =>
        IsOurAsset(fileName, arch, portable: true);

    public static bool IsOurAsset(
        string fileName, string arch, bool portable) =>
        fileName.StartsWith("WayOut-v", StringComparison.Ordinal)
        && fileName.EndsWith(
            portable ? $"-{arch}.zip" : $"-{arch}-setup.exe",
            StringComparison.Ordinal)
        && !fileName.Contains('/') && !fileName.Contains('\\');

    public static string Sha256Hex(string path)
    {
        using var stream = File.OpenRead(path);
        return Convert.ToHexString(SHA256.HashData(stream)).ToLowerInvariant();
    }

    // Parse the release SHA256SUMS file: "<hex>  <name>" per line.
    // Names must be plain file names; a name with a path in it is
    // not a release asset. A duplicated name with a different sum
    // is ambiguous and drops out rather than picking a winner.
    public static Dictionary<string, string> ParseSums(string text)
    {
        var sums = new Dictionary<string, string>(StringComparer.Ordinal);
        var ambiguous = new HashSet<string>(StringComparer.Ordinal);
        foreach (var raw in text.Split('\n'))
        {
            var line = raw.Trim();
            if (line.Length < 66) continue;
            var hex = line[..64];
            var name = line[64..].Trim().TrimStart('*');
            if (!hex.All(Uri.IsHexDigit) || name.Length == 0 ||
                name.Contains('/') || name.Contains('\\') ||
                name.Contains(".."))
            {
                continue;
            }
            var value = hex.ToLowerInvariant();
            if (sums.TryGetValue(name, out var existing) &&
                existing != value)
            {
                ambiguous.Add(name);
                sums.Remove(name);
            }
            else if (!ambiguous.Contains(name))
            {
                sums[name] = value;
            }
        }
        return sums;
    }

    // Decision table, pure so tests pin every leg. Verification
    // failure at any point means: old version keeps running.
    public static UpdateStage Next(UpdateStage stage, bool ok) => (stage, ok) switch
    {
        (UpdateStage.Idle, true) => UpdateStage.Downloaded,
        (UpdateStage.Downloaded, true) => UpdateStage.Verified,
        (UpdateStage.Verified, true) => UpdateStage.Staged,
        (UpdateStage.Staged, true) => UpdateStage.Swapped,
        (UpdateStage.Swapped, true) => UpdateStage.Proven,
        (UpdateStage.Swapped, false) => UpdateStage.RolledBack,
        (_, false) => UpdateStage.Failed,
        _ => stage,
    };

    // Verify before staging. Mismatch deletes the download and
    // refuses; nothing beside the install is touched. A malformed
    // expected sum refuses without deleting, since the fault is in
    // the sums file, not proven to be in the download.
    public static bool VerifyDownload(string path, string expectedSha256)
    {
        if (expectedSha256.Length != 64 ||
            !expectedSha256.All(Uri.IsHexDigit))
        {
            return false;
        }
        if (!File.Exists(path)) return false;
        var ok = string.Equals(Sha256Hex(path), expectedSha256,
            StringComparison.OrdinalIgnoreCase);
        if (!ok) File.Delete(path);
        return ok;
    }

    /// <summary>Path guards for the swap trio, pure over the path
    /// text plus existence checks by the caller. Siblings on one
    /// volume, distinct, no containment, no root, no UNC or device
    /// path, no traversal segment, no alternate data stream.</summary>
    // Production installDir is AppContext.BaseDirectory, which
    // ends with a separator; every road trims it the same way.
    public static string NormalizeDir(string dir) =>
        Path.GetFullPath(dir).TrimEnd(
            Path.DirectorySeparatorChar,
            Path.AltDirectorySeparatorChar);

    public static bool ValidateSwapPaths(
        string installDir, string stagedDir, string previousDir,
        out string refusal)
    {
        refusal = "";
        var dirs = new[]
        {
            installDir.TrimEnd(
                Path.DirectorySeparatorChar,
                Path.AltDirectorySeparatorChar),
            stagedDir.TrimEnd(
                Path.DirectorySeparatorChar,
                Path.AltDirectorySeparatorChar),
            previousDir.TrimEnd(
                Path.DirectorySeparatorChar,
                Path.AltDirectorySeparatorChar),
        };
        foreach (var dir in dirs)
        {
            if (string.IsNullOrWhiteSpace(dir) || dir.Length > 1024 ||
                dir.Any(char.IsControl) ||
                dir.IndexOfAny(['*', '?', '"', '|', '<', '>', '&', ';']) >= 0)
            {
                refusal = "swap path refused: not a plain path";
                return false;
            }
            if (OperatingSystem.IsWindows())
            {
                if (!HelperProtocol.TryNormalizeWindowsPath(dir, out _, out refusal))
                {
                    refusal = $"swap path refused: {refusal}";
                    return false;
                }
            }
            else if (!Path.IsPathFullyQualified(dir))
            {
                refusal = "swap path refused: not absolute";
                return false;
            }
            if (Path.GetPathRoot(dir) == dir)
            {
                refusal = "swap path refused: volume root";
                return false;
            }
        }
        var full = dirs.Select(d => Path.GetFullPath(d)
            .TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar))
            .ToArray();
        var comparison = OperatingSystem.IsWindows()
            ? StringComparison.OrdinalIgnoreCase
            : StringComparison.Ordinal;
        if (full.Distinct(StringComparer.OrdinalIgnoreCase).Count() != 3)
        {
            refusal = "swap paths refused: not distinct";
            return false;
        }
        // One volume: a cross-volume Directory.Move is a recursive
        // copy that can tear halfway, not a rename.
        var roots = full.Select(Path.GetPathRoot).Distinct(
            StringComparer.OrdinalIgnoreCase).Count();
        if (roots != 1)
        {
            refusal = "swap paths refused: not on one volume";
            return false;
        }
        // Siblings: same parent, so the journal beside them covers
        // all three and no move crosses a folder boundary.
        var parents = full.Select(Path.GetDirectoryName).Distinct(
            StringComparer.OrdinalIgnoreCase).Count();
        if (parents != 1)
        {
            refusal = "swap paths refused: not siblings";
            return false;
        }
        // Exact derived names only: a planted journal naming
        // any sibling folder must never aim a recursive delete
        // at it. Staged and previous are this app's own names.
        var leaf = Path.GetFileName(full[0]);
        if (!string.Equals(Path.GetFileName(full[1]),
                leaf + "-staged", comparison) ||
            !string.Equals(Path.GetFileName(full[2]),
                leaf + "-previous", comparison))
        {
            refusal = "swap paths refused: not derived names";
            return false;
        }
        foreach (var a in full)
        {
            foreach (var b in full)
            {
                if (!string.Equals(a, b, comparison) &&
                    b.StartsWith(a + Path.DirectorySeparatorChar, comparison))
                {
                    refusal = "swap paths refused: one contains another";
                    return false;
                }
            }
        }
        return true;
    }

    private static string JournalPathFor(string installDir) =>
        Path.Combine(
            Path.GetDirectoryName(NormalizeDir(installDir))!,
            JournalFileNameFor(installDir));

    private static void WriteJournal(SwapJournal journal)
    {
        var path = JournalPathFor(journal.InstallDir);
        var temp = path + ".tmp";
        var json = JsonSerializer.Serialize(journal);
        using (var stream = new FileStream(
                   temp, FileMode.Create, FileAccess.Write, FileShare.None))
        {
            using var writer = new StreamWriter(stream);
            writer.Write(json);
            writer.Flush();
            stream.Flush(flushToDisk: true);
        }
        File.Move(temp, path, overwrite: true);
    }

    public static SwapJournal? ReadJournal(string installDir)
    {
        var path = JournalPathFor(installDir);
        if (!File.Exists(path))
        {
            return null;
        }
        try
        {
            if (new FileInfo(path).Length > 64 * 1024)
            {
                return null;
            }
            var journal = JsonSerializer.Deserialize<SwapJournal>(
                File.ReadAllText(path));
            return journal is not null &&
                   ValidateSwapPaths(journal.InstallDir, journal.StagedDir,
                       journal.PreviousDir, out _) &&
                   string.Equals(
                       NormalizeDir(journal.InstallDir),
                       NormalizeDir(installDir),
                       StringComparison.OrdinalIgnoreCase)
                ? journal
                : null;
        }
        catch (Exception ex) when (ex is JsonException or IOException)
        {
            return null;
        }
    }

    private static void DeleteJournal(string installDir)
    {
        var path = JournalPathFor(installDir);
        if (File.Exists(path))
        {
            File.Delete(path);
        }
    }

    /// <summary>Recovery decision, pure: phase plus which folders
    /// exist decides the road. Anything the table cannot explain
    /// is NeedsUser, never a guessed delete.</summary>
    public static SwapRecovery DecideRecovery(
        SwapPhase phase, bool installExists, bool stagedExists,
        bool previousExists) => phase switch
    {
        // Journal written, nothing moved yet.
        SwapPhase.Prepared when installExists => SwapRecovery.DiscardJournal,
        // Crash between the install move and the phase write: the
        // folder shape still names the road.
        SwapPhase.Prepared when !installExists && stagedExists =>
            SwapRecovery.FinishSwap,
        SwapPhase.Prepared when !installExists && previousExists =>
            SwapRecovery.RollBack,
        // Install became previous; staged has not landed. Finish
        // the swap if staged is there, else put previous back.
        SwapPhase.InstallMoved when !installExists && stagedExists =>
            SwapRecovery.FinishSwap,
        SwapPhase.InstallMoved when !installExists && previousExists =>
            SwapRecovery.RollBack,
        SwapPhase.InstallMoved when installExists => SwapRecovery.AlreadySwapped,
        // Both moves done; previous kept until Proven.
        SwapPhase.Swapped when installExists => SwapRecovery.AlreadySwapped,
        SwapPhase.Swapped when !installExists && previousExists =>
            SwapRecovery.RollBack,
        // Rollback interrupted: previous must land as install.
        SwapPhase.RollingBack when previousExists =>
            SwapRecovery.RollBack,
        SwapPhase.RollingBack when installExists => SwapRecovery.DiscardJournal,
        _ => SwapRecovery.NeedsUser,
    };

    /// <summary>Run at launch before anything else: finish or undo
    /// an interrupted swap by the journal's rule. Returns the
    /// decision taken; NeedsUser touches nothing.</summary>
    public static SwapRecovery RecoverInterruptedSwap(string installDir)
    {
        var journal = ReadJournal(installDir);
        if (journal is null)
        {
            var path = JournalPathFor(installDir);
            if (!File.Exists(path)) return SwapRecovery.None;
            // Corrupt or untrusted journal: quarantine the file,
            // touch no folder, and do not repeat NeedsUser at
            // every launch forever with no road out.
            try
            {
                File.Move(path, path + ".quarantined-" +
                    DateTimeOffset.UtcNow.ToUnixTimeSeconds());
            }
            catch (IOException) { return SwapRecovery.NeedsUser; }
            return SwapRecovery.DiscardJournal;
        }
        RefuseReparse(journal.InstallDir);
        RefuseReparse(journal.StagedDir);
        RefuseReparse(journal.PreviousDir);
        var decision = DecideRecovery(
            journal.Phase,
            Directory.Exists(journal.InstallDir),
            Directory.Exists(journal.StagedDir),
            Directory.Exists(journal.PreviousDir));
        // Rolling back deletes the standing install folder;
        // one carrying portable data or the uninstaller is
        // a human ruling, never an automatic delete.
        if (decision == SwapRecovery.RollBack &&
            ContainsProtectedPayload(journal.InstallDir))
            return SwapRecovery.NeedsUser;
        switch (decision)
        {
            case SwapRecovery.DiscardJournal:
                DeleteJournal(installDir);
                break;
            case SwapRecovery.FinishSwap:
                Directory.Move(journal.StagedDir, journal.InstallDir);
                WriteJournal(journal with
                {
                    Phase = SwapPhase.Swapped,
                    WrittenAtUtc = DateTimeOffset.UtcNow,
                });
                break;
            case SwapRecovery.RollBack:
                if (Directory.Exists(journal.InstallDir))
                {
                    Directory.Delete(journal.InstallDir, recursive: true);
                }
                Directory.Move(journal.PreviousDir, journal.InstallDir);
                DeleteJournal(installDir);
                break;
            case SwapRecovery.AlreadySwapped:
                // Keep journal and previous until Proven or rollback
                // is ruled; the new build has not proven itself yet.
                break;
        }
        return decision;
    }

    // A folder carrying portable state or the Inno
    // uninstaller is never auto-deleted by any swap road:
    // data holds settings, learned memory and the saved
    // WARP identity, portable.txt marks that state road,
    // and unins000.* is the only uninstaller an installed
    // copy has. Recovery and clean are wired at launch
    // while swap initiation is not, so these guards stand
    // even if zip swap stays unwired forever.
    public static bool ContainsProtectedPayload(string dir) =>
        Directory.Exists(dir) &&
        (Directory.Exists(Path.Combine(dir, "data")) ||
         File.Exists(Path.Combine(dir, "portable.txt")) ||
         Directory.EnumerateFiles(dir, "unins*.exe").Any() ||
         Directory.EnumerateFiles(dir, "unins*.msg").Any() ||
         Directory.EnumerateFiles(dir, "unins*.dat").Any());

    private static void RefuseProtected(string dir, string road)
    {
        if (ContainsProtectedPayload(dir))
            throw new InvalidOperationException(
                $"{road} refused: {dir} carries portable data " +
                "or the uninstaller and is never auto-deleted");
    }

    private static void RefuseReparse(string dir)
    {
        if (Directory.Exists(dir) &&
            (File.GetAttributes(dir) & FileAttributes.ReparsePoint) != 0)
        {
            throw new InvalidOperationException(
                $"swap path refused: reparse point at {dir}");
        }
    }

    // Swap directories on the same volume: current becomes
    // previous, staged becomes current. Previous is kept until
    // Proven; Rollback restores it exactly. Identity and state
    // are never inside these folders. The journal phase is
    // written and flushed before each move.
    public static void Swap(string installDir, string stagedDir, string previousDir)
    {
        installDir = NormalizeDir(installDir);
        stagedDir = NormalizeDir(stagedDir);
        previousDir = NormalizeDir(previousDir);
        if (!ValidateSwapPaths(installDir, stagedDir, previousDir, out var refusal))
        {
            throw new InvalidOperationException(refusal);
        }
        if (!Directory.Exists(installDir))
        {
            throw new DirectoryNotFoundException(
                $"install folder missing: {installDir}");
        }
        if (!Directory.Exists(stagedDir) ||
            !Directory.EnumerateFileSystemEntries(stagedDir).Any())
        {
            throw new InvalidOperationException(
                "staged folder missing or empty, refusing to swap");
        }
        RefuseReparse(installDir);
        RefuseReparse(stagedDir);
        RefuseReparse(previousDir);
        RefuseProtected(installDir, "swap");
        if (Directory.Exists(previousDir))
        {
            throw new InvalidOperationException(
                "a previous folder already stands; recover or " +
                "clean it first, never delete an unproven rollback");
        }
        if (ReadJournal(installDir) is not null)
        {
            throw new InvalidOperationException(
                "an earlier swap journal is unresolved; recover it first");
        }
        var journal = new SwapJournal(
            SwapPhase.Prepared, installDir, stagedDir, previousDir,
            DateTimeOffset.UtcNow);
        WriteJournal(journal);
        Directory.Move(installDir, previousDir);
        WriteJournal(journal with
        {
            Phase = SwapPhase.InstallMoved,
            WrittenAtUtc = DateTimeOffset.UtcNow,
        });
        try
        {
            Directory.Move(stagedDir, installDir);
        }
        catch
        {
            Directory.Move(previousDir, installDir);
            DeleteJournal(installDir);
            throw;
        }
        WriteJournal(journal with
        {
            Phase = SwapPhase.Swapped,
            WrittenAtUtc = DateTimeOffset.UtcNow,
        });
    }

    public static void Rollback(string installDir, string previousDir)
    {
        installDir = NormalizeDir(installDir);
        previousDir = NormalizeDir(previousDir);
        var stagedDir = installDir + "-staged";
        if (!ValidateSwapPaths(installDir, stagedDir, previousDir,
                out var refusal))
            throw new InvalidOperationException(refusal);
        RefuseReparse(installDir);
        RefuseReparse(previousDir);
        RefuseProtected(installDir, "rollback");
        if (!Directory.Exists(previousDir))
        {
            return;
        }
        var journal = ReadJournal(installDir);
        if (journal is not null)
        {
            WriteJournal(journal with
            {
                Phase = SwapPhase.RollingBack,
                WrittenAtUtc = DateTimeOffset.UtcNow,
            });
        }
        if (Directory.Exists(installDir))
        {
            Directory.Delete(installDir, recursive: true);
        }
        Directory.Move(previousDir, installDir);
        DeleteJournal(installDir);
    }

    /// <summary>Proven road: previous and journal go together, so
    /// a leftover journal never resurrects a cleaned swap.</summary>
    public static void CleanPrevious(string installDir, string previousDir)
    {
        installDir = NormalizeDir(installDir);
        previousDir = NormalizeDir(previousDir);
        if (!ValidateSwapPaths(installDir, installDir + "-staged",
                previousDir, out var refusal))
            throw new InvalidOperationException(refusal);
        RefuseReparse(previousDir);
        RefuseProtected(previousDir, "clean previous");
        if (Directory.Exists(previousDir))
        {
            Directory.Delete(previousDir, recursive: true);
        }
        DeleteJournal(installDir);
    }
}
