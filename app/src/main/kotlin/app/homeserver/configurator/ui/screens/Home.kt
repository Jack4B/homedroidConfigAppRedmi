package app.homeserver.configurator.ui.screens

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.homeserver.configurator.AppContainer
import app.homeserver.configurator.battery.BatteryGuardService
import app.homeserver.configurator.battery.BatteryReading
import app.homeserver.configurator.battery.GuardStatus
import app.homeserver.configurator.battery.ManualOverride
import app.homeserver.configurator.battery.LevelEstimator
import app.homeserver.configurator.battery.flowText
import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.homedroid.HomedroidState
import app.homeserver.configurator.ui.ActionStatus
import app.homeserver.configurator.ui.BaseViewModel
import app.homeserver.configurator.ui.Note
import app.homeserver.configurator.ui.Page
import app.homeserver.configurator.ui.ResultText
import app.homeserver.configurator.ui.Routes
import app.homeserver.configurator.ui.Section
import app.homeserver.configurator.ui.StatusRow
import app.homeserver.configurator.ui.SwitchRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch

private const val SERVER = "server"
private const val HOMEDROID = "homedroid"
private const val DOZE = "doze"

data class Services(val ha: Boolean? = null, val mqtt: Boolean? = null) {
    val ready: Boolean get() = ha == true && mqtt == true
}

class HomeViewModel(app: AppContainer) : BaseViewModel(app) {
    val homedroid = app.homedroid.state
    val guard = app.guardStatus
    val root = MutableStateFlow<Boolean?>(null)
    val dozeOk = MutableStateFlow<Boolean?>(null)

    /** Odpytuje tylko wtedy, gdy ekran jest widoczny. */
    val services = flow {
        while (true) {
            emit(coroutineScope {
                val ha = async { app.isHaOnline() }
                val mqtt = async { app.isMqttOnline() }
                Services(ha.await(), mqtt.await())
            })
            delay(4_000)
        }
    }.flowOn(Dispatchers.IO).state(Services())

    val level = app.level.shown
    val battery = flow<BatteryReading?> {
        while (true) {
            emit(app.readBattery())
            delay(3_000)
        }
    }.flowOn(Dispatchers.IO).state(null)

    fun onVisible() {
        app.homedroid.refreshInstalled()
        if (homedroid.value.latest == null) app.homedroid.checkForUpdates()
        refreshDoze()
        viewModelScope.launch { root.value = app.root.isRoot() }
    }

    private fun refreshDoze() {
        val packages = listOfNotNull("app.homeserver.configurator", homedroid.value.installed?.packageName)
        dozeOk.value = packages.all(app.homedroid::isIgnoringDoze)
    }

    fun checkUpdates() = app.homedroid.checkForUpdates()
    fun install() = app.homedroid.install()
    fun cancelInstall() = app.homedroid.cancelInstall()

    fun openHomedroid() {
        if (!app.homedroid.open()) show(ActionResult(false, "Nie udało się otworzyć Homedroida"), HOMEDROID)
    }

    fun disableDoze() = action("Wyłączam optymalizację baterii…", DOZE) {
        app.homedroid.disableDoze().also { refreshDoze() }
    }

    fun setWatch(context: Context, on: Boolean) {
        app.settings.update { it.copy(watchServer = on) }
        BatteryGuardService.sync(context)
    }

    fun restartHa() = action("Zatrzymuję Home Assistanta, to może potrwać do 1,5 minuty…", SERVER) {
        if (dryRun) ActionResult(true, "[DRY-RUN] Uruchomiono by ponownie Home Assistanta") else app.server.restartHa()
    }

    fun setOverride(value: ManualOverride) = app.settings.update { it.copy(manualOverride = value) }
}

@Composable
fun WizardScreen(vm: HomeViewModel, leave: (route: String) -> Unit) {
    val homedroid by vm.homedroid.collectAsStateWithLifecycle()
    val services by vm.services.collectAsStateWithLifecycle()
    val doze by vm.dozeOk.collectAsStateWithLifecycle()
    val root by vm.root.collectAsStateWithLifecycle()
    LifecycleResumeEffect(Unit) {
        vm.onVisible()
        onPauseOrDispose { }
    }
    Page("Krok 1: Homedroid") {
        item {
            Section("Instalacja") {
                HomedroidInstall(homedroid, vm)
                Note(
                    when (root) {
                        true -> "Root dostępny: instalacja odbędzie się bez dodatkowych okien."
                        false -> "Brak roota: otworzy się systemowy instalator. Dostęp nadasz w Magisku, KernelSU lub APatch."
                        null -> "Sprawdzam dostęp do roota…"
                    },
                )
            }
        }
        item {
            Section("Praca w tle") {
                StatusRow(
                    "Optymalizacja baterii", doze,
                    if (doze == true) "wyłączona dla tej aplikacji i Homedroida" else "system może usypiać serwer",
                )
                if (doze != true) Button(onClick = vm::disableDoze) { Text("Wyłącz optymalizację") }
                ActionStatus(vm, DOZE)
            }
        }
        item {
            Section("W aplikacji Homedroid") {
                Text("1. Włącz System → Root, aby serwer nie był zamykany w tle.")
                Text("2. Zainstaluj moduł Eclipse Mosquitto i zapisz login oraz hasło z ekranu Manage.")
                Text("3. Zainstaluj moduł Home Assistant. Pierwszy start może potrwać kilka minut.")
                Button(onClick = vm::openHomedroid, enabled = homedroid.installed != null) { Text("Otwórz Homedroida") }
                ActionStatus(vm, HOMEDROID)
            }
        }
        item {
            Section("Gotowość usług") {
                ServiceRows(services)
                Button(onClick = { leave(Routes.BATTERY) }, enabled = services.ready, modifier = Modifier.fillMaxWidth()) {
                    Text("Dalej: Battery Guard")
                }
                if (!services.ready) Note("Przycisk odblokuje się, gdy obie usługi odpowiedzą.")
                TextButton(onClick = { leave(Routes.DASHBOARD) }, modifier = Modifier.fillMaxWidth()) { Text("Pomiń na razie") }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HomedroidInstall(state: HomedroidState, vm: HomeViewModel) {
    StatusRow(
        "Zainstalowana wersja", state.installed != null,
        state.installed?.let { "${it.versionName} (${it.versionCode})" } ?: "brak",
    )
    StatusRow(
        "Najnowsza wersja", if (state.latest == null) null else !state.updateAvailable,
        when {
            state.checking -> "sprawdzam GitHuba…"
            state.latest == null -> "nieznana"
            state.updateAvailable -> "${state.latest.version}: ${if (state.installed == null) "do zainstalowania" else "dostępna aktualizacja"}"
            else -> "${state.latest.version}: masz aktualną"
        },
    )
    if (state.step != null) {
        Text(state.step, style = MaterialTheme.typography.bodyMedium)
        if (state.progress != null) LinearProgressIndicator({ state.progress }, Modifier.fillMaxWidth())
        else LinearProgressIndicator(Modifier.fillMaxWidth())
        OutlinedButton(onClick = vm::cancelInstall) { Text("Przerwij") }
    } else {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.installed == null || state.updateAvailable) {
                Button(onClick = vm::install) {
                    Text(if (state.installed == null) "Zainstaluj Homedroida" else "Zaktualizuj Homedroida")
                }
            }
            OutlinedButton(onClick = vm::checkUpdates, enabled = !state.checking) { Text("Sprawdź aktualizacje") }
        }
    }
    ResultText(state.message)
}

@Composable
private fun ServiceRows(services: Services) {
    fun text(ok: Boolean?) = when (ok) { true -> "działa"; false -> "nie odpowiada"; null -> "sprawdzam…" }
    StatusRow("Mosquitto (18830)", services.mqtt, text(services.mqtt))
    StatusRow("Home Assistant (8123)", services.ha, text(services.ha))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DashboardScreen(vm: HomeViewModel, openWizard: () -> Unit, openBattery: () -> Unit, openSetup: () -> Unit, openSettings: () -> Unit) {
    val homedroid by vm.homedroid.collectAsStateWithLifecycle()
    val services by vm.services.collectAsStateWithLifecycle()
    val root by vm.root.collectAsStateWithLifecycle()
    val battery by vm.battery.collectAsStateWithLifecycle()
    val level by vm.level.collectAsStateWithLifecycle()
    val guard by vm.guard.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    LifecycleResumeEffect(Unit) {
        vm.onVisible()
        onPauseOrDispose { }
    }
    var confirm by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val busy by vm.busy.collectAsStateWithLifecycle()
    Page("Serwer domowy", { IconButton(onClick = openSettings) { Icon(Icons.Default.Settings, "Ustawienia") } }) {
        item {
            Section("Serwer") {
                ServiceRows(services)
                StatusRow("Root", root, when (root) { true -> "dostępny"; false -> "brak dostępu"; null -> "sprawdzam…" })
                SwitchRow(
                    "Pilnuj serwera",
                    "Uruchamia Homedroida, gdy zniknie, i restartuje Home Assistanta, gdy przestanie odpowiadać. Wymaga roota.",
                    settings.watchServer, { vm.setWatch(context, it) },
                )
                OutlinedButton(onClick = { confirm = true }, enabled = busy == null && root == true) { Text("Uruchom ponownie Home Assistanta") }
                ActionStatus(vm, SERVER)
            }
        }
        item {
            Section("Bateria telefonu") {
                BatterySummary(battery, guard, level, settings.guard.normalized().stopPercent)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (guard.running) {
                        val allowed = guard.state.phase.allowsCharging
                        Button(onClick = { vm.setOverride(if (allowed) ManualOverride.PAUSE else ManualOverride.CHARGE) }) {
                            Text(if (allowed) "Wstrzymaj ładowanie" else "Wznów ładowanie")
                        }
                        if (settings.manualOverride != ManualOverride.AUTO) {
                            OutlinedButton(onClick = { vm.setOverride(ManualOverride.AUTO) }) { Text("Wróć do Auto") }
                        }
                    }
                    OutlinedButton(onClick = openBattery) { Text(if (guard.running) "Ustawienia strażnika" else "Uruchom Battery Guard") }
                }
            }
        }
        item {
            Section("Urządzenia w Home Assistancie") {
                Note("Podaj hasło Mosquitto i token HA, a resztę aplikacja zrobi sama.")
                Button(onClick = openSetup, modifier = Modifier.fillMaxWidth()) { Text("Skonfiguruj automatycznie") }
            }
        }
        item {
            Section("Aplikacja Homedroid") {
                HomedroidInstall(homedroid, vm)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = vm::openHomedroid, enabled = homedroid.installed != null) { Text("Otwórz") }
                    OutlinedButton(onClick = openWizard) { Text("Pierwsze kroki") }
                }
                ActionStatus(vm, HOMEDROID)
            }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Uruchomić ponownie Home Assistanta?") },
            text = { Text("Przez 1–3 minuty panel i automatyzacje nie będą działać.") },
            confirmButton = { TextButton(onClick = { confirm = false; vm.restartHa() }) { Text("Uruchom ponownie") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Anuluj") } },
        )
    }
}

@Composable
fun BatterySummary(reading: BatteryReading?, guard: GuardStatus, level: Int?, stop: Int) {
    Text(LevelEstimator.text(reading, level), style = MaterialTheme.typography.displaySmall)
    if (reading?.percent == null) {
        Note("Czekam na odczyt baterii.")
    } else {
        if (level != null) Text("Zmierzone z baterii. Wskaźnik telefonu pokazuje błędnie ${reading.percent}%.")
        Text("Telefon: ${reading.flowText()}")
        Note("${reading.temperature ?: "–"}°C, ${reading.voltageMv} mV")
    }
    StatusRow(
        "Battery Guard",
        if (guard.running) guard.problem == null else null,
        if (guard.running) guard.problem ?: if (guard.holding(stop, level)) "trzyma próg $stop%" else guard.state.phase.label else "wyłączony",
    )
}
