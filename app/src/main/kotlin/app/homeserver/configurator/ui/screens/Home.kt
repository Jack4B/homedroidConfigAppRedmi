package app.homeserver.configurator.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.homeserver.configurator.AppContainer
import app.homeserver.configurator.battery.BatteryReading
import app.homeserver.configurator.battery.GuardStatus
import app.homeserver.configurator.battery.ManualOverride
import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.homedroid.HomedroidState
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

data class Services(val ha: Boolean? = null, val mqtt: Boolean? = null) {
    val ready: Boolean get() = ha == true && mqtt == true
}

class HomeViewModel(app: AppContainer) : BaseViewModel(app) {
    val homedroid = app.homedroid.state
    val guard = app.guardStatus
    val root = MutableStateFlow<Boolean?>(null)
    val dozeOk = MutableStateFlow<Boolean?>(null)
    val hasInfrared = app.infrared.available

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

    val battery = flow<BatteryReading?> {
        while (true) {
            emit(app.batteryReader.read())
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
        if (!app.homedroid.open()) show(ActionResult(false, "Nie udało się otworzyć Homedroida"))
    }

    fun disableDoze() = action("Wyłączam optymalizację baterii…") {
        app.homedroid.disableDoze().also { refreshDoze() }
    }

    fun testInfrared() = action("Wysyłam sygnał IR…") {
        if (dryRun) ActionResult(true, "[DRY-RUN] Wysłano by ramkę testową IR") else app.infrared.test()
    }

    fun setDryRun(on: Boolean) = app.settings.update { it.copy(dryRun = on) }

    fun setOverride(value: ManualOverride) = app.settings.update { it.copy(manualOverride = value) }
}

@Composable
fun WizardScreen(vm: HomeViewModel, leave: (route: String) -> Unit) {
    val homedroid by vm.homedroid.collectAsStateWithLifecycle()
    val services by vm.services.collectAsStateWithLifecycle()
    val doze by vm.dozeOk.collectAsStateWithLifecycle()
    val root by vm.root.collectAsStateWithLifecycle()
    val result by vm.result.collectAsStateWithLifecycle()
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
                ResultText(result)
            }
        }
        item {
            Section("W aplikacji Homedroid") {
                Text("1. Włącz System → Root, aby serwer nie był zamykany w tle.")
                Text("2. Zainstaluj moduł Eclipse Mosquitto i zapisz login oraz hasło z ekranu Manage.")
                Text("3. Zainstaluj moduł Home Assistant. Pierwszy start może potrwać kilka minut.")
                Button(onClick = vm::openHomedroid, enabled = homedroid.installed != null) { Text("Otwórz Homedroida") }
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
fun DashboardScreen(vm: HomeViewModel, openWizard: () -> Unit, openBattery: () -> Unit, openSetup: () -> Unit) {
    val homedroid by vm.homedroid.collectAsStateWithLifecycle()
    val services by vm.services.collectAsStateWithLifecycle()
    val root by vm.root.collectAsStateWithLifecycle()
    val battery by vm.battery.collectAsStateWithLifecycle()
    val guard by vm.guard.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val result by vm.result.collectAsStateWithLifecycle()
    LifecycleResumeEffect(Unit) {
        vm.onVisible()
        onPauseOrDispose { }
    }
    Page("Serwer domowy") {
        item {
            Section("Urządzenia w Home Assistancie") {
                Note("Podaj hasło Mosquitto i token HA, a resztę aplikacja zrobi sama.")
                Button(onClick = openSetup, modifier = Modifier.fillMaxWidth()) { Text("Skonfiguruj automatycznie") }
            }
        }
        item {
            Section("Homedroid") {
                HomedroidInstall(homedroid, vm)
                ServiceRows(services)
                StatusRow("Root", root, when (root) { true -> "dostępny"; false -> "brak dostępu"; null -> "sprawdzam…" })
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = openWizard) { Text("Krok 1: Homedroid") }
                    OutlinedButton(onClick = vm::testInfrared, enabled = vm.hasInfrared || settings.dryRun) { Text("Test IR") }
                }
                if (!vm.hasInfrared) Note("System nie zgłasza nadajnika podczerwieni.")
                ResultText(result)
            }
        }
        item {
            Section("Bateria telefonu") {
                BatterySummary(battery, guard)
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
            Section("Bezpieczne próby") {
                SwitchRow(
                    "Tryb Dry-Run",
                    "Symuluje instalację, konfigurację gniazdek i sterowanie ładowaniem. Niczego nie zmienia.",
                    settings.dryRun, vm::setDryRun,
                )
            }
        }
    }
}

@Composable
fun BatterySummary(reading: BatteryReading?, guard: GuardStatus) {
    Text("${reading?.percent ?: "–"}%", style = MaterialTheme.typography.displaySmall)
    if (reading?.percent == null) {
        Note("Czekam na odczyt baterii.")
    } else {
        val state = if (reading.charging) "ładuje się" else if (reading.plugged) "podłączony, nie ładuje się" else "pracuje na baterii"
        Text("Telefon $state")
        Note("${reading.temperature ?: "–"}°C, ${reading.voltageMv} mV, ${reading.currentMa} mA")
    }
    StatusRow(
        "Battery Guard",
        if (guard.running) guard.problem == null else null,
        if (guard.running) guard.problem ?: guard.state.phase.label else "wyłączony",
    )
}
