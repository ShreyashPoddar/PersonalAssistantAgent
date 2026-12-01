package com.paa.assistant.core.money

import android.content.Context
import android.net.Uri
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.text.PDFTextStripper

/**
 * P2-T6: a shared PDF's text, read on the phone only (never sent anywhere). Bank e-statements are password-protected;
 * the owner types the password into PAA's own dialog, it's used once and not stored or logged.
 */
object StatementPdf {
    sealed class Read {
        data class Text(val lines: List<String>, val encrypted: Boolean) : Read()
        object NeedsPassword : Read()
        object WrongPassword : Read()
        data class Failed(val why: String) : Read()
    }

    fun read(ctx: Context, uri: Uri, password: String? = null): Read {
        PDFBoxResourceLoader.init(ctx.applicationContext)
        return try {
            val input = ctx.contentResolver.openInputStream(uri) ?: return Read.Failed("couldn't open the file")
            input.use { s ->
                PDDocument.load(s, password ?: "").use { doc ->
                    val text = PDFTextStripper().apply { sortByPosition = true }.getText(doc)
                    Read.Text(text.lines().map { it.trim() }.filter { it.isNotEmpty() }, doc.isEncrypted || password != null)
                }
            }
        } catch (e: InvalidPasswordException) {
            if (password == null) Read.NeedsPassword else Read.WrongPassword
        } catch (e: Exception) {
            Read.Failed(e.javaClass.simpleName)   // never the message: it can quote file content
        } catch (e: OutOfMemoryError) {
            Read.Failed("the PDF is too big")
        }
    }

    private val MARKERS = Regex("statement of account|account statement|opening balance|closing balance|transaction details|" +
        "withdrawal|deposit|chq|cheque|balance", RegexOption.IGNORE_CASE)
    private val DATED_ROW = Regex("^\\d{2}[-/](\\d{2}|[A-Za-z]{3})[-/]\\d{2,4}\\b.*\\d\\.\\d{2}")

    /** A bank statement: statement words plus at least 3 dated rows with money in them. */
    fun looksLikeStatement(lines: List<String>): Boolean =
        lines.take(80).count { MARKERS.containsMatchIn(it) } >= 2 && lines.count { DATED_ROW.containsMatchIn(it) } >= 3

    /** Which bank, from the statement's own words (default Axis, the owner's bank). */
    fun bankOf(lines: List<String>): String {
        val head = lines.take(40).joinToString(" ").lowercase()
        return listOf("hdfc", "icici", "sbi", "state bank", "kotak", "axis", "yes bank", "idfc", "pnb", "bank of baroda", "canara", "indusind")
            .firstOrNull { it in head }?.let { if (it == "state bank") "SBI" else it.uppercase().replace(" ", "_") } ?: "AXIS"
    }
}
