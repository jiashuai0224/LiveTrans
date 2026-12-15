package io.github.livetrans.engine.gemini

import io.github.livetrans.domain.SegmentTranslationRequest
import io.github.livetrans.domain.SessionToken
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit

/**
 * Stateless text translation for one already-segmented source clause.
 * Retries retain the original session/segment identity and never create a second subtitle.
 */
class GeminiTextTranslationClient(
    private val apiKey: String,
    private val model: String = DEFAULT_MODEL,
    private val endpoint: String = ENDPOINT,
    private val retryDelayProvider: (attempt: Int, retryAfter: String?) -> Long = { attempt, retryAfter ->
        retryDelayMillis(attempt, retryAfter)
    },
) : Closeable {
    private class Task(
        val onSuccess: (String) -> Unit,
        val onError: (String) -> Unit,
        val onRetry: (String) -> Unit,
        val startedAtMs: Long,
    ) {
        @Volatile var call: Call? = null
        @Volatile var retry: ScheduledFuture<*>? = null
        @Volatile var attempt: Int = 1
        @Volatile var cancelled: Boolean = false

        fun cancel() {
            cancelled = true
            retry?.cancel(false)
            call?.cancel()
        }
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .dispatcher(okhttp3.Dispatcher().apply {
            // Keep a modest number of simultaneous calls; retries use delayed scheduling
            // rather than immediately competing with fresh segments.
            maxRequests = MAX_CONCURRENT_REQUESTS
            maxRequestsPerHost = MAX_CONCURRENT_PER_HOST
        })
        .build()
    private val calls = ConcurrentHashMap<String, Task>()
    private val retryScheduler = ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, "LiveTrans-translation-retry").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    init {
        require(apiKey.isNotBlank()) { "Gemini API key is required" }
        require(model.isNotBlank())
        require(endpoint.isNotBlank())
    }

    fun translate(
        request: SegmentTranslationRequest,
        onSuccess: (String) -> Unit,
        onError: (String) -> Unit,
        onRetry: (String) -> Unit = {},
    ) {
        val key = requestKey(request.token, request.segmentId.value)
        val task = Task(onSuccess, onError, onRetry, System.currentTimeMillis())
        if (calls.putIfAbsent(key, task) != null) return
        executeAttempt(key, task, request)
    }

    private fun executeAttempt(key: String, task: Task, request: SegmentTranslationRequest) {
        if (task.cancelled || calls[key] !== task) return
        val call = client.newCall(buildRequest(request))
        task.call = call
        // Close the small race where a media switch cancels the task while this attempt
        // is being created but before its Call has been published on the task.
        if (task.cancelled || calls[key] !== task) {
            call.cancel()
            return
        }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                if (call.isCanceled() || task.cancelled) return
                retryOrFinish(
                    key, task, request, retryAfter = null,
                    reason = error.javaClass.simpleName,
                    retryable = true,
                )
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { result ->
                    if (task.cancelled || call.isCanceled()) return
                    if (!result.isSuccessful) {
                        val body = result.body?.string().orEmpty()
                        val detail = sanitizedErrorMessage(body)
                        val reason = buildString {
                            append("HTTP_").append(result.code)
                            if (detail.isNotBlank()) append(" message=").append(detail)
                        }
                        retryOrFinish(
                            key = key,
                            task = task,
                            request = request,
                            retryAfter = result.header("Retry-After"),
                            reason = reason,
                            retryable = result.code in RETRYABLE_HTTP_CODES,
                        )
                        return
                    }
                    val body = result.body?.string().orEmpty()
                    val translated = runCatching { extractText(JSONObject(body)) }.getOrNull()
                    if (translated.isNullOrBlank()) {
                        finishError(key, task, "EMPTY_TRANSLATION")
                    } else if (calls.remove(key, task) && !task.cancelled) {
                        task.onSuccess(translated.trim())
                    }
                }
            }
        })
    }

    private fun retryOrFinish(
        key: String,
        task: Task,
        request: SegmentTranslationRequest,
        retryAfter: String?,
        reason: String,
        retryable: Boolean,
    ) {
        if (task.cancelled || calls[key] !== task) return
        if (!retryable || task.attempt > MAX_RETRIES) {
            finishError(
                key,
                task,
                "$reason attempts=${task.attempt} elapsedMs=${System.currentTimeMillis() - task.startedAtMs}",
            )
            return
        }
        val delayMs = retryDelayProvider(task.attempt, retryAfter).coerceIn(0L, MAX_RETRY_DELAY_MS)
        val nextAttempt = task.attempt + 1
        task.onRetry(
            "$reason attempt=${task.attempt} nextAttempt=$nextAttempt delayMs=$delayMs " +
                "segmentId=${request.segmentId.value}"
        )
        task.retry = retryScheduler.schedule({
            if (!task.cancelled && calls[key] === task) {
                task.attempt = nextAttempt
                executeAttempt(key, task, request)
            }
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun finishError(key: String, task: Task, reason: String) {
        if (calls.remove(key, task) && !task.cancelled) {
            task.onError(
                "$reason elapsedMs=${System.currentTimeMillis() - task.startedAtMs}"
            )
        }
    }

    fun cancelSession(token: SessionToken) {
        val prefix = "${token.sessionId.value}:${token.epoch}:"
        calls.entries.toList().forEach { (key, task) ->
            if (key.startsWith(prefix) && calls.remove(key, task)) task.cancel()
        }
    }

    override fun close() {
        calls.values.forEach(Task::cancel)
        calls.clear()
        retryScheduler.shutdownNow()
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
            .url(endpoint)
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON))
            .build()
    }

    private fun sanitizedErrorMessage(body: String): String {
        if (body.isBlank()) return ""
        val extracted = runCatching {
            val root = JSONObject(body)
            root.optJSONObject("error")?.optString("message").orEmpty()
                .ifBlank { root.optString("message") }
        }.getOrDefault("")
        val source = extracted.ifBlank { body }
        return source.replace(apiKey, "[redacted]")
            .replace(Regex("[\\r\\n\\t]+"), " ")
            .take(MAX_ERROR_MESSAGE_CHARS)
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
        private const val MAX_CONCURRENT_REQUESTS = 3
        private const val MAX_CONCURRENT_PER_HOST = 3
        private const val MAX_RETRIES = 3 // four total attempts, including the first
        private const val MAX_RETRY_DELAY_MS = 15_000L
        private const val MAX_ERROR_MESSAGE_CHARS = 180
        private val RETRYABLE_HTTP_CODES = setOf(429, 500, 502, 503, 504)
        private val JSON = "application/json; charset=utf-8".toMediaType()

        private fun retryDelayMillis(attempt: Int, retryAfter: String?): Long {
            val serverDelay = parseRetryAfterMillis(retryAfter)
            if (serverDelay != null) return serverDelay
            val base = (1000L shl (attempt - 1).coerceIn(0, 3)).coerceAtMost(MAX_RETRY_DELAY_MS)
            val jitter = ThreadLocalRandom.current().nextLong(0L, 401L)
            return (base + jitter).coerceAtMost(MAX_RETRY_DELAY_MS)
        }

        private fun parseRetryAfterMillis(value: String?): Long? {
            val raw = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            raw.toLongOrNull()?.let { seconds ->
                return (seconds.coerceAtLeast(0L) * 1000L).coerceAtMost(MAX_RETRY_DELAY_MS)
            }
            return runCatching {
                val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("GMT")
                }
                val date = format.parse(raw) ?: return null
                (date.time - System.currentTimeMillis()).coerceAtLeast(0L)
                    .coerceAtMost(MAX_RETRY_DELAY_MS)
            }.getOrNull()
        }
    }
}
