package dev.talkie.watch

/** A watch reachable over Bluetooth. [id] is its Bluetooth address. */
data class NearbyPeer(
    val id: String,
    val name: String,
    /** Already paired in the watch's Bluetooth settings, so it can be dialed without a scan. */
    val paired: Boolean = false
)
