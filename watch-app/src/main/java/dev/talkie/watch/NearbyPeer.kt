package dev.talkie.watch

enum class NearbyTransport {
    WIFI_DIRECT,
    BLUETOOTH
}

data class NearbyPeer(
    val id: String,
    val name: String,
    val transport: NearbyTransport
)
