package io.github.capsopasme.assistant.shot

import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.Result
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.GenericMultipleBarcodeReader
import com.google.zxing.multi.qrcode.QRCodeMultiReader
import io.github.capsopasme.assistant.ocr.Box
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * QR codes and barcodes in a screenshot (payment codes, tickets, parcel labels), to be masked
 * whole. ZXing, pure Java, on the phone. Only codes that decode are found — a code too damaged
 * to read can't be used by anyone either.
 */
object QrFinder {
    private val ONE_D = listOf(BarcodeFormat.CODE_128, BarcodeFormat.CODE_39, BarcodeFormat.EAN_13, BarcodeFormat.ITF,
        BarcodeFormat.DATA_MATRIX, BarcodeFormat.PDF_417, BarcodeFormat.AZTEC)

    /** the screenshot's pixels (sRGB), copied out so the decoding never touches the bitmap */
    fun pixels(bmp: Bitmap): IntArray = IntArray(bmp.width * bmp.height).also { bmp.getPixels(it, 0, bmp.width, 0, 0, bmp.width, bmp.height) }

    fun find(pixels: IntArray, w: Int, h: Int): List<Box> {
        val source = RGBLuminanceSource(w, h, pixels)
        val out = ArrayList<Box>()
        runCatching {
            QRCodeMultiReader().decodeMultiple(BinaryBitmap(HybridBinarizer(source)))
        }.getOrNull()?.forEach { r -> box(r, w, h)?.let(out::add) }
        runCatching {
            // the hints go to decodeMultiple: it hands them to every decode (a reader's own are replaced)
            GenericMultipleBarcodeReader(MultiFormatReader())
                .decodeMultiple(BinaryBitmap(HybridBinarizer(source)), mapOf(DecodeHintType.POSSIBLE_FORMATS to ONE_D))
        }.getOrNull()?.forEach { r -> box(r, w, h)?.let(out::add) }
        return out
    }

    /**
     * The code's area from the points ZXing reports: a QR code's three finder centres sit 3.5
     * modules inside its corners (a quarter of their spacing covers the largest modules); a linear
     * barcode gives two ends of its scan line, its bars are a good part of its width tall.
     */
    private fun box(r: Result, w: Int, h: Int): Box? {
        val pts = r.resultPoints?.filterNotNull().orEmpty()
        if (pts.isEmpty()) return null
        var l = pts.minOf { it.x }
        var t = pts.minOf { it.y }
        var rr = pts.maxOf { it.x }
        var b = pts.maxOf { it.y }
        when (r.barcodeFormat) {
            BarcodeFormat.QR_CODE -> {
                val d = if (pts.size >= 2) hypot(pts[0].x - pts[1].x, pts[0].y - pts[1].y) else 40f
                val e = d * 0.25f + 6
                l -= e; t -= e; rr += e; b += e
            }
            BarcodeFormat.DATA_MATRIX, BarcodeFormat.PDF_417, BarcodeFormat.AZTEC -> {
                val e = max(rr - l, b - t) * 0.08f + 6
                l -= e; t -= e; rr += e; b += e
            }
            else -> {
                val len = max(rr - l, b - t)
                val horizontal = rr - l >= b - t
                val ex = len * 0.08f + 6
                val ey = len * 0.3f
                if (horizontal) { l -= ex; rr += ex; t -= ey; b += ey } else { t -= ex; b += ex; l -= ey; rr += ey }
            }
        }
        return Box(max(0, l.toInt()), max(0, t.toInt()), min(w, rr.toInt() + 1), min(h, b.toInt() + 1)).takeIf { it.w > 8 && it.h > 8 }
    }
}
