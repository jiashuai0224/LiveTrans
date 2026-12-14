# LiveTrans — Gemini 4 Native Translation Architecture

> Status: architecture baseline for the rebuild. This document supersedes the legacy ASR → text-MT pipeline design.

## 1. Product boundary
- Android is the first delivery target.
- One product flow supports TikTok LIVE and ordinary media playback.
- Audio is captured by platform adapters; model, transcript coordination, and presentation are platform-independent.
- Gemini 4 Live Translate performs continuous audio transcription. Each confirmed source segment is translated by a stateless Gemini text-generation request. No local ASR or non-Gemini speech fallback is used.
- Source language is automatic; target language defaults to Simplified Chinese.
- Media identity changes create a new isolated session and clear that media's live transcript/history view. Pause/resume does not create a new identity.

## 2. New runtime topology
```text
Android capture adapters
  ├─ TikTok LIVE room lifecycle adapter (LSPosed / app integration)
  └─ Android playback/media-session adapter
             │ PCM frames + monotonic timestamps
             └──────────────────────────────► Gemini audio input (original PCM)

       MediaSessionController
             │ SessionToken(epoch, mediaIdentity)
             ▼
       LiveTranslationEngine (Gemini 4 Live Translate)
             │ typed model events; no UI or database access
             ▼
       Source Segmenter + SubtitleCoordinator
         ├─ one stable segmentId per source clause
         ├─ immediate draft rendering
         ├─ stable-source translation request
         └─ stale-session / revision rejection
             │ independent stateless text request per segmentId
             ▼
       Gemini Text Translation Client
             │ completion tagged with original token + segmentId
             └──────────────► SubtitleCoordinator
                                  │ translated committed segment / live draft
                                  └──────────────► SubtitlePresenter (active overlay)
```

## 3. Module ownership
### domain/
- MediaIdentity, SessionToken, SubtitleSegmentId
- TranscriptRevision, SubtitleSegment, SegmentStatus
- LiveTranslationEvent and TranslationSessionState
- No Android, WebSocket, JSON, database, or view dependencies.

### engine-gemini/
- LiveTranslationEngine contract and Gemini implementation.
- Owns Live WebSocket setup, PCM serialization, protocol parsing, reconnect/backoff, session refresh, and model capability validation. A separate stateless Gemini text client translates finalized source segments using the same stored API key.
- Emits typed events with model event IDs / sequence metadata where available.
- Never writes history and never calls UI callbacks.
- Reconnect is transport recovery, not semantic completion. It must not turn unfinished text into a final segment.

### subtitle-coordinator/
- Owns source segment IDs, revisions, interim/final transitions, stable boundaries, deduplication, and stale-session rejection.
- Interim updates revise the same visible draft; they do not create new rows or translation requests.
- A confirmed source clause becomes STABLE and creates exactly one text-translation request carrying its token and segmentId.
- A translation response can update only the exact stable segment that created that request. There is no source/output transcript pairing, FIFO matching, or positional inference.
- A segment becomes COMMITTED only after its own non-empty translation succeeds. Until then, its source remains visible as a stable pending row.

### media-session/
- Owns session epochs and media identity.
- Switching media atomically invalidates the old token before starting the next engine session.
- Every asynchronous event carries its originating token; old-token events are discarded.
- LIVE and ordinary video use the same lifecycle contract. Their identity adapters differ, not their downstream pipeline.

### audio-capture-android/
- Captures and timestamps PCM frames, then forwards the original frames directly to the Gemini session.
- No local VAD, acoustic classifier, or audio-filtering side channel is part of the runtime pipeline.

### android-app/
- Capture adapters, foreground service, projection/permissions, LSPosed integration, overlay, settings, and export.
- UI observes presenter state; it does not own segmentation, translation, or persistence decisions.

## 4. Event and state rules
1. All events are tagged with a SessionToken containing a monotonically increasing epoch.
2. The coordinator rejects events whose token is not the active token.
3. Interim source revisions update the same draft ID; confirmed source segmentation creates a new stable ID for each clause.
4. Every translation request and callback carries the originating SessionToken, segmentId, and sequence. A callback can never update a different segment.
5. A stable source is not committed until its own translation succeeds. Translation completion order may differ from source order; snapshots are always presented in source sequence order.
6. A committed segment remains in the active coordinator's in-memory snapshot; there is no durable-history guarantee.
7. Transport reconnect preserves the active in-memory subtitle snapshot and discards only uncommitted model buffers; it does not synthesize final events.
8. Media switch invalidates the previous epoch immediately and clears the current in-memory subtitle list, then connects the new session without waiting for old network teardown.

## 5. Latency and segmentation policy
- Render interim source text immediately without waiting for translation.
- Split confirmed input at sentence punctuation; use a conservative maximum-character fallback for very long continuous speech.
- Submit each stable source segment immediately to the text endpoint; keep requests asynchronous and bounded in concurrency.
- Include up to three preceding completed bilingual segments as a context snapshot, without making their completion order a pairing signal.
- Keep the trailing unstable source draft editable. A stable source remains visible while its translation is pending or has failed.
- Bound every in-memory queue and expose queue depth / dropped-event counters in diagnostics.

## 6. Diagnostics
Structured, local, privacy-safe events include audio frame timestamps, sample rate, capture gaps and buffer depth; engine connect/setup/first-event latency, reconnect reason, model event type and sequence; coordinator revisions, pair wait time, duplicate/stale rejection, commit latency; repository write latency; overlay render latency and active session epoch.

Never log API keys, authorization headers, raw audio, or transcript text by default.

## 7. Failure semantics
- Network failure: keep already committed subtitles in the active in-memory session; invalidate incomplete engine buffers; reconnect with bounded exponential backoff.
- Session refresh / server go-away: same semantics as network recovery, never force-finalize drafts.
- Model emits only one side of a pair: keep it pending within a bounded window, then surface a diagnosable incomplete-pair event rather than fabricating the other side.
- Media switch: old callbacks become invalid synchronously before new audio is accepted.
- App/service shutdown: discard the in-memory subtitle list; unfinished drafts remain unfinished. A later service run starts with an empty subtitle list.

## 8. Rebuild sequence
1. Freeze the legacy pipeline as reference-only; do not extend its abstractions.
2. Define domain contracts and deterministic coordinator tests.
3. Verify the exact supported Gemini Live translation model and implement the engine against its current official protocol and protocol fixtures.
5. Implement media-session epochs and stale-event isolation.
6. Validate session-only in-memory subtitle retention and clearing; no durable repository is part of this product flow.
7. Connect Android capture and overlay adapters.
8. Add end-to-end tests for continuous speech, multilingual input, revisions, reconnect, duplicate events, and media switching.
9. Build and inspect the APK, verify signing, and only then provide a test artifact.

## 9. Explicitly out of scope for reuse
The following legacy concepts are not architectural foundations for this rebuild: LiveAsr, the legacy ASR→MT Pipeline, legacy CaptionSession, old Segmenter/LiveInterimSegmenter, and local ASR fallback. The current per-segment text translation client is an explicit part of this architecture; it is not the old continuously-fed translation queue.

## 10. Android integration now being built

- `android-app/` is the clean application entry point and depends only on the new domain, engine, coordinator, media-session, storage, and audio-capture modules.
- `audio-capture-android/` exposes the `PcmAudioSource` port. The current Android source uses MediaProjection playback capture at 16 kHz, mono, PCM16, in approximately 100 ms frames.
- `CompositePcmAudioSource` supports selecting one source per active media identity so Android playback capture and a future hook-fed source cannot double-submit the same audio.
- Ordinary media identity is observed through `MediaSessionManager`, including metadata and playback-state changes.
- TikTok LIVE room lifecycle is detected through the LSPosed entrypoint and a validated room-event receiver. The hook identifies room entry/exit; the current audio path remains Android playback capture, as in the reference branch.
- The capture bridge stamps frames with monotonic audio timestamps. The session controller rejects frames captured before the current media identity was activated.
- API keys are encrypted with an Android Keystore AES-GCM key; they are not written to diagnostics.
- The subtitle path consumes `serverContent.outputTranscription.text`. Gemini's generated 24 kHz speech audio is intentionally ignored because this product renders text subtitles, not translated voice playback. Committed subtitle segments remain in memory only for the active media session; service restart and media switch begin with an empty subtitle list.
- The target language code is `zh-Hans` (Simplified Chinese); source language detection remains automatic.

The legacy `:app`, `:core`, and `:desktop` modules have been removed from this Android-only development line. They are not dependencies of the new application.
