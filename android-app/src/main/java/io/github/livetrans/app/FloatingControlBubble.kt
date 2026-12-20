package io.github.livetrans.app

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Small draggable edge control used while LiveTrans is running.
 * It does not own audio/session state; it only forwards the user's controls.
 */
internal class FloatingControlBubble(
    context: Context,
    private val onStart: () -> Unit,
    private val onPause: () -> Unit,
    private val onStop: () -> Unit,
) : AutoCloseable {
    private val app = context.applicationContext
    private val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefs = app.getSharedPreferences(SubtitleAppearancePrefs.FILE_NAME, Context.MODE_PRIVATE)
    private val density = app.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()
    private var root: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var expanded = false
    private var paused = false

    fun show() {
        if (root != null) return
        val panel = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            background = rounded(0xEE20242C.toInt(), dp(18).toFloat())
            setPadding(dp(6), dp(5), dp(6), dp(5))
        }
        fun control(label: String, action: () -> Unit) = Button(app).apply {
            text = label
            isAllCaps = false
            textSize = 11f
            minWidth = dp(54)
            minHeight = dp(42)
            setPadding(dp(5), 0, dp(5), 0)
            background = rounded(0xFF394453.toInt(), dp(14).toFloat())
            setTextColor(0xFFFFFFFF.toInt())
            setOnClickListener { action() }
        }
        panel.addView(control("开始翻译", onStart), LinearLayout.LayoutParams(dp(76), dp(42)).apply { marginEnd = dp(4) })
        panel.addView(control("暂停", onPause), LinearLayout.LayoutParams(dp(54), dp(42)).apply { marginEnd = dp(4) })
        panel.addView(control("停止", onStop), LinearLayout.LayoutParams(dp(54), dp(42)).apply { marginEnd = dp(4) })
        panel.addView(control("隐藏") {
            prefs.edit().putBoolean(SubtitleAppearancePrefs.BUBBLE_ENABLED, false).apply()
        }, LinearLayout.LayoutParams(dp(58), dp(42)))

        val orb = TextView(app).apply {
            text = "译"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            background = rounded(0xFF5145E5.toInt(), dp(28).toFloat())
            elevation = dp(5).toFloat()
            setOnClickListener {
                expanded = !expanded
                panel.visibility = if (expanded) View.VISIBLE else View.GONE
            }
            setOnTouchListener(object : View.OnTouchListener {
                var downX = 0f
                var downY = 0f
                var startX = 0
                var startY = 0
                var moved = false
                override fun onTouch(view: View, event: MotionEvent): Boolean {
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = event.rawX
                            downY = event.rawY
                            params?.let { startX = it.x; startY = it.y }
                            moved = false
                            return false
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = event.rawX - downX
                            val dy = event.rawY - downY
                            if (kotlin.math.abs(dx) > dp(5) || kotlin.math.abs(dy) > dp(5)) moved = true
                            if (moved) {
                                params?.let {
                                    it.x = (startX - dx.toInt()).coerceAtLeast(0)
                                    it.y = (startY + dy.toInt()).coerceAtLeast(0)
                                    root?.let { v -> runCatching { wm.updateViewLayout(v, it) } }
                                }
                                return true
                            }
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            if (moved) {
                                params?.let {
                                    prefs.edit()
                                        .putInt(SubtitleAppearancePrefs.BUBBLE_POSITION_X, it.x)
                                        .putInt(SubtitleAppearancePrefs.BUBBLE_POSITION_Y, it.y)
                                        .apply()
                                }
                                return true
                            }
                        }
                    }
                    return false
                }
            })
        }
        val container = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            addView(panel, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) })
            addView(orb, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        val window = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            // Anchor to the right edge so the expanded control row opens inward,
            // instead of being pushed off-screen on narrow phones.
            gravity = Gravity.TOP or Gravity.RIGHT
            x = prefs.getInt(SubtitleAppearancePrefs.BUBBLE_POSITION_X, dp(8)).coerceAtLeast(0)
            y = prefs.getInt(
                SubtitleAppearancePrefs.BUBBLE_POSITION_Y,
                app.resources.displayMetrics.heightPixels / 2
            ).coerceAtLeast(0)
        }
        runCatching { wm.addView(container, window) }.onSuccess {
            root = container
            params = window
        }
    }

    private fun rounded(color: Int, radius: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
    }

    override fun close() {
        root?.let { runCatching { wm.removeView(it) } }
        root = null
        params = null
    }
}
