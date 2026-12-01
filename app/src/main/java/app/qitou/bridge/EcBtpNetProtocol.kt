// SPDX-License-Identifier: AGPL-3.0-only
// EasyConn build-net messages adapted from MOTO-HUB.
package app.qitou.bridge

import java.nio.charset.StandardCharsets
import org.json.JSONObject

internal object EcBtpNetProtocol {
    const val CMD_CLIENT_INFO: Byte = 0x30
    const val CMD_REQUEST_BUILD_NET: Byte = 0x50
    const val CMD_NOTIFY_BUILD_NET_FINISH: Byte = 0x51
    const val CMD_NOTIFY_AP_INFO: Byte = 0x52
    const val CMD_NOTIFY_CAR_NET_INFO: Byte = 0x53
    const val CMD_HANDSHAKE_RESPONSE: Byte = 0x58

    const val STATUS_AUTH_FAILED = -2
    const val STATUS_AUTH_PENDING = -1
    const val STATUS_ALREADY_BUILT = 0
    const val STATUS_PHONE_JOINS_DASH = 1
    const val STATUS_USE_PHONE_AP = 2

    const val SUPPORT_BUILD_NET = 0b10
    private const val MAX_PAYLOAD_BYTES = 251

    data class Handshake(
        val supportFunction: Int,
        val modelId: String?,
    ) {
        val supportsBuildNet: Boolean
            get() = supportFunction and SUPPORT_BUILD_NET != 0
    }

    data class BuildNet(
        val status: Int,
        val frequencyMhz: Int,
        val dashSsid: String?,
        val dashMode: Int,
    )

    data class CarNetInterface(val name: String?, val ip: String)

    fun clientInfo(): ByteArray {
        val payload = JSONObject()
            .put("phoneType", 0)
            .put("phoneID", "QITOU")
            .toString()
            .toByteArray(StandardCharsets.UTF_8)
        return EcBtpProtocol.build(CMD_CLIENT_INFO, payload)
    }

    fun requestBuildNet(): ByteArray =
        EcBtpProtocol.build(CMD_REQUEST_BUILD_NET, ByteArray(0))

    fun buildNetFinished(): ByteArray =
        EcBtpProtocol.build(CMD_NOTIFY_BUILD_NET_FINISH, ByteArray(0))

    fun phoneApInfo(
        ssid: String,
        password: String,
        auth: String,
        ip: String,
    ): ByteArray? {
        val payload = JSONObject()
            .put("ssid", ssid)
            .put("pwd", password)
            .put("auth", auth)
            .put("mac", "")
            .put("ip", ip)
            .toString()
            .toByteArray(StandardCharsets.UTF_8)
        if (payload.size > MAX_PAYLOAD_BYTES) return null
        return EcBtpProtocol.build(CMD_NOTIFY_AP_INFO, payload)
    }

    fun parseHandshake(payload: ByteArray): Handshake? {
        val json = readJson(payload) ?: return null
        if (!json.has("supportFunction")) return null
        return Handshake(
            supportFunction = json.optInt("supportFunction"),
            modelId = json.optString("modelid").ifBlank { null },
        )
    }

    fun parseBuildNet(payload: ByteArray): BuildNet? {
        val json = readJson(payload) ?: return null
        if (!json.has("status")) return null
        val device = json.optJSONObject("carNetDeviceInfo")
        return BuildNet(
            status = json.optInt("status"),
            frequencyMhz = json.optInt("phoneApFrequency"),
            dashSsid = device?.optString("ssid")?.ifBlank { null },
            dashMode = device?.optInt("mode") ?: 0,
        )
    }

    fun parseCarNetInterfaces(payload: ByteArray): List<CarNetInterface> {
        val json = readJson(payload) ?: return emptyList()
        val data = json.optJSONArray("data") ?: return emptyList()
        return buildList {
            for (index in 0 until data.length()) {
                val item = data.optJSONObject(index) ?: continue
                val ip = item.optString("ip").takeIf(String::isNotBlank) ?: continue
                add(
                    CarNetInterface(
                        name = item.optString("name").ifBlank { null },
                        ip = ip,
                    ),
                )
            }
        }
    }

    private fun readJson(payload: ByteArray): JSONObject? =
        runCatching { JSONObject(payload.toString(StandardCharsets.UTF_8)) }.getOrNull()

    class FrameAssembler {
        private var pending = ByteArray(0)

        fun accept(chunk: ByteArray): List<EcBtpProtocol.Frame> {
            if (chunk.isEmpty()) return emptyList()
            pending += chunk
            val frames = mutableListOf<EcBtpProtocol.Frame>()
            var index = 0
            var consumedTo = 0
            var firstIncomplete = -1
            while (index < pending.size) {
                if (pending[index] != EcBtpProtocol.START) {
                    index++
                    continue
                }
                if (index + 2 >= pending.size) {
                    if (firstIncomplete < 0) firstIncomplete = index
                    break
                }
                val length = pending[index + 2].toInt() and 0xFF
                val end = index + length + 1
                if (end > pending.size) {
                    if (firstIncomplete < 0) firstIncomplete = index
                    index++
                    continue
                }
                val frame = EcBtpProtocol.parse(pending.copyOfRange(index, end))
                if (frame != null) {
                    frames += frame
                    index = end
                    consumedTo = end
                } else {
                    index++
                }
            }
            val retainFrom =
                if (firstIncomplete >= consumedTo) firstIncomplete else pending.size
            pending = if (retainFrom >= pending.size) {
                ByteArray(0)
            } else {
                pending.copyOfRange(retainFrom, pending.size)
            }
            if (pending.size > 4096) pending = ByteArray(0)
            return frames
        }
    }
}
