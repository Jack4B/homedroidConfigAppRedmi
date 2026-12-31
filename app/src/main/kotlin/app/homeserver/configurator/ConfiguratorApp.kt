package app.homeserver.configurator

import android.app.Application
import android.content.Context
import android.os.SystemClock
import androidx.room.Room
import app.homeserver.configurator.battery.AutoTune
import app.homeserver.configurator.battery.BatteryGuard
import app.homeserver.configurator.battery.BatteryReading
import app.homeserver.configurator.battery.Cell
import app.homeserver.configurator.battery.CellProbe
import app.homeserver.configurator.battery.LevelEstimator
import app.homeserver.configurator.battery.BatteryReader
import app.homeserver.configurator.battery.ChargeController
import app.homeserver.configurator.battery.ChargeVerdict
import app.homeserver.configurator.battery.CurrentSign
import app.homeserver.configurator.battery.ChargeDiagnosis
import app.homeserver.configurator.battery.GuardReport
import app.homeserver.configurator.battery.GuardStatus
import app.homeserver.configurator.battery.Rival
import app.homeserver.configurator.battery.Rivals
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
import app.homeserver.configurator.homedroid.ServerRoot
import app.homeserver.configurator.homedroid.ServerWatch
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
import app.homeserver.configurator.onboarding.PlugKeeper
import app.homeserver.configurator.onboarding.configureTasmota
import app.homeserver.configurator.onboarding.lanMqtt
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
    val db: AppDatabase = Room.databaseBuilder(context, AppDatabase::class.java, "configurator.db")
        .addMigrations(*AppDatabase.MIGRATIONS).build()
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

    val batteryReader = BatteryReader(context).apply {
        chargingSign = settings.settings.value.chargingSign
        micro = settings.settings.value.currentInMicro
    }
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
    val level = LevelEstimator(settings.settings.value.realLevel) { v -> settings.update { it.copy(realLevel = v) } }

    @Volatile private var cell: Pair<Long, Cell>? = null

    /** Ostatni pomiar na żywo, o ile nie zdążył się zestarzeć. */
    fun liveCell(): Cell? = cell?.takeIf { SystemClock.elapsedRealtime() - it.first < CELL_FRESH_MS }?.second

    /** Pomiar na żywo; wołany przed każdym obiegiem strażnika, więc jeszcze zanim po starcie włączy on ładowanie. */
    suspend fun probeCell() {
        cell = CellProbe.read(root)?.let { SystemClock.elapsedRealtime() to it }
    }

    /** Odczyt do pokazania i do decyzji strażnika; po drodze uczy [level]. */
    fun readBattery(): BatteryReading {
        val now = SystemClock.elapsedRealtime()
        val live = liveCell()
        val reading = batteryReader.read().let { r -> if (live == null) r else r.copy(voltageMv = live.mv, cellMv = live.restMv) }
        if (batteryReader.micro && !settings.settings.value.currentInMicro) settings.update { it.copy(currentInMicro = true) }
        level.update(reading, settings.settings.value.peakMv, now)
        return reading
    }

    val guard = BatteryGuard(::readBattery, chargeController, { settings.settings.value }, sysfs::heartbeat, ::logGuard) { reading, stop, mayStart ->
        // Zacięty wskaźnik kazałby rozładowywać baterię, która jest już na progu.
        sysfs.descend(reading.copy(percent = level.shown.value ?: reading.percent), stop, mayStart)
    }
    val guardStatus = MutableStateFlow(GuardStatus())
    val rivals = MutableStateFlow<Set<Rival>>(emptySet())

    suspend fun learnCurrentSign() {
        val sign = CurrentSign.charging(db.battery().since(0))
        if (sign != 0 && sign != batteryReader.chargingSign) {
            batteryReader.chargingSign = sign
            settings.update { it.copy(chargingSign = sign) }
            logGuard("Rozpoznano kierunek prądu: podczas ładowania jest ${if (sign > 0) "dodatni" else "ujemny"}", false)
        }
    }

    suspend fun refreshRivals() {
        if (!root.isRoot()) return
        val found = Rivals.parse(root.run(Rivals.SCRIPT).out)
        (found - rivals.value).forEach { events.error("Battery Guard", "${it.label} też steruje ładowaniem") }
        rivals.value = found
    }

    val autoTune = AutoTune(context.applicationContext, this)
    val diagnosis = ChargeDiagnosis(this)
    val guardReport = GuardReport(context.applicationContext, this)

    val autoSetup = AutoSetup(this)

    val plugKeeper = PlugKeeper(
        broker = { if (settings.settings.value.dryRun) null else lanMqtt(this) },
        devices = { db.devices().all() },
        status = { tasmota.status(it) },
        brokerWorks = { accounts.test(Account.MQTT).ok },
        configure = { configureTasmota(this, it) },
        log = { text, error -> if (error) events.error("Tasmota", text) else events.info("Tasmota", text) },
    )

    val server = ServerRoot(root, context.packageName) {
        homedroid.state.value.installed?.packageName ?: homedroid.run { refreshInstalled(); state.value.installed?.packageName }
    }
    val serverWatch = ServerWatch(
        // W trakcie instalacji Homedroid znika celowo.
        probe = { settings.settings.value.let { if (it.watchServer && !it.dryRun && homedroid.state.value.step == null) server.probe() else null } },
        haAnswers = ::haAnswers,
        start = server::start,
        restartHa = server::restartHa,
        knownVersion = { settings.settings.value.haVersion },
        saveVersion = { v -> settings.update { it.copy(haVersion = v) } },
        log = { text, error -> if (error) events.error("Serwer", text) else events.info("Serwer", text) },
        now = SystemClock::elapsedRealtime,
    )

    private fun logGuard(message: String, error: Boolean) =
        if (error) events.error("Battery Guard", message) else events.info("Battery Guard", message)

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

    suspend fun haAnswers(): Boolean = ServerRoot.haAnswers(HA_PORT)

    private companion object {
        /** Stały port modułu Home Assistant w Homedroidzie. */
        const val HA_PORT = 8123
        const val CELL_FRESH_MS = 40_000L
    }

    suspend fun isMqttOnline(): Boolean = accounts.mqtt().let { Net.isPortOpen(it.host, it.port) }
}
