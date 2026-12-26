package app.homeserver.configurator.battery

import app.homeserver.configurator.data.AppSettings
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class GuardStatus(
    val running: Boolean = false,
    val state: GuardState = GuardState(),
    val reading: BatteryReading? = null,
    val backend: BackendId? = null,
    val paused: Boolean = false,
    val haOnline: Boolean = false,
    val problem: String? = null,
)

/** Jeden obieg strażnika: odczyt → decyzja → wykonanie → kontrola skutku. */
class BatteryGuard(
    private val read: () -> BatteryReading,
    private val controller: ChargeController,
    private val settings: () -> AppSettings,
    private val onPausedTick: suspend () -> Unit,
    private val log: (String, Boolean) -> Unit,
) {
    private val lock = Mutex()
    private var state = GuardState()
    private var paused = false
    private var chargingWhilePaused = 0
    private var beforePause: BatteryReading? = null
    private var startNeeded = true
    private var problem: String? = null

    suspend fun tick(): GuardStatus = lock.withLock {
        val cfg = settings()
        if (startNeeded) {
            // Po starcie/restarcie nie wiemy, w jakim stanie zostawiono sprzęt: najpierw ładowanie.
            startNeeded = !cfg.dryRun && !controller.resume(everything = true)
        }
        val reading = try {
            read()
        } catch (e: RuntimeException) {
            log("Odczyt baterii nieudany: ${e.javaClass.simpleName}", true)
            BatteryReading(null, null, charging = false, plugged = false)
        }
        val previous = state.phase
        state = GuardStateMachine.next(state, reading, cfg.guard.normalized(), cfg.manualOverride)
        if (state.phase != previous) {
            log("${state.phase.label} (${reading.percent ?: "?"}%, ${reading.temperature ?: "?"}°C)", state.phase == GuardPhase.FAILSAFE_ERROR)
        }

        if (cfg.dryRun) {
            // Dry-run nie może zostawić telefonu z faktycznie odciętym ładowaniem.
            if (controller.hasPendingRestore()) controller.resume(everything = false)
            if (state.phase != previous) log("[DRY-RUN] ładowanie: ${if (state.phase.allowsCharging) "włącz" else "wyłącz"}", false)
            paused = false
            problem = null
        } else if (state.phase.allowsCharging) {
            allow(reading, cfg)
        } else {
            hold(reading, cfg)
        }
        GuardStatus(true, state, reading, controller.active, paused, problem = problem)
    }

    private suspend fun allow(reading: BatteryReading, cfg: AppSettings) {
        val failsafe = state.phase == GuardPhase.FAILSAFE_CRITICAL || state.phase == GuardPhase.FAILSAFE_ERROR
        val stuck = !reading.charging && (reading.percent ?: 0) <= cfg.guard.startPercent
        if (paused || controller.hasPendingRestore() || (stuck && failsafe)) {
            val wasPaused = paused || controller.hasPendingRestore()
            val ok = controller.resume(everything = failsafe)
            paused = !ok
            problem = if (ok) null else "Nie udało się wznowić ładowania"
            if (ok && wasPaused) log("Ładowanie wznowione", false)
        } else {
            problem = null
        }
        chargingWhilePaused = 0
    }

    private suspend fun hold(reading: BatteryReading, cfg: AppSettings) {
        // Część jąder nadal zgłasza CHARGING, choć prąd już nie płynie; liczy się pomiar.
        val flowing = reading.charging && (!paused || beforePause?.let { ChargeVerdict.stopped(it, reading) } != true)
        if (paused && flowing) {
            // Ponowne podłączenie kabla potrafi zresetować węzeł jądra.
            if (++chargingWhilePaused >= 2) {
                controller.reportIneffective()
                paused = false
                log("Ładowanie wróciło mimo pauzy, ponawiam", true)
            }
        } else {
            chargingWhilePaused = 0
        }
        if (!paused && flowing) {
            beforePause = reading
            paused = controller.pause(cfg.backendMode, reading)
            problem = if (paused) null else "Żaden backend nie zatrzymał ładowania"
        } else if (!flowing) {
            problem = null
        }
        if (controller.hasPendingRestore()) onPausedTick()
    }

    /** Ręczny test sprzętu nie może się przeplatać z decyzjami strażnika. */
    suspend fun <T> exclusive(block: suspend () -> T): T = lock.withLock { block() }

    /** Zatrzymanie strażnika zawsze oddaje ładowanie systemowi. */
    suspend fun shutdown(): Boolean = lock.withLock {
        val ok = !controller.hasPendingRestore() || controller.resume(everything = false)
        paused = !ok
        state = GuardState()
        startNeeded = true
        ok
    }
}
