package io.github.livetrans.engine.gemini

import io.github.livetrans.domain.SegmentTranslationRequest
import io.github.livetrans.domain.SessionToken
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Stateless text translation for one already-segmented source clause.
 * Every request is independent and its callback retains the originating segment identity.
 */
class GeminiTextTranslationClient(
    private val apiKey: String,
    private val model: String = DEFAULT_MODEL,
) : Closeable {
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .dispatcher(okhttp3.Dispatcher().apply {
            maxRequests = MAX_CONCURRENT_REQUESTS
            maxRequestsPerHost = MAX_CONCURRENT_PER_HOST
        })
        .build()
    private val calls = ConcurrentHashMap<String, Call>()

    init {
        require(apiKey.isNotBlank()) { "Gemini API key is required" }
        require(model.isNotBlank())
    }

    fun translate(
        request: SegmentTranslationRequest,
        onSuccess: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        val key = requestKey(request.token, request.segmentId.value)
        val call = client.newCall(buildRequest(request))
        if (calls.putIfAbsent(key, call) != null) return
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                calls.remove(key, call)
                if (!call.isCanceled()) onError(error.javaClass.simpleName)
            }

            override fun onResponse(call: Call, response: Response) {
                calls.remove(key, call)
                response.use {
                    if (!it.isSuccessful) {
                        if (!call.isCanceled()) onError("HTTP_${it.code}")
                        return
                    }
                    val body = it.body?.string().orEmpty()
                    val translated = runCatching { extractText(JSONObject(body)) }.getOrNull()
                    if (translated.isNullOrBlank()) {
                        if (!call.isCanceled()) onError("EMPTY_TRANSLATION")
                    } else if (!call.isCanceled()) {
                        onSuccess(translated.trim())
                    }
                }
            }
        })
    }

    fun cancelSession(token: SessionToken) {
        val prefix = "${token.sessionId.value}:${token.epoch}:"
        calls.entries.toList().forEach { (key, call) ->
            if (key.startsWith(prefix) && calls.remove(key, call)) call.cancel()
        }
    }

    override fun close() {
        calls.values.forEach { it.cancel() }
        calls.clear()
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }

    private fun buildRequest(request: SegmentTranslationRequest): Request {
        val prompt = buildString {
            append("Translate the NEW spoken segment into natural, concise Simplified Chinese. ")
            append("Preserve the speaker's meaning, tone, names, and terminology. ")
            append("Use the previous bilingual context only to resolve references and terminology. ")
            append("Do not translate or repeat the context. Return only the translation, with no labels or explanation.\n\n")
            if (request.context.isNotEmpty()) {
                append("Previous context (source; translation when available):\n")
                request.context.forEach { context ->
                    append(context.sourceText)
                    if (context.translatedText.isNotBlank()) append(" => ").append(context.translatedText)
                    else append(" (translation pending)")
                    append('\n')
                }
                append('\n')
            }
            append("NEW SEGMENT:\n").append(request.sourceText)
        }
        val payload = JSONObject()
            .put("model", model)
            .put("store", false)
            .put("system_instruction",
                "You are a precise real-time spoken-dialogue translator. Output only Simplified Chinese translation.")
            .put("input", prompt)
            .put("generation_config", JSONObject()
                .put("thinking_level", "low")
                .put("max_output_tokens", 512))
        return Request.Builder()
            .url(ENDPOINT)
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON))
            .build()
    }

    private fun extractText(root: JSONObject): String {
        root.optString("output_text").takeIf { it.isNotBlank() }?.let { return it }
        val steps = root.optJSONArray("steps") ?: JSONArray()
        val chunks = mutableListOf<String>()
        for (index in 0 until steps.length()) {
            val step = steps.optJSONObject(index) ?: continue
            if (step.optString("type") != "model_output") continue
            val content = step.optJSONArray("content") ?: continue
            for (partIndex in 0 until content.length()) {
                val part = content.optJSONObject(partIndex) ?: continue
                part.optString("text").takeIf { it.isNotBlank() }?.let(chunks::add)
            }
        }
        return chunks.joinToString("").trim()
    }

    private fun requestKey(token: SessionToken, segmentId: String): String =
        "${token.sessionId.value}:${token.epoch}:$segmentId"

    companion object {
        private const val ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/interactions"
        private const val DEFAULT_MODEL = "gemini-3.8-flash"
        private const val MAX_CONCURRENT_REQUESTS = 6
        private const val MAX_CONCURRENT_PER_HOST = 4
        private val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
