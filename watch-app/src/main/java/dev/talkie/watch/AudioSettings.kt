package dev.talkie.watch

import android.content.Context
import kotlin.math.abs
import kotlin.math.sign
import kotlin.math.tanh

/**
 * Speaker volume and microphone gain, kept in the app's shared preferences. Every instance reads
 * the same preferences, so a change made on the settings screen applies to a live session at once.
 */
internal class AudioSettings(context: Context) {
    companion object {
        const val MAX_LEVEL = 10
        private const val DEFAULT_SPEAKER_LEVEL = 7
        private const val DEFAULT_MIC_LEVEL = 5

        private const val KEY_SPEAKER = "playback_volume"
        private const val KEY_MIC = "mic_gain"

        // Software gain per level. Above 1.0 the soft limiter keeps peaks from clipping harshly.
        private val SPEAKER_GAINS = floatArrayOf(0f, 0.15f, 0.3f, 0.5f, 0.7f, 1f, 1.3f, 1.7f, 2.1f, 2.6f, 3.2f)
        // The microphone never goes fully silent; level 5 sends the signal unchanged.
        private val MIC_GAINS = floatArrayOf(0.3f, 0.45f, 0.6f, 0.75f, 0.9f, 1f, 1.3f, 1.7f, 2.1f, 2.6f, 3.2f)
        private const val LIMITER_KNEE = 0.7f

        /** Scales [samples] in place, softly compressing peaks above [LIMITER_KNEE] of full scale. */
        fun applyGain(samples: ShortArray, gain: Float) {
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
    }

    private val preferences = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Playback level, 0 (muted) to [MAX_LEVEL]. */
    var speakerLevel: Int
        get() = preferences.getInt(KEY_SPEAKER, DEFAULT_SPEAKER_LEVEL).coerceIn(0, MAX_LEVEL)
        set(value) = preferences.edit().putInt(KEY_SPEAKER, value.coerceIn(0, MAX_LEVEL)).apply()

    /** Microphone level, 0 to [MAX_LEVEL]. */
    var micLevel: Int
        get() = preferences.getInt(KEY_MIC, DEFAULT_MIC_LEVEL).coerceIn(0, MAX_LEVEL)
        set(value) = preferences.edit().putInt(KEY_MIC, value.coerceIn(0, MAX_LEVEL)).apply()

    val speakerGain: Float
        get() = SPEAKER_GAINS[speakerLevel]

    val micGain: Float
        get() = MIC_GAINS[micLevel]
}
