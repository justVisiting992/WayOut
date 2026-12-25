// SPDX-License-Identifier: AGPL-3.0-only
// Manual bypass and DNS settings parity: defaults, mode
// normalization against the preset ids, the wrong-type
// upgrade drop, and the merged L10n tables (same key set,
// DNS stays DNS, validation patterns at the head road).
using System.Text.Json;
using WayOut.App;
using Xunit;

namespace WayOut.App.Tests;

public class RoutingDnsSettingsTests
{
    [Fact]
    public void FreshSettingsCarryDnsDefaults()
    {
        var settings = new Settings();
        Assert.Equal("", settings.ManualBypassText);
        Assert.Equal("auto", settings.RemoteDnsMode);
        Assert.Equal("", settings.RemoteDnsCustom);
        Assert.Equal("system", settings.DomesticDnsMode);
        Assert.Equal("", settings.DomesticDnsCustom);
    }

    [Fact]
    public void AbsentFieldsInOldFileLoadDefaults()
    {
        var settings = Settings.ParseStoredText(
            """{"RoutingEnabled":true,"SocksPort":10808}""");
        settings.Validate();
        Assert.Equal("auto", settings.RemoteDnsMode);
        Assert.Equal("system", settings.DomesticDnsMode);
        Assert.Equal("", settings.ManualBypassText);
    }

    [Theory]
    [InlineData("custom", "custom")]
    [InlineData("manual", "custom")]
    [InlineData(" Cloudflare ", "cloudflare")]
    [InlineData("nonsense", "auto")]
    [InlineData("", "auto")]
    public void RemoteModeNormalizes(string stored, string want)
    {
        var settings = new Settings { RemoteDnsMode = stored };
        settings.Validate();
        Assert.Equal(want, settings.RemoteDnsMode);
    }

    [Theory]
    [InlineData("custom", "custom")]
    [InlineData("radar", "radar")]
    [InlineData("auto", "system")]
    [InlineData("nonsense", "system")]
    public void DomesticModeNormalizes(string stored, string want)
    {
        var settings = new Settings { DomesticDnsMode = stored };
        settings.Validate();
        Assert.Equal(want, settings.DomesticDnsMode);
    }

    [Fact]
    public void InvalidManualLinesStayStored()
    {
        var settings = new Settings
        {
            ManualBypassText = "example.com\nnot a domain!!",
            RemoteDnsMode = "custom",
            RemoteDnsCustom = "tls://1.1.1.1",
        };
        settings.Validate();
        Assert.Equal("example.com\nnot a domain!!",
            settings.ManualBypassText);
        Assert.Equal("tls://1.1.1.1", settings.RemoteDnsCustom);
    }

    [Fact]
    public void WrongTypedFieldDropsAlone()
    {
        var settings = Settings.ParseStoredText(
            """{"RemoteDnsMode":42,"DomesticDnsMode":"shecan","ManualBypassText":"example.com","SocksPort":"wide","RoutingEnabled":false}""");
        settings.Validate();
        Assert.Equal("auto", settings.RemoteDnsMode);
        Assert.Equal("shecan", settings.DomesticDnsMode);
        Assert.Equal("example.com", settings.ManualBypassText);
        Assert.Equal(10808, settings.SocksPort);
        Assert.False(settings.RoutingEnabled);
    }

    [Fact]
    public void TornAndNonObjectFilesFallBackWhole()
    {
        Assert.Equal("auto",
            Settings.ParseStoredText("[1,2]").RemoteDnsMode);
        Assert.ThrowsAny<JsonException>(
            () => Settings.ParseStoredText("{torn"));
    }

    [Fact]
    public void L10nTablesCarrySameKeySet()
    {
        var fa = L10n.TableKeys(L10n.Persian).ToHashSet();
        Assert.Equal(fa, L10n.TableKeys(L10n.Chinese).ToHashSet());
        Assert.Equal(fa, L10n.TableKeys(L10n.Russian).ToHashSet());
        Assert.Contains("Routing and DNS", fa);
        Assert.Contains("Manual bypass", fa);
        Assert.Contains("Unknown app", fa);
        Assert.Contains("Process rate", fa);
    }

    [Theory]
    [InlineData("fa", "مسیریابی و DNS")]
    [InlineData("zh", "分流和 DNS")]
    [InlineData("ru", "Маршрутизация и DNS")]
    public void DnsStaysDnsInEveryLanguage(
        string lang, string want)
    {
        Assert.Equal(want, L10n.Translate("Routing and DNS", lang));
        Assert.Contains("DNS",
            L10n.Translate("Test DNS", lang));
    }

    [Theory]
    [InlineData("fa", "Invalid lines: ۲, ۵ and 3 more",
        "خط‌های نامعتبر: ۲, ۵ و ۳ تای دیگر")]
    [InlineData("zh", "Invalid lines: 2, 5 and 3 more",
        "无效行：2, 5，还有 3 行")]
    [InlineData("ru", "Invalid lines: 2, 5 and 3 more",
        "Неверные строки: 2, 5 и ещё 3")]
    [InlineData("fa", "+4 more", "+۴ تای دیگر")]
    [InlineData("zh", "3 valid entries", "3 条有效")]
    public void ValidationPatternsTranslate(
        string lang, string text, string want)
    {
        Assert.Equal(want, L10n.Translate(text, lang));
    }
}
