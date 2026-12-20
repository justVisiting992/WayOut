// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.ReleaseNotes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Release note invariants. Selection: each language gets
 * only its own note, a missing or blank wanted language
 * falls back to the other, both blank selects blank, an
 * old one-language body reads whole, and a section ends at
 * any language heading. Rendering: dashes become bullets,
 * wrapped bullet continuations join, headings, bold, code
 * and links parse, and unsafe links render as label only.
 * Cap: 12000 characters per language, not per body, holds
 * with or without headings, never splits a surrogate pair,
 * keeps only the first section of each language, and
 * truncation cannot mint a language heading. Subtitles:
 * the English subtitle reads whole and the Persian one
 * translates both sentences. scripts/check-version.sh
 * enforces the same cap and heading shape on the committed
 * note file before a release can ship.
 */
class ReleaseNotesTest {

    private val bilingual = """
        ## English

        Changes since v0.9.17-beta:

        - First fix.
        - Second **bold** fix.

        ## پارسی

        تغییرات نسبت به نسخهٔ قبلی:

        - اصلاح اول.
    """.trimIndent()

    @Test
    fun persianAppGetsPersianNoteOnly() {
        val fa = ReleaseNotes.select(bilingual, persian = true)
        assertTrue(fa.contains("اصلاح اول"))
        assertTrue(!fa.contains("First fix"))
        val en = ReleaseNotes.select(bilingual, persian = false)
        assertTrue(en.contains("First fix"))
        assertTrue(!en.contains("اصلاح"))
    }

    @Test
    fun oldOneLanguageBodyReadsWhole() {
        val old = "Changes:\n\n- A fix."
        assertEquals(old, ReleaseNotes.select(old, persian = true))
        assertEquals(old, ReleaseNotes.select(old, persian = false))
    }

    @Test
    fun missingWantedLanguageFallsBackToTheOther() {
        val onlyEn = "## English\n\n- A fix."
        assertTrue(ReleaseNotes.select(onlyEn, persian = true).contains("A fix"))
    }

    @Test
    fun dashesBecomeBulletsNotRawText() {
        val blocks = ReleaseNotes.parse("- One\n- Two\n\nPlain line.")
        assertEquals(3, blocks.size)
        assertTrue(blocks[0] is ReleaseNotes.Block.Bullet)
        assertTrue(blocks[1] is ReleaseNotes.Block.Bullet)
        assertTrue(blocks[2] is ReleaseNotes.Block.Paragraph)
    }

    @Test
    fun headingsBoldCodeAndLinksParse() {
        val blocks = ReleaseNotes.parse(
            "### Limits\n\n- **Beta.** See `licenses/` and [releases](https://github.com/justVisiting992/WayOut/releases).",
        )
        val heading = blocks[0] as ReleaseNotes.Block.Heading
        assertEquals(3, heading.level)
        val bullet = blocks[1] as ReleaseNotes.Block.Bullet
        assertTrue(bullet.segments.any { it is ReleaseNotes.Segment.Bold })
        assertTrue(bullet.segments.any { it is ReleaseNotes.Segment.Code })
        val link = bullet.segments.filterIsInstance<ReleaseNotes.Segment.Link>().single()
        assertEquals("releases", link.label)
    }

    @Test
    fun unsafeLinksRenderAsLabelOnly() {
        val segments = ReleaseNotes.inline("[tap](http://example.com) [x](https://user@example.com)")
        assertTrue(segments.none { it is ReleaseNotes.Segment.Link })
    }

    @Test
    fun wrappedBulletContinuationJoins() {
        val blocks = ReleaseNotes.parse("- A long item\n  wrapped here.\n- Next.")
        assertEquals(2, blocks.size)
        val first = blocks[0] as ReleaseNotes.Block.Bullet
        val text = first.segments.joinToString("") {
            (it as? ReleaseNotes.Segment.Text)?.text ?: ""
        }
        assertTrue(text.contains("wrapped here"))
    }

    @Test
    fun sectionEndsAtAnyLanguageHeading() {
        // A repeated heading ends the section before it,
        // whichever language it names: the second English
        // section belongs to neither note.
        val repeated = """
            ## English

            First English.

            ## پارسی

            متن پارسی.

            ## English

            Second English.
        """.trimIndent()
        assertEquals(
            "First English.",
            ReleaseNotes.select(repeated, persian = false),
        )
        assertEquals(
            "متن پارسی.",
            ReleaseNotes.select(repeated, persian = true),
        )
        // Persian first, then English, then Persian again.
        val persianFirst = """
            ## پارسی

            اول.

            ## English

            English note.

            ## پارسی

            دوم.
        """.trimIndent()
        assertEquals("اول.", ReleaseNotes.select(persianFirst, persian = true))
        assertEquals(
            "English note.",
            ReleaseNotes.select(persianFirst, persian = false),
        )
    }

    @Test
    fun blankWantedLanguageFallsBackToTheOther() {
        val blankEnglish = "## English\n\n   \n\n## پارسی\n\nمتن پارسی."
        assertEquals(
            "متن پارسی.",
            ReleaseNotes.select(blankEnglish, persian = false),
        )
        val blankPersian = "## English\n\nEnglish note.\n\n## پارسی\n\n"
        assertEquals(
            "English note.",
            ReleaseNotes.select(blankPersian, persian = true),
        )
        // A blank wanted section falls back even when a
        // repeated wanted section later carries text: the
        // first section is the note, the repeat is not.
        val blankThenRepeat =
            "## English\n\n## پارسی\n\nمتن پارسی.\n\n## English\n\nLate English."
        assertEquals(
            "متن پارسی.",
            ReleaseNotes.select(blankThenRepeat, persian = false),
        )
    }

    @Test
    fun bothLanguagesBlankSelectsBlank() {
        val blank = "## English\n\n## پارسی\n\n   "
        assertEquals("", ReleaseNotes.select(blank, persian = false))
        assertEquals("", ReleaseNotes.select(blank, persian = true))
        assertEquals("", ReleaseNotes.select("   ", persian = true))
        // Headings alone parse to no blocks: no notes card.
        assertTrue(ReleaseNotes.parse(ReleaseNotes.select(blank, true)).isEmpty())
        assertTrue(ReleaseNotes.parse("---").isEmpty())
    }

    @Test
    fun capHoldsEachLanguageAt12000() {
        // A long English note must not starve the Persian
        // note that follows it, and the other way round.
        val body = "## English\n\n" + "a".repeat(20_000) +
            "\n\n## پارسی\n\n" + "ب".repeat(20_000)
        val capped = ReleaseNotes.capPerLanguage(body)
        assertEquals(
            12_000,
            ReleaseNotes.select(capped, persian = false).length,
        )
        assertEquals(
            12_000,
            ReleaseNotes.select(capped, persian = true).length,
        )
        assertTrue(capped.contains(ReleaseNotes.ENGLISH_HEADING))
        assertTrue(capped.contains(ReleaseNotes.PERSIAN_HEADING))

        val persianFirst = "## پارسی\n\n" + "ب".repeat(20_000) +
            "\n\n## English\n\n" + "a".repeat(20_000)
        val cappedFirst = ReleaseNotes.capPerLanguage(persianFirst)
        assertEquals(
            12_000,
            ReleaseNotes.select(cappedFirst, persian = true).length,
        )
        assertEquals(
            12_000,
            ReleaseNotes.select(cappedFirst, persian = false).length,
        )
        // Body order of the two notes is kept.
        assertTrue(
            cappedFirst.indexOf(ReleaseNotes.PERSIAN_HEADING) <
                cappedFirst.indexOf(ReleaseNotes.ENGLISH_HEADING),
        )
    }

    @Test
    fun capAppliesPerLanguageNotPerBody() {
        val body = "## English\n\n" + "a".repeat(10) +
            "\n\n## پارسی\n\n" + "ب".repeat(10)
        val capped = ReleaseNotes.capPerLanguage(body, limitPerLanguage = 4)
        assertEquals("aaaa", ReleaseNotes.select(capped, persian = false))
        assertEquals("بببب", ReleaseNotes.select(capped, persian = true))
        // Short notes pass through whole.
        assertEquals(
            ReleaseNotes.select(bilingual, persian = false),
            ReleaseNotes.select(
                ReleaseNotes.capPerLanguage(bilingual),
                persian = false,
            ),
        )
        assertEquals(
            ReleaseNotes.select(bilingual, persian = true),
            ReleaseNotes.select(
                ReleaseNotes.capPerLanguage(bilingual),
                persian = true,
            ),
        )
    }

    @Test
    fun capWithoutHeadingsCapsTheWholeNote() {
        val capped = ReleaseNotes.capPerLanguage(
            "a".repeat(20_000),
        )
        assertEquals(12_000, capped.length)
        assertEquals(capped, ReleaseNotes.select(capped, persian = true))
    }

    @Test
    fun capNeverSplitsASurrogatePair() {
        // The emoji is one character in two UTF-16 units;
        // a cap landing between them drops the pair whole.
        val body = "abcd😀efgh"
        assertEquals(
            "abcd",
            ReleaseNotes.capPerLanguage(body, limitPerLanguage = 5),
        )
        assertEquals(
            "abcd😀",
            ReleaseNotes.capPerLanguage(body, limitPerLanguage = 6),
        )
        val bilingualEmoji = "## English\n\nabcd😀efgh" +
            "\n\n## پارسی\n\nابجد😀هوز"
        val capped = ReleaseNotes.capPerLanguage(
            bilingualEmoji, limitPerLanguage = 5,
        )
        val english = ReleaseNotes.select(capped, persian = false)
        val persian = ReleaseNotes.select(capped, persian = true)
        assertEquals("abcd", english)
        assertEquals("ابجد", persian)
        assertTrue(!english.last().isHighSurrogate())
        assertTrue(!persian.last().isHighSurrogate())
    }

    @Test
    fun capKeepsOnlyTheFirstSectionOfEachLanguage() {
        // Preamble and repeated sections are unreachable in
        // select, so the cap drops them and a body of
        // repeated headings stays bounded at two notes.
        val body = "preamble ".repeat(1_000) +
            "\n\n## English\n\nFirst.\n\n## English\n\n" +
            "a".repeat(20_000) +
            "\n\n## پارسی\n\nمتن."
        val capped = ReleaseNotes.capPerLanguage(body)
        assertEquals("First.", ReleaseNotes.select(capped, persian = false))
        assertEquals("متن.", ReleaseNotes.select(capped, persian = true))
        assertTrue(!capped.contains("preamble"))
        assertTrue(capped.length <= 12_000 * 2 + 64)
    }

    @Test
    fun capTruncationCannotMintALanguageHeading() {
        // Cutting "## English and more" at exactly the
        // heading text must not turn the line into a heading
        // that ends the section on the next select.
        val body = "## English\n\nintro\n## English and more text here"
        val capped = ReleaseNotes.capPerLanguage(body, limitPerLanguage = 16)
        assertEquals("intro", ReleaseNotes.select(capped, persian = false))
    }
}

/**
 * The update dialogue subtitle: its two sentences are
 * translated separately, or neither pattern matches the
 * joined string and Persian reads it in English.
 */
class L10nUpdateSubtitleTest {

    @Test
    fun englishSubtitleReadsWhole() {
        assertEquals(
            "WayOut 0.9.18-beta is on GitHub. You have 0.9.17-beta.",
            L10n.updateSubtitle("0.9.18-beta", "0.9.17-beta", L10n.ENGLISH),
        )
    }

    @Test
    fun chineseAndRussianSectionsSelectAndFallBack() {
        val body = "## English\n\nEnglish note.\n\n" +
            "## 简体中文\n\n中文说明。\n\n## Русский\n\nРусская заметка."
        assertEquals("中文说明。", ReleaseNotes.select(body, "zh"))
        assertEquals("Русская заметка.", ReleaseNotes.select(body, "ru"))
        val enFa = "## English\n\nEnglish note.\n\n## پارسی\n\nیادداشت."
        assertEquals("English note.", ReleaseNotes.select(enFa, "zh"))
        assertEquals("English note.", ReleaseNotes.select(enFa, "ru"))
    }

    @Test
    fun persianSubtitleTranslatesBothSentences() {
        assertEquals(
            "WayOut 0.9.18-beta روی GitHub منتشر شده است. " +
                "نسخهٔ شما 0.9.17-beta است.",
            L10n.updateSubtitle("0.9.18-beta", "0.9.17-beta", L10n.PERSIAN),
        )
    }

    @Test
    fun chineseAndRussianSubtitlesTranslateBothSentences() {
        assertEquals(
            "WayOut 0.9.18-beta 已发布到 GitHub。你当前是 0.9.17-beta 版。",
            L10n.updateSubtitle("0.9.18-beta", "0.9.17-beta", L10n.CHINESE),
        )
        assertEquals(
            "WayOut 0.9.18-beta уже на GitHub. У вас 0.9.17-beta.",
            L10n.updateSubtitle("0.9.18-beta", "0.9.17-beta", L10n.RUSSIAN),
        )
    }
}
