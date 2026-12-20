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
using System.Runtime.InteropServices;
using System.Security.Cryptography;

namespace WayOut.Windows;

public enum UpdateStage
{
    Idle, Downloaded, Verified, Staged, Swapped, Proven, RolledBack, Failed,
}

public sealed record UpdateAsset(string Version, string Arch, string FileName, string Sha256);

public static class VerifiedUpdate
{
    // The arch in the asset name is what the checker matches on.
    // A foreign-arch exe is never offered (plan section 8).
    public static string CurrentArch() => RuntimeInformation.ProcessArchitecture switch
    {
        Architecture.X64 => "win-x64",
        Architecture.Arm64 => "win-arm64",
        var other => throw new PlatformNotSupportedException(
            $"No WayOut Windows build for {other}."),
    };

    public static string AssetName(string version, string arch) =>
        $"WayOut-{version}-{arch}.zip";

    public static bool IsOurAsset(string fileName, string arch) =>
        fileName.StartsWith("WayOut-v", StringComparison.Ordinal)
        && fileName.EndsWith($"-{arch}.zip", StringComparison.Ordinal);

    public static string Sha256Hex(string path)
    {
        using var stream = File.OpenRead(path);
        return Convert.ToHexString(SHA256.HashData(stream)).ToLowerInvariant();
    }

    // Parse the release SHA256SUMS file: "<hex>  <name>" per line.
    public static Dictionary<string, string> ParseSums(string text)
    {
        var sums = new Dictionary<string, string>(StringComparer.Ordinal);
        foreach (var raw in text.Split('\n'))
        {
            var line = raw.Trim();
            if (line.Length < 66) continue;
            var hex = line[..64];
            var name = line[64..].Trim().TrimStart('*');
            if (hex.All(Uri.IsHexDigit) && name.Length > 0)
                sums[name] = hex.ToLowerInvariant();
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
    // refuses; nothing beside the install is touched.
    public static bool VerifyDownload(string path, string expectedSha256)
    {
        if (!File.Exists(path)) return false;
        var ok = string.Equals(Sha256Hex(path), expectedSha256,
            StringComparison.OrdinalIgnoreCase);
        if (!ok) File.Delete(path);
        return ok;
    }

    // Swap directories on the same volume: current becomes
    // previous, staged becomes current. Previous is kept until
    // Proven; Rollback restores it exactly. Identity and state
    // are never inside these folders.
    public static void Swap(string installDir, string stagedDir, string previousDir)
    {
        if (Directory.Exists(previousDir)) Directory.Delete(previousDir, recursive: true);
        Directory.Move(installDir, previousDir);
        try { Directory.Move(stagedDir, installDir); }
        catch
        {
            Directory.Move(previousDir, installDir);
            throw;
        }
    }

    public static void Rollback(string installDir, string previousDir)
    {
        if (!Directory.Exists(previousDir)) return;
        if (Directory.Exists(installDir)) Directory.Delete(installDir, recursive: true);
        Directory.Move(previousDir, installDir);
    }

    public static void CleanPrevious(string previousDir)
    {
        if (Directory.Exists(previousDir)) Directory.Delete(previousDir, recursive: true);
    }
}
