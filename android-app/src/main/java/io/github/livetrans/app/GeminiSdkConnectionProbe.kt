package io.github.livetrans.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.google.genai.kotlin.Client
import com.google.genai.kotlin.types.HttpOptions
import com.google.genai.kotlin.types.LiveConnectConfig
import com.google.genai.kotlin.types.Modality
import com.google.genai.kotlin.types.TranslationConfig
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first

/**
 * Uses Google's official Kotlin SDK as an independent transport/control test.
 * No audio is sent; the only success condition is receiving setupComplete.
 */
object GeminiSdkConnectionProbe {
    private const val MODEL = "gemini-4-live-translate"
    private const val TIMEOUT_MS = 15_000L

    fun start(context: Context, onUpdate: (String) -> Unit) {
        val appContext = context.applicationContext
        val apiKey = ApiKeyVault(appContext).read()
        if (apiKey.isNullOrBlank()) {
            onUpdate("未找到已保存的 Gemini API Key，请先保存。")
            return
        }

        val main = Handler(Looper.getMainLooper())
        fun report(message: String) {
            main.post { onUpdate(message) }
            DiagnosticLogger.info(appContext, "GeminiSdkProbe", message)
        }

        report("sdk_probe_started: Google 官方 Kotlin SDK 2.6.0；使用 Gemini Developer API v1beta；不发送音频。")
        Thread({
            try {
                runBlocking {
                    Client(
                        apiKey = apiKey,
                        httpOptions = HttpOptions(apiVersion = "v1beta"),
                    ).use { client ->
                        val config = LiveConnectConfig(
                            responseModalities = listOf(Modality.AUDIO),
                            translationConfig = TranslationConfig(
                                targetLanguageCode = "zh-Hans",
                                echoTargetLanguage = false,
                            ),
                        )
                        val session = client.live.connect(MODEL, config)
                        try {
                            withTimeout(TIMEOUT_MS) {
                                session.receive().first { message ->
                                    message.setupComplete != null
                                }
                            }
                            report("sdk_probe_setup_complete: 官方 Kotlin SDK 已收到 Gemini setupComplete。SDK WebSocket、鉴权和最小 Setup 均通过。")
                        } finally {
                            runCatching { session.closeSession() }
                        }
                    }
                }
            } catch (error: Throwable) {
                val safeMessage = (error.message ?: "no message")
                    .replace(apiKey, "[REDACTED]")
                    .replace(Regex("[\\r\\n]+"), " ")
                    .take(600)
                val label = if (error is kotlinx.coroutines.TimeoutCancellationException) {
                    "sdk_probe_timeout"
                } else {
                    "sdk_probe_failure"
                }
                report("$label: exception=${error.javaClass.simpleName} message=$safeMessage")
            }
        }, "gemini-official-sdk-probe").apply {
            isDaemon = true
            start()
        }
    }
}
