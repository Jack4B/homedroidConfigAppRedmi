package app.homeserver.configurator.integrations

import app.homeserver.configurator.core.AppJson
import app.homeserver.configurator.core.HttpText
import app.homeserver.configurator.core.Net
import app.homeserver.configurator.core.await
import app.homeserver.configurator.core.fetchText
import app.homeserver.configurator.data.SecretStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.Request
import java.io.IOException

data class MqttSettings(val host: String, val port: Int, val user: String, val password: String)

data class TasmotaStatus(
    val name: String?,
    val hostname: String?,
    val mac: String?,
    val version: String?,
    val model: String?,
    val power: Boolean?,
    val mqttHost: String?,
    val mqttPort: Int?,
    /** Urządzenie jest Tasmotą, ale wymaga hasła WWW. */
    val locked: Boolean = false,
)

object TasmotaCommands {
    /**
     * Polecenia konfigurujące MQTT. Średnik rozdziela polecenia w `Backlog`, więc wartość,
     * która go zawiera, musi pójść osobnym żądaniem. Hasło jest zawsze ostatnie przed restartem.
     */
    fun mqttSetup(mqtt: MqttSettings): List<String> {
        require(mqtt.host.isNotBlank() && mqtt.host != "localhost" && !mqtt.host.startsWith("127.")) {
            "Tasmota potrzebuje adresu telefonu w sieci LAN, nie 127.0.0.1"
        }
        require(mqtt.port in 1..65535) { "Nieprawidłowy port MQTT" }
        val items = listOf(
            "SetOption3" to "1",
            "MqttHost" to mqtt.host,
            "MqttPort" to mqtt.port.toString(),
            // "0" czyści pole; pusta wartość tylko odczytałaby ustawienie.
            "MqttUser" to mqtt.user.ifEmpty { "0" },
            "MqttPassword" to mqtt.password.ifEmpty { "0" },
            "SetOption19" to "0",
            "Timezone" to "99",
        )
        require(items.none { (_, v) -> v.any { it == '\n' || it == '\r' } }) { "Niedozwolony znak nowej linii" }
        val (separate, batch) = items.partition { ';' in it.second }
        val backlog = "Backlog " + batch.joinToString("; ") { "${it.first} ${it.second}" }
        return separate.map { "${it.first} ${it.second}" } + backlog
    }
}

object TasmotaParser {
    fun status(json: String): TasmotaStatus? {
        val root = try {
            AppJson.parseToJsonElement(json) as? JsonObject
        } catch (_: SerializationException) {
            null
        } ?: return null
        if (root["WARNING"] != null && json.contains("user=", ignoreCase = true)) {
            return TasmotaStatus(null, null, null, null, null, null, null, null, locked = true)
        }
        val status = root["Status"] as? JsonObject ?: return null
        val net = root["StatusNET"] as? JsonObject
        val fw = root["StatusFWR"] as? JsonObject
        val mqtt = root["StatusMQT"] as? JsonObject
        val sts = root["StatusSTS"] as? JsonObject
        val friendly = (status["FriendlyName"] as? JsonArray)?.firstOrNull() as? JsonPrimitive
        val power = sts?.text("POWER") ?: sts?.text("POWER1")
        return TasmotaStatus(
            name = (status.text("DeviceName") ?: friendly?.contentOrNull)?.takeIf { it.isNotBlank() },
            hostname = net?.text("Hostname"),
            mac = net?.text("Mac"),
            version = fw?.text("Version"),
            model = fw?.text("Hardware"),
            power = power?.let { it.equals("ON", ignoreCase = true) },
            mqttHost = mqtt?.text("MqttHost"),
            mqttPort = mqtt?.text("MqttPort")?.toIntOrNull(),
        )
    }

    fun power(json: String): Boolean? {
        val obj = runCatching { AppJson.parseToJsonElement(json).jsonObject }.getOrNull() ?: return null
        return (obj.text("POWER") ?: obj.text("POWER1"))?.equals("ON", ignoreCase = true)
    }

    private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull
}

class TasmotaClient(private val secrets: SecretStore) {
    private val password: String? get() = secrets.get("tasmota.password")

    /** Port niestandardowy tylko w testach (`host:port`). */
    private fun base(ip: String): HttpUrl.Builder {
        val host = ip.substringBefore(':')
        return HttpUrl.Builder().scheme("http").host(host).port(ip.substringAfter(':', "80").toInt())
    }

    private suspend fun command(ip: String, cmnd: String, attempts: Int = 2): HttpText {
        val url = base(ip).addPathSegment("cm").apply {
            password?.let { addQueryParameter("user", "admin"); addQueryParameter("password", it) }
            addQueryParameter("cmnd", cmnd)
        }.build()
        var last: IOException? = null
        repeat(attempts) { i ->
            try {
                return Net.lanHttp.fetchText(Request.Builder().url(url).build())
            } catch (e: IOException) {
                last = e
                if (i < attempts - 1) delay(700)
            }
        }
        throw last ?: IOException("Brak odpowiedzi")
    }

    suspend fun status(ip: String, quick: Boolean = false): TasmotaStatus? = try {
        val r = command(ip, "Status 0", if (quick) 1 else 2)
        TasmotaParser.status(r.body) ?: TasmotaStatus(null, null, null, null, null, null, null, null, locked = true)
            .takeIf { r.code == 401 && r.body.contains("tasmota", ignoreCase = true) }
    } catch (_: IOException) {
        null
    }

    suspend fun setPower(ip: String, on: Boolean): Boolean {
        val r = command(ip, if (on) "Power On" else "Power Off", attempts = 1)
        return r.code == 200 && TasmotaParser.power(r.body) == on
    }

    suspend fun toggle(ip: String): Boolean? = TasmotaParser.power(command(ip, "Power Toggle", attempts = 1).body)

    /** Plik `.dmp` w formacie, który przyjmuje „Restore Configuration” Tasmoty. */
    suspend fun downloadConfig(ip: String): ByteArray = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(base(ip).addPathSegment("dl").build())
            .apply { password?.let { header("Authorization", Credentials.basic("admin", it)) } }.build()
        Net.lanHttp.newCall(request).await().use { r ->
            val bytes = r.body?.bytes()
            // Strona logowania to też HTTP 200, ale HTML.
            if (!r.isSuccessful || bytes == null || bytes.size < 1024 || bytes.first() == '<'.code.toByte()) {
                throw IOException("Gniazdko nie wydało kopii konfiguracji")
            }
            bytes
        }
    }

    suspend fun applyMqtt(ip: String, mqtt: MqttSettings) {
        for (cmnd in TasmotaCommands.mqttSetup(mqtt)) {
            val r = command(ip, cmnd)
            if (r.code != 200 || r.body.contains("\"WARNING\"")) throw IOException("Tasmota odrzuciła polecenie (hasło WWW?)")
            // Zmiana pojedynczego ustawienia MQTT restartuje gniazdko.
            if (!cmnd.startsWith("Backlog")) awaitOnline(ip)
        }
        val after = awaitOnline(ip) ?: throw IOException("Gniazdko nie wróciło do sieci po restarcie")
        if (after.mqttHost != mqtt.host || after.mqttPort != mqtt.port) {
            throw IOException("Po restarcie gniazdko zgłasza MQTT ${after.mqttHost}:${after.mqttPort}")
        }
    }

    private suspend fun awaitOnline(ip: String): TasmotaStatus? {
        delay(5_000)
        repeat(10) {
            status(ip, quick = true)?.let { return it }
            delay(2_000)
        }
        return null
    }
}
