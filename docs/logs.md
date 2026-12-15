# Android 诊断日志

LiveTrans 的诊断日志用于定位音频采集、Gemini 实时连接、字幕协调、历史写入与悬浮窗显示问题。

## 日志原则

- 默认不记录原始音频。
- 不记录 API Key、Authorization、密钥或敏感请求头。
- 诊断事件应优先记录时间戳、会话 epoch、事件类型、序列号、队列深度、耗时和错误类别。
- 除非用户主动开启并明确知情，不应把完整原文或译文写入诊断日志。

## 建议排查顺序

1. **音频采集**：确认采集源已启动、采样率与帧长度正确、无持续丢帧。
2. **Gemini 会话**：检查连接建立、setup 完成、首个服务端事件、重连原因与 session refresh。
3. **字幕协调**：检查活动 SessionToken、段 ID、revision、原文译文配对、重复事件和过期事件丢弃原因。
4. **历史持久化**：检查提交条件、SQLite 写入结果和幂等键，确认先持久化再通知 UI。
5. **悬浮窗**：检查 presenter 更新、当前媒体身份及视图生命周期。

切换媒体时应先使旧会话令牌失效；旧令牌事件必须被拒绝。网络重连不得删除已提交历史，也不得把未完成草稿伪装成定稿。


## 实时字幕延迟诊断字段

新版本按统一的 BOOTTIME 时钟记录音频到字幕的分段耗时。Playback PCM 的 AudioTimestamp 使用 `TIMEBASE_BOOTTIME`，并与 `SystemClock.elapsedRealtime()` 比较；两者都包含设备深度睡眠时间。不要把 `TIMEBASE_MONOTONIC`（对应 `System.nanoTime()`，不包含深度睡眠）产生的时间戳直接与 `elapsedRealtime()` 相减。所有延迟字段使用毫秒；日志保留时间戳、计数、长度和状态，不记录 PCM 内容、完整原文或译文。

### 音频采集层

- `PlaybackPCM`: `readCount`、`bytes`、`frameDurationMs`、`readDurationMs`、`readGapMs`、`captureAgeMs`、`rms`、`peak`、`accepting`、`timestampMs`。
- `HookPCM`: `producerToReceiveAgeMs`、`socketReadMs`、帧数、字节数、时间戳和接收是否接受。
- `AudioBridge`: 每秒窗口的帧数、字节数、拒绝数、最大采集帧年龄、最近采集时间戳，以及控制器待发送队列块数/字节数、丢弃帧数、引擎 Ready 状态和重连状态。

### Gemini 与字幕处理层

- `GeminiEvent`: 事件 BOOTTIME 时间、同类事件间隔、payload 字符数、最近音频帧年龄、会话启动到事件的耗时、当前媒体会话首帧音频到事件的耗时、待发送队列状态。媒体会话切换后首帧计时重新开始。
- `SubtitlePipeline`: Pairer 处理耗时、产生的 effect 数量和类型、effect 应用耗时。
- `SubtitleUI`: UI 队列等待耗时、实际设置字幕文本时的字符数、提交段数、实时段数和是否跟随底部。

### 如何判断延迟位置

1. `PlaybackPCM readDurationMs/readGapMs` 明显异常：优先检查 Android Playback Capture 读取节奏。
2. `HookPCM producerToReceiveAgeMs` 持续升高：检查 Hook 到本地 socket 的传输或生产端时间戳。
3. `AudioBridge maxCaptureAgeMs` 或待发送队列持续升高、`droppedFrames` 增加：音频在本地桥接/重连队列积压。
4. 音频年龄和队列正常，但 `sinceFirstAudioFrameMs` 到首个 OutputTranscript 很长，或 OutputTranscript 间隔明显拉长：延迟更可能位于 Gemini 服务端处理/输出节奏。
5. OutputTranscript 到 Pairer 很快，但 `SubtitleUI queueDelayMs` 明显升高：检查主线程或悬浮窗渲染负载。

注意：`latestAudioCaptureAgeMs` 表示 Gemini 事件到达时，最近一帧采集音频的年龄，是判断“字幕相对当前音频是否落后”的近似指标，不等同于单词级端到端延迟。参与相减的采集时间戳和事件时间必须来自同一时钟基准（当前统一为 BOOTTIME）。`sinceFirstAudioFrameMs` 每个媒体会话重新计时；若为 -1，表示该会话尚未观察到首帧。


## 初始化与重连音频队列保护

控制器在 Gemini Ready 前以及网络重连期间暂存 PCM。暂存队列必须同时受以下限制：

- 最多 50 个音频块。
- 总 PCM 数据不超过 48,000 字节（16 kHz、单声道、16-bit PCM 约 1.5 秒）。
- 单个音频块在控制器队列中的等待时间不超过 1,500ms。
- 超限时从最旧块开始淘汰，优先保留最新音频；Ready 后再次检查时效，过期音频不得回放。

`AudioQueue` / `AudioHealth` 应记录当前块数、字节数、估算音频时长、最旧块等待时间、累计丢弃块数/字节数和队列峰值。启动、Gemini 生命周期事件及定期心跳同时记录 Java Heap 已用/已提交/最大值，以及 Native Heap 已分配/总大小。

这些 Heap 数值是运行时采样，不等同于 OOM 证明。必须结合系统 `OutOfMemoryError`、进程终止原因和采样趋势，区分真实堆内存耗尽与有界音频队列淘汰。
