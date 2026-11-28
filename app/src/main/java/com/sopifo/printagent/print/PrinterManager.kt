package com.sopifo.printagent.print

import android.os.SystemClock
import com.sopifo.printagent.core.AppLog
import com.sopifo.printagent.data.db.PrinterConfigDao
import com.sopifo.printagent.data.db.PrinterConfigEntity
import com.sopifo.printagent.data.db.PrinterProtocol
import com.sopifo.printagent.data.db.PrinterRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

enum class PrinterState(val wire: String) {
    NOT_CONFIGURED("not_configured"),
    CONNECTED("connected"),
    DISCONNECTED("disconnected"),
    BLUETOOTH_OFF("bluetooth_off"),
    NO_PERMISSION("no_permission"),
}

/**
 * Owns all printer I/O. One mutex per physical printer (Bluetooth address, not role) serialises
 * jobs, probes and test prints so they never interleave bytes on the same link. One printer may
 * serve both roles (an ESC/POS roll printer printing receipts and labels); most printers accept
 * a single RFCOMM connection, so a receipt and a label must queue rather than connect at once. Status is "last known reachability": updated by every
 * job, by probes (service start, Bluetooth on, heartbeat) and by ACL link events.
 *
 * Heartbeat probes back off while a printer is unreachable (phone carried away from it), since
 * each failed probe holds the radio and CPU for up to the connect timeout. Jobs never back off.
 */
class PrinterManager(
    private val printerDao: PrinterConfigDao,
    private val transport: PrinterTransport,
    private val builder: PrintDataBuilder,
    private val environment: Environment,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    interface Environment {
        fun isBluetoothOn(): Boolean
        fun hasPermission(): Boolean
    }

    private val locks = ConcurrentHashMap<String, Mutex>()
    private fun lockFor(printer: PrinterConfigEntity): Mutex =
        locks.computeIfAbsent(printer.macAddress.uppercase()) { Mutex() }

    /**
     * Fast printing (app 2.0.1): a printer's link kept open between prints while the seller works
     * (POS, orders), so a print skips the 1–3 s Bluetooth connect. Closed after [WARM_IDLE_MS]
     * without a print. Every print path (jobs, bulk, tests) reuses it under the printer's lock.
     */
    private class WarmLink(val printer: PrinterConfigEntity, val connection: PrinterConnection) {
        @Volatile var lastUsed = 0L
    }
    private val warm = ConcurrentHashMap<String, WarmLink>()
    private val warmScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var idleWatch: Job? = null

    /** When each printer was last known reachable or not (probe, or a print): [probeStale] skips it until stale. */
    private val lastChecked = ConcurrentHashMap<String, Long>()
    private fun checked(printer: PrinterConfigEntity) {
        lastChecked[printer.macAddress.uppercase()] = clock()
    }

    /** When each printer's last connection closed (clock ms), for [settle]. */
    private val lastClosed = ConcurrentHashMap<String, Long>()

    /**
     * Waits until [RECONNECT_GAP_MS] after the printer's last connection closed. Small printers
     * can still be printing or feeding the last job; reconnecting a few seconds after a print
     * left the phone stuck connecting.
     */
    private suspend fun settle(printer: PrinterConfigEntity) {
        // A network printer: its transport waits for the last connection's close itself.
        if (NetworkPrinter.isNetwork(printer.macAddress)) return
        val wait = (lastClosed[printer.macAddress.uppercase()] ?: return) + RECONNECT_GAP_MS - clock()
        if (wait > 0) delay(wait)
    }

    private fun closed(printer: PrinterConfigEntity) {
        lastClosed[printer.macAddress.uppercase()] = clock()
    }
    private val _status = MutableStateFlow(PrinterRole.entries.associateWith { PrinterState.NOT_CONFIGURED })
    val status: StateFlow<Map<PrinterRole, PrinterState>> = _status.asStateFlow()

    private class ProbeBackoff(val failures: Int, val nextProbeAt: Long)
    private val probeBackoff = ConcurrentHashMap<PrinterRole, ProbeBackoff>()

    suspend fun config(role: PrinterRole): PrinterConfigEntity? = printerDao.get(role)

    /**
     * Opens the printer (with retries), calls [beforeWrite] once connected, then sends [data].
     * [beforeWrite] is where the job is claimed in the idempotency ledger: nothing is claimed
     * unless a link is actually up, so connection failures remain safely retryable.
     */
    suspend fun print(
        printer: PrinterConfigEntity,
        data: ByteArray,
        attempts: Int = 3,
        shouldContinue: () -> Boolean = { true },
        beforeWrite: suspend () -> Unit = {},
    ) = session(printer, attempts, shouldContinue) { connection ->
        beforeWrite()
        connection.write(data)
    }

    /**
     * Holds the printer's lock and one open connection while [block] writes any number of jobs
     * (bulk print): the Bluetooth connect, the slowest step, happens once instead of per job.
     * Opening retries like [print]; a failed write is never retried (bytes may have printed).
     */
    suspend fun <T> session(
        printer: PrinterConfigEntity,
        attempts: Int = 3,
        shouldContinue: () -> Boolean = { true },
        block: suspend (PrinterConnection) -> T,
    ): T = lockFor(printer).withLock {
        warmFor(printer)?.let { link ->
            try {
                setStatus(printer, PrinterState.CONNECTED)
                val connection = ReconnectingLink(printer, link.connection)
                return@withLock block(connection).also { warmFor(printer)?.lastUsed = clock(); checked(printer) }
            } catch (e: PrintException) {
                dropWarm(printer)
                setStatus(printer, PrinterState.DISCONNECTED)
                throw e
            }
        }
        settle(printer)
        val connection = open(printer, attempts, shouldContinue)
        try {
            setStatus(printer, PrinterState.CONNECTED)
            block(connection).also { checked(printer) }
        } catch (e: PrintException) {
            setStatus(printer, PrinterState.DISCONNECTED)
            throw e
        } finally {
            connection.close()
            closed(printer)
        }
    }

    /**
     * The kept-open link as [session] hands it out. A link that died while the app was in the
     * background (printer slept, Android dropped the socket) fails its first write before any
     * byte went out; this reconnects once and sends that write again, as [printFast] does.
     * Print → Sopifo from Chrome / other apps and pushed jobs used to fail there with
     * "I/O error" / "not connected". The caller holds the printer's lock.
     */
    private inner class ReconnectingLink(
        private val printer: PrinterConfigEntity,
        private var current: PrinterConnection,
    ) : PrinterConnection {
        private var reconnected = false

        override suspend fun write(data: ByteArray) {
            try {
                current.write(data)
            } catch (e: PrintException) {
                if (e.failure != PrintFailure.CONNECT_FAILED || reconnected) throw e
                reconnected = true
                AppLog.w(TAG, "Kept-open link was dead; reconnecting", e, "role" to printer.role)
                dropWarm(printer)
                current = ensureWarm(printer).connection
                current.write(data)
            }
        }

        override fun close() = current.close()

        override fun holdOpen(hold: Boolean) = current.holdOpen(hold)
    }

    private suspend fun open(
        printer: PrinterConfigEntity,
        attempts: Int,
        shouldContinue: () -> Boolean,
    ): PrinterConnection {
        var lastError: PrintException? = null
        for (attempt in 1..attempts) {
            if (!shouldContinue()) break
            try {
                return transport.open(printer)
            } catch (e: CancellationException) {
                throw e
            } catch (e: PrintException) {
                lastError = e
                setStatus(printer, stateFor(e))
                AppLog.w(TAG, "Open failed", e, "role" to printer.role, "attempt" to attempt, "failure" to e.failure)
                if (!e.failure.retryable) throw e
                if (attempt < attempts) delay(backoffMs(attempt))
            } catch (e: Exception) {
                lastError = PrintException(PrintFailure.CONNECT_FAILED, e.message ?: "open failed", e)
                if (attempt < attempts) delay(backoffMs(attempt))
            }
        }
        throw lastError ?: PrintException(PrintFailure.CONNECT_FAILED, "Printing aborted")
    }

    /** Opens and immediately closes the link to learn whether the printer is reachable. */
    suspend fun probe(role: PrinterRole): PrinterState {
        val printer = printerDao.get(role)
        if (printer == null) {
            setStatus(role, PrinterState.NOT_CONFIGURED)
            return PrinterState.NOT_CONFIGURED
        }
        // A kept-open link: the printer is evidently reachable.
        if (warmFor(printer) != null) {
            setStatus(printer, PrinterState.CONNECTED)
            return PrinterState.CONNECTED
        }
        val lock = lockFor(printer)
        // A job is using the printer right now, so it is evidently reachable; don't queue behind it.
        if (!lock.tryLock()) return _status.value.getValue(role)
        return try {
            val state = try {
                settle(printer)
                transport.open(printer).close()
                closed(printer)
                PrinterState.CONNECTED
            } catch (e: PrintException) {
                stateFor(e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PrinterState.DISCONNECTED
            }
            setStatus(printer, state)
            checked(printer)
            // Back off every role on this printer, or a shared printer is probed once per role.
            val roles = rolesSharing(printer)
            if (state == PrinterState.DISCONNECTED) roles.forEach(::recordProbeFailure) else roles.forEach { probeBackoff.remove(it) }
            state
        } finally {
            lock.unlock()
        }
    }

    /** [respectBackoff] is for the periodic heartbeat; user- and event-driven probes always run. */
    suspend fun probeAll(respectBackoff: Boolean = false) {
        val probed = HashSet<String>()
        for (role in PrinterRole.entries) {
            try {
                if (respectBackoff && !probeDue(role)) {
                    AppLog.d(TAG, "Probe skipped (backoff)", "role" to role)
                    continue
                }
                // A printer shared by both roles is probed once; probe() updates both roles.
                val mac = printerDao.get(role)?.macAddress?.uppercase()
                if (mac != null && !probed.add(mac)) continue
                probe(role)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "Probe failed", e, "role" to role)
            }
        }
    }

    /**
     * The heartbeat's check (every 5 min): connects only to printers not checked (probed or
     * printed to) for [maxAgeMs], so an idle phone doesn't wake Bluetooth and the printer every
     * 5 minutes. App open, Bluetooth on and link events still probe at once ([probeAll]).
     */
    suspend fun probeStale(maxAgeMs: Long) {
        val seen = HashSet<String>()
        for (role in PrinterRole.entries) {
            try {
                val printer = printerDao.get(role) ?: continue
                val mac = printer.macAddress.uppercase()
                if (!seen.add(mac)) continue
                val last = lastChecked[mac]
                if (last != null && clock() - last < maxAgeMs) continue
                if (!probeDue(role)) continue
                probe(role)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "Probe failed", e, "role" to role)
            }
        }
    }

    /** Next heartbeat probes every printer again (Bluetooth turned on, app opened). */
    fun resetProbeBackoff() {
        probeBackoff.clear()
    }

    private fun probeDue(role: PrinterRole): Boolean {
        val backoff = probeBackoff[role] ?: return true
        // Slack, because heartbeats drift a little late or early relative to the backoff deadline.
        return clock() + PROBE_SLACK_MS >= backoff.nextProbeAt
    }

    private fun recordProbeFailure(role: PrinterRole) {
        val failures = (probeBackoff[role]?.failures ?: 0) + 1
        val delayMs = if (failures == 1) PROBE_BACKOFF_FIRST_MS else PROBE_BACKOFF_MAX_MS
        probeBackoff[role] = ProbeBackoff(failures, clock() + delayMs)
    }

    /** Recomputes status without touching the radio (used for Bluetooth on/off and permission changes). */
    suspend fun refreshPassive() {
        val configured = printerDao.getAll().associateBy { it.role }
        for (role in PrinterRole.entries) {
            val printer = configured[role]
            // A network printer (2.1.24) doesn't need Bluetooth or its permission.
            val bluetooth = printer != null && !NetworkPrinter.isNetwork(printer.macAddress)
            val state = when {
                printer == null -> PrinterState.NOT_CONFIGURED
                bluetooth && !environment.hasPermission() -> PrinterState.NO_PERMISSION
                bluetooth && !environment.isBluetoothOn() -> PrinterState.BLUETOOTH_OFF
                else -> _status.value.getValue(role).let {
                    if (it == PrinterState.NOT_CONFIGURED || it == PrinterState.BLUETOOTH_OFF || it == PrinterState.NO_PERMISSION) PrinterState.DISCONNECTED else it
                }
            }
            setStatus(role, state)
        }
    }

    /** Link-level event from the system (ACL connected/disconnected) for a configured printer. */
    suspend fun onLinkEvent(macAddress: String, connected: Boolean) {
        val printer = printerDao.getAll().firstOrNull { it.macAddress.equals(macAddress, ignoreCase = true) } ?: return
        if (!connected && warm.containsKey(printer.macAddress.uppercase()) && !lockFor(printer).isLocked) {
            // The kept-open link went down (printer off / out of range).
            dropWarm(printer)
        }
        if (!connected) {
            // Closing our own connection after a print or probe drops the link a few seconds
            // later; that's not the printer going away. A drop mid-job fails the write instead.
            if (lockFor(printer).isLocked) return
            val closedAt = lastClosed[printer.macAddress.uppercase()]
            if (closedAt != null && clock() - closedAt < OWN_CLOSE_GRACE_MS) return
        }
        setStatus(printer, if (connected) PrinterState.CONNECTED else PrinterState.DISCONNECTED)
    }

    /** Opens [role]'s printer now and keeps it open, so the next print starts at once. */
    suspend fun warmUp(role: PrinterRole) {
        val printer = printerDao.get(role) ?: return
        // A network printer is never kept open (2.1.25): see printFast.
        if (NetworkPrinter.isNetwork(printer.macAddress)) return
        if (!environment.isBluetoothOn() || !environment.hasPermission()) return
        val lock = lockFor(printer)
        // Busy printing: it's connected anyway.
        if (!lock.tryLock()) return
        try {
            ensureWarm(printer)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.w(TAG, "Warm-up failed", e, "role" to role)
        } finally {
            lock.unlock()
        }
    }

    /**
     * Prints [data] over the kept-open link, opening it when needed. When the link had gone stale
     * and nothing reached the printer, it reconnects once and sends again (never after bytes went out).
     *
     * A network printer gets a fresh connection per print instead (2.1.25): a printer drops an
     * idle TCP connection, and the next write still "succeeds" into the phone's buffer with no
     * error, so the print was lost silently. Connecting over Wi-Fi takes milliseconds anyway.
     */
    suspend fun printFast(printer: PrinterConfigEntity, data: ByteArray) {
        if (NetworkPrinter.isNetwork(printer.macAddress)) {
            print(printer, data)
            return
        }
        printFastBluetooth(printer, data)
    }

    private suspend fun printFastBluetooth(printer: PrinterConfigEntity, data: ByteArray) = lockFor(printer).withLock {
        val first = ensureWarm(printer)
        try {
            first.connection.write(data)
            first.lastUsed = clock()
        } catch (e: PrintException) {
            dropWarm(printer)
            if (e.failure != PrintFailure.CONNECT_FAILED) {
                setStatus(printer, PrinterState.DISCONNECTED)
                throw e
            }
            val again = ensureWarm(printer)
            try {
                again.connection.write(data)
                again.lastUsed = clock()
            } catch (e2: PrintException) {
                dropWarm(printer)
                setStatus(printer, PrinterState.DISCONNECTED)
                throw e2
            }
        }
        setStatus(printer, PrinterState.CONNECTED)
        checked(printer)
    }

    /** Closes every kept-open link (app going to the background for long, Bluetooth off). */
    fun coolDown() {
        warm.values.toList().forEach { dropWarm(it.printer) }
    }

    private fun warmFor(printer: PrinterConfigEntity): WarmLink? {
        val link = warm[printer.macAddress.uppercase()] ?: return null
        // Settings changed (language, speed): the next print opens a fresh link with them.
        if (link.printer != printer) {
            dropWarm(link.printer)
            return null
        }
        return link
    }

    /** Caller holds the printer's lock. */
    private suspend fun ensureWarm(printer: PrinterConfigEntity): WarmLink {
        warmFor(printer)?.let { return it }
        settle(printer)
        val connection = open(printer, 2) { true }
        connection.holdOpen(true)
        val link = WarmLink(printer, connection).also { it.lastUsed = clock() }
        warm[printer.macAddress.uppercase()] = link
        setStatus(printer, PrinterState.CONNECTED)
        watchIdle()
        return link
    }

    private fun dropWarm(printer: PrinterConfigEntity) {
        val link = warm.remove(printer.macAddress.uppercase()) ?: return
        runCatching { link.connection.close() }
        closed(printer)
    }

    private fun watchIdle() {
        if (idleWatch?.isActive == true) return
        idleWatch = warmScope.launch {
            while (warm.isNotEmpty()) {
                delay(WARM_CHECK_MS)
                for (link in warm.values.toList()) {
                    if (clock() - link.lastUsed < WARM_IDLE_MS) continue
                    val lock = lockFor(link.printer)
                    if (!lock.tryLock()) continue
                    try {
                        dropWarm(link.printer)
                    } finally {
                        lock.unlock()
                    }
                }
            }
        }
    }

    suspend fun testPrint(role: PrinterRole) {
        val printer = printerDao.get(role) ?: throw PrintException(PrintFailure.NOT_CONFIGURED, "No ${role.name.lowercase()} printer configured")
        print(printer, withContext(Dispatchers.Default) { builder.testPage(printer) })
    }

    /** TSPL label printers: feed a few labels and measure the gap or black mark. */
    suspend fun calibrate(role: PrinterRole) {
        val printer = printerDao.get(role) ?: throw PrintException(PrintFailure.NOT_CONFIGURED, "No ${role.name.lowercase()} printer configured")
        if (printer.protocol != PrinterProtocol.TSPL) throw PrintException(PrintFailure.NOT_CONFIGURED, "Calibration is for TSPL label printers")
        print(printer, TsplEncoder.calibrate(printer.labelBlackMark))
    }

    /** Image decoding/thresholding is CPU-bound; keep it off the main thread whoever calls. */
    suspend fun buildFromPng(png: ByteArray, printer: PrinterConfigEntity, copies: Int): PrintData =
        withContext(Dispatchers.Default) { builder.fromPng(png, printer, copies) }

    /** Every role configured with this printer's Bluetooth address (both, for a shared printer). */
    private suspend fun rolesSharing(printer: PrinterConfigEntity): List<PrinterRole> =
        printerDao.getAll()
            .filter { it.macAddress.equals(printer.macAddress, ignoreCase = true) }
            .map { it.role }
            .ifEmpty { listOf(printer.role) }

    private suspend fun setStatus(printer: PrinterConfigEntity, state: PrinterState) {
        rolesSharing(printer).forEach { setStatus(it, state) }
    }

    private fun setStatus(role: PrinterRole, state: PrinterState) {
        // Reachable again (job printed, link event, probe): back to probing every heartbeat.
        if (state == PrinterState.CONNECTED) probeBackoff.remove(role)
        _status.update { it + (role to state) }
    }

    private fun stateFor(e: PrintException): PrinterState = when (e.failure) {
        PrintFailure.NOT_CONFIGURED -> PrinterState.NOT_CONFIGURED
        PrintFailure.BLUETOOTH_OFF, PrintFailure.BLUETOOTH_UNAVAILABLE -> PrinterState.BLUETOOTH_OFF
        PrintFailure.NO_PERMISSION -> PrinterState.NO_PERMISSION
        else -> PrinterState.DISCONNECTED
    }

    private fun backoffMs(attempt: Int) = 1_500L * attempt

    private companion object {
        const val TAG = "PrinterManager"
        /** After an unreachable probe: skip one heartbeat, then probe every third (~15 min). */
        const val PROBE_BACKOFF_FIRST_MS = 10 * 60_000L
        const val PROBE_BACKOFF_MAX_MS = 15 * 60_000L
        const val PROBE_SLACK_MS = 60_000L
        const val RECONNECT_GAP_MS = 2_000L
        /** How long after our own close a link-down event is taken as that close, not the printer leaving. */
        const val OWN_CLOSE_GRACE_MS = 10_000L
        /** A kept-open link closes after this long without a print. */
        const val WARM_IDLE_MS = 3 * 60_000L
        const val WARM_CHECK_MS = 15_000L
    }
}
