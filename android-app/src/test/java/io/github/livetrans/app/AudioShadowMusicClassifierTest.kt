package io.github.livetrans.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioShadowMusicClassifierTest {
    private fun profile(
        rmsDb: Double = -18.0,
        vad: Double,
        stability: Double,
        flux: Double,
    ) = AudioTemporalProfile(
        windowCount = 32,
        meanRmsDb = rmsDb,
        vadActiveRatio = vad,
        rmsCoefficientOfVariation = 0.3,
        centroidCoefficientOfVariation = 0.4,
        flatnessCoefficientOfVariation = 0.2,
        temporalStabilityScore = stability,
        meanPeriodicity = 0.6,
        meanSpectralFlux = flux,
    )

    @Test
    fun waitsForThreeProfilesAndIdentifiesSpeechLikePattern() {
        val classifier = AudioShadowMusicClassifier()
        val sample = profile(vad = 0.95, stability = 0.25, flux = 0.36)
        assertNull(classifier.add(sample))
        assertNull(classifier.add(sample))
        assertEquals(ShadowAudioClass.SPEECH_LIKE, classifier.add(sample)!!.label)
    }

    @Test
    fun identifiesStableLowVadMusicLikePattern() {
        val classifier = AudioShadowMusicClassifier()
        val sample = profile(vad = 0.05, stability = 0.78, flux = 0.15)
        repeat(2) { assertNull(classifier.add(sample)) }
        assertEquals(ShadowAudioClass.MUSIC_LIKE, classifier.add(sample)!!.label)
    }

    @Test
    fun singingLikeHighVadAndStableProfileIsKeptAsMixedNotSpeech() {
        val classifier = AudioShadowMusicClassifier()
        val sample = profile(vad = 0.85, stability = 0.68, flux = 0.22)
        repeat(3) { classifier.add(sample) }
        assertEquals(ShadowAudioClass.MIXED, classifier.add(sample)!!.label)
    }

    @Test
    fun quietInputIsNotMislabelledAsMusic() {
        val classifier = AudioShadowMusicClassifier()
        val sample = profile(rmsDb = -55.0, vad = 0.0, stability = 1.0, flux = 0.0)
        repeat(2) { classifier.add(sample) }
        val result = classifier.add(sample)!!
        assertEquals(ShadowAudioClass.QUIET, result.label)
        assertTrue(result.confidence >= 0.9)
    }

    @Test
    fun resetDiscardsPreviousMediaProfiles() {
        val classifier = AudioShadowMusicClassifier()
        val sample = profile(vad = 0.05, stability = 0.78, flux = 0.15)
        repeat(2) { classifier.add(sample) }
        classifier.reset()
        assertNull(classifier.add(sample))
    }
}
