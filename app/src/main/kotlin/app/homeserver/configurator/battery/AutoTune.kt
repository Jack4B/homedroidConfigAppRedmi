package app.homeserver.configurator.battery

import android.content.Context
import app.homeserver.configurator.AppContainer
import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.data.AppSettings
import app.homeserver.configurator.root.shQuote
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Jeden przycisk zamiast listy kroków: usuwa konflikty, sprawdza węzły jądra na żywym telefonie
 * i zostawia włączonego strażnika. Wynik zapisuje w ustawieniach, bo może powstać po restarcie.
 */
class AutoTune(private val context: Context, private val app: AppContainer) {
    /** Bez ponownego uruchomienia nie da się dokończyć (np. sterownik ładowania się zaciął). */
    val needsReboot = MutableStateFlow(false)

    suspend fun run(progress: (String) -> Unit = {}): ActionResult {
        if (app.settings.settings.value.dryRun) return ActionResult(true, "[DRY-RUN] Usunięto by konflikty, sprawdzono węzły jądra i włączono strażnika")
        if (!app.root.isRoot()) return ActionResult(false, "Brak roota. Nadaj uprawnienie w Magisku i powtórz")
        app.settings.update { it.copy(tuneAfterBoot = false, levelTestedAt = 0, levelTriedAt = 0) }
        needsReboot.value = false
        val lines = mutableListOf<String>()

        progress("Zabezpieczam serwer przed zamykaniem…")
        lines += protectServer()

        progress("Ustawiam uprawnienia do pracy w tle…")
        lines += if (allowBackground()) "✓ Praca w tle bez ograniczeń" else "! Nie udało się zdjąć wszystkich ograniczeń pracy w tle"

        progress("Szukam innych programów od ładowania…")
        val stuck = disableRivals(lines)

        progress("Włączam ładowanie…")
        app.learnCurrentSign()
        app.guard.shutdown()
        val outcome = app.guard.exclusive { testNodes(lines, progress) }

        app.settings.update { it.copy(guardEnabled = true, manualOverride = ManualOverride.AUTO, backendMode = BackendMode.AUTO) }
        BatteryGuardService.sync(context)
        val cfg = app.settings.settings.value.guard.normalized()
        lines += "✓ Strażnik włączony, progi ${cfg.startPercent}–${cfg.stopPercent}%"
        if (outcome == Outcome.OK && app.settings.settings.value.levelTestedAt == 0L) {
            lines += "→ Przy tak pełnej baterii wynik jest niepewny. Gdy spadnie do ${LevelTest.MAX_PERCENT}%, test powtórzy się sam"
        }

        needsReboot.value = outcome == Outcome.NO_POWER || stuck
        if (needsReboot.value) lines += "→ Uruchom telefon ponownie przyciskiem poniżej, test dokończy się sam"
        return ActionResult(outcome == Outcome.OK && !stuck, save(lines))
    }

    /** Ten sam test przełączników, ale przy niepełnej baterii, gdy pomiar prądu jest jednoznaczny. Uruchamia go strażnik. */
    suspend fun levelTest() {
        app.settings.update { it.copy(levelTriedAt = System.currentTimeMillis()) }
        app.events.info(TAG, "Bateria nie jest już pełna, sprawdzam przełączniki jeszcze raz")
        val lines = mutableListOf<String>()
        app.guard.shutdown()
        app.guard.exclusive { testNodes(lines) {} }
        save(lines)
    }

    private fun save(lines: List<String>): String {
        val text = lines.joinToString("\n")
        app.settings.update { it.copy(lastTune = text) }
        lines.forEach { if (it.startsWith("!")) app.events.error(TAG, it.drop(2)) else app.events.info(TAG, it.drop(2)) }
        return text
    }

    private suspend fun protectServer(): List<String> {
        app.settings.update { it.copy(watchServer = true) }
        val server = app.server.probe() ?: return listOf("! Nie widzę Homedroida w tym telefonie, więc nie ma czego pilnować")
        val safe = app.server.protect()
        return listOf(
            if (safe) "✓ Homedroid zabezpieczony przed zamykaniem w tle" else "! System nie przyjął wszystkich zabezpieczeń Homedroida",
            when {
                !server.homedroid -> "! Homedroid nie działa, strażnik serwera uruchomi go za kilka minut"
                server.haPid == null -> "! Home Assistant nie działa. Włącz jego moduł w Homedroidzie"
                else -> "✓ Homedroid i Home Assistant działają, strażnik serwera włączony"
            },
        )
    }

    suspend fun rebootAndFinish(): ActionResult {
        app.settings.update { it.copy(tuneAfterBoot = true, guardEnabled = true) }
        app.guard.shutdown()
        return reboot("Ponowne uruchomienie, żeby dokończyć ustawianie ładowania")
    }

    suspend fun reboot(reason: String): ActionResult {
        app.events.info(TAG, reason)
        delay(2_000) // ustawienia i dziennik zapisują się w tle
        val ok = app.root.run("sync; svc power reboot || reboot").ok
        return ActionResult(ok, if (ok) "Telefon uruchamia się ponownie…" else "Nie udało się uruchomić telefonu ponownie, zrób to ręcznie")
    }

    /** Wołane po starcie systemu; ładowarka i sterowniki potrzebują chwili na rozpoczęcie pracy. */
    fun finishAfterBoot() {
        if (!app.settings.settings.value.tuneAfterBoot) return
        app.scope.launch {
            delay(60_000)
            val result = run()
            if (!result.ok) app.events.error(TAG, "Po starcie telefonu: ${result.message.lineSequence().last()}")
        }
    }

    private suspend fun allowBackground(): Boolean {
        app.homedroid.refreshInstalled()
        val names = listOfNotNull(context.packageName, app.homedroid.state.value.installed?.packageName)
        return names.map { app.root.run(backgroundCommand(it)).ok }.all { it }
    }

    /** @return `true`, gdy konflikt zniknie dopiero po ponownym uruchomieniu. */
    private suspend fun disableRivals(lines: MutableList<String>): Boolean {
        val before = Rivals.parse(app.root.run(Rivals.SCRIPT).out)
        if (before.isEmpty()) {
            lines += "✓ Żaden inny program nie steruje ładowaniem"
            app.refreshRivals()
            return false
        }
        before.forEach { app.root.run(it.disable) }
        delay(2_000)
        val after = Rivals.parse(app.root.run(Rivals.SCRIPT).out)
        app.refreshRivals()
        (before - after).forEach { lines += "✓ Wyłączono: ${it.label}" }
        // Plik blokady ACC znika dopiero przy starcie telefonu, a moduł jest już wyłączony.
        if (Rival.ACC in after) lines += "! ${Rival.ACC.label} jest wyłączony, ale przestanie działać po ponownym uruchomieniu"
        if (Rival.LINEAGE in after) lines += "! ${Rival.LINEAGE.label}: ${Rival.LINEAGE.advice}"
        return Rival.ACC in after
    }

    private enum class Outcome { OK, NO_POWER, NO_NODE, SKIPPED }

    private suspend fun testNodes(lines: MutableList<String>, progress: (String) -> Unit): Outcome {
        app.sysfs.allOn()
        var reading = app.batteryReader.read()
        for (i in 1..POWER_WAIT_S) {
            if (reading.plugged && !reading.discharging) break
            delay(1_000)
            reading = app.batteryReader.read()
        }
        val now = "${reading.percent ?: "?"}%, ${reading.currentMa} mA"
        if (!reading.plugged) {
            lines += "! Ładowarka nie jest podłączona albo nie daje prądu ($now). Podłącz ją i powtórz"
            return Outcome.SKIPPED
        }
        if (reading.discharging) {
            lines += "! Ładowarka jest podłączona, ale telefon pracuje na baterii ($now)"
            return Outcome.NO_POWER
        }
        lines += "✓ Zasilanie działa ($now)"
        if ((reading.percent ?: 0) < MIN_PERCENT) {
            lines += "! Bateria poniżej $MIN_PERCENT%: najpierw niech się naładuje, potem powtórz test"
            return Outcome.SKIPPED
        }
        val tests = app.sysfs.probe(leavePaused = false, retryBad = true, all = true, cycles = CYCLES, onProgress = progress)
        // Wcześniejsza nieudana pauza wstrzymałaby strażnika na 10 minut, a wybór jest już nowy.
        app.chargeController.forgetFailures()
        tests.forEach { lines += "${if (it.works) "✓" else "!"} ${it.node.path.substringAfterLast('/')}: ${it.detail}" }
        val chosen = app.settings.settings.value.sysfsNode?.takeIf { id -> tests.any { it.works && it.node.id == id } }
        if (chosen != null) {
            val base = tests.first { it.node.id == chosen }.baseMa
            if ((reading.percent ?: 100) <= LevelTest.MAX_PERCENT || base >= LevelTest.CLEAR_MA) app.settings.update { it.copy(levelTestedAt = System.currentTimeMillis()) }
            lines += "✓ Wybrany przełącznik: ${chosen.substringAfterLast('/')} ($CYCLES razy wyłączył i włączył)"
            return Outcome.OK
        }
        lines += "! Żaden przełącznik nie jest pewny, więc telefon będzie ładował się do 100%"
        return if (app.batteryReader.read().discharging) Outcome.NO_POWER else Outcome.NO_NODE
    }

    companion object {
        const val TAG = "Ustawianie ładowania"
        private const val POWER_WAIT_S = 45
        private const val MIN_PERCENT = 20
        private const val CYCLES = 2

        fun backgroundCommand(name: String): String {
            val p = shQuote(name)
            // Uprawnienie do powiadomień istnieje od Androida 13, więc jego brak nie jest błędem.
            return "pm grant $p android.permission.POST_NOTIFICATIONS 2>/dev/null; cmd appops set $p RUN_ANY_IN_BACKGROUND allow && dumpsys deviceidle whitelist +$p"
        }
    }
}

/** Kiedy strażnik ma sam sprawdzić sprzęt. */
object LevelTest {
    /** Powyżej ładowarka zmniejsza prąd i wyniki testu bywają przypadkowe. */
    const val MAX_PERCENT = 90
    /** Tak duży prąd ładowania dowodzi, że bateria nie jest pełna, cokolwiek pokazują procenty. */
    const val CLEAR_MA = 700
    private const val MIN_PERCENT = 45
    private const val RETRY_MS = 6 * 3_600_000L
    private const val REHEARSE_MS = 24 * 3_600_000L
    private const val REHEARSE_FAILED_MS = 3_600_000L

    private fun ready(status: GuardStatus, s: AppSettings): Boolean {
        val r = status.reading ?: return false
        return s.guardEnabled && !s.dryRun && r.plugged && s.manualOverride == ManualOverride.AUTO && status.state.phase != GuardPhase.PAUSED_HOT &&
            ((r.percent ?: 0) in MIN_PERCENT..MAX_PERCENT || VoltageCheck.percentTooHigh(r, s.peakMv))
    }

    /** Pełny test: jeszcze się nie udał przy tym poziomie albo wybrany przełącznik został odrzucony. */
    fun due(status: GuardStatus, s: AppSettings, now: Long): Boolean =
        ready(status, s) && s.backendMode in setOf(BackendMode.AUTO, BackendMode.SYSFS) &&
            (s.levelTestedAt == 0L || s.sysfsNode == null) && now - s.levelTriedAt >= RETRY_MS

    /** Codzienna próba: krótkie ładowanie w trakcie pauzy; po nieudanej co godzinę. */
    fun rehearsalDue(status: GuardStatus, s: AppSettings, now: Long): Boolean =
        ready(status, s) && status.state.phase == GuardPhase.PAUSED_FULL && (status.paused || status.notCharging) &&
            now - maxOf(s.rehearsedAt, s.levelTestedAt) >= if (s.rehearsalOk) REHEARSE_MS else REHEARSE_FAILED_MS
}

/**
 * Ostatnia deska ratunku: gdy sterownik ładowania się zatnie, pomaga tylko restart telefonu.
 * Lepiej stracić serwer na dwie minuty niż do czasu, aż ktoś zauważy rozładowany telefon.
 */
object RebootRescue {
    const val PERCENT = 20
    /** Zacięty licznik może pokazywać 99% aż do wyłączenia telefonu; tyle ogniwo ma przy około 15%. */
    const val REST_MV = 3_700
    const val WAIT_MS = 10 * 60_000L
    const val EVERY_MS = 6 * 3_600_000L

    /** @param failingSince od kiedy strażnik bezskutecznie ponawia ładowanie; `null`, gdy wszystko działa. */
    fun due(status: GuardStatus, failingSince: Long?, lastReboot: Long, now: Long): Boolean {
        val reading = status.reading ?: return false
        val percent = reading.percent ?: return false
        // Bez napięcia z ładowarki restart nic nie da: to wyjęty kabel albo brak prądu.
        return status.notCharging && reading.plugged && (percent <= PERCENT || reading.restMv in 1..REST_MV) &&
            failingSince != null && now - failingSince >= WAIT_MS && now - lastReboot >= EVERY_MS
    }
}
