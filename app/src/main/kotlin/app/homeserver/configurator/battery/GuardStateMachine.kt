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
    FAILSAFE_VOLTAGE(true, "failsafe: napięcie niskie mimo wysokich procentów"),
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
) {
    /**
     * Napięcie przeliczone na stan bez obciążenia. W przeciwieństwie do procentów pochodzi wprost z pomiaru,
     * więc zdradza licznik, który się zaciął. 0, gdy system nie podał napięcia.
     */
    val restMv: Int get() = if (voltageMv <= 0) 0 else voltageMv - (inflowMa ?: 0) * RESISTANCE_MOHM / 1000

    private companion object {
        /** Typowy opór wewnętrzny; begonia podaje 140 mΩ. */
        const val RESISTANCE_MOHM = 140
    }
}

/** Co o poziomie mówi samo napięcie. Zakresy są ostrożne, bo krzywa zależy od ogniwa. */
object VoltageCheck {
    /** Tyle ma ogniwo litowe przy około 25%. */
    const val LOW_MV = 3_750
    const val RECOVERED_MV = 4_050
    /** Ogniwo ładowane powyżej tej wartości ma w spoczynku około 4,38 V przy 100% i 4,25 V przy 85%. */
    private const val HIGH_CELL_MV = 4_400

    /** @param peakMv najwyższe napięcie zmierzone w tym telefonie podczas ładowania. */
    fun drainFloor(peakMv: Int): Int = if (peakMv >= HIGH_CELL_MV) 4_200 else 4_050

    /** Telefon pokazuje prawie pełną baterię, a napięcie temu przeczy. */
    fun percentTooHigh(reading: BatteryReading, peakMv: Int): Boolean =
        peakMv >= HIGH_CELL_MV && (reading.percent ?: 0) >= 95 && reading.restMv in 1..(peakMv - 130)

    /** Napięcie spoczynkowe → poziom dla ogniw ładowanych powyżej 4,4 V. Przybliżenie, stąd zaokrąglanie w [levelText]. */
    private val CURVE = listOf(
        3_400 to 0, 3_680 to 10, 3_740 to 20, 3_780 to 30, 3_830 to 40, 3_900 to 50,
        4_000 to 60, 4_100 to 70, 4_200 to 80, 4_300 to 90, 4_400 to 100,
    )
    /** Mniejsza różnica może wynikać z obciążenia albo temperatury, a nie z zaciętego licznika. */
    private const val CLEAR_GAP = 20

    private fun fromCurve(mv: Int): Int {
        if (mv <= CURVE.first().first) return 0
        val (low, high) = CURVE.zipWithNext().firstOrNull { (_, b) -> mv <= b.first } ?: return 100
        return low.second + (mv - low.first) * (high.second - low.second) / (high.first - low.first)
    }

    /** Poziom oszacowany z napięcia; `null`, dopóki procentom telefonu można wierzyć. */
    fun realPercent(reading: BatteryReading, peakMv: Int): Int? {
        val shown = reading.percent ?: return null
        if (peakMv < HIGH_CELL_MV || reading.restMv <= 0) return null
        val estimate = fromCurve(reading.restMv)
        return estimate.takeIf { it < shown && (percentTooHigh(reading, peakMv) || shown - it >= CLEAR_GAP) }
    }

    /** Poziom do pokazania człowiekowi, np. „ok. 85%”. */
    fun levelText(reading: BatteryReading?, peakMv: Int): String =
        reading?.let { realPercent(it, peakMv) }?.let { "ok. ${rounded(it)}%" } ?: "${reading?.percent ?: "–"}%"

    /** Dokładniejsza liczba udawałaby precyzję, której napięcie nie daje. */
    fun rounded(percent: Int): Int = (percent + 2) / 5 * 5
}

/**
 * Czysta funkcja przejścia. Priorytety, od najwyższego:
 * błąd odczytu → bateria krytyczna (według procentów albo napięcia) → przegrzanie → decyzja ręczna → progi START/STOP.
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
        val limit = if (state.phase == GuardPhase.FAILSAFE_VOLTAGE) VoltageCheck.RECOVERED_MV else VoltageCheck.LOW_MV
        val phase = when {
            percent < config.criticalPercent -> GuardPhase.FAILSAFE_CRITICAL
            (!wants || manual == ManualOverride.PAUSE) && reading.restMv in 1 until limit -> GuardPhase.FAILSAFE_VOLTAGE
            hot -> GuardPhase.PAUSED_HOT
            manual == ManualOverride.CHARGE -> GuardPhase.MANUAL_CHARGE
            manual == ManualOverride.PAUSE -> GuardPhase.MANUAL_PAUSE
            wants -> GuardPhase.CHARGING
            else -> GuardPhase.PAUSED_FULL
        }
        return GuardState(phase, wants)
    }
}
