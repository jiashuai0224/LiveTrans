package io.github.livetrans.app

import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import io.github.livetrans.app.audioeval.GtcrnOnnxStreamingProcessor
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** Standalone, file-based GTCRN evaluation UI. It never hooks into LiveTrans capture. */
class GtcrnTestActivity : ComponentActivity() {
    private lateinit var status: TextView
    private val worker = Executors.newSingleThreadExecutor()
    private var enhancedWav: ByteArray? = null
    private var selectedName = "未选择音频"
    private val openAudio = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) process(uri)
    }
    private val saveAudio = registerForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
        val bytes = enhancedWav
        if (uri != null && bytes != null) {
            runCatching { contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("无法创建文件") }
                .onSuccess { status.text = "已保存增强音频。可与原音频对比听效果。" }
                .onFailure { status.text = "保存失败：${it.message}" }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }
        root.addView(TextView(this).apply {
            text = "GTCRN 音频增强测试"
            textSize = 24f
        }, params())
        root.addView(TextView(this).apply {
            text = "独立实验工具 · 不会修改或接管正式版 LiveTrans\n选择 WAV 音频，运行本机 GTCRN 模型，再导出增强结果。"
            textSize = 14f
            setPadding(0, dp(10), 0, dp(18))
        }, params())
        root.addView(Button(this).apply {
            text = "选择 WAV 音频并测试"
            setOnClickListener { openAudio.launch(arrayOf("audio/wav", "audio/x-wav", "application/octet-stream")) }
        }, params())
        root.addView(Button(this).apply {
            text = "保存 GTCRN 增强音频"
            setOnClickListener {
                if (enhancedWav == null) status.text = "请先选择音频并完成测试"
                else saveAudio.launch("gtcrn_enhanced.wav")
            }
        }, params())
        status = TextView(this).apply {
            text = "等待选择音频。\n\n输入要求：WAV、PCM 16-bit、单声道、16 kHz。\n建议分别测试：纯伴奏、歌曲人声、主播说话叠加背景音乐。"
            textSize = 14f
            setPadding(0, dp(18), 0, dp(12))
        }
        root.addView(status, params())
        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
    }

    private fun process(uri: Uri) {
        status.text = "正在读取音频…"
        worker.execute {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("无法读取所选文件")
                val pcm = parsePcmWav(bytes)
                val samples = FloatArray(pcm.size / 2) { i ->
                    ByteBuffer.wrap(pcm, i * 2, 2).order(ByteOrder.LITTLE_ENDIAN).short / 32768f
                }
                val output = FloatArray(samples.size)
                var inferenceMs = 0.0
                val started = System.nanoTime()
                GtcrnOnnxStreamingProcessor(this).use { model ->
                    var offset = 0
                    while (offset < samples.size) {
                        val frame = FloatArray(GtcrnOnnxStreamingProcessor.FRAME_SAMPLES)
                        val count = minOf(frame.size, samples.size - offset)
                        samples.copyInto(frame, 0, offset, offset + count)
                        val enhanced = model.processFrame(frame)
                        enhanced.copyInto(output, offset, 0, count)
                        inferenceMs += model.lastInferenceMs
                        offset += count
                    }
                }
                val elapsedMs = (System.nanoTime() - started) / 1_000_000.0
                enhancedWav = makeWav(output)
                val durationSec = samples.size / 16_000.0
                val rtf = elapsedMs / (durationSec * 1000.0)
                runOnUiThread {
                    status.text = "测试完成\n输入：${samples.size} 个采样点（${"%.1f".format(durationSec)} 秒）\n模型推理耗时合计：${"%.0f".format(inferenceMs)} ms\n总处理耗时：${"%.0f".format(elapsedMs)} ms\n实时系数 RTF：${"%.3f".format(rtf)} ${if (rtf < 1.0) "（快于实时）" else "（慢于实时）"}\n\n现在可以保存增强音频，与原文件试听对比。"
                }
            } catch (error: Throwable) {
                runOnUiThread {
                    status.text = "测试失败：${error.message}\n\n请确认文件是 WAV / PCM 16-bit / 单声道 / 16 kHz。"
                }
            }
        }
    }

    private fun parsePcmWav(wav: ByteArray): ByteArray {
        require(wav.size >= 44 && String(wav, 0, 4) == "RIFF" && String(wav, 8, 4) == "WAVE") { "不是有效 WAV 文件" }
        val view = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var format = -1
        var channels = -1
        var sampleRate = -1
        var bits = -1
        var dataOffset = -1
        var dataSize = -1
        while (offset + 8 <= wav.size) {
            val id = String(wav, offset, 4)
            val size = view.getInt(offset + 4).toLong() and 0xffffffffL
            val body = offset + 8
            if (body + size > wav.size) break
            when (id) {
                "fmt " -> if (size >= 16) {
                    format = view.getShort(body).toInt() and 0xffff
                    channels = view.getShort(body + 2).toInt() and 0xffff
                    sampleRate = view.getInt(body + 4)
                    bits = view.getShort(body + 14).toInt() and 0xffff
                }
                "data" -> { dataOffset = body; dataSize = size.toInt(); break }
            }
            offset = body + size.toInt() + (size.toInt() and 1)
        }
        require(format == 1 && channels == 1 && sampleRate == 16000 && bits == 16) {
            "音频格式不符合要求：需要 PCM 16-bit、单声道、16 kHz"
        }
        require(dataOffset >= 0 && dataSize > 0) { "WAV 文件没有音频数据" }
        return wav.copyOfRange(dataOffset, dataOffset + dataSize)
    }

    private fun makeWav(samples: FloatArray): ByteArray {
        val pcm = ByteArrayOutputStream(samples.size * 2)
        val buffer = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { sample ->
            val value = (sample.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
            buffer.clear(); buffer.putShort(value); pcm.write(buffer.array())
        }
        val data = pcm.toByteArray()
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()); header.putInt(36 + data.size); header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray()); header.putInt(16); header.putShort(1); header.putShort(1)
        header.putInt(16000); header.putInt(32000); header.putShort(2); header.putShort(16)
        header.put("data".toByteArray()); header.putInt(data.size)
        return header.array() + data
    }

    private fun params() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        bottomMargin = dp(10)
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }
}
