// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
// Upgrade-safe stored-state reads, the Windows shape of Android
// PrefsGuard.kt. On Android a wrong-typed preference throws
// ClassCastException and crash-loops every launch; here a
// wrong-typed JSON field makes a whole-file deserialize throw,
// and the standing choices of every other field fall with it.
// These helpers treat a wrong-typed value as absent: the caller
// drops that one key so the next write stores the current type,
// the default stands for this read, and every right-typed value
// survives the update untouched. Store version and shape
// judgment is pure: a file written by a newer build, or a shape
// this build cannot read whole, is refused by name and must
// never be overwritten by an empty state, the DurableJsonFile
// discipline SavedExits and Subscriptions already ride.
using System.Text.Json;

namespace WayOut.Engine;

public static class UpgradeGuards
{
    /// <summary>Pure core, Android PrefsGuard.readOrDefault: a
    /// wrong-type read returns the default and drops the key. A
    /// failing drop never turns the read into a crash.</summary>
    public static T ReadOrDefault<T>(
        T defaultValue, Action dropKey, Func<T> read)
    {
        ArgumentNullException.ThrowIfNull(dropKey);
        ArgumentNullException.ThrowIfNull(read);
        try
        {
            return read();
        }
        catch (InvalidCastException)
        {
            try { dropKey(); } catch { /* drop is best effort */ }
            return defaultValue;
        }
    }

    // Per-field JSON reads. Absent reads as the default with
    // wrongType false: an older file missing a newer field is
    // migration, not corruption. Present with the wrong kind
    // reads as the default with wrongType true: the caller
    // drops exactly that key and keeps every other field. A
    // JSON null for a string or list field reads as absent,
    // matching Settings.Validate null handling; null for a
    // bool or number is wrong type, never a silent false or 0
    // the user did not choose... except the caller default,
    // which is the same value either way, so only the drop
    // flag differs and the stored null is cleaned on save.

    public static bool SafeBoolean(
        JsonElement root, string key, bool defaultValue,
        out bool wrongType)
    {
        wrongType = false;
        if (!TryField(root, key, out var value)) return defaultValue;
        if (value.ValueKind is JsonValueKind.True or JsonValueKind.False)
            return value.GetBoolean();
        wrongType = true;
        return defaultValue;
    }

    public static string? SafeString(
        JsonElement root, string key, string? defaultValue,
        out bool wrongType)
    {
        wrongType = false;
        if (!TryField(root, key, out var value)) return defaultValue;
        if (value.ValueKind == JsonValueKind.Null) return defaultValue;
        if (value.ValueKind == JsonValueKind.String)
            return value.GetString() ?? defaultValue;
        wrongType = true;
        return defaultValue;
    }

    public static int SafeInt(
        JsonElement root, string key, int defaultValue,
        out bool wrongType)
    {
        wrongType = false;
        if (!TryField(root, key, out var value)) return defaultValue;
        // A fractional or out-of-range number is wrong type for
        // an int field, not a truncation the user never chose.
        if (value.ValueKind == JsonValueKind.Number &&
            value.TryGetInt32(out var number))
        {
            return number;
        }
        wrongType = true;
        return defaultValue;
    }

    public static long SafeLong(
        JsonElement root, string key, long defaultValue,
        out bool wrongType)
    {
        wrongType = false;
        if (!TryField(root, key, out var value)) return defaultValue;
        if (value.ValueKind == JsonValueKind.Number &&
            value.TryGetInt64(out var number))
        {
            return number;
        }
        wrongType = true;
        return defaultValue;
    }

    public static double SafeDouble(
        JsonElement root, string key, double defaultValue,
        out bool wrongType)
    {
        wrongType = false;
        if (!TryField(root, key, out var value)) return defaultValue;
        if (value.ValueKind == JsonValueKind.Number &&
            value.TryGetDouble(out var number) &&
            double.IsFinite(number))
        {
            return number;
        }
        wrongType = true;
        return defaultValue;
    }

    /// <summary>String list field: absent or null reads as the
    /// default, a non-array is wrong type whole, and non-string
    /// items inside an array are dropped with wrongType true
    /// while the string items stand, so one torn item never
    /// takes the list with it.</summary>
    public static IReadOnlyList<string> SafeStringList(
        JsonElement root, string key,
        IReadOnlyList<string> defaultValue, out bool wrongType)
    {
        ArgumentNullException.ThrowIfNull(defaultValue);
        wrongType = false;
        if (!TryField(root, key, out var value)) return defaultValue;
        if (value.ValueKind == JsonValueKind.Null) return defaultValue;
        if (value.ValueKind != JsonValueKind.Array)
        {
            wrongType = true;
            return defaultValue;
        }
        var items = new List<string>();
        foreach (var item in value.EnumerateArray())
        {
            if (item.ValueKind == JsonValueKind.String)
                items.Add(item.GetString() ?? "");
            else
                wrongType = true;
        }
        return Array.AsReadOnly(items.ToArray());
    }

    /// <summary>
    /// The wrong-typed keys of a settings object, in the order
    /// the caller listed the expected kinds. The caller drops
    /// exactly these keys, deserializes the rest, and every
    /// standing choice survives; today one wrong field throws
    /// the whole deserialize in Settings.Load and resets all.
    /// Absent keys are never listed. A non-object root lists
    /// every key: nothing in it can be trusted field by field.
    /// </summary>
    public static IReadOnlyList<string> WrongTypedKeys(
        JsonElement root,
        IReadOnlyList<(string Key, JsonValueKind Kind)> expected)
    {
        ArgumentNullException.ThrowIfNull(expected);
        if (root.ValueKind != JsonValueKind.Object)
        {
            return Array.AsReadOnly(
                expected.Select(field => field.Key).ToArray());
        }
        var wrong = new List<string>();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        foreach (var (key, kind) in expected)
        {
            if (key is null || !seen.Add(key)) continue;
            if (!root.TryGetProperty(key, out var value)) continue;
            if (value.ValueKind == JsonValueKind.Null &&
                kind is JsonValueKind.String or JsonValueKind.Array or
                    JsonValueKind.Object)
            {
                continue;
            }
            // True and False are one bool kind to the caller.
            var matches = kind is JsonValueKind.True or JsonValueKind.False
                ? value.ValueKind is JsonValueKind.True or JsonValueKind.False
                : value.ValueKind == kind;
            if (!matches) wrong.Add(key);
        }
        return Array.AsReadOnly(wrong.ToArray());
    }

    /// <summary>
    /// The exact stored shape a settings field deserializes
    /// into. Kind alone is not enough: a fractional number
    /// for an int field, a torn item in a string list, or a
    /// non-string value in a string map all carry the right
    /// JsonValueKind and still throw the whole deserialize,
    /// taking every standing choice with it. FieldKind names
    /// the real target type so the drop list covers those.
    /// </summary>
    public enum FieldKind
    {
        Bool,
        String,
        Int,
        Long,
        Double,
        StringList,
        StringMap,
        Array,
        Object,
        Number,
        Any,
    }

    /// <summary>
    /// Wrong-typed keys against exact field shapes, in caller
    /// order, duplicates listed once. A JSON null reads as
    /// absent for string, list, map, array and object fields
    /// (the deserialize stands and Validate owns the null);
    /// null for a bool or number field is wrong type, because
    /// the deserialize throws on it. Absent keys are never
    /// listed. A non-object root lists every key.
    /// </summary>
    public static IReadOnlyList<string> WrongTypedKeys(
        JsonElement root,
        IReadOnlyList<(string Key, FieldKind Kind)> expected)
    {
        ArgumentNullException.ThrowIfNull(expected);
        var wrong = new List<string>();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        foreach (var (key, kind) in expected)
        {
            if (key is null || !seen.Add(key)) continue;
            if (root.ValueKind != JsonValueKind.Object)
            {
                wrong.Add(key);
                continue;
            }
            if (!root.TryGetProperty(key, out var value)) continue;
            if (!MatchesKind(value, kind)) wrong.Add(key);
        }
        return Array.AsReadOnly(wrong.ToArray());
    }

    private static bool MatchesKind(JsonElement value, FieldKind kind)
    {
        if (value.ValueKind == JsonValueKind.Null)
        {
            return kind is FieldKind.String or FieldKind.StringList or
                FieldKind.StringMap or FieldKind.Array or
                FieldKind.Object or FieldKind.Any;
        }
        return kind switch
        {
            FieldKind.Bool =>
                value.ValueKind is JsonValueKind.True or
                    JsonValueKind.False,
            FieldKind.String => value.ValueKind == JsonValueKind.String,
            FieldKind.Int => value.ValueKind == JsonValueKind.Number &&
                value.TryGetInt32(out _),
            FieldKind.Long => value.ValueKind == JsonValueKind.Number &&
                value.TryGetInt64(out _),
            FieldKind.Double => value.ValueKind == JsonValueKind.Number &&
                value.TryGetDouble(out var number) &&
                double.IsFinite(number),
            FieldKind.StringList =>
                value.ValueKind == JsonValueKind.Array &&
                value.EnumerateArray().All(
                    item => item.ValueKind == JsonValueKind.String),
            FieldKind.StringMap =>
                value.ValueKind == JsonValueKind.Object &&
                value.EnumerateObject().All(
                    item => item.Value.ValueKind ==
                        JsonValueKind.String),
            FieldKind.Array => value.ValueKind == JsonValueKind.Array,
            FieldKind.Object => value.ValueKind == JsonValueKind.Object,
            FieldKind.Number => value.ValueKind == JsonValueKind.Number,
            _ => true,
        };
    }

    /// <summary>Store shape verdict. Refusals mean: keep the
    /// file byte for byte, load nothing, persist nothing over
    /// it, and surface the load failure, never an empty store
    /// that the next save makes permanent.</summary>
    public enum StoreVerdict
    {
        /// <summary>Current version, readable shape.</summary>
        Accept,
        /// <summary>No version field: a legacy file from before
        /// versioning, readable shape, migration applies.</summary>
        AcceptLegacy,
        /// <summary>Version newer than this build writes: a
        /// downgrade must not flatten a newer store.</summary>
        RefuseFutureVersion,
        /// <summary>Version present but not a positive integer:
        /// the shape cannot be trusted.</summary>
        RefuseWrongVersionType,
        /// <summary>Root is not an object, or the entries field
        /// is present with the wrong kind, or required and
        /// missing.</summary>
        RefuseWrongShape,
    }

    /// <summary>
    /// Judge a stored JSON root before any field is read.
    /// currentVersion is the version this build writes (1 for
    /// SubscriptionsStore.SerializeLocked today; SavedExits
    /// writes no version, so its legacy files judge
    /// AcceptLegacy). entriesProperty names the array the
    /// store lives in ("entries", "saved"); pass null when the
    /// shape has no single entries array. allowMissingEntries
    /// keeps today's tolerant road for a legacy file with no
    /// array yet; a versioned file missing its entries array
    /// is refused even then, because a build that wrote a
    /// version also wrote the array, and its absence means
    /// the file was cut or replaced.
    /// </summary>
    public static StoreVerdict JudgeStore(
        JsonElement root, int currentVersion,
        string? entriesProperty, bool allowMissingEntries = true)
    {
        if (root.ValueKind != JsonValueKind.Object)
            return StoreVerdict.RefuseWrongShape;
        // A build that writes no positive version cannot judge
        // one; refuse rather than call every version future.
        if (currentVersion < 1)
            return StoreVerdict.RefuseWrongVersionType;
        var hasVersion = root.TryGetProperty("version", out var version);
        if (hasVersion)
        {
            if (version.ValueKind != JsonValueKind.Number ||
                !version.TryGetInt64(out var number) || number <= 0)
            {
                return StoreVerdict.RefuseWrongVersionType;
            }
            if (number > currentVersion)
                return StoreVerdict.RefuseFutureVersion;
        }
        if (entriesProperty is not null)
        {
            if (root.TryGetProperty(entriesProperty, out var entries))
            {
                if (entries.ValueKind != JsonValueKind.Array)
                    return StoreVerdict.RefuseWrongShape;
            }
            else if (hasVersion || !allowMissingEntries)
            {
                return StoreVerdict.RefuseWrongShape;
            }
        }
        return hasVersion ? StoreVerdict.Accept : StoreVerdict.AcceptLegacy;
    }

    /// <summary>True when the verdict lets the caller read
    /// fields; false means refuse whole and overwrite
    /// nothing.</summary>
    public static bool IsAccepted(StoreVerdict verdict) =>
        verdict is StoreVerdict.Accept or StoreVerdict.AcceptLegacy;

    /// <summary>
    /// Geo seed generation judgment, GeoData.ExtractSeedIfNeeded
    /// shape as a pure verdict: extract only a strictly newer
    /// bundled generation over the standing stamp; equal keeps
    /// standing (a downloaded file may have replaced the seed),
    /// older never downgrades, and a non-positive generation
    /// on either side is no generation at all.
    /// </summary>
    public enum GenerationVerdict
    {
        Extract,
        KeepStanding,
        RefuseInvalid,
    }

    public static GenerationVerdict JudgeGeneration(
        long standingGeneration, long bundledGeneration)
    {
        if (bundledGeneration <= 0) return GenerationVerdict.RefuseInvalid;
        if (standingGeneration < 0) return GenerationVerdict.RefuseInvalid;
        return bundledGeneration > standingGeneration
            ? GenerationVerdict.Extract
            : GenerationVerdict.KeepStanding;
    }

    private static bool TryField(
        JsonElement root, string key, out JsonElement value)
    {
        value = default;
        return key is not null &&
            root.ValueKind == JsonValueKind.Object &&
            root.TryGetProperty(key, out value);
    }
}
