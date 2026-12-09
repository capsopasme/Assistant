package io.github.capsopasme.assistant.caption

import android.annotation.SuppressLint
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import io.github.capsopasme.assistant.util.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * The caption bar: a small overlay window (not focusable, touchable only where the bar is), the
 * translation large and the original smaller above it. Drag it up or down (the place is kept);
 * a long press turns the captions off. Gone while there is nothing to show.
 *
 * Main thread only, except [withHidden].
 */
object CaptionOverlay {
    private val main = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var bar: LinearLayout? = null
    private var originalView: TextView? = null
    private var translationView: TextView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var screenH = 0
    private var screenW = 0
    private var margin = 0
    private var app: Context? = null
    @Volatile private var hiddenForCapture = false
    private var hasContent = false

    val shown get() = bar != null

    /** the screen turned: the bar's width and height follow at once, not only with the next line */
    private val rotation = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            main.post { fitToScreen() }
        }

        @Deprecated("Deprecated in Java")
        override fun onLowMemory() = Unit
    }

    /** false if the bar can't be shown (overlay not allowed right now): captions are no use then */
    fun show(context: Context, onLongPress: () -> Unit): Boolean {
        if (bar != null) return true
        val ctx = context.applicationContext
        val w = ctx.getSystemService(WindowManager::class.java) ?: return false
        val dm = ctx.resources.displayMetrics
        fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, dm)
        val prefs = Prefs.get(ctx)
        val size = prefs.captionTextSp.toFloat()

        val original = TextView(ctx).apply {
            setTextColor(0xFFD0D0D0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size * 0.8f)
            gravity = Gravity.CENTER
            maxLines = 2
            setShadowLayer(dp(1.5f), 0f, 0f, 0xFF000000.toInt())
        }
        val translation = TextView(ctx).apply {
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 3
            setShadowLayer(dp(1.5f), 0f, 0f, 0xFF000000.toInt())
        }
        val v = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = dp(10f)
                setColor(0xA6000000.toInt())
            }
            val ph = dp(12f).toInt()
            val pv = dp(6f).toInt()
            setPadding(ph, pv, ph, pv)
            addView(original, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(translation, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            visibility = View.GONE
        }
        margin = dp(24f).toInt()
        screenW = w.currentWindowMetrics.bounds.width()
        val maxWidth = (screenW - margin).coerceAtLeast(margin)
        original.maxWidth = maxWidth
        translation.maxWidth = maxWidth

        screenH = currentHeight(w)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (prefs.captionY.coerceIn(0.03f, 0.92f) * screenH).toInt()
            title = "Captions"
        }
        dragAndLongPress(ctx, v, params, w, onLongPress)
        if (runCatching { w.addView(v, params) }.isFailure) return false
        wm = w
        bar = v
        lp = params
        originalView = original
        translationView = translation
        app = ctx
        ctx.registerComponentCallbacks(rotation)
        return true
    }

    /**
     * After a turn of the screen: the lines as wide as the screen is now (a bar sized for portrait
     * would cover half a landscape video, one sized for landscape would run off a portrait screen),
     * at the same relative height, never off the screen.
     */
    private fun fitToScreen() {
        val v = bar ?: return
        val w = wm ?: return
        val params = lp ?: return
        val b = w.currentWindowMetrics.bounds
        if (b.width() != screenW) {
            screenW = b.width()
            val maxWidth = (screenW - margin).coerceAtLeast(margin)
            originalView?.maxWidth = maxWidth
            translationView?.maxWidth = maxWidth
        }
        if (b.height() != screenH && screenH > 0) params.y = (params.y.toFloat() / screenH * b.height()).toInt()
        screenH = b.height()
        params.y = params.y.coerceIn(0, (screenH - v.height).coerceAtLeast(0))
        runCatching { w.updateViewLayout(v, params) }
    }

    private fun currentHeight(w: WindowManager): Int = w.currentWindowMetrics.bounds.height()

    @SuppressLint("ClickableViewAccessibility")
    private fun dragAndLongPress(ctx: Context, v: View, params: WindowManager.LayoutParams, w: WindowManager, onLongPress: () -> Unit) {
        val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        var downY = 0f
        var startY = 0
        var dragging = false
        var longPressed = false
        val longPress = Runnable {
            longPressed = true
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onLongPress()
        }
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = e.rawY
                    startY = params.y
                    dragging = false
                    longPressed = false
                    main.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong() + 200)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = e.rawY - downY
                    if (!dragging && abs(dy) > slop && !longPressed) {
                        dragging = true
                        main.removeCallbacks(longPress)
                    }
                    if (dragging && bar != null) {
                        val h = currentHeight(w).also { screenH = it }
                        params.y = (startY + dy).toInt().coerceIn(0, (h - v.height).coerceAtLeast(0))
                        runCatching { w.updateViewLayout(v, params) }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(longPress)
                    if (dragging && screenH > 0) Prefs.get(ctx).captionY = params.y.toFloat() / screenH
                }
            }
            true
        }
    }

    /**
     * Shows a caption: [translation] large, [original] small above it (either may be empty); both
     * empty hides the bar. Long text keeps its end, which is what was said last.
     */
    fun render(original: String, translation: String) {
        val v = bar ?: return
        val o = tail(original)
        val t = tail(translation)
        originalView?.apply {
            text = o
            visibility = if (o.isEmpty()) View.GONE else View.VISIBLE
        }
        translationView?.apply {
            text = t
            visibility = if (t.isEmpty()) View.GONE else View.VISIBLE
        }
        hasContent = o.isNotEmpty() || t.isNotEmpty()
        // the screen turned (a video went full screen) and the callback has not come yet
        wm?.currentWindowMetrics?.bounds?.let { b -> if (b.width() != screenW || b.height() != screenH) fitToScreen() }
        v.visibility = if (hasContent && !hiddenForCapture) View.VISIBLE else View.GONE
    }

    private fun tail(s: String): String {
        val t = s.trim()
        if (t.length <= MAX_CHARS) return t
        val cut = t.substring(t.length - MAX_CHARS)
        // start at a word for Latin text
        val sp = cut.indexOf(' ')
        return "…" + if (sp in 1..20) cut.substring(sp + 1) else cut
    }

    fun hide() {
        val v = bar ?: return
        main.removeCallbacksAndMessages(null)  // a pending long press, a pending fit
        runCatching { app?.unregisterComponentCallbacks(rotation) }
        app = null
        runCatching { wm?.removeView(v) }
        bar = null
        wm = null
        lp = null
        originalView = null
        translationView = null
        hasContent = false
    }

    /**
     * Runs [block] (a screenshot for OCR / screen reading / the masked screenshot) with the bar
     * off the screen, so captions never end up in what is read or saved.
     */
    suspend fun <T> withHidden(block: suspend () -> T): T {
        val wasShown = withContext(Dispatchers.Main.immediate) {
            val v = bar
            if (v == null || v.visibility != View.VISIBLE) {
                false
            } else {
                hiddenForCapture = true
                v.visibility = View.GONE
                true
            }
        }
        if (!wasShown) return block()
        return try {
            delay(HIDE_SETTLE_MS) // a frame without the bar must reach the screen first
            block()
        } finally {
            withContext(Dispatchers.Main.immediate + NonCancellable) {
                hiddenForCapture = false
                bar?.visibility = if (hasContent) View.VISIBLE else View.GONE
            }
        }
    }

    private const val MAX_CHARS = 90
    private const val HIDE_SETTLE_MS = 80L
}
