package app.homeserver.configurator.battery

import app.homeserver.configurator.data.ChargeLedger
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable

@Serializable
enum class BackendId(val label: String) { SYSFS("sysfs"), TASMOTA("Tasmota"), WEBHOOK("HA webhook") }

@Serializable
enum class BackendMode(val label: String, val order: List<BackendId>) {
    AUTO("Auto", listOf(BackendId.SYSFS, BackendId.TASMOTA, BackendId.WEBHOOK)),
    SYSFS("Root sysfs", listOf(BackendId.SYSFS)),
    TASMOTA("Tasmota", listOf(BackendId.TASMOTA)),
    WEBHOOK("HA Webhook", listOf(BackendId.WEBHOOK)),
}

interface ChargeBackend {
    val id: BackendId

    /** Czy backend jest skonfigurowany i ma szansę zadziałać (root / adres gniazdka / webhook). */
    suspend fun isAvailable(): Boolean

    /** `true`, gdy polecenie zostało przyjęte. O skutku decyduje dopiero pomiar baterii. */
    suspend fun setCharging(enabled: Boolean): Boolean

    /** Mocniejsze wznowienie, gdy zwykłe polecenie zostało przyjęte, a prąd nie popłynął. */
    suspend fun forceCharging(): Boolean = setCharging(true)

    /** Polecenie „wyłącz” nie dało skutku. `true`, gdy backend ma jeszcze inny sposób i warto spróbować od razu. */
    suspend fun ineffective(): Boolean = false
}

interface LedgerStore {
    var ledger: ChargeLedger
}

/**
 * Wybiera backend i przełącza się na następny, gdy pomiar nie potwierdzi zatrzymania ładowania.
 * Wznawianie obejmuje zawsze wszystkie backendy, które mogły wcześniej odciąć zasilanie.
 */
class ChargeController(
    private val backends: List<ChargeBackend>,
    private val store: LedgerStore,
    private val verifyStopped: suspend (before: BatteryReading) -> Boolean,
    private val log: (message: String, error: Boolean) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val retryDelayMs: Long = 1_500,
) {
    private val failedAt = mutableMapOf<BackendId, Long>()

    var active: BackendId? = null
        private set

    /** @param before pomiar sprzed wyłączenia, punkt odniesienia dla kontroli skutku. */
    suspend fun pause(mode: BackendMode, before: BatteryReading): Boolean {
        for (id in mode.order) {
            val backend = backends.firstOrNull { it.id == id } ?: continue
            val coolingDown = failedAt[id]?.let { now() - it < RETRY_FAILED_AFTER_MS } == true
            if (coolingDown || !backend.isAvailable()) continue

            store.ledger = store.ledger.let { it.copy(pausedBy = it.pausedBy + id) }
            if (stops(backend, before) || (backend.ineffective() && stops(backend, before))) {
                active = id
                log("Ładowanie wstrzymane przez ${id.label}", false)
                return true
            }
            log("${id.label}: nie zatrzymano ładowania, próbuję następnego sposobu", true)
            failedAt[id] = now()
            if (attempt(backend, true)) clear(id)
        }
        active = null
        return false
    }

    /**
     * @param everything także backendy, których nie ma w rejestrze (start usługi, failsafe).
     * @param force zwykłe wznowienie nie dało skutku; użyj [ChargeBackend.forceCharging].
     */
    suspend fun resume(everything: Boolean, force: Boolean = false): Boolean {
        val recorded = store.ledger.let { if (it.touchedNodes.isEmpty()) it.pausedBy else it.pausedBy + BackendId.SYSFS }
        var ok = true
        for (backend in backends) {
            val required = backend.id in recorded
            if (!required && !(everything && backend.isAvailable())) continue
            if (attempt(backend, true, force)) {
                clear(backend.id)
            } else if (required) {
                ok = false
                log("${backend.id.label}: nie udało się wznowić ładowania, ponowię", true)
            }
        }
        if (ok) active = null
        return ok
    }

    fun hasPendingRestore(): Boolean = store.ledger.let { it.pausedBy.isNotEmpty() || it.touchedNodes.isNotEmpty() }

    /** Ładowanie wróciło mimo pauzy: dany backend przestał działać. */
    fun reportIneffective() {
        active?.let { failedAt[it] = now() }
        active = null
    }

    fun forgetFailures() = failedAt.clear()

    private suspend fun stops(backend: ChargeBackend, before: BatteryReading) = attempt(backend, false) && verifyStopped(before)

    private fun clear(id: BackendId) {
        store.ledger = store.ledger.let { it.copy(pausedBy = it.pausedBy - id) }
    }

    private suspend fun attempt(backend: ChargeBackend, enabled: Boolean, force: Boolean = false): Boolean {
        repeat(ATTEMPTS) { i ->
            if (if (force) backend.forceCharging() else backend.setCharging(enabled)) return true
            if (i < ATTEMPTS - 1) delay(retryDelayMs)
        }
        return false
    }

    private companion object {
        const val ATTEMPTS = 3
        const val RETRY_FAILED_AFTER_MS = 10 * 60_000L
    }
}
