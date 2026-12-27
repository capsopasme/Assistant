package io.github.capsopasme.assistant.weather

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.Locale
import javax.net.ssl.SSLException

/** What went wrong, grouped by what to do about it. */
enum class WeatherError {
    /** something is not filled in */
    CONFIG,
    /** the account, the credentials or the host are refused: asking again won't help */
    ACCOUNT,
    /** this product isn't available here (or not to this account): the others still may be */
    NO_DATA,
    /** too many requests: wait */
    RATE,
    /** the month's allowance is used up: wait longer */
    QUOTA,
    SERVER,
    NETWORK,
}

class WeatherException(val kind: WeatherError, message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * GET requests to the account's own QWeather host. Blocking; called on an I/O thread, one request
 * after another so they share one connection. gzip is negotiated by HttpURLConnection itself.
 */
class QWeatherClient(
    private val account: QWeatherAccount,
    private val tokens: TokenSource,
    /** host and path → connection; replaced in tests */
    private val connect: (String) -> HttpURLConnection = { URL("https://$it").openConnection() as HttpURLConnection },
) {

    fun current(p: Coord, last: Boolean = false) = get("/weather/v1/current/${p.path}?localTime=true&lang=zh", last)
    fun hourly(p: Coord, last: Boolean = false) = get("/weather/v1/hourly/${p.path}?hours=24&localTime=true&lang=zh", last)
    fun daily(p: Coord, last: Boolean = false) = get("/weather/v1/daily/${p.path}?days=7&localTime=true&lang=zh", last)
    /** mainland China only; longitude comes first here */
    fun minutely(p: Coord, last: Boolean = false) = get("/v7/minutely/5m?location=${p.lonLat}&lang=zh", last)
    fun alerts(p: Coord, last: Boolean = false) = get("/weatheralert/v1/current/${p.path}?localTime=true&lang=zh", last)
    /** [query]: a place name or "lon,lat" */
    fun lookup(query: String, number: Int, last: Boolean = false) =
        get("/geo/v2/city/lookup?location=${java.net.URLEncoder.encode(query, "UTF-8")}&number=$number&lang=zh", last)

    /** @param last nothing follows: close the connection now instead of leaving it to time out later */
    private fun get(path: String, last: Boolean): JSONObject {
        account.problems().takeIf { it.isNotEmpty() }?.let {
            throw WeatherException(WeatherError.CONFIG, "还没有填写：" + it.joinToString("、"))
        }
        return try {
            request(path, last)
        } catch (e: Unauthorized) {
            if (!tokens.learnClock(e.serverDate)) throw e.toError()
            try { request(path, last) } catch (e2: Unauthorized) { throw e2.toError() }
        }
    }

    private class Unauthorized(val serverDate: Long) : Exception() {
        fun toError() = WeatherException(
            WeatherError.ACCOUNT,
            "身份认证失败（401）。请核对开发者 ID、项目 ID、凭据 ID，并确认控制台里上传的公钥和导入的私钥是一对",
        )
    }

    private fun request(path: String, last: Boolean): JSONObject {
        val conn = connect(account.host + path)
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.useCaches = false
            // the token must only ever go to the host the user entered
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("Authorization", "Bearer ${tokens.token(account)}")
            conn.setRequestProperty("Accept", "application/json")
            if (last) conn.setRequestProperty("Connection", "close")
            val code = conn.responseCode
            val ok = code in 200..299
            val text = (if (ok) conn.inputStream else conn.errorStream)?.use { readLimited(it) }.orEmpty()
            if (code == 401) throw Unauthorized(conn.date)
            if (!ok) throw httpError(code, text)
            val o = try { JSONObject(text) } catch (e: JSONException) {
                // a captive portal or a proxy answering with a web page
                throw WeatherException(WeatherError.NETWORK, "收到的不是天气数据（可能是需要登录的 WLAN）", e)
            }
            // the older endpoints answer 200 and put the real result into "code"
            when (val c = o.optString("code", "200")) {
                "200" -> {}
                "401" -> throw Unauthorized(conn.date)
                else -> throw httpError(c.toIntOrNull() ?: 500, "")
            }
            return o
        } catch (e: IOException) {
            runCatching { conn.disconnect() }
            throw WeatherException(WeatherError.NETWORK, networkMessage(e), e)
        }
    }

    private fun readLimited(s: InputStream): String {
        val out = java.io.ByteArrayOutputStream(16 * 1024)
        val buf = ByteArray(8 * 1024)
        while (true) {
            val n = s.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > MAX_BODY) throw IOException("response too large")
        }
        return out.toString("UTF-8")
    }

    private fun networkMessage(e: IOException) = when (e) {
        is UnknownHostException -> "连不上和风天气：没有网络，或 API Host 写错了"
        is SocketTimeoutException -> "和风天气响应超时"
        is ConnectException, is NoRouteToHostException -> "连不上和风天气，请检查网络"
        is SSLException -> "与和风天气的安全连接失败（网络或代理问题）"
        else -> "网络错误：${e.message ?: e.javaClass.simpleName}"
    }

    companion object {
        private const val MAX_BODY = 1 shl 20

        /** Error bodies are {"error":{"status","type","title","detail"}}; the title says which one it is. */
        internal fun httpError(code: Int, body: String): WeatherException {
            val title = runCatching { JSONObject(body).getJSONObject("error").optString("title") }.getOrDefault("")
            val t = title.lowercase(Locale.US)
            fun e(k: WeatherError, m: String) = WeatherException(k, m)
            return when {
                "invalid host" in t -> e(WeatherError.ACCOUNT, "API Host 不对，请用控制台「设置」里显示的那个")
                "no credit" in t -> e(WeatherError.ACCOUNT, "和风账户没有可用额度")
                "overdue" in t -> e(WeatherError.ACCOUNT, "和风账户有逾期账单")
                "suspen" in t -> e(WeatherError.ACCOUNT, "和风账户已被停用")
                "security" in t -> e(WeatherError.ACCOUNT, "请求被控制台里的安全限制拦下了")
                "deprecated" in t -> e(WeatherError.ACCOUNT, "这个接口已停用，需要更新助手")
                "monthly" in t -> e(WeatherError.QUOTA, "本月的请求次数用完了")
                "no such location" in t -> e(WeatherError.NO_DATA, "和风天气不支持这个地点")
                "data not available" in t || code == 204 || code == 404 -> e(WeatherError.NO_DATA, "这个地点暂时没有数据")
                code == 429 -> e(WeatherError.RATE, "请求太频繁，稍后再试")
                code == 403 -> e(WeatherError.NO_DATA, "这个账户没有权限获取这项数据")
                code == 402 -> e(WeatherError.ACCOUNT, "和风账户没有可用额度")
                code in 300..399 -> e(WeatherError.NETWORK, "请求被重定向（可能是需要登录的 WLAN）")
                code >= 500 -> e(WeatherError.SERVER, "和风天气服务暂时不可用（$code）")
                else -> e(WeatherError.NO_DATA, "请求被拒绝（$code${if (title.isEmpty()) "" else " $title"}）")
            }
        }
    }
}

/** A location in the two decimals (about 1 km) the service accepts. */
data class Coord(val lat: Double, val lon: Double) {
    // Locale.US: a locale with decimal commas would break the URL
    val path get() = String.format(Locale.US, "%.2f/%.2f", lat, lon)
    val lonLat get() = String.format(Locale.US, "%.2f,%.2f", lon, lat)

    fun distanceKm(o: Coord): Double {
        val r = Math.PI / 180
        val a = Math.sin((o.lat - lat) * r / 2).let { it * it } +
            Math.cos(lat * r) * Math.cos(o.lat * r) * Math.sin((o.lon - lon) * r / 2).let { it * it }
        return 12742 * Math.asin(Math.sqrt(a.coerceIn(0.0, 1.0)))
    }
}
