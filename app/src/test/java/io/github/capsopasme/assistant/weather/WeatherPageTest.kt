package io.github.capsopasme.assistant.weather

import io.github.capsopasme.assistant.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class WeatherPageTest {
    /** the curve between two points, sampled the way Path.cubicTo draws it (x is linear in t here) */
    private fun sample(x: FloatArray, y: FloatArray, i: Int, t: Float): Float {
        val m = Curve.slopes(x, y)
        val h = (x[i + 1] - x[i]) / 3
        val u = 1 - t
        return u * u * u * y[i] + 3 * u * u * t * (y[i] + m[i] * h) + 3 * u * t * t * (y[i + 1] - m[i + 1] * h) + t * t * t * y[i + 1]
    }

    @Test
    fun curveNeverLeavesTheData() {
        val rnd = Random(1)
        repeat(300) {
            val n = 2 + rnd.nextInt(24)
            val x = FloatArray(n) { it * 54f }
            val y = FloatArray(n) { (rnd.nextInt(-20, 41)).toFloat() }
            for (i in 0 until n - 1) for (k in 0..20) {
                val v = sample(x, y, i, k / 20f)
                assertTrue("$i $k", v >= minOf(y[i], y[i + 1]) - 0.01f && v <= maxOf(y[i], y[i + 1]) + 0.01f)
            }
        }
        assertEquals(0, Curve.slopes(floatArrayOf(), floatArrayOf()).size)
        assertEquals(0f, Curve.slopes(floatArrayOf(1f), floatArrayOf(5f))[0])
    }

    @Test
    fun quietDaysLookQuiet() {
        assertEquals(2f to 8f, Curve.range(listOf(5, 5, 5)))
        assertEquals(-10f to 12f, Curve.range(listOf(-10, 3, 12)))
        val (lo, hi) = Curve.range(emptyList())
        assertTrue(hi > lo)
    }

    @Test
    fun icons() {
        assertEquals(R.drawable.wx_clear_day, WeatherIcons.of(100))
        // the night half of a day may come with the daytime code
        assertEquals(R.drawable.wx_clear_night, WeatherIcons.of(100, night = true))
        assertEquals(R.drawable.wx_clear_night, WeatherIcons.of(150))
        assertEquals(R.drawable.wx_thunder, WeatherIcons.of(302))
        assertEquals(R.drawable.wx_sleet, WeatherIcons.of(313))
        assertEquals(R.drawable.wx_rain, WeatherIcons.of(399))
        assertEquals(R.drawable.wx_snow, WeatherIcons.of(499))
        assertEquals(R.drawable.wx_fog, WeatherIcons.of(501))
        assertEquals(R.drawable.wx_haze, WeatherIcons.of(502))
        assertEquals(R.drawable.wx_cloudy, WeatherIcons.of(999))
        assertNotEquals(WeatherIcons.sky(100, false), WeatherIcons.sky(100, true))
    }

    /** white text on the header: 4.5 : 1 at both ends of every gradient */
    @Test
    fun headerIsReadable() {
        fun lum(c: Int) = listOf(16 to .2126, 8 to .7152, 0 to .0722).sumOf { (s, w) ->
            val v = ((c shr s) and 255) / 255.0
            w * if (v <= .04045) v / 12.92 else Math.pow((v + .055) / 1.055, 2.4)
        }
        for (code in (100..104) + (150..154) + (300..318) + (400..410) + (500..515) + listOf(350, 399, 456, 499, 900, 901, 999))
            for (night in listOf(false, true)) for (c in WeatherIcons.sky(code, night).toList()) assertTrue("$code", 1.05 / (lum(c) + .05) >= 4.5)
    }

    @Test
    fun words() {
        assertEquals("2.4", WeatherText.number(2.4))
        assertEquals("30", WeatherText.number(29.6))
        assertEquals("1", WeatherText.number(1.0))
        assertEquals(listOf("弱", "中等", "强", "很强", "极强"), listOf(2, 3, 7, 10, 11).map { WeatherText.uvLevel(it) })
    }
}
