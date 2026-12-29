package com.shilapi.xcertplay

/** One state per physical insertion. Each transition invalidates all outstanding callbacks. */
internal class CarLifeUsbState {
    enum class Stage(val timeoutMs: Long = 0) {
        DEBOUNCE(500),
        PERMISSION(30_000),
        PROBE(2_000),
        CONFIRM,
        RELEASE(5_000),
        ENUMERATE(8_000),
        HANDSHAKE(15_000),
        CONNECTED,
        RETRY(2_000),
        RECOVER,
        PAUSED,
    }

    @Volatile var stage = Stage.DEBOUNCE
        private set
    @Volatile var token = 0L
        private set
    @Volatile var ownsRoute = false
        private set
    private var retried = false
    private var requestedAccessory = false

    fun expectedAccessory(ordinaryToAccessory: Boolean) = requestedAccessory && ordinaryToAccessory

    fun blocksStartup(manual: Boolean, recoveringWireless: Boolean): Boolean =
        stage != Stage.PAUSED && (ownsRoute || manual || !recoveringWireless)

    fun enter(next: Stage): Long {
        token++
        stage = next
        if (next == Stage.RELEASE) ownsRoute = true
        if (next == Stage.ENUMERATE) requestedAccessory = true
        if (next == Stage.PAUSED) ownsRoute = false
        return token
    }

    fun failure(recoverable: Boolean): Stage {
        if (recoverable && !retried) {
            retried = true
            return Stage.RETRY
        }
        return if (ownsRoute) Stage.RECOVER else Stage.PAUSED
    }

    companion object {
        const val DETACH_MS = 2_000L

        fun requiresConfirmation(connected: Boolean, pair: String?, remembered: Boolean): Boolean =
            connected && (pair == null || !remembered)

        // Never use a product name, port, cached peer or common placeholder as an identity.
        fun pair(wireless: String?, vendor: Int, usbSerial: String?): String? {
            if (wireless == null || !CarLifeDirect.validAddress(wireless)) return null
            val serial = usbSerial?.trim()?.takeIf { it.length in 6..128 } ?: return null
            if (serial.all { it == serial.first() } || serial.lowercase() in setOf(
                    "unknown", "android", "0123456789", "0123456789abcdef", "1234567890", "0720serialno.",
                )) return null
            val identity = "${wireless.uppercase()}|$vendor|$serial"
            return java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }
    }
}
