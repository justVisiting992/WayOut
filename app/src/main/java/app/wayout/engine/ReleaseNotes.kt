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
 * understands headings, dash, star or plus bullets, numbered
 * items, paragraphs, **bold**, *italic*, _italic_, `code` and
 * [label](https://...) links, and nothing else. Announcements
 * reuse the same parser with bare https links and their plain
 * text line breaks preserved. No HTML is ever parsed; HTML
 * and anything unknown or malformed render as plain text.
 * Links are https only, with a dotted host and no user info.
 * Pure Kotlin, no Android, so the unit tests pin every rule.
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
        data class Italic(val text: String) : Segment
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

    /**
     * Markdown-lite blocks. Blank lines separate paragraphs.
     * Release notes join wrapped paragraph lines with a space,
     * as markdown does. Announcements pass [preserveLineBreaks]
     * so a body written as plain text keeps the line breaks it
     * always had, and [bareHttpsLinks] so a bare https address
     * stays tappable without link syntax. [maxLinks] and
     * [maxLinkLength] bound tappable links across the whole
     * body; a link past either cap renders as plain text.
     */
    fun parse(
        text: String,
        bareHttpsLinks: Boolean = false,
        preserveLineBreaks: Boolean = false,
        maxLinks: Int = Int.MAX_VALUE,
        maxLinkLength: Int = Int.MAX_VALUE,
    ): List<Block> {
        val blocks = ArrayList<Block>()
        var paragraph: StringBuilder? = null
        var linksUsed = 0
        val linkCap = maxLinks.coerceAtLeast(0)
        fun inlineBounded(value: String): List<Segment> {
            val parsed = inlineInternal(
                value, bareHttpsLinks,
                (linkCap - linksUsed).coerceAtLeast(0),
                maxLinkLength.coerceAtLeast(0),
            )
            linksUsed += parsed.second
            return parsed.first
        }
        fun flush() {
            val p = paragraph ?: return
            val joined = p.toString().trim()
            if (joined.isNotEmpty()) {
                blocks.add(Block.Paragraph(inlineBounded(joined)))
            }
            paragraph = null
        }
        for (raw in text.replace("\r\n", "\n").replace('\r', '\n').lines()) {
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
                        inlineBounded(heading.groupValues[2].trim()),
                    ),
                )
                continue
            }
            // A bullet marker needs a space after it, so a line
            // opening with *italic* stays a paragraph and the
            // star is read as emphasis, never as a bullet.
            val bullet = Regex("^(\\s*)[-*+]\\s+(.*)$").find(line)
            if (bullet != null) {
                flush()
                val depth = (bullet.groupValues[1].length / 2).coerceIn(0, 2)
                blocks.add(
                    Block.Bullet(
                        depth,
                        inlineBounded(bullet.groupValues[2].trim()),
                    ),
                )
                continue
            }
            val numbered = Regex("^\\s*(\\d{1,3})[.)]\\s+(.*)$").find(line)
            if (numbered != null) {
                flush()
                blocks.add(
                    Block.Numbered(
                        numbered.groupValues[1],
                        inlineBounded(numbered.groupValues[2].trim()),
                    ),
                )
                continue
            }
            // A wrapped continuation line joins the open
            // paragraph, or the last bullet when the paragraph
            // is closed and the line is indented under it. The
            // merged bullet is reparsed from its markdown shape
            // so a mark wrapped across the two lines still
            // reads whole; its links are refunded first so the
            // reparse cannot spend the link cap twice.
            val last = blocks.lastOrNull()
            if (paragraph == null && line.startsWith("  ") &&
                (last is Block.Bullet || last is Block.Numbered)
            ) {
                val lastSegments = when (last) {
                    is Block.Bullet -> last.segments
                    is Block.Numbered -> last.segments
                    else -> emptyList()
                }
                linksUsed -= lastSegments.count { it is Segment.Link }
                val mergedSegments =
                    inlineBounded(plain(lastSegments) + " " + trimmed)
                blocks[blocks.lastIndex] = when (last) {
                    is Block.Bullet -> last.copy(segments = mergedSegments)
                    is Block.Numbered -> last.copy(segments = mergedSegments)
                    else -> last
                }
                continue
            }
            val p = paragraph ?: StringBuilder().also { paragraph = it }
            if (p.isNotEmpty()) {
                p.append(if (preserveLineBreaks) '\n' else ' ')
            }
            p.append(trimmed)
        }
        flush()
        return blocks
    }

    private fun plain(segments: List<Segment>): String = segments.joinToString("") {
        when (it) {
            is Segment.Text -> it.text
            is Segment.Bold -> "**" + it.text + "**"
            is Segment.Italic -> "*" + it.text + "*"
            is Segment.Code -> "`" + it.text + "`"
            is Segment.Link -> "[" + it.label + "](" + it.url + ")"
        }
    }

    /**
     * Inline marks: **bold**, *italic*, _italic_, `code`,
     * [label](https://url), and a bare https address when
     * [bareHttpsLinks] is set. Anything malformed stays literal
     * text; HTML stays literal; an unsafe link renders as its
     * label only, or as the plain address for a bare link,
     * never tappable. Marks never span a line break.
     */
    fun inline(
        text: String,
        bareHttpsLinks: Boolean = false,
        maxLinks: Int = Int.MAX_VALUE,
        maxLinkLength: Int = Int.MAX_VALUE,
    ): List<Segment> = inlineInternal(
        text, bareHttpsLinks, maxLinks.coerceAtLeast(0),
        maxLinkLength.coerceAtLeast(0),
    ).first

    /** Inline segments plus how many tappable links they spent. */
    private fun inlineInternal(
        text: String,
        bareHttpsLinks: Boolean,
        maxLinks: Int,
        maxLinkLength: Int,
    ): Pair<List<Segment>, Int> {
        val out = ArrayList<Segment>()
        val plain = StringBuilder()
        var links = 0
        fun flush() {
            if (plain.isNotEmpty()) {
                out.add(Segment.Text(plain.toString()))
                plain.setLength(0)
            }
        }
        fun addLinkOrText(label: String, url: String) {
            flush()
            if (links < maxLinks && url.length <= maxLinkLength &&
                isSafeHttps(url)
            ) {
                links++
                out.add(Segment.Link(label, url))
            } else {
                out.add(Segment.Text(label))
            }
        }
        var i = 0
        while (i < text.length) {
            val bracket = when {
                text.startsWith("![", i) -> bracketLink(text, i + 1)
                text[i] == '[' -> bracketLink(text, i)
                else -> null
            }
            val malformedBracket = when {
                bracket != null -> null
                text.startsWith("![", i) -> malformedBracketEnd(text, i + 1)
                text[i] == '[' -> malformedBracketEnd(text, i)
                else -> null
            }
            when {
                malformedBracket != null -> {
                    // A bracket link with no closing parenthesis
                    // is malformed and stays literal, address
                    // included, instead of linkifying the bare
                    // address inside the broken shape.
                    plain.append(text, i, malformedBracket)
                    i = malformedBracket
                }
                bracket != null -> {
                    if (text.startsWith("![", i)) {
                        // Images are not rendered. The alt text
                        // stands as plain words, never a link.
                        flush()
                        out.add(Segment.Text(bracket.label))
                    } else {
                        addLinkOrText(bracket.label, bracket.url)
                    }
                    i = bracket.end
                }
                text[i] == '<' -> {
                    val close = text.indexOf('>', i + 1)
                    val inner = if (close > i + 1) {
                        text.substring(i + 1, close)
                    } else {
                        ""
                    }
                    when {
                        close > i + 1 && '\n' !in inner &&
                            (inner.startsWith("https://", true) ||
                                inner.startsWith("http://", true)) &&
                            inner.none { it.isWhitespace() } -> {
                            // An autolink is markdown, not HTML.
                            // Unsafe schemes keep the plain
                            // address, without the brackets.
                            addLinkOrText(inner, inner)
                            i = close + 1
                        }
                        i + 1 < text.length &&
                            (text[i + 1].isLetter() ||
                                text[i + 1] in "/!?") -> {
                            // HTML is literal text here, tags and
                            // attributes whole, so nothing inside
                            // a tag can turn into a mark or link.
                            // An unclosed tag stays literal to
                            // the end of its line for the same
                            // reason.
                            val lineEnd = text.indexOf('\n', i)
                                .takeIf { it >= 0 } ?: text.length
                            val tagEnd = if (close > i && close < lineEnd) {
                                close + 1
                            } else {
                                lineEnd
                            }
                            plain.append(text, i, tagEnd)
                            i = tagEnd
                        }
                        else -> {
                            plain.append(text[i]); i++
                        }
                    }
                }
                text[i] == '`' -> {
                    val end = text.indexOf('`', i + 1)
                    val content = if (end > i + 1) {
                        text.substring(i + 1, end)
                    } else {
                        ""
                    }
                    if (content.isNotBlank() && '\n' !in content) {
                        flush()
                        out.add(Segment.Code(content))
                        i = end + 1
                    } else {
                        plain.append(text[i]); i++
                    }
                }
                text.startsWith("**", i) -> {
                    val end = text.indexOf("**", i + 2)
                    val content = if (end > i + 2) {
                        text.substring(i + 2, end)
                    } else {
                        ""
                    }
                    if (content.isNotBlank() && '\n' !in content &&
                        !content.first().isWhitespace() &&
                        !content.last().isWhitespace() &&
                        !content.startsWith("*") &&
                        !content.endsWith("*")
                    ) {
                        flush()
                        out.add(Segment.Bold(content))
                        i = end + 2
                    } else {
                        // A malformed bold mark stays literal as
                        // a pair, so its second star cannot pair
                        // with a later star by accident.
                        plain.append("**"); i += 2
                    }
                }
                text[i] == '*' || text[i] == '_' -> {
                    val end = italicEnd(text, i)
                    if (end != null) {
                        flush()
                        out.add(Segment.Italic(text.substring(i + 1, end)))
                        i = end + 1
                    } else {
                        plain.append(text[i]); i++
                    }
                }
                text.startsWith("https://", i, true) ||
                    text.startsWith("http://", i, true) -> {
                    // A bare address is consumed whole even
                    // when it stays plain, so underscores or
                    // stars inside it can never read as marks.
                    // It becomes tappable only where bare links
                    // are allowed, at a word boundary, and only
                    // when the https gate passes.
                    val ends = bareAddressEnds(text, i)
                    val url = text.substring(i, ends.first)
                    val boundary = i == 0 || text[i - 1].isWhitespace() ||
                        text[i - 1] in "([{\"'“‘«:;,"
                    if (bareHttpsLinks && boundary &&
                        url.startsWith("https://", true)
                    ) {
                        addLinkOrText(url, url)
                    } else {
                        plain.append(url)
                    }
                    i = ends.first
                }
                else -> {
                    plain.append(text[i]); i++
                }
            }
        }
        flush()
        return out to links
    }

    /** One [label](url) shape: its label, address, and end index. */
    private data class BracketLink(
        val label: String,
        val url: String,
        val end: Int,
    )

    /**
     * The bracket link opening at [start], or null when the
     * shape is malformed and must stay literal. Parentheses in
     * the address balance, so an address carrying its own pair
     * is read whole. A shaped but unsafe address still parses
     * here; the caller renders its label as plain text.
     */
    private fun bracketLink(text: String, start: Int): BracketLink? {
        val close = text.indexOf("](", start + 1)
        if (close <= start + 1) return null
        val label = text.substring(start + 1, close)
        if (label.isBlank() || '\n' in label) return null
        var depth = 1
        var j = close + 2
        while (j < text.length) {
            when (text[j]) {
                '\n' -> return null
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) {
                        val url = text.substring(close + 2, j).trim()
                        if (url.isEmpty()) return null
                        return BracketLink(label, url, j + 1)
                    }
                }
            }
            j++
        }
        return null
    }

    /**
     * The end of a malformed bracket link opening at [start],
     * or null when the shape is not bracket-link-like at all.
     * Malformed means a label and the ]( opening are present
     * but no closing parenthesis balances on the line. The
     * literal span runs through the destination token, so the
     * address inside cannot turn clickable on its own, while
     * words after the token still parse normally.
     */
    private fun malformedBracketEnd(text: String, start: Int): Int? {
        val close = text.indexOf("](", start + 1)
        if (close <= start + 1) return null
        val label = text.substring(start + 1, close)
        if (label.isBlank() || '\n' in label) return null
        var depth = 1
        var j = close + 2
        while (j < text.length && text[j] != '\n') {
            when (text[j]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return null
                }
            }
            j++
        }
        var end = close + 2
        while (end < text.length && !text[end].isWhitespace()) end++
        return end
    }

    /**
     * The closing index of the italic mark opening at [start],
     * or null when it is not emphasis. The opening mark must
     * sit at a word boundary with a non-space after it, and
     * the closing mark needs a non-space before it and no word
     * character after it. That is what keeps snake_case names
     * and multiplication plain: an underscore between word
     * characters never opens, and one inside _hello_world_
     * never closes, so the pair around the whole name still
     * reads as emphasis. A star inside the content ends the
     * search, since star emphasis cannot nest here.
     */
    private fun italicEnd(text: String, start: Int): Int? {
        val marker = text[start]
        if (start > 0 &&
            (text[start - 1].isLetterOrDigit() || text[start - 1] == '_')
        ) {
            return null
        }
        if (start + 1 >= text.length ||
            text[start + 1].isWhitespace() ||
            text[start + 1] == marker
        ) {
            return null
        }
        var j = start + 1
        while (j < text.length) {
            val c = text[j]
            if (c == '\n') return null
            if (c == marker) {
                val content = text.substring(start + 1, j)
                val after = text.getOrNull(j + 1)
                if (content.isNotBlank() &&
                    !content.last().isWhitespace() &&
                    !content.endsWith("_") &&
                    (after == null ||
                        !(after.isLetterOrDigit() || after == '_' ||
                            after == '*'))
                ) {
                    return j
                }
                if (marker == '*') return null
            }
            j++
        }
        return null
    }

    /**
     * The end of the bare address opening at [start], as the
     * link end to the token end. Sentence punctuation stuck to
     * the end of an address in prose, and a closing bracket
     * the address never opened, stay outside the link and
     * render as the plain punctuation they are.
     */
    private fun bareAddressEnds(text: String, start: Int): Pair<Int, Int> {
        var tokenEnd = start
        while (tokenEnd < text.length &&
            !text[tokenEnd].isWhitespace() &&
            text[tokenEnd] !in "<>\"'`"
        ) {
            tokenEnd++
        }
        var linkEnd = tokenEnd
        while (linkEnd > start) {
            val last = text[linkEnd - 1]
            val slice = text.substring(start, linkEnd)
            val unbalanced = last in ")]}" &&
                slice.count { it == '(' || it == '[' || it == '{' } <
                slice.count { it == ')' || it == ']' || it == '}' }
            if (last in ".,;:!?؟،…" || unbalanced) {
                linkEnd--
            } else {
                break
            }
        }
        return linkEnd to tokenEnd
    }

    /**
     * The link gate: https only, no user info, no whitespace
     * or quote characters anywhere, a dotted host of plain
     * labels, and a sane port when one is written. Anything
     * else renders as plain text, never tappable.
     */
    private fun isSafeHttps(url: String): Boolean {
        if (!url.startsWith("https://", true)) return false
        if (url.any { it <= ' ' || it in "<>\"'`\\" }) return false
        val authority = url.substring(8)
            .substringBefore('/').substringBefore('?')
            .substringBefore('#')
        if (authority.isEmpty() || '@' in authority) return false
        val host: String
        if (':' in authority) {
            host = authority.substringBefore(':')
            val port = authority.substringAfter(':')
            val portNumber = port.toIntOrNull()
            if (port.isEmpty() || !port.all { it.isDigit() } ||
                portNumber == null || portNumber !in 1..65535
            ) {
                return false
            }
        } else {
            host = authority
        }
        if ('.' !in host) return false
        return host.split('.').all { label ->
            label.isNotEmpty() &&
                !label.startsWith("-") && !label.endsWith("-") &&
                label.all { it.isLetterOrDigit() || it == '-' || it == '_' }
        }
    }
}
