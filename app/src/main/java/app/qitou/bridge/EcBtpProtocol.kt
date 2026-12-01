// SPDX-License-Identifier: AGPL-3.0-only
// EC-BTP framing adapted from MOTO-HUB for interoperable EasyConn dashboards.
package app.qitou.bridge

import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** EasyConn EC-BTP serial framing: `$ CMD LEN payload XOR LF`. */
internal object EcBtpProtocol {
    const val START: Byte = 0x24
    const val END: Byte = 0x0A
    const val CMD_SYNC_TIME: Byte = 0x01
    const val CMD_QUERY_TIME: Byte = 0x55

    private const val FRAME_OVERHEAD = 5
    private const val LENGTH_OVERHEAD = 4
    private const val MAX_STRING_PAYLOAD = 120

    data class Frame(val command: Byte, val payload: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is Frame && command == other.command && payload.contentEquals(other.payload)

        override fun hashCode(): Int = 31 * command.toInt() + payload.contentHashCode()
    }

    fun build(command: Byte, payload: ByteArray): ByteArray {
        val frame = ByteArray(payload.size + FRAME_OVERHEAD)
        frame[0] = START
        frame[1] = command
        frame[2] = (payload.size + LENGTH_OVERHEAD).toByte()
        payload.copyInto(frame, destinationOffset = 3)
        frame[frame.size - 2] = checksum(frame, payload.size)
        frame[frame.size - 1] = END
        return frame
    }

    fun parse(buffer: ByteArray): Frame? {
        if (buffer.size < FRAME_OVERHEAD || buffer[0] != START || buffer.last() != END) return null
        val payloadSize = (buffer[2].toInt() and 0xFF) - LENGTH_OVERHEAD
        if (payloadSize < 0 || payloadSize + FRAME_OVERHEAD != buffer.size) return null
        if (buffer[buffer.size - 2] != checksum(buffer, payloadSize)) return null
        return Frame(buffer[1], buffer.copyOfRange(3, 3 + payloadSize))
    }

    fun syncTimeReply(nowMillis: Long, rawOffsetMillis: Int): ByteArray {
        val shifted = nowMillis + rawOffsetMillis
        val payload = ByteArray(8) { index ->
            ((shifted shr (index * 8)) and 0xFF).toByte()
        }
        return build(CMD_SYNC_TIME, payload)
    }

    fun queryTimeReply(
        now: Date = Date(),
        zone: TimeZone = TimeZone.getDefault(),
    ): ByteArray {
        val formatter = SimpleDateFormat("dd.MM.yyyy HH:mm:ss:zzz", Locale.getDefault()).apply {
            timeZone = zone
        }
        var payload = formatter.format(now).toByteArray(StandardCharsets.UTF_8)
        if (payload.size > MAX_STRING_PAYLOAD) payload = payload.copyOf(MAX_STRING_PAYLOAD)
        return build(CMD_QUERY_TIME, payload)
    }

    private fun checksum(frame: ByteArray, payloadSize: Int): Byte {
        var value = 0
        for (index in 0 until 3 + payloadSize) {
            value = value xor (frame[index].toInt() and 0xFF)
        }
        return value.toByte()
    }
}
