package app.homeserver.configurator.onboarding

import app.homeserver.configurator.AppContainer
import app.homeserver.configurator.core.shortMessage
import app.homeserver.configurator.data.DeviceEntity
import app.homeserver.configurator.integrations.Account
import app.homeserver.configurator.integrations.HaFlowResult
import app.homeserver.configurator.integrations.HomeAssistantClient
import app.homeserver.configurator.integrations.MqttSettings
import app.homeserver.configurator.scan.Ecosystem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/** [ok] `null` oznacza krok w toku albo pominięty z podanego powodu. */
data class SetupStep(val title: String, val ok: Boolean?, val text: String)

data class SetupState(val running: Boolean = false, val steps: List<SetupStep> = emptyList())

/**
 * Cała konfiguracja jednym przyciskiem. Żyje w kontenerze, więc wyjście z ekranu jej nie przerywa
 * ani nie pozwala uruchomić drugiej naraz. Nieudany krok nie zatrzymuje tych, które od niego nie zależą.
 */
class AutoSetup(private val app: AppContainer) {
    private val _state = MutableStateFlow(SetupState())
    val state: StateFlow<SetupState> = _state.asStateFlow()

    private val dryRun get() = app.settings.settings.value.dryRun

    fun start() {
        val before = _state.value
        if (before.running || !_state.compareAndSet(before, SetupState(running = true))) return
        app.scope.launch {
            try {
                run()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                put("Konfiguracja przerwana", false, e.shortMessage())
            } finally {
                _state.update { it.copy(running = false) }
            }
        }
    }

    private suspend fun run() {
        val broker = step("Mosquitto") { app.accounts.test(Account.MQTT).let { it.ok to it.message } }
        val haReady = step("Home Assistant") { app.accounts.test(Account.HA).let { it.ok to it.message } }
        val ha = if (haReady) app.accounts.homeAssistant() else null

        step(SCAN) { scanNetwork(app) { _, text -> put(SCAN, null, text) }.let { it.ok to it.message } }
        val devices = app.db.devices().all()
        val plugs = devices.filter { it.ecosystem == Ecosystem.TASMOTA && it.ip != null }

        if (plugs.isEmpty()) {
            put("Gniazdka Tasmota", null, "Nie znaleziono żadnego. Jeśli je masz, wpisz adres poniżej.")
        } else if (!broker) {
            put("Gniazdka Tasmota", null, "Pominięte: najpierw musi działać logowanie do Mosquitto.")
        } else {
            for (d in plugs) step("Gniazdko ${label(d)}") { setUpPlug(d) }
        }

        when {
            ha == null -> put("Integracje w HA", null, "Pominięte: najpierw musi działać token Home Assistanta.")
            !broker -> put("MQTT w HA", null, "Pominięte: najpierw musi działać logowanie do Mosquitto.")
            else -> {
                val mqtt = step("MQTT w HA") { addMqtt(ha) }
                if (plugs.isNotEmpty() && mqtt) step("Tasmota w HA") { add(ha, "tasmota", emptyMap()) }
            }
        }

        for (d in devices.filter { it.ecosystem == Ecosystem.YEELIGHT && !it.bleOnly }) step("Lampa ${label(d)}") { setUpLamp(d, ha) }

        // Te marki wymagają zalogowania się właściciela, więc aplikacja tylko mówi, co zrobić.
        val manual = listOf(Ecosystem.TUYA, Ecosystem.ILIFE, Ecosystem.XIAOMI, Ecosystem.TAPO, Ecosystem.EZVIZ)
        for (eco in manual) {
            val n = devices.count { it.ecosystem == eco }
            if (n > 0) put("${eco.label}: $n", null, OnboardingReport.nextStep(eco).replace("Dalej", "Zostało Tobie"))
        }
    }

    private suspend fun setUpPlug(d: DeviceEntity): Pair<Boolean, String> {
        val wanted = lanMqtt(app)
        val now = app.tasmota.status(d.ip.orEmpty())
        return when {
            now == null -> false to "Nie odpowiada. Sprawdź, czy jest w prądzie."
            now.locked -> false to "Chronione hasłem. Wpisz je w Konta → Tasmota."
            wanted != null && now.usesBroker(wanted) -> true to "Już połączone z Mosquitto"
            else -> configureTasmota(app, d).let { it.ok to it.message.removePrefix("${d.name}: ") }
        }
    }

    private suspend fun addMqtt(ha: HomeAssistantClient): Pair<Boolean, String> {
        ha.entries().firstOrNull { it.domain == "mqtt" }?.let {
            return if (it.state == "loaded") true to "Już dodane"
            else false to "Jest w HA, ale nie działa. Otwórz tam MQTT i popraw adres, login oraz hasło."
        }
        if (dryRun) return true to "[DRY-RUN] Dodano by integrację"
        val own = app.accounts.mqtt()
        val first = ha.addIntegration("mqtt", mqttFields(own), MQTT_MENU)
        // HA w osobnym środowisku może nie widzieć 127.0.0.1 telefonu.
        val lan = lanMqtt(app)
        val result = if (first is HaFlowResult.Failed && first.code == "cannot_connect" && lan != null && lan != own) {
            ha.addIntegration("mqtt", mqttFields(lan), MQTT_MENU)
        } else first
        return describe(result)
    }

    private suspend fun add(ha: HomeAssistantClient, domain: String, fields: Map<String, JsonElement>): Pair<Boolean, String> =
        if (dryRun) true to "[DRY-RUN] Dodano by integrację" else describe(ha.addIntegration(domain, fields))

    private suspend fun setUpLamp(d: DeviceEntity, ha: HomeAssistantClient?): Pair<Boolean, String> {
        ensureYeelightLan(app, d)
        if (ha == null) return false to "Sterowanie LAN działa, ale bez tokenu HA nie dodam lampy."
        val (ok, text) = add(ha, "yeelight", mapOf("host" to JsonPrimitive(d.ip)))
        return ok to "Sterowanie LAN działa. HA: $text"
    }

    private fun describe(r: HaFlowResult): Pair<Boolean, String> = when (r) {
        HaFlowResult.Added -> true to "Dodano"
        HaFlowResult.AlreadyThere -> true to "Już dodane"
        is HaFlowResult.Failed -> false to r.reason
    }

    private fun label(d: DeviceEntity) = "${d.name} (${d.ip ?: "brak IP"})"

    private suspend fun step(title: String, block: suspend () -> Pair<Boolean, String>): Boolean {
        put(title, null, "W toku…")
        val (ok, text) = try {
            block()
        } catch (e: java.io.IOException) {
            false to e.shortMessage(300)
        } catch (e: IllegalArgumentException) {
            false to e.shortMessage(300)
        }
        put(title, ok, text)
        if (ok) app.events.info("Konfiguracja", "$title: $text") else app.events.error("Konfiguracja", "$title: $text")
        return ok
    }

    private fun put(title: String, ok: Boolean?, text: String) = _state.update { s ->
        val step = SetupStep(title, ok, text)
        val i = s.steps.indexOfFirst { it.title == title }
        s.copy(steps = if (i < 0) s.steps + step else s.steps.toMutableList().also { it[i] = step })
    }

    companion object {
        private const val SCAN = "Skan sieci"
        private val MQTT_MENU = listOf("broker", "connection")

        /** Wartości dla znanych pól formularza MQTT; szyfrowanie wyłączone, bo Mosquitto słucha bez TLS. */
        fun mqttFields(m: MqttSettings): Map<String, JsonElement> = mapOf(
            "broker" to JsonPrimitive(m.host),
            "port" to JsonPrimitive(m.port),
            "username" to JsonPrimitive(m.user),
            "password" to JsonPrimitive(m.password),
            "set_client_cert" to JsonPrimitive(false),
            "set_ca_cert" to JsonPrimitive("off"),
            "transport" to JsonPrimitive("tcp"),
        )
    }
}
