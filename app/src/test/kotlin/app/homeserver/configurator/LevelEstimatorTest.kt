package app.homeserver.configurator

import app.homeserver.configurator.battery.BatteryReading
import app.homeserver.configurator.battery.CellProbe
import app.homeserver.configurator.battery.GuardReport
import app.homeserver.configurator.battery.LevelEstimator
import app.homeserver.configurator.battery.VoltageCheck
import app.homeserver.configurator.data.BatterySample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.random.Random

class LevelEstimatorTest {
    private var saved: Int? = null
    private var now = 1_000L
    private var estimator = LevelEstimator(null) { saved = it }

    private fun restart(remembered: Int?) {
        saved = remembered
        estimator = LevelEstimator(remembered) { saved = it }
    }

    /** @param rest napięcie zmierzone na żywo; `null`, gdy nie ma roota. */
    private fun r(percent: Int?, rest: Int?, flow: Int? = 0, android: Int = 4_250) =
        BatteryReading(percent, 25f, charging = (flow ?: 0) > 0, plugged = true, voltageMv = android, inflowMa = flow, cellMv = rest)

    private fun see(reading: BatteryReading, peak: Int = 4_471, stepMs: Long = 15_000): Int? {
        now += stepMs
        estimator.update(reading, peak, now)
        return estimator.shown.value
    }

    private fun first(percent: Int, rest: Int?, peak: Int = 4_471, flow: Int = 0): Int? {
        restart(null)
        return see(r(percent, rest, flow), peak)
    }

    /** Prąd w mA, napięcie na zaciskach: zasilacz `bms` z kolejnych raportów z telefonu, 28–30.12. */
    private val reports = listOf(
        4_327 to 280, 4_324 to 232, 4_128 to -778, 4_329 to 370, 4_169 to -869, 4_259 to 1, 4_267 to -6,
        4_168 to -869, 4_433 to 874, 4_326 to 372, 4_235 to -25, 4_255 to 0, 4_136 to -818, 4_326 to 211,
    )

    @Test fun `live measurement agrees across all reports from the phone`() {
        val levels = reports.map { (mv, ma) ->
            val cell = CellProbe.parse(List(5) { "$mv ${ma * 1000}" })!!
            VoltageCheck.percentAt(cell.restMv, 4_471)!!
        }
        // Napięcie z Androida w tych samych chwilach dawało od 56% do 97%.
        assertTrue("$levels", levels.all { it in 82..92 })
    }

    @Test fun `probe script reads five pairs and survives garbage`() {
        val dir = Files.createTempDirectory("bms").toFile()
        dir.resolve("voltage_ocv").writeText("4326\n")
        dir.resolve("current_now").writeText("211100\n")
        val script = CellProbe.SCRIPT.replace("/sys/class/power_supply/bms", dir.path).replace("/proc/mtk_battery_cmd/current_cmd", dir.path)
        fun run(command: String): List<String> {
            val process = ProcessBuilder("sh", "-c", command).start()
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue())
            return process.inputStream.bufferedReader().readLines()
        }
        val out = run(script)
        assertEquals(5, out.size)
        CellProbe.parse(out)!!.let { assertEquals(listOf(4_326, 4_297, 211), listOf(it.mv, it.restMv, it.flowMa)) }
        assertEquals("inny telefon", null, CellProbe.parse(run(CellProbe.SCRIPT)))
        assertEquals(null, CellProbe.parse(listOf("", "cat: brak pliku", "4326", "0 0", "9999999 1")))
        assertEquals("skok poboru w jednej próbce", 4_250, CellProbe.parse(listOf("4250 0", "4250 0", "4100 0", "4250 0", "4250 0"))!!.restMv)
        dir.deleteRecursively()
    }

    @Test fun `today's wrong level is replaced by the measurement at once`() {
        // Raport 30.12 21:56: pamiętane 78%, na ekranie 75%, ładowanie 214 mA, ogniwo 4296 mV.
        restart(78)
        assertEquals(78, estimator.shown.value)
        assertEquals(89, see(r(98, 4_296, 214)))
        assertEquals(89, saved)
    }

    @Test fun `charging moves the level up to a full battery`() {
        restart(78)
        var real = 88.0
        var before = see(r(98, 4_296, 214))!!
        var minutes = 0
        while (real < 100) {
            // Ten sam prąd co w raporcie; pobór szumi, a napięcie Androida stoi.
            val flow = 214 + Random(minutes).nextInt(-60, 61)
            repeat(4) {
                real += flow * 15.0 / 3600 / 4_000 * 100
                val rest = (3_400..4_400).first { VoltageCheck.percentAt(it, 4_471)!! >= real.toInt().coerceAtMost(100) }
                val shown = see(r(98, rest, flow))
                if (shown != null) {
                    assertTrue("$shown przy $real", abs(shown - real) <= 3)
                    assertTrue("$before → $shown", shown >= before && shown - before <= 1)
                    before = shown
                }
            }
            minutes++
        }
        assertTrue("liczba rusza się na ekranie: $before", before >= 95)
        assertEquals("pełna: procentom telefonu znów można wierzyć", null, estimator.shown.value)
    }

    @Test fun `stale android voltage cannot move the level`() {
        see(r(99, 4_235))
        assertEquals(83, estimator.shown.value)
        // 1.4.2 pokazywała tu na przemian 75, 85, 90 i 99.
        val seen = mutableSetOf<Int?>()
        repeat(100) {
            seen += see(r(99, 4_235, 600, android = 4_015), stepMs = 3_000)
            seen += see(r(99, 4_235, -600, android = 4_470), stepMs = 3_000)
        }
        assertEquals(setOf<Int?>(83), seen)
        restart(83)
        repeat(1_000) { assertEquals("bez roota, pod obciążeniem", 83, see(r(99, null, if (it % 2 == 0) -300 else 300, android = 4_015))) }
    }

    @Test fun `resting battery stays put for a day despite noise`() {
        see(r(99, 4_235))
        val random = Random(1)
        val seen = (0 until 24 * 240).map { see(r(99, 4_235 + random.nextInt(-15, 16), random.nextInt(-8, 9))) }.toSet()
        assertTrue("$seen", seen.all { it in 82..84 } && seen.size <= 2)
    }

    @Test fun `estimate follows a deep discharge and a fast charge`() {
        see(r(99, 4_235))
        var real = 83.0
        fun run(flow: Int, done: () -> Boolean) {
            var before = estimator.shown.value!!
            while (!done()) {
                real += flow * 15.0 / 3600 / 3_600 * 100 // ogniwo zużyte bardziej, niż zakłada aplikacja
                val rest = (3_400..4_400).first { VoltageCheck.percentAt(it, 4_471)!! >= real.toInt() }
                val shown = see(r(99, rest, flow))!!
                assertTrue("$shown przy $real", abs(shown - real) <= 7)
                assertTrue("krok $before → $shown", abs(shown - before) <= 1)
                before = shown
            }
        }
        run(-250) { real <= 22 }
        run(1_000) { real >= 85 }
    }

    @Test fun `without root only a long rest counts`() {
        restart(null)
        repeat(59) { assertEquals(null, see(r(99, null, 0, android = 4_235))) }
        repeat(3) { see(r(99, null, 0, android = 4_235)) }
        assertEquals(83, estimator.shown.value)
    }

    @Test fun `estimate appears only when the percentage clearly lies`() {
        assertEquals(22, first(99, 3_750))
        assertEquals(0, first(99, 3_300))
        assertEquals("pełna", null, first(99, 4_390))
        assertEquals("drobna różnica to nie awaria", null, first(60, 3_900))
        assertEquals(40, first(70, 3_830))
        assertEquals("licznik zaniżony zostaje", null, first(30, 4_200))
        assertEquals("zwykłe ogniwo", null, first(99, 4_000, peak = 4_200))
        assertEquals("duży prąd odchyla napięcie", null, first(97, 4_230, flow = -900))
        see(r(99, 4_235))
        assertEquals("wskaźnik się odwiesił", null, see(r(84, 4_235)))
        val levels = (3_300..4_500).map { VoltageCheck.percentAt(it, 4_471)!! }
        assertEquals("rośnie z napięciem", levels.sorted(), levels)
    }

    @Test fun `text says when the level is estimated`() {
        assertEquals("ok. 88%", LevelEstimator.text(r(99, null), 88))
        assertEquals("60%", LevelEstimator.text(r(60, null), null))
        assertEquals("–%", LevelEstimator.text(null, null))
    }

    @Test fun `report averages the current`() {
        val out = GuardReport.averages((0 until 20).map { BatterySample(it * 60_000L, 98, 28f, if (it % 2 == 0) -200 else -240, true, 88 + it / 10) })
        assertEquals(listOf(-220 to 88, -220 to 89), out.map { it.currentMa to it.level })
    }
}
