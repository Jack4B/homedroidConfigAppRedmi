package app.homeserver.configurator.integrations

import app.homeserver.configurator.core.AppJson
import app.homeserver.configurator.core.Net
import app.homeserver.configurator.core.digest
import app.homeserver.configurator.core.fetchText
import app.homeserver.configurator.scan.CloudDevice
import app.homeserver.configurator.scan.Ecosystem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64

@kotlinx.serialization.Serializable
data class XiaomiSession(val userId: String, val ssecurity: String, val serviceToken: String)

enum class XiaomiServer(val code: String, val label: String) {
    DE("de", "Europa (de)"),
    CN("cn", "Chiny (cn)"),
    RU("ru", "Rosja (ru)"),
    US("us", "USA (us)"),
    SG("sg", "Singapur (sg)"),
    I2("i2", "Indie (i2)");

    val api: String get() = if (this == CN) "https://api.io.mi.com/app" else "https://$code.api.io.mi.com/app"
}

/** RC4 z odrzuceniem 1024 bajtów i podpis SHA-1: szyfrowanie, którego używa API Mi Home. */
object XiaomiCrypto {
    private val b64 = Base64.getEncoder()
    private val unb64 = Base64.getDecoder()

    fun nonce(nowMillis: Long, random: ByteArray = ByteArray(8).also { SecureRandom().nextBytes(it) }): String {
        val minutes = (nowMillis / 60_000).toInt()
        return b64.encodeToString(random + ByteArray(4) { (minutes ushr (24 - 8 * it)).toByte() })
    }

    fun signedNonce(ssecurity: String, nonce: String): String =
        b64.encodeToString(digest("SHA-256", unb64.decode(ssecurity) + unb64.decode(nonce)))

    fun rc4(key: String, data: ByteArray): ByteArray {
        val k = unb64.decode(key)
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0..255) {
            j = (j + s[i] + (k[i % k.size].toInt() and 255)) and 255
            s[i] = s[j].also { s[j] = s[i] }
        }
        var a = 0
        var b = 0
        fun next(): Int {
            a = (a + 1) and 255
            b = (b + s[a]) and 255
            s[a] = s[b].also { s[b] = s[a] }
            return s[(s[a] + s[b]) and 255]
        }
        repeat(1024) { next() }
        return ByteArray(data.size) { (data[it].toInt() xor next()).toByte() }
    }

    fun encrypt(key: String, text: String): String = b64.encodeToString(rc4(key, text.toByteArray()))

    fun decrypt(key: String, text: String): String = String(rc4(key, unb64.decode(text)))

    fun signature(path: String, params: Map<String, String>, signedNonce: String): String {
        val parts = listOf("POST", path) + params.map { "${it.key}=${it.value}" } + signedNonce
        return b64.encodeToString(digest("SHA-1", parts.joinToString("&").toByteArray()))
    }

    fun form(path: String, data: String, ssecurity: String, nonce: String): Map<String, String> {
        val signed = signedNonce(ssecurity, nonce)
        val plain = linkedMapOf("data" to data)
        plain["rc4_hash__"] = signature(path, plain, signed)
        val sealed = LinkedHashMap(plain.mapValues { encrypt(signed, it.value) })
        sealed["signature"] = signature(path, sealed, signed)
        sealed["ssecurity"] = ssecurity
        sealed["_nonce"] = nonce
        return sealed
    }
}

/**
 * Lista urządzeń Mi Home. Użytkownik loguje się na oficjalnej stronie Xiaomi w WebView (tam też
 * 2FA i captcha); aplikacja nie widzi hasła, a jedynie wymienia ciasteczko sesji na token usługi.
 * Xiaomi nie publikuje tego API: to ten sam protokół, którego używają integracje społeczności HA.
 */
class XiaomiCloudClient {
    suspend fun exchange(userId: String, passToken: String): XiaomiSession = withContext(Dispatchers.IO) {
        val jar = MemoryCookies()
        val client = Net.http.newBuilder().cookieJar(jar).build()
        jar.put(ACCOUNT_URL.toHttpUrl(), "userId", userId)
        jar.put(ACCOUNT_URL.toHttpUrl(), "passToken", passToken)
        val login = client.fetchText(
            Request.Builder().url("$ACCOUNT_URL/pass/serviceLogin?sid=$SID&_json=true").header("User-Agent", AGENT).build(),
        )
        val json = try {
            AppJson.parseToJsonElement(login.body.removePrefix("&&&START&&&")).jsonObject
        } catch (_: SerializationException) {
            throw IOException("Xiaomi: nieczytelna odpowiedź logowania")
        }
        fun s(k: String) = (json[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val ssecurity = s("ssecurity")
        val location = s("location")
        if (ssecurity == null || location == null) throw IOException("Sesja Xiaomi wygasła, zaloguj się ponownie")
        val target = location.toHttpUrl()
        if (!target.isHttps || !isXiaomiHost(target.host)) throw IOException("Xiaomi: nieoczekiwane przekierowanie")
        client.fetchText(Request.Builder().url(target).header("User-Agent", AGENT).build())
        val token = jar.value("serviceToken") ?: throw IOException("Xiaomi nie wydało tokenu usługi")
        XiaomiSession(s("userId") ?: userId, ssecurity, token)
    }

    suspend fun devices(session: XiaomiSession, server: XiaomiServer): List<CloudDevice> {
        val path = "/home/device_list"
        val data = """{"getVirtualModel":true,"getHuamiDevices":1,"get_split_device":false,"support_smart_home":true}"""
        val nonce = XiaomiCrypto.nonce(System.currentTimeMillis())
        val form = XiaomiCrypto.form(path, data, session.ssecurity, nonce)
        val url = "${server.api}$path".toHttpUrl().newBuilder().apply { form.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
        val request = Request.Builder().url(url)
            .header("User-Agent", AGENT)
            .header("Accept-Encoding", "identity")
            .header("x-xiaomi-protocal-flag-cli", "PROTOCAL-HTTP2")
            .header("MIOT-ENCRYPT-ALGORITHM", "ENCRYPT-RC4")
            .header(
                "Cookie",
                "userId=${session.userId}; yetAnotherServiceToken=${session.serviceToken}; serviceToken=${session.serviceToken}; locale=en_GB; channel=MI_APP_STORE",
            )
            .post(ByteArray(0).toRequestBody())
            .build()
        val response = Net.http.fetchText(request)
        if (response.code == 401 || response.code == 403) throw IOException("Sesja Xiaomi wygasła, zaloguj się ponownie")
        if (response.code != 200) throw IOException("Xiaomi: HTTP ${response.code}")
        val signed = XiaomiCrypto.signedNonce(session.ssecurity, nonce)
        val json = try {
            XiaomiCrypto.decrypt(signed, response.body.trim())
        } catch (_: IllegalArgumentException) {
            throw IOException("Xiaomi: nieczytelna lista urządzeń")
        }
        return parseDevices(json)
    }

    private class MemoryCookies : CookieJar {
        private val cookies = mutableListOf<Cookie>()

        @Synchronized
        override fun loadForRequest(url: HttpUrl): List<Cookie> = cookies.filter { it.matches(url) }

        @Synchronized
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            cookies.forEach { c ->
                this.cookies.removeAll { it.name == c.name && it.domain == c.domain && it.path == c.path }
                this.cookies += c
            }
        }

        fun put(url: HttpUrl, name: String, value: String) =
            saveFromResponse(url, listOf(Cookie.Builder().name(name).value(value).domain(url.host).path("/").secure().build()))

        @Synchronized
        fun value(name: String): String? = cookies.lastOrNull { it.name == name && it.value.isNotEmpty() }?.value
    }

    companion object {
        const val ACCOUNT_URL = "https://account.xiaomi.com"
        private const val SID = "xiaomiio"
        const val LOGIN_PAGE = "$ACCOUNT_URL/pass/serviceLogin?sid=$SID"
        private const val AGENT = "Android-7.1.1-1.0.0-ONEPLUS A3010-136-HOMEDROIDCONFIG APP/xiaomi.smarthome APPV/62830"

        fun isXiaomiHost(host: String): Boolean =
            listOf("xiaomi.com", "mi.com", "xiaomi.net").any { host == it || host.endsWith(".$it") }

        fun parseDevices(json: String): List<CloudDevice> {
            val root = try {
                AppJson.parseToJsonElement(json).jsonObject
            } catch (_: SerializationException) {
                throw IOException("Xiaomi: nieczytelna lista urządzeń")
            }
            val list = (root["result"] as? JsonObject)?.get("list") as? JsonArray
                ?: throw IOException("Xiaomi: ${(root["message"] as? JsonPrimitive)?.contentOrNull ?: "brak listy urządzeń"}")
            return list.filterIsInstance<JsonObject>().mapNotNull { d ->
                fun s(k: String) = (d[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                val did = s("did") ?: return@mapNotNull null
                val model = s("model")
                CloudDevice(
                    id = did,
                    name = s("name") ?: model ?: did,
                    model = model,
                    mac = s("mac"),
                    ip = s("localip"),
                    category = model?.split('.')?.getOrNull(1),
                    key = s("token"),
                    // Identyfikatory "blt." dostają urządzenia widziane wyłącznie przez Bluetooth.
                    bleOnly = did.startsWith("blt."),
                    ecosystem = if (model?.startsWith("yeelink.light") == true) Ecosystem.YEELIGHT else Ecosystem.XIAOMI,
                )
            }
        }
    }
}
