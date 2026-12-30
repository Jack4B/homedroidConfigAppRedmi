package app.homeserver.configurator.battery

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Prawdziwy poziom baterii, gdy wskaźnik telefonu się zaciął.
 *
 * Android podaje prąd na bieżąco, a napięcie z opóźnieniem nawet kilku minut, więc pojedynczy odczyt
 * potrafi się pomylić o kilkadziesiąt procent. Dlatego poziom jest pamiętany: w ruch wprawia go zmierzony
 * prąd, a napięcie tylko powoli go poprawia, i to dopiero po dłuższej chwili bez ładowania.
 */
class LevelEstimator(remembered: Int?, private val save: (Int?) -> Unit) {
    private var level: Double? = remembered?.toDouble()
    private var saved = remembered
    private var lastAt: Long? = null
    private var charging = false
    private var since = 0L

    private val _shown = MutableStateFlow(remembered?.let(::rounded))
    /** Zaokrąglony poziom do pokazania; `null`, gdy procentom telefonu można wierzyć. */
    val shown: StateFlow<Int?> = _shown.asStateFlow()

    /** Dokładniejsza wartość na wykres. */
    val current: Int? @Synchronized get() = level?.roundToInt()

    /** @param now zegar, który nie cofa się przy zmianie czasu. */
    @Synchronized
    fun update(reading: BatteryReading, peakMv: Int, now: Long) {
        val percent = reading.percent ?: return
        val flow = reading.inflowMa
        val chargingNow = if (flow == null) reading.charging else flow >= CurrentSign.MIN_MA
        val passed = lastAt?.let { now - it }?.takeIf { it in 0..MAX_GAP_MS }
        if (passed == null || chargingNow != charging) since = now
        charging = chargingNow
        lastAt = now
        val steadyFor = now - since
        val byVoltage = VoltageCheck.percentAt(reading.restMv, peakMv)

        var next = level
        if (next == null) {
            val believable = percent - (byVoltage ?: percent) < if (percent >= 95) FULL_GAP else CLEAR_GAP
            if (!believable && (!charging || steadyFor >= CHARGING_PROOF_MS)) next = byVoltage?.toDouble()
        } else {
            val dt = passed ?: 0
            if (flow != null && abs(flow) in CurrentSign.MIN_MA..MAX_MA) next += flow * dt / MS_PER_HOUR / CAPACITY_MAH * 100
            if (byVoltage != null && !charging && steadyFor >= SETTLE_MS) next += (byVoltage - next) * dt / CORRECTION_MS
            next = next.coerceIn(0.0, 100.0)
            if (percent - next <= HEALED_GAP) next = null
        }
        level = next
        val old = _shown.value
        if (next == null) _shown.value = null
        // Zapas ponad połowę kroku, żeby liczba nie skakała na granicy zaokrąglenia.
        else if (old == null || abs(next - old) >= STEP - 1) _shown.value = rounded(next.roundToInt())
        next?.roundToInt().let { if (it != saved) { saved = it; save(it) } }
    }

    companion object {
        private const val STEP = 5
        /** Mniejsza różnica może wynikać z obciążenia albo temperatury, a nie z zaciętego licznika. */
        private const val CLEAR_GAP = 20
        private const val FULL_GAP = 10
        private const val HEALED_GAP = 5
        private const val MAX_GAP_MS = 5 * 60_000L
        private const val CHARGING_PROOF_MS = 3 * 60_000L
        private const val SETTLE_MS = 15 * 60_000L
        private const val CORRECTION_MS = 30 * 60_000.0
        private const val MS_PER_HOUR = 3_600_000.0
        /** Typowa pojemność; ewentualną różnicę poprawia napięcie. */
        private const val CAPACITY_MAH = 4_000
        private const val MAX_MA = 5_000

        private fun rounded(percent: Int): Int = (percent + 2) / STEP * STEP

        /** Np. „ok. 85%” z oszacowania albo zwykłe „60%” z telefonu. */
        fun text(reading: BatteryReading?, shown: Int?): String = shown?.let { "ok. $it%" } ?: "${reading?.percent ?: "–"}%"
    }
}
