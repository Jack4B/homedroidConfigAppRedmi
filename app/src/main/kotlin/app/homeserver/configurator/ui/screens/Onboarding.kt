package app.homeserver.configurator.ui.screens

import android.Manifest
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.homeserver.configurator.AppContainer
import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.integrations.Account
import app.homeserver.configurator.onboarding.BundleInput
import app.homeserver.configurator.onboarding.HaBundle
import app.homeserver.configurator.onboarding.HaMatcher
import app.homeserver.configurator.onboarding.HaPresence
import app.homeserver.configurator.onboarding.Match
import app.homeserver.configurator.onboarding.OnboardingReport
import app.homeserver.configurator.onboarding.configureTasmota
import app.homeserver.configurator.scan.Ecosystem
import app.homeserver.configurator.ui.BaseViewModel
import app.homeserver.configurator.ui.Note
import app.homeserver.configurator.ui.Page
import app.homeserver.configurator.ui.ResultText
import app.homeserver.configurator.ui.Section
import app.homeserver.configurator.ui.StatusRow
import app.homeserver.configurator.ui.SwitchRow
import kotlinx.coroutines.flow.MutableStateFlow
import java.text.DateFormat
import java.util.Date

class OnboardingViewModel(app: AppContainer) : BaseViewModel(app) {
    val devices = app.db.devices().observe().state(emptyList())
    val matches = MutableStateFlow<List<Match>?>(null)
    val includeSecrets = MutableStateFlow(false)

    fun compare() = action("Pobieram encje z Home Assistanta…") {
        val client = app.accounts.homeAssistant() ?: return@action ActionResult(false, "Dodaj token Home Assistanta w zakładce Konta")
        val list = app.db.devices().all()
        val result = HaMatcher.match(list, client.snapshot())
        matches.value = result
        ActionResult(true, "Porównano urządzeń: ${list.size}, brakuje w HA: ${result.count { it.presence == HaPresence.MISSING }}")
    }

    fun configureAll() = action("Sprawdzam Mosquitto…") { progress ->
        val list = app.db.devices().all().filter { it.ecosystem == Ecosystem.TASMOTA && it.ip != null }
        if (list.isEmpty()) return@action ActionResult(false, "Skaner nie znalazł żadnej Tasmoty")
        if (!dryRun) {
            // Złe hasło odcięłoby od MQTT wszystkie gniazdka naraz.
            val broker = app.accounts.test(Account.MQTT)
            if (!broker.ok) return@action broker
        }
        val results = list.mapIndexed { i, d ->
            progress("${i + 1} z ${list.size}: ${d.name}")
            try {
                configureTasmota(app, d)
            } catch (e: java.io.IOException) {
                ActionResult(false, "${d.name}: ${e.message}")
            }
        }
        ActionResult(results.all { it.ok }, results.joinToString("\n") { it.message })
    }

    fun setEntity(value: String) = app.settings.update { it.copy(chargerSwitchEntity = value.trim()) }

    private suspend fun files(): List<Triple<String, String, String>> {
        val list = app.db.devices().all()
        val phone = app.lanAddress()
        val yaml = HaBundle.yaml(
            BundleInput(
                devices = list, phoneIp = phone, mqttPort = app.accounts.mqtt().port,
                chargerSwitchEntity = settings.value.chargerSwitchEntity, includeSecrets = includeSecrets.value,
                deviceKey = app.accounts::deviceSecret, rtsp = { app.accounts.rtsp(it, substream = true) },
                webhookId = app.secrets.get("ha.webhook"),
            ),
        )
        val compared = matches.value?.associateBy { it.device.id }
        val report = OnboardingReport.markdown(
            list.map { d -> compared?.get(d.id)?.copy(device = d) ?: Match(d, HaPresence.MISSING, null) },
            phone, DateFormat.getDateTimeInstance().format(Date()), compared != null,
        )
        return listOf(Triple(YAML, "application/yaml", yaml), Triple(REPORT, "text/markdown", report))
    }

    fun exportDownloads() = action("Zapisuję pliki…") {
        val saved = files().map { (name, mime, text) -> app.files.toDownloads(name, mime, text.toByteArray()) }
        ActionResult(true, "Zapisano: ${saved.joinToString()}")
    }

    fun exportTo(uri: Uri, name: String) = action("Zapisuję $name…") {
        app.files.write(uri, files().first { it.first == name }.third.toByteArray())
        ActionResult(true, "Zapisano $name")
    }

    companion object {
        const val YAML = "ha_onboarding_bundle.yaml"
        const val REPORT = "onboarding_report.md"
    }
}

@Composable
fun OnboardingScreen(vm: OnboardingViewModel, openSetup: () -> Unit) {
    val devices by vm.devices.collectAsStateWithLifecycle()
    val matches by vm.matches.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val result by vm.result.collectAsStateWithLifecycle()
    val secrets by vm.includeSecrets.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val idle = busy == null
    val storage = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) vm.exportDownloads() }
    val pickYaml = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/yaml")) { uri ->
        uri?.let { vm.exportTo(it, OnboardingViewModel.YAML) }
    }
    val pickReport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        uri?.let { vm.exportTo(it, OnboardingViewModel.REPORT) }
    }

    Page("Dodawanie do Home Assistanta") {
        item {
            Section("Najprościej") {
                Note("Aplikacja sama przeskanuje sieć, ustawi gniazdka i doda integracje w Home Assistancie.")
                Button(onClick = openSetup, modifier = Modifier.fillMaxWidth()) { Text("Skonfiguruj automatycznie") }
            }
        }
        if (busy != null || result != null) item {
            Section(if (busy != null) "W toku" else "Wynik") {
                busy?.let { LinearProgressIndicator(Modifier.fillMaxWidth()); Note(it) }
                ResultText(result)
            }
        }
        item {
            Section("1. Porównanie z HA") {
                Note("Urządzenia na liście: ${devices.size}. Najpierw uruchom skan i testy kont.")
                Button(onClick = vm::compare, enabled = idle && devices.isNotEmpty()) { Text("Porównaj z HA") }
                matches?.forEach { m ->
                    StatusRow(m.device.name, m.presence == HaPresence.PRESENT, m.presence.label + (m.evidence?.let { ": $it" } ?: ""))
                }
            }
        }
        item {
            Section("2. Gniazdka Tasmota") {
                val n = devices.count { it.ecosystem == Ecosystem.TASMOTA }
                Note("Znalezionych: $n. Przed każdą zmianą aplikacja zapisuje kopię konfiguracji gniazdka.")
                Button(onClick = vm::configureAll, enabled = idle && n > 0) { Text("Skonfiguruj wszystkie") }
            }
        }
        item {
            Section("3. Pliki dla HA") {
                OutlinedTextField(
                    settings.chargerSwitchEntity, vm::setEntity, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("Encja gniazdka ładowarki") }, placeholder = { Text("switch.ladowarka_telefonu") },
                    supportingText = { Text("Do automatyzacji webhooka; może zostać puste") },
                )
                SwitchRow(
                    "Dołącz hasła i klucze", "Bez tego w pliku YAML będą tylko oznaczenia miejsc do uzupełnienia.",
                    secrets, { vm.includeSecrets.value = it },
                )
                Button(
                    onClick = {
                        if (Build.VERSION.SDK_INT < 29) storage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) else vm.exportDownloads()
                    },
                    enabled = idle, modifier = Modifier.fillMaxWidth(),
                ) { Text("Zapisz oba pliki w Pobranych") }
                OutlinedButton(onClick = { pickYaml.launch(OnboardingViewModel.YAML) }, enabled = idle, modifier = Modifier.fillMaxWidth()) {
                    Text("Zapisz YAML w innym miejscu (np. microSD)")
                }
                OutlinedButton(onClick = { pickReport.launch(OnboardingViewModel.REPORT) }, enabled = idle, modifier = Modifier.fillMaxWidth()) {
                    Text("Zapisz raport w innym miejscu")
                }
            }
        }
    }
}
