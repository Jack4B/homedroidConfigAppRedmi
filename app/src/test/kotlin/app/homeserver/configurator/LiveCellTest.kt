package app.homeserver.configurator

import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import androidx.test.core.app.ApplicationProvider
import app.homeserver.configurator.battery.CellProbe
import app.homeserver.configurator.root.RootExecutor
import app.homeserver.configurator.root.ShellResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Cała droga od układu pomiarowego do liczby na ekranie, na danych z raportu 28.12 19:18. */
@RunWith(RobolectricTestRunner::class)
@Config(application = TestApp::class, sdk = [34])
class LiveCellTest {
    private object Phone : RootExecutor {
        override suspend fun isRoot() = true
        override suspend fun run(command: String, timeoutSeconds: Long) =
            if (command == CellProbe.SCRIPT) ShellResult(true, List(5) { "4329 370400" }, emptyList()) else ShellResult(true, emptyList(), emptyList())
    }

    @Test fun `screen and guard use the live voltage instead of the stale one`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        @Suppress("DEPRECATION")
        context.sendStickyBroadcast(
            Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(BatteryManager.EXTRA_LEVEL, 100).putExtra(BatteryManager.EXTRA_SCALE, 100)
                .putExtra(BatteryManager.EXTRA_VOLTAGE, 4_015).putExtra(BatteryManager.EXTRA_PLUGGED, 1),
        )
        val app = AppContainer(context, MemorySecrets(), Phone)
        app.settings.update { it.copy(peakMv = 4_471) }
        assertEquals("przed pomiarem", 4_015, app.readBattery().restMv)
        assertEquals("nieaktualne napięcie niczego nie ustala", null, app.level.shown.value)
        app.probeCell()
        app.readBattery().let { assertEquals(4_329 to 4_278, it.voltageMv to it.restMv) }
        assertEquals(87, app.level.shown.value)
        assertEquals("przetrwa restart", 87, app.settings.settings.value.realLevel)
        app.db.close()
    }
}
