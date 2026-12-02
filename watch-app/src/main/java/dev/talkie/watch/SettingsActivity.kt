package dev.talkie.watch

import android.app.Activity
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.ScrollView
import android.widget.TextView
import dev.talkie.watch.AudioSettings.Companion.MAX_LEVEL

/** Speaker volume, mic gain and Morse options. Changes are saved at once and apply to a live session. */
class SettingsActivity : Activity() {
    private enum class Level { SPEAKER, MIC }

    private lateinit var settings: AudioSettings
    private lateinit var morseSettings: MorseSettings
    private lateinit var scroll: ScrollView
    private lateinit var speakerCard: View
    private lateinit var speakerValue: TextView
    private lateinit var speakerDetail: TextView
    private lateinit var speakerDown: View
    private lateinit var speakerUp: View
    private lateinit var micCard: View
    private lateinit var micValue: TextView
    private lateinit var micDetail: TextView
    private lateinit var micDown: View
    private lateinit var micUp: View
    private lateinit var morseModeValue: TextView
    private lateinit var morseVibrateValue: TextView
    private lateinit var morseBeepValue: TextView

    /** The level the bezel adjusts; with none selected the bezel scrolls the screen. */
    private var selected: Level? = Level.SPEAKER

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        settings = AudioSettings(this)
        morseSettings = MorseSettings(this)

        scroll = findViewById(R.id.settings_scroll)
        speakerCard = findViewById(R.id.speaker_card)
        speakerValue = findViewById(R.id.speaker_value)
        speakerDetail = findViewById(R.id.speaker_detail)
        speakerDown = findViewById(R.id.speaker_down)
        speakerUp = findViewById(R.id.speaker_up)
        micCard = findViewById(R.id.mic_card)
        micValue = findViewById(R.id.mic_value)
        micDetail = findViewById(R.id.mic_detail)
        micDown = findViewById(R.id.mic_down)
        micUp = findViewById(R.id.mic_up)
        morseModeValue = findViewById(R.id.morse_mode_value)
        morseVibrateValue = findViewById(R.id.morse_vibrate_value)
        morseBeepValue = findViewById(R.id.morse_beep_value)

        speakerCard.setOnClickListener { toggleSelection(Level.SPEAKER) }
        micCard.setOnClickListener { toggleSelection(Level.MIC) }
        speakerDown.setOnClickListener { change(Level.SPEAKER, -1) }
        speakerUp.setOnClickListener { change(Level.SPEAKER, +1) }
        micDown.setOnClickListener { change(Level.MIC, -1) }
        micUp.setOnClickListener { change(Level.MIC, +1) }
        findViewById<View>(R.id.morse_mode_card).setOnClickListener {
            morseSettings.mode = if (morseSettings.mode == MorseSettings.Mode.FREE) {
                MorseSettings.Mode.BUTTONS
            } else {
                MorseSettings.Mode.FREE
            }
            onOptionChanged()
        }
        findViewById<View>(R.id.morse_vibrate_card).setOnClickListener {
            morseSettings.vibrate = !morseSettings.vibrate
            onOptionChanged()
        }
        findViewById<View>(R.id.morse_beep_card).setOnClickListener {
            morseSettings.beep = !morseSettings.beep
            onOptionChanged()
        }
        render()
    }

    private fun toggleSelection(level: Level) {
        selected = if (selected == level) null else level
        render()
    }

    private fun change(level: Level, delta: Int) {
        selected = level
        when (level) {
            Level.SPEAKER -> settings.speakerLevel += delta
            Level.MIC -> settings.micLevel += delta
        }
        render()
    }

    /** Tapping a Morse option also frees the bezel to scroll. */
    private fun onOptionChanged() {
        selected = null
        render()
    }

    private fun render() {
        val speaker = settings.speakerLevel
        speakerValue.text = speaker.toString()
        speakerDetail.text = if (speaker == 0) getString(R.string.settings_muted) else getString(R.string.settings_gain, settings.speakerGain)
        speakerDown.isEnabled = speaker > 0
        speakerUp.isEnabled = speaker < MAX_LEVEL
        speakerCard.isActivated = selected == Level.SPEAKER

        val mic = settings.micLevel
        micValue.text = mic.toString()
        micDetail.text = getString(R.string.settings_gain, settings.micGain)
        micDown.isEnabled = mic > 0
        micUp.isEnabled = mic < MAX_LEVEL
        micCard.isActivated = selected == Level.MIC

        morseModeValue.setText(
            if (morseSettings.mode == MorseSettings.Mode.FREE) R.string.morse_mode_free else R.string.morse_mode_buttons
        )
        showToggle(morseVibrateValue, morseSettings.vibrate)
        showToggle(morseBeepValue, morseSettings.beep)
    }

    private fun showToggle(view: TextView, on: Boolean) {
        view.setText(if (on) R.string.settings_on else R.string.settings_off)
        view.setTextColor(getColor(if (on) R.color.accent else R.color.text_faint))
    }

    /** Rotating bezel or crown adjusts the highlighted level, or scrolls when none is highlighted. */
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action != MotionEvent.ACTION_SCROLL || !event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)) {
            return super.dispatchGenericMotionEvent(event)
        }
        // Clockwise rotation reports a negative scroll value.
        val delta = -event.getAxisValue(MotionEvent.AXIS_SCROLL)
        if (delta == 0f) return true
        val level = selected
        if (level != null) {
            change(level, if (delta > 0) 1 else -1)
            window.decorView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        } else {
            val pixels = delta * ViewConfiguration.get(this).scaledVerticalScrollFactor
            scroll.smoothScrollBy(0, Math.round(pixels))
        }
        return true
    }
}
