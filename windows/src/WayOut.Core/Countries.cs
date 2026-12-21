// SPDX-License-Identifier: AGPL-3.0-only
namespace WayOut.Core;

/// <summary>
/// Port of the visibility half of Android Countries.kt. Fewer than 10
/// configs omits a country, 10 shows it, zero never shows. The
/// selected country stays visible below the threshold; an absent
/// selected dynamic country resurrects even at zero, without
/// duplicating a present one; a non-country selection grants no
/// exception; EU never resurrects. Counting, caching and localized
/// names stay with the caller: ordering here is by English name,
/// where Android orders by localized name, and dynamic-country names
/// come through the caller's lookup instead of Android's bundled
/// CountryNames table.
/// </summary>
public static class Countries
{
    public sealed record Country(string Code, string EnglishName);

    public static IReadOnlyList<Country> All { get; } = Array.AsReadOnly(new Country[]
    {
        new("US", "United States"),
        new("NL", "Netherlands"),
        new("DE", "Germany"),
        new("JP", "Japan"),
        new("FR", "France"),
        new("CA", "Canada"),
        new("RU", "Russia"),
        new("SG", "Singapore"),
        new("ES", "Spain"),
        new("GB", "United Kingdom"),
        new("CH", "Switzerland"),
        new("HK", "Hong Kong"),
        new("FI", "Finland"),
        new("SE", "Sweden"),
        new("PL", "Poland"),
        new("KR", "South Korea"),
        new("IL", "Israel"),
        new("IT", "Italy"),
        new("AT", "Austria"),
        new("LV", "Latvia"),
        new("AE", "UAE"),
        new("NO", "Norway"),
        new("IE", "Ireland"),
    });

    public const int MinSelectableConfigs = BrainConstants.CountryMinConfigs;

    public static Country? Of(string? code, Func<string, string?>? dynamicName = null)
    {
        if (code is null) return null;
        string upper = code.ToUpperInvariant();
        foreach (var country in All)
        {
            if (country.Code == upper) return country;
        }
        string? name = dynamicName?.Invoke(upper);
        return name is null ? null : new Country(upper, name);
    }

    public static List<(Country Country, int Count)> Visible(
        IReadOnlyList<(Country Country, int Count)> countries,
        Country? selected)
    {
        string? selectedCode = null;
        if (selected is not null)
        {
            string upper = selected.Code.ToUpperInvariant();
            if (upper.Length == 2 &&
                upper.All(it => it is >= 'A' and <= 'Z') &&
                upper != "EU")
            {
                selectedCode = upper;
            }
        }
        var shown = countries
            .Where(it => it.Count >= MinSelectableConfigs ||
                         string.Equals(it.Country.Code, selectedCode,
                             StringComparison.OrdinalIgnoreCase))
            .ToList();
        if (selected is null || selectedCode is null) return shown;
        if (countries.Any(it => string.Equals(it.Country.Code,
                selectedCode, StringComparison.OrdinalIgnoreCase)))
            return shown;
        var resurrected = (selected with { Code = selectedCode }, 0);
        int insertAt = shown.FindIndex(it =>
            string.CompareOrdinal(it.Country.EnglishName, resurrected.Item1.EnglishName) > 0);
        if (insertAt < 0) shown.Add(resurrected);
        else shown.Insert(insertAt, resurrected);
        return shown;
    }

    public static List<(Country Country, int Count)> Visible(
        IReadOnlyList<(Country Country, int Count)> countries,
        string? selectedCode,
        Func<string, string?>? dynamicName = null) =>
        Visible(countries, Of(selectedCode, dynamicName));

    /// <summary>
    /// Count source precedence, Android countedCandidates by counts:
    /// a usable cache counts and the seed is never touched, a tiny
    /// cache yields to seed counts, tiny on both sides counts neither.
    /// </summary>
    public static int CountedCandidateCount(int cacheCount, Func<int> seedCount)
    {
        if (ListSeed.IsUsableList(cacheCount)) return cacheCount;
        int seed = seedCount();
        return ListSeed.IsUsableList(seed) ? seed : 0;
    }
}
