package app.homeserver.configurator.onboarding

import app.homeserver.configurator.AppContainer
import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.data.DeviceEntity
import app.homeserver.configurator.integrations.MqttSettings
import app.homeserver.configurator.integrations.TasmotaCommands
import app.homeserver.configurator.integrations.YeelightState
import app.homeserver.configurator.scan.DeviceMerger
import kotlinx.coroutines.delay
import java.io.IOException

/** Skanuje sieć i zapisuje wynik. Adresy już znane są sprawdzane cierpliwiej. */
suspend fun scanNetwork(app: AppContainer, progress: (Float, String) -> Unit): ActionResult {
    val known = app.db.devices().all().mapNotNull { it.ip }.toSet()
    val found = app.scanner.scan(known, progress)
    store(app, found)
    val hint = if (found.all { it.mac == null }) " Bez roota Android ukrywa adresy MAC, więc producent bywa nieznany." else ""
    return ActionResult(true, "Znaleziono urządzeń: ${found.size}.$hint")
}

/** Dodaje urządzenie, którego skan nie zobaczył, albo mówi, dlaczego się nie da. */
suspend fun addByAddress(app: AppContainer, input: String): ActionResult {
    val probe = app.scanner.probe(input)
    probe.device?.let { store(app, listOf(it)) }
    return ActionResult(probe.device != null, probe.message)
}

private suspend fun store(app: AppContainer, found: List<DeviceEntity>) {
    val merged = DeviceMerger.mergeScan(app.db.devices().all(), found)
    app.db.devices().delete(merged.delete)
    app.db.devices().upsert(merged.upsert)
    // Router mógł nadać gniazdku ładowarki nowy adres.
    val settings = app.settings.settings.value
    val ip = settings.chargerPlugMac?.let { mac -> merged.upsert.firstOrNull { it.mac == mac }?.ip }
    if (ip != null && ip != settings.chargerPlugIp) app.settings.update { it.copy(chargerPlugIp = ip) }
}

/** Broker widziany z innych urządzeń: zamiast 127.0.0.1 adres telefonu. */
fun lanMqtt(app: AppContainer): MqttSettings? {
    val own = app.accounts.mqtt()
    if (own.host != "127.0.0.1" && own.host != "localhost") return own
    return app.lanAddress()?.let { own.copy(host = it) }
}

const val LAN_CONTROL_HELP =
    "Zrób to raz w aplikacji Yeelight (nie Xiaomi Home): zaloguj się tym samym kontem i wybierz ten sam region serwera, " +
        "otwórz lampę, naciśnij ikonę w prawym dolnym rogu i włącz „LAN Control” (Sterowanie LAN)."

/** Odczytuje lampę, a gdy sterowanie LAN jest wyłączone i znamy token Xiaomi, sam je włącza. */
suspend fun ensureYeelightLan(app: AppContainer, d: DeviceEntity): YeelightState {
    val ip = d.ip ?: throw IOException("Lampa nie ma adresu IP. Włącz ją i uruchom skan")
    try {
        return app.yeelight.state(ip)
    } catch (_: IOException) {
        val token = app.accounts.deviceSecret(d.id) ?: throw IOException("Sterowanie LAN jest wyłączone. $LAN_CONTROL_HELP")
        if (app.settings.settings.value.dryRun) throw IOException("[DRY-RUN] Włączono by LAN Control")
        try {
            app.miio.enableYeelightLan(ip, token)
        } catch (e: IOException) {
            throw IOException("${e.message}. $LAN_CONTROL_HELP")
        }
    }
    repeat(4) {
        delay(1_500)
        try {
            return app.yeelight.state(ip)
        } catch (_: IOException) {
            // lampa jeszcze otwiera port
        }
    }
    throw IOException("Lampa przyjęła polecenie, ale sterowanie LAN nadal nie działa. $LAN_CONTROL_HELP")
}

fun backupName(d: DeviceEntity) = "tasmota_${d.name.replace(Regex("[^A-Za-z0-9_-]+"), "_").take(40)}.dmp"

/** Wspólne dla jednego urządzenia i konfiguracji masowej. Bez udanej kopii niczego nie zmienia. */
suspend fun configureTasmota(app: AppContainer, d: DeviceEntity): ActionResult {
    val ip = d.ip ?: return ActionResult(false, "${d.name}: brak adresu IP")
    val mqtt = lanMqtt(app) ?: return ActionResult(false, "Telefon nie ma adresu w sieci LAN")
    if (mqtt.user.isEmpty() || mqtt.password.isEmpty()) {
        return ActionResult(false, "Najpierw wpisz login i hasło Mosquitto w zakładce Konta")
    }
    if (app.settings.settings.value.dryRun) {
        TasmotaCommands.mqttSetup(mqtt).forEach { app.events.info("Tasmota", "[DRY-RUN] ${d.name}: $it") }
        return ActionResult(true, "[DRY-RUN] ${d.name}: polecenia zapisano w dzienniku, gniazdko bez zmian")
    }
    val backup = app.tasmota.downloadConfig(ip)
    app.saveTasmotaBackup(backupName(d), backup)
    app.tasmota.applyMqtt(ip, mqtt)
    app.events.info("Tasmota", "${d.name}: MQTT ustawione na ${mqtt.host}:${mqtt.port}")
    return ActionResult(true, "${d.name}: MQTT ustawione na ${mqtt.host}:${mqtt.port}, kopia zapisana w aplikacji")
}
