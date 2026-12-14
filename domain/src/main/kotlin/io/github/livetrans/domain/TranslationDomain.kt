package io.github.livetrans.domain

@JvmInline
value class SessionId(val value: String)

@JvmInline
value class SegmentId(val value: String)

@JvmInline
value class MediaKey(val value: String)

data class SessionToken(
    val sessionId: SessionId,
    val epoch: Long,
    val mediaKey: MediaKey,
) {
    init { require(epoch >= 0) }
}

enum class SegmentStatus { DRAFT, STABLE, COMMITTED }

data class SubtitleSegment(
    val id: SegmentId,
    val token: SessionToken,
    val sequence: Long,
    val revision: Long,
    val sourceText: String,
    val translatedText: String,
    val status: SegmentStatus,
    val firstAudioTimestampMs: Long,
    val lastAudioTimestampMs: Long,
) {
    init {
        require(sequence >= 0)
        require(revision >= 0)
        require(firstAudioTimestampMs >= 0)
        require(lastAudioTimestampMs >= firstAudioTimestampMs)
    }
}

data class TranslationContext(
    val sourceText: String,
    val translatedText: String,
)

data class SegmentTranslationRequest(
    val token: SessionToken,
    val segmentId: SegmentId,
    val sequence: Long,
    val sourceText: String,
    val context: List<TranslationContext>,
)

sealed interface LiveTranslationEvent {
    val token: SessionToken
    val segmentId: SegmentId
    val sequence: Long
    val revision: Long

    data class SourceUpdate(
        override val token: SessionToken,
        override val segmentId: SegmentId,
        override val sequence: Long,
        override val revision: Long,
        val sourceText: String,
        val stable: Boolean,
        val audioTimestampMs: Long,
    ) : LiveTranslationEvent

    data class TranslationCompleted(
        override val token: SessionToken,
        override val segmentId: SegmentId,
        override val sequence: Long,
        override val revision: Long,
        val translatedText: String,
        val audioTimestampMs: Long,
    ) : LiveTranslationEvent
}

data class CoordinatorSnapshot(
    val activeToken: SessionToken?,
    val liveSegments: List<SubtitleSegment>,
    val committedSegments: List<SubtitleSegment>,
)

sealed interface CoordinatorEffect {
    data class Render(val snapshot: CoordinatorSnapshot) : CoordinatorEffect
    data class RequestTranslation(val request: SegmentTranslationRequest) : CoordinatorEffect
    data class Rejected(val reason: RejectReason) : CoordinatorEffect
}

enum class RejectReason {
    NO_ACTIVE_SESSION,
    STALE_SESSION,
    EMPTY_PAIR,
    STALE_REVISION,
    COMMITTED_SEGMENT_IMMUTABLE,
    IDENTITY_MISMATCH,
    SEGMENT_ALREADY_STABLE,
    TRANSLATION_NOT_PENDING,
}
