package io.github.livetrans.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class AudioAcousticFeatureExtractorTest {
    @Test
    fun reportsSilenceWithoutNanOrInfinity() {
        val features = AudioAcousticFeatureExtractor.extract(FloatArray(512))
        assertEquals(-180.0, features.rmsDb, 0.001)
        assertEquals(0.0, features.peak, 0.0)
        assertEquals(0.0, features.spectralCentroidHz, 0.0)
        assertEquals(0.0, features.periodicity, 0.0)
        assertTrue(features.spectralFlatness.isFinite())
    }

    @Test
    fun distinguishesStableToneFromBroadbandNoiseBySpectralFlatness() {
        val tone = FloatArray(512) { index ->
            (0.5 * sin(2.0 * PI * 440.0 * index / 16_000.0)).toFloat()
        }
        val random = Random(7)
        val noise = FloatArray(512) { (random.nextDouble() * 2.0 - 1.0).toFloat() }

        val toneFeatures = AudioAcousticFeatureExtractor.extract(tone)
        val noiseFeatures = AudioAcousticFeatureExtractor.extract(noise)

        assertTrue(toneFeatures.spectralFlatness < noiseFeatures.spectralFlatness)
        assertTrue(toneFeatures.spectralCentroidHz > 0.0)
        assertTrue(noiseFeatures.spectralCentroidHz > 0.0)
        assertTrue(toneFeatures.periodicity > noiseFeatures.periodicity)
        assertEquals(8, toneFeatures.spectralBands.size)
        assertEquals(1.0, toneFeatures.spectralBands.sum(), 0.0001)
        assertTrue(toneFeatures.rmsDb.isFinite())
        assertTrue(noiseFeatures.rmsDb.isFinite())
    }
}
