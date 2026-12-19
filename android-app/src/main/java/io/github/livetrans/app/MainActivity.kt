package io.github.livetrans.app

import android.Manifest
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.AdapterView
import android.widget.Spinner
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private lateinit var apiKeyInput: EditText
    private lateinit var status: TextView
    private val vault by lazy { ApiKeyVault(this) }
    private var pendingSettings: String? = null

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            val key = apiKeyInput.text?.toString()?.trim().orEmpty()
            if (key.isBlank()) {
                status.text = "请先填写 Gemini API Key"
                return@registerForActivityResult
            }
            vault.save(key)
            val service = Intent(this, SubtitleForegroundService::class.java)
                .setAction(SubtitleForegroundService.ACTION_START)
                .putExtra(SubtitleForegroundService.EXTRA_RESULT_CODE, result.resultCode)
                .putExtra(SubtitleForegroundService.EXTRA_PROJECTION_DATA, data)
                .putExtra(SubtitleForegroundService.EXTRA_API_KEY, key)
            ContextCompat.startForegroundService(this, service)
            status.text = "正在启动音频采集与 Gemini 翻译服务…"
        } else {
            status.text = "未授予屏幕/音频采集权限"
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) requestProjection() else status.text = "需要通知权限来保持前台服务运行"
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) beginStartFlow() else status.text = "需要录音权限以启用系统播放音频采集"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DiagnosticLogger.info(this, "MainActivity", "Application opened sdk=" + Build.VERSION.SDK_INT + " package=" + packageName)
        apiKeyInput = EditText(this).apply {
            hint = "粘贴 Gemini API Key"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            setText(vault.read().orEmpty())
        }
        status = TextView(this).apply {
            text = "填写 API Key 后，授权媒体音频采集即可开始。"
            textSize = 13f
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(18), dp(16), dp(12))
        }
        root.addView(TextView(this).apply {
            text = "LiveTrans"
            textSize = 26f
            setPadding(dp(4), dp(2), 0, dp(8))
        }, matchWidth())
        root.addView(TextView(this).apply {
            text = "Gemini 4 实时语音翻译"
            textSize = 13f
            setPadding(dp(4), 0, 0, dp(12))
        }, matchWidth())

        val navigation = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val pageHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val pageScroll = android.widget.ScrollView(this).apply {
            isFillViewport = true
            addView(pageHost, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        val pageNames = listOf("字幕", "翻译", "页面", "记录", "关于")
        var selectedPage = "字幕"

        fun showPage(name: String) {
            selectedPage = name
            tabs.removeAllViews()
            pageNames.forEach { tab ->
                tabs.addView(Button(this).apply {
                    text = tab
                    isAllCaps = false
                    textSize = 13f
                    setPadding(dp(12), dp(4), dp(12), dp(4))
                    alpha = if (tab == selectedPage) 1f else 0.65f
                    setOnClickListener { showPage(tab) }
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)).apply {
                    marginEnd = dp(4)
                })
            }
            pageHost.removeAllViews()
            when (name) {
                "字幕" -> buildSubtitlePage(pageHost)
                "翻译" -> buildTranslationPage(pageHost)
                "页面" -> buildPageInfo(pageHost)
                "记录" -> buildRecordsPage(pageHost)
                "关于" -> buildAboutPage(pageHost)
            }
        }
        navigation.addView(tabs)
        root.addView(navigation, matchWidth())
        root.addView(pageScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        setContentView(root)
        showPage(selectedPage)
    }

    private fun buildSubtitlePage(host: LinearLayout) {
        val appearancePrefs = getSharedPreferences(SubtitleAppearancePrefs.FILE_NAME, MODE_PRIVATE)
        fun label(value: String) = TextView(this).apply {
            text = value
            textSize = 14f
            setPadding(dp(2), dp(12), dp(2), dp(4))
        }
        val preview = SubtitleCardView(this).apply { text = "实时中文翻译预览" }
        fun refreshPreview() {
            val palette = appearancePrefs.getInt(SubtitleAppearancePrefs.PALETTE, 0)
                .coerceIn(SubtitleCardView.PALETTES.indices)
            val size = appearancePrefs.getString(SubtitleAppearancePrefs.FONT_SIZE, "13")?.toFloatOrNull() ?: 13f
            val alpha = appearancePrefs.getInt(SubtitleAppearancePrefs.BG_ALPHA, 78).coerceIn(0, 100)
            preview.applyStyle(size, palette, alpha)
        }
        host.addView(label("字幕样式预览"), matchWidth())
        host.addView(preview, matchWidth())
        host.addView(label("字体大小"), matchWidth())
        val fontSizes = (5..36).map { it.toString() }
        host.addView(Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, fontSizes).also {
                it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setSelection(fontSizes.indexOf(appearancePrefs.getString(SubtitleAppearancePrefs.FONT_SIZE, "13")).coerceAtLeast(0))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                    appearancePrefs.edit().putString(SubtitleAppearancePrefs.FONT_SIZE, fontSizes[position]).apply()
                    refreshPreview()
                }
            }
        }, matchWidth())
        host.addView(label("主题配色"), matchWidth())
        val palettes = listOf("墨色", "经典白", "影院黄", "薄荷绿", "天空蓝", "樱花粉", "白底黑字")
        host.addView(Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, palettes).also {
                it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setSelection(appearancePrefs.getInt(SubtitleAppearancePrefs.PALETTE, 0).coerceIn(0, palettes.lastIndex))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                    appearancePrefs.edit().putInt(SubtitleAppearancePrefs.PALETTE, position).apply()
                    refreshPreview()
                }
            }
        }, matchWidth())
        host.addView(label("背景透明度"), matchWidth())
        host.addView(SeekBar(this).apply {
            max = 100
            progress = appearancePrefs.getInt(SubtitleAppearancePrefs.BG_ALPHA, 78).coerceIn(0, 100)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        appearancePrefs.edit().putInt(SubtitleAppearancePrefs.BG_ALPHA, progress).apply()
                        refreshPreview()
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }, matchWidth())
        host.addView(TextView(this).apply {
            text = "悬浮字幕保留最近10段中文译文。字幕位置、大小和锁定操作在悬浮字幕框内进行。"
            textSize = 12f
            setPadding(0, dp(14), 0, dp(18))
        }, matchWidth())
        refreshPreview()
    }

    private fun buildTranslationPage(host: LinearLayout) {
        host.addView(TextView(this).apply {
            text = "Gemini 4 Live Translate"
            textSize = 18f
            setPadding(0, dp(12), 0, dp(8))
        }, matchWidth())
        host.addView(TextView(this).apply {
            text = "Gemini API Key"
            textSize = 14f
        }, matchWidth())
        host.addView(apiKeyInput, matchWidth())
        status.text = if (SubtitleForegroundService.running) "LiveTrans 正在运行" else "填写 API Key 后，授权媒体音频采集即可开始。"
        status.setPadding(0, dp(12), 0, dp(12))
        host.addView(status, matchWidth())
        host.addView(Button(this).apply {
            text = "授权并开始翻译"
            setOnClickListener { onStartButtonClicked() }
        }, matchWidth())
        host.addView(Button(this).apply {
            text = "停止翻译"
            setOnClickListener {
                startService(Intent(this@MainActivity, SubtitleForegroundService::class.java)
                    .setAction(SubtitleForegroundService.ACTION_STOP))
                status.text = "已发送停止指令"
            }
        }, matchWidth())
        host.addView(Button(this).apply {
            text = "清除已保存的 API Key"
            setOnClickListener {
                vault.clear()
                apiKeyInput.setText("")
                status.text = "API Key 已清除"
            }
        }, matchWidth())
        host.addView(TextView(this).apply {
            text = "翻译由 Gemini 4 Live Translate 完成。LiveTrans 负责系统播放音频采集、字幕会话和中文译文显示。"
            textSize = 12f
            setPadding(0, dp(18), 0, dp(18))
        }, matchWidth())
    }

    private fun buildPageInfo(host: LinearLayout) {
        host.addView(TextView(this).apply {
            text = "页面与悬浮窗"
            textSize = 18f
            setPadding(0, dp(12), 0, dp(8))
        }, matchWidth())
        host.addView(TextView(this).apply {
            text = "LiveTrans 通过 Android 悬浮窗显示实时中文译文。开始翻译前需要允许悬浮窗、媒体通知访问和系统音频采集权限。\n\n字幕框支持拖动、四角缩放、锁定/解锁、暂停和停止。切换视频或直播会按现有媒体会话规则处理字幕，不在此页面增加新的媒体识别逻辑。"
            textSize = 14f
            setPadding(dp(2), dp(4), dp(2), dp(18))
        }, matchWidth())
    }

    private fun buildRecordsPage(host: LinearLayout) {
        host.addView(TextView(this).apply {
            text = "诊断记录"
            textSize = 18f
            setPadding(0, dp(12), 0, dp(8))
        }, matchWidth())
        host.addView(TextView(this).apply {
            text = "这里导出 LiveTrans 运行诊断日志，用于排查音频采集、Gemini 连接和字幕显示问题。不会在这里恢复旧版跨视频永久字幕历史。"
            textSize = 13f
            setPadding(0, 0, 0, dp(12))
        }, matchWidth())
        host.addView(Button(this).apply {
            text = "导出诊断日志到 Download"
            setOnClickListener {
                runCatching { DiagnosticLogger.exportToDownloads(this@MainActivity) }
                    .onSuccess { name ->
                        statusMessage("诊断日志已保存：Download/$name")
                        Toast.makeText(this@MainActivity, "已导出到 Download/$name", Toast.LENGTH_LONG).show()
                    }
                    .onFailure { error ->
                        DiagnosticLogger.error(this@MainActivity, "Diagnostics", "Export failed", error)
                        statusMessage("导出失败：" + error.message)
                        Toast.makeText(this@MainActivity, "日志导出失败：" + error.message, Toast.LENGTH_LONG).show()
                    }
            }
        }, matchWidth())
    }

    private fun buildAboutPage(host: LinearLayout) {
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "未知"
        host.addView(TextView(this).apply {
            text = "关于 LiveTrans"
            textSize = 18f
            setPadding(0, dp(12), 0, dp(8))
        }, matchWidth())
        host.addView(TextView(this).apply {
            text = "版本：$version\n\n基于 Gemini 4 Live Translate 的 Android 实时字幕翻译工具。\n\n项目地址：github.com/jiashuai0224/LiveTrans"
            textSize = 14f
            setPadding(dp(2), dp(4), dp(2), dp(18))
        }, matchWidth())
        host.addView(Button(this).apply {
            text = "打开 GitHub 项目"
            setOnClickListener {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/jiashuai0224/LiveTrans")))
            }
        }, matchWidth())
    }

    private fun statusMessage(message: String) {
        if (::status.isInitialized) status.text = message
        else Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onResume() {
        super.onResume()
        Log.i(TAG, "MainActivity onResume pendingSettings=$pendingSettings overlayAllowed=${OverlayPermissionCompat.hasPermission(this)} notificationListenerAllowed=${hasNotificationListenerAccess()}")
        when (pendingSettings) {
            "overlay" -> {
                if (OverlayPermissionCompat.hasPermission(this)) {
                    pendingSettings = null
                    continueStartFlow()
                } else {
                    // MIUI may briefly report MODE_IGNORED while its permission state settles.
                    // Recheck after the settings activity has fully returned before asking again.
                    status.text = "正在重新确认悬浮窗权限…"
                    window.decorView.postDelayed({
                        if (pendingSettings != "overlay" || isFinishing) return@postDelayed
                        val allowed = OverlayPermissionCompat.hasPermission(this)
                        DiagnosticLogger.info(this, "OverlayPermission", "Delayed return check allowed=$allowed")
                        if (allowed) {
                            pendingSettings = null
                            beginStartFlow()
                        } else {
                            Log.w(TAG, "Overlay permission still denied after delayed return check")
                            status.text = "悬浮窗权限尚未确认。请检查开关后，再点击“授权并开始翻译”。"
                        }
                    }, OVERLAY_PERMISSION_RECHECK_DELAY_MS)
                }
            }
            "notification" -> {
                if (hasNotificationListenerAccess()) {
                    pendingSettings = null
                    continueStartFlow()
                } else {
                    status.text = "媒体通知访问权限尚未开启。请开启后返回，再点击“授权并开始翻译”。"
                }
            }
        }
    }


    /**
     * A deliberate tap starts a fresh diagnostic test, before any permission
     * screens or asynchronous authorization callbacks are opened.
     * Internal retries/resumes continue the same test without clearing logs again.
     */
    private fun onStartButtonClicked() {
        if (SubtitleForegroundService.running) {
            status.text = "LiveTrans 已经在运行，无需重复授权。"
            return
        }
        val key = apiKeyInput.text?.toString()?.trim().orEmpty()
        if (key.isBlank()) {
            status.text = "请先填写 Gemini API Key"
            return
        }
        val logReset = DiagnosticLogger.resetForNewRun(this)
        if (!logReset) {
            // A diagnostic reset failure must not block the user's translation session.
            // Keep the warning visible, then continue through the normal permission flow.
            status.text = "日志清空失败，仍将继续启动翻译。"
            Toast.makeText(this, "日志清空失败，本次翻译仍会继续，日志可能包含上一次记录。", Toast.LENGTH_LONG).show()
        } else {
            status.text = "旧日志已清空，正在请求授权…"
        }
        beginStartFlow()
    }

    private fun beginStartFlow() {
        if (SubtitleForegroundService.running) {
            status.text = "LiveTrans 已经在运行，无需重复授权。"
            return
        }
        val key = apiKeyInput.text?.toString()?.trim().orEmpty()
        if (key.isBlank()) {
            status.text = "请先填写 Gemini API Key"
            return
        }
        vault.save(key)
        val overlayAllowed = OverlayPermissionCompat.hasPermission(this)
        val listenerAllowed = hasNotificationListenerAccess()
        Log.i(TAG, "Start flow permission check overlayAllowed=$overlayAllowed notificationListenerAllowed=$listenerAllowed package=$packageName")
        DiagnosticLogger.info(this, "Permissions", "Start requested overlayAllowed=$overlayAllowed notificationListenerAllowed=$listenerAllowed audioPermission=" + (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED))
        if (!overlayAllowed) {
            pendingSettings = "overlay"
            status.text = "正在复核悬浮窗权限…"
            // Avoid opening MIUI's permission page on a transient false-negative.
            window.decorView.postDelayed({
                if (pendingSettings != "overlay" || isFinishing) return@postDelayed
                val rechecked = OverlayPermissionCompat.hasPermission(this)
                DiagnosticLogger.info(this, "OverlayPermission", "Delayed start check allowed=$rechecked")
                if (rechecked) {
                    pendingSettings = null
                    beginStartFlow()
                } else {
                    Log.w(TAG, "Overlay permission denied on both immediate and delayed checks; launching settings")
                    status.text = "请允许 LiveTrans 显示悬浮字幕"
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }
            }, OVERLAY_PERMISSION_RECHECK_DELAY_MS)
            return
        }
        if (!hasNotificationListenerAccess()) {
            pendingSettings = "notification"
            status.text = "请允许 LiveTrans 读取活动媒体会话"
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            return
        }
        continueStartFlow()
    }

    private fun continueStartFlow() {
        if (SubtitleForegroundService.running) {
            status.text = "LiveTrans 已经在运行，无需重复授权。"
            return
        }
        val key = apiKeyInput.text?.toString()?.trim().orEmpty()
        if (key.isBlank()) {
            status.text = "请先填写 Gemini API Key"
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        requestProjection()
    }

    private fun hasNotificationListenerAccess(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners").orEmpty()
        val allowed = enabled.contains(packageName)
        Log.d(TAG, "Notification listener check allowed=$allowed settingContainsPackage=${enabled.contains(packageName)}")
        return allowed
    }

    private fun requestProjection() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun matchWidth() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { bottomMargin = dp(10) }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "LiveTransPermission"
        private const val OVERLAY_PERMISSION_RECHECK_DELAY_MS = 700L
    }
}
