package com.paa.assistant.core.flows

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class FlowEngineTest {

    private class N(
        override val viewId: String? = null,
        override val text: String? = null,
        override val desc: String? = null,
        override val children: List<ScreenNode> = emptyList(),
    ) : ScreenNode

    /** Fake phone: a list of screens; each successful tap/type moves to the next screen. */
    private class FakeDriver(var screens: List<ScreenNode>, var pkg: String? = "com.shop") : ScreenDriver {
        var screen = 0
        var clock = 0L
        val taps = mutableListOf<ScreenNode>()
        val typed = mutableListOf<String>()
        var launched: String? = null
        var on = true
        override fun screenOn() = on
        override fun foregroundPackage() = pkg
        override fun root() = screens.getOrNull(screen)
        override fun launch(packageName: String): Boolean { launched = packageName; pkg = packageName; return true }
        override fun tap(node: ScreenNode): Boolean { taps += node; screen++; return true }
        override fun setText(node: ScreenNode, text: String): Boolean { typed += text; return true }
        override fun scroll(node: ScreenNode?, forward: Boolean) = true
        override fun back() = true
        override fun nowMs() = clock
        override fun sleep(ms: Long) { clock += ms }
    }

    private val flowJson = """
        {"app":"com.shop","version":"1","steps":[
          {"do":"launch"},
          {"do":"tap","find":{"idEndsWith":"search_button"}},
          {"do":"type","find":{"idEndsWith":"search_src_text"},"text":"${'$'}query"},
          {"do":"tap","find":{"textContains":"${'$'}item"}},
          {"do":"stopBeforePayment","find":{"textContains":"Proceed to Pay"}}
        ]}
    """.trimIndent()

    private fun screens(payLabel: String = "Proceed to Pay ₹120") = listOf(
        N(children = listOf(N(viewId = "com.shop:id/search_button"))),
        N(children = listOf(N(viewId = "com.shop:id/search_src_text"), N(children = listOf(N(text = "Amul Milk 500 ml"))))),
        N(children = listOf(N(text = payLabel))),
    )

    @Test fun runsFlowAndStopsAtPaymentWithoutTappingIt() {
        val d = FakeDriver(screens(), pkg = "com.launcher")
        val logs = mutableListOf<String>()
        val r = FlowEngine(d, { logs += it }).run(FlowParser.parse(flowJson), mapOf("query" to "milk", "item" to "amul milk"))
        assertEquals(FlowResult.ReachedPayment(5), r)
        assertEquals("com.shop", d.launched)
        assertEquals(listOf("milk"), d.typed)
        assertEquals(2, d.taps.size)
        assertTrue(d.taps.none { it.text?.contains("Pay") == true })
        // Logs never carry screen text or values.
        assertTrue(logs.none { it.contains("milk", ignoreCase = true) })
    }

    @Test fun rejectsFlowWithoutStop() {
        val bad = """{"app":"com.shop","steps":[{"do":"launch"},{"do":"tap","find":{"textContains":"ADD"}}]}"""
        assertRejected(bad)
    }

    @Test fun rejectsStopThatIsNotLast() {
        val bad = """{"app":"com.shop","steps":[{"do":"stopBeforePayment","find":{"textContains":"Pay"}},{"do":"back"}]}"""
        assertRejected(bad)
    }

    @Test fun rejectsUpiAppsUnknownActionsAndEmptyFinders() {
        assertRejected("""{"app":"com.phonepe.app","steps":[{"do":"stopBeforePayment","find":{"textContains":"x"}}]}""")
        assertRejected("""{"app":"com.shop","steps":[{"do":"swipe"},{"do":"stopBeforePayment","find":{"textContains":"x"}}]}""")
        assertRejected("""{"app":"com.shop","steps":[{"do":"tap","find":{}},{"do":"stopBeforePayment","find":{"textContains":"x"}}]}""")
        assertRejected("not json")
    }

    @Test fun refusesToTapPaymentButtons() {
        val flow = FlowParser.parse("""{"app":"com.shop","steps":[
            {"do":"tap","find":{"textContains":"Order"}},
            {"do":"stopBeforePayment","find":{"textContains":"UPI"}}]}""")
        for (label in listOf("Place Order", "Pay now for this order", "Confirm order", "Enter UPI PIN to order")) {
            val d = FakeDriver(listOf(N(children = listOf(N(text = label)))))
            val r = FlowEngine(d).run(flow, emptyMap())
            assertTrue(label, r is FlowResult.Stopped && r.reason.startsWith("refused"))
            assertTrue(d.taps.isEmpty())
        }
    }

    @Test fun neverTypesIntoSecretFields() {
        val flow = FlowParser.parse("""{"app":"com.shop","steps":[
            {"do":"type","find":{"idEndsWith":"field"},"text":"1234"},
            {"do":"stopBeforePayment","find":{"textContains":"Pay"}}]}""")
        val d = FakeDriver(listOf(N(viewId = "com.shop:id/otp_field")))
        val r = FlowEngine(d).run(flow, emptyMap())
        assertTrue(r is FlowResult.Stopped && r.reason.startsWith("refused"))
        assertTrue(d.typed.isEmpty())
    }

    @Test fun stopsOnWrongAppMissingNodeMissingVarAndScreenOff() {
        val flow = FlowParser.parse(flowJson)
        val vars = mapOf("query" to "milk", "item" to "amul")
        // Another app came to the front after launch.
        val wrong = object : ScreenDriver by FakeDriver(screens()) {
            override fun foregroundPackage() = "com.other"
            override fun launch(packageName: String) = true
        }
        assertEquals(FlowResult.Stopped(0, "the app didn't come to the front"), FlowEngine(wrong).run(flow, vars))
        // The expected button never shows: times out instead of hanging.
        val d = FakeDriver(listOf(N(text = "Something else")))
        val r = FlowEngine(d).run(flow, vars)
        assertTrue(r is FlowResult.Stopped && (r as FlowResult.Stopped).stepIndex == 1)
        // A variable the flow needs is missing.
        val r2 = FlowEngine(FakeDriver(screens())).run(flow, mapOf("query" to "milk"))
        assertEquals(FlowResult.Stopped(3, "a value the flow needs is missing"), r2)
        // Screen off: nothing runs.
        val off = FakeDriver(screens()).apply { on = false }
        assertEquals(0, (FlowEngine(off).run(flow, vars) as FlowResult.Stopped).stepIndex)
        assertEquals(null, off.launched)
    }

    @Test fun findMatchesAllPartsCaseInsensitive() {
        val root = N(children = listOf(N(viewId = "a:id/add", text = "ADD"), N(viewId = "a:id/add", text = "Remove")))
        assertEquals("ADD", FlowEngine.find(root, Finder(idEndsWith = "add", textContains = "add"))?.text)
        assertEquals("Remove", FlowEngine.find(root, Finder(idEndsWith = "/add", textContains = "rem"))?.text)
        assertEquals(null, FlowEngine.find(root, Finder(descContains = "add")))
        assertEquals("x y", FlowEngine.sub("\$a y", mapOf("a" to "x")))
        assertEquals(null, FlowEngine.sub("\$a", mapOf("a" to " ")))
    }

    private fun assertRejected(json: String) {
        try { FlowParser.parse(json); fail("accepted: $json") } catch (_: FlowException) {}
    }

    /** Node with a real parent link and clickable flag, like the accessibility snapshot. */
    private class P(
        override val text: String? = null,
        override val clickable: Boolean = false,
        override val viewId: String? = null,
    ) : ScreenNode {
        override val desc: String? = null
        override var parent: ScreenNode? = null
        override val children = mutableListOf<ScreenNode>()
        fun add(vararg c: P) = apply { c.forEach { it.parent = this; children += it } }
    }

    @Test fun tapGoesToClickableAncestorOfLabel() {
        val label = P(text = "Amul Milk 500 ml")
        val row = P(clickable = true).add(label)
        assertTrue(FlowSafety.clickTarget(label) === row)
        assertEquals(null, FlowSafety.clickTarget(P(text = "orphan")))
    }

    @Test fun refusesRowThatContainsPayButton() {
        val price = P(text = "₹120")
        val row = P(clickable = true).add(price, P(text = "Pay now"))
        val root = P().add(row)
        val json = """{"app":"com.shop","steps":[{"do":"tap","find":{"textContains":"₹120"}},
            {"do":"stopBeforePayment","find":{"textContains":"x"}}]}"""
        val d = FakeDriver(listOf(root))
        val r = FlowEngine(d).run(FlowParser.parse(json), emptyMap())
        assertEquals(FlowResult.Stopped(0, "refused: that button would pay"), r)
        assertTrue(d.taps.isEmpty())
    }

    @Test fun tapsTheClickableRowNotTheLabel() {
        val label = P(text = "Amul Milk")
        val row = P(clickable = true).add(label)
        val root = P().add(row)
        val json = """{"app":"com.shop","steps":[{"do":"tap","find":{"textContains":"amul"}},
            {"do":"stopBeforePayment","find":{"textContains":"Proceed"}}]}"""
        val d = FakeDriver(listOf(root, P().add(P(text = "Proceed to Pay"))))
        assertEquals(FlowResult.ReachedPayment(2), FlowEngine(d).run(FlowParser.parse(json), emptyMap()))
        assertTrue(d.taps.single() === row)
    }
}
