package com.jeffers.phonediary.data

import org.junit.Assert.assertEquals
import org.junit.Test

class CellularUsageReportTest {
    @Test
    fun `cellular reports have closed status vocabulary`() {
        val reports =
            listOf(
                CellularUsageReport("com.example.used", "used", bytes = 2048),
                CellularUsageReport("com.example.missing", "unavailable"),
                CellularUsageReport("com.example.denied", "permission_denied"),
            )

        assertEquals(setOf("used", "unavailable", "permission_denied"), reports.map { it.status }.toSet())
        assertEquals(2048L, reports.first().bytes)
    }

    @Test
    fun `cellular usage is explicitly package scoped`() {
        val report = CellularUsageReport("com.example.app", "used", bytes = 7)

        assertEquals("com.example.app", report.packageName)
        assertEquals("used", report.status)
        assertEquals(7L, report.bytes)
    }
}
