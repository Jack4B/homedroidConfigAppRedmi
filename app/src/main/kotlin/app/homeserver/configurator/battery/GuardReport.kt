package app.homeserver.configurator.battery

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import app.homeserver.configurator.AppContainer
import app.homeserver.configurator.BuildConfig
import app.homeserver.configurator.core.Redactor
import app.homeserver.configurator.data.BatterySample
import app.homeserver.configurator.update.SelfUpdater
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Tekst do przekazania osobie, która szuka przyczyny problemów z ładowaniem. Niczego nie zmienia w telefonie. */
class GuardReport(private val context: Context, private val app: AppContainer) {
    private val time = SimpleDateFormat("d.MM HH:mm:ss", Locale.ROOT)

    suspend fun build(): String {
        val now = System.currentTimeMillis()
        val s = app.settings.settings.value
        val cfg = s.guard.normalized()
        val status = app.guardStatus.value
        val rooted = app.root.isRoot()
        val text = buildString {
            appendLine("RAPORT STRAŻNIKA BATERII ${time.format(Date(now))}")
            appendLine("Aplikacja ${BuildConfig.VERSION_NAME}, ${Build.MODEL} (${Build.DEVICE}), Android ${Build.VERSION.RELEASE}")
            appendLine("Telefon działa od: ${time.format(Date(now - SystemClock.elapsedRealtime()))}")
            appendLine()
            val history = app.db.battery().since(now - 48 * 3_600_000L)
            val sign = app.batteryReader.chargingSign
            appendLine("== WNIOSKI (ostatnie 12 godzin)")
            ChargeInsight.history(history.filter { it.timestamp >= now - 12 * 3_600_000L }, sign, cfg.stopPercent).forEach(::appendLine)
            if (s.guardEnabled && s.manualOverride != ManualOverride.AUTO) appendLine("! Ręcznie ustawione „${s.manualOverride.label}”, więc progi nie działają")
            appendLine()
            appendLine("== DIAGNOZA PRZEŁĄCZNIKÓW")
            appendLine(s.lastDiagnosis ?: "jeszcze nie uruchomiono")
            appendLine()
            appendLine("== STRAŻNIK")
            appendLine("Włączony: ${yes(s.guardEnabled)}, pętla działa: ${yes(status.running)}, próba na sucho: ${yes(s.dryRun)}")
            appendLine("Progi: ${cfg.startPercent}-${cfg.stopPercent}%, limit ${cfg.maxTemp}°C, wznowienie ${cfg.resumeTemp}°C, ręcznie: ${s.manualOverride.label}")
            appendLine("Faza: ${status.state.phase.label} według poziomu ${status.level ?: "?"}%, wstrzymane: ${yes(status.paused)}, problem: ${status.problem ?: "brak"}")
            appendLine("Tryb: ${s.backendMode.label}, czynny sposób: ${status.backend?.label ?: "brak"}")
            appendLine("Węzeł jądra: ${s.sysfsNode ?: "niepotwierdzony"}, odrzucone: ${s.badNodes.ifEmpty { setOf("brak") }.joinToString()}")
            appendLine("Gniazdko Tasmota: ${yes(s.chargerPlugIp != null)}, webhook HA: ${yes(app.secrets.get("ha.webhook") != null)}")
            appendLine("Do przywrócenia: ${app.settings.ledger.let { it.pausedBy.map(BackendId::label) + it.touchedNodes }.ifEmpty { listOf("nic") }.joinToString()}")
            appendLine("Root: ${yes(rooted)}, zwolniona z oszczędzania baterii: ${yes(ignoresOptimizations())}, ograniczona w tle: ${yes(restricted())}")
            appendLine()
            appendLine("== OSTATNIE USTAWIANIE")
            appendLine(s.lastTune ?: "jeszcze nie uruchomiono")
            appendLine("Test przy niepełnej baterii: ${if (s.levelTestedAt == 0L) "czeka na ${LevelTest.MAX_PERCENT}%" else "zaliczony ${time.format(Date(s.levelTestedAt))}"}")
            appendLine("Codzienna próba: ${if (s.rehearsedAt == 0L) "jeszcze nie było" else "${if (s.rehearsalOk) "udana" else "NIEUDANA"} ${time.format(Date(s.rehearsedAt))}"}")
            appendLine()
            appendLine("== BATERIA TERAZ")
            app.probeCell()
            val r = app.readBattery()
            appendLine("${r.percent ?: "?"}%, ${r.temperature ?: "?"}°C, ${r.voltageMv} mV, ${r.currentMa} mA, zasilanie: ${yes(r.plugged)}")
            appendLine("Naprawdę: ${r.flowText()}. System twierdzi, że ładuje się: ${yes(r.charging)}, praca na baterii: ${yes(r.discharging)}, pełna: ${yes(r.full)}")
            appendLine("Napięcie bez obciążenia: ${r.restMv} mV, najwyższe widziane: ${s.peakMv} mV, pomiar na żywo: ${yes(r.cellMv != null)}")
            appendLine("Wskaźnik zacięty: ${yes(app.level.shown.value != null)}, poziom: ${LevelEstimator.text(r, app.level.shown.value)}, z samego napięcia teraz ${VoltageCheck.percentAt(r.restMv, s.peakMv) ?: "?"}%")
            appendLine("Prąd podczas ładowania: ${when (app.batteryReader.chargingSign) { 1 -> "dodatni"; -1 -> "ujemny"; else -> "jeszcze nierozpoznany" }}, odpływ mimo ładowarki: ${yes(r.outflow)}")
            appendLine()
            appendLine("== JĄDRO")
            appendLine(if (rooted) app.root.run(SCRIPT).out.joinToString("\n").ifBlank { "brak odpowiedzi" } else "brak roota, nie można odczytać")
            appendLine()
            appendLine("== SERWER")
            appendLine("Pilnowanie: ${yes(s.watchServer && !s.dryRun)}, Mosquitto odpowiada: ${yes(app.isMqttOnline())}")
            val server = app.server.probe()
            if (server == null) {
                appendLine("brak roota albo Homedroida w tym telefonie")
            } else {
                appendLine("Homedroid działa: ${yes(server.homedroid)}, proces HA: ${server.haPid ?: "brak"}, HA odpowiada: ${yes(app.haAnswers())}")
                appendLine("Wersja HA: ${server.haVersion ?: "nieodczytana"}, zapamiętana: ${s.haVersion ?: "brak"}")
            }
            appendLine()
            appendLine("== INNE PROGRAMY OD ŁADOWANIA")
            if (rooted) appendLine(app.root.run(Rivals.SCRIPT).out.joinToString("\n").ifBlank { "nie znaleziono" })
            appendLine()
            appendLine("== GODZINA PO GODZINIE (ostatnie 48 godz.)")
            ChargeInsight.hourly(history, sign).ifEmpty { listOf("brak zapisów") }.forEach(::appendLine)
            appendLine()
            appendLine("== OSTATNIE 3 GODZINY (średnio co 10 minut)")
            averages(history.filter { it.timestamp >= now - 3 * 3_600_000L }).forEach { appendLine("${time.format(Date(it.timestamp))}  ${it.level}%  ${flow(it)}  ${it.temperature}°C") }
            appendLine()
            appendLine("== ZMIANY STANU (ostatnie 48 godz.)")
            val samples = condense(history)
            if (samples.isEmpty()) appendLine("brak zapisów")
            if (app.batteryReader.chargingSign != 0) appendLine("(plus ładuje, minus rozładowuje)")
            samples.takeLast(50).forEach { (sample, gap) ->
                if (gap) appendLine("   --- przerwa w zapisach ---")
                appendLine("${time.format(Date(sample.timestamp))}  ${sample.percent}%${sample.realPercent?.let { " (naprawdę ok. $it%)" } ?: ""}  ${sample.temperature}°C  ${flow(sample)}  system: ${if (sample.charging) "ładuje" else "nie ładuje"}")
            }
            appendLine()
            appendLine("== DZIENNIK")
            app.db.events().recent(1_000).filter { it.tag in TAGS }.take(100).asReversed().forEach {
                appendLine("${time.format(Date(it.timestamp))} ${if (it.error) "[błąd] " else ""}${it.message}")
            }
        }
        return Redactor.clean(text)
    }

    private fun flow(sample: BatterySample) =
        ChargeInsight.flow(sample, app.batteryReader.chargingSign).let { if (it != null && it > 0) "+$it mA" else "${it ?: sample.currentMa} mA" }

    private fun yes(value: Boolean) = if (value) "tak" else "nie"

    private fun ignoresOptimizations() =
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true

    private fun restricted() =
        Build.VERSION.SDK_INT >= 28 && context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true

    companion object {
        private val TAGS = setOf("Serwer", "Battery Guard", "Test jądra", BatteryGuardService.OBSERVED, SelfUpdater.TAG, AutoTune.TAG, "Tasmota")
        private const val GAP_MS = 10 * 60_000L

        /** Tylko odczyt. Numer seryjny baterii jest pomijany; moduły Magiska mogą same sterować ładowaniem. */
        val SCRIPT = ChargeNodes.all.joinToString("; ") { "[ -e ${it.path} ] && echo \"${it.path} = \$(cat ${it.path} 2>&1 | head -n 3 | tr '\\n' ' ')\"" } +
            "; for d in /sys/class/power_supply/*; do echo \"[\${d##*/}]\"; grep -v -i serial \$d/uevent 2>/dev/null | sed 's/^POWER_SUPPLY_//' | tr '\\n' ' '; echo; done" +
            "; echo \"Licznik baterii: \$(getprop | grep -i fuelgauge | tr '\\n' ' ') proces: \$(pgrep -f fuelgauged | tr '\\n' ' ')\"" +
            "; echo \"Moduły Magiska: \$(ls /data/adb/modules 2>/dev/null | tr '\\n' ' ')\"" +
            "; echo \"Powód startu: \$(getprop ro.boot.bootreason) / \$(getprop sys.boot.reason)\"; true"

        /** Prąd uśredniony, bo pojedynczy zapis bywa przypadkowy; poziom z końca każdego odcinka. */
        fun averages(samples: List<BatterySample>, stepMs: Long = 10 * 60_000L): List<BatterySample> =
            samples.groupBy { it.timestamp / stepMs }.values.map { part ->
                part.last().copy(currentMa = part.map { it.currentMa }.average().toInt(), liveMa = part.mapNotNull { it.liveMa }.takeIf { it.isNotEmpty() }?.average()?.toInt())
            }

        /** Zostawia zmiany o co najmniej 2 punkty, zmiany stanu ładowania i brzegi przerw w zapisach. */
        fun condense(samples: List<BatterySample>): List<Pair<BatterySample, Boolean>> {
            val out = mutableListOf<Pair<BatterySample, Boolean>>()
            samples.forEachIndexed { i, s ->
                val last = out.lastOrNull()?.first
                val gap = i > 0 && s.timestamp - samples[i - 1].timestamp > GAP_MS
                if (gap && last != samples[i - 1]) out += samples[i - 1] to false
                if (last == null || gap || i == samples.lastIndex || s.charging != last.charging || kotlin.math.abs(s.percent - last.percent) >= 2 ||
                    (s.realPercent == null) != (last.realPercent == null) || kotlin.math.abs(s.level - last.level) >= 5
                ) {
                    out += s to gap
                }
            }
            return out
        }
    }
}
