package io.github.livetrans.coordinator

import io.github.livetrans.domain.CoordinatorEffect
import io.github.livetrans.domain.CoordinatorSnapshot
import io.github.livetrans.domain.LiveTranslationEvent
import io.github.livetrans.domain.RejectReason
import io.github.livetrans.domain.SegmentStatus
import io.github.livetrans.domain.SessionToken
import io.github.livetrans.domain.SubtitleSegment
import io.github.livetrans.domain.SegmentTranslationRequest
import io.github.livetrans.domain.TranslationContext

/**
 * Owns the two-layer subtitle lifecycle:
 * DRAFT = source text is still revisable;
 * STABLE = source is fixed and its own translation request is pending;
 * COMMITTED = that segment's translation has returned successfully.
 *
 * All state is in-memory and scoped to the active media token.
 */
class SubtitleCoordinator {
    private var activeToken: SessionToken? = null
    private val live = linkedMapOf<String, SubtitleSegment>()
    private val committed = linkedMapOf<String, SubtitleSegment>()

    @Synchronized
    fun activate(token: SessionToken): List<CoordinatorEffect> {
        val current = activeToken
        if (current == token) return emptyList()
        if (current != null && token.epoch <= current.epoch) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.STALE_SESSION))
        }
        activeToken = token
        live.clear()
        committed.clear()
        return listOf(CoordinatorEffect.Render(snapshot()))
    }

    @Synchronized
    fun accept(event: LiveTranslationEvent): List<CoordinatorEffect> {
        val token = activeToken
            ?: return listOf(CoordinatorEffect.Rejected(RejectReason.NO_ACTIVE_SESSION))
        if (event.token != token) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.STALE_SESSION))
        }
        return when (event) {
            is LiveTranslationEvent.SourceUpdate -> acceptSource(event)
            is LiveTranslationEvent.TranslationCompleted -> acceptTranslation(event)
        }
    }

    private fun acceptSource(event: LiveTranslationEvent.SourceUpdate): List<CoordinatorEffect> {
        if (event.sourceText.isBlank()) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.EMPTY_PAIR))
        }
        val key = event.segmentId.value
        val old = live[key] ?: committed[key]
        if (old?.status == SegmentStatus.COMMITTED) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.COMMITTED_SEGMENT_IMMUTABLE))
        }
        if (old?.status == SegmentStatus.STABLE) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.SEGMENT_ALREADY_STABLE))
        }
        if (old != null && event.revision <= old.revision) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.STALE_REVISION))
        }
        if (old != null && event.sequence != old.sequence) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.IDENTITY_MISMATCH))
        }
        val segment = SubtitleSegment(
            id = event.segmentId,
            token = event.token,
            sequence = event.sequence,
            revision = event.revision,
            sourceText = event.sourceText.trim(),
            translatedText = "",
            status = if (event.stable) SegmentStatus.STABLE else SegmentStatus.DRAFT,
            firstAudioTimestampMs = old?.firstAudioTimestampMs ?: event.audioTimestampMs,
            lastAudioTimestampMs = maxOf(old?.lastAudioTimestampMs ?: event.audioTimestampMs, event.audioTimestampMs),
        )
        live[key] = segment
        val effects = mutableListOf<CoordinatorEffect>(CoordinatorEffect.Render(snapshot()))
        if (event.stable) {
            val context = (committed.values + live.values)
                .filter { it.id != event.segmentId }
                .sortedBy { it.sequence }
                .takeLast(CONTEXT_SEGMENTS)
                .map { TranslationContext(it.sourceText, it.translatedText) }
            effects += CoordinatorEffect.RequestTranslation(
                SegmentTranslationRequest(
                    token = event.token,
                    segmentId = event.segmentId,
                    sequence = event.sequence,
                    sourceText = segment.sourceText,
                    context = context,
                )
            )
        }
        return effects
    }

    private fun acceptTranslation(event: LiveTranslationEvent.TranslationCompleted): List<CoordinatorEffect> {
        if (event.translatedText.isBlank()) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.EMPTY_PAIR))
        }
        val key = event.segmentId.value
        val old = live[key]
            ?: return listOf(CoordinatorEffect.Rejected(RejectReason.TRANSLATION_NOT_PENDING))
        if (old.token != event.token || old.sequence != event.sequence) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.IDENTITY_MISMATCH))
        }
        if (old.status != SegmentStatus.STABLE) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.TRANSLATION_NOT_PENDING))
        }
        if (event.revision <= old.revision) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.STALE_REVISION))
        }
        val completed = old.copy(
            revision = event.revision,
            translatedText = event.translatedText.trim(),
            status = SegmentStatus.COMMITTED,
            lastAudioTimestampMs = maxOf(old.lastAudioTimestampMs, event.audioTimestampMs),
        )
        live.remove(key)
        committed[key] = completed
        return listOf(CoordinatorEffect.Render(snapshot()))
    }

    @Synchronized
    fun discardDraft(token: SessionToken, segmentId: io.github.livetrans.domain.SegmentId): List<CoordinatorEffect> {
        if (activeToken != token) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.STALE_SESSION))
        }
        val existing = live[segmentId.value] ?: return emptyList()
        if (existing.status != SegmentStatus.DRAFT) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.SEGMENT_ALREADY_STABLE))
        }
        live.remove(segmentId.value)
        return listOf(CoordinatorEffect.Render(snapshot()))
    }

    @Synchronized
    fun deactivate(token: SessionToken): List<CoordinatorEffect> {
        if (activeToken != token) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.STALE_SESSION))
        }
        activeToken = null
        live.clear()
        committed.clear()
        return listOf(CoordinatorEffect.Render(snapshot()))
    }

    @Synchronized
    fun snapshot(): CoordinatorSnapshot = CoordinatorSnapshot(
        activeToken = activeToken,
        liveSegments = live.values.sortedBy { it.sequence },
        committedSegments = committed.values.sortedBy { it.sequence },
    )

    companion object {
        private const val CONTEXT_SEGMENTS = 3
    }
}
