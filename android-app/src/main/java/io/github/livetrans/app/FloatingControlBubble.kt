package io.github.livetrans.app

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.BitmapFactory
import android.graphics.RectF
import android.util.Base64
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.os.Handler

import android.os.Looper
import android.view.MotionEvent
import android.view.animation.PathInterpolator
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

/**
 * App-level draggable control bubble. It is created when LiveTrans opens and
 * forwards translation actions to MainActivity / SubtitleForegroundService.
 */
internal class FloatingControlBubble(
    context: Context,
    private val onStart: () -> Unit,
    private val onPause: () -> Unit,
    private val onStop: () -> Unit,
    private val onHome: () -> Unit,
    private val onExit: () -> Unit,
) : AutoCloseable {
    private val app = context.applicationContext
    private val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefs = app.getSharedPreferences(SubtitleAppearancePrefs.FILE_NAME, Context.MODE_PRIVATE)
    private val density = app.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()
    private var root: LinearLayout? = null
    private var controlPanel: FrameLayout? = null
    private var orbView: BubbleIconView? = null
    private var trash: TextView? = null
    private var dimLayer: View? = null
    private var dimParams: WindowManager.LayoutParams? = null
    private var params: WindowManager.LayoutParams? = null
    private var expanded = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val collapseRunnable = Runnable { collapsePanel() }
    private fun scheduleAutoCollapse() {
        mainHandler.removeCallbacks(collapseRunnable)
        if (expanded) mainHandler.postDelayed(collapseRunnable, 5_000L)
    }
    private fun collapsePanel() {
        mainHandler.removeCallbacks(collapseRunnable)
        if (!expanded) {
            controlPanel?.visibility = View.GONE
            root?.requestLayout()
            removeDimLayer()
            return
        }
        expanded = false
        removeDimLayer()
        val panel = controlPanel
        val lastIndex = (panel?.childCount ?: 0) - 1
        panel?.let { menu ->
            for (index in 0 until menu.childCount) {
                val child = menu.getChildAt(index)
                val lp = child.layoutParams as? FrameLayout.LayoutParams ?: continue
                val targetX = lp.leftMargin + child.width.coerceAtLeast(dp(38)) / 2f
                val targetY = lp.topMargin + child.height.coerceAtLeast(dp(38)) / 2f
                child.animate().cancel()
                child.animate().alpha(0f).scaleX(0.72f).scaleY(0.72f)
                    .translationX((if (bubbleOnRight) dp(168) else -dp(24)).toFloat() - targetX)
                    .translationY(dp(66).toFloat() - targetY)
                    .setStartDelay((lastIndex - index).coerceAtLeast(0) * 22L)
                    .setDuration(210L)
                    .setInterpolator(PathInterpolator(0.4f, 0f, 1f, 1f))
                    .withEndAction {
                        if (!expanded && index == 0) {
                            menu.visibility = View.GONE
                            params?.let { layout ->
                                layout.width = dp(40)
                                layout.height = dp(40)
                                root?.let { container ->
                                    runCatching { wm.updateViewLayout(container, layout) }
                                }
                            }
                            root?.requestLayout()
                        }
                    }
                    .start()
            }
        }
        orbView?.invalidate()
    }
    private var dragging = false
    private var dragStartY = 0
    private var bubbleOnRight = true
    private var touchOffsetX = 0f
    private var downRawX = 0f
    private var downRawY = 0f
    private val prefListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            SubtitleAppearancePrefs.BUBBLE_ENABLED -> if (!prefs.getBoolean(SubtitleAppearancePrefs.BUBBLE_ENABLED, true)) close()
            SubtitleAppearancePrefs.BUBBLE_RUNNING, SubtitleAppearancePrefs.BUBBLE_PAUSED -> {
                updateOrbState()
                rebuildControlPanel()
            }
        }
    }

    fun show() {
        if (root != null || !prefs.getBoolean(SubtitleAppearancePrefs.BUBBLE_ENABLED, true) ||
            !OverlayPermissionCompat.hasPermission(app)
        ) return
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        bubbleOnRight = prefs.getBoolean(SubtitleAppearancePrefs.BUBBLE_ON_RIGHT, true)

        val panel = FrameLayout(app).apply {
            visibility = View.GONE
            clipChildren = false
            clipToPadding = false
        }
        controlPanel = panel
        rebuildControlPanel()

        val orb = BubbleIconView(app, "voice").apply {
            contentDescription = "LiveTrans 悬浮控制"
            elevation = dp(3).toFloat()
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = event.rawX; downRawY = event.rawY
                        params?.let { dragStartY = it.y }
                        val screenWidth = app.resources.displayMetrics.widthPixels
                        val orbCenter = if (bubbleOnRight) screenWidth - ((params?.x ?: 0) + dp(20)) else (params?.x ?: 0) + dp(20)
                        touchOffsetX = event.rawX - orbCenter
                        dragging = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downRawX
                        val dy = event.rawY - downRawY
                        if (kotlin.math.abs(dx) > dp(5) || kotlin.math.abs(dy) > dp(5)) {
                            if (!dragging) {
                                // During a drag, keep the overlay window the same size as
                                // the orb. The hidden radial panel otherwise reserves 144dp
                                // on the free side and Android constrains the window near
                                // the screen edge, making the orb feel blocked around 2/3.
                                dragging = true
                                controlPanel?.visibility = View.GONE
                                params?.let { layout ->
                                    layout.width = dp(40)
                                    layout.height = dp(40)
                                }
                                root?.requestLayout()
                            }
                            showTrashTarget()
                            params?.let {
                                val screenWidth = app.resources.displayMetrics.widthPixels
                                val orbCenterX = (event.rawX - touchOffsetX).toInt().coerceIn(dp(20), screenWidth - dp(20))
                                it.gravity = Gravity.TOP or (if (bubbleOnRight) Gravity.RIGHT else Gravity.LEFT)
                                it.x = if (bubbleOnRight) (screenWidth - orbCenterX - dp(20)).coerceAtLeast(0) else (orbCenterX - dp(20)).coerceAtLeast(0)
                                it.y = (dragStartY + dy.toInt()).coerceAtLeast(0)
                                root?.let { v -> runCatching { wm.updateViewLayout(v, it) } }
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (dragging) {
                            controlPanel?.visibility = View.GONE
                            params?.let { layout ->
                                layout.width = dp(40)
                                layout.height = dp(40)
                            }
                            root?.requestLayout()
                            val metrics = app.resources.displayMetrics
                            val nearTrash = event.rawX in (metrics.widthPixels * 0.35f)..(metrics.widthPixels * 0.65f) &&
                                event.rawY > metrics.heightPixels * 0.72f
                            hideTrashTarget()
                            if (nearTrash) {
                                prefs.edit().putBoolean(SubtitleAppearancePrefs.BUBBLE_ENABLED, false).apply()
                                onExit()
                                close()
                            } else {
                                val screenWidth = app.resources.displayMetrics.widthPixels
                                val orbCenterX = (event.rawX - touchOffsetX).toInt().coerceIn(dp(20), screenWidth - dp(20))
                                val newRightSide = orbCenterX >= screenWidth / 2
                                if (newRightSide != bubbleOnRight) arrangeBubbleSide(newRightSide)
                                bubbleOnRight = newRightSide
                                params?.let { layout ->
                                    layout.gravity = Gravity.TOP or (if (newRightSide) Gravity.RIGHT else Gravity.LEFT)
                                    layout.y = (dragStartY + (event.rawY - downRawY).toInt())
                                        .coerceIn(dp(48), app.resources.displayMetrics.heightPixels - dp(160))
                                    // Keep the orb docked to the selected edge, regardless of
                                    // where the finger released it horizontally.
                                    val startX = layout.x
                                    animateDockToEdge(startX)
                                    prefs.edit()
                                        .putInt(SubtitleAppearancePrefs.BUBBLE_POSITION_X, 0)
                                        .putInt(SubtitleAppearancePrefs.BUBBLE_POSITION_Y, layout.y)
                                        .putBoolean(SubtitleAppearancePrefs.BUBBLE_ON_RIGHT, bubbleOnRight)
                                        .apply()
                                }
                            }
                        } else {
                            if (expanded) {
                                collapsePanel()
                            } else {
                                expanded = true
                                // Make both controls visible in their final positions first.
                                // The previous delayed animation could run against a stale
                                // 40dp window measurement and leave the menu clipped/invisible.
                                panel.visibility = View.VISIBLE
                                for (index in 0 until panel.childCount) {
                                    panel.getChildAt(index).apply {
                                        animate().cancel()
                                        visibility = View.VISIBLE
                                        alpha = 1f
                                        scaleX = 1f
                                        scaleY = 1f
                                        translationX = 0f
                                        translationY = 0f
                                    }
                                }
                                params?.let { layout ->
                                    layout.width = dp(188)
                                    layout.height = dp(132)
                                    root?.let { container ->
                                        runCatching { wm.updateViewLayout(container, layout) }
                                    }
                                }
                                panel.requestLayout()
                                root?.requestLayout()
                                showDimLayer()
                                scheduleAutoCollapse()
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        dragging = false
                        controlPanel?.visibility = View.GONE
                        params?.let { layout ->
                            layout.width = dp(40)
                            layout.height = dp(40)
                        }
                        root?.requestLayout()
                        hideTrashTarget()
                        true
                    }
                    else -> false
                }
            }
        }
        val container = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            if (bubbleOnRight) {
                addView(panel, LinearLayout.LayoutParams(dp(144), dp(132)).apply { marginEnd = dp(4) })
                addView(orb, LinearLayout.LayoutParams(dp(40), dp(40)))
            } else {
                addView(orb, LinearLayout.LayoutParams(dp(40), dp(40)))
                addView(panel, LinearLayout.LayoutParams(dp(144), dp(132)).apply { marginStart = dp(4) })
            }
        }
        val window = WindowManager.LayoutParams(
            dp(40), dp(40),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or (if (bubbleOnRight) Gravity.RIGHT else Gravity.LEFT)
            x = prefs.getInt(SubtitleAppearancePrefs.BUBBLE_POSITION_X, dp(8)).coerceAtLeast(0)
            y = prefs.getInt(SubtitleAppearancePrefs.BUBBLE_POSITION_Y, app.resources.displayMetrics.heightPixels / 2).coerceAtLeast(0)
        }
        container.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_OUTSIDE, MotionEvent.ACTION_UP -> {
                    if (expanded) collapsePanel()
                    true
                }
                else -> false
            }
        }
        runCatching { wm.addView(container, window) }.onSuccess {
            root = container
            params = window
            orbView = orb
            controlPanel = panel
            updateOrbState()
            rebuildControlPanel()
            // Create the delete target before the first drag. Adding a new overlay window
            // while a pointer is down can cancel the active touch stream on Android.
            createTrashTarget()
        }
    }


    private fun showDimLayer() {
        if (dimLayer != null) return
        val layer = View(app).apply {
            setBackgroundColor(0x66000000)
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_UP) {
                    if (expanded) collapsePanel()
                }
                true
            }
        }
        val layout = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        runCatching { wm.addView(layer, layout) }.onSuccess {
            dimLayer = layer
            dimParams = layout
            // The dim layer is inserted after the bubble window; re-add the bubble
            // so its radial buttons remain above the dim surface and stay tappable.
            root?.let { bubble ->
                val bubbleParams = params ?: return@let
                runCatching {
                    wm.removeViewImmediate(bubble)
                    wm.addView(bubble, bubbleParams)
                }
            }
        }
    }

    private fun removeDimLayer() {
        dimLayer?.let { runCatching { wm.removeView(it) } }
        dimLayer = null
        dimParams = null
    }

    private fun animateDockToEdge(startX: Int) {
        val layout = params ?: return
        val view = root ?: return
        val animator = android.animation.ValueAnimator.ofInt(startX, 0).apply {
            duration = 220L
            interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener {
                layout.x = it.animatedValue as Int
                runCatching { wm.updateViewLayout(view, layout) }
            }
        }
        animator.start()
    }

    private fun rebuildControlPanel() {
        val panel = controlPanel ?: return
        panel.removeAllViews()
        val running = prefs.getBoolean(SubtitleAppearancePrefs.BUBBLE_RUNNING, false)
        val paused = prefs.getBoolean(SubtitleAppearancePrefs.BUBBLE_PAUSED, false)
        val actions = mutableListOf<Triple<String, String, () -> Unit>>()
        if (!running) {
            actions += Triple("start", "开始翻译", onStart)
            actions += Triple("home", "主页", onHome)
        } else if (paused) {
            actions += Triple("play", "继续翻译", onPause)
            actions += Triple("stop", "停止翻译", onStop)
        } else {
            actions += Triple("pause", "暂停翻译", onPause)
            actions += Triple("stop", "停止翻译", onStop)
        }

        // Arrange controls on an arc around the main orb.
        val buttonSize = dp(38)
        val centerX = if (bubbleOnRight) dp(168) else -dp(24)
        val centerY = dp(66)
        val radius = dp(58)
        val angles = when (actions.size) {
            1 -> listOf(180.0)
            // Equal 58dp center-to-center radii and a 60-degree vertex angle
            // make the two controls and the orb form a balanced equilateral fan.
            2 -> listOf(150.0, 210.0)
            3 -> listOf(135.0, 180.0, 225.0)
            else -> listOf(125.0, 165.0, 205.0, 245.0)
        }
        actions.forEachIndexed { index, (icon, label, action) ->
            val angle = Math.toRadians(if (bubbleOnRight) angles[index] else 180.0 - angles[index])
            val x = (centerX + radius * kotlin.math.cos(angle) - buttonSize / 2f).toInt()
            val y = (centerY + radius * kotlin.math.sin(angle) - buttonSize / 2f).toInt()
            val button = BubbleIconView(app, icon).apply {
                contentDescription = label
                highlighted = true
                alpha = 1f
                scaleX = 1f
                scaleY = 1f
                elevation = dp(3).toFloat()
                setOnClickListener {
                    collapsePanel()
                    mainHandler.postDelayed({ if (!expanded) action() }, 240L)
                }
            }
            panel.addView(button, FrameLayout.LayoutParams(buttonSize, buttonSize).apply {
                leftMargin = x
                topMargin = y
            })
        }
    }

    /** AZ-style radial menu: the fan mirrors toward the free side of the screen. */
    private fun arrangeBubbleSide(rightSide: Boolean) {
        val container = root as? LinearLayout ?: return
        val panel = controlPanel ?: return
        val orb = orbView ?: return
        bubbleOnRight = rightSide
        container.removeAllViews()
        if (rightSide) {
            container.addView(panel, LinearLayout.LayoutParams(dp(144), dp(132)).apply { marginEnd = dp(4) })
            container.addView(orb, LinearLayout.LayoutParams(dp(40), dp(40)))
        } else {
            container.addView(orb, LinearLayout.LayoutParams(dp(40), dp(40)))
            container.addView(panel, LinearLayout.LayoutParams(dp(144), dp(132)).apply { marginStart = dp(4) })
        }
        params?.let { it.gravity = Gravity.TOP or (if (rightSide) Gravity.RIGHT else Gravity.LEFT) }
        val wasExpanded = expanded
        rebuildControlPanel()
        if (wasExpanded) animatePanelOpen()
        params?.let { layout -> runCatching { wm.updateViewLayout(container, layout) } }
    }

    private fun animatePanelOpen() {
        val panel = controlPanel ?: return
        if (!expanded) return
        panel.visibility = View.VISIBLE
        for (index in 0 until panel.childCount) {
            panel.getChildAt(index).visibility = View.VISIBLE
        }
        val centerX = (if (bubbleOnRight) dp(168) else -dp(24)).toFloat()
        val centerY = dp(66).toFloat()
        for (index in 0 until panel.childCount) {
            val child = panel.getChildAt(index)
            val lp = child.layoutParams as? FrameLayout.LayoutParams ?: continue
            val targetX = lp.leftMargin + child.width.coerceAtLeast(dp(38)) / 2f
            val targetY = lp.topMargin + child.height.coerceAtLeast(dp(38)) / 2f
            child.animate().cancel()
            child.alpha = 0f
            child.scaleX = 0.35f
            child.scaleY = 0.35f
            child.translationX = centerX - targetX
            child.translationY = centerY - targetY
            child.animate()
                .alpha(1f).scaleX(1f).scaleY(1f)
                .translationX(0f).translationY(0f)
                .setStartDelay(index * 28L)
                .setDuration(380L)
                .setInterpolator(PathInterpolator(0.16f, 1f, 0.3f, 1f))
                .start()
        }
    }

    private fun updateOrbState() {
        val running = prefs.getBoolean(SubtitleAppearancePrefs.BUBBLE_RUNNING, false)
        val paused = prefs.getBoolean(SubtitleAppearancePrefs.BUBBLE_PAUSED, false)
        orbView?.apply {
            icon = "voice"
            accentColor = 0xFFFFFFFF.toInt()
            fillColor = if (running) 0x99EF5146.toInt() else 0xFFEF5146.toInt()
            alpha = if (running) 0.72f else 1f
            scaleX = if (running) 0.82f else 1f
            scaleY = if (running) 0.82f else 1f
            contentDescription = if (!running) "LiveTrans 主页" else if (paused) "翻译已暂停" else "翻译运行中"
            invalidate()
        }
    }

    private fun createTrashTarget() {
        if (trash != null) return
        val target = TextView(app).apply {
            text = "×"
            textSize = 23f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            background = rounded(0x887E2424.toInt(), dp(40).toFloat())
            visibility = View.GONE
        }
        val p = WindowManager.LayoutParams(
            dp(40), dp(40), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = dp(132) }
        runCatching { wm.addView(target, p) }.onSuccess { trash = target }
    }

    private fun showTrashTarget() {
        createTrashTarget()
        trash?.visibility = View.VISIBLE
    }

    private fun hideTrashTarget() {
        trash?.visibility = View.GONE
    }

    private class BubbleIconView(
        context: Context,
        var icon: String
    ) : View(context) {
        var fillColor: Int = 0xFFFFFFFF.toInt()
        var accentColor: Int = 0xFFEF5146.toInt()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { style = Paint.Style.FILL }
        private val startIconBitmap: android.graphics.Bitmap? = if (icon == "start") runCatching {
            val encoded = (0..7).joinToString(separator = "") { index ->
                context.assets.open("bubble_start_icon/part" + index.toString().padStart(2, '0') + ".txt")
                    .bufferedReader().use { it.readText().trim() }
            }
            val bytes = Base64.decode(encoded, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = 4 })
                ?.let { cropLightBorder(it) }
        }.getOrNull() else null
        private fun cropLightBorder(source: android.graphics.Bitmap): android.graphics.Bitmap {
            val bitmap = source.copy(android.graphics.Bitmap.Config.ARGB_8888, true)
            val width = bitmap.width
            val height = bitmap.height
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            val queue = java.util.ArrayDeque<Int>()
            fun isEdgeBackground(color: Int): Boolean {
                val a = android.graphics.Color.alpha(color)
                if (a < 24) return true
                val r = android.graphics.Color.red(color)
                val g = android.graphics.Color.green(color)
                val b = android.graphics.Color.blue(color)
                return r > 238 && g > 238 && b > 238 && kotlin.math.abs(r - g) < 16 && kotlin.math.abs(g - b) < 16
            }
            fun enqueue(index: Int) {
                if (index in pixels.indices && pixels[index] ushr 24 != 0 && isEdgeBackground(pixels[index])) {
                    pixels[index] = 0
                    queue.addLast(index)
                }
            }
            for (x in 0 until width) { enqueue(x); enqueue((height - 1) * width + x) }
            for (y in 0 until height) { enqueue(y * width); enqueue(y * width + width - 1) }
            while (queue.isNotEmpty()) {
                val index = queue.removeFirst()
                val x = index % width
                val y = index / width
                if (x > 0) enqueue(index - 1)
                if (x + 1 < width) enqueue(index + 1)
                if (y > 0) enqueue(index - width)
                if (y + 1 < height) enqueue(index + width)
            }
            var minX = width; var minY = height; var maxX = -1; var maxY = -1
            for (y in 0 until height) for (x in 0 until width) {
                if (pixels[y * width + x] ushr 24 > 16) {
                    minX = minOf(minX, x); minY = minOf(minY, y)
                    maxX = maxOf(maxX, x); maxY = maxOf(maxY, y)
                }
            }
            if (maxX < minX || maxY < minY) return source
            bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
            return android.graphics.Bitmap.createBitmap(bitmap, minX, minY, maxX - minX + 1, maxY - minY + 1)
        }
        private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0xE6FFFFFF.toInt()
            strokeWidth = 1.8f * resources.displayMetrics.density
        }
        var highlighted: Boolean = false
        init { contentDescription = icon }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val radius = minOf(width, height) * 0.48f
            if (icon == "start" && startIconBitmap != null) {
                paint.color = 0xFFFFFFFF.toInt()
                canvas.drawCircle(cx, cy, radius, paint)
                val iconRadius = radius * 0.68f
                canvas.drawBitmap(startIconBitmap, null, RectF(cx - iconRadius, cy - iconRadius, cx + iconRadius, cy + iconRadius), paint)
                return
            }
            paint.color = fillColor
            canvas.drawCircle(cx, cy, radius, paint)
            if (highlighted) canvas.drawCircle(cx, cy, radius - highlightPaint.strokeWidth, highlightPaint)
            paint.color = accentColor
            val unit = radius * 0.55f
            when (icon) {
                "voice", "start" -> {
                    // Four compact rounded waveform bars, white on the existing red orb.
                    val barWidth = unit * 0.19f
                    val gap = unit * 0.17f
                    val heights = floatArrayOf(0.72f, 1.32f, 1.02f, 0.62f)
                    val totalWidth = barWidth * 4f + gap * 3f
                    val startX = cx - totalWidth / 2f
                    heights.forEachIndexed { index, height ->
                        val barHeight = unit * height
                        val left = startX + index * (barWidth + gap)
                        canvas.drawRoundRect(
                            left, cy - barHeight / 2f,
                            left + barWidth, cy + barHeight / 2f,
                            barWidth / 2f, barWidth / 2f, paint
                        )
                    }
                }
                "home" -> {
                    // Four-square launcher mark, matching AZ's menu button language.
                    val cell = unit * 0.52f
                    val gap = unit * 0.20f
                    for (row in 0..1) for (column in 0..1) {
                        val left = cx - cell - gap / 2f + column * (cell + gap)
                        val top = cy - cell - gap / 2f + row * (cell + gap)
                        canvas.drawRoundRect(left, top, left + cell, top + cell, cell * 0.12f, cell * 0.12f, paint)
                    }
                }
                "play" -> {
                    canvas.drawRoundRect(
                        cx - unit * 0.82f, cy - unit * 0.52f,
                        cx + unit * 0.35f, cy + unit * 0.52f,
                        unit * 0.12f, unit * 0.12f, paint
                    )
                    canvas.drawPath(Path().apply {
                        moveTo(cx + unit * 0.35f, cy - unit * 0.30f)
                        lineTo(cx + unit * 0.95f, cy - unit * 0.65f)
                        lineTo(cx + unit * 0.95f, cy + unit * 0.65f)
                        lineTo(cx + unit * 0.35f, cy + unit * 0.30f)
                        close()
                    }, paint)
                }
                "pause" -> {
                    canvas.drawRoundRect(cx - unit * 0.62f, cy - unit * 0.82f, cx - unit * 0.12f, cy + unit * 0.82f, unit * 0.10f, unit * 0.10f, paint)
                    canvas.drawRoundRect(cx + unit * 0.12f, cy - unit * 0.82f, cx + unit * 0.62f, cy + unit * 0.82f, unit * 0.10f, unit * 0.10f, paint)
                }
                "stop" -> canvas.drawRoundRect(cx - unit * 0.62f, cy - unit * 0.62f, cx + unit * 0.62f, cy + unit * 0.62f, unit * 0.08f, unit * 0.08f, paint)
            }
        }
    }

    private fun rounded(color: Int, radius: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
    }

    override fun close() {
        mainHandler.removeCallbacks(collapseRunnable)
        expanded = false
        removeDimLayer()
        hideTrashTarget()
        trash?.let { runCatching { wm.removeView(it) } }
        trash = null
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
        root?.let { runCatching { wm.removeView(it) } }
        root = null
        orbView = null
        controlPanel = null
        params = null
    }
}
