package io.github.livetrans.engine.gemini

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class GeminiLiveProtocolTest {
    @Test fun setupUsesGemini4TranslateAndSeparateTranscriptionChannels() {
        val setup = JSONObject(GeminiLiveProtocol.setup(GeminiLiveConfig(apiKey = "not-serialized"))).getJSONObject("setup")
        assertEquals("models/gemini-4-live-translate", setup.getString("model"))
        val generation = setup.getJSONObject("generationConfig")
        assertEquals("AUDIO", generation.getJSONArray("responseModalities").getString(0))
        assertEquals("zh-Hans", generation.getJSONObject("translationConfig").getString("targetLanguageCode"))
        assertFalse(generation.getJSONObject("translationConfig").getBoolean("echoTargetLanguage"))
        assertTrue(setup.has("inputAudioTranscription"))
        assertTrue(setup.has("outputAudioTranscription"))
        assertTrue(setup.has("sessionResumption"))
        assertFalse(setup.getJSONObject("sessionResumption").has("handle"))
    }

    @Test fun reconnectSetupIncludesTheLatestSessionHandle() {
        val setup = JSONObject(GeminiLiveProtocol.setup(GeminiLiveConfig(apiKey = "key", resumptionHandle = "resume-token-1"))).getJSONObject("setup")
        assertEquals("resume-token-1", setup.getJSONObject("sessionResumption").getString("handle"))
    }

    @Test fun audioIsEncodedAsMonoPcmAtSixteenKhz() {
        val pcm = byteArrayOf(0, 1, 2, 3)
        val audio = JSONObject(GeminiLiveProtocol.audio(pcm)).getJSONObject("realtimeInput").getJSONObject("audio")
        assertEquals("audio/pcm;rate=16000", audio.getString("mimeType"))
        assertArrayEquals(pcm, Base64.getDecoder().decode(audio.getString("data")))
    }

    @Test fun parserPreservesFinishedFlagsForBothTranscriptChannels() {
        val parsed = GeminiLiveProtocol.parse(
            """{"serverContent":{"inputTranscription":{"text":"Hello","finished":true},"outputTranscription":{"text":"你好","finished":false},"turnComplete":true}}"""
        ) as ParsedMessage.Content
        assertEquals("Hello", parsed.inputTranscript)
        assertEquals(true, parsed.inputTranscriptFinished)
        assertEquals("你好", parsed.outputTranscript)
        assertEquals(false, parsed.outputTranscriptFinished)
        assertTrue(parsed.turnComplete)
    }

    @Test fun parserPreservesMissingFinishedAsUnknown() {
        val parsed = GeminiLiveProtocol.parse(
            """{"serverContent":{"inputTranscription":{"text":"Hello"},"outputTranscription":{"text":"你好"}}}"""
        ) as ParsedMessage.Content
        assertNull(parsed.inputTranscriptFinished)
        assertNull(parsed.outputTranscriptFinished)
    }

    @Test fun parserAcceptsStandaloneTranscriptionMessages() {
        val input = GeminiLiveProtocol.parse("""{"inputTranscription":{"text":"Hello","finished":true}}""") as ParsedMessage.Content
        assertEquals("Hello", input.inputTranscript)
        assertEquals(true, input.inputTranscriptFinished)
        val output = GeminiLiveProtocol.parse("""{"outputTranscription":{"text":"你好","finished":true}}""") as ParsedMessage.Content
        assertEquals("你好", output.outputTranscript)
        assertEquals(true, output.outputTranscriptFinished)
    }

    @Test fun parserRecognizesSetupGoAwayAndResumeEvents() {
        assertSame(ParsedMessage.SetupComplete, GeminiLiveProtocol.parse("""{"setupComplete":{}}"""))
        assertTrue(GeminiLiveProtocol.parse("""{"goAway":{"timeLeft":"1.2s"}}""") is ParsedMessage.GoAway)
        assertEquals("resume-1", (GeminiLiveProtocol.parse("""{"sessionResumptionUpdate":{"newHandle":"resume-1"}}""") as ParsedMessage.Resumption).handle)
    }

    @Test fun parserIgnoresExpiredOrNonResumableHandles() {
        val parsed = GeminiLiveProtocol.parse("""{"sessionResumptionUpdate":{"resumable":false,"newHandle":""}}""") as ParsedMessage.Resumption
        assertNull(parsed.handle)
    }

    @Test fun parserSurfacesServerErrors() {
        val parsed = GeminiLiveProtocol.parse("""{"error":{"code":1007,"message":"unsupported config"}}""")
        assertTrue(parsed is ParsedMessage.Error)
        assertEquals("1007", (parsed as ParsedMessage.Error).code)
    }

    @Test fun subtitleOutputUsesTranslationTranscriptAndIgnoresGeneratedAudio() {
        val parsed = GeminiLiveProtocol.parse(
            """{"serverContent":{"outputTranscription":{"text":"你好"},"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AA=="}}]}}}"""
        ) as ParsedMessage.Content
        assertEquals("你好", parsed.outputTranscript)
    }
}
