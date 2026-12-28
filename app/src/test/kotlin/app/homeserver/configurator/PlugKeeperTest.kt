package app.homeserver.configurator

import app.homeserver.configurator.core.ActionResult
import app.homeserver.configurator.data.DeviceEntity
import app.homeserver.configurator.integrations.MqttSettings
import app.homeserver.configurator.integrations.TasmotaStatus
import app.homeserver.configurator.onboarding.PlugKeeper
import app.homeserver.configurator.scan.Ecosystem
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlugKeeperTest {
    private var broker = MqttSettings("192.168.1.10", 18830, "dom", "x")
    private var works = true
    private val asked = mutableListOf<String>()
    private val fixed = mutableListOf<String>()
    private val logs = mutableListOf<String>()
    private val hosts = mutableMapOf("a" to "192.168.1.10", "b" to "192.168.1.10")
    private val offline = mutableSetOf<String>()

    private fun plug(id: String, eco: Ecosystem = Ecosystem.TASMOTA) =
        DeviceEntity(id, id, "AA:$id", null, id, null, eco, firstSeen = 0, lastSeen = 0)

    private fun state(id: String, port: Int = 18830, user: String = "dom", mac: String = "aa:$id") =
        TasmotaStatus(id, null, mac, null, null, true, hosts[id], port, user)

    private val keeper = PlugKeeper(
        { broker }, { listOf(plug("a"), plug("b"), plug("lampa", Ecosystem.YEELIGHT)) },
        { asked += it; if (it in offline) null else state(it) }, { works },
        { hosts[it.id] = broker.host; fixed += it.id; ActionResult(true, "${it.name}: ok") }, { text, _ -> logs += text },
    )

    @Test fun `plugs follow the phone, also those switched on later`() = runTest {
        keeper.check()
        assertTrue(fixed.isEmpty())
        broker = broker.copy(host = "192.168.1.20")
        offline += "b"
        keeper.check()
        assertEquals(listOf("a"), fixed)
        assertTrue(logs.first(), "z 192.168.1.10 na 192.168.1.20" in logs.first())
        offline.clear()
        keeper.check()
        assertEquals(listOf("a", "b"), fixed)
        asked.clear()
        keeper.check()
        assertTrue("ustawionych już nie odpytuje", asked.isEmpty())
    }

    @Test fun `nothing is written when the broker login fails`() = runTest {
        works = false
        broker = broker.copy(host = "192.168.1.20")
        keeper.check()
        assertTrue(fixed.isEmpty())
        works = true
        keeper.check()
        assertEquals(listOf("a", "b"), fixed)
    }

    @Test fun `foreign broker and foreign device are left alone`() {
        val wanted = broker.copy(host = "192.168.1.20")
        assertTrue(PlugKeeper.isLost(state("a"), plug("a"), wanted))
        listOf(state("a", port = 1883), state("a", user = "inny"), state("a", mac = "aa:b")).forEach {
            assertTrue(!PlugKeeper.isLost(it, plug("a"), wanted))
        }
        assertTrue(!PlugKeeper.isLost(state("a"), plug("a"), broker))
    }
}
