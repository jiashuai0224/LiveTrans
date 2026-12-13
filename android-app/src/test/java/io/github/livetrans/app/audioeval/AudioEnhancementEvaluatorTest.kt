package io.github.livetrans.app.audioeval

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class AudioEnhancementEvaluatorTest {
    @Test
    fun identityProcessorReportsNoAttenuationAndPerfectSpeechAlignment() {
        val speech = sine(0.25, 180.0)
        val clip = AudioEvaluationClip(
            id = "speech-only",
            mixedPcm = speech.copyOf(),
            cleanSpeechPcm = speech.copyOf(),
        )
        val result = AudioEnhancementEvaluator.evaluate(IdentityProcessor, clip)

        assertEquals(0.0, result.outputAttenuationDb, 0.01)
        assertEquals(0.0, result.speechProjectionGainDb!!, 0.01)
        assertTrue(result.speechSiSdrAfterDb!! > 90.0)
        assertEquals(0.0, result.outputClippedSampleRatio, 0.0)
    }

    @Test
    fun musicOnlyAttenuationMetricDetectsSuppression() {
        val music = sine(0.25, 440.0)
        val clip = AudioEvaluationClip(
            id = "music-only",
            mixedPcm = music.copyOf(),
            cleanMusicPcm = music.copyOf(),
        )
        val result = AudioEnhancementEvaluator.evaluate(HalfGainProcessor, clip)

        assertEquals(-6.0206, result.musicOnlyAttenuationDb!!, 0.02)
        assertTrue(result.realTimeFactor >= 0.0)
    }

    @Test
    fun mixedStemProjectionSeparatesSpeechAndMusicGain() {
        val speech = sine(0.25, 180.0)
        val music = sine(0.25, 440.0)
        val mixed = FloatArray(speech.size) { speech[it] + music[it] }
        val clip = AudioEvaluationClip(
            id = "speech-plus-music",
            mixedPcm = mixed,
            cleanSpeechPcm = speech,
            cleanMusicPcm = music,
        )
        val result = AudioEnhancementEvaluator.evaluate(SpeechOnlyProcessor, clip)

        assertEquals(0.0, result.speechProjectionGainDb!!, 0.02)
        assertTrue(result.musicProjectionGainDb!! < -80.0)
        assertTrue(result.speechSiSdrAfterDb!! > result.speechSiSdrBeforeDb!!)
    }

    private fun sine(seconds: Double, frequencyHz: Double): FloatArray {
        val count = (seconds * 16_000).toInt()
        return FloatArray(count) { index ->
            (0.2 * sin(2.0 * PI * frequencyHz * index / 16_000.0)).toFloat()
        }
    }

    private object IdentityProcessor : StreamingAudioProcessor {
        override val displayName = "identity"
        override fun reset() = Unit
        override fun processFrame(input: FloatArray) = input.copyOf()
        override fun close() = Unit
    }

    private object HalfGainProcessor : StreamingAudioProcessor {
        override val displayName = "half-gain"
        override fun reset() = Unit
        override fun processFrame(input: FloatArray) = FloatArray(input.size) { input[it] * 0.5f }
        override fun close() = Unit
    }

    private object SpeechOnlyProcessor : StreamingAudioProcessor {
        private var sampleOffset = 0
        override val displayName = "speech-only-test"
        override fun reset() { sampleOffset = 0 }
        override fun processFrame(input: FloatArray): FloatArray {
            val output = FloatArray(input.size) { index ->
                val absoluteIndex = sampleOffset + index
                (0.2 * sin(2.0 * PI * 180.0 * absoluteIndex / 16_000.0)).toFloat()
            }
            sampleOffset += input.size
            return output
        }
        override fun close() = Unit
    }
}
