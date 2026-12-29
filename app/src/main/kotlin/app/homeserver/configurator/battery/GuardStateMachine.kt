package app.homeserver.configurator.battery

import kotlinx.serialization.Serializable

@Serializable
data class GuardConfig(
    val startPercent: Int = 40,
    val stopPercent: Int = 70,
    val maxTemp: Float = 40f,
    val resumeTemp: Float = 36f,
    val criticalPercent: Int = 35,
) {
    /** Wymusza spójność progów niezależnie od tego, skąd pochodzą (suwak, import kopii). */
    fun normalized(): GuardConfig {
        val start = startPercent.coerceIn(criticalPercent + 1, 85)
        val stop = stopPercent.coerceIn(start + 5, 95)
        val max = maxTemp.coerceIn(35f, 50f)
        return copy(startPercent = start, stopPercent = stop, maxTemp = max, resumeTemp = resumeTemp.coerceIn(25f, max - 1f))
    }
}

@Serializable
enum class ManualOverride(val label: String) { AUTO("Auto"), CHARGE("Ładuj"), PAUSE("Wstrzymaj") }

enum class GuardPhase(val allowsCharging: Boolean, val label: String) {
    CHARGING(true, "ładowanie dozwolone"),
    PAUSED_FULL(false, "pauza: próg STOP osiągnięty"),
    PAUSED_HOT(false, "pauza: przegrzanie"),
    MANUAL_CHARGE(true, "ładowanie wymuszone ręcznie"),
    MANUAL_PAUSE(false, "pauza ręczna"),
    FAILSAFE_CRITICAL(true, "failsafe: krytycznie niska bateria"),
    FAILSAFE_ERROR(true, "failsafe: błąd odczytu baterii"),
}

/** @property wantsCharge pamięć histerezy; przetrwa pauzę termiczną. */
data class GuardState(val phase: GuardPhase = GuardPhase.CHARGING, val wantsCharge: Boolean = true)

/** `null` oznacza, że systemu nie udało się zapytać o daną wartość. */
data class BatteryReading(
    val percent: Int?,
    val temperature: Float?,
    val charging: Boolean,
    val plugged: Boolean,
    val currentMa: Int = 0,
    val voltageMv: Int = 0,
    /** System zgłasza pracę na baterii. Nie jest to zaprzeczenie [charging]: bywa też „pełna” i „nie ładuje”. */
    val discharging: Boolean = false,
    val full: Boolean = false,
    /** Mimo podłączonej ładowarki prąd płynie z baterii; wiadomo dopiero po poznaniu znaku prądu. */
    val outflow: Boolean = false,
    /** Prąd baterii ze znakiem zrozumiałym dla człowieka: plus ładuje, minus rozładowuje. `null`, gdy znak jeszcze nieznany. */
    val inflowMa: Int? = null,
)

/**
 * Czysta funkcja przejścia. Priorytety, od najwyższego:
 * błąd odczytu → bateria krytyczna → przegrzanie → decyzja ręczna → progi START/STOP.
 */
object GuardStateMachine {
    fun next(state: GuardState, reading: BatteryReading, config: GuardConfig, manual: ManualOverride): GuardState {
        val percent = reading.percent?.takeIf { it in 0..100 }
        val temp = reading.temperature?.takeIf { it > -30f && it < 100f }
        if (percent == null || temp == null) return state.copy(phase = GuardPhase.FAILSAFE_ERROR)

        val wants = when {
            percent >= config.stopPercent -> false
            percent <= config.startPercent -> true
            else -> state.wantsCharge
        }
        val hot = temp > config.maxTemp || (state.phase == GuardPhase.PAUSED_HOT && temp >= config.resumeTemp)
        val phase = when {
            percent < config.criticalPercent -> GuardPhase.FAILSAFE_CRITICAL
            hot -> GuardPhase.PAUSED_HOT
            manual == ManualOverride.CHARGE -> GuardPhase.MANUAL_CHARGE
            manual == ManualOverride.PAUSE -> GuardPhase.MANUAL_PAUSE
            wants -> GuardPhase.CHARGING
            else -> GuardPhase.PAUSED_FULL
        }
        return GuardState(phase, wants)
    }
}
