package app.homeserver.configurator.integrations

import app.homeserver.configurator.battery.WebhookBackend
import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.core.AppJson
import app.homeserver.configurator.core.Net
import app.homeserver.configurator.core.shortMessage
import app.homeserver.configurator.data.AppDatabase
import app.homeserver.configurator.data.DeviceEntity
import app.homeserver.configurator.data.ProfileEntity
import app.homeserver.configurator.data.SecretStore
import app.homeserver.configurator.scan.CloudDevice
import app.homeserver.configurator.scan.DeviceMerger
import app.homeserver.configurator.scan.Ecosystem
import java.io.IOException

data class AccountField(
    val key: String,
    val label: String,
    val secret: Boolean = false,
    val default: String = "",
    val hint: String? = null,
    /** Zamknięta lista wartości: kod → opis. */
    val options: List<Pair<String, String>> = emptyList(),
)

enum class Account(val key: String, val label: String, val help: String, val fields: List<AccountField>) {
    HA(
        "ha", "Home Assistant",
        "Token utworzysz w HA: Twój profil → Bezpieczeństwo → Tokeny długoterminowe. Webhook jest potrzebny tylko jako zapasowy sposób sterowania ładowarką.",
        listOf(
            AccountField("url", "Adres", default = WebhookBackend.DEFAULT_HA_URL),
            AccountField("token", "Token długoterminowy", secret = true),
            AccountField("webhook", "ID webhooka ładowarki (opcjonalnie)", secret = true, hint = "Taki sam jak w automatyzacji HA"),
        ),
    ),
    MQTT(
        "mqtt", "Mosquitto",
        "Homedroid zabezpiecza brokera hasłem. Login i hasło znajdziesz w Homedroidzie: moduł Eclipse Mosquitto → Manage.",
        listOf(
            AccountField("host", "Host", default = "127.0.0.1", hint = "Tasmoty dostaną adres telefonu w sieci LAN"),
            AccountField("port", "Port", default = "18830"),
            AccountField("user", "Użytkownik"),
            AccountField("password", "Hasło", secret = true),
        ),
    ),
    TASMOTA(
        "tasmota", "Tasmota",
        "Wypełnij tylko wtedy, gdy strona WWW gniazdek jest chroniona hasłem.",
        listOf(AccountField("password", "Hasło WWW (WebPassword)", secret = true)),
    ),
    TUYA(
        "tuya", "Gosund / Tuya",
        "Załóż darmowy projekt na platform.tuya.com, włącz usługę IoT Core i w zakładce Devices → Link App Account zeskanuj kod aplikacją Smart Life lub Tuya Smart. UID pojawi się na liście powiązanych kont. Test pobiera urządzenia razem z local_key.",
        listOf(
            AccountField("accessId", "Access ID", secret = true),
            AccountField("accessSecret", "Access Secret", secret = true),
            AccountField("uid", "UID powiązanego konta", secret = true),
            AccountField("region", "Region", default = TuyaRegion.EU.name, options = TuyaRegion.entries.map { it.name to it.label }),
        ),
    ),
    EZVIZ(
        "ezviz", "EZVIZ",
        "EZVIZ nie udostępnia publicznego API do logowania, więc konto sprawdzi dopiero integracja EZVIZ w Home Assistancie. Tutaj testowany jest lokalny obraz RTSP: login admin i kod z naklejki kamery.",
        listOf(
            AccountField("login", "E-mail lub telefon", secret = true),
            AccountField("password", "Hasło konta", secret = true),
            AccountField("region", "Region", default = "apiieu.ezvizlife.com", options = listOf("apiieu.ezvizlife.com" to "Europa", "apirus.ezvizru.com" to "Rosja", "custom" to "Inny (podasz w HA)")),
            AccountField("ip", "Adres IP kamery"),
            AccountField("code", "Kod weryfikacyjny z naklejki", secret = true),
        ),
    ),
    XIAOMI(
        "xiaomi", "Xiaomi Home",
        "Logowanie odbywa się na stronie Xiaomi, razem z 2FA i captchą. Aplikacja nie widzi hasła; zapisuje tylko token sesji. Lista urządzeń korzysta z nieoficjalnego API Mi Home, tego samego co integracje społeczności HA.",
        listOf(AccountField("server", "Serwer", default = XiaomiServer.DE.code, options = XiaomiServer.entries.map { it.code to it.label })),
    ),
    ILIFE(
        "ilife", "iLife Clean",
        "Jeśli odkurzacz działa w aplikacji Smart Life / Tuya Smart, wybierz tryb Tuya: urządzenie pojawi się przez konto Gosund / Tuya. ILIFEHOME nie ma publicznego API, więc dane konta posłużą tylko do ręcznej konfiguracji w HA, a test sprawdza obecność robota w sieci.",
        listOf(
            AccountField("mode", "Tryb", default = "tuya", options = listOf("tuya" to "Tuya / Smart Life", "ilifehome" to "Konto ILIFEHOME")),
            AccountField("login", "E-mail ILIFEHOME", secret = true),
            AccountField("password", "Hasło ILIFEHOME", secret = true),
            AccountField("ip", "Adres IP odkurzacza"),
        ),
    ),
    TAPO(
        "tapo", "TP-Link Tapo",
        "Konto kamery utworzysz w aplikacji Tapo: ustawienia kamery → Ustawienia zaawansowane → Konto kamery. Konto TP-Link jest potrzebne integracji TP-Link w HA (gniazdka); tutaj testowana jest kamera.",
        listOf(
            AccountField("login", "E-mail konta TP-Link", secret = true),
            AccountField("password", "Hasło konta TP-Link", secret = true),
            AccountField("ip", "Adres IP kamery"),
            AccountField("camUser", "Użytkownik konta kamery", secret = true),
            AccountField("camPassword", "Hasło konta kamery", secret = true),
        ),
    ),
    YEELIGHT(
        "yeelight", "Yeelight",
        "Sterowanie jest lokalne i nie wymaga konta. Każda lampa musi mieć włączone „LAN Control”. Gdy połączysz konto Xiaomi Home, włączysz je przyciskiem w Skanerze. Ręcznie: aplikacja Yeelight → lampa → ikona w prawym dolnym rogu → LAN Control.",
        listOf(AccountField("ip", "Adres IP lampy do testu", hint = "Puste = pierwsza lampa ze skanu")),
    );

    fun prefKey(field: AccountField): String = "$key.${field.key}"
}

/** Odczyt danych logowania i testy połączeń dla wszystkich kont. */
class AccountService(
    private val secrets: SecretStore,
    private val db: AppDatabase,
    private val tasmota: TasmotaClient,
    private val cameras: CameraClient,
    private val yeelight: YeelightClient,
    private val mqttTester: MqttTester,
    private val xiaomi: XiaomiCloudClient,
) {
    fun value(account: Account, key: String): String {
        val field = account.fields.first { it.key == key }
        return secrets.get(account.prefKey(field)) ?: field.default
    }

    fun save(account: Account, values: Map<String, String>) {
        account.fields.forEach { f -> values[f.key]?.let { v ->
            // Spacja na końcu hasła może być celowa, w pozostałych polach to ślad po wklejeniu.
            secrets.put(account.prefKey(f), if (f.key.endsWith("assword")) v else v.trim())
        } }
    }

    suspend fun clear(account: Account) {
        secrets.removePrefix("${account.key}.")
        db.profiles().delete(account.key)
        val cameras = when (account) {
            Account.TAPO -> Ecosystem.TAPO
            Account.EZVIZ -> Ecosystem.EZVIZ
            else -> null
        }
        if (cameras != null) db.devices().all().filter { it.ecosystem == cameras }.forEach { secrets.removePrefix("camera.${it.id}.") }
        if (account == Account.TUYA || account == Account.XIAOMI) {
            val eco = if (account == Account.TUYA) setOf(Ecosystem.TUYA, Ecosystem.ILIFE) else setOf(Ecosystem.XIAOMI, Ecosystem.YEELIGHT)
            db.devices().all().filter { it.fromCloud && it.detected in eco }.forEach { secrets.put(deviceKey(it.id), null) }
        }
    }

    fun hasAny(account: Account): Boolean = secrets.all().keys.any { it.startsWith("${account.key}.") }

    fun mqtt(host: String? = null) = MqttSettings(
        host ?: value(Account.MQTT, "host"),
        value(Account.MQTT, "port").toIntOrNull() ?: 18830,
        value(Account.MQTT, "user"),
        value(Account.MQTT, "password"),
    )

    fun homeAssistant(): HomeAssistantClient? {
        val token = value(Account.HA, "token").ifEmpty { return null }
        return HomeAssistantClient(value(Account.HA, "url"), token)
    }

    fun deviceSecret(id: String): String? = secrets.get(deviceKey(id))

    /** Dane RTSP konkretnej kamery, a gdy ich brak, dane z konta. */
    fun rtsp(device: DeviceEntity, substream: Boolean): RtspTarget? {
        val ip = device.ip ?: return null
        val user = secrets.get("camera.${device.id}.user")
        val password = secrets.get("camera.${device.id}.password")
        return when (device.ecosystem) {
            Ecosystem.TAPO -> RtspTarget(
                ip, if (substream) CameraPaths.TAPO_SUB else CameraPaths.TAPO_MAIN,
                user ?: value(Account.TAPO, "camUser"), password ?: value(Account.TAPO, "camPassword"),
            )
            Ecosystem.EZVIZ -> RtspTarget(
                ip, if (substream) CameraPaths.EZVIZ_ALT else CameraPaths.EZVIZ,
                user ?: "admin", password ?: value(Account.EZVIZ, "code"),
            )
            else -> null
        }?.takeIf { it.user.isNotEmpty() && it.password.isNotEmpty() }
    }

    fun saveCamera(id: String, user: String, password: String) {
        secrets.put("camera.$id.user", user.trim())
        secrets.put("camera.$id.password", password)
    }

    suspend fun test(account: Account): ActionResult {
        val result = try {
            run(account)
        } catch (e: IOException) {
            ActionResult(false, e.shortMessage())
        } catch (e: IllegalArgumentException) {
            ActionResult(false, e.shortMessage())
        }
        db.profiles().upsert(ProfileEntity(account.key, result.ok, result.message, System.currentTimeMillis()))
        return result
    }

    private suspend fun run(account: Account): ActionResult = when (account) {
        Account.HA -> homeAssistant()?.test() ?: ActionResult(false, "Wklej token długoterminowy")
        Account.MQTT -> mqttTester.test(mqtt())
        Account.TASMOTA -> testTasmota()
        Account.TUYA -> testTuya()
        Account.EZVIZ -> testEzviz()
        Account.XIAOMI -> testXiaomi()
        Account.ILIFE -> testIlife()
        Account.TAPO -> testTapo()
        Account.YEELIGHT -> testYeelight()
    }

    private suspend fun testTasmota(): ActionResult {
        val device = db.devices().all().firstOrNull { it.ecosystem == Ecosystem.TASMOTA && it.ip != null }
            ?: return ActionResult(false, "Najpierw uruchom skan sieci: nie znam jeszcze żadnej Tasmoty")
        val status = tasmota.status(device.ip.orEmpty()) ?: return ActionResult(false, "${device.name} nie odpowiada")
        return if (status.locked) ActionResult(false, "${device.name}: hasło WWW nie pasuje") else ActionResult(true, "${device.name}: dostęp OK")
    }

    private suspend fun testTuya(): ActionResult {
        val id = value(Account.TUYA, "accessId")
        val secret = value(Account.TUYA, "accessSecret")
        val uid = value(Account.TUYA, "uid")
        if (id.isEmpty() || secret.isEmpty() || uid.isEmpty()) return ActionResult(false, "Uzupełnij Access ID, Access Secret i UID")
        val region = TuyaRegion.entries.firstOrNull { it.name == value(Account.TUYA, "region") } ?: TuyaRegion.EU
        val devices = TuyaCloudClient(id, secret, region.url).devices(uid)
        store(devices)
        return ActionResult(true, "Tuya: pobrano ${devices.size} urządzeń, z local_key: ${devices.count { it.key != null }}")
    }

    private suspend fun testXiaomi(): ActionResult {
        val session = secrets.get(XIAOMI_SESSION)?.let {
            runCatching { AppJson.decodeFromString(XiaomiSession.serializer(), it) }.getOrNull()
        } ?: return ActionResult(false, "Zaloguj się przyciskiem „Zaloguj na stronie Xiaomi”")
        val server = XiaomiServer.entries.firstOrNull { it.code == value(Account.XIAOMI, "server") } ?: XiaomiServer.DE
        val devices = xiaomi.devices(session, server)
        store(devices)
        val ble = devices.count { it.bleOnly }
        val hint = if (devices.isEmpty()) ". Sprawdź, czy wybrano ten sam serwer co w aplikacji Mi Home" else ""
        return ActionResult(devices.isNotEmpty(), "Xiaomi: ${devices.size} urządzeń, w tym tylko Bluetooth: $ble$hint")
    }

    suspend fun xiaomiLogin(userId: String, passToken: String): ActionResult {
        return try {
            val session = xiaomi.exchange(userId, passToken)
            secrets.put(XIAOMI_SESSION, AppJson.encodeToString(XiaomiSession.serializer(), session))
            test(Account.XIAOMI)
        } catch (e: IOException) {
            ActionResult(false, e.shortMessage())
        }
    }

    private suspend fun testEzviz(): ActionResult {
        val ip = value(Account.EZVIZ, "ip")
        val code = value(Account.EZVIZ, "code")
        if (ip.isEmpty() || code.isEmpty()) return ActionResult(false, "Do testu lokalnego podaj IP kamery i kod z naklejki")
        val main = cameras.testRtsp(RtspTarget(ip, CameraPaths.EZVIZ, "admin", code))
        if (main.ok) return main
        val alt = cameras.testRtsp(RtspTarget(ip, CameraPaths.EZVIZ_ALT, "admin", code))
        return if (alt.ok) alt else ActionResult(false, "${main.message}. Włącz RTSP / „Local Service” w aplikacji EZVIZ")
    }

    private suspend fun testTapo(): ActionResult {
        val ip = value(Account.TAPO, "ip")
        val user = value(Account.TAPO, "camUser")
        val password = value(Account.TAPO, "camPassword")
        if (ip.isEmpty() || user.isEmpty() || password.isEmpty()) return ActionResult(false, "Podaj IP kamery oraz konto kamery")
        val sub = cameras.testRtsp(RtspTarget(ip, CameraPaths.TAPO_SUB, user, password))
        val main = cameras.testRtsp(RtspTarget(ip, CameraPaths.TAPO_MAIN, user, password))
        val onvif = cameras.testOnvif(ip)
        return ActionResult(sub.ok && main.ok, listOf(sub, main, onvif).joinToString("\n") { it.message })
    }

    private suspend fun testYeelight(): ActionResult {
        val ip = value(Account.YEELIGHT, "ip").ifEmpty {
            db.devices().all().firstOrNull { it.ecosystem == Ecosystem.YEELIGHT && it.ip != null }?.ip
                ?: return ActionResult(false, "Skan nie znalazł lampy. Włącz LAN Control albo podaj adres IP")
        }
        val state = yeelight.state(ip)
        return ActionResult(true, "Lampa $ip: ${if (state.on) "włączona" else "wyłączona"}, jasność ${state.brightness ?: "?"}%")
    }

    private suspend fun testIlife(): ActionResult {
        if (value(Account.ILIFE, "mode") == "tuya") {
            val vacuums = db.devices().all().filter {
                it.fromCloud && (it.ecosystem == Ecosystem.ILIFE || it.category == TuyaCloudClient.VACUUM_CATEGORY)
            }
            if (vacuums.isEmpty()) return ActionResult(false, "Konto Tuya nie zawiera odkurzacza. Najpierw przetestuj konto Gosund / Tuya")
            vacuums.forEach { db.devices().setOverride(it.id, Ecosystem.ILIFE) }
            return ActionResult(true, "Znaleziono przez Tuya: ${vacuums.joinToString { it.name }}")
        }
        val ip = value(Account.ILIFE, "ip")
        if (!Net.isValidIpv4(ip)) return ActionResult(false, "Podaj adres IP odkurzacza, aby sprawdzić go w sieci")
        val tuya = Net.isPortOpen(ip, 6668)
        return when {
            tuya -> ActionResult(true, "Robot ma otwarty port Tuya 6668: użyj trybu Tuya / Smart Life")
            Net.isReachable(ip) -> ActionResult(true, "Robot jest w sieci. Konta ILIFEHOME nie da się sprawdzić bez publicznego API")
            else -> ActionResult(false, "Robot $ip nie odpowiada")
        }
    }

    private suspend fun store(cloud: List<CloudDevice>) {
        val merged = DeviceMerger.mergeCloud(db.devices().all(), cloud, System.currentTimeMillis())
        db.devices().delete(merged.delete)
        db.devices().upsert(merged.upsert)
        cloud.forEach { d -> d.key?.let { secrets.put(deviceKey(d.id), it) } }
    }

    companion object {
        const val XIAOMI_SESSION = "xiaomi.session"
        fun deviceKey(id: String) = "device.$id.key"
    }
}
