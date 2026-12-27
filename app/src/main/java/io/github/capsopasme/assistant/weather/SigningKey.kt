package io.github.capsopasme.assistant.weather

import org.bouncycastle.math.ec.rfc8032.Ed25519
import java.util.Base64

/** Why a file or a pasted text is not a usable private key; the message is for the user. */
class KeyFormatException(message: String) : Exception(message)

/**
 * The Ed25519 private key whose public half was uploaded to the QWeather console.
 *
 * Android only promises Ed25519 signatures for keys generated inside its own keystore, not for an
 * imported one, so signing uses Bouncy Castle's lightweight implementation (no provider is
 * registered; R8 keeps just these classes). One signature is made per token, i.e. at most a few
 * an hour.
 */
class SigningKey private constructor(private val seed: ByteArray) {

    fun sign(message: ByteArray): ByteArray {
        val sig = ByteArray(Ed25519.SIGNATURE_SIZE)
        Ed25519.sign(seed, 0, message, 0, message.size, sig, 0)
        return sig
    }

    /** The public key as the console expects it, to compare with (or upload as) the credential's. */
    fun publicPem(): String {
        val pk = ByteArray(Ed25519.PUBLIC_KEY_SIZE)
        Ed25519.generatePublicKey(seed, 0, pk, 0)
        return "-----BEGIN PUBLIC KEY-----\n" + Base64.getEncoder().encodeToString(SPKI_PREFIX + pk) + "\n-----END PUBLIC KEY-----"
    }

    // by content: the account is read from the settings for every refresh, its token should last
    override fun equals(other: Any?) = other is SigningKey && seed.contentEquals(other.seed)
    override fun hashCode() = seed.contentHashCode()

    /** What is stored (encrypted, see SecretStore): the 32-byte seed. */
    fun encoded(): String = Base64.getEncoder().encodeToString(seed)

    companion object {
        private const val SEED = Ed25519.SECRET_KEY_SIZE
        /** 1.3.101.112 as a DER object identifier */
        private val OID_ED25519 = byteArrayOf(0x06, 0x03, 0x2B, 0x65, 0x70)
        /** SubjectPublicKeyInfo header in front of the 32 key bytes */
        private val SPKI_PREFIX = byteArrayOf(0x30, 0x2A, 0x30, 0x05) + OID_ED25519 + byteArrayOf(0x03, 0x21, 0x00)
        private val PEM = Regex("-----BEGIN ([A-Z0-9 ]+)-----(.*?)-----END \\1-----", RegexOption.DOT_MATCHES_ALL)

        fun decode(stored: String): SigningKey? = runCatching { Base64.getDecoder().decode(stored) }.getOrNull()
            ?.takeIf { it.size == SEED }?.let { SigningKey(it) }

        /**
         * Reads what `openssl genpkey -algorithm ED25519` writes (PKCS#8 PEM), also without the
         * BEGIN / END lines, with Windows line ends, a byte order mark, or squeezed onto one line
         * by a chat app or a config file ("\n" as two characters).
         */
        fun parse(text: String): SigningKey {
            val t = text.removePrefix("\uFEFF").replace("\\r", "").replace("\\n", "\n").trim()
            if (t.isEmpty()) throw KeyFormatException("内容是空的")
            // a file may hold several blocks (private and public key together): the private one counts
            val blocks = PEM.findAll(t).map { it.groupValues[1] to it.groupValues[2] }.toList()
            val body = if (blocks.isEmpty()) {
                if ("-----" in t) throw KeyFormatException("密钥不完整：缺少 BEGIN 或 END 行")
                t
            } else {
                blocks.firstOrNull { it.first == "PRIVATE KEY" }?.second ?: throw KeyFormatException(
                    when (val kind = blocks.first().first) {
                        "PUBLIC KEY" -> "这是公钥。公钥上传到和风控制台，这里要导入私钥（ed25519-private.pem）"
                        "ENCRYPTED PRIVATE KEY" -> "这个私钥有密码保护，请导入没有密码的私钥"
                        "OPENSSH PRIVATE KEY" -> "这是 OpenSSH 格式的私钥，请用 openssl genpkey -algorithm ED25519 生成"
                        else -> "不支持的密钥类型（$kind），和风天气需要 Ed25519 私钥"
                    }
                )
            }
            val der = try {
                Base64.getDecoder().decode(body.filterNot { it.isWhitespace() })
            } catch (e: IllegalArgumentException) {
                throw KeyFormatException("不是有效的私钥文件")
            }
            return SigningKey(seedOf(der))
        }

        /** PrivateKeyInfo ::= SEQUENCE { version, AlgorithmIdentifier, OCTET STRING { OCTET STRING seed } … } */
        private fun seedOf(der: ByteArray): ByteArray {
            val r = Der(der)
            val info = r.open(0x30) ?: throw KeyFormatException("不是有效的私钥文件")
            info.open(0x02) ?: throw if (info.peek() == 0x30) {
                KeyFormatException("这是公钥。公钥上传到和风控制台，这里要导入私钥（ed25519-private.pem）")
            } else KeyFormatException("不是有效的私钥文件")
            val alg = info.open(0x30)?.rest() ?: throw KeyFormatException("不是有效的私钥文件")
            if (alg.size < OID_ED25519.size || !alg.copyOf(OID_ED25519.size).contentEquals(OID_ED25519)) {
                throw KeyFormatException("这不是 Ed25519 私钥（可能是 RSA 或 EC），和风天气只支持 Ed25519")
            }
            val seed = info.open(0x04)?.open(0x04)?.rest()
            if (seed == null || seed.size != SEED) throw KeyFormatException("私钥内容不完整")
            return seed
        }
    }

    /** Just enough DER: definite lengths, one level at a time, never past the end. */
    private class Der(private val b: ByteArray, private var at: Int = 0, private val end: Int = b.size) {
        fun peek(): Int = if (at < end) b[at].toInt() and 0xFF else -1

        /** The next element's content if it has [tag] (and moves past it), else null. */
        fun open(tag: Int): Der? {
            if (peek() != tag || at + 2 > end) return null
            var i = at + 1
            var len = b[i++].toInt() and 0xFF
            if (len >= 0x80) {
                val n = len and 0x7F
                if (n !in 1..2 || i + n > end) return null
                len = 0
                repeat(n) { len = (len shl 8) or (b[i++].toInt() and 0xFF) }
            }
            if (i + len > end) return null
            at = i + len
            return Der(b, i, i + len)
        }

        fun rest(): ByteArray = b.copyOfRange(at, end)
    }
}
