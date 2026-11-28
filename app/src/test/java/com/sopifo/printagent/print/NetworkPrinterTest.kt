package com.sopifo.printagent.print

import com.sopifo.printagent.bt.PrinterTags
import com.sopifo.printagent.data.db.PrinterConfigEntity
import com.sopifo.printagent.data.db.PrinterProtocol
import com.sopifo.printagent.data.db.PrinterRole
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/** 2.1.24: a Wi-Fi / LAN printer by its IP (raw TCP, port 9100 unless typed). */
class NetworkPrinterTest {
    @Test fun readsTheTypedAddress() {
        assertEquals("tcp:192.168.1.50:9100", NetworkPrinter.address("192.168.1.50"))
        assertEquals("tcp:192.168.1.50:9100", NetworkPrinter.address(" 192.168.1.50 "))
        assertEquals("tcp:10.0.0.7:6101", NetworkPrinter.address("10.0.0.7:6101"))
        assertNull(NetworkPrinter.address(""))
        assertNull(NetworkPrinter.address("192.168.1"))
        assertNull(NetworkPrinter.address("192.168.1.300"))
        assertNull(NetworkPrinter.address("192.168.1.50:0"))
        assertNull(NetworkPrinter.address("192.168.1.50:70000"))
        assertNull(NetworkPrinter.address("printer.local"))
    }

    @Test fun tellsNetworkFromBluetooth() {
        assertTrue(NetworkPrinter.isNetwork("tcp:192.168.1.50:9100"))
        assertFalse(NetworkPrinter.isNetwork("DC:0D:30:12:34:56"))
        assertEquals("192.168.1.50" to 9100, NetworkPrinter.hostPort("tcp:192.168.1.50:9100"))
        // Shown in the setup list: the IP, not the end of it.
        assertEquals("192.168.1.50", PrinterTags.addressTail("tcp:192.168.1.50:9100"))
        assertEquals("…34:56", PrinterTags.addressTail("DC:0D:30:12:34:56"))
    }

    private fun printer(address: String) = PrinterConfigEntity(
        role = PrinterRole.LABEL,
        name = "Network printer",
        macAddress = address,
        protocol = PrinterProtocol.TSPL,
        widthDots = 384,
    )

    @Test fun sendsTheBytesToThePrinter() = runBlocking {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        var received = ByteArray(0)
        val reader = thread { server.accept().use { received = it.getInputStream().readBytes() } }
        val connection = NetworkPrinterTransport().open(printer("tcp:127.0.0.1:${server.localPort}"))
        val bytes = "SIZE 50 mm,30 mm\r\nPRINT 1\r\n".toByteArray()
        connection.write(bytes)
        connection.close()
        reader.join(5_000)
        server.close()
        assertArrayEquals(bytes, received)
    }

    @Test fun anUnreachablePrinterIsAConnectFailure() = runBlocking {
        // A port nobody listens on: refused at once.
        val port = ServerSocket(0).use { it.localPort }
        try {
            NetworkPrinterTransport(connectTimeoutMs = 1_000).open(printer("tcp:127.0.0.1:$port"))
            fail("should not connect")
        } catch (e: PrintException) {
            assertEquals(PrintFailure.CONNECT_FAILED, e.failure)
            assertTrue(e.message!!.contains("127.0.0.1"))
        }
    }
}
