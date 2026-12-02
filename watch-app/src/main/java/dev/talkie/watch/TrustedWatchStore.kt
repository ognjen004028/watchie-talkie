package dev.talkie.watch

import android.content.Context

internal const val PREFS_NAME = "watch_talkie_local"

/** The one watch this watch connects to automatically. */
data class TrustedWatch(
    val id: String,
    val name: String,
    val transport: NearbyTransport
) {
    /**
     * Wi-Fi Direct addresses can be re-randomized by the system, so a watch with the same name
     * on the same transport also counts as the trusted one.
     */
    fun matches(peer: NearbyPeer): Boolean =
        peer.transport == transport && (peer.id == id || peer.name == name)

    companion object {
        fun from(peer: NearbyPeer) = TrustedWatch(peer.id, peer.name, peer.transport)
    }
}

/** Persists the trusted watch in the app's shared preferences. */
internal class TrustedWatchStore(context: Context) {
    private companion object {
        const val KEY_ID = "trusted_id"
        const val KEY_NAME = "trusted_name"
        const val KEY_TRANSPORT = "trusted_transport"
    }

    private val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): TrustedWatch? {
        val id = preferences.getString(KEY_ID, null) ?: return null
        val name = preferences.getString(KEY_NAME, null) ?: return null
        val transport = preferences.getString(KEY_TRANSPORT, null)
            ?.let { stored -> NearbyTransport.entries.firstOrNull { it.name == stored } }
            ?: return null
        return TrustedWatch(id, name, transport)
    }

    fun save(watch: TrustedWatch) {
        preferences.edit()
            .putString(KEY_ID, watch.id)
            .putString(KEY_NAME, watch.name)
            .putString(KEY_TRANSPORT, watch.transport.name)
            .apply()
    }

    fun clear() {
        preferences.edit().remove(KEY_ID).remove(KEY_NAME).remove(KEY_TRANSPORT).apply()
    }
}
