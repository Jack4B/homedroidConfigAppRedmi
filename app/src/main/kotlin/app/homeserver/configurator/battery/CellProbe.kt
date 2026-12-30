package app.homeserver.configurator.battery

import app.homeserver.configurator.root.RootExecutor
import kotlin.math.abs

/** @property restMv napięcie przeliczone na stan bez obciążenia. */
data class Cell(val mv: Int, val restMv: Int, val flowMa: Int)

/**
 * Napięcie i prąd wprost z układu pomiarowego MediaTeka.
 *
 * Android podaje na begonia napięcie sprzed kilku minut: 4015 mV, gdy ogniwo miało 4329 mV. Zasilacz `bms`
 * odczytuje jedno i drugie na żywo, w tej samej chwili. Wbrew nazwie `voltage_ocv` to napięcie na zaciskach,
 * a prąd ma tam plus podczas ładowania (sprawdzone na 14 raportach z telefonu).
 */
object CellProbe {
    private const val DIR = "/sys/class/power_supply/bms"
    private const val SAMPLES = 5

    /** Tylko odczyt. Kilka próbek, bo pobór telefonu skacze w ułamkach sekundy. */
    val SCRIPT = "if [ -e /proc/mtk_battery_cmd/current_cmd ] && [ -e $DIR/voltage_ocv ]; then i=0; while [ \$i -lt $SAMPLES ]; do " +
        "echo \"\$(cat $DIR/voltage_ocv) \$(cat $DIR/current_now)\"; i=\$((i+1)); sleep 0.1; done; fi"

    suspend fun read(root: RootExecutor): Cell? = if (root.isRoot()) parse(root.run(SCRIPT, 10).out) else null

    fun parse(lines: List<String>): Cell? {
        val pairs = lines.mapNotNull { line ->
            val (v, i) = line.trim().split(' ').mapNotNull(String::toLongOrNull).takeIf { it.size == 2 } ?: return@mapNotNull null
            val mv = (if (v > 100_000) v / 1000 else v).toInt()
            val ma = (i / 1000).toInt()
            if (mv in 2_500..4_600 && abs(ma) <= 6_000) mv to ma else null
        }
        // Pojedyncza próbka mogłaby trafić na skok poboru między odczytem napięcia i prądu.
        if (pairs.size < 3) return null
        return Cell(
            mv = median(pairs.map { it.first }),
            restMv = median(pairs.map { (mv, ma) -> mv - ma * BatteryReading.RESISTANCE_MOHM / 1000 }),
            flowMa = median(pairs.map { it.second }),
        )
    }

    private fun median(values: List<Int>) = values.sorted()[values.size / 2]
}
