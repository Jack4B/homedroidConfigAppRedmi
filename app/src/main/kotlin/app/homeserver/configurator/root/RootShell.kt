package app.homeserver.configurator.root

import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class ShellResult(val ok: Boolean, val out: List<String>, val err: List<String>) {
    val text: String get() = (out + err).joinToString("\n").trim()
}

interface RootExecutor {
    suspend fun isRoot(): Boolean
    suspend fun run(command: String): ShellResult
}

/** Powłoka `su` przez libsu; działa z Magiskiem, KernelSU i APatch. */
class LibsuExecutor : RootExecutor {
    override suspend fun isRoot(): Boolean = withContext(Dispatchers.IO) {
        try {
            val shell = Shell.getShell()
            // Odmowa zostawia w pamięci zwykłą powłokę; zamknięcie pozwala zapytać ponownie po nadaniu roota.
            if (!shell.isRoot) shell.close()
            shell.isRoot
        } catch (_: Exception) {
            false
        }
    }

    override suspend fun run(command: String): ShellResult = withContext(Dispatchers.IO) {
        try {
            val r = Shell.cmd(command).exec()
            ShellResult(r.isSuccess, r.out.toList(), r.err.toList())
        } catch (e: Exception) {
            ShellResult(false, emptyList(), listOf(e.message ?: "Błąd powłoki"))
        }
    }

    companion object {
        fun configure() {
            Shell.enableVerboseLogging = false
            Shell.setDefaultBuilder(Shell.Builder.create().setTimeout(20))
        }
    }
}

/** Bezpieczne cytowanie argumentu dla sh. */
fun shQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
