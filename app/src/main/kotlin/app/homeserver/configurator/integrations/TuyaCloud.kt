package app.homeserver.configurator.integrations

import app.homeserver.configurator.core.AppJson
import app.homeserver.configurator.core.Net
import app.homeserver.configurator.core.digest
import app.homeserver.configurator.core.fetchText
import app.homeserver.configurator.core.toHex
import app.homeserver.configurator.scan.CloudDevice
import app.homeserver.configurator.scan.Ecosystem
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.io.IOException
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

enum class TuyaRegion(val label: String, val url: String) {
    EU("Europa", "https://openapi.tuyaeu.com"),
    US("USA", "https://openapi.tuyaus.com"),
    CN("Chiny", "https://openapi.tuyacn.com"),
    IN("Indie", "https://openapi.tuyain.com"),
}

object TuyaSigner {
    /** Podpis Tuya OpenAPI v2: HMAC-SHA256 z identyfikatora, tokenu, czasu, nonce i kanonicznego żądania. */
    fun sign(
        accessId: String,
        secret: String,
        token: String,
        timestamp: Long,
        nonce: String,
        method: String,
        pathAndQuery: String,
        body: String = "",
    ): String {
        val canonical = "$method\n${digest("SHA-256", body.toByteArray()).toHex()}\n\n$pathAndQuery"
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }
        return mac.doFinal("$accessId$token$timestamp$nonce$canonical".toByteArray()).toHex().uppercase()
    }
}

/** Oficjalne Tuya IoT Platform OpenAPI, na danych projektu założonego przez użytkownika. */
class TuyaCloudClient(
    private val accessId: String,
    private val secret: String,
    private val baseUrl: String,
) {
    suspend fun devices(uid: String): List<CloudDevice> {
        val token = (get("v1.0/token", mapOf("grant_type" to "1"), "") as? JsonObject)
            ?.get("access_token")?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?: throw IOException("Tuya nie wydała tokenu")
        val result = get("v1.0/users/$uid/devices", emptyMap(), token)
        return parseDevices(result)
    }

    private suspend fun get(path: String, query: Map<String, String>, token: String): JsonElement? {
        val url: HttpUrl = baseUrl.toHttpUrl().newBuilder().addPathSegments(path)
            .apply { query.toSortedMap().forEach { (k, v) -> addQueryParameter(k, v) } }.build()
        val signed = url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: "")
        val t = System.currentTimeMillis()
        val nonce = UUID.randomUUID().toString()
        val request = Request.Builder().url(url)
            .header("client_id", accessId)
            .header("sign", TuyaSigner.sign(accessId, secret, token, t, nonce, "GET", signed))
            .header("sign_method", "HMAC-SHA256")
            .header("t", t.toString())
            .header("nonce", nonce)
            .apply { if (token.isNotEmpty()) header("access_token", token) }
            .build()
        val response = Net.http.fetchText(request)
        val json = try {
            AppJson.parseToJsonElement(response.body).jsonObject
        } catch (_: SerializationException) {
            throw IOException("Tuya: HTTP ${response.code}")
        }
        if ((json["success"] as? JsonPrimitive)?.contentOrNull != "true") {
            val code = (json["code"] as? JsonPrimitive)?.contentOrNull
            throw IOException(explain(code, (json["msg"] as? JsonPrimitive)?.contentOrNull))
        }
        return json["result"]
    }

    companion object {
        private fun explain(code: String?, msg: String?): String = when (code) {
            "1004" -> "Tuya: błędny podpis. Sprawdź Access ID i Access Secret"
            "1106" -> "Tuya: brak uprawnień. Sprawdź UID i podpięcie konta aplikacji do projektu"
            "2007" -> "Tuya: projekt nie zezwala na ten adres IP"
            "28841105" -> "Tuya: włącz w projekcie usługę „IoT Core”"
            else -> "Tuya: ${msg ?: "nieznany błąd"} (kod $code)"
        }

        fun parseDevices(result: JsonElement?): List<CloudDevice> {
            val list = result as? JsonArray ?: (result as? JsonObject)?.get("list") as? JsonArray ?: return emptyList()
            return list.filterIsInstance<JsonObject>().mapNotNull { d ->
                fun s(k: String) = (d[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                val id = s("id") ?: return@mapNotNull null
                val name = s("name") ?: s("product_name") ?: id
                val label = "$name ${s("product_name").orEmpty()} ${s("model").orEmpty()}"
                CloudDevice(
                    id = id,
                    name = name,
                    model = s("product_name") ?: s("model"),
                    mac = s("mac"),
                    ip = s("ip"),
                    category = s("category"),
                    key = s("local_key"),
                    bleOnly = false,
                    ecosystem = if (label.contains("ilife", ignoreCase = true)) Ecosystem.ILIFE else Ecosystem.TUYA,
                )
            }
        }

        /** Kategoria Tuya „sd” to odkurzacz (扫地机). */
        const val VACUUM_CATEGORY = "sd"
    }
}
