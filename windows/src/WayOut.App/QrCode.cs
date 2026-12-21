// SPDX-License-Identifier: AGPL-3.0-only
// QR code generation for the share URI, plus the import-side
// text extraction that feeds pasted or dropped text into the
// existing subscription/config import road.
//
// Foundation, stated plainly. Android makes its share QR with
// ZXing core 3.5.4 (QRCodeWriter, UTF-8 hint, default error
// correction level M) copied in shape from PattNG; see
// MainActivity.createQrBitmap in the Android tree. No QR encoder
// source exists in this workspace to copy, only that library
// call, and Windows must not grow a NuGet dependency for one
// share panel. So this file is a BCL-only implementation of the
// standard QR byte mode (ISO/IEC 18004): Reed-Solomon over
// GF(256), block interleaving, all eight masks scored by the
// four penalty rules, format and version BCH information. The
// error-correction block tables below are the standard tables as
// carried by ZXing's Version table in the bundled Android app
// (ZXing is Apache-2.0); the alignment pattern formula was
// checked against the same table for versions 2 to 27. The
// encoder logic itself is written here, not ported from ZXing.
//
// Scope limits, on purpose:
// - Byte mode only. A share URI is ASCII, so numeric and
//   alphanumeric segment packing would only shrink a code that
//   is already small. Non-ASCII text is UTF-8 bytes preceded by
//   an ECI segment naming UTF-8 (designator 26), the same
//   segment ZXing adds for its UTF-8 hint, so scanners do not
//   have to guess the encoding of a remark.
// - Error correction M (the Android/ZXing default) or Q.
//   Versions 1 to 40 are chosen automatically, smallest first.
// - Generation only. There is no camera or image decoder here
//   and none is faked: QrImportText only pulls config and
//   subscription links out of text the user pasted or dropped,
//   for the caller to hand to Subscriptions.ParseBody,
//   Subscriptions.IsValidSubscriptionUrl or AddManual.
using System.Globalization;
using System.IO.Compression;
using System.Text;

namespace WayOut.App;

/// <summary>QR error correction level. Medium is the Android
/// share QR level (ZXing default); Quartile survives more damage
/// at the cost of a denser code.</summary>
public enum QrEccLevel
{
    Medium,
    Quartile,
}

/// <summary>One generated QR code: a square module matrix with
/// no quiet zone. Renderers add the quiet zone (four modules is
/// the standard) through the border argument of ToSvg/ToPng, or
/// their own padding around IsDark.</summary>
public sealed class QrCode
{
    private readonly bool[,] _modules;

    internal QrCode(int version, QrEccLevel eccLevel, int mask, bool[,] modules)
    {
        Version = version;
        EccLevel = eccLevel;
        Mask = mask;
        _modules = modules;
    }

    /// <summary>QR version, 1 to 40. Size is 17 + 4 * Version.</summary>
    public int Version { get; }

    public QrEccLevel EccLevel { get; }

    /// <summary>The mask pattern the penalty scoring chose, 0 to 7.
    /// It is also written into the format information modules.</summary>
    public int Mask { get; }

    /// <summary>Modules per side, quiet zone not included.</summary>
    public int Size => _modules.GetLength(0);

    /// <summary>The 15-bit format information value written around
    /// the finder patterns, mask and level included.</summary>
    public int FormatBits => QrCodeEncoder.FormatBitsFor(EccLevel, Mask);

    /// <summary>A copy of the module matrix, indexed
    /// [row, column] with row 0 at the top. True is a dark
    /// module. A copy, so a renderer cannot mutate the code.</summary>
    public bool[,] Modules => (bool[,])_modules.Clone();

    /// <summary>True when the module at column x, row y (both
    /// zero-based from the top-left) is dark.</summary>
    public bool IsDark(int x, int y)
    {
        if ((uint)x >= (uint)Size)
            throw new ArgumentOutOfRangeException(nameof(x));
        if ((uint)y >= (uint)Size)
            throw new ArgumentOutOfRangeException(nameof(y));
        return _modules[y, x];
    }

    /// <summary>The code as a standalone SVG document: white
    /// background, one path of unit squares for the dark modules.
    /// Scale is pixels per module in the width/height attributes;
    /// the viewBox stays in module units so it scales cleanly.</summary>
    public string ToSvg(int scale = 8, int border = 4)
    {
        var total = CheckedTotalModules(scale, border);
        var svg = new StringBuilder();
        svg.Append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"");
        svg.Append((total * scale).ToString(CultureInfo.InvariantCulture));
        svg.Append("\" height=\"");
        svg.Append((total * scale).ToString(CultureInfo.InvariantCulture));
        svg.Append("\" viewBox=\"0 0 ");
        svg.Append(total.ToString(CultureInfo.InvariantCulture));
        svg.Append(' ');
        svg.Append(total.ToString(CultureInfo.InvariantCulture));
        svg.Append("\"><rect width=\"100%\" height=\"100%\" fill=\"#ffffff\"/>");
        svg.Append("<path fill=\"#000000\" d=\"");
        for (var y = 0; y < Size; y++)
        for (var x = 0; x < Size; x++)
        {
            if (!_modules[y, x])
                continue;
            svg.Append('M');
            svg.Append((x + border).ToString(CultureInfo.InvariantCulture));
            svg.Append(' ');
            svg.Append((y + border).ToString(CultureInfo.InvariantCulture));
            svg.Append("h1v1h-1z");
        }
        svg.Append("\"/></svg>");
        return svg.ToString();
    }

    /// <summary>The code as PNG bytes, written by hand on the BCL:
    /// 8-bit grayscale, one filter-none scanline per pixel row,
    /// zlib through ZLibStream, CRC-32 per chunk. No imaging
    /// library, so it works in the app head and in tests alike.</summary>
    public byte[] ToPng(int scale = 8, int border = 4)
    {
        var total = CheckedTotalModules(scale, border);
        var pixels = total * scale;

        var raw = new byte[pixels * (pixels + 1)];
        var at = 0;
        for (var py = 0; py < pixels; py++)
        {
            raw[at++] = 0; // filter: none
            var moduleY = py / scale - border;
            for (var px = 0; px < pixels; px++)
            {
                var moduleX = px / scale - border;
                var dark = (uint)moduleX < (uint)Size &&
                           (uint)moduleY < (uint)Size &&
                           _modules[moduleY, moduleX];
                raw[at++] = dark ? (byte)0 : (byte)255;
            }
        }

        using var png = new MemoryStream();
        png.Write(new byte[] { 137, 80, 78, 71, 13, 10, 26, 10 });
        var ihdr = new byte[13];
        WriteBigEndian(ihdr, 0, pixels);
        WriteBigEndian(ihdr, 4, pixels);
        ihdr[8] = 8; // bit depth
        ihdr[9] = 0; // color type: grayscale
        // compression, filter, interlace stay 0
        WriteChunk(png, "IHDR", ihdr);

        using (var idat = new MemoryStream())
        {
            using (var zlib = new ZLibStream(idat, CompressionLevel.Optimal, leaveOpen: true))
                zlib.Write(raw, 0, raw.Length);
            WriteChunk(png, "IDAT", idat.ToArray());
        }
        WriteChunk(png, "IEND", Array.Empty<byte>());
        return png.ToArray();
    }

    private int CheckedTotalModules(int scale, int border)
    {
        if (scale is < 1 or > 1024)
            throw new ArgumentOutOfRangeException(nameof(scale),
                "Scale is pixels per module, 1 to 1024.");
        if (border is < 0 or > 64)
            throw new ArgumentOutOfRangeException(nameof(border),
                "Border is the quiet zone in modules, 0 to 64.");
        var total = Size + 2 * border;
        if (total * scale > 16384)
            throw new ArgumentOutOfRangeException(nameof(scale),
                "The rendered image would exceed 16384 pixels per side.");
        return total;
    }

    private static void WriteBigEndian(byte[] buffer, int offset, int value)
    {
        buffer[offset] = (byte)(value >> 24);
        buffer[offset + 1] = (byte)(value >> 16);
        buffer[offset + 2] = (byte)(value >> 8);
        buffer[offset + 3] = (byte)value;
    }

    private static void WriteChunk(Stream stream, string type, byte[] data)
    {
        var header = new byte[4];
        WriteBigEndian(header, 0, data.Length);
        stream.Write(header, 0, header.Length);
        var typeBytes = Encoding.ASCII.GetBytes(type);
        stream.Write(typeBytes, 0, typeBytes.Length);
        stream.Write(data, 0, data.Length);
        var crc = Crc32(typeBytes, data);
        WriteBigEndian(header, 0, unchecked((int)crc));
        stream.Write(header, 0, header.Length);
    }

    // PNG CRC-32 (polynomial 0xEDB88320), table built once.
    private static readonly uint[] CrcTable = BuildCrcTable();

    private static uint[] BuildCrcTable()
    {
        var table = new uint[256];
        for (uint n = 0; n < 256; n++)
        {
            var c = n;
            for (var k = 0; k < 8; k++)
                c = (c & 1) != 0 ? 0xEDB88320u ^ (c >> 1) : c >> 1;
            table[n] = c;
        }
        return table;
    }

    private static uint Crc32(byte[] type, byte[] data)
    {
        var crc = 0xFFFFFFFFu;
        foreach (var b in type)
            crc = CrcTable[(crc ^ b) & 0xFF] ^ (crc >> 8);
        foreach (var b in data)
            crc = CrcTable[(crc ^ b) & 0xFF] ^ (crc >> 8);
        return crc ^ 0xFFFFFFFFu;
    }
}

/// <summary>Byte-mode QR encoder. The smallest version that fits
/// wins, so a short share URI stays a coarse, easy-to-scan code.</summary>
public static class QrCodeEncoder
{
    // Standard error-correction block tables, indexed by version
    // (index 0 unused). Medium first, Quartile second. Source:
    // the Version table of ZXing core 3.5.4 as bundled in the
    // Android app, which carries the ISO/IEC 18004 values.
    private static readonly int[][] EccCodewordsPerBlock =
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

    private static readonly int[][] NumEccBlocks =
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

    /// <summary>Encodes text as UTF-8 byte mode. Throws
    /// ArgumentException for empty text, and InvalidOperationException
    /// when the text fits no version up to maxVersion at the level
    /// (2331 bytes at Medium, 1663 at Quartile, less when an ECI
    /// segment is needed for non-ASCII text).</summary>
    public static QrCode Encode(
        string text,
        QrEccLevel eccLevel = QrEccLevel.Medium,
        int minVersion = 1,
        int maxVersion = 40)
    {
        if (string.IsNullOrEmpty(text))
            throw new ArgumentException("QR text must not be empty.", nameof(text));
        byte[] bytes;
        try
        {
            bytes = new UTF8Encoding(false, throwOnInvalidBytes: true).GetBytes(text);
        }
        catch (EncoderFallbackException ex)
        {
            throw new ArgumentException(
                "QR text holds an unpaired surrogate and is not valid text.",
                nameof(text), ex);
        }
        return EncodeBytes(bytes, eccLevel, minVersion, maxVersion);
    }

    /// <summary>Encodes raw bytes as one byte-mode segment, with an
    /// ECI UTF-8 segment in front when any byte is non-ASCII.</summary>
    public static QrCode EncodeBytes(
        ReadOnlySpan<byte> data,
        QrEccLevel eccLevel = QrEccLevel.Medium,
        int minVersion = 1,
        int maxVersion = 40)
    {
        if (data.Length == 0)
            throw new ArgumentException("QR data must not be empty.", nameof(data));
        if (minVersion is < 1 or > 40)
            throw new ArgumentOutOfRangeException(nameof(minVersion));
        if (maxVersion is < 1 or > 40 || maxVersion < minVersion)
            throw new ArgumentOutOfRangeException(nameof(maxVersion));

        var nonAscii = false;
        foreach (var b in data)
            nonAscii |= b >= 0x80;

        for (var version = minVersion; version <= maxVersion; version++)
        {
            var neededBits = (nonAscii ? 12 : 0) + 4 +
                             (version <= 9 ? 8 : 16) + data.Length * 8;
            if (neededBits <= DataCodewords(version, eccLevel) * 8)
                return Build(data, version, eccLevel, nonAscii);
        }
        throw new InvalidOperationException(
            $"QR data of {data.Length} bytes fits no version up to " +
            $"{maxVersion} at {eccLevel} error correction " +
            $"(capacity {ByteCapacity(maxVersion, eccLevel)} bytes).");
    }

    /// <summary>Byte-mode capacity of one version at one level, for
    /// ASCII data. Non-ASCII data spends 12 more bits on the ECI
    /// segment, which can push a boundary payload one version up.</summary>
    public static int ByteCapacity(int version, QrEccLevel eccLevel)
    {
        if (version is < 1 or > 40)
            throw new ArgumentOutOfRangeException(nameof(version));
        var headerBits = 4 + (version <= 9 ? 8 : 16);
        return (DataCodewords(version, eccLevel) * 8 - headerBits) / 8;
    }

    public static int MaxByteCapacity(QrEccLevel eccLevel) =>
        ByteCapacity(40, eccLevel);

    internal static int FormatBitsFor(QrEccLevel eccLevel, int mask)
    {
        // Format information: two level bits (M=00, Q=11), three
        // mask bits, ten BCH error bits, XOR mask 0x5412.
        var data = ((eccLevel == QrEccLevel.Medium ? 0 : 3) << 3) | mask;
        var rem = data;
        for (var i = 0; i < 10; i++)
            rem = (rem << 1) ^ ((rem >> 9) * 0x537);
        return ((data << 10) | rem) ^ 0x5412;
    }

    private static int RawCodewords(int version)
    {
        // Data modules in the symbol, in codewords. The alignment
        // patterns and (from version 7) version information areas
        // are subtracted as function modules.
        var result = (16 * version + 128) * version + 64;
        if (version >= 2)
        {
            var numAlign = version / 7 + 2;
            result -= (25 * numAlign - 10) * numAlign - 55;
            if (version >= 7)
                result -= 36;
        }
        return result / 8;
    }

    private static int DataCodewords(int version, QrEccLevel eccLevel)
    {
        var e = (int)eccLevel;
        return RawCodewords(version) -
               EccCodewordsPerBlock[e][version] * NumEccBlocks[e][version];
    }

    private static QrCode Build(
        ReadOnlySpan<byte> data, int version, QrEccLevel eccLevel, bool nonAscii)
    {
        var codewords = InterleaveWithEcc(
            MakeDataCodewords(data, version, eccLevel, nonAscii),
            version, eccLevel);
        var size = version * 4 + 17;
        var modules = new bool[size, size];
        var isFunction = new bool[size, size];

        DrawFunctionPatterns(modules, isFunction, version);
        DrawFormatBits(modules, isFunction, eccLevel, mask: 0);
        if (version >= 7)
            DrawVersionBits(modules, isFunction, version);
        PlaceDataBits(modules, isFunction, codewords);

        // Every mask is tried on the data modules only, format
        // bits redrawn for that mask, and the four penalty rules
        // pick the winner. Ties keep the lower mask number.
        bool[,]? best = null;
        var bestMask = 0;
        var bestPenalty = int.MaxValue;
        for (var mask = 0; mask < 8; mask++)
        {
            var trial = (bool[,])modules.Clone();
            for (var y = 0; y < size; y++)
            for (var x = 0; x < size; x++)
            {
                if (!isFunction[y, x] && MaskApplies(mask, x, y))
                    trial[y, x] = !trial[y, x];
            }
            DrawFormatBits(trial, null, eccLevel, mask);
            var penalty = PenaltyScore(trial);
            if (penalty < bestPenalty)
            {
                bestPenalty = penalty;
                bestMask = mask;
                best = trial;
            }
        }
        return new QrCode(version, eccLevel, bestMask, best!);
    }

    private static byte[] MakeDataCodewords(
        ReadOnlySpan<byte> data, int version, QrEccLevel eccLevel, bool nonAscii)
    {
        var bits = new List<bool>();
        void Append(int value, int count)
        {
            for (var i = count - 1; i >= 0; i--)
                bits.Add(((value >> i) & 1) != 0);
        }

        if (nonAscii)
        {
            Append(0b0111, 4); // ECI mode
            Append(26, 8);     // designator 26: UTF-8
        }
        Append(0b0100, 4); // byte mode
        Append(data.Length, version <= 9 ? 8 : 16);
        foreach (var b in data)
            Append(b, 8);

        var capacityBits = DataCodewords(version, eccLevel) * 8;
        Append(0, Math.Min(4, capacityBits - bits.Count)); // terminator
        Append(0, (8 - bits.Count % 8) % 8);               // byte align
        for (var pad = 0xEC; bits.Count < capacityBits; pad ^= 0xEC ^ 0x11)
            Append(pad, 8);

        var result = new byte[bits.Count / 8];
        for (var i = 0; i < bits.Count; i++)
        {
            if (bits[i])
                result[i / 8] |= (byte)(0x80 >> (i % 8));
        }
        return result;
    }

    private static byte[] InterleaveWithEcc(
        byte[] data, int version, QrEccLevel eccLevel)
    {
        var e = (int)eccLevel;
        var numBlocks = NumEccBlocks[e][version];
        var eccPerBlock = EccCodewordsPerBlock[e][version];
        var raw = RawCodewords(version);
        var shortBlockLength = raw / numBlocks;
        var numShortBlocks = numBlocks - raw % numBlocks;
        var shortDataLength = shortBlockLength - eccPerBlock;
        var divisor = ReedSolomonDivisor(eccPerBlock);

        // Blocks are built one byte longer than the short block:
        // short blocks carry a dummy byte where long blocks carry
        // their extra data byte, so every block's ECC starts at
        // the same index and interleaving is a plain transpose
        // that skips the dummy slot.
        var blocks = new byte[numBlocks][];
        var at = 0;
        for (var i = 0; i < numBlocks; i++)
        {
            var dataLength = shortDataLength + (i < numShortBlocks ? 0 : 1);
            var block = new byte[shortBlockLength + 1];
            Array.Copy(data, at, block, 0, dataLength);
            at += dataLength;
            var ecc = ReedSolomonRemainder(
                new ReadOnlySpan<byte>(block, 0, dataLength), divisor);
            Array.Copy(ecc, 0, block, shortDataLength + 1, eccPerBlock);
            blocks[i] = block;
        }

        var result = new byte[raw];
        var written = 0;
        for (var i = 0; i < shortBlockLength + 1; i++)
        for (var j = 0; j < numBlocks; j++)
        {
            if (i == shortDataLength && j < numShortBlocks)
                continue; // the dummy slot
            result[written++] = blocks[j][i];
        }
        return result;
    }

    // Reed-Solomon over GF(256) with primitive polynomial 0x11D
    // and generator 2, the QR field.
    private static byte ReedSolomonMultiply(byte x, byte y)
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

    private static byte[] ReedSolomonDivisor(int degree)
    {
        var result = new byte[degree];
        result[degree - 1] = 1;
        var root = (byte)1;
        for (var i = 0; i < degree; i++)
        {
            for (var j = 0; j < result.Length; j++)
            {
                result[j] = ReedSolomonMultiply(result[j], root);
                if (j + 1 < result.Length)
                    result[j] ^= result[j + 1];
            }
            root = ReedSolomonMultiply(root, 0x02);
        }
        return result;
    }

    private static byte[] ReedSolomonRemainder(
        ReadOnlySpan<byte> data, byte[] divisor)
    {
        var result = new byte[divisor.Length];
        foreach (var b in data)
        {
            var factor = (byte)(b ^ result[0]);
            Array.Copy(result, 1, result, 0, result.Length - 1);
            result[^1] = 0;
            for (var i = 0; i < divisor.Length; i++)
                result[i] ^= ReedSolomonMultiply(divisor[i], factor);
        }
        return result;
    }

    private static void SetFunction(
        bool[,] modules, bool[,]? isFunction, int x, int y, bool dark)
    {
        var size = modules.GetLength(0);
        if ((uint)x >= (uint)size || (uint)y >= (uint)size)
            return;
        modules[y, x] = dark;
        if (isFunction is not null)
            isFunction[y, x] = true;
    }

    private static void DrawFunctionPatterns(
        bool[,] modules, bool[,] isFunction, int version)
    {
        var size = modules.GetLength(0);

        // Timing patterns first; finder patterns overwrite the
        // stretches they share.
        for (var i = 0; i < size; i++)
        {
            SetFunction(modules, isFunction, 6, i, i % 2 == 0);
            SetFunction(modules, isFunction, i, 6, i % 2 == 0);
        }

        // Finder patterns with their light separators: Chebyshev
        // distance 0, 1 and 3 dark, 2 and 4 light.
        foreach (var (cx, cy) in new[] { (3, 3), (size - 4, 3), (3, size - 4) })
        for (var dy = -4; dy <= 4; dy++)
        for (var dx = -4; dx <= 4; dx++)
        {
            var dist = Math.Max(Math.Abs(dx), Math.Abs(dy));
            SetFunction(modules, isFunction, cx + dx, cy + dy,
                dist != 2 && dist != 4);
        }

        // Alignment patterns everywhere except the three corners
        // the finders already own.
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
            {
                SetFunction(modules, isFunction,
                    positions[j] + dx, positions[i] + dy,
                    Math.Max(Math.Abs(dx), Math.Abs(dy)) != 1);
            }
        }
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

    private static void DrawFormatBits(
        bool[,] modules, bool[,]? isFunction, QrEccLevel eccLevel, int mask)
    {
        var size = modules.GetLength(0);
        var bits = FormatBitsFor(eccLevel, mask);
        bool Bit(int i) => ((bits >> i) & 1) != 0;

        // First copy, around the top-left finder.
        for (var i = 0; i <= 5; i++)
            SetFunction(modules, isFunction, 8, i, Bit(i));
        SetFunction(modules, isFunction, 8, 7, Bit(6));
        SetFunction(modules, isFunction, 8, 8, Bit(7));
        SetFunction(modules, isFunction, 7, 8, Bit(8));
        for (var i = 9; i < 15; i++)
            SetFunction(modules, isFunction, 14 - i, 8, Bit(i));

        // Second copy, split along the other two finders, plus
        // the always-dark module beside the bottom-left finder.
        for (var i = 0; i < 8; i++)
            SetFunction(modules, isFunction, size - 1 - i, 8, Bit(i));
        for (var i = 8; i < 15; i++)
            SetFunction(modules, isFunction, 8, size - 15 + i, Bit(i));
        SetFunction(modules, isFunction, 8, size - 8, true);
    }

    private static void DrawVersionBits(
        bool[,] modules, bool[,] isFunction, int version)
    {
        var size = modules.GetLength(0);
        var rem = version;
        for (var i = 0; i < 12; i++)
            rem = (rem << 1) ^ ((rem >> 11) * 0x1F25);
        var bits = (version << 12) | rem;
        for (var i = 0; i < 18; i++)
        {
            var dark = ((bits >> i) & 1) != 0;
            SetFunction(modules, isFunction, size - 11 + i % 3, i / 3, dark);
            SetFunction(modules, isFunction, i / 3, size - 11 + i % 3, dark);
        }
    }

    private static void PlaceDataBits(
        bool[,] modules, bool[,] isFunction, byte[] codewords)
    {
        var size = modules.GetLength(0);
        var totalBits = codewords.Length * 8;
        var bitIndex = 0;

        // Two-column zigzag from the bottom-right, upward first,
        // skipping the vertical timing column. Cells past the
        // last codeword bit are remainder modules and stay light
        // before masking.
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
                var dark = false;
                if (bitIndex < totalBits)
                {
                    dark = ((codewords[bitIndex / 8] >>
                             (7 - bitIndex % 8)) & 1) != 0;
                    bitIndex++;
                }
                modules[y, x] = dark;
            }
        }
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

    // The four mask penalty rules of the standard: long runs,
    // 2x2 blocks, finder-like patterns with a four-module light
    // run on one side, and dark/light balance.
    private static int PenaltyScore(bool[,] modules)
    {
        var size = modules.GetLength(0);
        var score = 0;

        for (var transpose = 0; transpose < 2; transpose++)
        for (var a = 0; a < size; a++)
        {
            var runColor = false;
            var runLength = 0;
            for (var b = 0; b < size; b++)
            {
                var dark = transpose == 0 ? modules[a, b] : modules[b, a];
                if (b > 0 && dark == runColor)
                {
                    runLength++;
                }
                else
                {
                    if (runLength >= 5)
                        score += 3 + runLength - 5;
                    runColor = dark;
                    runLength = 1;
                }
            }
            if (runLength >= 5)
                score += 3 + runLength - 5;
        }

        for (var y = 0; y < size - 1; y++)
        for (var x = 0; x < size - 1; x++)
        {
            var dark = modules[y, x];
            if (dark == modules[y, x + 1] &&
                dark == modules[y + 1, x] &&
                dark == modules[y + 1, x + 1])
                score += 3;
        }

        // 10111010000 and its mirror 00001011101, as bit windows.
        for (var transpose = 0; transpose < 2; transpose++)
        for (var a = 0; a < size; a++)
        {
            var window = 0;
            for (var b = 0; b < size; b++)
            {
                var dark = transpose == 0 ? modules[a, b] : modules[b, a];
                window = ((window << 1) | (dark ? 1 : 0)) & 0x7FF;
                if (b >= 10 && (window == 0b10111010000 ||
                                window == 0b00001011101))
                    score += 40;
            }
        }

        var darkCount = 0;
        foreach (var dark in modules)
        {
            if (dark)
                darkCount++;
        }
        var total = size * size;
        var k = (int)((Math.Abs(darkCount * 20L - total * 10L) +
                       total - 1) / total) - 1;
        score += k * 10;
        return score;
    }
}

/// <summary>Import-side extraction for pasted or dropped text.
/// This is not a QR decoder and does not pretend to be one: a
/// scanned code arrives here already decoded to text by whatever
/// camera road the caller owns, and a dropped file arrives as its
/// text. What this does is pull the config and subscription links
/// out of surrounding prose, markdown, quotes and chat paste, in
/// order, deduplicated, ready for the existing import road to
/// validate. Schemes match what ConfigLinkParser accepts, plus
/// http/https subscription links; a tuic link is not extracted
/// because nothing downstream can run it yet.</summary>
public static class QrImportText
{
    private const int MaxInputChars = 16 * 1024 * 1024;
    private const int MaxCandidates = 5000;

    // Longest first, so socks5 wins over socks at one position.
    private static readonly string[] Schemes =
    {
        "socks5", "vless", "vmess", "trojan", "https", "socks", "http", "ss",
        "hy2", "hysteria2",
    };

    /// <summary>Every config or subscription link in the text, in
    /// first-seen order, verbatim repeats collapsed. Empty when
    /// the text holds none. A whole-text base64 subscription body
    /// (the shape panels serve) decodes once and is scanned the
    /// same way; mixed bodies with a base64 line among plain lines
    /// stay Subscriptions.ParseBody work.</summary>
    public static IReadOnlyList<string> ExtractCandidates(string? text) =>
        Extract(text, allowBase64: true);

    /// <summary>The first link in the text, or null. The seat a
    /// single scanned or pasted link lands in.</summary>
    public static string? ExtractFirst(string? text)
    {
        var candidates = ExtractCandidates(text);
        return candidates.Count > 0 ? candidates[0] : null;
    }

    private static IReadOnlyList<string> Extract(string? text, bool allowBase64)
    {
        if (string.IsNullOrEmpty(text) || text.Length > MaxInputChars)
            return Array.Empty<string>();

        var seen = new HashSet<string>(StringComparer.Ordinal);
        var result = new List<string>();
        var searchFrom = 0;
        while (result.Count < MaxCandidates && searchFrom < text.Length)
        {
            var (start, scheme) = FindNextScheme(text, searchFrom);
            if (start < 0)
                break;
            // A scheme glued to a word character is part of a
            // longer word, not a link start: xsocks:// is junk.
            if (start > 0 && (char.IsLetterOrDigit(text[start - 1]) ||
                              text[start - 1] is '-' or '_'))
            {
                searchFrom = start + scheme.Length;
                continue;
            }
            var end = start + scheme.Length + 3;
            while (end < text.Length && !IsTerminator(text[end]))
                end++;
            var candidate = TrimCandidate(text[start..end]);
            searchFrom = Math.Max(end, start + scheme.Length);
            if (candidate.Length > scheme.Length + 3 && seen.Add(candidate))
                result.Add(candidate);
        }

        if (result.Count == 0 && allowBase64)
        {
            var decoded = TryDecodeBase64Text(text.Trim());
            if (decoded is not null &&
                decoded.Contains("://", StringComparison.Ordinal))
                return Extract(decoded, allowBase64: false);
        }
        return result;
    }

    private static (int Start, string Scheme) FindNextScheme(
        string text, int searchFrom)
    {
        var bestStart = -1;
        var bestScheme = "";
        foreach (var scheme in Schemes)
        {
            var at = text.IndexOf(
                scheme + "://", searchFrom, StringComparison.OrdinalIgnoreCase);
            if (at >= 0 && (bestStart < 0 || at < bestStart ||
                            (at == bestStart && scheme.Length > bestScheme.Length)))
            {
                bestStart = at;
                bestScheme = scheme;
            }
        }
        return (bestStart, bestScheme);
    }

    // A link in prose ends at whitespace, a quote, a backtick or
    // an angle bracket. Everything else, pipes included, can be
    // part of a panel link and stays for the import road to fix.
    private static bool IsTerminator(char c) =>
        char.IsWhiteSpace(c) || c is '"' or '\'' or '`' or '<' or '>' or '\\';

    private static string TrimCandidate(string candidate)
    {
        // Sentence punctuation and unbalanced closing brackets
        // belong to the prose around the link, not the link. A
        // balanced pair inside a remark stays.
        while (candidate.Length > 0)
        {
            var last = candidate[^1];
            if (last is '.' or ',' or ';' or ':' or '!' or '?')
            {
                candidate = candidate[..^1];
                continue;
            }
            if (last is ')' or ']' or '}')
            {
                var open = last == ')' ? '(' : last == ']' ? '[' : '{';
                if (CountOf(candidate, last) > CountOf(candidate, open))
                {
                    candidate = candidate[..^1];
                    continue;
                }
            }
            break;
        }
        return candidate;
    }

    private static int CountOf(string text, char wanted)
    {
        var count = 0;
        foreach (var c in text)
        {
            if (c == wanted)
                count++;
        }
        return count;
    }

    // Same shape as the subscription body decoder: standard
    // base64, then URL-safe, strict UTF-8 so junk never reads as
    // a body. Kept local so this file stands alone.
    private static string? TryDecodeBase64Text(string text)
    {
        if (text.Length < 20)
            return null;
        var compact = new string(text.Where(c => !char.IsWhiteSpace(c)).ToArray());
        foreach (var candidate in new[]
                 {
                     compact,
                     compact.Replace('-', '+').Replace('_', '/'),
                 })
        {
            try
            {
                var padded = candidate.PadRight(
                    (candidate.Length + 3) / 4 * 4, '=');
                var bytes = Convert.FromBase64String(padded);
                return new UTF8Encoding(false, throwOnInvalidBytes: true)
                    .GetString(bytes);
            }
            catch
            {
                // Try the next alphabet; junk stays junk.
            }
        }
        return null;
    }
}
