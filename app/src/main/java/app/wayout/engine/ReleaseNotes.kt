// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

/**
 * Release notes (user order, 2026-12-19): every release
 * carries English and Persian notes in the one file the
 * publish workflow reads verbatim as the GitHub release body
 * (docs/releases/<version>.md), under "## English" and
 * "## پارسی" headings. The app also understands "## 简体中文"
 * and "## Русский" sections when a future release carries
 * them; until then a Chinese or Russian app reads the
 * English note, never a blank card. GitHub readers see every
 * section; the app shows only the note in the app language,
 * styled by the app, never raw markdown.
 * scripts/check-version.sh refuses a release whose notes
 * file lacks the English or Persian heading, so the two
 * standing notes cannot ship missing by accident.
 *
 * The parser is markdown-lite and safe by construction: it
 * understands headings, dash, star or plus bullets, numbered items,
 * paragraphs, **bold**, `code` and [label](https://...) links,
 * and nothing else. No HTML is ever parsed; anything unknown
 * renders as plain text with its markdown marks removed where
 * they are unambiguous. Links are https only, no user info,
 * the announcements road. Pure Kotlin, no Android, so the
 * unit tests pin every rule.
 *
 * The body is remote text and is treated as untrusted even
 * though the maintainer wrote it: caps run before rendering,
 * unknown markup degrades to plain text, and only an https
 * link with a dotted host and no user info becomes tappable.
 * Sections: segment and block model, language section split
 * and [select], per-language capping, block parsing, then
 * inline parsing and the link gate. Invariant: [select] never
 * mixes the two languages, and [capPerLanguage] never lets
 * the first language starve the second.
 */
object ReleaseNotes {

    const val ENGLISH_HEADING = "## English"
    const val PERSIAN_HEADING = "## پارسی"
    const val CHINESE_HEADING = "## 简体中文"
    const val RUSSIAN_HEADING = "## Русский"

    private val HEADINGS = setOf(
        ENGLISH_HEADING, PERSIAN_HEADING, CHINESE_HEADING, RUSSIAN_HEADING,
    )

    private fun headingFor(lang: String): String = when (lang) {
        "fa" -> PERSIAN_HEADING
        "zh" -> CHINESE_HEADING
        "ru" -> RUSSIAN_HEADING
        else -> ENGLISH_HEADING
    }

    sealed interface Segment {
        data class Text(val text: String) : Segment
        data class Bold(val text: String) : Segment
        data class Code(val text: String) : Segment
        data class Link(val label: String, val url: String) : Segment
    }

    sealed interface Block {
        data class Heading(val level: Int, val segments: List<Segment>) : Block
        data class Bullet(val depth: Int, val segments: List<Segment>) : Block
        data class Numbered(val number: String, val segments: List<Segment>) : Block
        data class Paragraph(val segments: List<Segment>) : Block
    }

    /** One headed section: its language heading and raw text. */
    private data class Section(val heading: String, val text: String)

    /**
     * The headed sections in body order. Every language
     * heading ends the section before it, whichever language
     * it names, so a repeated or quoted heading can never
     * smuggle the other language, or a second copy of the
     * same one, into the note the app shows. Text before the
     * first heading belongs to no section.
     */
    private fun sections(body: String): List<Section> {
        val out = ArrayList<Section>()
        var heading: String? = null
        var text = StringBuilder()
        fun flush() {
            val current = heading ?: return
            out.add(Section(current, text.toString()))
        }
        for (line in body.replace("\r\n", "\n").replace('\r', '\n').lines()) {
            val trimmed = line.trim()
            if (trimmed in HEADINGS) {
                flush()
                heading = trimmed
                text = StringBuilder()
            } else if (heading != null) {
                if (text.isNotEmpty()) text.append('\n')
                text.append(line)
            }
        }
        flush()
        return out
    }

    /**
     * The note in the asked language. Both headings present:
     * the asked section only. The asked section missing or
     * blank: the other language's section, a note in the
     * other language beats no note. Both blank: blank, so
     * the dialogue shows no notes card at all. No headings
     * (older releases): the whole body, so pre-bilingual
     * releases still read whole.
     */
    fun select(body: String, persian: Boolean): String =
        select(body, if (persian) "fa" else "en")

    /**
     * The note in a named language: that section when present
     * and nonempty, else English, else Persian, else the
     * first nonempty section. Chinese and Russian sections
     * are honored the day a release carries them; before
     * that, those apps read English.
     */
    fun select(body: String, lang: String): String {
        val headed = sections(body)
        if (headed.isEmpty()) return body.trim()
        val order = listOf(
            headingFor(lang), ENGLISH_HEADING, PERSIAN_HEADING,
            CHINESE_HEADING, RUSSIAN_HEADING,
        ).distinct()
        for (heading in order) {
            val text = headed.firstOrNull { it.heading == heading }
                ?.text?.trim().orEmpty()
            if (text.isNotEmpty()) return text
        }
        return ""
    }

    /** The per-language cap [capPerLanguage] applies by default. */
    const val MAX_CHARS_PER_LANGUAGE = 12000

    /**
     * Bounds a release body at [limitPerLanguage] characters
     * per language, never for the body as a whole: capping
     * the whole body let a long English note, which comes
     * first, starve the Persian note out of existence before
     * [select] ever saw it. The first section of each
     * language is kept in body order, trimmed and capped;
     * the preamble and repeated sections are dropped, which
     * loses nothing the app could show, since [select] never
     * reaches them, and keeps a hostile body of repeated
     * headings bounded at two capped notes. A body with no
     * language heading is one note and caps whole. A cap
     * never splits a surrogate pair, and never leaves a
     * truncated last line standing as a language heading
     * the original line was not.
     */
    fun capPerLanguage(
        body: String,
        limitPerLanguage: Int = MAX_CHARS_PER_LANGUAGE,
    ): String {
        val limit = limitPerLanguage.coerceAtLeast(0)
        val headed = sections(body)
        if (headed.isEmpty()) return capText(body.trim(), limit)
        val kept = ArrayList<Section>()
        for (section in headed) {
            if (kept.none { it.heading == section.heading }) kept.add(section)
        }
        return kept.joinToString("\n\n") { section ->
            section.heading + "\n\n" + capText(section.text.trim(), limit)
        }
    }

    /** [text] at most [limit] chars, surrogate pair whole. */
    private fun capText(text: String, limit: Int): String {
        if (text.length <= limit) return text
        var end = limit
        // Cutting between a high and low surrogate would
        // leave half a character at the end of the note.
        if (end > 0 && text[end - 1].isHighSurrogate()) end--
        var capped = text.substring(0, end)
        // A longer line cut down to exactly a language
        // heading would end the section early on the next
        // select; the line was not a heading, so it goes.
        val lastLine = capped.substringAfterLast('\n').trim()
        if (lastLine in HEADINGS) {
            capped = capped.substringBeforeLast('\n', "").trimEnd()
        }
        return capped
    }

    /** Markdown-lite blocks. Blank lines separate; wrapped lines join. */
    fun parse(text: String): List<Block> {
        val blocks = ArrayList<Block>()
        var paragraph: StringBuilder? = null
        fun flush() {
            val p = paragraph ?: return
            val joined = p.toString().trim()
            if (joined.isNotEmpty()) blocks.add(Block.Paragraph(inline(joined)))
            paragraph = null
        }
        for (raw in text.replace("\r\n", "\n").lines()) {
            val line = raw.trimEnd()
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                flush()
                continue
            }
            // A horizontal rule is decoration, not content.
            if (trimmed.matches(Regex("(-{3,}|\\*{3,}|_{3,})"))) {
                flush()
                continue
            }
            val heading = Regex("^(#{1,6})\\s+(.*)$").find(trimmed)
            if (heading != null) {
                flush()
                blocks.add(
                    Block.Heading(
                        heading.groupValues[1].length,
                        inline(heading.groupValues[2].trim()),
                    ),
                )
                continue
            }
            val bullet = Regex("^(\\s*)[-*+]\\s+(.*)$").find(line)
            if (bullet != null) {
                flush()
                val depth = (bullet.groupValues[1].length / 2).coerceIn(0, 2)
                blocks.add(Block.Bullet(depth, inline(bullet.groupValues[2].trim())))
                continue
            }
            val numbered = Regex("^\\s*(\\d{1,3})[.)]\\s+(.*)$").find(line)
            if (numbered != null) {
                flush()
                blocks.add(
                    Block.Numbered(
                        numbered.groupValues[1],
                        inline(numbered.groupValues[2].trim()),
                    ),
                )
                continue
            }
            // A wrapped continuation line joins the open
            // paragraph, or the last bullet when the paragraph
            // is closed and the line is indented under it.
            val last = blocks.lastOrNull()
            if (paragraph == null && line.startsWith("  ") &&
                (last is Block.Bullet || last is Block.Numbered)
            ) {
                val merged = when (last) {
                    is Block.Bullet -> last.copy(
                        segments = inline(plain(last.segments) + " " + trimmed),
                    )
                    is Block.Numbered -> last.copy(
                        segments = inline(plain(last.segments) + " " + trimmed),
                    )
                    else -> last
                }
                blocks[blocks.lastIndex] = merged
                continue
            }
            val p = paragraph ?: StringBuilder().also { paragraph = it }
            if (p.isNotEmpty()) p.append(' ')
            p.append(trimmed)
        }
        flush()
        return blocks
    }

    private fun plain(segments: List<Segment>): String = segments.joinToString("") {
        when (it) {
            is Segment.Text -> it.text
            is Segment.Bold -> "**" + it.text + "**"
            is Segment.Code -> "`" + it.text + "`"
            is Segment.Link -> "[" + it.label + "](" + it.url + ")"
        }
    }

    /**
     * Inline marks: **bold**, `code`, [label](https://url).
     * Anything malformed stays literal text; a non-https or
     * user-info link renders as its label only, never tappable.
     */
    fun inline(text: String): List<Segment> {
        val out = ArrayList<Segment>()
        val plain = StringBuilder()
        fun flush() {
            if (plain.isNotEmpty()) {
                out.add(Segment.Text(plain.toString()))
                plain.setLength(0)
            }
        }
        var i = 0
        while (i < text.length) {
            when {
                text.startsWith("**", i) -> {
                    val end = text.indexOf("**", i + 2)
                    if (end > i + 2) {
                        flush()
                        out.add(Segment.Bold(text.substring(i + 2, end)))
                        i = end + 2
                    } else {
                        plain.append(text[i]); i++
                    }
                }
                text[i] == '`' -> {
                    val end = text.indexOf('`', i + 1)
                    if (end > i + 1) {
                        flush()
                        out.add(Segment.Code(text.substring(i + 1, end)))
                        i = end + 1
                    } else {
                        plain.append(text[i]); i++
                    }
                }
                text[i] == '[' -> {
                    val close = text.indexOf("](", i + 1)
                    val end = if (close > i) text.indexOf(')', close + 2) else -1
                    if (close > i + 1 && end > close + 2) {
                        val label = text.substring(i + 1, close)
                        val url = text.substring(close + 2, end).trim()
                        flush()
                        if (isSafeHttps(url)) {
                            out.add(Segment.Link(label, url))
                        } else {
                            out.add(Segment.Text(label))
                        }
                        i = end + 1
                    } else {
                        plain.append(text[i]); i++
                    }
                }
                else -> {
                    plain.append(text[i]); i++
                }
            }
        }
        flush()
        return out
    }

    private fun isSafeHttps(url: String): Boolean {
        if (!url.startsWith("https://")) return false
        val rest = url.removePrefix("https://")
        val host = rest.substringBefore('/').substringBefore('?')
        if (host.isEmpty() || host.contains('@') || host.contains(' ')) return false
        return host.contains('.')
    }
}
