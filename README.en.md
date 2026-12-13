# LiveTrans

Android real-time speech translation subtitles powered by Gemini Live.

This repository is dedicated to the Android application. The current development line uses a single Gemini Live speech-understanding and translation engine. It does not use the legacy ReazonSpeech / Silero local-ASR plus separate text-translation pipeline, and it does not build macOS or Windows desktop apps.

## Architecture

```text
Android audio capture / TikTok LIVE room lifecycle hook
                         |
                         v
                MediaSessionController
                         |
                         v
              Gemini Live Translation Engine
                         |
                         v
                 SubtitleCoordinator
                 - transcript revisions
                 - source / translation pairing
                 - duplicate and stale-event rejection
                 - commit decisions
                    |             |
                    v             v
              SQLite history   Floating subtitles
```

Main modules:

- domain: platform-independent media, session and subtitle contracts.
- engine-gemini: Gemini Live connection, protocol and model events.
- subtitle-coordinator: segment revisions, pairing, deduplication and commit policy.
- media-session: media identity and session epoch isolation.
- storage-android: SQLite subtitle history.
- audio-capture-android: Android PCM capture adapter.
- android-app: UI, foreground service, LSPosed integration and overlay.

## Requirements

- Android 10 (API 29) or later.
- JDK 17 and Android SDK 35 to build from source.
- Gemini service connectivity and an application-configured API credential.

## Build

Run tests and build the debug APK:

```bash
./gradlew --no-daemon --build-cache --max-workers=2 \
  :domain:test \
  :engine-gemini:test \
  :subtitle-coordinator:test \
  :media-session:test \
  :storage-android:compileDebugKotlin \
  :audio-capture-android:compileDebugKotlin \
  :audio-capture-android:testDebugUnitTest \
  :android-app:testDebugUnitTest \
  :android-app:assembleDebug
```

APK: android-app/build/outputs/apk/debug/android-app-debug.apk

GitHub Actions retains build artifacts for one day for short-term testing; it is not a historical APK archive.

## Documentation

- [Gemini architecture](docs/architecture-gemini4-rebuild.md)
- [Android build](docs/build.md)
- [Diagnostics](docs/logs.md)

License: [MIT](LICENSE).
