package com.paa.assistant.core.shell

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * "Phone powers": PAA's built-in Shizuku. PAA pairs once with the phone's own Wireless debugging (adb), and from then on
 * can start its helper (com.paa.assistant.shell.ShellMain) as the adb shell user, which may use phone-call audio
 * (hear the other side, speak into the call) — no root, no second app, no Bluetooth.
 *
 * After a restart: one tap on the "PAA powers" tile (or automatically when PAA starts on Wi‑Fi) turns Wireless
 * debugging on, reconnects, starts the helper and switches PAA's accessibility on.
 * The adb key never leaves the phone (app-private files).
 */
object PhonePowers {
    private const val ACCESSIBILITY = "com.paa.assistant/com.paa.assistant.services.ChatTaskAccessibilityService"

    // ── adb connection (libadb-android) ──
    private class Adb(ctx: Context) : AbsAdbConnectionManager() {
        private val dir = File(ctx.filesDir, "adb").apply { mkdirs() }
        private val key: PrivateKey
        private val cert: Certificate

        init {
            setApi(android.os.Build.VERSION.SDK_INT)
            setTimeout(10, TimeUnit.SECONDS)
            val kf = File(dir, "key.pk8"); val cf = File(dir, "cert.der")
            if (kf.exists() && cf.exists()) {
                key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(kf.readBytes()))
                cert = CertificateFactory.getInstance("X.509").generateCertificate(cf.inputStream())
            } else {
                val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
                val name = X500Name("CN=PAA")
                val now = System.currentTimeMillis()
                val holder = JcaX509v3CertificateBuilder(name, BigInteger.valueOf(now), Date(now - 86_400_000L),
                    Date(now + 3650L * 86_400_000L), name, kp.public)
                    .build(JcaContentSignerBuilder("SHA256withRSA").build(kp.private))
                key = kp.private
                cert = JcaX509CertificateConverter().getCertificate(holder)
                kf.writeBytes(key.encoded); cf.writeBytes(cert.encoded)
            }
        }

        override fun getPrivateKey() = key
        override fun getCertificate() = cert
        override fun getDeviceName() = "PAA"
    }

    @Volatile private var adb: Adb? = null
    private fun adb(ctx: Context): Adb = adb ?: synchronized(this) { adb ?: Adb(ctx.applicationContext).also { adb = it } }

    /**
     * Hold the Wi‑Fi radio up and let multicast (mDNS) packets through while discovering Wireless debugging. Many ROMs
     * drop multicast in power-save (especially right after a reboot) unless an app holds a MulticastLock — that was why
     * the one-tap bring-up could fail after a restart even with Wi‑Fi connected.
     */
    private inline fun <T> withMdns(ctx: Context, block: () -> T): T {
        val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
        val mc = runCatching { wifi.createMulticastLock("paa-adb-mdns").apply { setReferenceCounted(false); acquire() } }.getOrNull()
        val wl = runCatching { wifi.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "paa-adb-wifi").apply { setReferenceCounted(false); acquire() } }.getOrNull()
        try { return block() } finally { runCatching { mc?.release() }; runCatching { wl?.release() } }
    }

    /** Debug/self-check: can PAA make (or load) its adb key and certificate? */
    fun keyCheck(ctx: Context): String = runCatching { adb(ctx); "key ok" }.getOrElse { "key error: ${it.javaClass.simpleName}: ${it.message}" }

    /** Debug/self-check: try reaching Wireless debugging with the current pairing. */
    fun connectCheck(ctx: Context): String = runCatching { connect(ctx); "connect ok: " + shell(ctx, "id -u").trim() }
        .getOrElse { android.util.Log.e("PAA_Powers", "connect check", it); "connect error: ${it.javaClass.simpleName}: ${it.message}" }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("paa_powers", Context.MODE_PRIVATE)
    fun isPaired(ctx: Context) = prefs(ctx).getBoolean("paired", false)
    fun canWriteSecure(ctx: Context) =
        ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /** Wireless debugging's "Pair device with pairing code" port, found on the phone itself (mDNS). */
    suspend fun findPairingPort(ctx: Context, timeoutMs: Long = 60_000): Int? = withContext(Dispatchers.IO) {
        val port = AtomicInteger(-1); val got = CountDownLatch(1)
        withMdns(ctx) {
            val mdns = AdbMdns(ctx, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { _, p -> if (p > 0) { port.set(p); got.countDown() } }
            mdns.start()
            try { got.await(timeoutMs, TimeUnit.MILLISECONDS) } finally { mdns.stop() }
        }
        port.get().takeIf { it > 0 }
    }

    /** One-time: pair with the code Wireless debugging shows. Then grant PAA the right to switch the two settings. */
    suspend fun pair(ctx: Context, port: Int, code: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            try {
                check(adb(ctx).pair("127.0.0.1", port, code.trim())) { "pairing refused" }
            } catch (e: Throwable) {
                android.util.Log.e("PAA_Powers", "pair failed on port $port", e)
                throw IllegalStateException("pairing: ${e.javaClass.simpleName}: ${e.message?.take(80)}", e)
            }
            prefs(ctx).edit().putBoolean("paired", true).apply()
            Unit   // connecting (right after pairing it can take a few seconds) is bringUp's job, with retries
        }
    }

    private fun connect(ctx: Context) {
        val a = adb(ctx)
        if (a.isConnected) return
        check(a.connectTls(ctx, 15_000)) { "can't reach Wireless debugging" }
    }

    /** Runs one shell command (as the shell user) and returns its output. */
    fun shell(ctx: Context, cmd: String, service: String = "shell:"): String {
        connect(ctx)
        adb(ctx).openStream("$service$cmd").use { s ->
            val inp = s.openInputStream()
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (true) {
                // libadb signals the end of a command as "Stream closed" rather than -1
                val n = try { inp.read(buf) } catch (e: java.io.IOException) { if (s.isClosed) -1 else throw e }
                if (n < 0) break
                out.write(buf, 0, n)
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }

    /**
     * Everything the tile does: Wireless debugging on → connect → helper running → PAA accessibility on.
     * Returns a short status for the owner.
     */
    private val upLock = kotlinx.coroutines.sync.Mutex()

    /** One bring-up at a time (two at once each gave the helper a different secret, and PAA refused the survivor). */
    suspend fun bringUp(ctx: Context): String = upLock.withLock { bringUpLocked(ctx) }

    private suspend fun bringUpLocked(ctx: Context): String = withContext(Dispatchers.IO) {
        if (!isPaired(ctx)) return@withContext "Set up phone powers once in PAA first (pairing)."
        if (helperAlive(ctx)) { runCatching { enableAccessibility(ctx) }; return@withContext "PAA powers on ✓" }
        val cr = ctx.contentResolver
        if (canWriteSecure(ctx)) {
            runCatching { Settings.Global.putInt(cr, "adb_enabled", 1) }
            // A reboot leaves adb_wifi_enabled=1 but the wireless-adb service (and its mDNS advert) not actually running;
            // cycle it off→on so it restarts and re-advertises the connect port we discover below.
            if (runCatching { Settings.Global.getInt(cr, "adb_wifi_enabled") }.getOrDefault(0) == 1) {
                runCatching { Settings.Global.putInt(cr, "adb_wifi_enabled", 0) }; Thread.sleep(800)
            }
            runCatching { Settings.Global.putInt(cr, "adb_wifi_enabled", 1) }
            Thread.sleep(1_200)   // give adbd a moment to start advertising before discovery
        }
        var lastError: Throwable? = null
        withMdns(ctx) {
            repeat(6) {
                try {
                    connect(ctx)
                    // Lets the tile turn Wireless debugging and PAA's accessibility on by itself after a restart
                    if (!canWriteSecure(ctx)) shell(ctx, "pm grant ${ctx.packageName} android.permission.WRITE_SECURE_SETTINGS")
                    if (!helperAlive(ctx)) startHelper(ctx)
                    enableAccessibility(ctx)
                    return@withContext if (helperAlive(ctx)) "PAA powers on ✓" else "Connected, but the helper didn't start."
                } catch (e: Throwable) {
                    android.util.Log.e("PAA_Powers", "bringUp attempt failed", e)
                    lastError = e
                    runCatching { adb?.disconnect() }
                    Thread.sleep(2_500)
                }
            }
        }
        val why = if (!canWriteSecure(ctx)) "Open Wireless debugging once (Developer options), then tap again."
                  else "Couldn't reach Wireless debugging (${lastError?.javaClass?.simpleName}). Make sure you're on Wi‑Fi and tap again."
        why
    }

    private fun startHelper(ctx: Context) {
        val apk = ctx.applicationInfo.sourceDir
        val uid = android.os.Process.myUid()
        val token = java.util.UUID.randomUUID().toString().replace("-", "")
        prefs(ctx).edit().putString("token", token).commit()
        shell(ctx, "pkill -f 'com.paa.assistant.shell.[S]hellMain'")   // separate command: it must never match the starter
        // nohup + a double fork: the helper must survive the adb command ending (it was killed with SIGHUP)
        shell(ctx, "(CLASSPATH=$apk nohup setsid app_process /system/bin com.paa.assistant.shell.ShellMain $uid $token " +
            "> /data/local/tmp/paa_powers.log 2>&1 < /dev/null &) &")
        repeat(40) { if (helperAlive(ctx)) return; Thread.sleep(250) }
    }

    private fun enableAccessibility(ctx: Context) {
        val cr = ctx.contentResolver
        val cur = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        if (ACCESSIBILITY in cur) return
        val v = if (cur.isBlank()) ACCESSIBILITY else "$cur:$ACCESSIBILITY"
        if (canWriteSecure(ctx)) {
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, v)
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        } else {
            shell(ctx, "settings put secure enabled_accessibility_services '$v'; settings put secure accessibility_enabled 1")
        }
    }

    // ── talking to the helper (Binder: SELinux lets apps call the shell's Binder, not its sockets) ──
    @Volatile private var helper: android.os.IBinder? = null
    private val me = android.os.Binder()   // the helper watches this to know when PAA's process restarts

    /** Called by [PowersBinderReceiver] with the helper's Binder, if it carries the secret PAA started it with. */
    internal fun onBinder(ctx: Context, b: android.os.IBinder?, token: String?) {
        val want = prefs(ctx).getString("token", null) ?: return
        if (b == null || token != want) return
        helper = b
        runCatching { call(com.paa.assistant.shell.ShellMain.HELLO) { it.writeStrongBinder(me) } }
    }

    private fun <T> call(code: Int, args: (android.os.Parcel) -> Unit = {}, read: (android.os.Parcel) -> T): T? {
        val b = helper ?: return null
        val data = android.os.Parcel.obtain(); val reply = android.os.Parcel.obtain()
        return try {
            args(data)
            if (!b.transact(code, data, reply, 0)) null else read(reply)
        } catch (e: Exception) {
            if (e is android.os.DeadObjectException) helper = null
            null
        } finally { data.recycle(); reply.recycle() }
    }
    private fun call(code: Int, args: (android.os.Parcel) -> Unit) = call(code, args) { it.readInt() }

    fun helperAlive(@Suppress("UNUSED_PARAMETER") ctx: Context): Boolean =
        call(com.paa.assistant.shell.ShellMain.PING, {}) { it.readInt() }?.let { it > 0 } ?: false

    /** Silent call (no earpiece/mic path; PAA still hears and speaks). Returns the audio mode after the switch. */
    fun silent(on: Boolean): Int? = call(com.paa.assistant.shell.ShellMain.SILENT) { it.writeInt(if (on) 1 else 0) }

    fun mute(on: Boolean): Boolean = call(com.paa.assistant.shell.ShellMain.MUTE) { it.writeInt(if (on) 1 else 0) } == 1

    /** Live call audio (8 kHz 16-bit mono PCM): 3 = other person, 2 = owner, 4 = both. Close the stream to stop. */
    fun tap(source: Int = 3): InputStream? = call(com.paa.assistant.shell.ShellMain.TAP, { it.writeInt(source) }) { r ->
        if (r.readInt() != 1) null else android.os.ParcelFileDescriptor.CREATOR.createFromParcel(r)
    }?.let { android.os.ParcelFileDescriptor.AutoCloseInputStream(it) }

    /** Where PAA's voice goes during a call. */
    enum class To(val code: Int) { CALL(1), BOTH(2), OWNER(3) }

    /** Write 8 kHz 16-bit mono PCM here to speak (into the call / to the owner too); close it when done. */
    fun speak(to: To = To.BOTH): OutputStream? = call(com.paa.assistant.shell.ShellMain.SPEAK, { it.writeInt(to.code) }) { r ->
        if (r.readInt() != 1) null else android.os.ParcelFileDescriptor.CREATOR.createFromParcel(r)
    }?.let { android.os.ParcelFileDescriptor.AutoCloseOutputStream(it) }
}
