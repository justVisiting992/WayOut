// SPDX-License-Identifier: AGPL-3.0-only
// Bundled geo seed runtime tests: trimmed seed extraction
// into state, downloaded sets never overwritten, newer seed
// generations replacing seed files only, corrupt standing
// files healing from the bundle, and manifest hash mismatch
// refusing whole. The seed files built here carry exactly
// the required entry subset, three geosite categories and
// one geoip and small category, the trimmed shape IsValid
// must accept.
using System.Security.Cryptography;
using System.Text;
using WayOut.App;
using Xunit;

namespace WayOut.App.Tests;

public class GeoSeedTests : IDisposable
{
    private readonly string _root = Path.Combine(
        Path.GetTempPath(), "wayout-geo-seed-tests",
        Guid.NewGuid().ToString("N"));
    private string StateDir => Path.Combine(_root, "state");
    private string ExeDir => Path.Combine(_root, "exe");
    private string SeedDir =>
        Path.Combine(ExeDir, GeoData.SeedDirName);

    public GeoSeedTests()
    {
        Directory.CreateDirectory(StateDir);
        Directory.CreateDirectory(SeedDir);
    }

    public void Dispose()
    {
        try { Directory.Delete(_root, recursive: true); }
        catch { /* temp cleanup never fails a test run */ }
    }

    private static byte[] Varint(long value)
    {
        var bytes = new List<byte>();
        do
        {
            var b = (byte)(value & 0x7F);
            value >>= 7;
            bytes.Add(value > 0 ? (byte)(b | 0x80) : b);
        } while (value > 0);
        return bytes.ToArray();
    }

    private static byte[] Field(byte tag, byte[] payload) =>
        new[] { tag }.Concat(Varint(payload.Length))
            .Concat(payload).ToArray();

    // One geosite entry with several domain fields, so a
    // three-entry trimmed file still clears the byte floor.
    private static byte[] GeositeEntry(string code, char variant)
    {
        var payload = Field(0x0A, Encoding.UTF8.GetBytes(code));
        for (var i = 0; i < 3; i++)
        {
            var domain = Encoding.UTF8.GetBytes(
                variant + new string('a', 180) + i + ".example");
            var inner = new byte[] { 0x08, 0x02 }
                .Concat(Field(0x12, domain)).ToArray();
            payload = payload.Concat(Field(0x12, inner)).ToArray();
        }
        return Field(0x0A, payload);
    }

    // One geoip entry with many CIDR fields, the trimmed
    // single-category shape at a realistic byte size.
    private static byte[] GeoipEntry(string code, byte variant)
    {
        var payload = Field(0x0A, Encoding.UTF8.GetBytes(code));
        for (var i = 0; i < 150; i++)
        {
            var inner = Field(0x0A,
                    new byte[] { variant, 0, 0, (byte)i })
                .Concat(new byte[] { 0x10, 24 }).ToArray();
            payload = payload.Concat(Field(0x12, inner)).ToArray();
        }
        return Field(0x0A, payload);
    }

    private static Dictionary<string, byte[]> SetBytes(char variant) =>
        new()
        {
            ["geosite.dat"] = new[]
                {
                    "PRIVATE", "CATEGORY-ADS-ALL", "CATEGORY-IR",
                }
                .SelectMany(code => GeositeEntry(code, variant))
                .ToArray(),
            ["geoip.dat"] = GeoipEntry("IR", (byte)variant),
            [GeoData.SmallFileName] =
                GeoipEntry("PRIVATE", (byte)variant),
        };

    private void WriteSeed(
        char variant, long generation, bool corruptHash = false)
    {
        var files = SetBytes(variant);
        foreach (var (name, bytes) in files)
            File.WriteAllBytes(Path.Combine(SeedDir, name), bytes);
        string Hash(string name) => corruptHash && name == "geoip.dat"
            ? new string('0', 64)
            : Convert.ToHexString(SHA256.HashData(files[name]))
                .ToLowerInvariant();
        var manifest = "{\"generation\":" + generation +
            ",\"files\":{" + string.Join(",", files.Keys.Select(
                name => "\"" + name + "\":{\"sha256\":\"" +
                        Hash(name) + "\"}")) + "}}";
        File.WriteAllText(
            Path.Combine(SeedDir, GeoData.SeedManifestName),
            manifest);
    }

    private void WriteState(char variant)
    {
        foreach (var (name, bytes) in SetBytes(variant))
            File.WriteAllBytes(Path.Combine(StateDir, name), bytes);
    }

    private byte[] Standing(string name) =>
        File.ReadAllBytes(Path.Combine(StateDir, name));

    private string StampPath =>
        Path.Combine(StateDir, GeoData.SeedStampName);

    [Fact]
    public void FreshStateExtractsTrimmedSeedAndStamps()
    {
        WriteSeed('a', generation: 1);
        // Trimmed entry counts are valid: three geosite
        // categories, one geoip, one small.
        foreach (var name in GeoData.FileNames)
            Assert.True(GeoData.IsValid(
                Path.Combine(SeedDir, name)), name);

        var result = GeoData.ExtractSeedIfNeeded(StateDir, ExeDir);
        Assert.True(result.Extracted);
        Assert.Equal(1, result.Generation);
        Assert.Equal(
            GeoData.FileNames.OrderBy(name => name),
            result.ExtractedNames.OrderBy(name => name));
        Assert.True(result.SeedStanding);
        Assert.True(GeoData.AllValid(StateDir));
        foreach (var (name, bytes) in SetBytes('a'))
            Assert.Equal(bytes, Standing(name));
        Assert.Equal("1", File.ReadAllLines(StampPath)[0]);

        // Same generation standing: the next check keeps it
        // and extracts nothing, even if the bundle bytes were
        // replaced under the same generation.
        WriteSeed('b', generation: 1);
        var again = GeoData.ExtractSeedIfNeeded(StateDir, ExeDir);
        Assert.False(again.Extracted);
        Assert.Empty(again.ExtractedNames);
        Assert.True(again.SeedStanding);
        foreach (var (name, bytes) in SetBytes('a'))
            Assert.Equal(bytes, Standing(name));
    }

    [Fact]
    public void ValidDownloadedSetWithoutStampIsNeverOverwritten()
    {
        WriteState('d');
        WriteSeed('a', generation: 9);
        var result = GeoData.ExtractSeedIfNeeded(StateDir, ExeDir);
        Assert.False(result.Extracted);
        Assert.False(result.SeedStanding);
        foreach (var (name, bytes) in SetBytes('d'))
            Assert.Equal(bytes, Standing(name));
        // No stamp is invented over a downloaded set: that
        // would mark it seed and let a later bundle replace it.
        Assert.False(File.Exists(StampPath));
    }

    [Fact]
    public void NewerGenerationReplacesSeedFiles()
    {
        WriteSeed('a', generation: 1);
        Assert.True(GeoData.ExtractSeedIfNeeded(
            StateDir, ExeDir).Extracted);
        WriteSeed('b', generation: 2);
        var result = GeoData.ExtractSeedIfNeeded(StateDir, ExeDir);
        Assert.True(result.Extracted);
        Assert.Equal(2, result.Generation);
        foreach (var (name, bytes) in SetBytes('b'))
            Assert.Equal(bytes, Standing(name));
        Assert.Equal("2", File.ReadAllLines(StampPath)[0]);
    }

    [Fact]
    public void DownloadedFileOverSeedSurvivesNewerGeneration()
    {
        WriteSeed('a', generation: 1);
        Assert.True(GeoData.ExtractSeedIfNeeded(
            StateDir, ExeDir).Extracted);
        // A downloaded geosite lands over the seed copy; the
        // stamp hash no longer matches it, so a newer bundle
        // replaces only the files still standing from seed.
        File.WriteAllBytes(Path.Combine(StateDir, "geosite.dat"),
            SetBytes('d')["geosite.dat"]);
        WriteSeed('b', generation: 2);
        var result = GeoData.ExtractSeedIfNeeded(StateDir, ExeDir);
        Assert.True(result.Extracted);
        Assert.DoesNotContain("geosite.dat", result.ExtractedNames);
        Assert.Equal(SetBytes('d')["geosite.dat"],
            Standing("geosite.dat"));
        Assert.Equal(SetBytes('b')["geoip.dat"],
            Standing("geoip.dat"));
        Assert.Equal(SetBytes('b')[GeoData.SmallFileName],
            Standing(GeoData.SmallFileName));
    }

    [Fact]
    public void CorruptAndMissingFilesHealFromSeed()
    {
        WriteSeed('a', generation: 1);
        Assert.True(GeoData.ExtractSeedIfNeeded(
            StateDir, ExeDir).Extracted);
        File.WriteAllText(Path.Combine(StateDir, "geosite.dat"),
            "not a geo file at all");
        File.Delete(Path.Combine(StateDir, "geoip.dat"));
        var result = GeoData.ExtractSeedIfNeeded(StateDir, ExeDir);
        Assert.True(result.Extracted);
        Assert.Equal(
            new[] { "geoip.dat", "geosite.dat" },
            result.ExtractedNames.OrderBy(name => name));
        Assert.True(GeoData.AllValid(StateDir));
        foreach (var (name, bytes) in SetBytes('a'))
            Assert.Equal(bytes, Standing(name));
    }

    [Fact]
    public void HashMismatchRefusesWholeExtraction()
    {
        WriteSeed('a', generation: 1, corruptHash: true);
        var result = GeoData.ExtractSeedIfNeeded(StateDir, ExeDir);
        Assert.False(result.Extracted);
        Assert.False(result.SeedStanding);
        // Nothing applied, nothing staged left behind, no stamp.
        Assert.Empty(Directory.GetFiles(StateDir));
    }

    [Fact]
    public void BundledSeedMarkerFetchesFullSet()
    {
        var required = GeoData.FileNames;
        var valid = required.ToHashSet();
        var seeded = required.ToDictionary(
            name => name, _ => GeoData.BundledSeedSource);
        // The small file included: seed validity is not the
        // full fixed-road copy.
        Assert.Equal(required, GeoData.FilesToFetch(
            required, valid, seeded, "FDeghy/Iran-v2ray-rules"));
        var downloaded = new Dictionary<string, string>
        {
            ["geosite.dat"] = "FDeghy/Iran-v2ray-rules",
            ["geoip.dat"] = "FDeghy/Iran-v2ray-rules",
            [GeoData.SmallFileName] = GeoData.SmallSource,
        };
        Assert.Empty(GeoData.FilesToFetch(
            required, valid, downloaded,
            "FDeghy/Iran-v2ray-rules"));
    }

    [Fact]
    public void PinnedVersionGenerationExtracts()
    {
        // Packaging stamps the pinned XRAY_VERSION string,
        // manifest.json beside the seed files.
        WriteSeed('a', generation: 1);
        var manifestPath = Path.Combine(
            SeedDir, GeoData.SeedManifestName);
        File.WriteAllText(manifestPath,
            File.ReadAllText(manifestPath).Replace(
                "\"generation\":1",
                "\"generation\":\"v26.12.20\""));
        var result = GeoData.ExtractSeedIfNeeded(
            StateDir, ExeDir);
        Assert.True(result.Extracted);
        Assert.True(result.Generation > 0);
        Assert.True(GeoData.AllValid(StateDir));
    }

    [Fact]
    public void SeedGenerationSettingValidates()
    {
        var settings = new Settings { GeoSeedGeneration = -3 };
        settings.Validate();
        Assert.Equal(0, settings.GeoSeedGeneration);
        settings.GeoSeedGeneration = 7;
        settings.Validate();
        Assert.Equal(7, settings.GeoSeedGeneration);
    }
}
