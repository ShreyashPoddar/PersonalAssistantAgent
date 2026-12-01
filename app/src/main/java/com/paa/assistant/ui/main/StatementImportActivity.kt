package com.paa.assistant.ui.main

import android.app.AlertDialog
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.paa.assistant.core.money.MoneyIntake
import com.paa.assistant.core.money.StatementPdf
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * P2-T6: a PDF shared to PAA. Read on the phone: a bank statement (or any password-protected PDF, which is what banks
 * send) is imported into Money locally and never goes to the cloud assistant; any other PDF goes on to the overlay
 * as before. The password is asked in this dialog, used once and not kept.
 */
@AndroidEntryPoint
class StatementImportActivity : ComponentActivity() {
    @Inject lateinit var money: MoneyIntake
    private lateinit var uri: Uri
    private var sharedText: String? = null
    private var pending: String? = null   // password to remember once it opens a statement

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // a statement the laptop fetched from Gmail is kept in this app's own files (name only in the intent)
        uri = intent.data ?: intent.getStringExtra("local_pdf")?.let { n ->
            android.net.Uri.fromFile(java.io.File(java.io.File(filesDir, "statements"), java.io.File(n).name))
        } ?: return finish()
        sharedText = intent.getStringExtra("shared_text")
        open(com.paa.assistant.core.money.SecretStore.get(this, com.paa.assistant.workers.StatementAutoImportWorker.PASSWORD))
    }

    private fun open(password: String?) {
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { StatementPdf.read(this@StatementImportActivity, uri, password) }
            when (r) {
                StatementPdf.Read.NeedsPassword -> askPassword(false)
                StatementPdf.Read.WrongPassword -> askPassword(password != null && password == saved())
                is StatementPdf.Read.Failed -> say("I couldn't read that PDF (${r.why}).")
                is StatementPdf.Read.Text -> when {
                    StatementPdf.looksLikeStatement(r.lines) -> {
                        // the password opened a real statement: keep it if the owner said so
                        pending?.let { com.paa.assistant.core.money.SecretStore.put(this@StatementImportActivity, com.paa.assistant.workers.StatementAutoImportWorker.PASSWORD, it) }
                        pending = null
                        val (new, all) = withContext(Dispatchers.IO) { money.importStatement(r.lines, StatementPdf.bankOf(r.lines)) }
                        say(when {
                            all == 0 -> "This looks like a bank statement, but I couldn't read its rows. Nothing was imported."
                            new == 0 -> "All $all transactions in this statement were already in Money (from your bank SMS)."
                            else -> "Imported $new new transactions into Money ($all in the statement; the rest were already known from SMS)."
                        })
                    }
                    r.encrypted -> say("That protected PDF doesn't look like a bank statement, so I left it alone.")
                    else -> { startActivity(ShareIntakeActivity.overlayIntent(this@StatementImportActivity, uri, sharedText)); finish() }
                }
            }
        }
    }

    private fun saved() = com.paa.assistant.core.money.SecretStore.get(this, com.paa.assistant.workers.StatementAutoImportWorker.PASSWORD)

    private fun askPassword(savedWasWrong: Boolean) {
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "PDF password"
        }
        val keep = android.widget.CheckBox(this).apply { text = "Remember it (encrypted on this phone) so statements import automatically"; isChecked = true }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL; setPadding(48, 8, 48, 0); addView(field); addView(keep)
        }
        AlertDialog.Builder(this)
            .setTitle(if (savedWasWrong) "The saved password didn't open it" else "Bank statement password")
            .setMessage("PAA reads the statement on this phone only.")
            .setView(box)
            .setPositiveButton("Import") { _, _ ->
                val pw = field.text.toString()
                pending = pw.takeIf { keep.isChecked }
                open(pw)
            }
            .setNegativeButton("Cancel") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun say(text: String) {
        AlertDialog.Builder(this).setTitle("Statement import").setMessage(text)
            .setPositiveButton("OK") { _, _ -> finish() }.setOnCancelListener { finish() }.show()
    }
}
