package dev.talkie.watch

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity(), WalkieTalkieService.UiListener {
    companion object {
        private const val PERMISSION_REQUEST_CODE = 701
        private const val BLUETOOTH_DISCOVERABLE_REQUEST_CODE = 702
        private const val DISCOVERABLE_SECONDS = 300
        private val MEDIUM_TYPEFACE: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private enum class RadioAction { WIFI, BLUETOOTH, BLUETOOTH_SCAN }

    private object Palette {
        val BACKGROUND = Color.rgb(7, 17, 31)
        val TITLE = Color.rgb(242, 247, 255)
        val MUTED = Color.rgb(116, 143, 170)
        val STATUS = Color.rgb(145, 165, 187)
        val FAINT = Color.rgb(89, 112, 137)
        val ACCENT = Color.rgb(69, 214, 197)
        val ON_ACCENT = Color.rgb(5, 22, 34)
        val LIGHT_TEXT = Color.rgb(237, 245, 255)
        val BLUETOOTH_BUTTON = Color.rgb(38, 65, 91)
        val PEER_BUTTON = Color.rgb(22, 36, 54)
        val DISCONNECT_BUTTON = Color.rgb(110, 45, 53)
        val TRANSMITTING_TEXT = Color.rgb(255, 130, 120)
        val ERROR_TEXT = Color.rgb(255, 140, 128)
        val TALK_IDLE_FILL = Color.rgb(24, 42, 59)
        val TALK_IDLE_STROKE = Color.rgb(56, 83, 106)
        val TALK_IDLE_LABEL = Color.rgb(144, 163, 183)
        val TALK_READY_FILL = Color.rgb(21, 116, 111)
        val TALK_TRANSMITTING_FILL = Color.rgb(204, 65, 72)
    }

    private lateinit var statusText: TextView
    private lateinit var peersColumn: LinearLayout
    private lateinit var talkCircle: FrameLayout
    private lateinit var talkLabel: TextView

    private var service: WalkieTalkieService? = null
    private var bound = false
    private var connected = false
    private var transmitting = false
    private var pendingPermissionAction: RadioAction? = null
    private var pendingServiceAction: RadioAction? = null

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as? WalkieTalkieService.LocalBinder ?: return
            service = localBinder.service().also { it.setUiListener(this@MainActivity) }
            bound = true
            runPendingServiceAction()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
            connected = false
            transmitting = false
            updateTalkButton()
            onStatusChanged("Radio service stopped")
        }
    }

    // region Lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
    }

    override fun onStart() {
        super.onStart()
        bindRadioService()
    }

    override fun onPause() {
        service?.setTalking(false)
        transmitting = false
        updateTalkButton()
        super.onPause()
    }

    override fun onStop() {
        if (bound) {
            service?.setUiListener(null)
            unbindService(serviceConnection)
        }
        service = null
        bound = false
        super.onStop()
    }

    // endregion

    // region UI construction

    private fun buildUi() {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(11), dp(16), dp(16))
        }

        column.addView(label("WATCH TALKIE", Palette.TITLE, 17f, letterSpacing = 0.12f).apply {
            typeface = MEDIUM_TYPEFACE
        }, fullWidth(dp(29)))

        column.addView(label("LOCAL PUSH-TO-TALK · NO INTERNET", Palette.MUTED, 8f, letterSpacing = 0.11f), fullWidth(dp(19)))

        statusText = label("Choose Wi-Fi Direct or Bluetooth", Palette.STATUS, 10f).apply {
            maxLines = 2
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        column.addView(statusText, fullWidth(dp(38)))

        val wifiButton = makeButton("FIND WITH WI-FI DIRECT", Palette.ACCENT, Palette.ON_ACCENT) {
            runWithPermissions(RadioAction.WIFI)
        }
        column.addView(wifiButton, fullWidth(dp(39), topMargin = dp(2)))

        val bluetoothButton = makeButton("FIND WITH BLUETOOTH", Palette.BLUETOOTH_BUTTON, Palette.LIGHT_TEXT) {
            runWithPermissions(RadioAction.BLUETOOTH)
        }
        column.addView(bluetoothButton, fullWidth(dp(37), topMargin = dp(6)))

        val nearbyLabel = label("NEARBY WATCHES · TAP TO CONNECT", Palette.MUTED, 8f, letterSpacing = 0.1f).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        column.addView(nearbyLabel, fullWidth(dp(22), topMargin = dp(6)))

        peersColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        column.addView(peersColumn, fullWidth(ViewGroup.LayoutParams.WRAP_CONTENT))
        showPeers(emptyList())

        talkCircle = FrameLayout(this).apply {
            contentDescription = "Hold to talk"
            isClickable = true
            setOnTouchListener { _, event -> handleTalkTouch(event) }
        }
        talkLabel = label("HOLD\nTO TALK", Palette.TALK_IDLE_LABEL, 14f, letterSpacing = 0.05f).apply {
            typeface = MEDIUM_TYPEFACE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        talkCircle.addView(talkLabel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        column.addView(talkCircle, LinearLayout.LayoutParams(dp(133), dp(133)).apply {
            topMargin = dp(7)
            gravity = Gravity.CENTER_HORIZONTAL
        })

        val disconnectButton = makeButton("DISCONNECT", Palette.DISCONNECT_BUTTON, Color.WHITE) {
            service?.disconnect()
            connected = false
            transmitting = false
            updateTalkButton()
        }
        column.addView(disconnectButton, fullWidth(dp(34), topMargin = dp(7)))

        val footnote = label(
            "Both watches must keep this app open while pairing. Wi-Fi Direct or Bluetooth works nearby; no router or phone is required.",
            Palette.FAINT,
            8f
        ).apply {
            maxLines = 3
            setPadding(dp(3), dp(5), dp(3), 0)
        }
        column.addView(footnote, fullWidth(dp(43)))

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            setBackgroundColor(Palette.BACKGROUND)
            addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(scroll)
        updateTalkButton()
    }

    private fun showPeers(peers: List<NearbyPeer>) {
        peersColumn.removeAllViews()
        if (peers.isEmpty()) {
            peersColumn.addView(label("No watches found yet", Palette.FAINT, 9f), fullWidth(dp(28)))
            return
        }

        peers.forEach { peer ->
            val button = makeButton(peer.displayName, Palette.PEER_BUTTON, Palette.LIGHT_TEXT) {
                when (peer.transport) {
                    NearbyTransport.WIFI_DIRECT -> service?.connectWifiPeer(peer.id)
                    NearbyTransport.BLUETOOTH -> service?.connectBluetoothPeer(peer.id)
                }
            }
            peersColumn.addView(button, fullWidth(dp(34), topMargin = dp(3)))
        }
    }

    private fun updateTalkButton() {
        if (!::talkCircle.isInitialized) return
        val fill = when {
            !connected -> Palette.TALK_IDLE_FILL
            transmitting -> Palette.TALK_TRANSMITTING_FILL
            else -> Palette.TALK_READY_FILL
        }
        talkCircle.isEnabled = connected
        talkCircle.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
            setStroke(dp(2), if (connected) Palette.ACCENT else Palette.TALK_IDLE_STROKE)
        }
        talkLabel.text = if (transmitting) "TALKING…" else "HOLD\nTO TALK"
        talkLabel.setTextColor(if (connected) Color.WHITE else Palette.TALK_IDLE_LABEL)
    }

    private fun label(text: String, color: Int, size: Float, letterSpacing: Float = 0f) = TextView(this).apply {
        this.text = text
        this.letterSpacing = letterSpacing
        setTextColor(color)
        textSize = size
        gravity = Gravity.CENTER
    }

    private fun makeButton(text: String, backgroundColor: Int, textColor: Int, action: () -> Unit) = Button(this).apply {
        this.text = text
        textSize = 9f
        typeface = MEDIUM_TYPEFACE
        setTextColor(textColor)
        isAllCaps = false
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(backgroundColor)
            cornerRadius = dp(13).toFloat()
        }
        setPadding(dp(6), 0, dp(6), 0)
        setOnClickListener { action() }
    }

    private fun fullWidth(height: Int, topMargin: Int = 0) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height).apply { this.topMargin = topMargin }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // endregion

    // region Radio actions

    private fun runWithPermissions(action: RadioAction) {
        val missing = requiredPermissions(action).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            pendingPermissionAction = action
            requestPermissions(missing.toTypedArray(), PERMISSION_REQUEST_CODE)
            return
        }
        beginRadioAction(action)
    }

    private fun requiredPermissions(action: RadioAction): List<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        when (action) {
            RadioAction.WIFI -> add(
                if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION
            )
            RadioAction.BLUETOOTH, RadioAction.BLUETOOTH_SCAN ->
                if (Build.VERSION.SDK_INT >= 31) {
                    add(Manifest.permission.BLUETOOTH_SCAN)
                    add(Manifest.permission.BLUETOOTH_CONNECT)
                    add(Manifest.permission.BLUETOOTH_ADVERTISE)
                } else {
                    add(Manifest.permission.ACCESS_FINE_LOCATION)
                }
        }
    }

    private fun beginRadioAction(action: RadioAction) {
        try {
            startForegroundService(Intent(this, WalkieTalkieService::class.java).setAction(WalkieTalkieService.ACTION_START_RADIO))
            queueServiceAction(action)
        } catch (error: Exception) {
            onStatusChanged("Could not start radio: ${error.message ?: "unknown error"}")
            pendingServiceAction = null
        }
    }

    /** Runs [action] now if the service is bound, otherwise once it connects. */
    private fun queueServiceAction(action: RadioAction) {
        pendingServiceAction = action
        if (bound) runPendingServiceAction() else bindRadioService()
    }

    private fun runPendingServiceAction() {
        val action = pendingServiceAction ?: return
        val currentService = service ?: return
        pendingServiceAction = null
        when (action) {
            RadioAction.WIFI -> currentService.startWifiDiscovery()
            RadioAction.BLUETOOTH -> requestBluetoothVisibility()
            RadioAction.BLUETOOTH_SCAN -> currentService.startBluetoothDiscovery()
        }
    }

    private fun bindRadioService() {
        bound = bindService(Intent(this, WalkieTalkieService::class.java), serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun requestBluetoothVisibility() {
        try {
            val request = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, DISCOVERABLE_SECONDS)
            startActivityForResult(request, BLUETOOTH_DISCOVERABLE_REQUEST_CODE)
        } catch (error: Exception) {
            onStatusChanged("Could not enable Bluetooth visibility: ${error.message ?: "unknown error"}")
        }
    }

    @Deprecated("The Bluetooth discoverability system flow returns through onActivityResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != BLUETOOTH_DISCOVERABLE_REQUEST_CODE) return
        // A positive result code is the number of seconds the watch stays discoverable.
        if (resultCode > 0) {
            queueServiceAction(RadioAction.BLUETOOTH_SCAN)
        } else {
            onStatusChanged("Bluetooth visibility was not enabled")
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != PERMISSION_REQUEST_CODE) return
        val action = pendingPermissionAction ?: return
        pendingPermissionAction = null
        if (requiredPermissions(action).all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) {
            beginRadioAction(action)
        } else {
            onStatusChanged("Permissions are required for nearby audio")
        }
    }

    private fun handleTalkTouch(event: MotionEvent): Boolean {
        if (!connected) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> service?.setTalking(true)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> {
                service?.setTalking(false)
                transmitting = false
                updateTalkButton()
            }
        }
        return true
    }

    // endregion

    // region Service callbacks

    override fun onStatusChanged(status: String) {
        runOnUiThread {
            statusText.text = status
            connected = status.startsWith("CONNECTED") || status.startsWith("TRANSMITTING") ||
                status.startsWith("PARTNER TALKING") || status.startsWith("Requesting channel")
            transmitting = status.startsWith("TRANSMITTING")
            val isError = status.startsWith("Could not") ||
                status.contains("failed", ignoreCase = true) ||
                status.contains("denied", ignoreCase = true)
            statusText.setTextColor(
                when {
                    transmitting -> Palette.TRANSMITTING_TEXT
                    connected -> Palette.ACCENT
                    isError -> Palette.ERROR_TEXT
                    else -> Palette.STATUS
                }
            )
            updateTalkButton()
        }
    }

    override fun onPeersChanged(peers: List<NearbyPeer>) {
        runOnUiThread { showPeers(peers) }
    }

    // endregion
}
