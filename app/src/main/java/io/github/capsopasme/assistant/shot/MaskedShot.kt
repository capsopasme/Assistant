package io.github.capsopasme.assistant.shot

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import io.github.capsopasme.assistant.ocr.Box
import io.github.capsopasme.assistant.ocr.OcrController
import io.github.capsopasme.assistant.ocr.OcrEngine
import io.github.capsopasme.assistant.ocr.OcrLauncher
import io.github.capsopasme.assistant.ocr.ScreenCapture
import io.github.capsopasme.assistant.screen.ScreenContent
import io.github.capsopasme.assistant.system.RootShell
import io.github.capsopasme.assistant.util.Prefs
import io.github.capsopasme.assistant.vis.AssistSession
import io.github.capsopasme.assistant.vis.AssistVoiceService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * Sent by statusbar_dt2s on a three-finger swipe up, through `cmd activity broadcast` as root.
 * Protected by a signature permission: root is exempt, no other app can send it.
 */
class ShotTriggerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == MaskedShot.ACTION) MaskedShot.trigger(context.applicationContext)
    }
}

/**
 * A screenshot with what's sensitive masked: root screencap (before any window of ours exists),
 * then the native core in the OCR process plans the masks (QR codes / barcodes first, then text
 * with each character's position, the rules, and a re-read of every masked line so nothing stays
 * readable — see cpp/core/masker.h), and the covered picture is saved: the unmasked screenshot is
 * never written anywhere, and when the analysis fails nothing is saved. A thumbnail offers the
 * editor (toggle a mask, add one, share, delete); the pixels under each mask are kept in memory
 * until then, so a wrong mask can be taken back, and are dropped with the thumbnail.
 */
object MaskedShot {
    private const val TAG = "MaskedShot"
    const val ACTION = "io.github.capsopasme.assistant.action.MASKED_SHOT"
    const val MODE_SHOT = "shot"

    /**
     * One mask: where, why, whether it is applied, the original pixels under it, and how it is drawn
     * ([fill] / [fill2] as colour longs in the screenshot's own colour space; fill2: gradient end).
     */
    class Item(
        val box: Box, val kind: Pii.Kind, var on: Boolean, val original: Bitmap,
        val fill: Long, val fill2: Long?, val radius: Float,
    )

    /** the screenshot being shown / edited: [bmp] always shows the masks that are on */
    class Shot(val bmp: Bitmap, val items: MutableList<Item>, var uri: Uri?, val tookMs: Long) {
        var dirty = false
        var deleted = false
        @Volatile var editing = false
        fun release() {
            for (i in items) if (!i.original.isRecycled) i.original.recycle()
            items.clear()
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var busy = false
    @Volatile var current: Shot? = null
        private set

    fun trigger(context: Context) {
        val ctx = context.applicationContext
        val prefs = Prefs.get(ctx)
        if (!prefs.gestureShot || busy) return
        if (ctx.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true) return // never on the lock screen
        if (OcrController.active != null || current?.editing == true) return
        busy = true
        scope.launch {
            try {
                take(ctx, prefs)
            } catch (e: ScreenCapture.Failed) {
                toast(ctx, e.message ?: "截屏失败")
            } catch (e: Exception) {
                Log.w(TAG, "masked screenshot failed", e)
                toast(ctx, "截屏失败：${e.message ?: e.javaClass.simpleName}")
            } finally {
                busy = false
            }
        }
    }

    private suspend fun take(ctx: Context, prefs: Prefs) {
        val t0 = SystemClock.elapsedRealtime()
        OcrEngine.preload(ctx)
        // the previous screenshot's thumbnail must not end up in this one
        if (ShotThumb.showing) {
            ShotThumb.dismiss(animate = false)
            kotlinx.coroutines.delay(THUMB_GONE_MS)
        }
        // the assistant panel is open: take the screen under it, not the panel
        val shot = AssistSession.active?.takeIf { it.showsPanel }?.captureScreen() ?: ScreenCapture.capture()
        if (ScreenContent.looksSecure(shot)) {
            shot.recycle()
            OcrEngine.scheduleRelease(ctx)
            toast(ctx, "这个页面禁止截屏（例如密码、支付页面）")
            return
        }
        var kept = false
        try {
            kept = process(ctx, prefs, shot, t0)
        } finally {
            if (!kept && !shot.isRecycled) shot.recycle()
        }
    }

    /** finds, masks, saves and shows [shot]; true: [shot] now belongs to [current] */
    private suspend fun process(ctx: Context, prefs: Prefs, shot: Bitmap, t0: Long): Boolean {
        val w = shot.width
        val h = shot.height
        val config = JSONObject()
            .put("keywords", JSONArray(prefs.shotKeywords))
            .put("orderNumbers", true)
            .put("colloquialNames", true)
            .put("verify", true)
        val (plan, pkg) = coroutineScope {
            val pkg = async(Dispatchers.IO) { foregroundPackage() }
            val plan = try {
                OcrEngine.planMasks(ctx, shot, config, withText = prefs.shotReport)
            } catch (e: OcrEngine.MissingModels) {
                toast(ctx, "这个版本没有文字识别模型，没有保存截图")
                null
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // never save something that may still show what should have been covered
                Log.w(TAG, "mask planning failed", e)
                toast(ctx, "打码分析失败，没有保存截图（${e.message ?: e.javaClass.simpleName}）")
                null
            } finally {
                OcrEngine.scheduleRelease(ctx)
            }
            plan to pkg.await()
        }
        if (plan == null) return false
        val cs = shot.colorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB)
        val items = withContext(Dispatchers.Default) {
            plan.masks.mapNotNull { m ->
                val b = Pii.clamp(m.box, w, h)
                if (b.w < 2 || b.h < 2) return@mapNotNull null
                Item(b, Pii.kind(m.kind), true, crop(shot, b), colorLong(m.fill, cs), m.fill2?.let { colorLong(it, cs) }, m.radius.toFloat())
                    .also { paint(shot, it) }
            }
        }
        val uri = withContext(Dispatchers.IO) { ShotStore.save(ctx, shot, pkg) }
        if (uri == null) {
            for (i in items) i.original.recycle()
            toast(ctx, "截图保存失败")
            return false
        }
        val took = SystemClock.elapsedRealtime() - t0
        Log.i(TAG, "masked screenshot: ${items.size} masks (${items.groupBy { it.kind.label }.mapValues { it.value.size }}), ${took}ms")
        if (prefs.shotReport) writeReport(ctx, plan.json, pkg, took)
        val s = Shot(shot, items.toMutableList(), uri, took)
        current?.takeIf { !it.editing }?.release()
        current = s
        if (prefs.shotThumb && Settings.canDrawOverlays(ctx)) {
            ShotThumb.show(ctx, s)
        } else {
            toast(ctx, if (items.isEmpty()) "已截图（没有发现需要打码的内容）" else "已截图，打码 ${items.size} 处")
            release(s)
        }
        return true
    }

    /** the self-check report (test pages): masks, recognized lines, timings */
    private fun writeReport(ctx: Context, plan: JSONObject, pkg: String?, took: Long) {
        runCatching {
            plan.put("package", pkg ?: "").put("tookMs", took).put("at", System.currentTimeMillis())
            reportFile(ctx).writeText(plan.toString(1))
        }.onFailure { Log.w(TAG, "report", it) }
    }

    fun reportFile(ctx: Context) = File(ctx.noBackupFilesDir, "mask_report.json")

    /** an RGB value from the native side (raw values of the screenshot) as a colour in its space */
    private fun colorLong(rgb: Int, cs: ColorSpace): Long =
        Color.pack(Color.red(rgb) / 255f, Color.green(rgb) / 255f, Color.blue(rgb) / 255f, 1f, cs)

    /** a mask drawn by hand in the editor: coloured from its surroundings */
    fun manualItem(bmp: Bitmap, b: Box): Item {
        val bg = surrounding(bmp, b)
        val lum = (0.299 * Color.red(bg) + 0.587 * Color.green(bg) + 0.114 * Color.blue(bg)) / 255.0
        val c = if (lum > 0.5) shade(bg, 0.86f) else tint(bg, 0.16f)
        return Item(b, Pii.Kind.MANUAL, true, crop(bmp, b), Color.pack(c), null, min(b.h / 4f, 8f))
    }

    /** opens the editor in the assistant's window (the thumbnail was tapped) */
    fun edit(ctx: Context) {
        val s = current ?: return
        val vis = AssistVoiceService.instance
        if (vis == null) {
            toast(ctx, "「助手」不是默认数字助理，无法打开编辑")
            return
        }
        s.editing = true
        vis.showSession(Bundle().apply { putString(OcrLauncher.EXTRA_MODE, MODE_SHOT) }, 0)
        // if the system didn't open the session, don't keep holding the screenshot as "editing"
        scope.launch {
            kotlinx.coroutines.delay(2_000)
            if (s.editing && AssistSession.active == null) {
                s.editing = false
                release(s)
            }
        }
    }

    /** the thumbnail went away or the editor closed: drop the screenshot unless it's in use */
    fun release(s: Shot) {
        if (s.editing) return
        if (current === s) current = null
        s.release()
    }

    // --- painting ---------------------------------------------------------------------------------

    /**
     * A copy of [b]'s pixels, always a new bitmap (Bitmap.createBitmap(src, …) hands back [src]
     * itself for the whole area, and that one gets painted over), in [src]'s colour space so
     * putting it back is exact.
     */
    fun crop(src: Bitmap, b: Box): Bitmap {
        val cs = src.colorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB)
        val out = Bitmap.createBitmap(max(1, b.w), max(1, b.h), Bitmap.Config.ARGB_8888, src.hasAlpha(), cs)
        Canvas(out).drawBitmap(src, -b.l.toFloat(), -b.t.toFloat(), null)
        return out
    }

    /**
     * Covers [item] with an opaque rounded block in a tone of its surroundings (it reads as a
     * deliberate cover, not as a hole). Opaque on purpose: pixelation and blur of text can be
     * undone, a solid block can't. The corner radius stays within the block's margin, so the
     * corners never uncover what the block is for.
     */
    fun paint(bmp: Bitmap, item: Item) {
        val b = item.box
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val f2 = item.fill2
        if (f2 != null && b.w > 1) {
            p.shader = LinearGradient(b.l.toFloat(), 0f, b.r.toFloat(), 0f, item.fill, f2, Shader.TileMode.CLAMP)
        } else {
            p.setColor(item.fill)
        }
        val r = item.radius
        Canvas(bmp).drawRoundRect(RectF(b.l.toFloat(), b.t.toFloat(), b.r.toFloat(), b.b.toFloat()), r, r, p)
    }

    /**
     * Puts the original pixels back (a mask switched off in the editor). Those pixels also cover
     * the part of any overlapping mask (another detection, a block drawn by hand) under [item]:
     * every mask of [all] that is still on and shares part of the area is painted again, so
     * switching one block off never uncovers what another one hides.
     */
    fun unpaint(bmp: Bitmap, item: Item, all: List<Item>) {
        Canvas(bmp).drawBitmap(item.original, item.box.l.toFloat(), item.box.t.toFloat(), null)
        val b = item.box
        for (o in all) {
            if (o === item || !o.on) continue
            val ob = o.box
            if (ob.l < b.r && b.l < ob.r && ob.t < b.b && b.t < ob.b) paint(bmp, o)
        }
    }

    /** the average colour just outside [b]'s edges */
    private fun surrounding(bmp: Bitmap, b: Box): Int {
        var r = 0L; var g = 0L; var bl = 0L; var n = 0
        fun take(x: Int, y: Int) {
            if (x < 0 || y < 0 || x >= bmp.width || y >= bmp.height) return
            val p = bmp.getPixel(x, y)
            r += Color.red(p); g += Color.green(p); bl += Color.blue(p); n++
        }
        val steps = 12
        for (k in 0..steps) {
            val x = b.l + (b.w - 1) * k / steps
            take(x, b.t - 2); take(x, b.b + 1)
        }
        for (k in 0..steps / 2) {
            val y = b.t + (b.h - 1) * k / (steps / 2)
            take(b.l - 2, y); take(b.r + 1, y)
        }
        if (n == 0) return Color.GRAY
        return Color.rgb((r / n).toInt(), (g / n).toInt(), (bl / n).toInt())
    }

    private fun shade(c: Int, f: Float) = Color.rgb((Color.red(c) * f).toInt(), (Color.green(c) * f).toInt(), (Color.blue(c) * f).toInt())
    private fun tint(c: Int, f: Float) = Color.rgb(
        (Color.red(c) + (255 - Color.red(c)) * f).toInt(),
        (Color.green(c) + (255 - Color.green(c)) * f).toInt(),
        (Color.blue(c) + (255 - Color.blue(c)) * f).toInt(),
    )

    // --- misc -------------------------------------------------------------------------------------

    /** the app in front, for the file name like HyperOS' own screenshots (null if unknown) */
    private suspend fun foregroundPackage(): String? {
        if (RootShell.lastAvailable == false) return null
        val out = RootShell.run("dumpsys activity activities 2>/dev/null | grep -m1 -E 'topResumedActivity|ResumedActivity'", 4_000).out
        return Regex("u\\d+ ([A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+)/").find(out)?.groupValues?.get(1)
    }

    fun toast(ctx: Context, text: String) {
        scope.launch { Toast.makeText(ctx.applicationContext, text, Toast.LENGTH_SHORT).show() }
    }

    private const val THUMB_GONE_MS = 90L // a few frames for SurfaceFlinger to drop the window
}
