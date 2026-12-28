package io.github.jasonlshelton.librearm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeScheduler : Scheduler {
    private class Task(val at: Long, val block: () -> Unit)
    private val tasks = mutableListOf<Task>()
    private var now = 0L

    override fun schedule(delayMs: Long, block: () -> Unit): () -> Unit {
        val task = Task(now + delayMs, block)
        tasks += task
        return { tasks -= task }
    }

    fun advance(ms: Long) {
        val end = now + ms
        while (true) {
            val next = tasks.filter { it.at <= end }.minByOrNull { it.at } ?: break
            tasks -= next
            now = next.at
            next.block()
        }
        now = end
    }
}

private class FakeLink : CuffLink {
    override var listener: CuffLink.Listener? = null
    override var isAvailable = true
    override var isPairing = false
    val commands = mutableListOf<ControlCommand>()
    var battery: Int? = 80

    override fun connect() {}
    override fun close() {}
    override fun write(command: ControlCommand) { commands += command }
    override fun readBattery() { battery?.let { listener?.onBattery(it) } }
}

class BpClientTest {
    private val clock = FakeScheduler()
    private val link = FakeLink()
    private val client = BpClient(link, clock)
    private val finals = mutableListOf<Pair<BpReading, Boolean>>()
    private val state get() = client.state.value

    private val live = bytes(0x00, 0x48, 0, 0, 0, 0, 0)
    private fun result(sys: Int = 120, dia: Int = 80) = bytes(0x14, sys, 0, dia, 0, 93, 0, 72, 0, 0, 0)

    init {
        client.onFinalReading = { reading, guest -> finals += reading to guest }
    }

    private fun connect() {
        client.startConnect()
        client.onDeviceFound()
        client.onConnected()
        client.onReady()
    }

    @Test fun startIsOnlyAllowedOnceTheCuffAcceptsTheSubscription() {
        client.startConnect()
        client.onDeviceFound()
        client.onConnected()
        client.startMeasurement()
        assertFalse(state.canMeasure)
        assertTrue(link.commands.isEmpty())
        client.onReady()
        assertTrue(state.canMeasure)
    }

    @Test fun completesASingleReading() {
        connect()
        client.startMeasurement()
        client.onMeasurement(live)
        assertEquals(72.0, state.liveReading!!.sys, 0.0)
        client.onMeasurement(result())
        clock.advance(1_500)
        assertEquals(listOf(ControlCommand.Start), link.commands)
        assertEquals(BpReading(120.0, 80.0, 93.0, 72.0) to false, finals.single())
        assertEquals(120.0, state.lastReading!!.sys, 0.0)
        clock.advance(300_000)
        assertEquals("No late Stop after a finished reading", listOf(ControlCommand.Start), link.commands)
    }

    @Test fun pauseInLiveUpdatesIsNotTreatedAsAResult() {
        connect()
        client.startMeasurement()
        client.onMeasurement(live)
        clock.advance(10_000)
        assertTrue(finals.isEmpty())
        assertTrue(state.isMeasuring)
    }

    @Test fun sendsStopAfterThreeMinutesWithoutAResult() {
        connect()
        client.startMeasurement()
        clock.advance(179_999)
        assertEquals(listOf(ControlCommand.Start), link.commands)
        clock.advance(1)
        assertEquals(listOf(ControlCommand.Start, ControlCommand.Cancel), link.commands)
        assertTrue(state.requiresReconnect)
        assertTrue(state.canRetryConnection)
        assertFalse(state.canMeasure)
    }

    @Test fun stopSendsCancelAndLatePacketsAreIgnored() {
        connect()
        client.startMeasurement()
        client.onMeasurement(result())
        client.cancelMeasurement()
        client.onMeasurement(result())
        clock.advance(300_000)
        assertEquals(listOf(ControlCommand.Start, ControlCommand.Cancel), link.commands)
        assertTrue(finals.isEmpty())
        assertTrue(state.canMeasure)
    }

    @Test fun failedStopWarnsAndNeedsReconnect() {
        connect()
        client.startMeasurement()
        client.cancelMeasurement()
        client.onCommandResult(ControlCommand.Cancel, "write failed")
        assertTrue(state.status.contains("may not have stopped cleanly"))
        assertFalse(state.canMeasure)
        client.startConnect()
        assertEquals(MeasurementState.Idle, state.measurement)
        assertNull(state.batteryLevel)
    }

    @Test fun averagesThreeReadingsWithADelayBetweenThem() {
        client.readingCount = 3
        client.delayBetweenRuns = 15
        connect()
        client.startMeasurement()
        for (systolic in listOf(120, 126, 132)) {
            client.onMeasurement(result(sys = systolic))
            clock.advance(1_500)
            clock.advance(15_000)
        }
        assertEquals(List(3) { ControlCommand.Start }, link.commands)
        assertEquals(126.0, finals.single().first.sys, 0.0)
    }

    @Test fun guestTakesOneReading() {
        client.readingCount = 3
        connect()
        client.startMeasurement(guest = true)
        client.onMeasurement(result())
        clock.advance(1_500)
        assertTrue(finals.single().second)
        assertEquals(1, link.commands.size)
    }

    @Test fun criticalBatteryBlocksMeasurement() {
        link.battery = 10
        connect()
        client.startMeasurement()
        assertTrue(link.commands.isEmpty())
        assertTrue(state.status.contains("Battery critical"))
    }

    @Test fun measuresWhenBatteryNeverAnswers() {
        link.battery = null
        connect()
        client.startMeasurement()
        assertTrue(link.commands.isEmpty())
        clock.advance(1_000)
        assertEquals(listOf(ControlCommand.Start), link.commands)
    }

    @Test fun inconsistentOrCorruptResultsAreRejected() {
        connect()
        client.startMeasurement()
        client.onMeasurement(result(sys = 80, dia = 90))
        clock.advance(1_500)
        assertTrue(state.requiresReconnect)

        connect()
        client.startMeasurement()
        client.onMeasurement(bytes(0x14, 120, 0))
        assertTrue(state.requiresReconnect)
        assertTrue(finals.isEmpty())
    }

    @Test fun disconnectEndsTheSession() {
        connect()
        client.startMeasurement()
        client.onDisconnected()
        assertFalse(state.isMeasuring)
        assertEquals("Disconnected", state.status)
        clock.advance(300_000)
        assertEquals(listOf(ControlCommand.Start), link.commands)
    }

    @Test fun connectTimesOutButWaitsForAPairingRequest() {
        client.startConnect()
        link.isPairing = true
        clock.advance(30_000)
        assertEquals(ConnectionState.Searching, state.connection)
        link.isPairing = false
        clock.advance(30_000)
        assertTrue(state.connection is ConnectionState.Failed)
    }
}
