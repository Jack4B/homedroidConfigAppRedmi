package app.homeserver.configurator.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.imePadding
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.homeserver.configurator.AppContainer
import app.homeserver.configurator.BuildConfig
import app.homeserver.configurator.battery.BatteryGuardService
import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.data.BackupCrypto
import app.homeserver.configurator.data.BackupPayload
import app.homeserver.configurator.ui.ActionStatus
import app.homeserver.configurator.ui.BaseViewModel
import app.homeserver.configurator.ui.Note
import app.homeserver.configurator.ui.Page
import app.homeserver.configurator.ui.SecretField
import app.homeserver.configurator.ui.Section
import app.homeserver.configurator.ui.SwitchRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val UPDATE = "update"
private const val BACKUP = "backup"
private const val INFRARED = "infrared"

class SettingsViewModel(app: AppContainer) : BaseViewModel(app) {
    val hasInfrared = app.infrared.available

    fun setDryRun(on: Boolean) = app.settings.update { it.copy(dryRun = on) }

    fun testInfrared() = action("Wysyłam sygnał IR…", INFRARED) {
        if (dryRun) ActionResult(true, "[DRY-RUN] Wysłano by ramkę testową IR") else app.infrared.test()
    }

    fun setAutoUpdate(on: Boolean) = app.settings.update { it.copy(autoUpdate = on) }

    fun updateApp() = action("Sprawdzam wydania…", UPDATE) { progress -> app.updater.update(manual = true, progress = progress) }

    fun export(uri: Uri, password: String) = action("Szyfruję kopię…", BACKUP) {
        val text = withContext(Dispatchers.Default) {
            BackupCrypto.encrypt(BackupPayload(settings.value, app.secrets.all()), password.toCharArray())
        }
        app.files.write(uri, text.toByteArray())
        ActionResult(true, "Zaszyfrowana kopia zapisana. Bez hasła nie da się jej odczytać.")
    }

    fun import(context: android.content.Context, uri: Uri, password: String) = action("Odczytuję kopię…", BACKUP) {
        val text = app.files.read(uri)
        val payload = withContext(Dispatchers.Default) { BackupCrypto.decrypt(text, password.toCharArray()) }
        // Węzeł jądra i nazwa pakietu opisują konkretny telefon; po przeniesieniu trzeba je ustalić od nowa.
        app.settings.update { old ->
            payload.settings.copy(
                sysfsNode = old.sysfsNode, badNodes = old.badNodes, nodeTest = old.nodeTest, tuneAfterBoot = false, lastTune = old.lastTune, lastDiagnosis = old.lastDiagnosis, lastRescueAt = old.lastRescueAt,
                homedroidPackage = old.homedroidPackage, haVersion = old.haVersion, guard = payload.settings.guard.normalized(),
            )
        }
        app.secrets.all().keys.forEach { app.secrets.put(it, null) }
        payload.secrets.forEach { (k, v) -> app.secrets.put(k, v) }
        BatteryGuardService.sync(context)
        ActionResult(true, "Ustawienia i konta przywrócone")
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(vm: SettingsViewModel, back: () -> Unit) {
    val context = LocalContext.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    var password by remember { mutableStateOf("") }
    val idle = busy == null
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        uri?.let { vm.export(it, password); password = "" }
    }
    val load = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.import(context, it, password); password = "" }
    }

    Column(Modifier.imePadding()) {
        Page("Ustawienia", { TextButton(onClick = back) { Text("Wróć") } }) {
            item {
                Section("Aktualizacje aplikacji") {
                    Note("Zainstalowana wersja: ${BuildConfig.VERSION_NAME}")
                    SwitchRow(
                        "Aktualizuj automatycznie", "Sprawdza GitHuba dwa razy na dobę. Cicha instalacja wymaga roota.",
                        settings.autoUpdate, vm::setAutoUpdate,
                    )
                    OutlinedButton(onClick = vm::updateApp, enabled = idle) { Text("Sprawdź teraz") }
                    ActionStatus(vm, UPDATE)
                }
            }
            item {
                Section("Kopia ustawień") {
                    Note("Obejmuje progi, konta, hasła i klucze. Plik jest zaszyfrowany hasłem, którego aplikacja nie zapisuje.")
                    SecretField(password, { password = it }, "Hasło kopii (min. 8 znaków)", secret = true)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { save.launch("homedroid_config_backup.hdcfg") }, enabled = idle && password.length >= 8) { Text("Eksportuj") }
                        OutlinedButton(onClick = { load.launch(arrayOf("*/*")) }, enabled = idle && password.length >= 8) { Text("Importuj") }
                    }
                    ActionStatus(vm, BACKUP)
                    Note("Import zastępuje bieżące ustawienia i zapisane konta.")
                }
            }
            item {
                Section("Testy") {
                    SwitchRow(
                        "Tryb Dry-Run",
                        "Symuluje instalację, konfigurację gniazdek i sterowanie ładowaniem. Niczego nie zmienia.",
                        settings.dryRun, vm::setDryRun,
                    )
                    OutlinedButton(onClick = vm::testInfrared, enabled = idle && (vm.hasInfrared || settings.dryRun)) { Text("Test podczerwieni") }
                    if (!vm.hasInfrared) Note("System nie zgłasza nadajnika podczerwieni.")
                    ActionStatus(vm, INFRARED)
                }
            }
        }
    }
}
