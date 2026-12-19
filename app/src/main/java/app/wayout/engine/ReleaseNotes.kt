package app.wayout.engine

/**
 * Bilingual release notes (user order, 2026-12-19): every
 * release carries two notes, English and Persian, in the one
 * file the publish workflow reads verbatim as the GitHub
 * release body (docs/releases/<version>.md). The English note
 * sits under a "## English" heading, the Persian note under
 * "## پارسی". GitHub readers see both; the app shows only the
 * note in the app language, styled by the app, never raw
 * markdown. scripts/check-version.sh refuses a release whose
 * notes file lacks either heading, so a one-language release
 * cannot ship by accident.
 *
 * The parser is markdown-lite and safe by construction: it
 * understands headings, dash/star bullets, numbered items,
 * paragraphs, **bold**, `code` and [label](https://...) links,
 * and nothing else. No HTML is ever parsed; anything unknown
 * renders as plain text with its markdown marks removed where
 * they are unambiguous. Links are https only, no user info,
 * the announcements road. Pure Kotlin, no Android, so the
 * unit tests pin every rule.
 */
object ReleaseNotes {

    const val ENGLISH_HEADING = "## English"
    const val PERSIAN_HEADING = "## پارسی"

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

    /**
     * The note in the asked language. Both headings present:
     * the asked section only. One heading only: that section,
     * whichever language it is, a note in the other language
     * beats no note. No headings (older releases): the whole
     * body, so pre-bilingual releases still read whole.
     */
    fun select(body: String, persian: Boolean): String {
        val lines = body.replace("\r\n", "\n").lines()
        var englishAt = -1
        var persianAt = -1
        for ((i, line) in lines.withIndex()) {
            when (line.trim()) {
                ENGLISH_HEADING -> if (englishAt < 0) englishAt = i
                PERSIAN_HEADING -> if (persianAt < 0) persianAt = i
            }
        }
        if (englishAt < 0 && persianAt < 0) return body.trim()
        fun section(from: Int, other: Int): String {
            val end = if (other > from) other else lines.size
            return lines.subList(from + 1, end).joinToString("\n").trim()
        }
        val wanted = if (persian) persianAt else englishAt
        val other = if (persian) englishAt else persianAt
        if (wanted >= 0) return section(wanted, other)
        return section(other, wanted)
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
