package io.github.livetrans.coordinator

/**
 * Appends each Gemini transcript event verbatim.
 *
 * Transcript chunks can repeat boundary characters or words. Do not infer overlap,
 * trim whitespace, or suppress repeated text here. Any replay handling must be scoped
 * to the specific transport or reconnection boundary.
 */
object TranscriptTextMerger {
    fun merge(current: String, incoming: String): String = current + incoming
}
