// SPDX-License-Identifier: AGPL-3.0-only
// Update asset naming, the only update machinery that stands.
//
// The dormant zip-swap updater is cut (deep-inspection
// ruling): nothing ever started a swap, yet launch recovery
// would move and recursively delete install folders on the
// word of a journal file beside the install. A planted
// journal plus staged and previous folders was a same-user
// folder-delete road with no user action. Wiring a real
// swap needs a survivor updater process that outlives the
// app, helper and cores it replaces; until that exists and
// is ordered, the checker opens the release page, an
// installed copy updates by running the new setup (Inno
// owns the uninstaller registration a folder swap would
// orphan), and a portable copy updates by extracting the
// new zip over itself by hand, data folder preserved.
using System.Runtime.InteropServices;

namespace WayOut.Windows;

public static class VerifiedUpdate
{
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
    // registration a zip swap would orphan. The checker must
    // never offer one road the other road's asset.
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
}
