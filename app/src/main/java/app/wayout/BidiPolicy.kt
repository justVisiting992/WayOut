// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

/**
 * Bidirectional text order for Persian paragraphs carrying
 * English technical tokens (user screenshot 2026-12-25: the
 * manual bypass prefix list read with its colons and dots
 * jumped to the wrong side of each token).
 *
 * The founded road is the Unicode bidi algorithm's own
 * isolates (UAX #9): a Latin or digit run inside a
 * right-to-left paragraph is wrapped in LRI (U+2066) and
 * PDI (U+2069), so the run reads left to right as one
 * unit, its internal punctuation (the colon in domain:,
 * the dots in *.example.com, the slashes in a URL, the
 * hyphen in Wi-Fi) stays attached to the token it belongs
 * to, and the Persian words around it keep their logical
 * order. Consecutive Latin words separated by a space, a
 * comma or a colon form one phrase run (the prefix list,
 * a provider name, a version with its unit), so the phrase
 * itself never reverses word by word.
 *
 * Sentence punctuation after a token stays outside the
 * isolate: a full stop ending a Persian sentence belongs
 * at the visual end of the line, not inside the Latin run.
 * Existing isolates pass through untouched and are never
 * double wrapped, so applying this twice is a no-op.
 * Pure and unit tested; L10n applies it to every Persian
 * string it returns, and dynamic values built by
 * concatenation ride [isolate] at their seams.
 */
object BidiPolicy {

    const val LRI: Char = '\u2066'
    const val RLI: Char = '\u2067'
    const val FSI: Char = '\u2068'
    const val PDI: Char = '\u2069'

    /**
     * Wrap one dynamic value as its own bidi unit. FSI
     * (first strong isolate) lets the value pick its own
     * direction: a Latin name, URL, IP or version reads
     * left to right, a Persian country name right to
     * left, and neither disturbs the sentence around it.
     */
    fun isolate(value: String): String =
        if (value.isEmpty() || value.first() in "\u2066\u2067\u2068") {
            value
        } else {
            "$FSI$value$PDI"
        }

    /**
     * Wrap a whole label-and-value pair whose first word
     * is Persian: RLI keeps the pair reading right to
     * left as one unit, so a separator after it cannot
     * jump between the label and its Latin value.
     */
    fun isolateRtl(value: String): String =
        if (value.isEmpty() || value.first() in "\u2066\u2067\u2068") {
            value
        } else {
            "$RLI$value$PDI"
        }

    private fun isLatin(c: Char): Boolean =
        c in 'A'..'Z' || c in 'a'..'z'

    private fun isDigit(c: Char): Boolean = c in '0'..'9'

    private fun isWord(c: Char): Boolean = isLatin(c) || isDigit(c)

    /** Punctuation that can sit inside a technical token. */
    private fun isInner(c: Char): Boolean =
        c in ".:/-_@#%+~?&=,"

    /**
     * End index (exclusive) of the Latin run starting at
     * [start], or [start] itself when no run starts there.
     * A run is one token, or several tokens joined by a
     * single space, comma-space or colon-space, the shape
     * of a phrase, a list or a label with its value.
     */
    private fun runEnd(text: String, start: Int): Int {
        var i = start
        // Leading sign or marker glued to the token:
        // *.example.com, #comment, -90, +98, @name.
        if (text[i] in "*#@+-" &&
            i + 1 < text.length && isWord(text[i + 1])
        ) {
            i++
        }
        // Wildcard domain: *.example.com is one token,
        // star and dot included.
        if (text[i] == '*' && i + 2 < text.length &&
            text[i + 1] == '.' && isWord(text[i + 2])
        ) {
            i += 2
        }
        // Parenthesised token: (FDeghy), (xn--...). The
        // parentheses belong to the token, not the
        // Persian sentence around it.
        var paren = false
        var closer = ')'
        if (text[i] in "([\u00ab\"" && i + 1 < text.length &&
            (isWord(text[i + 1]) || text[i + 1] in "*#:")
        ) {
            paren = true
            closer = when (text[i]) {
                '(' -> ')'
                '[' -> ']'
                '\u00ab' -> '\u00bb'
                else -> '"'
            }
            i++
            if (text[i] in "*#" && i + 1 < text.length &&
                isWord(text[i + 1])
            ) {
                i++
            }
        }
        // IPv6 literal: [::1] opens with colons.
        if (paren) while (i < text.length && text[i] == ':') i++
        if (i >= text.length || !isWord(text[i])) return start
        i = tokenEnd(text, i)
        if (paren) {
            // Ellipsis inside the parentheses is part of
            // the token: (xn--...).
            while (i < text.length && text[i] in "-.:") i++
            if (i < text.length && text[i] == closer) i++
            return i
        }
        // Phrase joining: space, comma-space or
        // colon-space before another Latin token.
        while (true) {
            var j = i
            if (j < text.length && text[j] in ",:") j++
            if (j < text.length && text[j] == ' ' &&
                j + 1 < text.length &&
                (isWord(text[j + 1]) ||
                    (text[j + 1] in "*#@+-" && j + 2 < text.length &&
                        (isWord(text[j + 2]) || text[j + 2] == '.')))
            ) {
                var k = j + 1
                if (text[k] in "*#@+-") k++
                if (k < text.length && text[k] == '.') k++
                i = tokenEnd(text, k)
            } else {
                break
            }
        }
        return i
    }

    /** End of one token: word chars and inner punctuation. */
    private fun tokenEnd(text: String, start: Int): Int {
        var i = start
        while (i < text.length && isWord(text[i])) i++
        while (i < text.length) {
            val c = text[i]
            val next = text.getOrNull(i + 1)
            when {
                // Inner punctuation followed by more token:
                // host:port, example.com, Wi-Fi, 1.1.1.1,
                // https://, geoip:ir, a/b, name_1. A run
                // of punctuation counts as one seam, so
                // the :// of a URL never splits it.
                isInner(c) && run {
                    var j = i
                    while (j < text.length && isInner(text[j])) j++
                    j < text.length && isWord(text[j])
                } -> {
                    while (i < text.length && isInner(text[i])) i++
                    while (i < text.length && isWord(text[i])) i++
                }
                // Trailing colon of a prefix token: domain:
                // full: sni:. The colon is syntax, it rides
                // inside the isolate. A sentence colon
                // after a Persian word never reaches here.
                c == ':' && (next == null || next == ' ' ||
                    next == '.' || next == '،') -> i++
                // Percent after a number: 50%.
                c == '%' && start < i && isDigit(text[i - 1]) -> i++
                // Ellipsis glued to a token: xn--...
                c == '.' && next == '.' -> {
                    while (i < text.length && text[i] == '.') i++
                }
                else -> return i
            }
        }
        return i
    }

    /**
     * Isolate every Latin or digit run in [text]. Text
     * with no Latin run returns unchanged. Existing
     * isolates are copied verbatim, never re-wrapped.
     */
    fun isolateLatinRuns(text: String): String {
        if (text.none { isWord(it) || it == '#' }) return text
        val out = StringBuilder(text.length + 16)
        var i = 0
        var depth = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == LRI || c == RLI || c == FSI -> {
                    depth++
                    out.append(c)
                    i++
                }
                c == PDI -> {
                    if (depth > 0) depth--
                    out.append(c)
                    i++
                }
                depth > 0 -> {
                    out.append(c)
                    i++
                }
                // Standalone marker: the # of a comment
                // note, the + of an add button note. A
                // neutral alone between Persian words
                // jumps sides without an isolate.
                (c == '#' || c == '+') &&
                    (i == 0 || text[i - 1] == ' ') &&
                    (i + 1 >= text.length || text[i + 1] == ' ') -> {
                    out.append(LRI).append(c).append(PDI)
                    i++
                }
                isWord(c) || c in "([\u00ab\"" ||
                    (c in "*#@+-" && i + 1 < text.length &&
                        (isWord(text[i + 1]) ||
                            text[i + 1] == '.')) -> {
                    val end = runEnd(text, i)
                    if (end > i) {
                        out.append(LRI)
                        out.append(text, i, end)
                        out.append(PDI)
                        i = end
                    } else {
                        out.append(c)
                        i++
                    }
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }
}
