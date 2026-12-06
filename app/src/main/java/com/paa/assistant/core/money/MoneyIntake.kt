package com.paa.assistant.core.money

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import com.paa.assistant.data.db.MoneyDao
import com.paa.assistant.data.models.TransactionEntity
import com.paa.assistant.services.DetectionLog
import dagger.hilt.android.qualifiers.ApplicationContext
import java.text.SimpleDateFormat
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Bank SMS / UPI notification → stored transaction (P2-T4/T5/T7): parsed, categorised (owner's rules first), kept
 * once (SMS + notification of the same payment share an id), and checked against open IOUs — a match is only
 * suggested. Bank text is as private as chats: never logged (the log gets "1 transaction", no amounts or names).
 */
@Singleton
class MoneyIntake @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val dao: MoneyDao,
    private val taskRepo: com.paa.assistant.data.repository.TaskRepository
) {
    /** @return true when a new transaction was stored. */
    suspend fun add(text: String, sender: String, at: Long, source: String): Boolean {
        val txn = BankSmsParser.parse(text, sender, at, source) ?: return false
        val rules = dao.rules().associate { it.counterpartyKey to it.category }
        val stored = dao.insert(TransactionEntity.of(txn, Categorizer.categorize(txn, rules), text)) != -1L
        if (!stored) {
            TransactionEntity.clip(text)?.let { runCatching { dao.fillSmsText(txn.id, it) } }
            return false
        }
        DetectionLog.add("money", source.lowercase(), "💰 1 transaction saved")
        if (alertsOn()) alertTxn(txn)
        Ledger.match(txn, dao.openIous().map { it.toIou() })?.let { suggestSettle(it.person, it.direction) }
        return true
    }

    /** Whether the live "₹X spent/received" heads-up fires on each new transaction (owner can mute it). */
    fun alertsOn(): Boolean = ctx.getSharedPreferences("paa_money", Context.MODE_PRIVATE).getBoolean("live_alerts", true)
    fun setAlerts(on: Boolean) = ctx.getSharedPreferences("paa_money", Context.MODE_PRIVATE).edit().putBoolean("live_alerts", on).apply()

    /**
     * A bank bill/EMI/credit-card SMS → a finance reminder a day before and on the due date. These are the "you owe"
     * messages add() skips; nothing is stored as a transaction. Deduped so the same bill's repeated SMS make one task.
     * @return true when a new reminder was created.
     */
    suspend fun noteBill(text: String, sender: String, at: Long): Boolean {
        val bill = BankSmsParser.bill(text, sender, at) ?: return false
        val p = ctx.getSharedPreferences("paa_bills", Context.MODE_PRIVATE)
        if (System.currentTimeMillis() - p.getLong(bill.key, 0) < 40L * 86_400_000L) return false   // already set for this bill
        val amt = bill.amountPaise?.let { " " + rupees(it) } ?: ""
        val due = SimpleDateFormat("EEE d MMM", java.util.Locale.ENGLISH).format(java.util.Date(bill.dueAt))
        taskRepo.createTask(
            com.paa.assistant.data.models.TaskEntity(
                title = "Pay ${bill.bank} ${bill.kind}$amt",
                description = "Due $due · from a bank SMS",
                category = "finance", priority = 2,
                dueTimestamp = bill.dueAt,
                reminderMinutesBefore = 24 * 60,     // a day-before nudge, plus the due-day alarm
                sourceApp = "bank-sms"
            )
        )
        p.edit().putLong(bill.key, System.currentTimeMillis()).apply()
        DetectionLog.add("money", "sms", "🔔 bill reminder set")
        return true
    }

    // Same Indian grouping (₹1,23,456) and Latin digits on every device locale as the payment sheet.
    private fun rupees(paise: Long): String = PaymentHandoff.rupees(paise)

    private fun alertTxn(txn: Txn) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("paa_money_spend", "Spend alerts", NotificationManager.IMPORTANCE_LOW).apply {
            description = "A quiet heads-up as each bank debit or credit arrives"; setShowBadge(false)
        })
        val debit = txn.direction == "DEBIT"
        val who = txn.counterparty?.takeIf { it.isNotBlank() }
        val title = rupees(txn.amountPaise) + if (debit) " spent" else " received"
        val line = listOfNotNull(
            who?.let { if (debit) "to $it" else "from $it" },
            txn.bank.takeIf { it != "OTHER" && it != "UPI" },
            txn.balancePaise?.let { "bal " + rupees(it) }
        ).joinToString(" · ").ifBlank { txn.channel }
        val open = android.app.PendingIntent.getActivity(
            ctx, 7502, android.content.Intent(ctx, com.paa.assistant.ui.main.MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK), android.app.PendingIntent.FLAG_IMMUTABLE
        )
        nm.notify(7_600_000 + (txn.id.hashCode() and 0xFFFF), NotificationCompat.Builder(ctx, "paa_money_spend")
            .setSmallIcon(com.paa.assistant.R.drawable.ic_stat_paa).setColor(0xFFFF6A1F.toInt())
            .setContentTitle(title).setContentText(line)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setContentIntent(open).setAutoCancel(true).build())
    }

    /** A bank statement's text (P2-T6) → rows not already known from SMS/notifications are stored.
     *  @return (new rows, rows in the statement). Nothing is logged but the count. */
    suspend fun importStatement(lines: List<String>, bank: String): Pair<Int, Int> {
        val rows = StatementImporter.parse(lines, bank)
        if (rows.isEmpty()) return 0 to 0
        val from = rows.minOf { it.at } - 3 * 86_400_000L
        val fresh = StatementImporter.newRows(rows, dao.since(from).map { it.toTxn() })
        val rules = dao.rules().associate { it.counterpartyKey to it.category }
        var n = 0
        for (t in fresh) if (dao.insert(TransactionEntity.of(t, Categorizer.categorize(t, rules))) != -1L) n++
        DetectionLog.add("money", "statement", "💰 statement: $n new of ${rows.size}")
        return n to rows.size
    }

    /** SMS history (needs READ_SMS): bank senders only, last [days] days. @return how many were new. */
    suspend fun backfill(days: Int = 180): Int {
        var n = 0
        for (sms in SmsInbox.recent(ctx, System.currentTimeMillis() - days * 86_400_000L)) {
            if (BankSmsParser.bankOf(sms.sender) != null && add(sms.body, sms.sender, sms.at, "SMS")) n++
        }
        return n
    }

    private fun suggestSettle(person: String, direction: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("paa_money", "Money", NotificationManager.IMPORTANCE_DEFAULT))
        val open = android.app.PendingIntent.getActivity(
            ctx, 7501, android.content.Intent(ctx, com.paa.assistant.ui.main.MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK), android.app.PendingIntent.FLAG_IMMUTABLE
        )
        nm.notify(
            7501, NotificationCompat.Builder(ctx, "paa_money")
                .setSmallIcon(com.paa.assistant.R.drawable.ic_stat_paa).setColor(0xFFFF6A1F.toInt())
                .setContentTitle(if (direction == "OWED_TO_ME") "Did $person pay you back?" else "Did you pay $person back?")
                .setContentText("A matching payment came in. Open PAA → Money to mark it settled.")
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setContentIntent(open).setAutoCancel(true).build()
        )
    }
}
