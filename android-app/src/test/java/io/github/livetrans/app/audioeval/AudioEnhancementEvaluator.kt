package io.github.livetrans.app.audioeval

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Test-only contract for evaluating streaming audio processors.
 *
 * Implementations must preserve frame length and process frames in order. This interface is
 * deliberately outside the production source set: evaluation candidates cannot affect Gemini PCM.
 */
internal interface StreamingAudioProcessor : AutoCloseable {
    val displayName: String
    fun reset()
    fun processFrame(input: FloatArray): FloatArray
}

/**
 * A synchronized evaluation clip. Reference stems must be sample-aligned with mixedPcm.
 * A null speech/music stem means that source is absent, not unknown.
 */
internal data class AudioEvaluationClip(
    val id: String,
    val sampleRateHz: Int = 16_000,
    val frameSamples: Int = 256,
    val mixedPcm: FloatArray,
    val cleanSpeechPcm: FloatArray? = null,
    val cleanMusicPcm: FloatArray? = null,
) {
    init {
        require(id.isNotBlank())
        require(sampleRateHz > 0)
        require(frameSamples > 0)
        require(mixedPcm.isNotEmpty())
        require(cleanSpeechPcm == null || cleanSpeechPcm.size == mixedPcm.size)
        require(cleanMusicPcm == null || cleanMusicPcm.size == mixedPcm.size)
    }
}

internal data class AudioEvaluationResult(
    val processor: String,
    val clipId: String,
    val sampleCount: Int,
    val audioDurationMs: Double,
    val processingDurationMs: Double,
    val realTimeFactor: Double,
    val frameLatencyP50Ms: Double,
    val frameLatencyP95Ms: Double,
    val inputRmsDb: Double,
    val outputRmsDb: Double,
    val outputAttenuationDb: Double,
    val speechProjectionGainDb: Double?,
    val musicProjectionGainDb: Double?,
    val speechSiSdrBeforeDb: Double?,
    val speechSiSdrAfterDb: Double?,
    val musicOnlyAttenuationDb: Double?,
    val outputClippedSampleRatio: Double,
)

/** Runs one candidate in streaming order and computes reproducible, source-aware metrics. */
internal object AudioEnhancementEvaluator {
    fun evaluate(
        processor: StreamingAudioProcessor,
        clip: AudioEvaluationClip,
        warmupFrames: Int = 0,
    ): AudioEvaluationResult {
        require(warmupFrames >= 0)
        processor.reset()
        val output = FloatArray(clip.mixedPcm.size)
        val frameLatenciesMs = ArrayList<Double>()
        var processingNanos = 0L
        var offset = 0
        var frameIndex = 0

        while (offset < clip.mixedPcm.size) {
            val length = minOf(clip.frameSamples, clip.mixedPcm.size - offset)
            val frame = clip.mixedPcm.copyOfRange(offset, offset + length)
            val start = System.nanoTime()
            val processed = processor.processFrame(frame)
            val elapsed = System.nanoTime() - start
            require(processed.size == length) {
                "${processor.displayName} changed frame length for clip ${clip.id}: expected=$length actual=${processed.size}"
            }
            processed.copyInto(output, offset)
            if (frameIndex >= warmupFrames) {
                processingNanos += elapsed
                frameLatenciesMs += elapsed / 1_000_000.0
            }
            offset += length
            frameIndex++
        }

        val audioDurationMs = clip.mixedPcm.size * 1_000.0 / clip.sampleRateHz
        val processingDurationMs = processingNanos / 1_000_000.0
        val speech = clip.cleanSpeechPcm
        val music = clip.cleanMusicPcm
        val beforeProjection = if (speech != null && music != null) {
            projectTwoSources(clip.mixedPcm, speech, music)
        } else null
        val afterProjection = if (speech != null && music != null) {
            projectTwoSources(output, speech, music)
        } else null

        return AudioEvaluationResult(
            processor = processor.displayName,
            clipId = clip.id,
            sampleCount = output.size,
            audioDurationMs = audioDurationMs,
            processingDurationMs = processingDurationMs,
            realTimeFactor = if (audioDurationMs <= 0.0) Double.POSITIVE_INFINITY
                else processingDurationMs / audioDurationMs,
            frameLatencyP50Ms = percentile(frameLatenciesMs, 0.50),
            frameLatencyP95Ms = percentile(frameLatenciesMs, 0.95),
            inputRmsDb = rmsDb(clip.mixedPcm),
            outputRmsDb = rmsDb(output),
            outputAttenuationDb = rmsDb(output) - rmsDb(clip.mixedPcm),
            speechProjectionGainDb = when {
                speech == null -> null
                music == null -> projectionGainDb(output, speech)
                else -> afterProjection?.speechGainDb
            },
            musicProjectionGainDb = when {
                music == null -> null
                speech == null -> projectionGainDb(output, music)
                else -> afterProjection?.musicGainDb
            },
            speechSiSdrBeforeDb = speech?.let { siSdr(clip.mixedPcm, it) },
            speechSiSdrAfterDb = speech?.let { siSdr(output, it) },
            musicOnlyAttenuationDb = if (speech == null && music != null) {
                rmsDb(output) - rmsDb(clip.mixedPcm)
            } else null,
            outputClippedSampleRatio = output.count { abs(it) >= 0.999f }.toDouble() / output.size,
        ).also {
            // Keep the before projection evaluated as part of the same source-alignment check.
            if (beforeProjection != null && afterProjection != null) {
                require(beforeProjection.speechGainDb.isFinite() && afterProjection.speechGainDb.isFinite())
            }
        }
    }

    private data class Projection(val speechGainDb: Double, val musicGainDb: Double)

    /** Least-squares fit output ~= a*speech + b*music; useful for aligned synthetic stems. */
    private fun projectTwoSources(output: FloatArray, speech: FloatArray, music: FloatArray): Projection {
        var ss = 0.0; var mm = 0.0; var sm = 0.0
        var ys = 0.0; var ym = 0.0
        for (i in output.indices) {
            val s = speech[i].toDouble()
            val m = music[i].toDouble()
            val y = output[i].toDouble()
            ss += s * s; mm += m * m; sm += s * m
            ys += y * s; ym += y * m
        }
        val determinant = ss * mm - sm * sm
        if (abs(determinant) < 1.0e-12) {
            return Projection(Double.NaN, Double.NaN)
        }
        val a = (ys * mm - ym * sm) / determinant
        val b = (ym * ss - ys * sm) / determinant
        return Projection(amplitudeDb(a), amplitudeDb(b))
    }

    private fun projectionGainDb(output: FloatArray, reference: FloatArray): Double {
        var dot = 0.0; var energy = 0.0
        for (i in output.indices) {
            dot += output[i].toDouble() * reference[i]
            energy += reference[i].toDouble() * reference[i]
        }
        return if (energy <= 1.0e-12) Double.NaN else amplitudeDb(dot / energy)
    }

    private fun siSdr(estimate: FloatArray, reference: FloatArray): Double {
        var dot = 0.0; var referenceEnergy = 0.0
        for (i in estimate.indices) {
            dot += estimate[i].toDouble() * reference[i]
            referenceEnergy += reference[i].toDouble() * reference[i]
        }
        if (referenceEnergy <= 1.0e-12) return Double.NaN
        val scale = dot / referenceEnergy
        var targetEnergy = 0.0; var noiseEnergy = 0.0
        for (i in estimate.indices) {
            val target = scale * reference[i]
            val noise = estimate[i] - target
            targetEnergy += target * target
            noiseEnergy += noise * noise
        }
        return 10.0 * ln((targetEnergy + 1.0e-12) / (noiseEnergy + 1.0e-12)) / ln(10.0)
    }

    private fun rmsDb(samples: FloatArray): Double {
        val meanSquare = samples.sumOf { it.toDouble() * it.toDouble() } / samples.size
        return 10.0 * ln(maxOf(meanSquare, 1.0e-12)) / ln(10.0)
    }

    private fun amplitudeDb(value: Double): Double =
        20.0 * ln(maxOf(abs(value), 1.0e-12)) / ln(10.0)

    private fun percentile(values: List<Double>, quantile: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val index = ((sorted.size - 1) * quantile).toInt().coerceIn(0, sorted.lastIndex)
        return sorted[index]
    }
}
