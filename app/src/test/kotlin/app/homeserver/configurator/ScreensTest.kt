package app.homeserver.configurator

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import app.homeserver.configurator.data.BatterySample
import app.homeserver.configurator.data.SecretStore
import app.homeserver.configurator.integrations.Account
import app.homeserver.configurator.root.RootExecutor
import app.homeserver.configurator.root.ShellResult
import app.homeserver.configurator.scan.Ecosystem
import app.homeserver.configurator.ui.AppRoot
import app.homeserver.configurator.ui.AppTheme
import app.homeserver.configurator.ui.Routes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

class MemorySecrets(vararg initial: Pair<String, String>) : SecretStore {
    private val map = mutableMapOf(*initial)
    override fun get(key: String) = map[key]
    override fun put(key: String, value: String?) { if (value.isNullOrEmpty()) map.remove(key) else map[key] = value }
    override fun all(): Map<String, String> = map.toMap()
}

private object NoRoot : RootExecutor {
    override suspend fun isRoot() = false
    override suspend fun run(command: String) = ShellResult(false, emptyList(), emptyList())
}

class TestApp : ConfiguratorApp() {
    override fun createContainer() = AppContainer(this, MemorySecrets(), NoRoot)
}

/** Otwiera każdy ekran na prawdziwym Compose; łapie awarie, których nie widać przy kompilacji. */
@RunWith(RobolectricTestRunner::class)
@Config(application = TestApp::class, sdk = [34], qualifiers = "pl-w393dp-h851dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreensTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val container get() = ApplicationProvider.getApplicationContext<TestApp>().container

    private fun open(route: String) = rule.setContent { AppTheme { AppRoot(container, route) } }

    private fun scrollTo(text: String) {
        rule.onAllNodes(hasScrollAction()).onFirst().performScrollToNode(hasText(text, substring = true))
        rule.waitForIdle()
    }

    private fun shot(name: String) {
        val dir = System.getenv("SCREENSHOT_DIR") ?: return
        rule.waitForIdle()
        val view = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        rule.runOnUiThread { view.draw(Canvas(bitmap)) }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun `wizard shows steps and can be skipped`() {
        open(Routes.WIZARD)
        rule.onNodeWithText("Krok 1: Homedroid").assertIsDisplayed()
        shot("wizard")
        scrollTo("Pomiń na razie")
        shot("wizard2")
        rule.onNodeWithText("Pomiń na razie").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Serwer domowy").assertIsDisplayed()
        assertTrue(container.settings.settings.value.wizardDone)
        shot("dashboard")
        scrollTo("Tryb Dry-Run")
        shot("dashboard2")
    }

    @Test fun `scanner lists devices and opens details`() {
        runBlocking {
            container.db.devices().upsert(
                listOf(
                    device("1", Ecosystem.TASMOTA, "Gniazdko pralka", mac = "A4:CF:12:00:11:22", ports = "80"),
                    device("2", Ecosystem.YEELIGHT, "Lampa salon"), device("3", Ecosystem.TAPO, "Kamera wejście", ports = "443,554,2020"),
                ),
            )
        }
        open(Routes.DEVICES)
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("Gniazdko pralka")).fetchSemanticsNodes().isNotEmpty() }
        shot("devices")
        rule.onNodeWithText("Gniazdko pralka").performClick()
        rule.onNodeWithText("Skonfiguruj MQTT Tasmota").assertIsDisplayed()
    }

    @Test fun `accounts list opens`() {
        open(Routes.ACCOUNTS)
        rule.onNodeWithText("Konta i logowanie").assertIsDisplayed()
        shot("accounts")
        Account.entries.forEach { scrollTo(it.label) }
    }

    @Test fun `account form shows fields`() {
        open("account/${Account.TUYA.key}")
        rule.onNodeWithText("Access ID").assertIsDisplayed()
        shot("account")
    }

    @Test fun `onboarding opens`() {
        open(Routes.ONBOARDING)
        rule.onNodeWithText("Dodawanie do Home Assistanta").assertIsDisplayed()
        shot("onboarding")
    }

    @Test fun `battery shows history chart`() {
        val now = System.currentTimeMillis()
        runBlocking {
            for (i in 0..1200) {
                val phase = i % 600
                val percent = if (phase < 200) 40 + phase * 30 / 200 else 70 - (phase - 200) * 30 / 400
                container.db.battery().insert(BatterySample(now - (1200 - i) * 60_000L, percent, 30f + percent / 10f, 800, phase < 200))
            }
        }
        container.settings.update { it.copy(dryRun = true) }
        open(Routes.BATTERY)
        rule.onNodeWithText("Bateria i ustawienia").assertIsDisplayed()
        shot("battery")
        rule.waitUntil(5_000) { runCatching { scrollTo("Temperatura") }.isSuccess }
        shot("battery2")
        scrollTo("Dziennik")
    }
}
