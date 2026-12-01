package app.qitou.bridge

/** Shared recognition for Bluetooth names used by EasyConn-compatible dashboards. */
internal object DashboardBluetoothMatcher {
    private val productNames = listOf(
        "CFMOTO",
        "ZEEHO",
        "KOVE",
        "CARBIT",
        "EASYCONN",
    )

    fun score(name: String?, savedName: String? = null): Int {
        val candidate = name?.trim()?.uppercase().orEmpty()
        if (candidate.isEmpty()) return 0
        val saved = savedName?.trim()?.uppercase().orEmpty()
        if (saved.length >= 4 &&
            (candidate.contains(saved) || saved.contains(candidate))
        ) {
            return 4
        }
        if (productNames.any(candidate::contains)) return 3
        if (candidate.startsWith("CQKY_") ||
            candidate.startsWith("KY") ||
            candidate.startsWith("EC")
        ) {
            return 2
        }
        return 0
    }
}
