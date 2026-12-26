package app.homeserver.configurator.scan

import app.homeserver.configurator.integrations.TasmotaStatus
import kotlinx.serialization.Serializable

@Serializable
enum class Ecosystem(val label: String) {
    TASMOTA("Tasmota"),
    YEELIGHT("Yeelight"),
    TUYA("Gosund/Tuya"),
    TAPO("Tapo"),
    EZVIZ("EZVIZ"),
    XIAOMI("Xiaomi"),
    ILIFE("iLife"),
    UNKNOWN("Nieznane"),
}

/** Wszystko, czego skaner dowiedział się o jednym adresie IP. */
data class Evidence(
    val ip: String,
    val mac: String? = null,
    val vendor: String? = null,
    val ports: Set<Int> = emptySet(),
    val tasmota: TasmotaStatus? = null,
    val yeelight: YeelightInfo? = null,
    val tuya: TuyaInfo? = null,
    val miioId: Long? = null,
    val onvif: OnvifInfo? = null,
    val mdns: List<String> = emptyList(),
    val hostname: String? = null,
    val isGateway: Boolean = false,
)

object DeviceClassifier {
    /**
     * Najpierw odpowiedzi w protokole producenta (pewne), potem opisy ONVIF/mDNS,
     * na końcu producent karty sieciowej razem z portami (poszlaki).
     */
    fun classify(e: Evidence): Ecosystem {
        val text = (listOfNotNull(e.hostname, e.onvif?.name, e.onvif?.hardware) + e.mdns).joinToString(" ").lowercase()
        val vendor = e.vendor.orEmpty()
        return when {
            e.tasmota != null -> Ecosystem.TASMOTA
            e.yeelight != null -> Ecosystem.YEELIGHT
            "ilife" in text -> Ecosystem.ILIFE
            e.tuya != null -> Ecosystem.TUYA
            "yeelink" in text || "yeelight" in text -> Ecosystem.YEELIGHT
            e.miioId != null -> Ecosystem.XIAOMI
            "ezviz" in text -> Ecosystem.EZVIZ
            "tapo" in text || "tp-link" in text && e.onvif != null -> Ecosystem.TAPO
            55443 in e.ports -> Ecosystem.YEELIGHT
            6668 in e.ports -> Ecosystem.TUYA
            e.isGateway -> Ecosystem.UNKNOWN
            vendor == "EZVIZ" -> Ecosystem.EZVIZ
            vendor == "Hikvision" && (554 in e.ports || 8000 in e.ports) -> Ecosystem.EZVIZ
            vendor == "TP-Link" && (554 in e.ports || 2020 in e.ports || 443 in e.ports || 80 in e.ports) -> Ecosystem.TAPO
            // Port ONVIF 2020 jest charakterystyczny dla kamer Tapo.
            554 in e.ports && 2020 in e.ports -> Ecosystem.TAPO
            554 in e.ports && 8000 in e.ports -> Ecosystem.EZVIZ
            vendor.startsWith("Xiaomi") || "_miio" in text || "xiaomi" in text -> Ecosystem.XIAOMI
            vendor == "Tuya" || vendor == "Gosund" -> Ecosystem.TUYA
            vendor == "Yeelight" -> Ecosystem.YEELIGHT
            else -> Ecosystem.UNKNOWN
        }
    }
}

class OuiTable(lines: Sequence<String>) {
    private val vendors: Map<String, String> = lines
        .mapNotNull { l -> l.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0].uppercase() to it[1] } }
        .toMap()

    fun vendor(mac: String?): String? =
        mac?.filter { it.isLetterOrDigit() }?.uppercase()?.takeIf { it.length == 12 }?.let { vendors[it.take(6)] }
}

fun normalizeMac(mac: String?): String? {
    val hex = mac?.filter { it.isDigit() || it.lowercaseChar() in 'a'..'f' }?.uppercase() ?: return null
    if (hex.length != 12 || hex.all { it == '0' }) return null
    return hex.chunked(2).joinToString(":")
}
