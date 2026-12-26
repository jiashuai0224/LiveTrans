package io.github.livetrans.app

import android.Manifest
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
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
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean
import io.github.livetrans.domain.MediaKey
import io.github.livetrans.domain.SessionId
import io.github.livetrans.domain.SessionToken
import io.github.livetrans.engine.gemini.Gemini4LiveTranslationEngine
import io.github.livetrans.engine.gemini.GeminiLiveConfig
import io.github.livetrans.engine.gemini.GeminiLiveEvent

class MainActivity : ComponentActivity() {
    private lateinit var apiKeyInput: EditText
    private lateinit var status: TextView
    private val vault by lazy { ApiKeyVault(this) }
    private var pendingSettings: String? = null
    private var projectionResultCode: Int? = null
    private var projectionData: Intent? = null
    private var pendingStartApiKey: String? = null
    private var showingSavedKeyMask = false
    private var apiKeyTestRunning = false
    private val permissionStatusViews = mutableMapOf<String, TextView>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var appRoot: LinearLayout? = null
    private var appControlBubble: FloatingControlBubble? = null

    private val pageBackgroundPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
                getSharedPreferences(SubtitleAppearancePrefs.FILE_NAME, MODE_PRIVATE)
                    .edit().putString(SubtitleAppearancePrefs.PAGE_BACKGROUND_URI, uri.toString()).apply()
                applyPageAppearance()
            }.onFailure {
                Toast.makeText(this, "背景图片设置失败：" + (it.message ?: "未知错误"), Toast.LENGTH_LONG).show()
            }
        }
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            projectionResultCode = result.resultCode
            projectionData = data
            val key = pendingStartApiKey
            pendingStartApiKey = null
            if (key != null) {
                startTranslationService(key)
            } else {
                status.text = "系统音频采集已授权"
            }
            refreshPermissionStatus()
        } else {
            projectionResultCode = null
            projectionData = null
            pendingStartApiKey = null
            status.text = "未授予系统音频采集权限"
            refreshPermissionStatus()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        status.text = if (granted) "通知权限已授权" else "通知权限未授权；Android 13 及以上建议开启"
        refreshPermissionStatus()
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        status.text = if (granted) "录音权限已授权" else "需要录音权限以启用系统播放音频采集"
        refreshPermissionStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = android.graphics.Color.WHITE
        window.decorView.systemUiVisibility = window.decorView.systemUiVisibility or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        DiagnosticLogger.info(this, "MainActivity", "Application opened sdk=" + Build.VERSION.SDK_INT + " package=" + packageName)
        apiKeyInput = EditText(this).apply {
            hint = "Gemini API Key"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            // Show only password dots for an existing encrypted key, never the key itself.
            if (!vault.read().isNullOrBlank()) {
                setText("••••••••")
                showingSavedKeyMask = true
            }
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus && showingSavedKeyMask) {
                    setText("")
                    showingSavedKeyMask = false
                }
            }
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
            setPadding(0, 0, 0, 0)
        }
        header.addView(TextView(this).apply {
            text = "LiveTrans"
            textSize = 26f
            setTextColor(0xFF172B42.toInt())
            setPadding(0, dp(2), 0, dp(2))
        }, matchWidth())
        header.addView(TextView(this).apply {
            text = "Gemini 4 实时语音翻译"
            textSize = 13f
            setTextColor(0xFF60758A.toInt())
            setPadding(0, 0, 0, dp(10))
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
        val pageNames = listOf("字幕", "翻译", "页面", "记录")
        val pagePrefs = getSharedPreferences(SubtitleAppearancePrefs.FILE_NAME, MODE_PRIVATE)
        var selectedPage = pagePrefs.getString(SubtitleAppearancePrefs.CURRENT_PAGE, "字幕") ?: "字幕"

        fun showPage(name: String) {
            selectedPage = name
            pagePrefs.edit().putString(SubtitleAppearancePrefs.CURRENT_PAGE, name).apply()
            tabs.removeAllViews()
            pageNames.forEach { tab ->
                val selected = tab == selectedPage
                tabs.addView(Button(this).apply {
                    text = tab
                    isAllCaps = false
                    textSize = 13f
                    tag = if (selected) "selected_navigation" else "normal_navigation"
                    setTextColor(if (selected) 0xFF1684C4.toInt() else 0xFF40566A.toInt())
                    if (selected) setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setPadding(dp(2), dp(4), dp(2), dp(4))
                    minWidth = 0
                    minHeight = dp(44)
                    elevation = 0f
                    translationZ = 0f
                    stateListAnimator = null
                    backgroundTintList = null
                    background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = dp(14).toFloat()
                        setColor(if (selected) 0xFFE1F3FF.toInt() else 0xFFFFFFFF.toInt())
                        setStroke(dp(if (selected) 2 else 1), if (selected) 0xFF69BCEB.toInt() else 0xFFD8E0E6.toInt())
                    }
                    setOnClickListener { showPage(tab) }
                }, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                    marginStart = dp(3)
                    marginEnd = dp(3)
                })
            }
            pageHost.removeAllViews()
            pageHost.addView(header, matchWidth())
            pageHost.addView(navigation, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(50)
            ).apply {
                setMargins(0, dp(2), 0, dp(8))
            })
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
        pageHost.setPadding(dp(16), 0, dp(16), 0)
        root.addView(pageScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        appRoot = root
        setContentView(root)
        showPage(selectedPage)
        applyPageAppearance()
        if (intent?.getBooleanExtra(EXTRA_BUBBLE_EXIT, false) == true) {
            finishAndRemoveTask()
            return
        }
        showAppControlBubble()
        if (intent?.getBooleanExtra(EXTRA_BUBBLE_START, false) == true) {
            window.decorView.post { beginStartFlow() }
        }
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
                intArrayOf(0x6655555E.toInt(), 0x6625252B.toInt())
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

        host.addView(TextView(this).apply {
            text = "恢复默认"
            textSize = 14f
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setTextColor(0xFF202A35.toInt())
            background = null
            isClickable = true
            isFocusable = true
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
                // Keep the shared page header and navigation; rebuild only this page's content.
                while (host.childCount > 2) {
                    host.removeViewAt(2)
                }
                buildSubtitlePage(host)
            }

        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, dp(48)
        ).apply { gravity = Gravity.END })

        renderPalettes()
        updatePreview()
    }

    private fun buildTranslationPage(host: LinearLayout) {
        fun actionButton(
            label: String,
            accent: Boolean = false,
            onClick: () -> Unit,
        ): Button = Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            minHeight = dp(48)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            elevation = 0f
            translationZ = 0f
            stateListAnimator = null
            backgroundTintList = null
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                // Soft lavender for the primary translation action.
                setColor(if (accent) 0xFF8B72E8.toInt() else 0xFFF0F1F4.toInt())
                if (!accent) setStroke(dp(1), 0xFFE0E3E8.toInt())
            }
            setTextColor(if (accent) 0xFFFFFFFF.toInt() else 0xFF202A35.toInt())
            setOnClickListener { onClick() }
        }

        host.addView(TextView(this).apply {
            text = "Gemini 4 Live Translate"
            textSize = 18f
            setPadding(0, dp(12), 0, dp(8))
        }, matchWidth())
        host.addView(TextView(this).apply {
            text = "API Key"
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }, matchWidth())
        apiKeyInput.background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(0xFFF1F2F5.toInt())
            setStroke(dp(1), 0xFFE0E3E8.toInt())
        }
        apiKeyInput.setPadding(dp(14), dp(12), dp(14), dp(12))
        host.addView(apiKeyInput, matchWidth())

        val keyActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        keyActions.addView(actionButton("保存") {
            if (showingSavedKeyMask) {
                status.text = "API Key 已保存"
            } else {
                val key = apiKeyInput.text?.toString()?.trim().orEmpty()
                if (key.isBlank()) {
                    if (!vault.read().isNullOrBlank()) {
                        apiKeyInput.setText("••••••••")
                        showingSavedKeyMask = true
                        status.text = "API Key 已保存"
                    } else {
                        status.text = "请先输入 API Key"
                    }
                } else {
                    runCatching { vault.save(key) }
                        .onSuccess {
                            apiKeyInput.setText("••••••••")
                            showingSavedKeyMask = true
                            status.text = "API Key 已保存"
                        }
                        .onFailure { status.text = "保存失败：" + (it.message ?: "未知错误") }
                }
            }
        }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
        keyActions.addView(actionButton("清除") {
            vault.clear()
            apiKeyInput.setText("")
            showingSavedKeyMask = false
            status.text = "API Key 已清除"
        }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
        keyActions.addView(actionButton("测试连接") {
            testGeminiConnection()
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        host.addView(keyActions, matchWidth())

        host.addView(actionButton(
            if (SubtitleForegroundService.running) "正在翻译" else "开始翻译",
            accent = true
        ) {
            onStartButtonClicked()
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(54)
        ).apply {
            topMargin = dp(10)
            bottomMargin = dp(6)
        })
        host.addView(actionButton("停止翻译") {
            startService(Intent(this@MainActivity, SubtitleForegroundService::class.java)
                .setAction(SubtitleForegroundService.ACTION_STOP))
            status.text = "已发送停止指令"
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(48)
        ).apply { bottomMargin = dp(10) })

        status.text = if (SubtitleForegroundService.running) "LiveTrans 正在运行" else ""
        status.setPadding(0, dp(2), 0, dp(4))
        host.addView(status, matchWidth())

        host.addView(TextView(this).apply {
            text = "权限授予"
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(12), 0, dp(8))
        }, matchWidth())

        val permissionCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(4))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(0xFFFFFFFF.toInt())
                setStroke(dp(1), 0xFFDCE5EF.toInt())
            }
        }

        fun addPermissionRow(
            key: String,
            title: String,
            description: String,
            actionTitle: String,
            action: () -> Unit,
        ) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(10), dp(2), dp(10))
            }
            val textColumn = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            textColumn.addView(TextView(this).apply {
                text = title
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(0xFF202A35.toInt())
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            textColumn.addView(TextView(this).apply {
                text = description
                textSize = 12f
                setTextColor(0xFF687887.toInt())
                setPadding(0, dp(3), 0, dp(4))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            val stateView = TextView(this).apply {
                textSize = 11f
                setTextColor(0xFF687887.toInt())
            }
            permissionStatusViews[key] = stateView
            textColumn.addView(stateView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            row.addView(textColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(8) })
            row.addView(actionButton(actionTitle, onClick = action), LinearLayout.LayoutParams(
                dp(104), dp(44)
            ))
            permissionCard.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            if (key != "notifications") {
                permissionCard.addView(android.view.View(this).apply {
                    setBackgroundColor(0xFFE9ECF0.toInt())
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
            }
        }

        addPermissionRow(
            "audio", "音频采集权限",
            "允许捕获手机中 App 播放的声音，不使用麦克风。",
            "去授权"
        ) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                status.text = "音频采集权限已满足"
            } else {
                audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
        addPermissionRow(
            "overlay", "悬浮窗权限",
            "允许翻译字幕显示在其他 App 上方。",
            "去授权"
        ) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        addPermissionRow(
            "notification_listener", "媒体通知访问",
            "读取当前播放应用的媒体会话，识别播放内容变化。",
            "去授权"
        ) {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        addPermissionRow(
            "notifications", "通知权限（可选）",
            "在通知栏显示运行状态和停止按钮。",
            "去授权"
        ) {
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                status.text = "通知权限已经满足要求"
            }
        }
        addPermissionRow(
            "export_storage", "导出文件访问权限",
            "允许 LiveTrans 在公共存储根目录创建 Documents 和 Logs 文件夹，仅用于保存你主动导出的文本文件。",
            "去授权"
        ) {
            requestExportStorageAccess()
        }
        host.addView(permissionCard, matchWidth())
        refreshPermissionStatus()
    }

    private fun ensureExportStorageAccess(): Boolean {
        if (PublicTextExport.hasAccess()) return true
        requestExportStorageAccess()
        return false
    }

    private fun requestExportStorageAccess() {
        if (Build.VERSION.SDK_INT < 30) return
        try {
            startActivity(Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:$packageName")
            ))
            statusMessage("请在系统设置中允许 LiveTrans「所有文件访问权限」，返回应用后再导出。")
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                statusMessage("请在系统设置中找到 LiveTrans 并允许所有文件访问权限。")
            } catch (error: Exception) {
                statusMessage("无法打开存储权限设置：" + (error.message ?: "未知错误"))
            }
        }
    }

    private fun refreshPermissionStatus() {
        if (permissionStatusViews.isEmpty()) return
        fun update(key: String, granted: Boolean, grantedText: String = "已授权", deniedText: String = "未授权") {
            permissionStatusViews[key]?.apply {
                text = if (granted) grantedText else deniedText
                setTextColor(if (granted) 0xFF23834B.toInt() else 0xFFB56A18.toInt())
            }
        }
        update(
            "overlay",
            OverlayPermissionCompat.hasPermission(this)
        )
        update("notification_listener", hasNotificationListenerAccess())
        update("export_storage", PublicTextExport.hasAccess(), "已授权", "未授权")
        update(
            "audio",
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        )
        val notificationsGranted = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
        update("notifications", notificationsGranted)
    }

    private fun testGeminiConnection() {
        if (apiKeyTestRunning) return
        val key = apiKeyForUse()
        if (key.isBlank()) {
            status.text = "请先输入或保存 Gemini API Key"
            return
        }
        apiKeyTestRunning = true
        status.text = "正在测试 Gemini 连接…"
        val engine = Gemini4LiveTranslationEngine()
        val token = SessionToken(SessionId("api-key-test"), 0L, MediaKey("api-key-test"))
        val completed = AtomicBoolean(false)
        val finish: (String) -> Unit = { message ->
            if (completed.compareAndSet(false, true)) {
                mainHandler.post {
                    mainHandler.removeCallbacksAndMessages(engine)
                    runCatching { engine.close() }
                    apiKeyTestRunning = false
                    status.text = message
                }
            }
        }
        val timeout = Runnable { finish("连接测试超时，请检查网络、API Key 和模型访问权限。") }
        mainHandler.postAtTime(timeout, engine, android.os.SystemClock.uptimeMillis() + 20_000L)
        Thread({
            runCatching {
                engine.connect(token, GeminiLiveConfig(apiKey = key)) { event ->
                    when (event) {
                        is GeminiLiveEvent.Ready -> finish("连接成功：Gemini 4 Live Translate 已完成会话握手。")
                        is GeminiLiveEvent.Failed -> finish(
                            "连接失败：${event.category} " +
                                event.message.replace(key, "[已隐藏]")
                        )
                        is GeminiLiveEvent.Closed -> finish("连接已关闭：${event.code}")
                        else -> Unit
                    }
                }
            }.onFailure { error ->
                finish("连接失败：" + (error.message ?: error.javaClass.simpleName).replace(key, "[已隐藏]"))
            }
        }, "LiveTrans-ApiKey-Test").start()
    }


    private fun buildPageInfo(host: LinearLayout) {
        val prefs = getSharedPreferences(SubtitleAppearancePrefs.FILE_NAME, MODE_PRIVATE)
        fun section(title: String) = TextView(this).apply {
            text = title
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(16), 0, dp(9))
        }
        fun card() = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(0xFFFFFFFF.toInt())
                setStroke(dp(1), 0xFFDCE5EF.toInt())
            }
        }
        fun actionButton(label: String, action: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            minHeight = dp(48)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            backgroundTintList = null
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0xFFF0F1F4.toInt())
                setStroke(dp(1), 0xFFE0E3E8.toInt())
            }
            elevation = 0f
            translationZ = 0f
            stateListAnimator = null
            setTextColor(0xFF202A35.toInt())
            setOnClickListener { action() }
        }

        host.addView(section("页面背景"), matchWidth())
        val backgroundActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        backgroundActions.addView(actionButton("背景图片") {
            pageBackgroundPicker.launch(arrayOf("image/*"))
        }, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) })
        backgroundActions.addView(actionButton("清除背景") {
            prefs.edit().remove(SubtitleAppearancePrefs.PAGE_BACKGROUND_URI).apply()
            applyPageAppearance()
        }, LinearLayout.LayoutParams(0, dp(44), 1f))
        host.addView(backgroundActions, matchWidth())

        host.addView(section("悬浮球"), matchWidth())
        val bubbleCard = card()
        bubbleCard.addView(android.widget.Switch(this).apply {
            text = "显示悬浮球"
            textSize = 14f
            isChecked = prefs.getBoolean(SubtitleAppearancePrefs.BUBBLE_ENABLED, true)
            setOnCheckedChangeListener { _, enabled ->
                prefs.edit().putBoolean(SubtitleAppearancePrefs.BUBBLE_ENABLED, enabled).apply()
                if (enabled) showAppControlBubble()
            }
        }, matchWidth())
        host.addView(bubbleCard, matchWidth())
    }

    private fun showAppControlBubble() {
        if (!OverlayPermissionCompat.hasPermission(this)) return
        if (appControlBubble == null) {
            val app = applicationContext
            appControlBubble = FloatingControlBubble(
                this,
                onStart = {
                    val key = apiKeyForUse()
                    val canRequestProjectionInPlace = key.isNotBlank() &&
                        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED &&
                        OverlayPermissionCompat.hasPermission(app) && hasNotificationListenerAccess()
                    val keySaved = if (canRequestProjectionInPlace) runCatching {
                        vault.save(key)
                        true
                    }.getOrDefault(false) else false
                    if (canRequestProjectionInPlace && keySaved) {
                        app.startActivity(Intent(app, MediaProjectionConsentActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            putExtra(MediaProjectionConsentActivity.EXTRA_API_KEY, key)
                        })
                    } else {
                        app.startActivity(Intent(app, MainActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                            putExtra(EXTRA_BUBBLE_START, true)
                        })
                    }
                },
                onPause = {
                    if (SubtitleForegroundService.running) {
                        app.startService(Intent(app, SubtitleForegroundService::class.java)
                            .setAction(SubtitleForegroundService.ACTION_TOGGLE_PAUSE))
                    }
                },
                onStop = {
                    ContextCompat.startForegroundService(app, Intent(app, SubtitleForegroundService::class.java)
                        .setAction(SubtitleForegroundService.ACTION_STOP))
                },
                onHome = {
                    app.startActivity(Intent(app, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    })
                },
                onExit = {
                    ContextCompat.startForegroundService(app, Intent(app, SubtitleForegroundService::class.java)
                        .setAction(SubtitleForegroundService.ACTION_STOP))
                    app.startActivity(Intent(app, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        putExtra(EXTRA_BUBBLE_EXIT, true)
                    })
                },
            )
        }
        appControlBubble?.show()
    }

    private fun applyPageAppearance() {
        val root = appRoot ?: return
        val prefs = getSharedPreferences(SubtitleAppearancePrefs.FILE_NAME, MODE_PRIVATE)
        val uriText = prefs.getString(SubtitleAppearancePrefs.PAGE_BACKGROUND_URI, null)
        val imageBackground = uriText?.let { raw ->
            runCatching {
                val uri = Uri.parse(raw)
                val source = android.graphics.ImageDecoder.createSource(contentResolver, uri)
                android.graphics.ImageDecoder.decodeDrawable(source) { decoder, _, _ ->
                    decoder.setTargetSampleSize(3)
                }.apply {
                    if (this is android.graphics.drawable.BitmapDrawable) gravity = Gravity.FILL
                }
            }.getOrNull()
        }
        root.background = imageBackground ?: android.graphics.drawable.GradientDrawable().apply {
            setColor(0xFFF4F4F6.toInt())
        }
        root.setBackgroundTintList(null)
    }

    private fun buildRecordsPage(host: LinearLayout) {
        host.addView(TextView(this).apply {
            text = "翻译文本记录"
            textSize = 18f
            setPadding(0, dp(12), 0, dp(8))
        }, matchWidth())
        host.addView(TextView(this).apply {
            text = "每次进入媒体会话都会创建独立记录；再次进入同一个直播间也会重新记录。原文和中文译文分别保存，可一次性导出本轮全部会话，文件保存在 /storage/emulated/0/LiveTrans/Documents。清空操作只清除应用内记录，不会删除已导出的文件。"
            textSize = 13f
            setPadding(0, 0, 0, dp(10))
        }, matchWidth())

        host.addView(Button(this).apply {
            text = "导出原文和译文"
            isAllCaps = false
            textSize = 14f
            minHeight = dp(48)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            elevation = 0f
            translationZ = 0f
            stateListAnimator = null
            backgroundTintList = null
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0xFFF0F1F4.toInt())
                setStroke(dp(1), 0xFFE0E3E8.toInt())
            }
            setTextColor(0xFF202A35.toInt())
            setOnClickListener {
                if (!ensureExportStorageAccess()) return@setOnClickListener
                runCatching { TranscriptRecordStore.exportCombinedToDocuments(this@MainActivity) }
                    .onSuccess { name ->
                        statusMessage("已保存：/storage/emulated/0/LiveTrans/Documents/$name")
                        Toast.makeText(this@MainActivity, "已导出到 /storage/emulated/0/LiveTrans/Documents/$name", Toast.LENGTH_LONG).show()
                    }
                    .onFailure { error ->
                        statusMessage("导出失败：" + error.message)
                        Toast.makeText(this@MainActivity, "导出失败：" + error.message, Toast.LENGTH_LONG).show()
                    }
            }
        }, matchWidth())

        host.addView(Button(this).apply {
            text = "清空全部记录"
            isAllCaps = false
            textSize = 14f
            minHeight = dp(48)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            elevation = 0f
            translationZ = 0f
            stateListAnimator = null
            backgroundTintList = null
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0xFFF0F1F4.toInt())
                setStroke(dp(1), 0xFFE0E3E8.toInt())
            }
            setTextColor(0xFF202A35.toInt())
            setOnClickListener {
                android.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("清空全部翻译记录？")
                    .setMessage("这会删除所有直播间和历史会话的原文、中文译文记录，且无法恢复。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("清空") { _, _ ->
                        val cleared = TranscriptRecordStore.clearAllRecords(this@MainActivity)
                        val message = if (cleared) "全部翻译记录已清空" else "清空失败，请稍后重试"
                        statusMessage(message)
                        Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                    }
                    .show()
            }
        }, matchWidth())

        host.addView(TextView(this).apply {
            text = "诊断记录"
            textSize = 18f
            setPadding(0, dp(12), 0, dp(8))
        }, matchWidth())
        host.addView(TextView(this).apply {
            text = "这里导出 LiveTrans 运行诊断日志，用于排查音频采集、Gemini 连接和字幕显示问题。日志文件保存在 /storage/emulated/0/LiveTrans/Logs。"
            textSize = 13f
            setPadding(0, 0, 0, dp(12))
        }, matchWidth())
        host.addView(Button(this).apply {
            text = "导出诊断日志"
            isAllCaps = false
            textSize = 14f
            minHeight = dp(48)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            elevation = 0f
            translationZ = 0f
            stateListAnimator = null
            backgroundTintList = null
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0xFFF0F1F4.toInt())
                setStroke(dp(1), 0xFFE0E3E8.toInt())
            }
            setTextColor(0xFF202A35.toInt())
            setOnClickListener {
                if (!ensureExportStorageAccess()) return@setOnClickListener
                runCatching { DiagnosticLogger.exportToLogs(this@MainActivity) }
                    .onSuccess { name ->
                        statusMessage("诊断日志已保存：/storage/emulated/0/LiveTrans/Logs/$name")
                        Toast.makeText(this@MainActivity, "已导出到 /storage/emulated/0/LiveTrans/Logs/$name", Toast.LENGTH_LONG).show()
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_BUBBLE_EXIT, false)) {
            finishAndRemoveTask()
            return
        }
        if (intent.getBooleanExtra(EXTRA_BUBBLE_START, false)) {
            intent.removeExtra(EXTRA_BUBBLE_START)
            window.decorView.post { beginStartFlow() }
        }
    }

    override fun onResume() {
        super.onResume()
        showAppControlBubble()
        Log.i(TAG, "MainActivity onResume pendingSettings=$pendingSettings overlayAllowed=${OverlayPermissionCompat.hasPermission(this)} notificationListenerAllowed=${hasNotificationListenerAccess()}")
        when (pendingSettings) {
            "overlay" -> {
                if (OverlayPermissionCompat.hasPermission(this)) {
                    pendingSettings = null
                    continueStartFlow()
                } else {
                    status.text = "悬浮窗权限尚未开启，请在下方单独授权。"
                }
            }
            "notification" -> {
                if (hasNotificationListenerAccess()) {
                    pendingSettings = null
                    continueStartFlow()
                } else {
                    status.text = "媒体通知访问权限尚未开启，请在下方单独授权。"
                }
            }
        }
        refreshPermissionStatus()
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
        val enteredKey = apiKeyInput.text?.toString()?.trim().orEmpty()
        val key = if (showingSavedKeyMask || enteredKey.isBlank()) vault.read().orEmpty() else enteredKey
        if (key.isBlank()) {
            status.text = "请先输入或保存 Gemini API Key"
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
        val enteredKey = apiKeyInput.text?.toString()?.trim().orEmpty()
        val key = if (showingSavedKeyMask || enteredKey.isBlank()) vault.read().orEmpty() else enteredKey
        if (key.isBlank()) {
            status.text = "请先输入或保存 Gemini API Key"
            return
        }
        if (!showingSavedKeyMask && enteredKey.isNotBlank()) {
            runCatching { vault.save(enteredKey) }
                .onFailure {
                    status.text = "API Key 加密保存失败：" + (it.message ?: "未知错误")
                    return
                }
            apiKeyInput.setText("••••••••")
            showingSavedKeyMask = true
        }
        val overlayAllowed = OverlayPermissionCompat.hasPermission(this)
        val listenerAllowed = hasNotificationListenerAccess()
        val audioAllowed = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val notificationsAllowed = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
        Log.i(TAG, "Start flow permission check overlayAllowed=$overlayAllowed notificationListenerAllowed=$listenerAllowed audioAllowed=$audioAllowed notificationsAllowed=$notificationsAllowed package=$packageName")
        DiagnosticLogger.info(this, "Permissions", "Start requested overlayAllowed=$overlayAllowed notificationListenerAllowed=$listenerAllowed audioPermission=$audioAllowed notificationPermission=$notificationsAllowed")
        refreshPermissionStatus()
        when {
            !audioAllowed -> status.text = "请先授予下方的音频采集权限"
            !overlayAllowed -> status.text = "请先授予下方的悬浮窗权限"
            !listenerAllowed -> status.text = "请先授予下方的媒体通知访问权限"
            else -> {
                pendingStartApiKey = key
                if (SubtitleForegroundService.projectionReady) {
                    status.text = "正在使用本次运行中已授权的音频采集会话…"
                    startTranslationService(key)
                } else {
                    status.text = "请在系统弹窗中允许 LiveTrans 捕获 App 播放的音频"
                    requestProjection()
                }
            }
        }
    }

    private fun startTranslationService(key: String) {
        val service = Intent(this, SubtitleForegroundService::class.java)
            .setAction(SubtitleForegroundService.ACTION_START)
            .putExtra(SubtitleForegroundService.EXTRA_API_KEY, key)
        if (!SubtitleForegroundService.projectionReady) {
            val resultCode = projectionResultCode ?: run {
                status.text = "请先完成系统音频采集授权"
                return
            }
            val data = projectionData ?: run {
                status.text = "系统音频采集授权已失效，请重新授权"
                return
            }
            service.putExtra(SubtitleForegroundService.EXTRA_RESULT_CODE, resultCode)
                .putExtra(SubtitleForegroundService.EXTRA_PROJECTION_DATA, data)
        }
        vault.save(key)
        ContextCompat.startForegroundService(this, service)
        projectionResultCode = null
        projectionData = null
        refreshPermissionStatus()
        status.text = "正在启动音频采集与 Gemini 翻译服务…"
    }

    private fun continueStartFlow() {
        beginStartFlow()
    }

    private fun apiKeyForUse(): String {
        val entered = apiKeyInput.text?.toString()?.trim().orEmpty()
        return if (showingSavedKeyMask || entered.isBlank()) vault.read().orEmpty() else entered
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

    override fun onDestroy() {
        // The floating-bubble close action first sends ACTION_STOP to the foreground
        // service. Do not race that command with stopService() as the task is removed.
        if (isFinishing && !intent.getBooleanExtra(EXTRA_BUBBLE_EXIT, false)) {
            runCatching { stopService(Intent(this, SubtitleForegroundService::class.java)) }
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "LiveTransPermission"
        private const val EXTRA_BUBBLE_START = "livetrans_bubble_start_translation"
        private const val EXTRA_BUBBLE_EXIT = "livetrans_bubble_exit_app"
        private const val OVERLAY_PERMISSION_RECHECK_DELAY_MS = 700L
    }
}

