package app.homeserver.configurator.integrations

import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.core.AppJson
import app.homeserver.configurator.core.Net
import app.homeserver.configurator.core.shortMessage
import app.homeserver.configurator.scan.normalizeMac
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import java.io.IOException
import java.util.concurrent.TimeUnit

data class HaEntity(val id: String, val name: String, val state: String)

data class HaSnapshot(val entities: List<HaEntity>, val macs: Set<String>, val identifiers: Set<String>)

interface HomeAssistantApi {
    @GET("api/")
    suspend fun ping(@Header("Authorization") auth: String): Response<ResponseBody>

    @GET("api/states")
    suspend fun states(@Header("Authorization") auth: String): Response<ResponseBody>

    @POST("api/template")
    suspend fun template(@Header("Authorization") auth: String, @Body body: RequestBody): Response<ResponseBody>
}

class HomeAssistantClient(url: String, token: String) {
    private val auth = "Bearer $token"
    private val api: HomeAssistantApi = Retrofit.Builder()
        .baseUrl(url.trimEnd('/').plus("/").toHttpUrlOrNull() ?: throw IllegalArgumentException("Nieprawidłowy adres Home Assistanta"))
        .client(Net.http.newBuilder().readTimeout(30, TimeUnit.SECONDS).build())
        .build().create(HomeAssistantApi::class.java)

    suspend fun test(): ActionResult = try {
        when (val code = api.ping(auth).code()) {
            200 -> ActionResult(true, "Home Assistant: token działa")
            401 -> ActionResult(false, "Home Assistant odrzucił token")
            else -> ActionResult(false, "Home Assistant: HTTP $code")
        }
    } catch (e: IOException) {
        ActionResult(false, "Home Assistant nie odpowiada: ${e.shortMessage()}")
    }

    suspend fun snapshot(): HaSnapshot {
        val states = text(api.states(auth))
        // /api/states nie zawiera adresów MAC, a rejestr urządzeń da się odczytać szablonem.
        val registry = try {
            text(api.template(auth, buildJsonObject { put("template", REGISTRY_TEMPLATE) }.toString().toRequestBody("application/json".toMediaType())))
        } catch (_: IOException) {
            "" // token bez uprawnień administratora: zostaje dopasowanie po nazwach
        }
        val (macs, ids) = parseRegistry(registry)
        return HaSnapshot(parseStates(states), macs, ids)
    }

    private suspend fun text(response: Response<ResponseBody>): String {
        if (!response.isSuccessful) throw IOException("Home Assistant: HTTP ${response.code()}")
        return withContext(Dispatchers.IO) { response.body()?.string().orEmpty() }
    }

    companion object {
        private const val REGISTRY_TEMPLATE =
            "{% for d in states | map(attribute='entity_id') | map('device_id') | reject('none') | unique %}" +
                "{% for c in device_attr(d,'connections') or [] %}C|{{ c[1] }}\n{% endfor %}" +
                "{% for i in device_attr(d,'identifiers') or [] %}I|{{ i[1] }}\n{% endfor %}{% endfor %}"

        fun parseStates(json: String): List<HaEntity> = try {
            (AppJson.parseToJsonElement(json) as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { o ->
                val id = (o["entity_id"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val name = ((o["attributes"] as? JsonObject)?.get("friendly_name") as? JsonPrimitive)?.contentOrNull
                HaEntity(id, name ?: id, (o["state"] as? JsonPrimitive)?.contentOrNull.orEmpty())
            }
        } catch (_: SerializationException) {
            throw IOException("Home Assistant zwrócił nieczytelną listę encji")
        }

        fun parseRegistry(text: String): Pair<Set<String>, Set<String>> {
            val macs = mutableSetOf<String>()
            val ids = mutableSetOf<String>()
            text.lineSequence().map { it.trim() }.forEach { line ->
                val value = line.substringAfter('|', "")
                if (value.isNotEmpty()) {
                    // Tasmota podaje MAC jako identyfikator, inne integracje jako połączenie.
                    normalizeMac(value)?.let { macs += it }
                    if (line.startsWith("I|")) ids += value.lowercase()
                }
            }
            return macs to ids
        }
    }
}
