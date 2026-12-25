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

    private fun plainText(segments: List<ReleaseNotes.Segment>): String =
        segments.joinToString("") {
            when (it) {
                is ReleaseNotes.Segment.Text -> it.text
                is ReleaseNotes.Segment.Bold -> it.text
                is ReleaseNotes.Segment.Italic -> it.text
                is ReleaseNotes.Segment.Code -> it.text
                is ReleaseNotes.Segment.Link -> it.label
            }
        }

    @Test
    fun italicParsesWithoutEatingSnakeCaseOrMath() {
        val segments = ReleaseNotes.inline(
            "A *soft* word, _another_, and _hello_world_ here.",
        )
        assertEquals(
            listOf("soft", "another", "hello_world"),
            segments.filterIsInstance<ReleaseNotes.Segment.Italic>()
                .map { it.text },
        )
        val plain = "Set min_successful_connections and a_b_c, 2 * 3 * 4."
        val untouched = ReleaseNotes.inline(plain)
        assertTrue(untouched.none { it is ReleaseNotes.Segment.Italic })
        assertEquals(plain, plainText(untouched))
        // A star bullet needs its space: a line opening with
        // *italic* is a paragraph, and the marked bullets
        // beside it still read as bullets.
        val blocks = ReleaseNotes.parse(
            "*italic* opening\n\n* star item\n- dash item\n+ plus item",
        )
        assertTrue(blocks[0] is ReleaseNotes.Block.Paragraph)
        assertTrue(
            (blocks[0] as ReleaseNotes.Block.Paragraph).segments
                .any { it is ReleaseNotes.Segment.Italic },
        )
        assertTrue(blocks.drop(1).all { it is ReleaseNotes.Block.Bullet })
        // Marks inside code and bold stay literal words.
        val nested = ReleaseNotes.inline(
            "`**not bold**` and **bold _not italic_**",
        )
        assertEquals(
            "**not bold**",
            nested.filterIsInstance<ReleaseNotes.Segment.Code>()
                .single().text,
        )
        assertEquals(
            "bold _not italic_",
            nested.filterIsInstance<ReleaseNotes.Segment.Bold>()
                .single().text,
        )
        assertTrue(nested.none { it is ReleaseNotes.Segment.Italic })
    }

    @Test
    fun bareHttpsLinksOnlyWhenAsked() {
        val body = "See https://example.com/page."
        val plain = ReleaseNotes.inline(body)
        assertTrue(plain.none { it is ReleaseNotes.Segment.Link })
        assertEquals(body, plainText(plain))

        val linked = ReleaseNotes.inline(body, bareHttpsLinks = true)
        assertEquals(
            "https://example.com/page",
            linked.filterIsInstance<ReleaseNotes.Segment.Link>()
                .single().url,
        )
        assertEquals(body, plainText(linked))

        val wrapped = ReleaseNotes.inline(
            "Join (https://t.me/WayOut_Proxy), then _later_.",
            bareHttpsLinks = true,
        )
        assertEquals(
            "https://t.me/WayOut_Proxy",
            wrapped.filterIsInstance<ReleaseNotes.Segment.Link>()
                .single().url,
        )
        assertEquals(
            listOf("later"),
            wrapped.filterIsInstance<ReleaseNotes.Segment.Italic>()
                .map { it.text },
        )

        val unsafe = "http://example.com https://user@example.com/x " +
            "https://localhost/x"
        val rejected = ReleaseNotes.inline(unsafe, bareHttpsLinks = true)
        assertTrue(rejected.none { it is ReleaseNotes.Segment.Link })
        assertEquals(unsafe, plainText(rejected))
    }

    @Test
    fun bracketAutolinkAndImageShapesStaySafe() {
        val segments = ReleaseNotes.inline(
            "[page](https://example.com/a_(b)) " +
                "<https://example.org> ![alt words](https://example.net)",
            bareHttpsLinks = true,
        )
        assertEquals(
            listOf("https://example.com/a_(b)", "https://example.org"),
            segments.filterIsInstance<ReleaseNotes.Segment.Link>()
                .map { it.url },
        )
        assertTrue(plainText(segments).contains("alt words"))
        val unsafe = ReleaseNotes.inline(
            "<http://example.com> [tap](javascript:alert(1))",
            bareHttpsLinks = true,
        )
        assertTrue(unsafe.none { it is ReleaseNotes.Segment.Link })
        assertEquals("http://example.com tap", plainText(unsafe))
    }

    @Test
    fun htmlAndMalformedMarksStayLiteral() {
        val body = "<b>bold</b> " +
            "<a href=\"https://example.com\">tap</a> " +
            "**open *soft _also `code [x](https://example.com"
        val segments = ReleaseNotes.inline(body, bareHttpsLinks = true)
        assertTrue(segments.none { it is ReleaseNotes.Segment.Bold })
        assertTrue(segments.none { it is ReleaseNotes.Segment.Italic })
        assertTrue(segments.none { it is ReleaseNotes.Segment.Code })
        assertTrue(segments.none { it is ReleaseNotes.Segment.Link })
        assertEquals(body, plainText(segments))

        val spaced = "* spaced * and ** spaced ** and __double__"
        val untouched = ReleaseNotes.inline(spaced)
        assertTrue(untouched.none { it is ReleaseNotes.Segment.Italic })
        assertTrue(untouched.none { it is ReleaseNotes.Segment.Bold })
        assertEquals(spaced, plainText(untouched))
    }

    @Test
    fun preservedLineBreaksKeepPlainShape() {
        val body = "First line\nsecond https://example.com\n\nNew para."
        val blocks = ReleaseNotes.parse(
            body, bareHttpsLinks = true, preserveLineBreaks = true,
        )
        assertEquals(2, blocks.size)
        val first = blocks[0] as ReleaseNotes.Block.Paragraph
        assertEquals(
            "First line\nsecond https://example.com",
            plainText(first.segments),
        )
        assertEquals(
            1,
            first.segments.count { it is ReleaseNotes.Segment.Link },
        )
        // Release notes keep the markdown road: wrapped lines
        // join with a space and a bare address stays plain.
        val joined = ReleaseNotes.parse(body)
        val joinedFirst = joined[0] as ReleaseNotes.Block.Paragraph
        assertEquals(
            "First line second https://example.com",
            plainText(joinedFirst.segments),
        )
        assertTrue(
            joinedFirst.segments.none { it is ReleaseNotes.Segment.Link },
        )
    }

    @Test
    fun linkCapsBoundTheWholeBody() {
        val body = "- [one](https://example.com)\n" +
            "- https://example.org\n" +
            "- [three](https://example.net)"
        val blocks = ReleaseNotes.parse(
            body, bareHttpsLinks = true, maxLinks = 2,
        )
        val links = blocks.flatMap {
            when (it) {
                is ReleaseNotes.Block.Bullet -> it.segments
                else -> emptyList()
            }
        }.filterIsInstance<ReleaseNotes.Segment.Link>()
        assertEquals(2, links.size)
        val long = ReleaseNotes.inline(
            "[x](https://example.com/" + "a".repeat(600) + ")",
            maxLinkLength = 512,
        )
        assertTrue(long.none { it is ReleaseNotes.Segment.Link })
        assertEquals("x", plainText(long))
        // A wrapped bullet reparses whole without spending
        // its first link against the cap twice.
        val wrapped = ReleaseNotes.parse(
            "- [one](https://example.com)\n" +
                "  wrapped [two](https://example.org)",
            bareHttpsLinks = true, maxLinks = 1,
        )
        val bullet = wrapped.single() as ReleaseNotes.Block.Bullet
        assertEquals(
            listOf("one"),
            bullet.segments.filterIsInstance<ReleaseNotes.Segment.Link>()
                .map { it.label },
        )
        assertTrue(plainText(bullet.segments).contains("wrapped two"))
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
            "\u2066WayOut 0.9.18-beta\u2069 روی \u2066GitHub\u2069 منتشر شده است. " +
                "نسخهٔ شما \u20660.9.17-beta\u2069 است.",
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
