package app.homeserver.configurator.battery

import app.homeserver.configurator.data.SettingsStore
import app.homeserver.configurator.root.RootExecutor
import app.homeserver.configurator.root.shQuote
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs

/** Węzeł jądra sterujący ładowaniem wraz z wartościami dla obu stanów. */
data class ChargeNode(val path: String, val on: String, val off: String) {
    val id: String get() = path
}

object ChargeNodes {
    private const val PS = "/sys/class/power_supply"

    /** Kolejność ma znaczenie: najpierw węzły, które nie odcinają zasilania telefonu z ładowarki. */
    val all: List<ChargeNode> = listOf(
        ChargeNode("$PS/battery/charging_enabled", "1", "0"),
        ChargeNode("$PS/battery/battery_charging_enabled", "1", "0"),
        ChargeNode("$PS/battery/mmi_charging_enable", "1", "0"),
        ChargeNode("/sys/devices/platform/charger/bypass_charger", "0", "1"),
        ChargeNode("/sys/devices/platform/charger/tran_aichg_disable_charger", "0", "1"),
        ChargeNode("/sys/devices/platform/battery/disable_charger", "0", "1"),
        ChargeNode("/sys/devices/platform/mtk_charger/disable_charger", "0", "1"),
        ChargeNode("$PS/mtk-master-charger/charging_enabled", "1", "0"),
        ChargeNode("$PS/battery/charge_disabled", "0", "1"),
        ChargeNode("$PS/battery/input_suspend", "0", "1"),
        ChargeNode("$PS/usb/input_suspend", "0", "1"),
        // procfs sterownika MediaTek: "<x> 1" wyłącza prąd ładowania. Celowo za input_suspend, choć telefon
        // zostaje przy nim na zasilaniu: na begonia po wielu godzinach pauzy ładowanie nie wróciło.
        ChargeNode("/proc/mtk_battery_cmd/current_cmd", "0 0", "0 1"),
        ChargeNode("/proc/mtk_battery_cmd/en_power_path", "1", "0"),
    )

    fun byId(id: String?): ChargeNode? = all.firstOrNull { it.id == id }
}

object ChargeVerdict {
    /**
     * Czy ładowanie faktycznie ustało. Znak i jednostka CURRENT_NOW różnią się między jądrami,
     * dlatego porównujemy z pomiarem sprzed przełączenia, a nie z zerem.
     */
    fun stopped(before: BatteryReading, after: BatteryReading): Boolean {
        // Przy pełnej baterii prąd i tak nie płynie, więc dowodem jest dopiero praca na baterii.
        if (before.full) return after.discharging
        if (!after.charging) return true
        val base = before.currentMa
        if (!before.charging || abs(base) < 100) return false
        val reversed = after.currentMa != 0 && (after.currentMa > 0) != (base > 0)
        return reversed || abs(after.currentMa) < abs(base) * 0.15
    }

    /** Czy prąd wrócił po ponownym włączeniu. Sam status CHARGING nie wystarcza, bo bywa fałszywy. */
    fun resumed(before: BatteryReading, after: BatteryReading): Boolean = after.charging && !stopped(before, after)

    /** Bateria prawie pełna: zamiast prądu ładowania mierzymy, czy telefon przeszedł na baterię. */
    fun cutOff(before: BatteryReading, off: BatteryReading): Boolean =
        !before.discharging && off.discharging && abs(off.currentMa) >= 50

    fun backOnSupply(off: BatteryReading, on: BatteryReading): Boolean {
        val reversed = on.currentMa != 0 && (on.currentMa > 0) != (off.currentMa > 0)
        return !on.discharging && (reversed || abs(on.currentMa) <= abs(off.currentMa) / 2)
    }
}

/**
 * @property works węzeł zatrzymał ładowanie i umiał je wznowić.
 * @property rests podczas pauzy telefon bierze prąd z ładowarki, a bateria odpoczywa.
 */
data class NodeTest(val node: ChargeNode, val works: Boolean, val detail: String, val rests: Boolean = false, val baseMa: Int = 0)

class SysfsBackend(
    private val root: RootExecutor,
    private val settings: SettingsStore,
    private val read: () -> BatteryReading,
    private val log: (String, Boolean) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) : ChargeBackend {
    override val id = BackendId.SYSFS

    override suspend fun isAvailable(): Boolean {
        if (!root.isRoot()) return false
        return ChargeNodes.byId(settings.settings.value.sysfsNode) != null || usable().isNotEmpty()
    }

    suspend fun existing(): List<ChargeNode> {
        val script = ChargeNodes.all.joinToString("; ") { "[ -e ${it.path} ] && echo ${it.path}" } + "; true"
        val found = root.run(script).out.map { it.trim() }.toSet()
        return ChargeNodes.all.filter { it.path in found }
    }

    /** Czy przełączniki stoją na „ładuj”. Pomija te, których wartości nie da się rozpoznać. */
    suspend fun states(): Map<String, Boolean> {
        val script = ChargeNodes.all.joinToString("; ") { "[ -e ${it.path} ] && echo \"${it.path}=\$(cat ${it.path} 2>/dev/null)\"" } + "; true"
        val values = root.run(script).out.filter { '=' in it }.associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
        return ChargeNodes.all.mapNotNull { node ->
            when (values[node.path]) {
                node.on -> node.path to true
                node.off -> node.path to false
                else -> null
            }
        }.toMap()
    }

    /**
     * Sam pomiar do raportu: każdy przełącznik na chwilę na STOP i z powrotem. Nie zmienia wyboru ani listy odrzuconych.
     *
     * @param keepPauses odtwórz na koniec zastane STOP, bo ustawił je inny program.
     */
    suspend fun survey(keepPauses: Boolean, measure: suspend () -> Gauge, onProgress: (String) -> Unit = {}): Pair<Gauge, List<NodeStep>> {
        val nodes = existing()
        val paused = if (keepPauses) states().filterValues { !it }.keys else emptySet()
        try {
            onProgress("Mierzę prąd przy włączonym ładowaniu…")
            allOn()
            delay(SURVEY_SETTLE_MS)
            val base = measure()
            return base to nodes.mapIndexed { i, node ->
                onProgress("Sprawdzam ${node.path.substringAfterLast('/')} (${i + 1} z ${nodes.size}, około 25 s)…")
                write(node, false)
                startDeadMan()
                delay(SURVEY_SETTLE_MS)
                val off = measure()
                write(node, true)
                delay(SURVEY_SETTLE_MS)
                NodeStep(node, off, measure())
            }
        } finally {
            // Także po przerwaniu testu: telefon nie może zostać z odciętym ładowaniem.
            withContext(NonCancellable) {
                allOn()
                nodes.filter { it.path in paused }.forEach { root.run("echo ${shQuote(it.off)} > ${it.path}") }
            }
        }
    }

    private suspend fun usable() = existing().filter { it.id !in settings.settings.value.badNodes }

    override suspend fun setCharging(enabled: Boolean): Boolean {
        if (enabled) return restoreAll()
        val chosen = ChargeNodes.byId(settings.settings.value.sysfsNode)
        if (chosen != null) {
            startDeadMan()
            return write(chosen, false)
        }
        // Brak potwierdzonego węzła: znajdź go teraz, o ile telefon rzeczywiście się ładuje.
        if (!read().let { it.charging || it.full }) return false
        val winner = probe(leavePaused = true).firstOrNull { it.works } ?: return false
        log("Potwierdzony węzeł jądra: ${winner.node.path}", false)
        startDeadMan()
        return true
    }

    /**
     * Sprawdza węzły po kolei do pierwszego, który potrafi zatrzymać ładowanie i je wznowić.
     * Każdy inny wraca do wartości „ładuj” przed sprawdzeniem następnego.
     *
     * @param retryBad także węzły, które wcześniej zawiodły (test uruchomiony przez użytkownika).
     * @param all sprawdź wszystkie węzły i wybierz działający; pierwszeństwo ma ten, przy którym bateria odpoczywa.
     * @param cycles ile razy z rzędu węzeł musi zadziałać.
     */
    suspend fun probe(
        leavePaused: Boolean,
        retryBad: Boolean = false,
        all: Boolean = false,
        cycles: Int = 1,
        onProgress: (String) -> Unit = {},
    ): List<NodeTest> {
        val results = mutableListOf<NodeTest>()
        for (node in if (retryBad) existing() else usable()) {
            onProgress("Testuję ${node.path.substringAfterLast('/')} (do ${(TEST_SECONDS + RESUME_SECONDS) * cycles} s)…")
            val result = test(node, cycles)
            val first = result.works && results.none { it.works }
            results += result
            if (result.works) settings.update { it.copy(sysfsNode = if (first) node.id else it.sysfsNode, badNodes = it.badNodes - node.id) }
            if (first && !all) {
                if (leavePaused) write(node, false)
                break
            }
            delay(1_500)
        }
        // Przełącznik, który nie rozładowuje baterii, oszczędza jej ciągłej wędrówki między progami.
        results.firstOrNull { it.works && it.rests }?.let { best -> settings.update { it.copy(sysfsNode = best.node.id) } }
        return results
    }

    private suspend fun test(node: ChargeNode, cycles: Int): NodeTest {
        var result = cycle(node)
        repeat(cycles - 1) {
            if (!result.works) return result
            delay(3_000)
            result = cycle(node)
        }
        return result
    }

    private suspend fun cycle(node: ChargeNode): NodeTest {
        val before = read()
        if (!before.plugged || before.discharging) return NodeTest(node, false, "telefon nie jest zasilany z ładowarki, brak punktu odniesienia")
        // Przy małym prądzie da się jeszcze zauważyć przejście na baterię, a to potrafi tylko odcięcie zasilania.
        val strong = before.charging && abs(before.currentMa) >= MIN_BASE_MA
        fun stopped(off: BatteryReading) = if (strong) ChargeVerdict.stopped(before, off) else ChargeVerdict.cutOff(before, off)
        if (!write(node, false)) {
            write(node, true)
            return NodeTest(node, false, "jądro odrzuciło zapis")
        }
        var off = before
        repeat(TEST_SECONDS) {
            delay(1_000)
            off = read()
        }
        write(node, true)
        val detail = "${before.currentMa} mA → ${off.currentMa} mA"
        if (!stopped(off)) {
            return NodeTest(node, false, "$detail, ${if (strong) "nie zatrzymał" else "nie widać skutku przy tak pełnej baterii"}")
        }
        var on = off
        var good = 0
        for (second in 1..RESUME_SECONDS) {
            delay(1_000)
            on = read()
            val back = if (strong) ChargeVerdict.resumed(before, on) else ChargeVerdict.backOnSupply(off, on)
            // Pojedynczy dobry odczyt może być przypadkowym wahaniem poboru.
            good = if (back) good + 1 else 0
            if (good == STEADY_SECONDS) return NodeTest(node, true, "$detail → ${on.currentMa} mA", rests = abs(off.currentMa) < CurrentSign.MIN_MA, baseMa = abs(before.currentMa))
        }
        // Pełnej baterii ładowarka i tak nie doładowuje od razu, więc brak prądu nie obciąża wtedy węzła.
        val topped = (before.percent ?: 0) >= TOPPED_PERCENT
        settings.update {
            it.copy(badNodes = if (topped) it.badNodes else it.badNodes + node.id, sysfsNode = it.sysfsNode.takeIf { id -> id != node.id })
        }
        // Pozostałe węzły też na „ładuj”: test nie może zostawić telefonu bez prądu.
        root.run(forceCommand(existing(), node))
        return NodeTest(node, false, "$detail → ${on.currentMa} mA, ${if (topped) "wznowienia nie widać przy tak pełnej baterii" else "nie wznowił"}")
    }

    /** Wszystkie znane węzły na „ładuj”, także te przestawione przez inny program. */
    suspend fun allOn(): Boolean {
        val sent = root.run(forceCommand(existing(), null)).ok
        return restoreAll() && sent
    }

    private suspend fun write(node: ChargeNode, enabled: Boolean): Boolean {
        if (!enabled) settings.ledger = settings.ledger.let { it.copy(touchedNodes = it.touchedNodes + node.id) }
        val value = if (enabled) node.on else node.off
        val ok = root.run("echo ${shQuote(value)} > ${node.path}").ok
        if (enabled && ok) settings.ledger = settings.ledger.let { it.copy(touchedNodes = it.touchedNodes - node.id) }
        return ok
    }

    private suspend fun restoreAll(): Boolean {
        drain = null
        restingTicks = 0
        val ids = settings.ledger.touchedNodes + listOfNotNull(settings.settings.value.sysfsNode)
        val nodes = ids.mapNotNull(ChargeNodes::byId)
        val ok = nodes.map { write(it, true) }.all { it }
        if (ok) root.run("rm -f $HEARTBEAT")
        return ok
    }

    /**
     * Przywraca „ładuj” na wszystkich znanych węzłach, a wybrany dodatkowo przełącza wył. → wł.
     * Część sterowników wznawia ładowanie dopiero po zmianie wartości, a nie po jej powtórzeniu.
     */
    override suspend fun forceCharging(): Boolean {
        val nodes = existing()
        if (nodes.isEmpty()) return restoreAll()
        val chosen = ChargeNodes.byId(settings.settings.value.sysfsNode)?.takeIf { it in nodes }
        if (chosen != null) settings.ledger = settings.ledger.let { it.copy(touchedNodes = it.touchedNodes + chosen.id) }
        // Jedno polecenie: powłoka dokończy je i włączy ładowanie, nawet gdy aplikacja zniknie w połowie.
        val commands = forceCommand(nodes, chosen)
        val sent = root.run(commands).ok
        val restored = restoreAll()
        // Zwykłe wznowienie zawiodło mimo podłączonej ładowarki: temu węzłowi nie wolno już ufać.
        if (chosen != null && read().plugged) {
            settings.update { it.copy(sysfsNode = null, badNodes = it.badNodes + chosen.id) }
            log("${chosen.path} nie wznowił ładowania, nie będzie już używany", true)
        }
        return restored && sent
    }

    /** Drugi węzeł, wyłączony tylko po to, żeby bateria zeszła do progu STOP. */
    private var drain: ChargeNode? = null
    private var restingTicks = 0
    private var drainFailedAt: Long? = null
    /** Ile baterii ubyło podczas schodzenia i ile wolno zabrać, liczone z prądu, bo procenty potrafią się zaciąć. */
    private var drainedMah = 0.0
    private var budgetMah = 0.0
    private var drainTickAt = 0L

    /**
     * Przy niektórych węzłach telefon żyje podczas pauzy z ładowarki i bateria stoi na 100%. Wtedy na czas
     * schodzenia do [stop] szukamy drugiego węzła, który przełącza telefon na baterię. Ledger pamięta go
     * tak samo jak pierwszy, więc każde wznowienie i skrypt awaryjny włączają oba.
     *
     * Schodzenie kończy pierwszy z trzech warunków: procenty, napięcie albo zmierzony ubytek ładunku.
     */
    suspend fun descend(reading: BatteryReading, stop: Int, mayStart: Boolean) {
        val percent = reading.percent ?: return
        val floor = VoltageCheck.drainFloor(settings.settings.value.peakMv)
        drain?.let { node ->
            // Zanik pomiaru liczymy jak spory pobór, żeby limit i tak zadziałał.
            val ma = reading.inflowMa?.let { abs(it) }?.coerceIn(MIN_DRAIN_MA, MAX_DRAIN_MA) ?: MAX_DRAIN_MA
            drainedMah += ma * (now() - drainTickAt).coerceAtLeast(0) / 3_600_000.0
            drainTickAt = now()
            val why = when {
                percent <= stop -> "jest próg"
                !reading.plugged -> "ładowarka odłączona"
                reading.restMv < floor -> "napięcie spadło do ${reading.restMv} mV"
                drainedMah >= budgetMah -> "ubyło ${drainedMah.toInt()} mAh"
                else -> return
            }
            if (write(node, true)) {
                drain = null
                // Procenty stoją mimo ubytku: kolejne schodzenie zabrałoby drugie tyle.
                if (percent > stop && reading.plugged) drainFailedAt = now()
                log("Koniec schodzenia przy $percent%: $why. Telefon wraca na zasilanie z ładowarki", false)
            }
            return
        }
        val inflow = reading.inflowMa
        val resting = mayStart && reading.plugged && percent > stop + 1 && inflow != null && abs(inflow) < CurrentSign.MIN_MA &&
            reading.restMv > floor + FLOOR_MARGIN_MV
        restingTicks = if (resting) restingTicks + 1 else 0
        if (restingTicks < REST_TICKS || drainFailedAt.let { it != null && now() - it < DRAIN_RETRY_MS }) return
        restingTicks = 0
        val chosen = settings.settings.value.sysfsNode
        for (node in usable().filter { it.id != chosen }.asReversed()) {
            val sent = write(node, false)
            startDeadMan() // skrypt awaryjny musi znać także ten węzeł
            if (sent && flowsOut()) {
                drain = node
                drainFailedAt = null
                drainedMah = 0.0
                budgetMah = (percent - stop) * MAH_PER_PERCENT
                drainTickAt = now()
                log("Bateria schodzi z $percent% do $stop% (${node.path.substringAfterLast('/')})", false)
                return
            }
            write(node, true)
        }
        drainFailedAt = now()
        log("Żaden przełącznik nie obniża poziomu przy podłączonej ładowarce", true)
    }

    private suspend fun flowsOut(): Boolean {
        var good = 0
        repeat(TEST_SECONDS) {
            delay(1_000)
            good = if ((read().inflowMa ?: 0) <= -CurrentSign.MIN_MA) good + 1 else 0
            if (good == STEADY_SECONDS) return true
        }
        return false
    }

    /** Przełącznik działa tylko przy części ładowarek: po nieudanej pauzie wybieramy inny od nowa. */
    override suspend fun ineffective(): Boolean {
        if (settings.settings.value.sysfsNode == null) return false
        val restored = restoreAll()
        settings.update { it.copy(sysfsNode = null) }
        return restored
    }

    /** Węzły, które podczas tej pauzy potwierdziły odczytem, że są wyłączone. */
    private val seenOff = mutableSetOf<String>()
    private var resetLoggedAt = 0L

    /**
     * Wołane przy każdym obiegu pętli strażnika podczas pauzy. Zanik prądu albo przełożenie kabla
     * przywraca w jądrze wartość „ładuj”, czego przy pełnej baterii nie widać ani po prądzie, ani po poziomie.
     */
    suspend fun heartbeat() {
        val nodes = settings.ledger.touchedNodes.mapNotNull(ChargeNodes::byId)
        val read = nodes.joinToString("") { "; echo \"${it.path}=\$(cat ${it.path} 2>/dev/null)\"" }
        val values = root.run("touch $HEARTBEAT$read").out.associate { it.substringBefore('=') to it.substringAfter('=', "").trim() }
        seenOff.retainAll(nodes.map { it.id }.toSet())
        for (node in nodes) {
            val value = values[node.path]?.takeIf { it.isNotEmpty() } ?: continue
            // Część węzłów zawsze odczytuje się jak „ładuj”, więc liczy się tylko zmiana w trakcie pauzy.
            if (value != node.on) {
                seenOff += node.id
            } else if (node.id in seenOff) {
                write(node, false)
                if (now() - resetLoggedAt >= RESET_LOG_MS) {
                    resetLoggedAt = now()
                    log("${node.path.substringAfterLast('/')} wrócił do „ładuj” (zanik prądu lub przełożony kabel), wstrzymuję ponownie", false)
                }
            }
        }
    }

    /**
     * Wyłącznik awaryjny poza procesem aplikacji: gdy strażnik przestanie odświeżać plik
     * (crash, zabicie procesu), powłoka roota sama włącza ładowanie i kończy pracę.
     */
    private suspend fun startDeadMan() {
        val ids = settings.ledger.touchedNodes + listOfNotNull(settings.settings.value.sysfsNode)
        root.run(deadManCommand(ids.mapNotNull(ChargeNodes::byId)))
    }

    companion object {
        const val TEST_SECONDS = 10
        private const val SURVEY_SETTLE_MS = 8_000L
        const val RESUME_SECONDS = 25
        const val MIN_BASE_MA = 200
        const val STEADY_SECONDS = 3
        const val TOPPED_PERCENT = 95
        /** Minuta bez prądu: dopiero wtedy wiadomo, że poziom sam nie spadnie. */
        const val REST_TICKS = 4
        private const val DRAIN_RETRY_MS = 24 * 60 * 60_000L
        private const val MIN_DRAIN_MA = 50
        private const val MAX_DRAIN_MA = 1_000
        private const val MAH_PER_PERCENT = 40.0
        private const val FLOOR_MARGIN_MV = 40
        private const val RESET_LOG_MS = 10 * 60_000L
        private const val HEARTBEAT = "/data/local/tmp/hdconfig_guard.hb"
        private const val PID = "/data/local/tmp/hdconfig_guard.pid"
        private const val STALE_SECONDS = 180

        fun forceCommand(nodes: List<ChargeNode>, chosen: ChargeNode?): String {
            fun set(node: ChargeNode, value: String) = "echo ${shQuote(value)} > ${node.path}"
            val cycle = chosen?.let { listOf(set(it, it.off), "sleep 2", set(it, it.on)) }.orEmpty()
            // Węzły spoza wybranego bywają tylko do odczytu, więc ich błąd nie przerywa wznawiania.
            return (nodes.filter { it != chosen }.map { "${set(it, it.on)} 2>/dev/null" } + cycle + listOfNotNull("true".takeIf { chosen == null }))
                .joinToString("; ")
        }

        fun deadManCommand(nodes: List<ChargeNode>): String {
            val restore = nodes.joinToString("; ") { "echo \"${it.on}\" > ${it.path}" }.ifEmpty { "true" }
            val loop = "while [ -f $HEARTBEAT ]; do sleep 30; [ -f $HEARTBEAT ] || break; " +
                "age=\$(( \$(date +%s) - \$(stat -c %Y $HEARTBEAT) )); " +
                "if [ \$age -gt $STALE_SECONDS ]; then $restore; rm -f $HEARTBEAT; fi; done; rm -f $PID"
            return "touch $HEARTBEAT; [ -f $PID ] && kill \$(cat $PID) 2>/dev/null; " +
                "nohup setsid sh -c ${shQuote("echo \$\$ > $PID; $loop")} >/dev/null 2>&1 &"
        }
    }
}
