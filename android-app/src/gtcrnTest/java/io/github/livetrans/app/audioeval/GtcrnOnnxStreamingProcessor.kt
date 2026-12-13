package io.github.livetrans.app.audioeval

import android.content.Context
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs

/**
 * Device-side GTCRN candidate. This class exists only in androidTest and cannot be called by
 * production audio capture or Gemini delivery.
 *
 * Input/output: ordered 16 kHz mono float PCM, 256 samples (16 ms) per frame.
 * The model's recurrent/convolution caches and STFT overlap are retained between frames.
 */
internal class GtcrnOnnxStreamingProcessor(context: Context) : AutoCloseable {
    private val environment = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val stft = GtcrnStftProcessor()
    private val mixBuffer = directBuffer(GtcrnStftProcessor.SPECTRUM_SIZE)
    private val convCache = directBuffer(CONV_CACHE_SIZE)
    private val traCache = directBuffer(TRA_CACHE_SIZE)
    private val interCache = directBuffer(INTER_CACHE_SIZE)
    private val mixTensor: OnnxTensor
    private val convTensor: OnnxTensor
    private val traTensor: OnnxTensor
    private val interTensor: OnnxTensor
    private val inputMap: Map<String, OnnxTensor>
    private val inputSpectrum = FloatArray(GtcrnStftProcessor.SPECTRUM_SIZE)
    private val outputSpectrum = FloatArray(GtcrnStftProcessor.SPECTRUM_SIZE)
    private val interleavedOutput = FloatArray(GtcrnStftProcessor.SPECTRUM_SIZE)
    private val outputFrame = FloatArray(FRAME_SAMPLES)

    var lastInferenceMs: Double = 0.0
        private set

    init {
        val modelBytes = context.assets.open(MODEL_ASSET).use { it.readBytes() }
        require(modelBytes.size == MODEL_SIZE_BYTES) {
            "Unexpected GTCRN model size: ${modelBytes.size}"
        }
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(1)
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        session = options.use { environment.createSession(modelBytes, it) }
        mixTensor = OnnxTensor.createTensor(environment, mixBuffer, MIX_SHAPE)
        convTensor = OnnxTensor.createTensor(environment, convCache, CONV_SHAPE)
        traTensor = OnnxTensor.createTensor(environment, traCache, TRA_SHAPE)
        interTensor = OnnxTensor.createTensor(environment, interCache, INTER_SHAPE)
        inputMap = mapOf(
            "mix" to mixTensor,
            "conv_cache" to convTensor,
            "tra_cache" to traTensor,
            "inter_cache" to interTensor,
        )
    }

    fun processFrame(frame: FloatArray): FloatArray {
        require(frame.size == FRAME_SAMPLES) {
            "GTCRN requires exactly $FRAME_SAMPLES samples per frame"
        }
        stft.analyze(frame, inputSpectrum)
        mixBuffer.clear()
        for (bin in 0 until GtcrnStftProcessor.BIN_COUNT) {
            mixBuffer.put(inputSpectrum[bin])
            mixBuffer.put(inputSpectrum[bin + GtcrnStftProcessor.BIN_COUNT])
        }
        mixBuffer.rewind()

        val started = System.nanoTime()
        session.run(inputMap).use { result ->
            copyOutput(result, "enh", interleavedOutput)
            copyOutput(result, "conv_cache_out", convCache)
            copyOutput(result, "tra_cache_out", traCache)
            copyOutput(result, "inter_cache_out", interCache)
        }
        lastInferenceMs = (System.nanoTime() - started) / 1_000_000.0

        for (bin in 0 until GtcrnStftProcessor.BIN_COUNT) {
            outputSpectrum[bin] = interleavedOutput[bin * 2]
            outputSpectrum[bin + GtcrnStftProcessor.BIN_COUNT] = interleavedOutput[bin * 2 + 1]
        }
        stft.synthesize(outputSpectrum, outputFrame)
        return outputFrame.copyOf()
    }

    fun reset() {
        clear(convCache)
        clear(traCache)
        clear(interCache)
        stft.reset()
        lastInferenceMs = 0.0
    }

    override fun close() {
        mixTensor.close()
        convTensor.close()
        traTensor.close()
        interTensor.close()
        session.close()
    }

    private fun copyOutput(result: OrtSession.Result, name: String, destination: FloatArray) {
        val tensor = result.get(name).orElseThrow { IllegalStateException("Missing GTCRN output: $name") }
            as OnnxTensor
        val source = tensor.floatBuffer
        source.rewind()
        source.get(destination)
    }

    private fun copyOutput(result: OrtSession.Result, name: String, destination: FloatBuffer) {
        val tensor = result.get(name).orElseThrow { IllegalStateException("Missing GTCRN output: $name") }
            as OnnxTensor
        val source = tensor.floatBuffer
        source.rewind()
        destination.clear()
        destination.put(source)
        destination.rewind()
    }

    private fun clear(buffer: FloatBuffer) {
        buffer.clear()
        while (buffer.hasRemaining()) buffer.put(0f)
        buffer.rewind()
    }

    private fun directBuffer(size: Int): FloatBuffer =
        ByteBuffer.allocateDirect(size * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()

    companion object {
        const val SAMPLE_RATE = 16_000
        const val FRAME_SAMPLES = 256
        private const val MODEL_ASSET = "gtcrn.onnx"
        private const val MODEL_SIZE_BYTES = 352_084
        private const val CONV_CACHE_SIZE = 2 * 1 * 16 * 16 * 33
        private const val TRA_CACHE_SIZE = 2 * 3 * 1 * 1 * 16
        private const val INTER_CACHE_SIZE = 2 * 1 * 33 * 16
        private val MIX_SHAPE = longArrayOf(1, 257, 1, 2)
        private val CONV_SHAPE = longArrayOf(2, 1, 16, 16, 33)
        private val TRA_SHAPE = longArrayOf(2, 3, 1, 1, 16)
        private val INTER_SHAPE = longArrayOf(2, 1, 33, 16)
    }
}
