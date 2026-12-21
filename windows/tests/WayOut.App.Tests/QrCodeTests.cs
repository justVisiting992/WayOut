// SPDX-License-Identifier: AGPL-3.0-only
// QR generation tests. The strong check is decode-back: the
// helper at the bottom reads a generated matrix the way a
// scanner would (format information, unmask, zigzag extraction,
// deinterleaving, Reed-Solomon syndrome, segment parsing) and
// the payload must come back byte for byte. Its block tables
// are transcribed separately from the encoder's, so a typo in
// either copy fails here instead of on a user's phone.
using System.IO.Compression;
using System.Text;
using WayOut.App;
using Xunit;

namespace WayOut.App.Tests;

public class QrCodeCapacityTests
{
    [Theory]
    // Standard byte-mode capacities, version by version anchors.
    [InlineData(1, QrEccLevel.Medium, 14)]
    [InlineData(2, QrEccLevel.Medium, 26)]
    [InlineData(10, QrEccLevel.Medium, 213)]
    [InlineData(20, QrEccLevel.Medium, 666)]
    [InlineData(40, QrEccLevel.Medium, 2331)]
    [InlineData(1, QrEccLevel.Quartile, 11)]
    [InlineData(2, QrEccLevel.Quartile, 20)]
    [InlineData(10, QrEccLevel.Quartile, 151)]
    [InlineData(20, QrEccLevel.Quartile, 482)]
    [InlineData(40, QrEccLevel.Quartile, 1663)]
    public void ByteCapacityMatchesStandardTable(
        int version, QrEccLevel level, int expected) =>
        Assert.Equal(expected, QrCodeEncoder.ByteCapacity(version, level));

    [Fact]
    public void SmallestVersionThatFitsWins()
    {
        Assert.Equal(1, QrCodeEncoder.Encode(new string('x', 14)).Version);
        Assert.Equal(2, QrCodeEncoder.Encode(new string('x', 15)).Version);
        Assert.Equal(1,
            QrCodeEncoder.Encode(new string('x', 11), QrEccLevel.Quartile).Version);
        Assert.Equal(2,
            QrCodeEncoder.Encode(new string('x', 12), QrEccLevel.Quartile).Version);
        // The 8-bit to 16-bit length field boundary at version 10.
        Assert.Equal(10, QrCodeEncoder.Encode(new string('x', 213)).Version);
        Assert.Equal(11, QrCodeEncoder.Encode(new string('x', 214)).Version);
        Assert.Equal(40, QrCodeEncoder.Encode(new string('x', 2331)).Version);
    }

    [Fact]
    public void NonAsciiSpendsEciBitsAndCanBumpVersion()
    {
        // Seven two-byte characters are 14 bytes: ASCII would fit
        // version 1 at Medium, the ECI segment pushes it to 2.
        var qr = QrCodeEncoder.Encode("ééééééé");
        Assert.Equal(2, qr.Version);
        var (payload, hadEci) = QrDecodeBack.Decode(qr);
        Assert.True(hadEci);
        Assert.Equal("ééééééé", Encoding.UTF8.GetString(payload));
    }

    [Fact]
    public void EmptyAndOversizedRefuse()
    {
        Assert.Throws<ArgumentException>(() => QrCodeEncoder.Encode(""));
        Assert.Throws<ArgumentException>(
            () => QrCodeEncoder.EncodeBytes(ReadOnlySpan<byte>.Empty));
        Assert.Throws<InvalidOperationException>(
            () => QrCodeEncoder.Encode(new string('x', 2332)));
        Assert.Throws<InvalidOperationException>(
            () => QrCodeEncoder.Encode(new string('x', 1664), QrEccLevel.Quartile));
        Assert.Throws<ArgumentOutOfRangeException>(
            () => QrCodeEncoder.Encode("x", minVersion: 0));
        Assert.Throws<ArgumentOutOfRangeException>(
            () => QrCodeEncoder.ByteCapacity(41, QrEccLevel.Medium));
    }

    [Fact]
    public void MinVersionForcesLargerSymbol()
    {
        var qr = QrCodeEncoder.Encode("WayOut", minVersion: 7);
        Assert.Equal(7, qr.Version);
        Assert.Equal(45, qr.Size);
    }
}

public class QrCodeStructureTests
{
    [Fact]
    public void FinderTimingAndDarkModuleStand()
    {
        var qr = QrCodeEncoder.Encode("socks5://192.168.1.2:1080");
        Assert.Equal(25, qr.Size); // version 2
        // Finder centers and rings, three corners.
        foreach (var (cx, cy) in new[] { (3, 3), (qr.Size - 4, 3), (3, qr.Size - 4) })
        {
            Assert.True(qr.IsDark(cx, cy));
            Assert.True(qr.IsDark(cx - 3, cy - 3));
            Assert.False(qr.IsDark(cx - 2, cy));
            Assert.True(qr.IsDark(cx - 1, cy));
        }
        // Separators are light.
        Assert.False(qr.IsDark(7, 0));
        Assert.False(qr.IsDark(0, 7));
        Assert.False(qr.IsDark(qr.Size - 8, 0));
        Assert.False(qr.IsDark(0, qr.Size - 8));
        // Timing alternates between the finders.
        for (var i = 8; i < qr.Size - 8; i++)
        {
            Assert.Equal(i % 2 == 0, qr.IsDark(i, 6));
            Assert.Equal(i % 2 == 0, qr.IsDark(6, i));
        }
        // The always-dark module.
        Assert.True(qr.IsDark(8, qr.Size - 8));
    }

    [Fact]
    public void AlignmentPatternAtVersion2Center()
    {
        var qr = QrCodeEncoder.Encode("WayOut", minVersion: 2);
        Assert.True(qr.IsDark(18, 18));
        Assert.False(qr.IsDark(17, 18));
        Assert.True(qr.IsDark(16, 18));
        Assert.True(qr.IsDark(20, 20));
    }

    [Fact]
    public void FormatInformationIsValidBchInBothCopies()
    {
        foreach (var level in new[] { QrEccLevel.Medium, QrEccLevel.Quartile })
        {
            var qr = QrCodeEncoder.Encode(
                "socks5://user:pass@192.168.1.2:1080#WayOut", level);
            var first = QrDecodeBack.ReadFormatBits(qr, secondCopy: false);
            var second = QrDecodeBack.ReadFormatBits(qr, secondCopy: true);
            Assert.Equal(first, second);
            Assert.Equal(qr.FormatBits, first);

            // Unmask and check the BCH remainder divides out, and
            // the five data bits name this level and mask.
            var unmasked = first ^ 0x5412;
            var data = unmasked >> 10;
            Assert.Equal(level == QrEccLevel.Medium ? 0 : 3, data >> 3);
            Assert.Equal(qr.Mask, data & 7);
            var rem = data;
            for (var i = 0; i < 10; i++)
                rem = (rem << 1) ^ ((rem >> 9) * 0x537);
            Assert.Equal(unmasked & 0x3FF, rem);
        }
    }

    [Fact]
    public void FormatBitsMatchKnownTableForChosenMasks()
    {
        // "A" at Medium chooses mask 3; the standard format string
        // for M/mask 3 is 101101101001011.
        var qr = QrCodeEncoder.Encode("A");
        Assert.Equal(3, qr.Mask);
        Assert.Equal("101101101001011",
            Convert.ToString(qr.FormatBits, 2).PadLeft(15, '0'));
    }

    [Fact]
    public void VersionInformationFromVersion7()
    {
        var qr = QrCodeEncoder.Encode("WayOut", minVersion: 7);
        // Standard version information for version 7 is 0x07C94,
        // written in both 6x3 blocks.
        var bits = 0;
        var transposed = 0;
        for (var i = 0; i < 18; i++)
        {
            if (qr.IsDark(qr.Size - 11 + i % 3, i / 3))
                bits |= 1 << i;
            if (qr.IsDark(i / 3, qr.Size - 11 + i % 3))
                transposed |= 1 << i;
        }
        Assert.Equal(0x07C94, bits);
        Assert.Equal(bits, transposed);
    }

    [Fact]
    public void RegressionMatrixForSingleByte()
    {
        // Fixed regression vector: "A", Medium, version 1, mask 3.
        // The decode-back tests are the correctness proof; this
        // pins the exact module layout against silent drift.
        string[] expected =
        {
            "#######.#..#..#######",
            "#.....#.#####.#.....#",
            "#.###.#...#.#.#.###.#",
            "#.###.#.##.##.#.###.#",
            "#.###.#..###..#.###.#",
            "#.....#..#.##.#.....#",
            "#######.#.#.#.#######",
            "........##.##........",
            "#.##.###..###.#..#.##",
            ".#.##..#.#.####..#...",
            "##..###.##.#.....##.#",
            "#.##.#.....#..#####..",
            "#..####..#..#..#..#..",
            "........#.##..#..#..#",
            "#######.#..##..#.#...",
            "#.....#.##.....##.##.",
            "#.###.#..##.#####...#",
            "#.###.#.####..######.",
            "#.###.#.#.#.#.##.....",
            "#.....#...#..#.#..#.#",
            "#######.#....#..#....",
        };
        var qr = QrCodeEncoder.Encode("A");
        Assert.Equal(1, qr.Version);
        Assert.Equal(21, qr.Size);
        for (var y = 0; y < qr.Size; y++)
        for (var x = 0; x < qr.Size; x++)
            Assert.Equal(expected[y][x] == '#', qr.IsDark(x, y));
    }

    [Fact]
    public void EncodingIsDeterministicAndModulesAreACopy()
    {
        var a = QrCodeEncoder.Encode("https://example.com/sub?token=abc");
        var b = QrCodeEncoder.Encode("https://example.com/sub?token=abc");
        Assert.Equal(a.Mask, b.Mask);
        var modules = a.Modules;
        modules[0, 0] = !modules[0, 0];
        Assert.True(a.IsDark(0, 0));
        for (var y = 0; y < a.Size; y++)
        for (var x = 0; x < a.Size; x++)
            Assert.Equal(a.IsDark(x, y), b.IsDark(x, y));
    }
}

public class QrCodeDecodeBackTests
{
    [Theory]
    [InlineData("A")]
    [InlineData("HELLO WORLD")]
    [InlineData("socks5://user:pass@192.168.1.2:1080#WayOut")]
    [InlineData("vless://11111111-2222-3333-4444-555555555555@example.com:443" +
                "?security=reality&sni=www.microsoft.com&pbk=abc&sid=01#NL")]
    [InlineData("https://example.com/sub?token=abcdef123456")]
    public void PayloadRoundTripsAtBothLevels(string text)
    {
        foreach (var level in new[] { QrEccLevel.Medium, QrEccLevel.Quartile })
        {
            var qr = QrCodeEncoder.Encode(text, level);
            var (payload, hadEci) = QrDecodeBack.Decode(qr);
            Assert.False(hadEci);
            Assert.Equal(text, Encoding.UTF8.GetString(payload));
        }
    }

    [Fact]
    public void LargeAndForcedVersionPayloadsRoundTrip()
    {
        var large = new string('y', 1000);
        foreach (var level in new[] { QrEccLevel.Medium, QrEccLevel.Quartile })
        {
            var qr = QrCodeEncoder.Encode(large, level);
            var (payload, _) = QrDecodeBack.Decode(qr);
            Assert.Equal(large, Encoding.UTF8.GetString(payload));
        }
        // Version information area and the version 32 alignment
        // step exception both ride through decode-back.
        foreach (var version in new[] { 7, 10, 32, 40 })
        {
            var qr = QrCodeEncoder.Encode("WayOut", minVersion: version);
            Assert.Equal(version, qr.Version);
            var (payload, _) = QrDecodeBack.Decode(qr);
            Assert.Equal("WayOut", Encoding.UTF8.GetString(payload));
        }
        var max = QrCodeEncoder.Encode(new string('z', 2331));
        var (maxPayload, _) = QrDecodeBack.Decode(max);
        Assert.Equal(2331, maxPayload.Length);
    }

    [Fact]
    public void DataCodewordsForSingleByteAreHandCheckable()
    {
        // "A" byte mode, version 1 Medium: 0100 00000001 01000001
        // then terminator and EC/11 padding gives data codewords
        // 40 14 10 EC 11 EC ...; decode-back exposes them.
        var qr = QrCodeEncoder.Encode("A");
        var data = QrDecodeBack.DataCodewords(qr);
        Assert.Equal(
            new byte[] { 0x40, 0x14, 0x10, 0xEC, 0x11, 0xEC, 0x11 },
            data.Take(7).ToArray());
    }
}

public class QrCodeRenderTests
{
    [Fact]
    public void SvgHasQuietZoneAndOneSquarePerDarkModule()
    {
        var qr = QrCodeEncoder.Encode("A");
        var svg = qr.ToSvg(scale: 8, border: 4);
        Assert.StartsWith("<svg ", svg);
        Assert.Contains("viewBox=\"0 0 29 29\"", svg);
        Assert.Contains("width=\"232\"", svg);
        var dark = 0;
        for (var y = 0; y < qr.Size; y++)
        for (var x = 0; x < qr.Size; x++)
        {
            if (qr.IsDark(x, y))
                dark++;
        }
        Assert.Equal(dark, CountOccurrences(svg, "h1v1h-1z"));
        // Top-left finder corner sits at the border offset.
        Assert.Contains("M4 4h1v1h-1z", svg);
    }

    [Fact]
    public void PngIsWellFormedWithQuietZone()
    {
        var qr = QrCodeEncoder.Encode("socks5://192.168.1.2:1080");
        var png = qr.ToPng(scale: 3, border: 4);
        Assert.Equal(
            new byte[] { 137, 80, 78, 71, 13, 10, 26, 10 },
            png.Take(8).ToArray());

        var idat = new List<byte>();
        var at = 8;
        var sawIend = false;
        while (at < png.Length)
        {
            var length = ReadBigEndian(png, at);
            var type = Encoding.ASCII.GetString(png, at + 4, 4);
            var data = png.Skip(at + 8).Take(length).ToArray();
            var crc = (uint)ReadBigEndian(png, at + 8 + length);
            Assert.Equal(Crc32(Encoding.ASCII.GetBytes(type), data), crc);
            if (type == "IHDR")
            {
                var expectedPixels = (qr.Size + 8) * 3;
                Assert.Equal(expectedPixels, ReadBigEndian(data, 0));
                Assert.Equal(expectedPixels, ReadBigEndian(data, 4));
                Assert.Equal(8, data[8]);
                Assert.Equal(0, data[9]);
            }
            if (type == "IDAT")
                idat.AddRange(data);
            if (type == "IEND")
                sawIend = true;
            at += 12 + length;
        }
        Assert.True(sawIend);

        using var zlib = new ZLibStream(
            new MemoryStream(idat.ToArray()), CompressionMode.Decompress);
        using var raw = new MemoryStream();
        zlib.CopyTo(raw);
        var scanlines = raw.ToArray();
        var pixels = (qr.Size + 8) * 3;
        Assert.Equal(pixels * (pixels + 1), scanlines.Length);
        // Quiet zone corner is white, finder corner module black.
        Assert.Equal(255, scanlines[1]);
        var finderRow = 4 * 3;
        Assert.Equal(0, scanlines[finderRow * (pixels + 1) + 1 + 4 * 3]);
    }

    [Fact]
    public void RenderArgumentsAreChecked()
    {
        var qr = QrCodeEncoder.Encode("A");
        Assert.Throws<ArgumentOutOfRangeException>(() => qr.ToSvg(scale: 0));
        Assert.Throws<ArgumentOutOfRangeException>(() => qr.ToPng(border: -1));
        Assert.Throws<ArgumentOutOfRangeException>(
            () => qr.ToPng(scale: 1024, border: 64));
    }

    private static int CountOccurrences(string text, string needle)
    {
        var count = 0;
        var at = 0;
        while ((at = text.IndexOf(needle, at, StringComparison.Ordinal)) >= 0)
        {
            count++;
            at += needle.Length;
        }
        return count;
    }

    private static int ReadBigEndian(byte[] buffer, int offset) =>
        (buffer[offset] << 24) | (buffer[offset + 1] << 16) |
        (buffer[offset + 2] << 8) | buffer[offset + 3];

    private static uint Crc32(byte[] type, byte[] data)
    {
        var crc = 0xFFFFFFFFu;
        foreach (var b in type.Concat(data))
        {
            crc ^= b;
            for (var k = 0; k < 8; k++)
                crc = (crc & 1) != 0 ? 0xEDB88320u ^ (crc >> 1) : crc >> 1;
        }
        return crc ^ 0xFFFFFFFFu;
    }
}

public class QrImportTextTests
{
    [Fact]
    public void ExtractsFromProseMarkdownAndQuotes()
    {
        var text =
            "try this one: [NL](vless://uuid@example.com:443?security=tls#NL), " +
            "or \"socks5://user:pass@192.168.1.2:1080\" and the sub " +
            "https://panel.example/sub?token=abc123.";
        Assert.Equal(
            new[]
            {
                "vless://uuid@example.com:443?security=tls#NL",
                "socks5://user:pass@192.168.1.2:1080",
                "https://panel.example/sub?token=abc123",
            },
            QrImportText.ExtractCandidates(text));
    }

    [Fact]
    public void KeepsOrderCollapsesRepeatsAndBalancedParens()
    {
        var text =
            "trojan://secret@example.com:443#FR (fast)\n" +
            "ss://YWVzOnNlY3JldA==@example.com:8388#US_(node)\n" +
            "trojan://secret@example.com:443#FR";
        Assert.Equal(
            new[]
            {
                "trojan://secret@example.com:443#FR",
                "ss://YWVzOnNlY3JldA==@example.com:8388#US_(node)",
            },
            QrImportText.ExtractCandidates(text));
    }

    [Fact]
    public void WholeBase64SubscriptionBodyDecodes()
    {
        var body = "vless://uuid@a.example:443#A\nvmess://eyJ2IjoiMiJ9";
        var blob = Convert.ToBase64String(Encoding.UTF8.GetBytes(body));
        Assert.Equal(
            new[] { "vless://uuid@a.example:443#A", "vmess://eyJ2IjoiMiJ9" },
            QrImportText.ExtractCandidates(blob));
    }

    [Fact]
    public void JunkAndGluedSchemesYieldNothing()
    {
        Assert.Empty(QrImportText.ExtractCandidates(null));
        Assert.Empty(QrImportText.ExtractCandidates(""));
        Assert.Empty(QrImportText.ExtractCandidates("no links here"));
        Assert.Empty(QrImportText.ExtractCandidates("xsocks://example.com:1080"));
        Assert.Equal(new[] { "hy2://secret@example.com:443" },
            QrImportText.ExtractCandidates("hy2://secret@example.com:443"));
        Assert.Null(QrImportText.ExtractFirst("nothing"));
        Assert.Equal(
            "https://example.com/sub",
            QrImportText.ExtractFirst("sub: https://example.com/sub please"));
    }
}

/// <summary>Scanner-side reading of a generated matrix, written
/// from the standard rather than by calling encoder internals.</summary>
internal static class QrDecodeBack
{
    // Block tables transcribed from the standard independently
    // of the encoder copy: [level][version], index 0 unused.
    private static readonly int[][] EccPerBlock =
    {
        new[]
        {
            -1, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26, 30, 22, 22, 24, 24,
            28, 28, 26, 26, 26, 26, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28,
            28, 28, 28, 28, 28, 28, 28, 28, 28,
        },
        new[]
        {
            -1, 13, 22, 18, 26, 18, 24, 18, 22, 20, 24, 28, 26, 24, 20, 30,
            24, 28, 28, 26, 30, 28, 30, 30, 30, 30, 28, 30, 30, 30, 30, 30,
            30, 30, 30, 30, 30, 30, 30, 30, 30,
        },
    };

    private static readonly int[][] NumBlocks =
    {
        new[]
        {
            -1, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5, 5, 8, 9, 9, 10, 10, 11, 13,
            14, 16, 17, 17, 18, 20, 21, 23, 25, 26, 28, 29, 31, 33, 35, 37,
            38, 40, 43, 45, 47, 49,
        },
        new[]
        {
            -1, 1, 1, 2, 2, 4, 4, 6, 6, 8, 8, 8, 10, 12, 16, 12, 17, 16,
            18, 21, 20, 23, 23, 25, 27, 29, 34, 34, 35, 38, 40, 43, 45, 48,
            51, 53, 56, 59, 62, 65, 68,
        },
    };

    public static int ReadFormatBits(QrCode qr, bool secondCopy)
    {
        var size = qr.Size;
        var coords = new List<(int X, int Y)>();
        if (!secondCopy)
        {
            for (var i = 0; i <= 5; i++)
                coords.Add((8, i));
            coords.Add((8, 7));
            coords.Add((8, 8));
            coords.Add((7, 8));
            for (var i = 9; i < 15; i++)
                coords.Add((14 - i, 8));
        }
        else
        {
            for (var i = 0; i < 8; i++)
                coords.Add((size - 1 - i, 8));
            for (var i = 8; i < 15; i++)
                coords.Add((8, size - 15 + i));
        }
        var bits = 0;
        for (var i = 0; i < coords.Count; i++)
        {
            if (qr.IsDark(coords[i].X, coords[i].Y))
                bits |= 1 << i;
        }
        return bits;
    }

    public static byte[] DataCodewords(QrCode qr)
    {
        var blocks = Deinterleave(qr);
        var level = (int)qr.EccLevel;
        var ecc = EccPerBlock[level][qr.Version];
        return blocks.SelectMany(b => b.Take(b.Length - ecc)).ToArray();
    }

    public static (byte[] Payload, bool HadEci) Decode(QrCode qr)
    {
        var data = DataCodewords(qr);
        var bits = new List<bool>();
        foreach (var b in data)
        for (var i = 7; i >= 0; i--)
            bits.Add(((b >> i) & 1) != 0);

        var at = 0;
        int Read(int count)
        {
            var value = 0;
            for (var i = 0; i < count; i++)
                value = (value << 1) | (bits[at++] ? 1 : 0);
            return value;
        }

        var hadEci = false;
        if (Read(4) == 0b0111)
        {
            hadEci = true;
            Assert.Equal(26, Read(8)); // UTF-8 designator
            Assert.Equal(0b0100, Read(4));
        }
        var length = Read(qr.Version <= 9 ? 8 : 16);
        var payload = new byte[length];
        for (var i = 0; i < length; i++)
            payload[i] = (byte)Read(8);
        return (payload, hadEci);
    }

    private static byte[][] Deinterleave(QrCode qr)
    {
        var version = qr.Version;
        var level = (int)qr.EccLevel;
        var size = qr.Size;
        var isFunction = FunctionMap(version);
        var mask = (ReadFormatBits(qr, secondCopy: false) ^ 0x5412) >> 10 & 7;
        Assert.Equal(qr.Mask, mask);

        var codewords = new List<byte>();
        var current = 0;
        var bitCount = 0;
        for (var right = size - 1; right >= 1; right -= 2)
        {
            if (right == 6)
                right = 5;
            for (var vert = 0; vert < size; vert++)
            for (var j = 0; j < 2; j++)
            {
                var x = right - j;
                var upward = ((right + 1) & 2) == 0;
                var y = upward ? size - 1 - vert : vert;
                if (isFunction[y, x])
                    continue;
                var dark = qr.IsDark(x, y);
                if (MaskApplies(mask, x, y))
                    dark = !dark;
                current = (current << 1) | (dark ? 1 : 0);
                if (++bitCount == 8)
                {
                    codewords.Add((byte)current);
                    current = 0;
                    bitCount = 0;
                }
            }
        }

        var numBlocks = NumBlocks[level][version];
        var ecc = EccPerBlock[level][version];
        var raw = codewords.Count;
        var shortBlockLength = raw / numBlocks;
        var numShort = numBlocks - raw % numBlocks;
        var shortDataLength = shortBlockLength - ecc;

        var blocks = new List<byte>[numBlocks];
        for (var i = 0; i < numBlocks; i++)
            blocks[i] = new List<byte>();
        var at = 0;
        for (var i = 0; i < shortBlockLength + 1; i++)
        for (var j = 0; j < numBlocks; j++)
        {
            if (i == shortDataLength && j < numShort)
                continue;
            blocks[j].Add(codewords[at++]);
        }
        Assert.Equal(raw, at);

        // Every block, data plus ECC, must divide out to a zero
        // Reed-Solomon remainder.
        var divisor = Divisor(ecc);
        return blocks.Select(block =>
        {
            Assert.All(Remainder(block, divisor), b => Assert.Equal(0, b));
            return block.ToArray();
        }).ToArray();
    }

    private static bool[,] FunctionMap(int version)
    {
        var size = version * 4 + 17;
        var map = new bool[size, size];
        void Mark(int x, int y)
        {
            if ((uint)x < (uint)size && (uint)y < (uint)size)
                map[y, x] = true;
        }

        for (var i = 0; i < size; i++)
        {
            Mark(6, i);
            Mark(i, 6);
        }
        foreach (var (cx, cy) in new[] { (3, 3), (size - 4, 3), (3, size - 4) })
        for (var dy = -4; dy <= 4; dy++)
        for (var dx = -4; dx <= 4; dx++)
            Mark(cx + dx, cy + dy);

        var positions = AlignmentPositions(version);
        for (var i = 0; i < positions.Length; i++)
        for (var j = 0; j < positions.Length; j++)
        {
            var corner = (i == 0 && j == 0) ||
                         (i == 0 && j == positions.Length - 1) ||
                         (i == positions.Length - 1 && j == 0);
            if (corner)
                continue;
            for (var dy = -2; dy <= 2; dy++)
            for (var dx = -2; dx <= 2; dx++)
                Mark(positions[j] + dx, positions[i] + dy);
        }

        for (var i = 0; i <= 5; i++)
            Mark(8, i);
        Mark(8, 7);
        Mark(8, 8);
        Mark(7, 8);
        for (var i = 9; i < 15; i++)
            Mark(14 - i, 8);
        for (var i = 0; i < 8; i++)
            Mark(size - 1 - i, 8);
        for (var i = 8; i < 15; i++)
            Mark(8, size - 15 + i);
        Mark(8, size - 8);

        if (version >= 7)
        {
            for (var i = 0; i < 18; i++)
            {
                Mark(size - 11 + i % 3, i / 3);
                Mark(i / 3, size - 11 + i % 3);
            }
        }
        return map;
    }

    private static int[] AlignmentPositions(int version)
    {
        if (version == 1)
            return Array.Empty<int>();
        var num = version / 7 + 2;
        var step = version == 32
            ? 26
            : (version * 4 + num * 2 + 1) / (num * 2 - 2) * 2;
        var size = version * 4 + 17;
        var result = new int[num];
        result[0] = 6;
        for (var i = 1; i < num; i++)
            result[i] = size - 7 - (num - 1 - i) * step;
        return result;
    }

    private static bool MaskApplies(int mask, int x, int y) => mask switch
    {
        0 => (x + y) % 2 == 0,
        1 => y % 2 == 0,
        2 => x % 3 == 0,
        3 => (x + y) % 3 == 0,
        4 => (y / 2 + x / 3) % 2 == 0,
        5 => (x * y) % 2 + (x * y) % 3 == 0,
        6 => ((x * y) % 2 + (x * y) % 3) % 2 == 0,
        _ => ((x + y) % 2 + (x * y) % 3) % 2 == 0,
    };

    private static byte Multiply(byte x, byte y)
    {
        var z = 0;
        for (var i = 7; i >= 0; i--)
        {
            z = (z << 1) ^ ((z >> 7) * 0x11D);
            if (((y >> i) & 1) != 0)
                z ^= x;
        }
        return (byte)z;
    }

    private static byte[] Divisor(int degree)
    {
        var result = new byte[degree];
        result[degree - 1] = 1;
        var root = (byte)1;
        for (var i = 0; i < degree; i++)
        {
            for (var j = 0; j < result.Length; j++)
            {
                result[j] = Multiply(result[j], root);
                if (j + 1 < result.Length)
                    result[j] ^= result[j + 1];
            }
            root = Multiply(root, 0x02);
        }
        return result;
    }

    private static byte[] Remainder(List<byte> data, byte[] divisor)
    {
        var result = new byte[divisor.Length];
        foreach (var b in data)
        {
            var factor = (byte)(b ^ result[0]);
            Array.Copy(result, 1, result, 0, result.Length - 1);
            result[^1] = 0;
            for (var i = 0; i < divisor.Length; i++)
                result[i] ^= Multiply(divisor[i], factor);
        }
        return result;
    }
}
