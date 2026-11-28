package app.qitou.bridge

import android.content.Context
import java.io.File
import java.net.InetAddress

/**
 * Best-effort diagnostics for fixed PXC ports.
 *
 * Android does not expose a portable socket-to-process API to ordinary apps. /proc/net/tcp
 * still provides the important facts when the ROM allows reading it: whether the conflicting
 * entry is LISTEN or TIME_WAIT, its UID, and its inode. Package lookup turns the UID into one or
 * more installed packages when PackageManager permits it.
 */
internal object PxcPortDiagnostics {
    internal data class SocketRow(
        val table: String,
        val localAddress: String,
        val localPort: Int,
        val remoteAddress: String,
        val remotePort: Int,
        val stateCode: String,
        val state: String,
        val uid: Int,
        val inode: Long?,
    )

    fun describe(context: Context, port: Int): List<String> {
        val output = ArrayList<String>()
        for ((path, table) in TABLES) {
            try {
                val rows = File(path).useLines { lines ->
                    parse(lines, table, port)
                }
                if (rows.isEmpty()) {
                    output += "[PXC] owner probe $table :$port: no matching socket"
                    continue
                }
                rows.forEach { row ->
                    output += buildString {
                        append("[PXC] owner probe ${row.table} local=")
                        append(row.localAddress)
                        append(':')
                        append(row.localPort)
                        append(" remote=")
                        append(row.remoteAddress)
                        append(':')
                        append(row.remotePort)
                        append(" state=")
                        append(row.state)
                        append('(')
                        append(row.stateCode)
                        append(") uid=")
                        append(row.uid)
                        append(" package=")
                        append(packagesForUid(context, row.uid))
                        append(" inode=")
                        append(row.inode ?: "?")
                    }
                }
            } catch (error: Exception) {
                output += "[PXC] owner probe $table :$port unavailable: " +
                    "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
            }
        }
        return output
    }

    internal fun parse(
        lines: Sequence<String>,
        table: String,
        targetPort: Int,
    ): List<SocketRow> = lines.mapNotNull { line ->
        parseLine(line, table, targetPort)
    }.toList()

    private fun parseLine(line: String, table: String, targetPort: Int): SocketRow? {
        val fields = line.trim().split(WHITESPACE)
        if (fields.size < 10 || fields[0] == "sl") return null

        val local = fields[1].split(':', limit = 2)
        val remote = fields[2].split(':', limit = 2)
        if (local.size != 2 || remote.size != 2) return null
        val localPort = local[1].toIntOrNull(16) ?: return null
        if (localPort != targetPort) return null
        val remotePort = remote[1].toIntOrNull(16) ?: return null
        val stateCode = fields[3].uppercase()

        return SocketRow(
            table = table,
            localAddress = decodeAddress(local[0], table),
            localPort = localPort,
            remoteAddress = decodeAddress(remote[0], table),
            remotePort = remotePort,
            stateCode = stateCode,
            state = stateName(stateCode),
            uid = fields[7].toIntOrNull() ?: -1,
            inode = fields[9].toLongOrNull()?.takeIf { it > 0 },
        )
    }

    private fun decodeAddress(hex: String, table: String): String {
        return runCatching {
            if (table == "tcp" && hex.length == 8) {
                val value = hex.toLong(16)
                InetAddress.getByAddress(
                    byteArrayOf(
                        (value and 0xffL).toByte(),
                        ((value ushr 8) and 0xffL).toByte(),
                        ((value ushr 16) and 0xffL).toByte(),
                        ((value ushr 24) and 0xffL).toByte(),
                    ),
                ).hostAddress ?: hex
            } else if (table == "tcp6" && hex.length == 32) {
                val words = hex.chunked(8).flatMap { word ->
                    val reversed = word.chunked(2).reversed()
                    listOf(
                        reversed[0] + reversed[1],
                        reversed[2] + reversed[3],
                    )
                }
                words.joinToString(":")
            } else {
                hex
            }
        }.getOrDefault(hex)
    }

    private fun stateName(code: String): String = when (code) {
        "01" -> "ESTABLISHED"
        "02" -> "SYN_SENT"
        "03" -> "SYN_RECV"
        "04" -> "FIN_WAIT1"
        "05" -> "FIN_WAIT2"
        "06" -> "TIME_WAIT"
        "07" -> "CLOSE"
        "08" -> "CLOSE_WAIT"
        "09" -> "LAST_ACK"
        "0A" -> "LISTEN"
        "0B" -> "CLOSING"
        else -> "UNKNOWN"
    }

    private fun packagesForUid(context: Context, uid: Int): String {
        if (uid < 0) return "unknown"
        return runCatching {
            val packageManager = context.packageManager
            packageManager.getPackagesForUid(uid)?.joinToString(",")
                ?: packageManager.getNameForUid(uid)
                ?: "unknown"
        }.getOrDefault("unknown")
    }

    private val WHITESPACE = Regex("\\s+")
    private val TABLES = listOf(
        "/proc/net/tcp" to "tcp",
        "/proc/net/tcp6" to "tcp6",
    )
}
