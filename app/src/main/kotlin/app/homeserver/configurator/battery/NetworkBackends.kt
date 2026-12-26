package app.homeserver.configurator.battery

import app.homeserver.configurator.core.Net
import app.homeserver.configurator.core.fetchText
import app.homeserver.configurator.data.SecretStore
import app.homeserver.configurator.data.SettingsStore
import app.homeserver.configurator.integrations.TasmotaClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

class TasmotaPlugBackend(
    private val settings: SettingsStore,
    private val tasmota: TasmotaClient,
) : ChargeBackend {
    override val id = BackendId.TASMOTA

    override suspend fun isAvailable(): Boolean = settings.settings.value.chargerPlugIp != null

    override suspend fun setCharging(enabled: Boolean): Boolean {
        val current = settings.settings.value
        val ip = current.chargerPlugIp ?: return false
        return try {
            // DHCP mógł oddać ten adres innemu gniazdku; nie wolno wyłączyć cudzego odbiornika.
            val expected = current.chargerPlugMac
            if (expected != null && !enabled) {
                val actual = tasmota.status(ip)?.mac
                if (!expected.equals(actual, ignoreCase = true)) return false
            }
            tasmota.setPower(ip, enabled)
        } catch (_: IOException) {
            false
        }
    }
}

class WebhookBackend(private val secrets: SecretStore) : ChargeBackend {
    override val id = BackendId.WEBHOOK

    override suspend fun isAvailable(): Boolean = secrets.get("ha.webhook") != null

    override suspend fun setCharging(enabled: Boolean): Boolean {
        val hook = secrets.get("ha.webhook") ?: return false
        val url = (secrets.get("ha.url") ?: DEFAULT_HA_URL).toHttpUrlOrNull()
            ?.newBuilder()?.encodedPath("/api/webhook/")?.addPathSegment(hook)?.build() ?: return false
        val body = """{"charge": $enabled}""".toRequestBody("application/json".toMediaType())
        return try {
            // HA odpowiada 200 także dla nieznanego webhooka, więc o skutku decyduje pomiar prądu.
            Net.lanHttp.fetchText(Request.Builder().url(url).post(body).build()).code == 200
        } catch (_: IOException) {
            false
        }
    }

    companion object {
        const val DEFAULT_HA_URL = "http://127.0.0.1:8123"
    }
}
