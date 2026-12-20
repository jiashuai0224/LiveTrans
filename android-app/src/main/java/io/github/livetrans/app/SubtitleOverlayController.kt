package io.github.livetrans.app

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.livetrans.domain.CoordinatorSnapshot
import java.util.concurrent.atomic.AtomicLong

/**
 * Floating pure-translation overlay. Window interaction and appearance are kept independent
 * from Gemini/session state so UI preferences cannot alter transcript ownership.
 */
class SubtitleOverlayController(
    context: Context,
    private val onPauseChanged: (Boolean) -> Unit = {},
    private val onStopRequested: () -> Unit = {},
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private val prefs = appContext.getSharedPreferences(SubtitleAppearancePrefs.FILE_NAME, Context.MODE_PRIVATE)
    private val appearanceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        applyAppearance()
        if (key == SubtitleAppearancePrefs.WINDOW_WIDTH || key == SubtitleAppearancePrefs.WINDOW_HEIGHT ||
            key == SubtitleAppearancePrefs.HEIGHT_MANUAL
        ) {
            applyWindowSize()
        }
        if (key == SubtitleAppearancePrefs.RETAIN_COUNT) latestSnapshot?.let(::render)
        if (key == SubtitleAppearancePrefs.SHOW_TIMING) updateTimingStatus()
        if (key == SubtitleAppearancePrefs.BUBBLE_ENABLED) updateControlBubble()
    }
    private var root: LinearLayout? = null
    private var controlBubble: FloatingControlBubble? = null
    private var cardPanel: FrameLayout? = null
    private var scroll: ScrollView? = null
    private var content: SubtitleCardView? = null
    private var toolbar: LinearLayout? = null
    private var unlockChip: TextView? = null
    private var runtimeStatus: TextView? = null
    private var timingStatus: TextView? = null
    private var recognitionLatencyMs: Long? = null
    private var translationLatencyMs: Long? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var latestSnapshot: CoordinatorSnapshot? = null
    private var pinnedToBottom = true
    private var locked = false
    private var paused = false
    private var toolbarGeneration = 0
    private var revealGeneration = 0
    private var renderGeneration = AtomicLong(0L)
    private var dragRawX = 0f
    private var dragRawY = 0f
    private var dragStartX = 0
    private var dragStartY = 0
    private var draggingFromContent = false
    private var resizeRawX = 0f
    private var resizeRawY = 0f
    private var resizeStartWidth = 0
    private var resizeStartHeight = 0
    private var resizeCorner = Corner.BOTTOM_RIGHT

    private enum class Corner { TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT }


    fun show() {
        if (root != null) return
        val text = SubtitleCardView(appContext).apply {
            this.text = EMPTY_OVERLAY_TEXT
        }
        val maxCaptionHeight = (appContext.resources.displayMetrics.heightPixels * 0.4f).toInt()
        val scroller = object : ScrollView(appContext) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.EXACTLY) {
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                } else {
                    val cappedHeight = View.MeasureSpec.makeMeasureSpec(maxCaptionHeight, View.MeasureSpec.AT_MOST)
                    super.onMeasure(widthMeasureSpec, cappedHeight)
                }
            }
        }.apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(text, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ))
            setOnScrollChangeListener { view, _, scrollY, _, _ ->
                val child = (view as ScrollView).getChildAt(0)
                pinnedToBottom = child == null || scrollY + view.height >= child.height - dp(24)
            }
            setOnClickListener { revealBackground(); toggleToolbar() }
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        revealBackground()
                        if (!locked) {
                            dragRawX = event.rawX
                            dragRawY = event.rawY
                            windowParams?.let { dragStartX = it.x; dragStartY = it.y }
                            handler.removeCallbacks(startContentDrag)
                            handler.postDelayed(startContentDrag, LONG_PRESS_DRAG_MS)
                        }
                        false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (draggingFromContent) {
                            val params = windowParams
                            if (params != null) {
                                params.x = dragStartX + (event.rawX - dragRawX).toInt()
                                params.y = dragStartY - (event.rawY - dragRawY).toInt()
                                root?.let { runCatching { windowManager.updateViewLayout(it, params) } }
                            }
                            true
                        } else {
                            if (kotlin.math.abs(event.rawX - dragRawX) > dp(10) ||
                                kotlin.math.abs(event.rawY - dragRawY) > dp(10)
                            ) handler.removeCallbacks(startContentDrag)
                            false
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        handler.removeCallbacks(startContentDrag)
                        if (draggingFromContent) {
                            draggingFromContent = false
                            persistWindowPosition()
                            true
                        } else false
                    }
                    else -> false
                }
            }
        }

        // SimulSub structure: caption card and toolbar are separate vertical siblings.
        val card = FrameLayout(appContext).apply {
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat() }
            addView(scroller, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            ))
        }
        val timing = label("", 10f).apply {
            setTextColor(0xFFE0E0E0.toInt())
            setPadding(dp(5), dp(3), dp(5), dp(2))
            visibility = View.GONE
        }
        val tools = buildToolbar()
        tools.visibility = View.GONE
        val panel = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            clipChildren = false
            clipToPadding = false
            addView(card, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                if (prefs.getBoolean(SubtitleAppearancePrefs.HEIGHT_MANUAL, false))
                    prefs.getInt(SubtitleAppearancePrefs.WINDOW_HEIGHT, dp(180))
                        .coerceIn(dp(100), (appContext.resources.displayMetrics.heightPixels * 0.4f).toInt())
                else LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            addView(timing, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            addView(tools, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) })
        }

        addCornerHandle(card, "↖", Gravity.TOP or Gravity.LEFT, Corner.TOP_LEFT)
        addCornerHandle(card, "↗", Gravity.TOP or Gravity.RIGHT, Corner.TOP_RIGHT)
        addCornerHandle(card, "↙", Gravity.BOTTOM or Gravity.LEFT, Corner.BOTTOM_LEFT)
        addCornerHandle(card, "↘", Gravity.BOTTOM or Gravity.RIGHT, Corner.BOTTOM_RIGHT)

        val unlock = label("解锁", 11f).apply {
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = rounded(0xDD202020.toInt(), dp(14).toFloat())
            visibility = View.GONE
            setOnClickListener { setLocked(false) }
        }
        card.addView(unlock, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.RIGHT
        ).apply { setMargins(0, 0, dp(8), dp(8)) })

        card.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                revealBackground()
                dragRawX = event.rawX
                dragRawY = event.rawY
                windowParams?.let { dragStartX = it.x; dragStartY = it.y }
                true
            } else if (event.actionMasked == MotionEvent.ACTION_MOVE && !locked) {
                val params = windowParams
                if (params != null) {
                    params.x = dragStartX + (event.rawX - dragRawX).toInt()
                    params.y = dragStartY - (event.rawY - dragRawY).toInt()
                    runCatching { windowManager.updateViewLayout(panel, params) }
                }
                true
            } else {
                event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL
            }
        }

        val width = prefs.getInt(SubtitleAppearancePrefs.WINDOW_WIDTH,
            (appContext.resources.displayMetrics.widthPixels * 0.92f).toInt())
        val params = WindowManager.LayoutParams(
            width.coerceIn(dp(160), appContext.resources.displayMetrics.widthPixels),
            if (prefs.getBoolean(SubtitleAppearancePrefs.HEIGHT_MANUAL, false))
                card.layoutParams.height else WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = prefs.getInt(SubtitleAppearancePrefs.POSITION_Y, dp(72))
            x = prefs.getInt(SubtitleAppearancePrefs.POSITION_X, 0)
        }
        windowManager.addView(panel, params)
        root = panel
        cardPanel = card
        scroll = scroller
        content = text
        toolbar = tools
        unlockChip = unlock
        timingStatus = timing
        windowParams = params
        locked = prefs.getBoolean(SubtitleAppearancePrefs.LOCKED, false)
        appearancePrefsRegister()
        applyAppearance()
        updateTimingStatus()
        if (locked) showUnlockChip()
        updateControlBubble()
    }

    private fun updateControlBubble() {
        if (prefs.getBoolean(SubtitleAppearancePrefs.BUBBLE_ENABLED, true)) {
            if (controlBubble == null) {
                controlBubble = FloatingControlBubble(
                    appContext,
                    onStart = { onPauseChanged(false); paused = false; rebuildToolbarLabels() },
                    onPause = { onPauseChanged(true); paused = true; rebuildToolbarLabels() },
                    onStop = onStopRequested,
                ).also { it.show() }
            }
        } else {
            controlBubble?.close()
            controlBubble = null
        }
    }

    private fun buildToolbar(): LinearLayout = LinearLayout(appContext).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(0xEE202020.toInt(), dp(8).toFloat())
        setPadding(dp(5), dp(4), dp(5), dp(4))
        addView(toolbarRow(
            tool("A−") { adjustFont(-1f) },
            tool("A+") { adjustFont(1f) },
            tool("背景−") { adjustAlpha(-15) },
            tool("背景+") { adjustAlpha(15) },
            tool("主题") { cyclePalette() },
        ))
        addView(toolbarRow(
            tool(if (paused) "继续" else "暂停") { togglePause() },
            tool(if (locked) "解锁" else "锁定") { setLocked(!locked) },
            tool("停止") { onStopRequested() },
            tool("收起") { hideToolbar() },
        ))
        runtimeStatus = label("音频：等待  ·  Gemini：等待", 10f).apply {
            setTextColor(0xFFE0E0E0.toInt())
            setPadding(dp(7), dp(4), dp(7), dp(2))
        }
        addView(runtimeStatus, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
    }

    private fun toolbarRow(vararg views: View) = LinearLayout(appContext).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        views.forEach { addView(it, LinearLayout.LayoutParams(0, dp(34), 1f).apply {
            setMargins(dp(2), dp(1), dp(2), dp(1))
        }) }
    }

    private fun tool(title: String, action: () -> Unit) = label(title, 12f).apply {
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> toolbarGeneration++
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> scheduleToolbarHide()
            }
            false
        }
        setOnClickListener {
            action()
            revealBackground()
            if (title != "停止") scheduleToolbarHide()
        }
    }

    private fun addCornerHandle(panel: FrameLayout, glyph: String, gravity: Int, corner: Corner) {
        val handle = label(glyph, 20f).apply {
            this.gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(7), dp(2), dp(7), dp(2))
            visibility = View.GONE
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        revealBackground()
                        resizeCorner = corner
                        resizeRawX = event.rawX
                        resizeRawY = event.rawY
                        windowParams?.let { resizeStartWidth = it.width }
                        resizeStartHeight = cardPanel?.measuredHeight?.takeIf { it > 0 } ?: dp(180)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (!locked) resizeWindow(event.rawX - resizeRawX, event.rawY - resizeRawY)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        persistWindowSize()
                        true
                    }
                    else -> true
                }
            }
        }
        panel.addView(handle, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, gravity
        ))
        cornerHandles += handle
    }

    private val cornerHandles = mutableListOf<TextView>()

    private val startContentDrag = Runnable {
        if (!locked && root != null) {
            draggingFromContent = true
            revealBackground()
        }
    }

    private fun updateWindowHeight(cardHeight: Int? = null) {
        val params = windowParams ?: return
        val card = cardPanel ?: return
        val manualHeight = prefs.getBoolean(SubtitleAppearancePrefs.HEIGHT_MANUAL, false)
        val height = cardHeight ?: if (card.layoutParams.height == LinearLayout.LayoutParams.WRAP_CONTENT) {
            card.measuredHeight
        } else card.layoutParams.height
        val tools = toolbar
        val timing = timingStatus?.takeIf { it.visibility == View.VISIBLE }
        timing?.measure(
            View.MeasureSpec.makeMeasureSpec(params.width, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        if (tools?.visibility == View.VISIBLE) {
            tools.measure(
                View.MeasureSpec.makeMeasureSpec(params.width, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            params.height = height + (timing?.measuredHeight ?: 0) + tools.measuredHeight + dp(6)
        } else if (timing != null) {
            params.height = height + timing.measuredHeight
        } else {
            params.height = if (manualHeight) height else WindowManager.LayoutParams.WRAP_CONTENT
        }
        root?.let { runCatching { windowManager.updateViewLayout(it, params) } }
    }

    private fun persistWindowPosition() {
        windowParams?.let { params ->
            prefs.edit().putInt(SubtitleAppearancePrefs.POSITION_X, params.x)
                .putInt(SubtitleAppearancePrefs.POSITION_Y, params.y).apply()
        }
    }

    private fun resizeWindow(dx: Float, dy: Float) {
        val params = windowParams ?: return
        val maxW = appContext.resources.displayMetrics.widthPixels
        val maxH = (appContext.resources.displayMetrics.heightPixels * 0.4f).toInt()
        val horizontal = if (resizeCorner == Corner.TOP_LEFT || resizeCorner == Corner.BOTTOM_LEFT) -dx else dx
        val vertical = if (resizeCorner == Corner.TOP_LEFT || resizeCorner == Corner.TOP_RIGHT) -dy else dy
        params.width = (resizeStartWidth + horizontal.toInt()).coerceIn(dp(160), maxW)
        val cardHeight = (resizeStartHeight + vertical.toInt()).coerceIn(dp(100), maxH)
        cardPanel?.layoutParams = cardPanel?.layoutParams?.apply { height = cardHeight }
        updateWindowHeight(cardHeight)
        root?.let { runCatching { windowManager.updateViewLayout(it, params) } }
    }

    private fun toggleToolbar() {
        val tools = toolbar ?: return
        if (locked) {
            showUnlockChip()
            return
        }
        if (tools.visibility == View.VISIBLE) hideToolbar() else {
            tools.visibility = View.VISIBLE
            updateCornerVisibility()
            updateWindowHeight()
            scheduleToolbarHide()
        }
    }

    private fun scheduleToolbarHide() {
        toolbarGeneration++
        val generation = toolbarGeneration
        handler.postDelayed({ if (generation == toolbarGeneration) hideToolbar() }, TOOLBAR_TIMEOUT_MS)
    }

    private fun hideToolbar() {
        toolbarGeneration++
        toolbar?.visibility = View.GONE
        updateCornerVisibility()
        updateWindowHeight()
    }

    private fun togglePause() {
        paused = !paused
        onPauseChanged(paused)
        rebuildToolbarLabels()
    }

    private fun rebuildToolbarLabels() {
        val tools = toolbar ?: return
        tools.removeAllViews()
        tools.addView(toolbarRow(
            tool("A−") { adjustFont(-1f) }, tool("A+") { adjustFont(1f) },
            tool("背景−") { adjustAlpha(-15) }, tool("背景+") { adjustAlpha(15) },
            tool("主题") { cyclePalette() },
        ))
        tools.addView(toolbarRow(
            tool(if (paused) "继续" else "暂停") { togglePause() },
            tool(if (locked) "解锁" else "锁定") { setLocked(!locked) },
            tool("停止") { onStopRequested() }, tool("收起") { hideToolbar() },
        ))
        runtimeStatus?.let { tools.addView(it, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )) }
    }

    private fun setLocked(value: Boolean) {
        locked = value
        prefs.edit().putBoolean(SubtitleAppearancePrefs.LOCKED, value).apply()
        rebuildToolbarLabels()
        if (value) {
            hideToolbar()
            showUnlockChip()
        } else {
            handler.removeCallbacks(hideUnlock)
            unlockChip?.visibility = View.GONE
            revealBackground()
        }
    }

    private val hideUnlock = Runnable {
        unlockChip?.visibility = View.GONE
    }

    private fun showUnlockChip() {
        unlockChip?.visibility = View.VISIBLE
        cornerHandles.forEach { it.visibility = View.GONE }
        handler.removeCallbacks(hideUnlock)
        handler.postDelayed(hideUnlock, UNLOCK_CHIP_TIMEOUT_MS)
    }

    private fun adjustFont(delta: Float) {
        val value = (fontSize() + delta).coerceIn(5f, 36f)
        prefs.edit().putString(SubtitleAppearancePrefs.FONT_SIZE, value.toInt().toString()).apply()
    }

    private fun adjustAlpha(delta: Int) {
        val value = (prefs.getInt(SubtitleAppearancePrefs.BG_ALPHA, 78) + delta).coerceIn(0, 100)
        prefs.edit().putInt(SubtitleAppearancePrefs.BG_ALPHA, value).apply()
    }

    private fun cyclePalette() {
        val next = (prefs.getInt(SubtitleAppearancePrefs.PALETTE, 0) + 1) % SubtitleCardView.PALETTES.size
        prefs.edit().putInt(SubtitleAppearancePrefs.PALETTE, next).apply()
    }

    private fun fontSize() = prefs.getString(SubtitleAppearancePrefs.FONT_SIZE, "13")?.toFloatOrNull() ?: 13f

    private fun applyAppearance() {
        val card = content ?: return
        val palette = prefs.getInt(SubtitleAppearancePrefs.PALETTE, 0)
            .coerceIn(SubtitleCardView.PALETTES.indices)
        // Match SimulSub's card styling; idle overlay keeps only the text and shadow visible.
        card.applyStyle(fontSize(), palette, 0,
            prefs.getInt(SubtitleAppearancePrefs.TEXT_ALIGNMENT, 1))
        root?.invalidate()
        root?.post {
            val panel = root ?: return@post
            val params = windowParams ?: return@post
            if (!prefs.getBoolean(SubtitleAppearancePrefs.HEIGHT_MANUAL, false)) {
                params.height = WindowManager.LayoutParams.WRAP_CONTENT
                runCatching { windowManager.updateViewLayout(panel, params) }
            }
        }
    }

    private fun applyWindowSize() {
        val panel = root ?: return
        val card = cardPanel ?: return
        val params = windowParams ?: return
        val metrics = appContext.resources.displayMetrics
        val width = prefs.getInt(
            SubtitleAppearancePrefs.WINDOW_WIDTH,
            (metrics.widthPixels * 0.92f).toInt()
        ).coerceIn(dp(160), metrics.widthPixels)
        val manualHeight = prefs.getBoolean(SubtitleAppearancePrefs.HEIGHT_MANUAL, false)
        val height = if (manualHeight) prefs.getInt(
            SubtitleAppearancePrefs.WINDOW_HEIGHT, dp(180)
        ).coerceIn(dp(100), (metrics.heightPixels * 0.4f).toInt())
        else LinearLayout.LayoutParams.WRAP_CONTENT
        params.width = width
        card.layoutParams = card.layoutParams.apply { this.height = height }
        params.height = if (manualHeight) height else WindowManager.LayoutParams.WRAP_CONTENT
        if (toolbar?.visibility == View.VISIBLE) updateWindowHeight(if (manualHeight) height else card.measuredHeight)
        runCatching { windowManager.updateViewLayout(panel, params) }
    }

    private fun updateCornerVisibility() {
        val visible = !locked && toolbar?.visibility == View.VISIBLE
        cornerHandles.forEach { it.visibility = if (visible) View.VISIBLE else View.GONE }
    }

    private fun revealBackground() {
        revealGeneration++
        val generation = revealGeneration
        val alpha = prefs.getInt(SubtitleAppearancePrefs.BG_ALPHA, 78).coerceIn(0, 100)
        val palette = prefs.getInt(SubtitleAppearancePrefs.PALETTE, 0)
            .coerceIn(SubtitleCardView.PALETTES.indices)
        content?.applyStyle(fontSize(), palette, alpha,
            prefs.getInt(SubtitleAppearancePrefs.TEXT_ALIGNMENT, 1))
        updateCornerVisibility()
        root?.invalidate()
        handler.postDelayed({
            if (generation == revealGeneration) {
                applyAppearance()
                updateCornerVisibility()
            }
        }, REVEAL_DURATION_MS)
    }

    fun setTimingMetrics(recognitionMs: Long?, translationMs: Long?) {
        recognitionLatencyMs = recognitionMs
        translationLatencyMs = translationMs
        timingStatus?.post { updateTimingStatus() }
    }

    private fun updateTimingStatus() {
        val view = timingStatus ?: return
        val enabled = prefs.getBoolean(SubtitleAppearancePrefs.SHOW_TIMING, false)
        view.visibility = if (enabled) View.VISIBLE else View.GONE
        if (enabled) {
            val recognition = recognitionLatencyMs?.let { "${it}ms" } ?: "等待"
            val translation = translationLatencyMs?.let { "${it}ms" } ?: "等待"
            view.text = "识别用时：$recognition  ·  翻译用时：$translation"
            root?.post { updateWindowHeight() }
        }
    }

    fun setRuntimeStatus(audio: String, gemini: String, detail: String? = null) {
        val value = "音频：$audio  ·  Gemini：$gemini" + (detail?.takeIf { it.isNotBlank() }?.let { "  ·  $it" } ?: "")
        runtimeStatus?.post { runtimeStatus?.text = value }
    }

    fun render(snapshot: CoordinatorSnapshot) {
        latestSnapshot = snapshot
        val current = content ?: return
        val scroller = scroll ?: return
        val generation = renderGeneration.incrementAndGet()
        val shouldFollow = pinnedToBottom
        
        current.post {
            if (renderGeneration.get() != generation || content !== current) return@post
            // Respect the user's visible retention setting while keeping the ten-segment safety cap.
            val retainCount = prefs.getInt(SubtitleAppearancePrefs.RETAIN_COUNT, MAX_HISTORY_SEGMENTS)
                .coerceIn(1, MAX_HISTORY_SEGMENTS)
            val visibleSegments = (snapshot.committedSegments + snapshot.liveSegments).takeLast(retainCount)
            current.text = visibleSegments.joinToString("\n\n") { it.translatedText }
                .trim().ifBlank { EMPTY_OVERLAY_TEXT }
            if (shouldFollow) scroller.post { scroller.smoothScrollTo(0, (current.height - scroller.height).coerceAtLeast(0)) }
            if (prefs.getBoolean(SubtitleAppearancePrefs.HEIGHT_MANUAL, false)) updateWindowHeight()
            else {
                cardPanel?.layoutParams = cardPanel?.layoutParams?.apply { height = LinearLayout.LayoutParams.WRAP_CONTENT }
                windowParams?.let { params ->
                    params.height = WindowManager.LayoutParams.WRAP_CONTENT
                    root?.let { runCatching { windowManager.updateViewLayout(it, params) } }
                }
            }
        }
    }

    fun clear() {
        val generation = renderGeneration.incrementAndGet()
        latestSnapshot = null
        val current = content ?: return
        current.post {
            if (renderGeneration.get() != generation || content !== current) return@post
            current.text = EMPTY_OVERLAY_TEXT
            scroll?.scrollTo(0, 0)
            root?.post {
                val panel = root ?: return@post
                val params = windowParams ?: return@post
                if (!prefs.getBoolean(SubtitleAppearancePrefs.HEIGHT_MANUAL, false)) {
                    params.height = WindowManager.LayoutParams.WRAP_CONTENT
                    runCatching { windowManager.updateViewLayout(panel, params) }
                }
            }
        }
    }

    private fun persistWindowSize() {
        val params = windowParams ?: return
        val height = cardPanel?.layoutParams?.height ?: params.height
        prefs.edit().putInt(SubtitleAppearancePrefs.WINDOW_WIDTH, params.width)
            .putInt(SubtitleAppearancePrefs.WINDOW_HEIGHT, height)
            .putBoolean(SubtitleAppearancePrefs.HEIGHT_MANUAL, true)
            .apply()
    }

    private fun appearancePrefsRegister() {
        prefs.registerOnSharedPreferenceChangeListener(appearanceListener)
    }

    private fun label(value: String, size: Float) = TextView(appContext).apply {
        text = value
        textSize = size
        setTextColor(Color.WHITE)
        setPadding(dp(5), dp(3), dp(5), dp(3))
    }

    private fun rounded(color: Int, radius: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
    }

    override fun close() {
        renderGeneration.incrementAndGet()
        revealGeneration++
        toolbarGeneration++
        handler.removeCallbacksAndMessages(null)
        prefs.unregisterOnSharedPreferenceChangeListener(appearanceListener)
        controlBubble?.close()
        controlBubble = null
        val current = root ?: return
        persistWindowPosition()
        runCatching { windowManager.removeView(current) }
        root = null
        cardPanel = null
        scroll = null
        content = null
        toolbar = null
        unlockChip = null
        runtimeStatus = null
        timingStatus = null
        windowParams = null
        cornerHandles.clear()
    }

    private fun dp(value: Int): Int = (value * appContext.resources.displayMetrics.density).toInt()

    companion object {
        private const val MAX_HISTORY_SEGMENTS = 10
        private const val EMPTY_OVERLAY_TEXT = "LiveTrans 已就绪，等待媒体音频…"
        private const val REVEAL_DURATION_MS = 3_000L
        private const val TOOLBAR_TIMEOUT_MS = 4_000L
        private const val LONG_PRESS_DRAG_MS = 350L
        private const val UNLOCK_CHIP_TIMEOUT_MS = 3_000L
    }
}

internal object SubtitleAppearancePrefs {
    const val FILE_NAME = "subtitle_appearance"
    const val FONT_SIZE = "font_size_sp"
    const val FONT_COLOR = "font_color"
    const val BG_ALPHA = "background_alpha"
    const val PALETTE = "palette"
    const val WINDOW_WIDTH = "window_width"
    const val WINDOW_HEIGHT = "window_height"
    const val HEIGHT_MANUAL = "window_height_manual"
    const val RETAIN_COUNT = "retain_count"
    const val TEXT_ALIGNMENT = "text_alignment"
    const val SHOW_TIMING = "show_recognition_translation_timing"
    const val POSITION_X = "position_x"
    const val POSITION_Y = "position_y"
    const val LOCKED = "window_locked"
    const val BUBBLE_ENABLED = "floating_control_bubble_enabled"
    const val PAGE_MODE = "page_color_mode"
    const val PAGE_BACKGROUND_URI = "page_background_uri"
    const val BUBBLE_POSITION_X = "floating_bubble_position_x"
    const val BUBBLE_POSITION_Y = "floating_bubble_position_y"
}
