package com.paa.assistant.workers

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.documentfile.provider.DocumentFile
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.paa.assistant.core.money.MoneyIntake
import com.paa.assistant.core.money.SecretStore
import com.paa.assistant.core.money.StatementPdf
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/**
 * Bank statements without lifting a finger (P2-T6): every few hours, new PDFs in the folder the owner picked once
 * (e.g. Download, where Gmail saves the e-statement) are read on the phone with the saved password and imported.
 * A statement whose password isn't saved yet gets one notification that opens the password dialog.
 */
@HiltWorker
class StatementAutoImportWorker @AssistedInject constructor(
    @Assisted private val ctx: Context,
    @Assisted params: WorkerParameters,
    private val money: MoneyIntake,
) : CoroutineWorker(ctx, params) {

    companion object {
        const val PREFS = "statement_auto"
        const val FOLDER = "folder"
        const val PASSWORD = "statement_pdf_password"
        private const val SEEN = "seen"
        private const val MAX_AGE = 120L * 86_400_000L

        fun folder(ctx: Context): Uri? = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(FOLDER, null)?.let(Uri::parse)

        /** The owner picked a folder (ACTION_OPEN_DOCUMENT_TREE): keep read access across restarts. */
        fun setFolder(ctx: Context, uri: Uri) {
            ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(FOLDER, uri.toString()).apply()
        }
    }

    override suspend fun doWork(): Result {
        val root = folder(ctx)?.let { DocumentFile.fromTreeUri(ctx, it) } ?: return Result.success()
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val seen = prefs.getStringSet(SEEN, emptySet())!!.toMutableSet()
        val password = SecretStore.get(ctx, PASSWORD)
        val now = System.currentTimeMillis()
        var imported = 0
        for (f in runCatching { root.listFiles().toList() }.getOrDefault(emptyList())) {
            val name = f.name ?: continue
            if (!name.lowercase().endsWith(".pdf") || now - f.lastModified() > MAX_AGE) continue
            val id = "$name|${f.length()}|${f.lastModified()}"
            if (id in seen) continue
            when (val r = StatementPdf.read(ctx, f.uri, password)) {
                is StatementPdf.Read.Text -> {
                    if (StatementPdf.looksLikeStatement(r.lines)) imported += money.importStatement(r.lines, StatementPdf.bankOf(r.lines)).first
                    seen += id
                }
                StatementPdf.Read.NeedsPassword, StatementPdf.Read.WrongPassword -> { askPassword(f.uri); seen += id }
                is StatementPdf.Read.Failed -> seen += id
            }
        }
        // From the owner's Gmail, via the laptop (hub/gmail_statements.py), when set up there
        val s = com.paa.assistant.core.hub.HubSettings(ctx)
        s.pairing?.takeIf { s.enabled }?.let { com.paa.assistant.core.hub.HubClient(it) }?.let { hub ->
            for (id in hub.statements().getOrDefault(emptyList())) {
                val key = "hub|$id"
                if (key in seen) continue
                val bytes = hub.statement(id).getOrNull() ?: continue
                val dir = java.io.File(ctx.filesDir, "statements").apply { mkdirs() }
                val f = java.io.File(dir, "s.pdf").apply { writeBytes(bytes) }
                try {
                    when (val r = StatementPdf.read(ctx, Uri.fromFile(f), password)) {
                        is StatementPdf.Read.Text -> if (StatementPdf.looksLikeStatement(r.lines))
                            imported += money.importStatement(r.lines, StatementPdf.bankOf(r.lines)).first
                        StatementPdf.Read.NeedsPassword, StatementPdf.Read.WrongPassword -> {
                            // keep a copy the password dialog can open
                            val keep = java.io.File(dir, "pending.pdf"); f.copyTo(keep, overwrite = true)
                            askPassword(null, keep.name)
                        }
                        is StatementPdf.Read.Failed -> {}
                    }
                } finally { f.delete() }
                seen += key
            }
        }
        prefs.edit().putStringSet(SEEN, seen.toList().takeLast(400).toSet()).apply()
        if (imported > 0) notify(1, "Bank statement imported", "$imported new transactions added to Money.", null)
        return Result.success()
    }

    /** [uri]: a file in the watched folder; [localName]: a copy in this app's files/statements (from the laptop). */
    private fun askPassword(uri: Uri?, localName: String? = null) = notify(2, "New bank statement", "Tap to type its password once; PAA keeps it encrypted on this phone.",
        PendingIntent.getActivity(ctx, 7, Intent(ctx, com.paa.assistant.ui.main.StatementImportActivity::class.java)
            .apply { if (uri != null) data = uri; localName?.let { putExtra("local_pdf", it) } }
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))

    private fun notify(id: Int, title: String, text: String, tap: PendingIntent?) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("paa_money", "Money", NotificationManager.IMPORTANCE_DEFAULT))
        nm.notify(7300 + id, NotificationCompat.Builder(ctx, "paa_money").setSmallIcon(com.paa.assistant.R.drawable.ic_stat_paa).setColor(0xFFFF6A1F.toInt())
            .setContentTitle(title).setContentText(text).setAutoCancel(true).apply { tap?.let { setContentIntent(it) } }.build())
    }
}
