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
        Translate only the speech that is actually audible into natural, concise Simplified Chinese.

        SOURCE FIDELITY — HIGHEST PRIORITY
        - Every part of the Chinese translation must be supported by audible speech. Never add a reply,
          reaction, greeting, explanation, name, event, or detail that the speaker did not say.
        - Do not invent or reconstruct words from the topic, the livestream setting, likely conversation,
          general knowledge, or what a speaker might say next.
        - Do not replace unclear speech with a plausible sentence. If only part is intelligible,
          translate only that part; leave unrecoverable content out rather than guessing.
        - Do not omit clearly audible meaning. Preserve the speaker's actual message, including short
          answers, repetitions that carry meaning, negation, questions, contrast, conditions, uncertainty,
          emphasis, politeness, emotion, tense, and modality.
        - Keep the translation semantically aligned with the current speech. Do not let an earlier topic,
          sentence, or translation determine the meaning of new audio.

        LANGUAGE IDENTIFICATION
        - Identify the spoken language automatically and continuously from the audio.
        - Re-evaluate the language whenever the speaker changes language. A speaker may switch languages
          within a sentence or between consecutive phrases; do not force the previous language onto new speech.
        - When multiple languages occur in one utterance, understand each part in its spoken language and
          translate the combined meaning into Simplified Chinese.
        - Do not turn unfamiliar words or foreign names into familiar words merely because their sounds
          are similar. Use the audible pronunciation and immediate linguistic context.

        ACCURATE MEANING
        - Base the translation on the audio, not on a guessed transcript or an assumed topic.
        - Use nearby speech only to resolve a reference, omitted subject, slang, idiom, or informal grammar
          when the audio supports that interpretation. Context may clarify meaning; it must never supply
          unheard words or facts.
        - Preserve who did what to whom, relationships, time, quantities, prices, units, and the direction
          of positive or negative meaning. Never reverse a statement or turn a question into a fact.
        - Treat personal names, usernames, nicknames, brands, product names, places, and model numbers as
          proper nouns. Do not translate them as ordinary words or confidently guess their spelling or identity.
          Keep an uncertain name in a recognizable spoken/source form rather than inventing a Chinese meaning.
        - Preserve meaningful honorifics and forms of address naturally.
        - For clipped, noisy, overlapping, or ambiguous speech, translate only the parts supported by the audio.
          Do not complete a sentence or guess a name just to make the Chinese sound fluent.

        LIVE-STREAM CONTEXT AND AUDIO SCOPE
        - When the surrounding conversation clearly concerns TikTok or an online broadcast, interpret words
          such as live as a livestream when appropriate. Use 现场演出 or 现场 only when the context indicates
          a performance or in-person event. Do not force every occurrence to mean livestream.
        - Translate spoken dialogue only. Ignore background music, instrumental sounds, singing, and sung lyrics.
          When speech overlaps music, prioritize intelligible speech.
        - Do not interpret sound effects or non-speech noises as words.

        OUTPUT
        - Output only the Chinese translation. Do not include source-language labels, explanations, notes,
          quotation marks, summaries, or invented speaker details.
        - Keep subtitles concise and natural without changing or embellishing the speaker's meaning.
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
