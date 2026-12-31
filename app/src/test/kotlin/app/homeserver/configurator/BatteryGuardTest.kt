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
import app.homeserver.configurator.battery.ChargeNode
import app.homeserver.configurator.battery.GuardPhase
import app.homeserver.configurator.battery.GuardReport
import app.homeserver.configurator.battery.GuardState
import app.homeserver.configurator.battery.GuardStateMachine
import app.homeserver.configurator.battery.LedgerStore
import app.homeserver.configurator.battery.LevelTest
import app.homeserver.configurator.battery.ManualOverride
import app.homeserver.configurator.battery.CurrentSign
import app.homeserver.configurator.battery.GuardStatus
import app.homeserver.configurator.battery.RebootRescue
import app.homeserver.configurator.battery.Rival
import app.homeserver.configurator.battery.Rivals
import app.homeserver.configurator.battery.SysfsBackend
import app.homeserver.configurator.battery.VoltageCheck
import app.homeserver.configurator.battery.flowText
import app.homeserver.configurator.data.AppSettings
import app.homeserver.configurator.data.BatterySample
import app.homeserver.configurator.data.ChargeLedger
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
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

    @Test fun `low voltage overrules a frozen percentage`() {
        // Licznik zaciął się na 100%, a bateria naprawdę się kończy.
        fun at(mv: Int) = BatteryReading(100, 25f, charging = false, plugged = true, voltageMv = mv, inflowMa = 0)
        var s = GuardStateMachine.next(GuardState(), at(4_260), cfg, ManualOverride.AUTO)
        assertEquals(GuardPhase.PAUSED_FULL, s.phase)
        s = GuardStateMachine.next(s, at(3_740), cfg, ManualOverride.AUTO)
        assertEquals(GuardPhase.FAILSAFE_VOLTAGE, s.phase)
        s = GuardStateMachine.next(s, at(3_900), cfg, ManualOverride.AUTO)
        assertEquals("ładuje aż do wyraźnego wzrostu", GuardPhase.FAILSAFE_VOLTAGE, s.phase)
        assertEquals(GuardPhase.PAUSED_FULL, GuardStateMachine.next(s, at(4_060), cfg, ManualOverride.AUTO).phase)
        assertEquals(GuardPhase.FAILSAFE_VOLTAGE, GuardStateMachine.next(GuardState(), at(3_700).copy(percent = 60), cfg, ManualOverride.PAUSE).phase)
        assertEquals("brak pomiaru to nie alarm", GuardPhase.PAUSED_FULL, GuardStateMachine.next(GuardState(), at(0), cfg, ManualOverride.AUTO).phase)
    }

    @Test fun `voltage exposes a battery that only claims to be full`() {
        // Raporty 29.12: 8:23 spoczynek 4259 mV, 19:22 ładowanie 1061 mA przy 4470 mV.
        fun r(mv: Int, flow: Int) = BatteryReading(100, 25f, charging = true, plugged = true, voltageMv = mv, inflowMa = flow)
        assertTrue(VoltageCheck.percentTooHigh(r(4_259, -6), 4_470))
        assertTrue(VoltageCheck.percentTooHigh(r(4_470, 1_061), 4_470))
        assertFalse(VoltageCheck.percentTooHigh(r(4_465, 60), 4_470))
        assertFalse("zwykłe ogniwo 4,2 V", VoltageCheck.percentTooHigh(r(4_150, 0), 4_200))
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
    /** Status „ładuje”, a prąd płynie z baterii. */
    var outflow = false
    val reading get() = BatteryReading(percent, 30f, charging = cut.isEmpty(), plugged = true, currentMa = if (cut.isEmpty()) 1500 else -200, outflow = outflow)
}

private class FakeBackend(
    override val id: BackendId,
    private val phone: Phone,
    var available: Boolean = true,
    var accepts: Boolean = true,
    var effective: Boolean = true,
) : ChargeBackend {
    val calls = mutableListOf<Boolean>()
    /** Zwykłe „włącz” jest przyjmowane, ale prąd rusza dopiero po wymuszeniu. */
    var needsForce = false
    var forced = 0
    override suspend fun isAvailable() = available
    override suspend fun forceCharging(): Boolean {
        forced++
        if (!accepts) return false
        phone.cut -= id
        return true
    }
    override suspend fun setCharging(enabled: Boolean): Boolean {
        calls += enabled
        if (!accepts) return false
        if (enabled) { if (!needsForce) phone.cut -= id } else if (effective) phone.cut += id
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

    @Test fun `frozen gauge does not hide the measured level`() = runTest {
        phone.percent = 97
        var measured: Int? = 85
        var inflow = 0
        var descended: Int? = null
        val guard = BatteryGuard(
            { phone.reading.copy(inflowMa = if (phone.cut.isEmpty()) inflow else 0) }, controller, { settings }, {}, { _, _ -> },
            measured = { measured }, descend = { r, _, _ -> descended = r.percent },
        )
        guard.tick().let {
            assertEquals(GuardPhase.PAUSED_FULL, it.state.phase)
            assertEquals("ekran nadal zna wskazanie telefonu", 97, it.reading?.percent)
            assertEquals(85, it.level)
        }
        assertEquals(85, descended)
        measured = 60
        assertEquals("między progami nic się nie zmienia", GuardPhase.PAUSED_FULL, guard.tick().state.phase)

        // Przełożony kabel włącza ładowanie, a procenty telefonu stoją.
        phone.cut.clear()
        inflow = 900
        repeat(2) { guard.tick() }
        assertTrue(phone.cut.isNotEmpty())

        measured = 40
        guard.tick().let { assertTrue(it.state.phase.allowsCharging && !it.paused) }
        measured = 30
        assertEquals(GuardPhase.FAILSAFE_CRITICAL, guard.tick().state.phase)
        measured = null
        assertEquals("sprawny wskaźnik ma pierwszeństwo", 97, guard.tick().level)
    }

    @Test fun `corrected estimate is not a draining battery`() = runTest {
        phone.percent = 97
        var measured: Int? = 70
        val guard = BatteryGuard({ phone.reading.copy(inflowMa = 800) }, controller, { settings }, {}, { _, _ -> }, measured = { measured })
        guard.tick()
        measured = 65
        repeat(3) { assertFalse(guard.tick().notCharging) }
        assertEquals(0, sysfs.forced)
    }

    @Test fun `stuck charging is noticed although the phone shows almost full`() = runTest {
        phone.percent = 97
        val guard = BatteryGuard(
            { phone.reading.copy(charging = false, inflowMa = 0) }, controller, { settings }, {}, { _, _ -> }, measured = { 38 },
        )
        repeat(12) { guard.tick() }
        assertTrue(guard.tick().notCharging)
        assertTrue(sysfs.forced > 0)
    }

    @Test fun `rehearsal proves that charging returns and the pause comes back`() = runTest {
        assertEquals("bez pauzy nie ma czego sprawdzać", null, guard.rehearse())
        assertTrue(guard.tick().paused)
        assertEquals(true, guard.rehearse())
        assertTrue(phone.cut.isEmpty())
        guard.tick().let { assertTrue(it.paused && !it.notCharging) }
    }

    @Test fun `rehearsal forces a stuck driver and alarms when nothing helps`() = runTest {
        guard.tick()
        sysfs.needsForce = true
        assertEquals(true, guard.rehearse())
        assertEquals(1, sysfs.forced)
        guard.tick()
        sysfs.accepts = false
        assertEquals(false, guard.rehearse())
        guard.tick().let { assertTrue(it.notCharging && !it.paused && "Próba" in it.problem.orEmpty()) }
        // Prąd wrócił: alarm gaśnie, a strażnik znowu pilnuje progu.
        sysfs.accepts = true
        sysfs.needsForce = false
        phone.cut.clear()
        guard.tick().let { assertTrue(!it.notCharging && it.paused && it.problem == null) }
    }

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

    @Test fun `false charging status during a pause does not restart the pause`() = runTest {
        guard.tick()
        val calls = sysfs.calls.size
        phone.cut.clear() // status znów mówi „ładuje”, ale poziom spada
        for (level in 70 downTo 41) {
            phone.percent = level
            assertTrue(guard.tick().paused)
        }
        assertEquals(calls, sysfs.calls.size)
    }

    private suspend fun ticks(n: Int) = (1..n).map { guard.tick() }

    @Test fun `resume that was accepted but had no effect is forced`() = runTest {
        guard.tick()
        sysfs.needsForce = true
        phone.percent = 40
        guard.tick()
        assertFalse("polecenie przyjęte, prąd nie płynie", phone.reading.charging)
        ticks(2)
        assertEquals(1, sysfs.forced)
        assertTrue(phone.reading.charging)
        val after = guard.tick()
        assertFalse(after.paused || after.notCharging)
        assertEquals(null, after.problem)
    }

    @Test fun `alarm is raised when charging cannot be restored and clears afterwards`() = runTest {
        phone.percent = 38
        phone.cut += BackendId.WEBHOOK // np. wyjęta ładowarka: żaden dostępny sposób nie pomaga
        hook.available = false
        assertFalse(ticks(11).any { it.notCharging })
        val status = guard.tick()
        assertTrue(status.notCharging)
        assertTrue(status.problem!!.contains("nie ładuje"))
        assertTrue("ponawianie co minutę, nie co obieg", sysfs.forced in 3..4)
        phone.cut.clear()
        assertFalse(guard.tick().notCharging)
    }

    @Test fun `falling level exposes a false charging status`() = runTest {
        phone.percent = 45
        ticks(3)
        assertEquals(0, sysfs.forced)
        phone.percent = 43
        val status = guard.tick()
        assertEquals(1, sysfs.forced)
        assertTrue(status.notCharging && status.problem!!.contains("spada"))
        phone.percent = 44
        assertFalse(guard.tick().notCharging)
    }

    @Test fun `steady outflow is caught before the level falls, a short one is ignored`() = runTest {
        phone.percent = 45
        phone.outflow = true
        ticks(6)
        phone.outflow = false
        ticks(2)
        assertEquals("chwilowy pobór", 0, sysfs.forced)
        phone.outflow = true
        ticks(12)
        assertTrue(sysfs.forced > 0)
        assertTrue(ticks(12).last().notCharging)
        phone.outflow = false
        assertFalse(guard.tick().notCharging)
    }

    @Test fun `normal pause and full battery never raise the alarm`() = runTest {
        ticks(20).forEach { assertFalse(it.notCharging) }
        assertEquals(0, sysfs.forced)
        settings = settings.copy(manualOverride = ManualOverride.CHARGE)
        phone.percent = 100
        guard.tick()
        phone.cut += BackendId.WEBHOOK
        hook.available = false
        ticks(20).forEach { assertFalse(it.notCharging) }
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
        phone.percent = 71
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

    @Test fun `current direction is learned from the level history`() {
        fun history(vararg p: Pair<Int, Int>) = p.mapIndexed { i, (percent, ma) -> BatterySample(i * 60_000L, percent, 25f, ma, charging = true) }
        // Jak w raporcie: status „ładuje”, poziom spada, prąd dodatni.
        val night = history(*(40 downTo 28).map { it to 120 }.toTypedArray())
        assertEquals(-1, CurrentSign.charging(night))
        assertEquals(1, CurrentSign.charging(night.map { it.copy(currentMa = -it.currentMa) }))
        assertEquals("wzrost poziomu głosuje odwrotnie", 1, CurrentSign.charging(history(*(50..60).map { it to 900 }.toTypedArray())))
        assertEquals("za mało danych", 0, CurrentSign.charging(night.take(5)))
        assertEquals("sprzeczne", 0, CurrentSign.charging(night.mapIndexed { i, s -> if (i % 2 == 0) s else s.copy(currentMa = -120) }))
        assertEquals("luki w zapisach", 0, CurrentSign.charging(night.mapIndexed { i, s -> s.copy(timestamp = i * 3_600_000L) }))
    }

    @Test fun `status is corrected by the measured current`() {
        // Raport 19:18: -372 mA, zasilanie jest, system twierdzi „praca na baterii”.
        val lie = BatteryReading(100, 27f, charging = false, plugged = true, currentMa = -372, discharging = true)
        CurrentSign.correct(lie, -1).let { assertTrue(it.charging && !it.discharging && !it.outflow) }
        assertEquals(lie, CurrentSign.correct(lie, 0))
        assertTrue(CurrentSign.correct(r(120), -1).outflow)
        assertEquals("bez ładowarki status jest pewny", lie.copy(plugged = false, inflowMa = 372), CurrentSign.correct(lie.copy(plugged = false), -1))
        assertEquals("szum", r(20).copy(inflowMa = -20), CurrentSign.correct(r(20), -1))
    }

    @Test fun `screen tells what the current really does`() {
        // Raport 18:32: status „ładuje”, +300 mA, czyli bateria się rozładowuje.
        fun text(ma: Int, plugged: Boolean = true) =
            CurrentSign.correct(BatteryReading(100, 30f, charging = true, plugged = plugged, currentMa = ma), -1).flowText()
        assertEquals("rozładowuje się mimo ładowarki, ubywa 300 mA", text(300))
        assertEquals("ładuje się prądem 744 mA", text(-744))
        assertEquals("na ładowarce, bateria odpoczywa", text(4))
        assertEquals("pracuje na baterii, ubywa 264 mA", text(264, plugged = false))
    }

    @Test fun `level test and rehearsal wait for the right moment`() {
        val day = 86_400_000L
        val now = 100 * day
        fun status(percent: Int, plugged: Boolean = true, phase: GuardPhase = GuardPhase.PAUSED_FULL) =
            GuardStatus(true, GuardState(phase, false), BatteryReading(percent, 25f, charging = false, plugged = plugged), paused = true)
        val fresh = AppSettings(guardEnabled = true, sysfsNode = "x")
        assertFalse("za pełna", LevelTest.due(status(91), fresh, now))
        assertTrue(LevelTest.due(status(90), fresh, now))
        assertFalse(LevelTest.due(status(90, plugged = false), fresh, now))
        assertFalse("nie co chwilę", LevelTest.due(status(90), fresh.copy(levelTriedAt = now - 1_000), now))
        val tested = fresh.copy(levelTestedAt = now - day / 2)
        assertFalse(LevelTest.due(status(85), tested, now))
        assertTrue("odrzucony przełącznik", LevelTest.due(status(85), tested.copy(sysfsNode = null), now))
        assertFalse("test sam był próbą", LevelTest.rehearsalDue(status(85), tested, now))
        val old = tested.copy(levelTestedAt = now - 9 * day, rehearsedAt = now - day)
        assertTrue(LevelTest.rehearsalDue(status(85), old, now))
        assertFalse(LevelTest.rehearsalDue(status(85, phase = GuardPhase.CHARGING), old, now))
        assertTrue("po nieudanej częściej", LevelTest.rehearsalDue(status(85), old.copy(rehearsedAt = now - day / 24, rehearsalOk = false), now))
        assertFalse(LevelTest.rehearsalDue(status(85), old.copy(manualOverride = ManualOverride.PAUSE), now))
    }

    @Test fun `reboot rescue needs a dying phone on a live charger`() {
        fun status(percent: Int = 15, plugged: Boolean = true, failing: Boolean = true) =
            GuardStatus(reading = BatteryReading(percent, 25f, charging = true, plugged = plugged), notCharging = failing)
        val hour = 3_600_000L
        assertTrue(RebootRescue.due(status(), failingSince = 10 * hour, lastReboot = 0, now = 11 * hour))
        assertFalse("wyjęty kabel", RebootRescue.due(status(plugged = false), 10 * hour, 0, 11 * hour))
        assertFalse("jeszcze jest zapas", RebootRescue.due(status(percent = 30), 10 * hour, 0, 11 * hour))
        assertFalse("ładuje się", RebootRescue.due(status(failing = false), null, 0, 11 * hour))
        assertFalse("dopiero co", RebootRescue.due(status(), 11 * hour - 60_000, 0, 11 * hour))
        assertFalse("restart już był", RebootRescue.due(status(), 10 * hour, 8 * hour, 11 * hour))
        fun frozen(mv: Int, failing: Boolean = true) =
            GuardStatus(reading = BatteryReading(99, 25f, charging = false, plugged = true, voltageMv = mv, inflowMa = 0), notCharging = failing)
        assertTrue("procenty zacięte na 99", RebootRescue.due(frozen(3_690), 10 * hour, 0, 11 * hour))
        assertFalse(RebootRescue.due(frozen(3_760), 10 * hour, 0, 11 * hour))
        assertFalse("brak pomiaru", RebootRescue.due(frozen(0), 10 * hour, 0, 11 * hour))
        assertFalse("ładuje się", RebootRescue.due(frozen(3_690, failing = false), null, 0, 11 * hour))
    }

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
        assertEquals(13, BatteryReader.toMilliamps(13_400))
        assertEquals("po rozpoznaniu µA także małe wartości", 3, BatteryReader.toMilliamps(3_000, knownMicro = true))
    }

    @Test fun `every node has opposite values and unique path`() {
        assertEquals(ChargeNodes.all.size, ChargeNodes.all.map { it.path }.toSet().size)
        assertTrue(ChargeNodes.all.all { it.on != it.off })
    }

    @Test fun `force command cycles the chosen node and leaves everything on`() {
        val dir = Files.createTempDirectory("nodes").toFile()
        val nodes = listOf("a" to ("1" to "0"), "b" to ("0 0" to "0 1")).map { (name, v) -> ChargeNode("$dir/$name", v.first, v.second) }
        val missing = ChargeNode("$dir/brak/x", "1", "0")
        val command = SysfsBackend.forceCommand(nodes + missing, nodes[1])
        val process = ProcessBuilder("sh", "-c", command).start()
        assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        assertEquals(0, process.exitValue())
        assertEquals(listOf("1", "0 0"), nodes.map { File(it.path).readText().trim() })
        assertTrue(command.indexOf("'0 1'") in 0 until command.lastIndexOf("'0 0'"))
        dir.deleteRecursively()
    }

    @Test fun `only programs that really control charging are reported`() {
        assertEquals("sam folder to pozostałość", emptySet<Rival>(), Rivals.parse(listOf("acc_folder=1", "acc_module=1")))
        assertEquals(setOf(Rival.ACC), Rivals.parse(listOf("acc_folder=1", "acc_running=1")))
        val rows = listOf("Row: 0 name=charging_control_enabled, value=1", "Row: 1 name=charging_control_mode, value=3")
        assertEquals(setOf(Rival.LINEAGE), Rivals.parse(rows))
        assertEquals(emptySet<Rival>(), Rivals.parse(listOf("Row: 0 name=charging_control_enabled, value=0")))
        assertEquals(0, ProcessBuilder("sh", "-n", "-c", Rivals.SCRIPT).start().waitFor())
    }

    @Test fun `report script is valid shell and changes nothing`() {
        assertFalse(GuardReport.SCRIPT.replace("2>/dev/null", "").replace("2>&1", "").contains('>'))
        assertEquals(0, ProcessBuilder("sh", "-n", "-c", GuardReport.SCRIPT).start().waitFor())
    }

    @Test fun `report keeps turning points and marks gaps`() {
        fun s(min: Int, percent: Int, charging: Boolean = false) = BatterySample(min * 60_000L, percent, 30f, 0, charging)
        val out = GuardReport.condense(listOf(s(0, 50), s(1, 50), s(2, 49), s(3, 48), s(4, 48), s(60, 20), s(61, 20, true)))
        assertEquals(listOf(0L, 3L, 4L, 60L, 61L), out.map { it.first.timestamp / 60_000 })
        assertEquals(listOf(60L), out.filter { it.second }.map { it.first.timestamp / 60_000 })
    }

    @Test fun `dead man command is valid shell`() {
        val process = ProcessBuilder("sh", "-n", "-c", SysfsBackend.deadManCommand(ChargeNodes.all)).redirectErrorStream(true).start()
        assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        assertEquals(process.inputStream.bufferedReader().readText(), 0, process.exitValue())
    }

    @Test fun `resting battery above the limit is recognised`() {
        fun status(percent: Int, ma: Int, plugged: Boolean = true) =
            GuardStatus(true, GuardState(GuardPhase.PAUSED_FULL), BatteryReading(percent, 25f, false, plugged, ma), paused = true)
        assertTrue(status(100, 4).restingAbove(85))
        assertFalse("schodzi sama", status(100, 130).restingAbove(85))
        assertFalse("bez ładowarki", status(100, 4, plugged = false).restingAbove(85))
        assertFalse("na progu", status(85, 0).restingAbove(85))
    }
}
