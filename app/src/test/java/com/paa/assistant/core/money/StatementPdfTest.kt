package com.paa.assistant.core.money

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic text only. */
class StatementPdfTest {
    private val stmt = listOf(
        "Example Bank Ltd", "Statement of Account from 01-11-2026 to 30-11-2026",
        "Tran Date Chq No Particulars Debit Credit Balance", "OPENING BALANCE 10,000.00",
        "02-11-2026 UPI/P2M/123456789012/SHOP 250.00 9,750.00",
        "05-11-2026 UPI/P2A/223456789012/FRIEND 1,000.00 10,750.00",
        "09-11-2026 ATM-WDL/CASH 500.00 10,250.00",
    )

    @Test
    fun recognisesAStatementButNotOtherPdfs() {
        assertTrue(StatementPdf.looksLikeStatement(stmt))
        assertFalse(StatementPdf.looksLikeStatement(listOf("Hackathon rules", "Round 1 on 02-11-2026", "Prize 10,000.00")))
        assertEquals("AXIS", StatementPdf.bankOf(stmt))
        assertEquals("HDFC", StatementPdf.bankOf(listOf("HDFC BANK LIMITED") + stmt))
    }

    @Test
    fun statementRowsParse() {
        assertEquals(3, StatementImporter.parse(stmt).size)
    }
}
