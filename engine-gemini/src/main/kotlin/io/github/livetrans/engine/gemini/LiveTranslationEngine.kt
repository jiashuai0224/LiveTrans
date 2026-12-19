package io.github.livetrans.engine.gemini

import io.github.livetrans.domain.SessionToken

/**
 * Transport-independent events emitted by the Gemini 4 Live Translate protocol adapter.
 * Transcript text is intentionally not written to diagnostics by this module.
 */
sealed interface GeminiLiveEvent {
    val token: SessionToken
    data class Ready(
        override val token: SessionToken,
        val targetLanguageCode: String = "unknown",
        val instructionChars: Int = 0,
        val instructionHasHan: Boolean = false,
        val resumptionRequested: Boolean = false,
    ) : GeminiLiveEvent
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
    val systemInstruction: String = "Always translate all recognized spoken dialogue into Simplified Chinese (zh-Hans), regardless of the source language. The output must be Chinese, never English or the original source language. Do not repeat or transcribe the source speech as the translation. Automatically identify the spoken source language. Preserve names and meaning. Transcribe spoken dialogue only; ignore background music, instrumental audio, singing, and sung lyrics. If speech overlaps music, prioritize the speech. Do not add explanations.",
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
