package io.github.capsopasme.assistant.weather

import androidx.annotation.DrawableRes
import io.github.capsopasme.assistant.R

/** Pictures and header colours for condition codes (100 sunny … 5xx fog and dust, see QWeather's icon list). */
object WeatherIcons {
    /** @param night the code is for the second half of a day: "晴" is then a moon */
    @DrawableRes
    fun of(code: Int, night: Boolean = false): Int = when (code) {
        100, 900 -> if (night) R.drawable.wx_clear_night else R.drawable.wx_clear_day
        150 -> R.drawable.wx_clear_night
        101, 102, 103 -> if (night) R.drawable.wx_partly_night else R.drawable.wx_partly_day
        151, 152, 153 -> R.drawable.wx_partly_night
        302, 303, 304 -> R.drawable.wx_thunder
        300, 305, 309, 350 -> R.drawable.wx_rain_light
        307, 308, 310, 311, 312, 316, 317, 318 -> R.drawable.wx_rain_heavy
        313 -> R.drawable.wx_sleet
        in 300..399 -> R.drawable.wx_rain
        404, 405, 406, 456 -> R.drawable.wx_sleet
        in 400..499, 901 -> R.drawable.wx_snow
        500, 501, 509, 510, 514, 515 -> R.drawable.wx_fog
        in 502..599 -> R.drawable.wx_haze
        else -> R.drawable.wx_cloudy
    }

    /** top and bottom of the header; white text stays readable on every one of them (4.6 : 1 or more) */
    fun sky(code: Int, night: Boolean): Pair<Int, Int> = when {
        code in 302..304 -> 0xFF262A48.toInt() to 0xFF474A78.toInt()
        code in 300..399 -> 0xFF28435E.toInt() to 0xFF456580.toInt()
        code in 400..499 || code == 901 -> 0xFF476A92.toInt() to 0xFF55779C.toInt()
        code in 502..508 || code in 511..513 -> 0xFF5E5648.toInt() to 0xFF7A6C52.toInt()
        code in 500..599 || code == 104 || code == 154 -> 0xFF46596E.toInt() to 0xFF5D7185.toInt()
        night || code in 150..153 -> 0xFF182148.toInt() to 0xFF36407E.toInt()
        else -> 0xFF1F62B5.toInt() to 0xFF3676C2.toInt()
    }
}
