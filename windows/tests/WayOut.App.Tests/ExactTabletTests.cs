// SPDX-License-Identifier: AGPL-3.0-only
// Exact tablet batch contracts: pool encoding, provenance
// compare, geo validation refusal, routing config order.
using System.Text.Json.Nodes;
using WayOut.App;
using WayOut.Core;
using WayOut.Engine;
using Xunit;

namespace WayOut.App.Tests;

public class ExactTabletTests
{
    [Fact]
    public void SettingsPoolEncodingMirrorsCountry()
    {
        var settings = new Settings { PoolSelection = "DE" };
        settings.Validate();
        Assert.Equal("DE", settings.ExitCountryCode);
        settings.PoolSelection = "SAVED";
        settings.Validate();
        Assert.Equal("", settings.ExitCountryCode);
        settings.PoolSelection = "SUB:not-a-guid";
        settings.ExitCountryCode = "FR";
        settings.Validate();
        Assert.Equal("FR", settings.PoolSelection);
    }

    [Fact]
    public void SessionStepsCarryStageToneTimeAndCap()
    {
        Assert.Equal((StepKind.Entry, StepTone.Neutral),
            SessionStep.Classify("Connecting entry"));
        Assert.Equal((StepKind.List, StepTone.Neutral),
            SessionStep.Classify("Fetching list"));
        Assert.Equal((StepKind.Test, StepTone.Bad),
            SessionStep.Classify("No answering config"));
        Assert.Equal((StepKind.Proof, StepTone.Good),
            SessionStep.Classify("Exit switched"));
        Assert.Equal((StepKind.Net, StepTone.Good),
            SessionStep.Classify("Network back"));
        Assert.Equal((StepKind.State, StepTone.Good),
            SessionStep.Classify("Connected"));
        var steps = new List<SessionStep>();
        var at = DateTimeOffset.UnixEpoch;
        Assert.True(SessionStep.Append(steps, new SessionStep(
            1, at, StepKind.Entry, StepTone.Neutral, "Connecting entry")));
        Assert.False(SessionStep.Append(steps, new SessionStep(
            2, at, StepKind.Entry, StepTone.Neutral, "Connecting entry")));
        for (var i = 2; i <= 130; i++)
            SessionStep.Append(steps, new SessionStep(
                i, at, StepKind.State, StepTone.Neutral, "step " + i));
        Assert.Equal(120, steps.Count);
        Assert.Equal(11, steps[0].Id);
    }

    [Fact]
    public void UpdatePersistenceSubtitleAndPolicy()
    {
        var settings = new Settings
        {
            DismissedUpdateVersion = "  v0.9.19-beta  ",
        };
        settings.Validate();
        Assert.Equal("0.9.19-beta", settings.DismissedUpdateVersion);
        settings.DismissedUpdateVersion = new string('x', 80);
        settings.Validate();
        Assert.Equal(64, settings.DismissedUpdateVersion.Length);

        Assert.Equal(
            "WayOut 0.9.19-beta is on GitHub. You have 0.9.18-beta.",
            L10n.UpdateSubtitle("0.9.19-beta", "0.9.18-beta", L10n.English));
        Assert.Equal(
            "WayOut 0.9.19-beta روی GitHub منتشر شده است. نسخهٔ شما 0.9.18-beta است.",
            L10n.UpdateSubtitle("0.9.19-beta", "0.9.18-beta", L10n.Persian));
        Assert.Equal(
            "WayOut 0.9.19-beta 已发布到 GitHub。你当前是 0.9.18-beta 版。",
            L10n.UpdateSubtitle("0.9.19-beta", "0.9.18-beta", L10n.Chinese));
        Assert.Equal(
            "WayOut 0.9.19-beta уже на GitHub. У вас 0.9.18-beta.",
            L10n.UpdateSubtitle("0.9.19-beta", "0.9.18-beta", L10n.Russian));
        Assert.Equal("نسخهٔ 0.9.19-beta آمده است",
            L10n.VersionAvailable("0.9.19-beta", L10n.Persian));

        var release = new ReleaseInfo(
            "0.9.19-beta", "", "", Array.Empty<string>());
        Assert.False(UpdateCheck.ShouldShowAutomatic(
            release, "v0.9.19-beta", false));
        Assert.True(UpdateCheck.ShouldShowAutomatic(
            release, "0.9.18-beta", false));
        Assert.False(UpdateCheck.ShouldShowAutomatic(
            release, "", true));

        var direct = new UpdateResult(UpdateVerdict.Failed, null,
            "0.9.18-beta", "dns", UpdateFailure.DirectNetwork);
        Assert.True(direct.NoNetwork);
        Assert.Equal("GitHub could not be reached.", direct.MessageKey);
        var http = direct with { Failure = UpdateFailure.Http };
        Assert.False(http.NoNetwork);
        Assert.Equal("Update check failed.", http.MessageKey);
        var refused = direct with { Failure = UpdateFailure.Refused };
        Assert.Equal("Connect first, then check again.",
            refused.MessageKey);

        var parsed = UpdateCheck.ParseReleases(
            "[{\"tag_name\":\"v0.9.19-beta\",\"body\":\"\"," +
            "\"html_url\":\"\",\"assets\":[]}]");
        Assert.Equal("0.9.19-beta", parsed[0].Version);
    }

    [Fact]
    public void ProvenanceOfficialCompareIgnoresCaseAndSeparators()
    {
        Assert.True(Provenance.IsOfficialFingerprint(
            Provenance.OfficialCertificateSha256.ToLowerInvariant()));
        Assert.False(Provenance.IsOfficialFingerprint(
            new string('0', 64)));
        Assert.False(Provenance.IsOfficialFingerprint(null));
    }

    [Fact]
    public void BuildDisplayMirrorsAndroidCommitRow()
    {
        Assert.Equal("0.9.19-beta (abcdef012345)",
            Provenance.BuildDisplay(
                "v0.9.19-beta+ABCDEF0123456789abcdef0123456789"));
        Assert.Equal("0.9.19-beta",
            Provenance.BuildDisplay("0.9.19-beta"));
        Assert.Equal("0.9.19-beta",
            Provenance.BuildDisplay("0.9.19-beta+local"));
        Assert.Equal("0.0.0-dev",
            Provenance.BuildDisplay("0.0.0-dev+abc"));
    }

    [Fact]
    public void FirstCarrierParityIsStableAndSplit()
    {
        Assert.Equal(
            AppController.NetworkKeyParityCarrier("wifi:abc"),
            AppController.NetworkKeyParityCarrier("wifi:abc"));
        var leads = Enumerable.Range(0, 200)
            .Select(i => AppController.NetworkKeyParityCarrier(
                "net:" + i))
            .ToList();
        Assert.Contains(Carrier.H2, leads);
        Assert.Contains(Carrier.H3Stun, leads);
    }

    [Fact]
    public void GeoValidationRefusesHtmlErrorPage()
    {
        var path = Path.Combine(Path.GetTempPath(),
            "wayout-geo-test-" + Guid.NewGuid() + "-geosite.dat");
        try
        {
            File.WriteAllText(path,
                "<html>" + new string('x', 4096) + "</html>");
            Assert.False(GeoData.IsValid(path));
        }
        finally { File.Delete(path); }
    }

    [Fact]
    public void RoutingConfigKeepsSecondaryFirstAndDirectInternal()
    {
        var serving = ChainConfig.Serving(
            new ExitCandidate("test", new JsonObject
            {
                ["protocol"] = "vless",
                ["settings"] = new JsonObject
                {
                    ["vnext"] = new JsonArray
                    {
                        new JsonObject
                        {
                            ["address"] = "example.com",
                            ["port"] = 443,
                            ["users"] = new JsonArray
                            {
                                new JsonObject
                                {
                                    ["id"] =
                                        "00000000-0000-4000-8000-000000000001",
                                },
                            },
                        },
                    },
                },
            }),
            10808, SecondaryCredentials.New());
        var withLan = InboundConfig.Apply(serving,
            new LanSettings(true, true, "user", "password",
                "192.168.1.10"), 10809);
        var routed = RoutingConfig.Apply(withLan, new RoutingOptions(
            InternalInboundTags: new[] { EngineConstants.LocalInboundTag },
            Preset: RoutingPresetMode.Off,
            IncludeLanGuard: true,
            LanGuestInboundTag: RoutingRules.LanGuestInboundTag));
        var config = JsonNode.Parse(routed) as JsonObject;
        var rules = config!["routing"]!["rules"] as JsonArray;
        Assert.Equal(EngineConstants.SecondarySocksTag,
            rules![0]!["inboundTag"]![0]!.GetValue<string>());
        Assert.Equal(EngineConstants.ExitNodeTag,
            rules[0]!["outboundTag"]!.GetValue<string>());
        Assert.Contains(rules.OfType<JsonObject>(), rule =>
            rule["outboundTag"]?.GetValue<string>() ==
            RoutingRules.BlockTag);
    }
    // Android mainScale precedence: two-column always 1,
    // narrow or short 0.92 wins over tall, tall 1.05, else 1.
    [Theory]
    [InlineData(1100, 700, 1)]     // tablet landscape
    [InlineData(600, 599, 1)]      // two-column boundary
    [InlineData(1000, 900, 1)]     // two-column despite tall
    [InlineData(500, 639, 0.92)]   // short one-column
    [InlineData(420, 480, 0.92)]   // window minimum
    [InlineData(599, 500, 0.92)]   // narrow landscape
    [InlineData(359, 1000, 0.92)]  // narrow wins over tall
    [InlineData(500, 640, 1)]      // short boundary strict
    [InlineData(500, 899, 1)]      // mid portrait
    [InlineData(800, 899, 1)]      // square-ish mid
    [InlineData(500, 900, 1.05)]   // tall boundary inclusive
    [InlineData(360, 900, 1.05)]   // narrow boundary strict
    [InlineData(800, 1280, 1.05)]  // tall tablet portrait
    [InlineData(900, 900, 1.05)]   // square counts portrait
    public void MainScaleMatchesAndroidSizeClasses(
        double width, double height, double want) =>
        Assert.Equal(want, MainWindow.MainScaleFor(width, height));

    // Android SheetSession(0.5, 0.5, modal) for add
    // subscription: portrait rest is half the window, other
    // sheets 0.55, landscape every sheet stretches to the top.
    [Theory]
    [InlineData(true, 500, 900, 450)]
    [InlineData(false, 500, 900, 495)]
    [InlineData(true, 900, 900, 450)]
    [InlineData(true, 1100, 700, 663.2)]
    [InlineData(false, 1100, 700, 663.2)]
    public void SheetRestHeightMatchesAndroidFractions(
        bool modal, double width, double height, double want) =>
        Assert.Equal(want, MainWindow.SheetRestHeightFor(
            modal, width, height), 6);

    // Announcement dialogue height fits the whole message and
    // is never a fixed height: a short message takes its
    // natural height, a long one stops at the settings menu
    // height exactly (client height minus the 9.2 floating
    // margin top and bottom) and the body scrolls from there.
    // The cap never reaches the client height, so the panel
    // stays floating and never goes fullscreen, even at cap.
    [Theory]
    [InlineData(200, 700, 200)]       // short message fits whole
    [InlineData(681.6, 700, 681.6)]   // exactly at the cap
    [InlineData(900, 700, 681.6)]     // long message caps, scrolls
    [InlineData(900, 480, 461.6)]     // window minimum height
    [InlineData(0, 700, 0)]           // empty content, no height
    [InlineData(200, 18.4, 0)]        // cap floor, never negative
    [InlineData(200, 10, 0)]          // below the margins entirely
    public void DialogueHeightFitsContentCappedAtSettingsHeight(
        double natural, double clientHeight, double want)
    {
        Assert.Equal(want, MainWindow.DialogueHeightFor(
            natural, clientHeight), 6);
        Assert.True(MainWindow.DialogueHeightFor(
            natural, clientHeight) < clientHeight ||
            clientHeight <= 18.4);
    }

    // Android dynamic patterns exact: Persian digits only
    // where Android uses faNum, Chinese counts with 个,
    // Russian plural agreement on every count.
    [Theory]
    [InlineData("3 selected", "fa", "۳ برنامه انتخاب شده")]
    [InlineData("12 configs in list", "fa", "۱۲ کانفیگ در فهرست")]
    [InlineData("1 config", "fa", "۱ کانفیگ")]
    [InlineData("Show more apps (7 more)", "fa",
        "نمایش برنامه‌های بیشتر (7 تای دیگر)")]
    [InlineData("3 flagged", "fa", "3 مورد علامت خورده")]
    [InlineData("3 selected", "zh", "已选 3 个应用")]
    [InlineData("1 config", "zh", "1 个配置")]
    [InlineData("Show more apps (7 more)", "zh",
        "显示更多应用（还有 7 个）")]
    [InlineData("1 selected", "ru", "Выбрано: 1 приложение")]
    [InlineData("3 selected", "ru", "Выбрано: 3 приложения")]
    [InlineData("12 selected", "ru", "Выбрано: 12 приложений")]
    [InlineData("21 configs", "ru", "21 конфиг")]
    [InlineData("22 configs", "ru", "22 конфига")]
    [InlineData("25 configs", "ru", "25 конфигов")]
    [InlineData("111 configs in list", "ru",
        "В списке 111 конфигов")]
    [InlineData("1 flagged", "ru", "1 отметка")]
    [InlineData("4 flagged", "ru", "4 отметки")]
    [InlineData("Show more apps (7 more)", "ru",
        "Показать ещё приложения (осталось 7)")]
    [InlineData("Only the first 3 links were added", "ru",
        "Добавлены только первые 3 ссылки")]
    [InlineData("Subscription added: mine (3 configs)", "ru",
        "Подписка «mine» добавлена (3 конфига)")]
    [InlineData("Fraud score 42", "ru",
        "Оценка мошенничества: 42")]
    public void DynamicL10nMatchesAndroidPatterns(
        string text, string lang, string want) =>
        Assert.Equal(want, L10n.Translate(text, lang));

    // Windows section title rides the same table road as
    // every other section, never hardcoded English; the
    // split picker Back row and the share QR making note
    // carry their Android words in all four languages.
    [Theory]
    [InlineData("Windows", "fa", "ویندوز")]
    [InlineData("Windows", "zh", "Windows")]
    [InlineData("Windows", "ru", "Windows")]
    [InlineData("Back to settings", "fa", "برگشت به تنظیمات")]
    [InlineData("Back to settings", "zh", "返回设置")]
    [InlineData("Back to settings", "ru", "Назад к настройкам")]
    [InlineData("Making QR code", "fa", "در حال ساختن کد QR")]
    [InlineData("Making QR code", "zh", "正在生成 QR 码")]
    [InlineData("Making QR code", "ru", "Создание QR-кода")]
    public void WindowsTitleBackRowAndQrNoteAreLocalized(
        string text, string lang, string want) =>
        Assert.Equal(want, L10n.Translate(text, lang));

    // Android SUPPORTED order is the picker order:
    // Persian, English, Simplified Chinese, Russian.
    [Fact]
    public void SupportedOrderMatchesAndroidPicker() =>
        Assert.Equal(
            new[] { "fa", "en", "zh", "ru" }, L10n.Supported);

}
