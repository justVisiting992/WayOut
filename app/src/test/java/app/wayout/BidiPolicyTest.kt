// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Persian paragraphs with English technical tokens: every
 * Latin or digit run rides an LRI isolate so its
 * punctuation stays attached and the reading order is
 * logical (user screenshot 2026-12-25, manual bypass).
 */
class BidiPolicyTest {

    private val lri = "\u2066"
    private val pdi = "\u2069"

    private fun iso(run: String): String = lri + run + pdi

    @Test
    fun prefixListIsOneLtrRun() {
        val fa = "پیشوندها: domain: full: keyword: regexp: " +
            "geosite: geoip: ip: cidr: sni:. اگر URL یا " +
            "host:port بچسبانید، فقط هاستش خوانده می‌شود و " +
            "*.example.com زیردامنه‌ها را هم می‌گیرد. برای " +
            "دامنهٔ بین‌المللی، شکل punycode آن را بنویسید " +
            "(xn--...). خط خالی، کامنت با # و تکراری‌ها " +
            "اشکالی ندارند."
        val out = BidiPolicy.isolateLatinRuns(fa)
        assertTrue(out.contains(iso(
            "domain: full: keyword: regexp: geosite: " +
                "geoip: ip: cidr: sni:",
        )))
        // Sentence period after the list stays outside.
        assertTrue(out.contains(iso(
            "domain: full: keyword: regexp: geosite: " +
                "geoip: ip: cidr: sni:",
        ) + "."))
        assertTrue(out.contains(iso("URL")))
        assertTrue(out.contains(iso("host:port")))
        assertTrue(out.contains(iso("*.example.com")))
        assertTrue(out.contains(iso("punycode")))
        assertTrue(out.contains(iso("(xn--...)")))
        assertTrue(out.contains(iso("#")))
    }

    @Test
    fun dnsGpsRoutingTokensStayAttached() {
        assertEquals(
            iso("DNS") + " راه دور نام‌ها را حل می‌کند. " +
                iso("DNS") + " داخلی مستقیم است. حافظهٔ " +
                iso("DNS") + " پاک می‌شود. کامنت با " +
                iso("#") + " اشکالی ندارد.",
            BidiPolicy.isolateLatinRuns(
                "DNS راه دور نام‌ها را حل می‌کند. DNS داخلی " +
                    "مستقیم است. حافظهٔ DNS پاک می‌شود. " +
                    "کامنت با # اشکالی ندارد.",
            ),
        )
        assertEquals(
            iso("VPN") + " جایی را عوض می‌کند. جعل " +
                iso("GPS") + " موقعیت " + iso("GPS") +
                " گوشی را می‌برد. " + iso("WayOut") +
                " در گزینه‌ها انتخاب شود.",
            BidiPolicy.isolateLatinRuns(
                "VPN جایی را عوض می‌کند. جعل GPS موقعیت " +
                    "GPS گوشی را می‌برد. WayOut در " +
                    "گزینه‌ها انتخاب شود.",
            ),
        )
        assertEquals(
            "اسکن " + iso("Wi-Fi") + " و توقف اجباری " +
                iso("WayOut") + " ممکن است بماند؛ خاموش کنید.",
            BidiPolicy.isolateLatinRuns(
                "اسکن Wi-Fi و توقف اجباری WayOut ممکن " +
                    "است بماند؛ خاموش کنید.",
            ),
        )
        assertEquals(
            "مسیریابی و " + iso("DNS"),
            BidiPolicy.isolateLatinRuns("مسیریابی و DNS"),
        )
        assertEquals(
            iso("DNS") + " دستی",
            BidiPolicy.isolateLatinRuns("DNS دستی"),
        )
        assertEquals(
            "جعل " + iso("GPS"),
            BidiPolicy.isolateLatinRuns("جعل GPS"),
        )
    }

    @Test
    fun numbersVersionsIpsUrlsAreOneRun() {
        assertEquals(
            "پورت " + iso("11079") + " و " + iso("10819") +
                " بدون رمز.",
            BidiPolicy.isolateLatinRuns(
                "پورت 11079 و 10819 بدون رمز.",
            ),
        )
        assertEquals(
            "نسخهٔ " + iso("v0.9.19-beta") + " روی " +
                iso("GitHub") + " منتشر شده است.",
            BidiPolicy.isolateLatinRuns(
                "نسخهٔ v0.9.19-beta روی GitHub منتشر شده است.",
            ),
        )
        assertEquals(
            "نشانی " + iso("192.168.1.10") + " و " +
                iso("https://dns.example.com/dns-query") +
                " و " + iso("tcp://9.9.9.9") + " معتبر است.",
            BidiPolicy.isolateLatinRuns(
                "نشانی 192.168.1.10 و " +
                    "https://dns.example.com/dns-query و " +
                    "tcp://9.9.9.9 معتبر است.",
            ),
        )
        assertEquals(
            "حداکثر " + iso("12 MB") + " دانلود و " +
                iso("6 MB") + " آپلود، در مجموع " +
                iso("18 MB") + ".",
            BidiPolicy.isolateLatinRuns(
                "حداکثر 12 MB دانلود و 6 MB آپلود، در " +
                    "مجموع 18 MB.",
            ),
        )
        assertEquals(
            "عرض از " + iso("-90") + " تا " + iso("90") +
                " و طول از " + iso("-180") + " تا " +
                iso("180") + ".",
            BidiPolicy.isolateLatinRuns(
                "عرض از -90 تا 90 و طول از -180 تا 180.",
            ),
        )
        assertEquals(
            "ایران " + iso("(FDeghy)") + " و جهانی " +
                iso("(Loyalsoldier)"),
            BidiPolicy.isolateLatinRuns(
                "ایران (FDeghy) و جهانی (Loyalsoldier)",
            ),
        )
    }

    @Test
    fun purePersianAndExistingIsolatesUntouched() {
        val fa = "خط‌های نامعتبر را درست کنید."
        assertEquals(fa, BidiPolicy.isolateLatinRuns(fa))
        val once = BidiPolicy.isolateLatinRuns(
            "جعل GPS و DNS دستی و domain: full:",
        )
        assertEquals(once, BidiPolicy.isolateLatinRuns(once))
        val counter = "\u2066۱۲٫۵\u2069"
        assertEquals(
            counter + " " + iso("MB"),
            BidiPolicy.isolateLatinRuns(counter + " MB"),
        )
    }

    @Test
    fun updatersAnnouncementAndSpeedServerKeepIsolates() {
        val candidates = listOf(
            File("src/main/java/app/wayout/MainActivity.kt"),
            File("app/src/main/java/app/wayout/MainActivity.kt"),
        )
        val main = candidates.first { it.exists() }.readText()
        // Connections value updaters rewrite with the same
        // isolates the first paint stood.
        assertTrue(main.contains("L10n.isolateRtl("))
        assertTrue(main.contains("latest.activeCount)"))
        // A remote announcement title and the speed test
        // server parts ride isolates at their seams.
        assertTrue(main.contains("BidiPolicy.isolateLatinRuns(title)"))
        assertTrue(main.contains("joinToString(\" · \") { L10n.isolate(it) }"))
        assertTrue(main.contains("serverView.text = L10n.isolate(chipProvider.label)"))
    }

    @Test
    fun bracketedQuotedAndGroupedTokensStayAttached() {
        assertEquals(
            "نشانی " + iso("[::1]") + " و " + iso("[fe80::1]") +
                " و " + iso("\u00abGitHub\u00bb") + " و " +
                iso("1,000") + " مورد.",
            BidiPolicy.isolateLatinRuns(
                "نشانی [::1] و [fe80::1] و \u00abGitHub\u00bb و " +
                    "1,000 مورد.",
            ),
        )
        // Already isolated values never double wrap.
        val once = BidiPolicy.isolate("example.com")
        assertEquals(once, BidiPolicy.isolate(once))
        val rtlOnce = BidiPolicy.isolateRtl("راه دور: Cloudflare")
        assertEquals(rtlOnce, BidiPolicy.isolateRtl(rtlOnce))
    }

    @Test
    fun dynamicValueIsolates() {
        assertEquals("\u2068example.com\u2069", BidiPolicy.isolate("example.com"))
        assertEquals("\u2068هلند\u2069", BidiPolicy.isolate("هلند"))
        assertEquals("", BidiPolicy.isolate(""))
        assertEquals(
            "\u2067راه دور: Cloudflare\u2069",
            BidiPolicy.isolateRtl("راه دور: Cloudflare"),
        )
    }
}
