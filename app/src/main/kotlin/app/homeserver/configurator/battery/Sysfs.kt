package app.homeserver.configurator.battery

import app.homeserver.configurator.data.SettingsStore
import app.homeserver.configurator.root.RootExecutor
import app.homeserver.configurator.root.shQuote
import kotlinx.coroutines.delay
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
        // procfs sterownika MediaTek: "<x> 1" wyłącza prąd ładowania
        ChargeNode("/proc/mtk_battery_cmd/current_cmd", "0 0", "0 1"),
        ChargeNode("/sys/devices/platform/charger/bypass_charger", "0", "1"),
        ChargeNode("/sys/devices/platform/charger/tran_aichg_disable_charger", "0", "1"),
        ChargeNode("/sys/devices/platform/battery/disable_charger", "0", "1"),
        ChargeNode("/sys/devices/platform/mtk_charger/disable_charger", "0", "1"),
        ChargeNode("$PS/mtk-master-charger/charging_enabled", "1", "0"),
        ChargeNode("$PS/battery/charge_disabled", "0", "1"),
        ChargeNode("$PS/battery/input_suspend", "0", "1"),
        ChargeNode("$PS/usb/input_suspend", "0", "1"),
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
        if (!after.charging) return true
        val base = before.currentMa
        if (!before.charging || abs(base) < 100) return false
        val reversed = after.currentMa != 0 && (after.currentMa > 0) != (base > 0)
        return reversed || abs(after.currentMa) < abs(base) * 0.15
    }
}

data class NodeTest(val node: ChargeNode, val stopped: Boolean, val detail: String)

class SysfsBackend(
    private val root: RootExecutor,
    private val settings: SettingsStore,
    private val read: () -> BatteryReading,
    private val log: (String, Boolean) -> Unit,
) : ChargeBackend {
    override val id = BackendId.SYSFS

    override suspend fun isAvailable(): Boolean {
        if (!root.isRoot()) return false
        return ChargeNodes.byId(settings.settings.value.sysfsNode) != null || existing().isNotEmpty()
    }

    suspend fun existing(): List<ChargeNode> {
        val script = ChargeNodes.all.joinToString("; ") { "[ -e ${it.path} ] && echo ${it.path}" } + "; true"
        val found = root.run(script).out.map { it.trim() }.toSet()
        return ChargeNodes.all.filter { it.path in found }
    }

    override suspend fun setCharging(enabled: Boolean): Boolean {
        if (enabled) return restoreAll()
        val chosen = ChargeNodes.byId(settings.settings.value.sysfsNode)
        if (chosen != null) {
            startDeadMan()
            return write(chosen, false)
        }
        // Brak potwierdzonego węzła: znajdź go teraz, o ile telefon rzeczywiście się ładuje.
        if (!read().charging) return false
        val winner = probe(leavePaused = true).firstOrNull { it.stopped } ?: return false
        log("Potwierdzony węzeł jądra: ${winner.node.path}", false)
        startDeadMan()
        return true
    }

    /**
     * Sprawdza węzły po kolei do pierwszego działającego. Każdy nieskuteczny węzeł wraca
     * do wartości „ładuj” przed sprawdzeniem następnego.
     */
    suspend fun probe(leavePaused: Boolean, onProgress: (String) -> Unit = {}): List<NodeTest> {
        val results = mutableListOf<NodeTest>()
        for (node in existing()) {
            onProgress("Testuję ${node.path} (do $TEST_SECONDS s)…")
            val result = test(node)
            results += result
            if (result.stopped) {
                settings.update { it.copy(sysfsNode = node.id) }
                if (!leavePaused) write(node, true)
                break
            }
            write(node, true)
            delay(1_500)
        }
        return results
    }

    private suspend fun test(node: ChargeNode): NodeTest {
        val before = read()
        if (!before.charging) return NodeTest(node, false, "telefon się nie ładuje, brak punktu odniesienia")
        if (!write(node, false)) return NodeTest(node, false, "jądro odrzuciło zapis")
        var after = before
        repeat(TEST_SECONDS) {
            delay(1_000)
            after = read()
        }
        val stopped = ChargeVerdict.stopped(before, after)
        return NodeTest(node, stopped, "${before.currentMa} mA → ${after.currentMa} mA")
    }

    private suspend fun write(node: ChargeNode, enabled: Boolean): Boolean {
        if (!enabled) settings.ledger = settings.ledger.let { it.copy(touchedNodes = it.touchedNodes + node.id) }
        val value = if (enabled) node.on else node.off
        val ok = root.run("echo ${shQuote(value)} > ${node.path}").ok
        if (enabled && ok) settings.ledger = settings.ledger.let { it.copy(touchedNodes = it.touchedNodes - node.id) }
        return ok
    }

    private suspend fun restoreAll(): Boolean {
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
        return restoreAll() && sent
    }

    /** Wołane przy każdym obiegu pętli strażnika podczas pauzy. */
    suspend fun heartbeat() {
        root.run("touch $HEARTBEAT")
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
