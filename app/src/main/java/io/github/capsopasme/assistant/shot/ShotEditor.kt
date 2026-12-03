package io.github.capsopasme.assistant.shot

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import io.github.capsopasme.assistant.ocr.Box
import io.github.capsopasme.assistant.panel.PanelHost
import io.github.capsopasme.assistant.util.AppScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The masked screenshot, editable, in the assistant's window: tap a mask to take it off (the
 * original pixels come back, outlined dashed) or put it on again; drag over anything else to
 * cover it. 删除 · 分享 · 完成 at the bottom. Leaving any other way (back, home) keeps the edits.
 */
class ShotEditor(
    private val context: Context,
    private val root: ViewGroup,
    val shot: MaskedShot.Shot,
    private val host: PanelHost,
) {
    private val view = EditView(context)
    private val bar: LinearLayout
    private var closed = false

    init {
        val dp = context.resources.displayMetrics.density
        root.addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        fun button(label: String, primary: Boolean, action: () -> Unit) = TextView(context).apply {
            text = label
            textSize = 15f
            setTextColor(if (primary) Color.BLACK else Color.WHITE)
            gravity = Gravity.CENTER
            setPadding((22 * dp).toInt(), (10 * dp).toInt(), (22 * dp).toInt(), (10 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 22 * dp
                setColor(if (primary) 0xFFFFFFFF.toInt() else 0x33FFFFFF)
            }
            setOnClickListener { action() }
        }.also { b ->
            bar.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = (8 * dp).toInt(); marginEnd = (8 * dp).toInt()
            })
        }
        button("删除", false) { delete() }
        button("分享", false) { share() }
        button("完成", true) { done() }
        root.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            (bar.layoutParams as FrameLayout.LayoutParams).bottomMargin = bars.bottom + (16 * dp).toInt()
            bar.requestLayout()
            view.setArea(bars.top + (16 * dp).toInt(), bars.bottom + (80 * dp).toInt())
            insets
        }
        root.requestApplyInsets()
        active = this
    }

    private fun done() {
        if (closed) return
        host.close() // dispose() saves the edits
    }

    private fun delete() {
        if (closed) return
        val uri = shot.uri
        shot.deleted = true
        val app = context.applicationContext
        AppScope.launch {
            val ok = uri != null && withContext(Dispatchers.IO) { ShotStore.delete(app, uri) }
            Toast.makeText(app, if (ok) "已删除这张截图" else "删除失败", Toast.LENGTH_SHORT).show()
        }
        host.close()
    }

    private var sharing = false

    private fun share() {
        if (closed || sharing) return
        val app = context.applicationContext
        val uri = shot.uri ?: return
        // the edits are written from a copy: the editor stays open (and paints on shot.bmp) while
        // the file is written, and leaving it releases shot.bmp
        val snap = if (shot.dirty) runCatching { shot.bmp.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() else null
        if (shot.dirty && snap == null) {
            Toast.makeText(app, "内存不足，没有分享", Toast.LENGTH_SHORT).show()
            return
        }
        sharing = true
        if (snap != null) shot.dirty = false
        AppScope.launch {
            if (snap != null) {
                val ok = withContext(Dispatchers.IO) {
                    try { ShotStore.write(app, uri, snap) } finally { snap.recycle() }
                }
                if (!ok) {
                    // the file still holds the earlier version: sharing it would leave the new blocks out
                    shot.dirty = true
                    sharing = false
                    Toast.makeText(app, "保存修改失败，没有分享", Toast.LENGTH_SHORT).show()
                    return@launch
                }
            }
            val send = Intent(Intent.ACTION_SEND).setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = ClipData.newRawUri("截图", uri)
            // from the session's own context while its window is up (like opening an app from
            // the panel): HyperOS holds back activity starts from the background
            if (!closed) runCatching {
                context.startActivity(Intent.createChooser(send, "分享截图").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }.onFailure { Toast.makeText(app, "无法打开分享", Toast.LENGTH_SHORT).show() }
            host.close()
        }
    }

    /** Leaving: write the edits (if any), then let the screenshot go. */
    fun dispose() {
        if (closed) return
        closed = true
        if (active === this) active = null
        root.setOnApplyWindowInsetsListener(null)
        (view.parent as? ViewGroup)?.removeView(view)
        (bar.parent as? ViewGroup)?.removeView(bar)
        val app = context.applicationContext
        val s = shot
        AppScope.launch {
            if (s.dirty && !s.deleted) {
                val uri = s.uri
                val ok = uri != null && withContext(Dispatchers.IO) { ShotStore.write(app, uri, s.bmp) }
                Toast.makeText(app, if (ok) "已保存修改" else "保存修改失败", Toast.LENGTH_SHORT).show()
            }
            s.editing = false
            MaskedShot.release(s)
        }
    }

    /** the picture, fitted between the status bar and the buttons, with the masks on top */
    @SuppressLint("ViewConstructor")
    private inner class EditView(ctx: Context) : View(ctx) {
        private val dp = ctx.resources.displayMetrics.density
        private var areaTop = (40 * dp).toInt()
        private var areaBottom = (120 * dp).toInt()
        private val dst = RectF()
        private val src = Rect()
        private var scale = 1f
        private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val offOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 2 * dp; color = 0xFFFFC107.toInt()
            pathEffect = DashPathEffect(floatArrayOf(6 * dp, 4 * dp), 0f)
        }
        private val onOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 1 * dp; color = 0x66FFFFFF
        }
        private val dragPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL; color = 0x55FFC107
        }
        private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCCFFFFFF.toInt(); textSize = 13 * dp; textAlign = Paint.Align.CENTER
        }
        private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var dragging = false
        private var drag: RectF? = null

        init {
            setBackgroundColor(0xF0101010.toInt())
        }

        fun setArea(top: Int, bottom: Int) {
            areaTop = top
            areaBottom = bottom
            layoutPicture()
            invalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = layoutPicture()

        private fun layoutPicture() {
            val bw = shot.bmp.width
            val bh = shot.bmp.height
            if (width == 0 || bw == 0) return
            val availW = width - 32 * dp
            val availH = (height - areaTop - areaBottom).toFloat()
            scale = min(availW / bw, availH / bh)
            val w = bw * scale
            val h = bh * scale
            val l = (width - w) / 2
            val t = areaTop + (availH - h) / 2
            dst.set(l, t, l + w, t + h)
            src.set(0, 0, bw, bh)
        }

        private fun toScreen(b: Box) = RectF(dst.left + b.l * scale, dst.top + b.t * scale, dst.left + b.r * scale, dst.top + b.b * scale)

        override fun onDraw(c: Canvas) {
            if (shot.bmp.isRecycled) return
            c.drawBitmap(shot.bmp, src, dst, bitmapPaint)
            for (i in shot.items) c.drawRoundRect(toScreen(i.box), 4 * dp, 4 * dp, if (i.on) onOutline else offOutline)
            drag?.let { c.drawRect(it, dragPaint) }
            val on = shot.items.count { it.on }
            val hint = if (shot.items.isEmpty()) "没有发现需要打码的内容 · 拖动框选来打码"
            else "已打码 $on 处 · 点色块取消 · 拖动框选补打"
            c.drawText(hint, width / 2f, dst.bottom + 22 * dp, hintPaint)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; dragging = false; drag = null }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging && (abs(e.x - downX) > slop || abs(e.y - downY) > slop)) dragging = true
                    if (dragging) {
                        drag = RectF(min(downX, e.x), min(downY, e.y), max(downX, e.x), max(downY, e.y)).apply { intersect(dst) }
                        invalidate()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) addMask(drag) else tap(e.x, e.y)
                    drag = null
                    invalidate()
                }
                MotionEvent.ACTION_CANCEL -> { drag = null; invalidate() }
            }
            return true
        }

        /** a tap on a mask switches it (off: the original pixels back; on: covered again) */
        private fun tap(x: Float, y: Float) {
            if (!dst.contains(x, y)) return
            val bx = ((x - dst.left) / scale).toInt()
            val by = ((y - dst.top) / scale).toInt()
            val pad = (8 / scale).toInt()
            val item = shot.items.lastOrNull { bx >= it.box.l - pad && bx <= it.box.r + pad && by >= it.box.t - pad && by <= it.box.b + pad } ?: return
            if (item.on) MaskedShot.unpaint(shot.bmp, item, shot.items) else MaskedShot.paint(shot.bmp, item)
            item.on = !item.on
            shot.dirty = true
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }

        /** a dragged rectangle (screen) becomes a new mask (screenshot pixels) */
        private fun addMask(r: RectF?) {
            if (r == null || r.width() < 6 * dp || r.height() < 6 * dp) return
            val b = Pii.clamp(
                Box(((r.left - dst.left) / scale).toInt(), ((r.top - dst.top) / scale).toInt(),
                    ((r.right - dst.left) / scale).toInt() + 1, ((r.bottom - dst.top) / scale).toInt() + 1),
                shot.bmp.width, shot.bmp.height,
            )
            if (b.w < 4 || b.h < 4) return
            val item = MaskedShot.manualItem(shot.bmp, b)
            MaskedShot.paint(shot.bmp, item)
            shot.items += item
            shot.dirty = true
            performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        }
    }

    companion object {
        @Volatile var active: ShotEditor? = null
            private set
    }
}
