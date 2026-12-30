package app.homeserver.configurator

import app.homeserver.configurator.battery.BatteryReading
import app.homeserver.configurator.battery.LevelEstimator
import app.homeserver.configurator.battery.VoltageCheck
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class LevelEstimatorTest {
    private var saved: Int? = null
    private var now = 1_000L
    private var estimator = LevelEstimator(null) { saved = it }

    private fun r(percent: Int?, mv: Int, flow: Int? = 0) =
        BatteryReading(percent, 25f, charging = (flow ?: 0) > 0, plugged = true, voltageMv = mv, inflowMa = flow)

    private fun see(reading: BatteryReading, peak: Int = 4_471, stepMs: Long = 3_000): Int? {
        now += stepMs
        estimator.update(reading, peak, now)
        return estimator.shown.value
    }

    private fun first(percent: Int, mv: Int, peak: Int = 4_471, flow: Int = 0): Int? {
        estimator = LevelEstimator(null) { saved = it }
        return see(r(percent, mv, flow), peak)
    }

    @Test fun `level does not jump when stale voltage meets a fresh current`() {
        assertEquals(85, see(r(99, 4_233)))
        // Zgłoszenie z 1.4.2: na przemian 75, 85, 90 i 99, bo prąd był świeży, a napięcie sprzed chwili.
        val seen = mutableSetOf<Int?>()
        repeat(100) {
            seen += see(r(99, 4_233, 600))
            seen += see(r(99, 4_440, 900))
            seen += see(r(99, 4_460, 0))
            seen += see(r(99, 4_110, 0))
            seen += see(r(99, 4_233, -280))
        }
        assertEquals("10 minut, tylko tyle, ile naprawdę dopłynęło", setOf<Int?>(85), seen)
    }

    @Test fun `resting battery stays put for a day despite noise`() {
        see(r(99, 4_233))
        val random = Random(1)
        val seen = (0 until 24 * 240).map { see(r(99, 4_225 + random.nextInt(-15, 16), random.nextInt(-8, 9)), stepMs = 15_000) }.toSet()
        assertEquals(setOf<Int?>(85), seen)
    }

    @Test fun `charging after the voltage has settled high does not fake a full battery`() {
        see(r(99, 4_233))
        // Codzienna próba: minuta ładowania, potem napięcie jeszcze 10 minut wygląda na pełne.
        repeat(20) { see(r(99, 4_470, 1_000)) }
        repeat(200) { assertEquals(85, see(r(99, 4_460, 0))) }
    }

    @Test fun `estimate follows a real discharge and a real charge`() {
        see(r(99, 4_233))
        var real = 83.0
        fun mv(level: Double, flow: Int) = (3_400..4_400).first { VoltageCheck.percentAt(it, 4_471)!! >= level.toInt() } + flow * 140 / 1000
        fun run(flow: Int, until: Double) {
            var before = estimator.shown.value!!
            while (if (flow < 0) real > until else real < until) {
                real += flow * 15.0 / 3600 / 3_600 * 100 // ogniwo zużyte bardziej, niż zakłada aplikacja
                val shown = see(r(99, mv(real, flow), flow), stepMs = 15_000)!!
                assertTrue("$shown przy $real", kotlin.math.abs(shown - real) <= 12)
                assertTrue("krok $before → $shown", kotlin.math.abs(shown - before) <= 5)
                before = shown
            }
        }
        run(-250, 22.0)
        run(1_000, 80.0)
    }

    @Test fun `estimate survives a restart`() {
        see(r(99, 4_233))
        assertEquals(83, saved)
        estimator = LevelEstimator(saved) { saved = it }
        assertEquals(85, estimator.shown.value)
        assertEquals("ładowanie tuż po starcie niczego nie zmienia", 85, see(r(99, 4_470, 900)))
    }

    @Test fun `phone percentage returns once it is believable`() {
        see(r(99, 4_233))
        assertEquals(null, see(r(84, 4_233)))
        assertEquals(null, saved)
        see(r(99, 4_233))
        // Naprawdę pełna: 17% z 4000 mAh dopływa przy 1 A w 41 minut.
        repeat(240) { see(r(100, 4_470, 1_000), stepMs = 15_000) }
        assertEquals(null, estimator.shown.value)
    }

    @Test fun `estimate appears only when the percentage clearly lies`() {
        assertEquals(20, first(99, 3_750))
        assertEquals(0, first(99, 3_300))
        assertEquals("pełna", null, first(99, 4_390))
        assertEquals("drobna różnica to nie awaria", null, first(60, 3_900))
        assertEquals(40, first(70, 3_830))
        assertEquals("licznik zaniżony zostaje", null, first(30, 4_200))
        assertEquals("zwykłe ogniwo", null, first(99, 4_000, peak = 4_200))
        assertEquals("bez pomiaru", null, first(99, 0))
        assertEquals("świeży prąd i stare napięcie to nie dowód", null, first(97, 4_370, flow = 1_000))
        val levels = (3_300..4_500).map { VoltageCheck.percentAt(it, 4_471)!! }
        assertEquals("rośnie z napięciem", levels.sorted(), levels)
    }

    @Test fun `text says when the level is estimated`() {
        assertEquals("ok. 85%", LevelEstimator.text(r(99, 4_233), 85))
        assertEquals("60%", LevelEstimator.text(r(60, 3_950), null))
        assertEquals("–%", LevelEstimator.text(null, null))
    }
}
