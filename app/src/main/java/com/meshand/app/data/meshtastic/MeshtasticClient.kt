package com.meshand.app.data.meshtastic

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.juul.kable.Peripheral
import com.juul.kable.PlatformAdvertisement
import com.juul.kable.Scanner
import com.meshand.app.data.flight.MeshtasticFlightMapper
import com.meshand.app.data.flight.RadioIngressTracker
import com.meshand.app.data.flight.RadioSessionSource
import com.meshand.app.data.flight.RadioTransportEvent
import com.meshand.app.data.settings.AppSettings
import com.meshand.app.domain.model.ConnectionStatus
import com.meshand.app.domain.model.DiscoveredRadio
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import org.meshtastic.proto.MeshPacket
import org.meshtastic.sdk.asPosition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.meshtastic.sdk.ConnectionState
import org.meshtastic.sdk.LogLevel
import org.meshtastic.sdk.LogSink
import org.meshtastic.sdk.RadioClient
import org.meshtastic.sdk.transport.ble.BleConstants
import org.meshtastic.sdk.transport.ble.BleTransport
import kotlin.time.Duration.Companion.seconds

private const val TAG = "MeshAnd"
private const val SDK_TAG = "MeshAnd/SDK"

/**
 * Owns the BLE side of the app: scanning for Meshtastic radios, OS bonding, and keeping one radio
 * connected through Meshtastic SDK [RadioClient] sessions (with automatic reconnect). Exposes
 * app-level state ([ConnectionStatus], [DiscoveredRadio], [activeRadio]) plus the current [session]
 * for [com.meshand.app.data.repository.NodeRepository]. Lives for the whole process (see MeshAndApp).
 *
 * Callers must hold the Bluetooth runtime permissions before calling [startScan]/[connect]; the UI
 * gates both on [com.meshand.app.MainActivity]'s permission check.
 */
@SuppressLint("MissingPermission")
class MeshtasticClient(context: Context, private val settings: AppSettings) : RadioSessionSource {
    /** All state mutations happen on the main thread; SDK/BLE work runs on their own dispatchers. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val appContext = context.applicationContext
    private val adapter: BluetoothAdapter? =
        appContext.getSystemService(BluetoothManager::class.java)?.adapter

    private val radioListeners = CopyOnWriteArrayList<(RadioTransportEvent) -> Unit>()
    private val clientSeq = AtomicLong(0L)

    /** Single-ingress hooks used by [com.meshand.app.data.repository.NodeRepository] to avoid duplicate collectors. */
    @Volatile
    var rawPacketListener: ((MeshPacket, Instant) -> Unit)? = null

    private val networkPrefs = appContext.getSharedPreferences("private_mesh", Context.MODE_PRIVATE)
    private val mesh = PrivateMesh(
        readPin = { networkPrefs.getString("network", null) },
        storePin = { networkPrefs.edit().putString("network", it).commit() },
    )

    fun isPrivateSession(client: RadioClient): Boolean =
        _session.value === client && client.connection.value == ConnectionState.Connected &&
            mesh.matches(client.channels.value)

    override fun addListener(listener: (RadioTransportEvent) -> Unit) {
        radioListeners.addIfAbsent(listener)
    }

    override fun removeListener(listener: (RadioTransportEvent) -> Unit) {
        radioListeners.remove(listener)
    }

    private fun emitRadioEvent(event: RadioTransportEvent) {
        for (listener in radioListeners) {
            listener(event)
        }
    }

    private val _status = MutableStateFlow<ConnectionStatus>(ConnectionStatus.Disconnected)
    val status: StateFlow<ConnectionStatus> = _status.asStateFlow()

    private val _radios = MutableStateFlow<List<DiscoveredRadio>>(emptyList())
    val radios: StateFlow<List<DiscoveredRadio>> = _radios.asStateFlow()

    /** Only a verified private session is visible to app consumers. */
    private val _session = MutableStateFlow<RadioClient?>(null)
    val session: StateFlow<RadioClient?> = _session.asStateFlow()

    private var scanJob: Job? = null
    private var connectJob: Job? = null

    fun isBluetoothEnabled(): Boolean = adapter?.isEnabled == true

    // ── Scanning ───────────────────────────────────────────────────────────

    /** Only previously paired Meshtastic receivers are candidates for setup. */
    fun startScan() {
        if (scanJob?.isActive == true || _activeRadio.value != null) return
        if (!isBluetoothEnabled()) {
            _status.value = ConnectionStatus.Error("Bluetooth is off")
            return
        }
        _radios.value = emptyList()
        _status.value = ConnectionStatus.Scanning
        Log.i(TAG, "BLE scan started (${SCAN_DURATION})")

        val scanner = Scanner {
            filters { match { services = listOf(BleConstants.MESH_SERVICE_UUID) } }
        }
        scanJob = scope.launch {
            try {
                withTimeoutOrNull(SCAN_DURATION) {
                    scanner.advertisements.collect(::onAdvertisement)
                }
                Log.i(TAG, "BLE scan stopped (timeout), found ${_radios.value.size} radio(s)")
            } catch (e: CancellationException) {
                Log.i(TAG, "BLE scan stopped (cancelled), found ${_radios.value.size} radio(s)")
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "BLE scan failed", e)
                _status.value = ConnectionStatus.Error("Scan failed: ${e.message ?: e::class.simpleName}")
                return@launch
            } finally {
                if (_status.value == ConnectionStatus.Scanning) _status.value = ConnectionStatus.Disconnected
            }
        }
    }

    fun stopScan() {
        scanJob?.cancel()
        scanJob = null
    }

    private fun onAdvertisement(ad: PlatformAdvertisement) {
        if (ad.bondState != PlatformAdvertisement.BondState.Bonded) return
        val radio = DiscoveredRadio(
            name = ad.name ?: ad.peripheralName,
            address = ad.address,
            rssi = ad.rssi,
            bonded = ad.bondState == PlatformAdvertisement.BondState.Bonded,
        )
        _radios.update { current ->
            val existing = current.indexOfFirst { it.address == radio.address }
            if (existing < 0) {
                Log.i(TAG, "Discovered radio: name=${radio.name} address=${radio.address} rssi=${radio.rssi} bonded=${radio.bonded}")
                current + radio
            } else {
                current.toMutableList().also { it[existing] = radio }
            }
        }
    }

    // ── Connection ─────────────────────────────────────────────────────────

    /** The radio the user wants connected, or null when idle. Drives the foreground service. */
    private val _activeRadio = MutableStateFlow<DiscoveredRadio?>(null)
    val activeRadio: StateFlow<DiscoveredRadio?> = _activeRadio.asStateFlow()

    /** The radio from the last session (persisted), for reconnecting without a scan. */
    private fun bonded(address: String): Boolean = runCatching {
        adapter?.getRemoteDevice(address)?.bondState == BluetoothDevice.BOND_BONDED
    }.getOrDefault(false)

    val savedRadio: DiscoveredRadio? get() = settings.savedRadio?.takeIf { bonded(it.address) }

    /** On app start: reconnect to the saved radio unless the user explicitly disconnected. */
    fun connectSavedIfWanted() {
        val radio = savedRadio ?: return
        if (!settings.autoConnect || _activeRadio.value != null) return
        Log.i(TAG, "Auto-connecting to saved radio ${radio.address}")
        connect(radio)
    }

    fun connect(radio: DiscoveredRadio) {
        if (!bonded(radio.address)) {
            _status.value = ConnectionStatus.Error("Pair your Pocket in Android Bluetooth settings first.")
            return
        }
        if (_activeRadio.value?.address == radio.address && connectJob?.isActive == true) {
            Log.w(TAG, "Connect ignored: already connecting/connected to ${radio.address}")
            return
        }
        stopScan()
        settings.savedRadio = radio
        settings.autoConnect = true
        val previous = connectJob
        _activeRadio.value = radio
        connectJob = scope.launch {
            previous?.cancelAndJoin()
            connectLoop(radio)
        }
    }

    fun disconnect() {
        Log.i(TAG, "Disconnect requested")
        settings.autoConnect = false
        _activeRadio.value = null
        val job = connectJob
        connectJob = null
        scope.launch {
            job?.cancelAndJoin() // runs session teardown (non-cancellable) before returning
            _status.value = ConnectionStatus.Disconnected
        }
    }

    /**
     * Keeps [radio] connected until [disconnect]. Each link creates a new SDK client;
     * this loop covers the initial connection (e.g. radio off or out of range at app start) and
     * sessions the SDK gives up on, retrying with backoff.
     */
    private suspend fun connectLoop(radio: DiscoveredRadio) {
        val device = try {
            adapter?.getRemoteDevice(radio.address) ?: error("Bluetooth unavailable")
        } catch (e: Exception) {
            fail("Invalid device: ${e.message}", e)
            _activeRadio.value = null
            return
        }
        Log.i(TAG, "Connection attempt: ${radio.name} ${radio.address}")
        _status.value = ConnectionStatus.Connecting(radio, "Checking paired Pocket")

        var everConnected = false
        var failures = 0
        while (true) {
            if (!bonded(radio.address)) {
                _activeRadio.value = null
                _status.value = ConnectionStatus.Error("Pocket pairing lost. Pair it again in Android Bluetooth settings.")
                return
            }
            val outcome = runSession(radio, device, reconnecting = everConnected)
            if (outcome.connected) {
                everConnected = true
                failures = 0
            }
            failures++
            val backoff = (RETRY_BASE * (1 shl (failures - 1).coerceAtMost(4))).coerceAtMost(RETRY_MAX)
            Log.w(TAG, "Session for ${radio.address} ended: ${outcome.reason}; retrying in $backoff")
            val detail = "${outcome.reason}. Retrying in ${backoff.inWholeSeconds} s"
            _status.value = if (everConnected) {
                ConnectionStatus.Reconnecting(radio, detail)
            } else {
                ConnectionStatus.Connecting(radio, detail)
            }
            delay(backoff)
        }
    }

    private class SessionOutcome(val connected: Boolean, val reason: String)

    /** One SDK session: connect, then stay until the SDK reports the link is gone for good. */
    private suspend fun runSession(radio: DiscoveredRadio, device: BluetoothDevice, reconnecting: Boolean): SessionOutcome {
        if (!reconnecting) _status.value = ConnectionStatus.Connecting(radio, "Opening BLE connection")
        val bleTransport = BleTransport(Peripheral(device), address = radio.address)
        val client = RadioClient.Builder()
            .transport(bleTransport)
            .storage(InMemoryStorageProvider()) // no previous connection's cached channel configuration
            .logger(LogcatLogSink)
            // Read-only toward the radio: don't push the phone's clock on connect.
            .autoSyncTimeOnConnect(false)
            // Optional config-only handshake to bypass Stage 2 (NodeDB download) when it stalls.
            .skipNodeDb(settings.skipNodeDb.value)
            // The outer retry loop rebuilds the SDK and rechecks the channel on every connection.
            .autoReconnect(enabled = false, initialBackoff = 2.seconds, maxBackoff = 30.seconds)
            .build()
        val clientInstanceId = "client-${clientSeq.incrementAndGet()}"
        val ingressTracker = RadioIngressTracker(clientInstanceId = clientInstanceId, transportAddress = radio.address)
        var ownNodeJob: Job? = null

        fun retireActiveToken(reason: String) {
            mesh.close()
            _session.value = null
            val retiring = ingressTracker.retireActive() ?: return
            ownNodeJob?.cancel()
            ownNodeJob = null
            emitRadioEvent(
                RadioTransportEvent.Disconnected(
                    connectionToken = retiring.token,
                    clientInstanceId = clientInstanceId,
                    transportAddress = radio.address,
                    reason = reason,
                    receivedAtUtc = System.currentTimeMillis(),
                    elapsedMs = SystemClock.elapsedRealtime(),
                ),
            )
        }

        Log.i(TAG, "Meshtastic SDK RadioClient initialized ($clientInstanceId) for ${radio.address}")
        // Single ingress for live/buffered packets; captures the immutable ConnectionHandle AND
        // classifies buffered pre-connect / ambiguous packets AT CALLBACK SOURCE.
        val packetsJob = scope.launch {
            client.packets.collect { packet ->
                if (!isPrivateSession(client) || !mesh.accepts(client.channels.value, packet) ||
                    device.bondState != BluetoothDevice.BOND_BONDED || _activeRadio.value?.address != radio.address
                ) return@collect
                val rxUtc = System.currentTimeMillis()
                val rxElapsed = SystemClock.elapsedRealtime()
                val pos = if (packet.decoded?.portnum == org.meshtastic.proto.PortNum.POSITION_APP) {
                    packet.asPosition()
                } else null
                val rxTimeSec = packet.rx_time?.takeIf { it != 0 }?.let { it.toLong() and 0xFFFF_FFFFL }
                val gpsFixTimeSec = pos?.timestamp?.takeIf { it != 0 }?.let { it.toLong() and 0xFFFF_FFFFL }
                val captured = ingressTracker.capturePacket(rxTimeSec, gpsFixTimeSec, rxElapsed)
                if (captured.bufferedUncertain || !captured.isLiveSessionCallback) return@collect
                rawPacketListener?.invoke(packet, Instant.ofEpochMilli(rxUtc))
                val event = try {
                    MeshtasticFlightMapper.toPacketReceived(
                        packet = packet,
                        connectionToken = captured.handle?.token,
                        clientInstanceId = clientInstanceId,
                        transportAddress = radio.address,
                        receivedAtUtc = rxUtc,
                        elapsedMs = rxElapsed,
                        isLiveSessionCallback = captured.isLiveSessionCallback,
                        bufferedUncertain = captured.bufferedUncertain,
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to map packet for flight ingress", e)
                    null
                }
                if (event != null) emitRadioEvent(event)
            }
        }

        val stateJob = scope.launch {
            trackConnectionState(
                client = client,
                radio = radio,
                device = device,
                clientInstanceId = clientInstanceId,
                reconnecting = reconnecting,
                onConnectedTransition = {
                    _session.value = client
                    val nowUtc = System.currentTimeMillis()
                    val nowElapsed = SystemClock.elapsedRealtime()
                    val boundHandle = ingressTracker.onConnected(nowUtc, nowElapsed)
                    val bondedNow = device.bondState == BluetoothDevice.BOND_BONDED
                    val ownHex = client.ownNode.value?.num?.let(MeshtasticFlightMapper::canonicalNodeId)
                    emitRadioEvent(
                        RadioTransportEvent.Connected(
                            connectionToken = boundHandle.token,
                            clientInstanceId = clientInstanceId,
                            transportAddress = radio.address,
                            bonded = bondedNow,
                            reportedOwnNodeId = ownHex,
                            receivedAtUtc = nowUtc,
                            elapsedMs = nowElapsed,
                        ),
                    )
                    ownNodeJob = scope.launch {
                        client.ownNode.collect { info ->
                            if (info != null && !boundHandle.retired) {
                                emitRadioEvent(
                                    RadioTransportEvent.OwnNodeObserved(
                                        connectionToken = boundHandle.token,
                                        clientInstanceId = clientInstanceId,
                                        transportAddress = radio.address,
                                        bonded = device.bondState == BluetoothDevice.BOND_BONDED,
                                        reportedOwnNodeId = MeshtasticFlightMapper.canonicalNodeId(info.num),
                                        receivedAtUtc = System.currentTimeMillis(),
                                        elapsedMs = SystemClock.elapsedRealtime(),
                                    ),
                                )
                            }
                        }
                    }
                },
                onLinkLost = { reason -> retireActiveToken(reason) },
            )
        }
        try {
            client.connect() // suspends until the NodeDB handshake (stage 2) completes
            Log.i(TAG, "Connection success: ${radio.address}, own node=${client.ownNode.value?.num?.let { "!%08x".format(MeshtasticMapper.nodeNumToLong(it)) }}")
            client.connection.first { it is ConnectionState.Disconnected }
            return SessionOutcome(connected = true, reason = "Radio link lost")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Connection failed: ${radio.address}", e)
            return SessionOutcome(connected = false, reason = "Connection failed: ${e.message ?: e::class.simpleName}")
        } finally {
            stateJob.cancel()
            packetsJob.cancel()
            retireActiveToken("Session closed")
            withContext(NonCancellable) {
                _session.value = null
                client.disconnect() // never throws; closes transport + storage handle
                bleTransport.shutdown()
                Log.i(TAG, "Session closed ($clientInstanceId): ${radio.address}")
            }
        }
    }

    private suspend fun trackConnectionState(
        client: RadioClient,
        radio: DiscoveredRadio,
        device: BluetoothDevice,
        clientInstanceId: String,
        reconnecting: Boolean,
        onConnectedTransition: () -> Unit,
        onLinkLost: (String) -> Unit,
    ) {
        var wasConnected = reconnecting
        // Do not expose an SDK session or signal receiver coverage until the private primary is verified.
        client.connection.combine(client.channels) { state, channels -> state to channels }.collect { (state, channels) ->
            Log.d(TAG, "SDK connection state ($clientInstanceId, bonded=${device.bondState == BluetoothDevice.BOND_BONDED}): $state")
            fun progress(detail: String) {
                _status.value = if (wasConnected) {
                    ConnectionStatus.Reconnecting(radio, detail)
                } else {
                    ConnectionStatus.Connecting(radio, detail)
                }
            }
            when (state) {
                is ConnectionState.Connecting -> {
                    onLinkLost("Transport connecting (attempt ${state.attempt})")
                    progress("BLE connect (attempt ${state.attempt})")
                }
                is ConnectionState.Configuring -> {
                    onLinkLost("Handshake configuring (${state.phase})")
                    progress("Meshtastic handshake ${state.phase} (${(state.progress * 100).toInt()}%)")
                }
                is ConnectionState.Reconnecting -> {
                    Log.w(TAG, "Link lost, SDK reconnecting (attempt ${state.attempt}): ${state.cause.message}")
                    onLinkLost("Link lost, reconnecting (attempt ${state.attempt})")
                    wasConnected = true
                    progress("Link lost, reconnecting (attempt ${state.attempt})")
                }
                ConnectionState.Connected -> {
                    if (client.connection.value != ConnectionState.Connected || client.channels.value != channels) return@collect
                    if (_session.value === client && mesh.matches(channels) && bonded(radio.address)) return@collect
                    onLinkLost("Rechecking private network")
                    if (!bonded(radio.address) || !mesh.open(channels)) {
                        _status.value = ConnectionStatus.Error(
                            "Private network blocked. Check pairing and primary BLOODHOUND channel 0 with the same private 32-byte key.",
                        )
                        return@collect
                    }
                    wasConnected = true
                    onConnectedTransition()
                    _status.value = ConnectionStatus.Connected(radio)
                }
                ConnectionState.Disconnected -> onLinkLost("Transport disconnected")
            }
        }
    }

    private fun fail(message: String, cause: Throwable?) {
        Log.e(TAG, message, cause)
        _status.value = ConnectionStatus.Error(message)
    }

    companion object {
        val SCAN_DURATION = 15.seconds
        val RETRY_BASE = 5.seconds
        val RETRY_MAX = 60.seconds
    }
}

/**
 * Forwards SDK logs to Logcat. Protocol payload logging stays at the SDK default (NONE), so
 * packet contents, channel PSKs, and admin keys are never emitted.
 */
private object LogcatLogSink : LogSink {
    override fun log(level: LogLevel, tag: String, message: String, cause: Throwable?) {
        val msg = "[$tag] $message"
        when (level) {
            LogLevel.NONE -> Unit
            LogLevel.VERBOSE -> Log.v(SDK_TAG, msg, cause)
            LogLevel.DEBUG -> Log.d(SDK_TAG, msg, cause)
            LogLevel.INFO -> Log.i(SDK_TAG, msg, cause)
            LogLevel.WARN -> Log.w(SDK_TAG, msg, cause)
            LogLevel.ERROR -> Log.e(SDK_TAG, msg, cause)
        }
    }
}
