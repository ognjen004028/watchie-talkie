package dev.talkie.watch

enum class NearbyTransport {
    WIFI_DIRECT,
    BLUETOOTH
}

data class NearbyPeer(
    val id: String,
    val name: String,
    val transport: NearbyTransport
) {
    val displayName: String
        get() = when (transport) {
            NearbyTransport.WIFI_DIRECT -> "$name · Wi-Fi Direct"
            NearbyTransport.BLUETOOTH -> "$name · Bluetooth"
        }
}
