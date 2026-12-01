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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        uri = intent.data ?: return finish()
        sharedText = intent.getStringExtra("shared_text")
        open(null)
    }

    private fun open(password: String?) {
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { StatementPdf.read(this@StatementImportActivity, uri, password) }
            when (r) {
                StatementPdf.Read.NeedsPassword -> askPassword(false)
                StatementPdf.Read.WrongPassword -> askPassword(true)
                is StatementPdf.Read.Failed -> say("I couldn't read that PDF (${r.why}).")
                is StatementPdf.Read.Text -> when {
                    StatementPdf.looksLikeStatement(r.lines) -> {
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

    private fun askPassword(wrong: Boolean) {
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "PDF password"
        }
        AlertDialog.Builder(this)
            .setTitle(if (wrong) "Wrong password — try again" else "Bank statement password")
            .setMessage("PAA reads the statement on this phone only. The password isn't saved.")
            .setView(field)
            .setPositiveButton("Import") { _, _ -> open(field.text.toString()) }
            .setNegativeButton("Cancel") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun say(text: String) {
        AlertDialog.Builder(this).setTitle("Statement import").setMessage(text)
            .setPositiveButton("OK") { _, _ -> finish() }.setOnCancelListener { finish() }.show()
    }
}
