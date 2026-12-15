package io.github.livetrans.engine.gemini

import org.json.JSONObject
import java.util.Base64

internal object GeminiLiveProtocol {
    const val MODEL = "models/gemini-4-live-translate"
    const val ENDPOINT = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    fun setup(config: GeminiLiveConfig): String {
        val translation = JSONObject()
            .put("targetLanguageCode", config.targetLanguageCode)
            .put("echoTargetLanguage", false)
        val generation = JSONObject()
            .put("responseModalities", org.json.JSONArray().put("AUDIO"))
            .put("translationConfig", translation)
        val setup = JSONObject()
            .put("model", MODEL)
            .put("generationConfig", generation)
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put("systemInstruction", JSONObject().put("parts",
                org.json.JSONArray().put(JSONObject().put("text", config.systemInstruction))))
            .put("sessionResumption", JSONObject().apply {
                config.resumptionHandle?.takeIf { it.isNotBlank() }?.let { put("handle", it) }
            })
        return JSONObject().put("setup", setup).toString()
    }

    fun audio(pcm: ByteArray): String {
        require(pcm.isNotEmpty()) { "PCM chunk must not be empty" }
        val blob = JSONObject()
            .put("data", Base64.getEncoder().encodeToString(pcm))
            .put("mimeType", "audio/pcm;rate=16000")
        return JSONObject().put("realtimeInput", JSONObject().put("audio", blob)).toString()
    }

    fun parse(message: String): ParsedMessage {
        val root = JSONObject(message)
        if (root.has("setupComplete")) return ParsedMessage.SetupComplete
        if (root.has("error")) {
            val error = root.optJSONObject("error") ?: JSONObject()
            return ParsedMessage.Error(error.optString("code", "UNKNOWN"),
                error.optString("message", "Gemini Live API error"))
        }
        val server = root.optJSONObject("serverContent")
        val inputObject = server?.optJSONObject("inputTranscription") ?: root.optJSONObject("inputTranscription")
        val outputObject = server?.optJSONObject("outputTranscription") ?: root.optJSONObject("outputTranscription")
        if (server != null || inputObject != null || outputObject != null) {
            return ParsedMessage.Content(
                inputTranscript = inputObject?.optString("text")?.takeIf { it.isNotBlank() },
                inputTranscriptFinished = inputObject?.let { optionalBoolean(it, "finished") },
                outputTranscript = outputObject?.optString("text")?.takeIf { it.isNotBlank() },
                outputTranscriptFinished = outputObject?.let { optionalBoolean(it, "finished") },
                turnComplete = server?.optBoolean("turnComplete", false) ?: false
            )
        }
        val goAway = root.optJSONObject("goAway")
        if (goAway != null) return ParsedMessage.GoAway(goAway.optString("timeLeft").takeIf { it.isNotBlank() })
        val resume = root.optJSONObject("sessionResumptionUpdate")
        if (resume != null) {
            val handle = resume.optString("newHandle").takeIf { it.isNotBlank() }
            return ParsedMessage.Resumption(if (resume.optBoolean("resumable", true)) handle else null)
        }
        return ParsedMessage.Ignored
    }

    private fun optionalBoolean(json: JSONObject, key: String): Boolean? =
        if (json.has(key) && !json.isNull(key)) json.optBoolean(key) else null
}

internal sealed interface ParsedMessage {
    data object SetupComplete : ParsedMessage
    data class Content(
        val inputTranscript: String?,
        val inputTranscriptFinished: Boolean?,
        val outputTranscript: String?,
        val outputTranscriptFinished: Boolean?,
        val turnComplete: Boolean,
    ) : ParsedMessage
    data class GoAway(val timeLeft: String?) : ParsedMessage
    data class Resumption(val handle: String?) : ParsedMessage
    data class Error(val code: String, val message: String) : ParsedMessage
    data object Ignored : ParsedMessage
}
