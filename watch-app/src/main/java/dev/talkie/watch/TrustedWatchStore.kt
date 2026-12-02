package dev.talkie.watch

import android.content.Context

internal const val PREFS_NAME = "watch_talkie_local"

/** The one watch this watch connects to automatically. [id] is its Bluetooth address. */
data class TrustedWatch(
    val id: String,
    val name: String
) {
    fun matches(peer: NearbyPeer): Boolean = peer.id == id

    companion object {
        fun from(peer: NearbyPeer) = TrustedWatch(peer.id, peer.name)
    }
}

/** Persists the trusted watch in the app's shared preferences. */
internal class TrustedWatchStore(context: Context) {
    private companion object {
        const val KEY_ID = "trusted_id"
        const val KEY_NAME = "trusted_name"
        // Written by versions that also supported Wi-Fi Direct.
        const val KEY_LEGACY_TRANSPORT = "trusted_transport"
        const val LEGACY_BLUETOOTH = "BLUETOOTH"
    }

    private val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): TrustedWatch? {
        val legacyTransport = preferences.getString(KEY_LEGACY_TRANSPORT, null)
        if (legacyTransport != null && legacyTransport != LEGACY_BLUETOOTH) {
            // A Wi-Fi Direct address cannot be dialed over Bluetooth.
            clear()
            return null
        }
        val id = preferences.getString(KEY_ID, null) ?: return null
        val name = preferences.getString(KEY_NAME, null) ?: return null
        return TrustedWatch(id, name)
    }

    fun save(watch: TrustedWatch) {
        preferences.edit()
            .putString(KEY_ID, watch.id)
            .putString(KEY_NAME, watch.name)
            .remove(KEY_LEGACY_TRANSPORT)
            .apply()
    }

    fun clear() {
        preferences.edit().remove(KEY_ID).remove(KEY_NAME).remove(KEY_LEGACY_TRANSPORT).apply()
    }
}
