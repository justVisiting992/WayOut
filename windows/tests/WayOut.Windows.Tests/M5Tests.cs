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
    public void SumsParseAndRejectJunk()
    {
        var hex = new string('a', 64);
        var sums = VerifiedUpdate.ParseSums(
            $"{hex}  WayOut-v1-win-x64.zip\nnot a sum line\n");
        Assert.Equal(hex, sums["WayOut-v1-win-x64.zip"]);
        Assert.Single(sums);
    }

    [Fact]
    public void StageTableNeverSkipsVerification()
    {
        Assert.Equal(UpdateStage.Downloaded,
            VerifiedUpdate.Next(UpdateStage.Idle, true));
        Assert.Equal(UpdateStage.Failed,
            VerifiedUpdate.Next(UpdateStage.Downloaded, false));
        Assert.Equal(UpdateStage.RolledBack,
            VerifiedUpdate.Next(UpdateStage.Swapped, false));
        Assert.Equal(UpdateStage.Proven,
            VerifiedUpdate.Next(UpdateStage.Swapped, true));
    }

    [Fact]
    public void BadHashDeletesDownload()
    {
        var path = Path.GetTempFileName();
        File.WriteAllText(path, "not the release");
        Assert.False(VerifiedUpdate.VerifyDownload(path, new string('0', 64)));
        Assert.False(File.Exists(path));
    }
}
