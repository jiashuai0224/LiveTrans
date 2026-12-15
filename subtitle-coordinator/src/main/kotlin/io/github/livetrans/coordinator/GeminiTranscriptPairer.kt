package io.github.livetrans.coordinator

import io.github.livetrans.domain.CoordinatorEffect
import io.github.livetrans.domain.LiveTranslationEvent
import io.github.livetrans.domain.RejectReason
import io.github.livetrans.domain.SegmentId
import io.github.livetrans.domain.SessionToken
import io.github.livetrans.engine.gemini.GeminiLiveEvent

/**
 * Joins Gemini's independent input/output transcription side channels and incrementally commits
 * aligned clauses. Since the model does not expose a shared segment ID, clauses are paired in order
 * only when both channels expose a confirmed boundary; the trailing clause remains revisable.
 */
class GeminiTranscriptPairer(
    private val coordinator: SubtitleCoordinator,
    /** Diagnostic-only observer. It must not feed back into pairing decisions. */
    private val trace: (String) -> Unit = {},
    /** Must return the latest monotonic audio-capture timestamp, not wall-clock time. */
    private val audioClockMs: () -> Long,
) {
    private var activeToken: SessionToken? = null
    private var nextSequence = 0L
    private var revision = 0L
    private var sourceFull = ""
    private var translationFull = ""
    private var consumedSource = 0
    private var consumedTranslation = 0
    private var sourceDirty = false
    private var translationDirty = false
    private var lastDraftSource = ""
    private var lastDraftTranslation = ""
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
        // Clear both draft and committed rows from the active overlay snapshot.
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
            is GeminiLiveEvent.InputTranscript -> {
                val before = sourceFull
                val merged = merge(sourceFull, event.text)
                recordTrace("event channel=input incomingChars=${event.text.length} incoming=${logText(event.text)} beforeChars=${before.length} before=${logText(before)} afterChars=${merged.length} after=${logText(merged)} sourceConsumed=$consumedSource translationConsumed=$consumedTranslation translationBufferChars=${translationFull.length} translationBuffer=${logText(translationFull)} strategy=${mergeStrategy(before, event.text)} finished=${event.finished} audioClockMs=${audioClockMs()}")
                if (merged != sourceFull) {
                    sourceFull = merged
                    sourceDirty = true
                }
                emitPairedRevision()
            }
            is GeminiLiveEvent.OutputTranscript -> {
                val before = translationFull
                val merged = merge(translationFull, event.text)
                recordTrace("event channel=output incomingChars=${event.text.length} incoming=${logText(event.text)} beforeChars=${before.length} before=${logText(before)} afterChars=${merged.length} after=${logText(merged)} sourceBufferChars=${sourceFull.length} sourceBuffer=${logText(sourceFull)} sourceConsumed=$consumedSource translationConsumed=$consumedTranslation strategy=${mergeStrategy(before, event.text)} finished=${event.finished} audioClockMs=${audioClockMs()}")
                if (merged != translationFull) {
                    translationFull = merged
                    translationDirty = true
                }
                emitPairedRevision()
            }
            is GeminiLiveEvent.TurnCompleted -> finishTurn()
            // A transport interruption is not a media/session boundary. Keep the visible draft
            // and transcript buffers so a reconnect/resumed stream can continue the same segment.
            // Explicit stop or media replacement calls stopSession/activate and clears it safely.
            is GeminiLiveEvent.GoAway,
            is GeminiLiveEvent.Closed,
            is GeminiLiveEvent.Failed,
            is GeminiLiveEvent.Ready,
            is GeminiLiveEvent.ResumptionHandle,
            is GeminiLiveEvent.ProtocolTrace,
            is GeminiLiveEvent.ModelTurnTrace -> emptyList()
        }
    }

    private fun emitPairedRevision(): List<CoordinatorEffect> {
        if (!sourceDirty && !translationDirty) return emptyList()
        if (sourceFull.isBlank() || translationFull.isBlank()) {
            recordTrace("waiting sourceChars=${sourceFull.length} translationChars=${translationFull.length} sourceDirty=$sourceDirty translationDirty=$translationDirty sourceConsumed=$consumedSource translationConsumed=$consumedTranslation")
            return emptyList()
        }
        sourceDirty = false
        translationDirty = false
        val effects = processStableClauses()
        effects += emitDraft()
        return effects
    }

    /**
     * A clause is committed only after a terminator has following text in BOTH transcript streams.
     * This look-ahead avoids treating the still-growing tail as final during continuous speech.
     */
    private fun processStableClauses(): MutableList<CoordinatorEffect> {
        val effects = mutableListOf<CoordinatorEffect>()
        while (true) {
            val sourcePending = pendingSource()
            val translationPending = pendingTranslation()
            if (sourcePending.isBlank() || translationPending.isBlank()) break
            val sourceBoundary = stableBoundary(sourcePending)
            val translationBoundary = stableBoundary(translationPending)
            recordTrace("boundary seq=$nextSequence sourceBoundary=${sourceBoundary ?: "none"} translationBoundary=${translationBoundary ?: "none"} sourcePending=${logText(sourcePending)} translationPending=${logText(translationPending)} sourceLookAhead=${sourceBoundary?.let { sourcePending.substring(it).any { ch -> !ch.isWhitespace() } } ?: false} translationLookAhead=${translationBoundary?.let { translationPending.substring(it).any { ch -> !ch.isWhitespace() } } ?: false}")
            if (sourceBoundary == null || translationBoundary == null) break
            val sourceClause = sourcePending.substring(0, sourceBoundary).trim()
            val translationClause = translationPending.substring(0, translationBoundary).trim()
            recordTrace("candidate seq=$nextSequence sourceClause=${logText(sourceClause)} translationClause=${logText(translationClause)}")
            if (sourceClause.isEmpty() || translationClause.isEmpty()) break
            effects += commitPair(sourceClause, translationClause)
            consumedSource += sourceBoundary
            consumedTranslation += translationBoundary
            while (consumedSource < sourceFull.length && sourceFull[consumedSource].isWhitespace()) consumedSource++
            while (consumedTranslation < translationFull.length && translationFull[consumedTranslation].isWhitespace()) consumedTranslation++
        }
        return effects
    }

    private fun emitDraft(): List<CoordinatorEffect> {
        val source = pendingSource().trim()
        val translation = pendingTranslation().trim()
        if (source.isBlank() || translation.isBlank()) return emptyList()
        if (source == lastDraftSource && translation == lastDraftTranslation) return emptyList()
        val token = activeToken ?: return emptyList()
        val now = audioClockMs().coerceAtLeast(0)
        if (firstAudioTimestampMs == 0L) firstAudioTimestampMs = now
        revision += 1
        lastDraftSource = source
        lastDraftTranslation = translation
        recordTrace("draft segment=${segmentId.value} seq=$nextSequence revision=$revision source=${logText(source)} translation=${logText(translation)} audioTimestampMs=$now")
        return coordinator.accept(
            LiveTranslationEvent.PairUpdate(
                token = token,
                segmentId = segmentId,
                sequence = nextSequence,
                revision = revision,
                sourceText = source,
                translatedText = translation,
                stable = false,
                audioTimestampMs = now.coerceAtLeast(firstAudioTimestampMs),
            )
        )
    }

    private fun commitPair(sourceText: String, translatedText: String): List<CoordinatorEffect> {
        val token = activeToken ?: return emptyList()
        val now = audioClockMs().coerceAtLeast(0)
        if (firstAudioTimestampMs == 0L) firstAudioTimestampMs = now
        revision += 1
        val timestamp = now.coerceAtLeast(firstAudioTimestampMs)
        recordTrace("commit segment=${segmentId.value} seq=$nextSequence revision=$revision source=${logText(sourceText)} translation=${logText(translatedText)} audioTimestampMs=$timestamp")
        val update = LiveTranslationEvent.PairUpdate(
            token, segmentId, nextSequence, revision,
            sourceText, translatedText, stable = true, audioTimestampMs = timestamp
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
        recordTrace("turn-complete sourceFull=${logText(sourceFull)} translationFull=${logText(translationFull)} sourceConsumed=$consumedSource translationConsumed=$consumedTranslation")
        val effects = processStableClauses()
        val source = pendingSource().trim()
        val translation = pendingTranslation().trim()
        recordTrace("turn-tail source=${logText(source)} translation=${logText(translation)}")
        if (source.isNotBlank() && translation.isNotBlank()) {
            effects += commitPair(source, translation)
        } else {
            val token = activeToken
            if (token != null) effects += coordinator.discardDraft(token, segmentId)
            if (source.isNotBlank() || translation.isNotBlank()) nextSequence += 1
            resetSegment()
        }
        recordTrace("turn-complete-result nextSequence=$nextSequence effects=${effects.size}")
        resetTurnBuffers()
        return effects
    }

    private fun discardIncompleteTurn(): List<CoordinatorEffect> {
        val token = activeToken ?: return emptyList()
        val effects = coordinator.discardDraft(token, segmentId)
        if (pendingSource().isNotBlank() || pendingTranslation().isNotBlank()) nextSequence += 1
        resetTurn()
        return effects
    }

    private fun resetTurn() {
        resetTurnBuffers()
        resetSegment()
    }

    private fun resetTurnBuffers() {
        sourceFull = ""
        translationFull = ""
        consumedSource = 0
        consumedTranslation = 0
        sourceDirty = false
        translationDirty = false
    }

    private fun resetSegment() {
        revision = 0
        lastDraftSource = ""
        lastDraftTranslation = ""
        firstAudioTimestampMs = 0
        segmentId = SegmentId("segment-$nextSequence")
    }

    private fun pendingSource(): String =
        sourceFull.substring(consumedSource.coerceIn(0, sourceFull.length))

    private fun pendingTranslation(): String =
        translationFull.substring(consumedTranslation.coerceIn(0, translationFull.length))

    private fun stableBoundary(text: String): Int? {
        for (index in text.indices) {
            val ch = text[index]
            // Only sentence-final punctuation may advance a cross-channel commit.
            // Commas/semicolons are not reliable alignment markers: the two transcript
            // channels often place them at different semantic positions.
            val terminal = ch in charArrayOf('。', '！', '？', '!', '?')
            val period = ch == '.' && index + 1 < text.length && text[index + 1].isWhitespace()
            if ((terminal || period) &&
                text.substring(index + 1).any { !it.isWhitespace() }) {
                return index + 1
            }
        }
        return null
    }

    /** Logging failures must never interrupt the subtitle pipeline. */
    private fun recordTrace(message: String) {
        runCatching { trace(message) }
    }

    private fun logText(value: String): String =
        value.replace(Regex("[\\r\\n]+"), " ").replace("|", "\\|")

    /** Describes the existing merge branch for diagnostics; it does not affect the merge. */
    private fun mergeStrategy(current: String, incoming: String): String {
        val next = incoming.trim()
        return when {
            next.isEmpty() -> "empty"
            current == next -> "identical"
            current.endsWith(next) -> "already-suffix"
            current.isEmpty() -> "initial"
            next.startsWith(current) -> "cumulative-snapshot"
            current.startsWith(next) -> "older-prefix"
            (minOf(current.length, next.length, 256) downTo 1).any {
                current.regionMatches(current.length - it, next, 0, it, ignoreCase = false)
            } -> "overlap-append"
            current.length >= 8 &&
                current.zip(next).takeWhile { it.first == it.second }.size >= minOf(current.length, next.length) * 0.6 -> "common-prefix-replace"
            else -> "append"
        }
    }

    /** Accepts either cumulative snapshots or incremental chunks, suppressing repeated overlap. */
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
}
