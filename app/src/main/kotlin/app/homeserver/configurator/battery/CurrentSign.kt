package app.homeserver.configurator.battery

import app.homeserver.configurator.data.BatterySample
import kotlin.math.abs

/**
 * Jądra różnie oznaczają kierunek prądu, a status baterii bywa fałszywy w obie strony (na begonia
 * „ładuje” przy spadającym poziomie i „nie ładuje” przy płynącym prądzie). Rozstrzyga historia:
 * jaki znak miał prąd, gdy poziom faktycznie spadał albo rósł.
 */
object CurrentSign {
    private const val MAX_GAP_MS = 10 * 60_000L
    private const val MIN_VOTES = 8
    private const val AGREEMENT = 0.85
    /** Mniejszy prąd to szum pomiaru. */
    const val MIN_MA = 50

    /** @return znak prądu ładowania: 1 lub -1; 0, gdy historia jest za krótka lub sprzeczna. */
    fun charging(samples: List<BatterySample>): Int {
        val votes = samples.zipWithNext().mapNotNull { (a, b) ->
            val change = b.percent - a.percent
            if (change == 0 || b.currentMa == 0 || b.timestamp - a.timestamp > MAX_GAP_MS) null
            else if ((change > 0) == (b.currentMa > 0)) 1 else -1
        }
        if (votes.size < MIN_VOTES) return 0
        val plus = votes.count { it > 0 }
        return when {
            plus >= votes.size * AGREEMENT -> 1
            votes.size - plus >= votes.size * AGREEMENT -> -1
            else -> 0
        }
    }

    /** Status poprawiony o zmierzony kierunek prądu; bez poznanego znaku zostaje taki, jaki podał system. */
    fun correct(reading: BatteryReading, sign: Int): BatteryReading {
        if (sign == 0 || !reading.plugged || abs(reading.currentMa) < MIN_MA) return reading
        val inflow = (reading.currentMa > 0) == (sign > 0)
        return if (inflow) reading.copy(charging = !reading.full, discharging = false) else reading.copy(outflow = true)
    }
}
