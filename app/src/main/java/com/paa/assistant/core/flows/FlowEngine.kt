package com.paa.assistant.core.flows

import org.json.JSONObject
import java.util.Locale

/**
 * Screen-flow engine (P3-T2): drives an app's UI from a JSON flow (tap, type, scroll, waitFor, back) so shopping
 * flows are data, not Kotlin. Pure logic — [ScreenDriver] is the Android side (accessibility service), so the engine
 * is tested with a fake tree.
 *
 * Hard stops in code (a flow file cannot turn these off):
 *  - every flow must end in exactly one `stopBeforePayment`; a flow without it is rejected at load;
 *  - the engine never taps a node that looks like a payment/PIN control and never types into a PIN/CVV/OTP field;
 *  - it only acts while the flow's own app is in the foreground and the screen is on; anything unexpected stops the
 *    run (the owner is asked);
 *  - UPI apps are never driven (payment goes through PaymentHandoff after the stop).
 * Logs carry step numbers and types only — never screen text or variable values.
 */

/** How a step finds a node. All given parts must match (text/desc case-insensitive). */
data class Finder(
    val idEndsWith: String? = null,
    val textContains: String? = null,
    val descContains: String? = null,
) {
    val isEmpty get() = idEndsWith == null && textContains == null && descContains == null
}

sealed class FlowStep(val type: String) {
    object Launch : FlowStep("launch")
    data class Tap(val find: Finder, val timeoutMs: Long) : FlowStep("tap")
    data class Type(val find: Finder, val text: String, val timeoutMs: Long) : FlowStep("type")
    data class WaitFor(val find: Finder, val timeoutMs: Long) : FlowStep("waitFor")
    data class Scroll(val find: Finder?, val forward: Boolean) : FlowStep("scroll")
    object Back : FlowStep("back")
    data class StopBeforePayment(val find: Finder, val timeoutMs: Long) : FlowStep("stopBeforePayment")
}

data class Flow(val app: String, val version: String, val steps: List<FlowStep>)

class FlowException(message: String) : Exception(message)

/** A node of the foreground window (accessibility tree). */
interface ScreenNode {
    val viewId: String?
    val text: String?
    val desc: String?
    val children: List<ScreenNode>
    /** Parent in the snapshot (null at the root or when unknown). */
    val parent: ScreenNode? get() = null
    /** Whether a click on this node does something (labels often sit inside a clickable row). */
    val clickable: Boolean get() = true
}

/** The Android side. All calls return false when the action could not be done. */
interface ScreenDriver {
    fun screenOn(): Boolean
    /** Package of the foreground window, or null. */
    fun foregroundPackage(): String?
    fun root(): ScreenNode?
    fun launch(packageName: String): Boolean
    fun tap(node: ScreenNode): Boolean
    fun setText(node: ScreenNode, text: String): Boolean
    /** Presses the keyboard's action key (Search/Go) in [node]. */
    fun submit(node: ScreenNode): Boolean = false
    /** Scroll [node] (or the first scrollable container when null). */
    fun scroll(node: ScreenNode?, forward: Boolean): Boolean
    fun back(): Boolean
    fun nowMs(): Long
    fun sleep(ms: Long)
}

sealed class FlowResult {
    /** The flow reached its payment step without touching it; hand off to PaymentHandoff now. */
    data class ReachedPayment(val steps: Int) : FlowResult()
    /** Stopped at [stepIndex] (0-based); [reason] is safe to show the owner (no screen text). */
    data class Stopped(val stepIndex: Int, val reason: String) : FlowResult()
}

object FlowParser {
    const val DEFAULT_TIMEOUT_MS = 5_000L
    const val MAX_TIMEOUT_MS = 30_000L
    const val MAX_STEPS = 60

    fun parse(json: String): Flow {
        val o = try { JSONObject(json) } catch (e: Exception) { throw FlowException("flow is not valid JSON") }
        val app = o.optString("app").trim()
        if (!app.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+"))) throw FlowException("flow has no valid app")
        if (app in FlowSafety.NEVER_DRIVE) throw FlowException("PAA never drives a UPI app")
        val arr = o.optJSONArray("steps") ?: throw FlowException("flow has no steps")
        if (arr.length() == 0 || arr.length() > MAX_STEPS) throw FlowException("flow must have 1..$MAX_STEPS steps")
        val steps = (0 until arr.length()).map { i ->
            val s = arr.optJSONObject(i) ?: throw FlowException("step ${i + 1} is not an object")
            parseStep(s, i)
        }
        val stops = steps.count { it is FlowStep.StopBeforePayment }
        if (stops == 0) throw FlowException("flow has no stopBeforePayment")
        if (stops > 1 || steps.last() !is FlowStep.StopBeforePayment) {
            throw FlowException("stopBeforePayment must be the last step, once")
        }
        return Flow(app, o.optString("version", "1"), steps)
    }

    private fun parseStep(s: JSONObject, i: Int): FlowStep {
        val n = i + 1
        val timeout = s.optLong("timeoutMs", DEFAULT_TIMEOUT_MS)
        if (timeout <= 0 || timeout > MAX_TIMEOUT_MS) throw FlowException("step $n: timeoutMs must be 1..$MAX_TIMEOUT_MS")
        fun finder(required: Boolean): Finder? {
            val f = s.optJSONObject("find") ?: if (required) throw FlowException("step $n needs find") else return null
            val finder = Finder(
                f.optString("idEndsWith").ifBlank { null },
                f.optString("textContains").ifBlank { null },
                f.optString("descContains").ifBlank { null },
            )
            if (finder.isEmpty) throw FlowException("step $n: find is empty")
            return finder
        }
        return when (s.optString("do")) {
            "launch" -> FlowStep.Launch
            "tap" -> FlowStep.Tap(finder(true)!!, timeout)
            "type" -> {
                if (!s.has("text")) throw FlowException("step $n: type needs text")
                FlowStep.Type(finder(true)!!, s.optString("text"), timeout)
            }
            "waitFor" -> FlowStep.WaitFor(finder(true)!!, timeout)
            "scroll" -> FlowStep.Scroll(finder(false), s.optString("direction", "down") != "up")
            "back" -> FlowStep.Back
            "stopBeforePayment" -> FlowStep.StopBeforePayment(finder(true)!!, timeout)
            else -> throw FlowException("step $n: unknown action")
        }
    }
}

object FlowSafety {
    /** UPI apps: payment happens there, by the owner. */
    val NEVER_DRIVE = setOf(
        "com.google.android.apps.nbu.paisa.user", "com.phonepe.app", "net.one97.paytm", "in.org.npci.upiapp",
    )

    private val PAY_WORDS = Regex(
        "\\b(pay|pay now|proceed to pay|place order|buy now|confirm order|confirm payment|checkout|pin|upi pin|cvv|otp)\\b",
    )
    private val SECRET_FIELD = Regex("\\b(pin|cvv|cvc|otp|password|passcode|card number|expiry)\\b")

    private fun norm(s: String?) = s.orEmpty().lowercase(Locale.ROOT).replace('_', ' ')

    /** True when tapping [node] could pay or confirm a purchase. */
    fun isPaymentControl(node: ScreenNode): Boolean =
        listOf(node.text, node.desc, node.viewId?.substringAfterLast('/')).any { PAY_WORDS.containsMatchIn(norm(it)) }

    /** The node a tap on [node] really clicks: itself or the nearest clickable ancestor (≤ [MAX_UP] up); null if none. */
    fun clickTarget(node: ScreenNode): ScreenNode? {
        var n: ScreenNode? = node
        var up = 0
        while (n != null && up <= MAX_UP) {
            if (n.clickable) return n
            n = n.parent
            up++
        }
        return null
    }

    /** True when [node] or anything inside it (bounded walk) looks like a payment control — a "Pay ₹120" row
     *  whose label is a child would otherwise slip past a check on the matched label alone. */
    fun containsPaymentControl(node: ScreenNode): Boolean {
        var seen = 0
        fun walk(n: ScreenNode, depth: Int): Boolean {
            if (++seen > 500 || depth > 12) return true // too big to inspect: treat as unsafe
            if (isPaymentControl(n)) return true
            return n.children.any { walk(it, depth + 1) }
        }
        return walk(node, 0)
    }

    private const val MAX_UP = 5

    /** True when [node] is a field PAA must never type into. */
    fun isSecretField(node: ScreenNode): Boolean =
        listOf(node.text, node.desc, node.viewId?.substringAfterLast('/')).any { SECRET_FIELD.containsMatchIn(norm(it)) }
}

class FlowEngine(
    private val driver: ScreenDriver,
    private val log: (String) -> Unit = {},
    private val pollMs: Long = 250,
) {
    fun run(flow: Flow, vars: Map<String, String>): FlowResult {
        flow.steps.forEachIndexed { i, step ->
            log("flow ${flow.app} step ${i + 1}/${flow.steps.size} ${step.type}")
            if (!driver.screenOn()) return FlowResult.Stopped(i, "the screen turned off")
            if (step !is FlowStep.Launch && driver.foregroundPackage() != flow.app) {
                return FlowResult.Stopped(i, "a different app is in front")
            }
            val stop = runStep(flow, step, vars, i)
            if (stop != null) return stop
        }
        // Unreachable: the parser guarantees the last step is stopBeforePayment, which returns.
        return FlowResult.Stopped(flow.steps.size - 1, "flow ended without its payment stop")
    }

    private fun runStep(flow: Flow, step: FlowStep, vars: Map<String, String>, i: Int): FlowResult? {
        fun resolve(f: Finder): Finder? = Finder(
            f.idEndsWith?.let { sub(it, vars) ?: return null },
            f.textContains?.let { sub(it, vars) ?: return null },
            f.descContains?.let { sub(it, vars) ?: return null },
        )
        val missingVar = FlowResult.Stopped(i, "a value the flow needs is missing")
        val notFound = FlowResult.Stopped(i, "the screen isn't what PAA expected")
        when (step) {
            FlowStep.Launch -> {
                if (!driver.launch(flow.app)) return FlowResult.Stopped(i, "couldn't open the app")
                if (!waitUntil(FlowParser.DEFAULT_TIMEOUT_MS * 2) { driver.foregroundPackage() == flow.app }) {
                    return FlowResult.Stopped(i, "the app didn't come to the front")
                }
            }
            is FlowStep.Tap -> {
                val node = await(resolve(step.find) ?: return missingVar, step.timeoutMs) ?: return notFound
                val target = FlowSafety.clickTarget(node) ?: return FlowResult.Stopped(i, "nothing to tap there")
                if (FlowSafety.isPaymentControl(node) || FlowSafety.containsPaymentControl(target)) {
                    return FlowResult.Stopped(i, "refused: that button would pay")
                }
                if (!driver.tap(target)) return FlowResult.Stopped(i, "the tap didn't work")
            }
            is FlowStep.Type -> {
                val text = sub(step.text, vars) ?: return missingVar
                val node = await(resolve(step.find) ?: return missingVar, step.timeoutMs) ?: return notFound
                if (FlowSafety.isSecretField(node)) return FlowResult.Stopped(i, "refused: PAA never types into that field")
                if (!driver.setText(node, text)) return FlowResult.Stopped(i, "typing didn't work")
            }
            is FlowStep.WaitFor -> {
                await(resolve(step.find) ?: return missingVar, step.timeoutMs) ?: return notFound
            }
            is FlowStep.Scroll -> {
                val target = step.find?.let { f ->
                    await(resolve(f) ?: return missingVar, FlowParser.DEFAULT_TIMEOUT_MS) ?: return notFound
                }
                if (!driver.scroll(target, step.forward)) return FlowResult.Stopped(i, "couldn't scroll")
            }
            FlowStep.Back -> if (!driver.back()) return FlowResult.Stopped(i, "back didn't work")
            is FlowStep.StopBeforePayment -> {
                await(resolve(step.find) ?: return missingVar, step.timeoutMs) ?: return notFound
                return FlowResult.ReachedPayment(i + 1) // never taps it: the owner pays
            }
        }
        return null
    }

    private fun await(f: Finder, timeoutMs: Long): ScreenNode? {
        var found: ScreenNode? = null
        waitUntil(timeoutMs) { found = driver.root()?.let { find(it, f) }; found != null }
        return found
    }

    private fun waitUntil(timeoutMs: Long, check: () -> Boolean): Boolean {
        val end = driver.nowMs() + timeoutMs
        while (true) {
            if (check()) return true
            if (driver.nowMs() >= end) return false
            driver.sleep(pollMs)
        }
    }

    companion object {
        private val VAR = Regex("\\$([A-Za-z_][A-Za-z0-9_]*)")
        private const val MAX_NODES = 5_000
        private const val MAX_DEPTH = 60

        /** Replaces `$name` with vars[name]; null when one is missing or blank. */
        fun sub(s: String, vars: Map<String, String>): String? {
            var missing = false
            val out = VAR.replace(s) { m -> vars[m.groupValues[1]]?.takeIf { it.isNotBlank() } ?: run { missing = true; "" } }
            return if (missing) null else out
        }

        fun matches(n: ScreenNode, f: Finder): Boolean {
            fun has(v: String?, part: String) = v != null && v.lowercase(Locale.ROOT).contains(part.lowercase(Locale.ROOT))
            if (f.isEmpty) return false
            if (f.idEndsWith != null && n.viewId?.endsWith(f.idEndsWith) != true) return false
            if (f.textContains != null && !has(n.text, f.textContains)) return false
            if (f.descContains != null && !has(n.desc, f.descContains)) return false
            return true
        }

        /** Depth-first, first match (bounded so a huge tree can't hang the run). */
        fun find(root: ScreenNode, f: Finder): ScreenNode? {
            var seen = 0
            fun walk(n: ScreenNode, depth: Int): ScreenNode? {
                if (++seen > MAX_NODES || depth > MAX_DEPTH) return null
                if (matches(n, f)) return n
                for (c in n.children) walk(c, depth + 1)?.let { return it }
                return null
            }
            return walk(root, 0)
        }
    }
}
