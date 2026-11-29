package com.paa.assistant.core.flows

import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs one screen flow at a time off the caller's thread (P3-T2 runner hook). Checks, before any step runs:
 * the flow parses (mandatory stopBeforePayment etc.), a screen driver is available (accessibility service on),
 * and the service can actually see the flow's app (it only sees the packages in accessibility_service_config.xml).
 * Results are [FlowResult]s whose reasons are safe to show (no screen text).
 */
class FlowRunner(
    private val driver: () -> ScreenDriver?,
    private val visiblePackages: () -> Set<String>?,
    private val executor: Executor,
    private val log: (String) -> Unit = {},
) {
    private val busy = AtomicBoolean(false)

    fun isBusy() = busy.get()

    /**
     * Starts [flowJson] with [vars]; [onResult] is called exactly once (on the executor thread, or inline when the
     * flow is refused before starting). Returns false when it was refused before starting.
     */
    fun start(flowJson: String, vars: Map<String, String>, onResult: (FlowResult) -> Unit): Boolean {
        val flow = try {
            FlowParser.parse(flowJson)
        } catch (e: FlowException) {
            onResult(FlowResult.Stopped(0, "the flow is invalid: ${e.message}"))
            return false
        }
        val d = driver()
        if (d == null) {
            onResult(FlowResult.Stopped(0, "turn on PAA's accessibility service first"))
            return false
        }
        val visible = visiblePackages()
        // null = the service sees every app (no packageNames filter); otherwise the flow's app must be listed.
        if (visible != null && flow.app !in visible) {
            onResult(FlowResult.Stopped(0, "PAA can't see ${flow.app} yet (not in its accessibility app list)"))
            return false
        }
        if (!busy.compareAndSet(false, true)) {
            onResult(FlowResult.Stopped(0, "another flow is already running"))
            return false
        }
        executor.execute {
            val result = try {
                FlowEngine(d, log).run(flow, vars)
            } catch (e: Exception) {
                FlowResult.Stopped(0, "the flow failed (${e.javaClass.simpleName})")
            } finally {
                busy.set(false)
            }
            onResult(result)
        }
        return true
    }
}
