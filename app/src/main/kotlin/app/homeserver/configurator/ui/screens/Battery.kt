package app.homeserver.configurator.ui.screens

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Slider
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
import androidx.lifecycle.viewModelScope
import app.homeserver.configurator.AppContainer
import app.homeserver.configurator.BuildConfig
import app.homeserver.configurator.battery.BackendMode
import app.homeserver.configurator.battery.BatteryGuardService
import app.homeserver.configurator.battery.GuardConfig
import app.homeserver.configurator.battery.ManualOverride
import app.homeserver.configurator.battery.RebootRescue
import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.data.BackupCrypto
import app.homeserver.configurator.data.BackupPayload
import app.homeserver.configurator.data.BatterySample
import app.homeserver.configurator.ui.BaseViewModel
import app.homeserver.configurator.ui.ChartPoint
import app.homeserver.configurator.ui.HistoryChart
import app.homeserver.configurator.ui.Note
import app.homeserver.configurator.ui.Page
import app.homeserver.configurator.ui.Palette
import app.homeserver.configurator.ui.ResultText
import app.homeserver.configurator.ui.SecretField
import app.homeserver.configurator.ui.Section
import app.homeserver.configurator.ui.StatusRow
import app.homeserver.configurator.ui.SwitchRow
import app.homeserver.configurator.ui.Threshold
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

data class History(val window: LongRange, val samples: List<BatterySample>)

class BatteryViewModel(app: AppContainer) : BaseViewModel(app) {
    val guard = app.guardStatus
    val events = app.db.events().observe().state(emptyList())
    val hours = MutableStateFlow(24)

    val battery = flow {
        while (true) {
            emit(app.batteryReader.read())
            kotlinx.coroutines.delay(3_000)
        }
    }.flowOn(Dispatchers.IO).state(null)

    @OptIn(ExperimentalCoroutinesApi::class)
    val history = hours.flatMapLatest { h ->
        val since = System.currentTimeMillis() - h * 3_600_000L
        app.db.battery().observeSince(since).map { list ->
            val now = System.currentTimeMillis()
            // Tydzień próbek co minutę to 10 tys. punktów; wykres potrzebuje kilkuset.
            val step = (list.size / 600).coerceAtLeast(1)
            History(now - h * 3_600_000L..now, list.filterIndexed { i, _ -> i % step == 0 || i == list.lastIndex })
        }
    }.state(null)

    fun setEnabled(context: android.content.Context, on: Boolean) {
        app.settings.update { it.copy(guardEnabled = on) }
        BatteryGuardService.sync(context)
    }

    fun setConfig(config: GuardConfig) = app.settings.update { it.copy(guard = config.normalized()) }
    fun setMode(mode: BackendMode) = app.settings.update { it.copy(backendMode = mode) }
    fun setOverride(value: ManualOverride) = app.settings.update { it.copy(manualOverride = value) }

    fun testKernel() = action("Sprawdzam węzły jądra…") { progress ->
        if (dryRun) return@action ActionResult(true, "[DRY-RUN] Sprawdzono by kolejno węzły jądra, każdy do 35 s")
        if (guard.value.paused) return@action ActionResult(false, "Strażnik właśnie wstrzymuje ładowanie. Wybierz „Ładuj” i powtórz test")
        if (!app.root.isRoot()) return@action ActionResult(false, "Brak roota. Nadaj uprawnienie w Magisku, KernelSU lub APatch")
        if (!app.batteryReader.read().charging) return@action ActionResult(false, "Podłącz ładowarkę: test porównuje prąd przed i po wyłączeniu")
        val tests = app.guard.exclusive { app.sysfs.probe(leavePaused = false, retryBad = true, onProgress = progress) }
        tests.forEach { app.events.info("Test jądra", "${it.node.path}: ${it.detail}, ${if (it.works) "działa" else "nie działa"}") }
        val winner = tests.firstOrNull { it.works }
        when {
            tests.isEmpty() -> ActionResult(false, "Jądro nie ma żadnego ze znanych węzłów. Użyj gniazdka Tasmota")
            winner != null -> ActionResult(true, "Działa ${winner.node.path} (${winner.detail}). Ładowanie przywrócone.")
            else -> ActionResult(false, "Sprawdzono ${tests.size} węzłów, żaden nie działa pewnie: ${tests.last().detail}")
        }
    }

    fun report(context: android.content.Context) = action("Zbieram dane o ładowaniu…") {
        val text = app.guardReport.build()
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "Raport strażnika baterii").putExtra(Intent.EXTRA_TEXT, text)
        withContext(Dispatchers.Main) {
            copy(context, text, sensitive = false)
            context.startActivity(Intent.createChooser(send, "Wyślij raport").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        ActionResult(true, "Raport jest też w schowku")
    }

    val rivals = app.rivals

    init {
        viewModelScope.launch { app.refreshRivals() }
    }

    val needsReboot = app.autoTune.needsReboot

    fun tune() = action("Zaczynam…") { progress -> app.autoTune.run(progress) }

    fun rebootAndFinish() = action("Uruchamiam telefon ponownie…") { app.autoTune.rebootAndFinish() }

    fun setRescue(on: Boolean) = app.settings.update { it.copy(rebootRescue = on) }

    fun setAutoUpdate(on: Boolean) = app.settings.update { it.copy(autoUpdate = on) }

    fun updateApp() = action("Sprawdzam wydania…") { progress -> app.updater.update(manual = true, progress = progress) }

    fun export(uri: Uri, password: String) = action("Szyfruję kopię…") {
        val text = withContext(Dispatchers.Default) {
            BackupCrypto.encrypt(BackupPayload(settings.value, app.secrets.all()), password.toCharArray())
        }
        app.files.write(uri, text.toByteArray())
        ActionResult(true, "Zaszyfrowana kopia zapisana. Bez hasła nie da się jej odczytać.")
    }

    fun import(context: android.content.Context, uri: Uri, password: String) = action("Odczytuję kopię…") {
        val text = app.files.read(uri)
        val payload = withContext(Dispatchers.Default) { BackupCrypto.decrypt(text, password.toCharArray()) }
        // Węzeł jądra i nazwa pakietu opisują konkretny telefon; po przeniesieniu trzeba je ustalić od nowa.
        app.settings.update { old ->
            payload.settings.copy(
                sysfsNode = old.sysfsNode, badNodes = old.badNodes, nodeTest = old.nodeTest, tuneAfterBoot = false, lastTune = old.lastTune, lastRescueAt = old.lastRescueAt, homedroidPackage = old.homedroidPackage, guard = payload.settings.guard.normalized(),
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
fun BatteryScreen(vm: BatteryViewModel) {
    val context = LocalContext.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    val guard by vm.guard.collectAsStateWithLifecycle()
    val battery by vm.battery.collectAsStateWithLifecycle()
    val history by vm.history.collectAsStateWithLifecycle()
    val hours by vm.hours.collectAsStateWithLifecycle()
    val events by vm.events.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val result by vm.result.collectAsStateWithLifecycle()
    val needsReboot by vm.needsReboot.collectAsStateWithLifecycle()
    val rivals by vm.rivals.collectAsStateWithLifecycle()
    var password by remember { mutableStateOf("") }
    var allEvents by remember { mutableStateOf(false) }
    val idle = busy == null

    // Odmowa powiadomień nie blokuje usługi, ukrywa tylko jej status.
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { vm.setEnabled(context, true) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        uri?.let { vm.export(it, password); password = "" }
    }
    val load = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.import(context, it, password); password = "" }
    }

    Page("Bateria i ustawienia") {
        item {
            Section("Battery Guard") {
                SwitchRow(
                    "Strażnik ładowania", "Działa stale i uruchamia się sam po restarcie telefonu.", settings.guardEnabled,
                ) { on ->
                    if (on && Build.VERSION.SDK_INT >= 33) notifications.launch(Manifest.permission.POST_NOTIFICATIONS) else vm.setEnabled(context, on)
                }
                BatterySummary(battery, guard)
                rivals.forEach {
                    StatusRow(it.label, false, "też steruje ładowaniem")
                    Note("Dwa programy naraz potrafią odciąć ładowanie na dobre. ${it.advice}")
                }
                Text("Sterowanie", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ManualOverride.entries.forEach { o ->
                        FilterChip(settings.manualOverride == o, { vm.setOverride(o) }, { Text(o.label) }, enabled = settings.guardEnabled)
                    }
                }
            }
        }
        item {
            Section("Sprawdź i ustaw wszystko") {
                Note("Wyłącza inne programy od ładowania, sprawdza przełączniki jądra i włącza strażnika. Podłącz ładowarkę; potrwa do 5 minut.")
                Button(onClick = vm::tune, enabled = idle) { Text("Sprawdź i ustaw wszystko") }
                busy?.let { LinearProgressIndicator(Modifier.fillMaxWidth()); Note(it) }
                if (idle) settings.lastTune?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                if (needsReboot) {
                    Button(onClick = vm::rebootAndFinish, enabled = idle) { Text("Uruchom ponownie i dokończ") }
                }
                SwitchRow(
                    "Ratunkowy restart",
                    "Poniżej ${RebootRescue.PERCENT}%, gdy ładowarka jest podłączona, a ładowanie nie wraca. Najwyżej raz na 6 godzin.",
                    settings.rebootRescue, vm::setRescue,
                )
            }
        }
        item { Thresholds(settings.guard, vm::setConfig) }
        item {
            Section("Sposób odcinania") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BackendMode.entries.forEach { m -> FilterChip(settings.backendMode == m, { vm.setMode(m) }, { Text(m.label) }) }
                }
                Note("Auto próbuje kolejno: węzeł jądra, gniazdko Tasmota, webhook HA. Przechodzi dalej, gdy pomiar prądu nie potwierdzi zatrzymania.")
                Note("Węzeł jądra: ${settings.sysfsNode ?: "jeszcze niepotwierdzony"}")
                Note("Gniazdko ładowarki: ${settings.chargerPlugName ?: "nie wybrano (zakładka Skaner)"}")
                Button(onClick = vm::testKernel, enabled = idle) { Text("Testuj przełącznik kernela") }
                busy?.let { LinearProgressIndicator(Modifier.fillMaxWidth()); Note(it) }
                ResultText(result)
            }
        }
        item {
            Section("Historia") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(6 to "6 godz.", 24 to "24 godz.", 168 to "7 dni").forEach { (h, label) ->
                        FilterChip(hours == h, { vm.hours.value = h }, { Text(label) })
                    }
                }
                val h = history
                if (h == null || h.samples.isEmpty()) {
                    Note("Wykres pojawi się po pierwszej minucie pracy strażnika.")
                } else {
                    HistoryChart(
                        "Poziom baterii", "%", h.samples.map { ChartPoint(it.timestamp, it.percent.toFloat()) }, 0f..100f, h.window,
                        Palette.percent,
                        listOf(Threshold(settings.guard.stopPercent.toFloat(), "STOP"), Threshold(settings.guard.startPercent.toFloat(), "START")),
                    )
                    HistoryChart(
                        "Temperatura", "°C", h.samples.map { ChartPoint(it.timestamp, it.temperature) }, 15f..50f, h.window,
                        Palette.temperature, listOf(Threshold(settings.guard.maxTemp, "Limit")),
                    )
                    Note("Dotknij wykresu, aby odczytać wartość.")
                }
            }
        }
        item {
            Section("Aktualizacje aplikacji") {
                Note("Zainstalowana wersja: ${BuildConfig.VERSION_NAME}")
                SwitchRow(
                    "Aktualizuj automatycznie", "Sprawdza GitHuba dwa razy na dobę. Cicha instalacja wymaga roota.",
                    settings.autoUpdate, vm::setAutoUpdate,
                )
                OutlinedButton(onClick = vm::updateApp, enabled = idle) { Text("Sprawdź teraz") }
                busy?.let { Note(it) }
                ResultText(result)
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
                Note("Import zastępuje bieżące ustawienia i zapisane konta.")
            }
        }
        item {
            Section("Dziennik") {
                Note("Raport zbiera historię, dziennik i stan ładowania w jądrze. Nie zawiera haseł ani adresów.")
                OutlinedButton(onClick = { vm.report(context) }, enabled = idle) { Text("Wyślij raport") }
                if (events.isEmpty()) Note("Brak zdarzeń.")
                val format = remember { SimpleDateFormat("d.MM HH:mm:ss", Locale.getDefault()) }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    events.take(if (allEvents) 100 else 8).forEach { e ->
                        Text(
                            "${format.format(Date(e.timestamp))}  ${e.tag}${if (e.error) " [błąd]" else ""}: ${e.message}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                if (events.size > 8) TextButton(onClick = { allEvents = !allEvents }) { Text(if (allEvents) "Zwiń" else "Pokaż więcej") }
            }
        }
    }
}

@Composable
private fun Thresholds(config: GuardConfig, onChange: (GuardConfig) -> Unit) {
    // Suwak pracuje na kopii; zapis dopiero po puszczeniu palca.
    var draft by remember(config) { mutableStateOf(config) }
    Section("Progi") {
        Text("Ładuj od ${draft.startPercent}% do ${draft.stopPercent}%")
        RangeSlider(
            value = draft.startPercent.toFloat()..draft.stopPercent.toFloat(),
            onValueChange = { draft = draft.copy(startPercent = it.start.roundToInt(), stopPercent = it.endInclusive.roundToInt()) },
            valueRange = 36f..95f,
            onValueChangeFinished = { onChange(draft); draft = draft.normalized() },
        )
        Text("Pauza powyżej ${draft.maxTemp.roundToInt()}°C")
        Slider(
            draft.maxTemp, { draft = draft.copy(maxTemp = it.roundToInt().toFloat()) }, valueRange = 35f..50f,
            onValueChangeFinished = { onChange(draft); draft = draft.normalized() },
        )
        Text("Wznowienie poniżej ${draft.resumeTemp.roundToInt()}°C")
        Slider(
            draft.resumeTemp, { draft = draft.copy(resumeTemp = it.roundToInt().toFloat()) }, valueRange = 25f..49f,
            onValueChangeFinished = { onChange(draft); draft = draft.normalized() },
        )
        Note("Poniżej ${config.criticalPercent}% ładowanie włącza się zawsze, także przy przegrzaniu i pauzie ręcznej.")
    }
}
