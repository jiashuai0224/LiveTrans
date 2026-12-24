package io.github.livetrans.app

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import io.github.livetrans.domain.CoordinatorSnapshot
import io.github.livetrans.domain.SubtitleSegment
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.LinkedHashMap
import java.util.Locale

/**
 * Keeps paired source/translation segments for the current user-started translation run.
 * It is deliberately separate from diagnostic logs and from the overlay's short display window.
 */
object TranscriptRecordStore {
    private data class PairRecord(
        val id: String,
        val source: String,
        val translation: String,
    )

    private const val FILE_NAME = "translation-records.tsv"
    private val lock = Any()
    private val records = LinkedHashMap<String, PairRecord>()
    private var loaded = false

    fun resetForNewRun(context: Context): Boolean = synchronized(lock) {
        return@synchronized runCatching {
            records.clear()
            loaded = true
            val file = recordFile(context)
            file.parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs()) {
                    throw IllegalStateException("无法创建翻译记录目录")
                }
            }
            file.writeText("")
            file.length() == 0L
        }.getOrElse { false }
    }

    fun recordSnapshot(context: Context, snapshot: CoordinatorSnapshot) {
        synchronized(lock) {
            runCatching {
                ensureLoaded(context)
                val segments = snapshot.committedSegments + snapshot.liveSegments
                segments.forEach { segment ->
                    if (segment.translatedText.isNotBlank()) {
                        records[segment.id.value] = PairRecord(
                            segment.id.value,
                            segment.sourceText,
                            segment.translatedText,
                        )
                    }
                }
                persist(context)
            }
        }
    }

    fun exportSourceToDownloads(context: Context): String =
        export(context, "原文", "text") { it.source }

    fun exportTranslationToDownloads(context: Context): String =
        export(context, "中文翻译", "translation") { it.translation }

    private fun export(
        context: Context,
        label: String,
        suffix: String,
        value: (PairRecord) -> String,
    ): String = synchronized(lock) {
        ensureLoaded(context)
        val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val outputName = "LiveTrans-$suffix-$timestamp.txt"
        val content = if (records.isEmpty()) {
            "本次翻译暂无可导出的记录。\n"
        } else {
            records.values.mapIndexed { index, item ->
                "%04d. %s".format(Locale.US, index + 1, value(item))
            }.joinToString("\n\n", postfix = "\n")
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, outputName)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("无法创建下载文件")
        try {
            resolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
                ?: throw IllegalStateException("无法写入下载文件")
            if (Build.VERSION.SDK_INT >= 29) {
                resolver.update(uri, ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }, null, null)
            }
            outputName
        } catch (error: Throwable) {
            resolver.delete(uri, null, null)
            throw error
        }
    }

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        records.clear()
        val file = recordFile(context)
        if (file.exists()) {
            file.forEachLine(Charsets.UTF_8) { line ->
                val fields = line.split('\t')
                if (fields.size == 3) {
                    runCatching {
                        val id = decode(fields[0])
                        records[id] = PairRecord(id, decode(fields[1]), decode(fields[2]))
                    }
                }
            }
        }
        loaded = true
    }

    private fun persist(context: Context) {
        val file = recordFile(context)
        file.parentFile?.let { parent ->
            if (!parent.exists() && !parent.mkdirs()) {
                throw IllegalStateException("无法创建翻译记录目录")
            }
        }
        file.bufferedWriter(Charsets.UTF_8).use { writer ->
            records.values.forEach { item ->
                writer.append(encode(item.id)).append('\t')
                    .append(encode(item.source)).append('\t')
                    .append(encode(item.translation)).append('\n')
            }
        }
    }

    private fun recordFile(context: Context) =
        File(File(context.filesDir, "translation-records"), FILE_NAME)

    private fun encode(value: String) =
        android.util.Base64.encodeToString(value.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)

    private fun decode(value: String) =
        String(android.util.Base64.decode(value, android.util.Base64.NO_WRAP), Charsets.UTF_8)
}
