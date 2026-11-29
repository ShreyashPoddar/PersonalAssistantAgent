package com.paa.assistant.core.flows

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor

class FlowRunnerTest {

    private class N(
        override val viewId: String? = null,
        override val text: String? = null,
        override val desc: String? = null,
        override val children: List<ScreenNode> = emptyList(),
    ) : ScreenNode

    private class OneScreen(val screen: ScreenNode) : ScreenDriver {
        var pkg: String? = "com.launcher"
        override fun screenOn() = true
        override fun foregroundPackage() = pkg
        override fun root() = screen
        override fun launch(packageName: String): Boolean { pkg = packageName; return true }
        override fun tap(node: ScreenNode) = true
        override fun setText(node: ScreenNode, text: String) = true
        override fun scroll(node: ScreenNode?, forward: Boolean) = true
        override fun back() = true
        override fun nowMs() = 0L
        override fun sleep(ms: Long) {}
    }

    private val flow = """{"app":"com.shop","version":"1","steps":[{"do":"launch"},
        {"do":"stopBeforePayment","find":{"textContains":"Pay"}}]}"""
    private val payScreen = N(children = listOf(N(text = "Pay ₹50")))
    private val inline = Executor { it.run() }

    private fun run(runner: FlowRunner, json: String = flow): Pair<Boolean, List<FlowResult>> {
        val got = mutableListOf<FlowResult>()
        val started = runner.start(json, emptyMap()) { got += it }
        return started to got
    }

    @Test fun runsWhenTheAppIsVisible() {
        val (started, got) = run(FlowRunner({ OneScreen(payScreen) }, { setOf("com.shop") }, inline))
        assertTrue(started)
        assertEquals(listOf<FlowResult>(FlowResult.ReachedPayment(2)), got)
    }

    @Test fun nullPackageListMeansEveryAppIsVisible() {
        val (started, got) = run(FlowRunner({ OneScreen(payScreen) }, { null }, inline))
        assertTrue(started)
        assertEquals(listOf<FlowResult>(FlowResult.ReachedPayment(2)), got)
    }

    @Test fun refusesAppTheServiceCannotSee() {
        val (started, got) = run(FlowRunner({ OneScreen(payScreen) }, { setOf("com.whatsapp") }, inline))
        assertFalse(started)
        assertTrue((got.single() as FlowResult.Stopped).reason.contains("can't see com.shop"))
    }

    @Test fun refusesWithoutAccessibilityService() {
        val (started, got) = run(FlowRunner({ null }, { setOf("com.shop") }, inline))
        assertFalse(started)
        assertTrue((got.single() as FlowResult.Stopped).reason.contains("accessibility"))
    }

    @Test fun refusesFlowWithoutPaymentStop() {
        val bad = """{"app":"com.shop","version":"1","steps":[{"do":"launch"}]}"""
        val (started, got) = run(FlowRunner({ OneScreen(payScreen) }, { setOf("com.shop") }, inline), bad)
        assertFalse(started)
        assertTrue((got.single() as FlowResult.Stopped).reason.startsWith("the flow is invalid"))
    }

    @Test fun oneFlowAtATimeAndFreedAfterwards() {
        val queued = mutableListOf<Runnable>()
        val runner = FlowRunner({ OneScreen(payScreen) }, { setOf("com.shop") }, Executor { queued += it })
        assertTrue(run(runner).first)
        assertTrue(runner.isBusy())
        val (second, got) = run(runner)
        assertFalse(second)
        assertTrue((got.single() as FlowResult.Stopped).reason.contains("already running"))
        queued.single().run()
        assertFalse(runner.isBusy())
        assertTrue(run(runner).first)
    }

    @Test fun engineCrashIsReportedAndFreesTheRunner() {
        val broken = object : ScreenDriver by OneScreen(payScreen) {
            override fun launch(packageName: String): Boolean = throw IllegalStateException("boom")
        }
        val runner = FlowRunner({ broken }, { setOf("com.shop") }, inline)
        val (started, got) = run(runner)
        assertTrue(started)
        assertTrue((got.single() as FlowResult.Stopped).reason.contains("IllegalStateException"))
        assertFalse(runner.isBusy())
    }
}
