# LiveTrans audio-model evaluation

This branch is an isolated evaluation harness. It does not change production audio capture,
Silero VAD, music gating, Gemini delivery, subtitle handling, or media-session behavior.

## Candidate contract

The JVM-side `StreamingAudioProcessor` contract and metric evaluator live under
`src/test`. Device-dependent candidates live under `src/androidTest`, because ONNX Runtime's
Android native backend must be exercised on an Android device. A candidate receives ordered
16 kHz mono float PCM frames and must return exactly the same number of samples. Stateful
processors retain recurrent/STFT state between calls and clear it in `reset()`.

No candidate is wired into `PlaybackTranslationBridge` or the production app in this phase.

## GTCRN candidate

The first device-side candidate is a streaming ONNX Runtime adapter for the official GTCRN model.

- Upstream model revision: `Xiaobin-Rong/gtcrn@3862c44808dca492ea5a8a145d2dc2a1028d08c8`
- Model SHA-256 is checked at build time; unexpected bytes fail the build.
- The model is downloaded only for the `androidTest` asset source set.
- The production `main` assets and Release APK do not include the GTCRN model.
- Input is 16 kHz mono float PCM, 256 samples per frame (16 ms).
- The adapter maintains STFT overlap and the model's convolution, temporal and recurrent caches.
- The instrumentation smoke test checks model loading, frame length, finite output, inference timing
  and reset behavior. It does not claim speech/music separation quality.

CI compiles the instrumentation test but does not execute it on a physical Android device. Device
execution is required before any quality or performance conclusion can be made.

## Required test groups

Use synchronized 16 kHz mono PCM16LE recordings and, where possible, aligned clean speech and
music reference stems. Convert PCM16LE to float in [-1, 1] without normalizing each clip
independently (independent normalization would invalidate gain and leakage measurements).

| ID | Scenario | Required references | Expected behavior |
|---|---|---|---|
| S1 | Clean speaker only | clean speech | Preserve speech; no material gain loss |
| M1 | Instrumental accompaniment only | clean music | Suppress music |
| M2 | Accompaniment starts, singing enters later | clean vocal/music stems if available | Singing should not be mistaken for speaker speech |
| X1 | Speaker talking over background music | clean speech + clean music | Preserve speaker while reducing music |
| X2 | Singing over accompaniment | clean singing + instrumental stems | Suppress singing without confusing it with ordinary speech |
| X3 | Quiet background music with speaker | clean speech + clean music | Preserve speaker; avoid over-suppression |
| R1 | Speaker resumes after music-only interval | clean speech + music | Recover speech quickly, without stale model state |

For M2/X2, a singing stem is useful but not sufficient by itself: it must be labelled as singing,
not treated as ordinary speaker speech.

## Metrics emitted by AudioEnhancementEvaluator

- Processing real-time factor (RTF): processing duration / audio duration. Values below 1.0
  indicate faster-than-real-time processing on the test device.
- Per-frame latency p50/p95.
- Speech SI-SDR before/after enhancement, when a clean speech reference exists.
- Speech/music projection gains for aligned two-stem mixtures.
- Music-only attenuation for music-only clips.
- Output RMS change and clipped-sample ratio.

These are objective screening metrics, not a substitute for listening tests. A processor can
score well on synthetic tones and still damage real speech or singing.

## Pass/fail gates for a first device trial

The initial thresholds are deliberately conservative and should be reviewed against real clips:

- Clean speech: speech SI-SDR degradation no worse than 1 dB.
- Speech + music: speech projection gain between -1.5 dB and +1.5 dB.
- Music-only: at least 6 dB attenuation for a candidate marketed as a suppressor.
- Speech + music: demonstrate at least 6 dB lower music projection than the unprocessed baseline
  without failing the speech-preservation criterion.
- Real-time: sustained RTF below 0.7, p95 frame processing below the frame duration, and no
  unbounded queue growth during a 20-minute run.
- Recovery: speech should return within 300 ms after a true speaker resumes; this must be measured
  from audio timestamps, not inferred from classification logs.

Do not choose a model from a single aggregate score. Report each scenario separately.

## Important limitations

- Synthetic test tones validate metric math only. They do not validate a model's speech/music
  separation quality.
- Reference stems must be sample-aligned. If they are not aligned, projection and SI-SDR results
  are misleading.
- The evaluator uses a fixed-size streaming frame interface; adapters must implement the model's
  actual required framing internally.
- Model inference, resampling, STFT/iSTFT, buffering, and JNI overhead must all be included in
  end-to-end timing.
- Keep all candidate inference in the evaluation branch until the user approves measured results.

## Running the GTCRN smoke test on a phone

The separate `GTCRN Device Test Package` workflow creates two signed APKs:

1. The ordinary signed Release app APK.
2. The matching Release instrumentation-test APK, which contains the pinned GTCRN model in its test-only assets.

Install both APKs on the same Android device. The test package is not a replacement app and does not change the production audio pipeline. Run the instrumentation test from a computer with Android Platform Tools (ADB), or from an Android shell environment that provides `adb`:

```sh
adb install -r <release-app.apk>
adb install -r <release-androidTest.apk>
adb shell am instrument -w io.github.livetrans.app.test/androidx.test.runner.AndroidJUnitRunner
```

The test runs 40 consecutive 16 ms frames, checks that ONNX Runtime loads the model and returns finite output of the expected length, records inference timing, then resets the streaming state and checks a silent frame. It is a runtime smoke test only; it does not establish music attenuation or speech preservation. The test does not capture microphone audio or upload recordings.

If the test fails, collect the complete instrumentation output (including the ONNX Runtime error) before changing model code. Do not merge the candidate into production based only on a passing smoke test.
