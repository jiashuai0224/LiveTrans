package io.github.livetrans.app

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Stores independent source and translated transcript streams for the current run.
 * The two streams are intentionally not aligned or paired into subtitle segments.
 */
object TranscriptRecordStore {
    private const val FILE_NAME = "translation-records.txtdata"
    private val lock = Any()
    private var sourceText = ""
    private var translationText = ""
    private var loaded = false

    fun resetForNewRun(context: Context): Boolean = synchronized(lock) {
        runCatching {
            sourceText = ""
            translationText = ""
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

    fun appendSourceTranscript(context: Context, text: String) {
        append(context, text, true)
    }

    fun appendTranslationTranscript(context: Context, text: String) {
        append(context, text, false)
    }

    fun exportCombinedToDownloads(context: Context): String = synchronized(lock) {
        ensureLoaded(context)
        val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val outputName = "LiveTrans-原文和中文译文-$timestamp.txt"
        val content = buildString {
            append("========== 原文记录 ==========\n\n")
            append(sourceText.ifBlank { "（本次翻译暂无原文记录）" })
            append("\n\n========== 中文译文记录 ==========\n\n")
            append(translationText.ifBlank { "（本次翻译暂无中文译文记录）" })
            append('\n')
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

    private fun append(context: Context, text: String, isSource: Boolean) {
        if (text.isBlank()) return
        synchronized(lock) {
            runCatching {
                ensureLoaded(context)
                if (isSource) sourceText = merge(sourceText, text)
                else translationText = merge(translationText, text)
                persist(context)
            }
        }
    }

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        sourceText = ""
        translationText = ""
        val file = recordFile(context)
        if (file.exists()) {
            val lines = file.readLines(Charsets.UTF_8)
            if (lines.size >= 2) {
                runCatching {
                    sourceText = decode(lines[0])
                    translationText = decode(lines[1])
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
        file.writeText(
            encode(sourceText) + "\n" + encode(translationText),
            Charsets.UTF_8
        )
    }

    /**
     * Gemini may send either cumulative transcript snapshots or incremental chunks.
     * Merge overlapping text so repeated snapshots are not duplicated.
     */
    private fun merge(current: String, incoming: String): String {
        val next = incoming.trim()
        if (next.isEmpty() || current == next || current.endsWith(next)) return current
        if (current.isEmpty() || next.startsWith(current)) return next
        if (current.startsWith(next)) return current
        val overlapLimit = minOf(current.length, next.length, 256)
        for (overlap in overlapLimit downTo 1) {
            if (current.regionMatches(current.length - overlap, next, 0, overlap, ignoreCase = false)) {
                return current + next.substring(overlap)
            }
        }
        val commonPrefix = current.zip(next).takeWhile { it.first == it.second }.size
        if (current.length >= 8 && commonPrefix >= minOf(current.length, next.length) * 0.6) {
            return next
        }
        val needsSpace = current.lastOrNull()?.isLetterOrDigit() == true &&
            next.firstOrNull()?.isLetterOrDigit() == true &&
            current.any { it in 'A'..'Z' || it in 'a'..'z' } &&
            next.any { it in 'A'..'Z' || it in 'a'..'z' }
        return current + (if (needsSpace) " " else "") + next
    }

    private fun recordFile(context: Context) =
        File(File(context.filesDir, "translation-records"), FILE_NAME)

    private fun encode(value: String) =
        android.util.Base64.encodeToString(value.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)

    private fun decode(value: String) =
        String(android.util.Base64.decode(value, android.util.Base64.NO_WRAP), Charsets.UTF_8)
}
