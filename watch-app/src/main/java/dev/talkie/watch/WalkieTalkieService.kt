package dev.talkie.watch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import kotlin.random.Random

class WalkieTalkieService : Service() {
    interface UiListener {
        fun onStatusChanged(status: String)
        fun onPeersChanged(peers: List<NearbyPeer>)
        fun onConnectionChanged(connected: Boolean)
        fun onTrustedWatchChanged(trusted: TrustedWatch?, autoConnecting: Boolean)
        fun onMorseChanged(state: MorseState)
    }

    inner class LocalBinder : Binder() {
        fun service(): WalkieTalkieService = this@WalkieTalkieService
    }

    companion object {
        const val ACTION_START_RADIO = "dev.talkie.watch.START_RADIO"
        const val ACTION_DISCONNECT = "dev.talkie.watch.DISCONNECT"

        private const val CHANNEL_ID = "watch_talkie_session"
        private const val NOTIFICATION_ID = 45
        private const val TAG = "WatchTalkieService"

        /** How long auto-connect keeps trying before it pauses to save battery. */
        private const val AUTO_CONNECT_WINDOW_MS = 2 * 60_000L
        private const val AUTO_CONNECT_RETRY_MS = 12_000L
        private const val AUTO_CONNECT_MIN_GAP_MS = 8_000L
        private const val PARTNER_BUZZ_MS = 120L
    }

    private val binder = LocalBinder()
    private var engine: WalkieTalkieEngine? = null
    private var uiListener: UiListener? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var foregroundStarted = false
    private lateinit var morse: MorseLink

    private val trustedStore by lazy { TrustedWatchStore(this) }
    private val autoConnectHandler = Handler(Looper.getMainLooper())
    private val autoConnectStep = Runnable { runAutoConnectStep() }
    private var autoConnectDeadline = 0L // elapsedRealtime; 0 while auto-connect is off
    private var lastAutoConnectAttempt = 0L

    private val engineListener = object : WalkieTalkieEngine.Listener {
        override fun onStatusChanged(status: String) {
            uiListener?.onStatusChanged(status)
        }

        override fun onPeersChanged(peers: List<NearbyPeer>) {
            uiListener?.onPeersChanged(peers)
            // React quickly when the trusted watch shows up instead of waiting for the next step.
            val trusted = trustedWatch
            if (isAutoConnecting && trusted != null && peers.any(trusted::matches) &&
                SystemClock.elapsedRealtime() - lastAutoConnectAttempt > AUTO_CONNECT_MIN_GAP_MS
            ) {
                scheduleAutoConnectStep(jitter())
            }
        }

        override fun onConnectionChanged(connected: Boolean) {
            if (connected) acquireWakeLock() else releaseWakeLock()
            uiListener?.onConnectionChanged(connected)
            autoConnectHandler.post {
                if (!connected) morse.reset()
                when {
                    connected -> stopAutoConnect()
                    // The link dropped by itself (a user disconnect clears the engine first): get it back.
                    engine != null && trustedWatch != null -> startAutoConnect()
                }
            }
        }

        override fun onPartnerStartedTalking() = buzzOnce()

        override fun onMorseSignal(signal: MorseSignal) = morse.receive(signal)
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        morse = MorseLink(
            this,
            send = { signal -> engine?.sendMorse(signal) },
            onChanged = { state -> uiListener?.onMorseChanged(state) }
        )
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> disconnect()
            ACTION_START_RADIO, null -> ensureEngine()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopAutoConnect()
        engine?.disconnect()
        engine = null
        morse.release()
        releaseWakeLock()
        super.onDestroy()
    }

    fun setUiListener(listener: UiListener?) {
        uiListener = listener
        listener?.onConnectionChanged(engine?.isConnected == true)
        listener?.onStatusChanged(engine?.currentStatus ?: WalkieTalkieEngine.STATUS_IDLE)
        listener?.onPeersChanged(engine?.discoveredPeers() ?: emptyList())
        listener?.onTrustedWatchChanged(trustedWatch, isAutoConnecting)
        listener?.onMorseChanged(morse.state)
    }

    val isRadioActive: Boolean
        get() = engine != null

    fun startDiscovery() = ensureEngine().startDiscovery()

    fun connect(address: String) {
        engine?.connect(address)
    }

    fun setTalking(talking: Boolean) {
        engine?.setTalking(talking)
    }

    // region Morse (main thread)

    fun morseKeyDown() = morse.keyDown()

    fun morseKeyUp(cancelled: Boolean) = morse.keyUp(cancelled)

    fun morseTap(dash: Boolean) = morse.tap(dash)

    fun clearMorse() = morse.clearText()

    // endregion

    /** The watch on the other end of the current link, or null while unlinked. */
    val connectedPeer: NearbyPeer?
        get() = engine?.connectedPeer

    // region Trusted watch and auto-connect

    val trustedWatch: TrustedWatch?
        get() = trustedStore.load()

    private val isAutoConnecting: Boolean
        get() = autoConnectDeadline != 0L

    fun trust(peer: NearbyPeer) {
        trustedStore.save(TrustedWatch.from(peer))
        notifyTrustedWatch()
    }

    fun forgetTrustedWatch() {
        stopAutoConnect()
        trustedStore.clear()
        notifyTrustedWatch()
    }

    /** Looks for the trusted watch and connects when it is found, retrying for a while. */
    fun startAutoConnect() {
        val trusted = trustedWatch ?: return
        val currentEngine = ensureEngine()
        if (currentEngine.isConnected) return
        autoConnectDeadline = SystemClock.elapsedRealtime() + AUTO_CONNECT_WINDOW_MS
        lastAutoConnectAttempt = 0L
        // Status first, so an error from starting the radio stays visible.
        currentEngine.showStatus(getString(R.string.auto_connect_searching, trusted.name))
        currentEngine.startListening()
        scheduleAutoConnectStep(jitter())
        notifyTrustedWatch()
    }

    private fun stopAutoConnect() {
        autoConnectHandler.removeCallbacks(autoConnectStep)
        if (!isAutoConnecting) return
        autoConnectDeadline = 0L
        notifyTrustedWatch()
    }

    private fun runAutoConnectStep() {
        val trusted = trustedWatch
        val currentEngine = engine
        if (trusted == null || currentEngine == null || !isAutoConnecting || currentEngine.isConnected) return
        val now = SystemClock.elapsedRealtime()
        if (now > autoConnectDeadline) {
            stopAutoConnect()
            currentEngine.showStatus(getString(R.string.auto_connect_paused, trusted.name))
            return
        }
        // A known Bluetooth address can be dialed directly, no scan needed.
        if (!currentEngine.isConnecting) {
            lastAutoConnectAttempt = now
            currentEngine.connect(trusted.id)
        }
        scheduleAutoConnectStep(AUTO_CONNECT_RETRY_MS + jitter())
    }

    private fun scheduleAutoConnectStep(delayMs: Long) {
        autoConnectHandler.removeCallbacks(autoConnectStep)
        autoConnectHandler.postDelayed(autoConnectStep, delayMs)
    }

    /** Random delay so two watches that trust each other do not dial at the same instant. */
    private fun jitter(): Long = Random.nextLong(300, 2_500)

    private fun notifyTrustedWatch() {
        uiListener?.onTrustedWatchChanged(trustedWatch, isAutoConnecting)
    }

    // endregion

    /** A single short buzz so the listener notices incoming speech, even with the screen off. */
    private fun buzzOnce() {
        val vibrator = if (Build.VERSION.SDK_INT >= 31) {
            getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            getSystemService(Vibrator::class.java)
        }
        if (vibrator == null || !vibrator.hasVibrator()) return
        val effect = VibrationEffect.createOneShot(PARTNER_BUZZ_MS, VibrationEffect.DEFAULT_AMPLITUDE)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_COMMUNICATION_REQUEST))
            } else {
                vibrator.vibrate(effect)
            }
        } catch (error: Exception) {
            Log.w(TAG, "Could not vibrate", error)
        }
    }

    /** Ends the radio session and stops the foreground service. */
    fun disconnect() {
        stopAutoConnect()
        val currentEngine = engine
        engine = null
        currentEngine?.disconnect()
        releaseWakeLock()
        if (foregroundStarted) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }
        stopSelf()
    }

    private fun ensureEngine(): WalkieTalkieEngine {
        engine?.let { return it }
        startAsForegroundService()
        return WalkieTalkieEngine(applicationContext, engineListener).also { engine = it }
    }

    private fun startAsForegroundService() {
        if (foregroundStarted) return
        startForeground(
            NOTIFICATION_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        )
        foregroundStarted = true
    }

    private fun buildNotification(): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openIntent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val disconnectIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, WalkieTalkieService::class.java).setAction(ACTION_DISCONNECT),
            flags
        )

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_walkie)
            .setContentTitle("Watch Talkie is ready")
            .setContentText("Nearby radio session is active")
            .setContentIntent(openIntent)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_stat_walkie),
                    "Disconnect",
                    disconnectIntent
                ).build()
            )
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Walkie-talkie session",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps the local radio connection active"
            lightColor = Color.CYAN
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WatchTalkie:AudioSession")
            .apply {
                setReferenceCounted(false)
                acquire()
            }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (error: Exception) {
            Log.w(TAG, "Wake lock release failed", error)
        } finally {
            wakeLock = null
        }
    }
}
