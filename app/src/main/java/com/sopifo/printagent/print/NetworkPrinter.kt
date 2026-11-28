package com.sopifo.printagent.print

import com.sopifo.printagent.core.AppLog
import com.sopifo.printagent.data.db.PrinterConfigEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 2.1.24: a Wi-Fi / LAN thermal printer, picked by typing its IP. Such printers take the same
 * ESC/POS (receipt) or TSPL (label) bytes as Bluetooth ones, raw on TCP port 9100. Its address is
 * kept where a Bluetooth printer's MAC is, as "tcp:192.168.1.50:9100", so everything keyed by the
 * address (locks, kept-open links, roles) works unchanged; RoutingPrinterTransport sends by it.
 */
object NetworkPrinter {
    const val PREFIX = "tcp:"
    const val DEFAULT_PORT = 9100

    private val IPV4 = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})(?::(\d{1,5}))?$""")

    /** "192.168.1.50" or "192.168.1.50:9100" as typed → "tcp:192.168.1.50:9100"; null if not an IP. */
    fun address(typed: String): String? {
        val m = IPV4.matchEntire(typed.trim()) ?: return null
        val parts = m.groupValues.subList(1, 5).map { it.toInt() }
        if (parts.any { it > 255 }) return null
        val port = m.groupValues[5].takeIf { it.isNotEmpty() }?.toInt() ?: DEFAULT_PORT
        if (port !in 1..65535) return null
        return "$PREFIX${parts.joinToString(".")}:$port"
    }

    fun isNetwork(address: String) = address.startsWith(PREFIX)

    /** "tcp:192.168.1.50:9100" → ("192.168.1.50", 9100). */
    fun hostPort(address: String): Pair<String, Int>? {
        if (!isNetwork(address)) return null
        val rest = address.removePrefix(PREFIX)
        val host = rest.substringBeforeLast(":")
        val port = rest.substringAfterLast(":").toIntOrNull() ?: DEFAULT_PORT
        return host to port
    }
}

/**
 * Raw TCP to a network printer: opened per print, then closed. Never kept open between prints
 * (2.1.25): printers drop an idle connection, and the next write "succeeds" into the phone's
 * buffer with no error, so that print was lost silently. A Wi-Fi connect takes milliseconds.
 */
class NetworkPrinterTransport(
    private val connectTimeoutMs: Int = 4_000,
    private val writeTimeoutMs: Int = 20_000,
    private val closeDrainMs: Long = CLOSE_DRAIN_MS,
) : PrinterTransport {
    /** A connection still closing (draining), per address: the next open waits for it. */
    private val closing = ConcurrentHashMap<String, CountDownLatch>()

    override suspend fun open(printer: PrinterConfigEntity): PrinterConnection {
        val (host, port) = NetworkPrinter.hostPort(printer.macAddress)
            ?: throw PrintException(PrintFailure.NOT_CONFIGURED, "Invalid network printer address")
        return withContext(Dispatchers.IO) {
            // Many printers take one connection at a time: let the last one finish first.
            closing[printer.macAddress]?.await(closeDrainMs + 1_000, TimeUnit.MILLISECONDS)
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.soTimeout = writeTimeoutMs
                socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            } catch (e: IOException) {
                runCatching { socket.close() }
                AppLog.w(TAG, "Network printer not reachable", e, "host" to host, "port" to port)
                throw PrintException(
                    PrintFailure.CONNECT_FAILED,
                    "Printer at $host:$port didn't answer. Is it on, and is this phone on the same Wi-Fi?",
                    e,
                )
            }
            NetworkConnection(socket, host, printer.macAddress)
        }
    }

    private inner class NetworkConnection(
        private val socket: Socket,
        private val host: String,
        private val address: String,
    ) : PrinterConnection {
        override suspend fun write(data: ByteArray): Unit = withContext(Dispatchers.IO) {
            try {
                val out = socket.getOutputStream()
                out.write(data)
                out.flush()
            } catch (e: IOException) {
                throw PrintException(PrintFailure.WRITE_FAILED, "Sending to the printer at $host failed", e)
            }
        }

        /**
         * Closes gently (2.1.25): "done sending" first, then reads whatever the printer sends back
         * until it hangs up (or [closeDrainMs]). Closing with unread replies resets the connection,
         * and some printers throw away the job they were still reading. Off the caller's thread.
         */
        override fun close() {
            val done = CountDownLatch(1)
            closing[address] = done
            HardTimeout.daemon("net-close") {
                try {
                    runCatching { socket.shutdownOutput() }
                    runCatching { drain() }
                    runCatching { socket.close() }
                } finally {
                    done.countDown()
                    closing.remove(address, done)
                }
            }
        }

        private fun drain() {
            val input = socket.getInputStream()
            val buffer = ByteArray(512)
            val deadline = System.currentTimeMillis() + closeDrainMs
            while (true) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) return
                socket.soTimeout = left.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val n = try {
                    input.read(buffer)
                } catch (e: SocketTimeoutException) {
                    return
                }
                if (n < 0) return // the printer hung up: it has read everything
            }
        }
    }

    private companion object {
        const val TAG = "NetworkPrinter"
        const val CLOSE_DRAIN_MS = 1_500L
    }
}
