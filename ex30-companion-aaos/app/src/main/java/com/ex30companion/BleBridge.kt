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
import android.os.PowerManager
import android.os.SystemClock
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
import org.json.JSONObject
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
    private companion object {
        // Process-wide to survive service recreation and settings changes.
        val scanBudget = BleScanBudget()
        const val NAV_RENEW_MS = 5_000L
    }

    private val revision = MutableStateFlow(0)
    fun refresh() { revision.value++ }

    init {
        scope.launch {
            var wasAsleep: Boolean? = null
            combine(sleep, revision) { state, version -> state.parked to version }
                .distinctUntilChanged().collectLatest { (asleep, _) ->
                    val trigger = when (wasAsleep) {
                        null -> "startup"
                        true -> "wake"
                        false -> "settings"
                    }
                    wasAsleep = asleep
                    when {
                        !BleSetup.enabled(context) -> status(R.string.ble_off)
                        asleep -> {
                            status(R.string.ble_sleep)
                            WifiDebugLog.record(context, "BLE paused · vehicle asleep")
                        }
                        else -> maintain(trigger)
                    }
                }
        }
    }

    private var stopped = false

    @Synchronized fun stop() {
        stopped = true
        BleSetup.state.value = R.string.ble_idle
    }

    @Synchronized private fun status(id: Int) {
        if (!stopped) BleSetup.state.value = id
    }

    private suspend fun maintain(trigger: String) {
        val timing = BleLinkTiming(
            trigger, SystemClock::elapsedRealtime,
            log = { WifiDebugLog.record(context, it) },
            onConnected = { WifiDebugLog.bleConnected(context) },
        )
        var failures = 0
        var radioWaits = 0
        while (currentCoroutineContext().isActive) {
            timing.begin()
            if (!BleSetup.allowed(context)) {
                status(R.string.ble_permission)
                WifiDebugLog.record(context, "BLE paused · permission required")
                return
            }
            var stage = "radio"
            var throttled = false
            val reason = try {
                val scanner = context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner
                if (scanner == null) {
                    // A radio still starting does not consume a scan attempt.
                    status(R.string.ble_radio)
                    val wait = bleRadioDelayMs(++radioWaits)
                    timing.failed("radio unavailable", wait)
                    delay(wait)
                    continue
                }
                radioWaits = 0
                val key = BridgeSettings.bleKey(context) ?: return
                val protocol = BleProtocol(key)
                status(R.string.ble_search)
                stage = "scan"
                val device = scan(scanner, protocol.service, timing)
                status(R.string.ble_handshake)
                stage = "GATT"
                session(device, protocol, timing) { mtu ->
                    timing.authenticated(mtu)
                    failures = 0
                }
                status(R.string.ble_permission)
                "permission lost"
            } catch (_: TimeoutCancellationException) {
                status(R.string.ble_retry)
                "$stage timeout"
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: ScanFailed) {
                status(R.string.ble_retry)
                throttled = Build.VERSION.SDK_INT >= 33 &&
                    error.code == ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY
                if (throttled) scanBudget.throttled(SystemClock.elapsedRealtime())
                "scan failure ${error.code}"
            } catch (_: SecurityException) {
                status(R.string.ble_permission)
                "permission denied"
            } catch (_: MtuTooSmall) {
                status(R.string.ble_mtu)
                "MTU too small"
            } catch (_: GeneralSecurityException) {
                status(R.string.ble_auth)
                "authentication failed"
            } catch (_: Exception) {
                status(R.string.ble_retry)
                "$stage interrupted"
            } finally {
                BatteryFeed.clearBle()
            }
            failures++
            val wait = if (throttled) BleScanBudget.WINDOW_MS else bleRetryDelayMs(failures)
            timing.failed(reason, wait)
            delay(wait)
        }
    }

    private class ScanFailed(val code: Int) : IOException()

    private suspend fun scan(scanner: BluetoothLeScanner, uuid: UUID, timing: BleLinkTiming): BluetoothDevice {
        while (true) {
            val wait = scanBudget.reserve(SystemClock.elapsedRealtime())
            if (wait == 0L) break
            delay(wait)
        }
        val result = Channel<BluetoothDevice>(1)
        val id = ParcelUuid(uuid)
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, found: ScanResult) {
                if (found.isConnectable && found.scanRecord?.serviceUuids?.contains(id) == true) {
                    result.trySend(found.device)
                }
            }
            override fun onScanFailed(errorCode: Int) { result.close(ScanFailed(errorCode)) }
        }
        try {
            val balanced = timing.startScan(
                context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
            )
            val mode = if (balanced) ScanSettings.SCAN_MODE_BALANCED else ScanSettings.SCAN_MODE_LOW_POWER
            scanner.startScan(
                listOf(ScanFilter.Builder().setServiceUuid(id).build()),
                ScanSettings.Builder().setScanMode(mode).build(), callback
            )
            return withTimeout(8_000) { result.receive() }.also { timing.matched() }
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
            if (ch.uuid == BleProtocol.dataId || ch.uuid == BleProtocol.navId) send(status, Event(Op.WRITE))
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

    private suspend fun session(device: BluetoothDevice, protocol: BleProtocol, timing: BleLinkTiming, connected: (Int) -> Unit) {
        val events = Events()
        val gatt = device.connectGatt(context, false, events, BluetoothDevice.TRANSPORT_LE)
            ?: throw IOException("No GATT client")
        try {
            events.expect(Op.CONNECT)
            timing.gattConnected()
            check(gatt.requestMtu(517))
            val mtu = events.expect(Op.MTU).mtu
            if (mtu < 247) throw MtuTooSmall()
            check(gatt.discoverServices())
            events.expect(Op.SERVICES)
            val service = checkNotNull(gatt.getService(protocol.service))
            val challenge = checkNotNull(service.getCharacteristic(BleProtocol.challengeId))
            val data = checkNotNull(service.getCharacteristic(BleProtocol.dataId))
            val nav = service.getCharacteristic(BleProtocol.navId)
            val peer = BlePeer()
            var lastNavSeq = -1L
            var lastNavOptedIn = false
            var lastNavSentMs = 0L
            while (currentCoroutineContext().isActive && BleSetup.allowed(context)) {
                withTimeout(5_000) {
                    check(gatt.readCharacteristic(challenge))
                    val token = events.expect(Op.CHALLENGE).bytes
                    val packet = protocol.request(token, peer.payload(
                        displayPrefs(), BridgeSettings.preciseDistance(context)))
                    check(write(gatt, data, packet))
                    events.expect(Op.WRITE)
                    check(gatt.readCharacteristic(data))
                    val response = JSONObject(protocol.response(token, packet, events.expect(Op.READ).bytes))
                    peer.observe(response)
                    BatteryFeed.ble(response)
                    if (nav != null) {
                        val navOptedIn = BridgeSettings.navEnabled(context) &&
                            NavNotificationListenerService.isPermissionGranted(context)
                        val versioned = NavStateRepository.currentVersioned()
                        val nowMs = SystemClock.elapsedRealtime()
                        val shouldSend = navOptedIn != lastNavOptedIn ||
                            (navOptedIn && versioned.seq != lastNavSeq) ||
                            (navOptedIn && versioned.state.active && nowMs - lastNavSentMs >= NAV_RENEW_MS)
                        if (shouldSend) {
                            check(gatt.readCharacteristic(challenge))
                            val navToken = events.expect(Op.CHALLENGE).bytes
                            val navPacket = protocol.navRequest(
                                navToken, BleProtocol.navPayload(versioned.state, navOptedIn))
                            check(write(gatt, nav, navPacket))
                            events.expect(Op.WRITE)
                            lastNavOptedIn = navOptedIn
                            lastNavSeq = versioned.seq
                            lastNavSentMs = nowMs
                        }
                    }
                }
                connected(mtu)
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
