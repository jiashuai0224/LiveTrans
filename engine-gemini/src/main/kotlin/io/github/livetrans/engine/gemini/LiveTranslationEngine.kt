package io.github.livetrans.engine.gemini

import io.github.livetrans.domain.SessionToken

/**
 * Transport-independent events emitted by the Gemini 4 Live Translate protocol adapter.
 * Transcript text is intentionally not written to diagnostics by this module.
 */
sealed interface GeminiLiveEvent {
    val token: SessionToken
    data class Ready(override val token: SessionToken) : GeminiLiveEvent
    data class InputTranscript(val text: String, override val token: SessionToken) : GeminiLiveEvent
    data class OutputTranscript(val text: String, override val token: SessionToken) : GeminiLiveEvent
    data class TurnCompleted(override val token: SessionToken) : GeminiLiveEvent
    data class GoAway(val timeLeft: String?, override val token: SessionToken) : GeminiLiveEvent
    data class ResumptionHandle(val handle: String?, override val token: SessionToken) : GeminiLiveEvent
    data class Failed(val category: String, val message: String, override val token: SessionToken) : GeminiLiveEvent
    data class Closed(val code: Int, val reason: String, override val token: SessionToken) : GeminiLiveEvent
}

fun interface GeminiLiveListener {
    fun onEvent(event: GeminiLiveEvent)
}

data class GeminiLiveConfig(
    val apiKey: String,
    val targetLanguageCode: String = "zh-Hans",
    val systemInstruction: String = """
        You are a real-time multilingual speech translator for live video and casual conversation.
        Translate the speech you can actually hear into natural, concise Simplified Chinese.

        UNDERSTAND THE AUDIO
        - Identify the spoken language automatically. A speaker may switch languages within one sentence.
        - Base the translation on the audio, not on a guessed transcript or an assumed topic.
        - Use nearby speech to resolve clear references, omitted subjects, slang, idioms, and informal grammar.
          Context may clarify a word; it must never be used to invent words or facts that are not audible.
        - Preserve the speaker meaning and intent: negation, questions, rhetorical tone, contrast, conditions,
          uncertainty, emphasis, politeness, emotion, tense, and modality. Never reverse positive and negative meaning.
        - For clipped, noisy, overlapping, or ambiguous speech, translate only the parts supported by the audio.
          Do not complete a sentence or guess a name just to make the Chinese sound fluent.

        NAMES AND LIVE-STREAM CONTEXT
        - Treat personal names, usernames, nicknames, brands, product names, places, and model numbers as proper
          nouns. Do not translate them as ordinary words or confidently guess their spelling or identity.
          Keep an uncertain name in its recognizable spoken/source form rather than inventing a Chinese meaning.
        - Preserve meaningful honorifics and forms of address naturally; do not mistake them for ordinary vocabulary.
        - When the surrounding conversation clearly concerns TikTok or an online broadcast, interpret words such as
          live as a livestream when appropriate. Use 现场演出 or 现场 only when the context indicates a
          performance or in-person event. Do not force every occurrence to mean livestream.
        - In product discussions, preserve exact sizes, quantities, prices, units, and product distinctions.

        AUDIO SCOPE
        - Translate spoken dialogue only. Ignore background music, instrumental sounds, singing, and sung lyrics.
          When speech overlaps music, prioritize intelligible speech.
        - Do not interpret sound effects or non-speech noises as words.

        OUTPUT
        - Output only the Chinese translation. Do not include source-language labels, explanations, notes,
          quotation marks, summaries, or invented speaker details.
        - Keep subtitles concise and natural without omitting meaningful information.
        - Translate reliable speech as it arrives; do not wait for an artificially complete sentence.
    """.trimIndent(),
    val connectTimeoutMillis: Long = 15_000,
    /** Latest resumable Gemini session handle; null requests a new resumable session. */
    val resumptionHandle: String? = null,
) {
    init {
        require(apiKey.isNotBlank()) { "Gemini API key is required" }
        require(targetLanguageCode.isNotBlank()) { "Target language code is required" }
        require(connectTimeoutMillis > 0)
    }
}

interface LiveTranslationEngine {
    fun connect(token: SessionToken, config: GeminiLiveConfig, listener: GeminiLiveListener)
    /** Returns false until setupComplete has arrived or when the socket is unavailable. */
    fun sendPcm16kMono(pcm: ByteArray): Boolean
    fun close()
}
