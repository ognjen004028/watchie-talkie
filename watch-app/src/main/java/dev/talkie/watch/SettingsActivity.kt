package dev.talkie.watch

import android.app.Activity
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import dev.talkie.watch.AudioSettings.Companion.MAX_LEVEL

/** Speaker volume and mic gain. Changes are saved at once and apply to a live session. */
class SettingsActivity : Activity() {
    private enum class Setting { SPEAKER, MIC }

    private lateinit var settings: AudioSettings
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

    /** The setting the bezel adjusts. */
    private var selected = Setting.SPEAKER

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        settings = AudioSettings(this)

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

        speakerCard.setOnClickListener { select(Setting.SPEAKER) }
        micCard.setOnClickListener { select(Setting.MIC) }
        speakerDown.setOnClickListener { change(Setting.SPEAKER, -1) }
        speakerUp.setOnClickListener { change(Setting.SPEAKER, +1) }
        micDown.setOnClickListener { change(Setting.MIC, -1) }
        micUp.setOnClickListener { change(Setting.MIC, +1) }
        render()
    }

    private fun select(setting: Setting) {
        selected = setting
        render()
    }

    private fun change(setting: Setting, delta: Int) {
        selected = setting
        when (setting) {
            Setting.SPEAKER -> settings.speakerLevel += delta
            Setting.MIC -> settings.micLevel += delta
        }
        render()
    }

    private fun render() {
        val speaker = settings.speakerLevel
        speakerValue.text = speaker.toString()
        speakerDetail.text = if (speaker == 0) getString(R.string.settings_muted) else getString(R.string.settings_gain, settings.speakerGain)
        speakerDown.isEnabled = speaker > 0
        speakerUp.isEnabled = speaker < MAX_LEVEL
        speakerCard.isActivated = selected == Setting.SPEAKER

        val mic = settings.micLevel
        micValue.text = mic.toString()
        micDetail.text = getString(R.string.settings_gain, settings.micGain)
        micDown.isEnabled = mic > 0
        micUp.isEnabled = mic < MAX_LEVEL
        micCard.isActivated = selected == Setting.MIC
    }

    /** Rotating bezel or crown adjusts the highlighted setting. */
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action != MotionEvent.ACTION_SCROLL || !event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)) {
            return super.dispatchGenericMotionEvent(event)
        }
        // Clockwise rotation reports a negative scroll value.
        val delta = -event.getAxisValue(MotionEvent.AXIS_SCROLL)
        if (delta != 0f) {
            change(selected, if (delta > 0) 1 else -1)
            window.decorView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        return true
    }
}
