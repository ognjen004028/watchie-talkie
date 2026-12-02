package dev.talkie.watch

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Direct watch-to-watch link over Bluetooth RFCOMM. Audio never leaves the connected peer socket. */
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

        /** The other watch keyed Morse. Called on the main thread. */
        fun onMorseSignal(signal: MorseSignal)
    }

    companion object {
        // Status messages the UI reacts to. Other statuses are informational only.
        const val STATUS_IDLE = "Not connected"
        const val STATUS_SCANNING = "Scanning for nearby watches…"
        const val STATUS_LINKED = "Nearby link established · pairing audio…"
        const val STATUS_READY = "CONNECTED · hold to talk"
        const val STATUS_REQUESTING = "Requesting channel…"
        const val STATUS_TRANSMITTING = "TRANSMITTING · release to stop"
        const val STATUS_LISTENING = "PARTNER TALKING · hold to talk"
        const val STATUS_BUSY = "PARTNER TALKING · try again"
        private const val UNKNOWN_PEER_NAME = "Watch"

        private const val TAG = "WatchTalkieEngine"
        private const val SERVICE_NAME = "WatchTalkie"
        private val SERVICE_UUID: UUID = UUID.fromString("c6a2c7d0-6a77-4e48-9f26-3b7d61d50c91")

        private const val SAMPLE_RATE = 16_000
        private const val FRAME_SAMPLES = 320 // 20 ms at 16 kHz
        private const val FRAME_BYTES = FRAME_SAMPLES * 2 // 16-bit PCM

        private const val FRAME_CONTROL = 1
        private const val FRAME_AUDIO = 2
        private const val MAX_FRAME_SIZE = 4096

        // A dropped Bluetooth link already fails the socket; the ping catches a peer that hangs.
        private const val HEARTBEAT_INTERVAL_SECONDS = 30L
        private const val HEARTBEAT_TIMEOUT_MS = 75_000L

        /** Keeps the CPU awake this long after link traffic, then lets the watch sleep. */
        private const val ACTIVITY_WAKE_MS = 5_000L
        /** Re-arm the wake lock at most this often; voice frames arrive every 20 ms. */
        private const val ACTIVITY_WAKE_REFRESH_MS = 1_000L
        /**
         * Leave call audio mode once no audio has played for this long. Shorter than
         * [ACTIVITY_WAKE_MS], so the watch is still awake to do it after the last voice frame.
         */
        private const val AUDIO_IDLE_MS = 4_000L

        private const val KEY_DEVICE_ID = "device_id"
    }

    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val audioSettings = AudioSettings(appContext)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val activityWakeLock = (appContext.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WatchTalkie:LinkActivity")
        .apply { setReferenceCounted(false) }
    @Volatile private var activityWakeArmedAt = 0L
    private val audioModeLock = Any()
    private var communicationAudioActive = false
    private val leaveCommunicationAudio = Runnable { leaveCommunicationAudioIfIdle() }
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val localDeviceId = getOrCreateDeviceId()
    private val peers = ConcurrentHashMap<String, NearbyPeer>()
    private val writeLock = Any()
    private val stateLock = Any()

    @Volatile
    var currentStatus: String = STATUS_IDLE
        private set

    @Volatile
    var isConnected: Boolean = false
        private set

    /** The watch on the other end of the current link, or null while unlinked. */
    @Volatile
    var connectedPeer: NearbyPeer? = null
        private set

    @Volatile private var closing = false
    @Volatile private var remotePeerId: String? = null
    @Volatile private var activeTalkerId: String? = null
    @Volatile private var wantsToTalk = false
    @Volatile private var capturing = false
    @Volatile private var lastReceivedAt = 0L

    private var input: DataInputStream? = null
    private var output: DataOutputStream? = null
    private var socket: BluetoothSocket? = null
    private var heartbeatExecutor: ScheduledExecutorService? = null

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var originalAudioMode = AudioManager.MODE_NORMAL
    private var originalCallVolume = -1
    private var audioModeChanged = false
    private var speakerRouted = false

    private val bluetoothAdapter: BluetoothAdapter? =
        (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private var receiverRegistered = false
    private var serverSocket: BluetoothServerSocket? = null
    @Volatile private var connectInFlight = false

    /** True while an outgoing link is being opened but is not usable yet. */
    val isConnecting: Boolean
        get() = !isConnected && connectInFlight

    private val discoveryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val device = intent.parcelable<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                    // Scans also find phones, earbuds, TVs and the like; only list watches.
                    val deviceClass = intent.parcelable<BluetoothClass>(BluetoothDevice.EXTRA_CLASS)
                    if (!isWearable(deviceClass ?: device.safeClass())) return
                    addPeer(device)
                    publishPeers()
                }
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> if (!isConnected && currentStatus == STATUS_SCANNING) {
                    setStatus(if (peers.isEmpty()) "No watches found · try Make visible" else "Scan complete · tap a watch")
                }
            }
        }
    }

    // region Public API

    /** Lists paired watches, scans for others and accepts incoming links. */
    fun startDiscovery() {
        val adapter = readyAdapter() ?: return
        try {
            registerReceiver()
            startServer()
            peers.clear()
            addPairedWatches(adapter)
            publishPeers()
            adapter.cancelDiscovery()
            val started = adapter.startDiscovery()
            setStatus(if (started) STATUS_SCANNING else "Could not start Bluetooth scan")
        } catch (_: SecurityException) {
            setStatus("Bluetooth permission denied")
        } catch (error: Exception) {
            setStatus("Could not start Bluetooth: ${error.reason()}")
        }
    }

    /**
     * Accepts incoming links and lists paired watches, without scanning. Enough for a watch that
     * already knows this one's address, as auto-connect does.
     */
    fun startListening() {
        val adapter = readyAdapter() ?: return
        try {
            startServer()
            addPairedWatches(adapter)
            publishPeers()
        } catch (_: SecurityException) {
            setStatus("Bluetooth permission denied")
        }
    }

    fun connect(address: String) {
        val adapter = bluetoothAdapter ?: return
        if (!hasBluetoothPermissions()) {
            setStatus("Allow Bluetooth nearby-device permissions")
            return
        }
        if (isConnected || connectInFlight) return
        try {
            adapter.cancelDiscovery()
            closeServer()
            setStatus("Connecting…")
            val device = adapter.getRemoteDevice(address)
            connectInFlight = true
            thread(name = "WatchTalkie-Connect", isDaemon = true) {
                var candidate: BluetoothSocket? = null
                try {
                    candidate = device.createRfcommSocketToServiceRecord(SERVICE_UUID)
                    candidate.connect()
                    attachTransport(candidate)
                } catch (error: Exception) {
                    quietly { candidate?.close() }
                    if (!closing && !isConnected) {
                        // Bluetooth reports an unreachable peer as a cryptic socket read failure.
                        Log.i(TAG, "Outgoing connection failed", error)
                        val name = peers[address]?.name ?: "the other watch"
                        setStatus("Could not reach $name · is Watch Talkie open on it?")
                        // Listen again so the other watch can still reach this one.
                        startServer()
                    }
                } finally {
                    connectInFlight = false
                }
            }
        } catch (_: SecurityException) {
            setStatus("Bluetooth permission denied")
        } catch (error: Exception) {
            setStatus("Could not connect: ${error.reason()}")
        }
    }

    /** Shows a status message from outside the engine, e.g. auto-connect progress. */
    fun showStatus(status: String) = setStatus(status)

    /** Paired watches first, then the rest, each by name. */
    fun discoveredPeers(): List<NearbyPeer> =
        peers.values.sortedWith(compareBy<NearbyPeer> { !it.paired }.thenBy { it.name.lowercase() })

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

    fun sendMorse(signal: MorseSignal) {
        if (!isConnected || closing) return
        sendControl(MorseSignal.MESSAGE_TYPE, signal.toJsonFields())
    }

    fun disconnect() {
        if (closing) return
        endSession(STATUS_IDLE) {
            closeBluetoothResources()
            audioTrack?.release()
            audioTrack = null
            peers.clear()
            publishPeers()
        }
    }

    // endregion

    // region Session and protocol

    private fun attachTransport(link: BluetoothSocket) {
        synchronized(stateLock) {
            if (closing || isConnected) {
                quietly { link.close() }
                return
            }
            input = DataInputStream(link.inputStream)
            output = DataOutputStream(link.outputStream)
            socket = link
            connectedPeer = peerFor(link.remoteDevice)
            isConnected = true
            remotePeerId = null
            activeTalkerId = null
            wantsToTalk = false
        }

        keepAwakeBriefly()
        quietly { bluetoothAdapter?.cancelDiscovery() }
        listener.onConnectionChanged(true)
        setStatus(STATUS_LINKED)
        lastReceivedAt = SystemClock.uptimeMillis()
        startHeartbeat()
        sendControl("hello", mapOf("id" to localDeviceId, "name" to readDeviceName()))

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
                lastReceivedAt = SystemClock.uptimeMillis()
                keepAwakeBriefly()
                when (frameType) {
                    FRAME_CONTROL -> handleControl(payload)
                    FRAME_AUDIO -> handleAudio(payload)
                    else -> throw IOException("Unknown frame type")
                }
            }
        } catch (error: Exception) {
            if (!closing && isConnected) {
                Log.i(TAG, "Peer connection ended", error)
                handleTransportLost("Other watch disconnected")
            }
        }
    }

    private fun handleControl(payload: ByteArray) {
        val message = try {
            JSONObject(payload.toString(Charsets.UTF_8))
        } catch (_: Exception) {
            handleTransportLost("Invalid message from the other watch")
            return
        }
        when (message.optString("type")) {
            "hello" -> {
                val peerId = message.optString("id").takeIf(String::isNotBlank) ?: run {
                    handleTransportLost("The other watch sent an invalid identity")
                    return
                }
                remotePeerId = peerId
                val name = message.optString("name").takeIf(String::isNotBlank)
                if (name != null) connectedPeer = connectedPeer?.copy(name = name)
                setStatus("CONNECTED · ${name ?: connectedPeer?.name ?: UNKNOWN_PEER_NAME} · hold to talk")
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
            MorseSignal.MESSAGE_TYPE -> MorseSignal.fromJson(message)?.let { signal ->
                mainHandler.post { listener.onMorseSignal(signal) }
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
        AudioSettings.applyGain(samples, audioSettings.speakerGain)
        val track = ensureAudioTrack() ?: return
        try {
            track.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING)
        } catch (error: Exception) {
            Log.w(TAG, "Could not play received audio", error)
        }
    }

    private fun sendControl(type: String, extra: Map<String, Any> = emptyMap()) {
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
        endSession(message) { closeServer() }
    }

    /** Stops audio, closes the peer link, runs [releaseRadio] and reports [status]. */
    private inline fun endSession(status: String, releaseRadio: () -> Unit) {
        closing = true
        synchronized(stateLock) {
            wantsToTalk = false
            activeTalkerId = null
        }
        stopCapture()
        stopPlayback()
        closeCurrentTransport()
        isConnected = false
        remotePeerId = null
        connectedPeer = null
        releaseRadio()
        mainHandler.removeCallbacks(leaveCommunicationAudio)
        synchronized(audioModeLock) { restoreAudioMode() }
        quietly { if (activityWakeLock.isHeld) activityWakeLock.release() }
        activityWakeArmedAt = 0L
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
                // Uptime stops while the watch sleeps, so a long doze is not mistaken for silence.
                if (SystemClock.uptimeMillis() - lastReceivedAt > HEARTBEAT_TIMEOUT_MS) {
                    handleTransportLost("Connection to the other watch timed out")
                } else {
                    sendControl("ping")
                }
            }, HEARTBEAT_INTERVAL_SECONDS, HEARTBEAT_INTERVAL_SECONDS, TimeUnit.SECONDS)
        }
    }

    private fun closeCurrentTransport() {
        heartbeatExecutor?.shutdownNow()
        heartbeatExecutor = null
        val link = socket
        socket = null
        input = null
        output = null
        quietly { link?.close() }
    }

    // endregion

    // region Audio

    private fun startCapture(): Boolean {
        if (capturing) return true
        if (!isConnected) return false
        keepCommunicationAudio()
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
                if (offset == samples.size && capturing) {
                    AudioSettings.applyGain(samples, audioSettings.micGain)
                    sendFrame(FRAME_AUDIO, ImaAdpcm.encode(samples))
                }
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
        keepCommunicationAudio()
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

    /**
     * Enters call audio mode for voice or a Morse beep and keeps it until audio has been idle for
     * [AUDIO_IDLE_MS], so the audio hardware is not held in call mode between transmissions.
     */
    fun keepCommunicationAudio() {
        if (!isConnected) return
        synchronized(audioModeLock) {
            if (!communicationAudioActive) {
                enterCommunicationAudio()
                communicationAudioActive = true
            }
        }
        mainHandler.removeCallbacks(leaveCommunicationAudio)
        mainHandler.postDelayed(leaveCommunicationAudio, AUDIO_IDLE_MS)
    }

    private fun leaveCommunicationAudioIfIdle() {
        if (capturing || activeTalkerId != null) {
            mainHandler.postDelayed(leaveCommunicationAudio, AUDIO_IDLE_MS)
            return
        }
        synchronized(audioModeLock) { restoreAudioMode() }
    }

    /**
     * Holds the CPU awake briefly after link traffic so the reply, playback or Morse timing can
     * run; between messages the watch is free to sleep, and incoming Bluetooth data wakes it.
     */
    private fun keepAwakeBriefly() {
        val now = SystemClock.uptimeMillis()
        if (now - activityWakeArmedAt < ACTIVITY_WAKE_REFRESH_MS) return
        activityWakeArmedAt = now
        quietly { activityWakeLock.acquire(ACTIVITY_WAKE_MS) }
    }

    /**
     * Voice audio plays on the call stream, whose volume is separate from media volume and is
     * often low. Max it out while audio plays (the in-app volume scales from there) and make sure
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
        communicationAudioActive = false
    }

    // endregion

    // region Bluetooth

    /** The adapter, once permissions are granted and Bluetooth is on; otherwise reports why not. */
    private fun readyAdapter(): BluetoothAdapter? {
        val adapter = bluetoothAdapter ?: run {
            setStatus("Bluetooth is not available on this watch")
            return null
        }
        if (!hasBluetoothPermissions()) {
            setStatus("Allow Bluetooth nearby-device permissions")
            return null
        }
        if (!adapter.isEnabled) {
            setStatus("Turn on Bluetooth in watch settings")
            return null
        }
        return adapter
    }

    private fun registerReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        receiverRegistered = try {
            if (Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(discoveryReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                appContext.registerReceiver(discoveryReceiver, filter)
            }
            true
        } catch (error: Exception) {
            setStatus("Could not monitor Bluetooth: ${error.reason()}")
            false
        }
    }

    /** Paired watches are reachable without a scan, so list them straight away. */
    private fun addPairedWatches(adapter: BluetoothAdapter) {
        adapter.bondedDevices.orEmpty()
            .filter { isWearable(it.safeClass()) }
            .forEach(::addPeer)
    }

    private fun addPeer(device: BluetoothDevice) {
        val peer = peerFor(device) ?: return
        peers[peer.id] = peer
    }

    private fun peerFor(device: BluetoothDevice): NearbyPeer? = try {
        val name = device.name?.takeIf(String::isNotBlank) ?: "$UNKNOWN_PEER_NAME ${device.address.takeLast(5)}"
        NearbyPeer(device.address, name, paired = device.bondState == BluetoothDevice.BOND_BONDED)
    } catch (_: SecurityException) {
        null
    }

    private fun isWearable(deviceClass: BluetoothClass?): Boolean =
        deviceClass?.majorDeviceClass == BluetoothClass.Device.Major.WEARABLE

    private fun BluetoothDevice.safeClass(): BluetoothClass? = try {
        bluetoothClass
    } catch (_: SecurityException) {
        null
    }

    private fun startServer() {
        if (serverSocket != null || !hasBluetoothPermissions()) return
        try {
            val server = bluetoothAdapter?.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SERVICE_UUID) ?: return
            serverSocket = server
            thread(name = "WatchTalkie-Accept", isDaemon = true) {
                try {
                    attachTransport(server.accept())
                } catch (error: Exception) {
                    if (!closing && !isConnected) Log.i(TAG, "Bluetooth accept ended", error)
                } finally {
                    quietly { server.close() }
                    if (serverSocket === server) serverSocket = null
                }
            }
        } catch (error: Exception) {
            setStatus("Could not listen for other watches: ${error.reason()}")
        }
    }

    private fun closeServer() {
        quietly { serverSocket?.close() }
        serverSocket = null
    }

    private fun closeBluetoothResources() {
        quietly { bluetoothAdapter?.cancelDiscovery() }
        closeServer()
        if (receiverRegistered) {
            quietly { appContext.unregisterReceiver(discoveryReceiver) }
            receiverRegistered = false
        }
    }

    // endregion

    // region Helpers

    private fun hasBluetoothPermissions(): Boolean = if (Build.VERSION.SDK_INT >= 31) {
        isGranted(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
    } else {
        isGranted(Manifest.permission.ACCESS_FINE_LOCATION)
    }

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

    /** The Bluetooth name, which is what the other watch shows in its list. */
    private fun readDeviceName(): String {
        val bluetoothName = try {
            bluetoothAdapter?.name
        } catch (_: SecurityException) {
            null
        }
        return bluetoothName?.takeIf(String::isNotBlank) ?: Build.MODEL.ifBlank { "Galaxy Watch" }
    }

    // endregion
}

private inline fun <reified T : android.os.Parcelable> Intent.parcelable(key: String): T? = try {
    if (Build.VERSION.SDK_INT >= 33) {
        getParcelableExtra(key, T::class.java)
    } else {
        @Suppress("DEPRECATION")
        getParcelableExtra(key)
    }
} catch (_: Exception) {
    null
}

private fun Throwable.reason(fallback: String = "unknown error"): String = message ?: fallback

/** Runs [block], ignoring failures from resources that may already be closed. */
private inline fun quietly(block: () -> Unit) {
    try {
        block()
    } catch (_: Exception) {
    }
}
