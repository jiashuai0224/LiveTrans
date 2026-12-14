<p align="center">
  <img src="docs/images/icon.svg" width="112" alt="LiveTrans">
</p>

<h1 align="center">LiveTrans（同传字幕）</h1>

<p align="center">
  Android 手机端实时语音翻译悬浮字幕<br>
  Gemini 4 Live Translate · 自动识别语种 · 简体中文译文 · TikTok LIVE 与普通媒体
</p>

---

## 项目定位

LiveTrans 是面向 Android 的实时语音翻译字幕应用。当前开发线采用 Gemini Live 原生实时语音理解与翻译架构，不再使用旧版本地 ASR 加独立文本翻译队列，也不提供 macOS 或 Windows 桌面端。音频采集后直接送入 Gemini，不增加本地 VAD、音乐分类或音频过滤旁路。

## 当前架构

```text
Android 音频采集 / TikTok LIVE 房间生命周期 Hook
                  │
                  ▼
          MediaSessionController
                  │
                  ▼
       Gemini 4 Live Translate Engine
                  │
                  ▼
          SubtitleCoordinator
          ├─ 草稿修订与分段
          ├─ 原文 / 译文配对
          ├─ 去重与过期事件隔离
          └─ 定稿提交
             │             │
             ▼             ▼
       SQLite 历史记录   悬浮字幕 / 历史界面
```

- **单一语音理解引擎**：Gemini 4 Live Translate 负责实时语音理解和翻译，不静默回退到旧 ASR 或独立文本翻译管线。
- **自动识别源语言**：默认目标语言为简体中文（zh-Hans）。
- **统一媒体生命周期**：普通视频和 TikTok LIVE 使用同一套会话管理与字幕协调流程。
- **会话隔离**：媒体切换时使旧会话令牌失效，避免旧字幕事件污染新媒体。
- **历史持久化**：已提交字幕写入 Android SQLite 存储；重连或界面重建不应清除已提交记录。
- **Android 悬浮字幕**：前台服务负责字幕显示、权限与运行生命周期；LSPosed 集成用于 TikTok LIVE 房间事件检测。

## Android 要求

- Android 10（API 29）及以上。
- JDK 17 和 Android SDK 35（仅源码构建需要）。
- TikTok LIVE 房间事件 Hook 需要在 LSPosed 中启用模块，并按系统要求授予悬浮窗、媒体录制等权限。
- Gemini 实时服务需要可用的网络连接及应用内配置的 API 凭据。

## 获取与构建

本仓库通过 GitHub Actions 验证 Android 模块、执行单元测试并构建 Debug APK。每次构建产物仅保留 **1 天**，用于短期测试，不作为历史版本归档。

本地构建：

```bash
git clone https://github.com/jiashuai0224/LiveTrans.git
cd LiveTrans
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

Debug APK 输出位置：

android-app/build/outputs/apk/debug/android-app-debug.apk

## 文档

- [Gemini 4 新架构设计](docs/architecture-gemini4-rebuild.md)
- [构建与开发](docs/build.md)
- [诊断日志](docs/logs.md)

## 许可

[MIT License](LICENSE)。第三方依赖遵循各自许可证。
