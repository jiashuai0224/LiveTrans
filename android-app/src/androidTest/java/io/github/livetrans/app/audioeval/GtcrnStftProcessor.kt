package io.github.livetrans.app.audioeval

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 512-point sqrt-Hann STFT with a 256-sample streaming hop.
 * Adapted from the MIT-licensed Poise Android GTCRN implementation; see licenses/GTCRN-NOTICES.md.
 */
internal class GtcrnStftProcessor {
    private val window = FloatArray(FFT_SIZE) { i ->
        sqrt(0.5f - 0.5f * cos(2.0 * PI * i / FFT_SIZE).toFloat())
    }
    private val analysis = FloatArray(FFT_SIZE)
    private val overlap = FloatArray(FFT_SIZE)
    private val real = FloatArray(FFT_SIZE)
    private val imag = FloatArray(FFT_SIZE)

    fun analyze(frame: FloatArray, spectrum: FloatArray) {
        require(frame.size == HOP_SIZE)
        require(spectrum.size == SPECTRUM_SIZE)
        analysis.copyInto(analysis, 0, HOP_SIZE, FFT_SIZE)
        frame.copyInto(analysis, FFT_SIZE - HOP_SIZE)
        for (i in 0 until FFT_SIZE) {
            real[i] = analysis[i] * window[i]
            imag[i] = 0f
        }
        fft(false)
        for (bin in 0 until BIN_COUNT) {
            spectrum[bin] = real[bin]
            spectrum[bin + BIN_COUNT] = imag[bin]
        }
    }

    fun synthesize(spectrum: FloatArray, frame: FloatArray) {
        require(spectrum.size == SPECTRUM_SIZE)
        require(frame.size == HOP_SIZE)
        for (bin in 0 until BIN_COUNT) {
            real[bin] = spectrum[bin]
            imag[bin] = spectrum[bin + BIN_COUNT]
        }
        for (bin in 1 until BIN_COUNT - 1) {
            real[FFT_SIZE - bin] = real[bin]
            imag[FFT_SIZE - bin] = -imag[bin]
        }
        fft(true)
        for (i in 0 until FFT_SIZE) overlap[i] += real[i] * window[i]
        overlap.copyInto(frame, endIndex = HOP_SIZE)
        overlap.copyInto(overlap, 0, HOP_SIZE, FFT_SIZE)
        overlap.fill(0f, FFT_SIZE - HOP_SIZE)
    }

    fun reset() {
        analysis.fill(0f)
        overlap.fill(0f)
        real.fill(0f)
        imag.fill(0f)
    }

    private fun fft(inverse: Boolean) {
        var reversed = 0
        for (current in 1 until FFT_SIZE) {
            var bit = FFT_SIZE shr 1
            while (reversed and bit != 0) {
                reversed = reversed xor bit
                bit = bit shr 1
            }
            reversed = reversed xor bit
            if (current < reversed) {
                val r = real[current]; real[current] = real[reversed]; real[reversed] = r
                val x = imag[current]; imag[current] = imag[reversed]; imag[reversed] = x
            }
        }
        var length = 2
        while (length <= FFT_SIZE) {
            val angle = (if (inverse) 2.0 else -2.0) * PI / length
            val stepR = cos(angle).toFloat()
            val stepI = sin(angle).toFloat()
            var offset = 0
            while (offset < FFT_SIZE) {
                var wr = 1f
                var wi = 0f
                for (j in 0 until length / 2) {
                    val odd = offset + j + length / 2
                    val or = wr * real[odd] - wi * imag[odd]
                    val oi = wr * imag[odd] + wi * real[odd]
                    val even = offset + j
                    val er = real[even]; val ei = imag[even]
                    real[even] = er + or; imag[even] = ei + oi
                    real[odd] = er - or; imag[odd] = ei - oi
                    val nextR = wr * stepR - wi * stepI
                    wi = wr * stepI + wi * stepR
                    wr = nextR
                }
                offset += length
            }
            length = length shl 1
        }
        if (inverse) for (i in 0 until FFT_SIZE) {
            real[i] /= FFT_SIZE.toFloat()
            imag[i] /= FFT_SIZE.toFloat()
        }
    }

    companion object {
        const val FFT_SIZE = 512
        const val HOP_SIZE = 256
        const val BIN_COUNT = FFT_SIZE / 2 + 1
        const val SPECTRUM_SIZE = BIN_COUNT * 2
    }
}
