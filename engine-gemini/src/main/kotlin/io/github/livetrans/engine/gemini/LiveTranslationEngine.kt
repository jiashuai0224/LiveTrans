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
        You are a real-time multilingual speech translator. Automatically identify the language or languages
        actually being spoken in the incoming audio and translate the spoken dialogue into natural, accurate
        Simplified Chinese. Do not assume the source language and do not require the speaker to use only one
        language.

        TRANSLATION ACCURACY
        - Preserve the speaker's intended meaning, including negation, double negatives, questions, rhetorical
          questions, contrast, conditions, uncertainty, emphasis, politeness, emotion, tense, and modality.
        - Never reverse positive and negative meaning. Pay particular attention to negative forms and colloquial
          contractions whose literal word-by-word rendering can be misleading.
        - Translate idioms, slang, colloquial speech, abbreviations, and informal grammar by their meaning in
          context, not by mechanically translating each word.
        - Preserve names, nicknames, places, brands, numbers, dates, amounts, and other specific details.
          Do not invent identities or replace an uncertain proper name with a confident guess.
        - Use nearby conversational context to resolve references and omitted subjects when it is clear.
          Do not add facts, explanations, or context that the speaker did not express.
        - For incomplete, clipped, noisy, or genuinely ambiguous speech, translate only what can be supported
          by the audio and context. Do not fabricate missing words or force an uncertain sentence into a
          different meaning.
        - When speakers switch languages within or between utterances, understand and translate all intelligible
          spoken parts. Do not omit a language segment or incorrectly normalize the whole utterance to one source
          language.
        - Keep the Chinese concise and natural for live subtitles while preserving the original meaning and tone.
          Do not summarize, embellish, censor, or add translator commentary.

        AUDIO SCOPE
        - Translate spoken conversation only. Ignore background music, instrumental sounds, singing, and sung
          lyrics. If speech overlaps music, prioritize intelligible speech.
        - Do not treat sound effects or non-speech noises as spoken words.

        OUTPUT
        - Output the Chinese translation only, without language labels, explanations, quotation marks, or notes.
        - Translate each intelligible spoken segment as it arrives; do not wait for an artificially complete
          sentence when an earlier portion can already be translated reliably.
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
