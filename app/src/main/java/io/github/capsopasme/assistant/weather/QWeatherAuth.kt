package io.github.capsopasme.assistant.weather

import org.json.JSONObject
import java.util.Base64

/** Everything a request needs; [key] is null when no private key was imported (or it can't be read). */
data class QWeatherAccount(
    val host: String,
    /** credential id → JWT header `kid` */
    val credentialId: String,
    /** project id → `sub` */
    val projectId: String,
    /** developer id (Q…) → `iss`; tokens without it are refused with 401 */
    val developerId: String,
    val key: SigningKey?,
) {
    /** What is still missing or obviously wrong, in the order of the settings page; empty = complete. */
    fun problems(): List<String> = buildList {
        if (host.isEmpty()) add("API Host")
        if (projectId.isEmpty()) add("项目 ID")
        if (credentialId.isEmpty()) add("凭据 ID")
        if (developerId.isEmpty()) add("开发者 ID")
        if (key == null) add("私钥")
    }

    val complete get() = problems().isEmpty()

    companion object {
        private val HOST = Regex("^(?=.{4,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,}$")

        /** "https://abc.def.qweatherapi.com/v7/…" as copied from anywhere → the bare host; null: not a host. */
        fun cleanHost(raw: String): String? {
            val t = raw.trim().lowercase().removePrefix("https://").removePrefix("http://")
                .substringBefore('/').substringBefore('?').substringBefore(':').trimEnd('.')
            return t.takeIf { HOST.matches(it) }
        }

        /** The shared hosts QWeather is switching off: they are not anyone's API Host. */
        fun legacyHost(host: String) = host in setOf("api.qweather.com", "devapi.qweather.com", "geoapi.qweather.com")
    }
}

/**
 * JWT for the QWeather API: header {alg, kid}, payload {iss, sub, iat, exp}, EdDSA. Nothing else
 * goes in: the service asks for exactly these fields. The token is kept in memory and reused until
 * shortly before it expires.
 */
class TokenSource(private val now: () -> Long = System::currentTimeMillis) {
    private var token: String? = null
    private var tokenFor: QWeatherAccount? = null
    private var expiresAt = 0L

    /**
     * Server clock minus phone clock, in seconds. Learned from a refused request's Date header
     * (see [learnClock]): a phone clock that is minutes off makes every token "not yet valid" or
     * expired, which looks exactly like a wrong key.
     */
    @Volatile var clockOffsetS = 0L
        private set

    private fun serverNow() = now() / 1000 + clockOffsetS

    @Synchronized fun token(a: QWeatherAccount): String {
        val t = serverNow()
        token?.let { if (tokenFor == a && t < expiresAt - 60 && t >= expiresAt - LIFETIME_S - BACKDATE_S) return it }
        val key = a.key ?: throw WeatherException(WeatherError.CONFIG, "还没有导入私钥")
        val iat = t - BACKDATE_S
        val exp = iat + LIFETIME_S
        val head = JSONObject().put("alg", "EdDSA").put("kid", a.credentialId)
        val body = JSONObject().put("iss", a.developerId).put("sub", a.projectId).put("iat", iat).put("exp", exp)
        val signed = b64(head.toString().toByteArray()) + "." + b64(body.toString().toByteArray())
        return (signed + "." + b64(key.sign(signed.toByteArray(Charsets.US_ASCII)))).also {
            token = it
            tokenFor = a
            expiresAt = exp
        }
    }

    /**
     * After a 401: [serverDateMs] is the response's Date header (0 = none). @return true if the
     * phone's clock was off enough to explain it, so a new token is worth one more try.
     */
    @Synchronized fun learnClock(serverDateMs: Long): Boolean {
        if (serverDateMs <= 0) return false
        val offset = serverDateMs / 1000 - now() / 1000
        if (kotlin.math.abs(offset - clockOffsetS) < BACKDATE_S) return false
        clockOffsetS = if (kotlin.math.abs(offset) < BACKDATE_S) 0 else offset
        token = null
        return true
    }

    private fun b64(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)

    companion object {
        /** as in QWeather's own examples; the service allows up to a day */
        const val LIFETIME_S = 900L
        const val BACKDATE_S = 30L
    }
}
