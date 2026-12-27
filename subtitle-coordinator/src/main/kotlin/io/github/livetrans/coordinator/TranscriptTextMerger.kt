package io.github.livetrans.coordinator

/**
 * Joins Gemini transcript chunks without trimming away meaningful chunk-boundary spaces.
 *
 * Gemini can send either cumulative snapshots or incremental chunks. Exact cumulative
 * prefixes and conservative, token-aware overlaps are handled here; arbitrary one-character
 * suffix/prefix matches are deliberately not treated as duplicates.
 */
object TranscriptTextMerger {
    fun merge(current: String, incoming: String): String {
        if (incoming.isBlank()) return current
        if (current.isEmpty()) return incoming.trimStart()

        if (current == incoming || current.endsWith(incoming)) return current
        if (incoming.startsWith(current)) return incoming
        if (current.startsWith(incoming)) return current

        // A leading whitespace character is an explicit boundary from the producer.
        // Keep it intact instead of allowing a coincidental suffix/prefix match to eat text.
        if (!incoming.first().isWhitespace()) {
            val overlapLimit = minOf(current.length, incoming.length, 256)
            for (overlap in overlapLimit downTo 2) {
                if (!current.regionMatches(
                        current.length - overlap,
                        incoming,
                        0,
                        overlap,
                        ignoreCase = false,
                    )
                ) {
                    continue
                }

                val overlapText = incoming.substring(0, overlap)
                if (isCjkOverlap(overlapText) || isWholeTokenOverlap(current, incoming, overlap)) {
                    return current + incoming.substring(overlap)
                }
            }
        }

        val needsPunctuationSpace =
            current.lastOrNull()?.let { it in ASCII_WORD_SEPARATORS } == true &&
                incoming.firstOrNull().isAsciiWordCharacter()

        return current + (if (needsPunctuationSpace) " " else "") + incoming
    }

    private fun isWholeTokenOverlap(current: String, incoming: String, overlap: Int): Boolean {
        val overlapText = incoming.substring(0, overlap)
        if (overlapText.none { it.isLetterOrDigit() }) return false

        val beforeOverlap = current.getOrNull(current.length - overlap - 1)
        val afterOverlap = incoming.getOrNull(overlap)
        return beforeOverlap.isTokenBoundary() && afterOverlap.isTokenBoundary()
    }

    private fun isTokenBoundary(char: Char?): Boolean =
        char == null || !char.isLetterOrDigit()

    private fun isCjkOverlap(text: String): Boolean =
        text.length >= 2 && text.all { char ->
            when (Character.UnicodeScript.of(char.code)) {
                Character.UnicodeScript.HAN,
                Character.UnicodeScript.HIRAGANA,
                Character.UnicodeScript.KATAKANA,
                Character.UnicodeScript.HANGUL -> true
                else -> false
            }
        }

    private fun Char?.isAsciiWordCharacter(): Boolean =
        this != null && (this in 'A'..'Z' || this in 'a'..'z' || this in '0'..'9')

    private val ASCII_WORD_SEPARATORS = setOf('.', '!', '?', ';', ',', ':')
}
