package app.homeserver.configurator.integrations

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull

/** Integracja już dodana w HA; [state] to np. `loaded` albo `setup_retry`. */
data class HaEntry(val domain: String, val title: String, val state: String)

sealed interface HaFlowResult {
    data object Added : HaFlowResult
    data object AlreadyThere : HaFlowResult

    /** HA pyta o coś, czego aplikacja nie zna, albo odrzuca dane. */
    data class Failed(val reason: String, val code: String? = null) : HaFlowResult
}

/** Wypełnia kroki formularza „Dodaj integrację” tak, jak robi to interfejs HA. */
object HaFlow {
    /** @return odpowiedź na krok albo `null`, gdy wymagane pole nie ma znanej wartości. */
    fun answer(schema: JsonArray, known: Map<String, JsonElement>): JsonObject? {
        val out = mutableMapOf<String, JsonElement>()
        for (field in schema.filterIsInstance<JsonObject>()) {
            val name = field.text("name") ?: continue
            val required = (field["required"] as? JsonPrimitive)?.booleanOrNull == true
            val default = field["default"]?.takeIf { it !is JsonNull }
            when {
                field.text("type") == "expandable" ->
                    out[name] = answer(field["schema"] as? JsonArray ?: JsonArray(emptyList()), known) ?: return null
                name in known -> out[name] = known.getValue(name)
                required -> out[name] = default ?: return null
            }
        }
        return JsonObject(out)
    }

    /** Wybiera z menu pierwszą pozycję, którą umiemy obsłużyć. */
    fun menuChoice(options: JsonElement?, preferred: List<String>): JsonObject? {
        val names = when (options) {
            is JsonArray -> options.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            is JsonObject -> options.keys.toList()
            else -> emptyList()
        }
        return preferred.firstOrNull { it in names }?.let { buildJsonObject { put("next_step_id", JsonPrimitive(it)) } }
    }

    fun abort(reason: String?): HaFlowResult = when (reason) {
        "single_instance_allowed", "already_configured" -> HaFlowResult.AlreadyThere
        else -> HaFlowResult.Failed("Home Assistant przerwał dodawanie (${reason ?: "bez powodu"})", reason)
    }

    fun error(code: String): HaFlowResult.Failed = HaFlowResult.Failed(
        when (code) {
            "cannot_connect" -> "Home Assistant nie może się połączyć"
            "invalid_auth" -> "Home Assistant dostał zły login lub hasło"
            else -> "Home Assistant odrzucił dane ($code)"
        },
        code,
    )

    internal fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull
}
