package io.github.capsopasme.assistant.shot

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Masked screenshots go where HyperOS puts its screenshots (DCIM/Screenshots, named
 * Screenshot_<time>_<package>.jpg so galleries group them the same way), through MediaStore: no
 * storage permission, and the gallery sees the file at once (no media scan needed). Only the
 * masked picture is ever written.
 */
object ShotStore {
    private const val TAG = "ShotStore"
    private const val QUALITY = 95

    fun save(ctx: Context, bmp: Bitmap, pkg: String?): Uri? {
        val now = System.currentTimeMillis()
        val time = SimpleDateFormat("yyyy-MM-dd-HH-mm-ss-SSS", Locale.US).format(Date(now))
        val name = "Screenshot_$time" + (pkg?.let { "_$it" } ?: "") + ".jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/Screenshots/")
            put(MediaStore.Images.Media.DATE_TAKEN, now)
            put(MediaStore.Images.Media.WIDTH, bmp.width)
            put(MediaStore.Images.Media.HEIGHT, bmp.height)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val cr = ctx.contentResolver
        val uri = runCatching { cr.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values) }
            .onFailure { Log.w(TAG, "insert failed", it) }.getOrNull() ?: return null
        val ok = write(ctx, uri, bmp)
        if (!ok) {
            runCatching { cr.delete(uri, null, null) }
            return null
        }
        runCatching { cr.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) }
        return uri
    }

    /** writes [bmp] over the file at [uri] (after edits) */
    fun write(ctx: Context, uri: Uri, bmp: Bitmap): Boolean = runCatching {
        ctx.contentResolver.openOutputStream(uri, "wt")?.use { out -> bmp.compress(Bitmap.CompressFormat.JPEG, QUALITY, out) } ?: false
    }.onFailure { Log.w(TAG, "write failed", it) }.getOrDefault(false)

    fun delete(ctx: Context, uri: Uri): Boolean = runCatching { ctx.contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)
}
