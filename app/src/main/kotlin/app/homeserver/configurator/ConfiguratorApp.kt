package app.homeserver.configurator

import android.app.Application
import android.content.Context
import androidx.room.Room
import app.homeserver.configurator.battery.BatteryGuard
import app.homeserver.configurator.battery.BatteryReader
import app.homeserver.configurator.battery.ChargeController
import app.homeserver.configurator.battery.ChargeVerdict
import app.homeserver.configurator.battery.GuardReport
import app.homeserver.configurator.battery.GuardStatus
import app.homeserver.configurator.battery.SysfsBackend
import app.homeserver.configurator.battery.TasmotaPlugBackend
import app.homeserver.configurator.battery.WebhookBackend
import app.homeserver.configurator.core.Net
import app.homeserver.configurator.data.AppDatabase
import app.homeserver.configurator.data.EncryptedSecretStore
import app.homeserver.configurator.data.EventLog
import app.homeserver.configurator.data.SecretStore
import app.homeserver.configurator.data.SettingsStore
import app.homeserver.configurator.homedroid.HomedroidManager
import app.homeserver.configurator.integrations.Account
import app.homeserver.configurator.integrations.AccountService
import app.homeserver.configurator.integrations.CameraClient
import app.homeserver.configurator.integrations.InfraredTester
import app.homeserver.configurator.integrations.MiioClient
import app.homeserver.configurator.integrations.MqttTester
import app.homeserver.configurator.integrations.TasmotaClient
import app.homeserver.configurator.integrations.XiaomiCloudClient
import app.homeserver.configurator.integrations.YeelightClient
import app.homeserver.configurator.onboarding.AutoSetup
import app.homeserver.configurator.onboarding.FileExporter
import app.homeserver.configurator.root.LibsuExecutor
import app.homeserver.configurator.root.RootExecutor
import app.homeserver.configurator.scan.LanScanner
import app.homeserver.configurator.update.SelfUpdater
import app.homeserver.configurator.update.UpdateJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File

open class ConfiguratorApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        LibsuExecutor.configure()
        container = createContainer()
        UpdateJob.schedule(this)
    }

    protected open fun createContainer() = AppContainer(this)
}

val Context.container: AppContainer get() = (applicationContext as ConfiguratorApp).container

/** Ręczne wstrzykiwanie zależności: jeden obiekt na proces, wspólny dla UI i usługi. */
class AppContainer(
    context: Context,
    val secrets: SecretStore = EncryptedSecretStore(context),
    val root: RootExecutor = LibsuExecutor(),
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val settings = SettingsStore(context)
    val db: AppDatabase = Room.databaseBuilder(context, AppDatabase::class.java, "configurator.db").build()
    val events = EventLog(db.events(), scope)

    val tasmota = TasmotaClient(secrets)
    val yeelight = YeelightClient()
    val miio = MiioClient()
    val cameras = CameraClient()
    val infrared = InfraredTester(context)
    val files = FileExporter(context)
    val accounts = AccountService(secrets, db, tasmota, cameras, yeelight, MqttTester(), XiaomiCloudClient())
    val scanner = LanScanner(context, root, tasmota, events)
    val updater = SelfUpdater(context.applicationContext, root, settings, events)
    val homedroid = HomedroidManager(context, scope, root, settings, events)

    val batteryReader = BatteryReader(context)
    val sysfs = SysfsBackend(root, settings, batteryReader::read, ::logGuard)
    val chargeController = ChargeController(
        backends = listOf(sysfs, TasmotaPlugBackend(settings, tasmota), WebhookBackend(secrets)),
        store = settings,
        verifyStopped = { before ->
            // Status baterii aktualizuje się z opóźnieniem kilku sekund.
            var stopped = false
            repeat(12) {
                if (!stopped) {
                    delay(1_000)
                    stopped = ChargeVerdict.stopped(before, batteryReader.read())
                }
            }
            stopped
        },
        log = ::logGuard,
    )
    val guard = BatteryGuard(batteryReader::read, chargeController, { settings.settings.value }, sysfs::heartbeat, ::logGuard)
    val guardStatus = MutableStateFlow(GuardStatus())
    /** Moduł ACC steruje tymi samymi węzłami jądra; dwa programy naraz potrafią odciąć ładowanie na dobre. */
    val accActive = MutableStateFlow(false)

    suspend fun refreshAcc() {
        if (!root.isRoot()) return
        val active = root.run(ACC_CHECK).out.any { it.trim() == "acc" }
        if (active && !accActive.value) events.error("Battery Guard", "Moduł ACC w Magisku też steruje ładowaniem")
        accActive.value = active
    }

    val guardReport = GuardReport(context.applicationContext, this)

    val autoSetup = AutoSetup(this)

    private fun logGuard(message: String, error: Boolean) =
        if (error) events.error("Battery Guard", message) else events.info("Battery Guard", message)

    private companion object {
        const val ACC_CHECK = "[ -d /data/adb/modules/acc ] && [ ! -e /data/adb/modules/acc/disable ] && [ ! -e /data/adb/modules/acc/remove ] && echo acc; true"
    }

    private val appContext = context.applicationContext

    fun lanAddress(): String? = Net.lanInfo(appContext)?.address

    /** Kopie zawierają hasła Wi-Fi, dlatego zostają w prywatnym katalogu aplikacji. */
    suspend fun saveTasmotaBackup(name: String, data: ByteArray) = withContext(Dispatchers.IO) {
        val dir = File(appContext.filesDir, "tasmota_backups").apply { mkdirs() }
        File(dir, "${System.currentTimeMillis()}_$name").writeBytes(data)
    }

    suspend fun isHaOnline(): Boolean {
        val url = accounts.value(Account.HA, "url").toHttpUrlOrNull() ?: return false
        return Net.isPortOpen(url.host, url.port)
    }

    suspend fun isMqttOnline(): Boolean = accounts.mqtt().let { Net.isPortOpen(it.host, it.port) }
}
