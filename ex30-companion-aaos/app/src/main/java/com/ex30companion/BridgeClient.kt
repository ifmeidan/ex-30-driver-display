package com.ex30companion

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.IOException
import java.io.OutputStreamWriter
import java.io.UncheckedIOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Pi bridge transport. One TCP connection at a time to `<host>:7878`,
 * line-delimited JSON, framing per `pi_bridge/protocol.md`.
 *
 * Read-only by construction: there's no path here that touches
 * CarPropertyManager.
 */
class BridgeClient(
    private val context: Context,
    private val wifi: BridgeWifi,
    private val port: Int = 7878,
    private val appVersion: String = BuildConfig.VERSION_NAME,
    private val parkedState: kotlinx.coroutines.flow.StateFlow<ParkedModeMonitor.State>? = null,
    private val navEnabledProvider: () -> Boolean = { false },
    val wifiTelemetry: Boolean = true,
    private val displayPrefsProvider: () -> Int = { 0 },
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Ordered, generation-checked publisher for `type: "nav"` frames so
    // renewals, changes, and reconnect seeds never reorder an older cue after a newer one.
    private val navPublisher = NavFramePublisher()
    // Serializes direct writes (hello / goodbye / synthetic parked frame)
    // against the queued writer, so two threads can't interleave bytes
    // mid-line and corrupt both frames.
    private val writeLock = ReentrantLock()
    private val socketRef = AtomicReference<Socket?>(null)
    private var started = false
    @Volatile private var lastTelemetrySentMs: Long = 0L

    fun start(reconnect: Boolean) {
        val parked = parkedState?.value?.parked == true
        if (started) {
            if (reconnect) {
                wifi.setAwake(!parked, userInitiated = true)
            } else {
                WifiDebugLog.record(context, "Service already running · wake timer unchanged")
            }
            return
        }
        started = true
        wifi.start(!parked, userInitiated = reconnect)
        if (BuildConfig.WIFI_TARGETED_RECONNECT) {
            scope.launch {
                VehicleStateRepository.state.map { BridgeWifi.inPark(it) }.distinctUntilChanged().collect {
                    withContext(Dispatchers.Main.immediate) { wifi.onParkChanged(it) }
                }
            }
        }
        scope.launch { observeNavigation() }
        scope.launch { runConnectionLoop() }
        scope.launch { observeParked(parked) }
    }

    fun stop(keepWifi: Boolean = false) {
        // Detach the last socket before releasing the request. The shutdown
        // writer owns it until the best-effort goodbye has been sent.
        val lastSocket = socketRef.getAndSet(null)
        scope.cancel()
        if (started) {
            if (keepWifi) wifi.changeSocketRole() else wifi.stop()
        }
        if (lastSocket != null) {
            CoroutineScope(Dispatchers.IO).launch {
                finishSocket(lastSocket, "app_destroyed")
            }
        }
    }

    // --- Parked mode --------------------------------------------------------

    /**
     * Parked (driver left): flush the ignition frame that caused it, tell the
     * Pi goodbye, drop the socket AND the WiFi request so nothing on the head
     * unit holds a radio or wakelock for a locked car. Unparked: re-request
     * WiFi; the connection loop resumes and reseeds a full snapshot.
     */
    private suspend fun observeParked(initiallyParked: Boolean) {
        val flow = parkedState ?: return
        var wasParked = initiallyParked
        flow.collect { st ->
            if (st.parked == wasParked) return@collect
            wasParked = st.parked
            if (st.parked) {
                tcpLostAt = null
                // Give the coalescer time to put the ACC/OFF state frame on
                // the wire before we hang up — the Pi reacts to that frame.
                delay(PARK_FLUSH_MS)
                socketRef.getAndSet(null)?.let { socket ->
                    finishSocket(socket, "parked_" + st.reason, screenOff = st.reason == "screen_off")
                }
                withContext(Dispatchers.Main.immediate) { wifi.setAwake(false) }
                navPublisher.clearPending()
            } else {
                withContext(Dispatchers.Main.immediate) { wifi.setAwake(true) }
            }
        }
    }

    /**
     * Emits standalone `{"type": "nav", ...}` frames via [navPublisher],
     * serializing renewals, live updates, and opt-out clears with a generation
     * check at staging time.
     */
    private suspend fun observeNavigation() {
        var wasOptedIn = false
        scope.launch {
            while (isActive) {
                delay(NAV_RENEW_MS)
                val optedIn = navEnabledProvider() && NavNotificationListenerService.isPermissionGranted(context)
                if (!optedIn) {
                    if (wasOptedIn || NavStateRepository.currentVersioned().state.active) {
                        wasOptedIn = false
                        NavNotificationSelector.reset()
                        val cleared = NavStateRepository.clear()
                        if (socketRef.get() != null) {
                            navPublisher.stageOptOutClear(cleared)
                        }
                    }
                    continue
                }
                wasOptedIn = true
                if (!NavStateRepository.revalidate()) continue
                val snapshot = NavStateRepository.currentVersioned()
                if (socketRef.get() != null) {
                    navPublisher.stageRenewal(
                        versioned = snapshot,
                        latestRepoSeq = NavStateRepository.currentSeq(),
                        optedIn = true,
                    )
                }
            }
        }
        NavStateRepository.versionedState.collect { versioned ->
            val optedIn = navEnabledProvider() && NavNotificationListenerService.isPermissionGranted(context)
            if (socketRef.get() != null && (optedIn || wasOptedIn || !versioned.state.active)) {
                if (optedIn || wasOptedIn) {
                    navPublisher.stageChange(versioned, optedIn)
                }
            }
            wasOptedIn = optedIn
        }
    }

    // --- Coalescer ----------------------------------------------------------

    private suspend fun runCoalescer(
        vehicleFields: PendingVehicleFields, sendQueue: Channel<String>, helloPrefs: Int,
    ) {
        var sentPrefs = helloPrefs
        while (scope.isActive) {
            delay(TICK_MS)
            val prefs = displayPrefsProvider()
            // A source selection must reach the Pi even when every VHAL field is unchanged.
            vehicleFields.enqueueState(sendQueue, prefs.takeIf { it != sentPrefs }, BridgeSettings.preciseDistance(context))
            sentPrefs = prefs
        }
    }

    private suspend fun runHeartbeat(sendQueue: Channel<String>) {
        while (scope.isActive) {
            delay(HEARTBEAT_CHECK_MS)
            if (socketRef.get() == null) continue
            if (SystemClock.elapsedRealtime() - lastTelemetrySentMs >= HEARTBEAT_IDLE_MS) {
                val frame = JSONObject().apply {
                    put("type", "heartbeat")
                    put("ts", System.currentTimeMillis())
                }
                sendQueue.send(frame.toString())
            }
        }
    }

    // --- Connection loop ----------------------------------------------------

    private suspend fun runConnectionLoop() {
        wifi.route.collectLatest { route ->
            if (route == null) return@collectLatest
            var failure: String? = null
            maintainReceiverConnection(retryDelayMs = { failures ->
                val waitMs = receiverRetryDelayMs(failures)
                // Preserve the wake and scan events during long periods without a receiver.
                val sampled = failures <= 5 || failures % 10 == 0
                if (sampled && scope.isActive && wifi.route.value === route && parkedState?.value?.parked != true) {
                    val reason = failure?.let { "attempt $failures failed ($it)" } ?: "session ended"
                    WifiDebugLog.record(context, "Pi TCP $reason. Retry in ${waitMs / 1_000} s")
                }
                waitMs
            }) {
                parkedState?.first { !it.parked }
                if (failure == null) {
                    WifiDebugLog.record(context, "Pi TCP starting. Connect timeout ${CONNECT_TIMEOUT_MS / 1_000} s")
                }
                failure = connectAndWrite(route)
                failure == null
            }
        }
    }

    @Volatile private var tcpLostAt: Long? = null

    /** Returns a safe failure category, or null when a session completed its hello. */
    private suspend fun connectAndWrite(route: BridgeWifi.Route): String? {
        // Resolve on the selected link and validate the actual address passed to
        // connect(). Never fall back to cellular DNS or a public destination.
        val address = try {
            route.network.getByName(route.host)
        } catch (_: UnknownHostException) {
            return "host lookup"
        }
        if (!address.isSiteLocalAddress && !address.isLoopbackAddress) return "non-local address"

        // Keep target construction before Socket() for the retail 12L release
        // build. On newer builds bind just this socket to the requested network.
        val target = InetSocketAddress(address, port)
        val socket = Socket()
        socketRef.set(socket)
        var connected = false
        try {
            if (wifi.route.value !== route) return "route changed"
            if (Build.VERSION.SDK_INT > 32) route.network.bindSocket(socket)
            socket.connect(target, CONNECT_TIMEOUT_MS)
            socket.tcpNoDelay = true
            socket.keepAlive = true
            // A Pi can lose power without sending EOF or taking Android's Wi-Fi route down.
            // Bound the time our telemetry/heartbeats can remain unacknowledged by TCP.
            try {
                ParcelFileDescriptor.fromSocket(socket)?.use { fd ->
                    Os.setsockoptInt(
                        fd.fileDescriptor, OsConstants.IPPROTO_TCP,
                        OsConstants.TCP_USER_TIMEOUT, TCP_USER_TIMEOUT_MS,
                    )
                }
            } catch (_: ErrnoException) {
                Log.d("BridgeClient", "TCP user timeout unavailable, using platform timeout")
            } catch (_: UncheckedIOException) {
                // The route may have closed the socket before Android could duplicate its descriptor.
                return "socket setup"
            }
            val helloPrefs = displayPrefsProvider()
            writeLine(socket, bridgeHello(appVersion, wifiTelemetry, helloPrefs))
            lastTelemetrySentMs = SystemClock.elapsedRealtime()
            connected = true
            WifiDebugLog.tcpConnected(context)
            tcpLostAt?.let { WifiDebugLog.record(context, "Pi TCP restored · ${lastTelemetrySentMs - it} ms since loss") }
            tcpLostAt = null
            withContext(Dispatchers.Main.immediate) { wifi.connected(route) }
            seedNavigation()
            writeUntilDisconnected(socket, helloPrefs)
        } catch (error: IOException) {
            if (!connected) return when {
                socket.isConnected -> "socket setup or hello"
                error is SocketTimeoutException -> "connect timeout"
                error is NoRouteToHostException -> "host unreachable"
                error is ConnectException -> "connect error"
                else -> "socket I/O"
            }
        } finally {
            try {
                releaseSocket(socket)
            } finally {
                if (connected) withContext(NonCancellable + Dispatchers.Main.immediate) {
                    if (scope.isActive && parkedState?.value?.parked != true) tcpLostAt = SystemClock.elapsedRealtime()
                    if (wifi.route.value !== route || parkedState?.value?.parked == true || !scope.isActive) {
                        WifiDebugLog.record(context, "Pi TCP session closed with the bridge or Wi-Fi route")
                    }
                    wifi.disconnected(route)
                }
            }
        }
        return null
    }

    // A telemetry socket can also receive bounded battery summaries from the Pi.
    private suspend fun writeUntilDisconnected(socket: Socket, helloPrefs: Int) = coroutineScope {
        // A fresh queue and baseline for each socket prevent an earlier connection's
        // buffered capacities or charge estimates from preceding the current snapshot.
        val sendQueue = Channel<String>(capacity = QUEUE_CAPACITY)
        val fields = if (wifiTelemetry) PendingVehicleFields() else null
        // Seed the first snapshot immediately, ahead of navigation art and heartbeat.
        fields?.stageLatest(resendAll = true)
        fields?.enqueueState(sendQueue, null, BridgeSettings.preciseDistance(context))
        val telemetry = launch {
            launch { runHeartbeat(sendQueue) }
            if (fields != null) {
                launch { VehicleStateRepository.state.collect { fields.stageLatest() } }
                runCoalescer(fields, sendQueue, helloPrefs)
            }
        }
        val reader = launch(Dispatchers.IO) {
            try {
                val input = socket.getInputStream()
                val buffer = ByteArray(2048)
                val frames = BatteryFrames { frame ->
                    if (socketRef.get() === socket) BatteryFeed.wifi(frame)
                }
                while (isActive) {
                    val size = input.read(buffer)
                    if (size < 0) break
                    if (wifiTelemetry) frames.accept(buffer, size)
                }
            } catch (_: IOException) {
                // A reset or network loss ends this session just like an orderly EOF.
            } finally {
                releaseSocket(socket)
            }
        }
        try {
            runWriter(socket, sendQueue)
        } finally {
            // Unblock the peer watcher if the writer or this coroutine stopped first.
            releaseSocket(socket)
            reader.cancel()
            telemetry.cancel()
            sendQueue.cancel()
        }
    }

    private fun releaseSocket(socket: Socket) {
        if (socketRef.compareAndSet(socket, null)) {
            BatteryFeed.clearWifi()
            socket.close()
        }
    }

    private fun seedNavigation() {
        // Discard any pre-connect nav frame and stage only the single latest
        // validated state after `hello` (including an inactive state when no route is active).
        navPublisher.clearPending()
        if (navEnabledProvider()) {
            val permitted = NavNotificationListenerService.isPermissionGranted(context)
            if (!permitted) {
                NavNotificationSelector.reset()
                NavStateRepository.clear()
            } else {
                NavStateRepository.revalidate()
            }
            val current = NavStateRepository.currentVersioned()
            navPublisher.stageReconnectSeed(
                versioned = if (permitted) current else VersionedNavState(current.seq, NavState()),
                latestRepoSeq = NavStateRepository.currentSeq(),
                optedIn = true,
            )
        }
    }

    private suspend fun runWriter(socket: Socket, sendQueue: Channel<String>) = withContext(Dispatchers.IO) {
        val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
        var firstState = wifiTelemetry
        val startMs = SystemClock.elapsedRealtime()
        while (true) {
            val navLine = if (firstState && SystemClock.elapsedRealtime() - startMs < TICK_MS)
                null else navPublisher.pollLine()
            if (navLine != null) {
                if (socketRef.get() !== socket) return@withContext
                writeLock.withLock {
                    // Access can be revoked after a large notification was staged.
                    val permitted = navEnabledProvider() && NavNotificationListenerService.isPermissionGranted(context)
                    writer.write(if (permitted) navLine else NavFramePublisher.buildFrameJson(NavState(), System.currentTimeMillis()))
                    writer.write("\n")
                    writer.flush()
                }
                continue
            }
            // Poll with a timeout instead of blocking forever on the channel:
            // when parked mode (or a network drop) swaps the socket out from
            // under us, this loop must end so the connection loop can get
            // back to its parked/WiFi gates instead of waiting for a frame
            // that may be hours away.
            val line = withTimeoutOrNull(WRITER_POLL_MS) { sendQueue.receive() }
            if (socketRef.get() !== socket) return@withContext
            if (line == null) continue
            writeLock.withLock {
                writer.write(line)
                writer.write("\n")
                writer.flush()
            }
            lastTelemetrySentMs = SystemClock.elapsedRealtime()
            if (firstState && (JSONObject(line).optJSONObject("fields")?.length() ?: 0) > 0) {
                firstState = false
                WifiDebugLog.record(context, "Pi TCP first vehicle data sent · ${lastTelemetrySentMs - startMs} ms from writer start")
            }
        }
    }

    private fun writeLine(socket: Socket, line: String) {
        writeLock.withLock {
            val out = socket.getOutputStream()
            out.write((line + "\n").toByteArray(Charsets.UTF_8))
            out.flush()
        }
    }

    private suspend fun finishSocket(socket: Socket, reason: String, screenOff: Boolean = false) =
        closeBridgeSocket(socket, writeLock) {
            if (screenOff && wifiTelemetry) {
                // VHAL did not supply an ignition edge. Flush it before goodbye when possible.
                val parked = JSONObject().apply {
                    put("type", "state")
                    put("ts", System.currentTimeMillis())
                    put("src", "aaos")
                    put("fields", JSONObject(mapOf("ignition_state" to "OFF")))
                }
                writeLine(socket, parked.toString())
            }
            val goodbye = JSONObject().apply {
                put("type", "goodbye")
                put("ts", System.currentTimeMillis())
                put("reason", reason)
            }
            writeLine(socket, goodbye.toString())
        }

    internal fun closeSocketQuietly() {
        val s = socketRef.getAndSet(null) ?: return
        try { s.close() } catch (_: Throwable) {}
    }

    companion object {
        // 33ms = ~30Hz, paced to the EV_BATTERY_INSTANTANEOUS_CHARGE_RATE cap
        // so the Pi power gauge moves smoothly with the pedal.
        private const val TICK_MS = 33L
        private const val HEARTBEAT_CHECK_MS = 1_000L
        private const val HEARTBEAT_IDLE_MS = 5_000L
        private const val NAV_RENEW_MS = 5_000L
        private const val CONNECT_TIMEOUT_MS = 3_000
        private const val TCP_USER_TIMEOUT_MS = 15_000
        // Bound per-connection storage; the vehicle collector can coalesce while the writer stalls.
        private const val QUEUE_CAPACITY = 192
        // Parked-mode: how long to let the coalescer/writer flush the final
        // ignition frame before goodbye + hangup. Several coalescer ticks.
        private const val PARK_FLUSH_MS = 400L
        // Writer wakes at least this often to notice a swapped-out socket.
        private const val WRITER_POLL_MS = 1_000L
    }
}

/** One loop per selected Wi-Fi route. Route loss, parking and service shutdown cancel the loop. */
internal suspend fun maintainReceiverConnection(
    retryDelayMs: (Int) -> Long = ::receiverRetryDelayMs,
    connect: suspend () -> Boolean,
) {
    var consecutiveFailures = 0
    while (currentCoroutineContext().isActive) {
        consecutiveFailures = if (connect()) 0 else consecutiveFailures + 1
        delay(retryDelayMs(consecutiveFailures))
    }
}

internal fun receiverRetryDelayMs(consecutiveFailures: Int): Long = when (consecutiveFailures) {
    0 -> 1_000L // A previously established session just ended.
    1 -> 2_000L
    2 -> 3_000L
    else -> 5_000L
}

/** Only a telemetry session may subscribe to fields, send preferences or request battery data. */
internal fun bridgeHello(appVersion: String, wifiTelemetry: Boolean, displayPrefs: Int): String =
    JSONObject().apply {
        put("type", "hello")
        put("ts", System.currentTimeMillis())
        put("app_version", appVersion)
        put("schema_version", 1)
        val subscribed = JSONArray()
        if (wifiTelemetry) {
            for ((id, sample) in VehicleStateRepository.wireSnapshot()) {
                WireFieldMapper.map(id, sample.value)?.let { subscribed.put(it.field) }
            }
            put("battery_return", 1)
            put("display_prefs", displayPrefs)
        } else {
            put("nav_only", true)
        }
        put("fields_subscribed", subscribed)
    }.toString()

/** A non-null selection is a change, including an explicit return to the AAOS defaults (zero). */
internal suspend fun PendingVehicleFields.enqueueState(
    queue: Channel<String>, changedPrefs: Int?, precise: Boolean = false,
) {
    val batch = takeState(precise, changedPrefs != null) ?: return
    val frame = JSONObject().apply {
        put("type", "state")
        put("ts", System.currentTimeMillis())
        put("src", "aaos")
        put("fields", JSONObject(batch.fields))
        if (batch.full) put("full", true)
        if (batch.speedNs > 0 && "speed_aaos" in batch.fields) put("speed_ns", batch.speedNs)
        // Top-level extensions are ignored by v1 TCP receivers.
        put("trip", batch.trip.encode())
        if (changedPrefs != null) put("display_prefs", changedPrefs)
    }
    queue.send(frame.toString())
}
