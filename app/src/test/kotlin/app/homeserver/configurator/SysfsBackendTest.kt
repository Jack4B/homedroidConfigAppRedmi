package app.homeserver.configurator

import androidx.test.core.app.ApplicationProvider
import app.homeserver.configurator.battery.BatteryReading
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
