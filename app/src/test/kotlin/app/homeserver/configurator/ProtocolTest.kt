package app.homeserver.configurator

import app.homeserver.configurator.core.Net
import app.homeserver.configurator.core.Redactor
import app.homeserver.configurator.core.hexToBytes
import app.homeserver.configurator.integrations.InfraredTester
import app.homeserver.configurator.integrations.MqttSettings
import app.homeserver.configurator.integrations.RtspAuth
import app.homeserver.configurator.integrations.TasmotaCommands
import app.homeserver.configurator.integrations.TasmotaParser
import app.homeserver.configurator.integrations.TuyaCloudClient
import app.homeserver.configurator.integrations.TuyaSigner
import app.homeserver.configurator.integrations.XiaomiCloudClient
import app.homeserver.configurator.integrations.XiaomiCrypto
import app.homeserver.configurator.scan.ArpParser
import app.homeserver.configurator.scan.DeviceClassifier
import app.homeserver.configurator.scan.Ecosystem
import app.homeserver.configurator.scan.Evidence
import app.homeserver.configurator.scan.MiioPacket
import app.homeserver.configurator.scan.OnvifInfo
import app.homeserver.configurator.scan.OuiTable
import app.homeserver.configurator.scan.TuyaInfo
import app.homeserver.configurator.scan.TuyaUdp
import app.homeserver.configurator.scan.WsDiscovery
import app.homeserver.configurator.scan.YeelightSsdp
import app.homeserver.configurator.core.AppJson
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class TasmotaTest {
    private val mqtt = MqttSettings("192.168.1.10", 18830, "dom", "hasloTestowe")

    @Test fun `builds single backlog`() = assertEquals(
        listOf("Backlog SetOption3 1; MqttHost 192.168.1.10; MqttPort 18830; MqttUser dom; MqttPassword hasloTestowe; SetOption19 0; Timezone 99"),
        TasmotaCommands.mqttSetup(mqtt),
    )

    @Test fun `password with semicolon goes separately and before restart`() {
        val c = TasmotaCommands.mqttSetup(mqtt.copy(password = "a;Reset 1"))
        assertEquals("MqttPassword a;Reset 1", c.first())
        assertFalse(c.last().contains("Reset"))
        assertEquals(2, c.size)
    }

    @Test fun `empty credentials clear the setting`() {
        val c = TasmotaCommands.mqttSetup(mqtt.copy(user = "", password = "")).single()
        assertTrue(c.contains("MqttUser 0; MqttPassword 0;"))
    }

    @Test fun `rejects loopback, bad port and line breaks`() {
        listOf(mqtt.copy(host = "127.0.0.1"), mqtt.copy(host = ""), mqtt.copy(port = 0), mqtt.copy(user = "a\nb")).forEach {
            assertThrows(IllegalArgumentException::class.java) { TasmotaCommands.mqttSetup(it) }
        }
    }

    @Test fun `parses status 0`() {
        val s = TasmotaParser.status(
            """{"Status":{"DeviceName":"Pralka","FriendlyName":["Tasmota"]},"StatusFWR":{"Version":"14.2.0(tasmota)","Hardware":"ESP8285"},
            "StatusNET":{"Hostname":"tasmota-1","Mac":"A4:CF:12:00:11:22"},"StatusMQT":{"MqttHost":"192.168.1.10","MqttPort":18830},"StatusSTS":{"POWER1":"ON"}}""",
        )!!
        assertEquals("Pralka", s.name)
        assertEquals(18830, s.mqttPort)
        assertEquals(true, s.power)
    }

    @Test fun `recognises protected device and rejects other json`() {
        assertTrue(TasmotaParser.status("""{"WARNING":"Need user=<username>&password=<password>"}""")!!.locked)
        assertNull(TasmotaParser.status("""{"foo":1}"""))
        assertNull(TasmotaParser.status("<html>router</html>"))
    }
}

class DiscoveryPacketsTest {
    private val yeelight = "HTTP/1.1 200 OK\r\nCache-Control: max-age=3600\r\nLocation: yeelight://192.168.1.239:55443\r\n" +
        "Server: POSIX UPnP/1.0 YGLC/1\r\nid: 0x000000000015243f\r\nmodel: color\r\nsupport: get_prop set_power toggle\r\npower: on\r\nbright: 100\r\nname: Salon: góra\r\n"

    @Test fun `parses yeelight response`() {
        val y = YeelightSsdp.parse(yeelight)!!
        assertEquals("192.168.1.239", y.ip)
        assertEquals(55443, y.port)
        assertEquals("Salon: góra", y.name)
        assertTrue(y.on && y.brightness == 100 && "toggle" in y.supports)
    }

    @Test fun `ignores foreign ssdp`() {
        assertNull(YeelightSsdp.parse("HTTP/1.1 200 OK\r\nLOCATION: http://192.168.1.1/desc.xml\r\nid: 1\r\n"))
        assertTrue(String(YeelightSsdp.search).contains("ST: wifi_bulb"))
    }

    private val json = """{"ip":"192.168.1.50","gwId":"bf0123456789abcdef","active":2,"encrypt":true,"productKey":"keyabc","version":"3.3"}"""

    @Test fun `parses all three tuya frame types`() {
        val expected = TuyaInfo("bf0123456789abcdef", "192.168.1.50", "keyabc", "3.3")
        assertEquals(expected, TuyaUdp.parse(TuyaUdp.frame55aa(json.toByteArray(), encrypt = false)))
        assertEquals(expected, TuyaUdp.parse(TuyaUdp.frame55aa(json.toByteArray(), encrypt = true)))
        assertEquals(expected, TuyaUdp.parse(TuyaUdp.frame6699(0x13, ByteArray(4) + json.toByteArray())))
    }

    @Test fun `corrupted tuya frames are ignored`() {
        val good = TuyaUdp.frame6699(0x13, json.toByteArray())
        good[40] = (good[40] + 1).toByte()
        assertNull(TuyaUdp.parse(good))
        assertNull(TuyaUdp.parse(ByteArray(10)))
        assertNull(TuyaUdp.parse(ByteArray(200)))
        val enc = TuyaUdp.frame55aa(json.toByteArray(), encrypt = true)
        for (n in 0 until enc.size) TuyaUdp.parse(enc.copyOf(n))
    }

    @Test fun `reads miio device id`() {
        val reply = ("2131002000000000" + "0a1b2c3d" + "00000001" + "ff".repeat(16)).hexToBytes()
        assertEquals(0x0a1b2c3dL, MiioPacket.deviceId(reply))
        assertNull("własny pakiet hello", MiioPacket.deviceId(MiioPacket.hello))
        assertEquals(32, MiioPacket.hello.size)
    }

    @Test fun `parses onvif scopes`() {
        val info = WsDiscovery.parse(
            "<ProbeMatches><d:ProbeMatch><d:Scopes>onvif://www.onvif.org/name/Tapo%20C210 onvif://www.onvif.org/hardware/C210</d:Scopes>" +
                "<d:XAddrs>http://192.168.1.60:2020/onvif/device_service</d:XAddrs></d:ProbeMatch></ProbeMatches>",
        )!!
        assertEquals("Tapo C210", info.name)
        assertEquals("http://192.168.1.60:2020/onvif/device_service", info.address)
    }

    @Test fun `parses neighbour table`() = assertEquals(
        mapOf("192.168.1.5" to "A4:CF:12:00:11:22"),
        ArpParser.parse(listOf("192.168.1.5 dev wlan0 lladdr a4:cf:12:00:11:22 REACHABLE", "192.168.1.6 dev wlan0  FAILED", "fe80::1 dev wlan0 lladdr a4:cf:12:00:11:22 STALE")),
    )
}

class ClassifierTest {
    private fun kind(e: Evidence) = DeviceClassifier.classify(e)
    private val ip = "192.168.1.9"
    private val tuya = TuyaInfo("id", ip, "k", "3.3")

    @Test fun `protocol answers beat vendor hints`() {
        assertEquals(Ecosystem.TASMOTA, kind(Evidence(ip, vendor = "Tuya", tasmota = TasmotaParser.status("""{"Status":{}}"""))))
        assertEquals(Ecosystem.TUYA, kind(Evidence(ip, vendor = "Espressif", tuya = tuya)))
        assertEquals(Ecosystem.XIAOMI, kind(Evidence(ip, vendor = "Espressif", miioId = 5)))
        assertEquals(Ecosystem.YEELIGHT, kind(Evidence(ip, miioId = 5, mdns = listOf("yeelink-light-color1_miio1 _miio._udp"))))
    }

    @Test fun `ilife on tuya is recognised by name`() =
        assertEquals(Ecosystem.ILIFE, kind(Evidence(ip, tuya = tuya, hostname = "ILIFE-A11")))

    @Test fun cameras() {
        assertEquals(Ecosystem.TAPO, kind(Evidence(ip, onvif = OnvifInfo("TP-Link", "C200", null))))
        assertEquals(Ecosystem.TAPO, kind(Evidence(ip, ports = setOf(443, 554, 2020))))
        assertEquals(Ecosystem.EZVIZ, kind(Evidence(ip, vendor = "Hikvision", ports = setOf(554))))
        assertEquals(Ecosystem.EZVIZ, kind(Evidence(ip, vendor = "EZVIZ")))
    }

    @Test fun `tp-link router is not a camera`() {
        assertEquals(Ecosystem.UNKNOWN, kind(Evidence(ip, vendor = "TP-Link", ports = setOf(80, 443), isGateway = true)))
        assertEquals(Ecosystem.TAPO, kind(Evidence(ip, vendor = "TP-Link", ports = setOf(80))))
    }

    @Test fun `espressif alone means nothing`() = assertEquals(Ecosystem.UNKNOWN, kind(Evidence(ip, vendor = "Espressif", ports = setOf(80))))

    @Test fun `oui lookup accepts any mac format`() {
        val t = OuiTable(sequenceOf("A4CF12=Espressif", "zła linia"))
        assertEquals("Espressif", t.vendor("a4-cf-12-00-11-22"))
        assertNull(t.vendor("A4CF12"))
        assertNull(t.vendor(null))
    }

    @Test fun `subnet is limited and excludes phone`() {
        assertEquals(253, Net.subnetHosts("192.168.1.10", 24).size)
        assertFalse("192.168.1.10" in Net.subnetHosts("192.168.1.10", 24))
        assertEquals("sieć /16 zawężona", 253, Net.subnetHosts("10.0.5.7", 16).size)
        assertTrue("192.168.0.1" in Net.subnetHosts("192.168.1.10", 23))
        assertTrue(Net.subnetHosts("10.0.0.1", 32).isEmpty())
    }
}

class CloudAndCameraTest {
    @Test fun `tuya signature matches independent computation`() {
        // Wartość policzona osobno w Pythonie (hmac/hashlib) według dokumentacji podpisu v2.
        assertEquals(
            TUYA_VECTOR,
            TuyaSigner.sign("id123", "sekret", "tok", 1_700_000_000_000, "nonce", "GET", "/v1.0/users/u1/devices"),
        )
    }

    @Test fun `parses tuya devices and spots ilife`() {
        val list = TuyaCloudClient.parseDevices(
            AppJson.parseToJsonElement("""[{"id":"a","name":"Lampka","local_key":"0123456789abcdef","category":"cz"},{"id":"b","name":"Robot","product_name":"ILIFE A11","category":"sd"},{"name":"bez id"}]"""),
        )
        assertEquals(listOf(Ecosystem.TUYA, Ecosystem.ILIFE), list.map { it.ecosystem })
        assertEquals("0123456789abcdef", list[0].key)
    }

    @Test fun `xiaomi rc4 matches independent computation and round trips`() {
        val key = Base64.getEncoder().encodeToString("Key".toByteArray())
        assertEquals(RC4_VECTOR, XiaomiCrypto.encrypt(key, "Plaintext"))
        assertEquals("zażółć", XiaomiCrypto.decrypt(key, XiaomiCrypto.encrypt(key, "zażółć")))
    }

    @Test fun `xiaomi nonce encodes minutes`() {
        val raw = Base64.getDecoder().decode(XiaomiCrypto.nonce(60_000L * 0x01020304, ByteArray(8)))
        assertArrayEquals(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 1, 2, 3, 4), raw)
    }

    @Test fun `xiaomi list marks bluetooth only devices`() {
        val list = XiaomiCloudClient.parseDevices(
            """{"code":0,"result":{"list":[{"did":"blt.3.abc","name":"Termometr","model":"lywsd03mmc"},{"did":"123","name":"Lampa","model":"yeelink.light.color3","localip":"192.168.1.4","token":"00112233445566778899aabbccddeeff"}]}}""",
        )
        assertEquals(listOf(true, false), list.map { it.bleOnly })
        assertEquals(Ecosystem.YEELIGHT, list[1].ecosystem)
    }

    @Test fun `only xiaomi hosts may open in login view`() {
        assertTrue(XiaomiCloudClient.isXiaomiHost("account.xiaomi.com"))
        assertFalse(XiaomiCloudClient.isXiaomiHost("evilmi.com"))
        assertFalse(XiaomiCloudClient.isXiaomiHost("xiaomi.com.evil.net"))
    }

    @Test fun `digest matches rfc 2617 example`() {
        val header = RtspAuth.digestHeader(
            """Digest realm="testrealm@host.com", qop="auth,auth-int", nonce="dcd98b7102dd2f0e8b11d0f600bfb0c093", opaque="5ccc069c403ebaf9f0171e9517f40e41"""",
            "Mufasa", "Circle Of Life", "GET", "/dir/index.html", "0a4f113b",
        )
        assertTrue(header.contains("""response="6629fae49393a05397450978507c4ef1""""))
    }

    @Test fun `nec frame has header, 32 bits and stop`() {
        val p = InfraredTester.necPattern(0, 0)
        assertEquals(2 + 64 + 1, p.size)
        assertEquals("16 jedynek z bajtów zanegowanych", 16, p.count { it == 1690 })
    }

    @Test fun `secrets never reach the log`() {
        Redactor.register("superTajneHaslo")
        val out = Redactor.clean(
            "Backlog MqttUser dom; MqttPassword abc123; x http://h/cm?user=admin&password=qwerty&cmnd=Power rtsp://admin:KODKOD@192.168.1.2:554/ superTajneHaslo Bearer eyJ.abc /api/webhook/ladowarka1",
        )
        listOf("abc123", "qwerty", "KODKOD", "superTajneHaslo", "eyJ.abc", "ladowarka1").forEach { assertFalse("$it w: $out", out.contains(it)) }
        assertTrue(out.contains("cmnd=Power") && out.contains("192.168.1.2"))
    }

    private companion object {
        const val TUYA_VECTOR = "AA6DB98FE82E82118F99C1E8B5788F779329269D168084EF6FFF6E2DD174D0A5"
        const val RC4_VECTOR = "muRmNo5+qPL1"
    }
}
