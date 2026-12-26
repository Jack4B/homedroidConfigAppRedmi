package app.homeserver.configurator

import app.homeserver.configurator.core.Net
import app.homeserver.configurator.core.hexToBytes
import app.homeserver.configurator.core.toHex
import app.homeserver.configurator.integrations.HaFlowResult
import app.homeserver.configurator.integrations.HomeAssistantClient
import app.homeserver.configurator.integrations.MiioClient
import app.homeserver.configurator.integrations.MiioFrame
import app.homeserver.configurator.integrations.MqttSettings
import app.homeserver.configurator.integrations.TasmotaClient
import app.homeserver.configurator.integrations.TasmotaStatus
import app.homeserver.configurator.onboarding.AutoSetup
import app.homeserver.configurator.scan.Evidence
import app.homeserver.configurator.scan.LanScanner
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.concurrent.thread

private fun server(answer: (RecordedRequest) -> MockResponse) = MockWebServer().apply {
    dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest) = answer(request)
    }
    start()
}

class TasmotaDiscoveryTest {
    private var web: MockWebServer? = null

    @After fun stop() { web?.shutdown() }

    private fun status(answer: (cmnd: String?, r: RecordedRequest) -> MockResponse): TasmotaStatus? {
        val s = server { answer(it.requestUrl?.queryParameter("cmnd"), it) }.also { web = it }
        return runBlocking { TasmotaClient(MemorySecrets()).status("127.0.0.1:${s.port}") }
    }

    private val full = """{"Status":{"DeviceName":"Pralka"},"StatusNET":{"Mac":"A4:CF:12:00:11:22"},""" +
        """"StatusMQT":{"MqttHost":"192.168.1.10","MqttPort":18830,"MqttUser":"dom","MqttCount":1}}"""

    @Test fun `plug that demands referer is recognised`() {
        val s = status { _, r ->
            if (r.getHeader("Referer") == "http://127.0.0.1/") MockResponse().setBody(full) else MockResponse()
        }
        assertEquals("Pralka", s?.name)
        val wanted = MqttSettings("192.168.1.10", 18830, "dom", "x")
        assertTrue(s!!.usesBroker(wanted))
        assertTrue(!s.usesBroker(wanted.copy(host = "192.168.1.11")))
        assertTrue(!s.copy(mqttConnections = 0).usesBroker(wanted))
    }

    @Test fun `truncated status 0 is read in parts`() {
        val s = status { cmnd, _ ->
            MockResponse().setBody(
                when (cmnd) {
                    "Status 0" -> """{"Status":{"DeviceName":"Pra"""
                    "Status" -> """{"Status":{"FriendlyName":["Stara"]}}"""
                    "Status 5" -> """{"StatusNET":{"Mac":"A4:CF:12:00:11:33"}}"""
                    "Status 11" -> """{"StatusSTS":{"POWER":"ON"}}"""
                    else -> "{}"
                },
            )
        }
        assertEquals("Stara", s?.name)
        assertEquals("A4:CF:12:00:11:33", s?.mac)
        assertEquals(true, s?.power)
    }

    @Test fun `silent api is still tasmota when its page says so`() {
        val s = status { cmnd, _ -> MockResponse().setBody(if (cmnd == null) "<a>Tasmota 14 by Theo Arends</a>" else "") }
        assertEquals(TasmotaStatus.BARE, s)
        web?.shutdown()
        assertNull(status { cmnd, _ -> MockResponse().setBody(if (cmnd == null) "<h1>Router</h1>" else "") })
    }

    @Test fun `password is reported as locked`() = assertTrue(
        status { _, _ -> MockResponse().setResponseCode(401).setBody("""{"WARNING":"Need user=<username>&password=<password>"}""") }!!.locked,
    )

    @Test fun `accepts address in any form`() {
        val phone = "192.168.1.10"
        listOf("118", ".118", " 192.168.1.118 ", "http://192.168.1.118/", "192.168.1.118:80").forEach {
            assertEquals("192.168.1.118", Net.completeAddress(it, phone))
        }
        listOf("", "999", "abc", "192.168.1", "http://").forEach { assertNull(it, Net.completeAddress(it, phone)) }
    }

    @Test fun `every probe result says what to do`() {
        val e = Evidence("192.168.1.118")
        fun text(e: Evidence, reachable: Boolean = true, same: Boolean = true) = LanScanner.explain(e, reachable, same)
        val web = e.copy(ports = setOf(80))
        assertTrue(text(web.copy(tasmota = TasmotaStatus.LOCKED)).contains("hasłem"))
        assertTrue(text(web.copy(tasmota = TasmotaStatus.BARE)).contains("SetOption128 1"))
        assertTrue(text(web).contains("nie przedstawia się"))
        assertTrue(text(e).contains("WebServer 0"))
        assertTrue(text(e, reachable = false).contains("routerze"))
        assertTrue(text(e, reachable = false, same = false).contains("podsieci"))
    }
}

class MiioTest {
    private val token = "00112233445566778899aabbccddeeff"
    private val hello = ("21310020" + "00000000" + "01020304" + "000003e8" + "00".repeat(16)).hexToBytes()

    @Test fun `frame matches independent computation`() {
        // Policzone w Pythonie i OpenSSL z tych samych danych.
        val json = """{"id":1,"method":"set_ps","params":["cfg_lan_ctrl","1"]}"""
        assertEquals(
            "213100600000000001020304000003e9a69603bda14625f540d6f0c2a82477fba5516ec6151955dc2bb2d43e7c84c183ff525445193e3e9247526d4995e9460a19581c21401cef048e33b3e67e19a9d47a09101be5d8fed28649b0c462ad104b",
            MiioFrame.request(hello, token.hexToBytes(), json).toHex(),
        )
    }

    private fun lamp(reply: String): Pair<Int, Thread> {
        val socket = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        return socket.localPort to thread {
            socket.use {
                it.soTimeout = 5_000
                repeat(2) { i ->
                    val p = DatagramPacket(ByteArray(1024), 1024)
                    it.receive(p)
                    val out = if (i == 0) hello else MiioFrame.request(hello, token.hexToBytes(), reply)
                    it.send(DatagramPacket(out, out.size, p.socketAddress))
                }
            }
        }
    }

    @Test fun `lan control is accepted or refused with a reason`() = runBlocking {
        val (port, t) = lamp("""{"id":1,"result":["ok"]}""")
        MiioClient(port).enableYeelightLan("127.0.0.1", token)
        t.join()
        val (port2, t2) = lamp("""{"id":1,"error":{"code":-5001,"message":"unsupported"}}""")
        val e = assertThrows(IOException::class.java) { runBlocking { MiioClient(port2).enableYeelightLan("127.0.0.1", token) } }
        assertTrue(e.message!!.contains("unsupported"))
        t2.join()
    }

    @Test fun `bad token never leaves the phone`() {
        assertThrows(IOException::class.java) { runBlocking { MiioClient().enableYeelightLan("127.0.0.1", "krótki") } }
    }
}

class HaFlowTest {
    private val requests = mutableListOf<Pair<String, String>>()
    private var web: MockWebServer? = null

    @After fun stop() { web?.shutdown() }

    private fun add(domain: String, vararg replies: String): HaFlowResult {
        val queue = ArrayDeque(replies.toList())
        val s = server { r ->
            requests += "${r.method} ${r.path}" to r.body.readUtf8()
            MockResponse().setBody(if (r.method == "DELETE") "{}" else queue.removeFirst())
        }.also { web = it }
        val mqtt = MqttSettings("127.0.0.1", 18830, "dom", "sekretne-haslo")
        return runBlocking {
            HomeAssistantClient(s.url("/").toString(), "token").addIntegration(domain, AutoSetup.mqttFields(mqtt), listOf("broker", "connection"))
        }
    }

    private val basic = """{"name":"broker","required":true},{"name":"port","required":true,"default":1883},{"name":"username"},{"name":"password"}"""

    @Test fun `mqtt form with menu and nested section`() {
        val r = add(
            "mqtt",
            """{"type":"menu","flow_id":"f1","step_id":"connection","menu_options":["broker","socket"]}""",
            """{"type":"form","flow_id":"f1","errors":{},"data_schema":[$basic,{"name":"other_settings","type":"expandable","required":true,
                "schema":[{"name":"client_id"},{"name":"set_client_cert","required":true},{"name":"set_ca_cert","required":true},{"name":"transport","required":true,"default":"tcp"}]}]}""",
            """{"type":"create_entry","flow_id":"f1"}""",
        )
        assertEquals(HaFlowResult.Added, r)
        assertEquals(
            listOf(
                "POST /api/config/config_entries/flow" to """{"handler":"mqtt"}""",
                "POST /api/config/config_entries/flow/f1" to """{"next_step_id":"broker"}""",
                "POST /api/config/config_entries/flow/f1" to """{"broker":"127.0.0.1","port":18830,"username":"dom","password":"sekretne-haslo",""" +
                    """"other_settings":{"set_client_cert":false,"set_ca_cert":"off","transport":"tcp"}}""",
            ),
            requests,
        )
    }

    @Test fun `older flat mqtt form`() {
        val r = add("mqtt", """{"type":"form","flow_id":"f1","errors":null,"data_schema":[$basic]}""", """{"type":"create_entry"}""")
        assertEquals(HaFlowResult.Added, r)
        assertEquals("""{"broker":"127.0.0.1","port":18830,"username":"dom","password":"sekretne-haslo"}""", requests.last().second)
    }

    @Test fun `existing integration counts as success`() =
        assertEquals(HaFlowResult.AlreadyThere, add("tasmota", """{"type":"abort","reason":"single_instance_allowed"}"""))

    @Test fun `rejected or unknown form is closed in ha`() {
        val form = """{"type":"form","flow_id":"f9","errors":null,"data_schema":[$basic]}"""
        val rejected = add("mqtt", form, form.replace("null", """{"base":"cannot_connect"}""")) as HaFlowResult.Failed
        assertEquals("cannot_connect", rejected.code)
        assertEquals("DELETE /api/config/config_entries/flow/f9", requests.last().first)
        web?.shutdown()
        requests.clear()
        assertTrue(add("x", """{"type":"form","flow_id":"f2","data_schema":[{"name":"nowe_pole","required":true}]}""") is HaFlowResult.Failed)
        assertEquals("DELETE /api/config/config_entries/flow/f2", requests.last().first)
    }
}
