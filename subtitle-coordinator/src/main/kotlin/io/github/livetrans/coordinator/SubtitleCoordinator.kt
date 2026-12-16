package io.github.livetrans.coordinator

import io.github.livetrans.domain.CoordinatorEffect
import io.github.livetrans.domain.CoordinatorSnapshot
import io.github.livetrans.domain.LiveTranslationEvent
import io.github.livetrans.domain.RejectReason
import io.github.livetrans.domain.SegmentStatus
import io.github.livetrans.domain.SessionToken
import io.github.livetrans.domain.SubtitleSegment

/**
 * Owns transcript revisions and commit decisions. It has no Android, network, or database dependency.
 * Committed segments remain in the active in-memory snapshot only.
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
        val key = event.segmentId.value
        val old = live[key] ?: committed[key]

        return when (event) {
            is LiveTranslationEvent.PairUpdate -> acceptPair(event, old, key)
            is LiveTranslationEvent.Commit -> commit(event, old, key)
        }
    }

    private fun acceptPair(
        event: LiveTranslationEvent.PairUpdate,
        old: SubtitleSegment?,
        key: String,
    ): List<CoordinatorEffect> {
        if (event.translatedText.isBlank()) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.EMPTY_PAIR))
        }
        if (old != null && old.status == SegmentStatus.COMMITTED) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.COMMITTED_SEGMENT_IMMUTABLE))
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
            translatedText = event.translatedText.trim(),
            status = if (event.stable || old?.status == SegmentStatus.STABLE) SegmentStatus.STABLE else SegmentStatus.DRAFT,
            firstAudioTimestampMs = old?.firstAudioTimestampMs ?: event.audioTimestampMs,
            lastAudioTimestampMs = maxOf(old?.lastAudioTimestampMs ?: event.audioTimestampMs, event.audioTimestampMs),
        )
        live[key] = segment
        return listOf(CoordinatorEffect.Render(snapshot()))
    }

    private fun commit(
        event: LiveTranslationEvent.Commit,
        old: SubtitleSegment?,
        key: String,
    ): List<CoordinatorEffect> {
        if (old == null) return listOf(CoordinatorEffect.Rejected(RejectReason.EMPTY_PAIR))
        if (old.status == SegmentStatus.COMMITTED) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.COMMITTED_SEGMENT_IMMUTABLE))
        }
        if (event.sequence != old.sequence || event.revision < old.revision) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.STALE_REVISION))
        }
        val finalSegment = old.copy(
            revision = event.revision,
            status = SegmentStatus.COMMITTED,
            lastAudioTimestampMs = maxOf(old.lastAudioTimestampMs, event.audioTimestampMs),
        )
        live.remove(key)
        committed[key] = finalSegment
        trimCommittedHistory()
        return listOf(CoordinatorEffect.Render(snapshot()))
    }

    private fun trimCommittedHistory() {
        while (committed.size > MAX_COMMITTED_SEGMENTS) {
            val oldestKey = committed.keys.firstOrNull() ?: break
            committed.remove(oldestKey)
        }
    }

    @Synchronized
    fun discardDraft(token: SessionToken, segmentId: io.github.livetrans.domain.SegmentId): List<CoordinatorEffect> {
        if (activeToken != token) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.STALE_SESSION))
        }
        val existing = live[segmentId.value] ?: return emptyList()
        if (existing.status == SegmentStatus.COMMITTED) {
            return listOf(CoordinatorEffect.Rejected(RejectReason.COMMITTED_SEGMENT_IMMUTABLE))
        }
        live.remove(segmentId.value)
        return listOf(CoordinatorEffect.Render(snapshot()))
    }

    /**
     * Ends the active media scope and publishes an empty display snapshot.
     * Clears all in-memory subtitle state at the end of the active media scope.
     */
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
        liveSegments = live.values.toList(),
        committedSegments = committed.values.toList(),
    )

    private companion object {
        const val MAX_COMMITTED_SEGMENTS = 200
    }
}
