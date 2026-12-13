package io.github.livetrans.app

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/** Lightweight descriptive features for a 32 ms, 16 kHz mono PCM window. */
internal data class AudioAcousticFeatures(
    val rmsDb: Double,
    val peak: Double,
    val zeroCrossingRate: Double,
    val spectralFlatness: Double,
    val spectralCentroidHz: Double,
)

internal object AudioAcousticFeatureExtractor {
    private const val SAMPLE_RATE_HZ = 16_000.0
    private const val EPSILON = 1.0e-12

    fun extract(samples: FloatArray): AudioAcousticFeatures {
        require(samples.size == WINDOW_SAMPLES) { "Expected a 512-sample analysis window" }

        var squareSum = 0.0
        var peak = 0.0
        var crossings = 0
        for (i in samples.indices) {
            val value = samples[i].toDouble()
            squareSum += value * value
            peak = maxOf(peak, kotlin.math.abs(value))
            if (i > 0 && ((samples[i - 1] >= 0f && samples[i] < 0f) ||
                    (samples[i - 1] < 0f && samples[i] >= 0f))) {
                crossings++
            }
        }
        val rms = sqrt(squareSum / samples.size)

        // Windowed DFT power spectrum. Twiddle factors are precomputed once to keep
        // the observer's per-window work bounded and isolated from Gemini delivery.
        var powerSum = 0.0
        var logPowerSum = 0.0
        var weightedFrequencySum = 0.0
        for (bin in 1..WINDOW_SAMPLES / 2) {
            var real = 0.0
            var imaginary = 0.0
            for (sampleIndex in samples.indices) {
                val window = 0.5 - 0.5 * cos(2.0 * PI * sampleIndex / (WINDOW_SAMPLES - 1))
                val angle = 2.0 * PI * bin * sampleIndex / WINDOW_SAMPLES
                val value = samples[sampleIndex].toDouble() * window
                real += value * cos(angle)
                imaginary -= value * kotlin.math.sin(angle)
            }
            val power = real * real + imaginary * imaginary
            powerSum += power
            logPowerSum += ln(maxOf(power, EPSILON))
            weightedFrequencySum += power * (bin * SAMPLE_RATE_HZ / WINDOW_SAMPLES)
        }

        val bins = WINDOW_SAMPLES / 2
        val arithmeticMean = powerSum / bins
        val geometricMean = exp(logPowerSum / bins)
        val flatness = if (arithmeticMean <= EPSILON) 0.0 else geometricMean / arithmeticMean
        val centroid = if (powerSum <= EPSILON) 0.0 else weightedFrequencySum / powerSum

        return AudioAcousticFeatures(
            rmsDb = 20.0 * kotlin.math.log10(maxOf(rms, 1.0e-9)),
            peak = peak,
            zeroCrossingRate = crossings.toDouble() / (WINDOW_SAMPLES - 1),
            spectralFlatness = flatness.coerceIn(0.0, 1.0),
            spectralCentroidHz = centroid,
        )
    }

    private const val WINDOW_SAMPLES = 512
}
