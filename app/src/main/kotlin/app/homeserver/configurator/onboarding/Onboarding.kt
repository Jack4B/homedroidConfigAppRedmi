package app.homeserver.configurator.onboarding

import app.homeserver.configurator.data.DeviceEntity
import app.homeserver.configurator.integrations.HaSnapshot
import app.homeserver.configurator.integrations.RtspTarget
import app.homeserver.configurator.scan.Ecosystem

enum class HaPresence(val label: String) {
    PRESENT("jest w HA"),
    LIKELY("prawdopodobnie w HA"),
    MISSING("brak w HA"),
}

data class Match(val device: DeviceEntity, val presence: HaPresence, val evidence: String?)

object HaMatcher {
    fun match(devices: List<DeviceEntity>, ha: HaSnapshot): List<Match> = devices.map { d ->
        val name = slug(d.name)
        val byName = if (name.length < 4) null else ha.entities.firstOrNull { e ->
            slug(e.name).let { it == name || it.startsWith("$name ") } || e.id.substringAfter('.').startsWith(name.replace(' ', '_'))
        }
        when {
            d.mac != null && d.mac in ha.macs -> Match(d, HaPresence.PRESENT, "MAC ${d.mac}")
            d.protocolId != null && d.protocolId.lowercase() in ha.identifiers -> Match(d, HaPresence.PRESENT, "identyfikator urządzenia")
            byName != null -> Match(d, HaPresence.LIKELY, byName.id)
            else -> Match(d, HaPresence.MISSING, null)
        }
    }

    private const val FROM = "ąćęłńóśźż"
    private const val TO = "acelnoszz"

    private fun slug(s: String): String = s.lowercase()
        .map { c -> FROM.indexOf(c).let { if (it >= 0) TO[it] else c } }.joinToString("")
        .replace(Regex("[^a-z0-9]+"), " ").trim()
}

data class BundleInput(
    val devices: List<DeviceEntity>,
    val phoneIp: String?,
    val mqttPort: Int,
    val chargerSwitchEntity: String,
    /** Wartości tajne trafiają do pliku tylko na wyraźne życzenie użytkownika. */
    val includeSecrets: Boolean,
    val deviceKey: (String) -> String?,
    val rtsp: (DeviceEntity) -> RtspTarget?,
    val webhookId: String?,
)

/**
 * Tworzy pakiet HA (`packages:`). YAML-em zapisane jest tylko to, co HA naprawdę z YAML-a czyta;
 * integracje dodawane przez interfejs dostają komentarz z gotowymi wartościami do przepisania.
 */
object HaBundle {
    fun yaml(input: BundleInput): String = buildString {
        val by = input.devices.sortedBy { it.name }.groupBy { it.ecosystem }
        appendLine("# Pakiet Home Assistant wygenerowany przez Homedroid Config.")
        appendLine("# Skopiuj do <config>/packages/homedroid_onboarding.yaml i w configuration.yaml dodaj:")
        appendLine("#   homeassistant:")
        appendLine("#     packages: !include_dir_named packages")
        appendLine("# Wpis !secret wymaga linii homedroid_charger_webhook: \"<ID webhooka>\" w secrets.yaml.")
        appendLine("# Integracje oznaczone [UI] dodaj w Ustawienia → Urządzenia i usługi → Dodaj integrację.")
        if (input.includeSecrets) appendLine("# UWAGA: plik zawiera hasła i klucze. Nie udostępniaj go.")
        appendLine()

        appendLine("# [UI] MQTT: broker 127.0.0.1, port ${input.mqttPort}, login i hasło z Homedroid → Eclipse Mosquitto → Manage")
        by[Ecosystem.TASMOTA]?.let { list ->
            appendLine("# [UI] Tasmota: po dodaniu MQTT urządzenia zgłoszą się same (SetOption19 0)")
            list.forEach { appendLine("#   - ${comment(it.name)} (${it.ip ?: "brak IP"})") }
        }
        appendLine()

        val lamps = by[Ecosystem.YEELIGHT].orEmpty().filter { it.ip != null && !it.bleOnly }
        if (lamps.isNotEmpty()) {
            appendLine("yeelight:")
            appendLine("  devices:")
            lamps.forEach {
                appendLine("    ${it.ip}:")
                appendLine("      name: ${quote(it.name)}")
            }
            appendLine()
        }

        by[Ecosystem.TUYA]?.let { tuya(input, "Tuya / Gosund", it) }
        by[Ecosystem.ILIFE]?.let { list ->
            val (cloudOrTuya, other) = list.partition { it.fromCloud || 6668 in it.openPorts }
            if (cloudOrTuya.isNotEmpty()) tuya(input, "Odkurzacz iLife przez Tuya", cloudOrTuya)
            other.forEach {
                appendLine("# iLife ${comment(it.name)} (${it.ip ?: "brak IP"}): konto ILIFEHOME nie ma oficjalnej integracji w HA.")
                appendLine("#   Jeśli robot da się dodać do Smart Life, użyj integracji Tuya; inaczej szukaj modelu w HACS.")
                appendLine()
            }
        }

        val cameras = (by[Ecosystem.TAPO].orEmpty() + by[Ecosystem.EZVIZ].orEmpty()).filter { it.ip != null }
        by[Ecosystem.TAPO]?.let { list ->
            appendLine("# [UI] TP-Link Smart Home (gniazdka i kamery Tapo): e-mail i hasło konta TP-Link")
            list.forEach { appendLine("#   - host: ${it.ip ?: "?"}  # ${comment(it.name)}") }
            appendLine()
        }
        if (by.containsKey(Ecosystem.EZVIZ)) {
            appendLine("# [UI] EZVIZ (chmura): login i hasło konta, URL apiieu.ezvizlife.com dla Europy")
            appendLine()
        }
        cameras.filter { 554 in it.openPorts || input.rtsp(it) != null }.forEach { camera ->
            val target = input.rtsp(camera)
            appendLine("# [UI] Generic Camera: ${comment(camera.name)}")
            if (target == null) {
                appendLine("#   Uzupełnij dane kamery w aplikacji, aby otrzymać adres strumienia.")
            } else {
                appendLine("#   Stream source: ${if (input.includeSecrets) target.urlWithCredentials else target.url}")
                appendLine("#   Username: ${if (input.includeSecrets) comment(target.user) else HIDDEN}")
                appendLine("#   Password: ${if (input.includeSecrets) comment(target.password) else HIDDEN}")
            }
            appendLine()
        }

        by[Ecosystem.XIAOMI]?.let { list ->
            val (ble, wifi) = list.partition { it.bleOnly }
            if (wifi.isNotEmpty()) {
                appendLine("# [UI] Xiaomi Miot Auto (HACS): dodaj po koncie Xiaomi albo lokalnie po IP i tokenie")
                wifi.forEach {
                    appendLine("#   - name: ${comment(it.name)}")
                    appendLine("#     host: ${it.ip ?: "?"}  model: ${comment(it.model ?: "?")}  did: ${it.protocolId ?: "?"}")
                    appendLine("#     token: ${secret(input, it)}")
                }
                appendLine()
            }
            if (ble.isNotEmpty()) {
                appendLine("# Urządzenia wyłącznie Bluetooth. HA Core na telefonie nie ma dostępu do Bluetooth;")
                appendLine("# potrzebna jest bramka ESPHome Bluetooth Proxy (ESP32).")
                ble.forEach { appendLine("#   - ${comment(it.name)} (${comment(it.model ?: "?")})") }
                appendLine()
            }
        }
        append(charger(input))
    }

    private fun StringBuilder.tuya(input: BundleInput, title: String, list: List<DeviceEntity>) {
        appendLine("# [UI] $title: integracja Tuya Local lub LocalTuya (HACS)")
        list.forEach {
            appendLine("#   - name: ${comment(it.name)}")
            appendLine("#     host: ${it.ip ?: "?"}  device_id: ${it.protocolId ?: "?"}  protocol: ${it.protocolVersion ?: "auto"}")
            appendLine("#     local_key: ${secret(input, it)}")
        }
        appendLine()
    }

    private fun charger(input: BundleInput): String {
        val entity = input.chargerSwitchEntity.trim()
        if (!Regex("""(switch|input_boolean)\.[a-z0-9_]+""").matches(entity)) {
            return "# Automatyzacja ładowarki: podaj w aplikacji encję gniazdka (np. switch.ladowarka_telefonu) i wygeneruj plik ponownie.\n"
        }
        val hook = if (input.includeSecrets && input.webhookId != null) quote(input.webhookId) else "!secret homedroid_charger_webhook"
        return """
            |automation:
            |  - alias: "Homedroid: ładowarka telefonu"
            |    id: homedroid_charger_webhook
            |    mode: queued
            |    triggers:
            |      - trigger: webhook
            |        webhook_id: $hook
            |        allowed_methods: [POST]
            |        local_only: true
            |    actions:
            |      - action: "homeassistant.turn_{{ 'on' if trigger.json.charge else 'off' }}"
            |        target:
            |          entity_id: $entity
            |""".trimMargin()
    }

    private fun secret(input: BundleInput, d: DeviceEntity): String {
        val key = input.deviceKey(d.id)
        return when {
            key == null -> "brak (przetestuj konto w aplikacji, aby pobrać)"
            input.includeSecrets -> comment(key)
            else -> HIDDEN
        }
    }

    private const val HIDDEN = "(ukryte; skopiuj z aplikacji lub wygeneruj plik z sekretami)"

    /** Nazwy pochodzą z sieci; znak nowej linii pozwoliłby wstrzyknąć własny YAML. */
    private fun comment(s: String) = s.replace(Regex("[\\p{Cntrl}\\u2028\\u2029]"), " ")

    private fun quote(s: String) = "\"" + comment(s).replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}

object OnboardingReport {
    fun markdown(matches: List<Match>, phoneIp: String?, generatedAt: String, haCompared: Boolean): String = buildString {
        fun cell(s: String?) = (s ?: "–").replace("|", "\\|").replace(Regex("\\p{Cntrl}"), " ")
        appendLine("# Raport onboardingu Home Assistant")
        appendLine()
        appendLine("- Wygenerowano: $generatedAt")
        appendLine("- Adres telefonu: ${phoneIp ?: "nieznany"}")
        appendLine("- Urządzeń: ${matches.size}")
        if (haCompared) HaPresence.entries.forEach { p -> appendLine("- ${p.label}: ${matches.count { it.presence == p }}") }
        else appendLine("- Nie porównano z Home Assistantem (brak tokenu lub połączenia)")
        for ((eco, list) in matches.groupBy { it.device.ecosystem }.toSortedMap()) {
            appendLine()
            appendLine("## ${eco.label}")
            appendLine()
            appendLine("| Nazwa | IP | MAC | Model | Status w HA |")
            appendLine("|---|---|---|---|---|")
            list.sortedBy { it.device.name }.forEach { m ->
                val status = if (haCompared) m.presence.label + (m.evidence?.let { " ($it)" } ?: "") else "nie sprawdzono"
                appendLine("| ${cell(m.device.name)} | ${cell(m.device.ip)} | ${cell(m.device.mac)} | ${cell(m.device.model)} | ${cell(status)} |")
            }
            appendLine()
            appendLine(nextStep(eco))
        }
        if (matches.any { it.device.bleOnly }) {
            appendLine()
            appendLine("> Urządzenia tylko Bluetooth wymagają bramki ESPHome Bluetooth Proxy (ESP32): HA Core na telefonie nie ma dostępu do Bluetooth.")
        }
    }

    fun nextStep(eco: Ecosystem): String = when (eco) {
        Ecosystem.TASMOTA -> "Dalej: skonfiguruj MQTT w aplikacji, potem dodaj w HA integracje MQTT i Tasmota."
        Ecosystem.YEELIGHT -> "Dalej: włącz „LAN Control” w aplikacji Yeelight; HA wykryje lampy albo wczyta je z pakietu YAML."
        Ecosystem.TUYA -> "Dalej: w HA dodaj integrację Tuya i zeskanuj kod QR aplikacją Tuya Smart lub Smart Life. Urządzenia z aplikacji Gosund najpierw przenieś do jednej z nich. Do sterowania bez chmury służy Tuya Local z kluczem local_key."
        Ecosystem.TAPO -> "Dalej: dodaj integrację TP-Link Smart Home. Do podglądu na telefonie wybierz strumień /stream2."
        Ecosystem.EZVIZ -> "Dalej: dodaj integrację EZVIZ (chmura) lub Generic Camera z lokalnym adresem RTSP."
        Ecosystem.XIAOMI -> "Dalej: zainstaluj z HACS integrację Xiaomi Miot Auto i zaloguj się kontem Xiaomi."
        Ecosystem.ILIFE -> "Dalej: robota z ILIFE Clean przenieś do Tuya Smart i dodaj w HA integrację Tuya. Dla ILIFEHOME jest nieoficjalny dodatek ha-ilife."
        Ecosystem.UNKNOWN -> "Dalej: otwórz urządzenie w aplikacji i ręcznie wskaż ekosystem."
    }
}
