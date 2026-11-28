package com.sopifo.printagent.runs

import android.content.Context
import android.os.Build
import com.sopifo.printagent.AppContainer
import com.sopifo.printagent.BuildConfig
import com.sopifo.printagent.core.AppLog
import com.sopifo.printagent.data.db.PrintRecordEntity
import com.sopifo.printagent.data.db.PrintRunEntity
import com.sopifo.printagent.data.db.PrinterRole
import com.sopifo.printagent.data.db.RunState
import com.sopifo.printagent.print.NetworkPrinter
import com.sopifo.printagent.ui.shell.WebSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 2.1.26: how people print from the phone (Share, Print → Sopifo from other apps, Quick print),
 * for the website's admin usage page. Each print becomes one small record once it has finished;
 * [PrintRecordsWorker] uploads them every 12 hours. Facts only, never the file or its name.
 * Guests too: they send a random install ID of this feature's own, not the phone's ID.
 *
 * Website contract — POST {web}/api/app/print-records, JSON [Upload]:
 *  - `Authorization: Bearer <device token>` when the phone is connected to a shop; without it (or
 *    with a token the site no longer knows) the records count as a guest's. Never 401 for that.
 *  - 200 → the phone deletes what it sent. Records with an id the site already has are skipped.
 *  - Anything else → kept for the next try.
 */
object PrintRecords {
    const val SOURCE_SHARE = "share"
    const val SOURCE_SYSTEM_PRINT = "system_print"
    const val SOURCE_QUICK = "quick"

    /** Kept on the phone at most (oldest dropped). */
    const val KEEP = 2_000
    const val BATCH = 200
    /** Batches per upload; the rest go next time. */
    const val MAX_BATCHES = 10
    /** A run still going after this is recorded as it stands ("unknown" if nothing ended). */
    private const val AWAIT_MS = 30 * 60_000L

    private const val PREFS = "print_records"
    private const val KEY_INSTALL = "install_id"

    private val json = Json { encodeDefaults = true; explicitNulls = false }
    private val http by lazy { OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build() }

    /** What a print was, besides how it ended. */
    data class Origin(
        val source: String,
        val sourceApp: String?,
        val fileType: String,
        val role: PrinterRole,
        val labelSize: String?,
    )

    /** Records run [runId] once it has finished. Never throws, never delays printing. */
    fun track(c: AppContainer, runId: String, origin: Origin) {
        c.scope.launch(Dispatchers.IO) {
            try {
                val printer = c.printers.config(origin.role)
                val ended = c.runner.awaitFinish(runId, AWAIT_MS) ?: c.db.printRunDao().getRun(runId) ?: return@launch
                val dao = c.db.printRecordDao()
                dao.insert(
                    record(
                        id = UUID.randomUUID().toString(),
                        run = ended,
                        origin = origin,
                        network = printer?.let { NetworkPrinter.isNetwork(it.macAddress) } ?: false,
                        printerModel = printer?.name,
                    ),
                )
                dao.trim(KEEP)
            } catch (e: Exception) {
                AppLog.w(TAG, "Couldn't keep the print record", e)
            }
        }
    }

    /** Pure (for tests): the record for a finished (or still running) run. */
    fun record(id: String, run: PrintRunEntity, origin: Origin, network: Boolean, printerModel: String?) = PrintRecordEntity(
        id = id,
        at = run.createdAt,
        source = origin.source,
        sourceApp = origin.sourceApp?.take(120),
        fileType = origin.fileType,
        pages = run.total,
        printed = run.printed,
        failed = run.failed,
        result = result(run),
        reason = run.message?.take(160),
        role = if (origin.role == PrinterRole.LABEL) "label" else "receipt",
        printerType = if (network) "network" else "bluetooth",
        printerModel = printerModel?.take(60),
        labelSize = origin.labelSize?.take(20),
    )

    fun result(run: PrintRunEntity): String = when {
        run.state == RunState.RUNNING -> "unknown"
        run.printed >= run.total && run.failed == 0 -> "printed"
        run.printed > 0 -> "partly"
        run.state == RunState.STOPPED && run.message == null -> "stopped"
        else -> "failed"
    }

    /** Random, made once per install for this feature (not ANDROID_ID). */
    fun installId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getString(KEY_INSTALL, null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString(KEY_INSTALL, it).apply()
        }
    }

    @Serializable
    data class Upload(
        @SerialName("install_id") val installId: String,
        @SerialName("app_version") val appVersion: String,
        @SerialName("app_build") val appBuild: Int,
        val model: String,
        val android: Int,
        val records: List<Item>,
    )

    @Serializable
    data class Item(
        val id: String,
        /** ISO-8601 UTC. */
        val at: String,
        val source: String,
        @SerialName("source_app") val sourceApp: String? = null,
        @SerialName("file_type") val fileType: String,
        val pages: Int,
        val printed: Int,
        val failed: Int,
        val result: String,
        val reason: String? = null,
        val role: String,
        @SerialName("printer_type") val printerType: String,
        @SerialName("printer_model") val printerModel: String? = null,
        @SerialName("label_size") val labelSize: String? = null,
    )

    fun item(r: PrintRecordEntity) = Item(
        id = r.id,
        at = Instant.ofEpochMilli(r.at).toString(),
        source = r.source,
        sourceApp = r.sourceApp,
        fileType = r.fileType,
        pages = r.pages,
        printed = r.printed,
        failed = r.failed,
        result = r.result,
        reason = r.reason,
        role = r.role,
        printerType = r.printerType,
        printerModel = r.printerModel,
        labelSize = r.labelSize,
    )

    fun body(installId: String, records: List<PrintRecordEntity>, appVersion: String = BuildConfig.VERSION_NAME, appBuild: Int = BuildConfig.VERSION_CODE): String =
        json.encodeToString(
            Upload.serializer(),
            Upload(installId, appVersion, appBuild, "${Build.MANUFACTURER} ${Build.MODEL}".trim().take(80), Build.VERSION.SDK_INT, records.map(::item)),
        )

    /**
     * Sends what's waiting, [BATCH] at a time. True when everything waiting went (or nothing was
     * waiting); false when the website didn't take a batch (offline, not deployed yet…): kept.
     */
    suspend fun upload(context: Context, c: AppContainer): Boolean = withContext(Dispatchers.IO) {
        val dao = c.db.printRecordDao()
        val install = installId(context)
        val url = "${WebSession.base(c)}/api/app/print-records"
        repeat(MAX_BATCHES) {
            val batch = dao.oldest(BATCH)
            if (batch.isEmpty()) return@withContext true
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .apply { c.device.jwt()?.let { header("Authorization", "Bearer $it") } }
                .post(body(install, batch).toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            val ok = try {
                http.newCall(request).execute().use { it.isSuccessful.also { ok -> if (!ok) AppLog.w(TAG, "Upload refused", null, "code" to it.code) } }
            } catch (e: Exception) {
                AppLog.w(TAG, "Upload failed", e)
                false
            }
            if (!ok) return@withContext false
            dao.delete(batch.map { it.id })
            AppLog.i(TAG, "Print records sent", "count" to batch.size)
        }
        dao.count() == 0
    }

    private const val TAG = "PrintRecords"
}
