package io.github.capsopasme.assistant.weather

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.LocalDate

/** Everything known about a place; a part is null / empty when it was never fetched. */
data class Snapshot(
    val place: Place,
    val now: Now?, val nowAt: Long,
    val hours: List<Hour>, val days: List<Day>, val daysAt: Long,
    val rain: List<RainSlot>?, val rainAt: Long,
    /** in force right now; null = never fetched */
    val alerts: List<Alert>?,
)

/**
 * The one place that talks to QWeather. Requests run one after another under [lock]: they share a
 * connection, and a screen-on refresh, a job and an open page never fetch the same thing twice.
 */
object WeatherRepo {
    private const val TAG = "WeatherRepo"
    private val lock = Mutex()
    private val tokens = TokenSource()

    fun client(account: QWeatherAccount) = QWeatherClient(account, tokens)

    fun online(ctx: Context): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return true
        // not NET_CAPABILITY_VALIDATED: a VPN or a blocked probe address leaves it unset on working networks
        return cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    /**
     * Fetches those of [wanted] that are older than their limit ([maxAge]) or about another place.
     * What came in before a failure is kept. @return the place
     * @throws WeatherException account, network and quota problems; a product that is merely not
     *         available for the place is left out quietly
     */
    suspend fun refresh(ctx: Context, wanted: Collection<Product>, maxAge: (Product) -> Long = { it.maxAgeMs }): Place = withContext(Dispatchers.IO) {
        lock.withLock {
            val account = WeatherPrefs(ctx).account()
            account.problems().takeIf { it.isNotEmpty() }?.let {
                throw WeatherException(WeatherError.CONFIG, "天气还没有配置好，缺少：" + it.joinToString("、"))
            }
            val client = client(account)
            val store = WeatherStore.get(ctx)
            val now = System.currentTimeMillis()
            fun stale(place: Place) = wanted.distinct().filter { p ->
                if (p == Product.RAIN && store.rainUnsupported(place.at, now)) return@filter false
                val s = store.read(p, place.at) ?: return@filter true
                val age = now - s.at
                // age < 0: the clock was set back
                age < 0 || age >= maxAge(p) || (p == Product.DAILY && WeatherParse.days(s.body).none { it.date == LocalDate.now() })
            }
            // offline: use what is fresh enough, else say so at once instead of waiting for a timeout
            if (!online(ctx)) {
                WeatherPlaces.known(ctx)?.takeIf { stale(it).isEmpty() }?.let { return@withLock it }
                throw WeatherException(WeatherError.NETWORK, "没有网络连接")
            }
            val place = WeatherPlaces.current(ctx, client) ?: throw if (WeatherPrefs(ctx).follow) {
                // passes by itself: location is off for now, or the phone hasn't got a position yet
                WeatherException(WeatherError.NO_DATA, "还没有定位到当前位置（可以在天气设置里选一个地点备用）")
            } else WeatherException(WeatherError.CONFIG, "还没有选择地点")
            val todo = stale(place)
            for ((i, p) in todo.withIndex()) {
                ensureActive()
                val last = i == todo.lastIndex
                try {
                    val body = when (p) {
                        Product.NOW -> client.current(place.at, last)
                        Product.HOURLY -> client.hourly(place.at, last)
                        Product.DAILY -> client.daily(place.at, last)
                        Product.RAIN -> client.minutely(place.at, last)
                        Product.ALERTS -> client.alerts(place.at, last)
                    }
                    store.write(p, place.at, body, System.currentTimeMillis())
                } catch (e: WeatherException) {
                    if (e.kind != WeatherError.NO_DATA) throw e
                    Log.i(TAG, "$p: ${e.message}")
                    // mainland China only: don't ask again for a while, the place won't start to have it
                    if (p == Product.RAIN) store.setRainUnsupported(place.at, now + 24 * 3600_000L)
                }
            }
            // someone's request went through: whatever stopped the automatic refresh is over
            if (todo.isNotEmpty() && (store.halted || store.failures > 0)) {
                store.halted = false
                store.failures = 0
                store.pausedUntil = 0
                store.lastError = null
                WeatherScheduler.sync(ctx)
            }
            place
        }
    }

    /** What is stored about [place] (blocking file reads). */
    fun snapshot(ctx: Context, place: Place): Snapshot {
        val store = WeatherStore.get(ctx)
        val now = store.read(Product.NOW, place.at)
        val days = store.read(Product.DAILY, place.at)
        val rain = store.read(Product.RAIN, place.at)
        val t = System.currentTimeMillis()
        return Snapshot(
            place, now?.let { WeatherParse.now(it.body) }, now?.at ?: 0L,
            store.read(Product.HOURLY, place.at)?.let { WeatherParse.hours(it.body) }.orEmpty().filter { it.time.toInstant().toEpochMilli() > t - 3600_000L },
            days?.let { WeatherParse.days(it.body) }.orEmpty(), days?.at ?: 0L,
            rain?.let { WeatherParse.rain(it.body) }, rain?.at ?: 0L,
            store.read(Product.ALERTS, place.at)?.let { AlertRule.active(WeatherParse.alerts(it.body), t) },
        )
    }

    // --- other places (asked about by name) ------------------------------------------------------

    private class Visit(val at: Long, val snapshot: Snapshot)
    private val visits = LinkedHashMap<String, Visit>()

    /** Places called [name], best match first. */
    suspend fun search(ctx: Context, name: String, number: Int = 10): List<Place> = withContext(Dispatchers.IO) {
        val client = client(WeatherPrefs(ctx).account())
        try {
            WeatherParse.places(client.lookup(name.trim(), number, last = true))
        } catch (e: WeatherException) {
            if (e.kind == WeatherError.NO_DATA) emptyList() else throw e
        }
    }

    /** Current weather and forecast of a named place, kept in memory for ten minutes; null = no such place. */
    suspend fun elsewhere(ctx: Context, name: String): Snapshot? = withContext(Dispatchers.IO) {
        lock.withLock {
            val t = System.currentTimeMillis()
            visits[name]?.takeIf { t - it.at in 0..600_000L }?.let { return@withLock it.snapshot }
            val client = client(WeatherPrefs(ctx).account())
            val place = try {
                WeatherParse.places(client.lookup(name, 1)).firstOrNull()
            } catch (e: WeatherException) {
                if (e.kind == WeatherError.NO_DATA) null else throw e
            } ?: return@withLock null
            val at = Coord((place.at.lat * 100).let(Math::round) / 100.0, (place.at.lon * 100).let(Math::round) / 100.0)
            val now = WeatherParse.now(client.current(at))
            val days = WeatherParse.days(client.daily(at))
            val alerts = try { AlertRule.active(WeatherParse.alerts(client.alerts(at, last = true)), t) } catch (e: WeatherException) { null }
            Snapshot(place, now, t, emptyList(), days, t, null, 0L, alerts).also {
                visits[name] = Visit(t, it)
                while (visits.size > 5) visits.remove(visits.keys.first())
            }
        }
    }

    // --- answers ----------------------------------------------------------------------------------

    data class Answer(val ok: Boolean, val text: String, val unknownPlace: Boolean = false)

    /** A spoken question, or the model's get_weather ([detailed]: everything, for it to pick from). */
    suspend fun answer(ctx: Context, placeName: String?, time: WeatherWhen, detailed: Boolean = false): Answer {
        if (!WeatherPrefs(ctx).configured) return Answer(false, "天气还没有配置：在 设置 → 天气 里填写和风天气的账户信息")
        var note = ""
        val s: Snapshot
        try {
            s = if (placeName != null) {
                elsewhere(ctx, placeName) ?: return Answer(false, "没有找到「$placeName」这个地方", unknownPlace = true)
            } else {
                val want = buildList {
                    add(Product.DAILY)
                    if (time == WeatherWhen.Today || detailed) { add(Product.NOW); add(Product.RAIN); add(Product.ALERTS) }
                    if (detailed) add(Product.HOURLY)
                }
                val place = try {
                    refresh(ctx, want)
                } catch (e: WeatherException) {
                    // stored data still answers most questions, as long as it says how old it is
                    val known = WeatherPlaces.known(ctx)
                    val old = known?.let { withContext(Dispatchers.IO) { snapshot(ctx, it) } }
                    if (old == null || old.daysAt == 0L || System.currentTimeMillis() - old.daysAt > 24 * 3600_000L) throw e
                    note = "\n（${WeatherText.ago(old.daysAt, System.currentTimeMillis())}的预报，现在更新不了：${e.message}）"
                    known
                }
                withContext(Dispatchers.IO) { snapshot(ctx, place) }
            }
        } catch (e: WeatherException) {
            return Answer(false, e.message ?: "获取天气失败")
        }
        val text = if (detailed) details(s) else describe(s, time)
        return Answer(true, text + note)
    }

    /** the place's own calendar day: "今天" in Los Angeles is not today's date here */
    private fun today(s: Snapshot): LocalDate {
        val zone = s.days.firstOrNull()?.let { it.sunrise?.offset } ?: return LocalDate.now()
        return java.time.OffsetDateTime.now(zone).toLocalDate()
    }

    private fun describe(s: Snapshot, time: WeatherWhen): String {
        val today = today(s)
        val t = System.currentTimeMillis()
        val out = ArrayList<String>()
        val days = time.dates(today).mapNotNull { d -> s.days.firstOrNull { it.date == d } }
        if (time == WeatherWhen.Today) {
            // an hour-old "now" is no longer now
            s.now?.takeIf { t - s.nowAt < 3600_000L }?.let { out += "${s.place.name}现在${WeatherText.now(it)}。" }
            days.firstOrNull()?.let { d ->
                val hints = WeatherText.hints(d, s.days.firstOrNull { it.date == d.date.minusDays(1) })
                out += (if (out.isEmpty()) s.place.name else "") + "今天${WeatherText.line(d)}" + (if (hints.isEmpty()) "，没有降水" else "，" + hints.joinToString("，")) + "。"
            }
            s.rain?.let { WeatherText.rainOutlook(it, t) }?.let { out += "$it。" }
            s.alerts?.forEach { out += "⚠ ${WeatherText.alertTitle(it)}" }
        } else {
            if (days.isEmpty()) return "${s.place.name}：只有未来 ${s.days.count { it.date >= today }} 天的预报，那天还查不到"
            if (days.size > 1) out += "${s.place.name}："
            for (d in days) {
                val hints = WeatherText.hints(d, s.days.firstOrNull { it.date == d.date.minusDays(1) })
                out += (if (days.size == 1) s.place.name else "") + "${WeatherText.dayName(d.date, today)}${WeatherText.line(d)}" +
                    (if (hints.isEmpty()) (if (days.size == 1) "，没有降水" else "") else "，" + hints.joinToString("，"))
            }
        }
        return out.joinToString("\n").ifEmpty { "没有拿到${s.place.name}的天气数据" }
    }

    private fun details(s: Snapshot): String = buildString {
        val today = today(s)
        val t = System.currentTimeMillis()
        append("地点：${s.place.label()}\n")
        s.now?.let { append("现在（${WeatherText.clock(s.nowAt)} 更新）：${WeatherText.now(it)}\n") }
        s.rain?.let { WeatherText.rainOutlook(it, t) }?.let { append("短时降水：$it\n") }
        if (s.hours.isNotEmpty()) append("逐小时：" + s.hours.take(24).joinToString("；") { h ->
            "${h.time.hour}时 ${h.text} ${h.temp}°C" + (h.pop?.takeIf { it > 0 }?.let { " 降水$it%" } ?: "")
        } + "\n")
        for (d in s.days.filter { it.date >= today }) {
            val name = WeatherText.dayName(d.date, today)
            val weekday = WeatherText.weekday(d.date.dayOfWeek)
            append("${d.date} $weekday${if (name == weekday) "" else "（$name）"}：白天${d.day.text}，夜间${d.night.text}，${d.min}~${d.max}°C")
            append("，降水概率 白天${d.day.pop ?: 0}% 夜间${d.night.pop ?: 0}%")
            if (d.day.wind.isNotEmpty()) append("，${d.day.wind}")
            d.uv?.let { append("，紫外线 $it") }
            append('\n')
        }
        when {
            s.alerts == null -> {}
            s.alerts.isEmpty() -> append("气象预警：无\n")
            else -> s.alerts.forEach { append("气象预警：${WeatherText.alertTitle(it)}。${it.text.take(200)}\n") }
        }
        append("数据来自和风天气")
    }
}
