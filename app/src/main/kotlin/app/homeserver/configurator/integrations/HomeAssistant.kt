package app.homeserver.configurator.integrations

import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.core.AppJson
import app.homeserver.configurator.core.Net
import app.homeserver.configurator.core.shortMessage
import app.homeserver.configurator.scan.normalizeMac
import app.homeserver.configurator.integrations.HaFlow.text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Path
import java.io.IOException
import java.util.concurrent.TimeUnit

data class HaEntity(val id: String, val name: String, val state: String)

data class HaSnapshot(val entities: List<HaEntity>, val macs: Set<String>, val identifiers: Set<String>)

interface HomeAssistantApi {
    @GET("api/")
    suspend fun ping(@Header("Authorization") auth: String): Response<ResponseBody>

    @GET("api/states")
    suspend fun states(@Header("Authorization") auth: String): Response<ResponseBody>

    @GET("api/config/config_entries/entry")
    suspend fun entries(@Header("Authorization") auth: String): Response<ResponseBody>

    @POST("api/config/config_entries/flow")
    suspend fun startFlow(@Header("Authorization") auth: String, @Body body: RequestBody): Response<ResponseBody>

    @POST("api/config/config_entries/flow/{id}")
    suspend fun continueFlow(@Header("Authorization") auth: String, @Path("id") id: String, @Body body: RequestBody): Response<ResponseBody>

    @DELETE("api/config/config_entries/flow/{id}")
    suspend fun cancelFlow(@Header("Authorization") auth: String, @Path("id") id: String): Response<ResponseBody>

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

    suspend fun entries(): List<HaEntry> = parseEntries(text(api.entries(auth)))

    /**
     * Dodaje integrację tak jak przycisk „Dodaj integrację”. Wymaga tokenu administratora.
     * Niedokończony formularz jest zamykany, żeby nie wisiał w HA.
     */
    suspend fun addIntegration(domain: String, known: Map<String, JsonElement>, menu: List<String> = emptyList()): HaFlowResult {
        var step = try {
            json(api.startFlow(auth, body(buildJsonObject { put("handler", domain) })))
        } catch (e: IOException) {
            return HaFlowResult.Failed(e.shortMessage())
        }
        var open: String? = null
        try {
            repeat(MAX_STEPS) {
                open = step.text("flow_id")
                val reply = when (step.text("type")) {
                    "create_entry" -> { open = null; return HaFlowResult.Added }
                    "abort" -> { open = null; return HaFlow.abort(step.text("reason")) }
                    "menu" -> HaFlow.menuChoice(step["menu_options"], menu)
                    "form" -> {
                        (step["errors"] as? JsonObject)?.values?.firstOrNull()?.let {
                            return HaFlow.error((it as? JsonPrimitive)?.contentOrNull ?: "unknown")
                        }
                        HaFlow.answer(step["data_schema"] as? JsonArray ?: JsonArray(emptyList()), known)
                    }
                    else -> null
                }
                val id = open
                if (reply == null || id == null) return HaFlowResult.Failed("Home Assistant pyta o dodatkowe dane; dokończ tam ręcznie")
                step = json(api.continueFlow(auth, id, body(reply)))
            }
            return HaFlowResult.Failed("Home Assistant nie zakończył dodawania")
        } catch (e: IOException) {
            return HaFlowResult.Failed(e.shortMessage())
        } finally {
            open?.let { id ->
                withContext(NonCancellable) {
                    try {
                        api.cancelFlow(auth, id).body()?.close()
                    } catch (_: IOException) {
                        // HA sam porzuci formularz przy restarcie
                    }
                }
            }
        }
    }

    private fun body(json: JsonObject): RequestBody = json.toString().toRequestBody("application/json".toMediaType())

    private suspend fun json(response: Response<ResponseBody>): JsonObject = try {
        AppJson.parseToJsonElement(text(response)) as? JsonObject
    } catch (_: SerializationException) {
        null
    } ?: throw IOException("Home Assistant zwrócił nieczytelną odpowiedź")

    private suspend fun text(response: Response<ResponseBody>): String {
        if (response.code() == 401) throw IOException("Home Assistant odrzucił token albo nie należy on do administratora")
        if (!response.isSuccessful) throw IOException("Home Assistant: HTTP ${response.code()}")
        return withContext(Dispatchers.IO) { response.body()?.string().orEmpty() }
    }

    companion object {
        private const val MAX_STEPS = 6

        fun parseEntries(json: String): List<HaEntry> = try {
            (AppJson.parseToJsonElement(json) as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { o ->
                HaEntry(o.text("domain") ?: return@mapNotNull null, o.text("title").orEmpty(), o.text("state").orEmpty())
            }
        } catch (_: SerializationException) {
            throw IOException("Home Assistant zwrócił nieczytelną listę integracji")
        }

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
