package io.github.livetrans.app

import android.content.Context
import android.util.Log
import android.os.SystemClock
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import io.github.livetrans.audiocapture.VoiceActivityObserver
import io.github.livetrans.audiocapture.ConservativeMusicSuppressionGate
import io.github.livetrans.domain.PcmAudioFrame
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Local Silero VAD observer. It runs asynchronously and never gates Gemini PCM delivery. */
internal class SileroVadObserver(
    context: Context,
    private val onActivityChanged: (active: Boolean, probability: Float, timestampMs: Long) -> Unit,
    private val onFailure: (String, Throwable?) -> Unit,
) : VoiceActivityObserver {
    private val appContext = context.applicationContext
    private val closed = AtomicBoolean(false)
    private val droppedFrames = AtomicLong(0L)
    private val executor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(64),
        { runnable -> Thread(runnable, "livetrans-silero-vad").apply { isDaemon = true } },
    )
    @Volatile private var model: SileroVadOnnxModel? = null
    private var chunker = SileroVadPcmChunker()
    @Volatile private var speechActive = false
    @Volatile private var modelUnavailable = false
    private var lastAcousticLogAtMs = 0L
    private val acousticCounts = LongArray(2)
    private val acousticSums = Array(2) { DoubleArray(5) }
    private val temporalAnalyzer = AudioTemporalAcousticAnalyzer()
    private val shadowClassifier = AudioShadowMusicClassifier()
    private val musicSuppressionGate = ConservativeMusicSuppressionGate()
    @Volatile private var lastGateSuppressed = false
    private val suppressedPcmFrames = AtomicLong(0L)
    private val observedPcmFrames = AtomicLong(0L)
    @Volatile private var latestClassifierLabel = "warming_up"
    @Volatile private var latestClassifierStrength = 0.0
    @Volatile private var latestClassifierAtMs = 0L
    @Volatile private var gateSuppressionStartedAtMs = 0L
    private var shadowProfileCount = 0L
    private var shadowSpeechCount = 0L
    private var shadowMusicCount = 0L
    private var shadowMixedCount = 0L
    private var shadowQuietCount = 0L
    private var shadowUncertainCount = 0L
    private var shadowConfidenceSum = 0.0
    private var shadowLatestLabel = "warming_up"
    private var temporalProfileCount = 0L
    private var temporalStabilitySum = 0.0
    private var temporalActiveRatioSum = 0.0
    private var temporalRmsCvSum = 0.0
    private var temporalCentroidCvSum = 0.0
    private var temporalPeriodicitySum = 0.0
    private var temporalSpectralFluxSum = 0.0

    override fun onPcmFrame(frame: PcmAudioFrame) {
        if (closed.get() || modelUnavailable) return
        val enqueuedAtMs = SystemClock.elapsedRealtime()
        val queueDepthAtEnqueue = executor.queue.size
        val sequence = observedPcmFrames.incrementAndGet()
        try {
            executor.execute {
                if (closed.get() || modelUnavailable) return@execute
                val inferenceStartedAtMs = SystemClock.elapsedRealtime()
                val queueWaitMs = inferenceStartedAtMs - enqueuedAtMs
                val captureAgeMs = inferenceStartedAtMs - frame.captureTimestampMs
                var chunkCount = 0
                runCatching {
                    val activeModel = model ?: SileroVadOnnxModel(appContext).also { model = it }
                    chunker.append(frame.pcm16kMono).forEach { chunk ->
                        chunkCount++
                        val inferenceStart = SystemClock.elapsedRealtime()
                        val probability = activeModel.probability(chunk)
                        val inferenceMs = SystemClock.elapsedRealtime() - inferenceStart
                        val nextActive = if (speechActive) probability >= END_THRESHOLD
                            else probability >= START_THRESHOLD
                        recordAcousticWindow(chunk, nextActive)
                        if (nextActive != speechActive) {
                            speechActive = nextActive
                            val detectedAtMs = SystemClock.elapsedRealtime()
                            DiagnosticLogger.info(appContext, "VADTiming",
                                "SpeechState active=" + nextActive + " probability=" +
                                    String.format(java.util.Locale.US, "%.3f", probability) +
                                    " captureTimestampMs=" + frame.captureTimestampMs +
                                    " detectedAtElapsedMs=" + detectedAtMs +
                                    " captureToDetectionMs=" + (detectedAtMs - frame.captureTimestampMs) +
                                    " queueWaitMs=" + queueWaitMs + " queueDepthAtEnqueue=" +
                                    queueDepthAtEnqueue + " inferenceMs=" + inferenceMs +
                                    " frameSequence=" + sequence)
                            onActivityChanged(nextActive, probability, frame.captureTimestampMs)
                        }
                    }
                    if (sequence == 1L || sequence % 100L == 0L || queueWaitMs >= 100L) {
                        DiagnosticLogger.info(appContext, "VADTiming",
                            "FrameProcessed sequence=" + sequence + " captureTimestampMs=" +
                                frame.captureTimestampMs + " queueWaitMs=" + queueWaitMs +
                                " captureAgeMs=" + captureAgeMs + " inferenceMs=" +
                                (SystemClock.elapsedRealtime() - inferenceStartedAtMs) +
                                " queueDepthAtEnqueue=" + queueDepthAtEnqueue + " chunks=" + chunkCount)
                    }
                }.onFailure {
                    modelUnavailable = true
                    DiagnosticLogger.warn(appContext, "VADTiming",
                        "InferenceFailed sequence=" + sequence + " captureTimestampMs=" +
                            frame.captureTimestampMs + " deliveryFailOpen=true", it)
                    onFailure("Silero VAD disabled after inference failure; Gemini PCM remains unaffected", it)
                    runCatching { model?.close() }
                    model = null
                }
            }
        } catch (_: RejectedExecutionException) {
            val dropped = droppedFrames.incrementAndGet()
            if (dropped == 1L || dropped % 100L == 0L) {
                DiagnosticLogger.warn(appContext, "VADTiming",
                    "QueueRejected sequence=" + sequence + " captureTimestampMs=" +
                        frame.captureTimestampMs + " queueDepth=" + queueDepthAtEnqueue +
                        " droppedFrames=" + dropped + " deliveryFailOpen=true")
                Log.w(TAG, "VAD queue full; droppedFrames=" + dropped + " (Gemini PCM is unaffected)")
            }
        }
    }

    override fun shouldDeliverToTranslation(frame: PcmAudioFrame): Boolean {
        val now = SystemClock.elapsedRealtime()
        val suppress = !closed.get() && musicSuppressionGate.shouldSuppress(now, speechActive)
        if (suppress) {
            val count = suppressedPcmFrames.incrementAndGet()
            if (!lastGateSuppressed) {
                gateSuppressionStartedAtMs = now
                DiagnosticLogger.info(appContext, "MusicSuppression",
                    "GateTransition state=ACTIVE reason=confirmed_music classifierLabel=" +
                        latestClassifierLabel + " classifierStrength=" +
                        String.format(java.util.Locale.US, "%.3f", latestClassifierStrength) +
                        " classifierAgeMs=" + (now - latestClassifierAtMs) +
                        " speechActive=" + speechActive + " captureTimestampMs=" +
                        frame.captureTimestampMs + " suppressedFramesTotal=" + count)
            }
            if (count == 1L || count % 100L == 0L) {
                DiagnosticLogger.info(appContext, "MusicSuppression",
                    "SuppressedFrame sequenceTotal=" + count + " captureTimestampMs=" +
                        frame.captureTimestampMs + " gateDurationMs=" + (now - gateSuppressionStartedAtMs))
            }
        } else if (lastGateSuppressed) {
            val duration = now - gateSuppressionStartedAtMs
            val reason = when {
                speechActive -> "vad_speech_override"
                latestClassifierLabel == "mixed" -> "classifier_mixed"
                latestClassifierLabel == "uncertain" -> "classifier_uncertain"
                latestClassifierLabel == "speech_like" -> "classifier_speech_like"
                latestClassifierLabel == "quiet" -> "classifier_quiet"
                now - latestClassifierAtMs > 1_800L -> "classifier_stale_timeout"
                else -> "gate_inactive_or_reset"
            }
            DiagnosticLogger.info(appContext, "MusicSuppression",
                "GateTransition state=RELEASED reason=" + reason + " durationMs=" + duration +
                    " suppressedFramesTotal=" + suppressedPcmFrames.get() +
                    " classifierLabel=" + latestClassifierLabel + " classifierStrength=" +
                    String.format(java.util.Locale.US, "%.3f", latestClassifierStrength) +
                    " classifierAgeMs=" + (now - latestClassifierAtMs) +
                    " speechActive=" + speechActive + " captureTimestampMs=" + frame.captureTimestampMs)
            gateSuppressionStartedAtMs = 0L
        }
        lastGateSuppressed = suppress
        return !suppress
    }

    private fun recordAcousticWindow(chunk: FloatArray, vadActive: Boolean) {
        val features = AudioAcousticFeatureExtractor.extract(chunk)
        temporalAnalyzer.add(features, vadActive)?.let { profile ->
            shadowClassifier.add(profile)?.let { classification ->
                shadowProfileCount++
                shadowConfidenceSum += classification.confidence
                shadowLatestLabel = classification.label.name.lowercase()
                latestClassifierLabel = shadowLatestLabel
                latestClassifierStrength = classification.confidence
                latestClassifierAtMs = SystemClock.elapsedRealtime()
                val gateLabel = when (classification.label) {
                    ShadowAudioClass.SPEECH_LIKE -> ConservativeMusicSuppressionGate.Label.SPEECH_LIKE
                    ShadowAudioClass.MUSIC_LIKE -> ConservativeMusicSuppressionGate.Label.MUSIC_LIKE
                    ShadowAudioClass.MIXED -> ConservativeMusicSuppressionGate.Label.MIXED
                    ShadowAudioClass.QUIET -> ConservativeMusicSuppressionGate.Label.QUIET
                    ShadowAudioClass.UNCERTAIN -> ConservativeMusicSuppressionGate.Label.UNCERTAIN
                }
                musicSuppressionGate.update(gateLabel, classification.confidence, SystemClock.elapsedRealtime())
                when (classification.label) {
                    ShadowAudioClass.SPEECH_LIKE -> shadowSpeechCount++
                    ShadowAudioClass.MUSIC_LIKE -> shadowMusicCount++
                    ShadowAudioClass.MIXED -> shadowMixedCount++
                    ShadowAudioClass.QUIET -> shadowQuietCount++
                    ShadowAudioClass.UNCERTAIN -> shadowUncertainCount++
                }
            }
            temporalProfileCount++
            temporalStabilitySum += profile.temporalStabilityScore
            temporalActiveRatioSum += profile.vadActiveRatio
            temporalRmsCvSum += profile.rmsCoefficientOfVariation
            temporalCentroidCvSum += profile.centroidCoefficientOfVariation
            temporalPeriodicitySum += profile.meanPeriodicity
            temporalSpectralFluxSum += profile.meanSpectralFlux
        }
        val bucket = if (vadActive) 1 else 0
        acousticCounts[bucket]++
        acousticSums[bucket][0] += features.rmsDb
        acousticSums[bucket][1] += features.peak
        acousticSums[bucket][2] += features.zeroCrossingRate
        acousticSums[bucket][3] += features.spectralFlatness
        acousticSums[bucket][4] += features.spectralCentroidHz

        val now = SystemClock.elapsedRealtime()
        if (lastAcousticLogAtMs == 0L) lastAcousticLogAtMs = now
        if (now - lastAcousticLogAtMs < ACOUSTIC_LOG_INTERVAL_MS) return
        val inactive = acousticSummary(0)
        val active = acousticSummary(1)
        val temporal = if (temporalProfileCount == 0L) "n=0" else String.format(
            java.util.Locale.US,
            "n=%d,stability=%.3f,vadActiveRatio=%.3f,rmsCv=%.3f,centroidCv=%.3f,periodicity=%.3f,spectralFlux=%.4f",
            temporalProfileCount,
            temporalStabilitySum / temporalProfileCount,
            temporalActiveRatioSum / temporalProfileCount,
            temporalRmsCvSum / temporalProfileCount,
            temporalCentroidCvSum / temporalProfileCount,
            temporalPeriodicitySum / temporalProfileCount,
            temporalSpectralFluxSum / temporalProfileCount
        )
        val shadow = if (shadowProfileCount == 0L) "n=0,label=warming_up" else String.format(
            java.util.Locale.US,
            "n=%d,last=%s,speech=%d,music=%d,mixed=%d,quiet=%d,uncertain=%d,meanStrength=%.3f",
            shadowProfileCount, shadowLatestLabel, shadowSpeechCount, shadowMusicCount,
            shadowMixedCount, shadowQuietCount, shadowUncertainCount,
            shadowConfidenceSum / shadowProfileCount
        )
        DiagnosticLogger.info(appContext, "SileroVAD",
            "AcousticDiagnostics intervalMs=" + (now - lastAcousticLogAtMs) +
                " vadInactive=" + inactive + " vadActive=" + active +
                " temporal=" + temporal + " shadow=" + shadow +
                " suppressionGateActive=" + musicSuppressionGate.shouldSuppress(now, speechActive) +
                " suppressedPcmFrames=" + suppressedPcmFrames.get() +
                " note=protected_music_gate_two_strong_music_decisions_mixed_uncertain_pass_through")
        acousticCounts.fill(0L)
        acousticSums.forEach { it.fill(0.0) }
        temporalProfileCount = 0L
        temporalStabilitySum = 0.0
        temporalActiveRatioSum = 0.0
        temporalRmsCvSum = 0.0
        temporalCentroidCvSum = 0.0
        temporalPeriodicitySum = 0.0
        temporalSpectralFluxSum = 0.0
        shadowProfileCount = 0L
        shadowSpeechCount = 0L
        shadowMusicCount = 0L
        shadowMixedCount = 0L
        shadowQuietCount = 0L
        shadowUncertainCount = 0L
        shadowConfidenceSum = 0.0
        shadowLatestLabel = "warming_up"
        lastAcousticLogAtMs = now
    }

    private fun acousticSummary(bucket: Int): String {
        val count = acousticCounts[bucket]
        if (count == 0L) return "n=0"
        val sums = acousticSums[bucket]
        return "n=" + count + String.format(
            java.util.Locale.US,
            ",rmsDb=%.1f,peak=%.3f,zcr=%.3f,flatness=%.4f,centroidHz=%.0f",
            sums[0] / count, sums[1] / count, sums[2] / count,
            sums[3] / count, sums[4] / count
        )
    }

    override fun onMediaSessionChanged() {
        if (closed.get()) return
        // Invalidate a previous media's music decision synchronously, before new PCM can arrive.
        musicSuppressionGate.reset()
        lastGateSuppressed = false
        gateSuppressionStartedAtMs = 0L
        latestClassifierLabel = "media_reset"
        latestClassifierStrength = 0.0
        latestClassifierAtMs = SystemClock.elapsedRealtime()
        DiagnosticLogger.info(appContext, "MusicSuppression",
            "GateTransition state=RESET reason=media_session_changed")
        runCatching {
            executor.execute {
                chunker.reset()
                model?.reset()
                acousticCounts.fill(0L)
                acousticSums.forEach { it.fill(0.0) }
                temporalAnalyzer.reset()
                shadowClassifier.reset()
                musicSuppressionGate.reset()
                shadowProfileCount = 0L
                shadowSpeechCount = 0L
                shadowMusicCount = 0L
                shadowMixedCount = 0L
                shadowQuietCount = 0L
                shadowUncertainCount = 0L
                shadowConfidenceSum = 0.0
                shadowLatestLabel = "warming_up"
                temporalProfileCount = 0L
                temporalStabilitySum = 0.0
                temporalActiveRatioSum = 0.0
                temporalRmsCvSum = 0.0
                temporalCentroidCvSum = 0.0
                temporalPeriodicitySum = 0.0
                temporalSpectralFluxSum = 0.0
                lastAcousticLogAtMs = 0L
                if (speechActive) {
                    speechActive = false
                    onActivityChanged(false, 0f, 0L)
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        executor.shutdown()
        runCatching { executor.awaitTermination(2, TimeUnit.SECONDS) }
        runCatching { model?.close() }
        model = null
    }

    private class SileroVadOnnxModel(context: Context) : AutoCloseable {
        private val environment = OrtEnvironment.getEnvironment()
        private val session: OrtSession
        private var state = Array(2) { Array(1) { FloatArray(128) } }
        private var contextSamples = FloatArray(CONTEXT_SAMPLES)

        init {
            val modelFile = File(context.noBackupFilesDir, MODEL_NAME)
            if (!modelFile.exists() || modelFile.length() != EXPECTED_MODEL_BYTES) {
                val temporary = File(modelFile.parentFile, "$MODEL_NAME.tmp")
                context.assets.open(MODEL_NAME).use { input ->
                    FileOutputStream(temporary).use { output -> input.copyTo(output) }
                }
                check(temporary.length() == EXPECTED_MODEL_BYTES) {
                    "Unexpected Silero model size: ${temporary.length()}"
                }
                if (modelFile.exists()) check(modelFile.delete()) { "Unable to replace stale Silero VAD model asset" }
                check(temporary.renameTo(modelFile)) { "Unable to install Silero VAD model asset" }
            }
            val options = OrtSession.SessionOptions()
            options.setIntraOpNumThreads(1)
            options.setInterOpNumThreads(1)
            session = try {
                environment.createSession(modelFile.absolutePath, options)
            } finally {
                options.close()
            }
        }

        fun probability(samples: FloatArray): Float {
            require(samples.size == WINDOW_SAMPLES)
            val input = FloatArray(CONTEXT_SAMPLES + WINDOW_SAMPLES)
            System.arraycopy(contextSamples, 0, input, 0, CONTEXT_SAMPLES)
            System.arraycopy(samples, 0, input, CONTEXT_SAMPLES, WINDOW_SAMPLES)
            val inputTensor = OnnxTensor.createTensor(environment, arrayOf(input))
            val stateTensor = OnnxTensor.createTensor(environment, state)
            val sampleRateTensor = OnnxTensor.createTensor(environment, longArrayOf(SAMPLE_RATE.toLong()))
            try {
                val outputs = session.run(
                    mapOf("input" to inputTensor, "state" to stateTensor, "sr" to sampleRateTensor)
                )
                try {
                    val probability = (outputs[0].value as Array<FloatArray>)[0][0]
                    state = outputs[1].value as Array<Array<FloatArray>>
                    System.arraycopy(input, input.size - CONTEXT_SAMPLES, contextSamples, 0, CONTEXT_SAMPLES)
                    return probability
                } finally {
                    outputs.close()
                }
            } finally {
                inputTensor.close()
                stateTensor.close()
                sampleRateTensor.close()
            }
        }

        fun reset() {
            state = Array(2) { Array(1) { FloatArray(128) } }
            contextSamples = FloatArray(CONTEXT_SAMPLES)
        }

        override fun close() = session.close()

        companion object {
            private const val MODEL_NAME = "silero_vad_16k_op15.onnx"
            private const val EXPECTED_MODEL_BYTES = 1_250_932L
            private const val SAMPLE_RATE = 16_000
            private const val WINDOW_SAMPLES = 512
            private const val CONTEXT_SAMPLES = 64
        }
    }

    companion object {
        private const val TAG = "LiveTransSileroVAD"
        private const val START_THRESHOLD = 0.55f
        private const val END_THRESHOLD = 0.35f
        private const val ACOUSTIC_LOG_INTERVAL_MS = 5_000L
    }
}

/** Converts little-endian PCM16 frames into the fixed 512-sample Silero input windows. */
internal class SileroVadPcmChunker {
    private var pending = FloatArray(0)

    fun append(pcm16le: ByteArray): List<FloatArray> {
        require(pcm16le.size % 2 == 0) { "PCM16 data must contain complete samples" }
        val samples = FloatArray(pcm16le.size / 2)
        var sourceIndex = 0
        for (i in samples.indices) {
            val value = ((pcm16le[sourceIndex + 1].toInt() shl 8) or
                (pcm16le[sourceIndex].toInt() and 0xff)).toShort().toInt()
            samples[i] = value / 32768.0f
            sourceIndex += 2
        }
        val combined = FloatArray(pending.size + samples.size)
        System.arraycopy(pending, 0, combined, 0, pending.size)
        System.arraycopy(samples, 0, combined, pending.size, samples.size)
        val chunkCount = combined.size / WINDOW_SAMPLES
        val chunks = ArrayList<FloatArray>(chunkCount)
        for (index in 0 until chunkCount) {
            chunks += combined.copyOfRange(index * WINDOW_SAMPLES, (index + 1) * WINDOW_SAMPLES)
        }
        pending = combined.copyOfRange(chunkCount * WINDOW_SAMPLES, combined.size)
        return chunks
    }

    fun reset() {
        pending = FloatArray(0)
    }

    companion object {
        private const val WINDOW_SAMPLES = 512
    }
}
