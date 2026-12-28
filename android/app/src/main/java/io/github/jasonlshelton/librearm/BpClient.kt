package io.github.jasonlshelton.librearm

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

// Session logic ported from Core/BPClient.swift in LibreArm for iOS.
// Android's Bluetooth calls live in AndroidCuffLink so this file can be tested without a phone.
// Everything here runs on the main thread.

sealed interface ConnectionState {
    data object Unavailable : ConnectionState
    data object Searching : ConnectionState
    data object Connecting : ConnectionState
    data object Preparing : ConnectionState
    data object Ready : ConnectionState
    data object Disconnected : ConnectionState
    data class Failed(val message: String) : ConnectionState
}

sealed interface MeasurementState {
    data object Idle : MeasurementState
    data object CheckingBattery : MeasurementState
    data class Measuring(val number: Int, val total: Int) : MeasurementState
    data class Waiting(val done: Int, val total: Int, val seconds: Int) : MeasurementState
    data class Failed(val message: String) : MeasurementState
}

enum class ControlCommand(val data: ByteArray) {
    Start(byteArrayOf(0xF1.toByte(), 0x01)),
    Cancel(byteArrayOf(0xF1.toByte(), 0x02)),
}

const val BATTERY_UNAVAILABLE = "Battery: unavailable"
private const val BATTERY_UNAVAILABLE_CONTINUE = "Battery: unavailable (measurement can continue)"

const val PAIRING_HELP = "Pairing needs attention. Push a pin into the cuff's LED hole until it flashes green, " +
    "remove QardioARM in Android's Bluetooth settings if it's listed, then retry here and accept the pairing request."

data class BpState(
    val connection: ConnectionState = ConnectionState.Disconnected,
    val measurement: MeasurementState = MeasurementState.Idle,
    val lastReading: BpReading? = null,
    val liveReading: BpReading? = null,
    val batteryLevel: Int? = null,
    val batteryStatus: String = BATTERY_UNAVAILABLE,
) {
    val requiresReconnect get() = measurement is MeasurementState.Failed
    val isMeasuring get() = measurement !is MeasurementState.Idle && measurement !is MeasurementState.Failed
    val canMeasure get() = connection == ConnectionState.Ready && measurement == MeasurementState.Idle
    val canRetryConnection: Boolean
        get() {
            val connected = connection == ConnectionState.Preparing || connection == ConnectionState.Ready
            return !connected || requiresReconnect
        }

    val status: String
        get() = when (val m = measurement) {
            MeasurementState.CheckingBattery -> "Checking battery…"
            is MeasurementState.Measuring ->
                if (m.total == 1) "Measuring…" else "Measuring (reading ${m.number} of ${m.total})…"
            is MeasurementState.Waiting -> "Reading ${m.done} of ${m.total} complete — next in ${m.seconds}s…"
            is MeasurementState.Failed -> m.message
            MeasurementState.Idle -> when (val c = connection) {
                ConnectionState.Unavailable -> "Bluetooth unavailable"
                ConnectionState.Searching -> "Searching for device…"
                ConnectionState.Connecting -> "Connecting…"
                ConnectionState.Preparing -> "Connected — preparing…"
                ConnectionState.Ready -> "Connected — ready"
                ConnectionState.Disconnected -> "Disconnected"
                is ConnectionState.Failed -> c.message
            }
        }
}

/** The Bluetooth connection to the cuff. */
interface CuffLink {
    var listener: Listener?
    val isAvailable: Boolean

    /** True while Android is waiting for the user to accept a pairing request. */
    val isPairing: Boolean

    fun connect()
    fun close()
    fun write(command: ControlCommand)
    fun readBattery()

    interface Listener {
        fun onAvailabilityChanged(available: Boolean)
        fun onDeviceFound()
        fun onConnected()

        /** The cuff has accepted the subscription for readings, so commands are safe to send. */
        fun onReady()
        fun onConnectionFailed(message: String)
        fun onDisconnected()
        fun onBattery(level: Int?)
        fun onMeasurement(data: ByteArray)

        /** [error] is null when the cuff accepted the command. */
        fun onCommandResult(command: ControlCommand, error: String?)
    }
}

fun interface Scheduler {
    /** Runs [block] after [delayMs] and returns a function that cancels it. */
    fun schedule(delayMs: Long, block: () -> Unit): () -> Unit
}

class BpClient(private val link: CuffLink, private val scheduler: Scheduler) : CuffLink.Listener {
    private val _state = MutableStateFlow(BpState())
    val state: StateFlow<BpState> = _state.asStateFlow()

    var readingCount = 1
    var delayBetweenRuns = 30
    var onFinalReading: ((BpReading, Boolean) -> Unit)? = null

    private val readings = mutableListOf<BpReading>()
    private var guestSession = false
    private var sessionReadingCount = 1
    private var waitingForBattery = false

    private var cancelConnectTimeout: (() -> Unit)? = null
    private var cancelFinalize: (() -> Unit)? = null
    private var cancelWatchdog: (() -> Unit)? = null
    private var cancelCountdown: (() -> Unit)? = null
    private var cancelBatteryFallback: (() -> Unit)? = null

    init {
        link.listener = this
    }

    // Connection

    fun startConnect() {
        endSession(sendCancel = false, result = MeasurementState.Idle)
        clearDevice()
        if (!link.isAvailable) {
            setConnection(ConnectionState.Unavailable)
            return
        }
        setConnection(ConnectionState.Searching)
        link.connect()
        armConnectTimeout()
    }

    private fun armConnectTimeout() {
        cancelConnectTimeout = scheduler.schedule(CONNECT_TIMEOUT_MS) {
            if (link.isPairing) {
                armConnectTimeout() // The user is still looking at the pairing request.
            } else {
                failConnection("Connection timed out. Check the cuff is awake and nearby.")
            }
        }
    }

    private fun failConnection(message: String) {
        endSession(sendCancel = false, result = MeasurementState.Idle)
        clearDevice()
        setConnection(ConnectionState.Failed(message))
    }

    private fun clearDevice() {
        cancelConnectTimeout?.invoke()
        cancelConnectTimeout = null
        link.close()
        _state.update { it.copy(batteryLevel = null, batteryStatus = BATTERY_UNAVAILABLE) }
    }

    private fun setConnection(connection: ConnectionState) = _state.update { it.copy(connection = connection) }

    // Measurement

    fun startMeasurement(guest: Boolean = false) {
        if (!_state.value.canMeasure) return
        sessionReadingCount = sessionReadingCount(readingCount, guest)
        readings.clear()
        guestSession = guest
        waitingForBattery = true
        _state.update { it.copy(measurement = MeasurementState.CheckingBattery, lastReading = null) }
        cancelBatteryFallback = scheduler.schedule(BATTERY_WAIT_MS) {
            if (waitingForBattery) {
                waitingForBattery = false
                beginRun(1)
            }
        }
        link.readBattery()
    }

    fun cancelMeasurement() {
        if (_state.value.isMeasuring) endSession(sendCancel = true, result = MeasurementState.Idle)
    }

    fun refreshBattery() {
        if (_state.value.connection == ConnectionState.Ready) link.readBattery()
    }

    private fun beginRun(number: Int) {
        if (_state.value.connection != ConnectionState.Ready) {
            fail("Cuff is no longer ready. Reconnect and try again.")
            return
        }
        val level = _state.value.batteryLevel
        if (level != null && level <= CRITICAL_BATTERY) {
            fail("Battery critical ($level%). Replace batteries before measuring.")
            return
        }
        _state.update { it.copy(measurement = MeasurementState.Measuring(number, sessionReadingCount)) }
        cancelWatchdog?.invoke()
        cancelWatchdog = scheduler.schedule(MEASUREMENT_TIMEOUT_MS) {
            fail(
                "No completed reading was received. Check cuff fit, battery and pairing, then try again.",
                sendCancel = true,
            )
        }
        link.write(ControlCommand.Start)
    }

    private fun finalize(reading: BpReading) {
        // Live updates while the cuff inflates have no diastolic value yet.
        if (!reading.isComplete) return
        if (!reading.isStructurallyValid) {
            fail("The cuff reported an incomplete or inconsistent result. It was not saved; please try again.")
            return
        }
        cancelWatchdog?.invoke()
        readings += reading
        if (readings.size < sessionReadingCount) {
            countDown(readings.size, delayBetweenRuns.coerceIn(15, 60))
            return
        }
        val result = BpReading.average(readings)
        if (result == null) {
            fail("The reading set could not be averaged. Please try again.")
            return
        }
        val wasGuest = guestSession
        endSession(sendCancel = false, result = MeasurementState.Idle)
        _state.update { it.copy(lastReading = result) }
        onFinalReading?.invoke(result, wasGuest)
        refreshBattery()
    }

    private fun countDown(done: Int, seconds: Int) {
        if (seconds <= 0) {
            beginRun(done + 1)
            return
        }
        _state.update { it.copy(measurement = MeasurementState.Waiting(done, sessionReadingCount, seconds)) }
        cancelCountdown = scheduler.schedule(1_000) { countDown(done, seconds - 1) }
    }

    private fun fail(message: String, sendCancel: Boolean = false) =
        endSession(sendCancel, MeasurementState.Failed(message))

    private fun endSession(sendCancel: Boolean, result: MeasurementState) {
        listOf(cancelFinalize, cancelWatchdog, cancelCountdown, cancelBatteryFallback).forEach { it?.invoke() }
        cancelFinalize = null
        cancelWatchdog = null
        cancelCountdown = null
        cancelBatteryFallback = null
        waitingForBattery = false
        readings.clear()
        guestSession = false
        _state.update { it.copy(measurement = result, liveReading = null) }
        if (sendCancel) link.write(ControlCommand.Cancel)
    }

    // Events from the cuff

    override fun onAvailabilityChanged(available: Boolean) {
        if (!available) {
            endSession(sendCancel = false, result = MeasurementState.Idle)
            clearDevice()
            setConnection(ConnectionState.Unavailable)
        } else if (_state.value.connection == ConnectionState.Unavailable) {
            startConnect()
        }
    }

    override fun onDeviceFound() = setConnection(ConnectionState.Connecting)

    override fun onConnected() = setConnection(ConnectionState.Preparing)

    override fun onReady() {
        cancelConnectTimeout?.invoke()
        cancelConnectTimeout = null
        setConnection(ConnectionState.Ready)
        refreshBattery()
    }

    override fun onConnectionFailed(message: String) = failConnection(message)

    override fun onDisconnected() {
        endSession(sendCancel = false, result = MeasurementState.Idle)
        clearDevice()
        setConnection(ConnectionState.Disconnected)
    }

    override fun onBattery(level: Int?) {
        if (level == null) {
            _state.update { it.copy(batteryStatus = BATTERY_UNAVAILABLE_CONTINUE) }
            return
        }
        if (level !in 0..100) return
        val suffix = if (level <= CRITICAL_BATTERY) " (Critical)" else if (level <= 20) " (Low)" else ""
        _state.update { it.copy(batteryLevel = level, batteryStatus = "Battery: $level%$suffix") }
        if (waitingForBattery) {
            waitingForBattery = false
            cancelBatteryFallback?.invoke()
            cancelBatteryFallback = null
            beginRun(1)
        }
    }

    override fun onMeasurement(data: ByteArray) {
        if (_state.value.measurement !is MeasurementState.Measuring) return
        val reading = try {
            BloodPressureMeasurementParser.parse(data)
        } catch (_: BloodPressureParseException) {
            fail("The cuff sent an incomplete result. It was not saved; check fit and battery, then try again.")
            return
        }
        _state.update { it.copy(liveReading = reading) }
        cancelFinalize?.invoke()
        cancelFinalize = scheduler.schedule(FINALIZE_DELAY_MS) { finalize(reading) }
    }

    override fun onCommandResult(command: ControlCommand, error: String?) {
        if (error == null) return
        fail(
            if (command == ControlCommand.Start) error
            else "The cuff may not have stopped cleanly. Reconnect before measuring again."
        )
    }

    companion object {
        const val CRITICAL_BATTERY = 10
        const val CONNECT_TIMEOUT_MS = 30_000L
        const val MEASUREMENT_TIMEOUT_MS = 180_000L
        const val BATTERY_WAIT_MS = 1_000L
        const val FINALIZE_DELAY_MS = 1_500L

        fun sessionReadingCount(configured: Int, guest: Boolean) = if (guest) 1 else configured.coerceIn(1, 3)
    }
}
