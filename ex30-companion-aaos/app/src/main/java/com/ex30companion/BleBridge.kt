package com.ex30companion

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.UUID

/**
 * One filtered client owned by the connectedDevice foreground service. No classic
 * discovery, bond changes, audio profile access, adapter toggles or broad disconnects.
 */
@SuppressLint("MissingPermission") // Checked before scanning and on each exchange. Revocation ends this client.
internal class BleBridge(
    private val context: Context,
    scope: CoroutineScope,
    sleep: StateFlow<ParkedModeMonitor.State>,
    private val displayPrefs: () -> Int,
) {
    private val revision = MutableStateFlow(0)
    fun refresh() { revision.value++ }

    init {
        scope.launch {
            combine(sleep, revision) { state, version -> state.parked to version }
                .distinctUntilChanged().collectLatest { (asleep, _) ->
                    when {
                        !BleSetup.enabled(context) -> status(R.string.ble_off)
                        asleep -> status(R.string.ble_sleep)
                        else -> maintain()
                    }
                }
        }
    }

    private fun status(id: Int) { BleSetup.state.value = id }

    private suspend fun maintain() {
        var failures = 0
        var radioWaits = 0
        while (currentCoroutineContext().isActive) {
            var noScanner = false
            try {
                if (!BleSetup.allowed(context)) {
                    status(R.string.ble_permission)
                    return
                }
                val scanner = context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner
                if (scanner == null) {
                    // AAOS may start this service before its Bluetooth stack has warmed up.
                    noScanner = true
                    status(R.string.ble_radio)
                } else {
                    radioWaits = 0
                    val key = BridgeSettings.bleKey(context) ?: return
                    val protocol = BleProtocol(key)
                    status(R.string.ble_search)
                    val device = scan(scanner, protocol.service, failures < 3)
                    status(R.string.ble_handshake)
                    session(device, protocol) { failures = 0 }
                }
            } catch (_: TimeoutCancellationException) {
                status(R.string.ble_retry)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: SecurityException) {
                status(R.string.ble_permission)
            } catch (_: MtuTooSmall) {
                status(R.string.ble_mtu)
            } catch (_: GeneralSecurityException) {
                status(R.string.ble_auth)
            } catch (_: Exception) {
                status(R.string.ble_retry)
            } finally {
                BatteryFeed.clearBle()
            }
            delay(if (noScanner) bleRadioDelayMs(++radioWaits) else bleRetryDelayMs(++failures))
        }
    }

    private suspend fun scan(scanner: BluetoothLeScanner, uuid: UUID, initial: Boolean): BluetoothDevice {
        val result = Channel<BluetoothDevice>(1)
        val id = ParcelUuid(uuid)
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, found: ScanResult) {
                if (found.isConnectable && found.scanRecord?.serviceUuids?.contains(id) == true) {
                    result.trySend(found.device)
                }
            }
            override fun onScanFailed(errorCode: Int) { result.close(IOException("Scan failed")) }
        }
        try {
            val mode = if (initial) ScanSettings.SCAN_MODE_BALANCED else ScanSettings.SCAN_MODE_LOW_POWER
            scanner.startScan(
                listOf(ScanFilter.Builder().setServiceUuid(id).build()),
                ScanSettings.Builder().setScanMode(mode).build(), callback
            )
            return withTimeout(12_000) { result.receive() }
        } finally {
            runCatching { scanner.stopScan(callback) }
            result.cancel()
        }
    }

    private class MtuTooSmall : IOException()
    private enum class Op { CONNECT, MTU, SERVICES, CHALLENGE, WRITE, READ }
    private data class Event(val op: Op, val bytes: ByteArray = byteArrayOf(), val mtu: Int = 0)

    // Exactly one GATT operation outstanding per session, including the initial MTU negotiation.
    private class Events : BluetoothGattCallback() {
        val queue = Channel<Event>(8)
        private fun send(status: Int, event: Event) {
            if (status != BluetoothGatt.GATT_SUCCESS || !queue.trySend(event).isSuccess) {
                queue.close(IOException("GATT exchange interrupted"))
            }
        }
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) send(status, Event(Op.CONNECT))
            else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                queue.close(IOException("Pi disconnected"))
            }
        }
        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) = send(status, Event(Op.MTU, mtu = mtu))
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) = send(status, Event(Op.SERVICES))
        override fun onCharacteristicWrite(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            if (ch.uuid == BleProtocol.dataId) send(status, Event(Op.WRITE))
        }
        override fun onCharacteristicRead(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            read(ch.uuid, value, status)
        }
        @Deprecated("Android 12L callback")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT < 33) read(ch.uuid, ch.value ?: byteArrayOf(), status)
        }
        private fun read(id: UUID, value: ByteArray, status: Int) {
            when (id) {
                BleProtocol.challengeId -> send(status, Event(Op.CHALLENGE, value.copyOf()))
                BleProtocol.dataId -> send(status, Event(Op.READ, value.copyOf()))
            }
        }
        suspend fun expect(op: Op): Event = withTimeout(8_000) {
            queue.receive().also { check(it.op == op) }
        }
    }

    @Suppress("DEPRECATION")
    private fun write(gatt: BluetoothGatt, data: BluetoothGattCharacteristic, value: ByteArray): Boolean {
        val type = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        if (Build.VERSION.SDK_INT >= 33) {
            return gatt.writeCharacteristic(data, value, type) == BluetoothStatusCodes.SUCCESS
        }
        data.writeType = type
        data.value = value
        return gatt.writeCharacteristic(data)
    }

    private suspend fun session(device: BluetoothDevice, protocol: BleProtocol, connected: () -> Unit) {
        val events = Events()
        val gatt = device.connectGatt(context, false, events, BluetoothDevice.TRANSPORT_LE)
            ?: throw IOException("No GATT client")
        try {
            events.expect(Op.CONNECT)
            check(gatt.requestMtu(517))
            if (events.expect(Op.MTU).mtu < 247) throw MtuTooSmall()
            check(gatt.discoverServices())
            events.expect(Op.SERVICES)
            val service = checkNotNull(gatt.getService(protocol.service))
            val challenge = checkNotNull(service.getCharacteristic(BleProtocol.challengeId))
            val data = checkNotNull(service.getCharacteristic(BleProtocol.dataId))
            while (currentCoroutineContext().isActive && BleSetup.allowed(context)) {
                withTimeout(5_000) {
                    check(gatt.readCharacteristic(challenge))
                    val token = events.expect(Op.CHALLENGE).bytes
                    val packet = protocol.request(token, BleProtocol.payload(displayPrefs()))
                    check(write(gatt, data, packet))
                    events.expect(Op.WRITE)
                    check(gatt.readCharacteristic(data))
                    BatteryFeed.ble(protocol.response(token, packet, events.expect(Op.READ).bytes))
                }
                connected()
                status(R.string.ble_ok)
                delay(750)
            }
        } finally {
            events.queue.cancel()
            // Release this app's private GATT registration only.
            runCatching { gatt.close() }
        }
    }
}

// Poll the scanner only while awake. A radio still starting is not a failed scan attempt.
internal fun bleRadioDelayMs(misses: Int): Long = when (misses) {
    1, 2 -> 2_000L
    3, 4 -> 5_000L
    else -> 15_000L
}

// Space even instant failures apart. Resume at low duty when the Pi is absent.
internal fun bleRetryDelayMs(failures: Int): Long = when (failures) {
    1, 2 -> 7_000L
    3, 4 -> 12_000L
    else -> 30_000L
}
