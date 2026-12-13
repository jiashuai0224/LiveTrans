package io.github.livetrans.app.audioeval

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.PI
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class GtcrnOnnxStreamingProcessorTest {
    @Test
    fun modelLoadsAndProcessesContinuousSixteenMillisecondFrames() {
        // The model is packaged in the instrumentation APK's androidTest assets, not the app APK.
        val context = InstrumentationRegistry.getInstrumentation().context
        GtcrnOnnxStreamingProcessor(context).use { processor ->
            repeat(40) { frameIndex ->
                val input = FloatArray(GtcrnOnnxStreamingProcessor.FRAME_SAMPLES) { sample ->
                    val absolute = frameIndex * GtcrnOnnxStreamingProcessor.FRAME_SAMPLES + sample
                    (0.12 * sin(2.0 * PI * 220.0 * absolute /
                        GtcrnOnnxStreamingProcessor.SAMPLE_RATE)).toFloat()
                }
                val output = processor.processFrame(input)
                assertEquals(input.size, output.size)
                assertTrue("GTCRN output contains non-finite samples", output.all { it.isFinite() })
                assertTrue("GTCRN inference time was not recorded", processor.lastInferenceMs >= 0.0)
            }
            processor.reset()
            val silence = FloatArray(GtcrnOnnxStreamingProcessor.FRAME_SAMPLES)
            val resetOutput = processor.processFrame(silence)
            assertEquals(silence.size, resetOutput.size)
            assertTrue(resetOutput.all { it.isFinite() })
        }
    }
}
