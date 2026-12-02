package dev.talkie.watch

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.sin

// Morse code between the two watches: the sender keys marks, the receiver feels (and optionally
// hears) them, and both sides decode the marks back into letters.

private const val TAG = "WatchTalkieMorse"

/** Longest single mark; also caps an incoming vibration if the key-up never arrives. */
internal const val MAX_MORSE_MARK_MS = 5_000L

/** One keying event sent over the link. */
sealed interface MorseSignal {
    /** The sender is holding the key; the mark lasts until [KeyUp]. */
    object KeyDown : MorseSignal

    /** The held key was released after [durationMs]. A [cancelled] mark is not decoded. */
    data class KeyUp(val durationMs: Long, val cancelled: Boolean) : MorseSignal

    /** A complete mark sent in one go. [fixed] marks come from the dot and dash buttons. */
    data class Mark(val durationMs: Long, val fixed: Boolean) : MorseSignal

    companion object {
        const val MESSAGE_TYPE = "morse"

        fun fromJson(message: JSONObject): MorseSignal? {
            val duration = message.optLong("ms").coerceIn(0, MAX_MORSE_MARK_MS)
            return when (message.optString("kind")) {
                "down" -> KeyDown
                "up" -> KeyUp(duration, message.optBoolean("cancelled"))
                "mark" -> Mark(duration, message.optBoolean("fixed"))
                else -> null
            }
        }
    }

    fun toJsonFields(): Map<String, Any> = when (this) {
        KeyDown -> mapOf("kind" to "down")
        is KeyUp -> mapOf("kind" to "up", "ms" to durationMs, "cancelled" to cancelled)
        is Mark -> mapOf("kind" to "mark", "ms" to durationMs, "fixed" to fixed)
    }
}

/** What the Morse screen shows: decoded text so far plus the letter being keyed. */
data class MorseState(
    val sentText: String = "",
    val sentPattern: String = "",
    val receivedText: String = "",
    val receivedPattern: String = "",
    /** The other watch is keying a mark right now. */
    val receiving: Boolean = false
)

/** Morse preferences, stored with the other app settings. */
internal class MorseSettings(context: Context) {
    enum class Mode { FREE, BUTTONS }

    private companion object {
        const val KEY_MODE = "morse_mode"
        const val KEY_VIBRATE = "morse_vibrate"
        const val KEY_BEEP = "morse_beep"
    }

    private val preferences = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Free: one key held for as long as the mark lasts. Buttons: separate dot and dash buttons. */
    var mode: Mode
        get() = if (preferences.getString(KEY_MODE, null) == Mode.BUTTONS.name) Mode.BUTTONS else Mode.FREE
        set(value) = preferences.edit().putString(KEY_MODE, value.name).apply()

    /** Vibrate for incoming Morse. */
    var vibrate: Boolean
        get() = preferences.getBoolean(KEY_VIBRATE, true)
        set(value) = preferences.edit().putBoolean(KEY_VIBRATE, value).apply()

    /** Beep for incoming Morse, and for your own keying. */
    var beep: Boolean
        get() = preferences.getBoolean(KEY_BEEP, false)
        set(value) = preferences.edit().putBoolean(KEY_BEEP, value).apply()
}

/**
 * Turns marks into letters. Free keying adapts to the sender's speed; button marks have fixed
 * lengths. A letter ends after a pause, and a longer pause adds a space. [gapAllowanceMs] lengthens
 * those pauses for marks that arrive over the link, where pauses look longer than they were.
 */
internal class MorseDecoder(
    private val handler: Handler,
    private val gapAllowanceMs: Long = 0,
    private val onChanged: () -> Unit
) {
    companion object {
        const val DOT_MS = 120L
        const val DASH_MS = 360L

        private const val FIXED_DASH_THRESHOLD_MS = (DOT_MS + DASH_MS) / 2
        private const val FIXED_LETTER_GAP_MS = 1_000L
        private const val FIXED_WORD_GAP_MS = 2_500L

        private const val INITIAL_UNIT_MS = 120f
        private const val MIN_UNIT_MS = 60f
        private const val MAX_UNIT_MS = 250f
        private const val UNIT_SMOOTHING = 0.3f
        private const val MIN_LETTER_GAP_MS = 500L
        private const val MAX_LETTER_GAP_MS = 1_200L
        private const val WORD_GAP_FACTOR = 2.5f

        private const val MAX_TEXT_LENGTH = 48
        private const val MAX_PATTERN_LENGTH = 7
        private const val UNKNOWN = '?'

        private val LETTERS = mapOf(
            ".-" to 'A', "-..." to 'B', "-.-." to 'C', "-.." to 'D', "." to 'E', "..-." to 'F',
            "--." to 'G', "...." to 'H', ".." to 'I', ".---" to 'J', "-.-" to 'K', ".-.." to 'L',
            "--" to 'M', "-." to 'N', "---" to 'O', ".--." to 'P', "--.-" to 'Q', ".-." to 'R',
            "..." to 'S', "-" to 'T', "..-" to 'U', "...-" to 'V', ".--" to 'W', "-..-" to 'X',
            "-.--" to 'Y', "--.." to 'Z',
            "-----" to '0', ".----" to '1', "..---" to '2', "...--" to '3', "....-" to '4',
            "....." to '5', "-...." to '6', "--..." to '7', "---.." to '8', "----." to '9',
            ".-.-.-" to '.', "--..--" to ',', "..--.." to '?', "-..-." to '/', "-...-" to '=',
            ".--.-." to '@', "-.-.--" to '!'
        )
    }

    var text = ""
        private set

    /** Dots and dashes of the letter being keyed, e.g. "..-". */
    var pattern = ""
        private set

    private var unitMs = INITIAL_UNIT_MS
    private var lastMarkFixed = false
    private val finishLetter = Runnable { completeLetter() }
    private val addWordGap = Runnable {
        completeLetter()
        if (text.isNotEmpty() && !text.endsWith(' ')) {
            append(' ')
            onChanged()
        }
    }

    /** A held mark began: hold off ending the letter. */
    fun markStarted() {
        handler.removeCallbacks(finishLetter)
        handler.removeCallbacks(addWordGap)
    }

    /** A held mark was abandoned: resume waiting for the end of the letter. */
    fun markAborted() = scheduleGaps(tailMs = 0)

    /** Adds a mark of [durationMs]. [tailMs] is how long until it finishes playing, if not yet. */
    fun addMark(durationMs: Long, fixed: Boolean, tailMs: Long = 0) {
        markStarted()
        lastMarkFixed = fixed
        val dash = if (fixed) durationMs >= FIXED_DASH_THRESHOLD_MS else classifyFree(durationMs)
        pattern += if (dash) '-' else '.'
        if (pattern.length > MAX_PATTERN_LENGTH) completeLetter()
        onChanged()
        scheduleGaps(tailMs)
    }

    fun clear() {
        markStarted()
        text = ""
        pattern = ""
        unitMs = INITIAL_UNIT_MS
        onChanged()
    }

    /** A dash is at least two units; the unit follows the sender's speed. */
    private fun classifyFree(durationMs: Long): Boolean {
        val dash = durationMs >= unitMs * 2
        val sample = if (dash) durationMs / 3f else durationMs.toFloat()
        unitMs = (unitMs * (1 - UNIT_SMOOTHING) + sample * UNIT_SMOOTHING).coerceIn(MIN_UNIT_MS, MAX_UNIT_MS)
        return dash
    }

    private fun scheduleGaps(tailMs: Long) {
        markStarted()
        val letterGap = if (lastMarkFixed) {
            FIXED_LETTER_GAP_MS
        } else {
            (unitMs * 4).toLong().coerceIn(MIN_LETTER_GAP_MS, MAX_LETTER_GAP_MS)
        }
        val wordGap = if (lastMarkFixed) FIXED_WORD_GAP_MS else (letterGap * WORD_GAP_FACTOR).toLong()
        val delay = tailMs + gapAllowanceMs
        if (pattern.isNotEmpty()) handler.postDelayed(finishLetter, delay + letterGap)
        handler.postDelayed(addWordGap, delay + wordGap)
    }

    private fun completeLetter() {
        if (pattern.isEmpty()) return
        append(LETTERS[pattern] ?: UNKNOWN)
        pattern = ""
        onChanged()
    }

    private fun append(char: Char) {
        text = (text + char).takeLast(MAX_TEXT_LENGTH)
    }
}

/** A steady 800 Hz beep that starts and stops instantly, for as long as a mark lasts. */
internal class MorseTone {
    private companion object {
        const val SAMPLE_RATE = 16_000
        const val FREQUENCY = 800 // a whole number of samples per cycle, so the loop is seamless
        const val LOOP_SAMPLES = 1_600
        const val AMPLITUDE = 0.45f
    }

    private var track: AudioTrack? = null
    private var playing = false

    fun start() {
        if (playing) return
        val output = ensureTrack() ?: return
        try {
            output.play()
            playing = true
        } catch (error: Exception) {
            Log.w(TAG, "Could not start beep", error)
        }
    }

    fun stop() {
        if (!playing) return
        playing = false
        try {
            track?.pause()
        } catch (_: Exception) {
        }
    }

    fun release() {
        stop()
        track?.release()
        track = null
    }

    private fun ensureTrack(): AudioTrack? {
        track?.let { return it }
        return try {
            val samples = ShortArray(LOOP_SAMPLES) { index ->
                (sin(2 * PI * FREQUENCY * index / SAMPLE_RATE) * AMPLITUDE * Short.MAX_VALUE).toInt().toShort()
            }
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(LOOP_SAMPLES * 2)
                .build()
                .also { output ->
                    output.write(samples, 0, samples.size)
                    output.setLoopPoints(0, LOOP_SAMPLES, -1)
                    track = output
                }
        } catch (error: Exception) {
            Log.w(TAG, "Could not create beep", error)
            null
        }
    }
}

/**
 * Plays marks as vibration and/or a beep, as set in [MorseSettings]. [onBeep] runs before each
 * beep so the link can switch the audio to call mode, where the beep is loud and on the speaker.
 */
internal class MorseOutput(context: Context, private val onBeep: () -> Unit) {
    private companion object {
        /** Shorter buzzes are hard to feel. */
        const val MIN_VIBRATION_MS = 40L
    }

    private val settings = MorseSettings(context)
    private val handler = Handler(Looper.getMainLooper())
    private val tone = MorseTone()
    private val stopTone = Runnable { tone.stop() }
    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        context.getSystemService(Vibrator::class.java)
    }

    /** An incoming held mark began; [stopIncoming] ends it. */
    fun startIncoming() {
        if (settings.vibrate) vibrate(MAX_MORSE_MARK_MS)
        if (settings.beep) startTone()
    }

    fun stopIncoming() {
        try {
            vibrator?.cancel()
        } catch (_: Exception) {
        }
        stopTone()
    }

    fun pulseIncoming(durationMs: Long) {
        if (settings.vibrate) vibrate(durationMs.coerceAtLeast(MIN_VIBRATION_MS))
        if (settings.beep) beepFor(durationMs)
    }

    /** Your own keying is heard (when beeps are on) but not felt. */
    fun startSidetone() {
        if (settings.beep) startTone()
    }

    fun stopSidetone() = stopTone()

    fun pulseSidetone(durationMs: Long) {
        if (settings.beep) beepFor(durationMs)
    }

    fun release() {
        stopIncoming()
        tone.release()
    }

    private fun startTone() {
        handler.removeCallbacks(stopTone)
        onBeep()
        tone.start()
    }

    private fun stopTone() {
        handler.removeCallbacks(stopTone)
        tone.stop()
    }

    private fun beepFor(durationMs: Long) {
        startTone()
        handler.postDelayed(stopTone, durationMs)
    }

    private fun vibrate(durationMs: Long) {
        val output = vibrator?.takeIf { it.hasVibrator() } ?: return
        val effect = VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                output.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_COMMUNICATION_REQUEST))
            } else {
                output.vibrate(effect)
            }
        } catch (error: Exception) {
            Log.w(TAG, "Could not vibrate", error)
        }
    }
}

/**
 * Both directions of a Morse session: keys local marks and sends them with [send], plays and
 * decodes incoming ones, and reports the decoded text through [onChanged]. Main thread only.
 */
internal class MorseLink(
    context: Context,
    private val send: (MorseSignal) -> Unit,
    onBeep: () -> Unit,
    private val onChanged: (MorseState) -> Unit
) {
    private companion object {
        /**
         * A held key goes live only after this long. A quicker tap is sent as one complete mark,
         * and a swipe that starts on the key sends nothing at all.
         */
        const val LIVE_DELAY_MS = 100L

        /**
         * A held mark reaches the other watch [LIVE_DELAY_MS] after the press, plus Bluetooth
         * jitter, so pauses before it look longer there than they were.
         */
        const val RECEIVED_GAP_ALLOWANCE_MS = LIVE_DELAY_MS + 80
    }

    private val handler = Handler(Looper.getMainLooper())
    private val output = MorseOutput(context, onBeep)
    private val sent = MorseDecoder(handler) { publish() }
    private val received = MorseDecoder(handler, RECEIVED_GAP_ALLOWANCE_MS) { publish() }

    private var keyDownAt = 0L // elapsedRealtime; 0 while the key is up
    private var keyLive = false
    private var receiving = false

    private val goLive = Runnable {
        if (keyDownAt != 0L) {
            keyLive = true
            send(MorseSignal.KeyDown)
        }
    }
    private val endIncomingPulse = Runnable {
        receiving = false
        publish()
    }

    val state: MorseState
        get() = MorseState(sent.text, sent.pattern, received.text, received.pattern, receiving)

    fun keyDown() {
        if (keyDownAt != 0L) return
        keyDownAt = SystemClock.elapsedRealtime()
        keyLive = false
        sent.markStarted()
        output.startSidetone()
        handler.postDelayed(goLive, LIVE_DELAY_MS)
    }

    fun keyUp(cancelled: Boolean) {
        if (keyDownAt == 0L) return
        val duration = (SystemClock.elapsedRealtime() - keyDownAt).coerceAtMost(MAX_MORSE_MARK_MS)
        keyDownAt = 0L
        handler.removeCallbacks(goLive)
        output.stopSidetone()
        when {
            keyLive -> send(MorseSignal.KeyUp(duration, cancelled))
            !cancelled -> send(MorseSignal.Mark(duration, fixed = false))
        }
        keyLive = false
        if (cancelled) sent.markAborted() else sent.addMark(duration, fixed = false)
    }

    /** Dot or dash button. */
    fun tap(dash: Boolean) {
        val duration = if (dash) MorseDecoder.DASH_MS else MorseDecoder.DOT_MS
        send(MorseSignal.Mark(duration, fixed = true))
        output.pulseSidetone(duration)
        sent.addMark(duration, fixed = true, tailMs = duration)
    }

    fun receive(signal: MorseSignal) {
        handler.removeCallbacks(endIncomingPulse)
        when (signal) {
            MorseSignal.KeyDown -> {
                receiving = true
                received.markStarted()
                output.startIncoming()
                publish()
            }
            is MorseSignal.KeyUp -> {
                receiving = false
                output.stopIncoming()
                if (signal.cancelled) received.markAborted() else received.addMark(signal.durationMs, fixed = false)
                publish()
            }
            is MorseSignal.Mark -> {
                receiving = true
                output.pulseIncoming(signal.durationMs)
                received.addMark(signal.durationMs, signal.fixed, tailMs = signal.durationMs)
                handler.postDelayed(endIncomingPulse, signal.durationMs)
            }
        }
    }

    fun clearText() {
        sent.clear()
        received.clear()
    }

    /** The link ended: stop any mark in progress and start the next session blank. */
    fun reset() {
        keyUp(cancelled = true)
        handler.removeCallbacks(endIncomingPulse)
        receiving = false
        output.stopIncoming()
        clearText()
    }

    fun release() {
        reset()
        output.release()
    }

    private fun publish() = onChanged(state)
}
