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
import android.widget.ImageView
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
    }
    private var root: LinearLayout? = null
    private var cardPanel: FrameLayout? = null
    private var cardBackground: GradientDrawable? = null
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
    private var downRawX = 0f
    private var downRawY = 0f
    private var dragStartX = 0
    private var dragStartY = 0
    private var draggingFromContent = false
    private var resizeRawX = 0f
    private var resizeRawY = 0f
    private var resizeStartWidth = 0
    private var resizeStartHeight = 0
    private var resizeStartWindowX = 0
    private var resizeStartWindowY = 0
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
            // The ScrollView fills the caption card, so it must own the gesture stream.
            // Returning true here deliberately prevents ScrollView from consuming drags as scrolls.
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        revealBackground()
                        dragRawX = event.rawX
                        dragRawY = event.rawY
                        downRawX = event.rawX
                        downRawY = event.rawY
                        draggingFromContent = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - dragRawX
                        val dy = event.rawY - dragRawY
                        if (!locked && (kotlin.math.abs(event.rawX - downRawX) > dp(8) ||
                                    kotlin.math.abs(event.rawY - downRawY) > dp(8))) {
                            draggingFromContent = true
                            if (dx != 0f || dy != 0f) moveWindow(dx, dy)
                            dragRawX = event.rawX
                            dragRawY = event.rawY
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (draggingFromContent) {
                            persistWindowPosition()
                            draggingFromContent = false
                        } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                            toggleToolbar()
                        }
                        true
                    }
                    else -> true
                }
            }
        }

        // SimulSub structure: caption card and toolbar are separate vertical siblings.
        val cardBg = GradientDrawable().apply { cornerRadius = dp(12).toFloat() }
        val card = FrameLayout(appContext).apply {
            background = cardBg
            // In automatic-height mode the scroll view must wrap its actual text
            // content. MATCH_PARENT here can make a transparent card/window occupy the
            // full AT_MOST measurement area, intercepting taps below the visible captions.
            addView(scroller, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                if (prefs.getBoolean(SubtitleAppearancePrefs.HEIGHT_MANUAL, false))
                    FrameLayout.LayoutParams.MATCH_PARENT
                else FrameLayout.LayoutParams.WRAP_CONTENT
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
                (width * TOOLBAR_WIDTH_RATIO).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(6)
            })
        }

        addCornerHandle(card, Gravity.TOP or Gravity.LEFT, Corner.TOP_LEFT)
        addCornerHandle(card, Gravity.TOP or Gravity.RIGHT, Corner.TOP_RIGHT)
        addCornerHandle(card, Gravity.BOTTOM or Gravity.LEFT, Corner.BOTTOM_LEFT)
        addCornerHandle(card, Gravity.BOTTOM or Gravity.RIGHT, Corner.BOTTOM_RIGHT)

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

        // Gesture handling is attached to the full-size ScrollView above; the card
        // listener used to be shadowed by that child and never received caption touches.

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
        cardBackground = cardBg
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
    }

    private fun buildToolbar(): LinearLayout = LinearLayout(appContext).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(0xEE202020.toInt(), dp(8).toFloat())
        setPadding(dp(4), dp(3), dp(4), dp(3))
        addView(toolbarRow(
            tool("A−") { adjustFont(-1f) },
            tool("A+") { adjustFont(1f) },
            tool("主题") { cyclePalette() },
        ))
        addView(toolbarRow(
            tool(if (paused) "继续" else "暂停") { togglePause() },
            tool(if (locked) "解锁" else "锁定") { setLocked(!locked) },
            tool("停止") { onStopRequested() },
        ))
    }

    private fun toolbarRow(vararg views: View) = LinearLayout(appContext).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        views.forEach { addView(it, LinearLayout.LayoutParams(0, dp(32), 1f).apply {
            setMargins(dp(3), dp(1), dp(3), dp(1))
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

    private fun addCornerHandle(panel: FrameLayout, gravity: Int, corner: Corner) {
        // Match SimulSub's small outward-facing chevron marks instead of text glyphs.
        val handleRotation = when (corner) {
            Corner.TOP_LEFT -> 225f
            Corner.TOP_RIGHT -> 315f
            Corner.BOTTOM_RIGHT -> 45f
            Corner.BOTTOM_LEFT -> 135f
        }
        val handle = ImageView(appContext).apply {
            setImageResource(R.drawable.ic_chevron_right)
            this.rotation = handleRotation
            alpha = 0.5f
            setColorFilter(0xFFFFFFFF.toInt())
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
            contentDescription = "拖动调整字幕框大小"
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        revealBackground()
                        resizeCorner = corner
                        resizeRawX = event.rawX
                        resizeRawY = event.rawY
                        windowParams?.let {
                            resizeStartWidth = it.width
                            resizeStartWindowX = it.x
                            resizeStartWindowY = it.y
                        }
                        resizeStartHeight = cardPanel?.measuredHeight?.takeIf { it > 0 } ?: dp(180)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (!locked) resizeWindow(event.rawX - resizeRawX, event.rawY - resizeRawY)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        persistWindowSize()
                        persistWindowPosition()
                        true
                    }
                    else -> true
                }
            }
        }
        panel.addView(handle, FrameLayout.LayoutParams(dp(28), dp(28), gravity).apply {
            // Keep resize marks close to their respective card corners.
            setMargins(0, 0, 0, 0)
        })
        cornerHandles += handle
    }

    private val cornerHandles = mutableListOf<View>()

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
        val left = resizeCorner == Corner.TOP_LEFT || resizeCorner == Corner.BOTTOM_LEFT
        val top = resizeCorner == Corner.TOP_LEFT || resizeCorner == Corner.TOP_RIGHT

        // Layout gravity is BOTTOM | CENTER_HORIZONTAL. Keep the opposite edge fixed:
        // left corners move the window left as it grows; right corners move it right.
        val widthDelta = if (left) -dx else dx
        val newWidth = (resizeStartWidth + widthDelta.toInt()).coerceIn(dp(160), maxW)
        val appliedWidthDelta = newWidth - resizeStartWidth
        params.width = newWidth
        toolbar?.layoutParams = toolbar?.layoutParams?.apply {
            width = (newWidth * TOOLBAR_WIDTH_RATIO).toInt()
            gravity = Gravity.CENTER_HORIZONTAL
        }
        params.x = if (left) {
            resizeStartWindowX - appliedWidthDelta / 2
        } else {
            resizeStartWindowX + appliedWidthDelta / 2
        }

        // The panel is bottom-gravity aligned. A top-corner drag changes the card's
        // height while keeping its bottom edge fixed. A bottom-corner drag keeps the
        // card's top edge fixed, so the window's bottom offset moves oppositely.
        val heightDelta = if (top) -dy else dy
        val newHeight = (resizeStartHeight + heightDelta.toInt()).coerceIn(dp(100), maxH)
        val appliedHeightDelta = newHeight - resizeStartHeight
        if (!top) params.y = resizeStartWindowY - appliedHeightDelta

        // Once a corner is dragged, make the entire resized card a real touch target,
        // including the blank background below/around the translated text.
        prefs.edit().putBoolean(SubtitleAppearancePrefs.HEIGHT_MANUAL, true).apply()
        scroll?.layoutParams = scroll?.layoutParams?.apply { height = FrameLayout.LayoutParams.MATCH_PARENT }
        cardPanel?.layoutParams = cardPanel?.layoutParams?.apply { height = newHeight }
        updateWindowHeight(newHeight)
        root?.let { runCatching { windowManager.updateViewLayout(it, params) } }
    }

    private fun moveWindow(dx: Float, dy: Float) {
        val params = windowParams ?: return
        params.x += dx.toInt()
        params.y -= dy.toInt()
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
            tool("主题") { cyclePalette() },
        ))
        tools.addView(toolbarRow(
            tool(if (paused) "继续" else "暂停") { togglePause() },
            tool(if (locked) "解锁" else "锁定") { setLocked(!locked) },
            tool("停止") { onStopRequested() },
        ))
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
            prefs.getInt(SubtitleAppearancePrefs.TEXT_ALIGNMENT, 1), drawBackground = false)
        applyFullCardBackground(palette, 0)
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

    private fun applyFullCardBackground(paletteIndex: Int, alphaPercent: Int) {
        val palette = SubtitleCardView.PALETTES[paletteIndex.coerceIn(SubtitleCardView.PALETTES.indices)]
        val alpha = (alphaPercent.coerceIn(0, 100) * 255 / 100) shl 24
        cardBackground?.setColor((palette.background and 0x00FFFFFF) or alpha)
        cardBackground?.setStroke(dp(1), if (alphaPercent >= 20) 0x1AFFFFFF else Color.TRANSPARENT)
        cardPanel?.invalidate()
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
        toolbar?.layoutParams = toolbar?.layoutParams?.apply {
            this.width = (width * TOOLBAR_WIDTH_RATIO).toInt()
            gravity = Gravity.CENTER_HORIZONTAL
        }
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
            prefs.getInt(SubtitleAppearancePrefs.TEXT_ALIGNMENT, 1), drawBackground = false)
        applyFullCardBackground(palette, alpha)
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

    fun setRuntimeStatus(audio: String, gemini: String, detail: String? = null) = Unit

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
        val current = root ?: return
        persistWindowPosition()
        runCatching { windowManager.removeView(current) }
        root = null
        cardPanel = null
        cardBackground = null
        scroll = null
        content = null
        toolbar = null
        unlockChip = null
        timingStatus = null
        windowParams = null
        cornerHandles.clear()
    }

    private fun dp(value: Int): Int = (value * appContext.resources.displayMetrics.density).toInt()

    companion object {
        private const val MAX_HISTORY_SEGMENTS = 10
        private const val EMPTY_OVERLAY_TEXT = "LiveTrans 已就绪，等待媒体音频…"
        private const val TOOLBAR_WIDTH_RATIO = 0.78f
        private const val REVEAL_DURATION_MS = 3_000L
        private const val TOOLBAR_TIMEOUT_MS = REVEAL_DURATION_MS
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
    const val CURRENT_PAGE = "current_page"
    const val BUBBLE_ON_RIGHT = "floating_bubble_on_right"
    const val BUBBLE_POSITION_X = "floating_bubble_position_x"
    const val BUBBLE_POSITION_Y = "floating_bubble_position_y"
    const val BUBBLE_RUNNING = "floating_bubble_running"
    const val BUBBLE_PAUSED = "floating_bubble_paused"
}
