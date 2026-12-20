package io.github.livetrans.app

import android.Manifest
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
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
import android.widget.FrameLayout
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
    private var navGlassAnimator: ValueAnimator? = null
    private val navGlassDrawables = mutableListOf<LiquidGlassDrawable>()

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
            clipChildren = false
            clipToPadding = false
            setPadding(0, dp(8), 0, dp(12))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
        }
        header.addView(TextView(this).apply {
            text = "LiveTrans"
            textSize = 26f
            setTextColor(0xFF172B42.toInt())
            setPadding(dp(4), dp(2), 0, dp(2))
        }, matchWidth())
        header.addView(TextView(this).apply {
            text = "Gemini 4 实时语音翻译"
            textSize = 13f
            setTextColor(0xFF60758A.toInt())
            setPadding(dp(4), 0, 0, dp(10))
        }, matchWidth())
        val navigation = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val pageHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        val pageScroll = android.widget.ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            verticalScrollbarPosition = android.view.View.SCROLLBAR_POSITION_RIGHT
            scrollBarStyle = android.view.View.SCROLLBARS_OUTSIDE_OVERLAY
            clipChildren = false
            clipToPadding = false
            addView(pageHost, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        val pageNames = listOf("字幕", "翻译", "页面", "记录", "关于")
        var selectedPage = "字幕"

        fun showPage(name: String) {
            selectedPage = name
            tabs.removeAllViews()
            navGlassDrawables.clear()
            pageNames.forEach { tab ->
                val selected = tab == selectedPage
                val glass = LiquidGlassDrawable(resources.displayMetrics.density, selected)
                navGlassDrawables += glass
                tabs.addView(Button(this).apply {
                    text = tab
                    isAllCaps = false
                    textSize = 13f
                    setTextColor(if (selected) 0xFF123B5D.toInt() else 0xFF315B78.toInt())
                    setPadding(dp(2), dp(4), dp(2), dp(4))
                    minWidth = 0
                    minHeight = dp(46)
                    elevation = dp(if (selected) 6 else 3).toFloat()
                    stateListAnimator = null
                    backgroundTintList = null
                    background = glass
                    setOnClickListener { showPage(tab) }
                }, LinearLayout.LayoutParams(0, dp(46), 1f).apply {
                    marginStart = dp(3)
                    marginEnd = dp(3)
                })
            }
            if (navGlassAnimator == null) {
                navGlassAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 5200L
                    repeatCount = ValueAnimator.INFINITE
                    repeatMode = ValueAnimator.RESTART
                    addUpdateListener { animator ->
                        val phase = animator.animatedValue as Float
                        navGlassDrawables.forEach { it.setPhase(phase) }
                    }
                    start()
                }
            }
            pageHost.removeAllViews()
            pageScroll.post { pageScroll.scrollTo(0, 0) }
            when (name) {
                "字幕" -> buildSubtitlePage(pageHost)
                "翻译" -> buildTranslationPage(pageHost)
                "页面" -> buildPageInfo(pageHost)
                "记录" -> buildRecordsPage(pageHost)
                "关于" -> buildAboutPage(pageHost)
            }
        }
        navigation.addView(tabs, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(50)
        ))
        root.addView(header, matchWidth())
        root.addView(navigation, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(50)
        ).apply {
            setMargins(dp(16), dp(2), dp(16), dp(8))
        })
        pageHost.setPadding(dp(16), 0, dp(16), 0)
        root.addView(pageScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        setContentView(root)
        showPage(selectedPage)
    }

    override fun onDestroy() {
        navGlassAnimator?.cancel()
        navGlassAnimator = null
        navGlassDrawables.clear()
        super.onDestroy()
    }

    private fun buildSubtitlePage(host: LinearLayout) {
        val appearancePrefs = getSharedPreferences(SubtitleAppearancePrefs.FILE_NAME, MODE_PRIVATE)
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        fun sectionTitle(value: String) = TextView(this).apply {
            text = value
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(4), dp(18), dp(4), dp(8))
        }
        fun settingLabel(value: String) = TextView(this).apply {
            text = value
            textSize = 13f
            setPadding(dp(2), dp(12), dp(2), dp(2))
        }
        fun edgeSeekBarLayout() = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(40)
        ).apply {
            // Extend only the slider toward the screen edge, leaving a small
            // right-side gap instead of running flush to the physical edge.
            marginEnd = -dp(20)
            bottomMargin = dp(10)
        }

        fun cardBox(): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFFF4F4F6.toInt())
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), 0xFFE2E2E6.toInt())
            }
        }

        // SimulSub-style preview stage: the sample subtitle is anchored to the bottom
        // of a dimmed video-like frame and updates with every setting below.
        val previewStage = FrameLayout(this).apply {
            minimumHeight = dp(132)
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xFF55555E.toInt(), 0xFF25252B.toInt())
            ).apply { cornerRadius = dp(10).toFloat() }
        }
        val previewHolder = FrameLayout(this).apply {
            setPadding(dp(8), 0, dp(8), 0)
        }
        previewStage.addView(previewHolder, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply { setMargins(0, dp(10), 0, dp(12)) })
        val preview = SubtitleCardView(this).apply {
            text = "这是一段实时中文翻译\n字幕效果预览"
            gravity = Gravity.CENTER
        }
        previewHolder.addView(preview, FrameLayout.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.82f).toInt(),
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_HORIZONTAL
        ))

        val palettes = SubtitleCardView.PALETTES
        var selectedPalette = appearancePrefs.getInt(SubtitleAppearancePrefs.PALETTE, 0)
            .coerceIn(palettes.indices)
        var fontSize = (appearancePrefs.getString(SubtitleAppearancePrefs.FONT_SIZE, "13")
            ?.toFloatOrNull() ?: 13f).coerceIn(5f, 36f)
        var bgAlpha = appearancePrefs.getInt(SubtitleAppearancePrefs.BG_ALPHA, 78).coerceIn(0, 100)
        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels
        var widthPercent = (appearancePrefs.getInt(
            SubtitleAppearancePrefs.WINDOW_WIDTH, (screenWidth * 0.92f).toInt()
        ) * 100f / screenWidth).toInt().coerceIn(40, 100)
        var textAlignment = appearancePrefs.getInt(SubtitleAppearancePrefs.TEXT_ALIGNMENT, 1).coerceIn(0, 2)

        fun updatePreview() {
            preview.applyStyle(fontSize, selectedPalette, bgAlpha, textAlignment)
            val previewWidth = (((screenWidth - dp(56)) * widthPercent / 100f) - dp(16)).toInt()
            preview.layoutParams = (preview.layoutParams as FrameLayout.LayoutParams).apply {
                width = previewWidth.coerceAtLeast(dp(120))
                height = FrameLayout.LayoutParams.WRAP_CONTENT
            }
            preview.requestLayout()
        }

        host.addView(sectionTitle("外观"), matchWidth())
        val appearanceCard = cardBox()
        appearanceCard.addView(previewStage, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        appearanceCard.addView(settingLabel("字幕配色"), matchWidth())
        val paletteGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        fun renderPalettes() {
            paletteGrid.removeAllViews()
            palettes.forEachIndexed { index, palette ->
                if (index % 2 == 0) {
                    paletteGrid.addView(LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        tag = "palette-row"
                    }, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(7) })
                }
                val row = paletteGrid.getChildAt(paletteGrid.childCount - 1) as LinearLayout
                val chosen = index == selectedPalette
                val chip = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(7), dp(8), dp(7))
                    background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = dp(22).toFloat()
                        setColor(0xFFFFFFFF.toInt())
                        setStroke(dp(if (chosen) 2 else 1), if (chosen) 0xFF33333A.toInt() else 0xFFD8D8DE.toInt())
                    }
                    contentDescription = palette.name + if (chosen) "，已选" else ""
                    addView(TextView(this@MainActivity).apply {
                        text = "字"
                        gravity = Gravity.CENTER
                        textSize = 12f
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                        setTextColor(palette.foreground)
                        background = android.graphics.drawable.GradientDrawable().apply {
                            shape = android.graphics.drawable.GradientDrawable.OVAL
                            setColor(palette.background)
                        }
                    }, LinearLayout.LayoutParams(dp(28), dp(28)))
                    addView(TextView(this@MainActivity).apply {
                        text = palette.name
                        textSize = 13f
                        maxLines = 1
                        setTextColor(0xFF24242A.toInt())
                    }, LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                    ).apply { marginStart = dp(7) })
                    setOnClickListener {
                        selectedPalette = index
                        appearancePrefs.edit().putInt(SubtitleAppearancePrefs.PALETTE, index).apply()
                        renderPalettes()
                        updatePreview()
                    }
                }
                row.addView(chip, LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply {
                    marginStart = if (index % 2 == 0) 0 else dp(4)
                    marginEnd = if (index % 2 == 0) dp(4) else 0
                })
                if (index == palettes.lastIndex && index % 2 == 0) {
                    row.addView(android.view.View(this@MainActivity), LinearLayout.LayoutParams(
                        0, dp(42), 1f
                    ).apply { marginStart = dp(4) })
                }
            }
        }
        appearanceCard.addView(paletteGrid, matchWidth())

        val fontLabel = settingLabel("文字大小  ${fontSize.toInt()} sp")
        appearanceCard.addView(fontLabel, matchWidth())
        appearanceCard.addView(SeekBar(this).apply {
            max = 31
            progress = fontSize.toInt() - 5
            contentDescription = "文字大小"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    fontSize = (progress + 5).toFloat()
                    appearancePrefs.edit().putString(SubtitleAppearancePrefs.FONT_SIZE, fontSize.toInt().toString()).apply()
                    fontLabel.text = "文字大小  ${fontSize.toInt()} sp"
                    updatePreview()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }, edgeSeekBarLayout())

        appearanceCard.addView(settingLabel("文字对齐方式"), matchWidth())
        val alignmentGroup = android.widget.RadioGroup(this).apply {
            orientation = android.widget.RadioGroup.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            listOf("左对齐", "居中", "右对齐").forEachIndexed { index, title ->
                addView(android.widget.RadioButton(this@MainActivity).apply {
                    id = index
                    text = title
                    textSize = 13f
                    setPadding(0, 0, dp(8), 0)
                }, android.widget.RadioGroup.LayoutParams(0, dp(44), 1f))
            }
            check(textAlignment)
            setOnCheckedChangeListener { _, checkedId ->
                if (checkedId in 0..2) {
                    textAlignment = checkedId
                    appearancePrefs.edit().putInt(SubtitleAppearancePrefs.TEXT_ALIGNMENT, textAlignment).apply()
                    updatePreview()
                }
            }
        }
        appearanceCard.addView(alignmentGroup, matchWidth())

        val alphaLabel = settingLabel("背景浓淡  $bgAlpha%")
        appearanceCard.addView(alphaLabel, matchWidth())
        appearanceCard.addView(SeekBar(this).apply {
            max = 100
            progress = bgAlpha
            contentDescription = "背景浓淡"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    bgAlpha = progress
                    appearancePrefs.edit().putInt(SubtitleAppearancePrefs.BG_ALPHA, bgAlpha).apply()
                    alphaLabel.text = "背景浓淡  $bgAlpha%"
                    updatePreview()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }, edgeSeekBarLayout())
        host.addView(appearanceCard, matchWidth())

        host.addView(sectionTitle("字幕框大小"), matchWidth())
        val sizeCard = cardBox()
        val widthLabel = settingLabel("字幕宽度  $widthPercent%")
        sizeCard.addView(widthLabel, matchWidth())
        sizeCard.addView(SeekBar(this).apply {
            max = 60
            progress = widthPercent - 40
            contentDescription = "字幕宽度"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    widthPercent = progress + 40
                    appearancePrefs.edit().putInt(SubtitleAppearancePrefs.WINDOW_WIDTH,
                        (screenWidth * widthPercent / 100f).toInt()).apply()
                    widthLabel.text = "字幕宽度  $widthPercent%"
                    updatePreview()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }, edgeSeekBarLayout())
        host.addView(sizeCard, matchWidth())

        host.addView(sectionTitle("字幕显示"), matchWidth())
        val displayCard = cardBox()
        displayCard.addView(android.widget.Switch(this).apply {
            text = "显示识别和翻译用时"
            textSize = 13f
            isChecked = appearancePrefs.getBoolean(SubtitleAppearancePrefs.SHOW_TIMING, false)
            setOnCheckedChangeListener { _, checked ->
                appearancePrefs.edit().putBoolean(SubtitleAppearancePrefs.SHOW_TIMING, checked).apply()
            }
        }, matchWidth())
        var retainCount = appearancePrefs.getInt(SubtitleAppearancePrefs.RETAIN_COUNT, 10).coerceIn(1, 10)
        val retainLabel = settingLabel("保留几句  $retainCount")
        displayCard.addView(retainLabel, matchWidth())
        displayCard.addView(SeekBar(this).apply {
            max = 9
            progress = retainCount - 1
            contentDescription = "保留几句"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    retainCount = (progress + 1).coerceIn(1, 10)
                    appearancePrefs.edit().putInt(SubtitleAppearancePrefs.RETAIN_COUNT, retainCount).apply()
                    retainLabel.text = "保留几句  $retainCount"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }, edgeSeekBarLayout())
        host.addView(displayCard, matchWidth())

        host.addView(TextView(this).apply {
            text = "悬浮字幕只显示中文译文，最多保留最近 10 段。切换视频或直播时，按 LiveTrans 现有媒体会话规则清空字幕。"
            textSize = 12f
            setTextColor(0xFF777780.toInt())
            setPadding(dp(6), dp(12), dp(6), dp(18))
        }, matchWidth())

        host.addView(android.widget.Button(this).apply {
            text = "恢复默认"
            isAllCaps = false
            setOnClickListener {
                fontSize = 13f
                selectedPalette = 0
                bgAlpha = 78
                widthPercent = 92
                retainCount = 10
                appearancePrefs.edit()
                    .putString(SubtitleAppearancePrefs.FONT_SIZE, "13")
                    .putInt(SubtitleAppearancePrefs.PALETTE, 0)
                    .putInt(SubtitleAppearancePrefs.BG_ALPHA, 78)
                    .putInt(SubtitleAppearancePrefs.WINDOW_WIDTH, (screenWidth * 0.92f).toInt())
                    .remove(SubtitleAppearancePrefs.WINDOW_HEIGHT)
                    .putBoolean(SubtitleAppearancePrefs.HEIGHT_MANUAL, false)
                    .putInt(SubtitleAppearancePrefs.RETAIN_COUNT, 10)
                    .putInt(SubtitleAppearancePrefs.TEXT_ALIGNMENT, 1)
                    .putBoolean(SubtitleAppearancePrefs.SHOW_TIMING, false)
                    .apply()
                host.removeAllViews()
                buildSubtitlePage(host)
            }
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, dp(48)
        ).apply { gravity = Gravity.END })

        renderPalettes()
        updatePreview()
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

/** Animated glass surface used by the top-level page navigation. */
private class LiquidGlassDrawable(
    private val density: Float,
    private val selected: Boolean
) : Drawable() {
    private val radius = 26f * density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var phase = 0f

    fun setPhase(value: Float) {
        phase = value
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return

        rect.set(b.left + 0.5f * density, b.top + 0.5f * density,
            b.right - 0.5f * density, b.bottom - 0.5f * density)

        // A soft floating shadow gives the glass a lifted, separated edge.
        paint.shader = null
        paint.style = Paint.Style.FILL
        paint.color = if (selected) 0xFFE8F4FC.toInt() else 0xFFF1F6FA.toInt()
        paint.setShadowLayer(
            (if (selected) 7f else 4.5f) * density,
            0f,
            2.5f * density,
            if (selected) 0x70406F9F else 0x50365F83
        )
        canvas.drawRoundRect(rect, radius, radius, paint)
        paint.clearShadowLayer()

        val save = canvas.save()
        val path = android.graphics.Path().apply {
            addRoundRect(rect, radius, radius, android.graphics.Path.Direction.CW)
        }
        canvas.clipPath(path)

        // Main optical body: a visibly tinted, translucent glass volume.
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(
            rect.left, rect.top, rect.left, rect.bottom,
            if (selected) intArrayOf(
                0xFFFFFFFF.toInt(), 0xF8FFFFFF.toInt(), 0xF0F5FAFF.toInt()
            ) else intArrayOf(
                0xFFFFFFFF.toInt(), 0xFCFFFFFF.toInt(), 0xF4F8FCFF.toInt()
            ),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, radius, radius, paint)

        // Cool lower tint adds depth instead of leaving a flat white button.
        paint.shader = LinearGradient(
            rect.left, rect.top + rect.height() * 0.34f,
            rect.right, rect.bottom,
            intArrayOf(0x00FFFFFF, if (selected) 0x24DCEBFA else 0x16EAF2F8),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, radius, radius, paint)

        // Broad upper sheen, like light passing through a curved glass face.
        paint.shader = LinearGradient(
            0f, rect.top, 0f, rect.top + rect.height() * 0.66f,
            intArrayOf(
                if (selected) 0xD8FFFFFF.toInt() else 0xB8FFFFFF.toInt(),
                0x35FFFFFF,
                0x00FFFFFF
            ),
            floatArrayOf(0f, 0.34f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, radius, radius, paint)

        // Moving specular reflection is brighter and narrower than before.
        val bandWidth = rect.width() * 0.48f
        val bandX = rect.left - bandWidth +
            (rect.width() + bandWidth * 2f) * phase
        paint.shader = LinearGradient(
            bandX, rect.top, bandX + bandWidth, rect.bottom,
            intArrayOf(
                0x00FFFFFF,
                if (selected) 0xE6FFFFFF.toInt() else 0xC8FFFFFF.toInt(),
                0x00FFFFFF
            ),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, radius, radius, paint)

        // Bright outer rim and a second inner rim create the glass thickness.
        paint.shader = LinearGradient(
            rect.left, rect.top, rect.right, rect.bottom,
            intArrayOf(
                0xF8FFFFFF.toInt(),
                if (selected) 0xD8FFFFFF.toInt() else 0xB5FFFFFF.toInt(),
                0xA078B5D8.toInt()
            ),
            null,
            Shader.TileMode.CLAMP
        )
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.45f * density
        canvas.drawRoundRect(rect, radius, radius, paint)

        rect.inset(1.8f * density, 1.8f * density)
        paint.shader = null
        paint.strokeWidth = 0.8f * density
        paint.color = if (selected) 0xA6FFFFFF.toInt() else 0x82FFFFFF.toInt()
        canvas.drawRoundRect(rect, radius - 1.2f * density, radius - 1.2f * density, paint)

        // A fine lower-edge glint makes the surface read as curved glass.
        paint.shader = LinearGradient(
            rect.left, rect.bottom - 2f * density,
            rect.right, rect.bottom,
            intArrayOf(0x00FFFFFF, 0x7FFFFFFF, 0x00FFFFFF),
            null,
            Shader.TileMode.CLAMP
        )
        paint.strokeWidth = 1.1f * density
        canvas.drawLine(
            rect.left + radius * 0.62f,
            rect.bottom - 1.2f * density,
            rect.right - radius * 0.62f,
            rect.bottom - 1.2f * density,
            paint
        )

        paint.shader = null
        paint.style = Paint.Style.FILL
        canvas.restoreToCount(save)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}
