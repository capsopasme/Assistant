package io.github.capsopasme.assistant.weather

import android.graphics.Path
import kotlin.math.abs
import kotlin.math.sqrt

/** A smooth line through every point that never swings past them: a curve must not show a temperature that isn't in the data. */
object Curve {
    /** Slopes at the points (monotone cubic interpolation, Fritsch–Carlson). [x] strictly increasing. */
    fun slopes(x: FloatArray, y: FloatArray): FloatArray {
        val n = x.size
        val m = FloatArray(n)
        if (n < 2) return m
        val d = FloatArray(n - 1) { (y[it + 1] - y[it]) / (x[it + 1] - x[it]) }
        m[0] = d[0]
        m[n - 1] = d[n - 2]
        // flat at every high and low
        for (i in 1 until n - 1) m[i] = if (d[i - 1] * d[i] <= 0f) 0f else (d[i - 1] + d[i]) / 2
        for (i in 0 until n - 1) {
            if (d[i] == 0f) { m[i] = 0f; m[i + 1] = 0f; continue }
            val a = m[i] / d[i]
            val b = m[i + 1] / d[i]
            val s = a * a + b * b
            if (s > 9f) {
                val t = 3f / sqrt(s)
                m[i] = t * a * d[i]
                m[i + 1] = t * b * d[i]
            }
        }
        return m
    }

    fun path(x: FloatArray, y: FloatArray): Path = Path().apply {
        if (x.isEmpty()) return@apply
        val m = slopes(x, y)
        moveTo(x[0], y[0])
        for (i in 0 until x.size - 1) {
            val h = (x[i + 1] - x[i]) / 3
            cubicTo(x[i] + h, y[i] + m[i] * h, x[i + 1] - h, y[i + 1] - m[i + 1] * h, x[i + 1], y[i + 1])
        }
    }

    /**
     * The range a band of temperatures is drawn over: at least [least] degrees, or a day that
     * hardly changes would look like a dramatic one.
     */
    fun range(values: List<Int>, least: Int = 6): Pair<Float, Float> {
        val lo = values.minOrNull() ?: return 0f to least.toFloat()
        val hi = values.max()
        val extra = (least - abs(hi - lo)).coerceAtLeast(0) / 2f
        return lo - extra to hi + extra
    }
}
