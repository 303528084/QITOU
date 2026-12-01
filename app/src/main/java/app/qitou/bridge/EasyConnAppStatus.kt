package app.qitou.bridge

import org.json.JSONObject

/**
 * Official EasyConn apps announce whether a mirror is merely connected or actually live.
 * Some dashboards keep their own page until they receive mode 1.
 */
internal object EasyConnAppStatus {
    const val MODE_MIRROR_LIVE = 1
    const val MODE_BACKGROUND = 2

    fun payload(
        mode: Int,
        width: Int,
        height: Int,
        displayRotation: Int,
        enableAccessibility: Boolean,
        enableAoAHid: Boolean,
    ): ByteArray = JSONObject()
        .put("mode", mode)
        .put("displayRotation", displayRotation)
        .put("width", width)
        .put("height", height)
        .put("enableAccessibility", enableAccessibility)
        .put("enableAOAHid", enableAoAHid)
        .toString()
        .toByteArray(Charsets.UTF_8)
}
