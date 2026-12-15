package io.github.livetrans.engine.gemini

import io.github.livetrans.domain.MediaKey
import io.github.livetrans.domain.SegmentId
import io.github.livetrans.domain.SegmentTranslationRequest
import io.github.livetrans.domain.SessionId
import io.github.livetrans.domain.SessionToken
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class GeminiTextTranslationClientTest {
    private fun request() = SegmentTranslationRequest(
        token = SessionToken(SessionId("session-1"), 7L, MediaKey("live-room")),
        segmentId = SegmentId("segment-42"),
        sequence = 42L,
        sourceText = "Hello everyone.",
        context = emptyList(),
    )

    @Test fun rateLimitRetriesSameSegmentAndCompletesOnlyOnce() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .addHeader("Retry-After", "0")
                .setBody("""{"error":{"message":"quota exceeded"}}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(503)
                .addHeader("Retry-After", "0")
                .setBody("""{"error":{"message":"service overloaded"}}""")
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"output_text":"大家好。"}"""))
        server.start()
        val retries = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val successCount = AtomicInteger()
        val failure = AtomicReference<String?>()
        val translated = AtomicReference<String?>()
        val client = GeminiTextTranslationClient(
            apiKey = "test-api-key",
            model = "test-model",
            endpoint = server.url("/v1beta/interactions").toString(),
            retryDelayProvider = { _, _ -> 0L },
        )
        try {
            client.translate(
                request(),
                onSuccess = {
                    successCount.incrementAndGet()
                    translated.set(it)
                    completed.countDown()
                },
                onError = {
                    failure.set(it)
                    completed.countDown()
                },
                onRetry = { retries.countDown() },
            )
            assertTrue("retry was not scheduled", retries.await(3, TimeUnit.SECONDS))
            assertTrue("translation did not complete", completed.await(5, TimeUnit.SECONDS))
            assertEquals(null, failure.get())
            assertEquals("大家好。", translated.get())
            assertEquals(1, successCount.get())
            // The successful completion plus three received requests proves both the
            // 429 and 503 responses were retried. Do not couple this test to callback
            // scheduling/countdown timing on OkHttp's dispatcher threads.
            assertEquals(3, server.requestCount)
            val first = server.takeRequest(1, TimeUnit.SECONDS)
            val second = server.takeRequest(1, TimeUnit.SECONDS)
            val third = server.takeRequest(1, TimeUnit.SECONDS)
            assertEquals("/v1beta/interactions", first?.path)
            assertEquals("/v1beta/interactions", second?.path)
            assertEquals("/v1beta/interactions", third?.path)
            assertEquals("test-api-key", first?.getHeader("x-goog-api-key"))
            assertTrue(first?.body?.readUtf8()?.contains("Hello everyone.") == true)
            assertTrue(second?.body?.readUtf8()?.contains("Hello everyone.") == true)
            assertTrue(third?.body?.readUtf8()?.contains("Hello everyone.") == true)
        } finally {
            client.close()
            server.shutdown()
        }
    }

    @Test fun permanentClientErrorDoesNotRetry() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":{"message":"invalid request"}}""")
        )
        server.start()
        val completed = CountDownLatch(1)
        val failure = AtomicReference<String?>()
        val client = GeminiTextTranslationClient(
            apiKey = "test-api-key",
            endpoint = server.url("/").toString(),
            retryDelayProvider = { _, _ -> 0L },
        )
        try {
            client.translate(
                request(),
                onSuccess = { completed.countDown() },
                onError = {
                    failure.set(it)
                    completed.countDown()
                },
            )
            assertTrue(completed.await(3, TimeUnit.SECONDS))
            assertTrue(failure.get()?.contains("HTTP_400") == true)
            assertTrue(failure.get()?.contains("invalid request") == true)
            assertEquals(1, server.requestCount)
        } finally {
            client.close()
            server.shutdown()
        }
    }

    @Test fun cancelSessionPreventsScheduledRetryFromSendingAnotherRequest() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(503)
                .setBody("""{"error":{"message":"temporarily unavailable"}}""")
        )
        server.start()
        val retryScheduled = CountDownLatch(1)
        val callbackCount = AtomicInteger()
        val client = GeminiTextTranslationClient(
            apiKey = "test-api-key",
            endpoint = server.url("/").toString(),
            retryDelayProvider = { _, _ -> 5_000L },
        )
        try {
            val active = request()
            client.translate(
                active,
                onSuccess = { callbackCount.incrementAndGet() },
                onError = { callbackCount.incrementAndGet() },
                onRetry = { retryScheduled.countDown() },
            )
            assertTrue(retryScheduled.await(3, TimeUnit.SECONDS))
            client.cancelSession(active.token)
            Thread.sleep(150)
            assertEquals(1, server.requestCount)
            assertEquals(0, callbackCount.get())
        } finally {
            client.close()
            server.shutdown()
        }
    }
}
