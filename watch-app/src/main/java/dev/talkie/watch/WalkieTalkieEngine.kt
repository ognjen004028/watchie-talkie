package dev.talkie.watch

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.sign
import kotlin.math.tanh

/** Direct, local-only radio transport. Audio never leaves the connected peer socket. */
internal class WalkieTalkieEngine(
    context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onStatusChanged(status: String)
        fun onPeersChanged(peers: List<NearbyPeer>)
        fun onConnectionChanged(connected: Boolean)

        /** The other watch was just granted the channel. Called on the main thread. */
        fun onPartnerStartedTalking()
    }

    companion object {
        // Status messages the UI reacts to. Other statuses are informational only.
        const val STATUS_IDLE = "Not connected"
        const val STATUS_WIFI_SEARCHING = "Searching for nearby watches…"
        const val STATUS_BLUETOOTH_SCANNING = "Bluetooth scanning · waiting for nearby watches…"
        const val STATUS_LINKED = "Nearby link established · pairing audio…"
        const val STATUS_READY = "CONNECTED · hold to talk"
        const val STATUS_REQUESTING = "Requesting channel…"
        const val STATUS_TRANSMITTING = "TRANSMITTING · release to stop"
        const val STATUS_LISTENING = "PARTNER TALKING · hold to talk"
        const val STATUS_BUSY = "PARTNER TALKING · try again"
        private const val UNKNOWN_PEER_NAME = "Nearby watch"

        private const val TAG = "WatchTalkieEngine"
        private const val SERVICE_NAME = "WatchTalkie"
        private val SERVICE_UUID: UUID = UUID.fromString("c6a2c7d0-6a77-4e48-9f26-3b7d61d50c91")

        private const val WIFI_PORT = 45871
        private const val WIFI_GROUP_OWNER_INTENT = 6
        private const val WIFI_CONNECT_ATTEMPTS = 20
        private const val WIFI_CONNECT_TIMEOUT_MS = 1_200
        private const val WIFI_RETRY_DELAY_MS = 350L

        private const val SAMPLE_RATE = 16_000
        private const val FRAME_SAMPLES = 320 // 20 ms at 16 kHz
        private const val FRAME_BYTES = FRAME_SAMPLES * 2 // 16-bit PCM

        private const val FRAME_CONTROL = 1
        private const val FRAME_AUDIO = 2
        private const val MAX_FRAME_SIZE = 4096

        private const val HEARTBEAT_INTERVAL_SECONDS = 5L
        private const val HEARTBEAT_TIMEOUT_MS = 20_000L

        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_VOLUME = "playback_volume"

        const val MAX_VOLUME = 10
        private const val DEFAULT_VOLUME = 7
        // Software gain per volume level. Above 1.0 the soft limiter keeps peaks from clipping harshly.
        private val VOLUME_GAINS = floatArrayOf(0f, 0.15f, 0.3f, 0.5f, 0.7f, 1f, 1.3f, 1.7f, 2.1f, 2.6f, 3.2f)
        private const val LIMITER_KNEE = 0.7f
    }

    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val localDeviceId = getOrCreateDeviceId()
    private val localDeviceName = readDeviceName()
    private val peers = ConcurrentHashMap<String, NearbyPeer>()
    private val writeLock = Any()
    private val stateLock = Any()

    @Volatile
    var currentStatus: String = STATUS_IDLE
        private set

    @Volatile
    var isConnected: Boolean = false
        private set

    @Volatile private var closing = false
    @Volatile private var remotePeerId: String? = null
    @Volatile private var activeTalkerId: String? = null
    @Volatile private var wantsToTalk = false
    @Volatile private var capturing = false
    @Volatile private var lastReceivedAt = 0L

    private var input: DataInputStream? = null
    private var output: DataOutputStream? = null
    private var closeTransport: (() -> Unit)? = null
    private var currentTransport: NearbyTransport? = null
    private var heartbeatExecutor: ScheduledExecutorService? = null

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var originalAudioMode = AudioManager.MODE_NORMAL
    private var originalCallVolume = -1
    private var audioModeChanged = false
    private var speakerRouted = false

    /** In-app playback volume, 0..[MAX_VOLUME], kept across sessions. */
    @Volatile
    var playbackVolume: Int = preferences.getInt(KEY_VOLUME, DEFAULT_VOLUME).coerceIn(0, MAX_VOLUME)
        private set

    private val wifiManager = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var wifiChannel: WifiP2pManager.Channel? = null
    private var wifiReceiverRegistered = false
    private var wifiSocketSetupStarted = false
    private var wifiServerSocket: ServerSocket? = null

    private val bluetoothAdapter: BluetoothAdapter? =
        (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private var bluetoothReceiverRegistered = false
    private var bluetoothServerSocket: BluetoothServerSocket? = null
    @Volatile private var bluetoothConnectInFlight = false

    /** True while a link is being negotiated but is not usable yet. */
    val isConnecting: Boolean
        get() = !isConnected && (wifiSocketSetupStarted || bluetoothConnectInFlight)

    private val wifiReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                    if (state != WifiP2pManager.WIFI_P2P_STATE_ENABLED) setStatus("Wi-Fi Direct is disabled on this watch")
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> requestWifiPeers()
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> requestWifiConnectionInfo()
            }
        }
    }

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val device = getBluetoothDevice(intent) ?: return
                    val address = try {
                        device.address
                    } catch (_: SecurityException) {
                        return
                    }
                    val name = try {
                        device.name?.takeIf(String::isNotBlank)
                    } catch (_: SecurityException) {
                        null
                    }
                    peers[address] = NearbyPeer(address, name ?: UNKNOWN_PEER_NAME, NearbyTransport.BLUETOOTH)
                    publishPeers()
                }
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> setStatus("Bluetooth scan complete · select a watch")
            }
        }
    }

    // region Public API

    fun startWifiDiscovery() {
        if (!appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)) {
            setStatus("Wi-Fi Direct is not supported by this watch firmware · try Bluetooth")
            return
        }
        if (!hasWifiPermission()) {
            setStatus("Allow Nearby devices permission to use Wi-Fi Direct")
            return
        }
        val locationManager = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (locationManager?.isLocationEnabled != true) {
            setStatus("Turn on Location in watch settings for Wi-Fi Direct discovery")
            return
        }
        val manager = wifiManager ?: run {
            setStatus("Wi-Fi Direct is not available on this watch")
            return
        }

        try {
            val channel = wifiChannel
                ?: manager.initialize(appContext, Looper.getMainLooper()) {
                    wifiChannel = null
                    setStatus("Wi-Fi Direct stopped · scan again")
                }.also { wifiChannel = it }
            if (channel == null) {
                setStatus("Could not initialize Wi-Fi Direct")
                return
            }
            registerWifiReceiver()
            setStatus(STATUS_WIFI_SEARCHING)
            manager.discoverPeers(channel, wifiActionListener())
        } catch (_: SecurityException) {
            setStatus("Wi-Fi Direct permission denied")
        } catch (error: Exception) {
            setStatus("Could not start Wi-Fi Direct: ${error.reason()}")
        }
    }

    fun connectWifiPeer(address: String) {
        val manager = wifiManager ?: run {
            setStatus("Wi-Fi Direct is not available")
            return
        }
        val channel = wifiChannel ?: run {
            startWifiDiscovery()
            setStatus("Wi-Fi Direct is starting · tap the watch again")
            return
        }
        if (!hasWifiPermission()) {
            setStatus("Allow Nearby devices permission to connect")
            return
        }
        if (isConnected) return

        try {
            val config = WifiP2pConfig().apply {
                deviceAddress = address
                wps.setup = WpsInfo.PBC
                groupOwnerIntent = WIFI_GROUP_OWNER_INTENT
            }
            setStatus("Connecting over Wi-Fi Direct…")
            manager.connect(channel, config, wifiActionListener())
        } catch (_: SecurityException) {
            setStatus("Wi-Fi Direct permission denied")
        } catch (error: Exception) {
            setStatus("Could not connect over Wi-Fi Direct: ${error.reason()}")
        }
    }

    fun startBluetoothDiscovery() {
        val adapter = bluetoothAdapter ?: run {
            setStatus("Bluetooth is not available on this watch")
            return
        }
        if (!hasBluetoothPermissions()) {
            setStatus("Allow Bluetooth nearby-device permissions")
            return
        }
        try {
            if (!adapter.isEnabled) {
                setStatus("Turn on Bluetooth in watch settings")
                return
            }
            registerBluetoothReceiver()
            startBluetoothServer()
            peers.values.removeIf { it.transport == NearbyTransport.BLUETOOTH }
            publishPeers()
            adapter.cancelDiscovery()
            val started = adapter.startDiscovery()
            setStatus(if (started) STATUS_BLUETOOTH_SCANNING else "Could not start Bluetooth scan")
        } catch (_: SecurityException) {
            setStatus("Bluetooth permission denied")
        } catch (error: Exception) {
            setStatus("Could not start Bluetooth: ${error.reason()}")
        }
    }

    /**
     * Accepts incoming Bluetooth links without scanning or asking to be discoverable. Enough for
     * a watch that already knows this one's address, as auto-connect does.
     */
    fun startBluetoothListening() {
        val adapter = bluetoothAdapter ?: run {
            setStatus("Bluetooth is not available on this watch")
            return
        }
        if (!hasBluetoothPermissions()) {
            setStatus("Allow Bluetooth nearby-device permissions")
            return
        }
        try {
            if (!adapter.isEnabled) {
                setStatus("Turn on Bluetooth in watch settings")
                return
            }
            startBluetoothServer()
        } catch (_: SecurityException) {
            setStatus("Bluetooth permission denied")
        }
    }

    fun connectBluetoothPeer(address: String) {
        val adapter = bluetoothAdapter ?: return
        if (!hasBluetoothPermissions()) {
            setStatus("Allow Bluetooth nearby-device permissions")
            return
        }
        if (isConnected) return
        try {
            adapter.cancelDiscovery()
            closeBluetoothServer()
            setStatus("Connecting over Bluetooth…")
            val device = adapter.getRemoteDevice(address)
            bluetoothConnectInFlight = true
            thread(name = "WatchTalkie-BluetoothConnect", isDaemon = true) {
                var socket: BluetoothSocket? = null
                try {
                    socket = device.createRfcommSocketToServiceRecord(SERVICE_UUID)
                    socket.connect()
                    attachTransport(socket.inputStream, socket.outputStream, NearbyTransport.BLUETOOTH) { socket.close() }
                } catch (error: Exception) {
                    quietly { socket?.close() }
                    if (!closing && !isConnected) {
                        setStatus("Bluetooth connection failed: ${error.reason("try again")}")
                        // Listen again so the other watch can still reach this one.
                        startBluetoothServer()
                    }
                } finally {
                    bluetoothConnectInFlight = false
                }
            }
        } catch (_: SecurityException) {
            setStatus("Bluetooth permission denied")
        } catch (error: Exception) {
            setStatus("Could not connect over Bluetooth: ${error.reason()}")
        }
    }

    /** Shows a status message from outside the engine, e.g. auto-connect progress. */
    fun showStatus(status: String) = setStatus(status)

    fun discoveredPeers(): List<NearbyPeer> =
        peers.values.sortedWith(compareBy<NearbyPeer> { it.name.lowercase() }.thenBy { it.transport.name })

    /** Sets and remembers the playback volume; returns the level actually applied. */
    fun setPlaybackVolume(level: Int): Int {
        val clamped = level.coerceIn(0, MAX_VOLUME)
        playbackVolume = clamped
        preferences.edit().putInt(KEY_VOLUME, clamped).apply()
        return clamped
    }

    fun setTalking(talking: Boolean) {
        synchronized(stateLock) {
            if (!isConnected || closing) return
            if (talking) {
                if (wantsToTalk || activeTalkerId != null) return
                wantsToTalk = true
                sendControl("request")
                setStatus(STATUS_REQUESTING)
            } else if (activeTalkerId == localDeviceId) {
                activeTalkerId = null
                stopCapture()
                sendControl("release")
                setStatus(STATUS_READY)
            } else if (wantsToTalk) {
                wantsToTalk = false
                sendControl("cancel")
                setStatus(STATUS_READY)
            }
        }
    }

    fun disconnect() {
        if (closing) return
        endSession(STATUS_IDLE) {
            closeWifiResources()
            closeBluetoothResources()
            audioTrack?.release()
            audioTrack = null
            peers.clear()
            publishPeers()
        }
    }

    // endregion

    // region Session and protocol

    private fun attachTransport(
        inputStream: InputStream,
        outputStream: OutputStream,
        transport: NearbyTransport,
        closeAction: () -> Unit
    ) {
        synchronized(stateLock) {
            if (closing || isConnected) {
                quietly(closeAction)
                return
            }
            input = DataInputStream(inputStream)
            output = DataOutputStream(outputStream)
            closeTransport = closeAction
            currentTransport = transport
            isConnected = true
            remotePeerId = null
            activeTalkerId = null
            wantsToTalk = false
        }

        enterCommunicationAudio()

        if (transport == NearbyTransport.BLUETOOTH) {
            quietly { bluetoothAdapter?.cancelDiscovery() }
        }
        listener.onConnectionChanged(true)
        setStatus(STATUS_LINKED)
        lastReceivedAt = System.currentTimeMillis()
        startHeartbeat()
        sendControl("hello", mapOf("id" to localDeviceId, "name" to localDeviceName))

        thread(name = "WatchTalkie-Reader", isDaemon = true) { readFrames() }
    }

    private fun readFrames() {
        try {
            val stream = input ?: return
            while (!closing && isConnected) {
                val frameLength = stream.readInt()
                if (frameLength !in 1..MAX_FRAME_SIZE) throw IOException("Invalid frame length")
                val frameType = stream.readUnsignedByte()
                val payload = ByteArray(frameLength - 1)
                stream.readFully(payload)
                lastReceivedAt = System.currentTimeMillis()
                when (frameType) {
                    FRAME_CONTROL -> handleControl(payload)
                    FRAME_AUDIO -> handleAudio(payload)
                    else -> throw IOException("Unknown frame type")
                }
            }
        } catch (error: Exception) {
            if (!closing && isConnected) {
                Log.i(TAG, "Peer connection ended", error)
                handleTransportLost("Peer disconnected")
            }
        }
    }

    private fun handleControl(payload: ByteArray) {
        val message = try {
            JSONObject(payload.toString(Charsets.UTF_8))
        } catch (_: Exception) {
            handleTransportLost("Invalid message from nearby watch")
            return
        }
        when (message.optString("type")) {
            "hello" -> {
                val peerId = message.optString("id").takeIf(String::isNotBlank) ?: run {
                    handleTransportLost("Nearby watch sent an invalid identity")
                    return
                }
                remotePeerId = peerId
                val name = message.optString("name").takeIf(String::isNotBlank) ?: UNKNOWN_PEER_NAME
                setStatus("CONNECTED · $name · hold to talk")
            }
            "request" -> handleRemoteRequest()
            "grant" -> handleGrant()
            "busy" -> synchronized(stateLock) {
                if (wantsToTalk) {
                    wantsToTalk = false
                    setStatus(STATUS_BUSY)
                }
            }
            "release" -> synchronized(stateLock) {
                if (activeTalkerId == remotePeerId) {
                    activeTalkerId = null
                    stopPlayback()
                    setStatus(STATUS_READY)
                }
            }
            "ping" -> sendControl("pong")
            "pong", "cancel" -> Unit
        }
    }

    private fun handleGrant() {
        synchronized(stateLock) {
            if (wantsToTalk && activeTalkerId == null) {
                wantsToTalk = false
                activeTalkerId = localDeviceId
                if (startCapture()) {
                    setStatus(STATUS_TRANSMITTING)
                } else {
                    activeTalkerId = null
                    sendControl("release")
                }
            } else if (activeTalkerId != localDeviceId) {
                sendControl("release")
            }
        }
    }

    private fun handleRemoteRequest() {
        synchronized(stateLock) {
            val peerId = remotePeerId ?: return
            if (activeTalkerId != null) {
                sendControl("busy")
                return
            }
            if (wantsToTalk) {
                // Both sides asked at once: the higher device ID keeps the channel.
                if (localDeviceId < peerId) {
                    sendControl("busy")
                    return
                }
                wantsToTalk = false
            }
            if (!startPlayback()) {
                sendControl("busy")
                return
            }
            activeTalkerId = peerId
            sendControl("grant")
            setStatus(STATUS_LISTENING)
            mainHandler.post { listener.onPartnerStartedTalking() }
        }
    }

    private fun handleAudio(payload: ByteArray) {
        val peerId = remotePeerId ?: return
        if (activeTalkerId != peerId) return
        val samples = ImaAdpcm.decode(payload, FRAME_SAMPLES) ?: return
        applyGain(samples, VOLUME_GAINS[playbackVolume])
        val track = ensureAudioTrack() ?: return
        try {
            track.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING)
        } catch (error: Exception) {
            Log.w(TAG, "Could not play received audio", error)
        }
    }

    private fun sendControl(type: String, extra: Map<String, String> = emptyMap()) {
        val message = JSONObject().put("type", type)
        extra.forEach { (key, value) -> message.put(key, value) }
        sendFrame(FRAME_CONTROL, message.toString().toByteArray(Charsets.UTF_8))
    }

    private fun sendFrame(type: Int, payload: ByteArray): Boolean {
        val stream = output ?: return false
        return try {
            synchronized(writeLock) {
                stream.writeInt(payload.size + 1)
                stream.writeByte(type)
                stream.write(payload)
                stream.flush()
            }
            true
        } catch (_: Exception) {
            if (!closing) handleTransportLost("Connection interrupted")
            false
        }
    }

    private fun handleTransportLost(message: String) {
        if (closing || !isConnected) return
        endSession(message) { lostTransport ->
            when (lostTransport) {
                NearbyTransport.WIFI_DIRECT -> closeWifiResources()
                NearbyTransport.BLUETOOTH -> closeBluetoothServer()
                null -> Unit
            }
        }
    }

    /** Stops audio, closes the peer link, runs [releaseRadios] and reports [status]. */
    private inline fun endSession(status: String, releaseRadios: (lostTransport: NearbyTransport?) -> Unit) {
        closing = true
        synchronized(stateLock) {
            wantsToTalk = false
            activeTalkerId = null
        }
        stopCapture()
        stopPlayback()
        val lostTransport = currentTransport
        closeCurrentTransport()
        isConnected = false
        remotePeerId = null
        releaseRadios(lostTransport)
        restoreAudioMode()
        listener.onConnectionChanged(false)
        setStatus(status)
        closing = false
    }

    private fun startHeartbeat() {
        heartbeatExecutor?.shutdownNow()
        heartbeatExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "WatchTalkie-Heartbeat").apply { isDaemon = true }
        }.also { executor ->
            executor.scheduleAtFixedRate({
                if (!isConnected || closing) return@scheduleAtFixedRate
                if (System.currentTimeMillis() - lastReceivedAt > HEARTBEAT_TIMEOUT_MS) {
                    handleTransportLost("Nearby watch connection timed out")
                } else {
                    sendControl("ping")
                }
            }, HEARTBEAT_INTERVAL_SECONDS, HEARTBEAT_INTERVAL_SECONDS, TimeUnit.SECONDS)
        }
    }

    private fun closeCurrentTransport() {
        heartbeatExecutor?.shutdownNow()
        heartbeatExecutor = null
        val closeAction = closeTransport
        closeTransport = null
        currentTransport = null
        input = null
        output = null
        quietly { closeAction?.invoke() }
    }

    // endregion

    // region Audio

    private fun startCapture(): Boolean {
        if (capturing) return true
        if (!isConnected) return false
        val minimumBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minimumBuffer <= 0) {
            setStatus("Microphone format is not supported")
            return false
        }

        val record = try {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(pcmFormat(AudioFormat.CHANNEL_IN_MONO))
                .setBufferSizeInBytes(maxOf(minimumBuffer, FRAME_BYTES * 4))
                .build()
        } catch (error: Exception) {
            setStatus("Could not open microphone: ${error.reason()}")
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            setStatus("Could not initialize microphone")
            return false
        }

        audioRecord = record
        capturing = true
        try {
            record.startRecording()
        } catch (error: Exception) {
            capturing = false
            audioRecord = null
            record.release()
            setStatus("Could not start microphone: ${error.reason()}")
            return false
        }

        thread(name = "WatchTalkie-Microphone", isDaemon = true) { streamMicrophone(record) }
        return true
    }

    private fun streamMicrophone(record: AudioRecord) {
        val samples = ShortArray(FRAME_SAMPLES)
        try {
            while (capturing && isConnected && activeTalkerId == localDeviceId) {
                var offset = 0
                while (offset < samples.size && capturing) {
                    val count = record.read(samples, offset, samples.size - offset, AudioRecord.READ_BLOCKING)
                    if (count <= 0) break
                    offset += count
                }
                if (offset == samples.size && capturing) sendFrame(FRAME_AUDIO, ImaAdpcm.encode(samples))
            }
        } catch (error: Exception) {
            if (!closing) Log.w(TAG, "Microphone stream stopped", error)
        } finally {
            quietly { record.stop() }
            record.release()
            if (audioRecord === record) audioRecord = null
            capturing = false
        }
    }

    private fun stopCapture() {
        capturing = false
        audioRecord?.let { record -> quietly { record.stop() } }
    }

    private fun startPlayback(): Boolean {
        val track = ensureAudioTrack() ?: return false
        return try {
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
            true
        } catch (error: Exception) {
            Log.w(TAG, "Could not start audio playback", error)
            false
        }
    }

    private fun stopPlayback() {
        // The output route may disappear while the watch is changing devices.
        quietly {
            audioTrack?.pause()
            audioTrack?.flush()
        }
    }

    private fun ensureAudioTrack(): AudioTrack? {
        audioTrack?.let { return it }
        return try {
            val minimumBuffer = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minimumBuffer <= 0) return null
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(pcmFormat(AudioFormat.CHANNEL_OUT_MONO))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(minimumBuffer, FRAME_BYTES * 6))
                .build()
                .also { audioTrack = it }
        } catch (error: Exception) {
            Log.w(TAG, "Could not create audio output", error)
            null
        }
    }

    private fun pcmFormat(channelMask: Int): AudioFormat = AudioFormat.Builder()
        .setSampleRate(SAMPLE_RATE)
        .setChannelMask(channelMask)
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .build()

    /** Scales [samples] in place, softly compressing peaks above [LIMITER_KNEE] of full scale. */
    private fun applyGain(samples: ShortArray, gain: Float) {
        if (gain == 1f) return
        for (i in samples.indices) {
            val value = samples[i] * gain / 32768f
            val magnitude = abs(value)
            val limited = if (magnitude <= LIMITER_KNEE) {
                magnitude
            } else {
                LIMITER_KNEE + (1f - LIMITER_KNEE) * tanh((magnitude - LIMITER_KNEE) / (1f - LIMITER_KNEE))
            }
            samples[i] = (sign(value) * limited * Short.MAX_VALUE).toInt().toShort()
        }
    }

    /**
     * Voice audio plays on the call stream, whose volume is separate from media volume and is
     * often low. Max it out for the session (the in-app volume scales from there) and make sure
     * output goes to the speaker rather than an earpiece.
     */
    private fun enterCommunicationAudio() {
        try {
            originalAudioMode = audioManager.mode
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            audioModeChanged = true
        } catch (error: Exception) {
            Log.w(TAG, "Could not set communication audio mode", error)
        }
        try {
            originalCallVolume = audioManager.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
            audioManager.setStreamVolume(
                AudioManager.STREAM_VOICE_CALL,
                audioManager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL),
                0
            )
        } catch (error: Exception) {
            originalCallVolume = -1
            Log.w(TAG, "Could not raise call volume", error)
        }
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                val current = audioManager.communicationDevice
                if (current == null || current.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) {
                    val speaker = audioManager.availableCommunicationDevices
                        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    if (speaker != null) speakerRouted = audioManager.setCommunicationDevice(speaker)
                }
            } catch (error: Exception) {
                Log.w(TAG, "Could not route audio to the speaker", error)
            }
        }
    }

    private fun restoreAudioMode() {
        // The system may already have changed the audio route.
        if (speakerRouted && Build.VERSION.SDK_INT >= 31) quietly { audioManager.clearCommunicationDevice() }
        speakerRouted = false
        if (originalCallVolume >= 0) {
            quietly { audioManager.setStreamVolume(AudioManager.STREAM_VOICE_CALL, originalCallVolume, 0) }
            originalCallVolume = -1
        }
        if (audioModeChanged) quietly { audioManager.mode = originalAudioMode }
        audioModeChanged = false
    }

    // endregion

    // region Wi-Fi Direct

    private fun wifiActionListener() = object : WifiP2pManager.ActionListener {
        override fun onSuccess() = Unit
        override fun onFailure(reason: Int) = setStatus(wifiFailureMessage(reason))
    }

    private fun registerWifiReceiver() {
        if (wifiReceiverRegistered) return
        wifiReceiverRegistered = registerSystemReceiver(
            wifiReceiver,
            "Could not monitor Wi-Fi Direct",
            WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION,
            WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION,
            WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION
        )
    }

    private fun requestWifiPeers() {
        val manager = wifiManager ?: return
        val channel = wifiChannel ?: return
        if (!hasWifiPermission()) return
        try {
            manager.requestPeers(channel) { list ->
                val visible = list.deviceList.filter { it.deviceAddress.isNotBlank() }
                visible.forEach { device ->
                    val name = device.deviceName?.takeIf(String::isNotBlank) ?: UNKNOWN_PEER_NAME
                    peers[device.deviceAddress] = NearbyPeer(device.deviceAddress, name, NearbyTransport.WIFI_DIRECT)
                }
                val visibleIds = visible.map { it.deviceAddress }.toSet()
                peers.entries.removeIf { it.value.transport == NearbyTransport.WIFI_DIRECT && it.key !in visibleIds }
                publishPeers()
            }
        } catch (_: SecurityException) {
            setStatus("Wi-Fi Direct permission denied")
        }
    }

    private fun requestWifiConnectionInfo() {
        val manager = wifiManager ?: return
        val channel = wifiChannel ?: return
        if (!hasWifiPermission() || wifiSocketSetupStarted) return
        try {
            manager.requestConnectionInfo(channel) { info ->
                if (!info.groupFormed || wifiSocketSetupStarted || isConnected) return@requestConnectionInfo
                wifiSocketSetupStarted = true
                setStatus("Wi-Fi Direct connected · opening audio link…")
                if (info.isGroupOwner) {
                    startWifiServer()
                    return@requestConnectionInfo
                }
                val address = info.groupOwnerAddress?.hostAddress
                if (address.isNullOrBlank()) {
                    wifiSocketSetupStarted = false
                    setStatus("Could not find the Wi-Fi Direct host")
                } else {
                    connectWifiClient(address)
                }
            }
        } catch (_: SecurityException) {
            setStatus("Wi-Fi Direct permission denied")
        }
    }

    private fun startWifiServer() {
        thread(name = "WatchTalkie-WifiAccept", isDaemon = true) {
            try {
                val server = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(WIFI_PORT), 1)
                }
                wifiServerSocket = server
                val socket = server.accept()
                socket.tcpNoDelay = true
                attachTransport(socket.getInputStream(), socket.getOutputStream(), NearbyTransport.WIFI_DIRECT) { socket.close() }
            } catch (error: Exception) {
                if (!closing && !isConnected) {
                    wifiSocketSetupStarted = false
                    setStatus("Wi-Fi Direct link failed: ${error.reason("could not accept peer")}")
                }
            } finally {
                quietly { wifiServerSocket?.close() }
                wifiServerSocket = null
            }
        }
    }

    private fun connectWifiClient(host: String) {
        thread(name = "WatchTalkie-WifiConnect", isDaemon = true) {
            var connected: Socket? = null
            var lastError: Exception? = null
            for (attempt in 1..WIFI_CONNECT_ATTEMPTS) {
                if (closing || isConnected) return@thread
                val candidate = Socket()
                try {
                    candidate.tcpNoDelay = true
                    candidate.connect(InetSocketAddress(host, WIFI_PORT), WIFI_CONNECT_TIMEOUT_MS)
                    connected = candidate
                    break
                } catch (error: Exception) {
                    lastError = error
                    quietly { candidate.close() }
                    if (attempt < WIFI_CONNECT_ATTEMPTS) Thread.sleep(WIFI_RETRY_DELAY_MS)
                }
            }
            val socket = connected
            if (socket != null) {
                attachTransport(socket.getInputStream(), socket.getOutputStream(), NearbyTransport.WIFI_DIRECT) { socket.close() }
            } else if (!closing && !isConnected) {
                wifiSocketSetupStarted = false
                setStatus("Wi-Fi Direct link failed: ${lastError?.message ?: "host did not respond"}")
            }
        }
    }

    private fun closeWifiResources() {
        quietly {
            val manager = wifiManager
            val channel = wifiChannel
            if (manager != null && channel != null && hasWifiPermission()) {
                manager.stopPeerDiscovery(channel, null)
                manager.removeGroup(channel, null)
            }
        }
        quietly { wifiServerSocket?.close() }
        wifiServerSocket = null
        wifiSocketSetupStarted = false
        if (wifiReceiverRegistered) {
            quietly { appContext.unregisterReceiver(wifiReceiver) }
            wifiReceiverRegistered = false
        }
        wifiChannel = null
    }

    private fun wifiFailureMessage(reason: Int): String = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> "Wi-Fi Direct is not supported · try Bluetooth"
        WifiP2pManager.BUSY -> "Wi-Fi Direct is busy · try again"
        WifiP2pManager.ERROR -> "Wi-Fi Direct error · check Wi-Fi settings"
        else -> "Wi-Fi Direct failed (code $reason)"
    }

    // endregion

    // region Bluetooth

    private fun registerBluetoothReceiver() {
        if (bluetoothReceiverRegistered) return
        bluetoothReceiverRegistered = registerSystemReceiver(
            bluetoothReceiver,
            "Could not monitor Bluetooth",
            BluetoothDevice.ACTION_FOUND,
            BluetoothAdapter.ACTION_DISCOVERY_FINISHED
        )
    }

    private fun startBluetoothServer() {
        if (bluetoothServerSocket != null || !hasBluetoothPermissions()) return
        try {
            val server = bluetoothAdapter?.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SERVICE_UUID) ?: return
            bluetoothServerSocket = server
            thread(name = "WatchTalkie-BluetoothAccept", isDaemon = true) {
                try {
                    val socket = server.accept()
                    attachTransport(socket.inputStream, socket.outputStream, NearbyTransport.BLUETOOTH) { socket.close() }
                } catch (error: Exception) {
                    if (!closing && !isConnected) Log.i(TAG, "Bluetooth accept ended", error)
                } finally {
                    quietly { server.close() }
                    if (bluetoothServerSocket === server) bluetoothServerSocket = null
                }
            }
        } catch (error: Exception) {
            setStatus("Could not listen for Bluetooth peers: ${error.reason()}")
        }
    }

    private fun closeBluetoothServer() {
        quietly { bluetoothServerSocket?.close() }
        bluetoothServerSocket = null
    }

    private fun closeBluetoothResources() {
        quietly { bluetoothAdapter?.cancelDiscovery() }
        closeBluetoothServer()
        if (bluetoothReceiverRegistered) {
            quietly { appContext.unregisterReceiver(bluetoothReceiver) }
            bluetoothReceiverRegistered = false
        }
    }

    private fun getBluetoothDevice(intent: Intent): BluetoothDevice? = try {
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    } catch (_: Exception) {
        null
    }

    // endregion

    // region Helpers

    /** Registers [receiver] for system broadcasts; reports [failureStatus] and returns false on error. */
    private fun registerSystemReceiver(receiver: BroadcastReceiver, failureStatus: String, vararg actions: String): Boolean {
        val filter = IntentFilter().apply { actions.forEach(::addAction) }
        return try {
            if (Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                appContext.registerReceiver(receiver, filter)
            }
            true
        } catch (error: Exception) {
            setStatus("$failureStatus: ${error.reason()}")
            false
        }
    }

    private fun hasWifiPermission(): Boolean = isGranted(
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION
    )

    private fun hasBluetoothPermissions(): Boolean =
        Build.VERSION.SDK_INT < 31 || isGranted(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_ADVERTISE
        )

    private fun isGranted(vararg permissions: String): Boolean =
        permissions.all { appContext.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun publishPeers() {
        val snapshot = discoveredPeers()
        mainHandler.post { listener.onPeersChanged(snapshot) }
    }

    private fun setStatus(status: String) {
        currentStatus = status
        mainHandler.post { listener.onStatusChanged(status) }
    }

    private fun getOrCreateDeviceId(): String {
        preferences.getString(KEY_DEVICE_ID, null)?.takeIf(String::isNotBlank)?.let { return it }
        return UUID.randomUUID().toString().also {
            preferences.edit().putString(KEY_DEVICE_ID, it).apply()
        }
    }

    private fun readDeviceName(): String {
        val configured = try {
            Settings.Global.getString(appContext.contentResolver, Settings.Global.DEVICE_NAME)
        } catch (_: Exception) {
            null
        }
        return configured?.takeIf(String::isNotBlank) ?: Build.MODEL.ifBlank { "Galaxy Watch" }
    }

    // endregion
}

private fun Throwable.reason(fallback: String = "unknown error"): String = message ?: fallback

/** Runs [block], ignoring failures from resources that may already be closed. */
private inline fun quietly(block: () -> Unit) {
    try {
        block()
    } catch (_: Exception) {
    }
}
