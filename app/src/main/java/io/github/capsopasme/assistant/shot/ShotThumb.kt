package io.github.capsopasme.assistant.shot

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * The masked screenshot's thumbnail in the bottom-left corner, like the system's: a small overlay
 * window that never takes focus and never blocks the app (touches outside it go through). Tap:
 * the editor. Swipe it left: gone. It leaves by itself after a few seconds; with it goes the
 * screenshot kept in memory for edits.
 */
object ShotThumb {
    private const val SHOW_MS = 5_000L
    private val main = Handler(Looper.getMainLooper())
    private var view: View? = null
    private var shot: MaskedShot.Shot? = null
    private var thumb: Bitmap? = null
    private val autoHide = Runnable { dismiss(animate = true) }

    val showing: Boolean get() = view != null

    @SuppressLint("ClickableViewAccessibility")
    fun show(context: Context, s: MaskedShot.Shot) {
        dismiss(animate = false)
        val ctx = context.applicationContext
        val wm = ctx.getSystemService(WindowManager::class.java) ?: return
        val dm = ctx.resources.displayMetrics
        val dp = dm.density
        val w = (minOf(dm.widthPixels, dm.heightPixels) * 0.26f).toInt()
        val h = (w.toLong() * s.bmp.height / s.bmp.width).toInt()
        val small = runCatching { Bitmap.createScaledBitmap(s.bmp, w, h, true) }.getOrNull() ?: run {
            MaskedShot.toast(ctx, if (s.items.isEmpty()) "已截图" else "已截图，打码 ${s.items.size} 处")
            MaskedShot.release(s)
            return
        }
        thumb = small

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((4 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt(), (6 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 14 * dp
                setColor(0xF2202124.toInt())
                setStroke((1 * dp).toInt(), 0x33FFFFFF)
            }
            elevation = 8 * dp
        }
        val image = ImageView(ctx).apply {
            setImageBitmap(small)
            scaleType = ImageView.ScaleType.FIT_XY
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, 10 * dp)
            }
        }
        card.addView(image, LinearLayout.LayoutParams(w, h))
        val n = s.items.size
        card.addView(TextView(ctx).apply {
            text = if (n == 0) "未发现敏感信息 · 点按编辑" else "已打码 $n 处 · 点按编辑"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(0, (5 * dp).toInt(), 0, 0)
        }, LinearLayout.LayoutParams(w, LinearLayout.LayoutParams.WRAP_CONTENT))

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            x = (16 * dp).toInt()
            y = (110 * dp).toInt()
            title = "MaskedShotThumb"
        }

        // tap → editor; drag left → away (follows the finger); anything else snaps back
        val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        var downX = 0f
        var dragging = false
        card.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; dragging = false; main.removeCallbacks(autoHide) }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    if (!dragging && abs(dx) > slop) dragging = true
                    if (dragging) { v.translationX = minOf(0f, dx); v.alpha = 1f - minOf(0.8f, abs(v.translationX) / v.width) }
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) {
                        MaskedShot.edit(ctx)
                        dismiss(animate = false)
                    } else if (v.translationX < -v.width / 3f) {
                        dismiss(animate = true)
                    } else {
                        v.animate().translationX(0f).alpha(1f).setDuration(150).start()
                        main.postDelayed(autoHide, SHOW_MS)
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.animate().translationX(0f).alpha(1f).setDuration(150).start()
                    main.postDelayed(autoHide, SHOW_MS)
                }
            }
            true
        }

        if (runCatching { wm.addView(card, lp) }.isFailure) {
            small.recycle()
            thumb = null
            MaskedShot.toast(ctx, if (n == 0) "已截图" else "已截图，打码 $n 处")
            MaskedShot.release(s)
            return
        }
        view = card
        shot = s
        card.translationX = -w.toFloat()
        card.animate().translationX(0f).setDuration(220).setInterpolator(DecelerateInterpolator(1.6f)).start()
        main.postDelayed(autoHide, SHOW_MS)
    }

    fun dismiss(animate: Boolean) {
        main.removeCallbacks(autoHide)
        val v = view ?: return
        val s = shot
        // this thumbnail's own bitmap: by the end of the exit animation a new screenshot may already
        // show its thumbnail in [thumb], which must not be recycled under it
        val bmp = thumb
        view = null
        shot = null
        thumb = null
        val wm = v.context.getSystemService(WindowManager::class.java)
        val done = Runnable {
            runCatching { wm?.removeViewImmediate(v) }
            bmp?.recycle()
        }
        if (animate && v.isAttachedToWindow) {
            v.animate().translationX(-v.width * 1.2f).alpha(0f).setDuration(180)
                .withEndAction(done).start()
        } else done.run()
        // the screenshot kept for edits goes with the thumbnail (unless the editor took it)
        s?.let { MaskedShot.release(it) }
    }
}
