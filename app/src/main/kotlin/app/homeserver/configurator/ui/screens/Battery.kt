package app.homeserver.configurator.ui.screens

import android.Manifest
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.homeserver.configurator.AppContainer
import app.homeserver.configurator.battery.BackendMode
import app.homeserver.configurator.battery.BatteryGuardService
import app.homeserver.configurator.battery.GuardConfig
import app.homeserver.configurator.battery.LevelTest
import app.homeserver.configurator.battery.ManualOverride
import app.homeserver.configurator.battery.RebootRescue
import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.data.BatterySample
import app.homeserver.configurator.ui.ActionStatus
import app.homeserver.configurator.ui.BaseViewModel
import app.homeserver.configurator.ui.ChartPoint
import app.homeserver.configurator.ui.HistoryChart
import app.homeserver.configurator.ui.Note
import app.homeserver.configurator.ui.Page
import app.homeserver.configurator.ui.Palette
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

private const val TUNE = "tune"
private const val KERNEL = "kernel"
private const val LOG = "log"
private const val DIAGNOSE = "diagnose"

data class History(val window: LongRange, val samples: List<BatterySample>)

class BatteryViewModel(app: AppContainer) : BaseViewModel(app) {
    val guard = app.guardStatus
    val events = app.db.events().observe().state(emptyList())
    val hours = MutableStateFlow(24)

    val level = app.level.shown
    val battery = flow {
        while (true) {
            emit(app.readBattery())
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

    fun testKernel() = action("Sprawdzam węzły jądra…", KERNEL) { progress ->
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

    fun report(context: android.content.Context) = action("Zbieram dane o ładowaniu…", LOG) {
        share(context)
        ActionResult(true, "Raport jest też w schowku")
    }

    /** Pomiar i od razu gotowy raport, żeby nie trzeba było pamiętać o drugim przycisku. */
    fun diagnose(context: android.content.Context) = action("Zaczynam diagnozę…", DIAGNOSE) { progress ->
        val result = app.diagnosis.run(progress)
        if (!result.ok && app.settings.settings.value.lastDiagnosis == null) return@action result
        progress("Zbieram raport…")
        share(context)
        ActionResult(result.ok, "${result.message}\n→ Cały raport jest w schowku. Wklej go w rozmowie")
    }

    private suspend fun share(context: android.content.Context) {
        val text = app.guardReport.build()
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "Raport strażnika baterii").putExtra(Intent.EXTRA_TEXT, text)
        withContext(Dispatchers.Main) {
            copy(context, text, sensitive = false)
            context.startActivity(Intent.createChooser(send, "Wyślij raport").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    val rivals = app.rivals

    init {
        viewModelScope.launch { app.refreshRivals() }
    }

    val needsReboot = app.autoTune.needsReboot

    fun tune() = action("Zaczynam…", TUNE) { progress -> app.autoTune.run(progress) }

    fun rebootAndFinish() = action("Uruchamiam telefon ponownie…", TUNE) { app.autoTune.rebootAndFinish() }

    fun setRescue(on: Boolean) = app.settings.update { it.copy(rebootRescue = on) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BatteryScreen(vm: BatteryViewModel) {
    val context = LocalContext.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    val guard by vm.guard.collectAsStateWithLifecycle()
    val battery by vm.battery.collectAsStateWithLifecycle()
    val level by vm.level.collectAsStateWithLifecycle()
    val history by vm.history.collectAsStateWithLifecycle()
    val hours by vm.hours.collectAsStateWithLifecycle()
    val events by vm.events.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val result by vm.result.collectAsStateWithLifecycle()
    val needsReboot by vm.needsReboot.collectAsStateWithLifecycle()
    val rivals by vm.rivals.collectAsStateWithLifecycle()
    val place by vm.place.collectAsStateWithLifecycle()
    var advanced by remember { mutableStateOf(false) }
    var allEvents by remember { mutableStateOf(false) }
    val idle = busy == null

    // Odmowa powiadomień nie blokuje usługi, ukrywa tylko jej status.
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { vm.setEnabled(context, true) }

    Page("Bateria") {
        item {
            Section("Battery Guard") {
                SwitchRow(
                    "Strażnik ładowania", "Działa stale i uruchamia się sam po restarcie telefonu.", settings.guardEnabled,
                ) { on ->
                    if (on && Build.VERSION.SDK_INT >= 33) notifications.launch(Manifest.permission.POST_NOTIFICATIONS) else vm.setEnabled(context, on)
                }
                val stop = settings.guard.normalized().stopPercent
                BatterySummary(battery, guard, level, stop)
                if (guard.holding(stop, level)) {
                    Note("Bateria doszła do progu i odpoczywa, a telefon działa prosto z ładowarki. Poziom będzie teraz stał w miejscu i tak ma być.")
                }
                if (level != null) {
                    Note("Wskaźnik baterii w telefonie się zaciął. Strażnik mierzy ją sam i przy niskim napięciu (około 20%) zawsze włączy ładowanie.")
                } else if (guard.restingAbove(settings.guard.normalized().stopPercent)) {
                    Note(
                        "Telefon bierze prąd z ładowarki, a bateria odpoczywa powyżej progu. Strażnik spróbuje sam ją obniżyć do ${settings.guard.normalized().stopPercent}%. " +
                            "Jeśli widzisz to dłużej niż godzinę, odłącz ładowarkę na kilka godzin.",
                    )
                }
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
            Section("Diagnoza") {
                Note("Mierzy, czy bateria naprawdę się ładuje, i czy steruje tym inny program. Niczego nie ustawia. Podłącz ładowarkę i nie wychodź z tego ekranu, potrwa około 2 minut.")
                Button(onClick = { vm.diagnose(context) }, enabled = idle) { Text("Zdiagnozuj i skopiuj raport") }
                ActionStatus(vm, DIAGNOSE)
            }
        }
        item {
            Section("Sprawdź i ustaw wszystko") {
                Note("Chroni Homedroida i Home Assistanta przed zamykaniem, wyłącza inne programy od ładowania, sprawdza przełączniki i włącza oba strażniki. Podłącz ładowarkę; potrwa do 5 minut.")
                Button(onClick = vm::tune, enabled = idle) { Text("Sprawdź i ustaw wszystko") }
                ActionStatus(vm, TUNE)
                // Świeży wynik jest już wyżej; zapisany pokazujemy po ponownym otwarciu aplikacji.
                if (place != TUNE || (idle && result == null)) settings.lastTune?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                val day = remember { SimpleDateFormat("d.MM HH:mm", Locale.getDefault()) }
                if (settings.guardEnabled) {
                    StatusRow(
                        "Test przy niepełnej baterii", if (settings.levelTestedAt > 0) true else null,
                        if (settings.levelTestedAt > 0) "zaliczony ${day.format(Date(settings.levelTestedAt))}" else "zrobi się sam przy ${LevelTest.MAX_PERCENT}%",
                    )
                    StatusRow(
                        "Codzienna próba ładowania", if (settings.rehearsedAt > 0) settings.rehearsalOk else null,
                        if (settings.rehearsedAt > 0) "${if (settings.rehearsalOk) "udana" else "nieudana"} ${day.format(Date(settings.rehearsedAt))}" else "dobę po teście",
                    )
                }
                if (needsReboot) {
                    Button(onClick = vm::rebootAndFinish, enabled = idle) { Text("Uruchom ponownie i dokończ") }
                }
            }
        }
        item { Thresholds(settings.guard, vm::setConfig) }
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
                        if (h.samples.any { it.realPercent != null }) "Poziom baterii (gdy wskaźnik się zaciął: zmierzony)" else "Poziom baterii", "%",
                        h.samples.map { ChartPoint(it.timestamp, it.level.toFloat()) }, 0f..100f, h.window,
                        Palette.percent,
                        listOf(Threshold(settings.guard.stopPercent.toFloat(), "STOP"), Threshold(settings.guard.startPercent.toFloat(), "START")),
                    )
                    HistoryChart(
                        "Temperatura", "°C", h.samples.map { ChartPoint(it.timestamp, it.temperature) }, 15f..50f, h.window,
                        Palette.temperature, listOf(Threshold(settings.guard.maxTemp, "Limit")),
                    )
                    val sign = settings.chargingSign
                    if (sign != 0) {
                        HistoryChart(
                            "Prąd baterii", " mA", h.samples.map { ChartPoint(it.timestamp, (it.currentMa * sign).toFloat()) }, -1_500f..1_500f, h.window,
                            Palette.current, listOf(Threshold(0f, "Powyżej ładuje, poniżej rozładowuje:")),
                        )
                    }
                    Note("Dotknij wykresu, aby odczytać wartość.")
                }
            }
        }
        item {
            Section("Zaawansowane") {
                SwitchRow(
                    "Ratunkowy restart",
                    "Poniżej ${RebootRescue.PERCENT}% albo ${RebootRescue.REST_MV} mV, gdy ładowarka jest podłączona, a ładowanie nie wraca. Najwyżej raz na 6 godzin.",
                    settings.rebootRescue, vm::setRescue,
                )
                if (advanced) {
                    Text("Sposób odcinania", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        BackendMode.entries.forEach { m -> FilterChip(settings.backendMode == m, { vm.setMode(m) }, { Text(m.label) }) }
                    }
                    Note("Auto próbuje kolejno: węzeł jądra, gniazdko Tasmota, webhook HA. Przechodzi dalej, gdy pomiar prądu nie potwierdzi zatrzymania.")
                    Note("Węzeł jądra: ${settings.sysfsNode ?: "jeszcze niepotwierdzony"}")
                    Note("Gniazdko ładowarki: ${settings.chargerPlugName ?: "nie wybrano (zakładka Skaner)"}")
                    OutlinedButton(onClick = vm::testKernel, enabled = idle) { Text("Testuj przełącznik kernela") }
                    ActionStatus(vm, KERNEL)
                }
                TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "Zwiń" else "Sposób odcinania i test przełącznika") }
            }
        }
        item {
            Section("Dziennik") {
                Note("Raport zbiera historię, dziennik i stan ładowania w jądrze. Nie zawiera haseł ani adresów.")
                OutlinedButton(onClick = { vm.report(context) }, enabled = idle) { Text("Wyślij raport") }
                ActionStatus(vm, LOG)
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
