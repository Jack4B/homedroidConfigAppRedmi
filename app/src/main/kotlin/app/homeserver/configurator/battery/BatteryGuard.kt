package app.homeserver.configurator.battery

import app.homeserver.configurator.data.AppSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs

data class GuardStatus(
    val running: Boolean = false,
    val state: GuardState = GuardState(),
    val reading: BatteryReading? = null,
    val backend: BackendId? = null,
    val paused: Boolean = false,
    val haOnline: Boolean = false,
    val problem: String? = null,
    /** Ładowanie jest dozwolone, a mimo ponawiania bateria nadal się nie ładuje. */
    val notCharging: Boolean = false,
    /** Poziom, według którego strażnik zdecydował: zmierzony, a gdy wskaźnik telefonu działa, to z telefonu. */
    val level: Int? = reading?.percent,
) {
    /** Pauza działa, telefon stoi na ładowarce, a prąd baterii jest zerowy: poziom sam nie spadnie do progu [stop]. */
    fun restingAbove(stop: Int): Boolean {
        val r = reading ?: return false
        return paused && state.phase == GuardPhase.PAUSED_FULL && r.plugged && (r.percent ?: 0) > stop + 1 && abs(r.currentMa) < CurrentSign.MIN_MA
    }

    /** Bateria doszła do progu i odpoczywa; bez tej informacji stały poziom wygląda jak ciągłe ładowanie. */
    fun holding(stop: Int, level: Int?): Boolean {
        val r = reading ?: return false
        return paused && state.phase == GuardPhase.PAUSED_FULL && r.plugged && (level ?: r.percent ?: 100) <= stop + 2 && abs(r.currentMa) < CurrentSign.MIN_MA
    }
}

/** Jeden obieg strażnika: odczyt → decyzja → wykonanie → kontrola skutku. */
class BatteryGuard(
    private val read: () -> BatteryReading,
    private val controller: ChargeController,
    private val settings: () -> AppSettings,
    private val onPausedTick: suspend () -> Unit,
    private val log: (String, Boolean) -> Unit,
    /** Poziom zmierzony z baterii; `null`, gdy procentom telefonu można wierzyć. */
    private val measured: () -> Int? = { null },
    /** Sprowadza baterię do progu STOP, gdy podczas pauzy telefon żyje z ładowarki. */
    private val descend: suspend (reading: BatteryReading, stop: Int, mayStart: Boolean) -> Unit = { _, _, _ -> },
) {
    private val lock = Mutex()
    private var state = GuardState()
    private var paused = false
    private var chargingWhilePaused = 0
    /** Najniższy poziom od wstrzymania; dopiero jego wzrost dowodzi, że prąd wrócił. */
    private var pausedLevel = 0
    private var startNeeded = true
    private var problem: String? = null

    // Kontrola skutku wznowienia; liczniki żyją tylko w czasie, gdy ładowanie jest dozwolone.
    private var idleTicks = 0
    private var outflowTicks = 0
    private var peak: Int? = null
    private var drainingFrom: Int? = null
    private var awaitingCurrent = false
    private var alarm = false
    private var estimated = false
    /** Codzienna próba nie przywróciła ładowania; gaśnie, gdy prąd znowu popłynie. */
    private var rehearsalFailed = false

    suspend fun tick(): GuardStatus = lock.withLock {
        val cfg = settings()
        if (startNeeded) {
            // Po starcie/restarcie nie wiemy, w jakim stanie zostawiono sprzęt: najpierw ładowanie.
            startNeeded = !cfg.dryRun && !controller.resume(everything = true)
        }
        val phone = try {
            read()
        } catch (e: RuntimeException) {
            log("Odczyt baterii nieudany: ${e.javaClass.simpleName}", true)
            BatteryReading(null, null, charging = false, plugged = false)
        }
        // Zacięty wskaźnik pokazuje 97% także przy 40%, więc progi muszą patrzeć na poziom zmierzony.
        val real = if (phone.percent == null) null else measured()
        val reading = if (real == null) phone else phone.copy(percent = real)
        estimated = real != null
        if (rehearsalFailed && flowsIn(reading)) rehearsalFailed = false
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
            resetResumeCheck()
        } else if (state.phase.allowsCharging) {
            allow(reading)
        } else {
            hold(reading, cfg)
        }
        GuardStatus(true, state, phone, controller.active, paused, problem = problem, notCharging = alarm || rehearsalFailed, level = reading.percent)
    }

    private suspend fun allow(reading: BatteryReading) {
        val failsafe = state.phase in setOf(GuardPhase.FAILSAFE_CRITICAL, GuardPhase.FAILSAFE_VOLTAGE, GuardPhase.FAILSAFE_ERROR)
        chargingWhilePaused = 0
        val idle = observe(reading)
        val owed = paused || controller.hasPendingRestore()
        val insist = idleTicks >= CONFIRM_TICKS && (idleTicks - CONFIRM_TICKS) % RETRY_TICKS == 0
        if (insist) {
            if (idleTicks == CONFIRM_TICKS) {
                log("Ładowanie jest dozwolone, ale bateria się nie ładuje (${describe(reading)}); wymuszam", true)
            }
            paused = !controller.resume(everything = true, force = true)
            awaitingCurrent = true
        } else if (owed || (failsafe && idle && idleTicks == 1)) {
            paused = !controller.resume(everything = failsafe)
            if (!paused && owed) log("Wysłano polecenie wznowienia ładowania, sprawdzam skutek", false)
            awaitingCurrent = true
        }
        if (awaitingCurrent && !idle && !reading.outflow && drainingFrom == null && !paused) {
            awaitingCurrent = false
            log("Ładowanie potwierdzone (${describe(reading)})", false)
        }
        val wasAlarm = alarm
        alarm = idleTicks >= ALARM_TICKS || drainingFrom != null
        if (alarm && !wasAlarm) log("Bateria nadal się nie ładuje mimo ponawiania (${describe(reading)})", true)
        problem = when {
            drainingFrom != null -> "Bateria spada mimo ładowania. Sprawdź ładowarkę i kabel"
            alarm -> "Telefon się nie ładuje! Sprawdź ładowarkę, kabel i gniazdko"
            paused -> "Nie udało się wznowić ładowania"
            idleTicks >= CONFIRM_TICKS -> "Ładowanie nie ruszyło, ponawiam"
            else -> null
        }
    }

    /**
     * Czy bateria faktycznie nie przyjmuje prądu. Samemu statusowi nie można ufać: część jąder zgłasza
     * CHARGING także przy odciętym ładowaniu, dlatego liczy się również spadający poziom.
     */
    private suspend fun observe(reading: BatteryReading): Boolean {
        val percent = reading.percent
        // Zacięty licznik pokazuje „pełną” także wtedy, gdy trzeba pilnować ładowania.
        val full = percent != null && (percent >= FULL_PERCENT || (estimated && reading.full && percent >= NEARLY_FULL_PERCENT))
        if (full && state.phase != GuardPhase.FAILSAFE_VOLTAGE) {
            resetResumeCheck()
            return false
        }
        drainingFrom?.let { if (percent != null && percent > it) drainingFrom = null }
        val rising = peak?.let { percent != null && percent > it } == true
        val top = maxOf(peak ?: 0, percent ?: 0)
        peak = top
        // Poziom zmierzony bywa korygowany skokiem w dół; odpływ zdradza wtedy sam prąd.
        val falling = !estimated && percent != null && reading.charging && percent <= top - DRAIN_PERCENT
        if (falling) {
            log("Poziom spadł z $top% do $percent%, choć system zgłasza ładowanie; wymuszam", true)
            controller.resume(everything = true, force = true)
            awaitingCurrent = true
            peak = percent
            drainingFrom = percent
        }
        // Chwilowy duży pobór też odwraca prąd, więc liczy się dopiero stały odpływ bez wzrostu poziomu.
        outflowTicks = if (reading.outflow && !rising) outflowTicks + 1 else 0
        val idle = !reading.charging || outflowTicks >= OUTFLOW_TICKS
        idleTicks = if (idle) idleTicks + 1 else 0
        // Spadek bez statusu ładowania obsługuje licznik obiegów, a nie wykrywanie fałszywego statusu.
        if (idle || estimated) peak = percent
        return idle
    }

    private fun resetResumeCheck() {
        idleTicks = 0
        outflowTicks = 0
        peak = null
        drainingFrom = null
        awaitingCurrent = false
        alarm = false
    }

    private fun describe(r: BatteryReading) =
        "${r.percent ?: "?"}%, ${r.inflowMa ?: r.currentMa} mA, zasilanie: ${if (r.plugged) "jest" else "brak"}"

    private suspend fun hold(reading: BatteryReading, cfg: AppSettings) {
        resetResumeCheck()
        if (rehearsalFailed) {
            // Najpierw ładowanie musi wrócić: niczego nie odcinamy ani nie podtrzymujemy odcięcia.
            if (controller.hasPendingRestore()) controller.resume(everything = true)
            paused = false
            problem = REHEARSAL_PROBLEM
            return
        }
        // Część jąder nadal zgłasza CHARGING, choć prąd już nie płynie. Prąd w spoczynku i przy lekkim
        // ładowaniu bywa podobny, dlatego po wstrzymaniu liczy się tylko rosnący poziom.
        val percent = reading.percent ?: 0
        // „Pełna” znaczy, że telefon nadal stoi na ładowarce; strażnik ma go wtedy rozładować do progu.
        // Zacięte procenty nie wzrosną nigdy, a poziom zmierzony drga; wtedy rozstrzyga sam prąd.
        val back = if (estimated) reading.inflowMa?.let { it >= CurrentSign.MIN_MA } == true else percent > pausedLevel
        val flowing = reading.full || (reading.charging && (!paused || back))
        if (paused) pausedLevel = minOf(pausedLevel, percent)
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
            pausedLevel = percent
            paused = controller.pause(cfg.backendMode, reading)
            problem = if (paused) null else "Żaden backend nie zatrzymał ładowania"
        } else if (!flowing) {
            problem = null
        }
        if (controller.hasPendingRestore()) onPausedTick()
        if (paused && controller.active == BackendId.SYSFS) {
            descend(reading, cfg.guard.normalized().stopPercent, state.phase == GuardPhase.PAUSED_FULL)
        }
    }

    private fun flowsIn(r: BatteryReading) = r.inflowMa?.let { it >= CurrentSign.MIN_MA } ?: r.charging

    /**
     * Próba generalna: na chwilę włącza ładowanie i sprawdza, czy prąd wrócił. Lepiej dowiedzieć się o zaciętym
     * sterowniku przy 85% niż przy 40%. Pauzę przywraca następny obieg.
     *
     * @return `null`, gdy nie było czego sprawdzać.
     */
    suspend fun rehearse(): Boolean? = lock.withLock {
        val before = read()
        if (!(paused || rehearsalFailed) || !before.plugged || settings().dryRun) return@withLock null
        paused = !controller.resume(everything = true)
        var ok = flowReturns()
        if (!ok && read().plugged) {
            log("Próba: ładowanie nie wróciło zwykłym poleceniem, wymuszam", true)
            paused = !controller.resume(everything = true, force = true)
            ok = flowReturns()
        }
        val after = read()
        if (!ok && !after.plugged) return@withLock null
        rehearsalFailed = !ok
        if (ok) log("Próba udana: po pauzie ładowanie wraca (${describe(after)})", false)
        else log("Próba nieudana: ładowanie nie wróciło (${describe(after)})", true)
        ok
    }

    private suspend fun flowReturns(): Boolean {
        var good = 0
        repeat(REHEARSAL_SECONDS) {
            delay(1_000)
            good = if (flowsIn(read())) good + 1 else 0
            if (good == 3) return true
        }
        return false
    }

    /** Ręczny test sprzętu nie może się przeplatać z decyzjami strażnika. */
    suspend fun <T> exclusive(block: suspend () -> T): T = lock.withLock { block() }

    /** Zatrzymanie strażnika zawsze oddaje ładowanie systemowi. */
    suspend fun shutdown(): Boolean = lock.withLock {
        val ok = !controller.hasPendingRestore() || controller.resume(everything = false)
        paused = !ok
        state = GuardState()
        startNeeded = true
        rehearsalFailed = false
        resetResumeCheck()
        ok
    }

    private companion object {
        /** Status baterii zmienia się z opóźnieniem, więc jeden obieg (15 s) bez prądu to jeszcze nie awaria. */
        const val CONFIRM_TICKS = 2
        /** Ponawianie co minutę. */
        const val RETRY_TICKS = 4
        const val ALARM_TICKS = 12
        /** Dwie minuty. */
        const val OUTFLOW_TICKS = 8
        const val DRAIN_PERCENT = 2
        /** Powyżej tego poziomu ładowarka sama kończy pracę. */
        const val FULL_PERCENT = 95
        /** Poziom zmierzony ma kilka procent błędu, więc przy statusie „pełna” wystarczy tyle. */
        const val NEARLY_FULL_PERCENT = 90
        const val REHEARSAL_SECONDS = 45
        const val REHEARSAL_PROBLEM = "Próba ładowania nie powiodła się. Sprawdź ładowarkę i kabel"
    }
}
