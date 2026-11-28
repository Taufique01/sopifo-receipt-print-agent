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
import com.sopifo.printagent.data.db.PrinterConfigDao
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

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

    /** 2.1.25: the printer answers (status bytes) while reading; the gentle close still delivers every byte. */
    @Test fun aPrinterThatTalksBackStillGetsEverything() = runBlocking {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        var received = ByteArray(0)
        val reader = thread {
            server.accept().use {
                it.getOutputStream().apply { write(byteArrayOf(0x12, 0x00)); flush() }
                received = it.getInputStream().readBytes()
            }
        }
        val connection = NetworkPrinterTransport().open(printer("tcp:127.0.0.1:${server.localPort}"))
        val bytes = ByteArray(200_000) { (it % 251).toByte() }
        connection.write(bytes)
        connection.close()
        reader.join(5_000)
        server.close()
        assertArrayEquals(bytes, received)
    }

    /** 2.1.25: prints back to back; each waits for the last connection's close (one connection at a time). */
    @Test fun twoPrintsInARowBothArrive() = runBlocking {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val received = mutableListOf<String>()
        val reader = thread { repeat(2) { server.accept().use { received += String(it.getInputStream().readBytes()) } } }
        val transport = NetworkPrinterTransport()
        val p = printer("tcp:127.0.0.1:${server.localPort}")
        for (job in listOf("one", "two")) {
            val c = transport.open(p)
            c.write(job.toByteArray())
            c.close()
        }
        reader.join(8_000)
        server.close()
        assertEquals(listOf("one", "two"), received)
    }

    /** 2.1.25: fast printing never keeps a network printer's connection open (a stale one lost prints silently). */
    @Test fun fastPrintsOpenAFreshConnectionEachTime() = runBlocking {
        val net = printer("tcp:192.168.1.50:9100")
        var opens = 0
        var closes = 0
        val written = mutableListOf<String>()
        val dao = object : PrinterConfigDao {
            override fun observeAll(): Flow<List<PrinterConfigEntity>> = flowOf(listOf(net))
            override suspend fun getAll() = listOf(net)
            override suspend fun get(role: PrinterRole) = net.takeIf { it.role == role }
            override suspend fun upsert(config: PrinterConfigEntity) = Unit
            override suspend fun delete(role: PrinterRole) = Unit
        }
        val transport = object : PrinterTransport {
            override suspend fun open(printer: PrinterConfigEntity): PrinterConnection {
                opens++
                return object : PrinterConnection {
                    override suspend fun write(data: ByteArray) { written += String(data) }
                    override fun close() { closes++ }
                }
            }
        }
        var now = 100_000L
        val manager = PrinterManager(
            dao,
            transport,
            PrintDataBuilder(),
            object : PrinterManager.Environment {
                override fun isBluetoothOn() = false
                override fun hasPermission() = false
            },
            clock = { now },
        )
        manager.warmUp(PrinterRole.LABEL)
        assertEquals(0, opens)
        manager.printFast(net, "a".toByteArray())
        manager.printFast(net, "b".toByteArray())
        assertEquals(2, opens)
        assertEquals(2, closes)
        assertEquals(listOf("a", "b"), written)
    }
}
