package com.paa.assistant.core.srm

import android.annotation.SuppressLint
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import com.paa.assistant.ui.app.QuietButton
import com.paa.assistant.ui.theme.PAATheme
import com.paa.assistant.ui.theme.Paa
import kotlinx.coroutines.launch

/**
 * SRM Academia's own sign-in page in a WebView: the owner types their email and password into SRM's page themself.
 * PAA injects no script, reads no fields and keeps no password — only the session cookies SRM sets, in this app's
 * private cookie store. Navigation is limited to SRM / Zoho pages.
 */
class SrmLoginActivity : ComponentActivity() {
    private val portal by lazy { intent.getStringExtra(EXTRA_PORTAL) == "sp" }
    private var status by mutableStateOf("")
    private var done = false

    companion object {
        const val EXTRA_PORTAL = "portal"
        fun studentPortal(ctx: android.content.Context) = android.content.Intent(ctx, SrmLoginActivity::class.java).putExtra(EXTRA_PORTAL, "sp")
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CookieManager.getInstance().setAcceptCookie(true)
        status = if (portal) "Sign in with your NetID, password and the captcha. PA only keeps the session, never your password."
                 else "Sign in with your SRM email and password. PA only keeps the session, never your password."
        setContent {
            PAATheme {
                Column(Modifier.fillMaxSize().background(Paa.Bg).statusBarsPadding().navigationBarsPadding()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(if (portal) "SRM Student Portal" else "SRM Academia", style = Paa.T17)
                            Text(status, style = Paa.T13)
                        }
                        QuietButton("Close", { finish() })
                    }
                    AndroidView(factory = { ctx ->
                        WebView(ctx).apply {
                            settings.javaScriptEnabled = true      // SRM's sign-in page needs it
                            settings.domStorageEnabled = true
                            @Suppress("DEPRECATION") settings.saveFormData = false
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                            settings.loadsImagesAutomatically = true
                            settings.blockNetworkImage = false
                            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                            // the page's own script errors (never field values) → logcat, to see why a part doesn't load
                            webChromeClient = object : android.webkit.WebChromeClient() {
                                override fun onConsoleMessage(m: android.webkit.ConsoleMessage): Boolean {
                                    if (m.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR || m.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.WARNING)
                                        android.util.Log.w("PAA_SrmWeb", "${m.messageLevel()} ${m.sourceId()?.substringAfterLast('/')}:${m.lineNumber()} ${m.message().take(200)}")
                                    return true
                                }
                            }
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                                    val host = req.url.host.orEmpty()
                                    return !(host.endsWith("srmist.edu.in") || host.endsWith("zoho.com") || host.endsWith("zoho.in"))
                                }
                                override fun onPageFinished(view: WebView, url: String) = check(url)
                                override fun onReceivedError(view: WebView, req: WebResourceRequest, err: android.webkit.WebResourceError) {
                                    android.util.Log.w("PAA_SrmWeb", "load error ${err.errorCode} ${err.description} for ${req.url.path}")
                                }
                                override fun onReceivedHttpError(view: WebView, req: WebResourceRequest, resp: android.webkit.WebResourceResponse) {
                                    android.util.Log.w("PAA_SrmWeb", "http ${resp.statusCode} for ${req.url.path}")
                                }
                            }
                            loadUrl(if (portal) StudentPortal.LOGIN else Srm.SERVICE_URL)
                        }
                    }, modifier = Modifier.fillMaxSize())
                }
            }
        }
    }

    /** Signed in once SRM lands on the academic services portal with a session. */
    private fun check(url: String) {
        if (done) return
        if (portal) {
            if (!url.contains("HRDSystem", ignoreCase = true)) return
            done = true
            CookieManager.getInstance().flush()
            status = "Signed in. Reading your exam schedule, results and reports…"
            lifecycleScope.launch {
                status = when (val r = StudentPortal.sync(applicationContext)) {
                    Srm.Result.Ok -> "Done. Exams are on your College tab and in your tasks."
                    Srm.Result.SignedOut -> { done = false; "The portal didn't keep the session. Try again." }
                    is Srm.Result.Failed -> "Signed in, but: ${r.why}."
                }
                if (done) window.decorView.postDelayed({ finish() }, 1500)
            }
            return
        }
        val u = Uri.parse(url)
        if (u.host != Uri.parse(Srm.ORIGIN).host || u.path?.startsWith("/portal/academia-academic-services") != true || !Srm.signedIn()) return
        done = true
        CookieManager.getInstance().flush()
        Srm.clearSignedOutNotice(this)
        status = "Signed in. Getting your timetable, attendance and marks…"
        lifecycleScope.launch {
            status = when (val r = Srm.sync(applicationContext, force = true)) {
                Srm.Result.Ok -> "Done. Your classes are on Today."
                Srm.Result.SignedOut -> { done = false; "SRM didn't accept the session. Try signing in again." }
                is Srm.Result.Failed -> "Signed in. ${r.why}; PA will try again on its own."
            }
            if (done) window.decorView.postDelayed({ finish() }, 1500)
        }
    }
}
