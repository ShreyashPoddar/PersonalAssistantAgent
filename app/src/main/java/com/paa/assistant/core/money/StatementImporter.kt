package com.paa.assistant.core.money

import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId

/**
 * P2-T6 (text part): bank e-statement text → [Txn] rows, plus dedupe against rows already read from SMS/notifications.
 * Input is the statement's extracted text, one line per printed line (the PDF/password step is separate and on-device).
 * Pure Kotlin, tested on synthetic statements only; nothing here logs or sends anything.
 *
 * A row starts with a date (dd-mm-yyyy, dd/mm/yyyy or dd-MMM-yyyy) and ends with money columns. The last number is
 * the running balance; debit vs credit comes from how the balance moved (text extraction loses the column), or from a
 * trailing Dr/Cr marker. Lines without a date continue the previous row's particulars (wrapped text).
 */
object StatementImporter {
    private val DATE = Regex("^(\\d{2})[-/](\\d{2}|[A-Za-z]{3})[-/](\\d{4}|\\d{2})\\b")
    private val MONEY = Regex("(?<![\\w/.])(\\d{1,3}(?:,\\d{2,3})*|\\d+)\\.(\\d{2})(?:\\s*(Dr|Cr)\\.?)?(?![\\w/])", RegexOption.IGNORE_CASE)
    private val OPENING = Regex("opening\\s+balance\\D{0,20}?([\\d,]+\\.\\d{2})", RegexOption.IGNORE_CASE)
    private val SKIP = Regex("^(opening balance|closing balance|transaction total|total|page \\d)", RegexOption.IGNORE_CASE)
    private val MONTHS = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")

    private data class Raw(val date: LocalDate, var particulars: String, val amounts: List<Pair<Long, String?>>)

    fun parse(lines: List<String>, bank: String = "AXIS", zone: ZoneId = ZoneId.systemDefault()): List<Txn> {
        var prevBalance: Long? = lines.firstNotNullOfOrNull { OPENING.find(it)?.groupValues?.get(1)?.let(::paise) }
        val raws = mutableListOf<Raw>()
        var pending: Pair<LocalDate, String>? = null   // a dated row whose money columns wrapped onto the next line
        fun amountsOf(m: List<MatchResult>) = m.map { (it.groupValues[1].replace(",", "") + it.groupValues[2]).toLong() to it.groupValues[3].ifEmpty { null } }
        for (line in lines) {
            val l = line.replace(Regex("\\s+"), " ").trim()
            if (l.isEmpty()) continue
            val d = DATE.find(l)
            if (d == null) {
                if (SKIP.containsMatchIn(l)) { pending = null; continue }
                val money = MONEY.findAll(l).toList()
                val p = pending
                when {
                    p != null && money.isNotEmpty() -> {
                        raws += Raw(p.first, (p.second + " " + l.substring(0, money.first().range.first)).trim(), amountsOf(money)); pending = null
                    }
                    p != null -> pending = p.first to "${p.second} $l"
                    raws.isNotEmpty() && money.isEmpty() -> raws.last().particulars += " $l"
                }
                continue
            }
            pending = null
            val date = date(d) ?: continue
            val body = l.substring(d.range.last + 1).trim()
            // Value-date column right after the transaction date
            val rest = DATE.find(body)?.let { body.substring(it.range.last + 1).trim() } ?: body
            val money = MONEY.findAll(rest).toList()
            if (money.isEmpty()) { pending = date to rest; continue }
            raws += Raw(date, rest.substring(0, money.first().range.first).trim(), amountsOf(money))
        }
        val out = mutableListOf<Txn>()
        for (r in raws) {
            if (r.amounts.size < 2) { prevBalance = null; continue }   // no balance column: can't tell direction safely
            val balance = r.amounts.last().first
            val money = r.amounts.dropLast(1).filter { it.first > 0 }
            if (money.isEmpty() || SKIP.containsMatchIn(r.particulars)) { prevBalance = balance; continue }
            val amount = money.last().first
            val marker = money.last().second?.lowercase()
            val direction = when {
                marker == "dr" -> "DEBIT"
                marker == "cr" -> "CREDIT"
                prevBalance != null && prevBalance - amount == balance -> "DEBIT"
                prevBalance != null && prevBalance + amount == balance -> "CREDIT"
                else -> null
            }
            prevBalance = balance
            if (direction == null) continue
            val p = r.particulars
            val at = r.date.atStartOfDay(zone).toInstant().toEpochMilli()
            val id = sha("STMT|$bank|${r.date}|$amount|$direction|$balance")
            out += Txn(id, at, amount, direction, channel(p), counterparty(p), ref(p), balance, bank, "STATEMENT")
        }
        return out
    }

    /**
     * Statement rows not already known from SMS/notifications. A statement row matches an existing row with the same
     * amount and direction when the refs agree, or (no refs to compare) when it is within 36 h of the statement date.
     * Each existing row is used at most once, so two same-amount payments on one day still both count.
     */
    fun newRows(statement: List<Txn>, existing: List<Txn>): List<Txn> {
        val pool = existing.filter { it.source != "STATEMENT" }.toMutableList()
        val known = existing.filter { it.source == "STATEMENT" }.map { it.id }.toSet()
        return statement.filter { s ->
            if (s.id in known) return@filter false
            val sameRef = s.refId?.let { r -> pool.firstOrNull { it.amountPaise == s.amountPaise && it.direction == s.direction && refMatch(r, it.refId) } }
            val m = sameRef ?: pool.firstOrNull {
                it.amountPaise == s.amountPaise && it.direction == s.direction && it.at in (s.at - DAY / 2)..(s.at + DAY + DAY / 2) &&
                    (s.refId == null || it.refId == null)
            }
            if (m != null) { pool.remove(m); false } else true
        }
    }

    private const val DAY = 86_400_000L

    private fun refMatch(a: String, b: String?): Boolean {
        if (b == null) return false
        val x = a.filter(Char::isDigit); val y = b.filter(Char::isDigit)
        return a.equals(b, true) || (x.length >= 6 && y.length >= 6 && (x.endsWith(y) || y.endsWith(x)))
    }

    private fun channel(p: String) = when {
        Regex("\\b(ATM|ATW|NWD)\\b", RegexOption.IGNORE_CASE).containsMatchIn(p) -> "ATM"
        Regex("^UPI\\b|\\bUPI/", RegexOption.IGNORE_CASE).containsMatchIn(p) -> "UPI"
        Regex("\\b(NEFT|IMPS|RTGS)\\b", RegexOption.IGNORE_CASE).containsMatchIn(p) -> "NEFT"
        Regex("\\b(POS|ECOM|CARD)\\b", RegexOption.IGNORE_CASE).containsMatchIn(p) -> "CARD"
        else -> "OTHER"
    }

    // "UPI/P2M/123456789012/SWIGGY LTD/..." → ref 123456789012, counterparty SWIGGY LTD; "NEFT/UTR123/NAME/..." similar
    private fun parts(p: String) = p.split('/').map { it.trim() }.filter { it.isNotEmpty() }

    private fun ref(p: String): String? = parts(p).firstOrNull { s -> s.length >= 8 && s.count(Char::isDigit) >= 6 && s.all(Char::isLetterOrDigit) }

    private fun counterparty(p: String): String? {
        val ps = parts(p)
        if (ps.size < 2) return null
        val skip = Regex("^(UPI|P2A|P2M|NEFT|IMPS|RTGS|MB|POS|ECOM|ATM|INB|BIL|ONL|CR|DR|TRF)$", RegexOption.IGNORE_CASE)
        return ps.firstOrNull { s -> !skip.matches(s) && s.count(Char::isLetter) >= 2 && s.count(Char::isDigit) < 6 && '@' !in s }?.take(60)
    }

    private fun date(m: MatchResult): LocalDate? = runCatching {
        val (dd, mm, yy) = m.destructured
        val month = mm.toIntOrNull() ?: (MONTHS.indexOf(mm.lowercase()) + 1).takeIf { it > 0 } ?: return null
        val year = yy.toInt().let { if (it < 100) 2000 + it else it }
        LocalDate.of(year, month, dd.toInt())
    }.getOrNull()

    private fun paise(s: String): Long? = s.replace(",", "").toBigDecimalOrNull()?.movePointRight(2)?.toLong()

    private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(12).joinToString("") { "%02x".format(it) }
}
