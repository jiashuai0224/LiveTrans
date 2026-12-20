package io.github.livetrans.app

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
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
    private var controlPanel: LinearLayout? = null
    private var orbView: BubbleIconView? = null
    private var trash: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var expanded = false
    private var dragging = false
    private var dragStartX = 0
    private var dragStartY = 0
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

        val panel = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            background = rounded(0xEFFFFFFF.toInt(), dp(22).toFloat())
            setPadding(dp(3), dp(3), dp(3), dp(3))
            elevation = dp(2).toFloat()
        }
        controlPanel = panel
        rebuildControlPanel()

        val orb = BubbleIconView(app, "home", dp(42)).apply {
            contentDescription = "LiveTrans 悬浮控制"
            elevation = dp(3).toFloat()
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = event.rawX; downRawY = event.rawY
                        params?.let { dragStartX = it.x; dragStartY = it.y }
                        dragging = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downRawX
                        val dy = event.rawY - downRawY
                        if (kotlin.math.abs(dx) > dp(5) || kotlin.math.abs(dy) > dp(5)) {
                            dragging = true
                            showTrashTarget()
                            params?.let {
                                it.x = (dragStartX - dx.toInt()).coerceAtLeast(0)
                                it.y = (dragStartY + dy.toInt()).coerceAtLeast(0)
                                root?.let { v -> runCatching { wm.updateViewLayout(v, it) } }
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (dragging) {
                            val metrics = app.resources.displayMetrics
                            val nearTrash = event.rawX in (metrics.widthPixels * 0.35f)..(metrics.widthPixels * 0.65f) &&
                                event.rawY > metrics.heightPixels * 0.72f
                            hideTrashTarget()
                            if (nearTrash) {
                                prefs.edit().putBoolean(SubtitleAppearancePrefs.BUBBLE_ENABLED, false).apply()
                                onStop()
                                onExit()
                                close()
                            } else {
                                params?.let {
                                    prefs.edit()
                                        .putInt(SubtitleAppearancePrefs.BUBBLE_POSITION_X, it.x)
                                        .putInt(SubtitleAppearancePrefs.BUBBLE_POSITION_Y, it.y)
                                        .apply()
                                }
                            }
                        } else {
                            expanded = !expanded
                            panel.visibility = if (expanded) View.VISIBLE else View.GONE
                        }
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
            addView(panel, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) })
            addView(orb, LinearLayout.LayoutParams(dp(42), dp(42)))
        }
        val window = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.RIGHT
            x = prefs.getInt(SubtitleAppearancePrefs.BUBBLE_POSITION_X, dp(8)).coerceAtLeast(0)
            y = prefs.getInt(SubtitleAppearancePrefs.BUBBLE_POSITION_Y, app.resources.displayMetrics.heightPixels / 2).coerceAtLeast(0)
        }
        runCatching { wm.addView(container, window) }.onSuccess {
            root = container
            params = window
            orbView = orb
            controlPanel = panel
            updateOrbState()
            rebuildControlPanel()
        }
    }

    private fun rebuildControlPanel() {
        val panel = controlPanel ?: return
        panel.removeAllViews()
        val running = prefs.getBoolean(SubtitleAppearancePrefs.BUBBLE_RUNNING, false)
        val paused = prefs.getBoolean(SubtitleAppearancePrefs.BUBBLE_PAUSED, false)
        fun addAction(icon: String, label: String, action: () -> Unit) {
            panel.addView(BubbleIconView(app, icon, dp(38)).apply {
                contentDescription = label
                setOnClickListener { action() }
            }, LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                topMargin = dp(2)
                bottomMargin = dp(2)
            })
        }
        if (!running) {
            addAction("home", "主页", onHome)
            addAction("play", "开始翻译", onStart)
        } else {
            addAction("play", if (paused) "继续翻译" else "开始翻译", {
                if (paused) onPause()
            })
            addAction("pause", "暂停翻译", {
                if (!paused) onPause()
            })
            addAction("stop", "停止翻译", onStop)
        }
    }

    private fun updateOrbState() {
        val running = prefs.getBoolean(SubtitleAppearancePrefs.BUBBLE_RUNNING, false)
        val paused = prefs.getBoolean(SubtitleAppearancePrefs.BUBBLE_PAUSED, false)
        orbView?.apply {
            icon = if (!running) "home" else if (paused) "play" else "pause"
            accentColor = if (running) 0xFFFFFFFF.toInt() else 0xFFEF5146.toInt()
            fillColor = if (running) 0xFFEF5146.toInt() else 0xFFFFFFFF.toInt()
            contentDescription = if (!running) "LiveTrans 主页" else if (paused) "翻译已暂停" else "翻译运行中"
            invalidate()
        }
    }

    private fun showTrashTarget() {
        if (trash != null) return
        val target = TextView(app).apply {
            text = "×"
            textSize = 32f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            background = rounded(0x887E2424.toInt(), dp(48).toFloat())
        }
        val p = WindowManager.LayoutParams(
            dp(76), dp(76), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = dp(132) }
        runCatching { wm.addView(target, p) }.onSuccess { trash = target }
    }

    private fun hideTrashTarget() {
        trash?.let { runCatching { wm.removeView(it) } }
        trash = null
    }

    private class BubbleIconView(
        context: Context,
        var icon: String,
        sizePx: Int
    ) : View(context) {
        var fillColor: Int = 0xFFFFFFFF.toInt()
        var accentColor: Int = 0xFFEF5146.toInt()
        private val density = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        init { contentDescription = icon }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val radius = minOf(width, height) * 0.48f
            paint.color = fillColor
            canvas.drawCircle(cx, cy, radius, paint)
            paint.color = accentColor
            val unit = radius * 0.52f
            when (icon) {
                "home" -> {
                    val path = Path().apply {
                        moveTo(cx - unit, cy - unit * 0.05f)
                        lineTo(cx, cy - unit * 0.88f)
                        lineTo(cx + unit, cy - unit * 0.05f)
                        lineTo(cx + unit * 0.78f, cy - unit * 0.05f)
                        lineTo(cx + unit * 0.78f, cy + unit * 0.82f)
                        lineTo(cx - unit * 0.78f, cy + unit * 0.82f)
                        lineTo(cx - unit * 0.78f, cy - unit * 0.05f)
                        close()
                    }
                    canvas.drawPath(path, paint)
                    paint.color = fillColor
                    canvas.drawRect(cx - unit * 0.2f, cy + unit * 0.25f, cx + unit * 0.2f, cy + unit * 0.82f, paint)
                }
                "play" -> canvas.drawPath(Path().apply {
                    moveTo(cx - unit * 0.55f, cy - unit * 0.9f)
                    lineTo(cx + unit * 0.85f, cy)
                    lineTo(cx - unit * 0.55f, cy + unit * 0.9f)
                    close()
                }, paint)
                "pause" -> {
                    canvas.drawRoundRect(cx - unit * 0.72f, cy - unit * 0.85f, cx - unit * 0.12f, cy + unit * 0.85f, unit * 0.12f, unit * 0.12f, paint)
                    canvas.drawRoundRect(cx + unit * 0.12f, cy - unit * 0.85f, cx + unit * 0.72f, cy + unit * 0.85f, unit * 0.12f, unit * 0.12f, paint)
                }
                "stop" -> canvas.drawRoundRect(cx - unit * 0.68f, cy - unit * 0.68f, cx + unit * 0.68f, cy + unit * 0.68f, unit * 0.12f, unit * 0.12f, paint)
            }
        }
    }

    private fun rounded(color: Int, radius: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
    }

    override fun close() {
        hideTrashTarget()
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
        root?.let { runCatching { wm.removeView(it) } }
        root = null
        orbView = null
        controlPanel = null
        params = null
    }
}
