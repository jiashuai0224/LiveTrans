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
    /** Must return the latest monotonic audio-capture timestamp, not wall-clock time. */
    private val audioClockMs: () -> Long,
) {
    private enum class OutputMode { UNKNOWN, CUMULATIVE, INCREMENTAL }

    private var activeToken: SessionToken? = null
    private var nextSequence = 0L
    private var revision = 0L
    private var outputFull = ""
    private var consumedOutput = 0
    private var compactedPrefixTail = ""
    private var outputMode = OutputMode.UNKNOWN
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
        val merged = merge(outputFull, text)
        if (merged == outputFull) return emptyList()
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
        compactCommittedPrefixIfNeeded()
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
        val timestamp = now.coerceAtLeast(firstAudioTimestampMs)
        val update = LiveTranslationEvent.PairUpdate(
            token = token,
            segmentId = segmentId,
            sequence = nextSequence,
            revision = revision + 1,
            sourceText = "",
            translatedText = translatedText,
            stable = true,
            audioTimestampMs = timestamp,
        )
        revision += 1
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
        compactedPrefixTail = ""
        outputMode = OutputMode.UNKNOWN
    }

    private fun resetSegment() {
        revision = 0
        lastDraft = ""
        firstAudioTimestampMs = 0
        segmentId = SegmentId("segment-$nextSequence")
    }

    private fun pendingOutput(): String =
        outputFull.substring(consumedOutput.coerceIn(0, outputFull.length))

    /**
     * Once a cumulative stream has been recognized, later snapshots may shorten or rewrite its
     * uncommitted tail. Already committed text remains immutable. Incremental streams continue
     * to append only their non-overlapping suffix.
     */
    private fun merge(current: String, incoming: String): String {
        val next = incoming.trim()
        if (next.isEmpty() || current == next || current.endsWith(next)) return current

        val afterCompactedPrefix = suffixAfterCompactedPrefix(next)
        if (afterCompactedPrefix != null) {
            outputMode = OutputMode.CUMULATIVE
            return reconcileCumulative(current, afterCompactedPrefix)
        }

        if (current.isEmpty()) return next
        if (next.startsWith(current)) {
            outputMode = OutputMode.CUMULATIVE
            return next
        }

        if (outputMode == OutputMode.CUMULATIVE) {
            return reconcileCumulative(current, next)
        }

        if (current.startsWith(next)) return current

        val overlapLimit = minOf(current.length, next.length, MAX_INCREMENTAL_OVERLAP)
        for (overlap in overlapLimit downTo 1) {
            if (current.regionMatches(current.length - overlap, next, 0, overlap, ignoreCase = false)) {
                outputMode = OutputMode.INCREMENTAL
                return current + next.substring(overlap)
            }
        }

        val commonPrefix = current.zip(next).takeWhile { it.first == it.second }.size
        val commonSuffix = commonSuffixLength(current, next)
        val minimumLength = minOf(current.length, next.length)
        if (minimumLength >= MIN_REVISION_LENGTH &&
            (commonPrefix >= minimumLength * REVISION_SIMILARITY ||
                commonSuffix >= minimumLength * REVISION_SIMILARITY)) {
            outputMode = OutputMode.CUMULATIVE
            return reconcileCumulative(current, next)
        }

        outputMode = OutputMode.INCREMENTAL
        val needsSpace = current.lastOrNull()?.isLetterOrDigit() == true &&
            next.firstOrNull()?.isLetterOrDigit() == true &&
            current.any { it in 'A'..'Z' || it in 'a'..'z' } &&
            next.any { it in 'A'..'Z' || it in 'a'..'z' }
        return current + (if (needsSpace) " " else "") + next
    }

    private fun reconcileCumulative(current: String, incomingSnapshot: String): String {
        val committedLength = consumedOutput.coerceIn(0, current.length)
        if (committedLength == 0) return incomingSnapshot

        val committedPrefix = current.substring(0, committedLength)
        if (incomingSnapshot.startsWith(committedPrefix)) return incomingSnapshot

        // A later snapshot may revise committed wording. Keep committed subtitles immutable and
        // recover only the tail after a sufficiently distinctive suffix of the committed prefix.
        val anchor = committedPrefix.takeLast(COMPACTED_ANCHOR_CHARS)
        if (anchor.length >= MIN_COMPACTED_ANCHOR_CHARS) {
            val anchorIndex = incomingSnapshot.lastIndexOf(anchor)
            if (anchorIndex >= 0) {
                return committedPrefix + incomingSnapshot.substring(anchorIndex + anchor.length)
            }
        }
        // We cannot safely align this snapshot without rewriting committed history.
        return current
    }

    private fun suffixAfterCompactedPrefix(snapshot: String): String? {
        val anchor = compactedPrefixTail
        if (anchor.length < MIN_COMPACTED_ANCHOR_CHARS) return null
        val anchorIndex = snapshot.lastIndexOf(anchor)
        if (anchorIndex < 0) return null
        return snapshot.substring(anchorIndex + anchor.length)
    }

    private fun compactCommittedPrefixIfNeeded() {
        if (consumedOutput < COMPACT_AFTER_CHARS) return
        val committedPrefix = outputFull.substring(0, consumedOutput.coerceIn(0, outputFull.length))
        compactedPrefixTail = (compactedPrefixTail + committedPrefix).takeLast(COMPACTED_ANCHOR_CHARS)
        outputFull = outputFull.substring(consumedOutput.coerceIn(0, outputFull.length))
        consumedOutput = 0
        // The visible draft has not changed; do not emit it again after compaction.
        lastDraft = pendingOutput().trim()
    }

    private fun commonSuffixLength(left: String, right: String): Int {
        var length = 0
        val limit = minOf(left.length, right.length)
        while (length < limit && left[left.length - 1 - length] == right[right.length - 1 - length]) {
            length++
        }
        return length
    }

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

    private companion object {
        const val MAX_INCREMENTAL_OVERLAP = 256
        const val MIN_REVISION_LENGTH = 8
        const val REVISION_SIMILARITY = 0.6
        const val COMPACT_AFTER_CHARS = 4096
        const val COMPACTED_ANCHOR_CHARS = 96
        const val MIN_COMPACTED_ANCHOR_CHARS = 32
    }
}
