package io.github.livetrans.coordinator

import io.github.livetrans.domain.CoordinatorEffect
import io.github.livetrans.domain.LiveTranslationEvent
import io.github.livetrans.domain.RejectReason
import io.github.livetrans.domain.SegmentId
import io.github.livetrans.domain.SessionToken
import io.github.livetrans.engine.gemini.GeminiLiveEvent

/**
 * Converts Gemini OutputTranscription into revisable subtitle segments.
 *
 * InputTranscription is deliberately ignored: the translated output is the sole subtitle source,
 * so display and segmentation never wait for a second transcript channel to arrive or align.
 */
class GeminiTranscriptPairer(
    private val coordinator: SubtitleCoordinator,
    /** Called for every raw translated chunk before the merge result is applied. */
    private val onOutputChunkMerged: (raw: String, before: String, after: String) -> Unit = { _, _, _ -> },
    /** Must return the latest monotonic audio-capture timestamp, not wall-clock time. */
    private val audioClockMs: () -> Long,
) {
    private var activeToken: SessionToken? = null
    private var nextSequence = 0L
    private var revision = 0L
    private var outputFull = ""
    private var consumedOutput = 0
    private var lastDraft = ""
    private var firstAudioTimestampMs = 0L
    private var segmentId = SegmentId("segment-0")

    @Synchronized
    fun activate(token: SessionToken): List<CoordinatorEffect> {
        activeToken = token
        nextSequence = 0L
        resetTurn()
        return coordinator.activate(token)
    }

    @Synchronized
    fun stopSession(token: SessionToken): List<CoordinatorEffect> {
        if (activeToken != token) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.STALE_SESSION))
        }
        val effects = coordinator.deactivate(token)
        activeToken = null
        resetTurn()
        return effects
    }

    @Synchronized
    fun accept(event: GeminiLiveEvent): List<CoordinatorEffect> {
        if (activeToken != event.token) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.STALE_SESSION))
        }
        return when (event) {
            is GeminiLiveEvent.OutputTranscript -> acceptOutput(event.text)
            is GeminiLiveEvent.TurnCompleted -> finishTurn()
            // Kept as a transport event for diagnostics/compatibility only. It never enters subtitle state.
            is GeminiLiveEvent.InputTranscript,
            is GeminiLiveEvent.GoAway,
            is GeminiLiveEvent.Closed,
            is GeminiLiveEvent.Failed,
            is GeminiLiveEvent.Ready,
            is GeminiLiveEvent.ResumptionHandle -> emptyList()
        }
    }

    private fun acceptOutput(text: String): List<CoordinatorEffect> {
        val before = outputFull
        val merged = TranscriptTextMerger.merge(before, text)
        runCatching { onOutputChunkMerged(text, before, merged) }
        if (merged == before) return emptyList()
        outputFull = merged
        val effects = processStableClauses()
        effects += emitDraft()
        return effects
    }

    /**
     * Commit a clause only after terminal punctuation has following translated text.
     * The trailing clause remains revisable and is continuously rendered as a live draft.
     */
    private fun processStableClauses(): MutableList<CoordinatorEffect> {
        val effects = mutableListOf<CoordinatorEffect>()
        while (true) {
            val pending = pendingOutput()
            val boundary = stableBoundary(pending) ?: break
            val clause = pending.substring(0, boundary).trim()
            if (clause.isEmpty()) break
            effects += commitClause(clause)
            consumedOutput += boundary
            while (consumedOutput < outputFull.length && outputFull[consumedOutput].isWhitespace()) {
                consumedOutput++
            }
        }
        return effects
    }

    private fun emitDraft(): List<CoordinatorEffect> {
        val translation = pendingOutput().trim()
        if (translation.isBlank() || translation == lastDraft) return emptyList()
        val token = activeToken ?: return emptyList()
        val now = audioClockMs().coerceAtLeast(0)
        if (firstAudioTimestampMs == 0L) firstAudioTimestampMs = now
        revision += 1
        lastDraft = translation
        return coordinator.accept(
            LiveTranslationEvent.PairUpdate(
                token = token,
                segmentId = segmentId,
                sequence = nextSequence,
                revision = revision,
                sourceText = "",
                translatedText = translation,
                stable = false,
                audioTimestampMs = now.coerceAtLeast(firstAudioTimestampMs),
            )
        )
    }

    private fun commitClause(translatedText: String): List<CoordinatorEffect> {
        val token = activeToken ?: return emptyList()
        val now = audioClockMs().coerceAtLeast(0)
        if (firstAudioTimestampMs == 0L) firstAudioTimestampMs = now
        revision += 1
        val timestamp = now.coerceAtLeast(firstAudioTimestampMs)
        val update = LiveTranslationEvent.PairUpdate(
            token = token,
            segmentId = segmentId,
            sequence = nextSequence,
            revision = revision,
            sourceText = "",
            translatedText = translatedText,
            stable = true,
            audioTimestampMs = timestamp,
        )
        val effects = coordinator.accept(update).toMutableList()
        effects += coordinator.accept(
            LiveTranslationEvent.Commit(token, segmentId, nextSequence, revision, timestamp)
        )
        nextSequence += 1
        resetSegment()
        return effects
    }

    private fun finishTurn(): List<CoordinatorEffect> {
        val effects = processStableClauses()
        val trailing = pendingOutput().trim()
        if (trailing.isNotBlank()) {
            effects += commitClause(trailing)
        } else {
            val token = activeToken
            if (token != null) effects += coordinator.discardDraft(token, segmentId)
            resetSegment()
        }
        resetTurnBuffers()
        return effects
    }

    private fun resetTurn() {
        resetTurnBuffers()
        resetSegment()
    }

    private fun resetTurnBuffers() {
        outputFull = ""
        consumedOutput = 0
    }

    private fun resetSegment() {
        revision = 0
        lastDraft = ""
        firstAudioTimestampMs = 0
        segmentId = SegmentId("segment-$nextSequence")
    }

    private fun pendingOutput(): String =
        outputFull.substring(consumedOutput.coerceIn(0, outputFull.length))

    private fun stableBoundary(text: String): Int? {
        for (index in text.indices) {
            val ch = text[index]
            val terminal = ch in charArrayOf('。', '！', '？', '!', '?', '；', ';')
            val period = ch == '.' && index + 1 < text.length && text[index + 1].isWhitespace()
            val longClauseComma = text.length > 180 && ch in charArrayOf(',', '，', '、')
            if ((terminal || period || longClauseComma) &&
                text.substring(index + 1).any { !it.isWhitespace() }) {
                return index + 1
            }
        }
        return null
    }

}
