package io.github.capsopasme.assistant.weather

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

class QWeatherAuthTest {
    // made for this test with openssl; belongs to no account. The marker is put together here so
    // that secret scanners don't take it for a leaked key.
    private val begin = "-----BEGIN " + "PRIVATE KEY-----"
    private val end = "-----END " + "PRIVATE KEY-----"
    private val body = "MC4CAQAwBQYDK2VwBCIEIGrEXWXw8gDHzuGPxH5sU3ooeJLtXIMfBlNOP8vSW/EY"
    private val pem = "$begin\n$body\n$end\n"
    private val publicBody = "MCowBQYDK2VwAyEAfmyBrExATloogbeTcdU/uIu1HbaFCbNEkbQmKp5lkFQ="
    private val key = SigningKey.parse(pem)
    private val account = QWeatherAccount("abc.re.qweatherapi.com", "CRED123456", "PROJ123456", "Q123456789", key)

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** checked with the JDK's own Ed25519, not with the library that signed */
    private fun verifies(token: String): Boolean {
        val pub = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(publicBody)))
        return Signature.getInstance("Ed25519").run {
            initVerify(pub)
            update(token.substringBeforeLast('.').toByteArray())
            verify(Base64.getUrlDecoder().decode(token.substringAfterLast('.')))
        }
    }

    private fun part(token: String, i: Int) = JSONObject(String(Base64.getUrlDecoder().decode(token.split('.')[i])))

    @Test fun rfc8032Vectors() {
        val seeds = listOf(
            Triple("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60", "",
                "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"),
            Triple("4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb", "72",
                "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"),
        )
        for ((seed, msg, sig) in seeds) {
            val k = SigningKey.decode(Base64.getEncoder().encodeToString(hex(seed)))!!
            assertArrayEquals(hex(sig), k.sign(hex(msg)))
        }
    }

    @Test fun importsWhatPeopleHave() {
        val same = listOf(
            pem, body, pem.replace("\n", "\r\n"), "\uFEFF$pem", "  \n$pem\n\n", pem.replace("\n", "\\n"),
            "$begin$body$end", "$begin ${body.chunked(20).joinToString(" ")} $end",
            // both keys in one file, either order
            "-----BEGIN PUBLIC KEY-----\n$publicBody\n-----END PUBLIC KEY-----\n$pem",
        )
        for (t in same) assertEquals(key.encoded(), SigningKey.parse(t).encoded())
        assertEquals(key.encoded(), SigningKey.decode(key.encoded())!!.encoded())
        assertTrue(publicBody in key.publicPem())
        // PKCS#8 v2, with the public key appended (written by some libraries)
        val v2 = hex("3051020101300506032b657004220420") + Base64.getDecoder().decode(key.encoded()) + hex("812100") + ByteArray(32)
        assertEquals(key.encoded(), SigningKey.parse(Base64.getEncoder().encodeToString(v2)).encoded())
    }

    @Test fun refusesOtherKeysAndSaysWhy() {
        fun why(t: String) = try { SigningKey.parse(t); fail("accepted: ${t.take(40)}"); "" } catch (e: KeyFormatException) { e.message!! }
        assertTrue("公钥" in why("-----BEGIN PUBLIC KEY-----\n$publicBody\n-----END PUBLIC KEY-----"))
        assertTrue("公钥" in why(publicBody))
        assertTrue("密码" in why("-----BEGIN ENCRYPTED PRIVATE KEY-----\nMIGb\n-----END ENCRYPTED PRIVATE KEY-----"))
        assertTrue("OpenSSH" in why("-----BEGIN OPENSSH PRIVATE KEY-----\nb3Bl\n-----END OPENSSH PRIVATE KEY-----"))
        // P-256 and X25519 (one digit away from Ed25519's identifier)
        assertTrue("Ed25519" in why("MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgeNf/zK+Yi5mqjsP/+6Bcm6zQ/Q4F3l5jXiXZOHKlukahRANCAAQ1MmmphYTmqDRowlxLxlYPaNb7N8mNJtUJgVIiLl9I8fH2exfaofKhCxjo9fLY1flwSPUnUq9XJEQB+45zDxTn"))
        assertTrue("Ed25519" in why("MC4CAQAwBQYDK2VuBCIEIMg0xiZ/va0qvUin3AtmorzgMmrSNghywAN/axMdIZJ2"))
        assertTrue("不完整" in why("$begin\n$body"))
        for (junk in listOf("", "   ", "hello", "MC4CAQAwBQYDK2VwBCIEIGrEXWXw8g==", "MC4C", "////", "{\"a\":1}")) why(junk)
    }

    @Test fun tokenHasExactlyTheFieldsTheServiceWants() {
        var t = 1_800_000_000_000L
        val src = TokenSource { t }
        val token = src.token(account)
        assertTrue(verifies(token))
        assertEquals(setOf("alg", "kid"), part(token, 0).keys().asSequence().toSet())
        assertEquals("EdDSA", part(token, 0).getString("alg"))
        assertEquals("CRED123456", part(token, 0).getString("kid"))
        val p = part(token, 1)
        assertEquals(setOf("iss", "sub", "iat", "exp"), p.keys().asSequence().toSet())
        assertEquals("Q123456789", p.getString("iss"))
        assertEquals("PROJ123456", p.getString("sub"))
        assertEquals(1_800_000_000L - 30, p.getLong("iat"))
        assertEquals(1_800_000_000L - 30 + 900, p.getLong("exp"))
        assertFalse('=' in token)
        // reused while it lasts, renewed a minute before the end, per account, and when the clock goes back
        t += 600_000; assertEquals(token, src.token(account))
        // the account as read from the settings again
        assertEquals(token, src.token(account.copy(key = SigningKey.decode(key.encoded()))))
        t += 215_000; assertNotEquals(token, src.token(account))
        val second = src.token(account)
        assertNotEquals(second, src.token(account.copy(projectId = "OTHER")))
        val third = src.token(account)
        t -= 86_400_000; assertNotEquals(third, src.token(account))
    }

    @Test fun hosts() {
        assertEquals("ab12.re.qweatherapi.com", QWeatherAccount.cleanHost(" https://AB12.re.qweatherapi.com/v7/weather?x=1 "))
        assertEquals("ab12.re.qweatherapi.com", QWeatherAccount.cleanHost("ab12.re.qweatherapi.com."))
        for (bad in listOf("", "abc", "a b.com", "user@evil", "abc..com", "-a.com", "和风.天气")) assertNull(bad, QWeatherAccount.cleanHost(bad))
        assertTrue(QWeatherAccount.legacyHost("devapi.qweather.com"))
        assertEquals(listOf("API Host", "开发者 ID", "私钥"), account.copy(host = "", developerId = "", key = null).problems())
    }

    // --- against a server that behaves like the documentation says ------------------------------

    private var server: HttpServer? = null
    private val seen = ArrayList<Pair<String, String?>>()

    @After fun stop() { server?.stop(0) }

    private fun client(tokens: TokenSource = TokenSource(), answer: (HttpExchange) -> Pair<Int, String>): QWeatherClient {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/") { x ->
            seen += x.requestURI.toString() to x.requestHeaders.getFirst("Connection")
            val (code, text) = answer(x)
            val b = text.toByteArray()
            x.sendResponseHeaders(code, if (b.isEmpty()) -1 else b.size.toLong())
            x.responseBody.use { it.write(b) }
        }
        s.start()
        server = s
        return QWeatherClient(account, tokens) { hostAndPath ->
            assertTrue(hostAndPath.startsWith("abc.re.qweatherapi.com/"))
            URL("http://127.0.0.1:${s.address.port}/" + hostAndPath.substringAfter('/')).openConnection() as HttpURLConnection
        }
    }

    private fun bearer(x: HttpExchange) = x.requestHeaders.getFirst("Authorization").removePrefix("Bearer ")
    private fun error(block: () -> Unit): WeatherException = try { block(); throw AssertionError("no error") } catch (e: WeatherException) { e }

    @Test fun requestsAreSignedAndCoordinatesAreInTheRightOrder() {
        val c = client { x -> if (verifies(bearer(x))) 200 to """{"ok":1}""" else 401 to "" }
        val p = Coord(39.917551, 116.418761)
        c.current(p); c.daily(p); c.hourly(p); c.minutely(p); c.lookup("116.42,39.92", 1); c.alerts(p, last = true)
        assertEquals(
            listOf(
                "/weather/v1/current/39.92/116.42?localTime=true&lang=zh", "/weather/v1/daily/39.92/116.42?days=7&localTime=true&lang=zh",
                "/weather/v1/hourly/39.92/116.42?hours=24&localTime=true&lang=zh", "/v7/minutely/5m?location=116.42,39.92&lang=zh",
                "/geo/v2/city/lookup?location=116.42%2C39.92&number=1&lang=zh", "/weatheralert/v1/current/39.92/116.42?localTime=true&lang=zh",
            ),
            seen.map { it.first },
        )
        assertEquals("close", seen.last().second)
    }

    @Test fun aWrongPhoneClockIsCorrectedOnce() {
        // the phone is an hour behind the server
        val tokens = TokenSource { System.currentTimeMillis() - 3600_000 }
        val c = client(tokens) { x ->
            val p = part(bearer(x), 1)
            val now = System.currentTimeMillis() / 1000
            if (now in p.getLong("iat")..p.getLong("exp")) 200 to """{"ok":1}""" else 401 to ""
        }
        c.current(Coord(1.0, 2.0))
        assertEquals(2, seen.size)
        c.current(Coord(1.0, 2.0))
        assertEquals(3, seen.size)
        assertTrue(tokens.clockOffsetS in 3590..3610)
    }

    @Test fun refusedCredentialsAreNotRetried() {
        val c = client { 401 to """{"error":{"status":401,"title":"Unauthorized"}}""" }
        assertEquals(WeatherError.ACCOUNT, error { c.current(Coord(1.0, 2.0)) }.kind)
        assertEquals(1, seen.size)
    }

    @Test fun errorsAreToldApart() {
        var reply = 200 to ""
        val c = client { reply }
        fun kind(code: Int, title: String) = run {
            reply = code to """{"error":{"status":$code,"type":"x","title":"$title","detail":"d"}}"""
            error { c.current(Coord(1.0, 2.0)) }.kind
        }
        assertEquals(WeatherError.ACCOUNT, kind(403, "Invalid Host"))
        assertEquals(WeatherError.ACCOUNT, kind(403, "NO CREDIT"))
        assertEquals(WeatherError.ACCOUNT, kind(403, "Account Suspension"))
        assertEquals(WeatherError.NO_DATA, kind(403, "Forbidden"))
        assertEquals(WeatherError.NO_DATA, kind(400, "Data Not Available"))
        assertEquals(WeatherError.NO_DATA, kind(400, "No Such Location"))
        assertEquals(WeatherError.RATE, kind(429, "Too Many Requests"))
        assertEquals(WeatherError.QUOTA, kind(429, "Over Monthly Limit"))
        assertEquals(WeatherError.SERVER, kind(500, "Unknown Error"))
        // the older endpoints: HTTP 200, the result in "code"
        reply = 200 to """{"code":"204"}"""; assertEquals(WeatherError.NO_DATA, error { c.minutely(Coord(1.0, 2.0)) }.kind)
        reply = 200 to """{"code":"200","minutely":[]}"""; c.minutely(Coord(1.0, 2.0))
        // a hotel WLAN: its login page, or a redirect to it (never followed: it would get the token)
        reply = 200 to "<html>login</html>"; assertEquals(WeatherError.NETWORK, error { c.current(Coord(1.0, 2.0)) }.kind)
        reply = 302 to ""; assertEquals(WeatherError.NETWORK, error { c.current(Coord(1.0, 2.0)) }.kind)
    }

    @Test fun nothingIsSentWithoutACompleteAccount() {
        val e = error { QWeatherClient(account.copy(developerId = ""), TokenSource()) { throw AssertionError("connected") }.current(Coord(1.0, 2.0)) }
        assertEquals(WeatherError.CONFIG, e.kind)
        assertTrue("开发者 ID" in e.message!!)
    }
}
