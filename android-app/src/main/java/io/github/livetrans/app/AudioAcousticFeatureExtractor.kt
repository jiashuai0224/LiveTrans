package io.github.livetrans.app

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin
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
    private const val WINDOW_SAMPLES = 512
    private const val BINS = WINDOW_SAMPLES / 2
    private const val EPSILON = 1.0e-12
    private val hann = DoubleArray(WINDOW_SAMPLES) { index ->
        0.5 - 0.5 * cos(2.0 * PI * index / (WINDOW_SAMPLES - 1))
    }
    private val cosine = Array(BINS + 1) { bin ->
        DoubleArray(WINDOW_SAMPLES) { index -> cos(2.0 * PI * bin * index / WINDOW_SAMPLES) }
    }
    private val sine = Array(BINS + 1) { bin ->
        DoubleArray(WINDOW_SAMPLES) { index -> sin(2.0 * PI * bin * index / WINDOW_SAMPLES) }
    }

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
                    (samples[i - 1] < 0f && samples[i] >= 0f))) crossings++
        }
        val rms = sqrt(squareSum / samples.size)

        var powerSum = 0.0
        var logPowerSum = 0.0
        var weightedFrequencySum = 0.0
        for (bin in 1..BINS) {
            var real = 0.0
            var imaginary = 0.0
            for (sampleIndex in samples.indices) {
                val value = samples[sampleIndex].toDouble() * hann[sampleIndex]
                real += value * cosine[bin][sampleIndex]
                imaginary -= value * sine[bin][sampleIndex]
            }
            val power = real * real + imaginary * imaginary
            powerSum += power
            logPowerSum += ln(maxOf(power, EPSILON))
            weightedFrequencySum += power * (bin * SAMPLE_RATE_HZ / WINDOW_SAMPLES)
        }

        val arithmeticMean = powerSum / BINS
        val geometricMean = exp(logPowerSum / BINS)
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
}
