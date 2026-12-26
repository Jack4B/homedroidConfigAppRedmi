package app.homeserver.configurator

import app.homeserver.configurator.battery.BackendId
import app.homeserver.configurator.battery.BackendMode
import app.homeserver.configurator.battery.BatteryGuard
import app.homeserver.configurator.battery.BatteryReader
import app.homeserver.configurator.battery.BatteryReading
import app.homeserver.configurator.battery.ChargeBackend
import app.homeserver.configurator.battery.ChargeController
import app.homeserver.configurator.battery.ChargeNodes
import app.homeserver.configurator.battery.ChargeVerdict
import app.homeserver.configurator.battery.GuardConfig
import app.homeserver.configurator.battery.GuardPhase
import app.homeserver.configurator.battery.GuardState
import app.homeserver.configurator.battery.GuardStateMachine
import app.homeserver.configurator.battery.LedgerStore
import app.homeserver.configurator.battery.ManualOverride
import app.homeserver.configurator.battery.SysfsBackend
import app.homeserver.configurator.data.AppSettings
import app.homeserver.configurator.data.ChargeLedger
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class GuardStateMachineTest {
    private val cfg = GuardConfig()
    private fun reading(p: Int?, t: Float? = 30f) = BatteryReading(p, t, charging = true, plugged = true)
    private fun run(vararg steps: Pair<Int?, Float?>, manual: ManualOverride = ManualOverride.AUTO): List<GuardPhase> {
        var s = GuardState()
        return steps.map { (p, t) -> GuardStateMachine.next(s, reading(p, t), cfg, manual).also { s = it }.phase }
    }

    @Test fun `hysteresis charges to 70 then waits for 40`() = assertEquals(
        listOf(GuardPhase.CHARGING, GuardPhase.CHARGING, GuardPhase.PAUSED_FULL, GuardPhase.PAUSED_FULL, GuardPhase.PAUSED_FULL, GuardPhase.CHARGING, GuardPhase.CHARGING),
        run(55 to 30f, 69 to 30f, 70 to 30f, 69 to 30f, 41 to 30f, 40 to 30f, 55 to 30f),
    )

    @Test fun `overheating pauses above 40 and resumes only below 36`() = assertEquals(
        listOf(GuardPhase.CHARGING, GuardPhase.PAUSED_HOT, GuardPhase.PAUSED_HOT, GuardPhase.PAUSED_HOT, GuardPhase.CHARGING),
        run(50 to 40f, 50 to 40.1f, 50 to 38f, 50 to 36f, 50 to 35.9f),
    )

    @Test fun `thermal pause remembers that battery was already full`() = assertEquals(
        listOf(GuardPhase.PAUSED_FULL, GuardPhase.PAUSED_HOT, GuardPhase.PAUSED_FULL),
        run(70 to 30f, 65 to 41f, 60 to 30f),
    )

    @Test fun `critical battery always charges`() {
        assertEquals(GuardPhase.FAILSAFE_CRITICAL, run(34 to 45f).last())
        assertEquals(GuardPhase.FAILSAFE_CRITICAL, run(34 to 30f, manual = ManualOverride.PAUSE).last())
        assertEquals(GuardPhase.MANUAL_PAUSE, run(35 to 30f, manual = ManualOverride.PAUSE).last())
        assertTrue(GuardPhase.FAILSAFE_CRITICAL.allowsCharging)
    }

    @Test fun `unreadable or absurd values resume charging`() {
        listOf(null to 30f, 50 to null, 180 to 30f, 50 to 300f).forEach { bad ->
            assertEquals(GuardPhase.FAILSAFE_ERROR, run(70 to 30f, bad).last())
        }
        assertTrue(GuardPhase.FAILSAFE_ERROR.allowsCharging)
    }

    @Test fun `heat overrides manual charging`() =
        assertEquals(GuardPhase.PAUSED_HOT, run(50 to 42f, manual = ManualOverride.CHARGE).last())

    @Test fun `normalization repairs inconsistent thresholds`() {
        val c = GuardConfig(startPercent = 90, stopPercent = 20, maxTemp = 80f, resumeTemp = 79f).normalized()
        assertTrue(c.startPercent > c.criticalPercent && c.stopPercent >= c.startPercent + 5 && c.resumeTemp < c.maxTemp && c.maxTemp <= 50f)
        assertEquals(GuardConfig(), GuardConfig().normalized())
    }
}

private class FakeLedger : LedgerStore {
    override var ledger = ChargeLedger()
}

private class Phone(var percent: Int? = 70) {
    /** Które backendy odcięły zasilanie. */
    val cut = mutableSetOf<BackendId>()
    val reading get() = BatteryReading(percent, 30f, charging = cut.isEmpty(), plugged = true, currentMa = if (cut.isEmpty()) 1500 else -200)
}

private class FakeBackend(
    override val id: BackendId,
    private val phone: Phone,
    var available: Boolean = true,
    var accepts: Boolean = true,
    var effective: Boolean = true,
) : ChargeBackend {
    val calls = mutableListOf<Boolean>()
    override suspend fun isAvailable() = available
    override suspend fun setCharging(enabled: Boolean): Boolean {
        calls += enabled
        if (!accepts) return false
        if (enabled) phone.cut -= id else if (effective) phone.cut += id
        return true
    }
}

class ChargeControllerTest {
    private val phone = Phone()
    private val ledger = FakeLedger()
    private val sysfs = FakeBackend(BackendId.SYSFS, phone)
    private val plug = FakeBackend(BackendId.TASMOTA, phone)
    private val hook = FakeBackend(BackendId.WEBHOOK, phone)
    private var clock = 0L
    private val controller = ChargeController(
        listOf(sysfs, plug, hook), ledger, { before -> ChargeVerdict.stopped(before, phone.reading) }, { _, _ -> }, { clock },
    )
    private var settings = AppSettings()
    private val guard = BatteryGuard({ phone.reading }, controller, { settings }, {}, { _, _ -> })

    @Test fun `auto prefers sysfs`() = runTest {
        assertTrue(controller.pause(BackendMode.AUTO, phone.reading))
        assertEquals(BackendId.SYSFS, controller.active)
        assertTrue(plug.calls.isEmpty())
    }

    @Test fun `accepted but ineffective backend is undone and next one used`() = runTest {
        sysfs.effective = false
        assertTrue(controller.pause(BackendMode.AUTO, phone.reading))
        assertEquals(listOf(false, true), sysfs.calls)
        assertEquals(BackendId.TASMOTA, controller.active)
        assertEquals(setOf(BackendId.TASMOTA), ledger.ledger.pausedBy)
    }

    @Test fun `falls through to webhook without root and plug`() = runTest {
        sysfs.available = false
        plug.accepts = false
        assertTrue(controller.pause(BackendMode.AUTO, phone.reading))
        assertEquals(BackendId.WEBHOOK, controller.active)
        assertEquals("trzy próby wyłączenia i trzy przywrócenia", 6, plug.calls.size)
    }

    @Test fun `explicit mode never touches other backends`() = runTest {
        plug.effective = false
        assertFalse(controller.pause(BackendMode.TASMOTA, phone.reading))
        assertTrue(sysfs.calls.isEmpty() && hook.calls.isEmpty())
    }

    @Test fun `failed backend is retried after cooldown`() = runTest {
        sysfs.effective = false
        controller.pause(BackendMode.SYSFS, phone.reading)
        val n = sysfs.calls.size
        controller.pause(BackendMode.SYSFS, phone.reading)
        assertEquals(n, sysfs.calls.size)
        clock += 11 * 60_000
        sysfs.effective = true
        assertTrue(controller.pause(BackendMode.SYSFS, phone.reading))
    }

    @Test fun `unfinished restore stays recorded until it works`() = runTest {
        plug.available = true
        controller.pause(BackendMode.TASMOTA, phone.reading)
        plug.accepts = false
        assertFalse(controller.resume(everything = false))
        assertTrue(controller.hasPendingRestore())
        plug.accepts = true
        assertTrue(controller.resume(everything = false))
        assertFalse(controller.hasPendingRestore())
        assertTrue(phone.reading.charging)
    }

    @Test fun `guard resumes charging on start before deciding`() = runTest {
        phone.cut += BackendId.TASMOTA
        phone.percent = 50
        guard.tick()
        assertTrue(phone.reading.charging)
    }

    @Test fun `full cycle through the guard`() = runTest {
        assertTrue(guard.tick().paused)
        assertFalse(phone.reading.charging)
        phone.percent = 41
        assertTrue(guard.tick().paused)
        phone.percent = 40
        assertFalse(guard.tick().paused)
        assertTrue(phone.reading.charging)
    }

    @Test fun `read error during pause gives power back`() = runTest {
        guard.tick()
        phone.percent = null
        assertEquals(GuardPhase.FAILSAFE_ERROR, guard.tick().state.phase)
        assertTrue(phone.cut.isEmpty())
    }

    @Test fun `switches backend when charging returns by itself`() = runTest {
        guard.tick()
        sysfs.effective = false
        phone.cut.clear()
        guard.tick()
        assertEquals(BackendId.TASMOTA, guard.tick().backend)
    }

    @Test fun `shutdown and dry run both release charging`() = runTest {
        guard.tick()
        assertTrue(guard.shutdown())
        assertTrue(phone.reading.charging)
        guard.tick()
        assertFalse(phone.reading.charging)
        settings = settings.copy(dryRun = true)
        guard.tick()
        assertTrue(phone.reading.charging)
        val calls = sysfs.calls.size
        guard.tick()
        assertEquals(calls, sysfs.calls.size)
    }

    @Test fun `node touched by an interrupted test is restored`() = runTest {
        ledger.ledger = ChargeLedger(touchedNodes = setOf("x"))
        assertTrue(controller.hasPendingRestore())
        controller.resume(everything = false)
        assertEquals(listOf(true), sysfs.calls)
    }
}

class SysfsTest {
    private fun r(ma: Int, charging: Boolean = true) = BatteryReading(50, 30f, charging, true, ma)

    @Test fun `verdict handles both current sign conventions`() {
        assertTrue(ChargeVerdict.stopped(r(1500), r(-300)))
        assertTrue(ChargeVerdict.stopped(r(-1500), r(300)))
        assertTrue(ChargeVerdict.stopped(r(1500), r(20)))
        assertTrue(ChargeVerdict.stopped(r(1500), r(1500, charging = false)))
        assertFalse(ChargeVerdict.stopped(r(1500), r(1200)))
        assertFalse("mały prąd odniesienia niczego nie dowodzi", ChargeVerdict.stopped(r(40), r(0)))
    }

    @Test fun `current is normalized to milliamps`() {
        assertEquals(1500, BatteryReader.toMilliamps(1_500_000))
        assertEquals(-1500, BatteryReader.toMilliamps(-1500))
        assertEquals(0, BatteryReader.toMilliamps(Int.MIN_VALUE))
    }

    @Test fun `every node has opposite values and unique path`() {
        assertEquals(ChargeNodes.all.size, ChargeNodes.all.map { it.path }.toSet().size)
        assertTrue(ChargeNodes.all.all { it.on != it.off })
    }

    @Test fun `dead man command is valid shell`() {
        val process = ProcessBuilder("sh", "-n", "-c", SysfsBackend.deadManCommand(ChargeNodes.all)).redirectErrorStream(true).start()
        assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        assertEquals(process.inputStream.bufferedReader().readText(), 0, process.exitValue())
    }
}
