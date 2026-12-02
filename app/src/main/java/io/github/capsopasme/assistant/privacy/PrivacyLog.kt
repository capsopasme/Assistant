package io.github.capsopasme.assistant.privacy

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What the privacy shields did and saw, newest last: shown on the settings screen, for pasting.
 * A small text file (≤ 64 KB, the older half dropped when full), written only when something
 * happens, never on a timer.
 */
object PrivacyLog {
    private const val TAG = "Privacy"
    private const val MAX = 64 * 1024
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    private fun file(ctx: Context) = File(ctx.applicationContext.noBackupFilesDir, "privacy.log")

    @Synchronized
    fun add(ctx: Context, line: String) {
        Log.i(TAG, line)
        runCatching {
            val f = file(ctx)
            if (f.length() > MAX) {
                val keep = f.readText().let { it.substring(it.length / 2) }
                f.writeText(keep.substringAfter('\n'))
            }
            f.appendText(fmt.format(Date()) + " " + line + "\n")
        }
    }

    @Synchronized
    fun read(ctx: Context, lines: Int = 200): String =
        runCatching { file(ctx).readLines().takeLast(lines).joinToString("\n") }.getOrDefault("").ifEmpty { "（还没有记录）" }
}
