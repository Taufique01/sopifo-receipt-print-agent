package com.sopifo.printagent.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 2.1.23 (TC-597): the shop already prints on 3 phones; the app asks which one to replace. */
class DeviceLimitTest {
    private val body = """
        {"error":"This shop already prints on 3 phones. Replace one?","code":"device_limit","devices":[
          {"id":"d1","name":"Samsung A12","platform":"android","last_seen_at":"2026-11-13T10:00:00.000Z"},
          {"id":"d2","name":"Shop PC","platform":"windows","last_seen_at":null},
          {"id":"d3","name":"Redmi Note 10","platform":"android","last_seen_at":"2026-11-22T09:00:00.000Z"}]}
    """.trimIndent()

    @Test fun readsTheShopsPhonesFromTheRefusal() {
        val list = DeviceLimit.parse(409, body)!!
        assertEquals(listOf("Samsung A12", "Shop PC", "Redmi Note 10"), list.map { it.name })
        assertEquals("windows", list[1].platform)
        assertNull(list[1].lastSeenAt)
        assertEquals(java.time.Instant.parse("2026-11-13T10:00:00Z").toEpochMilli(), list[0].lastSeenAt)
    }

    @Test fun anyOtherAnswerIsNotTheLimit() {
        assertNull(DeviceLimit.parse(200, body))
        assertNull(DeviceLimit.parse(409, """{"error":"Create your shop first"}"""))
        assertNull(DeviceLimit.parse(409, "not json"))
    }

    @Test fun preselectsThePhoneUnusedLongest() {
        val list = DeviceLimit.parse(409, body)!!
        // Never seen counts as the oldest.
        assertEquals("d2", DeviceLimit.preselect(list)?.id)
        assertEquals("d1", DeviceLimit.preselect(list.filter { it.id != "d2" })?.id)
        assertNull(DeviceLimit.preselect(emptyList()))
    }

    @Test fun lastUsedInWholeDays() {
        val now = java.time.Instant.parse("2026-11-22T12:00:00Z").toEpochMilli()
        val list = DeviceLimit.parse(409, body)!!
        assertEquals(9, DeviceLimit.daysAgo(list[0].lastSeenAt, now))
        assertEquals(0, DeviceLimit.daysAgo(list[2].lastSeenAt, now))
        assertNull(DeviceLimit.daysAgo(null, now))
    }
}
