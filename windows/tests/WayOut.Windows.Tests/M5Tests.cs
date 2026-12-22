// SPDX-License-Identifier: AGPL-3.0-only
using WayOut.Windows;
using Xunit;

public class M5Tests
{
    [Fact]
    public void AssetNameCarriesArch()
    {
        Assert.Equal("WayOut-v0.9.19-beta-win-x64.zip",
            VerifiedUpdate.AssetName("v0.9.19-beta", "win-x64"));
        Assert.True(VerifiedUpdate.IsOurAsset(
            "WayOut-v0.9.19-beta-win-arm64.zip", "win-arm64"));
        Assert.False(VerifiedUpdate.IsOurAsset(
            "WayOut-v0.9.19-beta-win-arm64.zip", "win-x64"));
        Assert.False(VerifiedUpdate.IsOurAsset(
            "WayOut-v0.9.19-beta-arm64-v8a.apk", "win-x64"));
    }

    [Fact]
    public void AssetSelectionDistinguishesPortableAndInstalled()
    {
        Assert.Equal("WayOut-v0.9.19-beta-win-x64.zip",
            VerifiedUpdate.AssetNameFor(
                "v0.9.19-beta", "win-x64", portable: true));
        Assert.Equal("WayOut-v0.9.19-beta-win-x64-setup.exe",
            VerifiedUpdate.AssetNameFor(
                "v0.9.19-beta", "win-x64", portable: false));
        Assert.True(VerifiedUpdate.IsOurAsset(
            "WayOut-v0.9.19-beta-win-x64-setup.exe",
            "win-x64", portable: false));
        Assert.False(VerifiedUpdate.IsOurAsset(
            "WayOut-v0.9.19-beta-win-x64-setup.exe",
            "win-x64", portable: true));
        Assert.False(VerifiedUpdate.IsOurAsset(
            "WayOut-v0.9.19-beta-win-x64.zip",
            "win-x64", portable: false));
    }

}
