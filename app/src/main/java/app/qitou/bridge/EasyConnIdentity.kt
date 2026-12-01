package app.qitou.bridge

import android.os.Build

/**
 * PXC identifies the calling phone app by package and version. Keep those
 * fields with the instrument profile instead of leaking one vendor's identity
 * into every EasyConn-compatible dashboard.
 */
data class EasyConnIdentityProfile(
    val probePackageName: String,
    val replyPackageName: String,
    val versionCode: Int,
    val useAndroidReleaseVersion: Boolean,
) {
    val phoneOsVersion: String
        get() = if (useAndroidReleaseVersion) {
            Build.VERSION.RELEASE
        } else {
            Build.VERSION.SDK_INT.toString()
        }
}

object EasyConnIdentityProfiles {
    val cfmoto = EasyConnIdentityProfile(
        probePackageName = "com.cfmoto.cfmotointernational",
        replyPackageName = "com.cfmoto.cfmotointernational",
        versionCode = 126,
        useAndroidReleaseVersion = false,
    )

    val easyConn = EasyConnIdentityProfile(
        probePackageName = "net.easyconn.carman",
        replyPackageName = "net.easyconn.carman",
        versionCode = 10_100,
        useAndroidReleaseVersion = true,
    )

    fun forSelection(selection: InstrumentSelection): EasyConnIdentityProfile =
        when (selection) {
            InstrumentSelection.KOVE_450RR_EC -> easyConn
            else -> cfmoto
        }
}

/**
 * The probe port returns an ACK command with a JSON status body. Empty ACKs
 * are accepted for older firmware; a non-empty body must explicitly succeed.
 */
internal fun isPxcProbeAccepted(frame: PxcFrame?): Boolean {
    if (frame?.cmd != PxcFrame.CMD_MDNS_RESPOND_ACK) return false
    if (frame.payload.isEmpty()) return true
    val body = frame.payload.toString(Charsets.UTF_8)
    val value = PROBE_STATUS.find(body)?.groupValues?.getOrNull(1) ?: return false
    return value.equals("true", ignoreCase = true) || value == "1"
}

private val PROBE_STATUS = Regex(""""status"\s*:\s*(true|false|1|0)""", RegexOption.IGNORE_CASE)
