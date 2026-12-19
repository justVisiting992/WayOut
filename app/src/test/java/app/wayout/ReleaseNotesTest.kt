package app.wayout

import app.wayout.engine.ReleaseNotes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
