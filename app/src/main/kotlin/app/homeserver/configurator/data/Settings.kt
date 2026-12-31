package app.homeserver.configurator.data

import android.content.Context
import androidx.core.content.edit
import app.homeserver.configurator.battery.BackendId
import app.homeserver.configurator.battery.BackendMode
import app.homeserver.configurator.battery.GuardConfig
import app.homeserver.configurator.battery.LedgerStore
import app.homeserver.configurator.battery.ManualOverride
import app.homeserver.configurator.core.AppJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

@Serializable
data class AppSettings(
    val dryRun: Boolean = false,
    val wizardDone: Boolean = false,
    val homedroidPackage: String? = null,
    val guardEnabled: Boolean = false,
    val guard: GuardConfig = GuardConfig(),
    val backendMode: BackendMode = BackendMode.AUTO,
    val manualOverride: ManualOverride = ManualOverride.AUTO,
    /** Identyfikator węzła jądra potwierdzonego testem. */
    val sysfsNode: String? = null,
    /** Węzły, które wyłączyły ładowanie, ale nie umiały go włączyć z powrotem. */
    val badNodes: Set<String> = emptySet(),
    /** Wersja testu, którym potwierdzono [sysfsNode]; starsze testy nie sprawdzały wznowienia. */
    val nodeTest: Int = 0,
    val chargerPlugIp: String? = null,
    val chargerPlugMac: String? = null,
    val chargerPlugName: String? = null,
    /** Encja HA użyta w wygenerowanej automatyzacji webhooka. */
    val chargerSwitchEntity: String = "",
    val autoUpdate: Boolean = true,
    /** Dokończ ustawianie ładowania po najbliższym starcie telefonu. */
    val tuneAfterBoot: Boolean = false,
    val lastTune: String? = null,
    val lastDiagnosis: String? = null,
    val rebootRescue: Boolean = true,
    val lastRescueAt: Long = 0,
    /** Pilnuj Homedroida i Home Assistanta. */
    val watchServer: Boolean = true,
    /** Wersja HA, która przeszła już drugi start po aktualizacji. */
    val haVersion: String? = null,
    /** Znak prądu podczas ładowania. Zapamiętany, bo bateria trzymana na jednym poziomie niczego więcej nie zdradza. */
    val chargingSign: Int = 0,
    /** Telefon podaje prąd w mikroamperach. */
    val currentInMicro: Boolean = false,
    /** Najwyższe napięcie baterii widziane podczas ładowania; mówi, z jakim ogniwem mamy do czynienia. */
    val peakMv: Int = 0,
    /** Oszacowany poziom baterii; `null`, gdy wskaźnik telefonu działa. Zapamiętany, żeby przetrwał restart. */
    val realLevel: Int? = null,
    /** Kiedy przełączniki przeszły test przy niepełnej baterii; 0, gdy jeszcze nie. */
    val levelTestedAt: Long = 0,
    val levelTriedAt: Long = 0,
    /** Ostatnia codzienna próba: czy po pauzie ładowanie wraca. */
    val rehearsedAt: Long = 0,
    val rehearsalOk: Boolean = true,
)

/**
 * Co strażnik wyłączył i czego jeszcze nie włączył z powrotem. Zapisywane PRZED wyłączeniem
 * ładowania, żeby po awarii procesu było wiadomo, co przywrócić.
 */
@Serializable
data class ChargeLedger(
    val pausedBy: Set<BackendId> = emptySet(),
    val touchedNodes: Set<String> = emptySet(),
)

class SettingsStore(context: Context) : LedgerStore {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _settings = MutableStateFlow((read("settings", AppSettings.serializer()) ?: AppSettings()).migrated())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    // Wyłączone już węzły pamięta ledger, więc zapomnienie wyboru niczego nie zostawi odciętego.
    private fun AppSettings.migrated() = if (nodeTest < NODE_TEST) copy(sysfsNode = null, nodeTest = NODE_TEST) else this

    @Synchronized
    fun update(transform: (AppSettings) -> AppSettings) {
        val next = transform(_settings.value)
        prefs.edit { putString("settings", AppJson.encodeToString(AppSettings.serializer(), next)) }
        _settings.value = next
    }

    override var ledger: ChargeLedger
        @Synchronized get() = read("ledger", ChargeLedger.serializer()) ?: ChargeLedger()

        @Synchronized set(value) {
            // commit(): wpis musi być na dysku, zanim ładowanie zostanie wyłączone.
            prefs.edit(commit = true) { putString("ledger", AppJson.encodeToString(ChargeLedger.serializer(), value)) }
        }

    companion object {
        const val NODE_TEST = 2
    }

    private fun <T> read(key: String, serializer: kotlinx.serialization.KSerializer<T>): T? =
        prefs.getString(key, null)?.let { runCatching { AppJson.decodeFromString(serializer, it) }.getOrNull() }
}
