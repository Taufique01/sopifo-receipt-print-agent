package com.sopifo.printagent.runs

import com.sopifo.printagent.data.db.PrintRunEntity
import com.sopifo.printagent.data.db.PrinterRole
import com.sopifo.printagent.data.db.RunState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2.1.26: usage records for prints from Share / other apps / Quick print. */
class PrintRecordsTest {
    private fun run(state: RunState, total: Int, printed: Int, failed: Int, message: String? = null) = PrintRunEntity(
        id = "run-1",
        title = "Pathao label for Rahim 01711000000.pdf",
        source = "quick",
        printerRole = PrinterRole.LABEL,
        state = state,
        total = total,
        printed = printed,
        failed = failed,
        message = message,
        createdAt = 1_764_400_000_000L,
        updatedAt = 1_764_400_010_000L,
    )

    private val share = PrintRecords.Origin(PrintRecords.SOURCE_SHARE, "com.android.chrome", "pdf", PrinterRole.LABEL, "S3X2")

    @Test fun howARunEndedBecomesTheResult() {
        assertEquals("printed", PrintRecords.result(run(RunState.DONE, 3, 3, 0)))
        assertEquals("partly", PrintRecords.result(run(RunState.DONE, 3, 2, 1)))
        assertEquals("failed", PrintRecords.result(run(RunState.STOPPED, 3, 0, 3, "Printer not reachable")))
        assertEquals("stopped", PrintRecords.result(run(RunState.STOPPED, 3, 0, 0)))
        assertEquals("unknown", PrintRecords.result(run(RunState.RUNNING, 3, 1, 0)))
    }

    @Test fun theRecordKeepsFactsNotTheFile() {
        val r = PrintRecords.record("rec-1", run(RunState.DONE, 2, 2, 0), share, network = true, printerModel = "XP-420B")
        assertEquals("share", r.source)
        assertEquals("com.android.chrome", r.sourceApp)
        assertEquals(2, r.pages)
        assertEquals("printed", r.result)
        assertEquals("label", r.role)
        assertEquals("network", r.printerType)
        assertEquals("S3X2", r.labelSize)
        assertNull(r.reason)
    }

    @Test fun theUploadIsSnakeCaseAndHasNoFileName() {
        val r = PrintRecords.record("rec-1", run(RunState.DONE, 1, 1, 0), share, network = false, printerModel = "XP-365B")
        val text = PrintRecords.body("install-1", listOf(r), appVersion = "2.1.26", appBuild = 46)
        assertFalse("the file name must never be sent", text.contains("Rahim") || text.contains("0171"))
        val body = Json.parseToJsonElement(text).jsonObject
        assertEquals("install-1", body["install_id"]!!.jsonPrimitive.content)
        assertEquals("2.1.26", body["app_version"]!!.jsonPrimitive.content)
        val item = body["records"]!!.jsonArray.single().jsonObject
        assertEquals("rec-1", item["id"]!!.jsonPrimitive.content)
        assertEquals("2025-11-29T07:06:40Z", item["at"]!!.jsonPrimitive.content)
        assertEquals("bluetooth", item["printer_type"]!!.jsonPrimitive.content)
        assertEquals("com.android.chrome", item["source_app"]!!.jsonPrimitive.content)
        assertTrue(item.containsKey("file_type") && item.containsKey("label_size"))
        assertFalse("no reason → no field", item.containsKey("reason"))
    }

    @Test fun longValuesAreCut() {
        val origin = share.copy(sourceApp = "x".repeat(300))
        val r = PrintRecords.record("rec-1", run(RunState.STOPPED, 1, 0, 1, "e".repeat(500)), origin, network = false, printerModel = "p".repeat(100))
        assertEquals(120, r.sourceApp!!.length)
        assertEquals(160, r.reason!!.length)
        assertEquals(60, r.printerModel!!.length)
    }
}
