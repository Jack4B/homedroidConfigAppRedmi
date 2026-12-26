package app.homeserver.configurator

import app.homeserver.configurator.data.AppSettings
import app.homeserver.configurator.data.BackupCrypto
import app.homeserver.configurator.data.BackupPayload
import app.homeserver.configurator.data.DeviceEntity
import app.homeserver.configurator.integrations.HaEntity
import app.homeserver.configurator.integrations.HaSnapshot
import app.homeserver.configurator.integrations.HomeAssistantClient
import app.homeserver.configurator.integrations.MqttPackets
import app.homeserver.configurator.integrations.MqttSettings
import app.homeserver.configurator.integrations.MqttTester
import app.homeserver.configurator.integrations.RtspTarget
import app.homeserver.configurator.integrations.TasmotaClient
import app.homeserver.configurator.integrations.YeelightClient
import app.homeserver.configurator.onboarding.BundleInput
import app.homeserver.configurator.onboarding.HaBundle
import app.homeserver.configurator.onboarding.HaMatcher
import app.homeserver.configurator.onboarding.HaPresence
import app.homeserver.configurator.onboarding.OnboardingReport
import app.homeserver.configurator.scan.CloudDevice
import app.homeserver.configurator.scan.DeviceMerger
import app.homeserver.configurator.scan.Ecosystem
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.ServerSocket
import kotlin.concurrent.thread

fun device(id: String, eco: Ecosystem, name: String = id, ip: String? = "192.168.1.20", mac: String? = null, ports: String = "") =
    DeviceEntity(id = id, ip = ip, mac = mac, vendor = null, name = name, model = null, detected = eco, ports = ports, protocolId = id, firstSeen = 1, lastSeen = 1)

class OnboardingTest {
    private val snapshot = HaSnapshot(
        listOf(HaEntity("switch.pralka", "Pralka", "on"), HaEntity("light.lozko", "Łóżko lampka", "off")),
        setOf("A4:CF:12:00:11:22"), setOf("tuya-1"),
    )

    @Test fun `matches by mac, identifier, name and reports missing`() {
        val m = HaMatcher.match(
            listOf(
                device("x", Ecosystem.TASMOTA, "Inna nazwa", mac = "A4:CF:12:00:11:22"),
                device("TUYA-1", Ecosystem.TUYA, "Coś"), device("y", Ecosystem.YEELIGHT, "Łóżko"), device("z", Ecosystem.TAPO, "Kamera"),
            ),
            snapshot,
        )
        assertEquals(listOf(HaPresence.PRESENT, HaPresence.PRESENT, HaPresence.LIKELY, HaPresence.MISSING), m.map { it.presence })
    }

    @Test fun `registry template output is parsed`() {
        val (macs, ids) = HomeAssistantClient.parseRegistry("C|a4:cf:12:00:11:22\nI|A4CF12001133\n\nI|BF01\n")
        assertEquals(setOf("A4:CF:12:00:11:22", "A4:CF:12:00:11:33"), macs)
        assertTrue("bf01" in ids)
    }

    private fun bundle(secrets: Boolean, vararg devices: DeviceEntity) = HaBundle.yaml(
        BundleInput(
            devices.toList(), "192.168.1.10", 18830, "switch.ladowarka", secrets, { "KLUCZ-$it" },
            { if (it.ecosystem == Ecosystem.EZVIZ) RtspTarget(it.ip!!, "/h264_stream", "admin", "KO:D@") else null }, "hak123",
        ),
    )

    @Test fun `bundle hides secrets by default`() {
        val devices = arrayOf(device("t", Ecosystem.TUYA), device("e", Ecosystem.EZVIZ, ports = "554"))
        val safe = bundle(false, *devices)
        listOf("KLUCZ-t", "KO:D@", "hak123").forEach { assertFalse(it, safe.contains(it)) }
        assertTrue(safe.contains("!secret homedroid_charger_webhook"))
        val full = bundle(true, *devices)
        assertTrue(full.contains("KLUCZ-t") && full.contains("admin:KO%3AD%40@192.168.1.20") && full.contains("\"hak123\""))
    }

    @Test fun `device name cannot inject yaml`() {
        val y = bundle(false, device("a", Ecosystem.YEELIGHT, "x\"\nautomation: evil"), device("b", Ecosystem.TASMOTA, "y\nshell_command: evil"))
        assertTrue(y.lines().none { it.startsWith("shell_command") || it.startsWith("automation: evil") })
        assertTrue(y.contains("""name: "x\" automation: evil""""))
    }

    @Test fun `bluetooth only devices get proxy advice`() {
        val d = device("blt.1", Ecosystem.XIAOMI, "Termometr", ip = null).copy(bleOnly = true)
        assertTrue(bundle(false, d).contains("ESPHome Bluetooth Proxy"))
        val report = OnboardingReport.markdown(HaMatcher.match(listOf(d.copy(name = "a|b")), snapshot), null, "dziś", true)
        assertTrue(report.contains("a\\|b") && report.contains("ESPHome Bluetooth Proxy"))
    }

    @Test fun `scan keeps user choice and follows ip change`() {
        val old = device("m", Ecosystem.TUYA, "Robot", ip = "192.168.1.5").copy(override = Ecosystem.ILIFE, fromCloud = true, firstSeen = 1)
        val merged = DeviceMerger.mergeScan(listOf(old), listOf(device("m", Ecosystem.TUYA, "Urządzenie", ip = "192.168.1.77").copy(firstSeen = 9)))
        val d = merged.upsert.single()
        assertEquals(listOf("192.168.1.77", "Robot", Ecosystem.ILIFE, 1L), listOf(d.ip, d.name, d.ecosystem, d.firstSeen))
        assertTrue(merged.delete.isEmpty())
    }

    @Test fun `cloud device replaces lan entry with same mac`() {
        val lan = device("A4:CF:12:00:11:22", Ecosystem.UNKNOWN, mac = "A4:CF:12:00:11:22").copy(protocolId = null)
        val r = DeviceMerger.mergeCloud(listOf(lan), listOf(CloudDevice("did", "Lampa", "m", "a4:cf:12:00:11:22", "83.1.2.3", null, "k", false, Ecosystem.XIAOMI)), 5)
        assertEquals(listOf(lan.id), r.delete)
        assertEquals("192.168.1.20", r.upsert.single().ip)
    }

    @Test fun `backup round trip, wrong password and tampering`() {
        val payload = BackupPayload(AppSettings(wizardDone = true), mapOf("mqtt.password" to "tajne-haslo"))
        val text = BackupCrypto.encrypt(payload, "poprawne1".toCharArray())
        assertFalse(text.contains("tajne-haslo"))
        assertEquals(payload, BackupCrypto.decrypt(text, "poprawne1".toCharArray()))
        assertThrows(IllegalArgumentException::class.java) { BackupCrypto.decrypt(text, "zle-haslo".toCharArray()) }
        assertThrows(IllegalArgumentException::class.java) { BackupCrypto.decrypt("cokolwiek", "poprawne1".toCharArray()) }
        assertThrows(IllegalArgumentException::class.java) { BackupCrypto.encrypt(payload, "krotkie".toCharArray()) }
    }
}

/** Klienty protokołów sprawdzane na prawdziwych gniazdach z lokalnym serwerem. */
class ClientsTest {
    @Test fun `tasmota power uses encoded command and confirms state`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"POWER":"OFF"}"""))
            server.enqueue(MockResponse().setBody("""{"POWER":"ON"}"""))
            val client = TasmotaClient(MemorySecrets("tasmota.password" to "p&1"))
            assertTrue(client.setPower("127.0.0.1:${server.port}", false))
            assertEquals("/cm?user=admin&password=p%261&cmnd=Power%20Off", server.takeRequest().path)
            assertFalse("gniazdko zgłosiło inny stan", client.setPower("127.0.0.1:${server.port}", false))
        }
    }

    private fun broker(code: Int, body: suspend (Int) -> Unit) = runBlocking {
        ServerSocket(0).use { server ->
            thread(isDaemon = true) {
                runCatching {
                    server.accept().use { s ->
                        val input = DataInputStream(s.getInputStream())
                        val (type, connect) = MqttPackets.read(input)
                        check(type == 1 && String(connect).contains("MQTT") && String(connect).contains("dom"))
                        s.getOutputStream().write(byteArrayOf(0x20, 2, 0, code.toByte()))
                        MqttPackets.read(input)
                        s.getOutputStream().write(byteArrayOf(0x90.toByte(), 3, 0, 1, 0))
                        val (_, publish) = MqttPackets.read(input)
                        s.getOutputStream().write(byteArrayOf(0x30, publish.size.toByte()) + publish)
                        MqttPackets.read(input)
                    }
                }
            }
            body(server.localPort)
        }
    }

    @Test fun `mqtt login and echo`() = broker(0) { port ->
        val r = MqttTester().test(MqttSettings("127.0.0.1", port, "dom", "x"))
        assertTrue(r.message, r.ok)
    }

    @Test fun `mqtt bad credentials`() = broker(5) { port ->
        val r = MqttTester().test(MqttSettings("127.0.0.1", port, "dom", "x"))
        assertTrue(!r.ok && r.message.contains("odrzucił"))
    }

    @Test fun `yeelight skips notifications before the reply`() = runBlocking {
        ServerSocket(0).use { server ->
            thread(isDaemon = true) {
                runCatching {
                    server.accept().use { s ->
                        s.getInputStream().bufferedReader().readLine()
                        s.getOutputStream().write("{\"method\":\"props\",\"params\":{\"power\":\"off\"}}\r\n{\"id\":1,\"result\":[\"on\",\"42\"]}\r\n".toByteArray())
                        Thread.sleep(500)
                    }
                }
            }
            val state = YeelightClient(server.localPort).state("127.0.0.1")
            assertTrue(state.on && state.brightness == 42)
        }
    }
}
