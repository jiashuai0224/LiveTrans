package io.github.livetrans.coordinator

import io.github.livetrans.domain.CoordinatorEffect
import io.github.livetrans.domain.LiveTranslationEvent
import io.github.livetrans.domain.SegmentId
import io.github.livetrans.domain.SessionToken
import io.github.livetrans.engine.gemini.GeminiLiveEvent

/**
 * Source-first segmenter. It never reads or pairs Gemini's output-transcription channel.
 * Interim input revises one visible draft; confirmed input creates independently translated segments.
 */
class GeminiTranscriptPairer(
    private val coordinator: SubtitleCoordinator,
    private val audioClockMs: () -> Long,
) {
    private var activeToken: SessionToken? = null
    private var nextSequence = 0L
    private var revision = 0L
    private var sourceFull = ""
    private var consumedSource = 0
    private var lastDraftSource = ""
    private var firstAudioTimestampMs = 0L
    private var segmentId = SegmentId("inactive")
    private val pendingTranslationRevisions = linkedMapOf<SegmentId, Long>()

    @Synchronized
    fun activate(token: SessionToken): List<CoordinatorEffect> {
        activeToken = token
        nextSequence = 0L
        pendingTranslationRevisions.clear()
        resetSourceState()
        return coordinator.activate(token)
    }

    @Synchronized
    fun stopSession(token: SessionToken): List<CoordinatorEffect> {
        if (activeToken != token) {
            return listOf(CoordinatorEffect.Rejected(io.github.livetrans.domain.RejectReason.STALE_SESSION))
        }
        val effects = coordinator.deactivate(token)
        activeToken = null
        pendingTranslationRevisions.clear()
        resetSourceState()
        return effects
    }

    @Synchronized
    fun diagnosticState(): String {
        val pending = pendingSource()
        return "sequence=$nextSequence revision=$revision " +
            "sourceChars=${sourceFull.length} sourceConsumed=$consumedSource " +
            "sourcePendingChars=${pending.length} pendingTranslations=${pendingTranslationRevisions.size}"
    }

    @Synchronized
    fun accept(event: GeminiLiveEvent): List<CoordinatorEffect> {
        if (activeToken != event.token) {
            return listOf(CoordinatorEffect.Rejected(io.github.livetrans.domain.RejectReason.STALE_SESSION))
        }
        return when (event) {
            is GeminiLiveEvent.InterimInputTranscript -> updateSource(event.text, confirmed = false, finished = false)
            is GeminiLiveEvent.InputTranscript -> updateSource(event.text, confirmed = true, finished = event.finished)
            // Output transcription is intentionally ignored; text translation is segment-ID based.
            is GeminiLiveEvent.OutputTranscript,
            is GeminiLiveEvent.TurnCompleted,
            is GeminiLiveEvent.GoAway,
            is GeminiLiveEvent.Closed,
            is GeminiLiveEvent.Failed,
            is GeminiLiveEvent.Ready,
            is GeminiLiveEvent.ResumptionHandle -> emptyList()
        }
    }

    @Synchronized
    fun completeTranslation(
        token: SessionToken,
        id: SegmentId,
        sequence: Long,
        translatedText: String,
    ): List<CoordinatorEffect> {
        if (activeToken != token) {
            return listOf(CoordinatorEffect.Rejected(io.github.livetrans.domain.RejectReason.STALE_SESSION))
        }
        val sourceRevision = pendingTranslationRevisions[id]
            ?: return listOf(CoordinatorEffect.Rejected(io.github.livetrans.domain.RejectReason.TRANSLATION_NOT_PENDING))
        val now = audioClockMs().coerceAtLeast(0)
        val effects = coordinator.accept(
            LiveTranslationEvent.TranslationCompleted(
                token = token,
                segmentId = id,
                sequence = sequence,
                revision = sourceRevision + 1,
                translatedText = translatedText,
                audioTimestampMs = now,
            )
        )
        if (effects.none { it is CoordinatorEffect.Rejected }) pendingTranslationRevisions.remove(id)
        return effects
    }

    private fun updateSource(text: String, confirmed: Boolean, finished: Boolean): List<CoordinatorEffect> {
        val merged = merge(sourceFull, text)
        if (merged != sourceFull) sourceFull = merged
        val effects = mutableListOf<CoordinatorEffect>()
        if (confirmed) effects += commitConfirmedBoundaries(forceTail = finished)
        effects += emitDraft()
        return effects
    }

    private fun commitConfirmedBoundaries(forceTail: Boolean): List<CoordinatorEffect> {
        val effects = mutableListOf<CoordinatorEffect>()
        while (true) {
            val pending = pendingSource()
            if (pending.isBlank()) break
            val boundary = stableBoundary(pending) ?: if (forceTail) pending.length else break
            val source = pending.substring(0, boundary).trim()
            if (source.isBlank()) {
                consumedSource += boundary
                continue
            }
            effects += commitSource(source)
            consumedSource += boundary
            while (consumedSource < sourceFull.length && sourceFull[consumedSource].isWhitespace()) consumedSource++
        }
        return effects
    }

    private fun emitDraft(): List<CoordinatorEffect> {
        val source = pendingSource().trim()
        if (source.isBlank() || source == lastDraftSource) return emptyList()
        val token = activeToken ?: return emptyList()
        val now = audioClockMs().coerceAtLeast(0)
        if (firstAudioTimestampMs == 0L) firstAudioTimestampMs = now
        revision += 1
        lastDraftSource = source
        return coordinator.accept(
            LiveTranslationEvent.SourceUpdate(
                token, segmentId, nextSequence, revision, source, stable = false,
                audioTimestampMs = now.coerceAtLeast(firstAudioTimestampMs)
            )
        )
    }

    private fun commitSource(source: String): List<CoordinatorEffect> {
        val token = activeToken ?: return emptyList()
        val now = audioClockMs().coerceAtLeast(0)
        if (firstAudioTimestampMs == 0L) firstAudioTimestampMs = now
        revision += 1
        val id = segmentId
        val sequence = nextSequence
        val effects = coordinator.accept(
            LiveTranslationEvent.SourceUpdate(
                token, id, sequence, revision, source, stable = true,
                audioTimestampMs = now.coerceAtLeast(firstAudioTimestampMs)
            )
        )
        if (effects.any { it is CoordinatorEffect.RequestTranslation }) pendingTranslationRevisions[id] = revision
        nextSequence += 1
        resetDraft()
        return effects
    }

    /** Prefer sentence punctuation; long continuous speech falls back to a whitespace/character boundary. */
    private fun stableBoundary(text: String): Int? {
        for (index in text.indices) {
            val ch = text[index]
            val hasFollowingText = text.substring(index + 1).any { !it.isWhitespace() }
            // InputTranscript is a confirmed source snapshot. A sentence-ending
            // punctuation mark at its tail is already a safe segment boundary;
            // waiting for another word would leave complete short sentences untranslated.
            if (ch in TERMINATORS && (hasFollowingText || index == text.lastIndex)) return index + 1
            if (text.length > MAX_SEGMENT_CHARS && index >= MAX_SEGMENT_CHARS &&
                ch in charArrayOf(',', '，', '、') && hasFollowingText
            ) return index + 1
        }
        if (text.length <= MAX_SEGMENT_CHARS) return null
        val whitespace = text.lastIndexOfAny(charArrayOf(' ', '\n', '\t'), MAX_SEGMENT_CHARS)
        return if (whitespace >= MAX_SEGMENT_CHARS / 2) whitespace else MAX_SEGMENT_CHARS
    }

    /** Accept cumulative snapshots or incremental chunks while suppressing repeated overlap. */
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
        if (current.length >= 8 && commonPrefix >= minOf(current.length, next.length) * 0.6) return next
        val needsSpace = current.lastOrNull()?.isLetterOrDigit() == true &&
            next.firstOrNull()?.isLetterOrDigit() == true &&
            current.any { it in 'A'..'Z' || it in 'a'..'z' } &&
            next.any { it in 'A'..'Z' || it in 'a'..'z' }
        return current + (if (needsSpace) " " else "") + next
    }

    private fun pendingSource(): String =
        sourceFull.substring(consumedSource.coerceIn(0, sourceFull.length))

    private fun resetSourceState() {
        sourceFull = ""
        consumedSource = 0
        resetDraft()
    }

    private fun resetDraft() {
        revision = 0
        lastDraftSource = ""
        firstAudioTimestampMs = 0
        segmentId = SegmentId("${activeToken?.sessionId?.value ?: "inactive"}-$nextSequence")
    }

    companion object {
        private const val MAX_SEGMENT_CHARS = 180
        private val TERMINATORS = setOf('。', '！', '？', '!', '?', '.', '；', ';')
    }
}
