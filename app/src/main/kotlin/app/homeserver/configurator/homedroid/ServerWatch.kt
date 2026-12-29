package app.homeserver.configurator.homedroid

import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.core.HttpText
import app.homeserver.configurator.core.Net
import app.homeserver.configurator.core.fetchText
import app.homeserver.configurator.root.RootExecutor
import app.homeserver.configurator.root.shQuote
import kotlinx.coroutines.delay
import okhttp3.Request
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException

/** [haPid] jest pusty, gdy Home Assistant nie działa: moduł jest wyłączony albo Homedroid właśnie go aktualizuje. */
data class ServerProbe(val homedroid: Boolean, val haPid: Int?, val haVersion: String?)

/** Polecenia roota dla Homedroida i jego modułu Home Assistant. */
class ServerRoot(private val root: RootExecutor, private val own: String, private val homedroid: () -> String?) {

    /** `null`, gdy nie ma roota albo Homedroida w tym telefonie. */
    suspend fun probe(): ServerProbe? {
        val pkg = homedroid() ?: return null
        if (!root.isRoot()) return null
        val p = shQuote(pkg)
        // Katalog cudzej aplikacji bywa niewidoczny z naszej przestrzeni montowania, stąd dostęp przez /proc.
        val r = root.run(
            "h=\$(pidof -s $p); echo \"homedroid=\$h\"; echo \"ha=\$(pgrep -o -f '$HASS')\"; " +
                "[ -n \"\$h\" ] && for d in /proc/\$h/root/data/data/$p/files/alpine/opt/homeassistant/lib/python3*/site-packages/homeassistant-*.dist-info; " +
                "do [ -d \"\$d\" ] && echo \"version=\$d\"; done; true",
        )
        return if (r.ok) parse(r.out) else null
    }

    suspend fun start(): Boolean {
        val pkg = homedroid() ?: return false
        return root.run("am start-foreground-service -n ${shQuote("$pkg/$SERVICE")}").ok
    }

    /**
     * Kończy proces Home Assistanta, a Homedroid uruchamia go od nowa. Najpierw grzecznie, żeby zdążył zapisać
     * bazę; wymuszenie dopiero po [GRACE_S] sekundach.
     */
    suspend fun restartHa(): ActionResult {
        val pkg = homedroid()
        if (pkg == null || !root.isRoot()) return ActionResult(false, "Potrzebny jest root i Homedroid zainstalowany w tym telefonie")
        val pids = pids()
        if (pids.isEmpty()) return ActionResult(false, "Home Assistant nie działa. Włącz jego moduł w Homedroidzie.")
        root.run("kill -TERM ${pids.joinToString(" ")}")
        // Krótkie polecenia zamiast jednego długiego: z tej samej powłoki korzysta strażnik baterii.
        repeat(GRACE_S / POLL_S) {
            delay(POLL_S * 1_000L)
            if (pids().none { it in pids }) return DONE
        }
        root.run("kill -KILL ${pids.joinToString(" ")}")
        delay(POLL_S * 1_000L)
        return if (pids().none { it in pids }) DONE else ActionResult(false, "Nie udało się zatrzymać Home Assistanta")
    }

    private suspend fun pids(): Set<Int> = root.run("pgrep -f '$HASS'").out.mapNotNull { it.trim().toIntOrNull() }.toSet()

    /**
     * Wyłącza limit procesów potomnych (Android 12+) i usypianie Homedroida oraz tej aplikacji.
     *
     * @return `true`, gdy system potwierdził odczytem, że zabezpieczenia obowiązują.
     */
    suspend fun protect(): Boolean {
        val pkg = homedroid() ?: return false
        if (!root.isRoot()) return false
        val each = listOf(pkg, own).joinToString("; ") {
            val p = shQuote(it)
            "dumpsys deviceidle whitelist +$p; cmd appops set $p RUN_ANY_IN_BACKGROUND allow; am set-standby-bucket $p active"
        }
        val check = "echo \"phantom=\$(settings get global settings_enable_monitor_phantom_procs)\"; dumpsys deviceidle whitelist | grep -F ,${shQuote(pkg)},"
        val out = root.run("settings put global settings_enable_monitor_phantom_procs false; $each; $check").out.map { it.trim() }
        return "phantom=false" in out && out.any { ",$pkg," in it }
    }

    companion object {
        /** Nawias sprawia, że wzorzec nie pasuje do powłoki, która go wykonuje. */
        private const val HASS = "/opt/homeassistant/bin/[h]ass"
        private const val SERVICE = "dev.homedroid.ServerService"
        private const val GRACE_S = 90
        private const val POLL_S = 3
        private val DONE = ActionResult(true, "Home Assistant uruchamia się ponownie. Zwykle wstaje w 1–3 minuty.")

        fun parse(out: List<String>): ServerProbe {
            fun value(key: String) = out.firstOrNull { it.startsWith("$key=") }?.substringAfter('=')?.trim()?.ifEmpty { null }
            return ServerProbe(
                value("homedroid") != null, value("ha")?.toIntOrNull(),
                value("version")?.substringAfterLast("homeassistant-")?.removeSuffix(".dist-info"),
            )
        }

        /** Każda odpowiedź, nawet błąd protokołu, znaczy że HA żyje; zawieszony milczy albo odmawia połączenia. */
        suspend fun haAnswers(port: Int): Boolean = try {
            val answer: HttpText = Net.lanHttp.fetchText(Request.Builder().url("http://127.0.0.1:$port/manifest.json").build())
            answer.code > 0
        } catch (_: InterruptedIOException) {
            false
        } catch (_: ConnectException) {
            false
        } catch (_: IOException) {
            true
        }
    }
}

/**
 * Pilnuje, żeby Homedroid i Home Assistant działały. Homedroid sam wznawia moduł, który się zakończył, więc tu
 * zostają trzy przypadki: zniknął cały Homedroid, HA wisi albo HA działa na bibliotekach podmienionych w trakcie
 * pierwszego startu po aktualizacji.
 */
class ServerWatch(
    private val probe: suspend () -> ServerProbe?,
    private val haAnswers: suspend () -> Boolean,
    private val start: suspend () -> Boolean,
    private val restartHa: suspend () -> ActionResult,
    private val knownVersion: () -> String?,
    private val saveVersion: (String) -> Unit,
    private val log: (String, Boolean) -> Unit,
    private val now: () -> Long,
) {
    private var goneSince: Long? = null
    private var startedAt: Long? = null
    private var pid: Int? = null
    private var pidSince = 0L
    private var answered = false
    private var silentSince: Long? = null
    private var restartedAt: Long? = null

    suspend fun check() {
        val p = probe() ?: return
        val time = now()
        if (!p.homedroid) return homedroidGone(time)
        if (goneSince != null) {
            if (startedAt != null) log("Homedroid znowu działa", false)
            goneSince = null
            startedAt = null
        }
        if (p.haPid == null) {
            pid = null
            return
        }
        if (p.haPid != pid) {
            pid = p.haPid
            pidSince = time
            answered = false
            silentSince = null
        }
        if (haAnswers()) {
            answered = true
            silentSince = null
            afterUpdate(p.haVersion, time)
        } else {
            val since = silentSince ?: time.also { silentSince = it }
            // Pierwszy start po aktualizacji długo pobiera biblioteki, zanim otworzy port.
            val limit = if (answered) HANG_MS else FIRST_START_MS
            if (time - since >= limit) restart("Home Assistant nie odpowiada od ${(time - since) / 60_000} min, uruchamiam go ponownie", true, time)
        }
    }

    private suspend fun homedroidGone(time: Long) {
        val since = goneSince ?: time.also { goneSince = it }
        // Android zwykle sam przywraca usługę, a po aktualizacji Homedroid wstaje własnym odbiornikiem.
        if (time - since < GONE_MS || startedAt.let { it != null && time - it < RETRY_MS }) return
        startedAt = time
        log("Homedroid nie działa, uruchamiam go", true)
        if (!start()) log("System odmówił uruchomienia Homedroida", true)
    }

    private suspend fun afterUpdate(version: String?, time: Long) {
        if (version == null || version == knownVersion()) return
        if (knownVersion() == null) return saveVersion(version)
        if (time - pidSince < SETTLE_MS) return
        if (restart("Home Assistant zaktualizował się do $version. Uruchamiam go drugi raz, żeby wczytał właściwe biblioteki", false, time)) {
            saveVersion(version)
        }
    }

    private suspend fun restart(reason: String, error: Boolean, time: Long): Boolean {
        if (restartedAt.let { it != null && time - it < RESTART_GAP_MS }) return false
        restartedAt = time
        log(reason, error)
        val result = restartHa()
        if (!result.ok) log(result.message, true)
        return result.ok
    }

    companion object {
        const val GONE_MS = 3 * 60_000L
        const val RETRY_MS = 10 * 60_000L
        const val HANG_MS = 10 * 60_000L
        const val FIRST_START_MS = 30 * 60_000L
        const val SETTLE_MS = 10 * 60_000L
        const val RESTART_GAP_MS = 60 * 60_000L
    }
}
