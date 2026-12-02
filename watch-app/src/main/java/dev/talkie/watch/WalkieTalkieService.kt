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
import android.os.IBinder
import android.os.PowerManager
import android.util.Log

class WalkieTalkieService : Service() {
    interface UiListener {
        fun onStatusChanged(status: String)
        fun onPeersChanged(peers: List<NearbyPeer>)
        fun onConnectionChanged(connected: Boolean)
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
    }

    private val binder = LocalBinder()
    private var engine: WalkieTalkieEngine? = null
    private var uiListener: UiListener? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var foregroundStarted = false

    private val engineListener = object : WalkieTalkieEngine.Listener {
        override fun onStatusChanged(status: String) {
            uiListener?.onStatusChanged(status)
        }

        override fun onPeersChanged(peers: List<NearbyPeer>) {
            uiListener?.onPeersChanged(peers)
        }

        override fun onConnectionChanged(connected: Boolean) {
            if (connected) acquireWakeLock() else releaseWakeLock()
            uiListener?.onConnectionChanged(connected)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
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
        engine?.disconnect()
        engine = null
        releaseWakeLock()
        super.onDestroy()
    }

    fun setUiListener(listener: UiListener?) {
        uiListener = listener
        listener?.onConnectionChanged(engine?.isConnected == true)
        listener?.onStatusChanged(engine?.currentStatus ?: WalkieTalkieEngine.STATUS_IDLE)
        listener?.onPeersChanged(engine?.discoveredPeers() ?: emptyList())
    }

    fun startWifiDiscovery() = ensureEngine().startWifiDiscovery()

    fun startBluetoothDiscovery() = ensureEngine().startBluetoothDiscovery()

    fun connectWifiPeer(address: String) {
        engine?.connectWifiPeer(address)
    }

    fun connectBluetoothPeer(address: String) {
        engine?.connectBluetoothPeer(address)
    }

    fun setTalking(talking: Boolean) {
        engine?.setTalking(talking)
    }

    /** Current playback volume, or null while no radio session exists. */
    val playbackVolume: Int?
        get() = engine?.playbackVolume

    /** Changes the playback volume by [delta] steps; returns the new level, or null without a session. */
    fun adjustVolume(delta: Int): Int? = engine?.let { it.setPlaybackVolume(it.playbackVolume + delta) }

    /** Ends the radio session and stops the foreground service. */
    fun disconnect() {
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
