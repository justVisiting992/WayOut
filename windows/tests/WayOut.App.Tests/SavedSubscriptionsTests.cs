// SPDX-License-Identifier: AGPL-3.0-only
// Saved exits and subscriptions store tests: the Android
// SavedExits.kt and Subscriptions.kt contracts on Windows paths.
// Every store rides a fresh temp directory; raw links in fixtures
// carry marker credentials so the masking assertions can prove
// they never reach a ToString or a detail line.
using System.Text;
using System.Text.Json.Nodes;
using WayOut.App;
using Xunit;

namespace WayOut.App.Tests;

internal static class StoreFixtures
{
    public const string Uuid = "11111111-2222-3333-4444-555555555555";

    public static string Vless(string remark = "Alpha", string host = "example.com") =>
        $"vless://{Uuid}@{host}:443?security=tls&type=tcp#{remark}";

    public static string Trojan(string remark = "Beta", string host = "node.example.org") =>
        $"trojan://s3cret-password@{host}:8443?security=tls#{remark}";

    public static string Shadowsocks(string remark = "Gamma")
    {
        var userInfo = Convert.ToBase64String(
            Encoding.UTF8.GetBytes("aes-256-gcm:ss-password"));
        return $"ss://{userInfo}@ss.example.net:8388#{remark}";
    }

    public static string Vmess(string remark = "Delta")
    {
        var json = "{\"v\":\"2\",\"ps\":\"" + remark + "\",\"add\":\"vm.example.com\"," +
                   "\"port\":\"443\",\"id\":\"" + Uuid + "\",\"aid\":\"0\"," +
                   "\"scy\":\"auto\",\"net\":\"tcp\",\"tls\":\"tls\"}";
        return "vmess://" + Convert.ToBase64String(Encoding.UTF8.GetBytes(json));
    }

    public static string Base64(string text) =>
        Convert.ToBase64String(Encoding.UTF8.GetBytes(text));
}

public abstract class StoreTestBase : IDisposable
{
    private readonly List<string> _dirs = new();

    protected string NewPath(string fileName)
    {
        var dir = Path.Combine(
            Path.GetTempPath(), "wayout-store-tests", Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(dir);
        _dirs.Add(dir);
        return Path.Combine(dir, fileName);
    }

    public void Dispose()
    {
        foreach (var dir in _dirs)
        {
            try { Directory.Delete(dir, recursive: true); }
            catch { /* temp cleanup is best effort */ }
        }
    }
}

public class SavedExitsTests : StoreTestBase
{
    [Fact]
    public void StarPersistsAndReloadsWithCleanedFields()
    {
        var path = NewPath("saved_exits.json");
        var store = new SavedExitsStore(path);
        var raw = StoreFixtures.Vless();

        Assert.True(store.ToggleStar(new SavedExitEntry(
            "  " + raw + "  ", "  Alpha\u202E node  ", "203.0.113.7", "de")));
        Assert.True(store.IsStarred(raw));
        Assert.Single(store.Entries);
        Assert.Equal("Alpha node", store.Entries[0].Name);
        Assert.Equal("203.0.113.7", store.Entries[0].ExitIp);
        Assert.Equal("DE", store.Entries[0].Country);

        var reloaded = new SavedExitsStore(path);
        Assert.True(reloaded.IsStarred(raw));
        Assert.Equal("Alpha node", reloaded.Entries[0].Name);
    }

    [Fact]
    public void BadIpAndCountryAreDroppedNotStored()
    {
        var store = new SavedExitsStore(NewPath("saved_exits.json"));
        Assert.True(store.ToggleStar(
            StoreFixtures.Vless(), "Alpha", "999.1.1.1", "DEU"));
        Assert.Equal("", store.Entries[0].ExitIp);
        Assert.Equal("", store.Entries[0].Country);
        Assert.True(store.ToggleStar(
            StoreFixtures.Trojan(), "Beta", "2001:db8::1", "fr"));
        Assert.Equal("2001:db8::1", store.Entries[1].ExitIp);
        Assert.Equal("FR", store.Entries[1].Country);
    }

    [Fact]
    public void UnreadableAndUnsupportedLinksRefuseToStar()
    {
        var store = new SavedExitsStore(NewPath("saved_exits.json"));
        Assert.False(store.ToggleStar("not a link", "Nope"));
        Assert.False(store.ToggleStar("tuic://pass@example.com:443#Tu", "Tu"));
        Assert.False(store.ToggleStar(
            "vless://not-a-uuid@example.com:443#Bad", "Bad"));
        Assert.Empty(store.Entries);
    }

    [Fact]
    public void UnstarClearsExactPickAndPersists()
    {
        var path = NewPath("saved_exits.json");
        var store = new SavedExitsStore(path);
        var raw = StoreFixtures.Vless();
        Assert.True(store.ToggleStar(raw, "Alpha"));
        Assert.True(store.SetExactPick(raw));
        Assert.False(store.ToggleStar(raw, "Alpha"));
        Assert.False(store.IsStarred(raw));
        Assert.Null(store.ExactPickRaw);
        Assert.Null(new SavedExitsStore(path).ExactPickRaw);
    }

    [Fact]
    public void ExactPickMustBeStarredAndConsumeClearsOnce()
    {
        var path = NewPath("saved_exits.json");
        var store = new SavedExitsStore(path);
        var raw = StoreFixtures.Vless();
        Assert.False(store.SetExactPick(raw));
        Assert.True(store.ToggleStar(raw, "Alpha"));
        Assert.True(store.SetExactPick(raw));
        Assert.Equal(raw, store.ExactPickRaw);
        Assert.Equal(raw, store.ConsumeExactPick());
        Assert.Null(store.ExactPickRaw);
        Assert.Null(store.ConsumeExactPick());
        Assert.Null(new SavedExitsStore(path).ExactPickRaw);
    }

    [Fact]
    public void PinStandsUnstarredAndClearsWithNull()
    {
        var path = NewPath("saved_exits.json");
        var store = new SavedExitsStore(path);
        var raw = StoreFixtures.Trojan();
        Assert.True(store.SetPin(raw));
        Assert.Equal(raw, new SavedExitsStore(path).PinnedRaw);
        Assert.False(store.SetPin("garbage"));
        Assert.Equal(raw, store.PinnedRaw);
        Assert.True(store.SetPin(null));
        Assert.Null(store.PinnedRaw);
    }

    [Fact]
    public void RemoveByRawClearsPick()
    {
        var store = new SavedExitsStore(NewPath("saved_exits.json"));
        var raw = StoreFixtures.Vless();
        Assert.True(store.ToggleStar(raw, "Alpha"));
        Assert.True(store.SetExactPick(raw));
        Assert.True(store.Remove(raw));
        Assert.Empty(store.Entries);
        Assert.Null(store.ExactPickRaw);
        Assert.False(store.Remove(raw));
    }

    [Fact]
    public void ToStringNeverPrintsTheRawLink()
    {
        var store = new SavedExitsStore(NewPath("saved_exits.json"));
        var raw = StoreFixtures.Trojan();
        Assert.True(store.ToggleStar(raw, "Beta", "203.0.113.9", "NL"));
        Assert.True(store.SetPin(raw));
        Assert.DoesNotContain("s3cret-password", store.Entries[0].ToString());
        Assert.DoesNotContain("203.0.113.9", store.Entries[0].ToString());
        Assert.DoesNotContain("s3cret-password", store.ToString());
        Assert.DoesNotContain(raw, store.ToString());
    }

    [Fact]
    public void CorruptMainRecoversFromBackupAndKeepsCorruptCopy()
    {
        var path = NewPath("saved_exits.json");
        var store = new SavedExitsStore(path);
        var first = StoreFixtures.Vless("First", "one.example.com");
        var second = StoreFixtures.Vless("Second", "two.example.com");
        Assert.True(store.ToggleStar(first, "First"));
        Assert.True(store.ToggleStar(second, "Second"));
        // The .bak rotation holds the one-star state.
        File.WriteAllText(path, "{ torn json");

        var recovered = new SavedExitsStore(path);
        Assert.False(recovered.LoadFailed);
        Assert.Single(recovered.Entries);
        Assert.True(recovered.IsStarred(first));
        var corrupt = path + ".corrupt";
        Assert.True(File.Exists(corrupt));
        Assert.Equal("{ torn json", File.ReadAllText(corrupt));

        // Persisting after recovery must not rotate the corrupt
        // main over the good backup.
        Assert.True(recovered.ToggleStar(second, "Second"));
        var again = new SavedExitsStore(path);
        Assert.Equal(2, again.Entries.Count);
    }

    [Fact]
    public void MissingMainRecoversFromBackup()
    {
        var path = NewPath("saved_exits.json");
        var store = new SavedExitsStore(path);
        var first = StoreFixtures.Vless("First", "one.example.com");
        Assert.True(store.ToggleStar(first, "First"));
        Assert.True(store.ToggleStar(StoreFixtures.Trojan(), "Beta"));
        File.Delete(path);

        var recovered = new SavedExitsStore(path);
        Assert.Single(recovered.Entries);
        Assert.True(recovered.IsStarred(first));
    }

    [Fact]
    public void PartialFileKeepsValidEntriesAndBacksUpBeforeOverwrite()
    {
        var path = NewPath("saved_exits.json");
        var good = StoreFixtures.Vless();
        var root = new JsonObject
        {
            ["pinned"] = "",
            ["exactPick"] = StoreFixtures.Trojan(), // dangling: not starred
            ["saved"] = new JsonArray
            {
                new JsonObject
                {
                    ["raw"] = good, ["name"] = "Alpha",
                    ["ip"] = "", ["country"] = "DE",
                },
                new JsonObject
                {
                    ["raw"] = "garbage", ["name"] = "Bad",
                    ["ip"] = "", ["country"] = "",
                },
                new JsonObject
                {
                    ["raw"] = good, ["name"] = "Dupe",
                    ["ip"] = "", ["country"] = "",
                },
            },
        };
        File.WriteAllText(path, root.ToJsonString());

        var store = new SavedExitsStore(path);
        Assert.Single(store.Entries);
        Assert.Null(store.ExactPickRaw);
        Assert.True(File.Exists(path + ".corrupt"));

        Assert.True(store.ToggleStar(StoreFixtures.Trojan(), "Beta"));
        Assert.Equal(2, new SavedExitsStore(path).Entries.Count);
        Assert.True(File.Exists(path + ".corrupt"));
    }

    [Fact]
    public void BothFilesUnreadableRefusesPersistAndRetriesOnChange()
    {
        var path = NewPath("saved_exits.json");
        File.WriteAllText(path, "not json at all");
        File.WriteAllText(path + ".bak", "also not json");

        var store = new SavedExitsStore(path);
        Assert.True(store.LoadFailed);
        Assert.Empty(store.Entries);
        Assert.False(store.ToggleStar(StoreFixtures.Vless(), "Alpha"));
        Assert.Equal("not json at all", File.ReadAllText(path));
        Assert.Equal("also not json", File.ReadAllText(path + ".bak"));

        // The load retries only when the files change; a repaired
        // main file loads on the next read.
        var raw = StoreFixtures.Vless();
        var root = new JsonObject
        {
            ["pinned"] = "",
            ["exactPick"] = "",
            ["saved"] = new JsonArray
            {
                new JsonObject
                {
                    ["raw"] = raw, ["name"] = "Alpha",
                    ["ip"] = "", ["country"] = "",
                },
            },
        };
        File.WriteAllText(path, root.ToJsonString());
        Assert.False(store.LoadFailed);
        Assert.True(store.IsStarred(raw));
    }

    [Fact]
    public void EntryCapBindsNewStarsNotGrandfatheredHistory()
    {
        var path = NewPath("saved_exits.json");
        var array = new JsonArray();
        for (var i = 0; i < SavedExitsStore.MaxEntries + 1; i++)
        {
            array.Add(new JsonObject
            {
                ["raw"] = StoreFixtures.Vless($"N{i}", $"h{i}.example.com"),
                ["name"] = $"N{i}",
                ["ip"] = "",
                ["country"] = "",
            });
        }
        File.WriteAllText(path, new JsonObject
        {
            ["pinned"] = "",
            ["exactPick"] = "",
            ["saved"] = array,
        }.ToJsonString());

        var store = new SavedExitsStore(path);
        Assert.Equal(SavedExitsStore.MaxEntries + 1, store.Entries.Count);
        var fresh = StoreFixtures.Vless("Fresh", "fresh.example.com");
        Assert.False(store.ToggleStar(fresh, "Fresh"));
        // An existing grandfathered star still toggles off, and
        // the smaller store persists back whole.
        var existing = StoreFixtures.Vless("N0", "h0.example.com");
        Assert.False(store.ToggleStar(existing, "N0"));
        Assert.Equal(
            SavedExitsStore.MaxEntries,
            new SavedExitsStore(path).Entries.Count);
    }

    [Fact]
    public void NameCapsAt256WithoutSplittingSurrogates()
    {
        var store = new SavedExitsStore(NewPath("saved_exits.json"));
        var longName = new string('a', 255) + "\U0001F600" + new string('b', 50);
        Assert.True(store.ToggleStar(StoreFixtures.Vless(), longName));
        var name = store.Entries[0].Name;
        Assert.True(name.Length <= SavedExitsStore.MaxNameChars);
        Assert.False(char.IsHighSurrogate(name[^1]));
    }
}

public class SubscriptionsTests : StoreTestBase
{
    [Fact]
    public void AddManualSingleNamesFromRemarkAndDedupes()
    {
        var path = NewPath("subscriptions.json");
        var store = new SubscriptionsStore(path);
        var entry = store.AddManual(StoreFixtures.Trojan("My Node"));
        Assert.NotNull(entry);
        Assert.True(entry!.IsManual);
        Assert.True(entry.IsSingle);
        Assert.Null(entry.Url);
        Assert.Equal("My Node", entry.Name);
        Assert.Single(entry.Configs);

        var again = store.AddManual(StoreFixtures.Trojan("My Node"));
        Assert.Equal(entry.Id, again!.Id);
        Assert.Single(store.Entries);
        Assert.Single(new SubscriptionsStore(path).Entries);
    }

    [Fact]
    public void AddManualListBecomesPastedList()
    {
        var store = new SubscriptionsStore(NewPath("subscriptions.json"));
        var body = string.Join("\n",
            StoreFixtures.Vless(), StoreFixtures.Trojan(),
            StoreFixtures.Shadowsocks(), StoreFixtures.Vmess());
        var entry = store.AddManual(body);
        Assert.NotNull(entry);
        Assert.True(entry!.IsManual);
        Assert.False(entry.IsSingle);
        Assert.Equal("Pasted list", entry.Name);
        Assert.Equal(4, entry.Configs.Count);
        Assert.NotNull(entry.UpdatedUtc);
        Assert.Equal(4, store.AllConfigs().Count);
        Assert.Equal("Pasted list", SubscriptionsStore.MaskedDetail(entry));
    }

    [Fact]
    public void AddManualRefusesJunkAndUnsupportedSchemes()
    {
        var store = new SubscriptionsStore(NewPath("subscriptions.json"));
        Assert.Null(store.AddManual(""));
        Assert.Null(store.AddManual("hello world"));
        Assert.Null(store.AddManual("tuic://pass@example.com:443#Tu"));
        Assert.Null(store.AddManual("proxies:\n  - name: clash"));
        Assert.Empty(store.Entries);
    }

    [Fact]
    public void ParseBodyReadsPlainLinesCommentsAndDupes()
    {
        var vless = StoreFixtures.Vless();
        var body = "# a comment\n\n" + vless + "\n" + vless + "\n" +
                   "junk line\n" + StoreFixtures.Trojan() + "\n";
        var parsed = SubscriptionsStore.ParseBody(body);
        Assert.Equal(2, parsed.Count);
        Assert.Equal(vless, parsed[0]);
    }

    [Fact]
    public void ParseBodyReadsWrappedBase64Body()
    {
        var inner = StoreFixtures.Vless() + "\n" + StoreFixtures.Trojan();
        var wrapped = string.Join("\n",
            Enumerable.Range(0, (StoreFixtures.Base64(inner).Length + 15) / 16)
                .Select(i => StoreFixtures.Base64(inner)
                    .Substring(i * 16, Math.Min(16,
                        StoreFixtures.Base64(inner).Length - i * 16))));
        var parsed = SubscriptionsStore.ParseBody(wrapped);
        Assert.Equal(2, parsed.Count);
    }

    [Fact]
    public void ParseBodyExpandsBlobLineBesidePlainLines()
    {
        var blob = StoreFixtures.Base64(
            StoreFixtures.Trojan() + "\n" + StoreFixtures.Shadowsocks());
        var body = StoreFixtures.Vless() + "\n" + blob;
        var parsed = SubscriptionsStore.ParseBody(body);
        Assert.Equal(3, parsed.Count);
    }

    [Fact]
    public void ParseBodyCapsAtPerSubscriptionLimit()
    {
        var lines = Enumerable.Range(
                0, SubscriptionsStore.MaxConfigsPerSubscription + 5)
            .Select(i => StoreFixtures.Vless($"N{i}", $"h{i}.example.com"));
        var parsed = SubscriptionsStore.ParseBody(string.Join("\n", lines));
        Assert.Equal(SubscriptionsStore.MaxConfigsPerSubscription, parsed.Count);
    }

    [Fact]
    public void ExtractTitleReadsProfileTitleForms()
    {
        Assert.Equal("My Panel", SubscriptionsStore.ExtractTitle(
            new Dictionary<string, string>
            {
                ["Profile-Title"] = "base64:" + StoreFixtures.Base64("My Panel"),
            }));
        Assert.Equal("My Panel", SubscriptionsStore.ExtractTitle(
            new Dictionary<string, string>
            {
                ["profile-title"] = "My%20Panel",
            }));
        Assert.Equal("Plain Name", SubscriptionsStore.ExtractTitle(
            new Dictionary<string, string>
            {
                ["profile-title"] = "  Plain   Name ",
            }));
        Assert.Null(SubscriptionsStore.ExtractTitle(
            new Dictionary<string, string>()));
        Assert.Null(SubscriptionsStore.ExtractTitle(null));
    }

    [Fact]
    public void ExtractTitleReadsContentDispositionFilename()
    {
        Assert.Equal("My Panel", SubscriptionsStore.ExtractTitle(
            new Dictionary<string, string>
            {
                ["content-disposition"] =
                    "attachment; filename*=UTF-8''My%20Panel.txt",
            }));
        Assert.Equal("panel", SubscriptionsStore.ExtractTitle(
            new Dictionary<string, string>
            {
                ["Content-Disposition"] = "attachment; filename=\"panel.json\"",
            }));
    }

    [Fact]
    public void MaskedDetailHidesCredentialAndFullEndpoint()
    {
        var detail = SubscriptionsStore.MaskedDetail(StoreFixtures.Trojan());
        Assert.Equal("TROJAN · node.example.*** : 8443", detail);
        Assert.DoesNotContain("s3cret-password", detail);
        Assert.DoesNotContain("node.example.org", detail);

        var ss = SubscriptionsStore.MaskedDetail(StoreFixtures.Shadowsocks());
        Assert.DoesNotContain("ss-password", ss);
        Assert.Contains("8388", ss);

        var vmess = SubscriptionsStore.MaskedDetail(StoreFixtures.Vmess());
        Assert.DoesNotContain(StoreFixtures.Uuid, vmess);
        Assert.Contains("vm.example.***", vmess);

        Assert.Equal("Config", SubscriptionsStore.MaskedDetail("garbage"));
    }

    [Fact]
    public void AddSubscriptionStoresCacheAndDedupesByUrl()
    {
        var path = NewPath("subscriptions.json");
        var store = new SubscriptionsStore(path);
        var url = "https://panel.example.com/sub?token=tok-secret";
        var entry = store.AddSubscription(url,
            new[] { StoreFixtures.Vless(), StoreFixtures.Trojan(), "junk" });
        Assert.NotNull(entry);
        Assert.False(entry!.IsManual);
        Assert.Equal(2, entry.Configs.Count);
        Assert.Equal("panel.example.com", entry.Name);
        Assert.NotNull(entry.UpdatedUtc);
        Assert.Equal("panel.example.com", SubscriptionsStore.MaskedDetail(entry));
        Assert.DoesNotContain("tok-secret", entry.ToString());
        Assert.DoesNotContain("tok-secret", store.ToString());

        var again = store.AddSubscription(url, new[] { StoreFixtures.Vmess() });
        Assert.Equal(entry.Id, again!.Id);
        Assert.Equal(2, again.Configs.Count);
        Assert.Single(new SubscriptionsStore(path).Entries);
    }

    [Fact]
    public void AddSubscriptionNamesFromFragmentBeforeHost()
    {
        var store = new SubscriptionsStore(NewPath("subscriptions.json"));
        var entry = store.AddSubscription(
            "https://panel.example.com/sub?token=x#My%20Panel",
            new[] { StoreFixtures.Vless() });
        Assert.Equal("My Panel", entry!.Name);
    }

    [Fact]
    public void AddSubscriptionRefusesBadUrlAndEmptyConfigs()
    {
        var store = new SubscriptionsStore(NewPath("subscriptions.json"));
        Assert.Null(store.AddSubscription(
            "ftp://panel.example.com/sub", new[] { StoreFixtures.Vless() }));
        Assert.Null(store.AddSubscription(
            "https://panel.example.com/sub", new[] { "junk" }));
        Assert.Null(store.AddSubscription(
            "https://panel.example.com/sub", null));
        Assert.Empty(store.Entries);
        Assert.True(SubscriptionsStore.IsValidSubscriptionUrl(
            "http://panel.example.com/sub"));
        Assert.False(SubscriptionsStore.IsValidSubscriptionUrl("not a url"));
    }

    [Fact]
    public void ReplaceCacheSwapsConfigsNameAndStamp()
    {
        var path = NewPath("subscriptions.json");
        var store = new SubscriptionsStore(path);
        var entry = store.AddSubscription(
            "https://panel.example.com/sub",
            new[] { StoreFixtures.Vless() })!;
        var before = entry.UpdatedUtc;

        Assert.True(store.ReplaceCache(entry.Id,
            new[] { StoreFixtures.Trojan(), StoreFixtures.Vmess() },
            "Renamed Panel"));
        var replaced = store.Entries[0];
        Assert.Equal(2, replaced.Configs.Count);
        Assert.Equal("Renamed Panel", replaced.Name);
        Assert.True(replaced.UpdatedUtc!.Value >= before!.Value);
        Assert.Equal(2, new SubscriptionsStore(path).Entries[0].Configs.Count);
    }

    [Fact]
    public void ReplaceCacheEmptyBodyKeepsOldCache()
    {
        var store = new SubscriptionsStore(NewPath("subscriptions.json"));
        var entry = store.AddSubscription(
            "https://panel.example.com/sub",
            new[] { StoreFixtures.Vless() })!;
        Assert.False(store.ReplaceCache(entry.Id, new[] { "junk" }));
        Assert.False(store.ReplaceCache(entry.Id, null));
        Assert.Single(store.Entries[0].Configs);
        Assert.False(store.ReplaceCache("unknown-id",
            new[] { StoreFixtures.Trojan() }));
    }

    [Fact]
    public void RemoveAndAllConfigsDedupeAcrossEntries()
    {
        var store = new SubscriptionsStore(NewPath("subscriptions.json"));
        var shared = StoreFixtures.Vless();
        var single = store.AddManual(shared)!;
        var sub = store.AddSubscription(
            "https://panel.example.com/sub",
            new[] { shared, StoreFixtures.Trojan() })!;
        Assert.Equal(2, store.AllConfigs().Count);

        Assert.True(store.Remove(single.Id));
        Assert.Single(store.Entries);
        Assert.Equal(2, store.AllConfigs().Count);
        Assert.False(store.Remove(single.Id));
        Assert.True(store.Remove(sub.Id));
        Assert.Empty(store.AllConfigs());
    }

    [Fact]
    public void IsStaleOnlyForUrlSubscriptions()
    {
        var store = new SubscriptionsStore(NewPath("subscriptions.json"));
        var single = store.AddManual(StoreFixtures.Vless())!;
        var sub = store.AddSubscription(
            "https://panel.example.com/sub",
            new[] { StoreFixtures.Trojan() })!;
        Assert.False(store.IsStale(single.Id, TimeSpan.Zero));
        Assert.False(store.IsStale(sub.Id, TimeSpan.FromHours(1)));
        Assert.True(store.IsStale(sub.Id, TimeSpan.FromMilliseconds(-1)));
        Assert.False(store.IsStale("unknown", TimeSpan.Zero));
    }

    private sealed class FakeFetcher : ISubscriptionFetcher
    {
        public SubscriptionFetchResult? Result;
        public Exception? Failure;
        public SubscriptionRoad? LastRoad;
        public string? LastUrl;

        public Task<SubscriptionFetchResult?> FetchAsync(
            string url, SubscriptionRoad road, CancellationToken cancellationToken)
        {
            LastUrl = url;
            LastRoad = road;
            if (Failure is not null)
                throw Failure;
            return Task.FromResult(Result);
        }
    }

    [Fact]
    public async Task RefreshDefaultsToTunnelRoadAndReplacesCache()
    {
        var store = new SubscriptionsStore(NewPath("subscriptions.json"));
        var entry = store.AddSubscription(
            "https://panel.example.com/sub?token=tok-secret",
            new[] { StoreFixtures.Vless() })!;
        var fetcher = new FakeFetcher
        {
            Result = new SubscriptionFetchResult(
                StoreFixtures.Trojan() + "\n" + StoreFixtures.Vmess(),
                new Dictionary<string, string>
                {
                    ["profile-title"] =
                        "base64:" + StoreFixtures.Base64("Fresh Panel"),
                }),
        };

        Assert.True(await store.RefreshAsync(entry.Id, fetcher));
        Assert.True(fetcher.LastRoad == SubscriptionRoad.Tunnel);
        Assert.Equal(2, store.Entries[0].Configs.Count);
        Assert.Equal("Fresh Panel", store.Entries[0].Name);
    }

    [Fact]
    public async Task RefreshFailureKeepsCacheAndNeverLeaksUrl()
    {
        var store = new SubscriptionsStore(NewPath("subscriptions.json"));
        var entry = store.AddSubscription(
            "https://panel.example.com/sub?token=tok-secret",
            new[] { StoreFixtures.Vless() })!;
        var fetcher = new FakeFetcher
        {
            Failure = new InvalidOperationException(
                "failed https://panel.example.com/sub?token=tok-secret"),
        };
        Assert.False(await store.RefreshAsync(entry.Id, fetcher));
        Assert.Single(store.Entries[0].Configs);

        var empty = new FakeFetcher
        {
            Result = new SubscriptionFetchResult(
                "no configs here", new Dictionary<string, string>()),
        };
        Assert.False(await store.RefreshAsync(entry.Id, empty));
        Assert.Single(store.Entries[0].Configs);
    }

    [Fact]
    public async Task NoFetcherRefusesInsteadOfGoingDirect()
    {
        var store = new SubscriptionsStore(NewPath("subscriptions.json"));
        var entry = store.AddSubscription(
            "https://panel.example.com/sub",
            new[] { StoreFixtures.Vless() })!;
        Assert.False(await store.RefreshAsync(entry.Id, null));
        Assert.Null(await store.AddSubscriptionAsync(
            "https://other.example.com/sub", null));
        Assert.Single(store.Entries);
    }

    [Fact]
    public async Task AddSubscriptionAsyncFetchesNamesAndRefreshesOnReAdd()
    {
        var store = new SubscriptionsStore(NewPath("subscriptions.json"));
        var fetcher = new FakeFetcher
        {
            Result = new SubscriptionFetchResult(
                StoreFixtures.Vless(),
                new Dictionary<string, string>
                {
                    ["profile-title"] = "Fetched Panel",
                }),
        };
        var entry = await store.AddSubscriptionAsync(
            "https://panel.example.com/sub", fetcher);
        Assert.NotNull(entry);
        Assert.Equal("Fetched Panel", entry!.Name);
        Assert.True(fetcher.LastRoad == SubscriptionRoad.Tunnel);

        fetcher.Result = new SubscriptionFetchResult(
            StoreFixtures.Trojan() + "\n" + StoreFixtures.Vmess(),
            new Dictionary<string, string>());
        var again = await store.AddSubscriptionAsync(
            "https://panel.example.com/sub", fetcher);
        Assert.Equal(entry.Id, again!.Id);
        Assert.Equal(2, again.Configs.Count);
        Assert.Single(store.Entries);
    }

    [Fact]
    public async Task DirectRoadOnlyWhenCallerNamesIt()
    {
        var store = new SubscriptionsStore(NewPath("subscriptions.json"));
        var fetcher = new FakeFetcher
        {
            Result = new SubscriptionFetchResult(
                StoreFixtures.Vless(), new Dictionary<string, string>()),
        };
        var entry = await store.AddSubscriptionAsync(
            "http://panel.example.com/sub", fetcher,
            SubscriptionRoad.DirectWhenEngineOff);
        Assert.NotNull(entry);
        Assert.True(fetcher.LastRoad == SubscriptionRoad.DirectWhenEngineOff);
    }

    [Fact]
    public void UrlSubscriptionDefaultsAutoUpdate720ManualNever()
    {
        var path = NewPath("subscriptions.json");
        var store = new SubscriptionsStore(path);
        var sub = store.AddSubscription(
            "https://panel.example.com/sub",
            new[] { StoreFixtures.Vless() })!;
        Assert.True(sub.IsUrlSubscription);
        Assert.True(sub.AutoUpdate);
        Assert.Equal(720, sub.UpdateIntervalMinutes);
        Assert.Equal(
            SubscriptionsStore.DefaultUpdateIntervalMinutes,
            sub.UpdateIntervalMinutes);
        Assert.Equal(sub.UpdatedUtc, sub.LastUpdatedUtc);

        var single = store.AddManual(StoreFixtures.Trojan())!;
        var list = store.AddManual(
            StoreFixtures.Shadowsocks() + "\n" +
            StoreFixtures.Vmess())!;
        Assert.False(single.AutoUpdate);
        Assert.False(list.AutoUpdate);
        Assert.False(single.IsUrlSubscription);
        Assert.False(list.IsUrlSubscription);

        var root = JsonNode.Parse(File.ReadAllText(path))!.AsObject();
        var stored = root["entries"]!.AsArray()
            .Select(node => node!.AsObject()).ToList();
        var storedSub = stored.Single(
            entry => entry["url"]!.GetValue<string>().Length > 0);
        Assert.True(storedSub["autoUpdate"]!.GetValue<bool>());
        Assert.Equal(720,
            storedSub["updateIntervalMinutes"]!.GetValue<int>());
        Assert.Equal(storedSub["fetchedAt"]!.GetValue<long>(),
            storedSub["lastUpdated"]!.GetValue<long>());
        Assert.True(storedSub["lastUpdated"]!.GetValue<long>() > 0);
        Assert.All(stored.Where(entry =>
                entry["url"]!.GetValue<string>().Length == 0),
            entry => Assert.False(
                entry["autoUpdate"]!.GetValue<bool>()));

        var reloaded = new SubscriptionsStore(path);
        Assert.True(reloaded.Entries.Single(
            entry => entry.IsUrlSubscription).AutoUpdate);
    }

    [Fact]
    public void OldEntriesMigrateToAuto720WithoutCorruptBackup()
    {
        var path = NewPath("subscriptions.json");
        var old = DateTimeOffset.UtcNow.AddHours(-13)
            .ToUnixTimeMilliseconds();
        // The pre-PattNG shape: no autoUpdate, no interval, no
        // lastUpdated anywhere in the file.
        File.WriteAllText(path, new JsonObject
        {
            ["version"] = 1,
            ["entries"] = new JsonArray
            {
                new JsonObject
                {
                    ["id"] = "old-sub", ["kind"] = "SUB",
                    ["name"] = "Old Panel",
                    ["url"] = "https://panel.example.com/sub",
                    ["raw"] = "", ["fetchedAt"] = old,
                    ["addedAt"] = old,
                    ["configs"] = new JsonArray
                        { StoreFixtures.Vless() },
                },
                new JsonObject
                {
                    ["id"] = "old-list", ["kind"] = "SUB",
                    ["name"] = "Pasted list", ["url"] = "",
                    ["raw"] = "", ["fetchedAt"] = old,
                    ["addedAt"] = old,
                    ["configs"] = new JsonArray
                        { StoreFixtures.Trojan() },
                },
                new JsonObject
                {
                    ["id"] = "old-single", ["kind"] = "SINGLE",
                    ["name"] = "Solo", ["url"] = "",
                    ["raw"] = StoreFixtures.Shadowsocks(),
                    ["fetchedAt"] = 0L, ["addedAt"] = old,
                    ["configs"] = new JsonArray(),
                },
            },
        }.ToJsonString());

        var store = new SubscriptionsStore(path);
        Assert.False(File.Exists(path + ".corrupt"));
        var sub = store.Entries.Single(e => e.Id == "old-sub");
        Assert.True(sub.AutoUpdate);
        Assert.Equal(720, sub.UpdateIntervalMinutes);
        Assert.False(store.Entries.Single(
            e => e.Id == "old-list").AutoUpdate);
        Assert.False(store.Entries.Single(
            e => e.Id == "old-single").AutoUpdate);
        // Thirteen hours past a twelve hour cadence: due, and
        // only the URL subscription is.
        Assert.Equal(new[] { "old-sub" }, store.DueAutoUpdateIds());

        Assert.True(store.SetAutoUpdate("old-sub", false));
        Assert.Empty(store.DueAutoUpdateIds());
        Assert.False(new SubscriptionsStore(path).Entries
            .Single(e => e.Id == "old-sub").AutoUpdate);
    }

    [Fact]
    public void StoredCadenceClampsAndPattngNamesRead()
    {
        var path = NewPath("subscriptions.json");
        var old = DateTimeOffset.UtcNow.AddHours(-13)
            .ToUnixTimeMilliseconds();
        File.WriteAllText(path, new JsonObject
        {
            ["version"] = 1,
            ["entries"] = new JsonArray
            {
                new JsonObject
                {
                    ["id"] = "pattng", ["kind"] = "SUB",
                    ["name"] = "Panel",
                    ["url"] = "https://panel.example.com/sub",
                    ["raw"] = "", ["fetchedAt"] = 0L,
                    ["lastUpdated"] = old,
                    ["autoUpdate"] = false,
                    // PattNG name, under the 15 minute floor.
                    ["updateInterval"] = 5,
                    ["addedAt"] = old,
                    ["configs"] = new JsonArray
                        { StoreFixtures.Vless() },
                },
                new JsonObject
                {
                    ["id"] = "huge", ["kind"] = "SUB",
                    ["name"] = "Huge",
                    ["url"] = "https://huge.example.com/sub",
                    ["raw"] = "", ["fetchedAt"] = old,
                    ["autoUpdate"] = true,
                    ["updateIntervalMinutes"] = 99999999,
                    ["addedAt"] = old,
                    ["configs"] = new JsonArray
                        { StoreFixtures.Trojan() },
                },
            },
        }.ToJsonString());

        var store = new SubscriptionsStore(path);
        var entry = store.Entries.Single(e => e.Id == "pattng");
        Assert.False(entry.AutoUpdate);
        Assert.Equal(SubscriptionsStore.MinUpdateIntervalMinutes,
            entry.UpdateIntervalMinutes);
        Assert.Equal(
            DateTimeOffset.FromUnixTimeMilliseconds(old),
            entry.LastUpdatedUtc);
        Assert.False(store.IsAutoUpdateDue("pattng"));
        Assert.True(store.SetAutoUpdate("pattng", true));
        Assert.True(store.IsAutoUpdateDue("pattng"));
        // A corrupt cadence past a year clamps, never overflows
        // the due arithmetic.
        Assert.Equal(365 * 24 * 60, store.Entries
            .Single(e => e.Id == "huge").UpdateIntervalMinutes);
        Assert.False(store.IsAutoUpdateDue("huge"));
    }

    [Fact]
    public void DueAutoUpdateIdsAreAllDueAndOnlyDue()
    {
        var store = new SubscriptionsStore(
            NewPath("subscriptions.json"));
        var first = store.AddSubscription(
            "https://one.example.com/sub",
            new[] { StoreFixtures.Vless() })!;
        var second = store.AddSubscription(
            "https://two.example.com/sub",
            new[] { StoreFixtures.Trojan() })!;
        var third = store.AddSubscription(
            "https://three.example.com/sub",
            new[] { StoreFixtures.Shadowsocks() })!;
        store.AddManual(StoreFixtures.Vmess() + "\n" +
                        StoreFixtures.Vless("Extra", "x.example.com"));
        Assert.True(store.SetAutoUpdate(third.Id, false));

        var fetched = first.UpdatedUtc!.Value;
        Assert.Empty(store.DueAutoUpdateIds(
            fetched.AddMinutes(719)));
        // At the cadence exactly, every auto subscription is
        // due, selected or not; the toggled off one and the
        // pasted list never are. The latest stamp bounds it:
        // the adds land milliseconds apart.
        var latest = new[] { first, second }
            .Max(entry => entry.UpdatedUtc!.Value);
        Assert.Equal(new[] { first.Id, second.Id },
            store.DueAutoUpdateIds(latest.AddMinutes(720)));
        Assert.True(store.IsAutoUpdateDue(
            second.Id, fetched.AddHours(13)));
        Assert.False(store.IsAutoUpdateDue(
            third.Id, fetched.AddHours(13)));
    }

    [Fact]
    public void SetAutoUpdateRefusesManualAndNoOpsWithoutBump()
    {
        var path = NewPath("subscriptions.json");
        var store = new SubscriptionsStore(path);
        var single = store.AddManual(StoreFixtures.Vless())!;
        var list = store.AddManual(
            StoreFixtures.Trojan() + "\n" +
            StoreFixtures.Shadowsocks())!;
        var sub = store.AddSubscription(
            "https://panel.example.com/sub",
            new[] { StoreFixtures.Vmess() })!;
        var version = store.Version;

        Assert.False(store.SetAutoUpdate(single.Id, true));
        Assert.False(store.SetAutoUpdate(list.Id, true));
        Assert.False(store.SetAutoUpdate("unknown", true));
        // Already on: success, no persist, no bump.
        Assert.True(store.SetAutoUpdate(sub.Id, true));
        Assert.Equal(version, store.Version);

        Assert.True(store.SetAutoUpdate(sub.Id, false));
        Assert.True(store.Version > version);
        Assert.False(new SubscriptionsStore(path).Entries
            .Single(e => e.Id == sub.Id).AutoUpdate);
    }

    [Fact]
    public async Task RefreshPreservesToggleAndCadence()
    {
        var store = new SubscriptionsStore(
            NewPath("subscriptions.json"));
        var entry = store.AddSubscription(
            "https://panel.example.com/sub",
            new[] { StoreFixtures.Vless() })!;
        Assert.True(store.SetAutoUpdate(entry.Id, false));
        var fetcher = new FakeFetcher
        {
            Result = new SubscriptionFetchResult(
                StoreFixtures.Trojan(),
                new Dictionary<string, string>()),
        };

        Assert.True(await store.RefreshAsync(entry.Id, fetcher));
        var refreshed = store.Entries[0];
        Assert.False(refreshed.AutoUpdate);
        Assert.Equal(720, refreshed.UpdateIntervalMinutes);
        Assert.NotNull(refreshed.LastUpdatedUtc);
        Assert.False(store.IsAutoUpdateDue(
            entry.Id, DateTimeOffset.UtcNow.AddDays(2)));

        Assert.True(store.ReplaceCache(entry.Id,
            new[] { StoreFixtures.Shadowsocks() }));
        Assert.False(store.Entries[0].AutoUpdate);
    }

    private sealed class BlockingFetcher : ISubscriptionFetcher
    {
        public readonly TaskCompletionSource<SubscriptionFetchResult?>
            Gate = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public int Calls;

        public Task<SubscriptionFetchResult?> FetchAsync(
            string url, SubscriptionRoad road,
            CancellationToken cancellationToken)
        {
            Calls++;
            return Gate.Task;
        }
    }

    [Fact]
    public async Task OneRefreshPerSubscriptionAtATime()
    {
        var store = new SubscriptionsStore(
            NewPath("subscriptions.json"));
        var entry = store.AddSubscription(
            "https://panel.example.com/sub",
            new[] { StoreFixtures.Vless() })!;
        var fetcher = new BlockingFetcher();

        var first = store.RefreshAsync(entry.Id, fetcher);
        Assert.False(await store.RefreshAsync(entry.Id, fetcher));
        Assert.Equal(1, fetcher.Calls);
        fetcher.Gate.SetResult(new SubscriptionFetchResult(
            StoreFixtures.Trojan(),
            new Dictionary<string, string>()));
        Assert.True(await first);
        Assert.Single(store.Entries[0].Configs);
    }

    [Fact]
    public void RefreshNarrationClassifiesByLayer()
    {
        Assert.Equal((StepKind.List, StepTone.Good),
            SessionStep.Classify(
                "Subscription updated: Panel (12 configs)"));
        Assert.Equal((StepKind.List, StepTone.Bad),
            SessionStep.Classify(
                "Update failed, cache kept: Panel (12 configs)"));
        Assert.Equal((StepKind.List, StepTone.Neutral),
            SessionStep.Classify("Updating subscription..."));
        Assert.Equal((StepKind.Warn, StepTone.Warn),
            SessionStep.Classify("Auto update could not be saved"));
        Assert.Equal((StepKind.Warn, StepTone.Warn),
            SessionStep.Classify(
                "That subscription has no link to update"));
    }

    [Fact]
    public void HalfHourlySweepFiresOnlyConnectedAndIdle()
    {
        Assert.Equal(30, AppController.SubscriptionSweepMinutes);
        var next = DateTimeOffset.UtcNow.AddMinutes(30);
        Assert.False(AppController.SubscriptionSweepDue(
            next.AddSeconds(-1), next, connected: true,
            sweepRunning: false));
        Assert.True(AppController.SubscriptionSweepDue(
            next, next, connected: true, sweepRunning: false));
        Assert.True(AppController.SubscriptionSweepDue(
            next.AddHours(2), next, connected: true,
            sweepRunning: false));
        Assert.False(AppController.SubscriptionSweepDue(
            next.AddHours(2), next, connected: false,
            sweepRunning: false));
        Assert.False(AppController.SubscriptionSweepDue(
            next.AddHours(2), next, connected: true,
            sweepRunning: true));
    }

    [Fact]
    public void CorruptMainRecoversAndBothCorruptRefusesPersist()
    {
        var path = NewPath("subscriptions.json");
        var store = new SubscriptionsStore(path);
        store.AddManual(StoreFixtures.Vless());
        store.AddManual(StoreFixtures.Trojan());
        File.WriteAllText(path, "{ torn");

        var recovered = new SubscriptionsStore(path);
        Assert.False(recovered.LoadFailed);
        Assert.Single(recovered.Entries);
        Assert.True(File.Exists(path + ".corrupt"));

        var brokenPath = NewPath("subscriptions.json");
        File.WriteAllText(brokenPath, "junk main");
        File.WriteAllText(brokenPath + ".bak", "junk backup");
        var broken = new SubscriptionsStore(brokenPath);
        Assert.True(broken.LoadFailed);
        Assert.Null(broken.AddManual(StoreFixtures.Vless()));
        Assert.Equal("junk main", File.ReadAllText(brokenPath));
    }

    [Fact]
    public void StoredShapeMatchesAndroidFields()
    {
        var path = NewPath("subscriptions.json");
        var store = new SubscriptionsStore(path);
        store.AddManual(StoreFixtures.Vless("Solo"));
        store.AddSubscription(
            "https://panel.example.com/sub", new[] { StoreFixtures.Trojan() });

        var root = JsonNode.Parse(File.ReadAllText(path))!.AsObject();
        Assert.Equal(1, root["version"]!.GetValue<int>());
        var entries = root["entries"]!.AsArray();
        Assert.Equal(2, entries.Count);
        var single = entries[0]!.AsObject();
        Assert.Equal("SINGLE", single["kind"]!.GetValue<string>());
        Assert.Equal(StoreFixtures.Vless("Solo"),
            single["raw"]!.GetValue<string>());
        Assert.Empty(single["configs"]!.AsArray());
        var sub = entries[1]!.AsObject();
        Assert.Equal("SUB", sub["kind"]!.GetValue<string>());
        Assert.Single(sub["configs"]!.AsArray());
        Assert.True(sub["fetchedAt"]!.GetValue<long>() > 0);
    }

    [Fact]
    public void EntryCapRefusesNewAdds()
    {
        var path = NewPath("subscriptions.json");
        var array = new JsonArray();
        for (var i = 0; i < SubscriptionsStore.MaxEntries; i++)
        {
            array.Add(new JsonObject
            {
                ["id"] = Guid.NewGuid().ToString(),
                ["kind"] = "SUB",
                ["name"] = $"Sub {i}",
                ["url"] = $"https://panel{i}.example.com/sub",
                ["raw"] = "",
                ["fetchedAt"] = 0L,
                ["addedAt"] = 0L,
                ["configs"] = new JsonArray
                {
                    StoreFixtures.Vless($"N{i}", $"h{i}.example.com"),
                },
            });
        }
        File.WriteAllText(path, new JsonObject
        {
            ["version"] = 1,
            ["entries"] = array,
        }.ToJsonString());

        var store = new SubscriptionsStore(path);
        Assert.Equal(SubscriptionsStore.MaxEntries, store.Entries.Count);
        Assert.Null(store.AddManual(StoreFixtures.Trojan()));
        Assert.Null(store.AddSubscription(
            "https://new.example.com/sub", new[] { StoreFixtures.Trojan() }));
    }
}

public class StoreVersionTests : StoreTestBase
{
    // The pool-state signature rides these versions instead of
    // copying Entries per tick: every persisted mutation must
    // bump, every refused or no-op road must not.
    [Fact]
    public void SavedVersionBumpsOnlyOnPersistedMutation()
    {
        var store = new SavedExitsStore(NewPath("saved_exits.json"));
        var raw = StoreFixtures.Vless();
        var loaded = store.Version;

        Assert.True(store.ToggleStar(raw, "Alpha", "203.0.113.7", "de"));
        Assert.True(store.Version > loaded);
        var starred = store.Version;

        Assert.True(store.SetPin(raw));
        Assert.True(store.Version > starred);
        var pinned = store.Version;

        // Same pin again and a removal that removes nothing:
        // no persist, no bump, no needless pool resync.
        Assert.True(store.SetPin(raw));
        Assert.False(store.Remove(StoreFixtures.Trojan()));
        Assert.Equal(pinned, store.Version);

        Assert.True(store.SetExactPick(raw));
        Assert.True(store.Version > pinned);
        var picked = store.Version;
        Assert.Equal(raw, store.ConsumeExactPick());
        Assert.True(store.Version > picked);
    }

    [Fact]
    public void SubscriptionsVersionBumpsOnlyOnPersistedMutation()
    {
        var store = new SubscriptionsStore(
            NewPath("subscriptions.json"));
        var loaded = store.Version;

        var single = store.AddManual(StoreFixtures.Vless());
        Assert.NotNull(single);
        Assert.True(store.Version > loaded);
        var added = store.Version;

        // The identical single returns as-is; an unknown removal
        // refuses. Neither persists, neither bumps.
        Assert.NotNull(store.AddManual(StoreFixtures.Vless()));
        Assert.False(store.Remove(Guid.NewGuid().ToString()));
        Assert.Equal(added, store.Version);

        var sub = store.AddSubscription(
            "https://panel.example.com/sub",
            new[] { StoreFixtures.Trojan() });
        Assert.NotNull(sub);
        Assert.True(store.Version > added);
        var subscribed = store.Version;

        Assert.True(store.ReplaceCache(
            sub!.Id, new[] { StoreFixtures.Shadowsocks() }));
        Assert.True(store.Version > subscribed);
        var replaced = store.Version;

        Assert.True(store.Remove(sub.Id));
        Assert.True(store.Version > replaced);
    }
}
