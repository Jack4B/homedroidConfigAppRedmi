package app.homeserver.configurator

import androidx.test.core.app.ApplicationProvider
import app.homeserver.configurator.battery.BatteryReading
import app.homeserver.configurator.battery.BackendMode
import app.homeserver.configurator.battery.ChargeController
import app.homeserver.configurator.battery.ChargeVerdict
import app.homeserver.configurator.battery.CurrentSign
import app.homeserver.configurator.battery.SysfsBackend
import app.homeserver.configurator.data.SettingsStore
import app.homeserver.configurator.root.RootExecutor
import app.homeserver.configurator.root.ShellResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
class SysfsBackendTest {
    private val settings = SettingsStore(ApplicationProvider.getApplicationContext<TestApp>())

    /** Zachowuje się jak zgłoszony telefon: `current_cmd` odcina prąd, a „włącz” go nie przywraca. */
    private inner class Kernel(val latching: Boolean, val chargeMa: Int = 1500, val full: Boolean = false, val percent: Int = 60) : RootExecutor {
        val nodes = mutableMapOf(CMD to "0 0", SUSPEND to "0")
        var latched = false
        var plugged = true
        private val write = Regex("""echo ['"]([^'"]*)['"] > (\S+)""")
        override suspend fun isRoot() = true
        override suspend fun run(command: String, timeoutSeconds: Long): ShellResult {
            if (command.startsWith("[ -e")) return ShellResult(true, nodes.keys.toList(), emptyList())
            if ("nohup" in command) return ShellResult(true, emptyList(), emptyList())
            write.findAll(command).forEach { m ->
                val path = m.groupValues[2].trimEnd(';')
                nodes[path] = m.groupValues[1]
                if (latching && path == CMD && m.groupValues[1] == "0 1") latched = true
            }
            val cat = Regex("""echo "([^=]+)=\$\(cat""").findAll(command).map { it.groupValues[1] }
            return ShellResult(true, cat.map { "$it=${nodes[it]} " }.toList(), emptyList())
        }
        fun read(): BatteryReading {
            val flows = plugged && !latched && nodes[CMD] == "0 0" && nodes[SUSPEND] == "0"
            // Zatrzaśnięty sterownik dalej twierdzi, że ładuje.
            val supplied = plugged && nodes[SUSPEND] == "0"
            return BatteryReading(
                if (full) 100 else percent, 25f, charging = !full && (flows || (latched && supplied)), plugged = plugged,
                currentMa = if (flows || (full && supplied)) chargeMa else -120, discharging = !supplied, full = full && supplied,
            )
        }
    }

    private fun backend(k: Kernel) = SysfsBackend(k, settings, k::read, { _, _ -> })

    @Test fun `node that stops but cannot resume is rejected and the next one stays chosen`() = runTest {
        val kernel = Kernel(latching = true)
        val tests = backend(kernel).probe(leavePaused = false, all = true, cycles = 2)
        assertEquals(listOf(SUSPEND to true, CMD to false), tests.map { it.node.path to it.works })
        assertTrue(tests[1].detail, "nie wznowił" in tests[1].detail)
        assertEquals(SUSPEND, settings.settings.value.sysfsNode)
        assertEquals(setOf(CMD), settings.settings.value.badNodes)
        assertEquals("wszystko wróciło na „ładuj”", mapOf(CMD to "0 0", SUSPEND to "0"), kernel.nodes.toMap())
    }

    @Test fun `healthy node is confirmed and left as requested`() = runTest {
        val kernel = Kernel(latching = false)
        assertTrue(backend(kernel).probe(leavePaused = false).single().works)
        assertEquals(1500, kernel.read().currentMa)
        assertEquals(SUSPEND, settings.settings.value.sysfsNode)
        assertTrue(backend(kernel).probe(leavePaused = true).single().works)
        assertEquals("1", kernel.nodes[SUSPEND])
    }

    @Test fun `full battery still proves the node that cuts the supply`() = runTest {
        val tests = backend(Kernel(latching = false, chargeMa = 10, full = true)).probe(leavePaused = false, all = true)
        assertEquals(listOf(true, false), tests.map { it.works })
        assertTrue(tests[1].detail, "nie widać skutku" in tests[1].detail)
        assertTrue("brak dowodu to nie awaria", settings.settings.value.badNodes.isEmpty())
    }

    @Test fun `node is not blamed for a full battery that takes no current`() = runTest {
        val kernel = Kernel(latching = true, percent = 100)
        val tests = backend(kernel).probe(leavePaused = false, all = true)
        assertEquals(listOf(true, false), tests.map { it.works })
        assertTrue(tests[1].detail, "przy tak pełnej" in tests[1].detail)
        assertTrue(settings.settings.value.badNodes.isEmpty())
        assertEquals(SUSPEND, settings.settings.value.sysfsNode)
    }

    /** Begonia: `current_cmd` zostawia telefon na ładowarce, `en_power_path` przełącza go na baterię. */
    private inner class Begonia(var percent: Int = 100) : RootExecutor {
        val nodes = mutableMapOf(CMD to "0 0", PATH to "1")
        var plugged = true
        var mv = 4_350
        private val write = Regex("""echo ['"]([^'"]*)['"] > (\S+)""")
        val deadMan = mutableListOf<String>()
        override suspend fun isRoot() = true
        override suspend fun run(command: String, timeoutSeconds: Long): ShellResult {
            if (command.startsWith("[ -e")) return ShellResult(true, nodes.keys.toList(), emptyList())
            if ("nohup" in command) deadMan += command
            else write.findAll(command).forEach { nodes[it.groupValues[2].trimEnd(';')] = it.groupValues[1] }
            return ShellResult(true, emptyList(), emptyList())
        }
        fun read(): BatteryReading {
            val ma = if (!plugged || nodes[PATH] == "0") 200 else if (nodes[CMD] != "0 0") 2 else -900
            return CurrentSign.correct(BatteryReading(percent, 28f, charging = true, plugged = plugged, currentMa = ma, voltageMv = mv), -1)
        }
    }

    @Test fun `resting battery is brought down to the threshold and then rests again`() = runTest {
        val phone = Begonia()
        settings.update { it.copy(sysfsNode = CMD) }
        val sysfs = SysfsBackend(phone, settings, phone::read, { _, _ -> })
        sysfs.setCharging(false)
        repeat(SysfsBackend.REST_TICKS - 1) { sysfs.descend(phone.read(), 85, true) }
        assertEquals("minutę czekamy na samoczynny spadek", "1", phone.nodes[PATH])
        sysfs.descend(phone.read(), 85, true)
        assertEquals("0", phone.nodes[PATH])
        assertTrue("skrypt awaryjny zna oba węzły", PATH in phone.deadMan.last() && CMD in phone.deadMan.last())
        phone.percent = 86
        sysfs.descend(phone.read(), 85, true)
        assertEquals("0", phone.nodes[PATH])
        phone.percent = 85
        sysfs.descend(phone.read(), 85, true)
        assertEquals("1", phone.nodes[PATH])
        assertEquals("pauza trwa", "0 1", phone.nodes[CMD])
        repeat(8) { sysfs.descend(phone.read(), 85, true) }
        assertEquals("na progu już nie schodzi", "1", phone.nodes[PATH])
    }

    private suspend fun drainingAt100(phone: Begonia, clock: () -> Long): SysfsBackend {
        settings.update { it.copy(sysfsNode = CMD, peakMv = 4_470) }
        val sysfs = SysfsBackend(phone, settings, phone::read, { _, _ -> }, clock)
        sysfs.setCharging(false)
        repeat(SysfsBackend.REST_TICKS) { sysfs.descend(phone.read(), 85, true) }
        assertEquals("0", phone.nodes[PATH])
        return sysfs
    }

    @Test fun `frozen percentage cannot drain the phone overnight`() = runTest {
        val phone = Begonia()
        var time = 0L
        val sysfs = drainingAt100(phone) { time }
        var ticks = 0
        while (phone.nodes[PATH] == "0") {
            time += 15_000
            sysfs.descend(phone.read(), 85, true)
            assertTrue("procenty stoją na 100, a schodzenie trwa", ++ticks < 800)
        }
        // 15 punktów po 40 mAh przy 200 mA to 3 godziny.
        assertTrue("$ticks", ticks in 719..721)
        repeat(20) { sysfs.descend(phone.read(), 85, true) }
        assertEquals("nie zaczyna od nowa", "1", phone.nodes[PATH])
    }

    @Test fun `voltage ends the descent before the charge budget`() = runTest {
        val phone = Begonia()
        var time = 0L
        val sysfs = drainingAt100(phone) { time }
        phone.mv = 4_150
        time += 15_000
        sysfs.descend(phone.read(), 85, true)
        assertEquals("1", phone.nodes[PATH])
        // Już niska bateria w ogóle nie zaczyna schodzić.
        val low = Begonia().apply { mv = 4_210 }
        val other = SysfsBackend(low, settings, low::read, { _, _ -> })
        other.setCharging(false)
        repeat(20) { other.descend(low.read(), 85, true) }
        assertEquals("1", low.nodes[PATH])
    }

    @Test fun `switch that fails with this charger is replaced at once`() = runTest {
        val kernel = Kernel(latching = false)
        settings.update { it.copy(sysfsNode = "/proc/mtk_battery_cmd/en_power_path") }
        val sysfs = backend(kernel)
        val controller = ChargeController(listOf(sysfs), settings, { before -> ChargeVerdict.stopped(before, kernel.read()) }, { _, _ -> })
        assertTrue(controller.pause(BackendMode.AUTO, kernel.read()))
        assertEquals(SUSPEND, settings.settings.value.sysfsNode)
        assertEquals("1", kernel.nodes[SUSPEND])
    }

    @Test fun `resuming during the descent restores both nodes`() = runTest {
        val phone = Begonia()
        settings.update { it.copy(sysfsNode = CMD) }
        val sysfs = SysfsBackend(phone, settings, phone::read, { _, _ -> })
        sysfs.setCharging(false)
        repeat(SysfsBackend.REST_TICKS) { sysfs.descend(phone.read(), 85, true) }
        assertEquals("0", phone.nodes[PATH])
        assertTrue(sysfs.setCharging(true))
        assertEquals(mapOf(CMD to "0 0", PATH to "1"), phone.nodes.toMap())
        assertTrue(settings.ledger.touchedNodes.isEmpty())
    }

    @Test fun `switch that lets the battery rest wins`() = runTest {
        val phone = Begonia(percent = 88)
        val tests = SysfsBackend(phone, settings, phone::read, { _, _ -> }).probe(leavePaused = false, all = true, cycles = 2)
        assertEquals(listOf(CMD to true, PATH to false), tests.map { it.node.path to it.rests })
        assertTrue(tests.all { it.works })
        assertEquals(CMD, settings.settings.value.sysfsNode)
    }

    @Test fun `pause survives a power cut that resets the node`() = runTest {
        val kernel = Kernel(latching = false)
        val sysfs = backend(kernel)
        sysfs.probe(leavePaused = true)
        sysfs.heartbeat()
        kernel.nodes[SUSPEND] = "0" // przełożony kabel
        sysfs.heartbeat()
        assertEquals("1", kernel.nodes[SUSPEND])
        assertTrue(sysfs.setCharging(true))
        sysfs.heartbeat()
        assertEquals("po wznowieniu niczego nie odcina", "0", kernel.nodes[SUSPEND])
    }

    @Test fun `forcing distrusts the node only when the charger is connected`() = runTest {
        val kernel = Kernel(latching = false)
        settings.update { it.copy(sysfsNode = CMD) }
        kernel.plugged = false
        backend(kernel).forceCharging()
        assertEquals(CMD, settings.settings.value.sysfsNode)
        kernel.plugged = true
        kernel.nodes[SUSPEND] = "1" // odciął inny program
        backend(kernel).forceCharging()
        assertEquals("0", kernel.nodes[SUSPEND])
        assertNull(settings.settings.value.sysfsNode)
        assertEquals(setOf(CMD), settings.settings.value.badNodes)
        assertFalse(settings.ledger.touchedNodes.isNotEmpty())
    }

    @Test fun `node confirmed by the old test is forgotten`() {
        val context = ApplicationProvider.getApplicationContext<TestApp>()
        context.getSharedPreferences("settings", 0).edit().putString("settings", """{"guardEnabled":true,"sysfsNode":"$CMD"}""").commit()
        val loaded = SettingsStore(context).settings.value
        assertNull(loaded.sysfsNode)
        assertTrue(loaded.guardEnabled)
    }
}
