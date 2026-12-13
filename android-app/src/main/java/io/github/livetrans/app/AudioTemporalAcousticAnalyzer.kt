package io.github.livetrans.app

import kotlin.math.sqrt

/**
 * Describes how acoustic features evolve over a rolling ~1 s interval.
 * This is deliberately not a music/speech classifier and must never gate audio.
 */
internal data class AudioTemporalProfile(
    val windowCount: Int,
    val vadActiveRatio: Double,
    val rmsCoefficientOfVariation: Double,
    val centroidCoefficientOfVariation: Double,
    val flatnessCoefficientOfVariation: Double,
    val temporalStabilityScore: Double,
)

internal class AudioTemporalAcousticAnalyzer(
    private val windowsPerProfile: Int = 32,
) {
    private val rms = ArrayList<Double>(windowsPerProfile)
    private val centroid = ArrayList<Double>(windowsPerProfile)
    private val flatness = ArrayList<Double>(windowsPerProfile)
    private var activeCount = 0

    init {
        require(windowsPerProfile > 0)
    }

    fun add(features: AudioAcousticFeatures, vadActive: Boolean): AudioTemporalProfile? {
        rms += dbToLinear(features.rmsDb)
        centroid += features.spectralCentroidHz
        flatness += features.spectralFlatness
        if (vadActive) activeCount++
        if (rms.size < windowsPerProfile) return null

        val rmsCv = coefficientOfVariation(rms)
        val centroidCv = coefficientOfVariation(centroid)
        val flatnessCv = coefficientOfVariation(flatness)
        val activeRatio = activeCount.toDouble() / windowsPerProfile
        // A descriptive stability index only. Stable speech and music can overlap.
        val stability = (
            normalizedStability(rmsCv) * 0.40 +
                normalizedStability(centroidCv) * 0.35 +
                normalizedStability(flatnessCv) * 0.25
            ).coerceIn(0.0, 1.0)

        val result = AudioTemporalProfile(
            windowCount = windowsPerProfile,
            vadActiveRatio = activeRatio,
            rmsCoefficientOfVariation = rmsCv,
            centroidCoefficientOfVariation = centroidCv,
            flatnessCoefficientOfVariation = flatnessCv,
            temporalStabilityScore = stability,
        )
        reset()
        return result
    }

    fun reset() {
        rms.clear()
        centroid.clear()
        flatness.clear()
        activeCount = 0
    }

    private fun dbToLinear(db: Double): Double = Math.pow(10.0, db / 20.0)

    private fun coefficientOfVariation(values: List<Double>): Double {
        val mean = values.average()
        if (mean <= 1.0e-9) return 0.0
        val variance = values.sumOf { (it - mean) * (it - mean) } / values.size
        return sqrt(variance) / mean
    }

    private fun normalizedStability(cv: Double): Double = (1.0 - cv / 1.5).coerceIn(0.0, 1.0)
}
