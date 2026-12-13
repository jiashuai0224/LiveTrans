package io.github.livetrans.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioTemporalAcousticAnalyzerTest {
    @Test
    fun emitsProfileOnlyAfterConfiguredWindowCount() {
        val analyzer = AudioTemporalAcousticAnalyzer(windowsPerProfile = 4)
        val feature = AudioAcousticFeatures(-20.0, 0.5, 0.1, 0.02, 700.0, 0.7, DoubleArray(8) { 0.125 })
        repeat(3) { assertNull(analyzer.add(feature, true)) }
        val profile = analyzer.add(feature, true)
        assertNotNull(profile)
        assertEquals(4, profile!!.windowCount)
        assertEquals(1.0, profile.vadActiveRatio, 0.0)
        assertEquals(0.7, profile.meanPeriodicity, 0.0)
    }

    @Test
    fun stableAcousticProfileHasHigherTemporalStabilityThanVaryingProfile() {
        val stable = AudioTemporalAcousticAnalyzer(windowsPerProfile = 4)
        val varying = AudioTemporalAcousticAnalyzer(windowsPerProfile = 4)
        var stableProfile: AudioTemporalProfile? = null
        var varyingProfile: AudioTemporalProfile? = null
        repeat(4) { index ->
            stableProfile = stable.add(AudioAcousticFeatures(-20.0, 0.5, 0.1, 0.02, 700.0), true)
            varyingProfile = varying.add(
                AudioAcousticFeatures(-12.0 - index * 5.0, 0.7, 0.2, 0.08 + index * 0.1, 400.0 + index * 500.0),
                index % 2 == 0,
            )
        }
        assertNotNull(stableProfile)
        assertNotNull(varyingProfile)
        assertTrue(stableProfile!!.temporalStabilityScore > varyingProfile!!.temporalStabilityScore)
    }

    @Test
    fun spectralFluxIsLowForUnchangingSpectrumAndHigherForChangingSpectrum() {
        val stable = AudioTemporalAcousticAnalyzer(windowsPerProfile = 4)
        val changing = AudioTemporalAcousticAnalyzer(windowsPerProfile = 4)
        val first = DoubleArray(8) { if (it == 2) 1.0 else 0.0 }
        var stableProfile: AudioTemporalProfile? = null
        var changingProfile: AudioTemporalProfile? = null
        repeat(4) { index ->
            stableProfile = stable.add(AudioAcousticFeatures(-20.0, 0.5, 0.1, 0.02, 700.0, 0.8, first), true)
            val shifted = DoubleArray(8) { if (it == (index % 8)) 1.0 else 0.0 }
            changingProfile = changing.add(AudioAcousticFeatures(-20.0, 0.5, 0.1, 0.02, 700.0, 0.2, shifted), true)
        }
        assertNotNull(stableProfile)
        assertNotNull(changingProfile)
        assertEquals(0.0, stableProfile!!.meanSpectralFlux, 0.0)
        assertTrue(changingProfile!!.meanSpectralFlux > stableProfile!!.meanSpectralFlux)
    }

    @Test
    fun resetDiscardsPartialWindowAndSpectralHistory() {
        val analyzer = AudioTemporalAcousticAnalyzer(windowsPerProfile = 2)
        val feature = AudioAcousticFeatures(-20.0, 0.5, 0.1, 0.02, 700.0, 0.6, DoubleArray(8) { 0.125 })
        assertNull(analyzer.add(feature, true))
        analyzer.reset()
        assertNull(analyzer.add(feature, true))
        val profile = analyzer.add(feature, false)
        assertNotNull(profile)
        assertEquals(0.0, profile!!.meanSpectralFlux, 0.0)
    }
}
