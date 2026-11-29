package com.paa.assistant.core.money

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** P2-T6: synthetic statement text only (no real statements in the repo). */
class StatementImporterTest {
    private val ist = ZoneId.of("Asia/Kolkata")
    private fun day(s: String) = LocalDate.parse(s).atStartOfDay(ist).toInstant().toEpochMilli()

    private val stmt = listOf(
        "Statement of Account  Period 01-11-2026 to 30-11-2026",
        "Tran Date Chq No Particulars Debit Credit Balance Init. Br",
        "OPENING BALANCE 10,000.00",
        "02-11-2026 UPI/P2M/612345678901/TESTSHOP FOODS/Payment 245.00 9,755.00 4321",
        "03-11-2026 03-11-2026 NEFT/AXN0000123456/SAMPLE EMPLOYER LTD 50,000.00 59,755.00 4321",
        "05-11-2026 UPI/P2A/612345678999/TEST PERSON",
        "  /dinner split 500.00 59,255.00 4321",
        "07/11/2026 ATM-NWD/CASH WDL/SOMEPLACE 2,000.00 57,255.00 4321",
        "TRANSACTION TOTAL 2,745.00 50,000.00",
        "CLOSING BALANCE 57,255.00"
    )

    @Test fun parsesRowsAndDirectionsFromBalance() {
        val rows = StatementImporter.parse(stmt, zone = ist)
        assertEquals(4, rows.size)
        val (food, salary, split, atm) = rows
        assertEquals("DEBIT", split.direction); assertEquals(50_000L, split.amountPaise); assertEquals("TEST PERSON", split.counterparty)
        assertEquals(24_500L, food.amountPaise); assertEquals("DEBIT", food.direction); assertEquals("UPI", food.channel)
        assertEquals("612345678901", food.refId); assertEquals("TESTSHOP FOODS", food.counterparty)
        assertEquals(day("2026-11-02"), food.at); assertEquals("STATEMENT", food.source); assertEquals(975_500L, food.balancePaise)
        assertEquals("CREDIT", salary.direction); assertEquals(5_000_000L, salary.amountPaise); assertEquals("NEFT", salary.channel)
        assertEquals("DEBIT", atm.direction); assertEquals("ATM", atm.channel)
    }

    @Test fun wrappedParticularsJoinTheRow() {
        val rows = StatementImporter.parse(listOf(
            "OPENING BALANCE 1,000.00",
            "05-11-2026 UPI/P2A/612345678999/TEST PERSON 500.00 500.00",
            "/dinner split",
            "06-Nov-2026 IMPS/P2A/698765432100/OTHER PERSON 200.00 700.00"
        ), zone = ist)
        assertEquals(listOf("DEBIT", "CREDIT"), rows.map { it.direction })
        assertEquals("TEST PERSON", rows[0].counterparty)
        assertEquals(day("2026-11-06"), rows[1].at)
    }

    @Test fun drCrMarkersWinAndUnknownDirectionIsSkipped() {
        val rows = StatementImporter.parse(listOf(
            "01-11-2026 POS/TEST STORE 300.00 Dr 700.00",
            "02-11-2026 SOMETHING ODD 50.00 9,999.00"   // balance doesn't follow from 700 ± 50 → skipped
        ), zone = ist)
        assertEquals(1, rows.size); assertEquals("DEBIT", rows[0].direction); assertEquals("CARD", rows[0].channel)
    }

    @Test fun idsAreStableAcrossReimports() {
        assertEquals(StatementImporter.parse(stmt, zone = ist).map { it.id }, StatementImporter.parse(stmt, zone = ist).map { it.id })
    }

    @Test fun dedupeAgainstSmsRows() {
        val rows = StatementImporter.parse(stmt, zone = ist)
        val sms = listOf(
            // same UPI payment from SMS (ref ends the same, time later that day)
            Txn("s1", day("2026-11-02") + 13 * 3_600_000L, 24_500, "DEBIT", "UPI", "x", "612345678901", null, "AXIS", "SMS"),
            // ATM withdrawal SMS without a ref, the evening before the statement date
            Txn("s2", day("2026-11-07") - 2 * 3_600_000L, 200_000, "DEBIT", "ATM", null, null, null, "AXIS", "SMS"),
            // same amount but credit → not a match
            Txn("s3", day("2026-11-03"), 24_500, "CREDIT", "UPI", null, null, null, "AXIS", "NOTIF")
        )
        val fresh = StatementImporter.newRows(rows, sms)
        assertEquals(listOf(5_000_000L, 50_000L), fresh.map { it.amountPaise })   // salary + the split had no SMS
        // already imported statement rows are not added twice
        assertTrue(StatementImporter.newRows(rows, rows).isEmpty())
    }

    @Test fun twoSamePaymentsOnOneDayBothCount() {
        val rows = StatementImporter.parse(listOf(
            "OPENING BALANCE 1,000.00",
            "02-11-2026 POS/TEST CAFE 100.00 900.00",
            "02-11-2026 POS/TEST CAFE 100.00 800.00"
        ), zone = ist)
        assertEquals(2, rows.size)
        val oneSms = listOf(Txn("s", day("2026-11-02"), 10_000, "DEBIT", "CARD", null, null, null, "AXIS", "SMS"))
        assertEquals(1, StatementImporter.newRows(rows, oneSms).size)
        assertNull(rows[0].refId)
    }
}
