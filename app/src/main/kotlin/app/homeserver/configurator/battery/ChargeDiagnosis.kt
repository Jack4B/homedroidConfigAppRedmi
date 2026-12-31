package app.homeserver.configurator.battery

import app.homeserver.configurator.AppContainer
import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.data.BatterySample
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Jeden pomiar obiema drogami: przez Androida i wprost z układu pomiarowego baterii. */
data class Gauge(val reading: BatteryReading, val cell: Cell?) {
    /** Plus ładuje. Pomiar na żywo ma pierwszeństwo, bo Android podaje na begonia liczby sprzed kilku minut. */
    val flowMa: Int? get() = cell?.flowMa ?: reading.inflowMa

    override fun toString(): String {
        val live = cell?.let { "${signed(it.flowMa)} mA, ${it.restMv} mV" } ?: "brak pomiaru na żywo"
        val status = when {
            reading.full -> "pełna"
            reading.charging -> "ładuje"
            reading.discharging -> "na baterii"
            else -> "nie ładuje"
        }
        return "$live (Android: ${signed(reading.inflowMa ?: reading.currentMa)} mA, ${reading.voltageMv} mV, $status)"
    }
}

data class NodeStep(val node: ChargeNode, val off: Gauge, val on: Gauge)

internal fun signed(ma: Int) = if (ma > 0) "+$ma" else "$ma"

/** Wnioski z samych pomiarów, bez dotykania telefonu. */
object ChargeInsight {
    private const val MAX_GAP_MS = 10 * 60_000L
    private const val MIN_SAMPLES = 60
    private const val MAH_PER_PERCENT = 40.0
    /** Tyle średnio płynie przez baterię, która odpoczywa. */
    private const val REST_MA = 30
    /** Różnica między prądem a poziomem, której nie tłumaczy już niedokładność pomiaru. */
    private const val MISMATCH = 10
    private const val STUCK_MV = 80

    fun flow(s: BatterySample, sign: Int): Int? = s.liveMa ?: CurrentSign.inflow(s.currentMa, sign)

    /** Ładunek, który przepłynął przez baterię, w mAh; przerwy w zapisach są pomijane. */
    fun chargeMah(samples: List<BatterySample>, sign: Int): Double = samples.zipWithNext().sumOf { (a, b) ->
        val gap = b.timestamp - a.timestamp
        if (gap > MAX_GAP_MS) 0.0 else (flow(b, sign) ?: 0) * gap / 3_600_000.0
    }

    fun history(samples: List<BatterySample>, sign: Int, stop: Int): List<String> {
        if (samples.size < MIN_SAMPLES) return listOf("? Za mało zapisów, żeby ocenić ostatnią dobę (${samples.size})")
        val out = mutableListOf<String>()
        val levels = samples.map { it.level }
        val low = levels.min()
        val high = levels.max()
        val change = levels.last() - levels.first()
        val flows = samples.mapNotNull { flow(it, sign) }
        val average = if (flows.isEmpty()) null else flows.average().roundToInt()
        val span = if (low == high) "$low%" else "$low-$high%"
        out += when {
            average == null -> "? Poziom: $span. Kierunek prądu jeszcze nieznany"
            high - low <= 3 && abs(average) < REST_MA -> "✓ Bateria była trzymana na $span. Średni prąd ${signed(average)} mA, więc telefon żył z ładowarki, a bateria odpoczywała"
            average >= REST_MA && low >= stop -> "! Bateria była na $span i nadal przyjmowała średnio ${signed(average)} mA, a próg to $stop%"
            else -> "→ Poziom: $span, średni prąd ${signed(average)} mA"
        }
        if (average != null) {
            val expected = (chargeMah(samples, sign) / MAH_PER_PERCENT).roundToInt()
            // Na krańcach poziom nie ma dokąd rosnąć ani spadać, więc różnica niczego tam nie dowodzi.
            if (abs(expected - change) >= MISMATCH && high < 97 && low > 3) {
                out += "! Z prądu wychodzi zmiana o ${signed(expected)} punktów, a poziom zmienił się o ${signed(change)}. Któryś odczyt jest zły"
            }
        }
        val rest = samples.mapNotNull { it.restMv }
        if (rest.size >= MIN_SAMPLES) {
            // Krańcowe pomiary bywają przypadkowe, dlatego bez skrajnych 5%.
            val sorted = rest.sorted().let { it.subList(it.size / 20, it.size - it.size / 20) }
            val spread = sorted.last() - sorted.first()
            if (high - low <= 2 && spread >= STUCK_MV) out += "! Napięcie zmieniło się o $spread mV, a pokazywany poziom stał. Liczenie poziomu się zacięło"
        }
        val phone = samples.map { it.percent }.distinct()
        if (samples.any { it.realPercent != null } && phone.size == 1) out += "→ Wskaźnik telefonu stał przez cały czas na ${phone.single()}%"
        return out
    }

    fun nodes(base: Gauge, steps: List<NodeStep>): List<String> {
        val flow = base.flowMa
        if (steps.isEmpty()) return listOf("! Jądro nie ma żadnego znanego przełącznika ładowania")
        if (flow == null || flow < CurrentSign.MIN_MA) {
            return listOf("? Przy włączonym ładowaniu bateria nie przyjmowała prądu (${flow?.let(::signed) ?: "brak pomiaru"} mA), więc przełączników nie da się teraz ocenić")
        }
        return steps.map { s ->
            val off = s.off.flowMa ?: 0
            val on = s.on.flowMa ?: 0
            val name = s.node.path.substringAfterLast('/')
            val back = on >= maxOf(CurrentSign.MIN_MA, flow / 5)
            when {
                off >= maxOf(CurrentSign.MIN_MA, flow / 5) -> "! $name nie zatrzymuje ładowania"
                !back -> "! $name zatrzymuje, ale nie wznawia"
                off <= -CurrentSign.MIN_MA -> "✓ $name działa i przełącza telefon na baterię"
                else -> "✓ $name działa, bateria odpoczywa"
            }
        }
    }

    /** Godzina po godzinie: zwięźle, bo raport trzeba wkleić z telefonu. */
    fun hourly(samples: List<BatterySample>, sign: Int): List<String> {
        val time = SimpleDateFormat("d.MM HH:00", Locale.ROOT)
        return samples.groupBy { it.timestamp / 3_600_000L }.values.map { part ->
            val levels = part.map { it.level }
            val flows = part.mapNotNull { flow(it, sign) }
            val current = if (flows.isEmpty()) "?" else "${signed(flows.average().roundToInt())} mA (${signed(flows.min())}…${signed(flows.max())})"
            val mv = part.mapNotNull { it.restMv }.let { if (it.isEmpty()) "" else " | ${it.average().roundToInt()} mV" }
            val phases = part.mapNotNull { it.phase }.distinct().joinToString(", ").ifEmpty { "" }
            "${time.format(Date(part.first().timestamp))}  ${levels.first()}→${levels.last()}% | tel. ${part.last().percent}% | $current$mv | ${part.last().temperature}°C" +
                (if (phases.isEmpty()) "" else " | $phases") + (if (part.size < 50) " | zapisów ${part.size}" else "")
        }
    }
}

/**
 * Diagnoza na żądanie. Patrzy, czy ktoś inny nie rusza przełączników, a potem mierzy skutek każdego z nich.
 * Niczego nie wybiera ani nie odrzuca i zostawia przełączniki tak, jak je zastała.
 */
class ChargeDiagnosis(private val app: AppContainer) {
    private val time = SimpleDateFormat("d.MM HH:mm", Locale.ROOT)

    suspend fun run(progress: (String) -> Unit = {}): ActionResult {
        val s = app.settings.settings.value
        if (s.dryRun) return ActionResult(true, "[DRY-RUN] Zmierzono by prąd baterii przy każdym przełączniku")
        if (!app.root.isRoot()) return ActionResult(false, "Brak roota. Nadaj uprawnienie w Magisku i powtórz")
        app.learnCurrentSign()
        val lines = mutableListOf("Zrobiona ${time.format(Date(System.currentTimeMillis()))}")

        progress("Patrzę przez 30 sekund, czy coś innego nie steruje ładowaniem…")
        val first = app.sysfs.states()
        var last = first
        val found = gauge()
        repeat(WATCH_ROUNDS) {
            delay(WATCH_MS)
            val now = app.sysfs.states()
            changes(last, now).forEach { lines += "! W trakcie patrzenia: $it" }
            last = now
        }
        lines += "Zastane: $found"
        lines += "Przełączniki: " + first.entries.joinToString { "${it.key.substringAfterLast('/')}=${if (it.value) "ładuj" else "STOP"}" }.ifEmpty { "nie odczytano" }

        if (!found.reading.plugged) {
            lines += "! Ładowarka nie jest podłączona, więc przełączników nie sprawdzono"
            return save(lines, false)
        }
        // Własną pauzę strażnik założy ponownie sam; cudzą trzeba odtworzyć.
        if (s.guardEnabled) app.guard.shutdown()
        val (base, steps) = app.guard.exclusive { app.sysfs.survey(keepPauses = !s.guardEnabled, measure = ::gauge, onProgress = progress) }
        // Od razu z powrotem na pauzę, żeby raport pokazał zwykły stan, a nie skutek testu.
        if (s.guardEnabled) app.guardStatus.value = app.guard.tick().copy(haOnline = app.guardStatus.value.haOnline)
        lines += "Ładowanie włączone: $base"
        steps.forEach {
            lines += "${it.node.path.substringAfterLast('/')} STOP: ${it.off}"
            lines += "${it.node.path.substringAfterLast('/')} ładuj: ${it.on}"
        }
        lines += ChargeInsight.nodes(base, steps)
        return save(lines, true)
    }

    private fun save(lines: List<String>, ok: Boolean): ActionResult {
        val text = lines.joinToString("\n")
        app.settings.update { it.copy(lastDiagnosis = text) }
        return ActionResult(ok, lines.filter { it.startsWith("!") || it.startsWith("✓") || it.startsWith("?") }.joinToString("\n").ifEmpty { "Gotowe" })
    }

    private suspend fun gauge(): Gauge {
        val cells = List(SAMPLES) { CellProbe.read(app.root).also { delay(700) } }.filterNotNull()
        // Środkowa próbka według prądu: pojedynczy skok poboru nie zmienia wyniku.
        return Gauge(app.batteryReader.read(), cells.sortedBy { it.flowMa }.getOrNull(cells.size / 2))
    }

    companion object {
        private const val WATCH_ROUNDS = 6
        private const val WATCH_MS = 5_000L
        private const val SAMPLES = 3

        fun changes(before: Map<String, Boolean>, after: Map<String, Boolean>): List<String> = after.mapNotNull { (path, on) ->
            val old = before[path] ?: return@mapNotNull null
            if (old == on) null else "${path.substringAfterLast('/')}: ${if (on) "STOP → ładuj" else "ładuj → STOP"}"
        }
    }
}
