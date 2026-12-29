package app.homeserver.configurator

import android.content.Intent
import android.os.BatteryManager
import androidx.test.core.app.ApplicationProvider
import app.homeserver.configurator.battery.BackendMode
import app.homeserver.configurator.battery.ManualOverride
import app.homeserver.configurator.root.RootExecutor
import app.homeserver.configurator.root.ShellResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

private const val SUSPEND = "/sys/class/power_supply/battery/input_suspend"

@RunWith(RobolectricTestRunner::class)
@Config(application = TestApp::class, sdk = [34])
class AutoTuneTest {
    private val context = ApplicationProvider.getApplicationContext<TestApp>()

    /** Telefon z raportu: Lineage odciął zasilanie, `current_cmd` się zacina. */
    private inner class Phone(var stuckUntilReboot: Boolean = false) : RootExecutor {
        val nodes = mutableMapOf(SUSPEND to "1", "/proc/mtk_battery_cmd/current_cmd" to "0 0")
        var lineage = "1"
        var level = 70
        /** Ładowarka, przy której wyłączenie chwilowo nic nie daje. */
        var ignoring = false
        val commands = mutableListOf<String>()
        private val write = Regex("""echo ['"]([^'"]*)['"] > (\S+)""")

        fun publish() {
            val supplied = (nodes[SUSPEND] == "0" || ignoring) && !stuckUntilReboot
            shadowOf(context.getSystemService(BatteryManager::class.java))
                .setIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW, if (supplied) 1_500_000 else -230_000)
            @Suppress("DEPRECATION")
            context.sendStickyBroadcast(
                Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(BatteryManager.EXTRA_LEVEL, level).putExtra(BatteryManager.EXTRA_SCALE, 100)
                    .putExtra(BatteryManager.EXTRA_TEMPERATURE, 280).putExtra(BatteryManager.EXTRA_PLUGGED, 1)
                    .putExtra(BatteryManager.EXTRA_STATUS, if (supplied) BatteryManager.BATTERY_STATUS_CHARGING else BatteryManager.BATTERY_STATUS_DISCHARGING),
            )
        }

        override suspend fun isRoot() = true
        override suspend fun run(command: String, timeoutSeconds: Long): ShellResult {
            commands += command
            val out = when {
                command.startsWith("[ -d /data/adb/modules/acc ]") -> listOf("acc_folder=1", "acc_disabled=1", "Row: 2 name=charging_control_enabled, value=$lineage")
                command.startsWith("content insert") -> emptyList<String>().also { lineage = "0" }
                command.startsWith("[ -e /sys") -> nodes.keys.toList()
                else -> emptyList()
            }
            if ("nohup" !in command) write.findAll(command).forEach { nodes[it.groupValues[2].trimEnd(';')] = it.groupValues[1] }
            publish()
            return ShellResult(true, out, emptyList())
        }
    }

    @Test fun `one tap removes the conflict, proves a node and enables the guard`() = runTest {
        val phone = Phone().apply { publish() }
        val app = AppContainer(context, MemorySecrets(), phone)
        app.settings.update { it.copy(manualOverride = ManualOverride.CHARGE) }
        val result = app.autoTune.run()
        assertTrue(result.message, result.ok)
        val s = app.settings.settings.value
        assertEquals(SUSPEND, s.sysfsNode)
        assertTrue(s.guardEnabled && s.manualOverride == ManualOverride.AUTO)
        assertEquals("0", phone.lineage)
        assertEquals("telefon zostaje z włączonym ładowaniem", "0", phone.nodes[SUSPEND])
        assertTrue(app.rivals.value.isEmpty() && !app.autoTune.needsReboot.value)
        assertEquals(result.message, s.lastTune)
        assertTrue("70% to już wiarygodny test", s.levelTestedAt > 0 && s.watchServer)
    }

    @Test fun `failed pause before the test does not delay the guard`() = runTest {
        val phone = Phone().apply { level = 100; publish() }
        val app = AppContainer(context, MemorySecrets(), phone)
        // Raport 29.12 19:21: pauza zawiodła tuż przed testem i strażnik czekał potem 10 minut.
        phone.ignoring = true
        phone.publish()
        assertFalse(app.chargeController.pause(BackendMode.SYSFS, app.batteryReader.read()))
        phone.ignoring = false
        phone.publish()
        assertTrue(app.autoTune.run().ok)
        assertTrue("1500 mA dowodzi, że bateria nie jest pełna", app.settings.settings.value.levelTestedAt > 0)
        assertTrue(app.chargeController.pause(BackendMode.SYSFS, app.batteryReader.read()))
        assertEquals("1", phone.nodes[SUSPEND])
    }

    @Test fun `level test repeats the check and leaves charging on`() = runTest {
        val phone = Phone().apply { nodes[SUSPEND] = "0"; publish() }
        val app = AppContainer(context, MemorySecrets(), phone)
        app.settings.update { it.copy(guardEnabled = true) }
        app.autoTune.levelTest()
        val s = app.settings.settings.value
        assertTrue(s.lastTune.orEmpty(), s.levelTestedAt > 0 && s.levelTriedAt > 0 && s.sysfsNode == SUSPEND)
        assertEquals("0", phone.nodes[SUSPEND])
    }

    @Test fun `stuck charger asks for a restart and never tests blindly`() = runTest {
        val phone = Phone(stuckUntilReboot = true).apply { publish() }
        val app = AppContainer(context, MemorySecrets(), phone)
        val result = app.autoTune.run()
        assertFalse(result.ok)
        assertTrue(app.autoTune.needsReboot.value)
        assertTrue(result.message, "pracuje na baterii" in result.message)
        assertFalse("nic nie odcięto", phone.commands.any { "echo '1' > $SUSPEND" in it })
        app.autoTune.rebootAndFinish()
        assertTrue(app.settings.settings.value.tuneAfterBoot)
        assertTrue(phone.commands.last().contains("reboot"))
    }
}
