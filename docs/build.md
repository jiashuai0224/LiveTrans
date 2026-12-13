# Android 构建与开发

## 环境要求

- JDK 17
- Android SDK Platform 35
- Android Build Tools 35.0.0
- Gradle Wrapper 8.11.1（使用仓库内的 ./gradlew）

应用最低支持 Android 10（API 29）。新架构不再下载或运行 ReazonSpeech、Whisper、sherpa-onnx 等本地 ASR 模型。保留 Silero VAD 作为本地语音活动辅助信号；它不识别文字、不负责语义分段，也不能阻断发送给 Gemini 的音频。VAD 集成与模型资源将在协议核实后单独实现和测试。

## 模块结构

| 模块 | 职责 |
|---|---|
| :domain | 媒体身份、会话令牌、字幕段与事件等纯 Kotlin 领域模型 |
| :engine-gemini | Gemini Live 连接、协议处理、音频帧发送及模型事件 |
| :subtitle-coordinator | 字幕修订、原文译文配对、分段、去重、提交决策 |
| :media-session | 媒体身份、会话 epoch 与旧事件隔离 |
| :storage-android | Android SQLite 字幕历史持久化 |
| :audio-capture-android | Android PCM 音频采集适配、Silero VAD 本地语音活动信号 |
| :android-app | Activity、前台服务、LSPosed Hook、悬浮窗与应用设置 |

旧版 :app、:core、:desktop 不属于当前构建图，已从仓库清理。

## 本地构建

运行全部 JVM 单元测试及 Android Debug APK 构建：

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

产物：android-app/build/outputs/apk/debug/android-app-debug.apk

如需构建签名 Release APK，设置以下环境变量后运行 ./gradlew :android-app:assembleRelease：

- LIVETRANS_KEYSTORE_PATH
- LIVETRANS_KEYSTORE_PASSWORD
- LIVETRANS_KEY_ALIAS
- LIVETRANS_KEY_PASSWORD

不要在 CI 中临时生成发布签名密钥。签名凭据通过 GitHub Actions Secrets 提供。

## GitHub Actions

.github/workflows/rebuild-domain.yml 在 main push、Pull Request 和手动触发时执行：

1. 配置 JDK 17 与 Android SDK 35。
2. 使用 Gradle 缓存和构建缓存。
3. 执行核心模块单元测试及 Android 模块编译测试。
4. 构建 Debug APK；配置了发布签名 Secrets 时额外构建 Release APK。
5. 上传短期测试 APK，Artifact 保留 1 天，避免积累历史构建包。

CI 使用并发取消策略：同一分支有更新提交时，自动取消尚未完成的旧构建。
