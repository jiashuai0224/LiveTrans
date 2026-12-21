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
    private var root: FrameLayout? = null
    private var controlPanel: FrameLayout? = null
    private var panelWindowParams: WindowManager.LayoutParams? = null
    private var orbView: BubbleIconView? = null
    private var trash: TextView? = null
    private var dimLayer: View? = null
    private var dimParams: WindowManager.LayoutParams? = null
    private var params: WindowManager.LayoutParams? = null
    private var expanded = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val collapseRunnable = Runnable { collapsePanel() }
    private val idleDimRunnable = Runnable {
        if (!prefs.getBoolean(SubtitleAppearancePrefs.BUBBLE_RUNNING, false)) {
            orbView?.animate()?.alpha(0.72f)?.scaleX(0.82f)?.scaleY(0.82f)?.setDuration(260L)?.start()
        }
    }
    private fun scheduleIdleDim() {
        mainHandler.removeCallbacks(idleDimRunnable)
        if (!prefs.getBoolean(SubtitleAppearancePrefs.BUBBLE_RUNNING, false)) {
            mainHandler.postDelayed(idleDimRunnable, 3_000L)
        }
    }
    private fun wakeOrb() {
        mainHandler.removeCallbacks(idleDimRunnable)
        if (!prefs.getBoolean(SubtitleAppearancePrefs.BUBBLE_RUNNING, false)) {
            orbView?.animate()?.alpha(1f)?.scaleX(1f)?.scaleY(1f)?.setDuration(140L)?.start()
        }
    }
    private fun scheduleAutoCollapse() {
        mainHandler.removeCallbacks(collapseRunnable)
        if (expanded) mainHandler.postDelayed(collapseRunnable, 5_000L)
    }
    private fun collapsePanel() {
        mainHandler.removeCallbacks(collapseRunnable)
        if (!expanded) {
            controlPanel?.visibility = View.INVISIBLE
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
                    .translationX((if (bubbleOnRight) dp(168) else -dp(20)).toFloat() - targetX)
                    .translationY(dp(66).toFloat() - targetY)
                    .setStartDelay((lastIndex - index).coerceAtLeast(0) * 22L)
                    .setDuration(210L)
                    .setInterpolator(PathInterpolator(0.4f, 0f, 1f, 1f))
                    .withEndAction {
                        if (!expanded && index == 0) {
                            menu.visibility = View.INVISIBLE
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

        prepareDimLayer()
        val panel = FrameLayout(app).apply {
            visibility = View.INVISIBLE
            clipChildren = false
            clipToPadding = false
        }
        controlPanel = panel
        panel.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP && expanded) collapsePanel()
            true
        }
        rebuildControlPanel()

        val orb = BubbleIconView(app, "voice").apply {
            contentDescription = "LiveTrans 悬浮控制"
            elevation = dp(3).toFloat()
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        wakeOrb()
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
                            dragging = true
                            showTrashTarget()
                            params?.let { layout ->
                                val screenWidth = app.resources.displayMetrics.widthPixels
                                val orbCenterX = (event.rawX - touchOffsetX).toInt()
                                    .coerceIn(dp(20), screenWidth - dp(20))
                                // Keep the orb attached to its current parent for the entire
                                // pointer stream. Reparenting it when crossing screen center sends
                                // ACTION_CANCEL on Android and makes dragging appear to stop.
                                layout.y = (dragStartY + dy.toInt()).coerceIn(
                                    dp(20), app.resources.displayMetrics.heightPixels - dp(40)
                                )
                                layout.x = if (bubbleOnRight) {
                                    (screenWidth - orbCenterX - dp(20)).coerceAtLeast(0)
                                } else {
                                    (orbCenterX - dp(20)).coerceAtLeast(0)
                                }
                                root?.let { view -> runCatching { wm.updateViewLayout(view, layout) } }
                                if (expanded) updatePanelWindowPosition()
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (dragging) {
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
                                val orbCenterX = (event.rawX - touchOffsetX).toInt()
                                    .coerceIn(dp(20), screenWidth - dp(20))
                                val newRightSide = orbCenterX >= screenWidth / 2
                                val sideChanged = newRightSide != bubbleOnRight
                                params?.let { layout ->
                                    // First preserve the orb's exact release position while
                                    // switching gravity, then animate the remaining distance.
                                    layout.gravity = Gravity.TOP or (if (newRightSide) Gravity.RIGHT else Gravity.LEFT)
                                    layout.x = if (newRightSide) {
                                        (screenWidth - orbCenterX - dp(20)).coerceAtLeast(0)
                                    } else {
                                        (orbCenterX - dp(20)).coerceAtLeast(0)
                                    }
                                    layout.y = (dragStartY + (event.rawY - downRawY).toInt())
                                        .coerceIn(dp(20), app.resources.displayMetrics.heightPixels - dp(40))
                                    bubbleOnRight = newRightSide
                                    if (sideChanged) arrangeBubbleSide(newRightSide)
                                    animateDockToEdge(layout.x)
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
                                updatePanelWindowPosition()
                                panel.visibility = View.VISIBLE
                                showDimLayer()
                                animatePanelOpen()
                                scheduleAutoCollapse()
                            }
                        }
                        scheduleIdleDim()
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        dragging = false
                        hideTrashTarget()
                        scheduleIdleDim()
                        true
                    }
                    else -> false
                }
            }
        }
        val container = FrameLayout(app).apply {
            clipChildren = false
            clipToPadding = false
            addView(orb, FrameLayout.LayoutParams(dp(40), dp(40)))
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
        runCatching { wm.addView(container, window) }.onSuccess {
            root = container
            params = window
            orbView = orb
            controlPanel = panel
            val menuWindow = WindowManager.LayoutParams(
                dp(188), dp(132), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.TOP or Gravity.LEFT }
            runCatching { wm.addView(panel, menuWindow) }.onSuccess {
                panelWindowParams = menuWindow
                updatePanelWindowPosition()
            }
            updateOrbState()
            rebuildControlPanel()
            createTrashTarget()
        }
    }


    private fun prepareDimLayer() {
        if (dimLayer != null) return
        val layer = View(app).apply {
            visibility = View.GONE
            setBackgroundColor(0x66000000)
            setOnTouchListener { _, event ->
                // Collapse on release, not on DOWN: removing/hiding a window during DOWN
                // can cancel or retarget the same gesture on some Android versions.
                if (event.actionMasked == MotionEvent.ACTION_UP && expanded) collapsePanel()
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
        }
    }

    private fun showDimLayer() {
        prepareDimLayer()
        dimLayer?.visibility = View.VISIBLE
    }

    private fun removeDimLayer() {
        // Keep this window below the bubble for its lifetime. Hiding it avoids
        // re-adding the bubble window, which could reset its screen coordinates.
        dimLayer?.visibility = View.GONE
    }

    private fun animateDockToEdge(startX: Int) {
        val layout = params ?: return
        val view = root ?: return
        val animator = android.animation.ValueAnimator.ofInt(startX, 0).apply {
            // A slower, eased dock keeps the release motion deliberate rather than snapping.
            duration = 680L
            interpolator = PathInterpolator(0.18f, 0.72f, 0.24f, 1f)
            addUpdateListener {
                layout.x = it.animatedValue as Int
                runCatching { wm.updateViewLayout(view, layout) }
                if (expanded) updatePanelWindowPosition()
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
        val buttonSize = dp(36)
        // Both controls share one radius around the orb center, forming a balanced fan.
        val centerX = if (bubbleOnRight) dp(168) else dp(20)
        val centerY = dp(66)
        val radius = dp(54)
        val angles = when (actions.size) {
            1 -> listOf(180.0)
            2 -> listOf(140.0, 220.0)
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
        bubbleOnRight = rightSide
        params?.let { layout ->
            layout.gravity = Gravity.TOP or (if (rightSide) Gravity.RIGHT else Gravity.LEFT)
            root?.let { view -> runCatching { wm.updateViewLayout(view, layout) } }
        }
        rebuildControlPanel()
        updatePanelWindowPosition()
        if (expanded) animatePanelOpen()
    }

    /** Position the independent menu window beside the 40dp orb window. */
    private fun updatePanelWindowPosition() {
        val orbLayout = params ?: return
        val menuLayout = panelWindowParams ?: return
        val screenWidth = app.resources.displayMetrics.widthPixels
        val screenHeight = app.resources.displayMetrics.heightPixels
        val orbLeft = if (bubbleOnRight) screenWidth - orbLayout.x - dp(40) else orbLayout.x
        menuLayout.x = (orbLeft + if (bubbleOnRight) -dp(148) else 0)
            .coerceIn(0, (screenWidth - dp(188)).coerceAtLeast(0))
        menuLayout.y = (orbLayout.y - dp(46)).coerceIn(0, (screenHeight - dp(132)).coerceAtLeast(0))
        controlPanel?.let { view -> runCatching { wm.updateViewLayout(view, menuLayout) } }
    }

    private fun animatePanelOpen() {
        val panel = controlPanel ?: return
        val centerX = (if (bubbleOnRight) dp(168) else dp(20)).toFloat()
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
        scheduleIdleDim()
    }

    private fun createTrashTarget() {
        if (trash != null) return
        val target = TextView(app).apply {
            text = "×"
            textSize = 30f
            gravity = Gravity.CENTER
            setTextColor(0xFF111111.toInt())
            background = GradientDrawable().apply {
                setColor(0xFF9A9A9A.toInt())
                cornerRadius = dp(32).toFloat()
                setStroke(dp(2), 0xFFFFFFFF.toInt())
            }
            visibility = View.GONE
        }
        val p = WindowManager.LayoutParams(
            dp(56), dp(56), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = (app.resources.displayMetrics.heightPixels * 3 / 4 - dp(28)).coerceAtLeast(dp(8)) }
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
                // Keep the supplied start-symbol silhouette, but render it in the
                // exact accent color used by the other radial-menu controls.
                paint.colorFilter = android.graphics.PorterDuffColorFilter(
                    accentColor, android.graphics.PorterDuff.Mode.SRC_IN
                )
                canvas.drawBitmap(startIconBitmap, null, RectF(cx - iconRadius, cy - iconRadius, cx + iconRadius, cy + iconRadius), paint)
                paint.colorFilter = null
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
                    // Rounded triangular play mark, using the same filled,
                    // compact visual weight and accent color as the pause bars.
                    canvas.drawPath(Path().apply {
                        moveTo(cx + unit * 0.88f, cy)
                        cubicTo(
                            cx + unit * 0.88f, cy + unit * 0.16f,
                            cx + unit * 0.76f, cy + unit * 0.25f,
                            cx + unit * 0.60f, cy + unit * 0.34f
                        )
                        lineTo(cx - unit * 0.48f, cy + unit * 0.86f)
                        cubicTo(
                            cx - unit * 0.72f, cy + unit * 0.98f,
                            cx - unit * 0.86f, cy + unit * 0.84f,
                            cx - unit * 0.86f, cy + unit * 0.58f
                        )
                        lineTo(cx - unit * 0.86f, cy - unit * 0.58f)
                        cubicTo(
                            cx - unit * 0.86f, cy - unit * 0.84f,
                            cx - unit * 0.72f, cy - unit * 0.98f,
                            cx - unit * 0.48f, cy - unit * 0.86f
                        )
                        lineTo(cx + unit * 0.60f, cy - unit * 0.34f)
                        cubicTo(
                            cx + unit * 0.76f, cy - unit * 0.25f,
                            cx + unit * 0.88f, cy - unit * 0.16f,
                            cx + unit * 0.88f, cy
                        )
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
        mainHandler.removeCallbacks(idleDimRunnable)
        expanded = false
        removeDimLayer()
        dimLayer?.let { runCatching { wm.removeView(it) } }
        dimLayer = null
        dimParams = null
        hideTrashTarget()
        trash?.let { runCatching { wm.removeView(it) } }
        trash = null
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
        controlPanel?.let { runCatching { wm.removeView(it) } }
        panelWindowParams = null
        root?.let { runCatching { wm.removeView(it) } }
        root = null
        orbView = null
        controlPanel = null
        params = null
    }
}
