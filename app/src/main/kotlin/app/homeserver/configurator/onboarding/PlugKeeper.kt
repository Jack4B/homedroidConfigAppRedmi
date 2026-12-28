package app.homeserver.configurator.onboarding

import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.data.DeviceEntity
import app.homeserver.configurator.integrations.MqttSettings
import app.homeserver.configurator.integrations.TasmotaStatus
import app.homeserver.configurator.scan.Ecosystem
import java.io.IOException

/**
 * Tasmota ma wpisany adres telefonu na stałe, więc po jego zmianie milknie. Ta klasa wykrywa
 * gniazdka, które szukają naszego brokera pod starym adresem, i podaje im nowy.
 */
class PlugKeeper(
    private val broker: () -> MqttSettings?,
    private val devices: suspend () -> List<DeviceEntity>,
    private val status: suspend (String) -> TasmotaStatus?,
    private val brokerWorks: suspend () -> Boolean,
    private val configure: suspend (DeviceEntity) -> ActionResult,
    private val log: (String, Boolean) -> Unit,
) {
    private var address: String? = null
    private val settled = mutableSetOf<String>()
    private val reported = mutableSetOf<String>()

    suspend fun check() {
        val wanted = broker()?.takeIf { it.user.isNotEmpty() && it.password.isNotEmpty() } ?: return
        if (wanted.host != address) {
            address?.let { log("Adres telefonu zmienił się z $it na ${wanted.host}", false) }
            address = wanted.host
            settled.clear()
            reported.clear()
        }
        for (d in devices()) {
            val ip = d.ip
            if (d.ecosystem != Ecosystem.TASMOTA || ip == null || d.id in settled) continue
            // Gniazdko bez prądu zostaje na liście i dostanie adres, gdy wróci.
            val now = status(ip)?.takeIf { it.mqttHost != null } ?: continue
            if (!isLost(now, d, wanted)) {
                settled += d.id
                continue
            }
            // Złe hasło zapisane w gniazdku odcięłoby je na dobre.
            if (!brokerWorks()) return
            val result = try {
                configure(d)
            } catch (e: IOException) {
                ActionResult(false, "${d.name}: ${e.message}")
            }
            if (result.ok) settled += d.id
            // Udaną zmianę zapisuje w dzienniku samo configure.
            if (!result.ok && reported.add(d.id)) log(result.message, true)
        }
    }

    companion object {
        /** Ten sam port i login, a inny adres: to nasz broker sprzed zmiany. Cudzego brokera nie ruszamy. */
        fun isLost(now: TasmotaStatus, d: DeviceEntity, wanted: MqttSettings): Boolean {
            val sameDevice = now.mac == null || d.mac == null || now.mac.equals(d.mac, ignoreCase = true)
            return sameDevice && now.mqttHost != wanted.host && now.mqttPort == wanted.port && now.mqttUser == wanted.user
        }
    }
}
