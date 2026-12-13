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
    /** Normalized autocorrelation peak in the speech/music pitch-lag range. */
    val periodicity: Double = 0.0,
    /** Relative energy in eight broad spectral bands, normalized to sum to one. */
    val spectralBands: DoubleArray = DoubleArray(8),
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
    private val bandRanges = arrayOf(1..4, 5..10, 11..20, 21..40, 41..80, 81..128, 129..192, 193..256)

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
        val bandPowers = DoubleArray(bandRanges.size)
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
            val band = bandRanges.indexOfFirst { bin in it }
            if (band >= 0) bandPowers[band] += power
        }

        val arithmeticMean = powerSum / BINS
        val geometricMean = exp(logPowerSum / BINS)
        val flatness = if (arithmeticMean <= EPSILON) 0.0 else geometricMean / arithmeticMean
        val centroid = if (powerSum <= EPSILON) 0.0 else weightedFrequencySum / powerSum
        val normalizedBands = if (powerSum <= EPSILON) DoubleArray(8)
            else DoubleArray(8) { bandPowers[it] / powerSum }

        return AudioAcousticFeatures(
            rmsDb = 20.0 * kotlin.math.log10(maxOf(rms, 1.0e-9)),
            peak = peak,
            zeroCrossingRate = crossings.toDouble() / (WINDOW_SAMPLES - 1),
            spectralFlatness = flatness.coerceIn(0.0, 1.0),
            spectralCentroidHz = centroid,
            periodicity = estimatePeriodicity(samples),
            spectralBands = normalizedBands,
        )
    }

    /** Maximum normalized autocorrelation for 80–400 Hz periodic components. */
    private fun estimatePeriodicity(samples: FloatArray): Double {
        var mean = 0.0
        for (sample in samples) mean += sample
        mean /= samples.size
        var energy = 0.0
        for (sample in samples) {
            val centered = sample - mean.toFloat()
            energy += centered * centered
        }
        if (energy <= 1.0e-8) return 0.0
        var best = 0.0
        for (lag in 40..200) {
            var correlation = 0.0
            var leftEnergy = 0.0
            var rightEnergy = 0.0
            for (index in 0 until samples.size - lag) {
                val left = (samples[index] - mean.toFloat()).toDouble()
                val right = (samples[index + lag] - mean.toFloat()).toDouble()
                correlation += left * right
                leftEnergy += left * left
                rightEnergy += right * right
            }
            val denominator = sqrt(leftEnergy * rightEnergy)
            if (denominator > EPSILON) best = maxOf(best, correlation / denominator)
        }
        return best.coerceIn(0.0, 1.0)
    }
}
