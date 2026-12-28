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
    private inner class Kernel(val latching: Boolean, val chargeMa: Int = 1500) : RootExecutor {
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
            return ShellResult(true, emptyList(), emptyList())
        }
        fun read(): BatteryReading {
            val flows = plugged && !latched && nodes[CMD] == "0 0" && nodes[SUSPEND] == "0"
            // Zatrzaśnięty sterownik dalej twierdzi, że ładuje.
            return BatteryReading(60, 25f, charging = flows || (latched && nodes[SUSPEND] == "0"), plugged = plugged, currentMa = if (flows) chargeMa else -120)
        }
    }

    private fun backend(k: Kernel) = SysfsBackend(k, settings, k::read, { _, _ -> })

    @Test fun `node that stops but cannot resume is rejected`() = runTest {
        val kernel = Kernel(latching = true)
        val first = backend(kernel).probe(leavePaused = false).first()
        assertFalse(first.detail, first.works)
        assertTrue(first.detail, "nie wznowił" in first.detail)
        assertEquals(setOf(CMD), settings.settings.value.badNodes)
        assertEquals("wszystko wróciło na „ładuj”", mapOf(CMD to "0 0", SUSPEND to "0"), kernel.nodes.toMap())
    }

    @Test fun `healthy node is confirmed and left as requested`() = runTest {
        val kernel = Kernel(latching = false)
        assertTrue(backend(kernel).probe(leavePaused = false).single().works)
        assertEquals(1500, kernel.read().currentMa)
        assertEquals(CMD, settings.settings.value.sysfsNode)
        assertTrue(backend(kernel).probe(leavePaused = true).single().works)
        assertEquals("0 1", kernel.nodes[CMD])
    }

    @Test fun `tiny current proves nothing`() = runTest {
        val tests = backend(Kernel(latching = false, chargeMa = 26)).probe(leavePaused = false)
        assertTrue(tests.none { it.works })
        assertNull(settings.settings.value.sysfsNode)
        assertTrue(settings.settings.value.badNodes.isEmpty())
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
