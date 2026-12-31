package app.homeserver.configurator

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.BatteryManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import app.homeserver.configurator.battery.BatteryReading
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
    override suspend fun run(command: String, timeoutSeconds: Long) = ShellResult(false, emptyList(), emptyList())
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
        scrollTo("Pierwsze kroki")
        shot("dashboard2")
        scrollTo("Serwer domowy")
        rule.onNodeWithContentDescription("Ustawienia").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Aktualizacje aplikacji").assertIsDisplayed()
        shot("settings")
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

    @Test fun `setup keeps going when a step fails`() {
        // Broker na zamkniętym porcie, HA bez odpowiedzi, telefon bez Wi-Fi: każdy krok ma wyjaśnienie, nic się nie wywraca.
        container.accounts.save(Account.MQTT, mapOf("port" to "1", "user" to "dom", "password" to "hasloTestowe"))
        container.accounts.save(Account.HA, mapOf("url" to "http://127.0.0.1:1", "token" to "tokenTestowy"))
        runBlocking { container.db.devices().upsert(listOf(device("p", Ecosystem.TASMOTA, "Pralka"), device("g", Ecosystem.TUYA, "Lampka"))) }
        open(Routes.DASHBOARD)
        scrollTo("Skonfiguruj automatycznie")
        rule.onNodeWithText("Skonfiguruj automatycznie").performClick()
        rule.onNodeWithText("Automatyczna konfiguracja").assertIsDisplayed()
        shot("setup")
        scrollTo("3. Reszta sama")
        shot("setup-run")
        rule.onNodeWithText("Skonfiguruj wszystko").performScrollTo().performClick()
        rule.waitUntil("koniec konfiguracji, a jest ${container.autoSetup.state.value}", 20_000) {
            container.autoSetup.state.value.let { !it.running && it.steps.isNotEmpty() }
        }
        val steps = container.autoSetup.state.value.steps.associateBy { it.title }
        assertTrue(steps.getValue("Mosquitto").ok == false)
        assertTrue(steps.getValue("Skan sieci").text.contains("Wi-Fi"))
        assertTrue(steps.getValue("Gniazdka Tasmota").text.contains("Mosquitto"))
        assertTrue(steps.getValue("Gosund/Tuya: 1").text.contains("Tuya Smart"))
        scrollTo("Popraw to")
        shot("setup2")
        scrollTo("Sprawdź i dodaj")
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

    @Test fun `guard report lists history without secrets`() = runBlocking {
        container.secrets.put("ha.webhook", "tajny-webhook-123")
        container.db.battery().insert(BatterySample(System.currentTimeMillis(), 37, 31f, -250, false))
        container.settings.update { it.copy(chargerPlugIp = "10.9.8.7") }
        val text = container.guardReport.build()
        assertTrue(text, listOf("== WNIOSKI", "== DIAGNOZA", "== GODZINA PO GODZINIE", "== STRAŻNIK", "== JĄDRO", "== SERWER", "37%", "webhook HA: tak", "Gniazdko Tasmota: tak").all { it in text })
        assertTrue(text, "tajny-webhook-123" !in text && "10.9.8.7" !in text)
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
        container.settings.update { it.copy(dryRun = true, guardEnabled = true, chargingSign = -1, levelTestedAt = now, rehearsedAt = now) }
        open(Routes.BATTERY)
        rule.onNodeWithText("Strażnik ładowania").assertIsDisplayed()
        shot("battery")
        scrollTo("Zdiagnozuj i skopiuj raport")
        rule.onNodeWithText("Zdiagnozuj i skopiuj raport").assertIsDisplayed()
        shot("battery-diagnosis")
        rule.waitUntil(5_000) { runCatching { scrollTo("Temperatura") }.isSuccess }
        shot("battery2")
        scrollTo("Dotknij wykresu")
        shot("battery-current")
        scrollTo("Sposób odcinania i test")
        rule.onNodeWithText("Sposób odcinania i test", substring = true).performClick()
        scrollTo("Testuj przełącznik kernela")
        rule.onNodeWithText("Testuj przełącznik kernela").performClick()
        rule.waitForIdle()
        shot("battery3")
        scrollTo("Dziennik")
    }

    @Test fun `frozen gauge shows the estimated level`() {
        val now = System.currentTimeMillis()
        runBlocking {
            for (i in 0..1400) container.db.battery().insert(BatterySample(now - (1400 - i) * 60_000L, 99, 27f, 3, false, if (i > 700) 83 else null))
        }
        val intent = Intent(Intent.ACTION_BATTERY_CHANGED)
            .putExtra(BatteryManager.EXTRA_LEVEL, 99).putExtra(BatteryManager.EXTRA_SCALE, 100)
            .putExtra(BatteryManager.EXTRA_TEMPERATURE, 273).putExtra(BatteryManager.EXTRA_VOLTAGE, 4_233)
            .putExtra(BatteryManager.EXTRA_PLUGGED, 1).putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING)
        @Suppress("DEPRECATION") ApplicationProvider.getApplicationContext<TestApp>().sendStickyBroadcast(intent)
        container.settings.update { it.copy(dryRun = true, guardEnabled = true, chargingSign = -1, peakMv = 4_471, levelTestedAt = now, rehearsedAt = now) }
        container.level.update(BatteryReading(99, 27f, charging = false, plugged = true, voltageMv = 4_233, inflowMa = 0, cellMv = 4_233), 4_471, 1)
        open(Routes.BATTERY)
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("ok. 83%")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("pokazuje błędnie 99%", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Wskaźnik baterii w telefonie się zaciął", substring = true).assertIsDisplayed()
        shot("battery-frozen")
        rule.waitUntil(5_000) { runCatching { scrollTo("Temperatura") }.isSuccess }
        rule.onNodeWithText("zmierzony)", substring = true).assertExists()
        shot("battery-frozen2")
        val report = runBlocking { container.guardReport.build() }
        assertTrue(report, "poziom: ok. 83%" in report && "99% (naprawdę ok. 83%)" in report)
    }

    @Test fun `result appears only in the section that was used`() {
        container.settings.update { it.copy(dryRun = true) }
        open(Routes.SETTINGS)
        scrollTo("Test podczerwieni")
        rule.onNodeWithText("Test podczerwieni").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("Wysłano by ramkę", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        shot("settings2")
        rule.onAllNodes(hasText("Wysłano by ramkę", substring = true)).assertCountEquals(1)
    }
}
