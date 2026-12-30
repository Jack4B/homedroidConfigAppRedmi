package app.homeserver.configurator.battery

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Prawdziwy poziom baterii, gdy wskaźnik telefonu się zaciął.
 *
 * Poziom jest pamiętany: w ruch wprawia go zmierzony prąd, a napięcie powoli go poprawia. Napięciu z [CellProbe]
 * można ufać stale. Napięcie z Androida bywa sprzed kilku minut, więc bez roota liczy się tylko po długim spoczynku.
 */
class LevelEstimator(remembered: Int?, private val save: (Int?) -> Unit) {
    private var level: Double? = remembered?.toDouble()
    private var saved = remembered
    private var lastAt: Long? = null
    private var restingSince: Long? = null
    /** Zapamiętany poziom porównano już z pomiarem na żywo; do tego czasu mógł się zestarzeć. */
    private var anchored = false

    private val _shown = MutableStateFlow(remembered)
    /** Poziom do pokazania; `null`, gdy procentom telefonu można wierzyć. */
    val shown: StateFlow<Int?> = _shown.asStateFlow()

    /** @param now zegar, który nie cofa się przy zmianie czasu. */
    @Synchronized
    fun update(reading: BatteryReading, peakMv: Int, now: Long) {
        val percent = reading.percent ?: return
        val flow = reading.inflowMa
        val passed = lastAt?.let { now - it }?.takeIf { it in 0..MAX_GAP_MS }
        lastAt = now
        val resting = if (flow == null) !reading.charging else abs(flow) < CurrentSign.MIN_MA
        restingSince = if (!resting) null else restingSince?.takeIf { passed != null } ?: now
        val live = reading.cellMv != null
        val settled = restingSince?.let { now - it >= SETTLE_MS } == true
        val calm = flow == null || abs(flow) < CALM_MA
        val measured = if (live || settled) VoltageCheck.percentAt(reading.restMv, peakMv) else null

        var next = level
        if (next == null) {
            val lies = measured != null && percent - measured >= if (percent >= 95) FULL_GAP else CLEAR_GAP
            if (lies && calm) next = measured?.toDouble()
        } else {
            val dt = passed ?: 0
            if (flow != null && abs(flow) in CurrentSign.MIN_MA..MAX_MA) next += flow * dt / MS_PER_HOUR / CAPACITY_MAH * 100
            if (measured != null) {
                if (live && calm && !anchored && abs(measured - next) >= STALE_GAP) next = measured.toDouble()
                next += (measured - next) * dt / if (calm) CORRECTION_MS else CORRECTION_LOADED_MS
            }
            next = next.coerceIn(0.0, 100.0)
            if (percent - next <= HEALED_GAP) next = null
        }
        if (live && calm) anchored = true
        level = next
        val old = _shown.value
        if (next == null) _shown.value = null
        // Zapas, żeby liczba nie migała na granicy zaokrąglenia.
        else if (old == null || abs(next - old) >= 0.8) _shown.value = next.roundToInt()
        if (_shown.value != saved) { saved = _shown.value; save(saved) }
    }

    companion object {
        /** Mniejsza różnica może wynikać z obciążenia albo temperatury, a nie z zaciętego licznika. */
        private const val CLEAR_GAP = 20
        private const val FULL_GAP = 10
        private const val HEALED_GAP = 2
        /** Tyle zapamiętany poziom nie mógłby się pomylić, gdyby nadal był aktualny. */
        private const val STALE_GAP = 6
        private const val MAX_GAP_MS = 5 * 60_000L
        private const val SETTLE_MS = 15 * 60_000L
        /** Przy większym prądzie napięcie ogniwa odchyla się mocniej, niż wynika z samego oporu. */
        private const val CALM_MA = 500
        private const val CORRECTION_MS = 30 * 60_000.0
        private const val CORRECTION_LOADED_MS = 120 * 60_000.0
        private const val MS_PER_HOUR = 3_600_000.0
        /** Typowa pojemność; ewentualną różnicę poprawia napięcie. */
        private const val CAPACITY_MAH = 4_000
        private const val MAX_MA = 5_000

        /** Np. „ok. 88%” z oszacowania albo zwykłe „60%” z telefonu. */
        fun text(reading: BatteryReading?, shown: Int?): String = shown?.let { "ok. $it%" } ?: "${reading?.percent ?: "–"}%"
    }
}
