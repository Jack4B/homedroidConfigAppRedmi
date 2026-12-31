package app.homeserver.configurator

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.homeserver.configurator.battery.BatteryGuardService
import app.homeserver.configurator.battery.Mode
import app.homeserver.configurator.ui.AppRoot
import app.homeserver.configurator.ui.AppTheme

class MainActivity : ComponentActivity() {
    private var askDryRun by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val transparent = android.graphics.Color.TRANSPARENT
        enableEdgeToEdge(SystemBarStyle.dark(transparent), SystemBarStyle.dark(transparent))
        if (savedInstanceState == null) handle(intent)
        // Strażnik mógł zostać ubity razem z procesem; otwarcie aplikacji go przywraca.
        if (Mode.of(container.settings.settings.value) != Mode.OFF) BatteryGuardService.sync(this)
        setContent {
            AppTheme {
                AppRoot(container)
                if (askDryRun) {
                    AlertDialog(
                        onDismissRequest = { askDryRun = false },
                        title = { Text("Włączyć tryb Dry-Run?") },
                        text = { Text("Aplikacja będzie tylko symulować działania. Battery Guard przestanie sterować ładowaniem.") },
                        confirmButton = {
                            TextButton(onClick = {
                                container.settings.update { it.copy(dryRun = true) }
                                askDryRun = false
                            }) { Text("Włącz") }
                        },
                        dismissButton = { TextButton(onClick = { askDryRun = false }) { Text("Anuluj") } },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    /**
     * `adb shell am start -n app.homeserver.configurator/.MainActivity --ez dry_run true`.
     * Aktywność jest publiczna, więc obca aplikacja może tylko wywołać pytanie, nie zmianę trybu.
     */
    private fun handle(intent: Intent?) {
        if (intent?.getBooleanExtra("dry_run", false) == true && !container.settings.settings.value.dryRun) askDryRun = true
    }
}
