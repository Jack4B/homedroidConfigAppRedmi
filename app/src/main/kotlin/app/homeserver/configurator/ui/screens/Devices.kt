package app.homeserver.configurator.ui.screens

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.homeserver.configurator.AppContainer
import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.data.DeviceEntity
import app.homeserver.configurator.integrations.TasmotaCommands
import app.homeserver.configurator.onboarding.BundleInput
import app.homeserver.configurator.onboarding.HaBundle
import app.homeserver.configurator.onboarding.OnboardingReport
import app.homeserver.configurator.scan.DeviceMerger
import app.homeserver.configurator.scan.Ecosystem
import app.homeserver.configurator.ui.BaseViewModel
import app.homeserver.configurator.ui.Note
import app.homeserver.configurator.ui.Page
import app.homeserver.configurator.ui.ResultText
import app.homeserver.configurator.ui.SecretField
import app.homeserver.configurator.ui.Section
import kotlinx.coroutines.flow.MutableStateFlow

class DevicesViewModel(app: AppContainer) : BaseViewModel(app) {
    val devices = app.db.devices().observe().state(emptyList())
    val progress = MutableStateFlow<Float?>(null)

    fun scan() = action("Przygotowuję skan…") { update ->
        try {
            val found = app.scanner.scan { p, text ->
                progress.value = p
                update(text)
            }
            val merged = DeviceMerger.mergeScan(app.db.devices().all(), found)
            app.db.devices().delete(merged.delete)
            app.db.devices().upsert(merged.upsert)
            followChargerPlug(merged.upsert)
            val hint = if (found.all { it.mac == null }) " Bez roota Android ukrywa adresy MAC, więc producent bywa nieznany." else ""
            ActionResult(true, "Znaleziono urządzeń: ${found.size}.$hint")
        } finally {
            progress.value = null
        }
    }

    /** Router mógł nadać gniazdku ładowarki nowy adres. */
    private fun followChargerPlug(devices: List<DeviceEntity>) {
        val mac = settings.value.chargerPlugMac ?: return
        val ip = devices.firstOrNull { it.mac == mac }?.ip ?: return
        if (ip != settings.value.chargerPlugIp) app.settings.update { it.copy(chargerPlugIp = ip) }
    }

    fun clearList() = action("Czyszczę listę…") {
        app.db.devices().clear()
        null
    }

    fun setEcosystem(d: DeviceEntity, eco: Ecosystem?) = action("Zapisuję…") {
        app.db.devices().setOverride(d.id, eco)
        null
    }

    fun tasmotaMqtt(d: DeviceEntity) = action("Kopia i konfiguracja ${d.name}…") { configureTasmota(app, d) }

    fun tasmotaBackup(d: DeviceEntity) = action("Pobieram kopię konfiguracji…") {
        val data = app.tasmota.downloadConfig(d.ip.orEmpty())
        val where = app.files.toDownloads(backupName(d), "application/octet-stream", data)
        ActionResult(true, "Zapisano $where. Plik zawiera hasła Wi-Fi i MQTT gniazdka.")
    }

    fun tasmotaTest(d: DeviceEntity) = action("Przełączam przekaźnik…") {
        val ip = d.ip.orEmpty()
        if (dryRun) return@action ActionResult(true, "[DRY-RUN] Przełączono by przekaźnik ${d.name} i przywrócono stan")
        val before = app.tasmota.status(ip)?.power ?: return@action ActionResult(false, "Gniazdko nie podaje stanu przekaźnika")
        try {
            val changed = app.tasmota.toggle(ip)
            kotlinx.coroutines.delay(1_500)
            ActionResult(changed == !before, if (changed == !before) "Przekaźnik działa, przywrócono stan początkowy" else "Przekaźnik nie zmienił stanu")
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { app.tasmota.setPower(ip, before) }
        }
    }

    fun useAsCharger(d: DeviceEntity) {
        val current = settings.value
        // Poprzednie gniazdko mogło zostać wyłączone przez strażnika; włącz je, zanim o nim zapomnimy.
        action("Zapisuję gniazdko ładowarki…") {
            current.chargerPlugIp?.takeIf { it != d.ip && !dryRun }?.let { runCatching { app.tasmota.setPower(it, true) } }
            app.settings.update { it.copy(chargerPlugIp = d.ip, chargerPlugMac = d.mac, chargerPlugName = d.name) }
            ActionResult(true, "${d.name} będzie zapasowym wyłącznikiem ładowarki. Podłącz do niego ładowarkę tego telefonu.")
        }
    }

    fun forgetCharger() = action("Usuwam przypisanie…") {
        if (!dryRun) settings.value.chargerPlugIp?.let { runCatching { app.tasmota.setPower(it, true) } }
        app.settings.update { it.copy(chargerPlugIp = null, chargerPlugMac = null, chargerPlugName = null) }
        ActionResult(true, "Gniazdko nie steruje już ładowarką")
    }

    fun yeelightState(d: DeviceEntity) = action("Pytam lampę…") {
        val s = app.yeelight.state(d.ip.orEmpty())
        ActionResult(true, "Lampa ${if (s.on) "włączona" else "wyłączona"}, jasność ${s.brightness ?: "?"}%")
    }

    fun yeelightToggle(d: DeviceEntity) = action("Przełączam lampę…") {
        if (!dryRun) app.yeelight.toggle(d.ip.orEmpty())
        ActionResult(true, if (dryRun) "[DRY-RUN] Przełączono by lampę" else "Przełączono lampę")
    }

    fun yeelightBrightness(d: DeviceEntity, percent: Int) = action("Ustawiam jasność…") {
        if (!dryRun) app.yeelight.setBrightness(d.ip.orEmpty(), percent)
        ActionResult(true, "${if (dryRun) "[DRY-RUN] " else ""}Jasność $percent%")
    }

    fun cameraTest(d: DeviceEntity) = action("Testuję strumienie…") {
        val sub = app.accounts.rtsp(d, substream = true)
        val main = app.accounts.rtsp(d, substream = false)
        if (sub == null || main == null) {
            return@action ActionResult(false, "Podaj dane kamery poniżej albo w zakładce Konta")
        }
        val results = mutableListOf(app.cameras.testRtsp(sub), app.cameras.testRtsp(main))
        val anyOk = results.any { it.ok }
        if (d.ecosystem == Ecosystem.TAPO) results += app.cameras.testOnvif(d.ip.orEmpty())
        ActionResult(anyOk, results.joinToString("\n") { it.message })
    }

    fun saveCamera(d: DeviceEntity, user: String, password: String) {
        app.accounts.saveCamera(d.id, user, password)
        show(ActionResult(true, "Dane kamery zapisane w zaszyfrowanym magazynie"))
    }

    fun hasKey(d: DeviceEntity): Boolean = app.accounts.deviceSecret(d.id) != null
    fun key(d: DeviceEntity): String? = app.accounts.deviceSecret(d.id)

    fun yaml(d: DeviceEntity): String = HaBundle.yaml(
        BundleInput(
            listOf(d), null, app.accounts.mqtt().port, "", includeSecrets = false,
            deviceKey = app.accounts::deviceSecret, rtsp = { app.accounts.rtsp(it, substream = true) }, webhookId = null,
        ),
    )
}

fun backupName(d: DeviceEntity) = "tasmota_${d.name.replace(Regex("[^A-Za-z0-9_-]+"), "_").take(40)}.dmp"

/** Wspólne dla jednego urządzenia i konfiguracji masowej. Bez udanej kopii niczego nie zmienia. */
suspend fun configureTasmota(app: AppContainer, d: DeviceEntity): ActionResult {
    val ip = d.ip ?: return ActionResult(false, "${d.name}: brak adresu IP")
    val phone = app.lanAddress() ?: return ActionResult(false, "Telefon nie ma adresu w sieci LAN")
    val mqtt = app.accounts.mqtt(host = app.accounts.mqtt().host.takeUnless { it == "127.0.0.1" || it == "localhost" } ?: phone)
    if (mqtt.user.isEmpty() || mqtt.password.isEmpty()) {
        return ActionResult(false, "Najpierw wpisz login i hasło Mosquitto w zakładce Konta")
    }
    if (app.settings.settings.value.dryRun) {
        TasmotaCommands.mqttSetup(mqtt).forEach { app.events.info("Tasmota", "[DRY-RUN] ${d.name}: $it") }
        return ActionResult(true, "[DRY-RUN] ${d.name}: polecenia zapisano w dzienniku, gniazdko bez zmian")
    }
    val backup = app.tasmota.downloadConfig(ip)
    app.saveTasmotaBackup(backupName(d), backup)
    app.tasmota.applyMqtt(ip, mqtt)
    app.events.info("Tasmota", "${d.name}: MQTT ustawione na ${mqtt.host}:${mqtt.port}")
    return ActionResult(true, "${d.name}: MQTT ustawione na ${mqtt.host}:${mqtt.port}, kopia zapisana w aplikacji")
}

@Composable
fun DevicesScreen(vm: DevicesViewModel) {
    val devices by vm.devices.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val progress by vm.progress.collectAsStateWithLifecycle()
    val result by vm.result.collectAsStateWithLifecycle()
    var filter by rememberSaveable { mutableStateOf<Ecosystem?>(null) }
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    val shown = devices.filter { filter == null || it.ecosystem == filter }

    Page("Urządzenia w sieci") {
        item {
            Section("Skaner LAN") {
                Button(onClick = vm::scan, enabled = busy == null, modifier = Modifier.fillMaxWidth()) { Text("Skanuj sieć") }
                progress?.let { LinearProgressIndicator({ it }, Modifier.fillMaxWidth()) }
                busy?.let { Note(it) }
                if (openId == null) ResultText(result)
            }
        }
        item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item { FilterChip(filter == null, { filter = null }, { Text("Wszystkie ${devices.size}") }) }
                items(Ecosystem.entries) { eco ->
                    val n = devices.count { it.ecosystem == eco }
                    FilterChip(filter == eco, { filter = eco }, { Text(if (n > 0) "${eco.label} $n" else eco.label) })
                }
            }
        }
        if (shown.isEmpty()) {
            item { Note(if (devices.isEmpty()) "Lista jest pusta. Skan trwa zwykle poniżej minuty." else "Brak urządzeń w tej grupie.") }
        }
        items(shown, key = { it.id }) { d ->
            Card(
                Modifier.fillMaxWidth().clickable { vm.dismissResult(); openId = d.id },
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(d.name, style = MaterialTheme.typography.titleMedium)
                    Note(listOfNotNull(d.ecosystem.label, d.ip ?: "bez adresu IP", d.vendor).joinToString(", "))
                    if (d.bleOnly) Note("Tylko Bluetooth: wymaga bramki ESPHome")
                }
            }
        }
        if (devices.isNotEmpty()) item { TextButton(onClick = vm::clearList) { Text("Wyczyść listę") } }
    }
    devices.firstOrNull { it.id == openId }?.let { DeviceSheet(it, vm) { openId = null } }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun DeviceSheet(d: DeviceEntity, vm: DevicesViewModel, close: () -> Unit) {
    val busy by vm.busy.collectAsStateWithLifecycle()
    val result by vm.result.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    var confirmRelay by remember { mutableStateOf(false) }
    val idle = busy == null

    ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).navigationBarsPadding().padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(d.name, style = MaterialTheme.typography.titleLarge)
            Column {
                Detail("Adres IP", d.ip)
                Detail("MAC", d.mac ?: "nieznany (odczyt wymaga roota)")
                Detail("Producent karty", d.vendor)
                Detail("Model", d.model)
                Detail("Otwarte porty", d.openPorts.joinToString().ifEmpty { null })
                Detail("Identyfikator", d.protocolId)
                Detail("Wersja", d.protocolVersion)
            }
            Row {
                OutlinedButton(onClick = { menu = true }) { Text("Ekosystem: ${d.ecosystem.label}") }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem({ Text("Automatycznie (${d.detected.label})") }, { menu = false; vm.setEcosystem(d, null) })
                    Ecosystem.entries.forEach { e -> DropdownMenuItem({ Text(e.label) }, { menu = false; vm.setEcosystem(d, e) }) }
                }
            }
            if (d.bleOnly) {
                Text("To urządzenie działa tylko przez Bluetooth. Home Assistant Core na telefonie nie ma do niego dostępu; postaw bramkę ESPHome Bluetooth Proxy na ESP32.")
            }

            when (d.ecosystem) {
                Ecosystem.TASMOTA -> FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { vm.tasmotaMqtt(d) }, enabled = idle) { Text("Skonfiguruj MQTT Tasmota") }
                    OutlinedButton(onClick = { confirmRelay = true }, enabled = idle) { Text("Test przekaźnika") }
                    OutlinedButton(onClick = { vm.tasmotaBackup(d) }, enabled = idle) { Text("Kopia do Pobranych") }
                    if (settings.chargerPlugIp == d.ip) {
                        OutlinedButton(onClick = vm::forgetCharger, enabled = idle) { Text("Odłącz od ładowarki") }
                    } else {
                        OutlinedButton(onClick = { vm.useAsCharger(d) }, enabled = idle) { Text("Ustaw jako gniazdko ładowarki") }
                    }
                }
                Ecosystem.YEELIGHT -> YeelightActions(d, vm, idle)
                Ecosystem.TAPO, Ecosystem.EZVIZ -> CameraActions(d, vm, idle)
                Ecosystem.TUYA, Ecosystem.ILIFE, Ecosystem.XIAOMI -> if (vm.hasKey(d)) {
                    OutlinedButton(onClick = { vm.key(d)?.let { copy(context, it, sensitive = true) } }) {
                        Text(if (d.ecosystem == Ecosystem.XIAOMI) "Kopiuj token" else "Kopiuj local_key")
                    }
                } else {
                    Note("Klucz urządzenia pobierzesz testem konta ${if (d.ecosystem == Ecosystem.XIAOMI) "Xiaomi Home" else "Gosund / Tuya"} w zakładce Konta.")
                }
                Ecosystem.UNKNOWN -> Unit
            }
            OutlinedButton(onClick = { copy(context, vm.yaml(d), sensitive = false) }) { Text("Kopiuj YAML do HA") }
            Note(OnboardingReport.nextStep(d.ecosystem))
            busy?.let { LinearProgressIndicator(Modifier.fillMaxWidth()); Note(it) }
            ResultText(result)
        }
    }
    if (confirmRelay) {
        AlertDialog(
            onDismissRequest = { confirmRelay = false },
            title = { Text("Przełączyć ${d.name}?") },
            text = { Text("Podłączony odbiornik na około 2 sekundy zmieni stan, a potem wróci do poprzedniego.") },
            confirmButton = { TextButton(onClick = { confirmRelay = false; vm.tasmotaTest(d) }) { Text("Przełącz") } },
            dismissButton = { TextButton(onClick = { confirmRelay = false }) { Text("Anuluj") } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun YeelightActions(d: DeviceEntity, vm: DevicesViewModel, idle: Boolean) {
    var level by remember { mutableFloatStateOf(50f) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { vm.yeelightToggle(d) }, enabled = idle) { Text("Włącz / wyłącz") }
        OutlinedButton(onClick = { vm.yeelightState(d) }, enabled = idle) { Text("Odczytaj stan") }
    }
    Text("Jasność ${level.toInt()}%")
    Slider(level, { level = it }, valueRange = 1f..100f, onValueChangeFinished = { vm.yeelightBrightness(d, level.toInt()) })
    Note("Jeśli lampa nie odpowiada, włącz „LAN Control” w aplikacji Yeelight.")
}

@Composable
private fun CameraActions(d: DeviceEntity, vm: DevicesViewModel, idle: Boolean) {
    var user by remember(d.id) { mutableStateOf(if (d.ecosystem == Ecosystem.EZVIZ) "admin" else "") }
    var password by remember(d.id) { mutableStateOf("") }
    Button(onClick = { vm.cameraTest(d) }, enabled = idle) { Text("Testuj RTSP") }
    Text("Osobne dane tej kamery", style = MaterialTheme.typography.titleSmall)
    Note("Puste pola oznaczają dane z zakładki Konta.")
    SecretField(user, { user = it }, "Użytkownik", secret = false)
    SecretField(password, { password = it }, if (d.ecosystem == Ecosystem.EZVIZ) "Kod weryfikacyjny z naklejki" else "Hasło konta kamery", secret = true)
    OutlinedButton(onClick = { vm.saveCamera(d, user, password); password = "" }, enabled = idle && user.isNotBlank() && password.isNotEmpty()) {
        Text("Zapisz dane kamery")
    }
}

@Composable
private fun Detail(label: String, value: String?) {
    if (value != null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, Modifier.weight(1.6f))
    }
}

fun copy(context: Context, text: String, sensitive: Boolean) {
    val clip = ClipData.newPlainText("Homedroid Config", text)
    if (sensitive && Build.VERSION.SDK_INT >= 33) {
        // Ukrywa treść w systemowym podglądzie schowka.
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}
