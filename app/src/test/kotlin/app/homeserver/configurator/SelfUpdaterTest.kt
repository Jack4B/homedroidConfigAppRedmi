package app.homeserver.configurator

import androidx.test.core.app.ApplicationProvider
import app.homeserver.configurator.core.digest
import app.homeserver.configurator.core.toHex
import app.homeserver.configurator.homedroid.ReleaseParser
import app.homeserver.configurator.root.RootExecutor
import app.homeserver.configurator.root.ShellResult
import app.homeserver.configurator.update.SelfUpdater
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(application = TestApp::class, sdk = [34])
class SelfUpdaterTest {
    private val server = MockWebServer()
    private val container = ApplicationProvider.getApplicationContext<TestApp>().container
    private val commands = mutableListOf<String>()
    private var rooted = true
    private val root = object : RootExecutor {
        override suspend fun isRoot() = rooted
        override suspend fun run(command: String, timeoutSeconds: Long): ShellResult {
            commands += command
            return ShellResult(true, emptyList(), emptyList())
        }
    }
    private var body = "apk"
    private var sum = digest("SHA-256", "apk".toByteArray()).toHex()
    private var tag: String? = "v99.0.0"

    private fun update(manual: Boolean = false) = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path!!.endsWith("/releases/latest") -> tag?.let {
                    fun asset(n: String) = """{"name":"$n","browser_download_url":"${server.url("/$n")}"}"""
                    MockResponse().setBody("""{"tag_name":"$it","assets":[${asset("homedroid-config-debug.apk")},${asset("homedroid-config-release.apk")},${asset("SHA256SUMS")}]}""")
                } ?: MockResponse().setResponseCode(404)
                request.path == "/SHA256SUMS" -> MockResponse().setBody("$sum  homedroid-config-release.apk\n")
                request.path == "/homedroid-config-release.apk" -> MockResponse().setBody(body)
                else -> MockResponse().setResponseCode(500)
            }
        }
        val context = ApplicationProvider.getApplicationContext<TestApp>()
        SelfUpdater(context, root, container.settings, container.events, OkHttpClient(), server.url("").toString().trimEnd('/')).update(manual)
    }

    @After fun stop() = server.shutdown()

    @Test fun `no release and current version change nothing`() {
        tag = null
        assertTrue(update().ok)
        tag = "v${BuildConfig.VERSION_NAME}"
        assertTrue(update().message.contains("najnowszą"))
        tag = "v0.9.0"
        assertTrue(update().message.contains("najnowszą"))
        assertTrue(commands.isEmpty())
    }

    @Test fun `corrupted download is never installed`() {
        body = "podmieniony"
        val result = update()
        assertFalse(result.ok)
        assertTrue(result.message, result.message.contains("SHA-256"))
        assertTrue(commands.isEmpty())
    }

    @Test fun `file that is not a newer build of this app is never installed`() {
        val result = update()
        assertFalse(result.ok)
        assertTrue(result.message, result.message.contains("nie jest nowszą wersją"))
        assertTrue(commands.isEmpty())
    }

    @Test fun `background update without root only reports`() {
        rooted = false
        assertTrue(update().message.contains("bez roota"))
        assertEquals("nic nie pobrano", 1, server.requestCount)
    }

    @Test fun `debug build from CI is not offered`() = assertNull(
        SelfUpdater.pickApk(ReleaseParser.parse("""{"tag_name":"v9","assets":[{"name":"homedroid-config-debug.apk","browser_download_url":"x"}]}""")),
    )

    @Test fun `install command survives a refused file and reports the end`() {
        val dir = Files.createTempDirectory("upd").toFile()
        val apk = File(dir, "it's.apk").apply { writeText("apk") }
        // Atrapa pm: odrzuca plik, przyjmuje strumień o właściwej długości.
        File(dir, "pm").apply {
            writeText("#!/bin/sh\nif [ \"\$3\" = -S ]; then [ \"\$(wc -c)\" -eq \"\$4\" ] && echo Success; else echo Failure; exit 1; fi\n")
            setExecutable(true)
        }
        val command = SelfUpdater.installCommand(apk.path, apk.length()).replace("/data/local/tmp", dir.path)
        val process = ProcessBuilder("sh", "-c", command).apply { environment()["PATH"] = "${dir.path}:${System.getenv("PATH")}" }.start()
        assertEquals(0, process.waitFor())
        val log = File(dir, "hdconfig_update.log")
        val end = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < end && !(log.exists() && "DONE" in log.readText())) Thread.sleep(20)
        assertEquals("Success\nDONE", log.readText().trim())
        assertFalse(File(dir, "hdconfig_update.apk").exists())
        dir.deleteRecursively()
    }
}
