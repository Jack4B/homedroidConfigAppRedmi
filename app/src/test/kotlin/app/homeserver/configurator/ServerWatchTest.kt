package app.homeserver.configurator

import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.homedroid.ServerProbe
import app.homeserver.configurator.homedroid.ServerRoot
import app.homeserver.configurator.homedroid.ServerWatch
import app.homeserver.configurator.root.RootExecutor
import app.homeserver.configurator.root.ShellResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerWatchTest {
    private var probe: ServerProbe? = ServerProbe(true, 100, "2026.12.3")
    private var answers = true
    private var version: String? = "2026.12.3"
    private var time = 1_000_000L
    private var starts = 0
    private var restarts = 0
    private val logs = mutableListOf<String>()
    private val watch = ServerWatch(
        { probe }, { answers }, { starts++; true }, { restarts++; ActionResult(true, "") },
        { version }, { version = it }, { text, _ -> logs += text }, { time },
    )

    private suspend fun minutes(n: Int) = repeat(n) { time += 60_000; watch.check() }

    @Test fun `healthy server is left alone`() = runTest {
        minutes(600)
        assertEquals(0 to 0, starts to restarts)
        assertTrue(logs.isEmpty())
    }

    @Test fun `missing homedroid is started after a grace period and retried`() = runTest {
        minutes(5)
        probe = ServerProbe(false, null, null)
        minutes(3)
        assertEquals("aktualizacja Homedroida trwa chwilę", 0, starts)
        minutes(1)
        assertEquals(1, starts)
        minutes(10)
        assertEquals(2, starts)
        probe = ServerProbe(true, 7, "2026.12.3")
        minutes(1)
        assertEquals("Homedroid znowu działa", logs.last())
    }

    @Test fun `stopped or updating module is not touched`() = runTest {
        minutes(5)
        probe = ServerProbe(true, null, null)
        answers = false
        minutes(300)
        assertEquals(0 to 0, starts to restarts)
    }

    @Test fun `hung home assistant is restarted, at most once an hour`() = runTest {
        minutes(5)
        answers = false
        minutes(10)
        assertEquals(0, restarts)
        minutes(1)
        assertEquals(1, restarts)
        minutes(55)
        assertEquals(1, restarts)
        minutes(10)
        assertEquals(2, restarts)
    }

    @Test fun `long first start gets more time`() = runTest {
        minutes(2)
        probe = ServerProbe(true, 200, "2026.12.3")
        answers = false
        minutes(30)
        assertEquals(0, restarts)
        minutes(1)
        assertEquals(1, restarts)
    }

    @Test fun `updated home assistant gets exactly one second start`() = runTest {
        minutes(2)
        probe = ServerProbe(true, 300, "2026.12.4")
        minutes(10)
        assertEquals(0, restarts)
        minutes(1)
        assertEquals(1, restarts)
        assertEquals("2026.12.4", version)
        probe = ServerProbe(true, 301, "2026.12.4")
        minutes(300)
        assertEquals(1, restarts)
    }

    @Test fun `first run only remembers the version`() = runTest {
        version = null
        minutes(60)
        assertEquals("2026.12.3", version)
        assertEquals(0, restarts)
    }

    @Test fun `probe output is parsed`() {
        val path = "/proc/12/root/data/data/dev.homedroid/files/alpine/opt/homeassistant/lib/python3.14/site-packages/homeassistant-2026.12.4.dist-info"
        assertEquals(ServerProbe(true, 345, "2026.12.4"), ServerRoot.parse(listOf("homedroid=12", "ha=345", "version=$path")))
        assertEquals(ServerProbe(false, null, null), ServerRoot.parse(listOf("homedroid=", "ha=")))
    }

    private class Shell(private val stubborn: Boolean) : RootExecutor {
        val commands = mutableListOf<String>()
        var alive = true
        override suspend fun isRoot() = true
        override suspend fun run(command: String, timeoutSeconds: Long): ShellResult {
            commands += command
            if ("-KILL" in command || ("-TERM" in command && !stubborn)) alive = false
            // Nowy proces po restarcie ma już inny numer.
            return ShellResult(true, if ("pgrep" in command) listOf(if (alive) "41" else "99") else emptyList(), emptyList())
        }
    }

    @Test fun `restart is gentle first and forced only when needed`() = runTest {
        val gentle = Shell(false)
        assertTrue(ServerRoot(gentle, "own") { "dev.homedroid" }.restartHa().ok)
        assertFalse(gentle.commands.any { "-KILL" in it })
        val stubborn = Shell(true)
        assertTrue(ServerRoot(stubborn, "own") { "dev.homedroid" }.restartHa().ok)
        assertTrue(stubborn.commands.any { it == "kill -KILL 41" })
        assertFalse("brak Homedroida", ServerRoot(gentle, "own") { null }.restartHa().ok)
    }
}
