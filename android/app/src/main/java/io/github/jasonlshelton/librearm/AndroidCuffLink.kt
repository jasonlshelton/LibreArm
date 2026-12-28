package io.github.jasonlshelton.librearm

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.UUID

/**
 * Talks to the QardioArm. Android allows one GATT request at a time, so requests are queued.
 * The caller must hold the Bluetooth permissions before calling [connect].
 */
@SuppressLint("MissingPermission")
class AndroidCuffLink(private val context: Context) : CuffLink {
    override var listener: CuffLink.Listener? = null

    private val handler = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager?)?.adapter

    private var scanning = false
    private var gatt: BluetoothGatt? = null
    private var wasConnected = false
    private var ready = false
    private var measurementChar: BluetoothGattCharacteristic? = null
    private var controlChar: BluetoothGattCharacteristic? = null
    private var batteryChar: BluetoothGattCharacteristic? = null

    private sealed interface Request {
        data object Subscribe : Request
        data object ReadBattery : Request
        data class Command(val command: ControlCommand) : Request
    }

    private val queue = ArrayDeque<Request>()
    private var inFlight: Request? = null

    override val isAvailable: Boolean get() = adapter?.isEnabled == true
    override val isPairing: Boolean get() = gatt?.device?.bondState == BluetoothDevice.BOND_BONDING

    private val adapterReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_ON -> listener?.onAvailabilityChanged(true)
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF ->
                    listener?.onAvailabilityChanged(false)
            }
        }
    }

    init {
        ContextCompat.registerReceiver(
            context,
            adapterReceiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    /** Releases everything. The link can't be used again afterwards. */
    fun destroy() {
        listener = null
        close()
        context.unregisterReceiver(adapterReceiver)
    }

    override fun connect() {
        close()
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            listener?.onAvailabilityChanged(false)
            return
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(BLOOD_PRESSURE_SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanning = true
        scanner.startScan(listOf(filter), settings, scanCallback)
        log("Scanning")
    }

    override fun close() {
        stopScan()
        queue.clear()
        inFlight = null
        measurementChar = null
        controlChar = null
        batteryChar = null
        wasConnected = false
        ready = false
        gatt?.let {
            it.disconnect()
            it.close()
        }
        gatt = null
    }

    override fun write(command: ControlCommand) = enqueue(Request.Command(command))

    override fun readBattery() {
        if (batteryChar != null) enqueue(Request.ReadBattery) else listener?.onBattery(null)
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        if (isAvailable) adapter?.bluetoothLeScanner?.stopScan(scanCallback)
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!scanning) return
            stopScan()
            log("Found the cuff, connecting")
            listener?.onDeviceFound()
            gatt = result.device.connectGatt(
                context, false, gattCallback, BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, handler,
            )
        }

        override fun onScanFailed(errorCode: Int) {
            log("Scan failed: $errorCode")
            if (!scanning) return
            scanning = false
            listener?.onConnectionFailed(
                // Android shares a limited number of scans between all apps, and some apps never release theirs.
                if (errorCode == SCAN_FAILED_APPLICATION_REGISTRATION_FAILED) {
                    "The phone couldn't start a Bluetooth scan, often because other apps are using them all. " +
                        "Restart the phone, then try again."
                } else {
                    "Bluetooth scan failed ($errorCode). Wait a moment, then retry."
                }
            )
        }
    }

    // Request queue

    private fun enqueue(request: Request) {
        queue.addLast(request)
        runNext()
    }

    private fun runNext() {
        if (inFlight != null) return
        val request = queue.removeFirstOrNull() ?: return
        inFlight = request
        val started = when (request) {
            Request.Subscribe -> subscribe()
            Request.ReadBattery -> batteryChar?.let { gatt?.readCharacteristic(it) } == true
            is Request.Command -> writeCommand(request.command)
        }
        log("Request $request started=$started")
        // Report the failure on a later pass so callers finish updating their own state first.
        if (!started) handler.post { if (inFlight === request) finish(request, BluetoothGatt.GATT_FAILURE) }
    }

    private fun finish(request: Request, status: Int, batteryLevel: Int? = null) {
        log("Request $request finished status=$status")
        inFlight = null
        val ok = status == BluetoothGatt.GATT_SUCCESS
        when (request) {
            Request.Subscribe ->
                if (ok) {
                    ready = true
                    listener?.onReady()
                } else {
                    listener?.onConnectionFailed(describe("Cuff setup failed", status))
                }
            Request.ReadBattery -> listener?.onBattery(if (ok) batteryLevel else null)
            is Request.Command ->
                listener?.onCommandResult(request.command, if (ok) null else describe("Cuff command failed", status))
        }
        runNext()
    }

    private fun subscribe(): Boolean {
        val gatt = gatt ?: return false
        val characteristic = measurementChar ?: return false
        val descriptor = characteristic.getDescriptor(CLIENT_CONFIG) ?: return false
        if (!gatt.setCharacteristicNotification(characteristic, true)) return false
        val value = if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        }
        return if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(descriptor)
        }
    }

    private fun writeCommand(command: ControlCommand): Boolean {
        val gatt = gatt ?: return false
        val characteristic = controlChar ?: return false
        val type = if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        return if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeCharacteristic(characteristic, command.data, type) == BluetoothStatusCodes.SUCCESS
        } else {
            characteristic.writeType = type
            @Suppress("DEPRECATION")
            characteristic.value = command.data
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(characteristic)
        }
    }

    // GATT callbacks, delivered on the main thread by the handler passed to connectGatt

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            log("Connection state=$newState status=$status")
            if (g !== gatt) return
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                wasConnected = true
                listener?.onConnected()
                if (!g.discoverServices()) listener?.onConnectionFailed("Could not read the cuff's services. Retry.")
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                when {
                    !wasConnected -> listener?.onConnectionFailed("Connection failed ($status). Retry with the cuff awake and nearby.")
                    status == LINK_LOST ->
                        if (ready) listener?.onDisconnected()
                        else listener?.onConnectionFailed("Lost the connection to the cuff. Keep it awake and nearby, then retry.")
                    // When the cuff refuses to pair, Android drops the link without answering the request.
                    !ready && inFlight == Request.Subscribe -> listener?.onConnectionFailed(PAIRING_HELP)
                    else -> listener?.onDisconnected()
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g !== gatt) return
            val service = g.getService(BLOOD_PRESSURE_SERVICE)
            measurementChar = service?.getCharacteristic(MEASUREMENT)
            controlChar = service?.getCharacteristic(CONTROL)
            batteryChar = g.getService(BATTERY_SERVICE)?.getCharacteristic(BATTERY_LEVEL)
            log(
                "Services status=$status measurement=${measurementChar?.properties} " +
                    "control=${controlChar?.properties} battery=${batteryChar?.properties}"
            )
            if (status != BluetoothGatt.GATT_SUCCESS || measurementChar == null || controlChar == null) {
                listener?.onConnectionFailed("This device didn't offer the QardioArm's services. Retry with the cuff nearby.")
                return
            }
            enqueue(Request.Subscribe)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            val request = inFlight
            if (g === gatt && request == Request.Subscribe) finish(request, status)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            val request = inFlight
            if (g === gatt && request is Request.Command) finish(request, status)
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) =
            batteryRead(g, value, status)

        @Deprecated("Called on Android 12 and older")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 33) batteryRead(g, c.value ?: ByteArray(0), status)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) =
            changed(g, c, value)

        @Deprecated("Called on Android 12 and older")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 33) changed(g, c, c.value ?: return)
        }
    }

    private fun batteryRead(g: BluetoothGatt, value: ByteArray, status: Int) {
        val request = inFlight
        if (g === gatt && request == Request.ReadBattery) {
            finish(request, status, value.firstOrNull()?.let { it.toInt() and 0xFF })
        }
    }

    private fun changed(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        if (g !== gatt || characteristic.uuid != MEASUREMENT) return
        log("Packet " + value.joinToString(" ") { "%02X".format(it) })
        listener?.onMeasurement(value)
    }

    private fun describe(prefix: String, status: Int) =
        if (isPairingError(status)) PAIRING_HELP else "$prefix ($status). Reconnect and try again."

    // Packets are health data, so they are only logged in debug builds.
    private fun log(message: String) {
        if (BuildConfig.DEBUG) Log.d("LibreArmBle", message)
    }

    companion object {
        private fun uuid16(id: String) = UUID.fromString("0000$id-0000-1000-8000-00805f9b34fb")
        private val BLOOD_PRESSURE_SERVICE = uuid16("1810")
        private val MEASUREMENT = uuid16("2a35")
        private val BATTERY_SERVICE = uuid16("180f")
        private val BATTERY_LEVEL = uuid16("2a19")
        private val CLIENT_CONFIG = uuid16("2902")
        private val CONTROL = UUID.fromString("583cb5b3-875d-40ed-9098-c39eb0c1983d")

        /** The cuff went quiet: out of range, asleep or switched off. */
        private const val LINK_LOST = 0x08

        /** ATT security errors, plus Android's own GATT_AUTH_FAIL (0x89). */
        fun isPairingError(status: Int) = status in setOf(0x05, 0x08, 0x0C, 0x0F, 0x89)
    }
}
