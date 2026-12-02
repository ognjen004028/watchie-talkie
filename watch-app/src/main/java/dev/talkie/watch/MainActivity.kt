package dev.talkie.watch

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.abs
import dev.talkie.watch.AudioSettings.Companion.MAX_LEVEL
import dev.talkie.watch.WalkieTalkieEngine.Companion.STATUS_BUSY
import dev.talkie.watch.WalkieTalkieEngine.Companion.STATUS_IDLE
import dev.talkie.watch.WalkieTalkieEngine.Companion.STATUS_LINKED
import dev.talkie.watch.WalkieTalkieEngine.Companion.STATUS_LISTENING
import dev.talkie.watch.WalkieTalkieEngine.Companion.STATUS_REQUESTING
import dev.talkie.watch.WalkieTalkieEngine.Companion.STATUS_SCANNING
import dev.talkie.watch.WalkieTalkieEngine.Companion.STATUS_TRANSMITTING

class MainActivity : Activity(), WalkieTalkieService.UiListener {
    companion object {
        private const val PERMISSION_REQUEST_CODE = 701
        private const val BLUETOOTH_DISCOVERABLE_REQUEST_CODE = 702
        private const val DISCOVERABLE_SECONDS = 300
        private const val PRESSED_SCALE = 0.94f
        private const val SCREEN_FADE_MS = 150L
        private const val SCREEN_SLIDE_MS = 200L
        /** Talking starts this long after the press, so a swipe across the button does not key the radio. */
        private const val TALK_ARM_DELAY_MS = 150L
        /** Horizontal travel that counts as a swipe between the talk and Morse screens. */
        private const val SWIPE_DISTANCE_DP = 40
    }

    private enum class Screen { DISCOVERY, TALK, MORSE }

    private enum class RadioAction { FIND, MAKE_VISIBLE, AUTO_CONNECT }

    private enum class TalkState(val label: Int) {
        PAIRING(R.string.talk_pairing),
        READY(R.string.talk_hold),
        REQUESTING(R.string.talk_waiting),
        TRANSMITTING(R.string.talk_transmitting),
        LISTENING(R.string.talk_listening);

        companion object {
            fun from(status: String) = when (status) {
                STATUS_LINKED -> PAIRING
                STATUS_REQUESTING -> REQUESTING
                STATUS_TRANSMITTING -> TRANSMITTING
                STATUS_LISTENING -> LISTENING
                else -> READY
            }
        }
    }

    private lateinit var discoveryScreen: ScrollView
    private lateinit var discoveryStatus: TextView
    private lateinit var scanProgress: View
    private lateinit var peerList: LinearLayout
    private lateinit var emptyPeers: TextView
    private lateinit var talkScreen: View
    private lateinit var talkStatus: TextView
    private lateinit var talkButton: View
    private lateinit var talkIcon: ImageView
    private lateinit var talkLabel: TextView
    private lateinit var talkVolume: TextView
    private lateinit var volumeDown: View
    private lateinit var volumeUp: View
    private lateinit var trustedCard: View
    private lateinit var trustedName: TextView
    private lateinit var trustedDetail: TextView
    private lateinit var talkTrust: ImageButton
    private lateinit var morseScreen: View
    private lateinit var morseReceived: TextView
    private lateinit var morseSent: TextView
    private lateinit var morseKey: View
    private lateinit var morseButtons: View
    private lateinit var morseDot: View
    private lateinit var morseDash: View
    private lateinit var morseBeep: View
    private lateinit var audioSettings: AudioSettings
    private lateinit var morseSettings: MorseSettings

    private var service: WalkieTalkieService? = null
    private var bound = false
    private var pendingPermissionAction: RadioAction? = null
    private var pendingServiceAction: RadioAction? = null

    private var linked = false
    private var status = ""
    private var talkState = TalkState.PAIRING
    private var peers: List<NearbyPeer> = emptyList()
    private var trusted: TrustedWatch? = null
    private var autoConnecting = false
    /** Auto-connect starts by itself once per app launch, not on every screen wake. */
    private var autoStartChecked = false

    private var screen = Screen.DISCOVERY
    private var morseState = MorseState()
    private var swipeStartX = 0f
    private var swipeStartY = 0f
    /** The current gesture was taken as a screen swipe; ignore the rest of it. */
    private var swipeConsumed = false
    private val startTalking = Runnable { service?.setTalking(true) }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as? WalkieTalkieService.LocalBinder ?: return
            val boundService = localBinder.service()
            service = boundService
            bound = true
            boundService.setUiListener(this@MainActivity)
            runPendingServiceAction()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
            onConnectionChanged(false)
            onStatusChanged(getString(R.string.error_service_stopped))
        }
    }

    // region Lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        // Talk audio plays on the call stream; let any system volume UI adjust that one.
        volumeControlStream = AudioManager.STREAM_VOICE_CALL
        audioSettings = AudioSettings(this)
        morseSettings = MorseSettings(this)
        bindViews()
        status = discoveryStatus.text.toString()
        render()
    }

    override fun onStart() {
        super.onStart()
        bindRadioService()
    }

    override fun onResume() {
        super.onResume()
        // These may have changed on the settings screen.
        showVolume(audioSettings.speakerLevel)
        renderMorse()
    }

    override fun onPause() {
        talkButton.removeCallbacks(startTalking)
        service?.setTalking(false)
        service?.morseKeyUp(cancelled = true)
        resetTalkButtonPress()
        morseKey.isPressed = false
        super.onPause()
    }

    /** The watch's back key leaves the Morse screen before it leaves the app. */
    @Deprecated("Still how the back key arrives without the predictive-back opt-in")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (screen == Screen.MORSE) showScreen(Screen.TALK) else super.onBackPressed()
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

    // region Views

    @SuppressLint("ClickableViewAccessibility") // Push-to-talk needs press and release, not clicks.
    private fun bindViews() {
        discoveryScreen = findViewById(R.id.discovery_screen)
        discoveryStatus = findViewById(R.id.discovery_status)
        scanProgress = findViewById(R.id.scan_progress)
        peerList = findViewById(R.id.peer_list)
        emptyPeers = findViewById(R.id.empty_peers)
        talkScreen = findViewById(R.id.talk_screen)
        talkStatus = findViewById(R.id.talk_status)
        talkButton = findViewById(R.id.talk_button)
        talkIcon = findViewById(R.id.talk_icon)
        talkLabel = findViewById(R.id.talk_label)
        talkVolume = findViewById(R.id.talk_volume)
        volumeDown = findViewById(R.id.volume_down)
        volumeUp = findViewById(R.id.volume_up)
        trustedCard = findViewById(R.id.trusted_card)
        trustedName = findViewById(R.id.trusted_name)
        trustedDetail = findViewById(R.id.trusted_detail)
        talkTrust = findViewById(R.id.talk_trust)
        morseScreen = findViewById(R.id.morse_screen)
        morseReceived = findViewById(R.id.morse_received)
        morseSent = findViewById(R.id.morse_sent)
        morseKey = findViewById(R.id.morse_key)
        morseButtons = findViewById(R.id.morse_buttons)
        morseDot = findViewById(R.id.morse_dot)
        morseDash = findViewById(R.id.morse_dash)
        morseBeep = findViewById(R.id.morse_beep)

        findViewById<View>(R.id.find_button).setOnClickListener { runWithPermissions(RadioAction.FIND) }
        findViewById<View>(R.id.visible_button).setOnClickListener { runWithPermissions(RadioAction.MAKE_VISIBLE) }
        findViewById<View>(R.id.stop_button).setOnClickListener { service?.disconnect() }
        findViewById<View>(R.id.settings_button).setOnClickListener { openSettings() }
        findViewById<View>(R.id.talk_settings).setOnClickListener { openSettings() }
        talkTrust.setOnClickListener { togglePartnerTrust() }
        findViewById<View>(R.id.disconnect_button).setOnClickListener { service?.disconnect() }
        talkButton.setOnTouchListener { view, event -> handleTalkTouch(view, event) }
        volumeDown.setOnClickListener { changeVolume(-1) }
        volumeUp.setOnClickListener { changeVolume(+1) }
        trustedCard.setOnClickListener { runWithPermissions(RadioAction.AUTO_CONNECT) }
        findViewById<View>(R.id.forget_trusted).setOnClickListener { service?.forgetTrustedWatch() }

        morseKey.setOnTouchListener { view, event -> handleMorseKeyTouch(view, event) }
        morseDot.setOnClickListener { tapMorse(it, dash = false) }
        morseDash.setOnClickListener { tapMorse(it, dash = true) }
        morseBeep.setOnClickListener {
            morseSettings.beep = !morseSettings.beep
            renderMorse()
        }
        findViewById<View>(R.id.morse_clear).setOnClickListener { service?.clearMorse() }
    }

    private fun render() {
        val isError = status.startsWith("Could not") ||
            status.contains("failed", ignoreCase = true) ||
            status.contains("denied", ignoreCase = true)

        discoveryStatus.text = if (status == STATUS_IDLE) getString(R.string.status_idle) else status
        discoveryStatus.setTextColor(getColor(if (isError) R.color.error else R.color.text_secondary))
        val scanning = autoConnecting || status == STATUS_SCANNING
        scanProgress.visibility = if (scanning) View.VISIBLE else View.GONE

        val trustedWatch = trusted
        trustedCard.visibility = if (trustedWatch == null) View.GONE else View.VISIBLE
        if (trustedWatch != null) {
            trustedName.text = trustedWatch.name
            trustedDetail.setText(if (autoConnecting) R.string.trusted_detail_active else R.string.trusted_detail_idle)
        }

        talkStatus.text = status
        talkStatus.setTextColor(
            getColor(
                when {
                    talkState == TalkState.TRANSMITTING -> R.color.transmitting
                    isError -> R.color.error
                    else -> R.color.accent
                }
            )
        )
        talkButton.isEnabled = linked && talkState != TalkState.PAIRING
        talkButton.isActivated = talkState == TalkState.TRANSMITTING
        talkButton.isSelected = talkState == TalkState.LISTENING
        talkIcon.setImageResource(if (talkState == TalkState.LISTENING) R.drawable.ic_volume else R.drawable.ic_mic)
        talkLabel.setText(talkState.label)

        val partner = service?.connectedPeer
        val partnerTrusted = partner != null && trustedWatch?.matches(partner) == true
        talkTrust.isEnabled = linked && partner != null
        talkTrust.setImageResource(if (partnerTrusted) R.drawable.ic_star else R.drawable.ic_star_border)
        talkTrust.contentDescription = getString(if (partnerTrusted) R.string.untrust_peer else R.string.trust_peer)
    }

    /** Star on the talk screen: trust or forget the watch on the other end of the link. */
    private fun togglePartnerTrust() {
        val currentService = service ?: return
        val partner = currentService.connectedPeer ?: return
        if (trusted?.matches(partner) == true) {
            currentService.forgetTrustedWatch()
        } else {
            currentService.trust(partner)
            talkTrust.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        }
    }

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    private fun screenView(target: Screen): View = when (target) {
        Screen.DISCOVERY -> discoveryScreen
        Screen.TALK -> talkScreen
        Screen.MORSE -> morseScreen
    }

    /** Talk and Morse slide sideways, like the swipe between them; other changes fade. */
    private fun showScreen(target: Screen) {
        if (target == screen) return
        val previous = screen
        screen = target
        val show = screenView(target)
        val hide = screenView(previous)
        hide.animate().cancel()
        show.animate().cancel()
        val sliding = setOf(previous, target) == setOf(Screen.TALK, Screen.MORSE)
        if (sliding) {
            val width = window.decorView.width.toFloat()
            val direction = if (target == Screen.MORSE) 1 else -1
            show.translationX = width * direction
            show.alpha = 1f
            show.visibility = View.VISIBLE
            show.animate().translationX(0f).setDuration(SCREEN_SLIDE_MS).start()
            hide.animate().translationX(-width * direction).setDuration(SCREEN_SLIDE_MS)
                .withEndAction {
                    hide.visibility = View.GONE
                    hide.translationX = 0f
                }
                .start()
        } else {
            hide.visibility = View.GONE
            hide.translationX = 0f
            show.translationX = 0f
            show.alpha = 0f
            show.visibility = View.VISIBLE
            show.animate().alpha(1f).setDuration(SCREEN_FADE_MS).start()
        }
    }

    /**
     * A horizontal swipe moves between the talk screen (swipe right to left) and the Morse screen
     * (left to right). Once a swipe is recognised, the press it started is cancelled.
     */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (screen == Screen.DISCOVERY) return super.dispatchTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swipeStartX = event.x
                swipeStartY = event.y
                swipeConsumed = false
            }
            MotionEvent.ACTION_MOVE -> if (!swipeConsumed) {
                val dx = event.x - swipeStartX
                val dy = event.y - swipeStartY
                val horizontal = abs(dx) >= SWIPE_DISTANCE_DP * resources.displayMetrics.density && abs(dx) > abs(dy) * 1.5f
                val target = when {
                    !horizontal -> null
                    dx < 0 && screen == Screen.TALK -> Screen.MORSE
                    dx > 0 && screen == Screen.MORSE -> Screen.TALK
                    else -> null
                }
                if (target != null) {
                    swipeConsumed = true
                    val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                    showScreen(target)
                    return true
                }
            }
        }
        return if (swipeConsumed) true else super.dispatchTouchEvent(event)
    }

    private fun changeVolume(delta: Int) {
        audioSettings.speakerLevel += delta
        showVolume(audioSettings.speakerLevel)
    }

    private fun showVolume(level: Int) {
        talkVolume.text = getString(R.string.talk_volume, level)
        volumeDown.isEnabled = level > 0
        volumeUp.isEnabled = level < MAX_LEVEL
    }

    /**
     * Rotating bezel (Galaxy Watch Classic) or crown: changes volume on the talk screen and
     * scrolls the list on the discovery screen, whichever view has focus.
     */
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action != MotionEvent.ACTION_SCROLL || !event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)) {
            return super.dispatchGenericMotionEvent(event)
        }
        // Clockwise rotation reports a negative scroll value.
        val delta = -event.getAxisValue(MotionEvent.AXIS_SCROLL)
        if (delta == 0f) return true
        if (linked) {
            changeVolume(if (delta > 0) 1 else -1)
        } else {
            val pixels = delta * ViewConfiguration.get(this).scaledVerticalScrollFactor
            discoveryScreen.smoothScrollBy(0, Math.round(pixels))
        }
        return true
    }

    private fun showPeers() {
        peerList.removeAllViews()
        emptyPeers.visibility = if (peers.isEmpty()) View.VISIBLE else View.GONE
        peers.forEach { peer ->
            val row = layoutInflater.inflate(R.layout.item_peer, peerList, false)
            row.findViewById<TextView>(R.id.peer_name).text = peer.name
            row.findViewById<TextView>(R.id.peer_transport)
                .setText(if (peer.paired) R.string.peer_paired else R.string.peer_unpaired)
            row.setOnClickListener { service?.connect(peer.id) }
            val isTrusted = trusted?.matches(peer) == true
            row.findViewById<ImageButton>(R.id.peer_trust).apply {
                setImageResource(if (isTrusted) R.drawable.ic_star else R.drawable.ic_star_border)
                contentDescription = getString(if (isTrusted) R.string.untrust_peer else R.string.trust_peer)
                setOnClickListener {
                    if (isTrusted) service?.forgetTrustedWatch() else service?.trust(peer)
                }
            }
            peerList.addView(row)
        }
    }

    private fun handleTalkTouch(view: View, event: MotionEvent): Boolean {
        if (!view.isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                view.isPressed = true
                view.animate().scaleX(PRESSED_SCALE).scaleY(PRESSED_SCALE).setDuration(80).start()
                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                view.postDelayed(startTalking, TALK_ARM_DELAY_MS)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                view.removeCallbacks(startTalking)
                resetTalkButtonPress()
                service?.setTalking(false)
            }
        }
        return true
    }

    private fun handleMorseKeyTouch(view: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                view.isPressed = true
                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                service?.morseKeyDown()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                view.isPressed = false
                service?.morseKeyUp(cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL)
            }
        }
        return true
    }

    private fun tapMorse(view: View, dash: Boolean) {
        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        service?.morseTap(dash)
    }

    private fun renderMorse() {
        val buttons = morseSettings.mode == MorseSettings.Mode.BUTTONS
        morseKey.visibility = if (buttons) View.GONE else View.VISIBLE
        morseButtons.visibility = if (buttons) View.VISIBLE else View.GONE
        morseBeep.isActivated = morseSettings.beep
        // The key turns blue, like the talk button, while the other watch is keying.
        morseKey.isSelected = morseState.receiving
        morseDot.isSelected = morseState.receiving
        morseDash.isSelected = morseState.receiving
        showMorseLine(morseReceived, morseState.receivedText, morseState.receivedPattern, R.string.morse_received_hint)
        showMorseLine(morseSent, morseState.sentText, morseState.sentPattern, R.string.morse_sent_hint)
    }

    /** Decoded text, then the letter still being keyed in a dimmer color. */
    private fun showMorseLine(view: TextView, text: String, pattern: String, hint: Int) {
        if (text.isEmpty() && pattern.isEmpty()) {
            view.text = getString(hint)
            view.alpha = 0.5f
            return
        }
        view.alpha = 1f
        val symbols = pattern.replace('.', '•').replace('-', '−')
        view.text = SpannableStringBuilder(text).apply {
            if (symbols.isNotEmpty()) {
                if (isNotEmpty() && !endsWith(" ")) append(' ')
                val start = length
                append(symbols)
                setSpan(ForegroundColorSpan(getColor(R.color.text_muted)), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
    }

    private fun resetTalkButtonPress() {
        talkButton.isPressed = false
        talkButton.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
    }

    // endregion

    // region Radio actions

    private fun runWithPermissions(action: RadioAction) {
        val missing = requiredPermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            pendingPermissionAction = action
            requestPermissions(missing.toTypedArray(), PERMISSION_REQUEST_CODE)
            return
        }
        beginRadioAction(action)
    }

    /** Every radio action needs the microphone and Bluetooth; they differ only in what they start. */
    private fun requiredPermissions(): List<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 31) {
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.BLUETOOTH_ADVERTISE)
        } else {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    private fun hasRequiredPermissions(): Boolean =
        requiredPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun beginRadioAction(action: RadioAction) {
        try {
            startForegroundService(Intent(this, WalkieTalkieService::class.java).setAction(WalkieTalkieService.ACTION_START_RADIO))
            queueServiceAction(action)
        } catch (error: Exception) {
            onStatusChanged(getString(R.string.error_start_radio, error.message ?: getString(R.string.error_unknown)))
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
            RadioAction.FIND -> currentService.startDiscovery()
            RadioAction.MAKE_VISIBLE -> requestBluetoothVisibility()
            RadioAction.AUTO_CONNECT -> currentService.startAutoConnect()
        }
    }

    /** On launch, connect to the trusted watch without a tap, if permissions are already granted. */
    private fun maybeAutoStart() {
        if (autoStartChecked) return
        autoStartChecked = true
        if (trusted == null || linked || service?.isRadioActive == true) return
        if (hasRequiredPermissions()) beginRadioAction(RadioAction.AUTO_CONNECT)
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
            onStatusChanged(getString(R.string.error_visibility, error.message ?: getString(R.string.error_unknown)))
        }
    }

    @Deprecated("The Bluetooth discoverability system flow returns through onActivityResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != BLUETOOTH_DISCOVERABLE_REQUEST_CODE) return
        // A positive result code is the number of seconds the watch stays discoverable.
        if (resultCode > 0) {
            queueServiceAction(RadioAction.FIND)
        } else {
            onStatusChanged(getString(R.string.error_visibility_declined))
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != PERMISSION_REQUEST_CODE) return
        val action = pendingPermissionAction ?: return
        pendingPermissionAction = null
        if (hasRequiredPermissions()) {
            beginRadioAction(action)
        } else {
            onStatusChanged(getString(R.string.error_permissions))
        }
    }

    // endregion

    // region Service callbacks

    override fun onStatusChanged(status: String) {
        runOnUiThread {
            val previous = talkState
            this.status = status
            talkState = TalkState.from(status)
            if (talkState == TalkState.TRANSMITTING && previous != TalkState.TRANSMITTING) {
                talkButton.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            } else if (status == STATUS_BUSY) {
                talkButton.performHapticFeedback(HapticFeedbackConstants.REJECT)
            }
            render()
        }
    }

    override fun onPeersChanged(peers: List<NearbyPeer>) {
        runOnUiThread {
            this.peers = peers
            showPeers()
        }
    }

    override fun onTrustedWatchChanged(trusted: TrustedWatch?, autoConnecting: Boolean) {
        runOnUiThread {
            this.trusted = trusted
            this.autoConnecting = autoConnecting
            showPeers()
            render()
            maybeAutoStart()
        }
    }

    override fun onMorseChanged(state: MorseState) {
        runOnUiThread {
            morseState = state
            renderMorse()
        }
    }

    override fun onConnectionChanged(connected: Boolean) {
        runOnUiThread {
            linked = connected
            if (connected) showVolume(audioSettings.speakerLevel) else resetTalkButtonPress()
            showScreen(
                when {
                    !connected -> Screen.DISCOVERY
                    screen == Screen.MORSE -> Screen.MORSE
                    else -> Screen.TALK
                }
            )
            render()
        }
    }

    // endregion
}
