package app.homeserver.configurator

import androidx.test.core.app.ApplicationProvider
import app.homeserver.configurator.battery.BatteryReading
import app.homeserver.configurator.battery.Cell
import app.homeserver.configurator.battery.ChargeDiagnosis
import app.homeserver.configurator.battery.ChargeInsight
import app.homeserver.configurator.battery.Gauge
import app.homeserver.configurator.battery.GuardPhase
import app.homeserver.configurator.battery.GuardState
import app.homeserver.configurator.battery.GuardStatus
import app.homeserver.configurator.battery.Mode
import app.homeserver.configurator.battery.NodeStep
import app.homeserver.configurator.battery.SysfsBackend
import app.homeserver.configurator.data.AppSettings
import app.homeserver.configurator.data.BatterySample
import app.homeserver.configurator.data.SettingsStore
import app.homeserver.configurator.root.RootExecutor
import app.homeserver.configurator.root.ShellResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val CMD = "/proc/mtk_battery_cmd/current_cmd"
private const val PATH = "/proc/mtk_battery_cmd/en_power_path"
private const val SUSPEND = "/sys/class/power_supply/battery/input_suspend"

@RunWith(RobolectricTestRunner::class)
@Config(application = TestApp::class, sdk = [34])
class ChargeDiagnosisTest {
    private fun samples(count: Int, level: (Int) -> Int, ma: (Int) -> Int, mv: (Int) -> Int? = { 4_250 }) =
        List(count) { i -> BatterySample(i * 60_000L, 99, 27f, 0, false, level(i), ma(i), mv(i), "pauza") }

    @Test fun `level held at the threshold is recognised as resting`() {
        val out = ChargeInsight.history(samples(700, { 85 }, { if (it % 2 == 0) 6 else -8 }), -1, 85)
        assertTrue(out.toString(), out.first().startsWith("✓ Bateria była trzymana na 85%"))
        assertTrue(out.toString(), out.none { it.startsWith("!") })
        assertTrue(out.toString(), out.any { "stał przez cały czas na 99%" in it })
    }

    @Test fun `constant charging behind a frozen number is exposed`() {
        val out = ChargeInsight.history(samples(700, { 85 }, { 210 }, { 4_200 + it / 5 }), -1, 85)
        assertTrue(out.toString(), out.first().startsWith("! Bateria była na 85%"))
        assertTrue(out.toString(), out.any { "Z prądu wychodzi zmiana o +61" in it })
        assertTrue(out.toString(), out.any { "Liczenie poziomu się zacięło" in it })
    }

    @Test fun `ordinary charging raises no alarm`() {
        val out = ChargeInsight.history(samples(240, { 40 + it / 6 }, { 400 }, { 3_850 + it }), -1, 85)
        assertEquals(out.toString(), 0, out.count { it.startsWith("!") })
    }

    @Test fun `samples from the previous version use Android current`() {
        val old = List(120) { BatterySample(it * 60_000L, 99, 27f, -300, false, 85) }
        assertEquals(300, ChargeInsight.flow(old[0], -1))
        assertEquals(595.0, ChargeInsight.chargeMah(old, -1), 1.0)
        val gap = listOf(old[0], old[1].copy(timestamp = 3_600_000))
        assertEquals("przerwy nie zgadujemy", 0.0, ChargeInsight.chargeMah(gap, -1), 0.0)
        assertTrue(ChargeInsight.history(old.take(10), -1, 85).single().startsWith("?"))
    }

    @Test fun `hourly summary has one line per hour`() {
        val lines = ChargeInsight.hourly(samples(150, { 85 }, { 3 }), -1)
        assertEquals(3, lines.size)
        assertTrue(lines[0], listOf("85→85%", "tel. 99%", "+3 mA", "4250 mV", "pauza").all { it in lines[0] })
        assertTrue(lines[2], "zapisów 30" in lines[2])
    }

    /** `current_cmd` zostawia telefon na ładowarce, `en_power_path` przełącza na baterię, `input_suspend` się zatrzaskuje. */
    private inner class Phone(val broken: String? = null) : RootExecutor {
        val nodes = linkedMapOf(SUSPEND to "0", CMD to "0 0", PATH to "1")
        private val latched = mutableSetOf<String>()
        private val write = Regex("""echo ['"]([^'"]*)['"] > (\S+)""")
        override suspend fun isRoot() = true
        override suspend fun run(command: String, timeoutSeconds: Long): ShellResult {
            val out = if (!command.startsWith("[ -e")) emptyList() else nodes.map { if ("=\$(cat" in command) "${it.key}=${it.value} " else it.key }
            if ("nohup" !in command) write.findAll(command).forEach { m ->
                val path = m.groupValues[2].trimEnd(';')
                if (path in nodes) nodes[path] = m.groupValues[1]
                if (path == broken && m.groupValues[1] == "1") latched += path
            }
            return ShellResult(true, out, emptyList())
        }
        fun gauge(): Gauge {
            val ma = when {
                nodes[PATH] == "0" -> -400
                nodes[SUSPEND] == "1" || nodes[CMD] == "0 1" || latched.isNotEmpty() -> 0
                else -> 900
            }
            return Gauge(BatteryReading(80, 27f, ma > 0, true, -ma, 4_250, inflowMa = ma), Cell(4_250, 4_240, ma))
        }
    }

    private val settings = SettingsStore(ApplicationProvider.getApplicationContext<TestApp>())
    private fun backend(p: Phone) = SysfsBackend(p, settings, { p.gauge().reading }, { _, _ -> })

    @Test fun `survey measures every switch and leaves charging on`() = runTest {
        val phone = Phone()
        val (base, steps) = backend(phone).survey(keepPauses = false, measure = phone::gauge)
        assertEquals(
            listOf("✓ input_suspend działa, bateria odpoczywa", "✓ current_cmd działa, bateria odpoczywa", "✓ en_power_path działa i przełącza telefon na baterię"),
            ChargeInsight.nodes(base, steps).sortedByDescending { "suspend" in it },
        )
        assertEquals(mapOf(SUSPEND to "0", CMD to "0 0", PATH to "1"), phone.nodes.toMap())
        assertTrue(settings.ledger.touchedNodes.isEmpty())
        assertEquals("diagnoza niczego nie wybiera", null, settings.settings.value.sysfsNode)
    }

    @Test fun `switch that does not resume is named`() = runTest {
        val phone = Phone(broken = SUSPEND)
        val (base, steps) = backend(phone).survey(false, phone::gauge)
        assertTrue(ChargeInsight.nodes(base, steps).any { it == "! input_suspend zatrzymuje, ale nie wznawia" })
    }

    @Test fun `pause set by another program is put back`() = runTest {
        val phone = Phone().apply { nodes[SUSPEND] = "1" }
        assertEquals(mapOf(SUSPEND to false, CMD to true, PATH to true), backend(phone).states())
        val (base, _) = backend(phone).survey(true, phone::gauge)
        assertEquals("pomiar odniesienia przy włączonym ładowaniu", 900, base.flowMa)
        assertEquals("1", phone.nodes[SUSPEND])
        assertTrue("to nie nasza pauza", settings.ledger.touchedNodes.isEmpty())
    }

    @Test fun `interrupted survey restores charging`() = runTest {
        val phone = Phone()
        var calls = 0
        val failed = runCatching { backend(phone).survey(false, { if (++calls == 2) error("przerwane") else phone.gauge() }) }
        assertTrue(failed.isFailure)
        assertEquals(mapOf(SUSPEND to "0", CMD to "0 0", PATH to "1"), phone.nodes.toMap())
    }

    @Test fun `idle battery gives no verdict about switches`() {
        val rest = Gauge(BatteryReading(99, 27f, false, true, 2, 4_350, inflowMa = 2), null)
        val step = NodeStep(app.homeserver.configurator.battery.ChargeNodes.byId(CMD)!!, rest, rest)
        assertTrue(ChargeInsight.nodes(rest, listOf(step)).single().startsWith("?"))
    }

    @Test fun `foreign changes are described`() = assertEquals(
        listOf("input_suspend: ładuj → STOP"),
        ChargeDiagnosis.changes(mapOf(SUSPEND to true, CMD to true), mapOf(SUSPEND to false, CMD to true, PATH to false)),
    )

    @Test fun `server is watched without the battery guard`() {
        val s = AppSettings(wizardDone = true)
        assertEquals(Mode.WATCH, Mode.of(s))
        assertEquals(Mode.GUARD, Mode.of(s.copy(guardEnabled = true)))
        assertEquals(Mode.OFF, Mode.of(s.copy(watchServer = false)))
        assertEquals(Mode.OFF, Mode.of(s.copy(dryRun = true)))
        assertEquals("przed kreatorem nic nie startuje", Mode.OFF, Mode.of(AppSettings()))
    }

    @Test fun `holding is not confused with charging`() {
        fun status(ma: Int, phase: GuardPhase = GuardPhase.PAUSED_FULL) =
            GuardStatus(true, GuardState(phase), BatteryReading(99, 27f, false, true, ma), paused = true)
        assertTrue(status(3).holding(85, 85))
        assertFalse(status(200).holding(85, 85))
        assertFalse("jeszcze nad progiem", status(3).holding(85, 92))
        assertFalse(status(3, GuardPhase.MANUAL_CHARGE).holding(85, 85))
    }
}
