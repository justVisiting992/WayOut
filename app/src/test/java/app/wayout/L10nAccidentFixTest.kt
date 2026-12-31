// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Accident fixes 4 and 6, text side. The four Russian
 * gaming dynamic patterns once stood inside the Persian
 * pattern list, after the Persian copies of the same
 * sentences, so Persian never reached them and Russian
 * never had them: Russian gaming narration stood
 * English. The pattern lists now carry the same regexes
 * in the same order with no duplicates, long
 * explanations included, and every gaming sentence
 * translates in all three languages. Narration truth:
 * the built-in seed list has its own string, distinct
 * from the cached list it was once narrated as, and
 * saved network changes are said to apply at the next
 * connection rebuild, the serving rebuild the routing
 * preset really joins, not only at the next connection.
 * The Persian line opens in Persian, so its paragraph
 * stands right-to-left from the first word.
 */
class L10nAccidentFixTest {

    private fun l10nSource(): String {
        val candidates = listOf(
            File("src/main/java/app/wayout/L10n.kt"),
            File("app/src/main/java/app/wayout/L10n.kt"),
        )
        return candidates.first { it.exists() }.readText()
    }

    private fun patternsBetween(
        source: String,
        start: String,
        end: String,
    ): List<String> {
        val from = source.indexOf(start)
        assertTrue("missing marker $start", from >= 0)
        val to = source.indexOf(end, from + start.length)
        assertTrue("missing marker $end", to > from)
        val tripleQuoted = Regex(
            "\"\"\"(.*?)\"\"\"",
            RegexOption.DOT_MATCHES_ALL,
        )
        return tripleQuoted.findAll(source.substring(from, to))
            .map { it.groupValues[1] }
            .toList()
    }

    @Test
    fun dynamicPatternListsCarryTheSameRegexesInOrder() {
        val source = l10nSource()
        val fa = patternsBetween(
            source,
            "private val PATTERNS:",
            "private val PATTERNS_ZH",
        )
        val zh = patternsBetween(
            source,
            "private val PATTERNS_ZH",
            "private val PATTERNS_RU",
        )
        val ru = patternsBetween(
            source,
            "private val PATTERNS_RU",
            "fixed string table",
        )
        assertTrue(fa.isNotEmpty())
        assertEquals(fa, zh)
        assertEquals(fa, ru)
        assertEquals(
            "duplicate pattern in one list",
            fa.size,
            fa.toSet().size,
        )
        val gaming = listOf(
            "Trying a better WARP road: (.+), " +
                "proof within (\\d+) seconds",
            "Best WARP road: (.+)\\. WARP UDP quality " +
                "(good|fair|poor|unknown), (\\d+) ms, " +
                "(\\d+)% loss\\. Preferred protocol unchanged",
            "Best WARP road: (.+)\\. WARP UDP quality " +
                "(good|fair|poor|unknown), (\\d+) ms, " +
                "(\\d+)% loss",
            "WARP UDP quality (good|fair|poor|unknown): " +
                "(.+), (\\d+) ms, (\\d+)% loss, " +
                "jitter (\\d+) ms",
        )
        for (pattern in gaming) {
            assertTrue("gaming pattern missing: $pattern", pattern in ru)
            assertTrue("gaming pattern missing: $pattern", pattern in fa)
            assertTrue("gaming pattern missing: $pattern", pattern in zh)
        }
    }

    @Test
    fun longPatternListsCarryTheSameRegexesInOrder() {
        val source = l10nSource()
        val fa = patternsBetween(
            source,
            "private val LONG_PATTERNS:",
            "private val LONG_PATTERNS_ZH",
        )
        val zh = patternsBetween(
            source,
            "private val LONG_PATTERNS_ZH",
            "private val LONG_PATTERNS_RU",
        )
        val ru = patternsBetween(
            source,
            "private val LONG_PATTERNS_RU",
            "init {",
        )
        assertTrue(fa.isNotEmpty())
        assertEquals(fa, zh)
        assertEquals(fa, ru)
    }

    @Test
    fun gamingSentencesTranslateInEveryLanguage() {
        val trying =
            "Trying a better WARP road: MASQUE h2, " +
                "proof within 20 seconds"
        val bestKept = "Best WARP road: MASQUE h2. " +
            "WARP UDP quality good, 40 ms, 1% loss. " +
            "Preferred protocol unchanged"
        val best = "Best WARP road: MASQUE h2. " +
            "WARP UDP quality fair, 80 ms, 2% loss"
        val quality = "WARP UDP quality poor: MASQUE h2, " +
            "120 ms, 5% loss, jitter 30 ms"
        val sentences = listOf(trying, bestKept, best, quality)
        for (lang in listOf(
            L10n.PERSIAN,
            L10n.CHINESE,
            L10n.RUSSIAN,
        )) {
            for (sentence in sentences) {
                val translated = L10n.translate(sentence, lang)
                assertTrue(
                    "$lang left English standing: $sentence",
                    translated != sentence,
                )
                assertTrue(!translated.contains("Best WARP road"))
                assertTrue(!translated.contains("proof within"))
                assertTrue(!translated.contains("jitter"))
                assertTrue(!translated.contains("quality"))
            }
        }
        val ruTrying = L10n.translate(trying, L10n.RUSSIAN)
        assertTrue(ruTrying.contains("Пробуем лучшую дорогу"))
        assertTrue(ruTrying.contains("проверка в течение 20 секунд"))
        val ruBestKept = L10n.translate(bestKept, L10n.RUSSIAN)
        assertTrue(ruBestKept.contains("Лучшая дорога"))
        assertTrue(ruBestKept.contains("Качество UDP"))
        assertTrue(
            ruBestKept.contains(
                "Предпочтительный протокол не изменён",
            ),
        )
        val ruBest = L10n.translate(best, L10n.RUSSIAN)
        assertTrue(ruBest.contains("Лучшая дорога"))
        assertTrue(ruBest.contains("среднее"))
        val ruQuality = L10n.translate(quality, L10n.RUSSIAN)
        assertTrue(ruQuality.contains("Качество UDP"))
        assertTrue(ruQuality.contains("слабое"))
        assertTrue(ruQuality.contains("джиттер 30 ms"))
        assertTrue(
            L10n.translate(trying, L10n.PERSIAN)
                .contains("در حال امتحان مسیر بهتر"),
        )
        assertTrue(
            L10n.translate(bestKept, L10n.PERSIAN)
                .contains("پروتکل ترجیحی تغییر نکرد"),
        )
        assertTrue(
            L10n.translate(quality, L10n.PERSIAN)
                .contains("ضعیف"),
        )
        assertTrue(
            L10n.translate(trying, L10n.CHINESE)
                .contains("正在尝试更好的"),
        )
        assertTrue(
            L10n.translate(bestKept, L10n.CHINESE)
                .contains("偏好协议未更改"),
        )
        assertTrue(
            L10n.translate(quality, L10n.CHINESE)
                .contains("抖动 30 ms"),
        )
    }

    @Test
    fun seedListHasItsOwnTruthfulString() {
        val key = "Reading built-in list"
        val fa = L10n.table(L10n.PERSIAN)
        val zh = L10n.table(L10n.CHINESE)
        val ru = L10n.table(L10n.RUSSIAN)
        assertEquals(fa.keys, zh.keys)
        assertEquals(fa.keys, ru.keys)
        for (table in listOf(fa, zh, ru)) {
            assertTrue("seed key missing", key in table)
            assertTrue(table.getValue(key).isNotBlank())
            assertTrue(table.getValue(key) != key)
            assertTrue(
                "seed still narrated as cache",
                table.getValue(key) !=
                    table.getValue("Reading cached list"),
            )
        }
        assertTrue(fa.getValue(key).contains("داخلی"))
        assertTrue(zh.getValue(key).contains("内置"))
        assertTrue(ru.getValue(key).contains("встроенного"))
        assertEquals(key, L10n.translate(key, L10n.ENGLISH))
    }

    @Test
    fun settingsSavedNamesTheConnectionRebuild() {
        val key = "Settings saved, network changes apply " +
            "at the next connection rebuild"
        val oldKey = "Settings saved, network changes " +
            "apply on next connection"
        val fa = L10n.table(L10n.PERSIAN)
        val zh = L10n.table(L10n.CHINESE)
        val ru = L10n.table(L10n.RUSSIAN)
        for (table in listOf(fa, zh, ru)) {
            assertTrue("rebuild key missing", key in table)
            assertTrue("old next-connection key stands", oldKey !in table)
            assertTrue(table.getValue(key).isNotBlank())
            assertTrue(table.getValue(key) != key)
        }
        val faText = fa.getValue(key)
        assertTrue(faText.startsWith("تنظیمات ذخیره شد"))
        assertTrue(faText.contains("دوباره ساخته شود"))
        assertTrue(!faText.contains("اتصال بعدی"))
        assertTrue(zh.getValue(key).contains("重建连接"))
        assertTrue(ru.getValue(key).contains("пересборке соединения"))
        assertEquals(key, L10n.translate(key, L10n.ENGLISH))
    }
}
