package app.homeserver.configurator.integrations

import app.homeserver.configurator.core.AppJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

data class YeelightState(val on: Boolean, val brightness: Int?)

/** Protokół LAN Yeelight: polecenia JSON zakończone CRLF na porcie 55443. */
class YeelightClient(private val port: Int = 55443) {
    suspend fun state(ip: String): YeelightState {
        val result = send(ip, "get_prop", listOf(JsonPrimitive("power"), JsonPrimitive("bright")))
        fun at(i: Int) = (result.getOrNull(i) as? JsonPrimitive)?.contentOrNull
        return YeelightState(at(0) == "on", at(1)?.toIntOrNull())
    }

    suspend fun toggle(ip: String) {
        send(ip, "toggle", emptyList())
    }

    suspend fun setBrightness(ip: String, percent: Int) {
        send(ip, "set_bright", listOf(JsonPrimitive(percent.coerceIn(1, 100)), JsonPrimitive("smooth"), JsonPrimitive(400)))
    }

    private suspend fun send(ip: String, method: String, params: List<JsonElement>): JsonArray = withContext(Dispatchers.IO) {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(ip, port), 2_000)
            socket.soTimeout = 3_000
            socket.getOutputStream().write("""{"id":1,"method":"$method","params":${JsonArray(params)}}""".plus("\r\n").toByteArray())
            val reader = socket.getInputStream().bufferedReader()
            // Między poleceniem a odpowiedzią mogą przyjść powiadomienia "props" bez pola id.
            repeat(10) {
                val line = reader.readLine() ?: throw IOException("Żarówka zamknęła połączenie; sprawdź „LAN Control”")
                val obj = AppJson.parseToJsonElement(line).jsonObject
                if ((obj["id"] as? JsonPrimitive)?.int != 1) return@repeat
                (obj["error"] as? kotlinx.serialization.json.JsonObject)?.let {
                    throw IOException("Yeelight: ${it["message"]?.jsonPrimitive?.contentOrNull}")
                }
                return@withContext obj["result"] as? JsonArray ?: JsonArray(emptyList())
            }
            throw IOException("Brak odpowiedzi żarówki")
        }
    }
}
