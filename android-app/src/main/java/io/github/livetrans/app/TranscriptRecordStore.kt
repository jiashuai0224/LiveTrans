package io.github.livetrans.app

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.LinkedHashMap
import java.util.Locale
import org.json.JSONObject

/**
 * Persists one independent transcript record for every media-session epoch.
 * Re-entering the same room creates a new session ID and therefore a new record.
 */
object TranscriptRecordStore {
    private const val FILE_NAME = "translation-records.txtdata"
    private const val FORMAT_HEADER = "LIVETRANS_RECORDS_V2"
    private val lock = Any()
    private val records = LinkedHashMap<String, SessionRecord>()
    private var loaded = false

    private data class SessionRecord(
        val sessionId: String,
        val mediaLabel: String,
        val startedAt: Long,
        var sourceText: String = "",
        var translationText: String = "",
    )

    fun beginSession(context: Context, sessionId: String, mediaLabel: String) {
        if (sessionId.isBlank()) return
        synchronized(lock) {
            runCatching {
                ensureLoaded(context)
                // Session IDs are unique per media epoch. Do not reuse an older record,
                // even when the user enters the same room again.
                records[sessionId] = SessionRecord(
                    sessionId = sessionId,
                    mediaLabel = mediaLabel.ifBlank { "媒体会话" },
                    startedAt = System.currentTimeMillis(),
                )
                persist(context)
            }
        }
    }

    fun appendSourceTranscript(
        context: Context,
        sessionId: String,
        mediaLabel: String,
        text: String,
    ): Boolean = append(context, sessionId, mediaLabel, text, true)

    fun appendTranslationTranscript(
        context: Context,
        sessionId: String,
        mediaLabel: String,
        text: String,
    ): Boolean = append(context, sessionId, mediaLabel, text, false)

    fun clearAllRecords(context: Context): Boolean = synchronized(lock) {
        runCatching {
            ensureLoaded(context)
            records.clear()
            persist(context)
            true
        }.getOrElse { false }
    }

    fun exportCombinedToDocuments(context: Context): String = synchronized(lock) {
        ensureLoaded(context)
        val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val outputName = "LiveTrans-全部直播间记录-$timestamp.txt"
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        val content = buildString {
            append("LiveTrans 全部翻译记录\n")
            append("会话数量：").append(records.size).append("\n\n")
            records.values.forEachIndexed { index, record ->
                append("==================================================\n")
                append("第 ").append(index + 1).append(" 次会话\n")
                append("媒体/直播间：").append(record.mediaLabel).append("\n")
                append("进入时间：").append(dateFormat.format(Date(record.startedAt))).append("\n")
                append("会话编号：").append(record.sessionId).append("\n")
                append("========== 原文记录 ==========\n\n")
                append(record.sourceText.ifBlank { "（暂无原文记录）" })
                append("\n\n========== 中文译文记录 ==========\n\n")
                append(record.translationText.ifBlank { "（暂无中文译文记录）" })
                append("\n\n")
            }
            if (records.isEmpty()) append("（暂无翻译记录）\n")
        }
        return PublicTextExport.write(context, "Documents", outputName) { output ->
            output.write(content.toByteArray(Charsets.UTF_8))
        }
    }

    /**
     * Materialize a record only after Gemini has produced actual transcript content.
     * Media identity callbacks can be transient (for example during TikTok preview changes);
     * creating records at that point would leave empty records for sessions with no transcript.
     * The unique session ID still keeps every genuine re-entry as a separate record.
     */
    private fun append(
        context: Context,
        sessionId: String,
        mediaLabel: String,
        text: String,
        isSource: Boolean,
    ): Boolean {
        if (sessionId.isBlank() || text.isBlank()) return false
        return synchronized(lock) {
            runCatching {
                ensureLoaded(context)
                val isNewRecord = sessionId !in records
                val record = records[sessionId] ?: SessionRecord(
                    sessionId = sessionId,
                    mediaLabel = mediaLabel.ifBlank { "媒体会话" },
                    startedAt = System.currentTimeMillis(),
                ).also { records[sessionId] = it }
                val channel = if (isSource) "source" else "translation"
                val before = if (isSource) record.sourceText else record.translationText
                val after = merge(before, text)
                if (isSource) record.sourceText = after else record.translationText = after
                DiagnosticLogger.info(
                    context,
                    "TranscriptChunk",
                    "channel=$channel raw=${JSONObject.quote(text)} before=${JSONObject.quote(before)} after=${JSONObject.quote(after)} sessionId=$sessionId"
                )
                persist(context)
                isNewRecord
            }.getOrElse { false }
        }
    }

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        records.clear()
        val file = recordFile(context)
        if (file.exists()) {
            val lines = file.readLines(Charsets.UTF_8)
            if (lines.firstOrNull() == FORMAT_HEADER) {
                var index = 1
                while (index + 4 < lines.size) {
                    runCatching {
                        val id = decode(lines[index])
                        val label = decode(lines[index + 1])
                        val startedAt = lines[index + 2].toLong()
                        val source = decode(lines[index + 3])
                        val translation = decode(lines[index + 4])
                        if (id.isNotBlank()) {
                            records[id] = SessionRecord(id, label, startedAt, source, translation)
                        }
                    }
                    index += 5
                }
            } else if (lines.size >= 2) {
                // Preserve the previous single-session format during upgrade.
                runCatching {
                    val source = decode(lines[0])
                    val translation = decode(lines[1])
                    if (source.isNotBlank() || translation.isNotBlank()) {
                        val id = "legacy-" + System.currentTimeMillis()
                        records[id] = SessionRecord(
                            id, "升级前的历史记录", System.currentTimeMillis(), source, translation
                        )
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
        val lines = buildList {
            add(FORMAT_HEADER)
            records.values.forEach { record ->
                add(encode(record.sessionId))
                add(encode(record.mediaLabel))
                add(record.startedAt.toString())
                add(encode(record.sourceText))
                add(encode(record.translationText))
            }
        }
        file.writeText(lines.joinToString("\n"), Charsets.UTF_8)
    }

    /**
     * Gemini may send cumulative snapshots or incremental chunks.
     * Merge overlapping text without attempting sentence-level alignment.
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
