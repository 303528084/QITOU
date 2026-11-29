package app.qitou.bridge

internal enum class A2dpLinkState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    DISCONNECTING,
    UNKNOWN,
}

/** Prevents repeated hidden-API connect calls from disrupting a healthy A2DP link. */
internal object A2dpReconnectPolicy {
    const val MAX_ATTEMPTS = 3

    fun mapState(rawState: Int?): A2dpLinkState = when (rawState) {
        0 -> A2dpLinkState.DISCONNECTED
        1 -> A2dpLinkState.CONNECTING
        2 -> A2dpLinkState.CONNECTED
        3 -> A2dpLinkState.DISCONNECTING
        else -> A2dpLinkState.UNKNOWN
    }

    fun shouldRequest(
        state: A2dpLinkState,
        attempts: Int,
        now: Long,
        nextAttemptAt: Long,
    ): Boolean =
        state == A2dpLinkState.DISCONNECTED &&
            attempts < MAX_ATTEMPTS &&
            now >= nextAttemptAt

    fun delayAfterAttempt(attempts: Int): Long = when (attempts) {
        1 -> 15_000L
        2 -> 60_000L
        else -> Long.MAX_VALUE
    }
}
